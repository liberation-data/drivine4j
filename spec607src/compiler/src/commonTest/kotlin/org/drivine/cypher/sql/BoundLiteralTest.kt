package org.drivine.cypher.sql

import org.drivine.DrivineInternalApi
import org.drivine.cypher.api.CompileJson
import org.drivine.cypher.api.Compiled
import org.drivine.cypher.api.CypherCompiler
import org.drivine.cypher.api.GraphOptions
import org.drivine.cypher.api.Store
import org.drivine.cypher.json.CypherJson
import org.drivine.cypher.json.ObjectNode
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * A constant list or map literal of [Parameters.BOUND_LITERAL_LEAVES] leaves or more is bound as a parameter of its
 * own, `_cyl_<n>`, rather than written into the SQL, so statements that differ only in such a literal are one SQL text
 * (liberation-data/drivine4j#955): Oracle parsed each batch of a replay anew, and its session's memory grew until ORA-04036.
 * Only the outermost literal is bound, and only where it is constant: a constant literal inside one that isn't is never bound
 * on its own. Binding `{b: 1}` alone inside `[{a: null}, {b: 1}]`, under a group by the unwound item, failed on Oracle with
 * ORA-00979, as the group's key and the item read the bind apart; binding each small item of a long list of them slowed a
 * statement on Oracle from 2.4 s to 29.7 s.
 */
@OptIn(DrivineInternalApi::class)
class BoundLiteralTest {

    private val leaves = Parameters.BOUND_LITERAL_LEAVES

    private val stores = listOf(Store.POSTGRES, Store.ORACLE, Store.SQLITE)

    private fun compiled(store: Store, cypher: String, parameters: Map<String, Any?> = emptyMap(), bindLiterals: Boolean = true): Compiled =
        CypherCompiler.compile(store, GraphOptions("g", bindLiterals = bindLiterals), cypher, parameters) as Compiled

    /** The literals [compiled] binds, by name: its own parameters, or a procedure's entries of [Parameters.OBJECT]. */
    private fun bound(compiled: Compiled): Map<String, String> {
        val own = compiled.parameters.filterKeys { it.startsWith("_cyl_") }.mapValues { it.value as String }
        val inObject = (compiled.parameters[Parameters.OBJECT] as String?)?.let { CypherJson.readTree(it) as ObjectNode }
            ?.properties()?.filter { it.key.startsWith("_cyl_") }?.associate { it.key to CypherJson.writeValueAsString(it.value) }
            .orEmpty()
        return own + inObject
    }

    private fun ints(n: Int, from: Int = 1) = (from until from + n).joinToString(", ", "[", "]")

    private fun map(n: Int) = (1..n).joinToString(", ", "{", "}") { "k$it: $it" }

    @Test
    fun `a constant list of 16 leaves is bound and one of 15 is written`() {
        stores.forEach { store ->
            val bound = compiled(store, "MATCH (p:P) WHERE p.born IN ${ints(leaves)} RETURN p.name")
            assertEquals(mapOf("_cyl_0" to ints(leaves).replace(" ", "")), bound(bound), "$store")
            assertFalse(bound.sql.contains("${leaves - 1}, $leaves") || bound.sql.contains("${leaves - 1},$leaves"), "$store: ${bound.sql}")
            val written = compiled(store, "MATCH (p:P) WHERE p.born IN ${ints(leaves - 1)} RETURN p.name")
            assertEquals(emptyMap(), bound(written), "$store")
        }
    }

    @Test
    fun `each store reads the bound literal as its JSON`() {
        val cypher = "RETURN ${map(leaves)} AS m"
        assertTrue(compiled(Store.POSTGRES, cypher).sql.contains("CAST(\$_cyl_0 AS json)"), "a map keeps its keys' order on Postgres")
        assertTrue(compiled(Store.ORACLE, cypher).sql.contains("JSON(\$_cyl_0)"))
        assertTrue(compiled(Store.ORACLE, "RETURN ${(1..leaves).joinToString(", ", "[", "]") { "$it.5" }} AS l").sql.contains("JSON(\$_cyl_0 EXTENDED)"), "a float stays one")
        assertTrue(compiled(Store.SQLITE, cypher).sql.contains("\$_cyl_0"))
        assertTrue(compiled(Store.POSTGRES, "$cypher UNION ALL RETURN {a: 1} AS m").sql.contains("CAST(\$_cyl_0 AS json)"), "and in a UNION")
        // Compared, it is made jsonb, as json has no equality.
        val compared = compiled(Store.POSTGRES, "WITH ${map(leaves)} AS m RETURN m = \$p AS e", mapOf("p" to mapOf("a" to 1L))).sql
        assertTrue(Regex("CAST\\(\\w+\\.c1 AS jsonb\\) = CAST\\(\\\$_cy_p AS jsonb\\)").containsMatchIn(compared), compared)
    }

    @Test
    fun `statements that differ only in a bound literal are one SQL text`() {
        stores.forEach { store ->
            val one = compiled(store, "UNWIND ${ints(100)} AS i MATCH (p:P {id: i}) RETURN p.name")
            val other = compiled(store, "UNWIND ${ints(100, from = 101)} AS i MATCH (p:P {id: i}) RETURN p.name")
            assertEquals(one.sql, other.sql, "$store")
        }
    }

    @Test
    fun `the same literal twice is bound once`() {
        stores.forEach { store ->
            val compiled = compiled(store, "MATCH (p:P) WHERE p.a IN ${ints(leaves)} OR p.b IN ${ints(leaves)} RETURN p.name")
            assertEquals(setOf("_cyl_0"), bound(compiled).keys, "$store")
        }
    }

    @Test
    fun `only the outermost constant literal is bound whole`() {
        stores.forEach { store ->
            val compiled = compiled(store, "UNWIND [${map(leaves)}, ${map(leaves)}, ${ints(leaves)}] AS x RETURN x")
            val bound = bound(compiled)
            assertEquals(1, bound.size, "$store: $bound")
            assertEquals(3, CypherJson.readTree(bound.values.single()).size(), "$store")
        }
    }

    /**
     * The case of ORA-00979 (CypherQueryOracleTest "A null in a map and a missing key are one null", bound from 1 leaf): `{b: 1}`
     * bound on its own inside `[{a: null}, {b: 1}]` under a group by the unwound item. A constant literal of any size inside a
     * list or a map that isn't constant is written, not bound.
     */
    @Test
    fun `a constant literal inside one that isn't constant is never bound on its own`() {
        val statements = listOf(
            "UNWIND [{a: null}, ${map(leaves)}] AS x RETURN x.a, count(*)",
            "UNWIND [{a: null}, ${map(leaves)}] AS x WITH x.a AS a, count(*) AS c RETURN a, c",
            "UNWIND [null, ${ints(leaves)}] AS l RETURN l[0] AS v, count(*) AS c",
            "RETURN [\$x, ${ints(leaves)}] AS l",
            "RETURN {a: \$x, b: ${ints(leaves)}, c: ${map(leaves)}} AS m",
            "MATCH (p:P) RETURN [p.name, ${map(leaves)}] AS l",
            "RETURN [size(${ints(leaves)}), null] AS l",
        )
        stores.forEach { store ->
            statements.forEach { cypher -> assertEquals(emptyMap(), bound(compiled(store, cypher, mapOf("x" to 1L))), "$store: $cypher") }
        }
    }

    /** A literal is the same one wherever it stands: the same value within one that isn't constant leaves it unbound, written before it or after. */
    @Test
    fun `a literal also within one that isn't constant is unbound wherever it stands`() {
        stores.forEach { store ->
            assertEquals(emptyMap(), bound(compiled(store, "RETURN ${ints(leaves)} AS b, [null, ${ints(leaves)}] AS a")), "$store")
            assertEquals(emptyMap(), bound(compiled(store, "RETURN [null, ${ints(leaves)}] AS a, ${ints(leaves)} AS b")), "$store")
            // However deep within it.
            assertEquals(emptyMap(), bound(compiled(store, "RETURN ${ints(leaves)} AS b, [null, [${ints(leaves)}]] AS a")), "$store")
        }
    }

    /**
     * A long list of small items that hold nulls binds nothing: bound item by item, as every constant sub-literal was, one such
     * statement went from 2.4 s to 29.7 s on Oracle, with hundreds of binds.
     */
    @Test
    fun `a long list of small items holding nulls binds nothing`() {
        val items = (1..120).joinToString(", ", "[", "]") { "{id: $it, name: 'n$it', tags: ['a', 'b'], gone: null}" }
        listOf(
            "UNWIND $items AS row RETURN row.id, row.gone",
            "UNWIND $items AS row MERGE (n:P {id: row.id}) SET n.name = row.name RETURN count(n)",
        ).forEach { cypher ->
            stores.forEach { store -> assertEquals(emptyMap(), bound(compiled(store, cypher)), "$store: ${cypher.take(40)}") }
        }
    }

    @Test
    fun `a literal holding a null or the least whole number or negative zero is written`() {
        listOf(
            ints(leaves - 1).dropLast(1) + ", null]",
            ints(leaves - 1).dropLast(1) + ", -9223372036854775808]",
            ints(leaves - 1).dropLast(1) + ", -0.0]",
            ints(leaves - 1).dropLast(1) + ", -(-9223372036854775808)]",
            // A test of a number is no negated number.
            ints(leaves - 1).dropLast(1) + ", 5 IS NULL]",
        ).forEach { list ->
            stores.forEach { store -> assertEquals(emptyMap(), bound(compiled(store, "RETURN $list AS l")), "$store: $list") }
        }
        // A negated number is a constant, a float or a whole number.
        stores.forEach { store ->
            assertEquals(1, bound(compiled(store, "RETURN ${ints(leaves - 1).dropLast(1)}, -2.5] AS l")).size, "$store")
            assertEquals("[1,2,3,4,5,6,7,8,9,10,11,12,13,14,15,-3]", bound(compiled(store, "RETURN ${ints(leaves - 1).dropLast(1)}, -3] AS l")).values.single(), "$store")
        }
    }

    /** A truth value is a leaf, and a map's leaves are those of its values, however few its keys. */
    @Test
    fun `truth values and a map's nested values are counted as leaves`() {
        val truths = (1..leaves).joinToString(", ", "[", "]") { if (it % 2 == 0) "true" else "false" }
        stores.forEach { store ->
            assertEquals(truths.replace(" ", ""), bound(compiled(store, "RETURN $truths AS l")).values.single(), "$store")
            assertEquals("{\"a\":${ints(leaves).replace(" ", "")}}", bound(compiled(store, "RETURN {a: ${ints(leaves)}} AS m")).values.single(), "$store")
        }
    }

    @Test
    fun `a map literal that gives a key twice is written`() {
        val twice = (1..leaves).joinToString(", ", "{", ", k1: 0}") { "k$it: $it" }
        stores.forEach { store -> assertEquals(emptyMap(), bound(compiled(store, "RETURN $twice AS m")), "$store") }
    }

    @Test
    fun `the bound text holds texts as written and empty lists and maps within`() {
        val texts = listOf("it's", "a\\b", "\"q\"", "é", "\u2603", "😀")
        val written = texts.joinToString(", ") { "'" + it.replace("\\", "\\\\").replace("'", "\\'") + "'" }
        stores.forEach { store ->
            val bound = bound(compiled(store, "RETURN [[], {}, [[]], $written, ${ints(leaves).drop(1).dropLast(1)}] AS l")).values.single()
            val read = CypherJson.readTree(bound)
            assertEquals(listOf("[]", "{}", "[[]]"), (0..2).map { CypherJson.writeValueAsString(read[it]!!) }, "$store: $bound")
            assertEquals(texts, (3 until 3 + texts.size).map { read[it]!!.textValue() }, "$store: $bound")
        }
    }

    /** A key that begins with `$` is held with one more, as a parameter's is: the bound text holds it as the caller's map would. */
    @Test
    fun `a key that begins with a dollar is bound as a parameter's is`() {
        val keyed = (1..leaves).associate { "k$it" to it.toLong() } + ("\$t" to 0L)
        val written = keyed.entries.joinToString(", ", "{", "}") { (key, value) -> "`$key`: $value" }
        stores.forEach { store ->
            val given = compiled(store, "RETURN \$m AS m", mapOf("m" to keyed)).parameters.values.single()
            assertEquals(given, bound(compiled(store, "RETURN $written AS m")).values.single(), "$store")
        }
    }

    @Test
    fun `a whole float stays a float in the bound text and Oracle reads it as extended JSON beside whole numbers`() {
        val mixed = (1..leaves).joinToString(", ", "[", "]") { if (it % 2 == 0) "$it.0" else "$it" }
        listOf(Store.POSTGRES, Store.SQLITE).forEach { store ->
            assertEquals(mixed.replace(" ", ""), bound(compiled(store, "RETURN $mixed AS l")).values.single(), "$store")
        }
        val oracle = compiled(Store.ORACLE, "RETURN $mixed AS l")
        assertTrue(oracle.sql.contains("JSON(\$_cyl_0 EXTENDED)"), oracle.sql)
        val read = CypherJson.readTree(bound(oracle).values.single())
        assertEquals(1L, read[0]!!.longValue())
        assertEquals("2.0", read[1]!!["\$numberDouble"]!!.textValue())
    }

    @Test
    fun `a write binds its literals as entries of its one object`() {
        val batch = (1..20).joinToString(", ", "[", "]") { "{id: $it, name: 'n$it'}" }
        stores.forEach { store ->
            val compiled = compiled(store, "UNWIND $batch AS row CREATE (n:B) SET n = row RETURN count(n)")
            assertEquals(setOf(Parameters.OBJECT), compiled.parameters.keys, "$store")
            assertEquals(1, bound(compiled).size, "$store")
            assertFalse(compiled.sql.contains("n20"), "$store: the batch is no part of the SQL")
        }
        // A parameter the caller names as a bound literal would be doesn't meet one.
        stores.forEach { store ->
            val compiled = compiled(store, "UNWIND $batch AS row CREATE (n:B) SET n = row, n.x = \$_cyl_0 RETURN count(n)", mapOf("_cyl_0" to 7L))
            val entries = CypherJson.readTree(compiled.parameters[Parameters.OBJECT] as String)
            assertEquals(7L, entries["_cyl_0"]!!.longValue(), "$store")
            assertEquals(2, entries.size(), "$store")
        }
    }

    /** Past a caller's `_cyl_0`, two literals are each bound under a name of their own, in a read and in a write. */
    @Test
    fun `two literals beside a caller's _cyl_0 are bound apart`() {
        val one = ints(leaves)
        val other = ints(leaves, from = 2)
        stores.forEach { store ->
            listOf(
                "RETURN $one AS a, $other AS b, \$_cyl_0 AS c",
                "CREATE (n:B) SET n.a = $one, n.b = $other, n.c = \$_cyl_0 RETURN count(n)",
            ).forEach { cypher ->
                val bound = bound(compiled(store, cypher, mapOf("_cyl_0" to 7L)))
                // A write's object holds the caller's `_cyl_0` too, 7.
                assertEquals(setOf(one.replace(" ", ""), other.replace(" ", "")), bound.values.toSet() - "7", "$store: $cypher")
            }
        }
    }

    /** Oracle reads a write's bound literal that holds a float from its own entry of the object as extended JSON, so the float stays one. */
    @Test
    fun `Oracle reads a write's bound literal holding a float as extended JSON`() {
        val floats = (1..leaves).joinToString(", ", "[", "]") { "$it.5" }
        val compiled = compiled(Store.ORACLE, "UNWIND $floats AS x CREATE (n:B {v: x}) RETURN count(n)")
        assertTrue(compiled.sql.contains("JSON(JSON_QUERY(cy_params, '\$._cyl_0' RETURNING CLOB) EXTENDED)"), compiled.sql)
        assertEquals("1.5", CypherJson.readTree(bound(compiled).values.single())[0]!!["\$numberDouble"]!!.textValue())
    }

    /**
     * On Postgres a write reads its bound literal from the `jsonb` of its parameters, not the `json` a read binds: beside a `json`
     * value in a `UNION ALL` it is made `json` too, as the two can't be one column otherwise.
     */
    @Test
    fun `a Postgres write's bound literal is jsonb and made json beside a json value in a UNION ALL`() {
        val compiled = compiled(Store.POSTGRES, "CREATE (n:B) WITH n CALL (n) { RETURN ${map(leaves)} AS m UNION ALL RETURN {a: 1} AS m } RETURN m")
        val setup = compiled.setup.single()
        assertTrue(setup.contains("NULLIF((cy_params -> '_cyl_0'), 'null'::jsonb)"), setup)
        assertTrue(setup.contains("SELECT CAST(q8.c1 AS json) AS c1"), setup)
    }

    @Test
    fun `no literal is bound in the step of Oracle's reduce as it reads no bind`() {
        val compiled = compiled(Store.ORACLE, "RETURN reduce(s = 0, x IN \$l | s + x + size(${ints(leaves)})) AS r", mapOf("l" to listOf(1L, 2L)))
        assertEquals(emptyMap(), bound(compiled))
        // Nor one the step writes as a list.
        val listed = compiled(Store.ORACLE, "RETURN reduce(s = [], x IN \$l | s + ${ints(leaves)}) AS r", mapOf("l" to listOf(1L, 2L)))
        assertEquals(emptyMap(), bound(listed))
        assertFalse(listed.sql.contains("_cyl_"), listed.sql)
        // Its list, outside the step, is bound.
        assertEquals(1, bound(compiled(Store.ORACLE, "RETURN reduce(s = 0, x IN ${ints(leaves)} | s + x) AS r")).size)
    }

    @Test
    fun `a fragment binds no literal as a library names its fragments' parameters apart`() {
        stores.forEach { store ->
            val compiler = CypherCompiler.compiler(store, GraphOptions("g"))
            val fragment = compiler.condition("n.born IN ${ints(leaves)}", mapOf("n" to FragmentVariable.Node("n_")))
            assertEquals(emptyMap(), fragment.parameters, "$store")
        }
    }

    /** Wherever the outermost literal stands, it is bound once, and the SQL reads the name the parameters give it. */
    @Test
    fun `a literal in a subquery a comprehension a CASE or a group is bound and read`() {
        val l = ints(leaves)
        listOf(
            "CALL { UNWIND $l AS x RETURN x } RETURN x",
            "MATCH (p:P) CALL (p) { WITH p WHERE p.born IN $l RETURN p.name AS n } RETURN n",
            "RETURN [x IN $l WHERE x > 3 | x * 2] AS l",
            "MATCH (p:P) RETURN CASE WHEN p.born > 3 THEN $l ELSE [] END AS l",
            "MATCH (p:P) WHERE EXISTS { MATCH (p) WHERE p.born IN $l } RETURN p.name",
            "MATCH (p:P) OPTIONAL MATCH (q:P) WHERE q.born IN $l RETURN p.name, q.name",
            "MATCH (p:P) WITH count(p) AS c RETURN c, $l AS l",
            "MATCH (p:P) RETURN $l AS l, count(p) AS c",
            "MATCH (p:P) WITH collect(p.born) AS bs RETURN [x IN $l WHERE x IN bs] AS l",
            "RETURN $l AS a UNION RETURN $l AS a",
        ).forEach { cypher ->
            stores.forEach { store ->
                val compiled = compiled(store, cypher)
                assertEquals(mapOf("_cyl_0" to l.replace(" ", "")), compiled.parameters, "$store: $cypher")
                assertTrue(compiled.sql.contains("\$_cyl_0"), "$store: $cypher")
            }
        }
    }

    /** The literals a compiler binds are each statement's own: one compiled before leaves none to the next, nor its names. */
    @Test
    fun `a compiler binds each statement's literals afresh`() {
        stores.forEach { store ->
            val compiler = CypherCompiler.compiler(store, GraphOptions("g"))
            assertEquals(setOf("_cyl_0"), compiler.compile("RETURN ${ints(leaves)} AS l").parameters.keys, "$store")
            // A fragment of the same literal, compiled next, binds none.
            assertEquals(emptyMap(), compiler.condition("n.born IN ${ints(leaves)}", mapOf("n" to FragmentVariable.Node("n_"))).parameters, "$store")
            assertEquals(emptyMap(), compiler.compile("RETURN [${ints(leaves)}, null] AS l").parameters, "$store")
            assertEquals(mapOf("_cyl_0" to ints(leaves, from = 2).replace(" ", "")), compiler.compile("RETURN ${ints(leaves, from = 2)} AS l").parameters, "$store")
            val fragment = compiler.condition("n.born IN ${ints(leaves)}", mapOf("n" to FragmentVariable.Node("n_")))
            assertEquals(emptyMap(), fragment.parameters, "$store")
            assertEquals(setOf("_cyl_0"), compiler.compile("RETURN ${ints(leaves)} AS l").parameters.keys, "$store")
        }
    }

    /** Through the JSON entry, a bound literal is one more of the answer's `parameters`: its name and its JSON text. */
    @Test
    fun `the JSON answer gives a bound literal as a parameter of its text`() {
        stores.forEach { store ->
            val answer = CypherJson.readTree(CompileJson.compile("{\"store\": \"${store.name.lowercase()}\", \"graph\": {\"name\": \"g\"}, \"cypher\": \"RETURN ${ints(leaves)} AS l\"}"))
            assertEquals(ints(leaves).replace(" ", ""), answer["parameters"]!!["_cyl_0"]!!.textValue(), "$store")
            assertTrue(answer["sql"]!!.textValue()!!.contains("\$_cyl_0"), "$store")
        }
    }

    /** A compiler made by its own constructor, as a library's may be, binds them too. */
    @Test
    fun `a compiler made by its constructor binds literals`() {
        listOf(PostgresCypherCompiler("g"), OracleCypherCompiler("g"), SqliteCypherCompiler("g")).forEach { compiler ->
            assertEquals(setOf("_cyl_0"), compiler.compile("RETURN ${ints(leaves)} AS l").parameters.keys, "$compiler")
        }
    }

    @Test
    fun `a host may turn binding off`() {
        val cypher = "MATCH (p:P) WHERE p.born IN ${ints(leaves)} RETURN p.name"
        stores.forEach { store ->
            assertEquals(emptyMap(), bound(compiled(store, cypher, bindLiterals = false)), "$store")
            val name = store.name.lowercase()
            fun json(graph: String) = CypherJson.readTree(CompileJson.compile("{\"store\": \"$name\", \"graph\": $graph, \"cypher\": \"$cypher\"}"))["parameters"]!!
            assertTrue(json("{\"name\": \"g\"}").has("_cyl_0"), "$store")
            assertTrue(json("{\"name\": \"g\", \"bindLiterals\": true}").has("_cyl_0"), "$store")
            assertFalse(json("{\"name\": \"g\", \"bindLiterals\": false}").has("_cyl_0"), "$store")
        }
        assertEquals(
            "{\"error\":\"A request's graph gives bindLiterals as true or false.\"}",
            CompileJson.compile("{\"store\": \"postgres\", \"graph\": {\"name\": \"g\", \"bindLiterals\": \"no\"}, \"cypher\": \"RETURN 1\"}"),
        )
    }
}
