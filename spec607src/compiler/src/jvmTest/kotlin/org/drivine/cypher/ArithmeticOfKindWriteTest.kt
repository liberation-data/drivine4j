package org.drivine.cypher

import org.drivine.cypher.sql.OracleCypherCompiler
import org.drivine.cypher.sql.PostgresCypherCompiler
import org.drivine.cypher.sql.SqliteCypherCompiler
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * drivine4j#420: in a statement that writes, `-`, `*`, `/`, `%`, `^` or a negation of a text, a list, a map or a truth value
 * whose kind only the row tells, and `toInteger()`, `toFloat()` or `toBoolean()` of a kind it doesn't take, fail the statement
 * before it writes anything, as Neo4j fails it as it runs, where a SQL store gave null (or for `toBoolean()` of a float, true)
 * and a SET or a WHERE wrote by it. A quantifier fails only where it reaches such an item before an item decides it, as Neo4j
 * reads them in turn. A read is as it was (#453), and so is a value whose kind is known as the statement compiles: a value
 * written, a parameter and a bulk write's rows. writes.yaml pins these on each store; this runs them on SQLite in memory.
 */
class ArithmeticOfKindWriteTest {
    private val seed = "CREATE (:T {vs: 'a', ls: ['a', 'b'], li: [1, 2, 3], vl: [1], vb: true, vn: 3, f: 1.5, d: duration('P1D'), z: 'kept'})"
    private val left = "MATCH (n:T) RETURN [n.vs, n.z]"
    private val kept = """[["a","kept"]]"""

    /** [cypher] run over the node [seed] makes, given [parameters]: what it gives, and what it left. */
    private fun written(cypher: String, parameters: Map<String, Any?> = emptyMap()): Pair<String, String> = SqliteStore().use { store ->
        store.run(seed)
        store.run(cypher, parameters) to store.run(left).replace(" ", "")
    }

    private val failing = listOf(
        "n.vs % 2", "n.vs * 2", "2 * n.vs", "n.vs - 1", "-n.vs", "n.vs / 2", "n.vs ^ 2", "n.ls * 2", "n.vn - n.vs", "n.vb * n.vn", "n.vb % 2",
        "n.d % 2", "n.d ^ 2", "-n.d", "(n.d * 2) % 3", "(n.d / 2) ^ 2", "-(n.d * 2)", "n.ls[0] % 2", "(n.li + n.ls)[4] - 1", "(n.vs + 1) * 2",
        "any(x IN n.ls WHERE x % 2 = 0)", "none(x IN n.ls WHERE x % 2 = 0)", "size([x IN n.ls WHERE x % 2 = 0])", "[x IN n.ls | x % 2]",
        "[x IN (n.li + n.ls) | x * 2]", "reduce(s = 0, x IN (n.li + n.ls) | s + x * 2)", "any(x IN (n.ls + n.li) WHERE x % 2 = 0)",
        "all(x IN (n.ls + n.li) WHERE x % 2 = 1)", "single(x IN (n.ls + n.li) WHERE x % 2 = 1)",
        "toInteger(n.ls)", "toInteger(n.vl)", "toInteger([1, {a: 1}][1])", "toFloat(n.ls)", "toFloat(n.vb)",
        "toBoolean(n.li)", "toBoolean(n.f)", "-duration('P1D')", "duration('P1D') % 2", "toFloat(date('2024-01-01'))", "toBoolean([1.5, 'q'][0])", "toBoolean([n.vn, {a: 1}][1])", "n.vn * [n.vn, {a: 1}][1]",
    )

    @Test
    fun `arithmetic or a conversion of a kind it doesn't take, which the row tells, fails a write, which leaves the data as it was`() {
        for (e in failing) {
            for (cypher in listOf("MATCH (n:T) SET n.z = $e", "MATCH (n:T) WHERE ($e) IS NULL DETACH DELETE n", "MATCH (n:T) WITH n, $e AS v SET n.z = 1")) {
                val (gave, left) = written(cypher)
                assertTrue(gave.startsWith("fails: "), "$cypher: $gave")
                assertEquals(kept, left, cypher)
            }
        }
    }

    @Test
    fun `where nothing is gathered, as in reduce(), it fails as it runs, by its kind`() {
        val (gave, _) = written("MATCH (n:T) SET n.z = reduce(s = 0, x IN (n.li + n.ls) | s + x * 2)")
        assertTrue("* of a text" in gave, gave)
        // Of two sides of open kind, the one that is of another kind is named, whichever is written first.
        for (e in listOf("n.vn * n.vs", "n.vs * n.vn")) {
            val (named, _) = written("MATCH (n:T) SET n.z = reduce(s = 0, x IN [1] | s + $e)")
            assertTrue("* of a text" in named, "$e: $named")
        }
        val (converted, _) = written("MATCH (n:T) SET n.z = reduce(s = 0, x IN [n.f] | toBoolean(x))")
        assertTrue("toBoolean() of a float" in converted, converted)
    }

    @Test
    fun `where the guard finds it, its failure names arithmetic and the conversions among the kinds it fails for`() {
        for (e in listOf("n.vs * 2", "toBoolean(n.f)")) {
            val (gave, _) = written("MATCH (n:T) SET n.z = $e")
            assertTrue("which only the row tells" in gave && "arithmetic of a value that is no number" in gave && "toBoolean() of a kind" in gave, "$e: $gave")
        }
    }

    @Test
    fun `a quantifier decided before it reaches an item of another kind, and values of the kinds taken or null, write`() {
        for ((e, z) in listOf(
            "any(x IN (n.li + n.ls) WHERE x % 2 = 0)" to "true", "all(x IN (n.li + n.ls) WHERE x % 2 = 1)" to "false",
            "none(x IN (n.li + n.ls) WHERE x % 2 = 0)" to "false", "single(x IN (n.li + n.ls) WHERE x % 2 = 1)" to "false",
            "any(x IN [] WHERE x % 2 = 0)" to "false", "any(x IN n.li WHERE x % 2 = 0)" to "true", "any(x IN [null, n.vn] WHERE x % 2 = 1)" to "true",
            "[x IN n.li | x * 2]" to "[2,4,6]", "reduce(s = 0, x IN n.li | s + x * 2)" to "12", "n.vn * 2 - 1" to "5", "-n.vn" to "-3", "(n.vn * 2) % 4" to "2", "-(n.vn - 1)" to "-2", "n.f % 2" to "1.5",
            "single(x IN (n.li + n.ls) WHERE x = 1)" to "true",
            "toString(n.ls)" to "\"[a,b]\"", "toBoolean(n.vn)" to "true", "toInteger(true)" to "1", "toBoolean((n.li + n.ls)[0])" to "true",
            "toInteger(n.vs)" to "null", "toInteger(n.f)" to "1", "toInteger(n.vb)" to "1", "toFloat(n.vn)" to "3.0",
            "n.vs * null" to "null", "n.missing * 2" to "null", "n.vs * n.missing" to "null", "-n.missing" to "null", "toInteger(n.missing)" to "null",
            // A temporal value's field is a number, and toString() takes a temporal value: neither is tested as the temporal value is.
            "-n.d.days" to "-1", "date('2024-01-01').year % 4" to "0", "(datetime('2024-01-01T00:00:00Z') + duration('PT1H')).epochSeconds % 60" to "0",
            "toInteger(date('2024-01-01').year)" to "2024", "toString(date('2024-01-01'))" to "\"2024-01-01\"", "toString(n.d)" to "\"P1D\"",
        )) {
            val (gave, _) = written("MATCH (n:T) SET n.z = $e RETURN [n.z]")
            assertEquals("[[$z]]", gave.replace(" ", ""), e)
        }
        // A duration is scaled as before, never failed for its kind; Neo4j negates none, as it takes a negation from 0.
        for (e in listOf("n.d * 2", "n.d / 2")) assertTrue(!written("MATCH (n:T) SET n.z = $e").first.startsWith("fails: "), e)
        // A variable a WITH binds to a temporal value the statement makes is tested as that value, and its field as a number.
        assertEquals("[[-1]]", written("MATCH (n:T) WITH n, duration('P1D') AS x SET n.z = -x.days RETURN [n.z]").first.replace(" ", ""))
        for (e in listOf("WITH n, duration('P1D') AS x SET n.z = -x", "WITH n, date('2024-01-01') AS x SET n.z = toInteger(x)")) {
            val (gave, left) = written("MATCH (n:T) $e")
            assertTrue(gave.startsWith("fails: "), "$e: $gave")
            assertEquals(kept, left, e)
        }
    }

    @Test
    fun `size() of a pattern comprehension counts its rows and works out no projection, as Neo4j does, but reads its WHERE`() {
        for ((cypher, z) in listOf(
            "MATCH (n:T) SET n.z = size([(n)-[:R]->(m) | m.vs * 2])" to "1",
            "MATCH (n:T) SET n.z = size([(n)-[r:R]->(m) | [r.w * m.vs, toInteger(n.ls)]]) + 1" to "2",
            "MATCH (n:T) WHERE size([(n)-[:R]->(m) | -m.vs]) > 0 SET n.z = 1" to "1",
            // A function read in its WHERE, a size() of another among them, leaves the comprehension counted.
            "MATCH (n:T) SET n.z = size([(n)-[:R]->(m) WHERE coalesce(m.x, 1) = 1 | m.vs * 2])" to "1",
            "MATCH (n:T) SET n.z = size([(n)-[:R]->(m) WHERE size([(m)-[:R]->(o) | o.vs * 2]) = 0 | m.vs * 2])" to "1",
            "MATCH (n:T) SET n.z = size([(n)-[:R]->(m) | size([(m)-[:R]->(o) | o.vs * 2])])" to "1",
            "MATCH (n:T) SET n.z = size([(n)-[:R]->(m) WHERE m.vs * 2 = 1 | 1])" to null,
            "MATCH (n:T) SET n.z = size([x IN [(n)-[:R]->(m) | m.vs * 2] | x])" to null,
            "MATCH (n:T) WITH n, [(n)-[:R]->(m) | m.vs * 2] AS l SET n.z = size(l)" to null,
            "MATCH (n:T) SET n.z = isEmpty([(n)-[:R]->(m) | m.vs * 2])" to null,
            "MATCH (n:T) SET n.z = size(coalesce([(n)-[:R]->(m) | m.vs * 2], []))" to null,
            "MATCH (n:T) SET n.z = size([(n)-[:R]->(m) | m.vs * 2][0..])" to null,
        )) SqliteStore().use { store ->
            store.run("CREATE (:T {ls: ['a'], z: 'kept'})-[:R {w: 1}]->(:U {vs: 'b'})")
            val gave = store.run(cypher)
            if (z == null) assertTrue(gave.startsWith("fails: "), "$cypher: $gave") else assertEquals("[]", gave, cypher)
            assertEquals("[${z ?: "\"kept\""}]", store.run("MATCH (n:T) RETURN n.z"), cypher)
        }
    }

    @Test
    fun `a parameter or a key of one given a value of another kind fails a write as it runs, and one of a kind taken writes`() {
        for ((cypher, parameters) in listOf(
            "MATCH (n:T) SET n.z = \$m.a * 2" to mapOf("m" to mapOf("a" to "x")),
            "MATCH (n:T) SET n.z = -\$m.a" to mapOf("m" to mapOf("a" to listOf(1))),
            "MATCH (n:T) SET n.z = \$m.a.b % 2" to mapOf("m" to mapOf("a" to mapOf("b" to true))),
            "MATCH (n:T) SET n.z = toInteger(\$m.a)" to mapOf("m" to mapOf("a" to listOf(1))),
            "MATCH (n:T) SET n.z = toBoolean(\$m.a)" to mapOf("m" to mapOf("a" to 1.5)),
            "MATCH (n:T) SET n.z = -\$p" to mapOf("p" to "x"),
            "MATCH (n:T) SET n.z = toFloat(\$p)" to mapOf("p" to listOf(1)),
            "MATCH (n:T) SET n.z = \$l[0] * 2" to mapOf("l" to listOf("x")),
            "UNWIND \$l AS x MATCH (n:T) SET n.z = x * 2" to mapOf("l" to listOf(1, "x")),
            "UNWIND \$rows AS r MATCH (n:T {vn: r.id}) SET n.z = r.v * 2" to mapOf("rows" to listOf(mapOf("id" to 3, "v" to "x"))),
            // A temporal value given, which none of these takes, as Neo4j fails it, where a SQL store gave null.
            "MATCH (n:T) SET n.z = -\$p" to mapOf("p" to java.time.Duration.ofDays(1)),
            "MATCH (n:T) SET n.z = \$p % 2" to mapOf("p" to java.time.Duration.ofDays(1)),
            "MATCH (n:T) SET n.z = \$p ^ 2" to mapOf("p" to java.time.LocalDate.of(2024, 1, 1)),
            "MATCH (n:T) SET n.z = toInteger(\$p)" to mapOf("p" to java.time.LocalDate.of(2024, 1, 1)),
            "MATCH (n:T) SET n.z = toBoolean(\$p)" to mapOf("p" to java.time.LocalDate.of(2024, 1, 1)),
            "WITH \$p AS x MATCH (n:T) SET n.z = -x" to mapOf("p" to java.time.Duration.ofDays(1)),
            // A CASE that gives the temporal value given for the row is of a kind only the row tells.
            "MATCH (n:T) SET n.z = CASE WHEN n.vn = 3 THEN \$p ELSE 1 END % 2" to mapOf("p" to java.time.LocalDate.of(2024, 1, 1)),
        )) {
            val (gave, left) = written(cypher, parameters)
            assertTrue(gave.startsWith("fails: "), "$cypher $parameters: $gave")
            assertEquals(kept, left, cypher)
        }
        for ((cypher, parameters, z) in listOf(
            Triple("MATCH (n:T) SET n.z = \$m.a * 2 RETURN [n.z]", mapOf("m" to mapOf("a" to 4)), "8"),
            Triple("MATCH (n:T) SET n.z = \$m.a * 2 RETURN [n.z]", mapOf("m" to mapOf("b" to 4)), "null"),
            Triple("MATCH (n:T) SET n.z = toInteger(\$m.a) RETURN [n.z]", mapOf("m" to mapOf("a" to "7")), "7"),
            Triple("MATCH (n:T) SET n.z = -\$p RETURN [n.z]", mapOf("p" to 2), "-2"),
            Triple("MATCH (n:T) SET n.z = \$m.a * 2 RETURN [n.z]", mapOf("m" to mapOf("a" to null)), "null"),
            Triple("UNWIND \$l AS x MATCH (n:T) SET n.z = x * 2 RETURN [n.z]", mapOf("l" to listOf(null, 1)), "2],[2"),
            Triple("UNWIND \$rows AS r MATCH (n:T {vn: r.id}) SET n.z = r.v * 2 RETURN [n.z]", mapOf("rows" to listOf(mapOf("id" to 3, "v" to 4))), "8"),
            Triple("MATCH (n:T) SET n.z = \$d * 2 RETURN [n.z]", mapOf("d" to java.time.Duration.ofDays(1)), "{\"\$t\":\"duration\",\"v\":\"PT48H\"}"),
            Triple("MATCH (n:T) SET n.z = CASE WHEN n.vn = 4 THEN \$d ELSE 1 END % 2 RETURN [n.z]", mapOf("d" to java.time.LocalDate.of(2024, 1, 1)), "1"),
            Triple("MATCH (n:T) SET n.z = \$d.year % 4 RETURN [n.z]", mapOf("d" to java.time.LocalDate.of(2024, 1, 1)), "0"),
            Triple("MATCH (n:T) SET n.z = toString(\$d) RETURN [n.z]", mapOf("d" to java.time.LocalDate.of(2024, 1, 1)), "\"2024-01-01\""),
        )) assertEquals("[[$z]]", written(cypher, parameters).first.replace(" ", ""), "$cypher $parameters")
    }

    @Test
    fun `a value worked out of an aggregate is tested as it runs, not by the guard of the rows grouped`() {
        for ((e, z) in listOf("-collect(n.vn)[0]" to "-3", "collect(n.vn)[0] % 2" to "1", "toInteger(collect(n.vn)[0])" to "3", "toBoolean(collect(n.vn)[0])" to "true")) {
            assertEquals("[[$z]]", written("MATCH (n:T) WITH $e AS b MATCH (m:T) SET m.z = b RETURN [m.z]").first.replace(" ", ""), e)
        }
        for ((e, failure) in listOf("-collect(n.vs)[0]" to "- of a text", "collect(n.ls)[0] % 2" to "which only the row tells", "toInteger(collect(n.ls)[0])" to "toInteger() of a list")) {
            val (gave, left) = written("MATCH (n:T) WITH $e AS b MATCH (m:T) SET m.z = b")
            assertTrue(failure in gave, "$e: $gave")
            assertEquals(kept, left, e)
        }
    }

    @Test
    fun `a row another condition joined by AND leaves out fails nothing, whichever is written first`() {
        SqliteStore().use { store ->
            store.run("CREATE (:T {kind: 'num', value: 5}), (:T {kind: 'text', value: 'x'}), (:T {kind: 'list', value: [1]})")
            for (cypher in listOf(
                "MATCH (n:T) WHERE n.value % 2 = 1 AND n.kind = 'num' SET n.a = 1",
                "MATCH (n:T) WHERE n.kind = 'num' AND -n.value < 0 SET n.b = 1",
                "MATCH (n:T) WHERE toInteger(n.value) = 5 AND n.kind IN ['num', 'text'] SET n.c = 1",
            )) assertEquals("[]", store.run(cypher), cypher)
            assertEquals("""[["list",null,null,null],["num",1,1,1],["text",null,null,null]]""", store.run("MATCH (n:T) RETURN [n.kind, n.a, n.b, n.c] ORDER BY n.kind").replace(" ", ""))
            assertTrue(store.run("MATCH (n:T) WHERE n.kind IN ['num', 'text'] SET n.d = n.value * 2").startsWith("fails: "))
        }
    }

    @Test
    fun `a read is as it was, null where Neo4j fails`() {
        SqliteStore().use { store ->
            store.run(seed)
            assertEquals("[[null,null,null,null,null]]", store.run("MATCH (n:T) RETURN [n.vs * 2, -n.vs, n.ls[0] % 2, toInteger(n.ls), toFloat(n.vb)]").replace(" ", ""))
            assertEquals("[true]", store.run("MATCH (n:T) RETURN toBoolean(n.f)"))
        }
        listOf(PostgresCypherCompiler("g"), OracleCypherCompiler("g"), SqliteCypherCompiler("g")).forEach { compiler ->
            val sql = compiler.compile("MATCH (n:T) RETURN [n.vs * 2, -n.vs, n.vs % 2, toInteger(n.ls), toBoolean(n.f)]").sql
            assertTrue(listOf("IN ('string', 'array'", "IN ('array', 'object'", "Arithmetic takes numbers").none { it in sql }, sql)
        }
    }

    @Test
    fun `a value written, a parameter or a bulk write's rows of numbers are tested for no kind`() {
        val compiler = SqliteCypherCompiler("g", null)
        // What numbersTested and conversionTested write: the kinds a number or a conversion fails for.
        val tests = listOf("IN ('string', 'array'", "IN ('array', 'object')", "IN ('array', 'object', 'boolean')")
        fun untested(sql: String) = sql.replace("''", "'").let { read -> tests.none { it in read } }
        val rows = mapOf("rows" to listOf(mapOf("n" to 1, "f" to 1.5, "b" to true), mapOf("n" to 2, "f" to null, "b" to false)))
        for (cypher in listOf(
            "UNWIND \$rows AS r CREATE (:T {m: r.n * 2, k: -r.n, p: r.n % 2, q: toInteger(r.f), t: toBoolean(r.n), u: toInteger(r.b)})",
            "UNWIND \$rows AS r MERGE (n:T {id: r.n}) SET n.v = r.n - 1, n.w = toFloat(r.f)",
        )) {
            val sql = compiler.compile(cypher, rows).sql
            assertTrue(untested(sql), "$cypher: $sql")
        }
        val given = compiler.compile("MATCH (n:T) SET n.z = \$p * 2, n.y = -\$p, n.x = toInteger(\$p), n.w = \$m.a % 2", mapOf("p" to 2, "m" to mapOf("a" to 3))).sql
        assertTrue(untested(given), given)
        assertTrue(untested(compiler.compile("MATCH (n:T) SET n.z = 2 * 3 - 1, n.y = toInteger('7')").sql))
        assertTrue(!untested(compiler.compile("MATCH (n:T) SET n.z = n.v % 2").sql))
        // Rows of another kind are tested, and fail where they are.
        val texts = mapOf("rows" to listOf(mapOf("n" to "a")))
        assertTrue(!untested(compiler.compile("UNWIND \$rows AS r CREATE (:T {m: r.n % 2})", texts).sql))
        SqliteStore().use { store ->
            assertTrue(store.run("UNWIND \$rows AS r CREATE (:T {m: r.n % 2})", texts).startsWith("fails: "))
            assertEquals("[]", store.run("MATCH (n:T) RETURN n"))
        }
    }
}
