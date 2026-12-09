package org.drivine.cypher

import org.drivine.cypher.sql.OracleCypherCompiler
import org.drivine.cypher.sql.PostgresCypherCompiler
import org.drivine.cypher.sql.SqliteCypherCompiler
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * liberation-data/drivine-cypher-spec#607: in a statement that writes, a numeric function (`abs()`, `sign()`, `round()` by its
 * value or its precision, `ceil()`, `floor()`, `sqrt()`, `exp()`, `log()`, `log10()`, the trigonometric functions,
 * `degrees()`, `radians()`, `haversin()`) of a text (a number's text too), a list, a map, a truth value or a temporal value
 * whose kind only the row tells fails the statement before it writes anything, as Neo4j fails it as it runs (22N01), where a
 * SQL store gave null and a SET removed the property or a WHERE that asked for null deleted the node. Null is null. A read is
 * as it was (#453), and so is a value whose kind is known as the statement compiles: a number written, a parameter given a
 * number and a bulk write's rows of numbers. writes.yaml pins these on each store; this runs them on SQLite in memory.
 */
class NumericFunctionOfKindWriteTest {
    private val seed = "CREATE (:T {vs: 'a', vn: '1', ls: ['a', 'b'], li: [1, 2], vb: true, d: date('2020-01-02'), du: duration('P1D'), i: 1, f: 0.5, z: 'kept'})"
    private val left = "MATCH (n:T) RETURN [n.vs, n.z]"
    private val kept = """[["a","kept"]]"""

    private fun written(cypher: String, parameters: Map<String, Any?> = emptyMap()): Pair<String, String> = SqliteStore().use { store ->
        store.run(seed)
        store.run(cypher, parameters) to store.run(left).replace(" ", "")
    }

    /**
     * Whether [gave] is the failure of a kind only the row tells, by the guard or as the value is worked out: not that the
     * in-memory store has no `drivine_math`, which each library registers itself, and which a value of a kind taken reaches.
     */
    private fun failsForKind(gave: String) = gave.startsWith("fails: ") && ("which only the row tells" in gave || "take numbers, as in Neo4j, not" in gave)

    /** The functions the in-memory store works out itself: the rest call `drivine_math`, which only a library registers. */
    private val worked = listOf("abs(X)", "sign(X)", "round(X)", "round(X, 1)", "round(X, 1, 'UP')", "round(2.5, X)", "round(2.5, X, 'UP')", "ceil(X)", "floor(X)")

    private val functions = listOf(
        "abs(X)", "sign(X)", "round(X)", "round(X, 1)", "round(X, 1, 'UP')", "round(2.5, X)", "round(2.5, X, 'UP')", "ceil(X)", "floor(X)",
        "sqrt(X)", "exp(X)", "log(X)", "log10(X)", "sin(X)", "cos(X)", "tan(X)", "cot(X)", "asin(X)", "acos(X)", "atan(X)", "atan2(X, 1)",
        "atan2(1, X)", "degrees(X)", "radians(X)", "haversin(X)",
    )
    private val wrongKinds = listOf("n.vs", "n.vn", "n.ls", "n.li", "n.vb", "n.d", "n.du", "[n.i, 'a'][1]", "head([n.vs, 1])", "\$m", "date('2024-01-01')")

    @Test
    fun `a numeric function of a kind it doesn't take, which the row tells, fails a write, which leaves the data as it was`() {
        // The rest call drivine_math, which SQLite resolves as it prepares the statement: each is compiled with the test of its kinds.
        for (f in functions - worked.toSet()) for (x in wrongKinds) for (cypher in listOf("MATCH (n:T) SET n.z = ${f.replace("X", x)}", "MATCH (n:T) WHERE ${f.replace("X", x)} IS NULL DELETE n")) {
            val sql = SqliteCypherCompiler("g", null).compile(cypher, mapOf("m" to mapOf("a" to 1))).sql.replace("''", "'")
            assertTrue("IN ('string', 'array', 'boolean') OR" in sql, "$cypher: $sql")
        }
        for (f in worked) for (x in wrongKinds) {
            val e = f.replace("X", x)
            for (cypher in listOf(
                "MATCH (n:T) SET n.z = $e", "MATCH (n:T) WHERE ($e) IS NULL DETACH DELETE n", "MATCH (n:T) CREATE (:U {x: $e})",
                "MATCH (n:T) MERGE (u:U {k: 1}) ON CREATE SET u.x = $e", "MATCH (n:T) FOREACH (i IN [1] | SET n.z = $e)",
                "MATCH (n:T) UNWIND [n.vs] AS u SET n.z = ${f.replace("X", "u")}",
            )) {
                val (gave, left) = written(cypher, mapOf("m" to mapOf("a" to 1)))
                assertTrue(failsForKind(gave), "$cypher: $gave")
                assertEquals(kept, left, cypher)
            }
        }
    }

    @Test
    fun `where nothing is gathered, as in reduce(), it fails as it runs, naming the function and the kind`() {
        for ((e, named) in listOf("abs(x)" to "abs() of a text", "round(2.5, x)" to "round() of a text", "ceil(x)" to "ceil() of a text")) {
            val (gave, _) = written("MATCH (n:T) SET n.z = reduce(s = 0, x IN [n.vs] | $e)")
            assertTrue(named in gave, "$e: $gave")
        }
        val (guarded, _) = written("MATCH (n:T) SET n.z = sqrt(n.vb)")
        assertTrue("which only the row tells" in guarded && "a numeric function" in guarded, guarded)
    }

    @Test
    fun `values of the kinds taken, null, and a CASE that doesn't reach a value of another kind write`() {
        for ((e, z) in listOf(
            "abs(n.i)" to "1", "abs(-n.f)" to "0.5", "sign(n.f)" to "1", "round(n.f)" to "1.0", "round(2.5, n.i)" to "2.5", "round(n.f, 0, 'UP')" to "1.0",
            "ceil(n.f)" to "1.0", "floor(n.f)" to "0.0",
            "abs(n.missing)" to "null", "round(n.missing, 1)" to "null", "round(2.5, n.missing)" to "null", "sign(n.missing)" to "null",
            "ceil(n.missing)" to "null", "abs(abs(n.i))" to "1", "abs(n.li[0])" to "1", "abs(size(n.vs))" to "1", "abs(n.d.year)" to "2020",
            "CASE WHEN n.i = 2 THEN abs(n.vs) ELSE 0 END" to "0", "coalesce(n.i, abs(n.vs))" to "1",
        )) {
            val (gave, _) = written("MATCH (n:T) SET n.z = $e RETURN [n.z]")
            assertEquals("[[$z]]", gave.replace(" ", ""), e)
        }
        // The node a WHERE asks a null of is deleted where the value is null.
        SqliteStore().use { store ->
            store.run("CREATE (:T {i: 1}), (:T {})")
            assertEquals("[]", store.run("MATCH (n:T) WHERE abs(n.i) IS NULL DELETE n"))
            assertEquals("[1]", store.run("MATCH (n:T) RETURN n.i"))
        }
    }

    @Test
    fun `a parameter given a value of another kind fails a write as it runs, and one given a number writes`() {
        for ((cypher, parameters) in listOf(
            "MATCH (n:T) SET n.z = abs(\$p)" to mapOf("p" to "1"),
            "MATCH (n:T) SET n.z = round(\$m.a, 1)" to mapOf("m" to mapOf("a" to "x")),
            "MATCH (n:T) SET n.z = round(2.5, \$p)" to mapOf("p" to true),
            "MATCH (n:T) SET n.z = floor(\$p)" to mapOf("p" to java.time.LocalDate.of(2024, 1, 1)),
            "MATCH (n:T) SET n.z = sqrt(\$p)" to mapOf("p" to listOf(1)),
            "UNWIND \$l AS x MATCH (n:T) SET n.z = abs(x)" to mapOf("l" to listOf(1, "x")),
        )) {
            val (gave, left) = written(cypher, parameters)
            assertTrue(failsForKind(gave), "$cypher $parameters: $gave")
            assertEquals(kept, left, cypher)
        }
        for ((cypher, parameters, z) in listOf(
            Triple("MATCH (n:T) SET n.z = abs(\$p) RETURN [n.z]", mapOf("p" to -2), "2"),
            Triple("MATCH (n:T) SET n.z = round(\$m.a, \$q) RETURN [n.z]", mapOf("m" to mapOf("a" to 2.25), "q" to 1), "2.3"),
            Triple("MATCH (n:T) SET n.z = ceil(\$p) RETURN [n.z]", mapOf("p" to null), "null"),
        )) assertEquals("[[$z]]", written(cypher, parameters).first.replace(" ", ""), "$cypher $parameters")
    }

    @Test
    fun `a read is as it was, null where Neo4j fails`() {
        SqliteStore().use { store ->
            store.run(seed)
            assertEquals("[[null,null,null,null,null]]", store.run("MATCH (n:T) RETURN [abs(n.vs), round(n.ls), floor(n.vb), round(2.5, n.vs), sign(n.d)]").replace(" ", ""))
        }
        listOf(PostgresCypherCompiler("g"), OracleCypherCompiler("g"), SqliteCypherCompiler("g")).forEach { compiler ->
            val sql = compiler.compile("MATCH (n:T) RETURN [abs(n.vs), sign(n.vs), round(n.vs, n.p), ceil(n.vs), sqrt(n.vs), atan2(n.vs, n.vs)]").sql
            assertTrue("take numbers" !in sql && "IN ('string', 'array'" !in sql, sql)
        }
    }

    @Test
    fun `a value written, a parameter or a bulk write's rows of numbers are tested for no kind`() {
        val compiler = SqliteCypherCompiler("g", null)
        fun untested(sql: String) = sql.replace("''", "'").let { "IN ('string', 'array'" !in it }
        val rows = mapOf("rows" to listOf(mapOf("n" to 1, "f" to 1.5), mapOf("n" to 2, "f" to null)))
        for (cypher in listOf(
            "UNWIND \$rows AS r CREATE (:T {a: abs(r.n), b: round(r.f, r.n), c: sqrt(r.f), d: atan2(r.n, r.f), e: sign(r.n), g: ceil(r.f)})",
            "UNWIND \$rows AS r MERGE (n:T {id: r.n}) SET n.v = abs(r.f), n.w = round(r.f)",
        )) assertTrue(untested(compiler.compile(cypher, rows).sql), cypher)
        assertTrue(untested(compiler.compile("MATCH (n:T) SET n.z = abs(\$p), n.y = round(\$p, \$q), n.x = sqrt(2), n.w = atan2(\$p, 1)", mapOf("p" to 2, "q" to 1)).sql))
        assertTrue(!untested(compiler.compile("MATCH (n:T) SET n.z = abs(n.v)").sql))
        val texts = mapOf("rows" to listOf(mapOf("n" to "a")))
        assertTrue(!untested(compiler.compile("UNWIND \$rows AS r CREATE (:T {m: abs(r.n)})", texts).sql))
    }
}
