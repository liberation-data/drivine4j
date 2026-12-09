package org.drivine.cypher

import org.junit.jupiter.api.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * A statement that writes fails where only the row tells that a value is of a kind Neo4j fails it for, before it writes
 * anything, and fails nothing for a row its other conditions leave out, whichever is written first (drivine-cypher-spec#493).
 * writes.yaml pins these on each store; this runs them on SQLite in memory, through the procedure a write compiles to, and
 * reads back what each left.
 */
class WriteOfKindTest {
    private val seed = "CREATE (:T {k: 1, s: 'a', l: ['x', 'y'], f: 1.5, d: date('2024-01-01'), b: true, k0: false, i: 1, z: 'kept'})-[:R {w: 1}]->(:E {v: 1})"
    private val left = "MATCH (n:T)-[r:R]->(m:E) RETURN [n.k, n.s, n.z, r.w, m.v, m.z]"
    private val kept = """[[1,"a","kept",1,1,null]]"""

    /** [cypher] run over the node [seed] makes, given [parameters]: what it gives, and what it left. */
    private fun written(cypher: String, parameters: Map<String, Any?> = emptyMap()): Pair<String, String> = SqliteStore().use { store ->
        store.run(seed)
        store.run(cypher, parameters) to store.run(left).replace(" ", "")
    }

    @Test
    fun `a value of another kind that only the row tells fails a write, which leaves the data as it was`() {
        for ((cypher, parameters) in listOf(
            "MATCH (n:T) WHERE (NOT n.k) IS NULL DETACH DELETE n" to emptyMap(),
            "MATCH (n:T) SET n.z = (NOT n.s)" to emptyMap(),
            "MATCH (n:T) SET n.z = CASE WHEN n.k THEN 'y' ELSE 'n' END" to emptyMap(),
            "MATCH (n:T) WHERE coalesce(n.k XOR true, true) DETACH DELETE n" to emptyMap(),
            "MATCH (n:T) WHERE (NOT n.d) IS NULL DETACH DELETE n" to emptyMap(),
            "MATCH (n:T) WITH n WHERE (NOT n.s) IS NULL DETACH DELETE n" to emptyMap(),
            "MATCH (n:T) SET n.z = n.k[0]" to emptyMap(),
            "MATCH (n:T) WHERE NOT (n.k[0] = 9) DETACH DELETE n" to emptyMap(),
            "MATCH (n:T) SET n.z = (n.l[n.f] = 'q')" to emptyMap(),
            "UNWIND \$rows AS row MATCH (n:T) SET n.z = n.l[row.key]" to mapOf("rows" to listOf(mapOf("key" to 1.7))),
            // A float is no integer, though it is whole, as Neo4j reads an index of a list.
            "UNWIND \$rows AS row MATCH (n:T) SET n.z = n.l[row.key]" to mapOf("rows" to listOf(mapOf("key" to 1.0))),
            "MATCH (n:T) MERGE (m:E {id: coalesce(n.k[0], 'x')})" to emptyMap(),
            "MATCH (n:T) OPTIONAL MATCH (n)-[r:R]->(m) WHERE n.k[0] IS NULL DELETE r" to emptyMap(),
            "MATCH (n:T) WHERE EXISTS { (n)-[:R]->(m) WHERE n.k[0] IS NULL } DETACH DELETE n" to emptyMap(),
            "MATCH (n:T) WHERE COUNT { (n)-[:R]->(m) WHERE n.k[0] = 1 } = 0 DETACH DELETE n" to emptyMap(),
            "MATCH (n:T) CALL { WITH n RETURN n.k[0] AS v } WITH n, v WHERE v IS NULL DETACH DELETE n" to emptyMap(),
            "MATCH (n:T) WITH n ORDER BY n.k[0] LIMIT 1 DETACH DELETE n" to emptyMap(),
            "MATCH (n:T) FOREACH (i IN CASE WHEN n.k[0] IS NULL THEN [1] ELSE [] END | DETACH DELETE n)" to emptyMap(),
            "MATCH (n:T) SET n.s = 'changed' WITH n SET n.z = n.k[0]" to emptyMap(),
            "MATCH (n:T) WHERE NOT ('x' IN n) DETACH DELETE n" to emptyMap(),
            "MATCH (n:T) WHERE NOT ('x' IN properties(n)) DETACH DELETE n" to emptyMap(),
            "MATCH (n:T) SET n.z = (any(x IN properties(n) WHERE x = 'q'))" to emptyMap(),
            "MATCH (n:T) WHERE NOT (size([x IN properties(n) WHERE x = 'q']) = 1) DETACH DELETE n" to emptyMap(),
            "MATCH (n:T) WHERE none(x IN \$m WHERE x = 'x') DETACH DELETE n" to mapOf("m" to mapOf("a" to 1)),
            "MATCH (n:T) SET n.z = [x IN \$m | x]" to mapOf("m" to mapOf("a" to 1)),
            "WITH \$l AS l MATCH (n:T) SET n.z = l['a']" to mapOf("l" to listOf(1, 2)),
            "WITH \$s AS s MATCH (n:T) SET n.z = s[0]" to mapOf("s" to "abc"),
            "UNWIND [duration('P2DT3S'), 1] AS d WITH d LIMIT 1 MATCH (n:T) SET n.z = d['v']" to emptyMap(),
            "UNWIND [duration('P2DT3S'), 1] AS d WITH d LIMIT 1 UNWIND ['days'] AS k MATCH (n:T) SET n.z = d[k]" to emptyMap(),
            // A key written with a dot, as one in brackets (#484): of a value the row tells is no map, and a temporal value's layout.
            "UNWIND [duration('P2DT3S'), 1] AS d WITH d LIMIT 1 MATCH (n:T) SET n.z = d.v" to emptyMap(),
            "UNWIND [1, {a: 1}] AS x WITH x LIMIT 1 MATCH (n:T) SET n.z = x.a" to emptyMap(),
            "UNWIND \$rows AS r MATCH (n:T) SET n.z = r.a" to mapOf("rows" to listOf(1)),
            "UNWIND \$rows AS r MATCH (n:T) SET n.z = r.m.a" to mapOf("rows" to listOf(mapOf("m" to 1))),
            // A pattern comprehension's WHERE and projection, a shortest path's WHERE and a CALL's query, of their own rows.
            "MATCH (n:T) SET n.z = size([(n)-[:R]->(m) WHERE n.s | m])" to emptyMap(),
            "MATCH (n:T) SET n.z = [(n)-[:R]->(m) | m.v[0]]" to emptyMap(),
            "MATCH (n:T) SET n.y = 1 RETURN [(n)-[:R]->(m) | m.v[0]]" to emptyMap(),
            "MATCH (n:T) OPTIONAL MATCH p = shortestPath((n)-[:R*]->(m)) WHERE n.k[0] IS NULL SET n.z = 1" to emptyMap(),
            "MATCH p = shortestPath((n:T)-[:R*]->(m)) WHERE n.k[0] IS NULL SET n.z = 1" to emptyMap(),
            "MATCH (n:T) CALL { WITH n MATCH (n)-[:R]->(m) WHERE n.s RETURN m } DETACH DELETE n" to emptyMap(),
            "MATCH (n:T) WHERE n.s CALL { WITH n MATCH (n)-[:NONE]->(m) RETURN m } DETACH DELETE n" to emptyMap(),
            // A pattern's properties, of the rows it finds, in an OPTIONAL MATCH, a CALL, an EXISTS { … } and a pattern comprehension.
            "MATCH (n:T) OPTIONAL MATCH (n)-[:R]->(m:E {v: n.l[n.f]}) SET n.z = 1" to emptyMap(),
            "MATCH (n:T) OPTIONAL MATCH (n)-[r:R {w: n.l[n.f]}]->(m) SET n.z = 1" to emptyMap(),
            "MATCH (n:T) CALL { WITH n MATCH (n)-[:R]->(m:E {v: n.l[n.f]}) RETURN m } SET n.z = 1" to emptyMap(),
            "MATCH (n:T) WHERE EXISTS { (n)-[:R]->(:E {v: n.l[n.f]}) } SET n.z = 1" to emptyMap(),
            "MATCH (n:T) SET n.z = [(n)-[:R]->(m:E {v: n.l[n.f]}) | m.v]" to emptyMap(),
            // A walk's properties and a quantified path pattern's conditions fail as they run, as they are reached.
            "MATCH (n:T) OPTIONAL MATCH (n)-[:R*1..2 {w: n.l[n.f]}]->(m) SET n.z = 1" to emptyMap(),
            "MATCH (n:T) OPTIONAL MATCH (n)((a)-[r:R]->(b) WHERE r.w[0] = 1){1,2}(m) SET n.z = 1" to emptyMap(),
            "MATCH (n:T) WHERE EXISTS { (n)((a)-[r:R]->(b) WHERE a.l[a.f] = 1){1,2}(m) } SET n.z = 1" to emptyMap(),
            // Where Neo4j's answer depends on its plan: fails wherever the condition is read.
            "MATCH (n:T) SET n.z = (n.b OR n.s)" to emptyMap(),
            "MATCH (n:T) WHERE n.s OR n.b DETACH DELETE n" to emptyMap(),
            "MATCH (n:T) WHERE NOT (n.k0 AND n.s) DETACH DELETE n" to emptyMap(),
            // A value read in an UNWIND's list, a map projection, a CASE in a WHERE, a CALL in a CALL, an ON CREATE SET, a list
            // comprehension's item, a quantifier read as single(), a sort before a LIMIT, a parameter as a condition, and a RETURN
            // after a write.
            "MATCH (n:T) UNWIND [n.k[0]] AS v SET n.z = v" to emptyMap(),
            "MATCH (n:T) SET n.z = size(keys(n{.k, y: n.l[n.f]}))" to emptyMap(),
            "MATCH (n:T) WHERE CASE WHEN n.s THEN true ELSE false END DETACH DELETE n" to emptyMap(),
            "MATCH (n:T) CALL { WITH n CALL { WITH n RETURN n.k[0] AS v } RETURN v } SET n.z = v" to emptyMap(),
            "MATCH (n:T), (m:E) MERGE (n)-[:S]->(m) ON CREATE SET n.z = n.k[0]" to emptyMap(),
            "MATCH (n:T) SET n.z = [x IN n.l | x[0]]" to emptyMap(),
            "MATCH (n:T) SET n.z = single(x IN n.l WHERE x)" to emptyMap(),
            "MATCH (n:T) WITH n, n.k AS k ORDER BY NOT n.s LIMIT 1 SET n.z = 1" to emptyMap(),
            "UNWIND \$l AS x MATCH (n:T) WHERE x SET n.z = 1" to mapOf("l" to listOf("a")),
            "MATCH (n:T) SET n.z = 1 RETURN NOT n.s" to emptyMap(),
        )) {
            val (gave, left) = written(cypher, parameters)
            assertTrue(gave.startsWith("fails: "), "$cypher: $gave")
            assertEquals(kept, left, cypher)
        }
    }

    @Test
    fun `a condition joined by AND that is false fails no write for another's kind, whichever is written first`() {
        for (cypher in listOf(
            "MATCH (n:T) WHERE n.s AND n.i = 2 DETACH DELETE n",
            "MATCH (n:T) WHERE n.i = 2 AND n.s DETACH DELETE n",
            "MATCH (n:T) WHERE n.k0 AND n.s DETACH DELETE n",
            "MATCH (n:T) WHERE n.s AND n.k0 DETACH DELETE n",
            "MATCH (n:T) WHERE n.i = 2 AND n.k[0] = 1 SET n.z = 'set'",
            "MATCH (n:T) WHERE n.l[n.f] = 1 AND n.i = 2 SET n.z = 'set'",
        )) assertEquals("[]" to kept, written(cypher), cypher)
        SqliteStore().use { store ->
            store.run("CREATE (:T {kind: 'l', k: 0, s: true, z: 'kept'}), (:T {kind: 't', k: 'z', s: 'a', z: 'kept'})")
            for (cypher in listOf(
                "MATCH (n:T) WHERE n.kind IN ['l'] AND [1, 2, 3][n.k] = 1 SET n.z = 'set'",
                "MATCH (n:T) WHERE [1, 2, 3][n.k] = 1 AND n.kind IN ['l'] SET n.z = 'again'",
                "MATCH (n:T) WHERE n.s AND n.kind = 'l' SET n.y = 1",
            )) assertEquals("[]", store.run(cypher), cypher)
            assertEquals("""[["l","again",1],["t","kept",null]]""", store.run("MATCH (n:T) RETURN [n.kind, n.z, n.y] ORDER BY n.kind").replace(" ", ""))
        }
    }

    @Test
    fun `a value of the kind it is read as, or reached by no row, writes as before`() {
        for ((cypher, z) in listOf(
            "MATCH (n:T) SET n.z = (NOT n.b)" to "false",
            "MATCH (n:T) SET n.z = n.l[1]" to "\"y\"",
            "MATCH (n:T) SET n.z = CASE WHEN n.b THEN 'y' ELSE n.k[0] END" to "\"y\"",
            "MATCH (n:T) SET n.z = coalesce(n.s, n.k[0])" to "\"a\"",
            "MATCH (n:T) SET n.z = ('x' IN n.l)" to "true",
            "MATCH (n:T) SET n.z = ('a' IN n.s)" to "true",
            "MATCH (n:T) SET n.z = any(x IN [n.b, n.s] WHERE x)" to "true",
            "MATCH (n:T) SET n.z = all(x IN [n.k0, n.s] WHERE x)" to "false",
            "UNWIND [duration('P2DT3S'), 1] AS d WITH d LIMIT 1 MATCH (n:T) SET n.z = d['days']" to "2",
            "WITH coalesce(null, duration('P2DT3S')) AS d MATCH (n:T) SET n.z = d['days']" to "2",
            "UNWIND [{v: 7}, 1] AS x WITH x LIMIT 1 MATCH (n:T) SET n.z = x['v']" to "7",
            "MATCH (n:T) WITH n, null AS a, null AS b WHERE a IN b DETACH DELETE n" to "\"kept\"",
            // A row of a pattern comprehension, a shortest path or a CALL's query that a condition joined by AND is false for.
            "MATCH (n:T) SET n.z = size([(n)-[:R]->(m) WHERE m.v = 2 AND n.s | m])" to "0",
            "MATCH (n:T) SET n.z = [(n)-[:R]->(m:E {v: 2}) | m.v[0]]" to "[]",
            "MATCH (n:T) OPTIONAL MATCH p = shortestPath((n)-[:R*]->(m)) WHERE m.v = 2 AND n.s SET n.z = 1" to "1",
            "MATCH (n:T) CALL { WITH n MATCH (n)-[:R]->(m) WHERE m.v = 2 AND n.s RETURN m } DETACH DELETE n" to "\"kept\"",
            // A pattern whose properties read a kind only the row tells, which finds nothing for the row.
            "MATCH (n:T) OPTIONAL MATCH (n)-[:NONE]->(m:E {v: n.l[n.f]}) SET n.z = 1" to "1",
            "MATCH (n:T) CALL { WITH n MATCH (n)-[:NONE]->(m:E {v: n.l[n.f]}) RETURN m } SET n.z = 1" to "\"kept\"",
            "MATCH (n:T) WHERE EXISTS { (n)-[:NONE]->(:E {v: n.l[n.f]}) } SET n.z = 1" to "\"kept\"",
            "MATCH (n:T) WHERE (n)-[:NONE]->(:E {v: n.l[n.f]}) SET n.z = 1" to "\"kept\"",
            "MATCH (n:T) SET n.z = size([(n)-[:NONE]->(m:E {v: n.l[n.f]}) | m.v])" to "0",
            // A value only the row tells the kind of is read as a list of it, as Neo4j reads it: a stored date, a map (#459).
            "MATCH (n:T) WHERE any(x IN n.d WHERE x = 'date') DETACH DELETE n" to "\"kept\"",
            "MATCH (n:T) SET n.z = size([x IN n.d | x])" to "1",
            // A list is true where it holds an item, false where it is empty, and a map true, as Neo4j reads them (#445).
            "MATCH (n:T) SET n.z = (NOT n.l)" to "false",
            "UNWIND [[], 1] AS m WITH m LIMIT 1 MATCH (n:T) SET n.z = CASE WHEN m THEN 'y' ELSE 'n' END" to "\"n\"",
            "UNWIND [{a: 1}, 1] AS m WITH m LIMIT 1 MATCH (n:T) SET n.z = CASE WHEN m THEN 'y' ELSE 'n' END" to "\"y\"",
            // A comprehension's item its condition leaves out, a CASE's branch not taken, a quantifier an earlier item decides, and a
            // condition joined by AND that is false for the row.
            "MATCH (n:T) SET n.z = [x IN [1, 2] WHERE x = 3 | n.l[n.f]]" to "[]",
            "MATCH (n:T) SET n.z = CASE WHEN n.b THEN 1 ELSE COUNT { MATCH (m:E) WHERE NOT m.v } END" to "1",
            "MATCH (n:T) SET n.z = none(x IN [n.b, n.s] WHERE x)" to "false",
            "MATCH (n:T) WHERE n.i = 2 AND CASE WHEN n.s THEN true END DETACH DELETE n" to "\"kept\"",
            "UNWIND [1, 2] AS i MATCH (n:T) WHERE i = 3 AND n.s SET n.z = i" to "\"kept\"",
        )) assertEquals("[[1,\"a\",$z,1,1,null]]", written(cypher).second, cypher)
        assertEquals("[[1,\"a\",false,1,1,null]]", written("UNWIND \$rows AS row MATCH (n:T) SET n.z = (1 IN row.m)", mapOf("rows" to listOf(mapOf("m" to mapOf("a" to 1))))).second)
        assertEquals("[[1,\"a\",1,1,1,null]]", written("UNWIND \$rows AS row MATCH (n:T) SET n.z = size([x IN row.m | x])", mapOf("rows" to listOf(mapOf("m" to mapOf("a" to 1))))).second)
    }

    @Test
    fun `a value read as a list where it fails as it runs is named by its kind`() {
        // A reduce()'s step reads its accumulator, so a kind in it fails as it runs, by its own message.
        assertTrue(written("MATCH (n:T) SET n.z = reduce(a = false, x IN [1] | a OR 'x' IN n)").first.contains("as in Neo4j, not a node"))
        assertTrue(written("MATCH (n:T) SET n.z = reduce(a = false, x IN [1] | a OR 'x' IN properties(n))").first.contains("as in Neo4j, not a map"))
        // A key of a value that is no map, by its kind, not the key's.
        written("MATCH (n:T) SET n.z = reduce(a = 0, x IN [1] | a + n.k.a)").first.let { assertTrue(it.contains("as in Neo4j, not a key of a number") && "not by a text" !in it, it) }
        // Each kind as Cypher names it: a list, a text, a temporal value; an index by the kinds of both what it reads and the index.
        for ((cypher, named) in listOf(
            "MATCH (n:T) SET n.z = reduce(a = 0, x IN [1] | a + n.l.x)" to "not a key of a list",
            "MATCH (n:T) SET n.z = reduce(a = false, x IN [1] | a OR n.d)" to "not a temporal value",
            "MATCH (n:T) SET n.z = reduce(a = false, x IN [1] | a OR n.s)" to "not a text",
            "MATCH (n:T) SET n.z = reduce(a = 0, x IN [1] | a + n.k[0])" to "not a number by a number",
            "MATCH (n:T) SET n.z = reduce(a = 0, x IN [1] | a + n.l[n.f])" to "not a list by a number with a fraction",
            "WITH 1.0 AS f MATCH (n:T) SET n.z = reduce(a = 0, x IN [1] | a + n.l[f])" to "not a list by a number with a fraction",
        )) written(cypher).first.let { assertTrue(it.contains("as in Neo4j, $named)"), "$cypher: $it") }
    }

    @Test
    fun `a quantifier over nodes reads them in turn, so one before that decides it keeps a later one's kind from failing a write`() {
        SqliteStore().use { store ->
            store.run("CREATE (:A {o: 1, b: true}), (:A {o: 2, b: 'x'}), (:T {z: 'kept'})")
            assertEquals("[]", store.run("MATCH (a:A) WITH a ORDER BY a.o WITH collect(a) AS ns MATCH (n:T) SET n.z = any(x IN ns WHERE x.b)"))
            assertEquals("[true]", store.run("MATCH (n:T) RETURN n.z"))
            val gave = store.run("MATCH (a:A) WITH a ORDER BY a.o DESC WITH collect(a) AS ns MATCH (n:T) SET n.z = any(x IN ns WHERE x.b)")
            assertTrue(gave.startsWith("fails: "), gave)
            assertEquals("[true]", store.run("MATCH (n:T) RETURN n.z"))
        }
    }

    @Test
    fun `a key written with a dot of a map or a temporal field the row tells is written`() {
        for ((cypher, parameters, z) in listOf(
            Triple("UNWIND [duration('P2DT3S'), 1] AS d WITH d LIMIT 1 MATCH (n:T) SET n.z = d.days", emptyMap<String, Any?>(), "2"),
            Triple("UNWIND [{v: 7}, 1] AS x WITH x LIMIT 1 MATCH (n:T) SET n.z = x.v", emptyMap(), "7"),
            Triple("UNWIND \$rows AS r MATCH (n:T) SET n.z = r.m.a", mapOf("rows" to listOf(mapOf("m" to mapOf("a" to 3)))), "3"),
            Triple("UNWIND \$rows AS r MATCH (n:T) SET n.z = r.a", mapOf("rows" to listOf(null)), "null"),
        )) assertEquals("[[1,\"a\",$z,1,1,null]]", written(cypher, parameters).second, cypher)
    }

    @Test
    fun `a key of each row a bulk write is given, all maps, is read with no test of its kind`() {
        val compiler = org.drivine.cypher.sql.SqliteCypherCompiler("g", null)
        val rows = mapOf("rows" to listOf(mapOf("n" to 1, "d" to mapOf("v" to "a")), mapOf("n" to 2, "d" to mapOf("v" to "b"))))
        val sql = compiler.compile("UNWIND \$rows AS r CREATE (:T {m: r.n, v: r.d.v})", rows).sql
        assertTrue("which only the row tells" !in sql, sql)
        // So is one read after a write has carried the row on.
        val merged = compiler.compile("UNWIND \$rows AS r MERGE (n:T {id: r.n}) SET n.v = r.d.v", rows).sql
        assertTrue("which only the row tells" !in merged, merged)
        // A row of another kind among them is tested.
        val mixed = compiler.compile("UNWIND \$rows AS r CREATE (:T {m: r.n})", mapOf("rows" to listOf(mapOf("n" to 1), 2))).sql
        assertTrue("which only the row tells" in mixed, mixed)
        // A key of a map a parameter gives needs none either; of a value in it that is no map, it is tested.
        val given = compiler.compile("MATCH (n:T) SET n.p = \$m.a, n.q = \$m.b.c", mapOf("m" to mapOf("a" to 1, "b" to mapOf("c" to 2)))).sql
        assertTrue("which only the row tells" !in given, given)
        val notMap = compiler.compile("MATCH (n:T) SET n.q = \$m.b.c", mapOf("m" to mapOf("b" to 1))).sql
        assertTrue("which only the row tells" in notMap, notMap)
    }

    @Test
    fun `a condition of another kind before a vector search that finds nothing fails a write`() {
        val index = org.drivine.schema.VectorIndexSpec("Chunk", "embedding", 3, org.drivine.schema.SimilarityFunction.COSINE, name = "chunk_cos")
        SqliteStore(listOf(index)).use { store ->
            store.run(seed)
            val search = "CALL db.index.vector.queryNodes('chunk_cos', 1, [1.0, 0.0, 0.0]) YIELD node"
            assertEquals("[]", store.run("MATCH (n:T) WHERE n.b $search SET n.z = 1"))
            val gave = store.run("MATCH (n:T) WHERE n.s $search SET n.z = 1")
            assertTrue(gave.contains("which only the row tells"), gave)
            assertEquals(kept, store.run(left).replace(" ", ""))
        }
    }

    @Test
    fun `arithmetic or date() of a value the row tells is of a kind they take none of fails a write, gathered or as it runs`() {
        // Null in a statement that only reads (drivine-cypher-spec#455), as ArithmeticOfOpenKindTest and TemporalOfMapTest have it;
        // a write fails before it writes, by the test gathered of the row, or by name as it runs where nothing gathers it (#493).
        for (cypher in listOf(
            "MATCH (n:T) SET n.z = n.b + 1", "MATCH (n:T) SET n.z = 2 * n.b", "MATCH (n:T) SET n.z = date(n.l)", "MATCH (n:T) SET n.z = date(n.k)",
            "MATCH (n:T) SET n.z = n.d - 1", "MATCH (n:T) SET n.z = n.d + n.d", "MATCH (n:T) SET n.z = n.d * n.k", "MATCH (n:T) SET n.z = n.k / n.d",
            // A number read beside a temporal value read, whose kind no tag names, so a test of a duration's tag is null there.
            "MATCH (n:T) SET n.z = n.d - n.k", "MATCH (n:T) SET n.z = n.d + n.k", "MATCH (n:T) SET n.z = n.k + n.d",
        )) {
            val (gave, left) = written(cypher)
            assertTrue(gave.startsWith("fails: "), "$cypher: $gave")
            assertEquals(kept, left, cypher)
        }
        for ((cypher, named) in listOf(
            "MATCH (n:T) SET n.z = reduce(a = 0, x IN [1] | n.b + 1)" to "Arithmetic of a truth value and a number fails",
            "MATCH (n:T) SET n.z = reduce(a = 0, x IN [1] | date(n.l))" to "date() of a list",
            "MATCH (n:T) SET n.z = reduce(a = 0, x IN [1] | n.d - 1)" to org.drivine.cypher.sql.TemporalArithmeticFunction.UNDEFINED,
        )) {
            val (gave, left) = written(cypher)
            assertTrue(gave.contains(named), "$cypher: $gave")
            assertEquals(kept, left, cypher)
        }
    }

    @Test
    fun `arithmetic of a temporal value the row tells that Cypher works out, or of one beside null, writes as before`() {
        SqliteStore().use { store ->
            store.run("CREATE (:T {d: date('2024-01-31'), p: duration('P1D'), k: 2, b: true})")
            for ((cypher, z) in listOf(
                "MATCH (n:T) SET n.z = toString(n.d + n.p)" to "\"2024-02-01\"",
                "MATCH (n:T) SET n.z = toString(n.p + n.d)" to "\"2024-02-01\"",
                "MATCH (n:T) SET n.z = toString(n.d - n.p)" to "\"2024-01-30\"",
                "MATCH (n:T) SET n.z = toString(n.p + n.p)" to "\"P2D\"",
                "MATCH (n:T) SET n.z = toString(n.p - n.p)" to "\"PT0S\"",
                "MATCH (n:T) SET n.z = toString(n.p * n.k)" to "\"P2D\"",
                "MATCH (n:T) SET n.z = toString(n.k * n.p)" to "\"P2D\"",
                "MATCH (n:T) SET n.z = toString(n.p / n.k)" to "\"PT12H\"",
                // Beside null each is null, as in Neo4j, gathered or reached as it runs.
                "MATCH (n:T) SET n.z = n.d - n.missing" to "null",
                "MATCH (n:T) SET n.z = n.missing * n.p" to "null",
                "MATCH (n:T) SET n.z = n.p / n.missing" to "null",
                "MATCH (n:T) SET n.z = reduce(a = 0, x IN [1] | n.d - n.missing)" to "null",
                "MATCH (n:T) SET n.z = n.b + toInteger(n.missing)" to "null",
                "UNWIND [null] AS x MATCH (n:T) SET n.z = n.p * x" to "null",
                "UNWIND [null] AS x MATCH (n:T) SET n.z = x * n.p" to "null",
                "UNWIND [null] AS x MATCH (n:T) SET n.z = n.p / x" to "null",
                "UNWIND [null] AS x MATCH (n:T) SET n.z = n.d - x" to "null",
                "UNWIND [null] AS x MATCH (n:T) SET n.z = x + n.d" to "null",
            )) {
                assertEquals("[]", store.run(cypher), cypher)
                assertEquals("[$z]", store.run("MATCH (n:T) RETURN n.z").replace(" ", ""), cypher)
            }
        }
    }

    @Test
    fun `arithmetic or date() of a value of a kind they take none of, reached by no row, writes as before`() {
        // A row a condition joined by AND leaves out, a CASE's branch not taken, a coalesce() an earlier argument decides, a
        // comprehension's item its condition leaves out, a quantifier an earlier item decides, an OPTIONAL MATCH that finds nothing.
        for ((cypher, z) in listOf(
            "MATCH (n:T) WHERE n.s = 'q' AND n.b + 1 > 2 SET n.z = 1" to "\"kept\"",
            "MATCH (n:T) WHERE n.s = 'q' AND date(n.l) IS NULL SET n.z = 1" to "\"kept\"",
            "MATCH (n:T) WHERE n.s = 'q' AND n.d - 1 IS NULL SET n.z = 1" to "\"kept\"",
            "MATCH (n:T) SET n.z = CASE WHEN n.s = 'q' THEN n.b + 1 ELSE 2 END" to "2",
            "MATCH (n:T) SET n.z = CASE WHEN n.s = 'q' THEN date(n.l) ELSE 2 END" to "2",
            "MATCH (n:T) SET n.z = CASE WHEN n.s = 'q' THEN n.d - 1 ELSE 2 END" to "2",
            "MATCH (n:T) SET n.z = coalesce(n.s, n.b + 1)" to "\"a\"",
            "MATCH (n:T) SET n.z = coalesce(n.s, date(n.k))" to "\"a\"",
            "MATCH (n:T) SET n.z = coalesce(n.s, n.d * n.k)" to "\"a\"",
            "MATCH (n:T) SET n.z = [x IN [1, 2] WHERE x = 3 | n.b + x]" to "[]",
            "MATCH (n:T) SET n.z = [x IN [1, 2] WHERE x = 3 | date(n.l)]" to "[]",
            "MATCH (n:T) SET n.z = any(x IN [1, n.b] WHERE x + 1 = 2)" to "true",
            "MATCH (n:T) SET n.z = any(x IN [n.d, n.l] WHERE date(x) IS NOT NULL)" to "true",
            "MATCH (n:T) OPTIONAL MATCH (n)-[:NONE]->(m) SET n.z = coalesce(m.b + 1, date(m.l), m.d - 1, 3)" to "3",
        )) assertEquals("[[1,\"a\",$z,1,1,null]]", written(cypher).second, cypher)
    }

    @Test
    fun `a read of another kind that only the row tells is still null`() {
        SqliteStore().use { store ->
            store.run(seed)
            assertEquals("[null]", store.run("MATCH (n:T) RETURN NOT n.k"))
            assertEquals("[null]", store.run("MATCH (n:T) RETURN n.k[0]"))
        }
    }

    @Test
    fun `an aggregate of arithmetic or date() in a CALL of a statement that writes is worked out, or fails as it is reached`() {
        // A test of a kind gathered where the compiler only looks at what an aggregate binds was guarded outside the CALL's query,
        // over a column that is none there (#455; an index of an imported list failed so before it).
        val write = "CREATE (x:CyCallWrite {v: 1}) WITH x UNWIND range(1, 2) AS o "
        SqliteStore().use { store ->
            listOf(false, true).forEach { typed ->
                assertEquals(
                    "[[1,5,[1,1],2], [2,7,[1,1],2]]",
                    store.run("${write}CALL { WITH o, x UNWIND range(1, 2) AS i RETURN sum(i + o) AS s, collect(x.v) AS xs, count(o) AS n } RETURN o, s, xs, n ORDER BY o", typed = typed),
                )
                // An order of the CALL's rows by arithmetic over its aggregates, which the compiler looks at the same way.
                assertEquals(
                    "[[1,2], [2,2]]",
                    store.run("${write}CALL { WITH o, x UNWIND range(1, 2) AS i RETURN count(*) AS c ORDER BY c + sum(x.v + i) } RETURN o, c ORDER BY o", typed = typed),
                )
            }
            assertEquals("[[1,1], [2,2]]", store.run("CREATE (x:CyCallWrite {v: 1}) WITH x UNWIND [[1], [2]] AS o CALL { WITH o, x UNWIND [0, 0] AS i RETURN collect(o[i]) AS s } RETURN s"))
            assertEquals("[[1,[\"2024-01-01\"]]]", store.run("CREATE (x:CyCallWrite {v: 1}) WITH x UNWIND [1] AS o CALL { WITH o UNWIND ['2024-01-01'] AS t RETURN collect(toString(date(t))) AS ds } RETURN o, ds"))
        }
        listOf(
            "MATCH (n:T) CALL { WITH n UNWIND [1, 2] AS i RETURN sum(n.b + i) AS s } SET n.z = s",
            "MATCH (n:T) CALL { WITH n UNWIND [1, 2] AS i RETURN collect(date(n.l)) AS s } SET n.z = size(s)",
            "MATCH (n:T) CALL { WITH n UNWIND [1, 2] AS i RETURN collect(n.d - i) AS s } SET n.z = size(s)",
            "MATCH (n:T) CALL { WITH n UNWIND [1, 2] AS i RETURN count(*) AS c ORDER BY c + sum(n.b + i) } SET n.z = c",
        ).forEach { cypher ->
            val (given, left) = written(cypher)
            assertContains(given, "fails:", message = cypher)
            assertEquals(kept, left, cypher)
        }
    }
}
