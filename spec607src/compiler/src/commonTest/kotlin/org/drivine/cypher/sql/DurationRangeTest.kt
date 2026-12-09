package org.drivine.cypher.sql

import com.ionspin.kotlin.bignum.decimal.BigDecimal
import org.drivine.cypher.api.Compiled
import org.drivine.cypher.api.CypherCompiler
import org.drivine.cypher.api.GraphOptions
import org.drivine.cypher.api.Refusal
import org.drivine.cypher.api.Store
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * A duration's range, as Neo4j holds one (#491): its seconds written to nine places at most, and its length in seconds, a
 * month as 2629746 of them and a day as 86400, within a 64-bit integer either way; a duration made from a map of numbers the
 * statement writes refused past it as the statement compiles, and the SQL of one made as it runs failing past it (#498).
 */
class DurationRangeTest {

    @Test
    fun secondsPastNinePlacesAreTold() {
        for (text in listOf("PT0.0000000001S", "PT1.0000000000S", "PT-1.1234567895S", "-PT1.1234567895S", "-PT-0.0000000001S", "P1DT1H1M0.0000000001S")) {
            assertTrue(Temporals.pastNanoseconds(text), text)
            assertNull(Temporals.canonical(text, Temporal.DURATION), text)
        }
    }

    @Test
    fun secondsToNinePlacesOrAFractionOfALargerUnitAreNot() {
        for (text in listOf("PT1.123456789S", "-PT-1.123456789S", "PT1S", "P0.0000000001D", "PT0.0000000001H", "P1D", "PT1H")) assertFalse(Temporals.pastNanoseconds(text), text)
        assertEquals("PT0.00000864S", Temporals.canonical("P0.0000000001D", Temporal.DURATION))
        assertFalse(Regex(Temporals.PAST_NANOS_PATTERN).containsMatchIn("PT0.0000000001H1S"))
        assertTrue(Regex(Temporals.PAST_NANOS_PATTERN).containsMatchIn("-PT-1.0000000000S"))
    }

    private fun past(text: String) = Temporals.pastLongLength(Temporals.canonical(text, Temporal.DURATION)!!)

    // The whole seconds count, the nanoseconds left out: past Long.MAX's second by a fraction is taken, past Long.MIN's
    // is not, a negative duration's seconds being floored; and days past a Long alone are refused, as Neo4j does.
    @Test
    fun aLengthWithinALongIsTakenToEitherEnd() {
        for (text in listOf("PT9223372036854775807S", "PT-9223372036854775808S", "-PT9223372036854775808S", "P106751991167300D", "P106751991167300DT55807S", "P-106751991167300DT-55808S", "P3507324296M", "PT0S", "PT9223372036854775807.000000001S", "PT9223372036854775807.999999999S", "P1MT-2629746S")) {
            assertFalse(past(text), text)
        }
    }

    @Test
    fun aLengthPastALongIsToldByMonthsDaysAndSecondsTogether() {
        for (text in listOf("PT9223372036854775808S", "PT-9223372036854775809S", "-PT9223372036854775809S", "P106751991167301D", "P-106751991167301D", "P1M106751991167300D", "PT2562047788015216H", "P106751991167300DT55808S", "P-106751991167300DT-55809S", "P1000000000000000000Y", "PT-9223372036854775808.000000001S", "P106751991167301DT-100000S")) {
            assertTrue(past(text), text)
        }
    }

    // Neo4j's DurationValue adds the days' seconds to the months' first, checked, then the seconds: so negative seconds don't
    // bring back months and days past a Long together, and negative months do bring back days and seconds past one.
    @Test
    fun theDaysAndMonthsAreSummedBeforeTheSeconds() {
        assertTrue(past("P3507324295523M5DT-432000S"))
        assertFalse(past("P-1M106751991167300DT55808S"))
    }

    @Test
    fun aMonthCountsAsItsAverageSecondsAndAFractionOfOneAsItsDaysAndSeconds() {
        // 3507324295523 months is 348649 seconds short of a Long's end; a tenth of a month is 262974.6 seconds, a half 1314873.
        assertFalse(past("P3507324295523MT348649S"))
        assertTrue(past("P3507324295523MT348650S"))
        assertFalse(past("P3507324295523.1M"))
        assertTrue(past("P3507324295523.5M"))
        assertTrue(past("P3507324295524M"))
    }

    private fun fields(vararg pairs: Pair<String, String>) = pairs.associate { (key, value) -> key to BigDecimal.parseString(value) }

    // As the SQL of a map's fields works the duration out: years as twelve months, weeks as seven days, a fraction of a month
    // as 30.436875 days and of a day as 86400 seconds, the parts below a second as their fraction of one (#498).
    @Test
    fun aMapsFieldsMakeTheDurationTheSqlMakes() {
        assertEquals("P106751991167300D", Temporals.durationOfFields(fields("days" to "106751991167300")))
        assertEquals("P292277024626Y11M", Temporals.durationOfFields(fields("months" to "3507324295523")))
        assertEquals("P106751991167300DT12H", Temporals.durationOfFields(fields("days" to "106751991167300.5")))
        assertEquals("P1Y3M15DT10H30M0.001001001S", Temporals.durationOfFields(fields("years" to "1", "quarters" to "1", "weeks" to "2", "days" to "1", "hours" to "10", "minutes" to "30", "milliseconds" to "1", "microseconds" to "1", "nanoseconds" to "1")))
        assertEquals("P15DT5H14M33S", Temporals.durationOfFields(fields("months" to "0.5")))
        assertEquals("PT0S", Temporals.durationOfFields(emptyMap()))
    }

    private fun refusal(store: Store, cypher: String) = when (val result = CypherCompiler.compile(store, GraphOptions("g"), cypher)) {
        is Refusal -> result.message
        is Compiled -> null
    }

    // Neo4j 2026.10.1 fails each of these as it makes the duration (22N28, an overflow), and takes each at the end (#498).
    @Test
    fun aMapOfNumbersTheStatementWritesIsRefusedPastALongsLength() {
        val past = listOf(
            "{days: 106751991167301}", "{days: -106751991167301}", "{months: 3507324295524}", "{years: 292277024627}", "{weeks: 15250284452472}",
            "{days: 106751991167300, seconds: 55808}", "{days: 106751991167300, hours: 16}", "{months: 0.5, days: 106751991167300}",
            "{days: 106751991167300.9}", "{hours: 2562047788015216}", "{days: -106751991167300, seconds: -55809}",
        )
        val within = listOf(
            "{days: 106751991167300}", "{months: 3507324295523}", "{days: 106751991167300, seconds: 55807}", "{days: 106751991167300.5}",
            "{seconds: 9223372036854775807}", "{seconds: -9223372036854775808}", "{days: -106751991167300, seconds: -55808}", "{days: 1, hours: 12}",
        )
        for (store in listOf(Store.POSTGRES, Store.ORACLE, Store.SQLITE)) {
            for (map in past) assertEquals(Temporals.pastRange("duration($map)"), refusal(store, "RETURN duration($map) AS v"), "$store $map")
            for (map in within) assertNull(refusal(store, "RETURN duration($map) AS v"), "$store $map")
        }
    }

    // A field the statement works out as it runs is told as it runs, by the SQL: the compiler takes the statement.
    @Test
    fun aMapOfAFieldWorkedOutIsLeftToTheSql() {
        for (store in listOf(Store.POSTGRES, Store.ORACLE, Store.SQLITE)) {
            assertNull(refusal(store, "WITH 106751991167301 AS d RETURN duration({days: d}) AS v"), "$store")
            assertNull(refusal(store, "RETURN duration({days: 106751991167301 + 0}) AS v"), "$store")
        }
    }

    // Postgres's TRUNC and FLOOR of a whole number are of double precision, its preferred number type, which keeps 15 digits or
    // so: a duration's months as whole numbers, as a map's fields give them, made its seconds a double, so
    // duration({seconds: s}) of s = 9223372036854775807 worked out became 9223372036854780000 seconds and failed as past a
    // Long (#498). No TRUNC or FLOOR in the SQL of a duration is of whole numbers alone.
    @Test
    fun postgresTruncatesNoWholeNumberAsADouble() {
        // Each TRUNC or FLOOR whose argument, to its closing parenthesis, is whole numbers and operators alone.
        fun wholeNumbers(sql: String): String? = Regex("""(TRUNC|FLOOR)\(""").findAll(sql).map { call ->
            var depth = 1
            val end = (call.range.last + 1 until sql.length).first { i -> depth += mapOf('(' to 1, ')' to -1)[sql[i]] ?: 0; depth == 0 }
            sql.substring(call.range.first, end + 1)
        }.firstOrNull { Regex("""\w+\([0-9 *+()-]+\)""").matches(it) }
        for (cypher in listOf(
            "WITH 9223372036854775807 AS a RETURN toString(duration({seconds: a})) AS v",
            "WITH 9223372036854775807 AS a RETURN toString(duration({months: 1, seconds: a})) AS v",
            "RETURN toString(duration({seconds: 9223372036854775807})) AS v",
            "WITH 'P1D' AS s RETURN toString(duration(s) * 2) AS v",
        )) {
            val sql = (CypherCompiler.compile(Store.POSTGRES, GraphOptions("g"), cypher) as Compiled).sql
            assertEquals(null, wholeNumbers(sql), cypher)
        }
        assertEquals(null, wholeNumbers(TemporalArithmeticFunction.postgres("g")))
    }

    // The SQL each store's duration is made by tests its length, and fails it by name, where the statement can fail as it runs:
    // inline, or within the function a statement calls, Postgres's of temporal arithmetic and SQLite's host function, which
    // works it out and tests it in decimals.
    @Test
    fun theSqlOfADurationMadeAsTheStatementRunsTestsItsLength() {
        val (map, text, times, divided, sum) = listOf(
            "WITH 106751991167301 AS d RETURN duration({days: d}) AS v", "WITH 'P1D' AS s RETURN duration(s) AS v",
            "RETURN duration('P1D') * 2 AS v", "RETURN duration('P1D') / 2 AS v", "RETURN duration('P1D') + duration('P2D') AS v",
        )
        fun sql(store: Store, cypher: String) = (CypherCompiler.compile(store, GraphOptions("g"), cypher) as Compiled).sql
        for (cypher in listOf(map, text, times, divided, sum)) assertTrue(Temporals.PAST_LONG in sql(Store.ORACLE, cypher), cypher)
        for (cypher in listOf(map, text, times, divided)) assertTrue(Temporals.PAST_LONG in sql(Store.POSTGRES, cypher), cypher)
        assertTrue(TemporalArithmeticFunction.name("g") in sql(Store.POSTGRES, sum))
        assertTrue(Temporals.PAST_LONG in TemporalArithmeticFunction.postgres("g"))
        assertTrue(Temporals.PAST_LONG in TemporalArithmeticFunction.oracle("g"))
        // SQLite's whole numbers overflow to floats past a Long, so each is worked out in decimals by a host function: a map by
        // drivine_temporal's duration, which checks only the duration made, never a sum of some of its fields on the way.
        for (cypher in listOf(text, times, divided, sum)) assertTrue(TemporalArithmeticFunction.HOST in sql(Store.SQLITE, cypher), cypher)
        assertTrue("${org.drivine.cypher.store.SqliteFunctions.TEMPORAL}('duration', 'days', " in sql(Store.SQLITE, map))
        assertFalse(TemporalArithmeticFunction.HOST in sql(Store.SQLITE, map))
        assertFalse(Temporals.PAST_LONG in sql(Store.SQLITE, map))
    }
}
