package org.drivine.cypher

import org.drivine.DrivineInternalApi
import org.drivine.cypher.sql.FragmentVariable
import org.drivine.cypher.sql.OracleCypherCompiler
import org.drivine.cypher.sql.PostgresCypherCompiler
import org.drivine.cypher.sql.SqlCypherCompiler
import org.drivine.cypher.sql.SqliteCypherCompiler
import org.drivine.cypher.store.ddl.PostgresDdl
import org.junit.jupiter.api.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * liberation-data/drivine-cypher-spec#346: `toString()` of a value of open kind that is a list as the statement runs, a node's or a
 * relationship's property, `coalesce()` of one, or a variable an UNWIND binds, is its text as Neo4j writes a list (`[1, a]`), where
 * Postgres and SQLite gave the store's JSON text and Oracle null. It is written by a function the store keeps (Postgres's and Oracle's
 * `<graph>_list_text`, SQLite's host function `drivine_list_text`), called where the value is a list, so a value that isn't costs one
 * test of its kind more than before, where the text written out where it is read cost thousands of characters.
 */
class ListTextStoredTest {

    private val compilers: List<SqlCypherCompiler> = listOf(PostgresCypherCompiler("g"), OracleCypherCompiler("g"), SqliteCypherCompiler("g"))

    @Test
    fun `a stored list, a relationship's and coalesce() of one are written as Neo4j writes a list on SQLite`() = SqliteStore().use { store ->
        store.rows(
            "CREATE (n:Lists {i: [1, 2], f: [1.5, 2.0], s: ['a', 'b'], b: [true, false], d: [date('2024-02-29')], q: ['a\"b', \"c'd\"], e: [], " +
                "g: [1e20, 0.1], big: [9007199254740993], w: ['', ' x ']})-[:HAS {l: [1, 2], s: ['a', 'b']}]->(:Lists)",
        )
        assertEquals(
            listOf("""["[1, 2]","[1.5, 2.0]","[a, b]","[true, false]","[2024-02-29]","[a\"b, c'd]","[]","[1.0E20, 0.1]","[9007199254740993]","[,  x ]"]"""),
            store.rows(
                "MATCH (n:Lists) WHERE n.i IS NOT NULL RETURN [toString(n.i), toString(n.f), toString(n.s), toString(n.b), toString(n.d), toString(n.q), " +
                    "toString(n.e), toString(n.g), toString(n.big), toString(n.w)]",
            ).map(::compact),
        )
        assertEquals(listOf("""["[1, 2]","[a, b]"]"""), store.rows("MATCH ()-[r:HAS]->() RETURN [toString(r.l), toString(r.s)]").map(::compact))
        assertEquals(
            listOf("""["[a, b]","x",null,"1"]"""),
            store.rows("MATCH (n:Lists) WHERE n.i IS NOT NULL RETURN [toString(coalesce(n.s, 'x')), toString(coalesce(n.nope, 'x')), toString(n.nope), toString(n.i[0])]").map(::compact),
        )
    }

    @Test
    fun `a variable an UNWIND binds is written as Neo4j writes a list on SQLite`() = SqliteStore().use { store ->
        assertEquals(
            listOf("\"[1, a]\"", "\"2\"", "\"[x, [2, y]]\"", "\"[1.0, null]\"", "\"[2024-02-29]\""),
            store.rows("UNWIND [[1, 'a'], 2, ['x', [2, 'y']], [1.0, null], [date('2024-02-29')]] AS x RETURN toString(x)"),
        )
        assertContains(store.run("UNWIND [[1, {a: 1}], 2] AS x RETURN toString(x)"), "it holds a map")
    }

    @Test
    fun `toString() of a property calls the store's function where the value is a list, and is otherwise as it was`() {
        compilers.forEach { compiler ->
            val name = compiler::class.simpleName
            val sql = compiler.compile("MATCH (n) RETURN toString(n.p)").sql
            val call = if (compiler is SqliteCypherCompiler) "drivine_list_text(" else "g_list_text("
            assertEquals(1, Regex(Regex.escape(call)).findAll(sql).count(), "$name: $sql")
            // No list's items are read where the statement is written: the function reads them.
            assertFalse("ts1" in sql, "$name: $sql")
            // A property is no map, so it has no map's test, which fails by name (#301).
            assertFalse("#301" in sql, "$name: $sql")
        }
    }

    @Test
    fun `toString() of a property compiles to about the SQL it did, where the text written out cost thousands of characters`() {
        // Measured on main before #346 (14ac208e): what each store's SQL was, and what the routing adds, one
        // test of the value's kind and the function's call: `CASE WHEN <type> = 'array' THEN <scalar>(<g>_list_text(<value>)) ELSE … END`.
        // The text written out where it is read cost Postgres 6,170, Oracle 10,773 and SQLite 8,781 (the issue's numbers).
        val before = mapOf(PostgresCypherCompiler::class to POSTGRES_BEFORE, OracleCypherCompiler::class to ORACLE_BEFORE, SqliteCypherCompiler::class to SQLITE_BEFORE)
        compilers.forEach { compiler ->
            val name = compiler::class.simpleName
            val one = compiler.compile("MATCH (n) RETURN toString(n.p)").sql.length
            assertTrue(one <= before.getValue(compiler::class) + ONE_ARM, "$name: $one characters, ${before.getValue(compiler::class)} before")
            val three = compiler.compile("MATCH (n) RETURN [toString(n.a), toString(n.b), toString(n.c)]").sql.length
            assertTrue(three <= 3 * (before.getValue(compiler::class) + ONE_ARM), "$name: $three characters for three")
        }
    }

    @Test
    fun `Postgres writes the text out where the statement is given NaN or an infinity, whose stand-ins the function can't read`() {
        val compiler = PostgresCypherCompiler("g")
        val given = compiler.compile("RETURN toString(\$l)", mapOf("l" to listOf(1.0, Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY)))
        assertTrue(given.nonFinite)
        assertFalse("g_list_text(" in given.sql, given.sql)
        assertContains(given.sql, "'NaN'")
        assertContains(given.sql, "'Infinity'")
        // Given none, the same statement calls the function.
        assertContains(PostgresCypherCompiler("g").compile("RETURN toString(\$l)", mapOf("l" to listOf(1.0, 2.0))).sql, "g_list_text(")
        assertContains(PostgresCypherCompiler("g").compile("MATCH (n) RETURN toString(n.p)", mapOf("p" to Double.NaN)).sql, "'NaN'")
        // One the statement works out, a float divided by zero, is written out too.
        val workedOut = PostgresCypherCompiler("g").compile("UNWIND [[1.0 / 0.0], 2] AS x RETURN toString(x)")
        assertTrue(workedOut.nonFinite)
        assertFalse("g_list_text(" in workedOut.sql, workedOut.sql)
        assertContains(workedOut.sql, "'Infinity'")
        // A compiler reused calls the function again for the next statement given none (#540).
        val reused = PostgresCypherCompiler("g")
        reused.compile("RETURN toString(\$l)", mapOf("l" to listOf(Double.NaN)))
        assertContains(reused.compile("RETURN toString(\$l)", mapOf("l" to listOf(1.0, 2.0))).sql, "g_list_text(")
        // One in a list a list holds is written out too, and a map one holds still fails by name.
        val nested = PostgresCypherCompiler("g").compile("UNWIND \$l AS x RETURN toString(x)", mapOf("l" to listOf(listOf(listOf(Double.NaN), mapOf("a" to Double.NaN)), 2))).sql
        assertFalse("g_list_text(" in nested, nested)
        assertContains(nested, "'NaN'")
        assertContains(nested, "it holds ', 'a map'")
        // So is a fragment's, given one.
        @OptIn(DrivineInternalApi::class)
        val fragment = PostgresCypherCompiler("g").value("toString(n.p)", mapOf("n" to FragmentVariable.Node("n_")), mapOf("l" to listOf(Double.NaN))).terms.single()
        assertFalse("g_list_text(" in fragment, fragment)
        assertContains(fragment, "'NaN'")
    }

    @Test
    fun `Oracle calls the function where the session may call the function of temporal arithmetic, and writes the text out where it may not`() {
        val stored = OracleCypherCompiler("g")
        assertContains(stored.compile("MATCH (n) RETURN toString(n.p)").sql, "g_list_text(")
        assertTrue(stored.callsStoredTemporalArithmetic)
        val without = OracleCypherCompiler("g", true, true, emptySet(), null, false, false, false, temporalArithmeticStored = false)
        val sql = without.compile("MATCH (n) RETURN toString(n.p)").sql
        assertFalse("g_list_text(" in sql, sql)
        assertContains(sql, "LISTAGG(")
        assertFalse(without.callsStoredTemporalArithmetic)
        // A value of a known kind calls nothing.
        val none = OracleCypherCompiler("g")
        val known = none.compile("MATCH (n) RETURN toString(size(n.p))").sql
        assertFalse(none.callsStoredTemporalArithmetic, known)
    }

    @Test
    fun `the store's function's body is the compiler's own text of a list, as written out where the store keeps none`() {
        val ddl = PostgresDdl("g").ddl.single { it.startsWith("CREATE OR REPLACE FUNCTION g_list_text(") }
        val head = "CREATE OR REPLACE FUNCTION g_list_text(cy_list jsonb) RETURNS text LANGUAGE sql IMMUTABLE PARALLEL SAFE AS '"
        assertTrue(ddl.startsWith(head) && ddl.endsWith("'"), ddl.take(200))
        val body = ddl.substring(head.length, ddl.length - 1).replace("''", "'")
        assertTrue(body.startsWith("SELECT (SELECT '[' || COALESCE(string_agg("), body.take(200))
        assertContains(body, "jsonb_array_elements(cy_list)")
        val oracle = OracleCypherCompiler.listTextFunction("g")
        assertTrue(oracle.startsWith("FUNCTION g_list_text(cy_list JSON) RETURN VARCHAR2 IS\n"), oracle.take(200))
        assertContains(oracle, "JSON_TABLE(cy_list,")
        assertContains(oracle, "INTO r FROM DUAL;")
        // Its lines are short, as user_source keeps a line of 4,000 bytes at most, and its words are the body's.
        assertTrue(oracle.lines().all { it.length < 1_000 }, oracle.lines().maxOf { it.length }.toString())
        val words = { text: String -> text.split(Regex("\\s+")).filter(String::isNotEmpty) }
        assertEquals(words(OracleCypherCompiler("g").let { "SELECT " + listTextBodyOf(it) + " INTO r FROM DUAL;" }), words(oracle.lines().drop(3).dropLast(2).joinToString(" ")))
    }

    /** The store's function's body, as the compiler writes it ([SqlCypherCompiler.listTextBody], internal to the module). */
    private fun listTextBodyOf(compiler: SqlCypherCompiler) = compiler.listTextBody("cy_list")

    /** [json], a row's JSON text, without the spaces between its items. */
    private fun compact(json: String) = kotlinx.serialization.json.Json.parseToJsonElement(json).toString()

    private companion object {
        /** `MATCH (n) RETURN toString(n.p)`'s SQL on main before #346, in characters. */
        const val POSTGRES_BEFORE = 1_018
        const val ORACLE_BEFORE = 1_627
        const val SQLITE_BEFORE = 432

        /** What one test of the value's kind and the call of the store's function may add: the longest store's, Oracle's. */
        const val ONE_ARM = 400
    }
}
