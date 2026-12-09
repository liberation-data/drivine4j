package org.drivine.cypher

import org.drivine.cypher.sql.OracleCypherCompiler
import org.drivine.cypher.sql.PostgresCypherCompiler
import org.drivine.cypher.sql.SqliteCypherCompiler
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * On Oracle, a value the statement works out by temporal arithmetic inline is kept apart, by `NO_MERGE`, where an aggregate,
 * a sort or a `WHERE` reads it (drivine-cypher-spec#514). Merged into the query that read it, its SQL, some 26 KB for a moved
 * moment, was written out again at each read, a `min()`'s kind tests and sort key among them, and Oracle took 105 seconds to
 * plan `min()` of a moved moment over three rows, 92 of them in `EXPLAIN PLAN` alone: `oracle/moved-min/merged.sql` is the
 * SQL it was given, for the graph g. Kept apart, it plans in under a second. A `WITH` whose value is read only after a
 * condition or a `LIMIT` on another of its values is not kept apart, so the condition is met first and the value worked out
 * only for the rows kept, as on Postgres (#448). No report to Oracle: the compiler works around it.
 */
class OracleMovedApartTest {
    private val oracle = OracleCypherCompiler("g", nullsEqualStored = true, eraStored = true)

    /** How many queries [sql] keeps apart above its scan of the node table, where the moved value is made. */
    private fun keptApart(sql: String): Int {
        val lines = sql.lines()
        val scan = lines.indexOfFirst { it.trim().startsWith("FROM g_node n1") }
        assertTrue(scan >= 0, sql.take(400))
        return lines.take(scan).count { it.trim().startsWith("SELECT /*+ NO_MERGE") }
    }

    private val moved = "MATCH (n:CyTemporal) WITH n.born + duration('P1DT2H') AS x"

    @Test
    fun `the SQL Oracle took minutes to plan merged the moved value into the min that read it`() {
        val merged = requireNotNull(javaClass.getResource("/oracle/moved-min/merged.sql")) { "merged.sql" }.readText()
        assertEquals(0, keptApart(merged))
        assertTrue(keptApart(oracle.compile("$moved RETURN toString(min(x))").sql) > 0)
    }

    @Test
    fun `an aggregate, a sort or a WHERE that reads a moved value reads it kept apart`() {
        listOf(
            "$moved RETURN toString(min(x))",
            "$moved RETURN min(x)",
            "$moved RETURN toString(min(x)) + ' ' + toString(max(x))",
            "$moved RETURN min(x) = max(x)",
            "$moved RETURN size(collect(x))",
            "$moved RETURN toString(x) ORDER BY x LIMIT 1",
            "MATCH (n:CyTemporal) WITH n, n.born - duration('P1M') AS x RETURN n.id ORDER BY x DESC",
            "MATCH (n:CyTemporal) WITH n.born + duration('P1D') AS x WHERE x > localdatetime('2024-02-10T00:00') RETURN count(*)",
            "MATCH (n:CyTemporal) RETURN toString(min(n.born + duration('P1D')))",
            "MATCH (n:CyTemporal) WITH n.d + duration('PT1H') AS x RETURN min(x)",
            "MATCH (n:CyTemporal) RETURN toString(min(duration.between(n.born, localdatetime('2025-01-01T00:00'))))",
        ).forEach { cypher -> assertTrue(keptApart(oracle.compile(cypher).sql) > 0, cypher) }
    }

    @Test
    fun `a moved value read after a condition or a LIMIT on another value, or read as it is, is not kept apart`() {
        listOf(
            "$moved RETURN toString(x)",
            "MATCH (n:CyTemporal) WITH n, n.born + duration('P1D') AS x WHERE n.id = 'a' RETURN toString(x)",
            "MATCH (n:CyTemporal) WITH n, n.born + duration('P1D') AS x ORDER BY n.id LIMIT 2 RETURN toString(x)",
            "MATCH (n:CyTemporal) RETURN toString(n.born + duration('P1D')) ORDER BY n.id LIMIT 3",
            "MATCH (n:CyTemporal) RETURN min(n.born), max(n.born)",
            "MATCH (n:CyTemporal) RETURN n.id ORDER BY n.born",
        ).forEach { cypher -> assertEquals(0, keptApart(oracle.compile(cypher).sql), cypher) }
    }

    @Test
    fun `a moved value is kept apart once, not twice where Oracle keeps a query apart already`() {
        listOf(
            "$moved RETURN toString(min(x))",
            // A WITH that passes a path on is kept apart already (#537), and so is not kept apart again for its WHERE.
            "MATCH p = (n:CyTemporal) WITH p, n.born + duration('P1D') AS x WHERE x > localdatetime('2024-02-10T00:00') RETURN count(*)",
        ).forEach { cypher ->
            val sql = oracle.compile(cypher).sql
            assertEquals(1, keptApart(sql), "$cypher: " + sql.lines().filter { it.trim().startsWith("SELECT /*+ NO_MERGE") })
        }
    }

    @Test
    fun `Postgres and SQLite keep nothing apart for it by NO_MERGE`() {
        listOf(PostgresCypherCompiler("g"), SqliteCypherCompiler("g")).forEach { compiler ->
            assertTrue("NO_MERGE" !in compiler.compile("$moved RETURN toString(min(x))").sql, compiler::class.simpleName)
        }
    }
}
