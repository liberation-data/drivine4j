package org.drivine.backend.postgres

import org.drivine.backend.oracle.OracleLowerCopies
import org.drivine.cypher.store.ValueLayout
import org.drivine.model.LowerCopies
import org.drivine.schema.LowerCopyStatements
import org.drivine.schema.RecordedCopy

/**
 * The lowercased copies on Postgres, as on Oracle: a property of the node's JSON, filled in by an
 * update of the label's nodes that lowers it by the store's `<graph>_lower` (`PostgresWriteFunctions.lower`), compiled
 * `toLower()`'s lowering, never Postgres's own `lower`, and recorded in the graph's catalog under the same kind, with the
 * lowering it was filled in by ([OracleLowerCopies.stamp]).
 */
internal class PostgresLowerCopies(private val graph: PostgresGraph) : LowerCopyStatements {

    /** The copies are on the graph's nodes and their record in its catalog, so the graph is made first where it is not yet. */
    override val prepare: String = graph.ensuring

    override val stamped: Boolean = graph.store.copiesLoweredByModule

    /**
     * The value is read where the node holds it, `$$mail` for `$mail` ([ValueLayout.escape]), and the copy is named for
     * the user's name, `__drivine.lower.$mail`, as every lookup and the index over the copy read it (#950).
     */
    override fun fill(label: String, property: String): String {
        val held = ValueLayout.escape(property)
        val value = PostgresSql.property("m", held)
        val copy = PostgresSql.property("m", LowerCopies.of(property))
        val key = PostgresSql.literal(held)
        val copyKey = PostgresSql.literal(LowerCopies.of(property))
        val lower = graph.writes.lower
        return """
            WITH written AS (
                UPDATE ${graph.nodes} n
                SET props = CASE WHEN n.props ->> $key IS NULL THEN n.props - $copyKey
                                 ELSE n.props || jsonb_build_object($copyKey, $lower(n.props ->> $key)) END
                WHERE n.nid IN (
                    SELECT m.nid FROM ${graph.nodes} m
                    WHERE ${PostgresSql.hasLabel("m", label)} AND $copy IS DISTINCT FROM $lower($value)
                    LIMIT CAST(${'$'}batch AS int))
                RETURNING 1)
            SELECT count(*) FROM written
        """.trimIndent()
    }

    /** Written over a record there already, so a copy filled in again for a stale or missing lowering holds the current one. */
    override val record: String = """
        INSERT INTO ${graph.catalog} (kind, label, properties, name, object_name, details)
        VALUES ('${OracleLowerCopies.KIND}', CAST(${'$'}label AS text), CAST(${'$'}properties AS text), NULL, NULL, ${PostgresSql.literal(if (stamped) OracleLowerCopies.stamp else "{}")})
        ON CONFLICT (kind, label, properties) DO ${if (stamped) "UPDATE SET details = excluded.details" else "NOTHING"}
    """.trimIndent()

    /** A record written before the stamp, `{}`, reads a null lowering. */
    override val read: String =
        "SELECT jsonb_build_object('label', label, 'properties', properties::jsonb, '${OracleLowerCopies.LOWERING_KEY}', details ->> '${OracleLowerCopies.LOWERING_KEY}') FROM ${graph.catalog} WHERE kind = '${OracleLowerCopies.KIND}'"

    override fun entries(rows: List<Any?>): Set<RecordedCopy> = OracleLowerCopies.catalogEntries(rows)
}
