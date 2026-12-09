package org.drivine.cypher

import org.drivine.cypher.sql.OracleCypherCompiler
import org.drivine.cypher.sql.PostgresCypherCompiler
import org.drivine.cypher.sql.SqliteCypherCompiler
import org.drivine.cypher.sql.Temporals
import org.junit.jupiter.api.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * drivine-cypher-spec#534: a temporal value made of a map with a field that is null or of another kind than a number gave null
 * on every SQL store. As Neo4j 2026.10.1 makes it: a duration leaves a field that is null out, and fails where every field is
 * null; a date or a time takes one as its least; a field that is no number fails, as does a date's or a time's float; a
 * duration's NaN makes `PT0S` and its infinity fails. Each answer here is Neo4j's, recorded with cypher-shell on neo4j:2026.10.1,
 * run on SQLite in memory; Postgres's and Oracle's SQL is checked for the same tests.
 */
class TemporalMapFieldsTest {

    /** What [cypher] gives on SQLite in memory: its first row's value, or `fails: <message>`. */
    private fun sqlite(cypher: String, parameters: Map<String, Any?> = emptyMap()): String = SqliteHost.connection().use { c ->
        runCatching {
            val compiled = SqliteCypherCompiler("g").compile(cypher, parameters)
            c.prepareStatement(compiled.sql).use { s ->
                compiled.parameters.values.forEachIndexed { i, v -> s.setObject(i + 1, v) }
                s.executeQuery().use { r -> r.next(); r.getString(1)?.removeSurrounding("\"") ?: "null" }
            }
        }.getOrElse { e -> "fails: ${e.message}" }
    }

    private fun differ(cases: List<Pair<String, String>>, parameters: Map<String, Any?> = emptyMap()): List<String> =
        cases.mapNotNull { (cypher, expected) ->
            val answer = sqlite(cypher, parameters)
            val agrees = if (expected.startsWith(FAILS)) answer.startsWith("fails: ") && answer.contains(expected.removePrefix(FAILS)) else answer == expected
            if (agrees) null else "$cypher: $answer, not $expected"
        }

    @Test
    fun `a duration leaves out a field that is null and fails where every field is`() {
        val differ = differ(listOf(
            "WITH null AS d RETURN toString(duration({days: d, hours: 1}))" to "PT1H",
            "RETURN toString(duration({days: null, hours: 1}))" to "PT1H",
            "RETURN toString(duration({weeks: null, nanoseconds: 5}))" to "PT0.000000005S",
            "WITH null AS d RETURN toString(duration({days: null, hours: 1, minutes: d}))" to "PT1H",
            "UNWIND [null] AS d RETURN toString(duration({days: d, hours: 1}))" to "PT1H",
            "WITH null AS d RETURN duration({days: d})" to "${FAILS}duration() takes a field that isn't null",
            "WITH null AS d RETURN duration({days: d, hours: d})" to "${FAILS}duration() takes a field that isn't null",
            "UNWIND [null] AS d RETURN duration({days: d})" to "${FAILS}duration() takes a field that isn't null",
            "RETURN toString(duration({days: \$d, hours: 1}))" to "PT1H",
        ), mapOf("d" to null))
        assertTrue(differ.isEmpty(), differ.joinToString("\n"))
    }

    @Test
    fun `a duration's field that is no number fails, the first written`() {
        val differ = differ(listOf(
            "WITH '5' AS d RETURN duration({days: d})" to "${FAILS}duration() takes a number for days, not a text",
            "WITH true AS d RETURN duration({days: d})" to "${FAILS}duration() takes a number for days, not a truth value",
            "WITH [1] AS d RETURN duration({days: d})" to "${FAILS}duration() takes a number for days, not a list",
            "WITH {a: 1} AS d RETURN duration({days: d})" to "${FAILS}duration() takes a number for days, not a map",
            "WITH date('2024-01-01') AS d RETURN duration({days: d})" to "${FAILS}duration() takes a number for days, not a temporal value",
            "RETURN duration({days: duration('P1D')})" to "${FAILS}duration() takes a number for days, not a temporal value",
            "WITH 'x' AS a, true AS b RETURN duration({days: a, hours: b})" to "${FAILS}for days, not a text",
            "WITH true AS a, 'x' AS b RETURN duration({days: a, hours: b})" to "${FAILS}for days, not a truth value",
            "WITH 0.0 / 0.0 AS n, true AS b RETURN duration({days: n, hours: b})" to "${FAILS}for hours, not a truth value",
            "WITH 1.0 / 0.0 AS i, true AS b RETURN duration({days: i, hours: b})" to "${FAILS}for hours, not a truth value",
            "WITH null AS n, true AS b RETURN duration({days: n, hours: b})" to "${FAILS}for hours, not a truth value",
            "RETURN duration({days: \$s})" to "${FAILS}duration() takes a number for days, not a text",
        ), mapOf("s" to "5"))
        assertTrue(differ.isEmpty(), differ.joinToString("\n"))
    }

    @Test
    fun `a duration's field that is NaN makes PT0S and one that is an infinity fails`() {
        val differ = differ(listOf(
            "WITH 0.0 / 0.0 AS d RETURN toString(duration({days: d}))" to "PT0S",
            "WITH 0.0 / 0.0 AS d RETURN toString(duration({days: d, hours: 1}))" to "PT0S",
            "WITH 0.0 / 0.0 AS d RETURN toString(duration({years: d, days: 1}))" to "PT0S",
            "WITH 0.0 / 0.0 AS d, null AS n RETURN toString(duration({days: d, hours: n}))" to "PT0S",
            "WITH 0.0 / 0.0 AS n, 1.0 / 0.0 AS i RETURN toString(duration({days: n, hours: i}))" to "PT0S",
            "WITH 0.0 / 0.0 AS d RETURN duration({days: d}).days" to "0",
            "WITH 1.0 / 0.0 AS d RETURN duration({days: d})" to "$FAILS${Temporals.PAST_LONG}",
            "WITH -1.0 / 0.0 AS d RETURN duration({seconds: d})" to "$FAILS${Temporals.PAST_LONG}",
            "WITH 1.0 / 0.0 AS i RETURN duration({days: 1, hours: i})" to "$FAILS${Temporals.PAST_LONG}",
            "WITH 1e300 AS d RETURN duration({days: d})" to "$FAILS${Temporals.PAST_LONG}",
            "RETURN toString(duration({days: \$nan}))" to "PT0S",
            "RETURN duration({days: \$inf})" to "$FAILS${Temporals.PAST_LONG}",
        ), mapOf("nan" to Double.NaN, "inf" to Double.POSITIVE_INFINITY))
        assertTrue(differ.isEmpty(), differ.joinToString("\n"))
    }

    @Test
    fun `a date's or a time's field that is null is its least`() {
        val differ = differ(listOf(
            "RETURN toString(date({year: 2024, month: null, day: 1}))" to "2024-01-01",
            "RETURN toString(date({year: null}))" to "0000-01-01",
            "RETURN toString(date({year: 2024, month: null, day: 31}))" to "2024-01-31",
            "RETURN toString(localtime({hour: 1, minute: null, second: 5}))" to "01:00:05",
            "RETURN toString(time({hour: null, timezone: '+01:00'}))" to "00:00:00+01:00",
            "RETURN toString(datetime({year: null, month: null, day: null, timezone: '+01:00'}))" to "0000-01-01T00:00:00+01:00",
            "RETURN toString(localdatetime({year: 2024, month: 1, day: 1, hour: 1, minute: 2, second: 3, millisecond: null, microsecond: null, nanosecond: 7}))" to "2024-01-01T01:02:03.000000007",
            "WITH null AS n RETURN toString(date({year: 2024, month: n, day: 1}))" to "2024-01-01",
            "WITH null AS n RETURN toString(date({year: n, month: 2}))" to "0000-02-01",
            "WITH null AS n RETURN toString(localtime({hour: n}))" to "00:00:00",
            "WITH null AS n RETURN toString(datetime({year: 2024, month: n, day: 1, hour: 1}))" to "2024-01-01T01:00:00Z",
            "WITH null AS n RETURN toString(date({year: 2024, week: n}))" to "2024-01-01",
            "WITH null AS n RETURN toString(date({date: date('2024-03-05'), day: n}))" to "2024-03-01",
            "WITH null AS n RETURN toString(date.truncate('month', date('2024-03-05'), {day: n}))" to "2024-03-01",
            "UNWIND [1, null] AS n RETURN toString(date({year: 2024, month: 2, day: n}))" to "2024-02-01",
        ))
        assertTrue(differ.isEmpty(), differ.joinToString("\n"))
    }

    @Test
    fun `a date's or a time's field that is no whole number fails, a float among them`() {
        val differ = differ(listOf(
            "WITH '1' AS m RETURN date({year: 2024, month: m})" to "${FAILS}date() takes a whole number for month, not a text",
            "WITH 1.5 AS m RETURN date({year: 2024, month: m})" to "${FAILS}date() takes a whole number for month, not a float",
            "WITH 2024.0 AS y RETURN date({year: y})" to "${FAILS}date() takes a whole number for year, not a float",
            "WITH true AS m RETURN date({year: 2024, month: m})" to "${FAILS}not a truth value",
            "WITH [1] AS m RETURN date({year: 2024, month: m})" to "${FAILS}not a list",
            "WITH {a: 1} AS m RETURN date({year: 2024, month: m})" to "${FAILS}not a map",
            "WITH date('2024-01-01') AS m RETURN date({year: 2024, month: m})" to "${FAILS}not a temporal value",
            "WITH 0.0 / 0.0 AS h RETURN localtime({hour: h})" to "${FAILS}localtime() takes a whole number for hour, not a float",
            "WITH 1.0 / 0.0 AS h RETURN localtime({hour: h})" to "${FAILS}localtime() takes a whole number for hour, not a float",
            "WITH 1.0 / 0.0 AS y RETURN datetime({year: y})" to "${FAILS}datetime() takes a whole number for year, not a float",
            "WITH '2' AS w RETURN date({year: 2024, week: w})" to "${FAILS}date() takes a whole number for week, not a text",
            "WITH 1.0 AS d RETURN date({date: date('2024-03-05'), day: d})" to "${FAILS}date() takes a whole number for day, not a float",
            "WITH '1' AS h RETURN localtime({time: localtime('01:02:03'), hour: h})" to "${FAILS}localtime() takes a whole number for hour, not a text",
            "WITH 2.0 AS d RETURN date.truncate('month', date('2024-03-05'), {day: d})" to "${FAILS}date.truncate() takes a whole number for day, not a float",
            "WITH true AS a, 'x' AS b RETURN date({year: 2024, month: a, day: b})" to "${FAILS}for month, not a truth value",
            "WITH null AS z RETURN datetime({year: 2024, timezone: z})" to "${FAILS}datetime() takes a time zone, not null",
            "RETURN date({year: 2024, month: \$m})" to "${FAILS}date() takes a whole number for month, not a float",
        ), mapOf("m" to 2.0))
        assertTrue(differ.isEmpty(), differ.joinToString("\n"))
    }

    @Test
    fun `a field the statement makes an integer, or reads from a map or a list, is read by the same rules`() {
        val differ = differ(listOf(
            // An integer the statement makes is tested for its null alone.
            "WITH toInteger(null) AS d RETURN toString(duration({days: d, hours: 1}))" to "PT1H",
            "WITH toInteger(null) AS d RETURN duration({days: d})" to "${FAILS}duration() takes a field that isn't null",
            "WITH toInteger(null) AS m RETURN toString(date({year: 2024, month: m}))" to "2024-01-01",
            "WITH toInteger('3') AS m RETURN toString(date({year: 2024, month: m}))" to "2024-03-01",
            "WITH [1.5] AS l RETURN toString(duration({days: l[0]}))" to "P1DT12H",
            "WITH [2.0] AS l RETURN date({year: 2024, month: l[0]})" to "${FAILS}date() takes a whole number for month, not a float",
            "WITH {m: '1'} AS p RETURN date({year: 2024, month: p.m})" to "${FAILS}date() takes a whole number for month, not a text",
            "UNWIND [{d: 1}, {d: 'x'}] AS m RETURN duration({days: m.d})" to "${FAILS}duration() takes a number for days, not a text",
            "WITH datetime('2024-01-01T00:00Z') AS b, '1' AS h RETURN datetime({datetime: b, hour: h})" to "${FAILS}datetime() takes a whole number for hour, not a text",
            "WITH 1.5 AS m RETURN localtime.truncate('hour', localtime('01:02'), {minute: m})" to "${FAILS}localtime.truncate() takes a whole number for minute, not a float",
            "WITH null AS z RETURN time({hour: 1, timezone: z})" to "${FAILS}time() takes a time zone, not null",
        ))
        assertTrue(differ.isEmpty(), differ.joinToString("\n"))
    }

    @Test
    fun `a time zone given as null is refused as it compiles`() {
        compilers.forEach { compiler ->
            val refused = assertFailsWith<CompilerException> { compiler.compile("RETURN datetime({year: 2024, timezone: \$z})", mapOf("z" to null)) }
            assertEquals("datetime() takes a time zone, not null.", refused.message)
        }
    }

    @Test
    fun `Postgres and Oracle test a field read as the statement runs as SQLite does`() {
        listOf(PostgresCypherCompiler("g"), OracleCypherCompiler("g")).forEach { compiler ->
            fun sql(cypher: String) = compiler.compile(cypher).sql
            // The SQL quotes the messages, each ' written twice.
            assertContains(sql("WITH '1' AS m RETURN date({year: 2024, month: m})"), TEMPORAL_FIELD.replace("'", "''"))
            assertContains(sql("WITH null AS d RETURN duration({days: d})"), "takes a field that isn''t null")
        }
        // NaN, then an infinity, tested as each store holds it: Postgres's numbers past any double's, Oracle's binary doubles.
        val postgres = PostgresCypherCompiler("g").compile("WITH 0.0 / 0.0 AS d RETURN duration({days: d})").sql
        assertContains(postgres, "2e309")
        assertContains(postgres, "of an infinity, or a float past its range, for days")
        val oracle = OracleCypherCompiler("g").compile("WITH 0.0 / 0.0 AS d RETURN duration({days: d})").sql
        assertContains(oracle, "IS NAN")
        assertContains(oracle, "IS INFINITE")
        // Oracle reads a float past 1e126 as no NUMBER, so a float past any duration's range is told apart.
        assertContains(oracle, ">= 1e28")
    }

    @Test
    fun `a field written as a number is read as before, with no test`() {
        compilers.forEach { compiler ->
            listOf("RETURN date({year: 2024, month: 3, day: 1})", "RETURN duration({days: 1, hours: null})").forEach { cypher ->
                assertTrue(TEMPORAL_FIELD.replace("'", "''") !in compiler.compile(cypher).sql, cypher)
            }
        }
    }

    private val compilers get() = listOf(PostgresCypherCompiler("g"), OracleCypherCompiler("g"), SqliteCypherCompiler("g"))

    private companion object {
        const val FAILS = "fails: "

        /** SqlCypherCompiler.TEMPORAL_FIELD, which its protected companion holds. */
        const val TEMPORAL_FIELD = "A temporal value is made of a map whose fields are numbers, a date's and a time's whole numbers, and a duration's not all null, as in Neo4j:"
    }
}
