package org.drivine.mapper

import org.drivine.cypher.sql.ColumnKind
import org.drivine.cypher.sql.ResultColumn
import org.drivine.cypher.sql.Temporal
import org.drivine.cypher.store.ValueLayout
import org.drivine.query.GraphNode
import org.drivine.query.GraphRelationship
import org.drivine.query.QueryResult
import java.math.BigDecimal
import java.math.RoundingMode

/**
 * The rows of a Cypher statement compiled typed for a SQL store, as [QueryResult] gives them. The compiler gives a row as
 * one value, a list of the columns' values where there are several, and names the columns and their kinds itself
 * ([ResultColumn]). In a column of a node, a relationship or a list of them ([ColumnKind.tagged]), each is tagged
 * `{"$t": "node", "labels": […], "properties": {…}}` or `{"$t": "relationship", "type": …, "properties": {…}}`, and read
 * here as a [GraphNode] or a [GraphRelationship]. The rows are read raw, each value as the store holds it, and read here
 * with the module's typed read ([ValueLayout.readValue]): a temporal value, which the store holds as its tag, is the
 * temporal value it is, as a graph engine's driver gives it ([temporal]), not its text (drivine-cypher-spec#483); and a map
 * with a `$t` key of its own is a map. Every other value is as `query` reads it.
 */
internal object JdbcTypedValues {

    /** The result of a statement whose columns are [columns] and whose rows' values, as JDBC reads them, are [values]. */
    fun result(columns: List<ResultColumn>, values: List<Any?>): QueryResult {
        // A statement that returns nothing names no column, and gives no row of its own.
        if (columns.isEmpty()) return QueryResult(emptyList(), emptyList())
        val rows = values.map { value ->
            val items = if (columns.size == 1) listOf(value) else value as List<*>
            check(items.size == columns.size) { "A compiled row holds ${items.size} values for ${columns.size} columns." }
            columns.zip(items).map { (column, item) -> if (column.kind.tagged) tagged(item) else value(item) }
        }
        return QueryResult(columns.map { it.name }, rows)
    }

    /** [value], a node, a relationship or a list of them as the compiler tags them, or null. */
    private fun tagged(value: Any?): Any? = when (value) {
        null -> null
        is List<*> -> value.map(::tagged)
        is Map<*, *> -> when (value[TAG]) {
            "node" -> GraphNode((value["labels"] as List<*>).map { it as String }, properties(value))
            "relationship" -> GraphRelationship(value["type"] as String, properties(value))
            else -> throw IllegalStateException("A compiled node or relationship is tagged ${value[TAG]}.")
        }
        else -> throw IllegalStateException("A compiled node or relationship is a ${value::class.simpleName}.")
    }

    @Suppress("UNCHECKED_CAST")
    private fun properties(tagged: Map<*, *>): Map<String, Any?> =
        (tagged["properties"] as Map<*, *>?).orEmpty().entries.associate { (key, item) -> ValueLayout.unescape(key as String) to value(item) }

    /** [raw], a value as the store holds it, read typed: see [typedValue]. */
    private fun value(raw: Any?): Any? = typedValue(ValueLayout.readValue(raw, typed = true))

    /** [value], as the module's typed read gives it, with each temporal tag the temporal value it is, and each map tag its map. */
    private fun typedValue(value: Any?): Any? = when (value) {
        is List<*> -> value.map(::typedValue)
        is Map<*, *> -> {
            val kind = (value[TAG] as? String)?.let { if (it == MAP) null else ValueLayout.kindOf(it) }
            val text = value[TEXT]
            when {
                value[TAG] == MAP && value.size == 2 && text is Map<*, *> -> text.entries.associate { (key, item) -> key to typedValue(item) }
                kind != null && text is String -> temporal(kind, text)
                else -> value.entries.associate { (key, item) -> key to typedValue(item) }
            }
        }
        else -> value
    }

    private const val MAP = "map"
    private const val TEXT = "v"

    private const val TAG = "\$t"

    /**
     * The temporal value of [kind] whose canonical text is [text], as the Neo4j driver gives one: a `LocalDate`, a
     * `LocalTime`, an `OffsetTime`, a `LocalDateTime`, a `ZonedDateTime`, and for a duration the driver's `IsoDuration`.
     */
    internal fun temporal(kind: Temporal, text: String): Any = when (kind) {
        Temporal.DATE -> java.time.LocalDate.parse(text)
        Temporal.LOCAL_TIME -> java.time.LocalTime.parse(text)
        Temporal.TIME -> java.time.OffsetTime.parse(text)
        Temporal.LOCAL_DATE_TIME -> java.time.LocalDateTime.parse(text)
        Temporal.DATE_TIME -> java.time.ZonedDateTime.parse(text)
        Temporal.DURATION -> duration(text)
    }

    /**
     * A duration's canonical text, as `P1Y2M3DT4H5M6.7S`, as the driver's `IsoDuration` of its months, days, seconds and
     * nanoseconds. A store can hold a duration's text with its seconds past nanoseconds (`PT0.0000000001S`), written before
     * the compiler refused one (drivine-cypher-spec#491), which the driver's can't: they are cut to nanoseconds, toward
     * zero, as the compiler's own arithmetic cuts them. Its months and days are a `long` each, as the driver's are, not a
     * `java.time.Period`'s `int`: `P3000000000D` is a duration too.
     */
    private fun duration(text: String): Any {
        val groups = Temporal.DURATION.regex.matchEntire(text)?.groupValues ?: throw IllegalStateException("'$text' is no duration.")
        fun part(group: Int) = groups[group].takeIf { it.isNotEmpty() }?.let(::BigDecimal) ?: BigDecimal.ZERO
        val sign = if (groups[1] == "-") BigDecimal.ONE.negate() else BigDecimal.ONE
        val months = sign * (part(3) * BigDecimal(12) + part(5))
        val days = sign * (part(7) * BigDecimal(7) + part(9))
        val seconds = (sign * (part(12) * BigDecimal(3600) + part(14) * BigDecimal(60) + part(16))).setScale(9, RoundingMode.DOWN)
        val whole = seconds.setScale(0, RoundingMode.FLOOR)
        return org.neo4j.driver.Values.isoDuration(
            months.longValueExact(), days.longValueExact(), whole.longValueExact(), (seconds - whole).movePointRight(9).intValueExact(),
        ).asIsoDuration()
    }
}
