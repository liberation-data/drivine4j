package org.drivine.backend.sql

import com.fasterxml.jackson.databind.ObjectMapper
import org.drivine.backend.sqlite.SqliteVectorIndexes
import org.drivine.connection.DatabaseType
import org.drivine.connection.withinSavepoint
import org.drivine.cypher.store.ddl.OracleDdl
import org.drivine.cypher.store.ddl.PostgresDdl
import org.drivine.cypher.store.ddl.SqliteDdl
import org.drivine.schema.SimilarityFunction
import org.drivine.schema.VectorIndexSpec
import org.slf4j.LoggerFactory
import java.sql.Connection
import java.util.concurrent.ConcurrentHashMap

/**
 * A graph's vector indexes on a SQL store, as its catalog records them, for the compiler to search by name in
 * `db.index.vector.queryNodes` (`GraphOptions.vectorIndexes`), and on SQLite the side table of packed embeddings each one's
 * record names (`GraphOptions.vectorTables`), which the search then reads (liberation-data/drivine-cypher-spec#834). Postgres
 * and Oracle have no such table to give: the compiler finds their index's own.
 *
 * @param indexes one for each name a record answers to, its own and each of its aliases, so an index is found by either.
 * @param tables on SQLite, by each of those names, the record's side table, where the table and its queue are there: a record an
 *   earlier version made, of form 2, the record alone, names none, nor does one whose table was dropped by hand, and the search
 *   measures each node's JSON. Empty on Postgres and Oracle.
 */
internal data class VectorIndexes(val indexes: List<VectorIndexSpec>, val tables: Map<String, String>) {

    /**
     * A row of the catalog of a vector index, as it is read, before the compiler is given it: each value as the store holds it,
     * the record's [properties] and [aliases] as JSON text, its [dimensions] as text, and on SQLite its side [table].
     */
    data class Record(
        val name: String?,
        val label: String?,
        val properties: String?,
        val dimensions: String?,
        val similarity: String?,
        val aliases: String?,
        val table: String? = null,
    )

    internal companion object {
        val NONE = VectorIndexes(emptyList(), emptyMap())

        /** Whether [cypher] may search a vector index by name, so that the records are read for it: a read for any other would be lost. */
        fun searched(cypher: String): Boolean = cypher.contains("querynodes", ignoreCase = true)

        /**
         * The vector indexes the catalog of [graph] on [type] records, read on [connection] as they are now: not kept, as the list
         * decides what a statement means, so a list kept past a drop would let a search of the dropped index through. A graph with
         * no catalog has none. The records are read as they are, not through the schema listing, which leaves out a record whose
         * object is gone: on Postgres a statement finds an index through its record where its HNSW index was dropped, and then
         * measures every node of the label, as the spec's `vector.yaml` says.
         *
         * The read can't end a transaction open on [connection]: whether the catalog is there is asked first, of the store's own
         * catalog, which no such question fails, and on Postgres, where a statement that fails ends the transaction it is in, the
         * read runs in a savepoint, rolled back to and released where it fails, so the failure is the statement's alone. Oracle
         * and SQLite roll back only the statement that failed.
         */
        fun read(connection: Connection, type: DatabaseType, graph: String): VectorIndexes = when (type) {
            DatabaseType.POSTGRES -> connection.withinSavepoint { postgres(connection, graph) }
            DatabaseType.ORACLE -> oracle(connection, graph)
            DatabaseType.SQLITE -> sqlite(connection, graph)
            else -> NONE
        }

        private fun postgres(connection: Connection, graph: String): VectorIndexes {
            val catalog = PostgresDdl(graph).catalog
            // Names are written bare, so Postgres folds them to lower case, as PostgresGraph's tablesMade asks.
            if (!made(connection, "SELECT count(*) FROM pg_catalog.pg_class c WHERE c.oid = to_regclass(?)", catalog.lowercase())) return NONE
            // Each value as text, read here, so no record of a value of another type fails the read. Ordered by name, as SQLite
            // orders it, an unnamed record first, byte by byte.
            return of(
                records(
                    connection,
                    "SELECT c.name, c.label, c.properties, c.details ->> 'dimensions', c.details ->> 'similarity', " +
                        "c.details -> 'aliases' FROM $catalog c WHERE c.kind = 'VECTOR_INDEX' " +
                        "ORDER BY c.name COLLATE \"C\" NULLS FIRST, c.label COLLATE \"C\", c.properties COLLATE \"C\"",
                ),
                graph,
            )
        }

        private fun oracle(connection: Connection, graph: String): VectorIndexes {
            val catalog = OracleDdl(graph).catalog
            if (!made(connection, "SELECT COUNT(*) FROM user_tables WHERE table_name = ?", catalog.uppercase())) return NONE
            // JSON_VALUE of a value of another kind is null, not an error; but a similarity that is a list or a map, not a name, is
            // read as one Drivine doesn't know, as Postgres and SQLite read its JSON text, not as none, which measures by cosine.
            // So is one of empty text, which Oracle's text holds as null. Ordered by name, as SQLite orders it, an unnamed record
            // first, byte by byte.
            return of(
                records(
                    connection,
                    "SELECT c.name, c.label, c.properties, JSON_VALUE(c.details, '$.dimensions'), " +
                        "CASE WHEN JSON_EXISTS(c.details, '$.similarity?(@ == \"\")') THEN '(not a name)' " +
                        "ELSE JSON_VALUE(c.details, '$.similarity' DEFAULT '(not a name)' ON ERROR) END, " +
                        "JSON_QUERY(c.details, '$.aliases' RETURNING CLOB) FROM $catalog c WHERE c.kind = 'VECTOR_INDEX' " +
                        "ORDER BY NLSSORT(c.name, 'NLS_SORT=BINARY') NULLS FIRST, NLSSORT(c.label, 'NLS_SORT=BINARY'), NLSSORT(c.properties, 'NLS_SORT=BINARY')",
                ),
                graph,
            )
        }

        private fun sqlite(connection: Connection, graph: String): VectorIndexes {
            val catalog = SqliteDdl(graph).catalog
            if (!made(connection, "SELECT count(*) FROM sqlite_master WHERE type = 'table' AND name = ?", catalog)) return NONE
            // A size is read as its JSON text, not as ->> gives it, as Postgres and Oracle read it: ->> gives true as 1, and a
            // number as a double, which rounds one past a double's digits to a whole one. Details that aren't JSON, which only
            // SQLite holds, are read as none, so the record is left out, not the read failed.
            return of(
                records(
                    connection,
                    "SELECT c.name, c.label, c.properties, IIF(json_type(c.details, '$.dimensions') = 'text', " +
                        "c.details ->> '$.dimensions', c.details -> '$.dimensions'), c.details ->> '$.similarity', " +
                        "c.details -> '$.aliases', ${SqliteVectorIndexes.table("c")} " +
                        "FROM (SELECT kind, name, label, properties, object_name, IIF(json_valid(details), details, NULL) AS details " +
                        "FROM $catalog) c WHERE c.kind = 'VECTOR_INDEX' ORDER BY c.name, c.label, c.properties",
                ),
                graph,
            )
        }

        /** Whether the count [sql] gives of [name] is more than none. */
        private fun made(connection: Connection, sql: String, name: String): Boolean =
            connection.prepareStatement(sql).use { statement ->
                statement.setString(1, name)
                statement.executeQuery().use { it.next() && it.getLong(1) > 0 }
            }

        /** The rows [sql] reads, each a record's name, label, properties, dimensions, similarity, aliases and, given, side table. */
        private fun records(connection: Connection, sql: String): List<Record> = connection.createStatement().use { statement ->
            statement.executeQuery(sql).use { rows ->
                val table = rows.metaData.columnCount >= 7
                buildList {
                    while (rows.next()) {
                        add(
                            Record(
                                rows.getString(1), rows.getString(2), rows.getString(3), rows.getString(4), rows.getString(5),
                                rows.getString(6), if (table) rows.getString(7) else null,
                            ),
                        )
                    }
                }
            }
        }

        /**
         * The vector indexes [records], in the catalog's order, give the compiler, as each store gives them. Each name is given
         * once, with the side table of the record it is given for: the compiler searches the first index of a name, so a name
         * given twice would read one index's table for another's. A record's own name, or, unnamed, its default
         * `<label>_<property>_vector`, comes before another's alias of it; otherwise the first record wins.
         *
         * A record the compiler can't take, of no whole size above none, of no label or of other than one property, or of a
         * similarity Drivine doesn't know, is left out, but still holds the name it owns: no other record's alias of that name is
         * given, so a search of it is refused as of an index not made, not answered from another index. An alias of no text or
         * only whitespace, which the compiler refuses as a name and which would then fail every vector search of the graph, is
         * left out, as Drivine for TypeScript and drivine-python leave it out.
         */
        fun of(records: List<Record>, graph: String): VectorIndexes {
            // Each record taken: its own spec, its aliases' and its side table.
            val taken = mutableListOf<Triple<VectorIndexSpec, List<VectorIndexSpec>, String?>>()
            // The name each record owns, whether or not the compiler can take the record.
            val owned = mutableSetOf<String>()
            records.forEach { record ->
                val label = record.label
                val property = property(record.properties)
                val dimensions = whole(record.dimensions)
                // An unnamed record is given as one, which the compiler finds by its default name, <label>_<property>_vector.
                val own = record.name?.takeUnless { it.isBlank() }
                // A record of no label or property and no name of its own has none to hold. The default name doesn't depend on the
                // size, which a record may leave out.
                val name = own ?: if (label != null && property != null) VectorIndexSpec(label, property, 1).effectiveName else null
                name?.let { owned += it }
                if (dimensions == null || dimensions <= 0 || label == null || property == null || name == null) return@forEach
                val similarity = similarity(record.similarity, graph, name) ?: return@forEach
                taken += Triple(
                    VectorIndexSpec(label, property, dimensions, similarity, own),
                    aliases(record.aliases).map { VectorIndexSpec(label, property, dimensions, similarity, it) },
                    record.table,
                )
            }
            val indexes = mutableListOf<VectorIndexSpec>()
            val tables = mutableMapOf<String, String>()
            val given = mutableSetOf<String>()
            fun give(spec: VectorIndexSpec, table: String?) {
                if (!given.add(spec.effectiveName)) return
                indexes += spec
                if (table != null) tables[spec.effectiveName] = table
            }
            taken.forEach { (own, _, table) -> give(own, table) }
            // A name a record owns is never given for another's alias: a record taken has given it already, and one left out
            // still holds it.
            taken.forEach { (_, aliases, table) -> aliases.filter { it.effectiveName !in owned }.forEach { give(it, table) } }
            return VectorIndexes(indexes, tables)
        }

        /** The one property a record's `properties` list, as JSON; null where it lists none, more than one or isn't a list. */
        private fun property(json: String?): String? {
            val listed = json?.let { runCatching { JSON.readTree(it) }.getOrNull() } ?: return null
            if (!listed.isArray || listed.size() != 1) return null
            return listed[0].takeIf { it.isTextual }?.textValue()
        }

        /** A record's size, a whole number written as a number or its text ("8", "8.0"); null for anything else. */
        internal fun whole(text: String?): Int? {
            val trimmed = text?.trim()?.takeUnless { it.isEmpty() } ?: return null
            trimmed.toIntOrNull()?.let { return it }
            val number = trimmed.toBigDecimalOrNull() ?: return null
            return runCatching { number.intValueExact() }.getOrNull()
        }

        /**
         * The measure a record's `similarity` names, COSINE where it names none; null for one Drivine doesn't know, whose record is
         * then left out, so that a search of that index is refused as of one not made and every other search on the graph goes on.
         */
        private fun similarity(named: String?, graph: String, index: String): SimilarityFunction? {
            if (named == null) return SimilarityFunction.COSINE
            SimilarityFunction.entries.firstOrNull { it.name == named }?.let { return it }
            if (warned.add("$graph/$index/$named")) {
                logger.warn("The vector index {} of graph '{}' measures by '{}', which isn't a similarity Drivine knows, so it isn't searched.", index, graph, named)
            }
            return null
        }

        /** Each graph, index and similarity said once to be a measure Drivine doesn't know. */
        private val warned: MutableSet<String> = ConcurrentHashMap.newKeySet()

        private val logger = LoggerFactory.getLogger(VectorIndexes::class.java)

        /** The aliases a record's `details` lists, but for one of no text or only whitespace; none where they aren't a list. */
        private fun aliases(json: String?): List<String> {
            val listed = json?.let { runCatching { JSON.readTree(it) }.getOrNull() }?.takeIf { it.isArray } ?: return emptyList()
            return listed.mapNotNull { it.textValue()?.takeUnless(String::isBlank) }
        }

        private val JSON = ObjectMapper()
    }
}
