package org.drivine.cypher

import org.drivine.cypher.json.TemporalValue
import org.drivine.cypher.sql.OracleCypherCompiler
import org.drivine.cypher.sql.PostgresCypherCompiler
import org.drivine.cypher.sql.SqliteCypherCompiler
import org.drivine.cypher.sql.Temporal
import org.junit.jupiter.api.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse

/**
 * drivine-cypher-spec#328: a temporal value made from a map the compiler doesn't see written, which Neo4j makes as the
 * statement runs, gave null. A map a parameter gives or an expression is known to make is refused (refusals.yaml); one only
 * read as the statement runs, as an item of a list, fails it by name. This runs the latter on SQLite, and checks the SQL each
 * SQL store is given. drivine-cypher-spec#331: a list, a number or a truth value, which Neo4j fails, is refused by name as
 * the statement compiles, where it gave null too; one read as it runs is null, as a SQL engine may work it out for a row
 * another condition excludes (#455).
 */
class TemporalOfMapTest {

    /** What [cypher] gives on SQLite in memory: its first row's value, or `fails: <message>`. */
    private fun sqlite(cypher: String, parameters: Map<String, Any?> = emptyMap()): String = SqliteHost.connection().use { c ->
        runCatching {
            val compiled = SqliteCypherCompiler("g").compile(cypher, parameters)
            // SQLite numbers each name it binds by where it first comes: these statements bind one at most.
            c.prepareStatement(compiled.sql).use { s ->
                compiled.parameters.values.forEachIndexed { i, v -> s.setObject(i + 1, v) }
                s.executeQuery().use { r -> r.next(); r.getString(1) ?: "null" }
            }
        }.getOrElse { e -> "fails: ${e.message}" }
    }

    @Test
    fun `a map read as the statement runs fails it by name and gives no null`() {
        val failed = sqlite("WITH collect({hour: 1}) AS l RETURN localtime(l[0]) AS r")
        assertContains(failed, "A temporal value of a map read as the statement runs is Cypher, and is not compiled to SQL yet: localtime()")
        assertContains(sqlite("WITH collect({days: 1}) AS l RETURN duration(l[0]) AS r"), "duration()")
    }

    @Test
    fun `a text or a temporal value read as the statement runs is made as before`() {
        assertContains(sqlite("WITH collect('12:30') AS l RETURN localtime(l[0]) AS r"), "12:30")
        assertContains(sqlite("WITH collect(localtime('12:30')) AS l RETURN localtime(l[0]) AS r"), "12:30")
        assertContains(sqlite("WITH collect(duration('P1D')) AS l RETURN duration(l[0]) AS r"), "P1D")
        assertEquals("null", sqlite("WITH collect(null) + [null] AS l RETURN localtime(l[0]) AS r"))
        assertEquals("null", sqlite("UNWIND \$l AS m RETURN date(m) AS r", mapOf("l" to listOf(null))))
        assertEquals("null", sqlite("RETURN date(toFloat(\$x)) AS r", mapOf("x" to null)))
        assertEquals("null", sqlite("RETURN date(CASE WHEN 1 = 0 THEN 5 END) AS r"))
    }

    @Test
    fun `a value of a known kind that is null as the statement runs gives null as Neo4j gives it`() {
        assertEquals("null", sqlite("WITH toFloat(\$x) AS f RETURN date(f) AS r", mapOf("x" to null)))
        assertEquals("null", sqlite("WITH CASE WHEN false THEN 1 END AS n RETURN date(n) AS r"))
        assertEquals("null", sqlite("WITH CASE WHEN false THEN [1] END AS l RETURN localtime(l) AS r"))
        assertEquals("null", sqlite("RETURN date(toFloat(\$x) + 1) AS r", mapOf("x" to null)))
        assertEquals("null", sqlite("RETURN date(-toFloat(\$x)) AS r", mapOf("x" to null)))
        assertEquals("null", sqlite("RETURN date(reduce(a = null, x IN [] | 1)) AS r"))
        assertEquals("null", sqlite("RETURN date(\$x) AS r", mapOf("x" to null)))
        assertContains(sqlite("RETURN date('2024-03-15') AS r"), "2024-03-15")
        assertEquals("fails: '5' is no date.", sqlite("RETURN date('5') AS r"))
        assertContains(sqlite("WITH date('2024-03-15') AS d RETURN localdatetime(d) AS r"), "2024-03-15T00:00")
    }

    @Test
    fun `a map a list parameter gives as the statement runs fails it by name`() {
        val failed = sqlite("UNWIND \$l AS m RETURN localtime(m) AS r", mapOf("l" to listOf(mapOf("hour" to 1L))))
        assertContains(failed, "A temporal value of a map read as the statement runs is Cypher, and is not compiled to SQL yet: localtime()")
    }

    @Test
    fun `a temporal value or a text a parameter or its key gives is no map and is made as before`() {
        val date = TemporalValue(Temporal.DATE, "2024-03-15")
        assertContains(sqlite("RETURN date(\$d) AS r", mapOf("d" to date)), "2024-03-15")
        assertContains(sqlite("RETURN date(\$p.d) AS r", mapOf("p" to mapOf("d" to date))), "2024-03-15")
        assertContains(sqlite("RETURN date(\$d) AS r", mapOf("d" to java.time.LocalDate.of(2024, 3, 15))), "2024-03-15")
        assertContains(sqlite("RETURN date(\$s) AS r", mapOf("s" to "2024-03-15")), "2024-03-15")
        assertEquals("null", sqlite("RETURN date(\$d) AS r", mapOf("d" to null)))
    }

    @Test
    fun `Postgres and Oracle fail by name where the item is a map`() {
        listOf(PostgresCypherCompiler("g"), OracleCypherCompiler("g")).forEach { compiler ->
            assertContains(compiler.compile("WITH collect({hour: 1}) AS l RETURN localtime(l[0]) AS r").sql, "A temporal value of a map read as the statement runs")
        }
    }

    @Test
    fun `a list a number or a truth value read as the statement runs is null, though Neo4j fails it`() {
        // A SQL engine may work it out for a row another condition excludes, so a failure failed statements Neo4j runs (#455).
        listOf(
            "WITH collect([1]) AS l RETURN localtime(l[0]) AS r", "WITH [[1]] AS ls RETURN duration(ls[0]) AS r",
            "UNWIND [[1], [2]] AS l RETURN localtime(l) AS r", "WITH 5 AS n RETURN date(n) AS r", "RETURN date(toFloat(2.5)) AS r",
            "RETURN date(CASE WHEN 1 = 1 THEN true END) AS r", "WITH collect(5) AS l RETURN date(l[0]) AS r",
            "WITH collect(2.5) AS l RETURN datetime(l[0]) AS r", "WITH collect(true) AS l RETURN date(l[0]) AS r",
            "WITH collect(false) AS l RETURN localdatetime(l[0]) AS r", "WITH collect(1) AS l RETURN time(l[0]) AS r",
        ).forEach { assertEquals("null", sqlite(it), it) }
        assertEquals("null", sqlite("UNWIND \$l AS m RETURN date(m) AS r", mapOf("l" to listOf(listOf(2024L)))))
        assertEquals("null", sqlite("UNWIND \$l AS m RETURN date(m) AS r", mapOf("l" to listOf(5L))))
        // Beside a text it reads, in one list.
        assertEquals("[\"2024-03-15\"]", sqlite("UNWIND [[1], 2, true, '2024-03-15'] AS l RETURN collect(toString(date(l))) AS r"))
    }

    @Test
    fun `a list a number or a truth value the compiler knows is refused by name as Neo4j refuses it`() {
        listOf(PostgresCypherCompiler("g"), OracleCypherCompiler("g"), SqliteCypherCompiler("g")).forEach { compiler ->
            fun refused(cypher: String, parameters: Map<String, Any?> = emptyMap()) =
                assertFailsWith<CompilerException>(cypher) { compiler.compile(cypher, parameters) }.message
            assertEquals("localtime() takes a text or a map of its fields, not a list, as in Neo4j.", refused("RETURN localtime([1])"))
            assertEquals("datetime() takes a text or a map of its fields, not a list, as in Neo4j.", refused("RETURN datetime([])"))
            assertEquals("date() takes a text or a map of its fields, not an integer, as in Neo4j.", refused("RETURN date(5)"))
            assertEquals("date() takes a text or a map of its fields, not a float, as in Neo4j.", refused("RETURN date(-2.5)"))
            assertEquals("date() takes a text or a map of its fields, not a truth value, as in Neo4j.", refused("RETURN date(true)"))
            assertEquals("date() takes a text or a map of its fields, not a list, as in Neo4j.", refused("RETURN date(\$l)", mapOf("l" to listOf(2024L))))
            assertEquals("duration() takes a text or a map of its fields, not an integer, as in Neo4j.", refused("RETURN duration(\$p.d)", mapOf("p" to mapOf("d" to 1L))))
            assertEquals("time() takes a text or a map of its fields, not a truth value, as in Neo4j.", refused("RETURN time(\$b)", mapOf("b" to false)))
            assertEquals("date() takes a text or a map of its fields, not a truth value, as in Neo4j.", refused("MATCH (n) RETURN date(n.x > 1)"))
        }
    }

    @Test
    fun `no store fails where the item is a list a number or a truth value`() {
        listOf(PostgresCypherCompiler("g"), OracleCypherCompiler("g"), SqliteCypherCompiler("g")).forEach { compiler ->
            val sql = compiler.compile("WITH collect([1]) AS l RETURN localtime(l[0]) AS r").sql
            assertFalse("A temporal value is made of a text or a map of its fields" in sql, compiler::class.simpleName)
            assertContains(sql, "A temporal value of a map read as the statement runs", message = compiler::class.simpleName)
        }
    }
}
