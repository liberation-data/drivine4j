package org.drivine.backend.sqlite

import com.fasterxml.jackson.databind.ObjectMapper
import org.drivine.cypher.store.ddl.SqliteDdl
import org.drivine.schema.SimilarityFunction
import org.drivine.schema.VectorIndexSpec
import org.slf4j.LoggerFactory
import java.util.concurrent.ConcurrentHashMap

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
         *
         * A record the compiler can't take, of no size, label or property, or of a similarity Drivine doesn't know, is left out,
         * but still holds the name it owns, its own or, unnamed, its default `<label>_<property>_vector`: no other record's alias
         * of that name is given, so a search of it is refused as of an index not made, not answered from another index.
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
            // Each record's own spec and its aliases', with its side table.
            val records = mutableListOf<Triple<VectorIndexSpec, List<VectorIndexSpec>, String?>>()
            // The name each record owns, its own or, unnamed, its default, whether or not the compiler can take the record.
            val owned = mutableSetOf<String>()
            connection.createStatement().use { statement ->
                statement.executeQuery(sql).use { rows ->
                    while (rows.next()) {
                        val label = rows.getString(2)
                        val property = rows.getString(3)
                        val dimensions = rows.getInt(4)
                        // An unnamed record is given as one, which the compiler finds by its default name, <label>_<property>_vector.
                        val own = rows.getString(1)?.takeUnless { it.isBlank() }
                        // A record of no label or property and no name of its own has none to hold. The default name doesn't
                        // depend on the size, which a record may leave out.
                        val name = own ?: if (label != null && property != null) {
                            VectorIndexSpec(label, property, dimensions.coerceAtLeast(1)).effectiveName
                        } else null
                        name?.let { owned += it }
                        // A record that says no size, or of no label or property, is none the compiler can search.
                        if (dimensions <= 0 || label == null || property == null || name == null) continue
                        val similarity = similarity(rows.getString(5), graph, name) ?: continue
                        records += Triple(
                            VectorIndexSpec(label, property, dimensions, similarity, own),
                            aliases(rows.getString(6)).map { VectorIndexSpec(label, property, dimensions, similarity, it) },
                            rows.getString(7),
                        )
                    }
                }
            }
            // Each name is given once, with the side table of the record it is given for: the compiler searches the first index of a
            // name, so a name given twice would read one index's table for another's. A record's own name comes before another's
            // alias of it; otherwise the first record wins. A name a record owns is never given for another's alias: a record taken
            // has given it already, and one left out still holds it, so that its search is refused as of an index not made, not
            // answered from another index.
            val indexes = mutableListOf<VectorIndexSpec>()
            val tables = mutableMapOf<String, String>()
            val given = mutableSetOf<String>()
            fun give(spec: VectorIndexSpec, table: String?) {
                if (!given.add(spec.effectiveName)) return
                indexes += spec
                if (table != null) tables[spec.effectiveName] = table
            }
            records.forEach { (own, _, table) -> give(own, table) }
            records.forEach { (_, aliases, table) -> aliases.filter { it.effectiveName !in owned }.forEach { give(it, table) } }
            return SqliteVectorIndexes(indexes, tables)
        }

        /**
         * The side table the catalog record [alias] names, its `object_name`, where the table and its queue are there; null for a
         * record of form 2, the record alone, and for one whose table was dropped by hand, as the full-text lookup reads its own.
         */
        fun table(alias: String): String =
            "CASE WHEN $alias.object_name IS NOT NULL AND (SELECT COUNT(*) FROM sqlite_master m WHERE m.type = 'table' " +
                "AND m.name IN ($alias.object_name, $alias.object_name || '_q')) = 2 THEN $alias.object_name END"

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

        private val logger = LoggerFactory.getLogger(SqliteVectorIndexes::class.java)

        /**
         * The aliases a record's `details` lists, but for one of no text or only whitespace, which the compiler refuses as a name and
         * which would then fail every vector search of the graph: left out, as Drivine for TypeScript and drivine-python do.
         */
        private fun aliases(json: String): List<String> = JSON.readTree(json).mapNotNull { it.textValue()?.takeUnless(String::isBlank) }

        private val JSON = ObjectMapper()
    }
}
