package org.drivine.backend.oracle

import org.drivine.cypher.store.ValueLayout
import org.drivine.model.LowerCopies
import org.drivine.schema.LowerCopyStatements
import org.drivine.schema.RecordedCopy
import org.drivine.cypher.store.LowerCopies as SharedLowerCopies

/**
 * The lowercased copies on Oracle. A copy is a property of the node's JSON, filled in by an update of
 * the label's nodes that lowers it by the store's `<graph>_lower` ([OracleGraph.lower]), compiled `toLower()`'s
 * lowering, and removed where the property has no value, which an empty text is on Oracle. The record of every node of
 * a label having it is a row of the graph's catalog, of kind [KIND], with the property as the one item of `properties`,
 * and the lowering it was filled in by in its `details` ([stamp]).
 */
internal class OracleLowerCopies(private val graph: OracleGraph) : LowerCopyStatements {

    /** The copies are on the graph's nodes and their record in its catalog, so the graph is made first where it is not yet. */
    override val prepare: String = graph.ensuring

    override val stamped: Boolean = graph.store.copiesLoweredByModule

    /**
     * The number of nodes written is handed back as a row, from a block of its own. The property and
     * its copy are read as `CLOB`s, so a text past the 4,000 bytes `JSON_VALUE` reads by default has
     * its copy too; each is compared with a space after it, which makes a missing copy, a null and an
     * empty text alike. Both lower the property by the store's `<graph>_lower`, never by Oracle's own `LOWER`, which
     * lowers `İ`, a final sigma and the letters later than its tables otherwise (liberation-data/drivine-cypher-spec#953): the
     * module's [org.drivine.cypher.store.ddl.OracleDdl.lowered] writes the call. [fillCasingInline] is the same fill with the
     * lowering written out, which a session runs where it may not call the graph's functions of casing
     * ([OracleStoredFunctions.casing], drivine-cypher-spec#919).
     *
     * The value is read where the node holds it, `$$mail` for `$mail` ([ValueLayout.escape]), and the copy is named for
     * the user's name, `__drivine.lower.$mail`, as every lookup and the index over the copy read it (#950).
     */
    override fun fill(label: String, property: String): String = fill(label, property, casingStored = true)

    /** [fill] with the lowering written out, by [org.drivine.cypher.store.ddl.OracleDdl.lowered] with `casingStored` false. */
    override fun fillCasingInline(label: String, property: String): String = fill(label, property, casingStored = false)

    /** [fill], lowering by the graph's `<graph>_lower` with [casingStored], else written out. */
    private fun fill(label: String, property: String, casingStored: Boolean): String {
        val value = "JSON_VALUE(n.props, ${OracleSql.path(ValueLayout.escape(property))} RETURNING CLOB)"
        val copy = "JSON_VALUE(n.props, ${OracleSql.path(LowerCopies.of(property))} RETURNING CLOB)"
        val lowered = graph.store.lowered(value, casingStored)
        return """
            DECLARE
                v_written NUMBER;
                v_result  SYS_REFCURSOR;
            BEGIN
                UPDATE ${graph.nodes} n
                SET n.props = JSON_TRANSFORM(n.props, SET ${OracleSql.path(LowerCopies.of(property))} = $lowered REMOVE ON NULL)
                WHERE ${OracleSql.hasLabel("n", label)}
                  AND DBMS_LOB.COMPARE($copy || ' ', $lowered || ' ') <> 0
                  AND ROWNUM <= ${'$'}batch;
                v_written := SQL%ROWCOUNT;
                OPEN v_result FOR SELECT v_written FROM dual;
                DBMS_SQL.RETURN_RESULT(v_result);
            END;
        """.trimIndent()
    }

    /**
     * Of two processes recording it at once, the second is refused on the catalog's key, and that is taken as recorded. A
     * record there already takes the lowering, so a copy filled in again for a stale or missing one holds the current one.
     */
    override val record: String = """
        BEGIN
            MERGE INTO ${graph.catalog} c
            USING (SELECT '$KIND' AS kind, ${'$'}label AS label, ${'$'}properties AS properties FROM dual) k
            ON (c.kind = k.kind AND c.label = k.label AND c.properties = k.properties)${if (stamped) "\n            WHEN MATCHED THEN UPDATE SET c.details = ${OracleSql.literal(stamp)}" else ""}
            WHEN NOT MATCHED THEN INSERT (kind, label, properties, name, object_name, details) VALUES (k.kind, k.label, k.properties, NULL, NULL, ${OracleSql.literal(if (stamped) stamp else "{}")});
        EXCEPTION WHEN DUP_VAL_ON_INDEX THEN
            NULL;
        END;
    """.trimIndent()

    /** A record written before the stamp, `{}`, reads a null lowering. */
    override val read: String =
        "SELECT JSON_OBJECT('label' VALUE label, 'properties' VALUE JSON(properties), '$LOWERING_KEY' VALUE JSON_VALUE(details, '$.$LOWERING_KEY') RETURNING JSON) FROM ${graph.catalog} WHERE kind = '$KIND'"

    override fun entries(rows: List<Any?>): Set<RecordedCopy> = catalogEntries(rows)

    companion object {
        /** The kind of a catalog row that records a copy filled in. */
        const val KIND = "LOWER_COPY"

        /** The key of a record's `details` that holds the lowering its copies were filled in by. */
        const val LOWERING_KEY = "lowering"

        /** The module's lowering, which a SQL store's record of the copies holds where they are lowered by it. */
        const val LOWERING = SharedLowerCopies.LOWERING

        /** A record's `details` where the copies are lowered by the module's lowering: `{"lowering":"<LOWERING>"}`. */
        val stamp: String = "{\"$LOWERING_KEY\":\"$LOWERING\"}"

        /**
         * The label, property and lowering of each catalog row among [rows], each a map of its `label`, its `properties` and
         * its `lowering`, null or missing where the row holds none.
         */
        fun catalogEntries(rows: List<Any?>): Set<RecordedCopy> = rows.mapNotNull { row ->
            val map = row as? Map<*, *> ?: return@mapNotNull null
            val property = (map["properties"] as? List<*>)?.singleOrNull()?.toString() ?: return@mapNotNull null
            (map["label"] as? String)?.let { RecordedCopy(it, property, map[LOWERING_KEY] as? String) }
        }.toSet()
    }
}
