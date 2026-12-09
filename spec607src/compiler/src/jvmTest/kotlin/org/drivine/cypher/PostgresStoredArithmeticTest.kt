package org.drivine.cypher

import org.drivine.cypher.sql.OracleCypherCompiler
import org.drivine.cypher.sql.PostgresCypherCompiler
import org.drivine.cypher.sql.SqliteCypherCompiler
import org.drivine.cypher.sql.TemporalArithmeticFunction
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * On Postgres, a `+` or `-` of temporal values is the store's function's call, `g_temporal_arith`, where its kinds are known
 * too: inline, the planner costs that SQL high enough to compile it with JIT, which took minutes and gigabytes over a thousand
 * rows (drivine-cypher-spec#448). A value that calls it is worked out once for each row: bound however short it is, and kept
 * apart where an aggregate, a sort or a `WHERE` reads it, which copied it into each place it read the value and called the
 * function about seven times a row (#511). A `WITH` whose value nothing after it reads so is not kept apart, so a condition
 * on another of its values is still met first and a `LIMIT` still works the value out only for the rows it keeps. So is
 * `duration.between`, `inMonths`, `inDays` and `inSeconds`, which the function works out too.
 */
class PostgresStoredArithmeticTest {
    private val postgres = PostgresCypherCompiler("g")
    private fun sql(cypher: String) = postgres.compile(cypher).sql
    private fun calls(sql: String) = Regex("g_temporal_arith\\(").findAll(sql).count()
    private val keptApart = "kept OFFSET 0"

    @Test
    fun `temporal values added or taken away are the store's function's call, once`() {
        listOf(
            "MATCH (n:T) RETURN n.born + duration('P1DT2H')",
            "MATCH (n:T) RETURN n.born - duration('P1M')",
            "MATCH (n:T) RETURN n.d + duration('PT1H')",
            "MATCH (n:T) RETURN duration('PT1H') + n.born",
            "MATCH (n:T) RETURN date(n.s) + duration('P1D')",
            "MATCH (n:T) RETURN n.born + n.d",
            "RETURN date('2024-01-31') + duration('P1M')",
            "MATCH (n:T) RETURN duration.between(n.born, n.other)",
            "MATCH (n:T) RETURN duration.between(date(n.s), localdatetime('2025-01-01T00:00'))",
            "MATCH (n:T) RETURN duration.inMonths(n.born, n.other), 1",
            "MATCH (n:T) RETURN duration.inDays(n.born, date('2025-01-01'))",
            "MATCH (n:T) RETURN duration.inSeconds(n.born, n.other)",
        ).forEach { cypher -> assertEquals(1, calls(sql(cypher)), cypher) }
    }

    @Test
    fun `a side of a kind the statement knows beside one read from the store is the function's call too, and a sum falls back to adding the two`() {
        listOf(
            "MATCH (n:T) RETURN duration('P1D') - n.d" to false,
            "MATCH (n:T) RETURN date('2024-01-01') + n.d" to true,
            "MATCH (n:T) RETURN date('2024-01-01') - n.d" to false,
            "MATCH (n:T) RETURN n.d + date('2024-01-01')" to true,
            "MATCH (n:T) RETURN duration('P1D') + date('2024-01-01')" to false,
            "MATCH (n:T) RETURN duration('P1D') + duration('PT1H')" to false,
            "MATCH (n:T) RETURN [1] + date('2024-01-01')" to true,
            "MATCH (n:T) RETURN n.born + duration('P1D')" to true,
            "MATCH (n:T) RETURN duration('P1D') + n.born" to true,
        ).forEach { (cypher, added) ->
            val sql = sql(cypher)
            assertEquals(1, calls(sql), cypher)
            assertEquals(added, "COALESCE(CASE WHEN" in sql, cypher)
            // The function is called only where the side read from the store is a tag of the kind it reads, so a list or a text
            // reaches the sum, not the function, which fails on it.
            if (added) assertTrue(Regex("COALESCE\\(CASE WHEN [^\n]*'\\\$t'[^\n]* THEN g_temporal_arith\\(").containsMatchIn(sql), cypher)
        }
    }

    @Test
    fun `a sort by an item that calls the function, written out as the item, sorts by the item, calling it once`() {
        listOf(
            "MATCH (n:T) RETURN n.born + n.d AS s ORDER BY n.born + n.d LIMIT 3",
            "MATCH (n:T) RETURN n.born + n.d ORDER BY n.born + n.d LIMIT 3",
            "MATCH (n:T) RETURN n.k AS k, n.born + n.d AS s ORDER BY n.born + n.d DESC, k LIMIT 3",
        ).forEach { cypher ->
            val sql = sql(cypher)
            assertEquals(1, calls(sql), cypher)
            assertTrue(keptApart in sql, cypher)
        }
    }

    @Test
    fun `a statement's costly columns are not read as costly by the next statement compiled`() {
        val compiler = PostgresCypherCompiler("g")
        compiler.compile("MATCH (n:T) WITH n, n.born + n.d AS x RETURN toString(x)")
        assertFalse(keptApart in compiler.compile("MATCH (n:T) WITH n, n.k AS x RETURN min(x)").sql)
    }

    @Test
    fun `the store's function's own bodies are the inline SQL, and call no function`() {
        val function = TemporalArithmeticFunction.postgres("g")
        assertEquals(0, calls(function.substringAfter(" AS ")))
        // Read over the function's arguments, not a statement's parameters, which the body has none of.
        assertFalse("\$_cy" in function)
        assertTrue("make_interval" in function)
        listOf("between", "months", "days", "seconds").forEach { assertTrue("IF cy_op = ''$it'' THEN" in function, it) }
    }

    @Test
    fun `an aggregate, a sort or a WHERE that reads a value of the call reads it kept apart`() {
        listOf(
            "MATCH (n:T) RETURN toString(min(n.born + n.d))",
            "MATCH (n:T) RETURN toString(min(n.born + duration('P1DT2H')))",
            "MATCH (n:T) WITH n.born + duration('P1DT2H') AS x RETURN toString(min(x)) + ' ' + toString(max(x))",
            "MATCH (n:T) WITH n.born + n.d AS x RETURN size(collect(x))",
            "MATCH (n:T) WITH n.born + n.d AS x RETURN toString(x) ORDER BY x LIMIT 1",
            "MATCH (n:T) WITH n, n.born + n.d AS x RETURN n.k, toString(x) ORDER BY x DESC LIMIT 3",
            "MATCH (n:T) RETURN toString(n.born + n.d) AS s ORDER BY s LIMIT 3",
            "MATCH (n:T) RETURN n.k ORDER BY n.born + n.d LIMIT 3",
            "MATCH (n:T) RETURN n.k ORDER BY toString(n.born + n.d) LIMIT 3",
            "MATCH (n:T)-[*1..3]->(m) RETURN m.k ORDER BY m.born + duration('P1D') LIMIT 3",
            "MATCH (n:T) WITH n.born + n.d AS x WHERE x > localdatetime('2024-03-12') RETURN count(*)",
            "MATCH (n:T) RETURN toString(min(duration.between(n.born, n.other)))",
            "MATCH (n:T) RETURN max(duration.inSeconds(n.born, n.other).seconds)",
            "MATCH (n:T) WITH duration.between(n.born, n.other) AS b RETURN toString(b) ORDER BY b LIMIT 1",
        ).forEach { cypher ->
            val sql = sql(cypher)
            assertEquals(1, calls(sql), cypher)
            assertTrue(keptApart in sql, cypher)
        }
    }

    @Test
    fun `a value passed on by a WITH is costly where a later WHERE reads it, and once kept apart, read as any other`() {
        listOf(
            "MATCH (n:T) WITH n.born + n.d AS x WITH x WHERE x > localdatetime('2024-03-12') RETURN toString(x)",
            "MATCH (n:T) WITH n.born + n.d AS x WHERE x > localdatetime('2024-01-01') OR x IS NULL RETURN count(*)",
            "MATCH (n:T) WITH n.born + n.d AS x WHERE x > localdatetime('2024-03-12') RETURN toString(x) ORDER BY x",
        ).forEach { cypher ->
            val sql = sql(cypher)
            assertEquals(1, calls(sql), cypher)
            assertEquals(1, Regex(keptApart).findAll(sql).count(), cypher)
        }
    }

    @Test
    fun `a WITH whose value is read only after a condition or a LIMIT on another, or beside a condition on another, is not kept apart`() {
        listOf(
            "MATCH (n:T) WITH n, n.born + n.d AS x WHERE n.k = 5 RETURN toString(x)",
            "MATCH (n:T) WITH n, n.born + n.d AS x ORDER BY n.k LIMIT 3 RETURN toString(x)",
            "MATCH (n:T) WITH n, n.born + n.d AS x RETURN toString(x) ORDER BY n.k LIMIT 3",
            "MATCH (n:T) RETURN toString(n.born + duration('P1D')) ORDER BY n.k LIMIT 3",
            "MATCH (n:T) WITH n, n.born + n.d AS x WHERE x > localdatetime('2024-03-12') AND n.k = 5 RETURN toString(x)",
        ).forEach { cypher ->
            val sql = sql(cypher)
            assertEquals(1, calls(sql), cypher)
            assertFalse(keptApart in sql, cypher)
        }
    }

    @Test
    fun `reads, aggregates and sorts of no temporal arithmetic compile as they did`() {
        listOf(
            "MATCH (n:T) RETURN n",
            "MATCH (n:T) RETURN min(n.born), max(n.born)",
            "MATCH (n:T) RETURN n.born ORDER BY n.born",
            "MATCH (n:T)-[r]->(m) WITH n, count(r) AS c, sum(m.x) AS s, avg(m.y) AS a RETURN n.k, c, s, a ORDER BY c DESC LIMIT 20",
            "MATCH (n:T) RETURN n.born.year, n.d.days, date(n.born) < date('2025-01-01')",
        ).forEach { cypher ->
            val sql = sql(cypher)
            assertEquals(0, calls(sql), cypher)
            assertFalse(keptApart in sql, cypher)
        }
    }

    @Test
    fun `a write that moves a temporal value calls the store's function`() {
        val sql = sql("MATCH (n:T) SET n.later = n.born + duration('P1D')")
        assertTrue(sql.startsWith("CREATE OR REPLACE FUNCTION pg_temp.drivine_cypher_"))
        assertEquals(1, calls(sql))
    }

    @Test
    fun `Oracle and SQLite work temporal arithmetic out as they did, kept apart nowhere`() {
        val cypher = "MATCH (n:T) WITH n.born + duration('P1DT2H') AS x RETURN min(x)"
        listOf(OracleCypherCompiler("g").compile(cypher).sql, SqliteCypherCompiler("g").compile(cypher).sql).forEach { sql ->
            assertFalse(keptApart in sql)
            assertTrue("make_interval" !in sql)
        }
        assertFalse("drivine_temporal_arithmetic(" in SqliteCypherCompiler("g").compile("RETURN date('2024-01-31') + duration('P1M')").sql)
    }
}
