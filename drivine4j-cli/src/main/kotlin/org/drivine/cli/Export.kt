package org.drivine.cli

import org.drivine.query.GraphNode
import org.drivine.query.GraphRelationship
import org.drivine.schema.FullTextIndexSpec
import org.drivine.schema.RecordedItem
import org.drivine.schema.SchemaItemKind
import org.drivine.schema.UniquenessConstraintSpec
import org.drivine.schema.VectorIndexSpec
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.math.BigDecimal
import java.math.BigInteger
import java.nio.file.Files
import java.nio.file.Path
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.OffsetDateTime
import java.time.OffsetTime
import java.time.ZoneOffset
import java.time.ZonedDateTime
import java.time.temporal.TemporalAmount
import java.util.PriorityQueue

/**
 * `--export`: the graph, or the part `--export-where` gives, written as Cypher in the shape `apoc.export.cypher` writes
 * with `format: 'cypher-shell'`, `batchSize: 1000` and `UNWIND_BATCH` of 100, as the contract's "Exporting" says, the
 * same text from every store.
 *
 * [read] reads all of it from the store first, so that a store that fails a read fails the export before a line is
 * written; then [write] writes it, reading nothing more. It is read through Drivine as any statement is, compiled on the
 * SQL stores, in pages of [PAGE] ordered by the store's id, and the schema through Drivine's schema API.
 *
 * It streams: the text of the nodes and the relationships is never all in memory. They are sorted as the contract orders
 * them by [ExternalSort], which keeps up to [budget] of them in memory and spills the rest, sorted, to files in the temp
 * directory, merged as they're written. What is held for the whole export is one entry for each node: its store id, its
 * place, its labels (one list for each set of labels) and, for a node written by its key, the key's property and value.
 * Each transaction of the text, up to 1000 nodes or relationships, is held while it's grouped and written.
 */
internal class Exporter(
    private val store: Store,
    private val parameters: Map<String, Any?>,
    private val where: String?,
    private val budget: Long = BUDGET,
) : AutoCloseable {

    private val id = store.idFunction

    /** The held nodes, in the contract's order once read. */
    private val nodes = ExternalSort(NODE_ORDER, NodeCodec, budget) { it.weight }

    /** The held relationships, in the contract's order once read. */
    private val relationships = ExternalSort(RELATIONSHIP_ORDER, RelationshipCodec, budget) { it.weight }

    /** Each held node's place, by its store id. */
    private val places = HashMap<Any, Int>()

    /** How each held node is written, by its place. */
    private val written = ArrayList<Written>()

    /** One list for each set of labels a node has: each [Written] shares its labels' list. */
    private val labelSets = HashMap<List<String>, List<String>>()

    /** The nodes written by their place, which the import constraint and the cleanup are for. */
    private var byPlace = 0L

    /** The schema part's lines, as [read] found them: see [schema]. */
    private var schema: List<String> = emptyList()

    /** The schema part's comments, indexes and constraints, without the import constraint. */
    private var schemaItems = 0

    /** Reads the export from the store: the schema, then the nodes, then the relationships. Nothing is written yet. */
    fun read() {
        val items = store.schema().filter { it.info.label !in OWN_LABELS }
        // The uniqueness constraints on one property of a label, which give a node of the label that has the property its key.
        val keys = items.filter { it.info.kind == SchemaItemKind.UNIQUENESS_CONSTRAINT && it.info.properties.size == 1 }
            .groupBy({ it.info.label }, { it.info.properties.single() }).mapValues { (_, properties) -> properties.distinct().sorted() }
        val heldLabels = HashSet<String>()
        val readGraph = {
            readNodes(keys, heldLabels)
            place()
            readRelationships()
        }
        if (store.transactions) store.transaction(readGraph) else readGraph()
        schema = schema(items, if (where == null) null else heldLabels)
    }

    /**
     * Reads the held nodes into [nodes], each with its key where [keys], each label's constrained properties, sorted,
     * give it one, and adds their labels to [heldLabels]. Each is entered in [places] with no place yet, so that
     * [readRelationships] keeps only the relationships between held nodes: [place] gives the places once they're sorted.
     */
    private fun readNodes(keys: Map<String, List<String>>, heldLabels: MutableSet<String>) {
        pages("MATCH (n)", "$id(n)", "n") { storeId, row ->
            val node = row[1] as GraphNode
            if (node.labels.any { it in OWN_LABELS }) return@pages
            val labels = labelSets.getOrPut(node.labels) { node.labels }
            heldLabels += labels
            val text = ExportText.properties(node.properties)
            // The first of its labels, sorted, with a uniqueness constraint on a property it has, gives its key: of two
            // such constraints on one label, the one on the first property, sorted, so every store picks the same.
            val key = labels.firstNotNullOfOrNull { label ->
                keys[label]?.firstOrNull { node.properties[it] != null }?.let { label to it }
            }
            nodes.add(
                if (key == null) {
                    byPlace++
                    Node(labels, text, storeId, null, null, null, null)
                } else {
                    val (label, property) = key
                    Node(
                        labels, text, storeId, label, property, ExportText.value(node.properties[property]),
                        ExportText.properties(node.properties - property),
                    )
                },
            )
            places[storeId] = -1
        }
    }

    /** Each held node's place, its index in the contract's order, and how it's written, for the relationships. */
    private fun place() {
        nodes.sorted().forEach { node ->
            places[node.id] = written.size
            written += Written(node.labels, node.keyLabel, node.keyProperty, node.keyValue, written.size)
        }
    }

    /** Reads into [relationships] each relationship whose ends are both held nodes, by their places. */
    private fun readRelationships() {
        pages("MATCH (n)-[r]->(m)", "$id(r)", "$id(n) AS start, $id(m) AS end, r") { _, row ->
            val start = places[storeId(row[1])] ?: return@pages
            val end = places[storeId(row[2])] ?: return@pages
            val relationship = row[3] as GraphRelationship
            relationships.add(Relationship(start, relationship.type, end, ExportText.properties(relationship.properties)))
        }
    }

    /**
     * Runs `[match] WHERE … RETURN [order] AS exportId, [returns] ORDER BY exportId LIMIT [PAGE]` page after page, each after the
     * last id the one before gave, with the predicate where there is one, and gives [row] each row with its id.
     */
    private fun pages(match: String, order: String, returns: String, row: (Any, List<Any?>) -> Unit) {
        var after: Any? = null
        while (true) {
            // The predicate on lines of its own, so a `//` comment at its end ends there and doesn't take the rest.
            val conditions = listOfNotNull(where?.let { "(\n$it\n)" }, after?.let { "$order > \$$AFTER" })
            val cypher = "$match${if (conditions.isEmpty()) "" else " WHERE " + conditions.joinToString(" AND ")} " +
                "RETURN $order AS exportId, $returns ORDER BY exportId LIMIT $PAGE"
            val rows = store.run(cypher, if (after == null) parameters else parameters + (AFTER to after)).rows
            rows.forEach { row(storeId(it[0]), it) }
            if (rows.size < PAGE) return
            after = storeId(rows.last()[0])
        }
    }

    /** The schema part's lines, between its `:begin` and `:commit`: see the contract's "The schema". */
    private fun schema(items: List<RecordedItem>, heldLabels: Set<String>?): List<String> {
        val held = items.filter { heldLabels == null || it.info.label in heldLabels }
        val unique = held.filter { it.info.kind == SchemaItemKind.UNIQUENESS_CONSTRAINT && it.info.properties.size == 1 }
        val constrained = unique.map { it.info.label to it.info.properties }.toSet()
        val comments = held.mapNotNull { item ->
            val kind = when (item.info.kind) {
                SchemaItemKind.FULLTEXT_INDEX -> "full-text"
                SchemaItemKind.VECTOR_INDEX -> "vector"
                else -> return@mapNotNull null
            }
            "// not exported: $kind index ${name(item)} on ${item.info.label}(${item.info.properties.joinToString(", ")}); make it again after the import"
        }.distinct().sorted()
        val indexes = rangeIndexes(held, constrained, perLabel = store.type == StoreType.FALKORDB)
        val constraints = unique.map {
            "CREATE CONSTRAINT ${ExportText.name(name(it))} FOR (node:${ExportText.name(it.info.label)}) " +
                "REQUIRE (node.${ExportText.name(it.info.properties.single())}) IS UNIQUE;"
        }.distinct().sorted()
        schemaItems = comments.size + indexes.size + constraints.size
        return comments + indexes + constraints + listOfNotNull(IMPORT_CONSTRAINT.takeIf { byPlace > 0 })
    }

    /**
     * [item]'s name, as the contract's "Its names" says: the first of its record's aliases, sorted, on a SQL store; else
     * the name it was made with, but for one Neo4j made itself; else the name the schema API gives it.
     */
    private fun name(item: RecordedItem): String {
        item.aliases.minOrNull()?.let { return it }
        item.info.name?.takeUnless { NEO4J_MADE.matches(it) }?.let { return it }
        val info = item.info
        return when (info.kind) {
            SchemaItemKind.FULLTEXT_INDEX -> FullTextIndexSpec(info.label, info.properties).defaultName()
            SchemaItemKind.VECTOR_INDEX -> VectorIndexSpec(info.label, info.properties.single(), info.dimensions ?: 1).defaultName()
            else -> UniquenessConstraintSpec(info.label, info.properties).defaultName()
        }
    }

    /** Writes the export to [out], as read: nothing at all where it holds no node and no index or constraint. */
    fun write(out: Appendable) {
        if (schema.isNotEmpty()) {
            out.append(":begin\n")
            schema.forEach { out.append(it).append('\n') }
            out.append(":commit\n")
            // Always for a whole graph; for a slice, where the part holds more than the import constraint.
            if (where == null || schemaItems > 0) out.append("CALL db.awaitIndexes(300);\n")
        }
        batches(nodes.sorted()) { batch -> writeNodes(batch, out) }
        batches(relationships.sorted()) { batch -> writeRelationships(batch, out) }
        if (byPlace > 0) {
            repeat(((byPlace + BATCH - 1) / BATCH).toInt()) { out.append(":begin\n").append(CLEANUP).append("\n:commit\n") }
            out.append(":begin\n").append(DROP_IMPORT_CONSTRAINT).append("\n:commit\n")
        }
    }

    /** [items] in transactions of up to [BATCH], each given to [write] in turn. */
    private fun <T> batches(items: Sequence<T>, write: (List<T>) -> Unit) {
        val batch = ArrayList<T>(BATCH)
        items.forEach {
            batch += it
            if (batch.size == BATCH) {
                write(batch)
                batch.clear()
            }
        }
        if (batch.isNotEmpty()) write(batch)
    }

    /** One transaction of nodes: grouped by their labels and key, the groups in the order of their first node. */
    private fun writeNodes(batch: List<Node>, out: Appendable) {
        out.append(":begin\n")
        batch.groupBy { Triple(it.labels, it.keyLabel, it.keyProperty) }.values.forEach { group ->
            val first = group.first()
            val label = first.keyLabel?.let(ExportText::name) ?: IMPORT_LABEL
            val match = if (first.keyProperty == null) "`UNIQUE IMPORT ID`: row._id" else ExportText.name(first.keyProperty).let { "$it: row.$it" }
            val others = first.labels.filter { it != first.keyLabel }
            val create = "CREATE (n:$label{$match}) SET n += row.properties" +
                (if (others.isEmpty()) "" else " SET n:" + others.joinToString(":") { ExportText.name(it) }) + ";\n"
            group.chunked(UNWIND).forEach { chunk ->
                out.append("UNWIND [")
                chunk.forEachIndexed { i, node ->
                    if (i > 0) out.append(", ")
                    out.append('{').append(reference(written[places.getValue(node.id)])).append(", properties:").append(node.properties).append('}')
                }
                out.append("] AS row\n").append(create)
            }
        }
        out.append(":commit\n")
    }

    /** One transaction of relationships: grouped by their type and their ends' labels and keys, in the order of their first. */
    private fun writeRelationships(batch: List<Relationship>, out: Appendable) {
        out.append(":begin\n")
        batch.groupBy { r ->
            val start = written[r.start]
            val end = written[r.end]
            listOf(r.type, start.labels, start.keyLabel, start.keyProperty, end.labels, end.keyLabel, end.keyProperty)
        }.values.forEach { group ->
            val first = group.first()
            val tail = "\n${matchEnd("start", written[first.start])}\n${matchEnd("end", written[first.end])}\n" +
                "CREATE (start)-[r:${ExportText.name(first.type)}]->(end) SET r += row.properties;\n"
            group.chunked(UNWIND).forEach { chunk ->
                out.append("UNWIND [")
                chunk.forEachIndexed { i, r ->
                    if (i > 0) out.append(", ")
                    out.append("{start: {").append(reference(written[r.start])).append("}, end: {").append(reference(written[r.end]))
                        .append("}, properties:").append(r.text).append('}')
                }
                out.append("] AS row").append(tail)
            }
        }
        out.append(":commit\n")
    }

    /** A node's own entry in a row: its key and its value, or `_id` and its place. */
    private fun reference(node: Written): String =
        if (node.keyProperty == null) "_id:${node.place}" else "${ExportText.name(node.keyProperty)}:${node.keyValue}"

    /** The `MATCH` of a relationship's end, [end], by how it was written. */
    private fun matchEnd(variable: String, end: Written): String =
        if (end.keyProperty == null) "MATCH ($variable:$IMPORT_LABEL{`UNIQUE IMPORT ID`: row.$variable._id})"
        else ExportText.name(end.keyProperty).let { "MATCH ($variable:${ExportText.name(end.keyLabel!!)}{$it: row.$variable.$it})" }

    override fun close() {
        nodes.close()
        relationships.close()
    }

    /** A held node, as it's sorted and written: [text] is all its properties as one map, [rowProperties] those but its key. */
    internal class Node(
        val labels: List<String>,
        val text: String,
        val id: Any,
        val keyLabel: String?,
        val keyProperty: String?,
        val keyValue: String?,
        val rowProperties: String?,
    ) {
        /** The properties its row writes. */
        val properties: String get() = rowProperties ?: text

        val weight: Long get() = 64L + 2L * (text.length + (rowProperties?.length ?: 0) + labels.sumOf { it.length })
    }

    /** How a held node is written, which its relationships' rows and matches follow. */
    private class Written(val labels: List<String>, val keyLabel: String?, val keyProperty: String?, val keyValue: String?, val place: Int)

    /** A held relationship, by its ends' places. */
    internal class Relationship(val start: Int, val type: String, val end: Int, val text: String) {
        val weight: Long get() = 64L + 2L * (type.length + text.length)
    }

    private object NodeCodec : ExternalSort.Codec<Node> {
        override fun write(item: Node, out: DataOutputStream) {
            out.writeInt(item.labels.size)
            item.labels.forEach { out.text(it) }
            out.text(item.text)
            when (val id = item.id) {
                is Long -> { out.writeByte(0); out.writeLong(id) }
                else -> { out.writeByte(1); out.text(id.toString()) }
            }
            out.maybe(item.keyLabel)
            out.maybe(item.keyProperty)
            out.maybe(item.keyValue)
            out.maybe(item.rowProperties)
        }

        override fun read(input: DataInputStream): Node {
            val labels = List(input.readInt()) { input.text() }
            val text = input.text()
            val id: Any = if (input.readByte().toInt() == 0) input.readLong() else input.text()
            return Node(labels, text, id, input.maybe(), input.maybe(), input.maybe(), input.maybe())
        }
    }

    private object RelationshipCodec : ExternalSort.Codec<Relationship> {
        override fun write(item: Relationship, out: DataOutputStream) {
            out.writeInt(item.start)
            out.text(item.type)
            out.writeInt(item.end)
            out.text(item.text)
        }

        override fun read(input: DataInputStream): Relationship =
            Relationship(input.readInt(), input.text(), input.readInt(), input.text())
    }

    companion object {
        /** The nodes and relationships read at once. */
        internal const val PAGE = 1000

        /** The nodes or relationships of a transaction: APOC's `batchSize`. */
        internal const val BATCH = 1000

        /** The rows of an `UNWIND`: APOC's `unwindBatchSize`. */
        internal const val UNWIND = 100

        /** How much of the export, roughly in bytes, each sort keeps in memory before it spills to a file. */
        internal const val BUDGET = 64L shl 20

        /** The parameter that a page after the first is given the last id of the page before in. */
        private const val AFTER = "drivineExportAfter"

        /** Drivine's own nodes' labels, the schema marker's and the store's stamp's, and the label an import leaves. */
        private val OWN_LABELS = setOf("_DrivineSchema", "DrivineStore", "UNIQUE IMPORT LABEL")

        /** The name Neo4j makes for an index or a constraint made with none, as `constraint_43bf92ef`. */
        private val NEO4J_MADE = Regex("(constraint|index)_[0-9a-f]+")

        private const val IMPORT_LABEL = "`UNIQUE IMPORT LABEL`"
        private const val IMPORT_CONSTRAINT =
            "CREATE CONSTRAINT UNIQUE_IMPORT_NAME FOR (node:`UNIQUE IMPORT LABEL`) REQUIRE (node.`UNIQUE IMPORT ID`) IS UNIQUE;"
        private const val CLEANUP =
            "MATCH (n:`UNIQUE IMPORT LABEL`)  WITH n LIMIT 1000 REMOVE n:`UNIQUE IMPORT LABEL` REMOVE n.`UNIQUE IMPORT ID`;"
        private const val DROP_IMPORT_CONSTRAINT = "DROP CONSTRAINT UNIQUE_IMPORT_NAME;"

        /**
         * The schema part's range indexes, each on one property of a label, sorted, but for one on the label and property
         * of a uniqueness constraint in [constrained]. Where [perLabel], as on FalkorDB, a range item is the label's bundle
         * of its indexes, one on each property it lists, so each is written; elsewhere one on two properties or more is one
         * composite index, which the contract's "The schema" leaves out (#960).
         */
        internal fun rangeIndexes(
            items: List<RecordedItem>,
            constrained: Set<Pair<String, List<String>>>,
            perLabel: Boolean,
        ): List<String> = items.asSequence()
            .filter { it.info.kind == SchemaItemKind.RANGE_INDEX }
            .flatMap { item ->
                val properties = item.info.properties
                when {
                    perLabel -> properties.map { item.info.label to it }
                    properties.size == 1 -> listOf(item.info.label to properties.single())
                    else -> emptyList()
                }
            }
            .filter { (label, property) -> (label to listOf(property)) !in constrained }
            .map { (label, property) -> "CREATE RANGE INDEX FOR (n:${ExportText.name(label)}) ON (n.${ExportText.name(property)});" }
            .distinct().sorted().toList()

        /** A store's id, as the CLI compares and binds it: a whole number as a [Long], whatever its type, or a text. */
        internal fun storeId(value: Any?): Any = when (value) {
            is Long -> value
            is Int, is Short, is Byte, is BigInteger -> (value as Number).toLong()
            is BigDecimal -> value.longValueExact()
            is Number -> value.toLong()
            null -> throw IllegalStateException("the store gave no id")
            else -> value.toString()
        }

        /** Two store ids compared: whole numbers as numbers, texts as texts. */
        private fun compareIds(a: Any, b: Any): Int = when {
            a is Long && b is Long -> a.compareTo(b)
            else -> a.toString().compareTo(b.toString())
        }

        /** Two lists of labels compared name by name, a list before a longer one it begins. */
        private fun compareLabels(a: List<String>, b: List<String>): Int {
            for (i in 0 until minOf(a.size, b.size)) {
                val c = a[i].compareTo(b[i])
                if (c != 0) return c
            }
            return a.size.compareTo(b.size)
        }

        /** The contract's order of nodes: their labels, then their properties' text, then the store's ids. Texts by UTF-16 code units. */
        internal val NODE_ORDER: Comparator<Node> = Comparator { a, b ->
            compareLabels(a.labels, b.labels).takeIf { it != 0 } ?: a.text.compareTo(b.text).takeIf { it != 0 } ?: compareIds(a.id, b.id)
        }

        /** The contract's order of relationships: their start's place, their type, their end's place, their properties' text. */
        internal val RELATIONSHIP_ORDER: Comparator<Relationship> =
            compareBy<Relationship> { it.start }.thenBy { it.type }.thenBy { it.end }.thenBy { it.text }

        private fun DataOutputStream.text(text: String) {
            val bytes = text.toByteArray(Charsets.UTF_8)
            writeInt(bytes.size)
            write(bytes)
        }

        private fun DataInputStream.text(): String = String(ByteArray(readInt()).also { readFully(it) }, Charsets.UTF_8)

        private fun DataOutputStream.maybe(text: String?) {
            writeBoolean(text != null)
            if (text != null) text(text)
        }

        private fun DataInputStream.maybe(): String? = if (readBoolean()) text() else null
    }
}

/**
 * What the export writes of a name and a value, as the contract's "Its values" says, as APOC writes them: a name as it is
 * where it is a Java identifier with no `$`, else in backticks; a value as a Cypher literal.
 */
internal object ExportText {

    /** [name] as it is, or in backticks, each backtick in it doubled and nothing else changed. */
    fun name(name: String): String = if (identifier(name)) name else "`" + name.replace("`", "``") + "`"

    /**
     * Whether [name] is a Java identifier with no `$` in it, as Java 21's `SourceVersion.isIdentifier` reads one: a
     * keyword, as `class`, is one.
     */
    fun identifier(name: String): Boolean {
        if (name.isEmpty() || '$' in name) return false
        val first = name.codePointAt(0)
        if (!Character.isJavaIdentifierStart(first)) return false
        var i = Character.charCount(first)
        while (i < name.length) {
            val c = name.codePointAt(i)
            if (!Character.isJavaIdentifierPart(c)) return false
            i += Character.charCount(c)
        }
        return true
    }

    /** [properties] as one map, its keys sorted by their UTF-16 code units: `{born:1964, name:"Bob"}`. */
    fun properties(properties: Map<*, *>): String = StringBuilder().also { map(properties, it) }.toString()

    /** [value] as a Cypher literal. */
    fun value(value: Any?): String = StringBuilder().also { value(value, it) }.toString()

    fun value(value: Any?, out: StringBuilder) {
        when (value) {
            null -> out.append("null")
            is Boolean -> out.append(value)
            is Double -> out.append(value.toString())
            is Float -> out.append(value.toDouble().toString())
            is Long, is Int, is Short, is Byte, is BigInteger, is BigDecimal -> out.append(value.toString())
            is CharSequence -> string(value, out)
            is LocalDate -> out.append("date('").append(value).append("')")
            is LocalTime -> out.append("localtime('").append(time(value)).append("')")
            is OffsetTime -> out.append("time('").append(time(value.toLocalTime())).append(value.offset.id).append("')")
            is LocalDateTime -> out.append("localdatetime('").append(value.toLocalDate()).append('T').append(time(value.toLocalTime())).append("')")
            is OffsetDateTime -> out.append("datetime('").append(value.toLocalDate()).append('T').append(time(value.toLocalTime()))
                .append(value.offset.id).append("')")
            is ZonedDateTime -> out.append("datetime('").append(value.toLocalDate()).append('T').append(time(value.toLocalTime()))
                .append(value.offset.id).append(if (value.zone is ZoneOffset) "" else "[${value.zone.id}]").append("')")
            is TemporalAmount -> out.append("duration('").append(Durations.text(value)).append("')")
            is Map<*, *> -> map(value, out)
            is Iterable<*> -> list(value, out)
            is Array<*> -> list(value.asList(), out)
            else -> string(value.toString(), out)
        }
    }

    private fun list(items: Iterable<*>, out: StringBuilder) {
        out.append('[')
        items.forEachIndexed { i, item ->
            if (i > 0) out.append(", ")
            value(item, out)
        }
        out.append(']')
    }

    private fun map(map: Map<*, *>, out: StringBuilder) {
        out.append('{')
        map.entries.map { it.key.toString() to it.value }.sortedBy { it.first }.forEachIndexed { i, (key, item) ->
            if (i > 0) out.append(", ")
            out.append(name(key)).append(':')
            value(item, out)
        }
        out.append('}')
    }

    /** A text in `"…"`, with only `\`, `"`, a line feed, a carriage return and a tab escaped. */
    private fun string(text: CharSequence, out: StringBuilder) {
        out.append('"')
        for (c in text) {
            when (c) {
                '\\' -> out.append("\\\\")
                '"' -> out.append("\\\"")
                '\n' -> out.append("\\n")
                '\r' -> out.append("\\r")
                '\t' -> out.append("\\t")
                else -> out.append(c)
            }
        }
        out.append('"')
    }

    /** A time of day with its seconds, `00` too, and its fraction with as few digits as hold it. */
    internal fun time(time: LocalTime): String {
        val text = StringBuilder()
        fun two(n: Int) = text.append(if (n < 10) "0" else "").append(n)
        two(time.hour)
        text.append(':')
        two(time.minute)
        text.append(':')
        two(time.second)
        if (time.nano != 0) text.append('.').append(time.nano.toString().padStart(9, '0').trimEnd('0'))
        return text.toString()
    }
}

/**
 * Sorts more items than may fit in memory: up to a budget of them are kept, and the rest spilled to files in a directory
 * of its own in the temp directory, each sorted, which [sorted] merges. [weight] is an item's rough size in bytes. [close]
 * deletes the directory, a read left part way too; a run ended by a signal, as Ctrl-C, deletes it by
 * [Store.Scratch]'s shutdown hook.
 */
internal class ExternalSort<T>(
    private val order: Comparator<T>,
    private val codec: Codec<T>,
    private val budget: Long,
    private val weight: (T) -> Long,
) : AutoCloseable {

    /** How an item is written to a spill file and read back. */
    interface Codec<T> {
        fun write(item: T, out: DataOutputStream)
        fun read(input: DataInputStream): T
    }

    private val buffer = ArrayList<T>()
    private var buffered = 0L
    private val runs = ArrayList<Pair<Path, Int>>()
    private var sealed = false

    /** The directory of the spill files, made at the first spill. */
    private var scratch: Store.Scratch? = null

    /** The spill files open for a read, closed by [close] where the read was left part way. */
    private val open = ArrayList<DataInputStream>()

    /** The spill files made: for the tests. */
    internal val spilled: Int get() = runs.size

    /** The directory of the spill files, null before the first spill: for the tests. */
    internal val spillDir: Path? get() = scratch?.dir

    fun add(item: T) {
        check(!sealed) { "the sort has been read" }
        buffer += item
        buffered += weight(item)
        if (buffered >= budget) spill()
    }

    private fun spill() {
        buffer.sortWith(order)
        val dir = (scratch ?: Store.Scratch.create().also { scratch = it }).dir
        val file = Files.createTempFile(dir, "drivine-export-", ".sort")
        runs += file to buffer.size
        DataOutputStream(BufferedOutputStream(Files.newOutputStream(file))).use { out -> buffer.forEach { codec.write(it, out) } }
        buffer.clear()
        buffered = 0
    }

    /** The items, in order. It may be read again; once read, nothing more may be added. */
    fun sorted(): Sequence<T> {
        if (!sealed) {
            sealed = true
            if (runs.isEmpty()) buffer.sortWith(order) else if (buffer.isNotEmpty()) spill()
        }
        return if (runs.isEmpty()) buffer.asSequence() else merged()
    }

    /** The spill files merged, each read as it goes. */
    private fun merged(): Sequence<T> = sequence {
        val inputs = runs.map { (file, count) ->
            DataInputStream(BufferedInputStream(Files.newInputStream(file))).also { open += it } to IntArray(1) { count }
        }
        try {
            // Each run's next item, the run's index beside it, the least first.
            val heads = PriorityQueue<Pair<T, Int>>(Comparator { a, b -> order.compare(a.first, b.first).takeIf { it != 0 } ?: a.second.compareTo(b.second) })
            fun next(run: Int) {
                val (input, left) = inputs[run]
                if (left[0] > 0) {
                    left[0]--
                    heads += codec.read(input) to run
                }
            }
            inputs.indices.forEach(::next)
            while (heads.isNotEmpty()) {
                val (item, run) = heads.poll()
                yield(item)
                next(run)
            }
        } finally {
            // Only where the read gets to its end, or fails: a read left part way is closed by close.
            inputs.forEach { it.first.close() }
            open -= inputs.map { it.first }.toSet()
        }
    }

    override fun close() {
        open.forEach { runCatching { it.close() } }
        open.clear()
        scratch?.delete()
    }
}
