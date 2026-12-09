package org.drivine.cypher

import org.drivine.cypher.json.CypherJson
import org.drivine.cypher.sql.SqliteCypherCompiler
import org.drivine.cypher.sql.Temporal
import org.drivine.cypher.sql.TemporalArithmeticFunction
import org.drivine.cypher.sql.Temporals
import org.drivine.cypher.store.ValueLayout
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import java.sql.Connection
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * drivine4j#418: SQLite's host function of temporal arithmetic, `drivine_temporal_arithmetic`, gives what the compiler's inline
 * SQLite SQL gives for the same operator and values, byte for byte, the inline SQL run on SQLite with the module's host functions
 * registered as drivine4j registers them. The inline builder is what it is checked against: each case is a pair of kinds and
 * values, generated over the edges a calendar has (a month's end, a leap day, a year BC, an offset, a fraction of a second, a
 * negative duration, a fraction of a month). A duration scaled by a number the statement knows is the host function's on SQLite
 * too, as its SQL worked it out in doubles (#262): those cases check the SQL calls it as a value read from the store does.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class TemporalArithmeticHostTest {

    private val connection: Connection = SqliteHost.connection()

    @AfterAll
    fun close() = connection.close()

    private val moments = mapOf(
        Temporal.DATE to listOf("2024-01-31", "2024-02-29", "2023-03-31", "-0044-03-15", "0001-01-01", "9999-12-01", "2024-12-31"),
        Temporal.LOCAL_TIME to listOf("23:30:00", "00:15:00.25", "12:00:00.000001", "00:00:00", "23:59:59.999999"),
        Temporal.TIME to listOf("10:00:00+02:00", "23:30:00Z", "00:00:00.5-05:30", "12:00:00+14:00"),
        Temporal.LOCAL_DATE_TIME to listOf("2024-01-31T23:59:59.5", "2024-02-29T12:00:00", "-0044-03-15T10:30:00", "1999-12-31T23:59:59.999999"),
        Temporal.DATE_TIME to listOf("2024-01-31T10:00:00Z", "2024-03-30T12:00:00+01:00", "1999-12-31T23:59:59.123456+05:30", "2024-02-29T00:00:00-12:00"),
    )

    private val durations = listOf(
        "P1M", "P1Y", "-P1M2DT3H", "P1M2DT3H", "-P2M1DT30M", "PT45M", "PT14H", "PT25H", "PT1S", "PT0.5S", "-PT0.000001S", "P1W", "P1DT2H",
        "PT30M0.5S", "P1Y2M3DT4H5M6.789S", "-P1Y2M3W4DT5H6M7.5S", "PT0S", "P0.5M", "P1.5D", "PT24H", "-PT24H",
        "PT-1.5S", "-PT1M0.5S", "-PT25H0.5S", "P1.5M", "-P0.5M", "PT1.5H", "PT0.9999999999S", "PT0.0000000001S",
    )

    /**
     * Durations that move a moment past the years SQLite's text writes, which fails by name, where a time of day, which writes
     * no year, takes them (#263). Summed too: a sum of durations is the host function's on SQLite (#275).
     */
    private val long = listOf("P10000Y", "-P10000Y", "PT87660000H")

    private val numbers = listOf("2", "3", "-1", "0.5", "1.5", "2.5", "-7", "10", "1e3", "2.5E-1")

    @Test
    fun `the host function gives what the inline SQL gives, for each operator and pair of kinds`() {
        val cases = mutableListOf<Triple<String, String, String>>()
        moments.forEach { (kind, texts) ->
            texts.forEach { text -> (durations + long).forEach { d ->
                cases += Triple("+", literal(kind, text), literal(Temporal.DURATION, d))
                cases += Triple("+", literal(Temporal.DURATION, d), literal(kind, text))
                cases += Triple("-", literal(kind, text), literal(Temporal.DURATION, d))
            } }
        }
        (durations + long).forEach { a -> (durations + long).forEach { b ->
            cases += Triple("+", literal(Temporal.DURATION, a), literal(Temporal.DURATION, b))
            cases += Triple("-", literal(Temporal.DURATION, a), literal(Temporal.DURATION, b))
        } }
        durations.forEach { d -> numbers.forEach { k ->
            cases += Triple("*", literal(Temporal.DURATION, d), k)
            cases += Triple("*", k, literal(Temporal.DURATION, d))
            cases += Triple("/", literal(Temporal.DURATION, d), k)
        } }
        val differ = cases.mapNotNull { (op, x, y) ->
            val inline = inline("$x $op $y")
            val host = host(op, x, y)
            if (inline == host) null else "$x $op $y: inline $inline, host $host"
        }
        assertTrue(differ.isEmpty(), "${differ.size} of ${cases.size} differ, such as:\n${differ.take(25).joinToString("\n")}")
        assertTrue(cases.size > 2000, "${cases.size}")
    }

    @Test
    fun `a nanosecond past the microsecond is worked out alike on both (drivine-cypher-spec#246)`() {
        val past = mapOf(
            Temporal.LOCAL_TIME to "12:00:00.000000001", Temporal.TIME to "12:00:00.123456789+02:00",
            Temporal.LOCAL_DATE_TIME to "2024-01-01T00:00:00.1234567", Temporal.DATE_TIME to "2024-01-01T00:00:00.000000001Z",
        )
        val differ = mutableListOf<String>()
        fun check(op: String, x: String, y: String, fails: Boolean) {
            val (inline, host) = inline("$x $op $y") to host(op, x, y)
            if (inline != host || (inline == "fails") != fails) differ += "$x $op $y: inline $inline, host $host"
        }
        past.forEach { (kind, text) -> listOf("PT1S", "P1D", "PT0.000001S").forEach { d ->
            check("+", literal(kind, text), literal(Temporal.DURATION, d), fails = false)
            check("-", literal(kind, text), literal(Temporal.DURATION, d), fails = false)
        } }
        moments.forEach { (kind, texts) -> listOf("PT0.000000001S", "-PT1.0000001S").forEach { d ->
            check("+", literal(kind, texts.first()), literal(Temporal.DURATION, d), fails = false)
            check("+", literal(Temporal.DURATION, d), literal(kind, texts.first()), fails = false)
        } }
        assertTrue(differ.isEmpty(), differ.joinToString("\n"))
    }

    @Test
    fun `null gives null, and a pair Cypher has no arithmetic of fails by name`() {
        assertEquals(null, call("+", tag(Temporal.DURATION, "P1D"), null))
        assertEquals(null, call("-", "null", tag(Temporal.DURATION, "P1D")))
        listOf(
            Triple("+", tag(Temporal.DATE, "2024-01-01"), tag(Temporal.DATE, "2024-01-01")),
            Triple("-", tag(Temporal.DURATION, "P1D"), tag(Temporal.DATE, "2024-01-01")),
            Triple("/", "2", tag(Temporal.DURATION, "P1D")),
            Triple("*", tag(Temporal.DURATION, "P1D"), tag(Temporal.DURATION, "P1D")),
        ).forEach { (op, x, y) ->
            val failure = runCatching { call(op, x, y) }.exceptionOrNull()
            assertTrue(failure?.message?.contains(TemporalArithmeticFunction.UNDEFINED) == true, "$op: $failure")
        }
        // A moment moved past the years SQLite's text writes fails by name, as the inline SQL does (#263).
        val late = runCatching { call("+", tag(Temporal.DATE, "9999-12-31"), tag(Temporal.DURATION, "P1D")) }.exceptionOrNull()
        assertTrue(late?.message?.contains(Temporals.LONG_YEAR) == true, "$late")
    }

    @Test
    fun `a number given as a SQL integer or float is the number its JSON text is, and an empty text is no value`() {
        val month = tag(Temporal.DURATION, "P1M")
        listOf<Pair<Any, String>>(3L to "3", 1.5 to "1.5", 1e-7 to "1e-7", 1e10 to "1e10", -7L to "-7").forEach { (number, json) ->
            listOf("*", "/").forEach { op ->
                assertEquals(call(op, month, json), call(op, month, number), "$op $number")
            }
            assertEquals(call("*", json, month), call("*", number, month), "$number *")
        }
        assertEquals("{\"\$t\":\"duration\",\"v\":\"P3M\"}", call("*", month, 3L))
        assertEquals(null, call("+", month, ""))
        assertEquals(null, call("*", " ", month))
    }

    @Test
    fun `a duration the statement scales by the host function gives null where the duration or the number is null (#262)`() {
        listOf("duration(null) * 2", "2 * duration(null)", "duration(null) / 2.5", "duration('P1D') * null", "duration('P1D') / null").forEach {
            assertEquals("null", inline(it), it)
        }
        assertEquals("null", inline("duration(\$d) / 2.5", mapOf("d" to null)))
        assertEquals(inline("duration('P1Y') / 2.5"), inline("duration('P1Y') / \$k", mapOf("k" to 2.5)))
    }

    @Test
    fun `a sum of durations the statement gives by the host function gives null where either is null, and feeds what reads it (#275)`() {
        listOf("duration(null) + duration('P1D')", "duration('P1D') - duration(null)", "duration(\$d) + duration('P1D')").forEach {
            assertEquals("null", inline(it, mapOf("d" to null)), it)
        }
        assertEquals(inline("'PT87660000H0.000000001S'"), inline("toString(duration(\$d) + duration('PT0.000000001S'))", mapOf("d" to "PT87660000H")))
        assertEquals("12", inline("(duration('P1D') + duration('PT12H')).hours"))
        assertEquals(inline("'2024-01-02'"), inline("toString(date('2024-01-01') + (duration('PT20H') + duration('PT4H')))"))
    }

    @Test
    fun `a duration the statement divides by zero fails in Neo4j's words and one scaled by an infinity fails by name (#262)`() {
        listOf("duration('P1D') / 0", "duration('P1D') / 0.0").forEach { assertEquals("fails: / by zero", inline(it, failure = true), it) }
        assertEquals("fails: / by zero", inline("duration('P1D') / \$k", mapOf("k" to 0L), failure = true))
        listOf("duration('P1D') * toFloat('Infinity')", "duration('P1D') / toFloat('-Infinity')").forEach {
            val failed = inline(it, failure = true)
            assertTrue(TemporalArithmeticFunction.UNDEFINED in failed && "Infinity" in failed, "$it: $failed")
        }
    }

    @Test
    fun `a duration's fields of its seconds are worked out in whole numbers, not doubles, written or given (#278)`() {
        // java.time's Duration holds a duration's time as Cypher does: whole seconds, floored, and nanoseconds from 0 up to a
        // second. The larger units are of the whole seconds, counted toward zero, as Java's / counts.
        val texts = listOf(
            "PT87659999H59M59.999999999S", "-PT87659999H59M59.999999999S", "PT-1.5S", "-PT0.000001S", "PT0.5S", "PT1S", "PT0S",
            "-PT25H0.5S", "-PT1M0.5S", "PT30M0.5S", "PT2562047H47M16.854775807S",
        )
        // And a fraction of an hour, a month or a day, which goes to the parts below it, beside a long time.
        // A fraction of an hour or a minute leaves a fraction of a second, which a text given keeps as the compiler's does.
        for (text in listOf("PT1.5H", "P0.5M", "P1.5D", "-P0.5M", "P1.5MT87659999H59M59.999999999S", "-P1.5DT0.000000001S",
            "PT0.0001H", "PT0.01M", "-PT0.0001H", "PT1.0000001H", "PT0.0001H-1S", "PT-0.01M0.5S")) {
            assertEquals(inline("toString(duration('$text'))"), inline("toString(duration(\$d))", mapOf("d" to text)), "$text given")
            for (field in listOf("seconds", "milliseconds", "nanoseconds", "secondsOfMinute", "nanosecondsOfSecond")) {
                assertEquals(inline("duration('$text').$field"), inline("duration(\$d).$field", mapOf("d" to text)), "$text.$field given")
            }
        }
        for (text in texts) {
            // Its text given is the text the compiler writes of it written: the canonical text, worked out as it compiles.
            assertEquals(inline("toString(duration('$text'))"), inline("toString(duration(\$d))", mapOf("d" to text)), "$text given")
            val d = java.time.Duration.parse(text)
            val (s, n) = d.seconds to d.nano.toLong()
            val want = mapOf(
                "hours" to s / 3600, "minutes" to s / 60, "seconds" to s, "minutesOfHour" to s / 60 - s / 3600 * 60, "secondsOfMinute" to s - s / 60 * 60,
                "milliseconds" to s * 1000 + n / 1000000, "microseconds" to s * 1000000 + n / 1000,
                "nanoseconds" to runCatching { Math.addExact(Math.multiplyExact(s, 1000000000L), n) }.getOrNull(),
                "millisecondsOfSecond" to n / 1000000, "microsecondsOfSecond" to n / 1000, "nanosecondsOfSecond" to n,
            )
            for ((field, value) in want) {
                // Past a long, Neo4j fails to give the nanoseconds, so they aren't pinned.
                if (value == null) continue
                assertEquals(value.toString(), inline("duration('$text').$field"), "$text.$field written")
                assertEquals(value.toString(), inline("duration(\$d).$field", mapOf("d" to text)), "$text.$field given")
            }
        }
    }

    /** The Cypher literal of [text] of [kind]. */
    private fun literal(kind: Temporal, text: String) = "${kind.function}('$text')"

    /** The tag, as JSON text, of [text] of [kind], as the store holds one. */
    private fun tag(kind: Temporal, text: String) = CypherJson.writeValueAsString(ValueLayout.tag(kind, Temporals.canonical(text, kind)!!))

    /** A side, written as a Cypher literal or a number, as the store holds it: a tag, or the number's JSON. */
    private fun stored(side: String): String {
        val kind = Temporal.entries.firstOrNull { side.startsWith(it.function + "('") } ?: return side
        return tag(kind, side.removePrefix(kind.function + "('").removeSuffix("')"))
    }

    /** What the inline SQL the compiler writes for [expression] gives on SQLite: its value as JSON text, or its failure, with its message where [failure]. */
    private fun inline(expression: String, parameters: Map<String, Any?> = emptyMap(), failure: Boolean = false): String = runCatching {
        val compiled = SqliteCypherCompiler("g").compile("RETURN $expression AS r", parameters)
        val sql = compiled.parameters.entries.sortedByDescending { it.key.length }.fold(compiled.sql) { text, (name, value) ->
            text.replace("\$$name", if (value == null) "NULL" else if (value is Number) value.toString() else "'" + value.toString().replace("'", "''") + "'")
        }
        connection.createStatement().use { s -> s.executeQuery(sql).use { r -> r.next(); r.getString(1) } }
    }.fold({ value -> normal(value) }, { if (failure) "fails: " + it.message?.substringAfter("(")?.removeSuffix(")") else "fails" })

    /** What the host function gives for [op] of the sides [x] and [y]: its tag as JSON text, or its failure. */
    private fun host(op: String, x: String, y: String): String = runCatching { call(op, stored(x), stored(y)) }.fold({ normal(it) }, { "fails" })

    /** The host function of [op], [x] and [y], each a text, a SQL number ([Long] or [Double]), or null. */
    private fun call(op: String, x: Any?, y: Any?): String? =
        connection.prepareStatement("SELECT ${TemporalArithmeticFunction.HOST}(?, ?, ?)").use { s ->
            s.setString(1, op); s.setObject(2, x); s.setObject(3, y)
            s.executeQuery().use { r -> r.next(); r.getString(1) }
        }

    /** [json], a value or a tag, written alike whichever wrote it: a map's keys in order, as the two write them in their own. */
    private fun normal(json: String?): String = if (json == null) "null" else sorted(CypherJson.readTree(json)).toString()

    private fun sorted(node: org.drivine.cypher.json.JsonNode): Any? = when (node) {
        is org.drivine.cypher.json.ObjectNode -> node.fieldNames().asSequence().toList().sorted().associateWith { sorted(node[it]!!) }.toSortedMap()
        is org.drivine.cypher.json.ArrayNode -> node.map { sorted(it) }
        else -> CypherJson.writeValueAsString(node)
    }
}
