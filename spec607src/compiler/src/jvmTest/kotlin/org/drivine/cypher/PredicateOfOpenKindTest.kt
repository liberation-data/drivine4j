package org.drivine.cypher

import org.drivine.cypher.sql.OracleCypherCompiler
import org.drivine.cypher.sql.PostgresCypherCompiler
import org.drivine.cypher.sql.SqliteCypherCompiler
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * A value whose kind the statement leaves open, read as a predicate (a WHERE, NOT, XOR, a CASE's WHEN, a list's filter or a
 * quantifier's) where it turns out a number, a text or a temporal value, is null, and never fails the statement; a list is read
 * as whether it holds an item, and a map as true (drivine-cypher-spec#445). Neo4j fails it, but only for a row its
 * other conditions leave; a SQL engine orders conditions as it likes, so a test as the statement runs failed statements for rows
 * they exclude (drivine-cypher-spec#453). writes.yaml pins those statements on each store; this runs the predicates on SQLite in
 * memory, and checks that no store's SQL of one can fail by name.
 */
class PredicateOfOpenKindTest {

    /** What [cypher] gives on SQLite in memory: its rows' first values as JSON text, or `fails` and the message. */
    private fun sqlite(cypher: String): String = SqliteHost.connection().use { c ->
        runCatching {
            c.createStatement().use { s ->
                s.executeQuery(SqliteCypherCompiler("g").compile(cypher).sql).use { r -> generateSequence { if (r.next()) r.getString(1) ?: "null" else null }.toList().toString() }
            }
        }.getOrElse { e -> "fails: ${e.message}" }
    }

    @Test
    fun `a predicate of open kind that turns out no truth value is null`() {
        for ((cypher, expected) in listOf(
            "UNWIND [true, 1] AS x WITH x WHERE x RETURN x" to "[true]",
            "UNWIND [true, false, null, 'a'] AS x WITH x WHERE x RETURN x" to "[true]",
            "UNWIND [true, 'a'] AS x RETURN NOT x" to "[false, null]",
            "UNWIND [true, 'b'] AS x RETURN x XOR true" to "[false, null]",
            "UNWIND [true, 1.5] AS x RETURN CASE WHEN x THEN 1 ELSE 0 END" to "[1, 0]",
            "WITH [true, 1] AS l RETURN [x IN l WHERE x]" to "[[true]]",
            "WITH [1, true] AS l RETURN any(x IN l WHERE x)" to "[true]",
            "WITH [1, false] AS l RETURN all(x IN l WHERE x)" to "[false]",
            "WITH [1, true] AS l UNWIND [0] AS i WITH i, l WHERE any(x IN l WHERE x) RETURN i" to "[0]",
            "UNWIND [true, date('2024-01-01')] AS x RETURN NOT x" to "[false, null]",
            "UNWIND [null, 1] AS x WITH x LIMIT 1 RETURN CASE WHEN x THEN 1 ELSE 0 END" to "[0]",
            "UNWIND [null, 1] AS x WITH x LIMIT 1 RETURN [y IN [x] WHERE y]" to "[[]]",
            "UNWIND [1, 'a', true] AS x RETURN x AND x IS NOT NULL" to "[null, null, true]",
            "UNWIND [1, 'a', false] AS x RETURN x OR x IS NULL" to "[null, null, false]",
        )) assertEquals(expected, sqlite(cypher), cypher)
    }

    @Test
    fun `a value of open kind beside a truth value written is that value`() {
        // Neo4j 2026.10.2 plans x AND true, x OR false and x XOR false as x, x AND false as false and x OR true as true, where it
        // types x as any value; x XOR true is NOT x (#555).
        for ((cypher, expected) in listOf(
            "UNWIND [1, 'a', {a: 1}, [], true, null] AS x RETURN x AND true" to "[1, \"a\", {\"a\":1}, [], true, null]",
            "UNWIND [1, 'a', [1], false] AS x RETURN [x OR false, false XOR x, x AND NOT false]" to "[[1,1,1], [\"a\",\"a\",\"a\"], [[1],[1],[1]], [false,false,false]]",
            "UNWIND [1, 'a', [1], null] AS x RETURN [x AND false, x OR true, x OR (false AND x)]" to "[[false,true,1], [false,true,\"a\"], [false,true,[1]], [false,true,null]]",
            "UNWIND [[1], [], true] AS x RETURN x XOR true" to "[false, true, false]",
            "UNWIND [1, 'a'] AS x WITH x AND true AS v RETURN v" to "[1, \"a\"]",
        )) assertEquals(expected, sqlite(cypher), cypher)
    }

    @Test
    fun `a value of open kind beside a truth value written keeps what it holds, its aggregate and its refusals`() {
        SqliteStore().use { store ->
            store.run("CREATE (:T {n: 1}), (:T {n: 5})")
            // x AND true is x, a list that holds null among them, which no property holds, as SET n.w = r.l stores none (#555).
            val rows = mapOf("rows" to listOf(mapOf("l" to listOf(1, null))))
            for (written in listOf("r.l", "r.l AND true", "r.l OR false", "coalesce(r.l AND true, 1)")) {
                val cypher = "UNWIND \$rows AS r MATCH (n:T) SET n.w = $written"
                assertTrue(store.run(cypher, rows).startsWith("fails: [SQLITE_ERROR] SQL error or missing database (java.sql.SQLException: A property is"), cypher)
            }
            // An aggregate beside a truth value that decides is compiled as before, one row, as a constant in its place gave a row of each.
            assertEquals("[false]", store.run("MATCH (n:T) RETURN max(n.n) AND false"))
            assertEquals("[true]", store.run("MATCH (n:T) RETURN max(n.n) OR (true OR max(n.n))"))
            assertEquals("[5]", store.run("MATCH (n:T) RETURN max(n.n) AND true"))
            // x beside a truth value that decides is compiled for what Neo4j refuses in it when it plans the statement, and read by no row:
            // a write it would fail for fails nothing, and a parameter it reads is bound only where the SQL reads it.
            assertTrue(store.run("MATCH (n:T) RETURN coalesce(n.n, {a: 1} + 1) AND false").startsWith("fails: + of a map takes"))
            assertEquals("[false, false]", store.run("MATCH (n:T) SET n.w = n.n[0] AND false RETURN n.w"))
            assertEquals("[true]", store.run("RETURN coalesce(\$p, \$f) OR true", mapOf("p" to null, "f" to 1.5)))
            assertEquals(emptyMap(), SqliteCypherCompiler("g").compile("RETURN coalesce(\$p, \$f) OR true", mapOf("p" to null, "f" to 1.5)).parameters)
            // A key worked out of a parameter, as Oracle binds one a comparison reads, is bound only where the SQL reads it too.
            assertEquals(emptyMap(), OracleCypherCompiler("g").compile("MATCH (n:T) RETURN CASE WHEN n.n = \$k THEN n.n END AND false", mapOf("k" to 1)).parameters)
            // A property read by its key is of any kind too, as Neo4j 2026.10.2 plans n['n'] AND true as n['n'].
            assertEquals("[1, 5]", store.run("MATCH (n:T) RETURN n['n'] AND true AS v ORDER BY v"))
            // Typed as a truth value where each query of a UNION gives one, and of no kind known where one gives another, whichever is first.
            for (cypher in listOf(
                "CALL { MATCH (n:T) RETURN n.n AND true AS x UNION RETURN 1 AS x } RETURN x + 1 AS y ORDER BY y",
                "CALL { RETURN 1 AS x UNION MATCH (n:T) RETURN n.n AND true AS x } RETURN x + 1 AS y ORDER BY y",
            )) assertEquals("[2, 6]", store.run(cypher), cypher)
            assertEquals(
                "fails: + of a truth value takes a text or a list, not an integer, as in Neo4j.",
                store.run("CALL { MATCH (n:T) RETURN n.n AND true AS x UNION MATCH (n:T) RETURN n.n OR false AS x } RETURN x + 1"),
            )
            // What takes no truth value refuses it, as it refuses a truth value written.
            for ((cypher, message) in listOf(
                "MATCH (n:T) RETURN (n.n AND true).a" to "A truth value has no properties.",
                "MATCH (n:T) RETURN sum(n.n AND true)" to "sum() and avg() take integers, floats and durations alone, as in Neo4j: sum() of a truth value.",
                "MATCH (n:T) RETURN date(n.t OR false)" to "date() takes a text or a map of its fields, not a truth value, as in Neo4j.",
                "MATCH (n:T) RETURN datetime({date: n.d AND true, hour: 1})" to "datetime() takes a date, a localdatetime or a datetime for date, not a truth value.",
            )) assertEquals("fails: $message", store.run(cypher), cypher)
        }
    }

    @Test
    fun `an item, an entry or a parameter of any kind beside a truth value written is that value, on each store`() {
        // Each as Neo4j 2026.10.2 gives it, beside a truth value written that is decided by a side of any kind too (#555).
        val cases = listOf(
            "UNWIND \$l AS v RETURN v AND true" to "[1]",
            "MATCH (n:T) WITH n.tags AS l RETURN l[0] AND true" to "[\"a\"]",
            "MATCH (n:T) WITH [n.n] AS l RETURN l[0] AND true" to "[1]",
            "MATCH (n:T) RETURN [last(n.tags) AND true, properties(n).n AND true, \$p.a AND true, \$l[0] AND true]" to "[[\"a\",1,1,1]]",
            "MATCH (n:T) RETURN collect(n.n)[0] AND true" to "[1]",
            "MATCH (n:T) RETURN [n.n AND (n.b OR true), n.n OR NOT true, n.n AND NOT NOT true, n.n AND NOT true]" to "[[1,1,1,false]]",
        )
        val parameters = mapOf("l" to listOf(1), "p" to mapOf("a" to 1))
        SqliteStore().use { store ->
            store.run("CREATE (:T {n: 1, tags: ['a'], b: false})")
            for ((cypher, expected) in cases) assertEquals(expected, store.run(cypher, parameters).replace(" ", ""), cypher)
        }
        for (compiler in listOf(PostgresCypherCompiler("g"), OracleCypherCompiler("g"))) for ((cypher, _) in cases) compiler.compile(cypher, parameters)
    }

    @Test
    fun `a variable beside a truth value written is folded as what it is bound to`() {
        // Neo4j 2026.10.2 types a variable a WITH binds as it types the value: one of any kind is folded, one of a kind it names
        // (size(), count(*), toString(), keys(), a slice, a value written) is refused when it plans the statement, and is
        // compiled as before here, not folded: a list refused, a number or a text read as a condition (#555).
        SqliteStore().use { store ->
            store.run("CREATE (:T {n: 1, t: 'x', tags: ['a'], b: true})")
            for ((cypher, expected) in listOf(
                "MATCH (n:T) WITH n.n AS v RETURN v AND true" to "[1]",
                "MATCH (n:T) WITH coalesce(n.n, 1) AS v RETURN v AND true" to "[1]",
                "MATCH (n:T) WITH max(n.n) AS v RETURN v AND true" to "[1]",
                "MATCH (n:T) WITH collect(n.n) AS l RETURN l[0] AND true" to "[1]",
                "MATCH (n:T) WITH n.n AND true AS v RETURN v AND true" to "[1]",
                "MATCH (n:T) WITH CASE WHEN n.b THEN n.n END AS v RETURN v AND true" to "[1]",
                "UNWIND [1, 'x'] AS v WITH v RETURN v AND true" to "[1, \"x\"]",
                // Typed by Neo4j, so compiled as before: an item of a comprehension of integers, an entry of a map written, an
                // item unwound from a list of integers (measured on Neo4j 2026.10.2, each refused when it plans the statement).
                "MATCH (n:T) WITH [x IN n.tags | size(x)] AS l RETURN l[0] AND true" to "[null]",
                "MATCH (n:T) WITH {a: 1} AS m RETURN m.a AND true" to "[null]",
                "MATCH (n:T) WITH {a: size(n.tags)} AS m RETURN m.a AND true" to "[null]",
                "MATCH (n:T) WITH size(n.tags) AS s WITH collect(s) AS l UNWIND l AS v RETURN v AND true" to "[null]",
                "MATCH (n:T) WITH [size(n.tags)] AS l UNWIND l AS v RETURN v AND true" to "[null]",
                // Items written of two kinds are of any kind, and a UNION column one of whose queries gives any value is too.
                "UNWIND [[1], {a: 1}] AS v RETURN v AND true" to "[[1], {\"a\":1}]",
                // An integer and a float are both numbers, as Neo4j types `[1, 2.5]` as a list of numbers: compiled as before.
                "UNWIND [1, 2.5] AS v RETURN v AND true" to "[null, null]",
                "WITH [1, 2.5] AS l RETURN l[1] AND true" to "[null]",
                "CALL { MATCH (n:T) RETURN size(n.tags) AS s UNION ALL MATCH (n:T) RETURN toString(n.n) AS s } RETURN s AND true" to "[null, null]",
                "MATCH (n:T) WITH size(n.tags) AS s RETURN s AND true" to "[null]",
                "MATCH (n:T) WITH count(*) AS c RETURN c OR false" to "[null]",
                "MATCH (n:T) WITH toString(n.n) AS u RETURN u OR false" to "[null]",
                "MATCH (n:T) WITH n, keys(n) AS k RETURN k OR false" to "fails: OR takes a truth value, not a list, as in Neo4j.",
                // Not folded: read as the row is, as a slice carried by a WITH is read where Neo4j refuses it (#445).
                "MATCH (n:T) WITH n.tags[0..1] AS t RETURN t AND true" to "[true]",
                // Typed through a renaming WITH, WITH *, DISTINCT, ORDER BY, a CALL { … }'s RETURN, and a UNION whose every query types it.
                "MATCH (n:T) WITH size(n.tags) AS s WITH s AS t RETURN t AND true" to "[null]",
                "MATCH (n:T) WITH n.n AS s WITH * RETURN s AND true" to "[1]",
                "MATCH (n:T) WITH size(n.tags) AS s WITH * RETURN s AND true" to "[null]",
                "MATCH (n:T) WITH DISTINCT size(n.tags) AS s ORDER BY s RETURN s AND true" to "[null]",
                "CALL { MATCH (n:T) RETURN size(n.tags) AS s } RETURN s AND true" to "[null]",
                "CALL { MATCH (n:T) RETURN size(n.tags) AS s UNION ALL RETURN 2 AS s } RETURN s AND true" to "[null, null]",
                "CALL { MATCH (n:T) RETURN size(n.tags) AS s UNION ALL MATCH (n:T) RETURN n.n AS s } RETURN s AND true" to "[1, 1]",
                "MATCH (n:T) SET n.x = 1 WITH n, n.n AS v RETURN v AND true" to "[1]",
                // An item of a list a WITH binds to collect() or a list written of such values is typed as they are.
                "MATCH (n:T) WITH size(n.tags) AS s WITH collect(s) AS l RETURN l[0] AND true" to "[null]",
                "MATCH (n:T) WITH toString(n.n) AS u WITH [u] AS l RETURN l[0] AND true" to "[null]",
                "MATCH (n:T) WITH n.n AS v WITH collect(v) AS l, [v] AS m RETURN [l[0] AND true, m[0] AND true]" to "[[1,1]]",
                "CALL { MATCH (n:T) WITH size(n.tags) AS s RETURN collect(s) AS l UNION ALL RETURN [2] AS l } RETURN l[0] AND true" to "[null, null]",
                "CALL { MATCH (n:T) WITH size(n.tags) AS s RETURN collect(s) AS l UNION ALL MATCH (n:T) RETURN [n.n] AS l } RETURN l[0] AND true" to "[1, 1]",
            )) assertEquals(expected, store.run(cypher), cypher)
            // Carried by a WITH in a statement that writes, a size() is still typed so: read as a condition, it fails. So is an item of a
            // collect() of one, and a value folded beside a truth value written is still typed as a truth value.
            assertTrue(store.run("MATCH (n:T) SET n.x = 1 WITH n, size(n.tags) AS s RETURN s AND true").startsWith("fails: "))
            assertTrue(store.run("MATCH (n:T) SET n.x = 1 WITH n, size(n.tags) AS s WITH n, collect(s) AS l RETURN l[0] AND true").startsWith("fails: "))
            assertEquals("[1]", store.run("MATCH (n:T) SET n.x = 1 WITH n, n.n AS s WITH n, collect(s) AS l RETURN l[0] AND true"))
            assertEquals(
                "fails: + of a truth value takes a text or a list, not an integer, as in Neo4j.",
                store.run("MATCH (n:T) SET n.x = 1 WITH n, n.n AND true AS v RETURN v + 1"),
            )
            // Written: not folded, so the number fails the statement as a condition, and nothing is set.
            assertTrue(store.run("MATCH (n:T) WITH n, size(n.tags) AS s SET n.w = s AND true").startsWith("fails: "))
            assertEquals("[null]", store.run("MATCH (n:T) RETURN n.w"))
        }
    }

    @Test
    fun `a list or a map of open kind is read as Neo4j reads it`() {
        // A list is true where it holds an item, and a map true, an empty one too, as Neo4j 2026.10.2 reads them (#445).
        for ((cypher, expected) in listOf(
            "UNWIND [true, false, null, [1]] AS x WITH x WHERE x IS NULL OR x RETURN x" to "[true, null, [1]]",
            "UNWIND [true, false, null, [1], []] AS x RETURN NOT x" to "[false, true, null, false, true]",
            "UNWIND [true, {a: 1}, {}] AS x RETURN NOT x" to "[false, false, false]",
            "UNWIND [[1], {a: 1}, [], {}, null] AS x WITH x WHERE x RETURN count(x)" to "[3]",
            "UNWIND [1, 'a', {a: 1}, [], true] AS x RETURN x AND x IS NOT NULL" to "[null, null, true, false, true]",
            "UNWIND [1, 'a', {a: 1}, [1], false] AS x RETURN x OR x IS NULL" to "[null, null, true, true, false]",
            "UNWIND [[1], []] AS l WITH [l, false] AS p RETURN [[x IN p WHERE x], any(x IN p WHERE x)]" to "[[[[1]],true], [[],false]]",
        )) assertEquals(expected, sqlite(cypher), cypher)
    }

    @Test
    fun `a stored list is read as whether it holds an item, and a stored temporal value as null, in a read and a write`() {
        // A stored property is never a map: its object is a temporal value's tag, read with no map branch (#445).
        SqliteStore().use { store ->
            store.run("CREATE (:T {i: 1, l: ['a'], e: [], d: date('2024-01-01'), z: 'kept'}), (:T {i: 2, l: [], e: [], d: date('2024-01-01'), z: 'kept'})")
            assertEquals("[1]", store.run("MATCH (n:T) WHERE n.l RETURN n.i"))
            assertEquals("""[[false,true,null,true,"y",false,true]]""",
                store.run("MATCH (n:T {i: 1}) RETURN [NOT n.l, NOT n.e, NOT n.d, n.e XOR true, CASE WHEN n.l THEN 'y' ELSE 'n' END, n.l AND n.e, n.l OR n.e]").replace(" ", ""))
            assertEquals("[[true,true,false,false]]", store.run("RETURN [\$l AND true, \$l OR false, NOT \$l, \$l XOR true]", mapOf("l" to listOf(1))).replace(" ", ""))
            assertEquals("[]", store.run("MATCH (n:T) WHERE n.l SET n.z = 'set'"))
            assertEquals("""[[1,"set"],[2,"kept"]]""", store.run("MATCH (n:T) RETURN [n.i, n.z] ORDER BY n.i").replace(" ", ""))
            // A temporal value fails a write, as in Neo4j (#493), and leaves the data as it was.
            assertTrue(store.run("MATCH (n:T) WHERE n.d SET n.z = 'd'").startsWith("fails"))
            assertEquals("[]", store.run("MATCH (n:T) WHERE NOT n.l DETACH DELETE n"))
            assertEquals("[1]", store.run("MATCH (n:T) RETURN n.i"))
        }
    }

    @Test
    fun `NaN of open kind read as a condition is a number, null, not a map, on SQLite`() {
        // SQLite's JSON holds NaN as an object, which was read as a map, true, where a number is null (#445, #453).
        SqliteStore().use { store ->
            assertEquals("[null, false]", store.run("UNWIND [\$f, true] AS x RETURN NOT x", mapOf("f" to Double.NaN)))
            assertEquals("[2]", store.run("UNWIND [\$f, true, {}] AS x WITH x WHERE x RETURN count(x)", mapOf("f" to Double.NaN)))
            assertEquals("[null, false]", store.run("UNWIND [0.0 / 0.0, true] AS x RETURN NOT x"))
        }
    }

    @Test
    fun `a predicate does not fail for a row another condition excludes, in either order`() {
        val rows = "UNWIND [{k: 'flag', v: true}, {k: 'flag', v: false}, {k: 'num', v: 5}, {k: 'text', v: 'x'}] AS m WITH m WHERE "
        for (guard in listOf("m.k = 'flag'", "m.k IN ['flag']", "m.k STARTS WITH 'fl'")) {
            for (condition in listOf("$guard AND NOT m.v", "NOT m.v AND $guard")) assertEquals("[false]", sqlite("${rows}$condition RETURN m.v"), condition)
        }
        for (condition in listOf("m.k <> 'flag' OR NOT m.v", "NOT m.v OR m.k <> 'flag'")) assertEquals("[false, 5, \"x\"]", sqlite("${rows}$condition RETURN m.v"), condition)
    }

    @Test
    fun `no store's SQL of a predicate of open kind fails by name`() {
        // A failure as the statement runs carries its message (textFailure).
        for (compiler in listOf(PostgresCypherCompiler("g"), OracleCypherCompiler("g"), SqliteCypherCompiler("g"))) {
            for (cypher in listOf(
                "MATCH (n) WHERE n.v RETURN n.i",
                "MATCH (n) WHERE NOT n.v RETURN n.i",
                "MATCH (n) RETURN n.v XOR true",
                "MATCH (n) RETURN CASE WHEN n.v THEN 1 END, [x IN n.l WHERE x], any(x IN n.l WHERE x), all(x IN n.l WHERE x)",
                "MATCH (n) WHERE n.a = 1 AND n.b > 2 OR NOT n.c STARTS WITH 'x' RETURN n",
                "MATCH (n) WHERE n.a AND n.b OR n.c RETURN n",
            )) {
                val sql = compiler.compile(cypher).sql
                assertFalse("as in Neo4j" in sql, "${compiler::class.simpleName}, $cypher: $sql")
            }
        }
    }
}
