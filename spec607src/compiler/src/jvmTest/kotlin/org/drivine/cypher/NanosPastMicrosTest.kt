package org.drivine.cypher

import org.drivine.cypher.json.TemporalValue
import org.drivine.cypher.sql.OracleCypherCompiler
import org.drivine.cypher.sql.PostgresCypherCompiler
import org.drivine.cypher.sql.SqliteCypherCompiler
import org.drivine.cypher.sql.Temporal
import org.drivine.cypher.sql.Temporals
import org.junit.jupiter.api.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * drivine-cypher-spec#246: a value with a nanosecond past the microsecond is worked out through a store's timestamp of its text
 * cut to the microsecond, and the nanoseconds past it beside it: moved, measured, made over and moved to a zone, and its epoch
 * read. What the stores give is the spec's, in `temporal.yaml` ("A nanosecond past the microsecond"): this is each edge, run on
 * SQLite with each value written in the statement, given as a parameter of a kind the statement knows, and read off a list,
 * of a kind it doesn't, so the inline SQL, the SQL that reads a text as the statement runs, and the host function each give
 * Neo4j's answer; and no SQL store is given a refusal.
 */
class NanosPastMicrosTest {

    /** What [cypher] gives on SQLite in memory: its first row's value, or `fails: <message>`. */
    private fun sqlite(cypher: String, parameters: Map<String, Any?> = emptyMap()): String = SqliteHost.connection().use { c ->
        runCatching {
            val compiled = SqliteCypherCompiler("g").compile(cypher, parameters)
            val sql = compiled.parameters.entries.sortedByDescending { it.key.length }.fold(compiled.sql) { text, (name, value) ->
                text.replace("\$$name", if (value == null) "NULL" else if (value is Number) value.toString() else "'" + value.toString().replace("'", "''") + "'")
            }
            c.createStatement().use { s -> s.executeQuery(sql).use { r -> r.next(); r.getString(1)?.removeSurrounding("\"") ?: "null" } }
        }.getOrElse { e -> "fails: ${e.message}" }
    }

    private fun value(text: String): TemporalValue = TemporalValue(
        when {
            text.startsWith("P") || text.startsWith("-P") -> Temporal.DURATION
            'T' !in text -> if (':' in text) (if (text.endsWith("Z") || Regex("[+-][0-9]{2}:[0-9]{2}$").containsMatchIn(text)) Temporal.TIME else Temporal.LOCAL_TIME) else Temporal.DATE
            text.endsWith("Z") || Regex("[+-][0-9]{2}:[0-9]{2}$").containsMatchIn(text) -> Temporal.DATE_TIME
            else -> Temporal.LOCAL_DATE_TIME
        },
        text,
    )

    private fun function(value: TemporalValue) = value.kind.function.let { if (value.kind == Temporal.DURATION) "duration" else it }

    /**
     * Each of [cases], `expression` of `a` and `b` to what Neo4j gives, run with `a` and `b` written in the statement, given as
     * parameters, and read off a list: the cases that give otherwise, each named.
     */
    private fun differ(cases: List<Triple<String, Pair<String, String>, String>>): List<String> = cases.flatMap { (expression, sides, expected) ->
        val (a, b) = value(sides.first) to value(sides.second)
        val written = expression.replace("{a}", "${function(a)}('${a.text}')").replace("{b}", "${function(b)}('${b.text}')")
        val given = mapOf("a" to a, "b" to b)
        listOf(
            "written" to sqlite("RETURN toString($written) AS r"),
            "given" to sqlite("RETURN toString(${expression.replace("{a}", "\$a").replace("{b}", "\$b")}) AS r", given),
            "open" to sqlite("UNWIND [\$a, \$b] AS x WITH collect(x) AS l RETURN toString(${expression.replace("{a}", "l[0]").replace("{b}", "l[1]")}) AS r", given),
        ).filter { it.second != expected }.map { (how, got) -> "$expression of ${sides.first}, ${sides.second}, $how: $got, not $expected" }
    }

    @Test
    fun `a moment moved by a duration carries and borrows a microsecond, of either sign style`() {
        val cases = listOf(
            Triple("{a} + {b}", "2024-01-01T00:00:00.000000999" to "PT0.000000001S", "2024-01-01T00:00:00.000001"),
            Triple("{a} - {b}", "2024-01-01T00:00" to "PT0.000000001S", "2023-12-31T23:59:59.999999999"),
            Triple("{a} - {b}", "2024-01-01T00:00:00.000000001" to "PT0.000000001S", "2024-01-01T00:00:00"),
            Triple("{a} + {b}", "2024-01-01T00:00:00.5" to "-PT0.500000001S", "2023-12-31T23:59:59.999999999"),
            Triple("{a} + {b}", "2024-01-01T00:00:00.5" to "PT-0.500000001S", "2023-12-31T23:59:59.999999999"),
            Triple("{a} - {b}", "2024-01-01T00:00:00.5" to "-PT0.500000001S", "2024-01-01T00:00:01.000000001"),
            Triple("{a} - {b}", "2024-01-01T00:00:00.5" to "PT-0.500000001S", "2024-01-01T00:00:01.000000001"),
            Triple("{a} + {b}", "2024-01-01T00:00:00.000000001" to "-PT-0.000000001S", "2024-01-01T00:00:00.000000002"),
            Triple("{a} + {b}", "2024-01-31T00:00:00.000000001" to "P1MT-0.000000002S", "2024-02-28T23:59:59.999999999"),
            Triple("{a} + {b}", "2024-01-01T00:00:00.123456789" to "P1M", "2024-02-01T00:00:00.123456789"),
            Triple("{a} + {b}", "2024-01-01T00:00:00.000000001" to "PT1M-0.000000002S", "2024-01-01T00:00:59.999999999"),
            Triple("{a} - {b}", "2024-01-01T00:00:00.123456789+10:00" to "PT0.000000001S", "2024-01-01T00:00:00.123456788+10:00"),
            Triple("{a} + {b}", "23:59:59.999999999Z" to "PT0.000000001S", "00:00:00Z"),
            Triple("{a} - {b}", "00:00:00" to "PT0.000000001S", "23:59:59.999999999"),
            Triple("{a} - {b}", "2024-01-01T00:00:00.0000005" to "-PT0.0000006S", "2024-01-01T00:00:00.000001100"),
            Triple("{a} + {b}", "2024-01-01" to "PT0.000000001S", "2024-01-01"),
            Triple("({a} + {b}) + {b}", "10:00:00.000000001" to "PT0.000000999S", "10:00:00.000001999"),
            Triple("({a} - {b}) - {b}", "10:00:00.000000001" to "PT0.000000001S", "09:59:59.999999999"),
        )
        val differ = differ(cases)
        assertTrue(differ.isEmpty(), differ.joinToString("\n"))
    }

    @Test
    fun `the duration between two values past the microsecond is exact, its months counted to the nanosecond`() {
        val cases = listOf(
            Triple("duration.between({a}, {b})", "2024-01-01T00:00:00.000000002" to "2024-02-01T00:00:00.000000001", "P30DT23H59M59.999999999S"),
            Triple("duration.between({a}, {b})", "2024-02-01T00:00:00.000000001" to "2024-01-01T00:00:00.000000002", "P-30DT-23H-59M-59.999999999S"),
            Triple("duration.between({a}, {b})", "2024-01-01T00:00:00.000000999" to "2024-02-01T00:00:00.000001", "P1MT0.000000001S"),
            Triple("duration.between({a}, {b})", "2024-02-01T00:00:00.000001" to "2024-01-01T00:00:00.000000999", "P-1MT-0.000000001S"),
            Triple("duration.between({a}, {b})", "2024-01-01T00:00:00.000001999" to "2024-02-01T00:00:00.000001", "P30DT23H59M59.999999001S"),
            Triple("duration.between({a}, {b})", "2024-01-01T00:00:00.000000001" to "2024-02-01T00:00:00.000000001", "P1M"),
            // Across a year before 0, where SQLite's timestamp texts sort backwards.
            Triple("duration.between({a}, {b})", "-0003-12-15T00:00:00.000000002" to "-0002-01-15T00:00:00.000000001", "P30DT23H59M59.999999999S"),
            Triple("duration.between({a}, {b})", "-0002-01-15T00:00:00.000000001" to "-0003-12-15T00:00:00.000000002", "P-30DT-23H-59M-59.999999999S"),
            Triple("duration.inMonths({a}, {b})", "2024-01-01T00:00:00.000000002" to "2024-02-01T00:00:00.000000001", "PT0S"),
            Triple("duration.inDays({a}, {b})", "2024-01-01T00:00:00.000000002" to "2024-02-01T00:00:00.000000001", "P30D"),
            Triple("duration.inSeconds({a}, {b})", "12:00:00.999999999" to "12:00:01.000000001", "PT0.000000002S"),
            Triple("duration.between({a}, {b})", "2024-01-01T00:00:00.000000002Z" to "2024-02-01T10:00:00.000000001+10:00", "P30DT23H59M59.999999999S"),
        )
        val differ = differ(cases)
        assertTrue(differ.isEmpty(), differ.joinToString("\n"))
    }

    @Test
    fun `the epoch's seconds and milliseconds take the nanoseconds past the microsecond back`() {
        val given = mapOf("a" to value("2024-01-01T00:00:00.999999999Z"), "b" to value("2024-01-01T00:00:00.000999999+01:00"))
        for ((expression, expected) in listOf("{a}.epochSeconds" to "1704067200", "{a}.epochMillis" to "1704067200999", "{b}.epochMillis" to "1704063600000")) {
            assertTrue(sqlite("RETURN ${expression.replace("{a}", "\$a").replace("{b}", "\$b")} AS r", given) == expected, expression)
            val open = sqlite("UNWIND [\$a, \$b] AS x WITH collect(x) AS l RETURN ${expression.replace("{a}", "l[0]").replace("{b}", "l[1]")} AS r", given)
            assertTrue(open == expected, "$expression, open: $open")
        }
    }

    /**
     * drivine-cypher-spec#442: Neo4j floors the epoch's milliseconds, as java.time's `toEpochMilli` does, and its seconds are
     * those milliseconds over 1000, counted toward zero: each moment to its `epochSeconds` and `epochMillis`, given and read off
     * a list.
     */
    @Test
    fun `the epoch's milliseconds are floored and its seconds those milliseconds counted toward zero, as Neo4j counts them`() {
        val cases = listOf(
            "1969-12-31T23:59:59.5Z" to ("0" to "-500"),
            "1969-12-31T23:59:59.000000001Z" to ("-1" to "-1000"),
            "1969-12-31T23:59:59.999000001Z" to ("0" to "-1"),
            "1969-12-31T23:59:58.5Z" to ("-1" to "-1500"),
            "1969-12-31T23:59:58.9995Z" to ("-1" to "-1001"),
            "1970-01-01T00:00:00.000000001Z" to ("0" to "0"),
            "1970-01-01T00:00:01.999999999Z" to ("1" to "1999"),
        )
        val differ = cases.flatMap { (moment, expected) ->
            val given = mapOf("a" to value(moment))
            listOf("epochSeconds" to expected.first, "epochMillis" to expected.second).flatMap { (field, want) ->
                listOf(
                    "given" to sqlite("RETURN \$a.$field AS r", given),
                    "open" to sqlite("UNWIND [\$a] AS x WITH collect(x) AS l RETURN l[0].$field AS r", given),
                ).filter { it.second != want }.map { (how, got) -> "$moment.$field, $how: $got, not $want" }
            }
        }
        assertTrue(differ.isEmpty(), differ.joinToString("\n"))
    }

    @Test
    fun `a value made over one with nanoseconds keeps them, but where a fraction field is given, and moved to a zone`() {
        val t = mapOf("t" to value("12:00:00.000000001"), "z" to value("12:00:00.000000001Z"), "at" to value("2024-01-01T00:00:00.123456789Z"), "l" to value("2024-01-01T00:00:00.000000001"))
        val cases = listOf(
            "localtime({time: \$t})" to "12:00:00.000000001",
            "localtime({time: \$t, second: 5})" to "12:00:05.000000001",
            "localtime({time: \$t, millisecond: 5})" to "12:00:00.005",
            "localtime({time: \$t, nanosecond: 7})" to "12:00:00.000000007",
            "localdatetime({date: date('2024-01-01'), time: \$t})" to "2024-01-01T12:00:00.000000001",
            "time({time: \$z, timezone: '-05:00'})" to "07:00:00.000000001-05:00",
            "datetime({datetime: \$at, timezone: '+01:00'})" to "2024-01-01T01:00:00.123456789+01:00",
            "datetime({datetime: \$l, timezone: '+01:00'})" to "2024-01-01T00:00:00.000000001+01:00",
            "datetime({datetime: \$at + duration('PT0.000000211S'), timezone: '+10:00'})" to "2024-01-01T10:00:00.123457+10:00",
            "datetime({datetime: datetime({datetime: \$at, timezone: '+01:00'}), timezone: '-01:00'})" to "2023-12-31T23:00:00.123456789-01:00",
        )
        val differ = cases.mapNotNull { (cypher, expected) ->
            val got = sqlite("RETURN toString($cypher) AS r", t)
            if (got == expected) null else "$cypher: $got, not $expected"
        }
        assertTrue(differ.isEmpty(), differ.joinToString("\n"))
    }

    @Test
    fun `a value made over or moved to a zone of a text the compiler wrote reads no nanoseconds off it`() {
        // Its text holds six digits at most, so the value made is as before #246, and is itself known to hold no more.
        for (cypher in listOf(
            "RETURN localtime({time: localtime({hour: 12}), second: 5}) + duration('PT1S') AS r",
            "RETURN datetime({datetime: datetime({year: 2024, month: 1, day: 1, timezone: 'Z'}), timezone: '+05:00'}) + duration('PT1S') AS r",
        )) {
            // Postgres's inline, as the store's function of temporal arithmetic holds it, which a statement calls (drivine-cypher-spec#448).
            for (compiler in listOf(PostgresCypherCompiler("g").apply { inlineTemporalArithmetic = true }, OracleCypherCompiler("g"), SqliteCypherCompiler("g"))) {
                val sql = compiler.compile(cypher).sql
                assertFalse("[0-9]{6}([0-9]{1,3})" in sql, "${compiler::class.simpleName}, $cypher: $sql")
            }
        }
        assertTrue(sqlite("RETURN toString(datetime({datetime: datetime({year: 2024, month: 1, day: 1, timezone: 'Z'}), timezone: '+05:00'}) + duration('PT1S')) AS r") == "2024-01-01T05:00:01+05:00")
    }

    @Test
    fun `Postgres and Oracle are given no refusal past the microsecond where such a value is worked out`() {
        val statements = listOf(
            "MATCH (n) RETURN n.at + n.d", "MATCH (n) RETURN n.at - n.d", "MATCH (n) RETURN localdatetime('2024-01-01T00:00:00.000000001') + duration('PT0.000000001S')",
            "MATCH (n) RETURN duration.between(n.a, n.b)", "MATCH (n) RETURN n.at.epochMillis", "MATCH (n) RETURN n.at.dayOfWeek",
        )
        // Postgres's inline too, as the store's function of temporal arithmetic holds it, which a statement calls (drivine-cypher-spec#448).
        for (compiler in listOf(PostgresCypherCompiler("g"), PostgresCypherCompiler("g").apply { inlineTemporalArithmetic = true }, OracleCypherCompiler("g"), OracleCypherCompiler("g", eraStored = false))) {
            for (cypher in statements) {
                val sql = compiler.compile(cypher).sql
                assertFalse(Temporals.SUB_MICRO.replace("'", "''") in sql || "past the microsecond" in sql, "${compiler::class.simpleName}, $cypher: $sql")
            }
        }
    }
}
