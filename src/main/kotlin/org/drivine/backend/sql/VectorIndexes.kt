package org.drivine.backend.sql

import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.node.JsonNodeFactory
import org.drivine.backend.sqlite.SqliteVectorIndexes
import org.drivine.connection.DatabaseType
import org.drivine.connection.withinSavepoint
import org.drivine.cypher.store.ddl.OracleDdl
import org.drivine.cypher.store.ddl.PostgresDdl
import org.drivine.cypher.store.ddl.SqliteDdl
import org.drivine.schema.SimilarityFunction
import org.drivine.schema.VectorIndexSpec
import org.slf4j.LoggerFactory
import java.math.BigDecimal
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
     * A row of the catalog of a vector index, as it is read, before the compiler is given it: its [name] and [label], and its
     * [properties] and [details] as their JSON text, as the store holds them, unread; on SQLite also its side [table].
     * [parse] reads the JSON, by one rule for every store.
     */
    data class Record(
        val name: String?,
        val label: String?,
        val properties: String?,
        val details: String?,
        val table: String? = null,
    )

    /**
     * What a [Record]'s JSON says, as [parse] reads it: its one [property], its [dimensions], a whole number above none, its
     * [similarity], or, where it names one Drivine doesn't know, [unknown], that name or JSON as written, and its [aliases].
     * A value it can't take is null.
     */
    data class Parsed(
        val property: String?,
        val dimensions: Int?,
        val similarity: SimilarityFunction?,
        val unknown: String?,
        val aliases: List<String>,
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
         * Each store reads only the record's columns, its properties and details as their JSON text, with none of its own JSON
         * functions, which read an odd value each its own way; [parse] reads them, alike for every store.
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
            // The details, jsonb, as their text. Ordered by name, as SQLite orders it, an unnamed record first, byte by byte.
            return of(
                records(
                    connection,
                    "SELECT c.name, c.label, c.properties, c.details::text FROM $catalog c WHERE c.kind = 'VECTOR_INDEX' " +
                        "ORDER BY c.name COLLATE \"C\" NULLS FIRST, c.label COLLATE \"C\", c.properties COLLATE \"C\"",
                ),
                graph,
            )
        }

        private fun oracle(connection: Connection, graph: String): VectorIndexes {
            val catalog = OracleDdl(graph).catalog
            if (!made(connection, "SELECT COUNT(*) FROM user_tables WHERE table_name = ?", catalog.uppercase())) return NONE
            // The details, a JSON column, as their text, whole: JSON_VALUE would read empty text as null, and a list, a map or a
            // missing key as null or as its ON ERROR default, by the run. Ordered by name, as SQLite orders it, an unnamed record
            // first, byte by byte.
            return of(
                records(
                    connection,
                    "SELECT c.name, c.label, c.properties, JSON_SERIALIZE(c.details RETURNING CLOB) FROM $catalog c " +
                        "WHERE c.kind = 'VECTOR_INDEX' " +
                        "ORDER BY NLSSORT(c.name, 'NLS_SORT=BINARY') NULLS FIRST, NLSSORT(c.label, 'NLS_SORT=BINARY'), NLSSORT(c.properties, 'NLS_SORT=BINARY')",
                ),
                graph,
            )
        }

        private fun sqlite(connection: Connection, graph: String): VectorIndexes {
            val catalog = SqliteDdl(graph).catalog
            if (!made(connection, "SELECT count(*) FROM sqlite_master WHERE type = 'table' AND name = ?", catalog)) return NONE
            // The details as their text, which SQLite keeps whether or not it is JSON: ->> would read true as 1 and a number as a
            // double, and details that aren't JSON would fail the read. Each value only where it is text: SQLite keeps a blob in a
            // column of text, which the driver would read as its bytes' text, and Drivine for TypeScript reads as none.
            fun text(column: String) = "IIF(typeof(c.$column) = 'text', c.$column, NULL)"
            return of(
                records(
                    connection,
                    "SELECT ${text("name")}, ${text("label")}, ${text("properties")}, ${text("details")}, ${SqliteVectorIndexes.table("c")} " +
                        "FROM $catalog c WHERE c.kind = 'VECTOR_INDEX' ORDER BY c.name, c.label, c.properties",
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

        /** The rows [sql] reads, each a record's name, label, properties, details and, given, side table. */
        private fun records(connection: Connection, sql: String): List<Record> = connection.createStatement().use { statement ->
            statement.executeQuery(sql).use { rows ->
                val table = rows.metaData.columnCount >= 5
                buildList {
                    while (rows.next()) {
                        add(
                            Record(
                                rows.getString(1), rows.getString(2), rows.getString(3), rows.getString(4),
                                if (table) rows.getString(5) else null,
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
                val parsed = parse(record)
                val property = parsed.property
                val dimensions = parsed.dimensions
                // An unnamed record is given as one, which the compiler finds by its default name, <label>_<property>_vector.
                val own = record.name?.takeUnless { it.isBlank() }
                // A record of no label or property and no name of its own has none to hold. The default name doesn't depend on the
                // size, which a record may leave out.
                val name = own ?: if (label != null && property != null) VectorIndexSpec(label, property, 1).effectiveName else null
                name?.let { owned += it }
                if (dimensions == null || label == null || property == null || name == null) return@forEach
                val similarity = parsed.similarity ?: return@forEach warn(graph, name, parsed.unknown)
                taken += Triple(
                    VectorIndexSpec(label, property, dimensions, similarity, own),
                    parsed.aliases.map { VectorIndexSpec(label, property, dimensions, similarity, it) },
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

        /**
         * What [record]'s properties and details say, read by one rule for every store, from the JSON text each store reads:
         *
         * - its property: the one string its properties list; none where they list none, more than one, other than a string,
         *   or aren't a JSON list.
         * - its size: a JSON number that is a whole number from 1 to [Int.MAX_VALUE] (`3`, `3.0`, `1e2`), or numeric text,
         *   trimmed, of one (`"3"`, `" 3 "`, `"3.0"`, `"1e2"`); none for a fraction, however small its part
         *   (`3.0000000000000000001`), a number past an `Int`, none or less, `true`, a list, a map, null or no key. A size of
         *   none or less is left out here, not left to the compiler to refuse.
         * - its similarity: COSINE where there is no key or it is null; the one it names where it is a string that is a
         *   [SimilarityFunction]'s name exactly; for anything else, empty text, a name in lower case or spaced, a number, a
         *   boolean, a list or a map, none, and [Parsed.unknown] holds it, a string as it is, another value as its JSON.
         * - its aliases: the strings its `aliases` list, but for one of no text or only whitespace, which the compiler refuses
         *   as a name and which would then fail every vector search of the graph; none where they aren't a list.
         *
         * Details that aren't JSON, or JSON other than a map, are read as a map of no keys, as Drivine for TypeScript reads
         * them: no size, so the record is left out, not the read failed. A key written twice is read as its last, as
         * JavaScript's `JSON.parse` and Postgres's jsonb read it.
         */
        internal fun parse(record: Record): Parsed {
            // Details that aren't a JSON map are read as one of no keys.
            val details = json(record.details)?.takeIf { it.isObject } ?: JSON.createObjectNode()
            val similarity = details.get("similarity")
            val named = when {
                similarity == null || similarity.isNull -> SimilarityFunction.COSINE
                similarity.isTextual -> SimilarityFunction.entries.firstOrNull { it.name == similarity.textValue() }
                else -> null
            }
            return Parsed(
                property = json(record.properties)?.takeIf { it.isArray && it.size() == 1 }?.get(0)?.takeIf { it.isTextual }?.textValue(),
                dimensions = details.get("dimensions")?.let(::dimensions),
                similarity = named,
                unknown = if (named != null) null else similarity?.let { if (it.isTextual) it.textValue() else it.toString() },
                aliases = details.get("aliases")?.takeIf { it.isArray }?.mapNotNull { alias -> alias.takeIf { it.isTextual }?.textValue()?.takeUnless(String::isBlank) }.orEmpty(),
            )
        }

        /** [text] read as JSON; null where it is none or isn't JSON. */
        private fun json(text: String?): JsonNode? = text?.let { runCatching { JSON.readTree(it) }.getOrNull() }?.takeUnless { it.isMissingNode }

        /** A size given as [node]: a whole number from 1 to [Int.MAX_VALUE], a JSON number or a string of one; null for anything else. */
        private fun dimensions(node: JsonNode): Int? = when {
            node.isNumber -> exact(node.decimalValue())
            node.isTextual -> whole(node.textValue())
            else -> null
        }?.takeIf { it > 0 }

        /**
         * A record's size written as text: trimmed, a number as JSON or a decimal writes it (`3`, `+3`, `3.0`, `.5e1`, `1e2`),
         * in ASCII digits, as Drivine for TypeScript reads it; null for anything else.
         */
        private fun whole(text: String): Int? {
            val trimmed = text.trim().takeIf { NUMERIC.matches(it) } ?: return null
            return exact(trimmed.toBigDecimalOrNull() ?: return null)
        }

        /** Numeric text, as Drivine for TypeScript matches it. */
        private val NUMERIC = Regex("^[+-]?([0-9]+\\.?[0-9]*|\\.[0-9]+)([eE][+-]?[0-9]+)?$")

        /** [number] as an `Int`, where it is a whole one within an `Int`'s range. */
        private fun exact(number: BigDecimal): Int? = runCatching { number.intValueExact() }.getOrNull()

        /**
         * Warns that the vector index [index] of [graph] measures by [unknown], a similarity Drivine doesn't know, so its record
         * is left out, a search of that index is refused as of one not made, and every other search on the graph goes on.
         * Said once for each graph, index and similarity.
         */
        private fun warn(graph: String, index: String, unknown: String?) {
            if (unknown != null && warned.add("$graph/$index/$unknown")) {
                logger.warn("The vector index {} of graph '{}' measures by '{}', which isn't a similarity Drivine knows, so it isn't searched.", index, graph, unknown)
            }
        }

        /** Each graph, index and similarity said once to be a measure Drivine doesn't know. */
        private val warned: MutableSet<String> = ConcurrentHashMap.newKeySet()

        private val logger = LoggerFactory.getLogger(VectorIndexes::class.java)

        /**
         * The reader of a record's JSON: a number past a double's digits is read as written, not rounded to a whole one; text
         * after the JSON fails the read, as it fails `JSON.parse`.
         */
        private val JSON = ObjectMapper()
            .setNodeFactory(JsonNodeFactory.withExactBigDecimals(true))
            .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
    }
}
