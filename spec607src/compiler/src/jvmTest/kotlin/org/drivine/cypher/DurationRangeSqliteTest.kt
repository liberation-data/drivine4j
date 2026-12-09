package org.drivine.cypher

import org.drivine.cypher.json.TemporalValue
import org.drivine.cypher.sql.SqliteCypherCompiler
import org.drivine.cypher.sql.Temporal
import org.drivine.cypher.sql.Temporals
import org.junit.jupiter.api.Test
import kotlin.test.assertTrue

/**
 * drivine-cypher-spec#498: a duration whose length in seconds, a month as 2629746 of them and a day as 86400, passes a Long
 * fails by name as it is made, where it is made from a map of fields worked out as the statement runs, of a text worked out,
 * or by arithmetic, as Neo4j fails it; one at either end of the range is taken. Run on SQLite, whose whole numbers overflow to
 * floats past a Long, so each end is told exactly there too. Each answer is Neo4j's, recorded with cypher-shell 2026.10.1 on
 * neo4j:2026.10.1 (#498): a text it gives, or [PAST], where it fails with `22N28 … overflow`.
 */
class DurationRangeSqliteTest {

    /** What [cypher] gives on SQLite in memory: its first row's value, `past` where it fails as a duration past a Long, or `fails: <message>`. */
    private fun sqlite(cypher: String, parameters: Map<String, Any?> = emptyMap()): String = SqliteHost.connection().use { c ->
        runCatching {
            val compiled = SqliteCypherCompiler("g").compile(cypher, parameters)
            val sql = compiled.parameters.entries.sortedByDescending { it.key.length }.fold(compiled.sql) { text, (name, value) ->
                text.replace("\$$name", if (value == null) "NULL" else if (value is Number) value.toString() else "'" + value.toString().replace("'", "''") + "'")
            }
            c.createStatement().use { s -> s.executeQuery(sql).use { r -> r.next(); r.getString(1)?.removeSurrounding("\"") ?: "null" } }
        }.getOrElse { e -> if (e.message?.contains(Temporals.PAST_LONG) == true) PAST else "fails: ${e.message}" }
    }

    private fun differ(cases: List<Pair<String, String>>, parameters: Map<String, Any?> = emptyMap()): List<String> =
        cases.mapNotNull { (cypher, expected) -> sqlite(cypher, parameters).takeIf { it != expected }?.let { "$cypher: $it, not $expected" } }

    @Test
    fun `a duration made from a map of fields worked out as the statement runs`() {
        val differ = differ(listOf(
            "WITH 106751991167301 AS d RETURN duration({days: d})" to PAST,
            "WITH -106751991167301 AS d RETURN duration({days: d})" to PAST,
            "WITH 106751991167300 AS d RETURN toString(duration({days: d}))" to "P106751991167300D",
            "WITH 3507324295524 AS m RETURN duration({months: m})" to PAST,
            "WITH 3507324295523 AS m RETURN toString(duration({months: m}))" to "P292277024626Y11M",
            "WITH 292277024627 AS y RETURN duration({years: y})" to PAST,
            "WITH 15250284452472 AS w RETURN duration({weeks: w})" to PAST,
            "WITH 106751991167300 AS d RETURN duration({days: d, seconds: 55808})" to PAST,
            "WITH 106751991167300 AS d RETURN toString(duration({days: d, seconds: 55807}))" to "P106751991167300DT15H30M7S",
            "WITH 106751991167300 AS d RETURN duration({days: d, hours: 16})" to PAST,
            "WITH 106751991167300 AS d RETURN duration({months: 0.5, days: d})" to PAST,
            "WITH 106751991167300.9 AS d RETURN duration({days: d})" to PAST,
            "WITH 106751991167300.5 AS d RETURN toString(duration({days: d}))" to "P106751991167300DT12H",
            "UNWIND [106751991167300, 106751991167301] AS d RETURN toString(duration({days: d}))" to PAST,
            "WITH \$d AS d RETURN duration({days: d})" to PAST,
            // Seconds at either end of a Long, and the nanoseconds and the days beside them, worked out exactly, never in floats.
            "WITH 9223372036854775807 AS s RETURN toString(duration({seconds: s}))" to "PT2562047788015215H30M7S",
            "WITH -9223372036854775808 AS s RETURN toString(duration({seconds: s}))" to "PT-2562047788015215H-30M-8S",
            "WITH 9223372036854775807 AS s RETURN toString(duration({seconds: s, nanoseconds: 999999999}))" to "PT2562047788015215H30M7.999999999S",
            "WITH 9223372036854775807 AS s RETURN duration({seconds: s, nanoseconds: 1000000000})" to PAST,
            "WITH 9223372036854775807 AS s RETURN toString(duration({seconds: s, milliseconds: -1}))" to "PT2562047788015215H30M6.999S",
            "WITH 9223372036854775806 AS s RETURN toString(duration({seconds: s, milliseconds: 1500}))" to "PT2562047788015215H30M7.5S",
            "WITH 2562047788015215 AS h RETURN toString(duration({hours: h, seconds: 1807}))" to "PT2562047788015215H30M7S",
            "WITH 9223372036854775807 AS s RETURN duration({days: 1, seconds: s})" to PAST,
            "WITH -9223372036854775808 AS s RETURN duration({days: -1, seconds: s})" to PAST,
            "WITH 9223372036854775807 AS s RETURN toString(duration({days: -1, seconds: s}))" to "P-1DT2562047788015215H30M7S",
            // Only the duration made is checked, as Neo4j checks it, never a sum of some of its fields on the way: these are
            // taken though the seconds and an hour, or the hours alone, pass a Long.
            "WITH 9223372036854775807 AS s RETURN toString(duration({seconds: s, hours: 1, minutes: -60}))" to "PT2562047788015215H30M7S",
            "WITH -9223372036854775808 AS s RETURN toString(duration({seconds: s, hours: -1, minutes: 60}))" to "PT-2562047788015215H-30M-8S",
            "WITH 9223372036854775807 AS s RETURN toString(duration({seconds: s, days: 1, hours: -24}))" to "P1DT2562047788015191H30M7S",
            "WITH 2562047788015216 AS h RETURN toString(duration({hours: h, seconds: -3600}))" to "PT2562047788015215H",
            "RETURN toString(duration({seconds: 9223372036854775807, hours: 1, minutes: -60}))" to "PT2562047788015215H30M7S",
            "RETURN toString(duration({seconds: -9223372036854775808, hours: -1, minutes: 60}))" to "PT-2562047788015215H-30M-8S",
            "RETURN toString(duration({hours: 2562047788015216, seconds: -3600}))" to "PT2562047788015215H",
            // Neo4j wraps the seconds of these past a Long, and takes them (PT-2562047788015215H-30M-8S and PT-2562047788015215H-29M-9S):
            // a wrapped duration is no answer, so they fail, as the map the statement writes is refused (refusals.yaml).
            "WITH 2562047788015215 AS h RETURN duration({hours: h, seconds: 1808})" to PAST,
            "WITH 9223372036854775807 AS s RETURN duration({seconds: s, minutes: 1})" to PAST,
            "WITH 9223372036854775807 AS s RETURN duration({seconds: s, milliseconds: 1000})" to PAST,
        ), mapOf("d" to 106751991167301L))
        assertTrue(differ.isEmpty(), differ.joinToString("\n"))
    }

    @Test
    fun `a duration of a text worked out as the statement runs`() {
        val differ = differ(listOf(
            "WITH 'P106751991167301D' AS s RETURN duration(s)" to PAST,
            "WITH 'P106751991167300D' AS s RETURN toString(duration(s))" to "P106751991167300D",
            "WITH 'PT9223372036854775808S' AS s RETURN duration(s)" to PAST,
            "WITH 'PT-9223372036854775809S' AS s RETURN duration(s)" to PAST,
            "WITH 'PT-9223372036854775808S' AS s RETURN toString(duration(s))" to "PT-2562047788015215H-30M-8S",
            "WITH 'PT9223372036854775807S' AS s RETURN toString(duration(s))" to "PT2562047788015215H30M7S",
            "WITH 'PT99999999999999999999S' AS s RETURN duration(s)" to PAST,
            "WITH 'P106751991167300DT55808S' AS s RETURN duration(s)" to PAST,
            "WITH 'P-106751991167300DT-55809S' AS s RETURN duration(s)" to PAST,
            "WITH 'P-106751991167300DT-55808S' AS s RETURN toString(duration(s))" to "P-106751991167300DT-15H-30M-8S",
            "WITH 'PT2562047788015216H' AS s RETURN duration(s)" to PAST,
            "WITH 'P3507324295523M5DT-432000S' AS s RETURN duration(s)" to PAST,
            "WITH 'P-1M106751991167300DT55808S' AS s RETURN toString(duration(s))" to "P-1M106751991167300DT15H30M8S",
            "WITH 'PT-9223372036854775808.000000001S' AS s RETURN duration(s)" to PAST,
            "WITH 'PT9223372036854775807.999999999S' AS s RETURN toString(duration(s))" to "PT2562047788015215H30M7.999999999S",
            "UNWIND ['P1D', 'P106751991167301D'] AS s RETURN toString(duration(s))" to PAST,
            "WITH 'P1Y2M3DT4H5M6.7S' AS s RETURN toString(duration(s))" to "P1Y2M3DT4H5M6.7S",
        ))
        assertTrue(differ.isEmpty(), differ.joinToString("\n"))
    }

    @Test
    fun `two durations added or taken one from the other`() {
        val differ = differ(listOf(
            "RETURN duration('PT2562047788015215H') + duration('PT1H')" to PAST,
            "RETURN duration('PT2562047788015215H') - duration('PT-1H')" to PAST,
            "RETURN toString(duration('PT9223372036854775806S') + duration('PT1S'))" to "PT2562047788015215H30M7S",
            "RETURN duration('PT9223372036854775807S') + duration('PT1S')" to PAST,
            "RETURN toString(duration('PT-9223372036854775807S') - duration('PT1S'))" to "PT-2562047788015215H-30M-8S",
            "RETURN duration('PT-9223372036854775808S') - duration('PT1S')" to PAST,
            "RETURN duration('PT-9223372036854775808S') - duration('PT0.000000001S')" to PAST,
            "RETURN duration('P106751991167300D') + duration('P1D')" to PAST,
            "RETURN duration('P-106751991167300D') - duration('P1D')" to PAST,
            "RETURN toString(duration('P106751991167300D') + duration('P1D') - duration('P1D'))" to PAST,
            "RETURN duration('P3507324295523M') + duration('P1M')" to PAST,
            "RETURN toString(duration('P106751991167300D') + duration('PT-100000S') + duration('P1D'))" to PAST,
            "UNWIND [duration('P106751991167300D')] AS d RETURN d + duration('P1D')" to PAST,
            "UNWIND [duration('P106751991167300D')] AS d RETURN toString(d - duration('P1D'))" to "P106751991167299D",
        ))
        assertTrue(differ.isEmpty(), differ.joinToString("\n"))
    }

    @Test
    fun `a duration times or divided by a number, each part scaled on its own`() {
        val differ = differ(listOf(
            "RETURN duration('P106751991167300D') * 2" to PAST,
            "RETURN toString(duration('P53375995583650D') * 2)" to "P106751991167300D",
            "RETURN duration('P53375995583651D') * 2" to PAST,
            "RETURN duration('P106751991167300D') * 1.5" to PAST,
            "RETURN duration('P106751991167300D') * -1.0000001" to PAST,
            "RETURN toString(duration('P106751991167300D') * -1)" to "P-106751991167300D",
            "RETURN toString(duration('PT9223372036854775807S') * -1)" to "PT-2562047788015215H-30M-7S",
            "RETURN duration('PT-9223372036854775808S') * -1" to PAST,
            "RETURN toString(duration('PT1S') * 9223372036854775807)" to "PT2562047788015215H30M7S",
            "RETURN duration('PT2S') * 4611686018427387904" to PAST,
            "RETURN toString(duration('PT0.5S') * 2)" to "PT1S",
            // Neo4j scales the nanoseconds of the second on their own, and fails them past a Long, the duration within its range.
            "RETURN duration('PT0.5S') * 20000000000" to PAST,
            "RETURN duration('PT0.5S') * 20000000000.0" to PAST,
            // And its whole seconds, floored, on their own: -2 of them times this passes a Long, though -1.999999999 times it doesn't.
            "RETURN duration('PT-1.999999999S') * 4611686018427387905" to PAST,
            "RETURN toString(duration('PT-1.999999999S') * 4611686018427387904)" to "PT-2562047786734191H-36M-29.572612096S",
            "RETURN duration('P106751991167300D') / 0.5" to PAST,
            "RETURN toString(duration('P106751991167300D') / 2)" to "P53375995583650D",
            "RETURN toString(duration('P1D') / 0.000000000001)" to "P1000000000000D",
            "WITH 2 AS k RETURN duration('P106751991167300D') * k" to PAST,
            "UNWIND [duration('P106751991167300D')] AS d RETURN d * 2" to PAST,
        ))
        assertTrue(differ.isEmpty(), differ.joinToString("\n"))
    }

    @Test
    fun `a duration given as a parameter, scaled and added as the statement runs`() {
        val given = mapOf("d" to TemporalValue(Temporal.DURATION, "P106751991167300D"), "k" to 2L)
        val differ = differ(listOf(
            "RETURN \$d * \$k" to PAST,
            "RETURN \$d + duration('P1D')" to PAST,
            "RETURN toString(\$d / \$k)" to "P53375995583650D",
        ), given)
        assertTrue(differ.isEmpty(), differ.joinToString("\n"))
    }

    private companion object {
        /** What a case gives where it fails as a duration past a Long ([Temporals.PAST_LONG]). */
        const val PAST = "past"
    }
}
