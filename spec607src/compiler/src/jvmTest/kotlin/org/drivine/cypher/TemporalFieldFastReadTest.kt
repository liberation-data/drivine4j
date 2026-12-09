package org.drivine.cypher

import org.drivine.DrivineInternalApi
import org.drivine.cypher.sql.FragmentVariable
import org.drivine.cypher.sql.OracleCypherCompiler
import org.drivine.cypher.sql.PostgresCypherCompiler
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * A field worked out of a store's timestamp reads an ordinary stored value, of a year from 1000 on and none past the
 * microsecond, as it is, in a `WHEN` of its own before the others, on the stores that number a year BC otherwise. Without
 * it each row is cut to the microsecond and read as a year that may be BC, which made `dayOfWeek` 7.4 times as slow on
 * Postgres (0.54.0) with no answer changed, so no spec case can tell.
 */
@OptIn(DrivineInternalApi::class)
class TemporalFieldFastReadTest {

    /** The test of a tag's text that it is of a year from 1000 on, and holds no digit past the microsecond. */
    private val ordinary = "NOT BETWEEN '0' AND '9' THEN "
    private val cut = "[.][0-9]{6})[0-9]+"
    private val compilers = listOf(PostgresCypherCompiler("g"), OracleCypherCompiler("g"))

    /** What each ordinary `WHEN` of [sql] gives: from its `THEN` to where its own nesting ends, at the next `WHEN`, `ELSE` or `END`. */
    private fun branches(sql: String) = sql.split(ordinary).drop(1).map { rest ->
        given(rest).also { assertTrue("'v')" in it || ".v')" in it, "a branch that reads no value: $it") }
    }

    /** [sql] up to where its own nesting of `CASE` ends: what a `WHEN` gives, of the SQL after its `THEN`. */
    private fun given(sql: String): String {
        var cases = 0
        for (word in Regex("\\b(CASE|WHEN|ELSE|END)\\b").findAll(sql)) when {
            word.value == "CASE" -> cases++
            cases == 0 -> return sql.substring(0, word.range.first)
            word.value == "END" -> cases--
        }
        return sql
    }

    /** Each kind of a fraction is cut where no ordinary `WHEN` takes it: a real nanosecond would be rounded by the store's cast. */
    private fun cutsTheOthers(where: String, sql: String) {
        val others = sql.substringAfterLast(ordinary)
        for (kind in listOf("localdatetime", "datetime")) {
            val test = "= '$kind' THEN "
            assertTrue(test in others, "$where has no branch of a $kind: $sql")
            assertTrue(cut in given(others.substringAfter(test)), "$where reads a $kind uncut: $sql")
        }
    }

    private fun check(where: String, sql: String, kinds: Int) {
        val branches = branches(sql)
        assertEquals(kinds, branches.size, "$where: $sql")
        for (branch in branches) {
            assertFalse(cut in branch, "$where cuts an ordinary value: $branch")
            assertFalse("g_era(" in branch || "g_held(" in branch, "$where reads an ordinary value as one that may be BC: $branch")
        }
        cutsTheOthers(where, sql)
    }

    @Test
    fun `a field of a stored value reads an ordinary one as it is, as a fragment and in a statement`() {
        val fields = mapOf("dayOfWeek" to 3, "week" to 3, "quarter" to 3, "ordinalDay" to 3, "weekYear" to 3, "dayOfQuarter" to 3, "weekDay" to 3, "epochSeconds" to 3, "epochMillis" to 3)
        for (compiler in compilers) for ((field, kinds) in fields) {
            val where = "${compiler::class.simpleName}, $field"
            check(where, compiler.value("n.at.$field", mapOf("n" to FragmentVariable.Node("n_"))).terms.single(), kinds)
            check(where, compiler.compile("MATCH (n:N) RETURN n.at.$field").sql, kinds)
        }
    }

    @Test
    fun `a stored moment moved by a duration the statement writes reads an ordinary one as it is on Postgres, and parses no duration`() {
        for (duration in listOf("P1DT2H", "P1M", "-PT0.5S", "PT0.000000001S")) for (sign in listOf("+", "-")) {
            val cypher = "MATCH (n:N) RETURN n.at $sign duration('$duration')"
            // Inline, as the store's function of temporal arithmetic holds it, which a statement calls (drivine-cypher-spec#448).
            val sql = PostgresCypherCompiler("g").apply { inlineTemporalArithmetic = true }.compile(cypher).sql
            // Of a date, and a local and a zoned moment.
            assertEquals(3, branches(sql).size, "$cypher: $sql")
            for (branch in branches(sql)) {
                assertTrue("CAST(" in branch && "'v')" in branch, "$cypher reads no value: $branch")
                assertFalse(cut in branch, "$cypher cuts an ordinary value: $branch")
                assertFalse("g_held(" in branch, "$cypher reads an ordinary value as one that may be BC: $branch")
                assertFalse("{1,3}" in branch, "$cypher reads the nanoseconds past an ordinary value's microsecond: $branch")
            }
            cutsTheOthers(cypher, sql)
            assertFalse("regexp_match(CAST('" in sql, "$cypher parses the duration it was given as it runs: $sql")
        }
    }

    @Test
    fun `beside a duration the statement works out a stored moment has no branch of its own, which would make the SQL longer`() {
        for (duration in listOf("duration({days: n.k})", "duration(\$d)")) {
            val sql = PostgresCypherCompiler("g").compile("MATCH (n:N) RETURN n.at + $duration", mapOf("d" to "P1D")).sql
            assertTrue(branches(sql).size <= 1, "$duration: ${branches(sql).size} branches")
        }
    }

    @Test
    fun `an epoch read of an ordinary value reads no nanoseconds past the microsecond`() {
        for (compiler in compilers) for (field in listOf("epochSeconds", "epochMillis")) {
            val sql = compiler.value("n.at.$field", mapOf("n" to FragmentVariable.Node("n_"))).terms.single()
            for (branch in branches(sql)) assertFalse("{1,3}" in branch || "0.000000001" in branch, "${compiler::class.simpleName}: $branch")
        }
    }
}
