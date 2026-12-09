package org.drivine.cypher

import org.drivine.cypher.CompilerException
import org.drivine.cypher.spec.CypherSpec
import org.drivine.cypher.sql.OracleCypherCompiler
import org.drivine.cypher.sql.PostgresCypherCompiler
import org.drivine.cypher.sql.SqliteCypherCompiler
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestFactory
import org.junit.jupiter.api.assertThrows
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * A statement the compiler cannot make SQL of, or that is wrong as Cypher is, is refused when it is compiled,
 * with what is wrong, on each store alike: before the store is sent anything. The statements and messages are
 * the spec's, in `cypher/refusals.yaml`.
 */
class CompilerRefusalTest {

    private val spec = CypherSpec.load("refusals.yaml")

    @TestFactory
    fun postgres() = spec.tests("postgres", before = {}) { step -> PostgresCypherCompiler("g").compile(step.cypher, step.parameters); emptyList() }

    @TestFactory
    fun oracle() = spec.tests("oracle", before = {}) { step -> OracleCypherCompiler("g").compile(step.cypher, step.parameters); emptyList() }

    @TestFactory
    fun sqlite() = spec.tests("sqlite", before = {}) { step -> SqliteCypherCompiler("g").compile(step.cypher, step.parameters); emptyList() }

    @Test
    fun `collect(DISTINCT) beside a variable no other item is, outside its aggregates, is refused as collect() is`() {
        // Not in the spec yet: aggregatesFirst groups by each such variable, so it is refused before.
        listOf(PostgresCypherCompiler("g"), OracleCypherCompiler("g"), SqliteCypherCompiler("g")).forEach { compiler ->
            val refused = assertThrows<CompilerException> { compiler.compile("MATCH (p:Person) RETURN p.born, collect(DISTINCT p.name) + p.name") }.message!!
            assertTrue(refused.contains("names p outside its aggregates"), refused)
        }
    }

    @Test
    fun `a CREATE or MERGE of a node bound already with an empty map of properties is refused, as Neo4j refuses it`() {
        // #583 reads {} as no properties, but Neo4j (2026.10) still refuses it here: "Can't create node `a` with labels or properties here."
        listOf(PostgresCypherCompiler("g"), OracleCypherCompiler("g"), SqliteCypherCompiler("g")).forEach { compiler ->
            listOf(
                "MATCH (a) CREATE (a {})-[:R]->(b)",
                "MATCH (a) MERGE (a {})-[:R]->(b)",
                "MATCH (a) FOREACH (x IN [1] | CREATE (a {})-[:R]->(b))",
            ).forEach { cypher ->
                val refused = assertThrows<CompilerException>("${compiler::class.simpleName}: $cypher") { compiler.compile(cypher) }.message!!
                assertEquals("a is bound already, so a CREATE or MERGE makes no node of it with labels or properties.", refused)
            }
            compiler.compile("MATCH (a) CREATE (a)-[:R {}]->(b {})")
        }
    }

    @Test
    fun `a pattern used as an expression that names a variable not bound is refused, as Neo4j refuses it`() {
        // Neo4j (2026.x): 42N29 "Pattern expressions are not allowed to introduce new variables: `r`." The TCK's Pattern1 [10].
        listOf(PostgresCypherCompiler("g"), OracleCypherCompiler("g"), SqliteCypherCompiler("g")).forEach { compiler ->
            listOf(
                "MATCH (n) WHERE (n)-[r]->(a) RETURN n" to "r",
                "MATCH (n) WHERE (n)-[r]->() RETURN n" to "r",
                "MATCH (n) WHERE ()-[r]->() RETURN n" to "r",
                "MATCH (n) WHERE (n)<-[r {}]-(a) RETURN n" to "r",
                "MATCH (n) WHERE (n)-[r {}]-(a) RETURN n" to "r",
                "MATCH (n) WHERE (n)-[r:REL*0..2]->(a {num: 5}) RETURN n" to "r",
                "MATCH (n) WHERE (n)-->(a) RETURN n" to "a",
                "MATCH (n) WHERE NOT (n)-[:R]->(:C)<-[s:R]-(n) RETURN n" to "s",
                // Checked on Neo4j: within a pattern comprehension's or a COUNT { }'s WHERE, past a WITH that drops it, and
                // in a CALL that imports it not; and in size(), before size() of a pattern is.
                "MATCH (n) RETURN [(n)-->(b) WHERE (b)-->(c) | b]" to "c",
                "MATCH (n) WHERE COUNT { (n)-->(m) WHERE (m)-->(z) } > 0 RETURN n" to "z",
                "MATCH (n)-->(m) WITH n MATCH (x) WHERE (x)-->(m) RETURN x" to "m",
                "MATCH (n) CALL () { MATCH (m) WHERE (n)-->(m) RETURN m } RETURN m" to "n",
                "MATCH (n) RETURN size((n)-[r]->())" to "r",
            ).forEach { (cypher, variable) ->
                val refused = assertThrows<CompilerException>("${compiler::class.simpleName}: $cypher") { compiler.compile(cypher) }.message!!
                assertEquals(
                    "$variable is not defined: a pattern used as an expression binds no new variable, as in Neo4j. Bind it in a MATCH, or test the pattern with EXISTS { … }.",
                    refused,
                )
            }
            // Neo4j takes these: each variable of the pattern is bound, or the pattern names none, or binds its own.
            listOf(
                "MATCH (n), (m) WHERE (n)-->(m) RETURN n",
                "MATCH (n) WHERE (n)-->(:L) RETURN n",
                "MATCH (n) WHERE (n)-[:R]->() RETURN n",
                "MATCH (n) WHERE ()-->() RETURN n",
                "MATCH (n) WITH n WHERE (n)-->() RETURN n",
                "MATCH (n) RETURN [(n)-->(b) WHERE (b)-->() | b]",
                "MATCH (n) WHERE EXISTS { (n)-->(a) WHERE (a)-->() } RETURN n",
                "MATCH (n) WHERE COUNT { (n)-->(m) WHERE (m)-->(n) } > 0 RETURN n",
                "MATCH (n) OPTIONAL MATCH (n)-->(m) WHERE (m)-->(n) RETURN n",
                "MATCH (n) WITH collect(n) AS l MATCH (m) WHERE any(x IN l WHERE (m)-->(x)) RETURN m",
                "MATCH (n) WITH collect(n) AS l RETURN [x IN l WHERE (x)-->() | x]",
                "MATCH (n) UNWIND [n] AS x MATCH (m) WHERE (m)-->(x) RETURN m",
                "MATCH (n) CALL (n) { MATCH (m) WHERE (n)-->(m) RETURN m } RETURN m",
                "MATCH (n) CALL { WITH n MATCH (m) WHERE (n)-->(m) RETURN m } RETURN m",
                "MATCH (n) RETURN CASE WHEN (n)-->() THEN 1 ELSE 0 END, NOT (n)-->() AS none ORDER BY EXISTS { (n)-->() }",
            ).forEach { cypher -> compiler.compile(cypher) }
        }
    }

    @Test
    fun `a pattern in a subquery's WHERE after its own WITH reads a variable from outside the subquery`() {
        // drivine4j#504: the WITH within drops no variable of the row outside, which Neo4j keeps in scope in a subquery.
        listOf(PostgresCypherCompiler("g"), OracleCypherCompiler("g"), SqliteCypherCompiler("g")).forEach { compiler ->
            listOf(
                "MATCH (p:Person) WHERE EXISTS { MATCH (p)-[:ACTED_IN]->(m) WITH m WHERE (p)-[:KNOWS]->() RETURN m } RETURN p.name",
                "MATCH (p:Person) WHERE COUNT { MATCH (p)-[:ACTED_IN]->(m) WITH m WHERE EXISTS { (p)-[:KNOWS]->() } RETURN m } > 0 RETURN p.name",
            ).forEach { cypher -> compiler.compile(cypher) }
            // But not one a WITH outside it drops.
            val refused = assertThrows<CompilerException> {
                compiler.compile("MATCH (p:Person) WITH p AS q WHERE EXISTS { MATCH (q)-->(m) WITH m WHERE (p)-->() RETURN m } RETURN q.name")
            }.message!!
            assertTrue(refused.startsWith("p is not defined"), refused)
        }
    }

    @Test
    fun `a CALL in a WITH's WHERE imports what the WITH passes on, and refuses a pattern naming what it drops`() {
        // drivine4j#504: CALL (*) imports a variable the WITH drops still dropped, so a pattern in the call reads none as a new node.
        listOf(PostgresCypherCompiler("g"), OracleCypherCompiler("g"), SqliteCypherCompiler("g")).forEach { compiler ->
            compiler.compile("MATCH (p:Person) WITH p AS q WHERE EXISTS { CALL (*) { MATCH (q)-->() RETURN 1 AS x } RETURN x } RETURN q.name")
            listOf(
                "MATCH (p:Person) WITH p AS q WHERE EXISTS { CALL (*) { MATCH (p)-->() RETURN 1 AS x } RETURN x } RETURN q.name",
                "MATCH (p:Person) WITH p AS q WHERE EXISTS { CALL (p) { MATCH (p)-->() RETURN 1 AS x } RETURN x } RETURN q.name",
                "MATCH (p:Person) WITH p AS q WHERE EXISTS { CALL { WITH p MATCH (p)-->() RETURN 1 AS x } RETURN x } RETURN q.name",
            ).forEach { cypher ->
                val refused = assertThrows<CompilerException>(cypher) { compiler.compile(cypher) }.message!!
                assertTrue(refused.startsWith("p is not defined"), "$cypher: $refused")
            }
        }
    }

    @Test
    fun `size() of a pattern is refused, as Neo4j refuses it, for COUNT { }`() {
        // Neo4j (2026.x): 42I52 "... It can no longer be used inside the function size(), an alternative is to replace size() with COUNT {}." The TCK's List6 [6].
        listOf(PostgresCypherCompiler("g"), OracleCypherCompiler("g"), SqliteCypherCompiler("g")).forEach { compiler ->
            listOf(
                "MATCH (a) RETURN size((a)-->())",
                "MATCH (a), (b), (c) RETURN size(()--())",
                "MATCH (a), (b), (c) RETURN size((a)<--(a {}))",
                "MATCH (a), (b), (c) RETURN size((a)-[:REL]->(:C)<-[:REL]-(a {num: 5}))",
                "MATCH (a), (b), (c) RETURN size(()-[:REL*0..2]->()<-[:REL]-(:A {num: 5}))",
            ).forEach { cypher ->
                val refused = assertThrows<CompilerException>("${compiler::class.simpleName}: $cypher") { compiler.compile(cypher) }.message!!
                assertEquals("size() takes a list or a text, not a pattern, as in Neo4j: COUNT { … } counts a pattern's matches.", refused)
            }
            compiler.compile("MATCH (a) RETURN COUNT { (a)-->() }")
        }
    }

    @Test
    fun `size() of a map, a node or a relationship is refused, not given as null`() {
        // Neo4j 2026.10.1: 22G03 "Type mismatch: expected String, Vector or List<T> but was Map", when it compiles the statement (#364).
        listOf(PostgresCypherCompiler("g"), OracleCypherCompiler("g"), SqliteCypherCompiler("g")).forEach { compiler ->
            listOf(
                "RETURN size({a: 1, b: 2})",
                "WITH {a: 1, b: 2} AS m RETURN size(m)",
                "MATCH (n) WITH n, {a: 1} AS m SET n.p = size(m)",
                "MATCH (n) WHERE size(n {.a}) > 0 RETURN n",
                "RETURN SIZE({})",
                "UNWIND [{a: 1}] AS m RETURN size(m)",
                "MATCH (x:Nothing) WITH x {.a} AS m RETURN size(m)",
                "UNWIND [{a: 1}] AS m CALL (m) { RETURN size(m) AS s } RETURN s",
                "MATCH (x:Nothing) UNWIND [{a: 1}, {b: 2}] AS m RETURN [size(m)]",
                "MATCH (n) UNWIND [{a: 1}, n {.a}] AS m WITH m RETURN size(m)",
            ).forEach { cypher ->
                val refused = assertThrows<CompilerException>("${compiler::class.simpleName}: $cypher") { compiler.compile(cypher) }.message!!
                assertEquals("size() takes a list or a text, not a map, as in Neo4j.", refused)
            }
            listOf(
                "MATCH (n) RETURN size(n)" to "a node",
                "MATCH (n) WITH n AS m RETURN size(m)" to "a node",
                "MATCH (x:Nothing)-[r]->() RETURN size(r)" to "a relationship",
            ).forEach { (cypher, what) ->
                val refused = assertThrows<CompilerException>("${compiler::class.simpleName}: $cypher") { compiler.compile(cypher) }.message!!
                assertEquals("size() takes a list or a text, not $what, as in Neo4j.", refused)
            }
            // A map's value, a list or a text, and a map given as a parameter, known only as the statement runs, are compiled.
            listOf(
                "WITH {a: [1, 2]} AS m RETURN size(m.a)",
                "WITH {a: 'xy'} AS m RETURN size(m.a)",
                "RETURN size([{a: 1}])",
                "WITH {a: 1} AS m WITH [1, 2] AS m RETURN size(m)",
                // Of an UNWIND's map, Neo4j fails these only as each row runs, and not over no rows.
                "UNWIND [{a: 1}, null] AS m RETURN size(m)",
                "MATCH (x:Nothing) UNWIND [{a: 1}] AS m CREATE (:A {p: m})",
                "MATCH (x:Nothing) WITH x {.a} AS m CREATE (:B {p: m})",
                "CALL { UNWIND [{a: 1}] AS m RETURN m UNION RETURN 'xy' AS m } RETURN size(m)",
                "UNWIND [{a: 1}] AS m RETURN m.a, keys(m)",
                "MATCH ()-[r*1..2]->() RETURN size(r)",
                "MATCH (x:Nothing) UNWIND [{a: 1}] AS m CREATE (:A {p: [m]})",
                // An UNWIND of no maps, and a variable bound again as another value, are not refused as a map.
                "UNWIND [] AS m RETURN size(m)",
                "UNWIND [{a: 1}] AS m WITH 'xy' AS m RETURN size(m)",
                "UNWIND [{a: 1}] AS m RETURN [m IN ['xy'] | size(m)]",
            ).forEach { compiler.compile(it) }
            // A pattern over an UNWIND's map is not refused here as a map used as a node: only as the compiler refuses an unwound item there.
            val matched = assertThrows<CompilerException> { compiler.compile("MATCH (x:Nothing) UNWIND [{a: 1}] AS m MATCH (m) RETURN m") }.message!!
            assertEquals("m is not a node, and is used as one in a pattern.", matched)
            compiler.compile("RETURN size(\$m)", mapOf("m" to mapOf("a" to 1)))
        }
    }

    @Test
    fun `round() compiles a precision below 0 or past 2147483647, written, negated or given, to fail on the row that rounds a number by it`() {
        // Neo4j reads the precision only when it rounds (#305), so none is refused when compiling, in both forms.
        listOf(PostgresCypherCompiler("g"), OracleCypherCompiler("g"), SqliteCypherCompiler("g")).forEach { compiler ->
            listOf(
                "RETURN round(1234.5, -2)" to emptyMap(),
                "RETURN round(1234.5, -1.2, 'UP')" to emptyMap(),
                "RETURN round(1234.5, -\$p)" to mapOf("p" to 2),
                "RETURN round(1234.5, \$p)" to mapOf("p" to -2.5),
                "RETURN round(1234.5, 2147483648)" to emptyMap(),
                "RETURN round(1234.5, \$p, 'HALF_UP')" to mapOf("p" to Double.POSITIVE_INFINITY),
            ).forEach { (cypher, parameters) ->
                val sql = compiler.compile(cypher, parameters).sql
                assertTrue(sql.contains("round() takes a precision from 0 to 2147483647, as in Neo4j."), "${compiler::class.simpleName}: $cypher: $sql")
            }
            // -0.5 and -0.9 cut toward zero are 0 places, and 2147483647.9 is 2147483647: none fails.
            listOf(
                "RETURN [round(1234.5, -0.5), round(1234.5, \$p, 'HALF_UP')]" to mapOf("p" to -0.9),
                "RETURN [round(1234.5, 2147483647), round(1234.5, \$p, 'UP')]" to mapOf("p" to 2147483647.9),
            ).forEach { (cypher, parameters) ->
                val sql = compiler.compile(cypher, parameters).sql
                assertTrue(!sql.contains("round() takes a precision"), "${compiler::class.simpleName}: $cypher: $sql")
            }
        }
    }

    @Test
    fun `toString of a list or a map the statement makes is its text, as Neo4j's Cypher 25 writes it`() {
        // #349: Postgres and SQLite gave the list's JSON text, each spaced its own way, and Oracle null, so it was refused, as Neo4j's
        // Cypher 5 refuses it. Its Cypher 25 takes it (drivine4j#420): what each store gives is the spec's, in queries.yaml.
        listOf(PostgresCypherCompiler("g"), OracleCypherCompiler("g"), SqliteCypherCompiler("g")).forEach { compiler ->
            // Written out of texts, integers, truth values and null alone, the text is worked out when compiling.
            listOf(
                "RETURN toString({a: 1, b: 'x'})" to "{a: 1, b: x}",
                "RETURN toString([1, 'a', [true, null], {}])" to "[1, a, [true, null], {}]",
                // A map's keys in the order of their code points, at any depth, as Neo4j 2026.10.1 writes them, not as written:
                // U+FF01 is before U+1F600, whose UTF-16 surrogate U+D83D String.compareTo puts first.
                "RETURN toString({b: 1, a: [{d: true, c: 'x'}]})" to "{a: [{c: x, d: true}], b: 1}",
                "RETURN toString({`\uD83D\uDE00`: 1, `\uFF01`: 2, z: 3})" to "{z: 3, \uFF01: 2, \uD83D\uDE00: 1}",
            ).forEach { (cypher, text) ->
                val sql = compiler.compile(cypher).sql
                assertTrue(sql.contains(text), "${compiler::class.simpleName}: $cypher: $sql")
                // As a typed JSON literal: Postgres can't take to_jsonb() of a literal whose type it doesn't know.
                assertFalse(sql.contains("to_jsonb('"), "${compiler::class.simpleName}: $cypher: $sql")
            }
            // A map projection of no entries is {}: it gave the SQL '{' ||  || '}', which no store takes.
            listOf("MATCH (n) RETURN toString(n {})", "MATCH (n) RETURN toString([n {}, n.a])").forEach { cypher ->
                val empty = compiler.compile(cypher).sql
                assertFalse(empty.contains("||  ||"), "${compiler::class.simpleName}: $cypher: $empty")
            }
            // A list read as the statement runs is written item by item by the store's function, whose body is the compiler's own
            // (ListTextStoredTest), and a map in it fails by name as it is read (#346).
            val listText = if (compiler is SqliteCypherCompiler) "drivine_list_text(" else "g_list_text("
            val sql = compiler.compile("WITH [1, 'a'] AS l RETURN toString(l)").sql
            assertTrue(sql.contains(listText), "${compiler::class.simpleName}: $sql")
            assertTrue(compiler.listTextBody("x").let { it.contains("it holds ") && it.contains("a map") }, "${compiler::class.simpleName}")
            // So does a node or a relationship among items of other kinds, held as its properties, a map (refusals.yaml).
            listOf("MATCH (n) RETURN toString([n, 1])", "MATCH ()-[r]->() RETURN toString([r, 'a'])").forEach { cypher ->
                val among = compiler.compile(cypher).sql
                assertTrue(among.contains("it holds ") && among.contains("a map"), "${compiler::class.simpleName}: $cypher: $among")
            }
            // So is a list given as a parameter, of one kind or many, as Neo4j plans a parameter of any kind: it gave the store's
            // JSON text, [1,2] on SQLite. A map given as one, whose keys aren't written, is refused by name.
            listOf(listOf(1, 2), listOf(1, "a")).forEach { l ->
                val given = compiler.compile("RETURN toString(\$l)", mapOf("l" to l)).sql
                assertTrue(given.contains(listText), "${compiler::class.simpleName}: $given")
            }
            val map = assertThrows<CompilerException> { compiler.compile("RETURN toString(\$m)", mapOf("m" to mapOf("a" to 1))) }.message
            assertEquals("toString() of a map the statement doesn't write in its argument is Cypher, and is not compiled to SQL yet.", map)
            // A list read as it runs is written three lists deep, and one deeper fails by name, as a map in it does.
            assertTrue(compiler.listTextBody("x").contains("a list 3 deep"), "${compiler::class.simpleName}")
            // A text past 4,000 bytes among the items, which Oracle reads as null, fails by name there, as it would be written as nothing.
            val long = compiler.compile("MATCH (n) RETURN toString([n.name, 1])").sql.contains("that holds a text past 4,000 bytes is not compiled to SQL on Oracle yet")
            assertEquals(compiler is OracleCypherCompiler, long, "${compiler::class.simpleName}")
            // Each list form, refused or taken as Neo4j 2026.10.1's Cypher 25 refuses or takes it when it plans the statement
            // (liberation-data/drivine-cypher-spec#296): a list it types as narrower than List<Any> is refused, and one of any items is
            // compiled, with its text where the compiler works it out when compiling.
            TO_STRING_LISTS.forEach { form ->
                val label = "${compiler::class.simpleName}: ${form.cypher}"
                if (form.refused) {
                    val refused = assertThrows<CompilerException>(label) { compiler.compile(form.cypher, form.parameters) }.message!!
                    assertEquals("toString() takes a number, a text, a truth value, a temporal value, a map or a list of any items, not a list whose items are all of one kind, as in Neo4j.", refused, label)
                } else {
                    val sql = compiler.compile(form.cypher, form.parameters).sql
                    form.text?.let { assertTrue(sql.contains(it), "$label: $sql") }
                }
            }
            // A value whose kind the statement leaves open is compiled as before, as Neo4j plans it.
            compiler.compile("MATCH (n) RETURN toString(n.x)")
        }
    }

    @Test
    fun `a temporal value, or a parameter given an integer, a text or a map, read as a condition is refused, as Neo4j refuses it`() {
        // liberation-data/drivine-cypher-spec#451: each gave null, or kept no row. Neo4j 2026.10.2 refuses each when it plans the
        // statement, over no rows too: Type mismatch: expected to be BOOLEAN but was 'DATE', and Invalid input 'MAP' for parameter.
        val date = "date('2024-01-01')"
        val temporal = listOf(
            "RETURN $date AND true", "WITH $date AS x RETURN NOT x", "WITH $date AS x WHERE x RETURN 1",
            "WITH $date AS x RETURN CASE WHEN x THEN 1 ELSE 2 END", "RETURN [y IN [1] WHERE $date]", "WITH $date AS x RETURN any(y IN [1] WHERE x)",
            "UNWIND [$date] AS x WITH x WHERE x RETURN 1", "WITH [$date] AS l RETURN l[0] AND true", "WITH {a: $date} AS m RETURN m.a AND true",
            "WITH $date AS x RETURN coalesce(x) AND true", "WITH $date AS x RETURN all(y IN [x] WHERE y)", "WITH $date AS x WITH x AS y WHERE NOT y RETURN 1",
            "MATCH (n) SET n.z = coalesce(date(n.s)) AND true", "MATCH (n) FOREACH (i IN CASE WHEN $date THEN [1] ELSE [] END | SET n.z = 1)",
            "MATCH (n) WHERE date(n.s) RETURN n", "RETURN CASE WHEN true THEN $date END AND true", "MATCH (n) RETURN date(n.s) OR false", "WITH $date AS x RETURN x XOR true",
            "RETURN datetime('2024-01-01T00:00Z') AND true", "RETURN localdatetime('2024-01-01T00:00') AND true", "RETURN time('12:00Z') AND true",
            "RETURN localtime('12:00') AND true", "RETURN duration('P1D') AND true", "RETURN {a: $date, b: null}.a AND true", "RETURN (coalesce($date, null) - duration('P1D')) AND true", "RETURN (coalesce(duration('P1D'), null) * 2) AND true",
            // An aggregate or an item taken from a list of temporal values is of their kind.
            "RETURN max($date) AND true", "RETURN min($date) AND true", "WITH max($date) AS m WHERE m RETURN 1", "RETURN head(collect($date)) AND true",
            "RETURN collect($date)[0] AND true", "RETURN reverse([$date])[0] AND true", "RETURN [x IN [$date] | x][0] AND true",
            "WITH $date AS x RETURN (x - duration('P1D')) AND true",
            // Beside a truth value that decides, a value of any kind is still compiled, for what Neo4j refuses in it (#555).
            "MATCH (n) RETURN CASE WHEN $date THEN n.n END AND false", "MATCH (n) SET n.z = coalesce(n.n, CASE WHEN $date THEN 1 END) OR true",
        ).map { (it to emptyMap<String, Any?>()) to "A temporal value is not a condition, as in Neo4j." } +
            // A parameter given a temporal value is of its kind too.
            listOf(java.time.LocalDate.of(2024, 1, 1), java.time.Duration.ofDays(1)).flatMap { v ->
                // Neo4j plans `${'$'}x AND true` as ${'$'}x of a value of any kind given (#555), not of a temporal value.
                listOf("WITH 1 AS k WHERE \$x RETURN k", "WITH \$x AS x RETURN x AND true", "RETURN \$x AND true", "RETURN \$x OR true").map { (it to mapOf<String, Any?>("x" to v)) to "A temporal value is not a condition, as in Neo4j." }
            }
        val given = listOf(123 to "An integer", "a" to "A text", mapOf("a" to 1) to "A map").flatMap { (value, noun) ->
            listOf(
                "WITH 1 AS k WHERE \$x RETURN k", "WITH \$x AS x WHERE x RETURN 1", "WITH \$x AS x RETURN x OR false",
                "RETURN CASE WHEN \$x THEN 1 ELSE 2 END", "RETURN [y IN [1] WHERE \$x]", "MATCH (n) WHERE \$x SET n.z = 1",
                "MERGE (m:E {id: CASE WHEN \$x THEN 1 END})", "MATCH (n) FOREACH (i IN CASE WHEN \$x THEN [1] ELSE [] END | SET n.z = 1)",
                // A variable bound to it is of its kind after a write too, read from the row the write makes.
                "WITH \$x AS x CREATE (m) WITH x, m WHERE x RETURN m",
                // A parameter the step of reduce() reads from the row given it, on Oracle, is of its kind there too.
                "RETURN reduce(a = 0, y IN [1] | a + CASE WHEN \$x THEN 1 ELSE 0 END)",
                // So is one carried by a DISTINCT, an ORDER BY, a CALL or an OPTIONAL CALL, the row a reduce() reads on Oracle, or across a write.
                "WITH DISTINCT \$x AS x WHERE x RETURN x", "WITH \$x AS x ORDER BY x WHERE x RETURN x", "CALL { RETURN \$x AS x } WITH x WHERE x RETURN x",
                "OPTIONAL CALL { RETURN \$x AS x } WITH x WHERE x RETURN x", "WITH \$x AS x RETURN reduce(a = 0, y IN [1] | a + CASE WHEN x THEN 1 ELSE 0 END)",
                "MATCH (n) SET n.z = 1 WITH \$x AS x WHERE x RETURN x", "WITH \$x AS x MATCH (n) SET n.z = 1 WITH x WHERE x RETURN x",
            ).map { (it to mapOf("x" to value)) to "$noun is not a condition, as in Neo4j." }
        }
        listOf({ PostgresCypherCompiler("g") }, { OracleCypherCompiler("g") }, { SqliteCypherCompiler("g") }).forEach { compiler ->
            for ((statement, message) in temporal + given) {
                val (cypher, parameters) = statement
                assertEquals(message, assertThrows<CompilerException>(cypher) { compiler().compile(cypher, parameters) }.message, "$cypher $parameters")
            }
            // Neo4j plans these, and so does the compiler: a temporal value compared or tested for null, and a parameter given a float,
            // which Neo4j fails only as a row reads it, a list, which it reads by whether it holds an item, a truth value or null.
            listOf<Pair<String, Map<String, Any?>>>(
                "WITH $date AS x RETURN x IS NULL, CASE x WHEN true THEN 1 END, x = $date" to emptyMap(),
                "MATCH (n) WHERE n.d RETURN n" to emptyMap(),
                // A temporal value beside a null written, or a value of another kind, Neo4j types as any value, and plans as a condition.
                "UNWIND [$date, null] AS x WITH x WHERE x RETURN 1" to emptyMap(),
                "WITH [$date, null] AS l RETURN l[0] AND true, coalesce(null, $date) AND true, coalesce($date, null) OR false" to emptyMap(),
                "MATCH (n) RETURN CASE WHEN n.b THEN $date ELSE null END AND true, head([$date, true]) AND true" to emptyMap(),
                "MATCH (n) WHERE coalesce(n.d, $date) AND [n.b, $date][0] RETURN n" to emptyMap(),
                // An entry of a map taken from a list of maps, and a sum of a duration and a value Neo4j types as any value, are of any kind to it too.
                "UNWIND [{a: $date}] AS m RETURN m.a AND true, [{a: $date}, {a: null}][0].a AND true, head([{a: $date}]).a AND true, last([{a: $date}]).a AND true" to emptyMap(),
                "RETURN (coalesce($date, null) + duration('P1D')) AND true, (duration('P1D') + coalesce($date, null)) AND true" to emptyMap(),
                // So is what is made of such a value, and what is taken from that, however it is carried.
                "RETURN reverse([$date, null])[0] AND true, tail([$date, null])[0] AND true, [$date, null][0..1][0] AND true, head([$date, null]) AND true, last([$date, null]) AND true" to emptyMap(),
                "RETURN [x IN [$date, null] | x][0] AND true, [x IN [$date, null] WHERE true][0] AND true, [[$date, null]][0][0] AND true, ([$date] + [$date, null])[0] AND true" to emptyMap(),
                "RETURN CASE WHEN true THEN [$date, null] END[0] AND true, coalesce([$date, null])[0] AND true, [coalesce($date, null)][0] AND true, {a: coalesce($date, null)}.a AND true" to emptyMap(),
                "UNWIND [[$date, null]] AS l WITH collect(l[0]) AS c, max(coalesce($date, null)) AS m RETURN c[0] AND m" to emptyMap(),
                "CALL { RETURN $date AS x UNION RETURN [$date, null][0] AS x } WITH x WHERE x RETURN 1" to emptyMap(),
                "MATCH (n) FOREACH (x IN [$date, null] | SET n.z = x AND true)" to emptyMap(),
                "WITH coalesce($date, null) AS x CREATE (m) WITH x, m WHERE x RETURN m" to emptyMap(),
                "WITH coalesce($date, null) AS x RETURN reduce(a = true, y IN [1] | a AND x)" to emptyMap(),
                // A column of a union is of the parameter's kind only where each query gives it one, whichever is written first.
                "CALL { RETURN \$x AS x UNION RETURN true AS x } WITH x WHERE x RETURN x" to mapOf("x" to 1),
            ).plus(listOf(1.5, listOf(1), emptyList<Any>(), true, null).map { "WITH 1 AS k WHERE \$x RETURN CASE WHEN \$x THEN k END, [y IN [1] WHERE \$x]" to mapOf("x" to it) })
                .forEach { (cypher, parameters) -> compiler().compile(cypher, parameters) }
        }
    }

    @Test
    fun `a list of nodes or relationships, or a pattern comprehension, read as a condition is refused, as other lists Neo4j types are`() {
        // liberation-data/drivine-cypher-spec#445: refusals.yaml pins the other forms Neo4j types as a list; these are typed alike.
        listOf({ PostgresCypherCompiler("g") }, { OracleCypherCompiler("g") }, { SqliteCypherCompiler("g") }).forEach { compiler ->
            for ((cypher, message) in listOf(
                "MATCH p = (n)-->() WHERE nodes(p) RETURN n" to "A list is not a condition, as in Neo4j.",
                "MATCH p = (n)-->() RETURN NOT relationships(p)" to "NOT takes a truth value, not a list, as in Neo4j.",
                "MATCH (n) WHERE [(n)-->(m) | m] RETURN n" to "A list is not a condition, as in Neo4j.",
                "MATCH (n) RETURN [(n)-->(m) | m.i] AND true" to "AND takes a truth value, not a list, as in Neo4j.",
                "MATCH (n) WHERE [(n)-->(m) | m] SET n.z = 1" to "A list is not a condition, as in Neo4j.",
            )) assertEquals(message, assertThrows<CompilerException>(cypher) { compiler().compile(cypher) }.message, cypher)
        }
    }

    @Test
    fun `a value the statement writes as one of a kind an operator or a function does not take is refused, as Neo4j refuses it`() {
        // #420: each gave null, false or a value. The spec's refusals hold the statements refused, but for this one.
        // A compiler is made for each statement, as a connection makes one: one that has compiled a write compiles the next as one.
        listOf({ PostgresCypherCompiler("g") }, { OracleCypherCompiler("g") }, { SqliteCypherCompiler("g") }).forEach { compiler ->
            // A parameter's value is known as the statement is compiled, once for each call: an index given of another kind is
            // refused as one written is.
            val cypher = "WITH {a: 1} AS m RETURN m[\$k]"
            assertEquals(
                "A map is indexed by a text, not an integer, as in Neo4j.",
                assertThrows<CompilerException>(cypher) { compiler().compile(cypher, mapOf("k" to 1)) }.message,
                cypher,
            )
            // A parameter given a value of another kind than AND, IN or a property takes is refused, as Neo4j 2026.10.2 refuses it
            // when it plans the statement (Type mismatch for parameter: expected Boolean but was Integer, drivine4j#420).
            for ((given, message) in listOf(
                ("RETURN \$p AND true" to mapOf("p" to 1)) to "AND takes a truth value, not an integer, as in Neo4j.",
                ("RETURN 1 IN \$p" to mapOf("p" to 1)) to "IN takes a list, not an integer, as in Neo4j.",
                ("RETURN \$p.num" to mapOf("p" to 1)) to "An integer has no properties, as in Neo4j.",
            )) {
                val (statement, parameters) = given
                assertEquals(message, assertThrows<CompilerException>(statement) { compiler().compile(statement, parameters) }.message, statement)
            }
            // A value whose kind is known only when the row is read, a property or an unwound item, is compiled, as Neo4j plans
            // it; and so are null and the kinds each takes.
            listOf(
                "MATCH (n) WHERE n.flag AND NOT n.other RETURN n" to emptyMap(),
                "MATCH (n) RETURN n.x.y, n.x[0], 1 IN n.x, range(0, n.x), properties(n.x)" to emptyMap(),
                "UNWIND [{a: 1}] AS m RETURN m.a, m['a']" to emptyMap(),
                "RETURN NOT null, null XOR true, null.num, null[0], [1, 2, 3][null], 1 IN null, properties(null)" to emptyMap(),
                "WITH {a: 1} AS m, 'a' AS k RETURN m.a, m[k], properties(m), [1, 2][-1], range(0, 10, -2)" to emptyMap(),
                "MATCH (a) SET a.tags = ['x', 'y'], a.n = -1" to emptyMap(),
                // A variable each query of a UNION makes of another kind is of none known.
                "CALL { RETURN 1 AS x UNION RETURN {a: 1} AS x } RETURN x.a" to emptyMap(),
                // A variable a later WITH, a comprehension, a quantifier or a reduce() binds again is of the kind that one makes it.
                "WITH 1 AS x WITH {a: 1} AS x RETURN x.a" to emptyMap(),
                "WITH 1 AS x RETURN [x IN [{a: 1}] | x.a], [x IN [true] WHERE x], any(x IN [true] WHERE x), reduce(x = true, y IN [true] | x AND y)" to emptyMap(),
                // A CASE of values of two kinds, a coalesce(), a list joined, an item of a list or a map written, or a parameter, is of no kind known.
                "WITH CASE WHEN true THEN {a: 1} ELSE 1 END AS x, coalesce(null, {a: 1}) AS y, [1] + [{a: 1}] AS z RETURN x.a, y.a, z[1]" to emptyMap(),
                "RETURN [{a: 1}][0].a, [true][0] AND true, {a: true}.a AND true, {a: [1]}['a'][0]" to emptyMap(),
                "WITH \$p AS x RETURN x.a, x[0], 1 IN x, properties(x)" to mapOf("p" to mapOf("a" to 1)),
                "WITH [1] AS l, {a: 1} AS m RETURN l[\$i], m[\$k]" to mapOf("i" to 0, "k" to "a"),
                "WITH {a: 1} AS m CREATE (n) RETURN m.a" to emptyMap(),
                // A name a WITH or an UNWIND binds again after a write is of the kind that one makes it.
                "WITH 1 AS x CREATE (n {v: x}) WITH n AS x RETURN x.v" to emptyMap(),
                "WITH 1 AS x CREATE (n {v: x}) WITH n.v AS x RETURN x.a" to emptyMap(),
                "WITH 1 AS x CREATE (n) WITH {a: 1} AS x CREATE (m) RETURN x.a" to emptyMap(),
                "WITH 1 AS x CREATE (n) WITH 1 AS y UNWIND [{a: 1}] AS x RETURN x.a" to emptyMap(),
            ).forEach { (cypher, parameters) -> compiler().compile(cypher, parameters) }
        }
    }

    @Test
    fun `a number a function, arithmetic, a CASE or an UNWIND makes is refused where another kind is taken, as Neo4j refuses it`() {
        // #285 widens #448's known kinds (#420), and so its other refusals: Neo4j refuses each of the first group when it plans the
        // statement, and plans each of the second.
        listOf({ PostgresCypherCompiler("g") }, { OracleCypherCompiler("g") }, { SqliteCypherCompiler("g") }).forEach { compiler ->
            listOf(
                "RETURN [1, 2][toFloat(0)]" to "A list is indexed by an integer, not a float, as in Neo4j.",
                "UNWIND [2 ^ 1] AS c RETURN [1, 2][c]" to "A list is indexed by an integer, not a float, as in Neo4j.",
                "RETURN range(0, round(2.5))" to "range() takes integers, not a float, as in Neo4j.",
                "MATCH (n) WHERE 1 + 1 RETURN n" to "An integer is not a condition, as in Neo4j.",
                "RETURN toFloat(1) AND true" to "AND takes a truth value, not a float, as in Neo4j.",
                "UNWIND ['a'] AS s RETURN s.x" to "A text has no properties.",
                "RETURN 1 IN CASE WHEN true THEN 1.5 ELSE 2.5 END" to "IN takes a list, not a float, as in Neo4j.",
                "WITH 1 AS x RETURN [1, 2][CASE x WHEN 1 THEN 1.5 END]" to "A list is indexed by an integer, not a float, as in Neo4j.",
            ).forEach { (cypher, message) ->
                assertEquals(message, assertThrows<CompilerException>(cypher) { compiler().compile(cypher) }.message, cypher)
            }
            // Integer arithmetic is an integer, and a CASE or a list of an integer and a float or a null is of no kind known.
            listOf(
                "RETURN [1, 2][1 + 0], [1, 2, 3][5 % 3], [1, 2, 3][5 / 3], range(0, 5 / 2), range(0, -(1 + 1), -1)",
                "RETURN [1, 2][CASE WHEN true THEN 0 END], [1, 2][CASE WHEN true THEN 0 ELSE 1.5 END], range(0, CASE WHEN true THEN 1 ELSE 1.5 END)",
                "UNWIND [1, null] AS x RETURN [1, 2][x]",
                "UNWIND [1, 2.5] AS c RETURN range(0, c)",
                "UNWIND [[1, 2]] AS l UNWIND [{a: 1}] AS m RETURN l[0], m.a",
                // Arithmetic with a side that is no number, a text joined, is of no number known.
                "RETURN {a1: 1}['a' + 1], {a: 1}['a' + '']",
            ).forEach { compiler().compile(it) }
        }
    }

    @Test
    fun `arithmetic, toBoolean(), SKIP and LIMIT of a kind they take, or left open, are compiled, as Neo4j plans them`() {
        // #420: the spec's refusals hold what is refused. Neo4j 2026.10.1 takes null % 2, 'a' + 1, date - duration and duration * 2.
        // A temporal value has no kind known, written or given, tagged or as java.time gives it, nor has a property, a parameter a
        // WITH binds, or an item of a list of two kinds. A Short or a Byte is a whole number, as Neo4j's driver sends it.
        listOf({ PostgresCypherCompiler("g") }, { OracleCypherCompiler("g") }, { SqliteCypherCompiler("g") }).forEach { compiler ->
            listOf(
                "RETURN date('2024-03-15') - duration('P1D'), duration('PT1H') * 2, duration('PT1H') / 2" to emptyMap(),
                "RETURN \$d - duration('P1D'), \$t - duration('P1D'), \$u * 2" to mapOf(
                    "d" to java.time.LocalDate.of(2024, 1, 1),
                    "t" to org.drivine.cypher.json.TemporalValue(org.drivine.cypher.sql.Temporal.DATE, "2024-01-01"),
                    "u" to java.time.Duration.ofHours(1),
                ),
                "RETURN null % 2, 2 - null, \$n ^ 2" to mapOf("n" to null),
                "MATCH (n) RETURN n.x - 1, n.x * n.y, toBoolean(n.x)" to emptyMap(),
                "WITH \$p AS x RETURN x - 1" to mapOf("p" to "a"),
                "RETURN 'a' + 1, [1] + 1, \$s + 1" to mapOf("s" to "a"),
                "UNWIND ['a', 1] AS s UNWIND ['a', null] AS t RETURN s % 2, t % 2" to emptyMap(),
                "RETURN toBoolean(1), toBoolean('true'), toBoolean(true), toBoolean(null), toBoolean(\$i)" to mapOf("i" to 1),
                "UNWIND [1, 2, 3] AS x RETURN x SKIP \$s LIMIT \$l" to mapOf("s" to 0, "l" to 2L),
                "UNWIND [1, 2, 3] AS x RETURN x SKIP \$s LIMIT \$l" to mapOf("s" to 1.toShort(), "l" to 2.toByte()),
                // -0 is 0, which Neo4j 2026.10.1 takes.
                "UNWIND [1, 2, 3] AS x RETURN x SKIP -0 LIMIT -0" to emptyMap(),
            ).forEach { (cypher, parameters) -> compiler().compile(cypher, parameters) }
            // The least whole number is read as one literal, not a negated one, and is refused as -1 is.
            val cypher = "UNWIND [1, 2, 3] AS x RETURN x SKIP -9223372036854775808"
            assertEquals(
                "SKIP and LIMIT take a whole number of 0 or more, not -9223372036854775808, as in Neo4j.",
                assertThrows<CompilerException>(cypher) { compiler().compile(cypher) }.message,
            )
        }
    }

    @Test
    fun `arithmetic, toBoolean(), SKIP and LIMIT of a parameter of another kind, or a negated float, are refused, each kind named`() {
        // #420: the spec's refusals hold a text and a list given; a map, a truth value, a float and a temporal value given are
        // refused as they are.
        val date = org.drivine.cypher.json.TemporalValue(org.drivine.cypher.sql.Temporal.DATE, "2024-01-01")
        listOf({ PostgresCypherCompiler("g") }, { OracleCypherCompiler("g") }, { SqliteCypherCompiler("g") }).forEach { compiler ->
            listOf(
                Triple("RETURN \$m * 2", mapOf("m" to mapOf("a" to 1)), "* takes numbers, not a map, as in Neo4j."),
                Triple("RETURN 2 ^ \$l", mapOf("l" to listOf(1)), "^ takes numbers, not a list, as in Neo4j."),
                Triple("RETURN \$b / 2", mapOf("b" to true), "/ takes numbers, not a truth value, as in Neo4j."),
                Triple("RETURN toBoolean(\$f)", mapOf("f" to 1.5), "toBoolean() takes a truth value, an integer or a text, not a float, as in Neo4j."),
                Triple("RETURN toBoolean(\$m)", mapOf("m" to mapOf("a" to 1)), "toBoolean() takes a truth value, an integer or a text, not a map, as in Neo4j."),
                Triple("UNWIND [1] AS x RETURN x SKIP -1.5", emptyMap(), "SKIP and LIMIT take a whole number of 0 or more, not -1.5, as in Neo4j."),
                Triple("UNWIND [1] AS x RETURN x SKIP \$s", mapOf("s" to listOf(1)), "SKIP and LIMIT take a whole number of 0 or more, and \$s is a list, as in Neo4j."),
                Triple("UNWIND [1] AS x RETURN x SKIP \$s", mapOf("s" to mapOf("a" to 1)), "SKIP and LIMIT take a whole number of 0 or more, and \$s is a map, as in Neo4j."),
                Triple("UNWIND [1] AS x RETURN x LIMIT \$s", mapOf("s" to true), "SKIP and LIMIT take a whole number of 0 or more, and \$s is a truth value, as in Neo4j."),
                Triple("UNWIND [1] AS x RETURN x LIMIT \$s", mapOf("s" to date), "SKIP and LIMIT take a whole number of 0 or more, and \$s is of another kind, as in Neo4j."),
            ).forEach { (cypher, parameters, message) ->
                assertEquals(message, assertThrows<CompilerException>(cypher) { compiler().compile(cypher, parameters) }.message, cypher)
            }
        }
    }

    @Test
    fun `a quantifier, a list comprehension, reduce(), toInteger() and toFloat() over a kind left open, or one they take, are compiled`() {
        // #420: the spec's refusals hold a list written of one kind that isn't a number, and toInteger() and toFloat() of a kind
        // written that Neo4j refuses when it plans the statement; a list given to toInteger() it refuses only as the row is read. A list of two kinds, or holding null, an empty list, one holding a parameter, a property or a
        // variable of a node, and a list given as a parameter leave the variable's kind open, as do a parameter and a
        // property given to toInteger() or toFloat() (a node, a relationship and a path are refused for other reasons). UNWIND is as it was. A
        // variable of the same name bound outside, or by an outer comprehension, is the inner one's kind, as is one a WITH binds again.
        // A reduce()'s accumulator is not of its items' kind.
        listOf({ PostgresCypherCompiler("g") }, { OracleCypherCompiler("g") }, { SqliteCypherCompiler("g") }).forEach { compiler ->
            listOf(
                "RETURN any(x IN ['a', 1] WHERE x % 2 = 0), [x IN ['a', 1] | x % 2], all(x IN ['a', null] WHERE x % 2 = 0)" to emptyMap(),
                "RETURN none(x IN [] WHERE x % 2 = 0), [x IN [] | x % 2]" to emptyMap(),
                "RETURN single(x IN [\$p] WHERE x % 2 = 0), [x IN [\$p] | x % 2]" to mapOf("p" to "a"),
                "RETURN any(x IN \$l WHERE x % 2 = 0), [x IN \$l | x % 2]" to mapOf("l" to listOf("a")),
                "MATCH (n) RETURN any(x IN [n.name] WHERE x % 2 = 0), [x IN [n.name] | x % 2]" to emptyMap(),
                "MATCH (n) RETURN any(x IN [n] WHERE x.age % 2 = 0), [x IN [n] | x.age % 2]" to emptyMap(),
                "RETURN any(x IN [1, 2.5] WHERE x % 2 = 0), [x IN [1, 2] | x % 2], [x IN ['a'] | x + 1]" to emptyMap(),
                "RETURN toInteger(true), toInteger(1.5), toInteger('1'), toInteger(1), toInteger(null), toFloat(1), toFloat('1.5'), toFloat(1.5), toFloat(null)" to emptyMap(),
                "RETURN toInteger(\$l), toFloat(\$b), toFloat(\$m)" to mapOf("l" to listOf(1), "b" to true, "m" to mapOf("a" to 1)),
                "MATCH (n)-[r]->() RETURN toInteger(n.x), toFloat(n.x)" to emptyMap(),
                "WITH 'a' AS x RETURN [x IN [1] | x % 2], any(x IN [1] WHERE x % 2 = 0), [x IN ['a'] | [x IN [1] | x % 2]]" to emptyMap(),
                "WITH [1] AS l WITH 1 AS l RETURN toInteger(l), toFloat(l)" to emptyMap(),
                "RETURN toInteger([]), [x IN [[1]] | toInteger(x)]" to emptyMap(),
                "WITH [1] AS l RETURN toInteger(l)" to emptyMap(),
                "RETURN reduce(a = 0, x IN [1, 2] | a + x % 2), reduce(a = 0, x IN ['a', 1] | a + x % 2), reduce(a = 0, x IN ['a'] | a % 2)" to emptyMap(),
            ).forEach { (cypher, parameters) -> compiler().compile(cypher, parameters) }
            // A list given to toInteger(), written, bound by a WITH or as a parameter, fails each row it reads, as in Neo4j.
            listOf("RETURN toInteger([])" to emptyMap(), "WITH [1] AS l RETURN toInteger(l)" to emptyMap(), "RETURN toInteger(\$l)" to mapOf("l" to listOf(1))).forEach { (cypher, parameters) ->
                val sql = compiler().compile(cypher, parameters).sql
                assertTrue("toInteger() takes a truth value, an integer, a float or a text, not a list, as in Neo4j. Its JSON is an" in sql, cypher)
            }
            assertFalse("not a list, as in Neo4j. Its JSON" in compiler().compile("MATCH (n) RETURN toInteger(n.x)").sql)
        }
    }

    @Test
    fun `a start or length that may be an integer, or whose kind is known only when the row is read, is compiled, as Neo4j runs it`() {
        // #285: the spec's refusals hold a float the statement makes. Neo4j runs each of the first group, cutting a float toward
        // zero: a parameter, a property, an item of a list of an integer and a float or a null, a CASE of an integer and a float
        // or a null, a function that may give an integer, and integer division. Neo4j refuses the second group as of a kind it
        // can't take, but the compiler leaves arithmetic with an open side, a list a WITH binds, an item of a list written and
        // coalesce() of floats to the row.
        listOf({ PostgresCypherCompiler("g") }, { OracleCypherCompiler("g") }, { SqliteCypherCompiler("g") }).forEach { compiler ->
            listOf(
                "RETURN [left('hello', \$f), right('hello', \$f), substring('hello', \$f, \$f)]" to mapOf("f" to 2.7),
                "MATCH (n) RETURN left('hello', n.f), substring('hello', n.f)" to emptyMap(),
                "UNWIND [1, 2.7] AS c RETURN left('hello', c)" to emptyMap(),
                "UNWIND [2.7, null] AS c RETURN left('hello', c)" to emptyMap(),
                "RETURN left('hello', CASE WHEN true THEN 2 ELSE 1.5 END), left('hello', CASE WHEN true THEN 2.5 ELSE null END)" to emptyMap(),
                "WITH 1 AS x RETURN left('hello', CASE x WHEN 1 THEN 2.5 ELSE null END)" to emptyMap(),
                "RETURN left('hello', abs(2.5)), left('hello', sign(2.5)), left('hello', 5 / 2), left('hello', 1 + 1)" to emptyMap(),
                "RETURN left('hello', 1.5 + \$n)" to mapOf("n" to 1),
                "MATCH (n) RETURN left('hello', n.f * 1.0)" to emptyMap(),
                "WITH [2.7] AS l UNWIND l AS c RETURN left('hello', c)" to emptyMap(),
                "RETURN left('hello', [2.7][0]), left('hello', coalesce(2.5, 1.5))" to emptyMap(),
            ).forEach { (cypher, parameters) -> compiler().compile(cypher, parameters) }
        }
    }

    @Test
    fun `a variable used as two kinds, or made where it is bound already, is refused, as Neo4j refuses it`() {
        // Neo4j's VariableTypeConflict and VariableAlreadyBound: before, most were refused as not compiled yet ("bound before its
        // pattern", "a path is not a value"), and MATCH (a) CREATE (a) made nothing. The spec's refusals hold the rest.
        // A compiler is made for each statement, as a connection makes one.
        listOf({ PostgresCypherCompiler("g") }, { OracleCypherCompiler("g") }, { SqliteCypherCompiler("g") }).forEach { compiler ->
            // A CALL imports by its brackets as by its first WITH.
            val cypher = "MATCH (a) CALL (*) { CREATE (a) } RETURN 1"
            assertEquals(
                "a is bound already, so a CREATE makes no node of it, as in Neo4j.",
                assertThrows<CompilerException>(cypher) { compiler().compile(cypher) }.message,
                cypher,
            )
            // Neo4j takes each of these: a node bound before an OPTIONAL MATCH or a MERGE that joins it up, a name a WITH, a
            // UNION, a pattern comprehension, an EXISTS or a CALL that imports nothing leaves to a new variable, a list a
            // variable-length relationship matches, a value whose kind the statement leaves open, and a variable bound
            // already that a CREATE or a MERGE in a FOREACH names.
            listOf(
                "MATCH (a) OPTIONAL MATCH (a)-->(b) RETURN b",
                "MATCH (a) OPTIONAL MATCH (a) RETURN a",
                "OPTIONAL MATCH (a) MATCH (a)-->() RETURN a",
                "MATCH (a) MERGE (a)-[:R]->(b)",
                "MATCH (a) MERGE (b)-[:R]->(a)",
                "MATCH (a) MERGE (a)-[:R]->(a)",
                "CREATE (a) MERGE (a)-[:R]->(b)",
                "MATCH (a)-[r]->(b) MERGE (a)-[s:T]->(b)",
                "MATCH (n) CREATE (n)-[:R]->(n)",
                "CREATE (n)-[:T1]->(), (n)-[:T2]->()",
                "MATCH (a) CREATE (b), (a)-[:R]->(b)",
                "MATCH (n) FOREACH (x IN [1] | CREATE (n)-[:R]->())",
                "MATCH (n) FOREACH (x IN [1] | CREATE (n))",
                "FOREACH (x IN [1] | CREATE (n), (n))",
                "MATCH (a) FOREACH (x IN [1] | MERGE (a)-[:R]->())",
                "MATCH (a) WITH a SKIP 0 MERGE (a)-[:R]->()",
                "MATCH (a) CALL { CREATE (a) RETURN 1 AS x } RETURN x",
                "MATCH (a) RETURN [(a)-->(a) | 1] AS l",
                "WITH 1 AS p RETURN [p = ()-->() | length(p)] AS l",
                "MATCH (a), (a)-->() RETURN a",
                "MATCH (n) WITH n MATCH (n:L) RETURN n",
                "MATCH (a) WITH a AS b, a AS c MATCH (b)-->(c) RETURN b",
                "MATCH ()-[a]->() WITH 1 AS x MATCH (a) RETURN a",
                "MATCH ()-[r]->() RETURN r UNION ALL MATCH (r) RETURN r",
                "MATCH (a) RETURN [a IN [1] | a] AS x",
                "MATCH (n) RETURN [p = (n)-->() | length(p)] AS x",
                "MATCH (a) WITH [(a)-[r]->() | r] AS rs MATCH ()-[r]->() RETURN r",
                "MATCH (a) WHERE EXISTS { MATCH (a)-[r]->() } MATCH ()-[r]->() RETURN r",
                "MATCH (a) CALL { WITH a MATCH (a)-->(b) RETURN b } MATCH (b)-->() RETURN b",
                "MATCH (a) CALL (a) { MATCH (a)-->(b) RETURN b } MATCH (b)-->() RETURN b",
                "MATCH (a) CALL (a) { CREATE (a)-[:R]->(b) RETURN b } RETURN b",
                // A name a CALL does not import is a new variable in it, of any kind (#410).
                "MATCH (a) CALL { MATCH ()-[a]->() RETURN 1 AS x } RETURN a, x",
                "MATCH (a) CALL () { MATCH ()-[a]->() RETURN 1 AS x } RETURN a, x",
                "MATCH (a), (b) CALL (a) { MATCH ()-[b]->() RETURN 1 AS x } RETURN x",
                "MATCH (a) CALL { WITH a WITH 1 AS one MATCH ()-[a]->() RETURN 1 AS x } RETURN x",
                "MATCH (a) CALL () { CREATE (a) RETURN 1 AS x } RETURN x",
                // A procedure's call imports each variable of the row, so its WHERE reads them.
                "MATCH (a) CALL db.labels() YIELD label WHERE label = a.kind RETURN label",
                "MATCH ()-[n]->(m) FOREACH (n IN [m] | CREATE (n)-[:R]->())",
                "MATCH (a) WITH a, 1 AS b ORDER BY size([(a)-->(x) | x]) RETURN b",
                "MATCH (a) MATCH p = (a)-->() RETURN nodes(p)",
                "MATCH ()-[r*]->() RETURN size(r)",
                "MATCH (a) WITH collect(a) AS ns UNWIND ns AS n MATCH (n)-->(m) RETURN m",
                // A quantified path pattern's group in a subquery's WITH naming what a WITH before dropped already (#681).
                "MATCH (p) WITH DISTINCT p AS q WHERE EXISTS { MATCH (q)-->(m) WITH m WHERE EXISTS { (m) ((p)-->(b))+ () } RETURN m } RETURN q",
                "MATCH (p) WITH p AS q, count(*) AS c WHERE EXISTS { MATCH (q)-->(m) WITH m WHERE EXISTS { (m) ((p)-->(b))+ () } RETURN m } RETURN q",
            ).forEach { compiler().compile(it) }
            // Neo4j takes these too, and the compiler refuses them for what it does not compile yet, as before. So it refuses a
            // relationship bound before a CREATE or a MERGE that makes it again, as the spec has it, which Neo4j refuses as bound already.
            listOf(
                "MATCH ()-[r]->() WITH r MATCH ()-[r]->() RETURN r" to "A relationship variable bound before its pattern is Cypher, and is not compiled to SQL yet.",
                "MATCH (a)-[r]->() RETURN EXISTS { (a)-[r]->() } AS e" to "A relationship variable bound before its pattern is Cypher, and is not compiled to SQL yet.",
                // A variable-length one's too, a list of relationships that Neo4j walks as it is (drivine4j#427).
                "MATCH (a)-[r*]->() WITH r MATCH ()-[r*]->() RETURN r" to "A relationship variable bound before its pattern is Cypher, and is not compiled to SQL yet.",
                "WITH [] AS r MATCH ()-[r*]-() RETURN r" to "A relationship variable bound before its pattern is Cypher, and is not compiled to SQL yet.",
                "MATCH (a)-[r]->(b) MERGE (a)-[r]->(b)" to "A relationship variable bound before its pattern is Cypher, and is not compiled to SQL yet.",
                "MATCH ()-[r]->() FOREACH (x IN [1] | CREATE ()-[r:T]->())" to "A relationship variable bound before its pattern is Cypher, and is not compiled to SQL yet.",
                "MATCH (a) CALL { WITH a RETURN a AS b UNION WITH a MATCH ()-[b]->() RETURN b } RETURN b" to
                    "A UNION in CALL { … } whose queries return values of different kinds is Cypher, and is not compiled to SQL yet.",
                "MATCH p = ()-->() RETURN [p = ()-->() | p] AS x" to "A path is not a value drivine gives the same on each store: use nodes(p), relationships(p) and length(p).",
                // A CALL holding a randomUUID() reads the UUID made for its row, and still imports only what it names.
                "UNWIND [1] AS i CALL { RETURN toString(i) + randomUUID() AS u } RETURN u" to
                    "i is not defined: a variable is bound by a pattern, a WITH or an UNWIND before it is used.",
                "UNWIND [1] AS i CALL (x) { RETURN randomUUID() AS u } RETURN u" to
                    "x is not defined: a variable is bound by a pattern, a WITH or an UNWIND before it is used.",
                // A variable quoted as the compiler names its own is imported as any other is.
                "UNWIND [1] AS `#anew9` CALL () { RETURN `#anew9` AS x } RETURN x" to
                    "#anew9 is not defined: a variable is bound by a pattern, a WITH or an UNWIND before it is used.",
            ).forEach { (cypher, message) ->
                val store = compiler()::class.simpleName
                assertEquals(message, assertThrows<CompilerException>("$store: $cypher") { compiler().compile(cypher) }.message, "$store: $cypher")
            }
        }
    }

    @Test
    fun `a CALL's leading WITH that imports names variables of the row alone, as Neo4j has it`() {
        // Not in the spec yet (#410): Neo4j refuses an importing WITH with anything more (its 42I28), which was compiled as any WITH.
        listOf(PostgresCypherCompiler("g"), OracleCypherCompiler("g"), SqliteCypherCompiler("g")).forEach { compiler ->
            val store = compiler::class.simpleName
            listOf(
                "MATCH (a), (b) CALL { WITH a, b AS c MATCH (a)-->(c) RETURN c.x AS x } RETURN x",
                "MATCH (a) CALL { WITH a AS c MATCH (c)-->(d) RETURN d.x AS x } RETURN x",
                "MATCH (a) CALL { WITH a WHERE a.x > 1 RETURN count(*) AS n } RETURN a, n",
                "MATCH (a) CALL { WITH a ORDER BY a.x LIMIT 1 MATCH (a)-->(d) RETURN d.x AS x } RETURN x",
                "MATCH (a) CALL { WITH a SKIP 0 RETURN 1 AS x } RETURN x",
                "MATCH (a) CALL { WITH DISTINCT a MATCH (a)-->(d) RETURN d.x AS x } RETURN x",
                "MATCH (a) CALL { WITH a, 1 AS one MATCH (a)-->(d) RETURN d.x + one AS x } RETURN x",
                "MATCH (a) CALL { WITH * WHERE true RETURN 1 AS x } RETURN x",
                "MATCH (a) CALL { UNWIND [1] AS x RETURN x UNION WITH a WHERE true RETURN 1 AS x } RETURN x",
                "MATCH (a) CALL { WITH a WHERE a.x > 1 SET a.y = 1 } RETURN a",
                // One holding a randomUUID() too, whose query reads a UUID made for the row before its WITH.
                "MATCH (a) CALL { WITH a AS c RETURN c.x + randomUUID() AS x } RETURN x",
            ).forEach { cypher ->
                val refused = assertThrows<CompilerException>("$store: $cypher") { compiler.compile(cypher) }.message!!
                assertTrue(refused.startsWith("The importing WITH of a CALL { … } names variables of the row alone, as in Cypher"), "$store: $cypher: $refused")
            }
            // A leading WITH that names no variable of the row as it is imports nothing, and is any WITH; so is one of a CALL with brackets.
            listOf(
                "MATCH (a) CALL { WITH 1 AS one WHERE one > 0 RETURN one } RETURN one",
                "MATCH (a) CALL { WITH DISTINCT 1 AS one RETURN one } RETURN one",
                "MATCH (a) CALL { WITH a AS a RETURN 1 AS one } RETURN one",
                "MATCH (a) CALL (a) { WITH a WHERE a.x > 1 RETURN a.x AS x } RETURN x",
                "MATCH (a) CALL (a) { WITH DISTINCT a, 1 AS one ORDER BY a.x LIMIT 1 RETURN one } RETURN one",
            ).forEach { compiler.compile(it) }
        }
    }

    @Test
    fun `a procedure's YIELD of a variable bound already is refused as bound already with a WHERE as without one`() {
        // Not in the spec yet (drivine4j#819): a procedure's WHERE is read as a WITH within its query, whose item is not a
        // subquery binding a name from outside it, so it is refused as a CALL's item is, not as shadowing.
        listOf(PostgresCypherCompiler("g"), OracleCypherCompiler("g"), SqliteCypherCompiler("g")).forEach { compiler ->
            val store = compiler::class.simpleName
            listOf(
                "MATCH (label) CALL db.labels() YIELD label RETURN label",
                "MATCH (label) CALL db.labels() YIELD label WHERE label <> 'x' RETURN label",
                "MATCH (n) WITH n.name AS l CALL db.labels() YIELD label AS l WHERE l <> 'x' RETURN l",
            ).forEach { cypher ->
                val refused = assertThrows<CompilerException>("$store: $cypher") { compiler.compile(cypher) }.message!!
                assertTrue(refused.endsWith("is bound already, so a CALL does not return or yield it, as in Cypher: name it with AS."), "$store: $cypher: $refused")
            }
            // Within a subquery that imports it, as shadowing, with a WHERE too, as Neo4j refuses it without one (its 42N07).
            val cypher = "MATCH (m1:Movie) CALL (m1) { CALL db.labels() YIELD label AS m1 WHERE m1 <> 'x' RETURN m1 AS y } RETURN y"
            val refused = assertThrows<CompilerException>("$store: $cypher") { compiler.compile(cypher) }.message!!
            assertEquals("The variable m1 is shadowing a variable with the same name from the outer scope, as in Neo4j: rename it.", refused, "$store: $cypher")
        }
    }

    @Test
    fun `two lists compared in a statement that writes are refused on Oracle, whose block calls no function the query declares`() {
        // #349: Oracle compares two lists by a function the query declares, which a procedure's queries do not call.
        val cypher = "CREATE (n:N {a: [1] < [2]})"
        val refused = assertThrows<CompilerException> { OracleCypherCompiler("g").compile(cypher) }.message!!
        assertTrue(refused.startsWith("Two lists compared with <, <=, > or >= do not run on Oracle in a statement that writes"), refused)
        PostgresCypherCompiler("g").compile(cypher)
        SqliteCypherCompiler("g").compile(cypher)
        // Nor does a reduce()'s step, which is a function the query declares.
        val folded = "RETURN reduce(acc = false, x IN [[1], [2]] | acc OR [1] < x)"
        val inStep = assertThrows<CompilerException> { OracleCypherCompiler("g").compile(folded) }.message!!
        assertTrue(inStep.startsWith("Two lists compared with <, <=, > or >= do not run on Oracle in the step of a reduce()"), inStep)
        PostgresCypherCompiler("g").compile(folded)
        SqliteCypherCompiler("g").compile(folded)
    }

    @Test
    fun `a date written as a text that is no date is refused, with what the JVM's parser says of it`() {
        // Not in the spec: the message ends with the JVM's own text.
        listOf(PostgresCypherCompiler("g"), OracleCypherCompiler("g"), SqliteCypherCompiler("g")).forEach { compiler ->
            val refused = assertThrows<CompilerException> { compiler.compile("RETURN date('2024-02-30')") }.message!!
            assertTrue(refused.startsWith("'2024-02-30' is no date"), refused)
        }
    }

    @Test
    fun `a temporal map of the calendar's fields Neo4j fails on, or of an ordinal day of no year, is refused`() {
        // #495: these fields were refused as not compiled before. The spec's refusals hold the rest.
        listOf(PostgresCypherCompiler("g"), OracleCypherCompiler("g"), SqliteCypherCompiler("g")).forEach { compiler ->
            // A year past an Int's, which would wrap round to 2023.
            val cypher = "RETURN date({year: 4294969319, week: 1})"
            assertEquals(
                "date() takes no year 4294969319: Invalid value for Year (valid values -999999999 - 999999999): 4294969319",
                assertThrows<CompilerException>("${compiler::class.simpleName}: $cypher") { compiler.compile(cypher) }.message,
                cypher,
            )
            // Week 53 of a year of 52 weeks and a day of the quarter past its last run on, and what an expression gives is the store's to check.
            listOf(
                "RETURN date({year: 2019, week: 53}), date({year: 2023, quarter: 1, dayOfQuarter: 92}), date({year: 2024, ordinalDay: 366})",
                "WITH 54 AS w RETURN date({year: 2020, week: w}), datetime({year: \$y, ordinalDay: 366, timezone: '+01:00'})",
            ).forEach { compiler.compile(it, mapOf("y" to 2023)) }
        }
    }

    @Test
    fun `a temporal map from another temporal value that Neo4j fails on is refused`() {
        // #508: such maps were refused as not compiled before. The spec's refusals hold the rest; it hasn't these.
        val refused = listOf(
            // A zone by name in the constructor of the value given, which Postgres and Oracle gave as null and SQLite failed on.
            "WITH datetime({year: 1984, month: 10, day: 11, hour: 12, timezone: 'Europe/Stockholm'}) AS other RETURN time({time: other})" to "The time zone 'Europe/Stockholm' is Cypher, and is not compiled to SQL yet.",
            "RETURN datetime({year: 1984, month: 10, day: 11, timezone: 'Europe/Stockholm'})" to "The time zone 'Europe/Stockholm' is Cypher, and is not compiled to SQL yet.",
        )
        listOf(PostgresCypherCompiler("g"), OracleCypherCompiler("g"), SqliteCypherCompiler("g")).forEach { compiler ->
            refused.forEach { (cypher, message) ->
                assertEquals(message, assertThrows<CompilerException>("${compiler::class.simpleName}: $cypher") { compiler.compile(cypher) }.message, cypher)
            }
            // A day of the week or of the quarter alone, beside a value that gives the date, and a number an expression gives, are the store's to check.
            listOf(
                "RETURN date({date: date('2024-03-15'), dayOfWeek: 2}), date({date: date('2024-03-15'), dayOfQuarter: 92}), date({date: date('2024-03-15'), ordinalDay: 366})",
                "WITH 13 AS m RETURN date({date: date('2024-03-15'), month: m}), localtime({time: \$t, hour: 3}), datetime({datetime: \$t, timezone: \$z})",
            ).forEach { compiler.compile(it, mapOf("t" to java.time.LocalDateTime.of(2024, 3, 15, 10, 0), "z" to "+01:00")) }
        }
    }

    @Test
    fun `a truncation's map of fields Neo4j fails on, or that the stores have no SQL for yet, is refused`() {
        // #422: a truncation took no third argument before. The spec's refusals hold the rest.
        listOf(PostgresCypherCompiler("g"), OracleCypherCompiler("g"), SqliteCypherCompiler("g")).forEach { compiler ->
            // A day and a day of the week are refused together, though the day is null.
            val cypher = "RETURN date.truncate('month', date('2024-03-15'), {day: null, dayOfWeek: 3})"
            assertEquals(
                "date.truncate() takes a day or a day of the week, not both.",
                assertThrows<CompilerException>("${compiler::class.simpleName}: $cypher") { compiler.compile(cypher) }.message,
                cypher,
            )
            // The units and the fields of every kind the stores have SQL for compile.
            listOf(
                "RETURN date.truncate('decade', date('2024-03-15'))",
                "RETURN date.truncate('weekYear', date('2024-03-15'), {dayOfWeek: 2, year: 2000})",
                "RETURN localtime.truncate('second', localtime('12:00'), {microsecond: 999999})",
                "RETURN datetime.truncate('microsecond', datetime('2024-03-15T10:00Z'), {hour: 1, minute: 2, second: 3, millisecond: 4, microsecond: 5, timezone: 'Z'})",
                "WITH 3 AS d RETURN localdatetime.truncate('millennium', \$at, {day: d})",
            ).forEach { compiler.compile(it, mapOf("at" to "2024-03-15T10:00")) }
        }
    }

    @Test
    fun `an aggregate in a WHERE is refused, as Neo4j refuses it`() {
        // #489: Neo4j's 42I24, "invalid use of aggregate function". Before, SQLite and Postgres failed with an error of their own, and
        // Oracle gave rows. The spec's refusals hold the rest.
        fun where(aggregate: String) = "$aggregate aggregates, and a WHERE holds no aggregate unless its WITH aggregates, as in Neo4j: aggregate in a WITH first, " +
            "and filter what it gives in that WITH's WHERE, as in WITH x, count(*) AS c WHERE c > 1."
        fun undefined(variable: String) = "$variable is not defined: a variable is bound by a pattern, a WITH or an UNWIND before it is used."
        val refused = listOf(
            "MATCH (n) RETURN COUNT { MATCH (n)-->(m) WHERE count(m) > 1 RETURN m } AS c" to where("count()"),
            "UNWIND [1, 2] AS i CALL (i) { CALL (i) { UNWIND [1, 2] AS x WITH x WHERE sum(x) > i RETURN x } RETURN x } RETURN x" to where("sum()"),
            "MATCH (p:Person) RETURN p.name AS n UNION MATCH (m:Movie) WHERE count(*) > 1 RETURN m.title AS n" to where("count(*)"),
            "UNWIND [x IN [1, 2] WHERE count(x) > 0 | x] AS y RETURN y" to where("count()"),
            "MATCH (n) SET n.v = [x IN [1, 2] WHERE sum(x) > 0 | x]" to where("sum()"),
            "MERGE (n:N) ON CREATE SET n.v = [x IN [1, 2] WHERE min(x) > 0 | x]" to where("min()"),
            "CREATE (n:N {v: [x IN [1, 2] WHERE avg(x) > 0 | x]})" to where("avg()"),
            "FOREACH (i IN [1] | CREATE (:N {v: [x IN [1, 2] WHERE max(x) > 0 | x]}))" to where("max()"),
            // #497: in the WHERE of a WITH that groups, a comprehension's, a quantifier's or a pattern's own WHERE or body holds no
            // aggregate either.
            "UNWIND [1, 1, 2] AS i WITH DISTINCT i WHERE reduce(s = 0, x IN [1] | s + count(*)) > 0 RETURN i" to where("count(*)"),
            "MATCH (p)-[:ACTED_IN]->(m) WITH p, count(*) AS c WHERE size([(p)-[:ACTED_IN]->(x) WHERE count(x) > 1 | x]) > 0 RETURN p.name" to where("count()"),
            "MATCH (p)-[:ACTED_IN]->(m) WITH p, count(*) AS c WHERE EXISTS { (p)-[:KNOWS]->(q) WHERE count(q) > 0 } RETURN p.name" to where("count()"),
            "UNWIND [1, 2] AS i CALL (i) { UNWIND [i, i] AS x WITH x WHERE count(*) > 1 RETURN x } RETURN x" to where("count(*)"),
            // #497: there a variable from before the WITH is read only inside an aggregate, or where it is a key, written as its item is.
            "MATCH (p)-[:ACTED_IN]->(m) WITH p.name AS n, count(*) AS c WHERE p.born > 1965 RETURN n, c" to undefined("p"),
            "MATCH (p)-[:ACTED_IN]->(m) WITH p, count(*) AS c WHERE m.released > 1996 RETURN p.name" to undefined("m"),
        )
        listOf(PostgresCypherCompiler("g"), OracleCypherCompiler("g"), SqliteCypherCompiler("g")).forEach { compiler ->
            refused.forEach { (cypher, message) ->
                val store = compiler::class.simpleName
                assertEquals(message, assertThrows<CompilerException>("$store: $cypher") { compiler.compile(cypher) }.message, "$store: $cypher")
            }
            // A WHERE over what an aggregate gave, or in a subquery or a CALL that aggregates in its own query, is compiled, as Neo4j runs it.
            listOf(
                "UNWIND [1, 2] AS i WITH count(*) AS c WHERE c > 1 RETURN c",
                "UNWIND [1, 2] AS i WITH collect(i) AS l WHERE size(l) > 1 RETURN l",
                "MATCH (n) RETURN COUNT { MATCH (n)-->(m) WITH count(m) AS c WHERE c > 0 RETURN c } AS k",
                "MATCH (n) WHERE EXISTS { MATCH (n)-->(m) WITH count(m) AS c WHERE c > 0 RETURN c } RETURN n.x",
                "MATCH (n) CALL (n) { MATCH (n)-->(m) WITH count(m) AS c WHERE c > 0 RETURN c } RETURN n.x, c",
                "MATCH (n) WITH n, count { (n)-->() } AS c WHERE c > 0 RETURN n.x",
                // #497: the WHERE of a WITH that aggregates, or is DISTINCT, filters its groups, an aggregate in it among them.
                "UNWIND [1, 1, 2] AS i WITH i, count(*) AS c WHERE count(*) > 1 RETURN i",
                "UNWIND [1, 1, 2] AS i WITH i, count(*) AS c WHERE sum(i) > 1 RETURN i",
                "UNWIND [1, 2] AS i WITH i AS j, count(*) AS c WHERE j > count(*) RETURN j",
                "UNWIND [1, 1, 2] AS i WITH DISTINCT i WHERE count(*) > 1 RETURN i",
                "UNWIND [1, 1, 2] AS i WITH i AS j, count(*) AS c WHERE i > 1 RETURN j, c",
                "UNWIND [1, 1, 2] AS i WITH i, count(*) AS c WHERE all(x IN collect(i) WHERE x > 1) RETURN i, c",
                "MATCH (n) WITH n, count(*) AS c WHERE EXISTS { MATCH (n)-->(m) WITH m, count(*) AS k WHERE count(*) > 0 RETURN m } RETURN n.x",
                "UNWIND [1, 2] AS i CALL (i) { UNWIND [i, i] AS x WITH x, count(*) AS c WHERE count(*) > 1 RETURN c } RETURN i, c",
            ).forEach { compiler.compile(it) }
        }
    }

    @Test
    fun `an aggregate in the ORDER BY of a WITH or RETURN that neither aggregates nor is DISTINCT is refused, as Neo4j refuses it`() {
        // #439: Neo4j's "Illegal aggregation expression(s) in order by". Compiled, the query aggregated with no GROUP BY, and SQLite
        // gave one row. The spec's refusals hold the rest.
        fun order(aggregate: String) = "$aggregate aggregates, and an ORDER BY holds no aggregate unless its WITH or RETURN aggregates or is DISTINCT, " +
            "as in Neo4j: give the aggregate as an item, and order by its name, as in RETURN x, count(*) AS c ORDER BY c."
        val refused = listOf(
            "MATCH (n) RETURN * ORDER BY count(*)" to order("count(*)"),
            "MATCH (n) WITH * ORDER BY count(*) RETURN n" to order("count(*)"),
            "MATCH (n) RETURN n.num1 AS a ORDER BY CASE WHEN n.num1 > 0 THEN max(n.num2) END" to order("max()"),
            "MATCH (n) RETURN n.num1 AS a ORDER BY toString(min(n.num2))" to order("min()"),
            "MATCH (n) RETURN n.num1 AS a ORDER BY a, count(*)" to order("count(*)"),
            "MATCH (n) RETURN n.num1 AS a UNION MATCH (n) RETURN n.num1 AS a ORDER BY max(n.num2)" to order("max()"),
            "MATCH (n) CALL (n) { MATCH (n)-->(m) RETURN m.num1 AS b ORDER BY count(*) } RETURN b" to order("count(*)"),
            "MATCH (n) RETURN COUNT { MATCH (n)-->(m) RETURN m.num1 AS b ORDER BY sum(m.num2) } AS c" to order("sum()"),
        )
        listOf(PostgresCypherCompiler("g"), OracleCypherCompiler("g"), SqliteCypherCompiler("g")).forEach { compiler ->
            refused.forEach { (cypher, message) ->
                val store = compiler::class.simpleName
                assertEquals(message, assertThrows<CompilerException>("$store: $cypher") { compiler.compile(cypher) }.message, "$store: $cypher")
            }
            // One that is DISTINCT, or aggregates in any item, orders by an aggregate; a COUNT { }, a comprehension or a pattern
            // comprehension in the ORDER BY isn't an aggregate of the projection. Checked on Neo4j 2026.10.1 for the first four.
            listOf(
                "MATCH (n) RETURN DISTINCT n.num1 AS a ORDER BY max(n.num2)",
                "MATCH (n) RETURN n.num1 AS a, count(*) AS c ORDER BY max(n.num2)",
                "MATCH (n) RETURN n.num1 AS a ORDER BY COUNT { (n)--() }",
                "MATCH (n) RETURN n.num1 AS a ORDER BY size([x IN [1, 2] | x])",
                "MATCH (n) RETURN n.num1 AS a ORDER BY size([(n)-->(m) | m])",
                "MATCH (n) RETURN DISTINCT * ORDER BY count(*)",
                "MATCH (n) RETURN *, count(*) AS c ORDER BY max(n.num2)",
                "MATCH (n) WITH n.num1 AS a, collect(n) AS c ORDER BY max(n.num2) RETURN a",
                "MATCH (n) RETURN reduce(s = 0, x IN collect(n.num1) | s + x) AS t ORDER BY max(n.num2)",
                "MATCH (n) RETURN 1 IN collect(n.num1) AS t ORDER BY max(n.num2)",
            ).forEach { compiler.compile(it) }
            // One that is DISTINCT groups by its items, so the aggregate is worked out over each group, not over all the rows as one.
            listOf(
                "MATCH (n) RETURN DISTINCT n.num1 AS a ORDER BY max(n.num2)",
                "MATCH (n) RETURN DISTINCT * ORDER BY count(*)",
                "MATCH (n) WITH DISTINCT n.num1 AS a ORDER BY count(*) RETURN a",
            ).forEach { cypher ->
                assertTrue("GROUP BY" in compiler.compile(cypher).sql, "${compiler::class.simpleName}: $cypher")
            }
            // An item holding a parameter or a subquery is worked out first, as where an item aggregates: no store groups by a
            // parameter it binds once for each mention, nor Oracle by a subquery.
            listOf(
                "MATCH (n) RETURN DISTINCT n.num1 + \$p AS a ORDER BY max(n.num2)",
                "MATCH (n) RETURN DISTINCT COUNT { (n)--() } AS a ORDER BY max(n.num2)",
            ).forEach { cypher ->
                val groupBy = compiler.compile(cypher, mapOf("p" to 1L)).sql.substringAfter("GROUP BY ").lineSequence().first()
                assertTrue("\$_cy_p" !in groupBy && "SELECT" !in groupBy, "${compiler::class.simpleName}: $cypher groups by $groupBy")
            }
            // So it names no variable outside its aggregates and the items, as one that aggregates names none: grouped by n, the
            // DISTINCT gave a row for each n.num2 beside the same a.
            val outside = "MATCH (n) RETURN DISTINCT n.num1 AS a ORDER BY n.num2 + max(n.num2)"
            assertEquals(
                "A term of an ORDER BY aggregates, and names n outside its aggregates and the items: " +
                    "Cypher would group by it without being told. Order by an item's name, or by an expression of the items and aggregates.",
                assertThrows<CompilerException>(outside) { compiler.compile(outside) }.message,
            )
        }
    }

    @Test
    fun `an aggregating item or order term that names a variable no item groups by, in a comprehension's or a pattern's body too, is refused`() {
        // #482: Neo4j's 42I18, "reference to non-grouping sub-expression". The body of a comprehension, a quantifier, a reduce() or a
        // pattern was not read for the variables it names, nor an order term at all. The spec's refusals hold the rest.
        fun sort(variable: String) = "A term of an ORDER BY aggregates, and names $variable outside its aggregates and the items: " +
            "Cypher would group by it without being told. Order by an item's name, or by an expression of the items and aggregates."
        val refused = listOf(
            "MATCH (p:Person)-[:ACTED_IN]->(m) RETURN p AS q, count(*) AS c ORDER BY size(keys(m {.title})) + count(*)" to sort("m"),
            // Neo4j runs these, but reads p in the pattern as a new variable that matches any node, not as the key q is.
            "MATCH (p:Person)-[:ACTED_IN]->(m) RETURN p AS q, count(*) AS c ORDER BY size([(p)-[:KNOWS]->(k) | k]) + count(*)" to sort("p"),
            "MATCH (p:Person)-[:ACTED_IN]->(m) RETURN p AS q, count(*) AS c ORDER BY EXISTS { (p)-[:KNOWS]->() } AND count(*) > 1" to sort("p"),
        )
        listOf(PostgresCypherCompiler("g"), OracleCypherCompiler("g"), SqliteCypherCompiler("g")).forEach { compiler ->
            refused.forEach { (cypher, message) ->
                val store = compiler::class.simpleName
                assertEquals(message, assertThrows<CompilerException>("$store: $cypher") { compiler.compile(cypher) }.message, "$store: $cypher")
            }
            // A body or an order term that names only what the projection groups by, an item's name, or a variable of its own is compiled,
            // as Neo4j runs it.
            listOf(
                "UNWIND [1, 2] AS x RETURN x, [y IN collect(x) | y + x] AS l",
                "UNWIND [1, 2] AS x RETURN x, collect(x) AS c",
                "UNWIND [1, 2] AS x RETURN [x IN collect(x) | x + 1] AS l",
                "UNWIND [1, 2] AS x RETURN x, reduce(s = 0, y IN collect(x) | s + y + x) AS l",
                "UNWIND [{a: 1}, {a: 2}] AS x RETURN x.a, count(*) AS c",
                "UNWIND [{a: 1}] AS x RETURN x.a, [y IN collect(x) | y.a + x.a] AS l",
                "MATCH (n) RETURN n, size([(n)-->(m) | m]) + count(*) AS c",
                "MATCH (n) RETURN n, EXISTS { (n)-->() } AND count(*) > 0 AS b",
                "UNWIND [{a: 1}, {a: 2}] AS x RETURN x.a AS a, count(*) AS c ORDER BY x.a + count(*)",
                "UNWIND [1, 2] AS x RETURN x AS y, count(*) AS c ORDER BY x + count(*)",
                "UNWIND [1, 2] AS x RETURN x AS y, count(*) AS c ORDER BY y + count(*)",
                "UNWIND [{a: 1, b: 2}] AS x RETURN x.a + x.b, count(*) AS cnt ORDER BY x.a + x.b + count(*)",
                "UNWIND [1, 2] AS x UNWIND [3] AS z RETURN x, count(*) AS c ORDER BY [w IN collect(z) | w + x]",
                // A key an item renames, named by an order term's map projection, or by a pattern where no item renames it.
                "MATCH (p:Person)-[:ACTED_IN]->(m) RETURN p AS q, count(*) AS c ORDER BY size(keys(p {.name})) + count(*)",
                "MATCH (p:Person)-[:ACTED_IN]->(m) RETURN p AS q, count(*) AS c ORDER BY p {.born}.born + count(*)",
                "MATCH (p:Person)-[:ACTED_IN]->(m) RETURN p, count(*) AS c ORDER BY size([(p)-[:KNOWS]->(k) | k]) + count(*)",
            ).forEach { compiler.compile(it) }
        }
    }

    @Test
    fun `an aggregating item reads a key that is a variable or a variable's property, and an order term a key written in any case`() {
        // #491: Neo4j reads `x.a` in `x.a + count(*)` as the key `x.a`, but no key of another shape there (its 42I18), and in a
        // pattern's parts only a key that is a variable. It names a function in any case. The spec's refusals hold those refused.
        listOf(PostgresCypherCompiler("g"), OracleCypherCompiler("g"), SqliteCypherCompiler("g")).forEach { compiler ->
            listOf(
                "MATCH (x) RETURN x.a AS a, x.a + count(*) AS b",
                "UNWIND [{a: 1}, {a: 1}, {a: 2}] AS x RETURN x.a, x.a + count(*) AS b ORDER BY x.a",
                "UNWIND [{a: 1}, {a: 1}, {a: 2}] AS x RETURN x.a + count(*) AS b, x.a AS a ORDER BY a",
                "UNWIND [{a: 1}, {a: 1}, {a: 2}] AS x RETURN x.a AS a, count(*) + x.a AS b, max(x.a) - x.a AS c ORDER BY a",
                "MATCH (:Person)-[r:ACTED_IN]->(m) RETURN r.role AS role, CASE WHEN r.role STARTS WITH 'N' THEN count(*) ELSE 0 END AS n ORDER BY role",
                "MATCH (p:Person)-[:ACTED_IN]->(m) RETURN p.name, reduce(s = p.name, t IN collect(m.title) | s + t) AS r ORDER BY p.name",
                "MATCH (p:Person)-[:ACTED_IN]->(m) RETURN p.name, p.name IN collect(m.title) AS r ORDER BY p.name",
                "UNWIND [{a: {b: 1}}, {a: {b: 1}}, {a: {b: 2}}] AS x RETURN x.a AS k, [y IN collect(x) | x.a.b] AS c ORDER BY c",
                "MATCH (p:Person)-[:ACTED_IN]->(m) RETURN p AS q, p.name + count(*) AS c ORDER BY c",
                "MATCH (p:Person)-[:ACTED_IN]->(m) RETURN p {.name}, collect(m.title) AS ts ORDER BY p.name",
                "MATCH (p:Person)-[:ACTED_IN]->(m) WITH p {.name}, count(*) AS c RETURN p.name, c ORDER BY p.name",
                "UNWIND [{a: 'x'}, {a: 'x'}, {a: 'y'}] AS x RETURN toUpper(x.a), count(*) ORDER BY TOUPPER(x.a) + count(*)",
                "MATCH (p:Person)-[:ACTED_IN]->(m) RETURN toUpper(p.name) AS u, COUNT(m) AS c ORDER BY toUpper(p.name) + count(m) DESC",
            ).forEach { compiler.compile(it) }
        }
    }

    /** A list given to `toString()`, [refused] or not, with the [text] the compiler works out when compiling, where it does. */
    private data class ToStringList(val cypher: String, val refused: Boolean, val text: String? = null, val parameters: Map<String, Any?> = emptyMap())

    private companion object {
        private fun refused(cypher: String) = ToStringList(cypher, true)
        private fun taken(cypher: String, text: String? = null, parameters: Map<String, Any?> = emptyMap()) = ToStringList(cypher, false, text, parameters)

        /**
         * The list forms of Neo4j 2026.10.1's three captures (liberation-data/drivine-cypher-spec#296), and others the compiler types
         * as it does ([org.drivine.cypher.sql.SqlCypherCompiler]'s `listItems`): a list Neo4j types as narrower than List<Any> is refused, one of any items taken. A function that gives a list
         * needs only a row here.
         */
        val TO_STRING_LISTS = listOf(
            // Written of items of one kind: integers and floats are numbers alike, and a list of lists or of maps is of one kind.
            refused("RETURN toString([1, 2])"), refused("RETURN toString([1, 2.5])"), refused("RETURN toString(['a', 'b'])"),
            refused("RETURN toString([1.0E20, 0.001])"), refused("RETURN toString([date('2024-01-02')])"),
            refused("RETURN toString([[1], ['a']])"), refused("RETURN toString([[1], [2]])"), refused("RETURN toString([{a: 1}, {b: 2}])"),
            // collect() of a property, a node or a value of one kind, bound by a WITH or not, DISTINCT or not.
            refused("MATCH (p:Person) WITH p ORDER BY p.name RETURN toString(collect(p.born))"),
            refused("MATCH (p:Person) WITH collect(p.born) AS c RETURN toString(c)"),
            refused("MATCH (p:Person) WITH collect(p.name) AS c RETURN toString(c)"),
            refused("MATCH (p:Person) RETURN toString(collect(DISTINCT p.born))"),
            refused("MATCH (p:Person) RETURN toString(collect(p))"),
            refused("UNWIND [1964, 1967] AS b WITH collect(b) AS c RETURN toString(c)"), refused("UNWIND [1, 2] AS b RETURN toString(collect(b))"),
            // A function that gives a list of one kind, and a comprehension.
            refused("MATCH (p:Person {name: 'Keanu'}) RETURN toString(keys(p))"), refused("MATCH (p:Person {name: 'Keanu'}) RETURN toString(labels(p))"),
            refused("RETURN toString(range(1, 3))"), refused("RETURN toString(split('a,b', ','))"), refused("RETURN toString([x IN [1, 2] | x])"),
            // Bound by a WITH or unwound, held in a write's rows past it.
            refused("WITH [1, 2] AS l RETURN toString(l)"), refused("UNWIND [[1], [2]] AS x RETURN toString(x)"),
            refused("WITH [1, 2] AS l CREATE (n) RETURN toString(l)"),
            // Of items of many kinds, empty, or with a null, a property or a parameter among them, which is of any kind.
            taken("RETURN toString([1, 'a'])", "[1, a]"), taken("RETURN toString([])", "[]"),
            taken("RETURN toString([null, null])", "[null, null]"), taken("RETURN toString([1, null])", "[1, null]"),
            taken("RETURN toString(\$l)", parameters = mapOf("l" to listOf(1, 2))), taken("RETURN toString(\$l)", parameters = mapOf("l" to listOf(1, "a"))),
            taken("WITH \$m AS m RETURN toString(m.l)", parameters = mapOf("m" to mapOf("l" to listOf(1, 2)))),
            taken("WITH {l: [1, [2, 'x'], {k: 1}]} AS m RETURN toString(m.l)"),
            taken("MATCH (p:Person {name: 'Keanu'}) RETURN toString([p.born, p.born])"),
            taken("MATCH (p:Person {name: 'Keanu'}) RETURN toString([p.name, p.born, p.born / 2.0, p.nope])"),
            taken("MATCH (p:Person {name: 'Keanu'}) RETURN toString([p {}, p.born])"),
            taken("MATCH (p:Person {name: 'Keanu'}) WITH p, 'K' AS s RETURN toString([s, CASE WHEN p.born > 1960 THEN 'old' ELSE 'new' END, p.born])"),
            taken("MATCH (p:Person {name: 'Keanu'}) RETURN toString(CASE WHEN p.born > 2000 THEN [1, 'a'] END)"),
            taken("WITH [1, 'a'] AS l RETURN toString(l)"), taken("WITH [1, 'a'] AS l WITH l RETURN toString(l)"),
            taken("UNWIND [1, 'a'] AS x RETURN toString(x)"), taken("WITH 'K' AS s, 1.5 AS f RETURN toString([s, f, true])"),
            // A UNION whose queries make it a list of one kind and one of any items makes it of any items.
            taken("CALL { RETURN [1, 2] AS l UNION RETURN [1, 'a'] AS l } RETURN toString(l)"),
            // An item unwound from a list of lists of two kinds, a comprehension over a parameter, tail(), a slice and reverse() of
            // a list of any items, two lists of two kinds joined, coalesce() of lists of two kinds, and items of two kinds.
            taken("UNWIND [[1], ['a']] AS x RETURN toString(x)"), taken("RETURN toString([x IN \$l | x])", parameters = mapOf("l" to listOf(1, 2))),
            taken("RETURN toString(tail([1, 'a', 2]))"), taken("RETURN toString([1, 'a', 2][0..2])"), taken("RETURN toString(reverse([1, 'a']))"),
            taken("RETURN toString([1] + ['a'])"), taken("RETURN toString(coalesce([1, 'a'], [2]))"),
            // Two lists of one kind compared are a truth value, no list: only + of them is a list (listItems).
            taken("RETURN toString([1, 2] = [1, 2])"),
            taken("RETURN toString([true, 1])", "[true, 1]"), taken("RETURN toString([[1], 1])", "[[1], 1]"), taken("RETURN toString([{a: 1}, 1])", "[{a: 1}, 1]"),
            // A UNION each of whose queries makes it a list of one kind, of one kind or of two, as Neo4j 2026.10.1 refuses it.
            refused("CALL { RETURN [1, 2] AS l UNION RETURN [1.5] AS l } RETURN toString(l)"),
            refused("CALL { RETURN [1, 2] AS l UNION RETURN ['a'] AS l } RETURN toString(l)"),
            // Maps, nodes and relationships are of one kind; nodes(), relationships(), a variable-length relationship and a
            // pattern comprehension are lists of one kind, as collect() is.
            refused("MATCH (p:Person)-[r:KNOWS]->() RETURN toString([p, r])"), refused("MATCH (p:Person) RETURN toString([p, {a: 1}])"),
            refused("MATCH (p:Person) RETURN toString([p {}, p {.name}])"),
            refused("MATCH path = (:Person)-[:KNOWS]->() RETURN toString(nodes(path))"),
            refused("MATCH path = (:Person)-[:KNOWS]->() RETURN toString(relationships(path))"),
            refused("MATCH (:Person)-[r:KNOWS*]->() RETURN toString(r)"),
            // Not captured: tail() of such a variable keeps its kind, read off the variable bound to them (listItems).
            refused("MATCH (:Person)-[r:KNOWS*]->() RETURN toString(tail(r))"),
            // As captured, past a WITH that limits the rows.
            refused("MATCH (p:Person {name: 'Keanu'})-[r]->(m) WITH p, r LIMIT 1 RETURN toString([p, r])"),
            refused("MATCH path = (p:Person)-[:ACTED_IN]->() WITH path LIMIT 1 RETURN toString(nodes(path))"),
            refused("MATCH path = (p:Person)-[:ACTED_IN]->() WITH path LIMIT 1 RETURN toString(relationships(path))"),
            refused("MATCH (p:Person)-[r*1..2]->() WITH r LIMIT 1 RETURN toString(r)"),
            refused("MATCH (p:Person) RETURN toString([(p)-[:ACTED_IN]->(m) | m.title])"),
            refused("MATCH (p:Person) RETURN toString(collect([p.born, 'x']))"),
            // A list of lists of one kind, one a WITH binds, a CASE of texts among texts, floats alone, a comprehension of numbers.
            refused("MATCH (p:Person) RETURN toString([keys(p), keys(p)])"), refused("MATCH (p:Person) WITH keys(p) AS k RETURN toString(k)"),
            refused("MATCH (p:Person) RETURN toString([CASE WHEN p.born > 1960 THEN 'a' ELSE 'b' END, 'c'])"),
            refused("RETURN toString([1.5, 2.5])"), refused("RETURN toString([x IN [1, 2] | x + 1])"),
            // Truth values alone are of one kind too (itemOf).
            refused("RETURN toString([true, false])"),
            // A comprehension with a WHERE and no projection keeps its list's kind, as one with its variable as the projection does.
            refused("RETURN toString([x IN [1, 2] WHERE x > 1])"),
            // One with its variable as the projection keeps the kind of a list a function gives, which its items' own kind can't name.
            refused("RETURN toString([x IN range(1, 3) | x])"),
            // tail(), a slice and reverse() keep their list's kind, and two lists of one kind joined by + or given to coalesce() are of it.
            refused("RETURN toString(tail([1, 2]))"), refused("RETURN toString([1, 2][0..1])"), refused("RETURN toString(reverse([1, 2]))"),
            refused("RETURN toString([1] + [2])"), refused("RETURN toString(coalesce([1, 2], [3]))"),
            // head(), last() and an item [i] of a list of lists of one kind are a list of it, and so is a CASE each of whose values,
            // its ELSE too, is a list of one kind.
            refused("RETURN toString(head([[1], [2]]))"), refused("RETURN toString(last([[1], [2]]))"), refused("RETURN toString([[1], [2]][0])"),
            // Not captured: so is one of tail(), reverse() or a slice of such a list, which keep its kind (innerItems).
            refused("RETURN toString(tail([[1], [2]])[0])"), refused("RETURN toString(head(reverse([[1], [2]])))"),
            refused("RETURN toString([[1], [2]][0..2][0])"),
            refused("RETURN toString(CASE WHEN true THEN [1, 2] ELSE [3] END)"),
            // A CASE one of whose values is a list of any items, or with no ELSE, which may be null, and coalesce() with a null.
            taken("RETURN toString(CASE WHEN true THEN [1, 2] ELSE [1, 'a'] END)"), taken("RETURN toString(CASE WHEN true THEN [1, 2] END)"),
            taken("RETURN toString(coalesce(null, [1, 2]))"),
            // Not captured: Neo4j probably takes these, as it takes [1, null]. The compiler refuses them, as listItems trusts the
            // kind of the value compiled, temporal values of one kind (Json.items) or nodes (Entities), before it reads the null item.
            refused("RETURN toString([date('2024-01-02'), null])"), refused("MATCH (n) RETURN toString([n, null])"),
            refused("MATCH (n) WITH [n, null] AS l RETURN toString(l)"),
            // Not captured: Neo4j probably takes collect() of a value of any kind, a parameter or an item unwound from a list of
            // items of many kinds, as it takes [x IN \$l | x]. The compiler refuses collect() of any value it leaves open (Items.ONE).
            ToStringList("RETURN toString(collect(\$p))", refused = true, parameters = mapOf("p" to 1)), refused("UNWIND [1, 'a'] AS x RETURN toString(collect(x))"),
            // Not captured: Neo4j probably takes collect() of two properties joined by +, as it takes [1] + ['a']. The compiler
            // refuses it, as it takes Items.ONE of each to be the same kind.
            refused("MATCH (p:Person) RETURN toString(collect(p.born) + collect(p.name))"),
        )
    }

    @Test
    fun `a value read of a map or a list, a list bare, and a map set as properties, are no map written as a property`() {
        // drivine4j#561: each stored by Neo4j 2026.10.1, as captured; refusals.yaml's "Map or list of lists written as a property"
        // pins what it refuses. A map given as a parameter compiles, and fails as its row is written (#820, UnstorableGivenWriteTest).
        listOf(PostgresCypherCompiler("g"), OracleCypherCompiler("g"), SqliteCypherCompiler("g")).forEach { compiler ->
            listOf(
                "MATCH (n) WITH n, {a: 1} AS m SET n.p = keys(m)",
                "MATCH (n) WITH n, {a: 1} AS m SET n.p = [m.a, m.a]",
                "MATCH (n) WITH n, [1, 2] AS l SET n.p = l",
                "MATCH (n) WITH n, [1, 2] AS l SET n.p = [x IN l | x]",
                "MATCH (n) SET n.p = CASE WHEN n.x > 1 THEN 1 ELSE 2 END",
                "MATCH (n) SET n.p = [date('2024-01-02'), date('2024-01-03')]",
                "MATCH (n) WITH n, {a: 1} AS m SET n += m",
                "MATCH (n) WITH n, {a: 1} AS m SET n = m",
                "MATCH (n) UNWIND [1, 2] AS m SET n.p = [m]",
                "MATCH (n) WITH n, {a: 1} AS m FOREACH (m IN [1] | SET n.p = m)",
                "MATCH (n) SET n.p = \$m",
            ).forEach { cypher ->
                runCatching { compiler.compile(cypher, mapOf("m" to mapOf("a" to 1))) }.exceptionOrNull()?.let { throw AssertionError("${compiler::class.simpleName}: $cypher: ${it.message}", it) }
            }
        }
    }
}
