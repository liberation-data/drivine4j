package org.drivine.backend.sqlite

import com.fasterxml.jackson.databind.ObjectMapper
import org.drivine.cypher.store.ddl.SqliteDdl
import org.drivine.schema.SimilarityFunction
import org.drivine.schema.VectorIndexSpec

/**
 * A graph's vector indexes on SQLite, as its catalog records them, for the compiler to search by name in
 * `db.index.vector.queryNodes` (`GraphOptions.vectorIndexes`), and the side table of packed embeddings each one's record names
 * (`GraphOptions.vectorTables`), which the search then reads (liberation-data/drivine-cypher-spec#834).
 *
 * @param indexes one for each name a record answers to, its own and each of its aliases, so an index is found by either.
 * @param tables by each of those names, the record's side table, where the table and its queue are there: a record an earlier
 *   version made, of form 2, the record alone, names none, nor does one whose table was dropped by hand, and the search measures
 *   each node's JSON.
 */
internal data class SqliteVectorIndexes(val indexes: List<VectorIndexSpec>, val tables: Map<String, String>) {

    internal companion object {
        private val NONE = SqliteVectorIndexes(emptyList(), emptyMap())

        /** Whether [cypher] may search a vector index by name, so that the records are read for it: a read for any other would be lost. */
        fun searched(cypher: String): Boolean = cypher.contains("querynodes", ignoreCase = true)

        /**
         * The vector indexes the catalog of [graph] records, read on [connection] as they are now: not kept, as the list decides
         * what a statement means, so a list kept past a drop would let a search of the dropped index through. A graph with no
         * catalog has none.
         */
        fun of(connection: java.sql.Connection, graph: String): SqliteVectorIndexes {
            val catalog = SqliteDdl(graph).catalog
            val made = connection.prepareStatement("SELECT 1 FROM sqlite_master WHERE type = 'table' AND name = ?").use { statement ->
                statement.setString(1, catalog)
                statement.executeQuery().use { it.next() }
            }
            if (!made) return NONE
            val sql = "SELECT c.name, c.label, c.properties ->> '$[0]', CAST(c.details ->> '$.dimensions' AS INTEGER), " +
                "c.details ->> '$.similarity', COALESCE(c.details -> '$.aliases', '[]'), ${table("c")} " +
                "FROM $catalog c WHERE c.kind = 'VECTOR_INDEX' ORDER BY c.name"
            val indexes = mutableListOf<VectorIndexSpec>()
            val tables = mutableMapOf<String, String>()
            connection.createStatement().use { statement ->
                statement.executeQuery(sql).use { rows ->
                    while (rows.next()) {
                        val names = listOf(rows.getString(1)) + aliases(rows.getString(6))
                        val dimensions = rows.getInt(4)
                        val similarity = rows.getString(5)?.let(SimilarityFunction::valueOf) ?: SimilarityFunction.COSINE
                        val table = rows.getString(7)
                        // A record that says no size, or of no label or property, is none the compiler can search.
                        if (dimensions <= 0 || rows.getString(2) == null || rows.getString(3) == null) continue
                        names.forEach { name ->
                            indexes += VectorIndexSpec(rows.getString(2), rows.getString(3), dimensions, similarity, name)
                            if (table != null) tables[name] = table
                        }
                    }
                }
            }
            return SqliteVectorIndexes(indexes, tables)
        }

        /**
         * The side table the catalog record [alias] names, its `object_name`, where the table and its queue are there; null for a
         * record of form 2, the record alone, and for one whose table was dropped by hand, as the full-text lookup reads its own.
         */
        fun table(alias: String): String =
            "CASE WHEN $alias.object_name IS NOT NULL AND (SELECT COUNT(*) FROM sqlite_master m WHERE m.type = 'table' " +
                "AND m.name IN ($alias.object_name, $alias.object_name || '_q')) = 2 THEN $alias.object_name END"

        /** The names in a record's `aliases`, a JSON array of texts. */
        private fun aliases(json: String): List<String> = JSON.readTree(json).mapNotNull { it.textValue() }

        private val JSON = ObjectMapper()
    }
}
