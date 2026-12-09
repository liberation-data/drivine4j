package org.drivine.cypher

import org.drivine.cypher.sql.OracleCypherCompiler
import org.drivine.cypher.sql.PostgresCypherCompiler
import org.drivine.cypher.sql.SqliteCypherCompiler
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * drivine-cypher-spec#316: a `DISTINCT` of rows that come in an order keeps each row where the first of its kind came, as Neo4j
 * keeps it, where that order can be seen: its rows are numbered in their order and grouped, each ordered by its least number.
 * A `SELECT DISTINCT` keeps no order: Oracle hashes or sorts its rows, and Postgres may. What the stores give is the spec's, in
 * `queries.yaml` ("An ordered DISTINCT keeps the first row of each kind where it came"): this runs those steps on SQLite in memory, and pins the SQL.
 */
class DistinctKeepsOrderTest {

    private val compilers = listOf(PostgresCypherCompiler("g"), OracleCypherCompiler("g"), SqliteCypherCompiler("g"))

    /** Each row's result [cypher] gives on SQLite in memory, as its JSON text. */
    private fun sqlite(cypher: String): List<String> = SqliteHost.connection().use { c ->
        val compiled = SqliteCypherCompiler("g").compile(cypher)
        val sql = compiled.parameters.entries.sortedByDescending { it.key.length }.fold(compiled.sql) { text, (name, value) ->
            text.replace("\$$name", if (value == null) "NULL" else if (value is Number) value.toString() else "'" + value.toString().replace("'", "''") + "'")
        }
        c.createStatement().use { s -> s.executeQuery(sql).use { r -> buildList { while (r.next()) add(r.getString(1)) } } }
    }

    /** Whether [sql] numbers its rows to keep them distinct in their order. */
    private fun numbered(sql: String) = "ROW_NUMBER() OVER (ORDER BY" in sql && Regex("""MIN\(q\d+\.rn\) AS o1""").containsMatchIn(sql)

    /**
     * Whether [sql] keeps its rows distinct as a DISTINCT in no order seen does: a `SELECT DISTINCT`, or, where an item may be a
     * number, on SQLite its rows numbered as they come and grouped by the items' values (drivine-cypher-spec#315), and on Oracle
     * a GROUP BY of the items' values, each worked out of its group (#547).
     */
    private fun distinctAsBefore(compiler: Any, sql: String) = "SELECT DISTINCT" in sql ||
        compiler is SqliteCypherCompiler && "ROW_NUMBER() OVER (" in sql && Regex("""GROUP BY CASE WHEN json_type\(q\d+\.c1\) IN \('integer', 'real'\)""").containsMatchIn(sql) ||
        compiler is OracleCypherCompiler && "ROW_NUMBER" !in sql && Regex("""COALESCE\(CASE WHEN .* IS NULL THEN .* END, CASE WHEN .* IS NOT NULL THEN CASE WHEN MIN\(""").containsMatchIn(sql)

    /** Scrambled: 2,000 rows in an order no key sorts, so a store that hashes or sorts the distinct rows gives others. */
    private val ordered = "UNWIND range(1, 2000) AS i WITH i ORDER BY (i * 7919) % 2000"
    private val unwound = "UNWIND [i IN range(1, 2000) | (i * 7919) % 2000] AS r"

    @Test
    fun `on SQLite each step gives the rows Neo4j 2026_10_1 gives`() {
        val first37 = "2, 14, 26, 1, 13, 25, 0, 12, 24, 36, 11, 23, 35, 10, 22, 34, 9, 21, 33, 8, 20, 32, 7, 19, 31, 6, 18, 30, 5, 17, 29, 4, 16, 28, 3, 15, 27"
        mapOf(
            "$ordered WITH DISTINCT i % 37 AS k LIMIT 5 RETURN k" to "2, 14, 26, 1, 13",
            "$ordered WITH DISTINCT i % 37 AS k SKIP 32 RETURN k" to "16, 28, 3, 15, 27",
            "$ordered WITH DISTINCT i % 37 AS k RETURN collect(k)" to "[$first37]",
            "$unwound WITH DISTINCT r % 37 AS k LIMIT 5 RETURN k" to "32, 25, 18, 11, 4",
            "$ordered RETURN DISTINCT i % 37 AS k" to first37,
            "$ordered RETURN DISTINCT i % 37 AS k LIMIT 5" to "2, 14, 26, 1, 13",
            "UNWIND range(1, 2000) AS i WITH i ORDER BY (i * 7919) % 2000 DESC WITH DISTINCT i % 37 AS k, i % 2 AS p LIMIT 5 RETURN k, p" to
                "[25, 1], [13, 0], [1, 1], [26, 0], [14, 1]",
            "CALL { $unwound RETURN DISTINCT r % 37 AS k } RETURN k LIMIT 5" to "32, 25, 18, 11, 4",
            "UNWIND [1, 2] AS j CALL (j) { $unwound WITH DISTINCT (r + j) % 37 AS k LIMIT 3 RETURN k } RETURN j, k" to
                "[1, 33], [1, 26], [1, 19], [2, 34], [2, 27], [2, 20]",
            "$ordered WITH DISTINCT i % 37 AS k RETURN count(k), sum(k)" to "[37, 666]",
            "$ordered WITH DISTINCT i % 37 AS k WITH k LIMIT 5 RETURN collect(k)" to "[2, 14, 26, 1, 13]",
            "$ordered WITH DISTINCT i % 37 AS k WITH k, 1 AS one RETURN k LIMIT 6" to "2, 14, 26, 1, 13, 25",
            "$ordered WITH DISTINCT i % 37 AS k RETURN head(collect(k))" to "2",
            "$ordered RETURN DISTINCT i % 37 AS k LIMIT 3 UNION ALL $ordered RETURN DISTINCT i % 5 AS k" to "2, 14, 26, 0, 4, 3, 2, 1",
            "UNWIND range(1, 2000) AS i WITH i ORDER BY (i * 7919) % 2000 DESC LIMIT 100 WITH i, 1 AS one WITH DISTINCT i % 37 AS k LIMIT 5 RETURN k" to
                "25, 13, 1, 26, 14",
            // "DISTINCT keeps the order its rows come in", a few rows of maps.
            "UNWIND [{k: 3}, {k: 1}, {k: 2}, {k: 1}] AS m WITH m ORDER BY m.k DESC WITH DISTINCT m.k AS k RETURN collect(k)" to "[3, 2, 1]",
            "UNWIND [{k: 3}, {k: 1}, {k: 2}, {k: 1}] AS m WITH m ORDER BY m.k DESC WITH DISTINCT m.k AS k LIMIT 2 RETURN collect(k)" to "[3, 2]",
        ).forEach { (cypher, rows) ->
            assertEquals(rows, sqlite(cypher).joinToString(", ") { it.replace(",", ", ") }, cypher)
        }
    }

    @Test
    fun `a DISTINCT whose order is seen numbers its rows on every store`() {
        listOf(
            "$ordered WITH DISTINCT i % 37 AS k LIMIT 5 RETURN k",
            "$ordered WITH DISTINCT i % 37 AS k SKIP 32 RETURN k",
            "$ordered WITH DISTINCT i % 37 AS k RETURN collect(k)",
            "$ordered WITH DISTINCT i % 37 AS k RETURN size(collect(k)) AS n",
            "$unwound WITH DISTINCT r % 37 AS k LIMIT 5 RETURN k",
            "$ordered RETURN DISTINCT i % 37 AS k",
            "$ordered WITH DISTINCT i % 37 AS k WITH k LIMIT 5 RETURN collect(k)",
            "$ordered WITH DISTINCT i % 37 AS k WITH k ORDER BY k % 2 RETURN k",
            "$ordered WITH DISTINCT i % 37 AS k MATCH (n) WHERE n.k = k RETURN n.k",
            "$ordered WITH DISTINCT i % 37 AS k CALL (k) { RETURN k * 2 AS d } RETURN count(d)",
            "CALL { $unwound RETURN DISTINCT r % 37 AS k } RETURN count(k)",
            "UNWIND [1, 2] AS j CALL (j) { $unwound WITH DISTINCT (r + j) % 37 AS k LIMIT 3 RETURN k } RETURN j, k",
            // Its own LIMIT sees the order, even where nothing after it does.
            "RETURN COUNT { $unwound RETURN DISTINCT r % 37 AS k LIMIT 3 } AS n",
            // A write reads the rows in their order.
            "UNWIND [3, 1, 3] AS x WITH DISTINCT x CREATE (:N {x: x})",
            // The rows a WITH passes on are returned in their order; so is what reads collect()'s list.
            "$ordered WITH DISTINCT i % 37 AS k WITH k, 1 AS one RETURN k",
            "$ordered WITH DISTINCT i % 37 AS k WITH k WHERE k > 20 RETURN k",
            "$ordered WITH DISTINCT i % 37 AS k RETURN head(collect(k))",
            "$ordered WITH DISTINCT i % 37 AS k RETURN collect(k)[1..3], last(collect(k))",
            "$ordered WITH DISTINCT i % 37 AS k RETURN [x IN collect(k) WHERE x > 30]",
            "$ordered WITH DISTINCT i % 37 AS k RETURN collect(DISTINCT k)",
            "$ordered WITH DISTINCT i % 37 AS k RETURN count(*), collect(k)",
            "$ordered WITH DISTINCT i % 37 AS k WITH collect(k) AS ks UNWIND ks AS x RETURN x",
            "$ordered WITH DISTINCT i % 37 AS k OPTIONAL MATCH (n {k: k}) RETURN k",
            "$ordered RETURN DISTINCT i % 37 AS k UNION ALL RETURN 99 AS k",
            "$ordered WITH DISTINCT [i % 37, {a: i % 2}] AS k RETURN k",
            "UNWIND [3, 1, 3, 2] AS x WITH DISTINCT * RETURN x",
            "MATCH (n) WITH n ORDER BY n.x WITH DISTINCT n RETURN n",
            // A FOREACH or a MERGE writes for the rows in their order, as a CREATE does.
            "$ordered WITH DISTINCT i % 37 AS k FOREACH (x IN [k] | CREATE (:N {x: x}))",
            "$ordered WITH DISTINCT i % 37 AS k MERGE (n:N {k: k})",
            // A SKIP after a WITH that filters, a collect() in a CASE, a DISTINCT read by another, and a part of a UNION.
            "$ordered WITH DISTINCT i % 37 AS k WITH k WHERE k > 20 RETURN k SKIP 2",
            "$ordered WITH DISTINCT i % 37 AS k RETURN CASE WHEN true THEN head(collect(k)) END",
            "$ordered WITH DISTINCT i % 37 AS k RETURN DISTINCT k % 5 AS m",
            "$ordered RETURN DISTINCT i % 37 AS k UNION RETURN 99 AS k",
            "UNWIND [{k: 3}, {k: 1}, {k: 2}, {k: 1}] AS m WITH m ORDER BY m.k DESC WITH DISTINCT m.k AS k LIMIT 2 RETURN collect(k)",
        ).forEach { cypher ->
            compilers.forEach { compiler ->
                val sql = compiler.compile(cypher).sql
                assertTrue(numbered(sql), "${compiler::class.simpleName}: $cypher\n$sql")
                assertFalse("SELECT DISTINCT" in sql, "${compiler::class.simpleName}: $cypher\n$sql")
            }
        }
    }

    @Test
    fun `a DISTINCT of rows in no order is a SELECT DISTINCT as before`() {
        listOf(
            "MATCH (p:Person) RETURN DISTINCT p.name",
            "MATCH (p:Person) WITH DISTINCT p.born AS b RETURN b LIMIT 2",
            "MATCH (p:Person) WITH DISTINCT p.born AS b RETURN collect(b)",
            // One that orders its rows its own way sorts them after: on SQLite, kept distinct by value, of the first row of each
            // kind in the order they come (drivine-cypher-spec#315), but sorted by its own order, not that one.
            "$ordered RETURN DISTINCT i % 37 AS k ORDER BY k DESC",
        ).forEach { cypher ->
            compilers.forEach { compiler ->
                val sql = compiler.compile(cypher).sql
                if (compiler is SqliteCypherCompiler && "ORDER BY k" in cypher) assertFalse(Regex("""ORDER BY p\d+\.o1""").containsMatchIn(sql), sql)
                else assertFalse(numbered(sql), "${compiler::class.simpleName}: $cypher\n$sql")
                assertTrue(distinctAsBefore(compiler, sql), "${compiler::class.simpleName}: $cypher\n$sql")
            }
        }
    }

    @Test
    fun `a DISTINCT whose order only an order-blind aggregate or a subquery's test reads is a SELECT DISTINCT`() {
        listOf(
            "$ordered WITH DISTINCT i % 37 AS k RETURN count(k), sum(k)",
            "$ordered WITH DISTINCT i % 37 AS k RETURN count(*), avg(k), min(k), max(k)",
            "$ordered WITH DISTINCT i % 37 AS k RETURN k % 2 AS p, count(*) AS n",
            "$ordered WITH DISTINCT i % 37 AS k WITH k WHERE k > 3 UNWIND [k, k] AS x RETURN count(DISTINCT x)",
            "$unwound WITH DISTINCT r % 37 AS k RETURN sum(k)",
            "$ordered WITH DISTINCT toString(i % 37) AS k RETURN min(k), max(k)",
            "UNWIND [1, 2, 3] AS o RETURN o, EXISTS { UNWIND [1, 1, 2] AS j WITH DISTINCT j WHERE j = o RETURN j }",
            "UNWIND [1, 2, 3] AS o RETURN o, COUNT { UNWIND [1, 1, 2] AS j RETURN DISTINCT j + o }",
            "UNWIND [1, 2, 3] AS o RETURN o, COUNT { UNWIND [1, 1, 2] AS j WITH DISTINCT j RETURN j }",
            "UNWIND [1, 2] AS j CALL (j) { $unwound WITH DISTINCT (r + j) % 37 AS k RETURN count(k) AS n } RETURN j, n",
            // A procedure's rows come in no order Neo4j gives.
            "CALL db.labels()",
            "CALL db.labels() YIELD label RETURN label",
            "CALL db.relationshipTypes() YIELD relationshipType AS t RETURN t LIMIT 1",
        ).forEach { cypher ->
            compilers.forEach { compiler ->
                val sql = compiler.compile(cypher).sql
                assertFalse(numbered(sql), "${compiler::class.simpleName}: $cypher\n$sql")
                assertTrue(distinctAsBefore(compiler, sql), "${compiler::class.simpleName}: $cypher\n$sql")
            }
        }
    }

    /** The lines of [sql] a numbered DISTINCT reads its rows from: from its ROW_NUMBER() to the GROUP BY that keeps them distinct. */
    private fun numberedRows(sql: String): String {
        val lines = sql.lines()
        val from = lines.indexOfFirst { "ROW_NUMBER() OVER (ORDER BY" in it }
        val to = lines.indexOfFirst { Regex("""^\s*GROUP BY (q\d+\.|CASE WHEN json_type\(q\d+\.|CASE WHEN q\d+\.)""").containsMatchIn(it) }
        return lines.subList(from, to).joinToString("\n")
    }

    @Test
    fun `the ORDER BY of a WITH a numbered DISTINCT reads is kept`() {
        // ROW_NUMBER() sorts the rows by the same terms, but without the sort before it Postgres and Oracle plan the window worse.
        listOf(
            "$ordered WITH DISTINCT i % 37 AS k LIMIT 5 RETURN k",
            "$ordered MATCH (n) WITH DISTINCT n.k AS k LIMIT 5 RETURN k",
            "$ordered WITH i, i % 2 AS p WITH DISTINCT i % 37 AS k LIMIT 5 RETURN k",
            "UNWIND range(1, 2000) AS i WITH i ORDER BY (i * 7919) % 2000 LIMIT 100 WITH DISTINCT i % 37 AS k LIMIT 5 RETURN k",
            "UNWIND range(1, 2000) AS i WITH i ORDER BY (i * 7919) % 2000 SKIP 100 WITH DISTINCT i % 37 AS k LIMIT 5 RETURN k",
            "UNWIND range(1, 2000) AS i WITH i ORDER BY (i * 7919) % 2000 LIMIT 100 WITH i, 1 AS one WITH DISTINCT i % 37 AS k LIMIT 5 RETURN k",
        ).forEach { cypher ->
            compilers.forEach { compiler ->
                val sql = compiler.compile(cypher).sql
                assertTrue(Regex("""^\s*ORDER BY""", RegexOption.MULTILINE).containsMatchIn(numberedRows(sql)), "${compiler::class.simpleName}: $cypher\n$sql")
            }
        }
    }

    @Test
    fun `a NaN is still kept apart in the order it came`() {
        // Its d1, a number no other row has, is grouped by too (drivine4j#685); on SQLite beside the item's value (#315).
        val cypher = "UNWIND [0.0, 1.0, 0.0, 1.0] AS z RETURN DISTINCT z / z AS v"
        compilers.forEach { compiler ->
            val sql = compiler.compile(cypher).sql
            val keys = if (compiler is SqliteCypherCompiler) """GROUP BY CASE WHEN json_type\(q\d+\.c1\) [^\n]* END, q\d+\.d1\n""" else """GROUP BY q\d+\.c1, q\d+\.d1"""
            assertTrue(numbered(sql) && Regex(keys).containsMatchIn(sql), "${compiler::class.simpleName}\n$sql")
        }
        // SQLite gives NaN as a tagged JSON number.
        assertEquals(listOf("NaN", "1.0", "NaN"), sqlite(cypher).map { if ("NaN" in it) "NaN" else it.toDouble().toString() })
    }
}
