package org.drivine.cypher

import org.drivine.cypher.sql.SqliteCypherCompiler
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * On SQLite, a number is counted and grouped by its value, not by its JSON text: `1` and `1.0`, and `0`, `0.0` and `-0.0`, are
 * one, as in Neo4j and on the other stores, where SQLite's text kept them apart (writes.yaml, "A zero and a whole float
 * compared, counted and grouped with the integer they equal"; drivine-cypher-spec#309). `DISTINCT` and a `UNION` keep a number
 * by its value too, each row where the first of its kind came (writes.yaml, "#309's remaining paths"; drivine-cypher-spec#315),
 * and a list or a map by the numbers it holds, `[1]` as `[1.0]`, keyed by `drivine_value_key`. Run on SQLite in memory.
 */
class SqliteNumberGroupsTest {

    /** The single value [cypher] gives over nodes of the label CyWrite whose `k` is each of [ks], JSON text as SQLite stores it. */
    private fun run(cypher: String, ks: List<String>): String = SqliteHost.connection().use { c ->
        c.createStatement().use { s ->
            s.execute("CREATE TABLE g_node (nid INTEGER PRIMARY KEY, labels TEXT, props TEXT, stamp TEXT)")
            ks.forEach { k -> s.execute("INSERT INTO g_node (labels, props) VALUES ('[\"CyWrite\"]', '{\"k\":$k}')") }
            s.executeQuery(SqliteCypherCompiler("g").compile(cypher).sql).use { r -> r.next(); r.getString(1) }
        }
    }

    private val zeros = listOf("-0.0", "0.0", "0", "1", "1.0")

    @Test
    fun countDistinctAndGroupsKeyANumberByItsValue() {
        assertEquals("2", run("MATCH (n:CyWrite) RETURN count(DISTINCT n.k)", zeros))
        assertEquals("[2,3]", run("MATCH (n:CyWrite) WITH n.k AS k, count(*) AS c WITH c ORDER BY c RETURN collect(c)", zeros))
    }

    @Test
    fun anIntegerPast2To53StaysApartFromTheDoubleNearestIt() {
        // SQLite compares an INTEGER with a REAL exactly: 2^53 + 1 is not the float 2^53, which 2^53 is.
        val near = listOf("9007199254740993", "9007199254740992.0", "9007199254740992")
        assertEquals("2", run("MATCH (n:CyWrite) RETURN count(DISTINCT n.k)", near))
        assertEquals("[1,2]", run("MATCH (n:CyWrite) WITH n.k AS k, count(*) AS c WITH c ORDER BY c RETURN collect(c)", near))
    }

    @Test
    fun aTextOrAListIsKeptApartFromTheNumberItSpells() {
        val kinds = listOf("1", "\"1\"", "[1]", "1.0", "true")
        assertEquals("4", run("MATCH (n:CyWrite) RETURN count(DISTINCT n.k)", kinds))
    }

    @Test
    fun distinctKeepsTheOrderItsRowsComeIn() {
        // writes.yaml, "DISTINCT keeps the order its rows come in": grouped by the numbers' values beside each row's number, each
        // where its first row came (#316); in no order seen, its rows are numbered as they come, and grouped by value all the same.
        val ordered = "UNWIND [{k: 3}, {k: 1}, {k: 2}, {k: 1}] AS m WITH m ORDER BY m.k DESC WITH DISTINCT m.k AS k"
        assertEquals("[3,2,1]", run("$ordered RETURN collect(k)", emptyList()))
        assertEquals("[3,2]", run("$ordered LIMIT 2 RETURN collect(k)", emptyList()))
        val sql = SqliteCypherCompiler("g").compile("MATCH (n:CyWrite) RETURN DISTINCT n.k AS k").sql
        assertTrue("SELECT DISTINCT" !in sql && "ROW_NUMBER() OVER () AS rn" in sql && Regex("""GROUP BY CASE WHEN json_type\(q\d+\.c1\)""").containsMatchIn(sql), sql)
        // An item that is no number, a text, is kept distinct by its text, as before.
        assertTrue("SELECT DISTINCT" in SqliteCypherCompiler("g").compile("MATCH (n:CyWrite) RETURN DISTINCT toString(n.k) AS k").sql)
    }

    /** Each row [cypher] gives, its first value as JSON text, after [setup] has run, on a store of its own. */
    private fun rows(cypher: String, setup: String? = null): List<String> = SqliteStore().use { store ->
        setup?.let(store::rows)
        store.rows(cypher)
    }

    @Test
    fun distinctKeepsANumberByItsValue() {
        // writes.yaml, "#309's remaining paths: DISTINCT of float arithmetic", and "A zero and a whole float ...", WITH DISTINCT.
        assertEquals(listOf("2"), rows("MATCH (n:CyWrite) RETURN DISTINCT n.k + n.k AS s", "CREATE (:CyWrite {k: 1}), (:CyWrite {k: 1.0})"))
        assertEquals(listOf("2"), rows("MATCH (n:CyWrite) WITH DISTINCT n.k AS k RETURN count(*)", "CREATE (:CyWrite {k: 0.0}), (:CyWrite {k: 0}), (:CyWrite {k: 1}), (:CyWrite {k: 1.0})"))
        // The first of its kind is given, in the order its rows come.
        assertEquals(listOf("1"), rows("UNWIND [1, 1.0] AS x RETURN DISTINCT x"))
        assertEquals(listOf("1.0"), rows("UNWIND [1.0, 1] AS x RETURN DISTINCT x"))
        assertEquals(listOf("[1.0,\"a\"]", "[1,\"b\"]"), rows("UNWIND [1.0, 1, 1, 1.0] AS x WITH x, CASE WHEN x = 1 AND toString(x) = '1' THEN 'b' ELSE 'a' END AS t RETURN DISTINCT x, t"))
        // Its own order, of the first row of each kind.
        assertEquals(listOf("3", "2.0", "1"), rows("UNWIND [1, 2.0, 1.0, 3, 2] AS x RETURN DISTINCT x ORDER BY x DESC"))
        assertEquals(listOf("2", "3"), rows("UNWIND [3, 1, 1.0, 2] AS x RETURN DISTINCT x ORDER BY x SKIP 1 LIMIT 2"))
        // In a CALL { … }, for each row it runs for.
        assertEquals(listOf("[1,1]", "[2,1]"), rows("UNWIND [1, 2] AS y CALL (y) { UNWIND [1, 1.0] AS x RETURN DISTINCT x } RETURN y, x"))
        // A text and a list are no numbers, kept apart from the number they spell.
        assertEquals(listOf("\"1\"", "1", "[1]"), rows("UNWIND [1, '1', [1], 1.0] AS x RETURN DISTINCT x").sorted())
    }

    @Test
    fun distinctKeepsEachNaNApartInTheOrderItCame() {
        // drivine-cypher-spec#315, from #316's review, as Neo4j 2026.10.1 gives it: 1 and 1.0 one, each NaN apart.
        val given = rows("UNWIND [2.0, 0.0/0.0, 1, 0.0/0.0, 2.0, 1.0] AS x WITH DISTINCT x LIMIT 5 RETURN x")
        assertEquals(listOf("2.0", "NaN", "1", "NaN"), given.map { if ("NaN" in it) "NaN" else it })
    }

    @Test
    fun aUnionKeepsANumberByItsValue() {
        // writes.yaml, "#309's remaining paths: a UNION's rows": the first of its kind, where it came.
        assertEquals(listOf("1.0E-200", "0", "1"), rows("RETURN 1.0e-200 AS k UNION RETURN 0 AS k UNION RETURN 1 AS k UNION RETURN 1.0 AS k").map { it.uppercase() })
        assertEquals(listOf("1.0"), rows("RETURN 1.0 AS k UNION RETURN 1 AS k"))
        // UNION ALL keeps every row, as before.
        assertEquals(listOf("1", "1.0"), rows("RETURN 1 AS k UNION ALL RETURN 1.0 AS k"))
        assertEquals(listOf("[1,\"x\"]", "[1,\"1\"]"), rows("RETURN 1 AS a, 'x' AS b UNION RETURN 1.0 AS a, 'x' AS b UNION RETURN 1 AS a, '1' AS b"))
        assertEquals(listOf("1", "\"1\"", "[1]"), rows("UNWIND [1, '1', [1]] AS x RETURN x AS k UNION UNWIND [1.0, '1', [1]] AS x RETURN x AS k"))
        // Grouped by each item's value, the result read of the group's first row beside its least place.
        val sql = SqliteCypherCompiler("g").compile("RETURN 1 AS a, 'x' AS b UNION RETURN 1.0 AS a, 'x' AS b").sql
        assertTrue("GROUP BY CASE WHEN json_type(u.result -> '\$[0]') IN ('integer', 'real') THEN NULL WHEN json_type(u.result -> '\$[0]') IN ('array', 'object') " +
            "THEN drivine_value_key(u.result -> '\$[0]') ELSE u.result -> '\$[0]' END" in sql, sql)
        assertTrue("u.result -> '\$[1]'\n" in sql, sql)
    }

    @Test
    fun aUnionInACallOrASubqueryKeepsANumberByItsValue() {
        // queries.yaml, "A UNION in CALL { … } or COUNT { … } keeps a number by its value": in CALL { … }, the first of its kind.
        assertEquals(listOf("1"), rows("CALL { RETURN 1 AS k UNION RETURN 1.0 AS k } RETURN k"))
        assertEquals(listOf("1.0"), rows("CALL { RETURN 1.0 AS k UNION RETURN 1 AS k } RETURN k"))
        assertEquals(listOf("[1,\"x\"]"), rows("CALL { RETURN 1 AS a, 'x' AS b UNION RETURN 1.0 AS a, 'x' AS b } RETURN [a, b]"))
        assertEquals(listOf("1", "2"), rows("UNWIND [1, 2] AS y CALL (y) { RETURN y AS k UNION RETURN y * 1.0 AS k } RETURN k"))
        // A text is no number, kept apart from the number it spells; UNION ALL keeps every row, as before.
        assertEquals(listOf("\"1\"", "1"), rows("CALL { RETURN 1 AS k UNION RETURN '1' AS k UNION RETURN 1.0 AS k } RETURN k").sorted())
        assertEquals(listOf("1", "1.0"), rows("CALL { RETURN 1 AS k UNION ALL RETURN 1.0 AS k } RETURN k").sorted())
        // COUNT { … }, and EXISTS { … }, which a UNION's rows leave as it was.
        assertEquals(listOf("1"), rows("RETURN COUNT { RETURN 1 AS k UNION RETURN 1.0 AS k }"))
        assertEquals(listOf("2"), rows("RETURN COUNT { RETURN 0 AS k UNION RETURN 0.0 AS k UNION RETURN 1.0e-200 AS k }"))
        assertEquals(listOf("2"), rows("RETURN COUNT { RETURN 1 AS k UNION ALL RETURN 1.0 AS k }"))
        assertEquals(listOf("true"), rows("RETURN EXISTS { RETURN 1 AS k UNION RETURN 1.0 AS k }"))
        // A UNION of values that are no numbers is SQL's, as before.
        val texts = SqliteCypherCompiler("g").compile("CALL { RETURN 'a' AS k UNION RETURN 'b' AS k } RETURN k").sql
        assertTrue(Regex("""\n\s*UNION\n""").containsMatchIn(texts) && "first_row" !in texts, texts)
        val numbers = SqliteCypherCompiler("g").compile("CALL { RETURN 1 AS k UNION RETURN 1.0 AS k } RETURN k").sql
        assertTrue(!Regex("""\n\s*UNION\n""").containsMatchIn(numbers) && "first_row" in numbers, numbers)
    }

    @Test
    fun collectDistinctKeepsANumberByItsValue() {
        // queries.yaml, "collect(DISTINCT) keeps a number by its value": the first of its kind, in the order the rows come.
        assertEquals(listOf("[1]"), rows("UNWIND [1, 1.0] AS x RETURN collect(DISTINCT x)"))
        assertEquals(listOf("[1.0,2]"), rows("UNWIND [1.0, 1, 2, 2.0] AS x RETURN collect(DISTINCT x)"))
        assertEquals(listOf("[0]"), rows("UNWIND [0, 0.0, -0.0] AS x RETURN collect(DISTINCT x)"))
        assertEquals(listOf("2"), rows("UNWIND [1.0e-200, 0, 1.0e-200] AS x RETURN size(collect(DISTINCT x))"))
        assertEquals(listOf("[1,\"1\",[1]]"), rows("UNWIND [1, '1', [1], 1.0] AS x RETURN collect(DISTINCT x)"))
        assertEquals(listOf("[2]"), rows("MATCH (n:CyWrite) RETURN collect(DISTINCT n.k + n.k)", "CREATE (:CyWrite {k: 1}), (:CyWrite {k: 1.0})"))
        // An integer past 2^53 stays apart from the double nearest it, as SQLite compares them exactly.
        assertEquals(listOf("[9007199254740993,9007199254740992.0]"), rows("UNWIND [9007199254740993, 9007199254740992.0] AS x RETURN collect(DISTINCT x)"))
        // Each NaN apart, as before; and a list of texts as before, by its canonical text.
        assertEquals(listOf("2"), rows("UNWIND [0.0, 0.0] AS z RETURN size(collect(DISTINCT z / z))"))
        val texts = SqliteCypherCompiler("g").compile("UNWIND ['a', 'b'] AS x RETURN collect(DISTINCT x)").sql
        assertTrue("GROUP BY drivine_canonical(" in texts && "e.type IN ('integer', 'real')" !in texts, texts)
    }

    @Test
    fun aListOrAMapIsCountedAndGroupedByTheNumbersItHolds() {
        // writes.yaml, "#309's remaining paths: lists and maps holding 1 and 1.0": [1] is one with [1.0], {a: 1} with {a: 1.0}, as in
        // Neo4j, keyed by drivine_value_key, where SQLite's JSON text kept them apart.
        assertEquals(listOf("2"), rows("UNWIND [[1], [1.0], [2]] AS l RETURN count(DISTINCT l)"))
        assertEquals(listOf("2"), rows("UNWIND [{a: 1}, {a: 1.0}, {a: 2}] AS m RETURN count(DISTINCT m)"))
        assertEquals(listOf("2"), rows("UNWIND [{b: [0.0], a: 1}, {a: 1.0, b: [-0.0]}, {a: 1, b: [0]}, {a: 1, b: ['0']}] AS m RETURN count(DISTINCT m)"))
        // Grouped by.
        assertEquals(listOf("1", "2"), rows("UNWIND [[1], [1.0], [2]] AS l WITH l, count(*) AS c RETURN c ORDER BY c"))
        assertEquals(listOf("1", "2"), rows("UNWIND [{a: 1}, {a: 1.0}, {a: 2}] AS m WITH m, count(*) AS c RETURN c ORDER BY c"))
        // A property that may be a list or a map, or a number, as its value is read from the store.
        assertEquals("3", run("MATCH (n:CyWrite) RETURN count(DISTINCT n.k)", listOf("[1]", "[1.0]", "{\"a\":1}", "{\"a\":1.0}", "1", "1.0")))
        assertEquals("[2,2,2]", run("MATCH (n:CyWrite) WITH n.k AS k, count(*) AS c WITH c ORDER BY c RETURN collect(c)", listOf("[1]", "[1.0]", "{\"a\":1}", "{\"a\":1.0}", "1", "1.0")))
        // Apart where Neo4j finds them apart: 1e-200 from 0, 2^53 + 1 from the float 2^53, a text from the number it spells.
        assertEquals(listOf("5"), rows("UNWIND [[1.0e-200], [0], [9007199254740993], [9007199254740992.0], ['0']] AS l RETURN count(DISTINCT l)"))
        // A list of texts is no list of numbers, and is counted as before, by SQL alone.
        val texts = SqliteCypherCompiler("g").compile("UNWIND [['a'], ['b']] AS l RETURN count(DISTINCT l)").sql
        assertTrue("drivine_value_key" !in texts, texts)
    }

    @Test
    fun aListOrAMapIsKeptDistinctByTheNumbersItHolds() {
        assertEquals(listOf("[1]", "[2]"), rows("UNWIND [[1], [1.0], [2]] AS l RETURN DISTINCT l"))
        assertEquals(listOf("[1.0]", "[2]"), rows("UNWIND [[1.0], [1], [2]] AS l RETURN DISTINCT l"))
        assertEquals(listOf("2"), rows("UNWIND [{a: 1}, {a: 1.0}, {a: 2}] AS m WITH DISTINCT m RETURN count(*)"))
        // In a UNION, the statement's and in CALL { … } or COUNT { … }.
        assertEquals(listOf("[1]"), rows("RETURN [1] AS k UNION RETURN [1.0] AS k"))
        assertEquals(listOf("{\"a\":1.0}"), rows("RETURN {a: 1.0} AS k UNION RETURN {a: 1} AS k"))
        assertEquals(listOf("[[1],\"x\"]"), rows("RETURN [1] AS a, 'x' AS b UNION RETURN [1.0] AS a, 'x' AS b"))
        assertEquals(listOf("[1]"), rows("CALL { RETURN [1] AS k UNION RETURN [1.0] AS k } RETURN k"))
        assertEquals(listOf("1"), rows("RETURN COUNT { RETURN [1] AS k UNION RETURN [1.0] AS k }"))
        assertEquals(listOf("1"), rows("RETURN COUNT { RETURN {a: 1} AS k UNION RETURN {a: 1.0} AS k }"))
        assertEquals(listOf("2"), rows("RETURN COUNT { RETURN [1.0e-200] AS k UNION RETURN [0] AS k }"))
    }

    @Test
    fun collectDistinctKeepsAListOrAMapByTheNumbersItHolds() {
        assertEquals(listOf("[[1],[2]]"), rows("UNWIND [[1], [1.0], [2]] AS l RETURN collect(DISTINCT l)"))
        assertEquals(listOf("[{\"a\":1.0}]"), rows("UNWIND [{a: 1.0}, {a: 1}] AS m RETURN collect(DISTINCT m)"))
        assertEquals(listOf("[[1],1]"), rows("UNWIND [[1], 1, [1.0], 1.0] AS x RETURN collect(DISTINCT x)"))
        assertEquals(listOf("2"), rows("UNWIND [[1.0e-200], [0], [0.0]] AS l RETURN size(collect(DISTINCT l))"))
    }
}
