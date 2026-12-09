package org.drivine.cypher

import org.drivine.cypher.sql.OracleCypherCompiler
import org.drivine.cypher.sql.PostgresCypherCompiler
import org.drivine.cypher.sql.SqliteCypherCompiler
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * On Oracle, a `CALL { … }` query that keeps its rows distinct is not decorrelated (`NO_DECORRELATE`): so rewritten, a value of
 * the row's own `UNWIND` it kept distinct was read as null (drivine4j#502). What the stores give is the spec's, in
 * `queries.yaml` ("DISTINCT in a CALL").
 */
class OracleCalledDistinctTest {

    /** The hints of each `CALL { … }` query of [sql], the outermost first. */
    private fun calledHints(sql: String) = Regex("""LATERAL \(\n\s*SELECT /\*\+ (.*?) \*/ \* FROM \(""").findAll(sql).map { it.groupValues[1] }.toList()

    @Test
    fun `a CALL that keeps its rows distinct is not decorrelated, one in it too`() {
        listOf(
            "UNWIND [1, 1, 2] AS i CALL (i) { WITH DISTINCT i RETURN i AS j } RETURN i, j" to listOf("NO_MERGE NO_DECORRELATE"),
            "UNWIND [1, 1, 2] AS i CALL (i) { RETURN DISTINCT i AS j } RETURN i, j" to listOf("NO_MERGE NO_DECORRELATE"),
            "UNWIND [1, 1, 2] AS i OPTIONAL CALL (i) { UNWIND [i, i] AS y WITH DISTINCT y RETURN y AS j } RETURN i, j" to listOf("NO_MERGE NO_DECORRELATE"),
            // Its `SELECT DISTINCT` holds a hint of its own: `SELECT /*+ CARDINALITY(u2 10) */ DISTINCT`.
            "UNWIND [1, 1, 2] AS i CALL (i) { UNWIND [i, i] AS y MATCH (n:Person) WHERE id(n) = y RETURN DISTINCT y AS j } RETURN i, j" to
                listOf("NO_MERGE NO_DECORRELATE"),
            "UNWIND [1, 1, 2] AS i CALL (i) { CALL (i) { WITH DISTINCT i RETURN i AS j } RETURN j } RETURN i, j" to
                listOf("NO_MERGE NO_DECORRELATE", "NO_MERGE NO_DECORRELATE"),
            "UNWIND [1, 1, 2] AS i CALL (i) { CALL (i) { WITH DISTINCT i RETURN i AS j } RETURN j } CALL (i) { RETURN i AS k } RETURN i, j, k" to
                listOf("NO_MERGE NO_DECORRELATE", "NO_MERGE NO_DECORRELATE", "NO_MERGE"),
            "UNWIND [1, 1, 2] AS i CALL (i) { WITH DISTINCT i RETURN i AS j UNION WITH DISTINCT i RETURN i * 10 AS j } RETURN i, j" to
                listOf("NO_MERGE NO_DECORRELATE"),
        ).forEach { (cypher, hints) -> assertEquals(hints, calledHints(OracleCypherCompiler("g").compile(cypher).sql), cypher) }
    }

    @Test
    fun `a CALL whose DISTINCT keeps the order of its rows is not decorrelated`() {
        // drivine-cypher-spec#316 numbers such rows and groups them, in no SELECT DISTINCT: that is told by its text too.
        listOf(
            "UNWIND [1, 1, 2] AS i CALL (i) { UNWIND [i, i] AS y WITH DISTINCT y RETURN y AS j } RETURN i, j" to listOf("NO_MERGE NO_DECORRELATE"),
            "UNWIND [1, 1, 2] AS i CALL (i) { UNWIND [i, i] AS y RETURN DISTINCT y AS j } RETURN i, j" to listOf("NO_MERGE NO_DECORRELATE"),
            "UNWIND [1, 1, 2] AS i CALL (i) { CALL (i) { UNWIND [i, i] AS y WITH DISTINCT y RETURN y AS j } RETURN j } CALL (i) { RETURN i AS k } RETURN i, j, k" to
                listOf("NO_MERGE NO_DECORRELATE", "NO_MERGE NO_DECORRELATE", "NO_MERGE"),
            "UNWIND [1, 1, 2] AS i CALL (i) { RETURN i AS j, COUNT { UNWIND [i, i] AS y WITH DISTINCT y LIMIT 1 RETURN y } AS n } RETURN i, j, n" to
                listOf("NO_MERGE NO_DECORRELATE"),
        ).forEach { (cypher, hints) ->
            val sql = OracleCypherCompiler("g").compile(cypher).sql
            assertTrue("ROW_NUMBER() OVER (ORDER BY" in sql, cypher)
            assertFalse(Regex("""\bSELECT (?:/\*\+ .*? \*/ )?DISTINCT\b""").containsMatchIn(sql), cypher)
            assertEquals(hints, calledHints(sql), cypher)
        }
    }

    @Test
    fun `a query kept apart that holds a DISTINCT keeping its order deeper in is not decorrelated either`() {
        // The WITH that passes the path on is kept apart, its query holding the numbered DISTINCT before it, as one holding a
        // SELECT DISTINCT at any depth is hinted.
        val cypher = "UNWIND [1, 1, 2] AS i CALL (i) { UNWIND [i, i] AS y WITH DISTINCT y MATCH p = (n) WHERE id(n) = y WITH p, y RETURN y AS j } RETURN i, j"
        val sql = OracleCypherCompiler("g").compile(cypher).sql
        val hints = Regex("""SELECT /\*\+ (NO_MERGE.*?) \*/ \* FROM \(""").findAll(sql).map { it.groupValues[1] }.toList()
        assertEquals(listOf("NO_MERGE NO_DECORRELATE", "NO_MERGE NO_DECORRELATE"), hints, sql)
    }

    @Test
    fun `a CALL that keeps a row whose item may be NaN apart is not decorrelated either`() {
        // drivine4j#685 numbers such a row apart beside its SELECT DISTINCT: the hint is kept.
        val nan = mapOf("p" to Double.NaN)
        listOf(
            "UNWIND [\$p, \$p, 1.0] AS i CALL (i) { WITH DISTINCT i RETURN i AS j } RETURN i, j",
            "UNWIND [0.0, 0.0, 1.0] AS z CALL (z) { RETURN DISTINCT z / z AS v } RETURN z, v",
            "UNWIND [0.0, 1.0] AS z CALL (z) { UNWIND [z / z, z / z] AS y WITH DISTINCT y RETURN count(*) AS c } RETURN z, c",
        ).forEach { cypher ->
            val sql = OracleCypherCompiler("g").compile(cypher, nan).sql
            // Or, kept by its value in a GROUP BY of its items, by a key of its own (drivine-cypher-spec#547).
            assertTrue(" AS d1" in sql || "RAWTOHEX(UUID())" in sql.substringAfter("GROUP BY"), cypher)
            assertEquals(listOf("NO_MERGE NO_DECORRELATE"), calledHints(sql), cypher)
            // Whether the row is NaN binds no value in a subquery: one so bound beside the DISTINCT read the outer row's
            // values as null on Oracle, hinted or not, as `RETURN DISTINCT z / z AS v` did.
            // Kept by its value, where it may be a number, the row's d1 is read again by the query that groups the rows.
            sql.lines().filter { " AS d1" in it }.forEach { assertFalse(Regex("""\) sh\d+\)""").containsMatchIn(it), cypher) }
        }
    }

    @Test
    fun `a CALL that groups a value that may be a number by its value is not decorrelated either`() {
        // Its item worked out of its group, a DISTINCT written as a GROUP BY or a group, is told by its text (drivine-cypher-spec#547).
        listOf(
            "MATCH (n:K) CALL (n) { MATCH (m:K) WHERE m.i = n.i RETURN DISTINCT m.k AS k } RETURN n.i, k",
            "MATCH (n:K) CALL (n) { MATCH (m:K) WHERE m.i = n.i RETURN m.k AS k, count(*) AS c } RETURN n.i, k, c",
        ).forEach { cypher ->
            val sql = OracleCypherCompiler("g").compile(cypher).sql
            assertTrue(" IS NOT NULL THEN CASE WHEN MIN(" in sql, cypher)
            assertEquals(listOf("NO_MERGE NO_DECORRELATE"), calledHints(sql), cypher)
        }
    }

    @Test
    fun `a CALL that keeps nothing distinct, or only what it counts, is decorrelated as before`() {
        listOf(
            "UNWIND [1, 1, 2] AS i CALL (i) { WITH i AS v RETURN v AS j } RETURN i, j",
            "UNWIND [1, 1, 2] AS i CALL (i) { RETURN count(DISTINCT i) AS j } RETURN i, j",
            "MATCH (p:Person) CALL (p) { MATCH (p)-[:KNOWS]->(f) RETURN f.name AS friend } RETURN p.name, friend",
        ).forEach { cypher -> assertEquals(listOf("NO_MERGE"), calledHints(OracleCypherCompiler("g").compile(cypher).sql), cypher) }
    }

    @Test
    fun `Postgres and SQLite give no hint`() {
        val cypher = "UNWIND [1, 1, 2] AS i CALL (i) { WITH DISTINCT i RETURN i AS j } RETURN i, j"
        listOf(PostgresCypherCompiler("g"), SqliteCypherCompiler("g")).forEach { compiler ->
            assertFalse("NO_DECORRELATE" in compiler.compile(cypher).sql, compiler::class.simpleName)
        }
    }
}
