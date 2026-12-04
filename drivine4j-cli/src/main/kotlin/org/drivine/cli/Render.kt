package org.drivine.cli

import org.drivine.query.GraphNode
import org.drivine.query.GraphPath
import org.drivine.query.GraphRelationship
import java.math.BigDecimal
import java.math.BigInteger
import java.time.Duration
import java.time.temporal.TemporalAccessor
import java.time.temporal.ChronoUnit
import java.time.temporal.TemporalAmount

/** Prints a statement's [Result] in one of the contract's formats ("Output"). Every line ends in `\n`, on Windows too. */
fun interface Renderer {
    fun render(result: Result, out: Appendable)

    companion object {
        /**
         * [format]'s renderer for one run: `auto` is `table` where stdout is a [terminal], `plain` where it isn't. `table`
         * sizes and wraps as [table] says.
         */
        fun of(format: Format, terminal: Boolean = false, table: Table = Table()): Renderer = when (format) {
            Format.AUTO -> if (terminal) TableRenderer(table) else PlainRenderer
            Format.TABLE -> TableRenderer(table)
            Format.PLAIN -> PlainRenderer
            Format.JSON -> JsonRenderer
            // Of its own for each run, as it separates a run's results.
            Format.CSV -> CsvRenderer()
        }
    }
}

/**
 * `json`: one compact line per statement, `{"columns":[...],"rows":[[...],...]}`, with values written as the Cypher
 * spec's files write them, so a program reads a result as the spec's cases are read. A float keeps its fraction, as
 * Java's `Double.toString` writes it (`2.0`, `1.0E10`), where a JSON writer would make `2` of it, a whole number; NaN and
 * the infinities, which JSON has no number for, are `{"$float":"NaN"}` and the others. A whole number is written exactly,
 * past 2^53 too. A text is escaped only where JSON requires it. A node is `{"$t":"node","labels":[…],"properties":{…}}`,
 * a relationship `{"$t":"relationship","type":…,"properties":{…}}` and a path
 * `{"$t":"path","nodes":[…],"relationships":[…],"forward":[…]}`, where `forward[i]` says whether `relationships[i]` goes
 * from `nodes[i]` to `nodes[i + 1]`, all with no store's ids (liberation-data/drivine-cypher-spec#128). `$t` is the kind,
 * as the spec's typed output names it, so that a program tells a node from a map: a map of the user's own that has a
 * `$t` key is written inside one, `{"$t":"map","v":{…}}`, so it can't pass for a node.
 */
object JsonRenderer : Renderer {

    override fun render(result: Result, out: Appendable) {
        out.append("{\"columns\":")
        write(result.columns, out)
        out.append(",\"rows\":")
        write(result.rows, out)
        out.append("}\n")
    }

    fun write(value: Any?, out: Appendable) {
        when (value) {
            null -> out.append("null")
            is Boolean -> out.append(value.toString())
            is Double -> float(value, value.toString(), out)
            is Float -> float(value.toDouble(), value.toString(), out)
            is Long, is Int, is Short, is Byte, is BigInteger -> out.append(value.toString())
            is BigDecimal -> out.append(value.toString())
            is CharSequence -> string(value, out)
            is GraphNode -> tagged("node", listOf("labels" to value.labels, "properties" to value.properties), out)
            is GraphRelationship -> tagged("relationship", listOf("type" to value.type, "properties" to value.properties), out)
            is GraphPath -> tagged(
                "path", listOf("nodes" to value.nodes, "relationships" to value.relationships, "forward" to value.forward), out,
            )
            // Escaped by the keys as they are written, so that a key that isn't a String, but is written as $t, escapes it too.
            is Map<*, *> -> if (value.keys.any { it.toString() == TAG }) tagged("map", listOf("v" to Untagged(value)), out) else entries(value, out)
            is Untagged -> entries(value.map, out)
            is Iterable<*> -> {
                out.append('[')
                value.forEachIndexed { i, item ->
                    if (i > 0) out.append(',')
                    write(item, out)
                }
                out.append(']')
            }
            is Array<*> -> write(value.asList(), out)
            // A temporal value is its ISO 8601 text, which is what its toString is; a duration as Neo4j writes one.
            is TemporalAccessor -> string(value.toString(), out)
            is TemporalAmount -> string(Durations.text(value), out)
            else -> string(value.toString(), out)
        }
    }

    /** The key that names a value's kind, as the spec's typed output names it. */
    private const val TAG = "\$t"

    /** A map of the user's own that has a [TAG] key, written as it is inside the `{"$t":"map","v":…}` that holds it. */
    private class Untagged(val map: Map<*, *>)

    /** An object whose first key is [TAG], naming its [kind], then [entries]. */
    private fun tagged(kind: String, entries: List<Pair<String, Any?>>, out: Appendable) =
        entries(listOf(TAG to kind) + entries, out)

    /** An object of [map]'s entries, each key written as its text. */
    private fun entries(map: Map<*, *>, out: Appendable) = entries(map.entries.map { (k, v) -> k.toString() to v }, out)

    private fun entries(entries: List<Pair<String, Any?>>, out: Appendable) {
        out.append('{')
        entries.forEachIndexed { i, (key, item) ->
            if (i > 0) out.append(',')
            string(key, out)
            out.append(':')
            write(item, out)
        }
        out.append('}')
    }

    private fun float(value: Double, text: String, out: Appendable) {
        when {
            value.isNaN() -> out.append("{\"\$float\":\"NaN\"}")
            value == Double.POSITIVE_INFINITY -> out.append("{\"\$float\":\"Infinity\"}")
            value == Double.NEGATIVE_INFINITY -> out.append("{\"\$float\":\"-Infinity\"}")
            else -> out.append(text)
        }
    }

    /** [text] as a JSON string: `"`, `\` and the control characters escaped, the short forms where JSON has them. */
    fun string(text: CharSequence, out: Appendable) {
        out.append('"')
        for (c in text) {
            when (c) {
                '"' -> out.append("\\\"")
                '\\' -> out.append("\\\\")
                '\b' -> out.append("\\b")
                '\u000C' -> out.append("\\f")
                '\n' -> out.append("\\n")
                '\r' -> out.append("\\r")
                '\t' -> out.append("\\t")
                else -> if (c < ' ') out.append("\\u%04x".format(c.code)) else out.append(c)
            }
        }
        out.append('"')
    }
}

/**
 * `plain`: each result's columns, `, ` between them, then a line per row, with each value printed as cypher-shell
 * prints it, so what a script reads from cypher-shell it reads from drivine. A result with no rows prints nothing.
 */
object PlainRenderer : Renderer {

    override fun render(result: Result, out: Appendable) {
        if (result.rows.isEmpty()) return
        out.append(result.columns.joinToString(", ")).append('\n')
        result.rows.forEach { row ->
            row.forEachIndexed { i, value ->
                if (i > 0) out.append(", ")
                write(value, out)
            }
            out.append('\n')
        }
    }

    /**
     * [value] as cypher-shell prints it: `NULL`, `TRUE`, a float as `Double.toString` writes it, a text in `"…"` with only
     * its `"` escaped, `[1, "b"]`, `{k: 2}`, a node as `(:A:B {k: 2})`, a relationship as `[:R {k: 2}]`, a path as
     * `(:A)-[:R]->(:B)<-[:S]-(:C)`, along or against each relationship's direction, and a temporal value as its ISO 8601
     * text, unquoted. A node or a relationship with no properties prints none: `(:A)`, `[:R]`, and a node with no labels
     * prints its properties alone: `({k: 2})`. [quote] is a text's quote, `"` but where `:params` gives `'`: each it
     * holds is escaped.
     */
    fun write(value: Any?, out: Appendable, quote: Char = '"') {
        when (value) {
            null -> out.append("NULL")
            is Boolean -> out.append(if (value) "TRUE" else "FALSE")
            is CharSequence -> out.append(quote).append(value.toString().replace(quote.toString(), "\\$quote")).append(quote)
            is GraphNode -> {
                out.append('(')
                value.labels.forEach { out.append(':').append(it) }
                // As cypher-shell joins a node's labels and properties: a space between them only where it has both.
                if (value.labels.isNotEmpty()) properties(value.properties, out, quote) else if (value.properties.isNotEmpty()) map(value.properties, out, quote)
                out.append(')')
            }
            is GraphRelationship -> {
                out.append("[:").append(value.type)
                properties(value.properties, out, quote)
                out.append(']')
            }
            is GraphPath -> {
                write(value.nodes.first(), out, quote)
                value.relationships.forEachIndexed { i, relationship ->
                    out.append(if (value.forward[i]) "-" else "<-")
                    write(relationship, out, quote)
                    out.append(if (value.forward[i]) "->" else "-")
                    write(value.nodes[i + 1], out, quote)
                }
            }
            is Map<*, *> -> map(value, out, quote)
            is Iterable<*> -> {
                out.append('[')
                value.forEachIndexed { i, item ->
                    if (i > 0) out.append(", ")
                    write(item, out, quote)
                }
                out.append(']')
            }
            is Array<*> -> write(value.asList(), out, quote)
            // A duration as Neo4j writes one, which its driver's toString doesn't.
            is TemporalAmount -> out.append(Durations.text(value))
            // Double, Float, the whole numbers and a temporal value print as their toString does.
            else -> out.append(value.toString())
        }
    }

    private fun map(value: Map<*, *>, out: Appendable, quote: Char) {
        out.append('{')
        value.entries.forEachIndexed { i, (key, item) ->
            if (i > 0) out.append(", ")
            out.append(key.toString()).append(": ")
            write(item, out, quote)
        }
        out.append('}')
    }

    /** A node's or a relationship's [properties], after a space, as a map prints; nothing where it has none. */
    private fun properties(properties: Map<String, Any?>, out: Appendable, quote: Char) {
        if (properties.isEmpty()) return
        out.append(' ')
        map(properties, out, quote)
    }

    /**
     * The parameters as `:params` prints them: `{`, then each `name: value` on a line of its own, indented two spaces,
     * with `,` after each but the last, then `}`; a text in `'…'`. With none, `{}`.
     */
    fun parameters(parameters: Map<String, Any?>, out: Appendable) {
        if (parameters.isEmpty()) {
            out.append("{}\n")
            return
        }
        out.append("{\n")
        parameters.entries.forEachIndexed { i, (name, value) ->
            out.append("  ").append(name).append(": ")
            write(value, out, '\'')
            out.append(if (i < parameters.size - 1) ",\n" else "\n")
        }
        out.append("}\n")
    }
}

/** `--sample-rows` and `--wrap`: how `table` sizes its columns, and shows a value wider than its column. */
data class Table(
    /** The rows, from the first, whose values size the columns: 1 or more. */
    val sampleRows: Int = 1000,
    /** Whether a value wider than its column goes on lines of its own, or is cut and ends in `…`. */
    val wrap: Boolean = true,
)

/**
 * `table`: each result as cypher-shell's `verbose` prints it, as the contract's "`table`'s tables" says. A border as wide
 * as the header, the columns' names, a border, a row's lines, a border; each column as wide as its name and the values of
 * the first [Table.sampleRows] rows, and at least 1, a value as `plain` prints it, counted in code points and by its
 * widest line, a space each side. Where more rows came than were sampled, a column whose sampled values are all
 * numbers is at least [NUMBER_WIDTH] wide, as cypher-shell makes it. A value wider than its column, or one with a line
 * break, is shown as [Table.wrap] says: in pieces, each after the first on a line of its own, where its cell starts `\` in place of `|`, or as its first line, cut, then `…`.
 * Then an empty line, the count of rows (`1 row`, `3 rows`), the timing line, and the store's counts of what it wrote,
 * where it gave any. A result with no columns, as a write with no `RETURN`, prints no table: its count of rows, the timing
 * line and its counts.
 */
class TableRenderer(private val table: Table = Table()) : Renderer {

    override fun render(result: Result, out: Appendable) {
        if (result.columns.isNotEmpty()) {
            val cells = result.rows.map { row -> row.map { value -> StringBuilder().also { PlainRenderer.write(value, it) }.toString() } }
            val sampled = result.rows.size > table.sampleRows
            val widths = result.columns.indices.map { i ->
                val sample = result.rows.take(table.sampleRows)
                val width = maxOf(1, (listOf(result.columns[i]) + cells.take(table.sampleRows).map { it[i] }).maxOf { width(it) })
                if (sampled && sample.isNotEmpty() && sample.all { it[i] is Number }) maxOf(width, NUMBER_WIDTH) else width
            }
            val border = "+" + "-".repeat(widths.sum() + 3 * widths.size - 1) + "+"
            out.append(border).append('\n')
            lines(result.columns.map { listOf(it) }, widths, out)
            out.append(border).append('\n')
            cells.forEach { row -> lines(row.mapIndexed { i, cell -> pieces(cell, widths[i]) }, widths, out) }
            out.append(border).append('\n').append('\n')
        }
        out.append("${result.rows.size} ${if (result.rows.size == 1) "row" else "rows"}\n")
        out.append("ready to start consuming query after ${result.millis} ms, results consumed after another 0 ms\n")
        counts(result.counts)?.let { out.append(it).append('\n') }
    }

    /**
     * What a cell of [width] shows of [text], a line each: [text] itself where it fits on one line. Otherwise, with
     * [Table.wrap], its lines cut into pieces of [width], an empty line one empty piece; without, its first line cut to
     * [width] less one, then `…`.
     */
    private fun pieces(text: String, width: Int): List<String> {
        val lines = text.split('\n')
        if (lines.size == 1 && width(text) <= width) return lines
        if (!table.wrap) return listOf(lines.first().codePoints().limit((width - 1).toLong()).toArray().let { String(it, 0, it.size) } + "…")
        return lines.flatMap { line ->
            val points = line.codePoints().toArray()
            if (points.isEmpty()) listOf("") else points.toList().chunked(width) { String(it.toIntArray(), 0, it.size) }
        }
    }

    /** One row's lines: a cell's first piece after `|`, each further one after `\`, and a blank after `|` once it has none. */
    private fun lines(pieces: List<List<String>>, widths: List<Int>, out: Appendable) {
        val count = pieces.maxOf { it.size }
        for (line in 0 until count) {
            pieces.forEachIndexed { i, cell ->
                val piece = cell.getOrNull(line)
                out.append(if (line > 0 && piece != null) "\\ " else "| ")
                val text = piece.orEmpty()
                out.append(text).append(" ".repeat(widths[i] - width(text))).append(' ')
            }
            out.append("|\n")
        }
    }

    companion object {
        /** The least width of a column of numbers when more rows came than were sampled: as cypher-shell gives it. */
        const val NUMBER_WIDTH = 19

        /** [text]'s width: its widest line's, in code points, so `é` is one wide, as cypher-shell counts it. */
        internal fun width(text: String): Int = text.split('\n').maxOf { it.codePointCount(0, it.length) }

        /**
         * [counts] as cypher-shell prints them, as `Created 1 node, deleted 1 node, added 1 label`: each that isn't 0, in the
         * contract's order, the first word capitalised; null where there are none.
         */
        internal fun counts(counts: Map<String, Int>): String? {
            val words = WORDS.mapNotNull { (name, word) ->
                counts[name]?.takeIf { it != 0 }?.let { n -> "${word.first} $n ${if (n == 1) word.second else word.third}" }
            }
            return if (words.isEmpty()) null else words.joinToString(", ").replaceFirstChar { it.uppercase() }
        }

        /** Each count's verb and noun, one and many, as cypher-shell words them, in the order it prints them. */
        private val WORDS = mapOf(
            "nodesCreated" to Triple("created", "node", "nodes"),
            "nodesDeleted" to Triple("deleted", "node", "nodes"),
            "relationshipsCreated" to Triple("created", "relationship", "relationships"),
            "relationshipsDeleted" to Triple("deleted", "relationship", "relationships"),
            "propertiesSet" to Triple("set", "property", "properties"),
            "labelsAdded" to Triple("added", "label", "labels"),
            "labelsRemoved" to Triple("removed", "label", "labels"),
            "indexesAdded" to Triple("added", "index", "indexes"),
            "indexesRemoved" to Triple("removed", "index", "indexes"),
            "constraintsAdded" to Triple("added", "constraint", "constraints"),
            "constraintsRemoved" to Triple("removed", "constraint", "constraints"),
        )
    }
}

/**
 * `csv`: each result as RFC 4180 CSV, a header row, then a row each, lines ending in `\n`. A text and a temporal value are
 * their own characters, null an empty field, and any other value its compact JSON, as `json` writes it. A field is in
 * `"…"`, its `"` doubled, only where it holds a `,`, a `"` or a line break. One empty line comes between results; a result
 * with no columns, as a write with no `RETURN`, prints nothing, not even that. One of its own for each run, as the empty
 * line between results is the run's.
 */
class CsvRenderer : Renderer {

    private var printed = false

    override fun render(result: Result, out: Appendable) {
        if (result.columns.isEmpty()) return
        if (printed) out.append('\n')
        printed = true
        out.append(result.columns.joinToString(",", transform = ::field)).append('\n')
        result.rows.forEach { row -> out.append(row.joinToString(",") { field(text(it)) }).append('\n') }
    }

    private fun text(value: Any?): String = when (value) {
        null -> ""
        is CharSequence -> value.toString()
        is TemporalAccessor -> value.toString()
        is TemporalAmount -> Durations.text(value)
        else -> StringBuilder().also { JsonRenderer.write(value, it) }.toString()
    }

    private fun field(text: String): String =
        if (text.any { it == ',' || it == '"' || it == '\n' || it == '\r' }) "\"" + text.replace("\"", "\"\"") + "\"" else text
}

/**
 * A duration's text as Neo4j writes it, and so cypher-shell prints it, where its driver's `IsoDuration.toString` writes
 * months, days and seconds whole (`P14M3DT14706.7S`). Months are years and months, days are days, and seconds are hours,
 * minutes and seconds with up to nine places of fraction, trailing zeros left out; each part has its own sign, a part that
 * is zero is left out, and a duration of none is `PT0S`. So `P14M` is `P1Y2M`, `P2W` is `P14D`, `PT36H` stays `PT36H`,
 * `-P1Y` is `P-1Y` and `PT-1.5S` stays `PT-1.5S`, as cypher-shell 2026.10.1 was recorded printing them.
 */
internal object Durations {
    /**
     * [duration] as a driver gives one, the Neo4j driver's `IsoDuration`, which the CLI doesn't compile against: its
     * months, days, seconds and nanoseconds, the units it has, read through [TemporalAmount]. An amount in any other unit
     * prints as its own `toString`, which drops none of it.
     */
    fun text(duration: TemporalAmount): String {
        if (duration.units.any { it !in UNITS }) return duration.toString()
        fun unit(unit: ChronoUnit) = if (unit in duration.units) duration.get(unit) else 0L
        val nanos = unit(ChronoUnit.NANOS)
        // java.time's Duration keeps its nanoseconds' seconds in SECONDS, as IsoDuration does; a Period has no time.
        return text(unit(ChronoUnit.MONTHS) + unit(ChronoUnit.YEARS) * 12, unit(ChronoUnit.DAYS), unit(ChronoUnit.SECONDS), nanos.toInt())
    }

    fun text(months: Long, days: Long, seconds: Long, nanos: Int): String {
        if (months == 0L && days == 0L && seconds == 0L && nanos == 0) return "PT0S"
        val text = StringBuilder("P")
        (months / 12).takeIf { it != 0L }?.let { text.append(it).append('Y') }
        (months % 12).takeIf { it != 0L }?.let { text.append(it).append('M') }
        if (days != 0L) text.append(days).append('D')
        // java.time's Duration writes the time as Neo4j does: hours, minutes and seconds, each with its own sign (PT-1.5S).
        if (seconds != 0L || nanos != 0) text.append(Duration.ofSeconds(seconds, nanos.toLong()).toString().substring(1))
        return text.toString()
    }

    private val UNITS = setOf(ChronoUnit.YEARS, ChronoUnit.MONTHS, ChronoUnit.DAYS, ChronoUnit.SECONDS, ChronoUnit.NANOS)
}
