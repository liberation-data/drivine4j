package org.drivine.cypher

import org.drivine.DrivineException
import org.drivine.connection.DatabaseType
import org.drivine.cypher.spec.CypherSpec
import org.drivine.connection.Neo4jConnectionProvider
import org.drivine.manager.NonTransactionalPersistenceManager
import org.drivine.manager.PersistenceManager
import org.drivine.mapper.SubtypeRegistry
import org.drivine.oracle.OracleTestDatabase
import org.drivine.oracle.OracleTests
import org.drivine.postgres.PostgresTestDatabase
import org.drivine.postgres.PostgresTests
import org.drivine.query.CypherStatement
import org.drivine.query.QuerySpecification
import org.drivine.query.grammar.CypherDialect
import org.drivine.sqlite.SqliteTestDatabase
import org.drivine.test.SharedNeo4j
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestFactory
import org.junit.jupiter.api.assertThrows
import org.testcontainers.containers.Neo4jContainer
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * A Cypher statement written for a graph engine runs on a SQL store, compiled to its SQL, and gives the
 * same rows: the statements of the spec's `cypher/queries.yaml` are run on Neo4j, Postgres, Oracle and SQLite over
 * its graph, and give the rows it says.
 */
abstract class CypherQueryContract {

    abstract val pm: PersistenceManager

    /** Writes the graph a Cypher `CREATE` describes. */
    abstract fun seed(cypher: String)

    /** Removes the graph the tests wrote. */
    abstract fun clear()

    /** Whether the statement under test is compiled to SQL: what only compiling refuses is asked of it alone. */
    open val compiles: Boolean = false

    private fun query(cypher: String, parameters: Map<String, Any?> = emptyMap()): List<Any?> =
        pm.query(QuerySpecification.withStatement(CypherStatement(cypher.trimIndent())).bind(parameters))

    /** Rows as a multiset, a null row included, to compare those of a statement that gives no order. */
    private fun unordered(rows: List<Any?>) = rows.groupingBy { it }.eachCount()

    @TestFactory
    fun spec() = CypherSpec.load("queries.yaml").let { spec ->
        spec.tests(CypherSpec.storeOf(pm.type), before = { clear(); seed(requireNotNull(spec.graph)) }) { step -> query(step.cypher, step.parameters) }
    }

    @Test
    fun `collect(DISTINCT) beside grouping keys, other aggregates, an order, a page and a variable outside its aggregates`() {
        // Not in the spec yet: aggregatesFirst's grouping WITH, and the projection over it.
        clear()
        seed(requireNotNull(CypherSpec.load("queries.yaml").graph))
        assertEquals(
            listOf(listOf("Carrie", 4L)),
            query("MATCH (p:Person)-[:ACTED_IN]->(m) RETURN p.name, count(*) + size(collect(DISTINCT m.title)) ORDER BY count(*) DESC, p.name SKIP 1 LIMIT 1"),
        )
        assertEquals(
            listOf(listOf("Carrie", 2L), listOf("Keanu", 3L)),
            query("MATCH (p:Person)-[:ACTED_IN]->(m) WITH p, collect(DISTINCT m) AS ms WHERE size(ms) > 1 RETURN p.name, size(ms) ORDER BY p.name"),
        )
        assertEquals(
            listOf(listOf("Carrie", 1969L), listOf("Keanu", 1967L), listOf("Laurence", 1962L)),
            query("MATCH (p:Person)-[:ACTED_IN]->(m) WITH p, size(collect(DISTINCT m.title)) + p.born AS x RETURN p.name, x ORDER BY p.name"),
        )
    }

    @Test
    fun `an id compared with a float, a text, null, a list or an item keeps the rows Cypher keeps, under NOT and OR too`() {
        // Not in the spec yet: a node's id is the store's own. A SQL store tests the key beside the comparison, where the
        // row must pass it, so it reads the row by its primary key (drivine4j#575); the rows are the comparison's.
        clear()
        seed(requireNotNull(CypherSpec.load("queries.yaml").graph))
        val ids = query("MATCH (p:Person) RETURN [p.name, id(p)]").associate { row -> (row as List<*>).let { it[0] as String to (it[1] as Number).toLong() } }
        val (keanu, carrie, laurence) = listOf("Keanu", "Carrie", "Laurence").map(ids::getValue)
        val role = query("MATCH (:Person {name: 'Laurence'})-[r:ACTED_IN]->() RETURN id(r)").single().let { (it as Number).toLong() }
        val mixed = listOf(keanu.toDouble(), "x", null, carrie, listOf(laurence), mapOf("id" to laurence), laurence + 0.5)
        val names = "RETURN p.name ORDER BY p.name"
        fun rows(cypher: String, vararg parameters: Pair<String, Any?>) = query(cypher, mapOf(*parameters))
        assertEquals(listOf("Keanu"), rows("MATCH (p:Person) WHERE id(p) = \$id $names", "id" to keanu.toDouble()))
        assertEquals(listOf("Keanu"), rows("MATCH (p:Person) WHERE \$id = id(p) AND p.born > 0 $names", "id" to keanu))
        listOf(keanu.toString(), null, listOf(keanu), keanu + 0.5).forEach { id ->
            assertEquals(emptyList(), rows("MATCH (p:Person) WHERE id(p) = \$id $names", "id" to id), "id(p) = $id")
        }
        assertEquals(listOf("Carrie", "Keanu"), rows("MATCH (p:Person) WHERE id(p) IN \$ids $names", "ids" to mixed))
        assertEquals(listOf("Carrie", "Keanu"), rows("MATCH (p:Person) WHERE id(p) IN [\$a, null, 'x', \$b] $names", "a" to keanu.toDouble(), "b" to carrie))
        assertEquals(listOf("Carrie", "Keanu"), rows("UNWIND \$ids AS i MATCH (p:Person) WHERE id(p) = i $names", "ids" to mixed))
        assertEquals(listOf("Carrie", "Hugo", "Laurence"), rows("MATCH (p:Person) WHERE NOT id(p) = \$id $names", "id" to keanu.toDouble()))
        // Null for every other person, as the list holds a null: NOT keeps none.
        assertEquals(emptyList(), rows("MATCH (p:Person) WHERE NOT id(p) IN \$ids $names", "ids" to mixed))
        assertEquals(listOf("Hugo", "Laurence"), rows("MATCH (p:Person) WHERE NOT id(p) IN \$ids $names", "ids" to listOf(keanu, carrie, "x")))
        assertEquals(listOf("Carrie", "Keanu"), rows("MATCH (p:Person) WHERE id(p) = \$id OR p.name = 'Carrie' $names", "id" to keanu))
        assertEquals(listOf("Carrie", "Keanu"), rows("MATCH (p:Person) WHERE id(p) = \$id OR id(p) IN \$ids $names", "id" to "x", "ids" to mixed))
        // Neo4j 2026.11 numbers relationships from 2^60, past where a float holds every whole number: there the id as a
        // float is the whole number nearest it, which another relationship, or none, may have.
        val roleAsFloat = role.toDouble()
        val titles = rows("MATCH (:Person)-[r:ACTED_IN]->(m) RETURN [id(r), m.title]")
            .map { row -> (row as List<*>).let { (it[0] as Number).toLong() to it[1] as String } }
        assertTrue(role to "The Matrix" in titles, "the role's own relationship is among $titles")
        assertEquals(
            titles.filter { (id, _) -> id == roleAsFloat.toLong() }.map { it.second },
            rows("MATCH (p:Person)-[r:ACTED_IN]->(m) WHERE id(r) = \$id RETURN m.title", "id" to roleAsFloat),
        )
        assertEquals(
            listOf("Johnny Mnemonic", "The Matrix", "The Matrix Reloaded"),
            rows("MATCH (p:Person)-[:ACTED_IN]->(m) WHERE id(p) = \$id RETURN m.title ORDER BY m.title", "id" to keanu),
        )
        assertEquals(listOf("Carrie"), rows("MATCH (p:Person {name: 'Keanu'})-[:KNOWS]->(q) MATCH (c:Person) WHERE id(c) = id(q) RETURN c.name"))
        assertEquals(listOf("Carrie"), rows("MATCH (p:Person {name: 'Keanu'})-[:KNOWS]->(q) MATCH (c:Person) WHERE id(q) = id(c) RETURN c.name"))
        assertEquals(listOf("The Matrix"), rows("MATCH (:Person)-[r:ACTED_IN]->() MATCH (p:Person)-[s:ACTED_IN]->(m) WHERE id(r) = \$id AND id(s) = id(r) RETURN m.title", "id" to role))
        // Written in the statement, as a whole number, a float or one with an exponent.
        listOf("$keanu", "$keanu.0", "${keanu}e0", "${keanu * 10}e-1").forEach { id ->
            assertEquals(listOf("Keanu"), rows("MATCH (p:Person) WHERE id(p) = $id $names"), "id(p) = $id")
        }
        assertEquals(listOf("Carrie", "Keanu"), rows("MATCH (p:Person) WHERE id(p) IN [${keanu}e0, $carrie, 'x'] $names"))
        // As a value, the comparison is Cypher's: true, false or null.
        assertEquals(
            listOf(listOf("Carrie", false, true), listOf("Hugo", false, null), listOf("Keanu", true, true), listOf("Laurence", false, null)),
            rows("MATCH (p:Person) RETURN [p.name, id(p) = \$id, id(p) IN \$ids] ORDER BY p.name", "id" to keanu.toDouble(), "ids" to mixed),
        )
    }

    @Test
    fun `an id compared where a WHERE nests, or with a value worked out, keeps the rows Cypher keeps`() {
        // Not in the spec yet: beside drivine4j#575's test of the key, the comparison is still the one that keeps a row.
        clear()
        seed(requireNotNull(CypherSpec.load("queries.yaml").graph))
        val keanu = query("MATCH (p:Person {name: 'Keanu'}) RETURN id(p)").single().let { (it as Number).toLong() }
        val withNull = listOf(keanu, null)
        val names = "RETURN p.name ORDER BY p.name"
        fun rows(cypher: String, vararg parameters: Pair<String, Any?>) = query(cypher, mapOf(*parameters))
        // OPTIONAL MATCH keeps the row, with a null, where the key is no node's.
        assertEquals(
            listOf(listOf("Carrie", "Keanu"), listOf("Hugo", "Keanu"), listOf("Keanu", null), listOf("Laurence", "Keanu")),
            rows("MATCH (p:Person) OPTIONAL MATCH (q:Person) WHERE id(q) = \$id AND q.name <> p.name RETURN [p.name, q.name] ORDER BY p.name", "id" to keanu),
        )
        assertEquals(listOf("Keanu"), rows("MATCH (a:Person {name: 'Keanu'}) MATCH (p:Person) WHERE id(p) = id(a) + 0 $names"))
        assertEquals(listOf("Keanu"), rows("WITH \$id AS x MATCH (p:Person) WHERE id(p) = toInteger(x) $names", "id" to keanu.toString()))
        assertEquals(listOf(1L), rows("MATCH (p:Person) WITH min(id(p)) AS lo MATCH (q:Person) WHERE id(q) = lo RETURN count(q)"))
        assertEquals(listOf("Keanu"), rows("MATCH (p:Person) WITH p, count(*) AS c WHERE id(p) = \$id AND c = 1 $names", "id" to keanu))
        // A list predicate's WHERE is read as a value: none() is null, and keeps no row, where the comparison is null.
        assertEquals(emptyList(), rows("MATCH (p:Person) WHERE none(x IN \$ids WHERE id(p) = x) $names", "ids" to withNull))
        assertEquals(listOf("Keanu"), rows("MATCH (p:Person) WHERE any(x IN \$ids WHERE id(p) = x) $names", "ids" to withNull))
        assertEquals(listOf(0L, 1L, 0L, 0L), rows("MATCH (p:Person) RETURN size([x IN \$ids WHERE id(p) = x]) ORDER BY p.name DESC", "ids" to withNull))
        assertEquals(
            listOf("Carrie", "Hugo", "Laurence"),
            rows("MATCH (p:Person) WHERE NOT EXISTS { MATCH (q:Person) WHERE id(q) = id(p) AND id(q) IN \$ids } $names", "ids" to listOf(keanu)),
        )
        assertEquals(listOf("Hugo", "Keanu"), rows("MATCH (p:Person) WHERE CASE WHEN id(p) IN \$ids THEN true ELSE p.name = 'Hugo' END $names", "ids" to withNull))
        // A subquery of the row's own on the other side, alone or in the list: Keanu's count is 1, and 0 is no node's id.
        val knowsCarrie = "COUNT { (p)-[:KNOWS]->(:Person {name: 'Carrie'}) } * \$id"
        assertEquals(listOf("Keanu"), rows("MATCH (p:Person) WHERE id(p) = $knowsCarrie $names", "id" to keanu))
        assertEquals(listOf("Keanu"), rows("MATCH (p:Person) WHERE id(p) IN [$knowsCarrie, null] $names", "id" to keanu))
        assertEquals(listOf("Keanu"), rows("MATCH (p:Person) WHERE id(p) IN [$knowsCarrie, 'x'] $names", "id" to keanu))
        // Each row once, however often the list holds its id.
        assertEquals(listOf("Keanu"), rows("MATCH (p:Person) WHERE id(p) IN [\$a, \$a, \$a] $names", "a" to keanu))
        assertEquals(listOf("Keanu"), rows("MATCH (p:Person) WHERE id(p) IN \$ids $names", "ids" to listOf(keanu, keanu, keanu.toDouble())))
        listOf(-1L, -(keanu + 1).toDouble(), Long.MAX_VALUE, 1e30, true).forEach { id ->
            assertEquals(emptyList(), rows("MATCH (p:Person) WHERE id(p) = \$id $names", "id" to id), "id(p) = $id")
            assertEquals(emptyList(), rows("MATCH (p:Person) WHERE id(p) IN \$ids $names", "ids" to listOf(id)), "id(p) IN [$id]")
        }
    }

    @Test
    fun `an id compared across a relationship of either direction keeps the rows Cypher keeps, one from a node to itself once`() {
        // Not in the spec yet: drivine4j#575's test of the key beside an id read from #570's relationships both ways round.
        clear()
        seed(
            "CREATE (a:CyUn {k: 1}), (b:CyUn {k: 2}), (c:CyUn {k: 3}), " +
                "(a)-[:CY_UN {i: 1}]->(b), (b)-[:CY_UN {i: 2}]->(a), (a)-[:CY_UN {i: 3}]->(a), (b)-[:CY_UN {i: 4}]->(c)",
        )
        val node = query("MATCH (n:CyUn) RETURN [n.k, id(n)]").associate { row -> (row as List<*>).let { (it[0] as Number).toLong() to (it[1] as Number).toLong() } }
        val edge = query("MATCH ()-[r:CY_UN]->() RETURN [r.i, id(r)]").associate { row -> (row as List<*>).let { (it[0] as Number).toLong() to (it[1] as Number).toLong() } }
        fun rows(cypher: String, vararg parameters: Pair<String, Any?>) = query(cypher, mapOf(*parameters))
        val step = "MATCH (n:CyUn)-[r:CY_UN]-(m)"
        assertEquals(listOf(listOf(1L, 2L), listOf(2L, 2L), listOf(3L, 1L)), rows("$step WHERE id(n) = \$id RETURN [r.i, m.k] ORDER BY r.i", "id" to node.getValue(1).toDouble()))
        assertEquals(listOf(listOf(4L, 2L)), rows("$step WHERE id(m) IN \$ids RETURN [r.i, n.k]", "ids" to listOf(node.getValue(3), "x", null)))
        assertEquals(listOf(listOf(1L, 2L), listOf(2L, 1L)), rows("$step WHERE id(r) = \$id RETURN [n.k, m.k] ORDER BY n.k", "id" to edge.getValue(1)))
        assertEquals(listOf(listOf(1L, 1L)), rows("$step WHERE id(r) = \$id RETURN [n.k, m.k]", "id" to edge.getValue(3)))
        assertEquals(listOf(3L), rows("$step WHERE id(n) = id(m) RETURN r.i"))
        assertEquals(listOf(3L), rows("$step WHERE id(m) = id(n) AND id(n) = \$id RETURN r.i", "id" to node.getValue(1)))
        assertEquals(
            listOf(listOf(1L, 1L), listOf(2L, 1L), listOf(4L, 3L)),
            rows("MATCH (:CyUn {k: 2})-[r:CY_UN]-(m) MATCH (x:CyUn) WHERE id(x) = id(m) RETURN [r.i, x.k] ORDER BY r.i"),
        )
        assertEquals(listOf(4L), rows("MATCH (:CyUn)-[r:CY_UN]-() MATCH ()-[s:CY_UN]-() WHERE id(r) = \$id AND id(s) = id(r) RETURN count(*)", "id" to edge.getValue(1)))
        assertEquals(listOf(1L, 1L, 2L), rows("MATCH (n:CyUn)-[:CY_UN*1..2]-(m) WHERE id(n) = \$id RETURN m.k ORDER BY m.k", "id" to node.getValue(3)))
    }

    @Test
    fun `a node with a label compared to one matched before it, other than by =, keeps the rows Cypher keeps`() {
        // Not in the spec yet: the forms beside "A node equal to one matched before it" that compare the two nodes' keys too,
        // through the store's comparison of two keys, which on Oracle keeps the later node's join (drivine4j#576).
        clear()
        seed(requireNotNull(CypherSpec.load("queries.yaml").graph))
        val q = "MATCH (p {name: 'Keanu'})-[:KNOWS]->(q)"
        assertEquals(listOf("Hugo", "Keanu", "Laurence"), query("$q MATCH (c:Person) WHERE c <> q RETURN c.name ORDER BY c.name"))
        for (test in listOf("NOT c <> q", "c IN [q]", "[c] = [q]", "{x: c} = {x: q}", "CASE c WHEN q THEN true ELSE false END")) {
            assertEquals(listOf("Carrie"), query("$q MATCH (c:Person) WHERE $test RETURN c.name"), test)
        }
        assertEquals(listOf("Carrie"), query("$q OPTIONAL MATCH (c:Person) WHERE c = q RETURN c.name"))
        assertEquals(listOf("Carrie"), query("$q WHERE EXISTS { MATCH (c:Person) WHERE c = q } RETURN q.name"))
        assertEquals(listOf(1L), query("$q RETURN COUNT { MATCH (c:Person) WHERE c = q }"))
    }

    @Test
    fun `a node with a label set equal to a node found before it keeps the rows Cypher keeps, in each form`() {
        // Not in the spec yet: on Oracle the later node's labels are tested by their text, for it to be read by its key (drivine4j#578).
        clear()
        seed("CREATE (a:CyKey:CyOther {k: 1}), (b:CyKey:CyOther {k: 2}), (c:CyKey {k: 3}), (d:CyOther {k: 4}), (d)-[:CY_KEY]->(a), (d)-[:CY_KEY]->(c)")
        fun count(statement: String) = query(statement).single().let { (it as Number).toLong() }
        val m = "MATCH (a:CyKey) MATCH (b:CyKey)"
        for (test in listOf("a = b", "b = a", "id(b) = id(a)", "id(a) = id(b)", "a = b AND b.k > 0")) {
            assertEquals(3L, count("$m WHERE $test RETURN count(*)"), test)
        }
        assertEquals(3L, count("MATCH (a:CyKey), (b:CyKey) WHERE a = b RETURN count(*)"))
        assertEquals(listOf(1L), query("MATCH (a:CyKey) WHERE a.k = 1 MATCH (b:CyKey) WHERE a = b RETURN b.k"))
        assertEquals(listOf(1L), query("MATCH (a:CyKey {k: 1}) MATCH (b:CyKey) WHERE a = b RETURN b.k"))
        assertEquals(2L, count("$m WHERE a = b AND b.k > 1 RETURN count(*)"))
        // A label the other node doesn't carry, one of two, and two.
        assertEquals(2L, count("MATCH (a:CyKey) MATCH (b:CyOther) WHERE a = b RETURN count(*)"))
        assertEquals(2L, count("MATCH (a:CyKey) MATCH (b:CyKey:CyOther) WHERE b = a RETURN count(*)"))
        assertEquals(2L, count("MATCH (a:CyKey:CyOther) MATCH (b:CyKey:CyOther) WHERE a = b RETURN count(*)"))
        assertEquals(0L, count("MATCH (a:CyKey) MATCH (b:CyNone) WHERE a = b RETURN count(*)"))
        assertEquals(2L, count("MATCH (x)-[:CY_KEY]->(a) MATCH (b:CyKey) WHERE a = b RETURN count(*)"))
        assertEquals(1L, count("MATCH (x)-[:CY_KEY]->(a) MATCH (b:CyOther) WHERE a = b RETURN count(*)"))
        // The other node found by its properties or its id alone, before or after the node with the label.
        assertEquals(listOf(1L), query("MATCH (a {k: 1}) MATCH (b:CyKey) WHERE a = b RETURN b.k"))
        assertEquals(0L, count("MATCH (b:CyOther) MATCH (a {k: 3}) WHERE a = b RETURN count(*)"))
        assertEquals(listOf(4L), query("MATCH (b:CyOther) MATCH (a {k: 4}) WHERE b = a RETURN b.k"))
        val id = { k: Int -> query("MATCH (n {k: $k}) RETURN id(n)").single() }
        assertEquals(listOf(1L), query("MATCH (a) WHERE id(a) = \$id MATCH (b:CyKey) WHERE a = b RETURN b.k", mapOf("id" to id(1))))
        assertEquals(emptyList(), query("MATCH (a) WHERE id(a) = \$id MATCH (b:CyKey) WHERE a = b RETURN b.k", mapOf("id" to id(4))))
        assertEquals(listOf(1L), query("MATCH (a), (b:CyKey) WHERE id(a) IN \$ids AND id(b) = id(a) RETURN b.k", mapOf("ids" to listOf(id(1), id(4)))))
        assertEquals(
            listOf(listOf(1L, listOf(4L)), listOf(2L, emptyList<Long>()), listOf(3L, listOf(4L))),
            query("MATCH (a:CyKey) RETURN [a.k, [(x)-[:CY_KEY]->(b:CyKey) WHERE b = a | x.k]] ORDER BY a.k"),
        )
        assertEquals(
            listOf(listOf(1L, 1L), listOf(2L, 2L), listOf(3L, null)),
            query("MATCH (a:CyKey) OPTIONAL MATCH (b:CyOther) WHERE a = b RETURN [a.k, b.k] ORDER BY a.k"),
        )
        assertEquals(2L, count("MATCH (a:CyKey) WHERE EXISTS { MATCH (b:CyOther) WHERE a = b } RETURN count(*)"))
        assertEquals(
            listOf(listOf(1L, 1L), listOf(2L, 1L), listOf(3L, 0L)),
            query("MATCH (a:CyKey) RETURN a.k AS k, COUNT { MATCH (b:CyOther) WHERE b = a } AS c ORDER BY k"),
        )
        // Under NOT, beside an OR, or to a node found by nothing else: the test stands as it was.
        assertEquals(6L, count("$m WHERE NOT a = b RETURN count(*)"))
        assertEquals(5L, count("$m WHERE a = b OR b.k = 1 RETURN count(*)"))
        assertEquals(3L, count("MATCH (a) MATCH (b:CyKey) WHERE a = b RETURN count(*)"))
    }

    @Test
    fun `an empty map of properties in a pattern matches as the pattern without it`() {
        // Not in the spec yet: {} is met by every node and relationship, so the SQL stores compile it as no properties (drivine4j#583).
        clear()
        seed("CREATE (a:CyEm {k: 1})-[:CY_EM {w: 1}]->(b:CyEm {k: 2})-[:CY_EM]->(c {k: 3})")
        for ((empty, without) in listOf(
            "MATCH (a {}) RETURN a.k ORDER BY a.k" to "MATCH (a) RETURN a.k ORDER BY a.k",
            "MATCH (a:CyEm {}) RETURN a.k ORDER BY a.k" to "MATCH (a:CyEm) RETURN a.k ORDER BY a.k",
            "MATCH (a)-[r:CY_EM {}]->(b {}) RETURN [a.k, b.k] ORDER BY a.k" to "MATCH (a)-[r:CY_EM]->(b) RETURN [a.k, b.k] ORDER BY a.k",
            "MATCH (a {k: 1})-[:CY_EM*1..2 {}]->(b) RETURN b.k ORDER BY b.k" to "MATCH (a {k: 1})-[:CY_EM*1..2]->(b) RETURN b.k ORDER BY b.k",
            "MATCH (a {k: 1})-[:CY_EM*1..2]->(b {}) RETURN b.k ORDER BY b.k" to "MATCH (a {k: 1})-[:CY_EM*1..2]->(b) RETURN b.k ORDER BY b.k",
            "MATCH (a {k: 1}) ((x {})-[:CY_EM {}]->(y)){1,2} (b) RETURN b.k ORDER BY b.k" to
                "MATCH (a {k: 1}) ((x)-[:CY_EM]->(y)){1,2} (b) RETURN b.k ORDER BY b.k",
            "MATCH (a:CyEm) WHERE EXISTS { (a)-[:CY_EM {}]->({}) } RETURN a.k ORDER BY a.k" to
                "MATCH (a:CyEm) WHERE EXISTS { (a)-[:CY_EM]->() } RETURN a.k ORDER BY a.k",
        )) {
            val rows = query(without)
            assertTrue(rows.isNotEmpty(), without)
            assertEquals(rows, query(empty), empty)
        }
        // Written, {} sets nothing and MERGE finds what is there.
        query("MERGE (n:CyEm {}) RETURN count(n)")
        assertEquals(listOf(2L), query("MATCH (n:CyEm) RETURN count(n)"))
        query("CREATE (:CyEmNew {})")
        assertEquals(listOf(emptyList<String>()), query("MATCH (n:CyEmNew) RETURN keys(n)"))
    }

    @Test
    fun `a node OPTIONAL MATCH finds none, compared to a node, is null, as a value and as a test`() {
        // Beside "A node equal to one matched before it": Oracle's key comparison, both ways round, is null where either key is (drivine4j#576).
        clear()
        seed(requireNotNull(CypherSpec.load("queries.yaml").graph))
        val q = "MATCH (q:Person {name: 'Carrie'}) OPTIONAL MATCH (x:Nope)"
        assertEquals(
            listOf(listOf(null, null, null, null, null, null, true, true)),
            query("$q RETURN [x = q, q = x, x <> q, NOT x = q, x = x, x IN [q], (x = q) IS NULL, coalesce(x = q, true)]"),
        )
        assertEquals(emptyList(), query("$q WITH q, x WHERE x = q OR NOT x = q RETURN q.name"))
        assertEquals(listOf("Carrie"), query("$q WITH q, x WHERE (x = q) IS NULL RETURN q.name"))
        assertEquals(listOf(listOf(4L, 12L)), query("MATCH (a:Person), (b:Person) RETURN [count(CASE WHEN a = b THEN 1 END), count(CASE WHEN NOT a = b THEN 1 END)]"))
    }

    @Test
    fun `collect(DISTINCT) in a DISTINCT projection ordered by a key's property or an aggregate no item is`() {
        // Not in the spec yet: the projection over aggregatesFirst's grouping WITH orders by what that WITH holds.
        clear()
        seed(requireNotNull(CypherSpec.load("queries.yaml").graph))
        assertEquals(
            listOf(listOf("Carrie", 2L), listOf("Keanu", 3L), listOf("Laurence", 1L)),
            query("MATCH (p:Person)-[:ACTED_IN]->(m) WITH DISTINCT p, size(collect(DISTINCT m.title)) AS n ORDER BY p.born DESC RETURN p.name, n"),
        )
        assertEquals(
            listOf(listOf("Laurence", 1L), listOf("Carrie", 2L), listOf("Keanu", 3L)),
            query("MATCH (p:Person)-[:ACTED_IN]->(m) RETURN DISTINCT p.name, size(collect(DISTINCT m.title)) ORDER BY count(*)"),
        )
        assertEquals(
            listOf(listOf("Carrie", 2L), listOf("Laurence", 1L), listOf("Keanu", 3L)),
            query(
                "MATCH (p:Person)-[:ACTED_IN]->(m) WITH p.name AS name, m.title AS t " +
                    "RETURN name AS nm, size(collect(DISTINCT t)) ORDER BY any(x IN collect(DISTINCT t) WHERE x STARTS WITH 'J' AND name = 'Keanu'), nm"
            ),
        )
    }

    @Test
    fun `collect(DISTINCT) beside an item named after a variable another item is, ordered by that name`() {
        // Not in the spec yet: in an order term, an item's name is that item, not the variable it shadows.
        clear()
        seed(requireNotNull(CypherSpec.load("queries.yaml").graph))
        assertEquals(
            listOf(listOf("Carrie", 2L), listOf("Keanu", 3L), listOf("Laurence", 1L)),
            query("MATCH (p:Person)-[:ACTED_IN]->(m) RETURN p AS person, p.name AS p, size(collect(DISTINCT m.title)) ORDER BY toLower(p)")
                .map { (it as List<*>).drop(1) },
        )
    }

    @Test
    fun `an item of the relationships collect gathers is read in the projection that gathers them`() {
        // Not in the spec yet: Oracle reads no aggregate from a subquery, so the item is read from what collect gathered.
        clear()
        seed(requireNotNull(CypherSpec.load("queries.yaml").graph))
        assertEquals(
            listOf(listOf("Carrie", "Trinity"), listOf("Laurence", "Morpheus")),
            query("MATCH (p:Person)-[r:ACTED_IN]->() WHERE p.name <> 'Keanu' RETURN p.name, collect(r)[0].role ORDER BY p.name"),
        )
        assertEquals(
            listOf(listOf(4L, "Morpheus", "Trinity")),
            query(
                "MATCH (:Person {name: 'Laurence'})-[r:ACTED_IN]->() MATCH (:Person {name: 'Carrie'})-[s:ACTED_IN]->() " +
                    "RETURN size(collect(r) + collect(s)), (collect(r) + collect(s))[0].role, (collect(r) + collect(s))[-1].role"
            ),
        )
        assertEquals(
            listOf(listOf(true, true)),
            query("MATCH (:Person {name: 'Laurence'})-[r:ACTED_IN]->() WITH collect(r) AS rs RETURN rs[9] IS NULL, rs[-9] IS NULL"),
        )
    }

    @Test
    fun `collect(DISTINCT) under a comprehension, a quantifier or a reduce that names a grouping key in its body`() {
        // Not in the spec yet: aggregatesFirst's grouping WITH keeps each variable such a body names, outside the aggregate.
        clear()
        seed(requireNotNull(CypherSpec.load("queries.yaml").graph))
        assertEquals(
            listOf(listOf("Carrie", 2L, false, 12L), listOf("Keanu", 3L, false, 15L), listOf("Laurence", 1L, false, 8L)),
            query(
                "MATCH (p:Person)-[:ACTED_IN]->(m) WITH p.name AS name, m.title AS t " +
                    "RETURN name, size([x IN collect(DISTINCT t) WHERE x <> name]), any(x IN collect(DISTINCT t) WHERE x = name), " +
                    "reduce(n = 0, x IN collect(DISTINCT t) | n + size(name)) ORDER BY name"
            ),
        )
    }

    @Test
    fun `collect(DISTINCT) beside a pattern or a subquery that names a grouping key`() {
        // Not in the spec yet: aggregatesFirst's grouping WITH keeps each variable a pattern or a subquery names, outside the aggregate.
        clear()
        seed(requireNotNull(CypherSpec.load("queries.yaml").graph))
        assertEquals(
            listOf(listOf("Carrie", 2L, 2L, false), listOf("Keanu", 4L, 4L, true), listOf("Laurence", 2L, 2L, true)),
            query(
                "MATCH (p:Person)-[:ACTED_IN]->(m) WITH p, size(collect(DISTINCT m.title)) + COUNT { (p)-[:KNOWS]->() } AS x, " +
                    "size([(p)-[:KNOWS]->(f) | f.name] + collect(DISTINCT m.title)) AS y, " +
                    "size(collect(DISTINCT m.title)) > 2 OR EXISTS { (p)-[:KNOWS]->(:Person {name: 'Keanu'}) } AS z " +
                    "RETURN p.name, x, y, z ORDER BY p.name"
            ),
        )
    }

    @Test
    fun `collect(DISTINCT) of dates keeps each once, as dates`() {
        // Not in the spec yet: what aggregatesFirst keeps of a collection is still of the kind collect gathered.
        val dates = "UNWIND [date('2020-01-01'), date('2020-01-01'), date('2021-05-01')] AS d"
        assertEquals(listOf(listOf(2020L, 2021L)), query("$dates WITH collect(DISTINCT d) AS ds RETURN [x IN ds | x.year]"))
        assertEquals(listOf(5L), query("$dates RETURN collect(DISTINCT d)[1].month"))
    }

    @Test
    fun `a map or a list that holds a relationship is equal to one whose numbers are written otherwise or whose keys come in another order`() {
        // Not in the spec yet: identities compare as JSON values, not as their text, which SQLite's = compares.
        clear()
        seed(requireNotNull(CypherSpec.load("queries.yaml").graph))
        assertEquals(
            listOf(listOf(true, true, true, true)),
            query("MATCH (:Person {name: 'Keanu'})-[r1:KNOWS]->() RETURN [{x: r1, y: 1} = {x: r1, y: 1.0}, [r1, 1] = [r1, 1.0], {a: 1, x: r1} = {x: r1, a: 1}, {x: r1, y: 1} IN [{x: r1, y: 1.0}]]"),
        )
    }

    @Test
    fun `a list of a few thousand relationships is equal by identity to a map's or a list's`() {
        // Not in the spec yet: their identity is larger than Oracle's = compares (ORA-40180), so Oracle compares it by JSON_EQUAL.
        clear()
        assertEquals(listOf(2500L), query("CREATE (h:Hub) WITH h UNWIND range(1, 2500) AS i CREATE (h)-[:R]->(:Leaf) RETURN count(*)"))
        assertEquals(
            listOf(listOf(true, true, true, 2500L)),
            query("MATCH (:Hub)-[r:R]->() WITH collect(r) AS rs RETURN [[rs][0] = rs, {x: rs}.x = rs, rs IN [rs], size(rs)]"),
        )
    }

    @Test
    fun `collect(DISTINCT) keeps a few thousand lists or maps holding a relationship once each in about a second, not a minute`() {
        // Not in the spec yet: each was compared with every one before it, which took 20 to 40 seconds on Oracle and SQLite.
        clear()
        assertEquals(listOf(5000L), query("CREATE (h:Hub) WITH h UNWIND range(1, 5000) AS i CREATE (h)-[:R]->(:Leaf) RETURN count(*)"))
        val started = System.nanoTime()
        assertEquals(
            listOf(listOf(5000L, 5000L)),
            query("MATCH p = (:Hub)-[r:R]->() RETURN [size(collect(DISTINCT relationships(p))), size(collect(DISTINCT {x: r}))]"),
        )
        val seconds = (System.nanoTime() - started) / 1_000_000_000
        assertTrue(seconds < 15, "$seconds seconds")
    }

    @Test
    fun `an item of a pattern comprehension's relationships is compared by its id`() {
        // Not in the spec yet: a pattern comprehension gathers their properties beside their ids, as collect does, but in a subquery.
        clear()
        seed(requireNotNull(CypherSpec.load("queries.yaml").graph))
        assertEquals(
            listOf(listOf(false, true, true)),
            query(
                "MATCH (a:Person {name: 'Keanu'}) WITH [(a)-[r:ACTED_IN {role: 'Neo'}]->() | r] AS rs, a " +
                    "RETURN [[(a)-[r:ACTED_IN {role: 'Neo'}]->() | r][0] = [(a)-[r:ACTED_IN {role: 'Neo'}]->() | r][1], " +
                    "[(a)-[r:ACTED_IN {role: 'Neo'}]->() | r][1] IN rs, [(a)-[r:ACTED_IN {role: 'Neo'}]->() | r][0].role = 'Neo']"
            ),
        )
    }

    @Test
    fun `a pattern comprehension whose body reads none of its pattern's variables gives an item for each match, on each row`() {
        // Not in the spec yet (#467): its aggregate read only the row's columns, so it was the row query's, which Postgres refused
        // and SQLite worked out over every row, giving one.
        clear()
        seed(requireNotNull(CypherSpec.load("queries.yaml").graph))
        val sizes = listOf(listOf("Carrie", 2L), listOf("Hugo", 0L), listOf("Keanu", 4L), listOf("Laurence", 2L))
        assertEquals(
            listOf(listOf("Carrie", listOf("Carrie", "Carrie")), listOf("Hugo", emptyList<String>()), listOf("Keanu", List(4) { "Keanu" }), listOf("Laurence", listOf("Laurence", "Laurence"))),
            query("MATCH (p:Person) RETURN p.name, [(p)-->() | p.name] ORDER BY p.name"),
        )
        listOf(
            "MATCH (p:Person) RETURN p.name, size([(p)-->(m) | p]) ORDER BY p.name",
            "MATCH (p:Person) WITH p, 7 AS k RETURN p.name, size([(p)-->() | k]) ORDER BY p.name",
            "MATCH (p:Person) RETURN p.name, size([(p)-->(m) | COUNT { (p)-->() }]) ORDER BY p.name",
            "MATCH (p:Person) CALL (p) { RETURN [(p)-->() | p.name] AS names } RETURN p.name, size(names) ORDER BY p.name",
            "MATCH (p:Person) CALL { WITH p RETURN [(p)-->(m) | p.name] AS names } RETURN p.name, size(names) ORDER BY p.name",
            "OPTIONAL MATCH (p:Person) RETURN p.name, size([(p)-->() | p.name]) ORDER BY p.name",
            // Its WHERE may read only the row too.
            "MATCH (p:Person) RETURN p.name, size([(p)-->(m) WHERE p.born > 0 OR p.born IS NULL | p.name]) ORDER BY p.name",
            // A name of the pattern's that the body binds again for its own, and reads only so, is not the pattern's.
            "MATCH (p:Person) RETURN p.name, size([(p)-->(m) | [m IN [p.name] | m]]) ORDER BY p.name",
            "MATCH (p:Person) RETURN p.name, size([(p)-->(m) | reduce(m = '', x IN [1] | m + p.name)]) ORDER BY p.name",
            "MATCH (p:Person) RETURN p.name, size([(p)-->(m) | any(m IN [p.name] WHERE m = 'Keanu')]) ORDER BY p.name",
            // Read in the comprehension's WHERE and its projection both (#519).
            "MATCH (p:Person) RETURN p.name, size([(p)-->(m) | [m IN [p.name] WHERE m <> '' | m]]) ORDER BY p.name",
            "MATCH (p:Person) RETURN p.name, size([(p)-[r]->() | p {.name, n: [r IN [1] | r]}]) ORDER BY p.name",
            "MATCH (p:Person) RETURN p.name, size([(p)-->(m) | [(p)-->() | [m IN [p.name] | m]]]) ORDER BY p.name",
        ).forEach { assertEquals(sizes, query(it), it) }
        // One that reads no row, a parameter, is gathered as it was.
        assertEquals(sizes, query("MATCH (p:Person) RETURN p.name, size([(p)-->() | \$x]) ORDER BY p.name", mapOf("x" to 5)))
        // Read by a relationship of the row, in another comprehension's body, or in a WHERE.
        assertEquals(listOf(listOf("Keanu", listOf("KNOWS", "KNOWS")), listOf("Laurence", List(4) { "KNOWS" })), query("MATCH (p:Person)-[r:KNOWS]->(q) RETURN p.name, [(q)-->() | type(r)] ORDER BY p.name"))
        assertEquals(listOf(listOf("Keanu", 2L), listOf("Laurence", 4L)), query("MATCH (p:Person)-[r:KNOWS]->(q) RETURN p.name, size([(q)-->() | r]) ORDER BY p.name"))
        assertEquals(listOf(listOf("Keanu", 2L), listOf("Laurence", 4L)), query("MATCH (p:Person) UNWIND [(p)-->(m) | [(m)-->() | p.name]] AS l WITH p, l WHERE size(l) > 0 RETURN p.name, size(l) ORDER BY p.name"))
        assertEquals(listOf("Carrie", "Keanu", "Laurence"), query("MATCH (p:Person) WHERE size([(p)-->() | p.name]) > 1 RETURN p.name ORDER BY p.name"))
        // A UUID made for each match, as it was.
        assertEquals(listOf(listOf(8L, 8L)), query("MATCH (p:Person) UNWIND [(p)-->(m) | p.name + randomUUID()] AS u RETURN count(u), count(DISTINCT u)"))
        // In a write, which Postgres refused and SQLite wrote wrong.
        query("MATCH (p:Person) SET p.knows = size([(p)-->() | p.name])")
        assertEquals(sizes, query("MATCH (p:Person) RETURN p.name, p.knows ORDER BY p.name"))
    }

    @Test
    fun `a list comprehension over nodes or relationships that keeps them gives a list of them, compared by id`() {
        // Not in the spec yet: what entityComprehension keeps, with no projection or one of the item, is still a list of nodes or relationships.
        clear()
        seed(requireNotNull(CypherSpec.load("queries.yaml").graph))
        assertEquals(
            listOf(listOf(true, false, 1L, false, listOf("Neo", "Neo"))),
            query(
                "MATCH (:Person {name: 'Keanu'})-[r:ACTED_IN {role: 'Neo'}]->() WITH collect(r) AS rs " +
                    "RETURN [[x IN rs WHERE x <> rs[0]][0] = rs[1], [x IN rs | x][0] = rs[1], size([x IN rs WHERE x = rs[0] | x]), " +
                    "rs[0] IN [x IN rs WHERE x <> rs[0]], [x IN rs | x.role]]"
            ),
        )
        assertEquals(
            listOf(listOf(true, true, listOf("Carrie"))),
            query(
                "MATCH p = (:Person {name: 'Laurence'})-[:KNOWS*2]->(b) " +
                    "RETURN [[n IN nodes(p) WHERE n.name <> 'Laurence'][0] = nodes(p)[1], b IN [n IN nodes(p) | n], [n IN nodes(p) WHERE n = b | n.name]]"
            ),
        )
    }

    @Test
    fun `a path's nodes or relationships added together are a list of them, and of no path, null`() {
        // Not in the spec yet: lists of nodes no collect gathers, added, indexed and iterated by id; over a null list, null.
        clear()
        seed(requireNotNull(CypherSpec.load("queries.yaml").graph))
        assertEquals(
            listOf(listOf(6L, true, false, listOf("Laurence", "Keanu", "Carrie", "Laurence", "Keanu", "Carrie"), true, 4L)),
            query(
                "MATCH p = (:Person {name: 'Laurence'})-[:KNOWS*2]->() " +
                    "RETURN [size(nodes(p) + nodes(p)), (nodes(p) + nodes(p))[3] = nodes(p)[0], (nodes(p) + nodes(p))[3] = nodes(p)[1], " +
                    "[n IN nodes(p) + nodes(p) | n.name], relationships(p)[1] IN relationships(p) + relationships(p), size(relationships(p) + relationships(p))]"
            ),
        )
        assertEquals(
            listOf(listOf(null, null, null)),
            query("OPTIONAL MATCH p = (:Nope)-->() RETURN [[n IN nodes(p) | n.name], [n IN nodes(p) WHERE true], nodes(p)[0]]"),
        )
    }

    @Test
    fun `a path a WITH passes on gives each row its own nodes and relationships`() {
        // On Oracle, each row read the first row's path after the WITH (#537); the spec has these since v0.23.0, on its own graph.
        clear()
        seed("CREATE (a:CyPa {i: 0})-[:CY_PA {i: 0}]->(b:CyPa {i: 1})-[:CY_PA {i: 1}]->(a)")
        val one = "MATCH p = (a:CyPa)-[:CY_PA]->(:CyPa)"
        val two = "MATCH p = (a:CyPa)-[:CY_PA*2]->()"
        val cases = listOf(
            "$one WITH p, a RETURN a.i, [r IN relationships(p) | r.i] ORDER BY a.i" to listOf(listOf(0L, listOf(0L)), listOf(1L, listOf(1L))),
            "$one WITH p, a ORDER BY a.i RETURN relationships(p)[0].i" to listOf(0L, 1L),
            "$one WITH p, a ORDER BY a.i RETURN [x IN nodes(p) | x.i]" to listOf(listOf(0L, 1L), listOf(1L, 0L)),
            "$one WITH p, a ORDER BY a.i RETURN nodes(p)[1].i" to listOf(1L, 0L),
            "$one WITH p, a.i AS i ORDER BY i RETURN [i, [r IN relationships(p) | r.i]]" to listOf(listOf(0L, listOf(0L)), listOf(1L, listOf(1L))),
            "$one WITH p, a ORDER BY a.i RETURN [length(p), size(nodes(p)), last(nodes(p)).i, head(relationships(p)).i]" to
                listOf(listOf(1L, 2L, 1L, 0L), listOf(1L, 2L, 0L, 1L)),
            "$one WITH p, a ORDER BY a.i RETURN any(x IN nodes(p) WHERE x.i = 1 AND x <> a)" to listOf(true, false),
            "$one WITH p, a WHERE relationships(p)[0].i = 1 RETURN a.i" to listOf(1L),
            "$one WITH p, a WITH p, a ORDER BY a.i RETURN [x IN nodes(p) | x.i]" to listOf(listOf(0L, 1L), listOf(1L, 0L)),
            "$one WITH nodes(p) AS ns, relationships(p) AS rs, a ORDER BY a.i RETURN [[x IN ns | x.i], rs[0].i]" to
                listOf(listOf(listOf(0L, 1L), 0L), listOf(listOf(1L, 0L), 1L)),
            "$two WITH p, a ORDER BY a.i RETURN [length(p), [x IN nodes(p) | x.i], [r IN relationships(p) | r.i]]" to
                listOf(listOf(2L, listOf(0L, 1L, 0L), listOf(0L, 1L)), listOf(2L, listOf(1L, 0L, 1L), listOf(1L, 0L))),
            "MATCH p = (:CyPa {i: 0})-[:CY_PA*1..2]->() WITH p ORDER BY length(p) RETURN [length(p), [x IN nodes(p) | x.i]]" to
                listOf(listOf(1L, listOf(0L, 1L)), listOf(2L, listOf(0L, 1L, 0L))),
            "$one WITH p RETURN sum(last(nodes(p)).i * 10 + head(nodes(p)).i)" to listOf(11L),
            "$one WITH p, a, count(*) AS c ORDER BY a.i RETURN [c, [x IN nodes(p) | x.i]]" to listOf(listOf(1L, listOf(0L, 1L)), listOf(1L, listOf(1L, 0L))),
            "$one WITH DISTINCT p, a ORDER BY a.i RETURN relationships(p)[0].i" to listOf(0L, 1L),
            "$one WITH p, a ORDER BY a.i DESC LIMIT 1 RETURN nodes(p)[1].i" to listOf(0L),
            "$one WITH p, a MATCH (a)<-[:CY_PA]-(z) RETURN [z.i, [x IN nodes(p) | x.i]] ORDER BY z.i" to listOf(listOf(0L, listOf(1L, 0L)), listOf(1L, listOf(0L, 1L))),
            "$one WITH * ORDER BY a.i RETURN relationships(p)[0].i" to listOf(0L, 1L),
            "$one WITH p, a UNWIND relationships(p) AS r RETURN [a.i, r.i] ORDER BY a.i" to listOf(listOf(0L, 0L), listOf(1L, 1L)),
            "MATCH (a:CyPa) CALL (a) { MATCH p = (a)-[:CY_PA]->() WITH p RETURN nodes(p)[1].i AS j } RETURN j ORDER BY a.i" to listOf(1L, 0L),
            "MATCH (a:CyPa) OPTIONAL MATCH p = (a)-[:CY_PA {i: 0}]->() WITH p, a ORDER BY a.i RETURN [x IN nodes(p) | x.i]" to listOf(listOf(0L, 1L), null),
            // A variable-length relationship's list is no path, and a path a CALL returns is no WITH's: each row reads its own too.
            "MATCH (a:CyPa)-[rs:CY_PA*2]->() WITH rs, a ORDER BY a.i RETURN [r IN rs | r.i]" to listOf(listOf(0L, 1L), listOf(1L, 0L)),
            "MATCH (a:CyPa) CALL (a) { MATCH p = (a)-[:CY_PA]->() RETURN p } RETURN [x IN nodes(p) | x.i] ORDER BY a.i" to listOf(listOf(0L, 1L), listOf(1L, 0L)),
        )
        cases.forEach { (cypher, rows) -> assertEquals(rows, query(cypher), cypher) }
    }

    @Test
    fun `a relationship of either direction is found each way round, and one from a node to itself once`() {
        // On Postgres and Oracle it reads the relationships both ways round and joins on equalities, where it joined with an OR (#570).
        clear()
        seed(
            "CREATE (a:CyUn {k: 1}), (b:CyUn {k: 2}), (c:CyUn {k: 3}), " +
                "(a)-[:CY_UN {i: 1}]->(b), (b)-[:CY_UN {i: 2}]->(a), (a)-[:CY_UN {i: 3}]->(a), (b)-[:CY_UN {i: 4}]->(c)",
        )
        val cases = listOf(
            "MATCH (n:CyUn)-[r:CY_UN]-(m) RETURN [r.i, n.k, m.k, type(r)] ORDER BY r.i, n.k" to listOf(
                listOf(1L, 1L, 2L, "CY_UN"), listOf(1L, 2L, 1L, "CY_UN"),
                listOf(2L, 1L, 2L, "CY_UN"), listOf(2L, 2L, 1L, "CY_UN"),
                listOf(3L, 1L, 1L, "CY_UN"),
                listOf(4L, 2L, 3L, "CY_UN"), listOf(4L, 3L, 2L, "CY_UN"),
            ),
            "MATCH (:CyUn)-[:CY_UN]-() RETURN count(*)" to listOf(7L),
            "MATCH (a:CyUn {k: 1}), (b:CyUn {k: 2}) MATCH (a)-[r:CY_UN]-(b) RETURN r.i ORDER BY r.i" to listOf(1L, 2L),
            "MATCH (a:CyUn {k: 1})-[r:CY_UN]-(a) RETURN r.i" to listOf(3L),
            // Its stored direction still reads as stored: the one undirected step found, then matched directed.
            "MATCH (:CyUn {k: 3})-[r:CY_UN]-(b) WITH r.i AS i MATCH (s)-[:CY_UN {i: i}]->(e) RETURN [i, s.k, e.k]" to listOf(listOf(4L, 2L, 3L)),
            // A variable-length walk: each step either way, a relationship from a node to itself once.
            "MATCH (n:CyUn {k: 1})-[:CY_UN*1..2]-(m) RETURN m.k ORDER BY m.k" to listOf(1L, 1L, 1L, 2L, 2L, 2L, 2L, 3L, 3L),
            "MATCH (:CyUn)-[:CY_UN*1]-() RETURN count(*)" to listOf(7L),
            "MATCH (a:CyUn {k: 1})-[:CY_UN*1]-(a) RETURN count(*)" to listOf(1L),
            "MATCH p = (:CyUn {k: 3})-[:CY_UN*1..2]-() RETURN [[x IN nodes(p) | x.k], [r IN relationships(p) | r.i]] " +
                "ORDER BY length(p), last(relationships(p)).i" to listOf(
                listOf(listOf(3L, 2L), listOf(4L)),
                listOf(listOf(3L, 2L, 1L), listOf(4L, 1L)),
                listOf(listOf(3L, 2L, 1L), listOf(4L, 2L)),
            ),
            // Walked from its far node, the only one pinned.
            "MATCH (m:CyUn)-[:CY_UN*1]-(:CyUn {k: 3}) RETURN m.k" to listOf(2L),
            // A quantified path pattern's step, of one hop or two, no relationship twice in it.
            "MATCH (:CyUn {k: 1}) ((x)-[:CY_UN]-(y)){1} (m) RETURN m.k ORDER BY m.k" to listOf(1L, 2L, 2L),
            "MATCH (:CyUn {k: 3}) ((x)-[:CY_UN]-(y)-[:CY_UN]-(z)){1} (m) RETURN m.k ORDER BY m.k" to listOf(1L, 1L),
            // In a subquery, a pattern predicate and an OPTIONAL MATCH.
            "MATCH (n:CyUn) RETURN [n.k, COUNT { (n)-[:CY_UN]-() }] ORDER BY n.k" to listOf(listOf(1L, 3L), listOf(2L, 3L), listOf(3L, 1L)),
            "MATCH (n:CyUn) WHERE (n)-[:CY_UN]-(:CyUn {k: 3}) RETURN n.k" to listOf(2L),
            "MATCH (n:CyUn) OPTIONAL MATCH (n)-[:CY_UN {i: 4}]-(m) RETURN [n.k, m.k] ORDER BY n.k" to listOf(listOf(1L, null), listOf(2L, 3L), listOf(3L, 2L)),
        )
        cases.forEach { (cypher, rows) -> assertEquals(rows, query(cypher), cypher) }
    }

    @Test
    fun `a path an OPTIONAL MATCH or a shortest path finds in a lateral query gives each row its own nodes`() {
        // Pinned with #537; the spec has these since v0.23.0, on its own graph.
        clear()
        seed("CREATE (a:CyPa {i: 0})-[:CY_PA {i: 0}]->(b:CyPa {i: 1})-[:CY_PA {i: 1}]->(a)")
        assertEquals(
            listOf(listOf(0L, 1L), listOf(1L, 0L)),
            query("MATCH (a:CyPa) OPTIONAL MATCH p = (a)-[:CY_PA]->() RETURN [x IN nodes(p) | x.i] ORDER BY a.i"),
        )
        assertEquals(
            listOf(listOf(0L, 1L), listOf(1L, 0L)),
            query("MATCH (a:CyPa), (b:CyPa) WHERE a <> b MATCH p = shortestPath((a)-[:CY_PA*]->(b)) RETURN [x IN nodes(p) | x.i] ORDER BY a.i"),
        )
    }

    @Test
    fun `randomUUID gives a new random version 4 UUID each time, in lower case, seldom sharing a long prefix with the one before`() {
        // Oracle's SYS_GUID() gave version 0 values that shared their first 12 characters, a counter changing (#401).
        val uuids = query("UNWIND range(1, 50) AS i RETURN randomUUID()").map { it as String }
        val version4 = Regex("[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}")
        assertEquals(50, uuids.toSet().size, "$uuids")
        uuids.forEach { assertTrue(version4.matches(it), "not a lower-case version 4 UUID: $it") }
        // Two random UUIDs share 5 characters once in about a million; three such pairs in 49, about once in 6e13 runs.
        assertTrue(uuids.zipWithNext().count { (a, b) -> a.commonPrefixWith(b).length > 4 } <= 2, "$uuids share long prefixes")
    }

    @Test
    fun `randomUUID read into a longer expression is made again for each row`() {
        // An Oracle expression for randomUUID() past SHARED_ABOVE is bound in a subquery of its own, which Oracle makes once
        // for the statement, so each row would read the same one: one made of DBMS_RANDOM digits did (#401).
        listOf("randomUUID() + ''", "'id-' + randomUUID()").forEach { expression ->
            val values = query("UNWIND range(1, 100) AS i RETURN $expression").map { it as String }
            assertEquals(100, values.toSet().size, "$expression: $values")
        }
    }

    @Test
    fun `randomUUID inside a larger expression in a read is made again for each row`() {
        // A term holding randomUUID() was bound in a subquery that reads nothing of the row, or a CALL's was joined so, and the
        // store made it once for the statement: each row read the same one (#412). Each statement gives a value for each of
        // 100 rows, and the count of distinct values among them. Not one in an aggregate's argument, which Neo4j refuses.
        fun distinct(rows: List<Any?>) = rows.flatMap { row -> (row as? List<*>)?.map { it.toString() } ?: listOf(row.toString()) }.toSet().size
        val shapes = listOf(
            "left(replace(randomUUID(), '-', ''), 16)",
            "substring(randomUUID(), 0, 16)",
            "toUpper(randomUUID())",
            "[x IN [1] | randomUUID()][0]",
            "CASE WHEN i > 0 THEN randomUUID() END",
            "CASE WHEN true THEN toUpper(randomUUID()) END",
            "{u: randomUUID()}.u",
            "{u: randomUUID()}",
            "coalesce(null, randomUUID()) + toString(i % 2)",
        ).associate { "UNWIND range(1, 100) AS i RETURN $it" to 100 } + mapOf(
            "UNWIND range(1, 100) AS i RETURN [randomUUID(), randomUUID()]" to 200,
            "UNWIND range(1, 100) AS i RETURN [x IN range(1, 3) | toUpper(randomUUID())]" to 300,
            "UNWIND range(1, 100) AS i RETURN reduce(s = '', x IN [1, 2] | s + randomUUID())" to 100,
            "UNWIND range(1, 100) AS i UNWIND [toUpper(randomUUID())] AS u RETURN u" to 100,
            "UNWIND range(1, 100) AS i RETURN toUpper(randomUUID()) AS u ORDER BY u" to 100,
            "UNWIND range(1, 100) AS i CALL { RETURN randomUUID() AS u } RETURN u" to 100,
            "UNWIND range(1, 100) AS i CALL { RETURN toUpper(randomUUID()) + '-' AS u } RETURN u" to 100,
            // However the CALL imports, it reads the UUID made for its row, which it never names (#410).
            "UNWIND range(1, 100) AS i CALL () { RETURN toUpper(randomUUID()) AS u } RETURN u" to 100,
            "UNWIND range(1, 100) AS i CALL (i) { RETURN toString(i) + randomUUID() AS u } RETURN u" to 100,
            "UNWIND range(1, 100) AS i CALL { WITH i RETURN toString(i) + randomUUID() AS u } RETURN u" to 100,
            "UNWIND range(1, 100) AS i CALL { WITH i WITH i AS j RETURN toString(j) + randomUUID() AS u } RETURN u" to 100,
            "UNWIND range(1, 100) AS i CALL { RETURN toUpper(randomUUID()) AS u UNION RETURN 'x' AS u } RETURN u" to 101,
            // A variable quoted as the compiler names its own is the statement's: imported as named, and a UUID made still.
            "UNWIND range(1, 100) AS `#anewi` CALL (`#anewi`) { RETURN toString(`#anewi`) + randomUUID() AS u } RETURN u" to 100,
            // And a CASE that reads one is not taken for a randomUUID() the compiler read beside the row's UUID, so left as it is (#479).
            "UNWIND range(1, 100) AS i WITH i, 1 AS `#anew1` RETURN [x IN [1] | CASE WHEN `#anew1` IS NULL THEN null ELSE randomUUID() END][0]" to 100,
            "UNWIND range(1, 100) AS i WITH i, 1 AS `#anew1` RETURN [x IN range(1, 3) | CASE WHEN `#anew1` IS NULL THEN null ELSE randomUUID() END]" to 300,
            // A CALL that writes makes one for each row it writes, as it did.
            "UNWIND range(1, 100) AS i CALL (i) { CREATE (n:CyUuidCall {id: toUpper(randomUUID())}) RETURN n.id AS u } RETURN u" to 100,
            "UNWIND range(1, 100) AS i WITH i, toUpper(randomUUID()) AS u RETURN u" to 100,
            // Two items written alike are a UUID each, as in Neo4j.
            "UNWIND range(1, 100) AS i RETURN toUpper(randomUUID()) AS a, toUpper(randomUUID()) AS b" to 200,
            "UNWIND range(1, 100) AS i WITH toUpper(randomUUID()) AS a, toUpper(randomUUID()) AS b RETURN a, b" to 200,
        )
        val failed = shapes.mapNotNull { (cypher, expected) ->
            distinct(query(cypher)).takeIf { it != expected }?.let { "$cypher: $it distinct of $expected" }
        }
        // A condition that reads one keeps about half of 1,000 rows, not all of them or none.
        clear()
        seed(requireNotNull(CypherSpec.load("queries.yaml").graph))
        val kept = listOf(
            "UNWIND range(1, 1000) AS i WITH i WHERE left(randomUUID(), 1) < '8' RETURN count(*)",
            "UNWIND range(1, 1000) AS i WITH i WHERE [x IN [1] | left(randomUUID(), 1)][0] < '8' RETURN count(*)",
            "UNWIND range(1, 1000) AS i MATCH (p:Person {name: 'Keanu'}) WHERE left(randomUUID(), 1) < '8' RETURN count(*)",
            // An OPTIONAL MATCH's lateral query read nothing of the row, and Oracle and SQLite worked it out once.
            "UNWIND range(1, 1000) AS i OPTIONAL MATCH (p:Person {name: 'Keanu'}) WHERE randomUUID() < '8' RETURN count(p)",
            "UNWIND range(1, 1000) AS i OPTIONAL MATCH (p:Person {name: 'Keanu'}) WHERE left(randomUUID(), 1) < '8' RETURN count(p)",
            "UNWIND range(1, 1000) AS i OPTIONAL MATCH (p:Person {name: 'Keanu'}) WHERE [x IN [1] | left(randomUUID(), 1)][0] < '8' RETURN count(p)",
            // Made for each of the 4 people a row finds, not once for the row: some of them kept, not all or none.
            "UNWIND range(1, 1000) AS i OPTIONAL MATCH (p:Person) WHERE left(randomUUID(), 1) < '8' WITH i, count(p) AS c WHERE c > 0 AND c < 4 RETURN count(*)",
            // One in a CALL that imports nothing, made for each row the CALL is joined to.
            "UNWIND range(1, 1000) AS i CALL () { OPTIONAL MATCH (p:Person {name: 'Keanu'}) WHERE left(randomUUID(), 1) < '8' RETURN p } RETURN count(p)",
            // Two OPTIONAL MATCHes, each a UUID of its own: one kept and not the other in about half the rows.
            "UNWIND range(1, 1000) AS i OPTIONAL MATCH (p:Person {name: 'Keanu'}) WHERE left(randomUUID(), 1) < '8' " +
                "OPTIONAL MATCH (q:Person {name: 'Keanu'}) WHERE left(randomUUID(), 1) < '8' WITH p, q WHERE (p IS NULL) <> (q IS NULL) RETURN count(*)",
            // A shortest path's condition, met where its one path is found.
            "UNWIND range(1, 1000) AS i MATCH (a:Person {name: 'Laurence'}), (b:Person {name: 'Carrie'}) " +
                "MATCH p = shortestPath((a)-[:KNOWS*]->(b)) WHERE left(randomUUID(), 1) < '8' RETURN count(p)",
            "UNWIND range(1, 1000) AS i MATCH (a:Person {name: 'Laurence'}), (b:Person {name: 'Carrie'}) " +
                "MATCH p = allShortestPaths((a)-[:KNOWS*]->(b)) WHERE left(randomUUID(), 1) < '8' RETURN count(p)",
            // Made again for each item: one of two kept in about half the rows, which Postgres and Oracle kept both or neither of.
            "UNWIND range(1, 1000) AS i WITH i WHERE single(x IN range(1, 2) WHERE left(randomUUID(), 1) < '8') RETURN count(*)",
            "UNWIND range(1, 1000) AS i WITH i WHERE size([x IN range(1, 2) WHERE left(randomUUID(), 1) < '8' | x]) = 1 RETURN count(*)",
        ).mapNotNull { cypher -> (query(cypher).single() as Long).takeIf { it == 0L || it == 1000L }?.let { "$cypher: $it of 1000 kept" } }
        // One for each item a pattern comprehension finds, 8 of them, where Postgres refused the statement and SQLite gave one row.
        val found = listOf(
            "MATCH (p:Person) RETURN p.name, [(p)-->() | toUpper(randomUUID())]",
            "MATCH (p:Person) RETURN p.name, [(p)-->(m) WHERE left(randomUUID(), 1) <> 'z' | left(randomUUID(), 36)]",
        ).mapNotNull { cypher ->
            val rows = query(cypher).map { it as List<*> }
            val made = rows.flatMap { it[1] as List<*> }
            "$cypher: $rows".takeIf { rows.size != 4 || made.size != 8 || made.toSet().size != 8 }
        }
        // A variable quoted as the compiler names its own is the statement's (#479): it was taken for the UUID's, so read as the
        // UUID, left out of a star, or hidden by a pattern comprehension's path. Each row is given without its last column, u.
        fun read(cypher: String) = runCatching { query(cypher).map { (it as List<*>).dropLast(1) } }.getOrElse { listOf(it.message) }
        val quoted = listOf(
            "UNWIND [1, 2] AS `#anew2` RETURN `#anew2` AS a, toUpper(randomUUID()) AS u ORDER BY a" to listOf(listOf(1L), listOf(2L)),
            "UNWIND [1, 2] AS i WITH i, 1 AS `#anew1`, 2 AS `#anew2`, 3 AS `#anew3`, 4 AS `#anew4`, 5 AS `#anew5`, 6 AS `#anew6` " +
                "CALL { RETURN toUpper(randomUUID()) AS u } RETURN * ORDER BY i" to listOf(listOf(1L, 2L, 3L, 4L, 5L, 6L, 1L), listOf(1L, 2L, 3L, 4L, 5L, 6L, 2L)),
            // Nor is it the variable a CALL's query unwinds the row's UUID to.
            "UNWIND [1, 2] AS i WITH i, 4 AS `#anew4 row` CALL { RETURN toUpper(randomUUID()) AS u } RETURN * ORDER BY i" to listOf(listOf(4L, 1L), listOf(4L, 2L)),
            // A UNION's queries are compiled one by one: the name made in the first was a later one's variable.
            "UNWIND [1] AS i CALL (i) { RETURN toString(i) + randomUUID() AS u } RETURN 0 AS x, u " +
                "UNION ALL WITH 2 AS `#anew2` WITH * RETURN `#anew2` AS x, 0 AS u" to listOf(listOf(0L), listOf(2L)),
        ).mapNotNull { (cypher, expected) -> read(cypher).takeIf { it != expected }?.let { "$cypher: $it" } } +
            // Nor is it the path a pattern comprehension's body is read beside, named where the pattern names none.
            listOf("MATCH (p:Person) WITH p, 4 AS `#anew4 path0` RETURN p.name, [(p)-->() | toString(`#anew4 path0`) + randomUUID()]").mapNotNull { cypher ->
                val rows = runCatching { query(cypher).map { it as List<*> } }.getOrElse { return@mapNotNull "$cypher: ${it.message}" }
                val made = rows.flatMap { it[1] as List<*> }
                "$cypher: $rows".takeIf { rows.size != 4 || made.size != 8 || made.toSet().size != 8 || made.any { !(it as String).startsWith("4") } }
            }
        // The UUID made first for the row is no variable of the statement's.
        val starred = listOf(
            "UNWIND range(1, 2) AS i OPTIONAL MATCH (p:Person {name: 'Keanu'}) WHERE randomUUID() < 'z' RETURN *",
            "UNWIND range(1, 2) AS i CALL { RETURN toUpper(randomUUID()) AS u } RETURN *",
            "UNWIND range(1, 2) AS i WITH * WHERE left(randomUUID(), 1) < 'z' RETURN *, 1 AS one",
        ).mapNotNull { cypher -> query(cypher).takeIf { rows -> rows.size != 2 || rows.any { (it as List<*>).size != 2 } }?.let { "$cypher: $it" } } +
            // Nor is the variable a CALL's query unwinds that UUID to: a star in the query gives j alone, before u.
            listOf("UNWIND range(1, 2) AS i CALL { UNWIND [1] AS j RETURN *, toUpper(randomUUID()) AS u } RETURN *")
                .mapNotNull { cypher -> query(cypher).takeIf { rows -> rows.size != 2 || rows.any { (it as List<*>).size != 3 } }?.let { "$cypher: $it" } }
        // An OPTIONAL MATCH that finds nothing, or keeps nothing it finds, keeps the row, with nulls.
        val nulls = listOf(
            "UNWIND range(1, 3) AS i OPTIONAL MATCH (p:Person {name: 'Nobody'}) WHERE randomUUID() < 'z' RETURN i, p",
            "UNWIND range(1, 3) AS i OPTIONAL MATCH (p:Person {name: 'Keanu'}) WHERE left(randomUUID(), 1) < '0' RETURN i, p",
            "UNWIND range(1, 3) AS i OPTIONAL MATCH (p:Person {name: 'Nobody'}) WHERE randomUUID() < 'z' OPTIONAL MATCH (p)-->(m) WHERE toUpper(randomUUID()) < 'Z' RETURN i, p, m",
        ).mapNotNull { cypher -> query(cypher).takeIf { rows -> rows.size != 3 || rows.any { (it as List<*>).drop(1).any { v -> v != null } } }?.let { "$cypher: $it" } }
        val wrong = failed + kept + found + quoted + starred + nulls
        assertEquals(emptyList(), wrong, wrong.joinToString("\n"))
    }

    @Test
    fun `randomUUID bound by a WITH is one value for each row, the same however often the row reads it`() {
        // One value for each row, not for each read of it (#412).
        val rows = query("UNWIND range(1, 100) AS i WITH i, randomUUID() AS u RETURN u AS a, u AS b, toUpper(u) AS c, left(replace(u, '-', ''), 16) AS d").map { it as List<*> }
        assertEquals(100, rows.map { it[0] }.toSet().size, "${rows.take(3)}")
        rows.forEach { (a, b, upper, short) ->
            assertEquals(a, b)
            assertEquals((a as String).uppercase(), upper)
            assertEquals(a.replace("-", "").take(16), short)
        }
        val made = query("UNWIND range(1, 100) AS i WITH i, toUpper(randomUUID()) AS u RETURN u AS a, toLower(u) AS b, u + '' AS c").map { it as List<*> }
        assertEquals(100, made.map { it[0] }.toSet().size, "${made.take(3)}")
        made.forEach { (a, lower, plus) ->
            assertEquals((a as String).lowercase(), lower)
            assertEquals(a, plus)
        }
    }

    @Test
    fun `a walk read through a WITH, then sorted by toString in a second WITH, keeps that order`() {
        // Not in the spec yet: the walk is a query inside the one the second WITH sorts, and its term, carried out, is bound in no subquery (#192).
        clear()
        seed(requireNotNull(CypherSpec.load("queries.yaml").graph))
        assertEquals(
            listOf("Carrie", "Johnny Mnemonic", "Keanu", "The Matrix", "The Matrix", "The Matrix", "The Matrix Reloaded", "The Matrix Reloaded"),
            query("MATCH (:Person {name: 'Laurence'})-[*]->(b) WITH b WITH b ORDER BY toString(coalesce(b.name, b.title)) RETURN coalesce(b.name, b.title)"),
        )
    }

    @Test
    fun `a whole float past 2 to the 53 written in the statement or given equals the same float worked out`() {
        // Not in the spec yet: Postgres writes such a float out in full, by its shortest decimal, not the double's exact value.
        assertEquals(listOf(listOf(true, true, true)), query("RETURN [toFloat('1e24') = 1e24, toFloat('1e300') = 1e300, toFloat('1e24') = \$x]", mapOf("x" to 1e24)))
    }

    @Test
    fun `a number or a text the statement gives, added to a text, is written as toString writes it`() {
        // Not in the spec yet: a side the statement gives is written out at compile time, and the other side as it is.
        assertEquals(
            listOf(listOf("a1.0E7", "1.0E7a", "a2.0", "a1.0E-4", "3b", "as", "s1.5E-7", "x10", "0.5y", "4b")),
            query(
                "RETURN ['a' + 1e7, 1e7 + 'a', 'a' + 2.0, 'a' + \$f, \$i + 'b', 'a' + \$s, \$s + 1.5e-7, 'x' + 10, \$m.n + 'y', \$j + 'b']",
                mapOf("f" to 1.0e-4, "i" to 3L, "s" to "s", "m" to mapOf("n" to 0.5), "j" to 4),
            ),
        )
    }

    @Test
    fun `NaN or an infinity the statement gives, added to a text, is written as toString writes it`() {
        assertEquals(
            listOf(listOf("aNaN", "Infinityb", "c-Infinity", "NaN1.5")),
            query(
                "RETURN ['a' + \$n, \$p + 'b', 'c' + \$q, \$n + toString(1.5)]",
                mapOf("n" to Double.NaN, "p" to Double.POSITIVE_INFINITY, "q" to Double.NEGATIVE_INFINITY),
            ),
        )
    }

    @Test
    fun `a stored infinity and a stored NaN are matched, compared, made distinct and sorted as Neo4j does`() {
        // Postgres stores neither, and SQLite no NaN: each refuses the write that would (#295, #409).
        if (pm.type == DatabaseType.POSTGRES) return
        clear()
        try {
            val infinities = mapOf("i" to Double.POSITIVE_INFINITY, "n" to Double.NEGATIVE_INFINITY)
            query("CREATE (:Nn {b: \$i, c: \$n, k: 2})", infinities)
            assertEquals(listOf(2L), query("MATCH (n:Nn {b: \$i}) WHERE n.c = \$n AND \$i IN [n.b] RETURN n.k", infinities))
            assertEquals(listOf(Double.NEGATIVE_INFINITY, 1.0, Double.POSITIVE_INFINITY), query("MATCH (n:Nn) UNWIND [n.b, n.c, 1.0] AS x RETURN x ORDER BY x"))
            if (pm.type == DatabaseType.SQLITE) return
            val nan = mapOf("p" to Double.NaN)
            query("CREATE (:Nn {a: \$p, l: [\$p, 1.0], k: 1})", nan)
            assertEquals(listOf(0L), query("MATCH (n:Nn {a: \$p}) RETURN count(n)", nan))
            assertEquals(listOf(0L), query("MATCH (n:Nn) WHERE n.a IN [n.a] OR n.l = n.l RETURN count(n)"))
            assertEquals(listOf(2L), query("MATCH (n:Nn) WITH DISTINCT n.a AS a RETURN count(*)"))
            assertEquals(listOf(2L, 1L), query("MATCH (n:Nn) RETURN n.k ORDER BY n.a DESC"))
            assertEquals(listOf(listOf(Double.NaN, Double.NaN, listOf(Double.NaN))), query("MATCH (n:Nn) RETURN [max(n.a), min(n.a), collect(n.a)]"))
        } finally {
            clear()
        }
    }

    @Test
    fun `NaN beside a text past 32 KB is equal to nothing and ordered with nothing, stored and given, on several rows`() {
        // On Oracle a text past 32 KB is compared as a text (#389), and NaN, which Oracle's JSON finds equal to itself, as
        // equal to nothing (#409): both at once. Postgres stores no NaN, and SQLite none, so there it is only given.
        clear()
        try {
            val long = "a".repeat(40_000) + "x"
            val nan = if (pm.type == DatabaseType.POSTGRES || pm.type == DatabaseType.SQLITE) emptyList() else listOf(Double.NaN)
            val values = listOf<Any?>(long, long, long.dropLast(1) + "y", "abc") + nan + listOf(1.0, null)
            for (i in values.indices) query("CREATE (:CyNan {i: \$i, t: \$t})", mapOf("i" to i, "t" to values[i]))
            fun compared(a: Any?, operator: String, b: Any?): Boolean? {
                if (a == null || b == null) return null
                val order = when {
                    a is String && b is String -> a.compareTo(b)
                    a is Double && b is Double -> if (a.isNaN() || b.isNaN()) return operator == "<>" else a.compareTo(b)
                    else -> return when (operator) { "=" -> false; "<>" -> true; else -> null }
                }
                return when (operator) { "=" -> order == 0; "<>" -> order != 0; "<" -> order < 0; ">" -> order > 0; "<=" -> order <= 0; else -> order >= 0 }
            }
            val pairs = values.indices.flatMap { i -> values.indices.map { j -> i to j } }
            onOneSession(mapOf("p" to Double.NaN, "long" to long, "l" to listOf(long, Double.NaN))) { query ->
                repeat(2) { run ->
                    for (operator in listOf("=", "<>", "<", ">", "<=", ">=")) {
                        val stored = pairs.map { (i, j) -> compared(values[i], operator, values[j]) }
                        assertEquals(stored, query("MATCH (n:CyNan), (m:CyNan) RETURN n.t $operator m.t ORDER BY n.i, m.i"), "stored, $operator, run ${run + 1}")
                        assertEquals(values.map { compared(it, operator, Double.NaN) }, query("MATCH (n:CyNan) RETURN n.t $operator \$p ORDER BY n.i"), "given NaN, $operator, run ${run + 1}")
                    }
                    val inLists = pairs.map { (i, j) -> compared(values[i], "=", values[j]) }
                    assertEquals(inLists, query("MATCH (n:CyNan), (m:CyNan) RETURN n.t IN [m.t] ORDER BY n.i, m.i"), "IN, run ${run + 1}")
                    val inGiven = values.map { it?.let { it == long } }
                    assertEquals(inGiven, query("MATCH (n:CyNan) RETURN n.t IN [\$p, \$long] ORDER BY n.i"), "IN a list written, run ${run + 1}")
                    assertEquals(inGiven, query("MATCH (n:CyNan) RETURN n.t IN \$l ORDER BY n.i"), "IN a given list, run ${run + 1}")
                }
            }
        } finally {
            clear()
        }
    }

    @Test
    fun `a row that holds NaN gives each other value in it as a row without NaN gives it`() {
        // Oracle's driver writes no text of such a row, and it is read through the driver's own JSON value instead (#295).
        assertEquals(
            listOf(listOf(Double.NaN, "s", null, true, false, 2L, 1.5, mapOf("k" to Double.NaN, "t" to "u"), listOf(1L, Double.NEGATIVE_INFINITY))),
            query("RETURN [\$p, 's', null, true, false, 2, 1.5, {k: \$p, t: 'u'}, [1, \$n]]", mapOf("p" to Double.NaN, "n" to Double.NEGATIVE_INFINITY)),
        )
    }

    @Test
    fun `a map given beside NaN that is keyed as a store's JSON writes a double comes back as the map it is`() {
        // SQLite's JSON writes NaN as such a map, which it takes for NaN: no other store reads one so (#295).
        if (pm.type == DatabaseType.SQLITE) return
        val tagged = mapOf("\$numberDouble" to "NaN")
        assertEquals(
            listOf(listOf(tagged, Double.NaN), listOf(tagged)),
            query("UNWIND [[\$m, \$p], [\$m]] AS x RETURN x", mapOf("m" to tagged, "p" to Double.NaN)),
        )
    }

    @Test
    fun `a list that holds NaN is sorted with NaN after every number in it`() {
        // NaN is a number in a list's sort key, and sorts after the infinity, as it does alone (#295).
        assertEquals(
            listOf(listOf(1L, 2.0), listOf(1L, Double.POSITIVE_INFINITY), listOf(1L, Double.NaN)),
            query("UNWIND [[1, \$p], [1, \$i], [1, 2.0]] AS x RETURN x ORDER BY x", mapOf("p" to Double.NaN, "i" to Double.POSITIVE_INFINITY)),
        )
    }

    @Test
    fun `a quotient of floats is written without the zeros its scale leaves`() {
        // A quotient of floats is written as a double is, on Postgres too, which works floats out in doubles (drivine-cypher-spec#793).
        assertEquals(
            listOf(listOf(2.0, 3.5, 2.5, "2.0", "2.5", "3.5")),
            query("RETURN [4.0 / 2, 7 / 2.0, 10.0 / 4, toString(4.0 / 2), toString(10.0 / 4), toString(7 / 2.0)]"),
        )
    }

    @Test
    fun `toString of a double past Oracle's NUMBER range writes its shortest digits`() {
        // Not in the spec yet: Oracle writes such a double from its own text, not from TO_CHAR's 15 digits.
        assertEquals(
            listOf(listOf("1.7976931348623157E308", "1.5E300", "1.0E-310", "-2.5E-320", "-1.5E300")),
            query("RETURN [toString(1.7976931348623157e308), toString(1.5e300), toString(1.0e-310), toString(\$a), toString(\$b)]", mapOf("a" to -2.5e-320, "b" to -1.5e300)),
        )
        assertEquals(listOf("4.9E-324"), query("RETURN toString(5e-324)"))
    }

    @Test
    fun `a UNION in CALL whose queries return a list with an identity beside one without compiles, as it did before identities`() {
        // Not in the spec yet: the queries are compiled again without identities, so their columns match.
        clear()
        seed(requireNotNull(CypherSpec.load("queries.yaml").graph))
        assertEquals(
            listOf(0L, 3L),
            query("CALL { MATCH (:Person {name: 'Keanu'})-[r:ACTED_IN]->() RETURN collect([r]) AS l UNION RETURN [] AS l } RETURN size(l) ORDER BY size(l)"),
        )
        assertEquals(
            listOf(2L),
            query("CALL { MATCH (:Person {name: 'Keanu'})-[r:KNOWS]->() RETURN {x: r} AS m UNION RETURN {x: 1} AS m } RETURN count(*)"),
        )
    }

    @Test
    fun `a CASE that gives a list of relationships or of texts is read, and gathered on every store but Oracle, which refuses it`() {
        // Not in the spec yet: on Oracle the CASE's results are worked out first; gathered, it closes the session, so it is refused.
        clear()
        seed(requireNotNull(CypherSpec.load("queries.yaml").graph))
        assertEquals(
            listOf(listOf("Johnny Mnemonic"), listOf("The Matrix"), listOf(mapOf("role" to "Neo"))),
            query("MATCH (:Person {name: 'Keanu'})-[r:ACTED_IN]->(m) WITH r, m ORDER BY m.title RETURN CASE WHEN m.released > 2000 THEN [r] ELSE [m.title] END"),
        )
        // A CASE that reads an aggregate is worked out in the query that aggregates, where a subquery would group it again.
        assertEquals(
            listOf(listOf("Carrie", 2L), listOf("Keanu", 3L), listOf("Laurence", 0L)),
            query("MATCH (a:Person)-[r:ACTED_IN]->(m) RETURN a.name, size(CASE WHEN count(*) > 1 THEN collect(r) ELSE [] END) ORDER BY a.name"),
        )
        // Counted, by count() or the size() of its collect, it is read on Oracle too, as it was before.
        assertEquals(
            listOf(listOf("Carrie", 2L, 2L), listOf("Keanu", 3L, 3L), listOf("Laurence", 1L, 1L)),
            query("MATCH (a:Person)-[r:ACTED_IN]->(m) RETURN a.name, size(collect(CASE WHEN m.released > 2000 THEN [r] ELSE [] END)), count(CASE WHEN m.released > 2000 THEN [r] ELSE [] END) ORDER BY a.name"),
        )
        val gathered = "MATCH (a:Person)-[r:ACTED_IN]->(m) WITH a, r, m ORDER BY m.title RETURN a.name, [x IN collect(CASE WHEN m.released > 2000 THEN [r] ELSE [m.title] END) | x[0]] ORDER BY a.name"
        // With no ELSE, its null is the value of another kind.
        val unmatched = "MATCH (a:Person)-[r:ACTED_IN]->(m) WITH a, r, m ORDER BY m.title RETURN a.name, [x IN collect(CASE WHEN m.released > 2000 THEN [r] END) | x[0].role] ORDER BY a.name"
        if (pm.type == DatabaseType.ORACLE) {
            listOf(gathered, unmatched).forEach { statement ->
                val refused = assertThrows<DrivineException> { query(statement) }.message!!
                assertTrue(refused.contains("On Oracle, an aggregate of a CASE that gives a list of nodes or relationships beside a value of another kind"), refused)
            }
            return
        }
        assertEquals(listOf(listOf("Carrie", listOf("Trinity")), listOf("Keanu", listOf("Neo")), listOf("Laurence", emptyList<String>())), query(unmatched))
        assertEquals(
            listOf(listOf("Carrie", listOf("The Matrix", mapOf("role" to "Trinity"))), listOf("Keanu", listOf("Johnny Mnemonic", "The Matrix", mapOf("role" to "Neo"))), listOf("Laurence", listOf("The Matrix"))),
            query(gathered),
        )
    }

    @Test
    fun `lists and maps that hold a null compare item by item, null where no pair differs`() {
        // Beside the spec's cases since v0.6.6 (#225): Cypher compares a list or a map item by item, so a null it holds makes the comparison null.
        assertEquals(listOf(listOf(null, null, null)), query("RETURN [[null] = [null], {x: null} = {x: null}, [null, 1] = [null, 1]]"))
        assertEquals(listOf(listOf(false, false, false, true)), query("RETURN [[1, null] = [2, null], [1, 2] = [1], [null] = [null, null], [] = []]"))
        assertEquals(listOf(listOf(null, true, null)), query("RETURN [[null] <> [null], [1, null] <> [2, null], [null, 1] <> [null, 1]]"))
        assertEquals(
            listOf(listOf(false, false, null, false, false)),
            query("RETURN [{x: null} = {y: null}, {x: 1, y: null} = {x: 2, y: null}, {x: null} = {x: 1}, {x: null} = {}, {a: 1} = {a: 1, b: null}]"),
        )
        assertEquals(
            listOf(listOf(null, false, null, null, false, false)),
            query("RETURN [[[null]] = [[null]], [[1, null]] = [[2, null]], [{x: null}] = [{x: null}], {a: [null]} = {a: [null]}, [1, [null]] = [2, [null]], [[null], 1] = [[null], 2]]"),
        )
        assertEquals(
            listOf(listOf(false, null, false, false, true, null, null, null)),
            query("RETURN [[1] = ['1'], [null] = [1], [[1]] = [1], [null, 'a'] = [1, 'b'], [1] = [1.0], [null] = [[1]], [null] = [{x: 1}], [null, 1] = [1, null]]"),
        )
        assertEquals("n", query("RETURN CASE [null] WHEN [null] THEN 'y' ELSE 'n' END").single())
        // Lists that hold no null compare as before.
        assertEquals(listOf(listOf(true, true, true, true, false)), query("RETURN [[1, 2] = [1, 2], [1, 2] <> [1, 3], {x: 1} = {x: 1}, 'a' IN ['a', 'b'], 'c' IN ['a', 'b']]"))
    }

    @Test
    fun `IN compares a value with each item as equality does`() {
        // Beside the spec's cases since v0.6.6 (#225): true where an item is equal, else null where a comparison is null, else false.
        clear()
        seed(requireNotNull(CypherSpec.load("queries.yaml").graph))
        // A node with no name is in no list of names, nor out of one: NOT keeps it no more than the IN does.
        assertEquals(listOf(3L, 1L), query("MATCH (n:CyTest) WHERE NOT (n.name IN ['Keanu']) RETURN count(*) UNION ALL MATCH (n:CyTest) WHERE n.name IN ['Keanu'] AND n.born > 0 OR n.name IN \$x RETURN count(*)", mapOf("x" to emptyList<String>())))
        // A quantifier keeps an item where its condition is true, so one with no name is in all of no list of names.
        assertEquals(listOf(1L), query("MATCH (n:CyTest) WHERE all(x IN [1] WHERE n.name IN ['Keanu']) RETURN count(*)"))
        assertEquals(
            listOf(listOf(null, null, null, true, null, false, false, null, false, true, null, null, null, null)),
            query(
                "RETURN [null IN [null], [null] IN [[null]], 1 IN [null], 1 IN [1, null], 2 IN [1, null], null IN [], [null] IN [[1, 2]], " +
                    "[null] IN [[1]], [1, null] IN [[2, null]], [1] IN [[1], null], {x: null} IN [{x: null}], [1] IN [[2], null], [1] IN [[null]], null IN [1]]"
            ),
        )
        assertEquals(
            listOf(listOf(null, true, null, false, null)),
            query(
                "RETURN [\$x IN \$l, 2 IN \$l, \$a IN \$ls, \$a IN [[2, null]], 1 IN \$n]",
                mapOf("x" to null, "l" to listOf(1, 2), "a" to listOf(1, null), "ls" to listOf(listOf(1, null), listOf(3)), "n" to null),
            ),
        )
        // Read by a WHERE, a null is in no list that holds one: JSON's null is equal to such an item as JSON.
        val nulls = mapOf("l" to listOf(null, 2), "m" to mapOf("x" to null))
        assertEquals(emptyList<Any?>(), query("UNWIND [1] AS i WITH i WHERE null IN \$l OR \$m.x IN \$l RETURN i", nulls))
        assertEquals(listOf(emptyList<Any?>()), query("RETURN [x IN [1] WHERE null IN \$l OR \$m.x IN \$l]", nulls))
    }

    @Test
    fun `values that hold a null compare item by item where neither side is written out`() {
        // Beside the spec's cases since v0.6.6 (#225): parameters, values carried by a WITH and collected lists are compared as they are at run time.
        assertEquals(
            listOf(listOf(null, false, null, null, null, true)),
            query(
                "RETURN [\$a = \$b, \$a = \$c, \$a IN [\$b], \$a IN \$l, \$m = \$n, \$p = \$p]",
                mapOf("a" to listOf(1, null), "b" to listOf(1, null), "c" to listOf(2, null), "l" to listOf(listOf(1, null), listOf(3)), "m" to mapOf("x" to null), "n" to mapOf("x" to 1), "p" to listOf(1, 2)),
            ),
        )
        assertEquals(
            listOf(listOf(null, false, true, null, null, false)),
            query("WITH [1, null] AS a, [1, null] AS b, [2, null] AS c, [null, 1] AS d RETURN [a = b, a = c, a <> c, a = d, a IN [b, c], a IN [c]]"),
        )
        assertEquals(
            listOf(listOf(false, null, null, false, true)),
            query("WITH [[null], 1] AS a, [[null], 2] AS b, {k: [null]} AS m, {k: [1]} AS n, {k: [1], j: 2} AS o RETURN [a = b, m = n, m = m, m = o, n = n]"),
        )
        assertEquals(
            listOf(listOf(null, false, null)),
            query("UNWIND [[1, null], [2, null]] AS l WITH collect(l) AS ls RETURN [ls = [[1, null], [2, null]], ls[0] = ls[1], ls[0] IN ls]"),
        )
        assertEquals(listOf(listOf(3L)), query("UNWIND [[1, null], [2, null], [3]] AS l WITH l WHERE l = [1, null] OR l = [3] RETURN l"))
        // A parameter's list compared item by item as the statement is compiled, at any depth.
        assertEquals(
            listOf(listOf(null, false, false, null, true, false)),
            query(
                "UNWIND [[1, [2, 3]], [1, [2]], 5] AS l WITH collect(l) AS ls RETURN [ls[0] = \$p, ls[1] = \$p, ls[2] = \$p, \$p = ls[0], ls[0] <> \$q, \$q = ls[1]]",
                mapOf("p" to listOf(null, listOf(2, 3)), "q" to listOf(1, listOf(null, 4))),
            ),
        )
    }

    @Test
    fun `a text that holds a null's text, and a value too long for a short text, compare as values that hold no null`() {
        // Beside the spec's cases since v0.6.6 (#225): Oracle reads whether a value holds a null from its JSON's text.
        assertEquals(
            List(6) { listOf(true, true, true) },
            query("UNWIND ['a,null]', 'x:null}', 'null', 'a\\\",null]', 'é😀\\\",null]', 'a\\\\'] AS s WITH s, [s] AS v, [[s]] AS l, {k: s} AS m, [{k: s}] AS ms RETURN [v IN l, v = [s], m IN ms]"),
        )
        // A text that ends in a backslash ends where its quote does.
        assertEquals(listOf(listOf(true, true)), query("UNWIND ['a\\\\'] AS s WITH s, [s, ',null]'] AS v RETURN [v = [s, ',null]'], v IN [[s, ',null]']]]"))
        val long = "[x IN range(1, 600) | 'abcdefghij']"
        assertEquals(listOf(listOf(true, true, false)), query("WITH $long AS v, $long AS w, [$long] AS l RETURN [v = w, v IN l, v <> w]"))
        // A long value that holds a null is read whole, so the null is found.
        assertEquals(
            listOf(listOf(null, null, null, false)),
            query("WITH $long + [null] AS v, $long + [null] AS w, [$long + [null]] AS l, ['z'] + $long + [null] AS u RETURN [v = w, v IN l, v <> w, v = u]"),
        )
        // A text past 32 KB beside a null is compared whole (#293), with one as long or with a short one, either side.
        assertEquals(
            listOf(listOf(null, false, false, false)),
            query("WITH [null, \$t] AS a, [null, \$t] AS b, [null, \$t + 'y'] AS c, [null, 'x'] AS d RETURN [a = b, a = c, a = d, d = a]", mapOf("t" to "x".repeat(40000))),
        )
        // In the step of a reduce, as in a statement that writes, on Oracle.
        assertEquals(listOf(listOf("null", false)), query("WITH [1, null] AS a, [2, null] AS c RETURN reduce(acc = [], x IN [a, c] | acc + [coalesce(x = a, 'null')])"))
        assertEquals(listOf(listOf(true, true)), query("UNWIND ['a,null]'] AS s WITH s, [s] AS v, [[s]] AS l RETURN reduce(acc = [], x IN [v] | acc + [x = [s], x IN l])"))
    }

    @Test
    fun `texts past 32 KB in a parameter's lists that hold a null compare as texts`() {
        // A parameter's list with such a text is walked, not written in the statement item by item, which went past the
        // literal Oracle takes (ORA-01704) before a long text literal was written in CLOB pieces (#303, #419).
        val text = "x".repeat(40_000)
        val given = mapOf("a" to listOf(text, null), "b" to listOf(text, null), "c" to listOf(text + "y", null))
        assertEquals(listOf(listOf(null, false, null, false)), query("RETURN [\$a = \$b, \$a = \$c, \$a IN [\$b], \$a IN [\$c]]", given))
        assertEquals(listOf(listOf(null, false, null)), query("WITH \$a AS a, \$b AS b, \$c AS c RETURN [a = b, a = c, {k: a} = {k: b}]", given))
    }

    @Test
    fun `a null node or relationship in a list or a map makes its comparison null`() {
        // Beside the spec's cases since v0.6.6 (#225): a node or a relationship OPTIONAL MATCH finds none of is null in what holds it.
        clear()
        seed(requireNotNull(CypherSpec.load("queries.yaml").graph))
        assertEquals(
            listOf(listOf(null, null, null, null, null, null, null, null, false)),
            query("OPTIONAL MATCH (x:Nope)-[r]->() RETURN [[r] = [r], {x: r} = {x: r}, [r] <> [r], r IN [r], [r] IN [[r]], x IN [x], [x] = [x], {x: x} = {x: x}, [r, 1] = [r, 2]]"),
        )
        assertEquals(
            listOf(listOf(null, null, null, null, null, null, false)),
            query(
                "MATCH (:Person {name: 'Keanu'})-[r1:KNOWS]->() OPTIONAL MATCH (:Person {name: 'Hugo'})-[r2:KNOWS]->() " +
                    "WITH r1, r2, [r1, r2] AS a, {x: r2} AS m " +
                    "RETURN [[r1, r2] = [r1, r2], {a: r1, b: r2} = {a: r1, b: r2}, a = a, m = m, a = [r1, r1], r1 IN [r2], a = [r1]]"
            ),
        )
    }

    @Test
    fun `a statement that writes compares a list that holds a null item by item`() {
        // Beside the spec's cases since v0.6.6 (#225); on Oracle a procedure calls no function of its own, so the store's walks them (#270).
        clear()
        assertEquals(
            listOf(listOf("null", false, true)),
            query("CREATE (n:CyNullEquality) WITH n, [1, null] AS a, [1, null] AS b, [2, null] AS c SET n.same = coalesce(a = b, 'null'), n.other = a = c, n.unequal = a <> c RETURN [n.same, n.other, n.unequal]"),
        )
        // Values that hold no null compare as before, a text that holds a null's text and a long value among them.
        val long = "[x IN range(1, 600) | 'abcdefghij']"
        assertEquals(
            listOf(listOf(true, true, true, true)),
            query("UNWIND ['a,null]'] AS s WITH s, [s] AS v, [[s]] AS l, $long AS w, [$long] AS ws CREATE (n:CyNullEquality) SET n.eq = v = [s], n.in = v IN l, n.longEq = w = $long, n.longIn = w IN ws RETURN [n.eq, n.in, n.longEq, n.longIn]"),
        )
    }

    @Test
    fun `round() reads a precision from data, or a whole float, as a whole number toward zero, and a null as null`() {
        // Not in the spec yet: its round() case takes the precision as written or given.
        clear()
        seed("CREATE (:Round {p: 1.7, q: -0.5, w: 2.0, r: -2, z: 0.0, b: 400})")
        assertEquals(
            listOf(listOf(2.6, 2.6, 3.0, 3.0, 2.56, 2.56)),
            query("MATCH (n:Round) RETURN [round(2.555, n.p), round(2.55, n.p, 'UP'), round(2.5, n.q), round(2.5, n.q, 'HALF_UP'), round(2.555, n.w), round(2.555, 2.0, 'HALF_UP')]"),
        )
        assertEquals(listOf(listOf(3.0, -2.0, 2.0, 3.0, 2.0, -3.0)), query("RETURN [round(2.5, 0, 'HALF_UP'), round(-2.5, 0, 'HALF_EVEN'), round(2.5, 0, 'DOWN'), round(2.1, 0, 'CEILING'), round(2.9, 0, 'FLOOR'), round(-2.1, 0, 'UP')]"))
        assertEquals(listOf(listOf(null, null, null, null)), query("RETURN [round(null, 2), round(2.5, null), round(null, 2, 'UP'), round(2.5, null, 'UP')]"))
        // To 0 places, as round(x) rounds (#278): an integer as a float, a huge or tiny number, a precision from data, and the
        // doubles that a binary sum with a half rounds up, the last below a half and the first odd past 2^52; round(x) likewise.
        assertEquals(
            listOf(listOf(3.0, -3.0, 1.0E20, -1.0E100, 0.0, 0.0, -2.0, 0.0, 4.503599627370497E15, 0.0, 4.503599627370497E15)),
            query("MATCH (n:Round) RETURN [round(3, 0), round(-3, 0), round(1.0E20, 0), round(-1.0E100, 0), round(1.0E-120, 0), round(-1.0E-120, 0), round(-2.5, n.q), " +
                "round(0.49999999999999994, 0), round(4503599627370497.0, 0), round(0.49999999999999994), round(4503599627370497.0)]"),
        )
        // Places past a number's digits give it back, where Oracle's NUMBER would overflow (#266); short of them, it rounds.
        assertEquals(listOf(listOf(2.5, 2.5, 2.5)), query("RETURN [round(2.5, 400), round(2.5, 400, 'HALF_UP'), round(2.5, 400, 'CEILING')]"))
        // Read from data, and so far past the digits that writing them all out would not finish, where Postgres's numeric would overflow.
        assertEquals(listOf(listOf(2.5, 2.5)), query("MATCH (n:Round) RETURN [round(2.5, n.b), round(2.5, n.b, 'FLOOR')]"))
        assertEquals(listOf(listOf(2.5, 2.5)), query("RETURN [round(2.5, 1000000000), round(2.5, 1000000000, 'HALF_UP')]"))
        assertEquals(
            listOf(listOf(1.0E-100, 123.456, 1.0E100, 0.3333333333333333, 0.0, -2.5)),
            query("RETURN [round(1.0E-100, 120), round(123.456, 200, 'HALF_UP'), round(1.0E100, 30), round(1.0 / 3, 20), round(1.0E-100, 99), round(-2.5, 300, 'FLOOR')]"),
        )
        // Zero, whose digits Oracle cannot count by its logarithm, and a precision short of a tiny number's digits but past NUMBER's range.
        assertEquals(
            listOf(listOf(0.0, 0.0, 0.0, 0.0, 0.0, 1.0E-120, 1.0E-120, -1.0E-120)),
            query("MATCH (n:Round) RETURN [round(0.0, 400), round(0, 400, 'HALF_UP'), round(n.z, 2), round(n.z, 400), round(n.z, 2, 'UP'), round(1.0E-120, 130), round(1.0E-120, 130, 'HALF_UP'), round(-1.0E-120, 136, 'CEILING')]"),
        )
        // Either side of the last place a double holds, and short of it, where a mode still rounds.
        assertEquals(
            listOf(listOf(123.456, 123.456, 123.456, -123.456, 1234.5678901234567, 1234.567890123457)),
            query("RETURN [round(123.456, 14, 'UP'), round(123.456, 15, 'UP'), round(123.456, 16, 'UP'), round(-123.456, 14, 'FLOOR'), round(1234.5678901234567, 13), round(1234.5678901234567, 12, 'HALF_EVEN')]"),
        )
        // A null number past its digits, and numbers near NUMBER's least, whose digits Oracle's LOG cannot count (#292).
        assertEquals(
            listOf(listOf(null, null, null, 0.0, -0.01, 1.0E-130, -1.0E-125, 1.234567890123457E-130, 6.0E-128, 0.0)),
            query(
                "MATCH (n:Round) RETURN [round(null, 400), round(n.none, 400, 'UP'), round(n.none, n.b), round(1.0E-129, 2), round(-1.0E-129, 2, 'FLOOR'), round(1.0E-130, 140), " +
                    "round(-1.0E-125, 141, 'HALF_EVEN'), round(1.2345678901234567E-130, 145), round(5.5E-128, 128, 'HALF_EVEN'), round(1.0E-130, 2)]"
            ),
        )
        // A negative precision from data fails when the row is read, on every store, in both forms.
        assertThrows<Exception> { query("MATCH (n:Round) RETURN round(1234.5, n.r, 'HALF_UP')") }
        assertThrows<Exception> { query("MATCH (n:Round) RETURN round(1234.5, n.r)") }
        // Zero too, whose places Oracle gives back without rounding.
        assertThrows<Exception> { query("MATCH (n:Round) RETURN round(n.z, n.r, 'HALF_UP')") }
        assertThrows<Exception> { query("MATCH (n:Round) RETURN round(n.z, n.r)") }
        // The least doubles, whose last digits are short of the 400 places Postgres holds a precision to. Oracle's NUMBER holds none of them.
        if (pm.type != DatabaseType.ORACLE) assertEquals(
            listOf(listOf(2.225073858507201E-308, 2.2250738585072014E-308, 4.9E-324, 9.9E-324)),
            query("RETURN [round(2.2250738585072014E-308, 323), round(2.2250738585072014E-308, 400), round(4.9E-324, 324, 'UP'), round(4.9E-324, 323, 'UP')]"),
        )
    }

    @Test
    fun `round() by a mode and sign() take the least positive numbers as positive, where Oracle's SIGN gives 0`() {
        // Oracle's SIGN gives 0 for a positive number from 1.0E-130 to under 1.0E-128 (#294); UP, DOWN and the HALF_ modes round by the sign.
        assertEquals(
            listOf(listOf(0.01, 1.0, -0.01, 0.0, 0.0, 0.01, 0.01, 1.0E-129)),
            query("RETURN [round(1.0E-129, 2, 'UP'), round(1.0E-129, 0, 'UP'), round(-1.0E-129, 2, 'UP'), round(1.0E-129, 2, 'DOWN'), round(-1.0E-129, 2, 'DOWN'), round(1.0E-130, 2, 'UP'), round(1.0E-129, 2, 'CEILING'), round(1.0E-129, 129, 'UP')]"),
        )
        assertEquals(
            listOf(listOf(1.0E-129, 0.0, 0.0, 2.0E-129, -1.0E-129, 1.0E-128)),
            query("RETURN [round(5.0E-130, 129, 'HALF_UP'), round(5.0E-130, 129, 'HALF_DOWN'), round(5.0E-130, 129, 'HALF_EVEN'), round(1.5E-129, 129, 'HALF_EVEN'), round(-5.0E-130, 129, 'HALF_UP'), round(9.0E-129, 128, 'HALF_UP')]"),
        )
        assertEquals(
            listOf(listOf(1L, -1L, 0L, null, 1L, 1L, 1L)),
            query("RETURN [sign(1.0E-129), sign(-1.0E-129), sign(0.0), sign(null), sign(1.0E-130), sign(9.99E-129), sign(\$x)]", mapOf("x" to 1.0E-129)),
        )
        // Read from a row, beside 0, -0.0 and null, whose sign the rounding does not ask, and under an aggregate.
        assertEquals(
            listOf(listOf(1L, 0.01, 1.0E-129, 0.0), listOf(-1L, -0.01, -1.0E-129, 0.0), listOf(0L, 0.0, 0.0, 0.0), listOf(0L, 0.0, 0.0, 0.0), listOf(null, null, null, null)),
            query("UNWIND [1.0E-129, -1.0E-129, 0.0, -0.0, null] AS x RETURN [sign(x), round(x, 2, 'UP'), round(x, 129, 'HALF_EVEN'), round(x, 0, 'DOWN')]"),
        )
        assertEquals(
            listOf(listOf(1L, 2L, 1L, 0.01, 1L)),
            query("UNWIND [1.0E-129, 5.0E-130] AS x RETURN [sign(sum(x)), sum(sign(x)), sign(min(x)), round(max(x), 2, 'UP'), sign(sign(sign(min(x))))]"),
        )
        // Numbers near NUMBER's greatest, which a sign told by a multiple of them would overflow.
        assertEquals(listOf(listOf(1L, -1L, 1L, -1L, 1L)), query("RETURN [sign(9.0E125), sign(-9.0E125), sign(7), sign(-0.5), sign(0.5)]"))
    }

    @Test
    fun `round() to places the statement gives picks its rounding when compiling, as Neo4j reads them, NaN as 0`() {
        // #301: either side of 0, the first odd double past 2^52 and numbers near NUMBER's greatest, to 0 places written,
        // picked when compiling, and from an expression, by the CASE.
        listOf("0", "toInteger('0')").forEach { places ->
            assertEquals(
                listOf(listOf(0.0, 0.0, 0.0, -4.503599627370497E15, 9.0E125, -9.0E125)),
                query("RETURN [round(-0.0, $places), round(-0.4, $places), round(-0.49999999999999994, $places), round(-4503599627370497.0, $places), round(9.0E125, $places), round(-9.0E125, $places)]"),
                places,
            )
        }
        // Places a parameter or a parameter's key gives: a fraction, -0.5, negated, or NaN is 0 places, as Neo4j casts NaN
        // to 0, and 1.0 is 1; a mode rounds by them alone, NaN too.
        assertEquals(
            listOf(listOf(-2.0, -2.0, -2.0, -2.0, -2.0, -2.5, -2.6, -2.0, -2.5, -3.0, -3.0, -2.0, -2.0, -2.0, -3.0, -2.0)),
            query(
                "RETURN [round(-2.5, \$p), round(-2.5, \$q), round(-2.5, -\$r), round(-2.5, \$z), round(-2.5, \$n), round(-2.5, \$o), round(-2.55, \$o), round(-2.5, 0.9999), " +
                    "round(-2.5, 1.0), round(-2.5, \$p, 'HALF_UP'), round(-2.5, 0, 'HALF_UP'), round(-2.5, \$m.z), round(-2.5, -0.5), round(-2.5, -0.9999), " +
                    "round(-2.5, \$n, 'HALF_UP'), round(-2.5, \$n, 'HALF_DOWN')]",
                mapOf("p" to 0.7, "q" to -0.5, "r" to 0.5, "z" to 0L, "n" to Double.NaN, "o" to 1.0, "m" to mapOf("z" to 0L)),
            ),
        )
        // Over an aggregate, where nothing is shared, written or read from a row.
        assertEquals(
            listOf(listOf(0L, listOf(-2.0, -2.0, -2.5, -2.0))),
            query("UNWIND [-1.0, -1.5] AS x WITH x, 0 AS p RETURN p, [round(sum(x), 0), round(sum(x), p), round(sum(x), 1), round(avg(x) * 2, p)]"),
        )
    }

    @Test
    fun `round() of zero, which has no digits to count, gives zero, or null to a null precision, and fails on a negative one`() {
        // #292: zero, among rows that are not zero, wherever it is read.
        clear()
        seed("CREATE (:Round {x: 0.0}), (:Round {x: 1.25}), (:Round {x: 0.0}), (:Round {x: -2.5})")
        assertEquals(listOf(2L), query("MATCH (n:Round) WHERE round(n.x, 400) = 0 RETURN count(*)"))
        assertEquals(listOf(2L), query("MATCH (n:Round) WHERE round(n.x, 2) = 0 AND round(n.x, 1, 'UP') = 0 RETURN count(*)"))
        assertEquals(
            listOf(listOf(-2.5, 1L), listOf(0.0, 2L), listOf(1.3, 1L)),
            query("MATCH (n:Round) RETURN round(n.x, 1) AS r, count(*) AS c ORDER BY r"),
        )
        assertEquals(listOf(1.25, 0.0, 0.0, -2.5), query("MATCH (n:Round) RETURN n.x ORDER BY round(n.x, 1, 'UP') DESC"))
        assertEquals(
            listOf(listOf(0.0, 0.0, 0.0, 0.0)),
            query("UNWIND [0.0, 0.0] AS x RETURN [round(sum(x), 2), round(avg(x), 400), round(min(x), 2, 'HALF_UP'), round(sum(x), 1, 'CEILING')]"),
        )
        assertEquals(
            listOf(listOf(0.0, 0.0, 0.0)),
            query("MATCH (n:Round) WITH n.x AS x WHERE round(x, 2) = 0 RETURN [round(sum(x), 2), round(avg(x), 400), round(sum(x), 1, 'CEILING')]"),
        )
        assertEquals(
            listOf(listOf(1500.0, 2000.0, 2000.0, 3000L)),
            query("UNWIND range(0, 2999) AS i WITH toFloat(i % 3) * 0.5 AS x RETURN [sum(round(x, 400)), sum(round(x, 0)), sum(round(x, 0, 'UP')), count(*)]"),
        )
        assertEquals(listOf(3000L), query("UNWIND range(0, 2999) AS i WITH toFloat(i % 3) * 0.5 AS x WHERE round(x, 2) = 0 OR round(x, 400, 'UP') > 0 RETURN count(*)"))
        assertEquals(listOf(listOf(0.0, 1.6, 0.0)), query("RETURN [x IN [0.0, 1.55, 0.0] | round(x, 1)]"))
        assertEquals(listOf(listOf(0.0, 0.0, 0.0, 0.0)), query("RETURN [round(\$z, 2), round(\$z, 400, 'FLOOR'), round(0, 2), round(0.0, 2, 'UP')]", mapOf("z" to 0.0)))
        // The precision is read before zero is given back: a null one gives null, and a negative one from data fails, under an
        // aggregate too, where it is written out where it is read.
        assertEquals(
            listOf(listOf(null, null, null, null), listOf(null, null, null, null)),
            query("MATCH (n:Round) WHERE n.x = 0 RETURN [round(0.0, null), round(0, null, 'HALF_UP'), round(n.x, n.none), round(n.x, n.none, 'UP')]"),
        )
        seed("CREATE (:Round {x: 0.0, r: -2})")
        listOf(
            "UNWIND [0.0, 0.0] AS x WITH x, -2 AS r RETURN r, round(sum(x), r)",
            "UNWIND [0.0, 0.0] AS x WITH x, -2 AS r RETURN r, round(sum(x), r, 'UP')",
            "MATCH (n:Round) WHERE n.r IS NOT NULL WITH n.x AS x, n.r AS r RETURN r, round(sum(x), r)",
            "MATCH (n:Round) WHERE n.r IS NOT NULL WITH n.x AS x, n.r AS r RETURN r, round(min(x), r, 'HALF_UP')",
        ).forEach { statement ->
            val failed = assertThrows<Exception>(statement) { query(statement) }.message!!
            if (compiles) assertTrue(failed.contains("round() takes a precision from 0 to 2147483647, as in Neo4j."), "$statement: $failed")
        }
    }

    @Test
    fun `an integer sum past a long's range is a float, as on Neo4j, and one in range a long`() {
        // #339: Oracle's NUMBER and Postgres's numeric sum exactly, and gave toString(sum(x)) as an integer past a long's range.
        // A sum past the range is a float there now, as on Neo4j, and on SQLite, whose sum() failed where a running total passed it (liberation-data/drivine-cypher-spec#843).
        clear()
        seed("CREATE (:S {k: 'a', x: 9223372036854775807}), (:S {k: 'a', x: 1}), (:S {k: 'b', x: 1}), (:S {k: 'b', x: 2})")
        fun kinds(value: Any?): Any? = if (value is List<*>) value.map(::kinds) else value?.let { it to it::class.simpleName }
        // Oracle writes every double's text from 17 digits, toString(2.0 ^ 63) as 9.2233720368547758E18, where Java writes
        // the fewest that tell it apart: a sum past the range is written as Oracle writes the double it is.
        fun text(double: String) = if (pm.type == DatabaseType.ORACLE) query("RETURN toString($double)").single() else double
        val past = listOf(
            "UNWIND [9223372036854775807, 1] AS x RETURN [sum(x), toString(sum(x))]" to listOf(9.223372036854776E18, text("9.223372036854776E18")),
            "UNWIND [-9223372036854775807, -2] AS x RETURN [sum(x), toString(sum(x))]" to listOf(-9.223372036854776E18, text("-9.223372036854776E18")),
            "UNWIND [9223372036854775807, 9223372036854775807] AS x RETURN [sum(x), toString(sum(x))]" to listOf(1.8446744073709552E19, text("1.8446744073709552E19")),
            "UNWIND [9223372036854775807, 9223372036854775807, 1] AS x RETURN sum(DISTINCT x)" to 9.223372036854776E18,
            "UNWIND [9223372036854775807, 1] AS x WITH sum(x) AS s RETURN [s, toString(s), s > 0]" to listOf(9.223372036854776E18, text("9.223372036854776E18"), true),
            "MATCH (n:S) WITH n.k AS k, sum(n.x) AS s ORDER BY k RETURN collect([k, s, toString(s)])" to listOf(listOf("a", 9.223372036854776E18, text("9.223372036854776E18")), listOf("b", 3L, "3")),
        )
        // Past the range on the way and back in it at the end. Neo4j goes on as a double from the row where a long would
        // overflow, so its answer follows the order the rows come in: a float for these, and a long for [MAX, -1, 1] below.
        // SQL keeps no order, so each SQL store tells the total alone, and gives a long.
        val back = listOf(
            "UNWIND [9223372036854775807, 1, -1] AS x RETURN [sum(x), toString(sum(x))]"
                to (listOf(9.223372036854776E18, "9.223372036854776E18") to listOf(Long.MAX_VALUE, "9223372036854775807")),
            "UNWIND [9223372036854775807, 9223372036854775807, -9223372036854775807, -9223372036854775807] AS x RETURN sum(x)" to (0.0 to 0L),
            "UNWIND [-9223372036854775807, -2, 4] AS x RETURN [sum(x), toString(sum(x))]"
                to (listOf(-9.223372036854776E18, "-9.223372036854776E18") to listOf(-9223372036854775805L, "-9223372036854775805")),
        )
        val within = listOf(
            "UNWIND [9223372036854775806, 1] AS x RETURN [sum(x), toString(sum(x))]" to listOf(Long.MAX_VALUE, "9223372036854775807"),
            "UNWIND [-9223372036854775807, -1] AS x RETURN [sum(x), toString(sum(x))]" to listOf(Long.MIN_VALUE, "-9223372036854775808"),
            "UNWIND [9223372036854775807, -1, 1] AS x RETURN sum(x)" to Long.MAX_VALUE,
            "UNWIND [9223372036854775807, 9223372036854775807] AS x RETURN sum(DISTINCT x)" to Long.MAX_VALUE,
            "UNWIND [9223372036854775807, -1] AS x RETURN sum(x)" to Long.MAX_VALUE - 1,
            "UNWIND [] AS x RETURN [sum(x), toString(sum(x))]" to listOf(0L, "0"),
            "MATCH (n:S) WHERE n.k = 'b' RETURN sum(n.x)" to 3L,
        )
        val neo4j = pm.type == DatabaseType.NEO4J
        val expected = within + past + back.map { (statement, value) -> statement to if (neo4j) value.first else value.second }
        // Each that differs, so a store's every difference shows at once.
        val differing = expected.mapNotNull { (statement, value) ->
            val given = kinds(query(statement).single())
            if (given == kinds(value)) null else "$statement: $given, not ${kinds(value)}"
        }
        assertEquals(emptyList(), differing)
    }

    @Test
    fun `an aggregate of floats gives a float, whole or not, and a sum of integers an integer`() {
        // #304: Oracle's NUMBER keeps no kind, so a sum of floats that was whole came back an integer there. Each value is
        // checked with its kind: 2.0 is not 2.
        clear()
        seed("CREATE (:F {k: 'a', x: 0.5}), (:F {k: 'a', x: 1.0}), (:F {k: 'a', x: 0.5}), (:F {k: 'b', x: 1}), (:F {k: 'b', x: 2})")
        fun kinds(value: Any?): Any? = if (value is List<*>) value.map(::kinds) else value?.let { it to it::class.simpleName }
        val cases = listOf(
            "UNWIND [0.5, 1.0, 0.5] AS x RETURN sum(x)" to 2.0,
            "UNWIND [1, 1.0] AS x RETURN sum(x)" to 2.0,
            "UNWIND [1, 0.5, 0.5] AS x RETURN sum(x)" to 2.0,
            "UNWIND [1, 2] AS x RETURN sum(x)" to 3L,
            "UNWIND [] AS x RETURN sum(x)" to 0L,
            "UNWIND [1.0, 1.0] AS x RETURN sum(DISTINCT x)" to 1.0,
            // Summed as doubles: past a NUMBER's range, 1e300 is no NUMBER.
            "UNWIND [1e300, 1.0] AS x RETURN sum(x)" to 1e300,
            // An integer among floats is summed as a double too, as Neo4j sums it, and a computed float is one.
            "UNWIND [9223372036854775807, 0.5] AS x RETURN sum(x)" to 9.223372036854776E18,
            "UNWIND [0.5, 2] AS x RETURN sum(x * 10)" to 25.0,
            "UNWIND [0.5, 1.5] AS x RETURN avg(x)" to 1.0,
            "UNWIND [1, 3] AS x RETURN avg(x)" to 2.0,
            "UNWIND [] AS x RETURN avg(x)" to null,
            "UNWIND [2.0, 3.5] AS x RETURN min(x)" to 2.0,
            "UNWIND [2.0, 1.5] AS x RETURN max(x)" to 2.0,
            "UNWIND [1, 2.0] AS x RETURN max(x)" to 2.0,
            "UNWIND [0.5, 1.0, 0.5] AS x RETURN [toString(sum(x)), sum(x) + 1, sum(x) * 2]" to listOf("2.0", 3.0, 4.0),
            "UNWIND [['a', 0.5], ['a', 1.5], ['b', 1], ['b', 1]] AS r WITH r[0] AS k, r[1] AS x WITH k, [sum(x), avg(x), min(x), max(x)] AS a ORDER BY k RETURN collect(a)"
                to listOf(listOf(2.0, 1.0, 0.5, 1.5), listOf(2L, 1.0, 1L, 1L)),
            "MATCH (n:F) WITH n.k AS k, sum(n.x) AS s ORDER BY k RETURN collect(s)" to listOf(2.0, 3L),
            "MATCH (n:F) WHERE n.k = 'a' AND n.x = 1.0 RETURN sum(n.x)" to 1.0,
        ).map { (statement, value) -> Triple(statement, emptyMap<String, Any?>(), value) } + listOf(
            // Parameters: a whole float is bound so it stays one, and a fraction is a number on Oracle.
            listOf(0.5, 1.0, 0.5) to 2.0, listOf(0.5, 0.5) to 1.0, listOf(1.0) to 1.0, listOf(2L, 3L) to 5L,
            // Oracle writes a fraction of more than 40 digits with an exponent and no point.
            listOf(1e-41, -1e-41) to 0.0,
        ).map { (xs, sum) -> Triple("UNWIND \$xs AS x RETURN sum(x)", mapOf("xs" to xs), sum) }
        // Each that differs, so a store's every difference shows at once.
        val differing = cases.mapNotNull { (statement, parameters, value) ->
            val given = kinds(query(statement, parameters).single())
            if (given == kinds(value)) null else "$statement $parameters: $given, not ${kinds(value)}"
        }
        assertEquals(emptyList(), differing)
        // A percentile is compiled to SQL (drivine-cypher-spec#741): a value it picks keeps its kind, an integer one.
        listOf(
            "UNWIND [2.0, 3.0] AS x RETURN percentileDisc(x, 0.5)" to 2.0,
            "UNWIND [1.0, 3.0] AS x RETURN percentileCont(x, 0.5)" to 2.0,
            "UNWIND [1, 3] AS x RETURN percentileDisc(x, 0.5)" to 1L,
        ).forEach { (statement, value) -> assertEquals(kinds(value), kinds(query(statement).single()), statement) }
        // Not compiled to SQL yet, so they give no integer for a float.
        listOf(
            "UNWIND [1.0, 3.0] AS x RETURN stDevP(x)" to 1.0,
            "UNWIND [1.0, 3.0] AS x RETURN stDev(x)" to 1.4142135623730951,
        ).forEach { (statement, value) ->
            if (compiles) {
                val failed = assertThrows<Exception>(statement) { query(statement) }.message!!
                assertTrue(failed.contains("is Cypher, and is not compiled to SQL yet."), "$statement: $failed")
            } else {
                assertEquals(kinds(value), kinds(query(statement).single()), statement)
            }
        }
    }


    @Test
    fun `min() and max() of lists the statement makes compare them item by item, whatever their lengths`() {
        // Not in the spec yet: a nested list (#220). The spec holds DISTINCT and the grouping WITH from v0.6.3.
        assertEquals(listOf(listOf(listOf(listOf(1L), listOf(2L)), listOf(listOf(3L)))), query("UNWIND [[[1, 2]], [[3]], [[1], [2]]] AS xs RETURN [min(xs), max(xs)]"))
        assertEquals(listOf(listOf(listOf(1L, 5L), listOf(10L))), query("UNWIND [[2], [1, 5], [1, 5], [10]] AS xs RETURN [min(DISTINCT xs), max(DISTINCT xs)]"))
        assertEquals(
            listOf(listOf(false, listOf(2L, 1L), listOf(3L)), listOf(true, listOf(0L, 9L, 9L), listOf(1L, 2L))),
            query("UNWIND [[1, 2], [3], [0, 9, 9], [2, 1]] AS xs WITH xs[0] < 2 AS k, min(xs) AS lo, max(xs) AS hi RETURN k, lo, hi ORDER BY k"),
        )
        // The least and the greatest moment still, whatever their offsets.
        assertEquals(
            listOf(listOf("2020-01-01T00:30:00+02:00", "2020-01-01T00:00:00+01:00")),
            query("UNWIND [datetime('2020-01-01T00:00+01:00'), datetime('2020-01-01T00:30+02:00')] AS x RETURN [toString(min(x)), toString(max(x))]"),
        )
        // Oracle puts a null item first and a number before a text (#205).
        if (pm.type == DatabaseType.ORACLE) return
        assertEquals(listOf(listOf(listOf("a", 1L), listOf(1L, "a"))), query("UNWIND [[1, 'a'], ['a', 1], [true]] AS xs RETURN [min(xs), max(xs)]"))
        assertEquals(listOf(listOf(listOf(1L), listOf(null))), query("UNWIND [[1, null], [1], [null], null] AS xs RETURN [min(xs), max(xs)]"))
    }

    @Test
    fun `a list of zoned values worked out with temporal arithmetic, by a comprehension or collect(), sorts as the moments they are`() {
        // Beside the spec's case since v0.6.18 (#199): its long list is worked out from one moment, not from a CASE, and it
        // has no list collect() gathers of them. As text, 10:00+02:00 (08:00 UTC) sorts after 09:00Z: k = 0's start at 08:00 UTC.
        val (a, b) = listOf("datetime('2024-03-15T10:00:00+02:00')", "datetime('2024-03-15T09:00:00Z')")
        val at = "CASE k WHEN 0 THEN $a ELSE $b END"
        assertEquals(listOf(0L, 1L), query("UNWIND [0, 1] AS k WITH k, [x IN range(1, 200) | $at + duration({minutes: x})] AS l RETURN k ORDER BY l"))
        assertEquals(listOf(0L, 1L), query("UNWIND [0, 1] AS k UNWIND range(1, 3) AS x WITH k, $at + duration({minutes: x}) AS t WITH k, collect(t) AS l RETURN k ORDER BY l"))
    }

    @Test
    fun `a list of zoned values sorts as their moments however it was made, and an empty list or a null item sorts as Cypher puts it`() {
        // Beside the spec's case since v0.6.17 (#199). By moment 10:00+02:00, 08:30Z, 09:00Z; as text 08:30Z, 09:00Z, 10:00+02:00.
        val (a, b, c) = listOf("datetime('2024-03-15T10:00:00+02:00')", "datetime('2024-03-15T09:00:00Z')", "datetime('2024-03-15T08:30:00Z')")
        val hours = listOf(10L, 8L, 9L)
        fun sorted(by: String, list: String = "[[t]]") = query("UNWIND [$b, $a, $c] AS t WITH t, $list AS l RETURN t.hour ORDER BY $by")
        // Taken from a list of lists, by an index, head(), last(), a slice, reverse(), tail() and a comprehension.
        for (by in listOf("l[0]", "head(l)", "last(l)", "l[0..1]", "reverse(l)", "[x IN l WHERE x IS NOT NULL]", "[x IN l | x]")) {
            assertEquals(hours, sorted(by), by)
        }
        assertEquals(hours, sorted("tail(l)", "[[t], [t]]"))
        // Made by a CASE, collect(DISTINCT), a UNION, and a comprehension over nodes or a pattern.
        assertEquals(hours, sorted("CASE WHEN t IS NOT NULL THEN [t] END"))
        assertEquals(hours, query("UNWIND [$b, $a, $c] AS t WITH t.hour AS h, collect(DISTINCT [t]) AS l RETURN h ORDER BY l"))
        assertEquals(
            hours,
            query("CALL { UNWIND [$b] AS t RETURN [[t]] AS l UNION UNWIND [$a, $c] AS t RETURN [[t]] AS l } RETURN l[0][0].hour ORDER BY l"),
        )
        clear()
        seed(
            """
            CREATE (:CyZoned {h: 10})-[:AT]->(:CyZonedAt {at: '2024-03-15T10:00:00+02:00'}),
                   (:CyZoned {h: 9})-[:AT]->(:CyZonedAt {at: '2024-03-15T09:00:00Z'}),
                   (:CyZoned {h: 8})-[:AT]->(:CyZonedAt {at: '2024-03-15T08:30:00Z'})
            """,
        )
        assertEquals(hours, query("MATCH (z:CyZoned) RETURN z.h ORDER BY [(z)-[:AT]->(w) | [datetime(w.at)]]"))
        assertEquals(hours, query("MATCH (z:CyZoned)-[:AT]->(w) WITH z, collect(w) AS ws RETURN z.h ORDER BY [n IN ws | [datetime(n.at)]]"))
        // The empty list first, then a list of a moment, then a null item or no list; as items of a list too.
        val ordered = listOf(2L, 1L, 3L)
        val empty = "[i IN [$a] WHERE false]"
        assertEquals(ordered, query("UNWIND [1, 2, 3] AS k WITH k, CASE k WHEN 1 THEN [$a] WHEN 2 THEN $empty END AS l RETURN k ORDER BY l"))
        assertEquals(ordered.reversed(), query("UNWIND [1, 2, 3] AS k WITH k, CASE k WHEN 1 THEN [$a] WHEN 2 THEN $empty END AS l RETURN k ORDER BY l DESC"))
        assertEquals(ordered, query("UNWIND [1, 2, 3] AS k WITH k, [CASE k WHEN 1 THEN [$a] WHEN 2 THEN $empty END] AS l RETURN k ORDER BY l"))
        assertEquals(ordered.reversed(), query("UNWIND [1, 2, 3] AS k WITH k, [CASE k WHEN 1 THEN [$a] WHEN 2 THEN $empty END] AS l RETURN k ORDER BY l DESC"))
        // Two lists of lists of them put together, and min() or max() of lists of them, grouped.
        assertEquals(hours, sorted("l + l"))
        assertEquals(hours, query("UNWIND [$b, $a, $c] AS t WITH t.hour AS h, min([t]) AS m RETURN h ORDER BY m"))
        assertEquals(hours, query("UNWIND [$b, $a, $c] AS t WITH t.hour AS h, max([[t]]) AS m RETURN h ORDER BY m"))
        // Carried past a write, as a list and as a list of lists.
        assertEquals(hours, query("UNWIND [$b, $a, $c] AS t WITH t, [t] AS l CREATE (:CyZonedWrite) RETURN t.hour ORDER BY l"))
        assertEquals(hours, query("UNWIND [$b, $a, $c] AS t WITH t, [[t]] AS l CREATE (:CyZonedWrite) RETURN t.hour ORDER BY l"))
        // Read from the row a write works its value out of (#326's rowKeys), in a subquery that sorts them.
        assertEquals(
            listOf(1L),
            query(
                "UNWIND [$b, $a, $c] AS t WITH collect([t]) AS ls CREATE (n:CyZonedWrite) " +
                    "SET n.first = COUNT { UNWIND ls AS l WITH l ORDER BY l LIMIT 1 WITH l WHERE l[0].hour = 10 RETURN l } RETURN n.first",
            ),
        )
        // After a term whose kind is open, which sorts by its kind first (#308): the text before the numbers, then by moment.
        assertEquals(listOf(8L, 10L, 9L), query("UNWIND [$b, $a, $c] AS t WITH t, [t] AS l, CASE t.hour WHEN 8 THEN 'x' ELSE 1 END AS o RETURN t.hour ORDER BY o, l"))
        assertEquals(listOf(9L, 10L, 8L), query("UNWIND [$b, $a, $c] AS t WITH t, [t] AS l, CASE t.hour WHEN 8 THEN 'x' ELSE 1 END AS o RETURN t.hour ORDER BY o DESC, l DESC"))
    }

    @Test
    fun `a list of temporal values worked out on each row is read item by item, in order, on its own row, wherever it is read`() {
        // Not in the spec yet: Oracle reads such a list by its places, not with JSON_TABLE (#331). Of 0, 1 and 2 items, at 10:01, 10:02.
        val at = "localdatetime('2024-03-15T10:00:00')"
        val rows = "UNWIND [0, 1, 2] AS k WITH k, [i IN range(1, k) | $at + duration({minutes: i})] AS l"
        fun minute(m: Int) = "localdatetime('2024-03-15T10:0$m:00')"
        // A comprehension, an IN, the quantifiers, and the list read twice in one statement.
        assertEquals(
            listOf(listOf(0L, emptyList<Long>(), false, false, true, true, false), listOf(1L, listOf(1L), true, false, true, false, true), listOf(2L, listOf(1L, 2L), true, true, true, false, true)),
            query("$rows RETURN k, [x IN l | x.minute], ${minute(1)} IN l, ${minute(2)} IN l, all(x IN l WHERE x.minute <= k), none(x IN l WHERE x.minute = k), single(x IN l WHERE x.minute = 1) ORDER BY k"),
        )
        // A comprehension within one over the outer item and the row, in order.
        assertEquals(
            listOf(emptyList(), listOf(listOf(1L, 2L)), listOf(listOf(1L, 3L), listOf(2L, 4L))),
            query("$rows RETURN [x IN l | [y IN [x, x + duration({minutes: k})] | y.minute]] ORDER BY k"),
        )
        // An IN over another row's value: each pair whose minute is in the list.
        assertEquals(listOf(listOf(1L, listOf(1L)), listOf(2L, listOf(1L, 2L))), query("$rows UNWIND [1, 2] AS j WITH k, j, l WHERE $at + duration({minutes: j}) IN l WITH k, j ORDER BY j RETURN k, collect(j) ORDER BY k"))
        // Null and a null item: no list, and a null that is compared.
        assertEquals(
            listOf(listOf(0L, null, null), listOf(1L, listOf(1L), true), listOf(2L, null, null)),
            query("$rows WITH k, CASE WHEN k = 1 THEN l END AS m RETURN k, [x IN m | x.minute], any(x IN m WHERE x.minute = 1) ORDER BY k"),
        )
        assertEquals(
            listOf(listOf(0L, emptyList<Long>(), false), listOf(1L, listOf(null), null), listOf(2L, listOf(null, 2L), null)),
            query("UNWIND [0, 1, 2] AS k WITH k, [i IN range(1, k) | CASE WHEN i > 1 THEN $at + duration({minutes: i}) END] AS l RETURN k, [x IN l | x.minute], ${minute(1)} IN l ORDER BY k"),
        )
        // A slice, from either end, an UNWIND, and a CALL { … }.
        assertEquals(listOf(listOf(emptyList<Long>(), emptyList<Long>()), listOf(emptyList(), listOf(1L)), listOf(listOf(2L), listOf(2L))), query("$rows RETURN [x IN l[1..] | x.minute], [x IN l[-1..] | x.minute] ORDER BY k"))
        assertEquals(listOf(listOf(1L, listOf(1L)), listOf(2L, listOf(1L, 2L))), query("$rows UNWIND l AS t RETURN k, collect(t.minute) ORDER BY k"))
        assertEquals(listOf(listOf(0L, 0L), listOf(1L, 1L), listOf(2L, 2L)), query("$rows CALL { WITH l UNWIND l AS t RETURN count(t) AS c } RETURN k, c ORDER BY k"))
        // On each side of a UNION, and a list of such lists.
        assertEquals(
            setOf(emptyList(), listOf(1L), listOf(1L, 2L), listOf(2L, 1L)),
            query("$rows RETURN [x IN l | x.minute] AS ms UNION $rows RETURN [x IN reverse(l) | x.minute] AS ms").toSet(),
        )
        assertEquals(listOf(listOf(0L, 0L), listOf(1L, 1L), listOf(2L, 2L)), query("$rows WITH k, [l, l] AS ll RETURN [x IN ll | size(x)][1], size([x IN ll[0] WHERE x.minute > 0]) ORDER BY k"))
        // collect(DISTINCT …) of such lists, and of their items, each once where first.
        val twice = "UNWIND [2, 1, 2] AS k WITH k, [i IN range(1, k) | $at + duration({minutes: i})] AS l"
        assertEquals(listOf(listOf(listOf(1L, 2L), listOf(1L))), query("$twice WITH collect(DISTINCT l) AS ls RETURN [x IN ls | [y IN x | y.minute]]"))
        assertEquals(listOf(listOf(1L, 2L)), query("$twice UNWIND l AS t WITH collect(DISTINCT t) AS ts RETURN [x IN ts | x.minute]"))
        // A list that holds a null is kept once, as Cypher keeps it; zoned values of one moment and two offsets are not equal in
        // Cypher, so each is kept, in the order first seen.
        val nulls = "UNWIND [2, 1, 2, 1] AS k WITH k, [i IN range(1, k) | CASE WHEN i > 1 THEN $at + duration({minutes: i}) END] AS l"
        assertEquals(listOf(listOf(listOf(null, 2L), listOf(null))), query("$nulls WITH collect(DISTINCT l) AS ls RETURN [x IN ls | [y IN x | y.minute]]"))
        val zoned = "UNWIND [0, 1, 2] AS k WITH k, [i IN range(1, 2) | datetime(CASE k WHEN 1 THEN '2024-03-15T10:00:00+02:00' ELSE '2024-03-15T08:00:00Z' END) + duration({minutes: i})] AS l"
        assertEquals(listOf(listOf(listOf(8L, 8L), listOf(10L, 10L))), query("$zoned WITH collect(DISTINCT l) AS ls RETURN [x IN ls | [y IN x | y.hour]]"))
        assertEquals(listOf(listOf(8L, 8L, 10L, 10L)), query("$zoned UNWIND l AS t WITH collect(DISTINCT t) AS ts RETURN [x IN ts | x.hour]"))
    }

    @Test
    fun `a coalesce of a list of temporal values worked out on each row, and lists or maps that hold such a list deeper, read item by item`() {
        // Not in the spec yet: Oracle reads these by their places too, not with JSON_TABLE (#347). Of 0, 1 and 2 items, at 10:01, 10:02.
        val at = "localdatetime('2024-03-15T10:00:00')"
        val rows = "UNWIND [0, 1, 2] AS k WITH k, [i IN range(1, k) | $at + duration({minutes: i})] AS l"
        assertEquals(
            listOf(listOf(0L, emptyList<Long>(), 0L), listOf(1L, listOf(1L), 1L), listOf(2L, listOf(1L, 2L), 2L)),
            query("$rows RETURN k, [x IN coalesce(l, []) | x.minute], size([x IN coalesce(l, []) WHERE x IS NOT NULL]) ORDER BY k"),
        )
        assertEquals(
            listOf(listOf(0L, emptyList<Long>()), listOf(1L, listOf(1L)), listOf(2L, emptyList<Long>())),
            query("$rows WITH k, CASE WHEN k = 1 THEN l END AS m RETURN k, [x IN coalesce(m, []) | x.minute] ORDER BY k"),
        )
        // collect(DISTINCT …) of lists of lists, and of lists of maps, that hold such a list, each once where first.
        val twice = "UNWIND [2, 1, 2] AS k WITH k, [i IN range(1, k) | $at + duration({minutes: i})] AS l"
        assertEquals(
            listOf(listOf(listOf(listOf(1L, 2L), listOf(1L, 2L)), listOf(listOf(1L), listOf(1L)))),
            query("$twice WITH collect(DISTINCT [l, l]) AS ls RETURN [x IN ls | [y IN x | [z IN y | z.minute]]]"),
        )
        assertEquals(listOf(listOf(listOf(1L, 2L), listOf(1L))), query("$twice WITH collect(DISTINCT [x IN l | [x]]) AS ls RETURN [x IN ls | [y IN x | y[0].minute]]"))
        assertEquals(
            listOf(listOf(listOf(listOf(1L, null), listOf(2L, null)), listOf(listOf(1L, null)))),
            query("$twice WITH collect(DISTINCT [x IN l | [x, null]]) AS ls RETURN [x IN ls | [y IN x | [y[0].minute, y[1]]]]"),
        )
        assertEquals(listOf(listOf(2L, 1L)), query("$twice WITH k, [l, l] AS ll WITH collect(DISTINCT ll) AS lls RETURN [x IN lls | size(x[0])]"))
        assertEquals(listOf(listOf(listOf(1L, 2L), listOf(1L))), query("$twice WITH collect(DISTINCT [x IN l | {t: x}]) AS ms RETURN [x IN ms | [y IN x | y.t.minute]]"))
        assertEquals(listOf(listOf(1L, listOf(1L)), listOf(2L, listOf(1L, 2L))), query("$rows UNWIND [x IN l | {t: x}] AS m RETURN k, collect(m.t.minute) ORDER BY k"))
        // A list taken back out of a map that holds it.
        assertEquals(listOf(listOf(0L, emptyList<Long>()), listOf(1L, listOf(1L)), listOf(2L, listOf(1L, 2L))), query("$rows WITH k, {l: l} AS m RETURN k, [x IN m.l | x.minute] ORDER BY k"))
        // An item a quantifier takes from a list of such lists, and a coalesce in a list worked out item by item that is a temporal value or a number.
        assertEquals(listOf(listOf(0L, false), listOf(1L, false), listOf(2L, true)), query("$rows WITH k, [l, l] AS ll RETURN k, any(x IN ll WHERE size([y IN x WHERE y.minute = 2]) > 0) ORDER BY k"))
        assertEquals(
            listOf(listOf(0L, emptyList<Long>()), listOf(1L, listOf(1L)), listOf(2L, listOf(1L, 2L))),
            query("UNWIND [0, 1, 2] AS k WITH k, [i IN range(1, k) | coalesce(CASE WHEN k > 5 THEN k END, $at + duration({minutes: i}))] AS l RETURN k, [x IN l | x.minute] ORDER BY k"),
        )
        // Such a list a reduce gives, one at a map's key a temporal value's field is named for, and the keys of a map that holds one.
        val each = listOf(listOf(0L, emptyList<Long>()), listOf(1L, listOf(1L)), listOf(2L, listOf(1L, 2L)))
        assertEquals(each, query("$rows WITH k, reduce(acc = [], x IN l | acc + [x]) AS m RETURN k, [x IN m | x.minute] ORDER BY k"))
        assertEquals(each, query("$rows WITH k, {minute: l} AS m RETURN k, [x IN m.minute | x.minute] ORDER BY k"))
        assertEquals(listOf(listOf(0L, listOf("l")), listOf(1L, listOf("l")), listOf(2L, listOf("l"))), query("$rows WITH k, {l: l} AS m RETURN k, keys(m) ORDER BY k"))
        // A list of a number and a temporal value sorts, and is searched with IN, as Cypher has it.
        val mixed = "UNWIND [[2, $at + duration({minutes: 2})], [1, $at], [2, $at + duration({minutes: 1})]] AS l"
        assertEquals(
            listOf(listOf(1L, 0L, false, false), listOf(2L, 1L, true, true), listOf(2L, 2L, false, true)),
            query("$mixed RETURN l[0], l[1].minute, $at + duration({minutes: 1}) IN l, 2 IN l ORDER BY l"),
        )
    }

    @Test
    fun `a list of temporal values a WITH takes out of an unwound map is read item by item, in order, on its own row`() {
        // Not in the spec yet: Oracle reads such a list by its places, not with JSON_TABLE (#369). Of 0, 1 and 2 items, at 10:01, 10:02.
        val at = "localdatetime('2024-03-15T10:00:00')"
        val list = "[i IN range(1, k) | $at + duration({minutes: i})]"
        val each = listOf(listOf(0L, emptyList<Long>()), listOf(1L, listOf(1L)), listOf(2L, listOf(1L, 2L)))
        assertEquals(each, query("UNWIND [0, 1, 2] AS k WITH k, [{l: $list}] AS ms UNWIND ms AS t WITH k, t.l AS l RETURN k, [x IN l | x.minute] ORDER BY k"))
        assertEquals(each, query("UNWIND [0, 1, 2] AS k WITH k, $list AS l0 UNWIND [{l: l0}] AS t WITH k, t.l AS l RETURN k, [x IN l | x.minute] ORDER BY k"))
        // A map two levels down, and a list of two maps.
        assertEquals(
            each,
            query("UNWIND [0, 1, 2] AS k WITH k, [{m: {l: $list}}] AS ms UNWIND ms AS t WITH k, t.m AS m WITH k, m.l AS l RETURN k, [x IN l | x.minute] ORDER BY k"),
        )
        assertEquals(
            listOf(listOf(0L, emptyList<Long>()), listOf(0L, emptyList<Long>()), listOf(1L, listOf(1L)), listOf(1L, listOf(11L)), listOf(2L, listOf(1L, 2L)), listOf(2L, listOf(11L, 12L))),
            query(
                "UNWIND [0, 1, 2] AS k WITH k, [{l: $list}, {l: [i IN range(1, k) | $at + duration({minutes: 10 + i})]}] AS ms UNWIND ms AS t " +
                    "WITH k, t.l AS l RETURN k, [x IN l | x.minute] AS m ORDER BY k, m",
            ),
        )
        // After a write.
        clear()
        assertEquals(
            each,
            query("UNWIND [0, 1, 2] AS k WITH k, [{l: $list}] AS ms UNWIND ms AS t CREATE (:CyUnwoundTemporals) WITH k, t.l AS l RETURN k, [x IN l | x.minute] ORDER BY k"),
        )
        assertEquals(listOf(3L), query("MATCH (n:CyUnwoundTemporals) RETURN count(n)"))
    }

    @Test
    fun `zoned, duration and partly null lists out of an unwound map, and a list of numbers beside one, are read item by item too`() {
        // Not in the spec yet (#369). Zoned values compare by their moments: 10:02+02:00 alone is past 08:01:30Z.
        val zoned = "[i IN range(1, k) | datetime('2024-03-15T10:00:00+02:00') + duration({minutes: i})]"
        assertEquals(
            listOf(listOf(0L, emptyList<Long>(), 0L), listOf(1L, listOf(1L), 0L), listOf(2L, listOf(1L, 2L), 1L)),
            query("UNWIND [0, 1, 2] AS k WITH k, [{l: $zoned}] AS ms UNWIND ms AS t WITH k, t.l AS l RETURN k, [x IN l | x.minute], size([x IN l WHERE x > datetime('2024-03-15T08:01:30Z')]) ORDER BY k"),
        )
        val durations = "[i IN range(1, k) | duration({minutes: i})]"
        assertEquals(
            listOf(listOf(0L, emptyList<Long>()), listOf(1L, listOf(1L)), listOf(2L, listOf(1L, 2L))),
            query("UNWIND [0, 1, 2] AS k WITH k, [{l: $durations}] AS ms UNWIND ms AS t WITH k, t.l AS l RETURN k, [x IN l | x.minutes] ORDER BY k"),
        )
        val partlyNull = "[i IN range(1, k) | CASE i WHEN 1 THEN null ELSE localdatetime('2024-03-15T10:00:00') + duration({minutes: i}) END]"
        assertEquals(
            listOf(listOf(0L, emptyList<Long>(), 0L), listOf(1L, listOf(null), 0L), listOf(2L, listOf(null, 2L), 1L)),
            query("UNWIND [0, 1, 2] AS k WITH k, [{l: $partlyNull}] AS ms UNWIND ms AS t WITH k, t.l AS l RETURN k, [x IN l | x.minute], size([x IN l WHERE x IS NOT NULL]) ORDER BY k"),
        )
        // Numbers beside such a list in the map, and the list read two levels down in one WITH.
        val local = "[i IN range(1, k) | localdatetime('2024-03-15T10:00:00') + duration({minutes: i})]"
        assertEquals(
            listOf(listOf(0L, emptyList<Long>(), emptyList<Long>()), listOf(1L, listOf(1L), emptyList<Long>()), listOf(2L, listOf(1L, 2L), listOf(2L))),
            query("UNWIND [0, 1, 2] AS k WITH k, [{l: $local, n: range(1, k)}] AS ms UNWIND ms AS t WITH k, t.l AS l, t.n AS n RETURN k, [x IN l | x.minute], [x IN n WHERE x > 1] ORDER BY k"),
        )
        assertEquals(
            listOf(listOf(0L, emptyList<Long>()), listOf(1L, listOf(1L)), listOf(2L, listOf(1L, 2L))),
            query("UNWIND [0, 1, 2] AS k WITH k, [{m: {l: $local}}] AS ms UNWIND ms AS t WITH k, t.m.l AS l RETURN k, [x IN l | x.minute] ORDER BY k"),
        )
    }

    @Test
    fun `a negative precision from data fails only on a row that reads it, in a WHERE and an aggregate too, with the compiler's message`() {
        // The spec reads a precision from data since v0.6.4; here, in a WHERE and an aggregate, and on rows filtered out.
        clear()
        seed("CREATE (:Round {r: -2, k: 1}), (:Round {r: 1, k: 2})")
        listOf(
            "MATCH (n:Round) RETURN round(1234.5, n.r)",
            "MATCH (n:Round) WHERE round(1234.5, n.r) > 0 RETURN n.k",
            "MATCH (n:Round) RETURN sum(round(1234.5, n.r))",
            "MATCH (n:Round) RETURN collect(round(1234.5, n.r, 'HALF_UP'))",
            // A constant the compiler does not read as given is worked out by the store, as one from data.
            "RETURN round(1234.5, 1 - 3)",
            "RETURN round(1234.5, toInteger('-2'))",
            // An integer is a number too, whose kind each store names apart from a float's.
            "MATCH (n:Round) WHERE n.k = 1 RETURN round(n.k, n.r)",
            "MATCH (n:Round) WHERE n.k = 1 RETURN round(n.k, n.r, 'UP')",
        ).forEach { statement ->
            val failed = assertThrows<Exception>(statement) { query(statement) }.message!!
            if (compiles) assertTrue(failed.contains("round() takes a precision from 0 to 2147483647, as in Neo4j."), failed)
        }
        assertEquals(listOf(1234.5), query("MATCH (n:Round) WHERE n.r >= 0 RETURN round(1234.5, n.r)"))
        assertEquals(listOf(1234.5), query("MATCH (n:Round) WHERE n.k = 2 RETURN sum(round(1234.5, n.r))"))
        assertEquals(listOf(0.0, 1234.5), query("MATCH (n:Round) RETURN CASE WHEN n.r < 0 THEN 0.0 ELSE round(1234.5, n.r) END ORDER BY n.k"))
        assertEquals(listOf(listOf(1234.5, 1234.5)), query("RETURN [round(1234.5, 3 - 1), round(1234.5, toInteger('2'))]"))
        // A null rounds to null whatever the precision, a negative one too (#288): from data, worked out by the store, and
        // under an aggregate, where nothing is shared.
        assertEquals(listOf(listOf(null, null)), query("MATCH (n:Round) WHERE n.k = 1 RETURN [round(n.none, n.r), round(n.none, n.r, 'HALF_UP')]"))
        assertEquals(listOf(listOf(null, null, null)), query("RETURN [round(null, toInteger('-2')), round(null, toInteger('-2'), 'CEILING'), round(null, 1 - 3)]"))
        assertEquals(listOf(listOf(-2L, null, null)), query("UNWIND [null, null] AS x WITH x, -2 AS r RETURN r, round(min(x), r), round(max(x), r, 'UP')"))
        // So far below 0 that the digits a number holds past them, 10^(17 - p), would overflow Oracle's NUMBER.
        assertEquals(listOf(listOf(null, null)), query("UNWIND [-1000] AS p RETURN [round(null, p), round(null, p, 'HALF_EVEN')]"))
    }

    @Test
    fun `a precision written below 0 or past 2147483647 fails only on a row that rounds a number by it, with the compiler's message`() {
        // The spec's cases since #290 and #305, here in a WHERE, an aggregate and a CASE, on rows filtered out, and by a
        // parameter no YAML holds.
        clear()
        seed("CREATE (:Round {x: 1.5, k: 1}), (:Round {k: 2})")
        listOf(
            "MATCH (n:Round) WHERE n.k = 1 RETURN round(n.x, -2)" to emptyMap(),
            "MATCH (n:Round) WHERE round(n.x, 2147483648, 'UP') > 0 RETURN n.k" to emptyMap(),
            "MATCH (n:Round) RETURN sum(round(n.x, -\$p))" to mapOf("p" to 2),
            "MATCH (n:Round) RETURN collect(round(n.x, \$p, 'HALF_UP'))" to mapOf("p" to 1.0e20),
            "RETURN round(1.5, \$p)" to mapOf("p" to Double.POSITIVE_INFINITY),
            "RETURN round(1.5, \$p, 'UP')" to mapOf("p" to Double.NEGATIVE_INFINITY),
            "RETURN round(1.5, -9223372036854775808)" to emptyMap(),
        ).forEach { (statement, parameters) ->
            val failed = assertThrows<Exception>(statement) { query(statement, parameters) }.message!!
            if (compiles) assertTrue(failed.contains("round() takes a precision from 0 to 2147483647, as in Neo4j."), "$statement: $failed")
        }
        // A row that holds no number rounds to null, and a row the CASE does not round, or no row at all, fails nothing.
        assertEquals(listOf(listOf(null, null, null)), query("MATCH (n:Round) WHERE n.k = 2 RETURN [round(n.x, -2), round(n.x, 2147483648, 'UP'), round(n.x, \$p)]", mapOf("p" to 1.0e20)))
        assertEquals(listOf(listOf(null, null)), query("RETURN [round(null, \$p), round(null, \$p, 'FLOOR')]", mapOf("p" to Double.POSITIVE_INFINITY)))
        assertEquals(listOf(0.0, 0.0), query("MATCH (n:Round) RETURN CASE WHEN n.k > 0 THEN 0.0 ELSE round(1.5, -2) + round(n.x, 2147483648) END ORDER BY n.k"))
        assertEquals(listOf(emptyList<Any>()), query("MATCH (n:Round) WHERE n.k = 1 RETURN collect(CASE WHEN n.k = 2 THEN round(n.x, -2, 'UP') END)"))
        assertEquals(emptyList(), query("MATCH (n:Round) WHERE n.k = 3 RETURN [round(1.5, -2), round(1.5, \$p, 'UP')]", mapOf("p" to 1.0e20)))
        assertEquals(emptyList(), query("UNWIND [] AS x RETURN round(1.5, -2)"))
        // Nor in an ORDER BY whose round() reads nothing of the row. Not in a WHERE: Neo4j may test a condition that reads
        // nothing of a row before the rows' own, and Postgres does.
        assertEquals(emptyList(), query("MATCH (n:Round) WHERE n.k = 3 RETURN n.k ORDER BY round(1.5, -2), round(1.5, \$p, 'UP')", mapOf("p" to 1.0e20)))
    }

    @Test
    fun `substring(), left() and right() refuse a written float, even a whole one, and a given start or length out of range, as Neo4j does`() {
        // Beside the spec's cases since v0.6.9 (#263): a start or a length. Neo4j refuses a float it knows to be one whatever the text;
        // a bound one it cuts toward zero. It refuses one out of range only where the text is not null.
        listOf(
            Triple("RETURN left('hello', 2.7)", emptyMap<String, Any?>(), float("left", "length")),
            Triple("RETURN left('hello', 2.0)", emptyMap(), float("left", "length")),
            Triple("RETURN right('hello', -0.5)", emptyMap(), float("right", "length")),
            Triple("RETURN substring('hello', 1.0)", emptyMap(), float("substring", "start")),
            Triple("RETURN substring('hello', 1, 2.6)", emptyMap(), float("substring", "length")),
            Triple("RETURN left(null, 2.7)", emptyMap(), float("left", "length")),
            Triple("RETURN left('hello', -1)", emptyMap(), outOfRange("left", "length")),
            Triple("RETURN right('hello', -1)", emptyMap(), outOfRange("right", "length")),
            Triple("RETURN substring('hello', -1, 2)", emptyMap(), outOfRange("substring", "start")),
            Triple("RETURN substring('hello', 1, -1)", emptyMap(), outOfRange("substring", "length")),
            Triple("RETURN left('hello', 9223372036854775807)", emptyMap(), outOfRange("left", "length")),
            Triple("RETURN substring(\$t, \$s)", mapOf("t" to "hello", "s" to -1L), outOfRange("substring", "start")),
            // Bound, -1.5 is cut to -1, and 1.0E20 is past the greatest.
            Triple("RETURN left('hello', \$n)", mapOf("n" to -1.5), outOfRange("left", "length")),
            Triple("RETURN left('hello', \$n)", mapOf("n" to 1.0e20), outOfRange("left", "length")),
            // Negated, a bound number is negated before it is cut: -2.7 is -2.
            Triple("RETURN left('hello', -\$n)", mapOf("n" to 2.7), outOfRange("left", "length")),
        ).forEach { (statement, parameters, message) ->
            val failed = assertThrows<Exception>(statement) { query(statement, parameters) }
            if (compiles) assertTrue(failed.message!!.contains(message), "$statement: ${failed.message}")
        }
        assertEquals(
            listOf(listOf("he", "lo", "ello", "el", null, null, null, null, null, null, "hello", empty, empty)),
            query(
                "RETURN [left('hello', 2), right('hello', 2), substring('hello', 1), substring('hello', 1, 2), left('hello', null), substring('hello', null), " +
                    "substring('hello', 1, null), left(null, -1), right(null, -1), substring(null, 1, -1), left('hello', 10), left('hello', 0), substring('hello', 10)]",
            ),
        )
        assertEquals(
            listOf(listOf(null, "he", "he", "el", empty, null, "he", null, "h", empty)),
            query(
                "RETURN [left(\$t, \$m), left('hello', \$i), left('hello', \$f), substring('hello', \$s, \$l), left('hello', \$q), right(\$t, \$f), left('hello', \$p.f), left(\$p.none, \$m), left('hello', -\$m), left('hello', -\$q)]",
                mapOf("t" to null, "m" to -1L, "i" to 2L, "f" to 2.7, "s" to 1.7, "l" to 2.6, "q" to -0.5, "p" to mapOf("f" to 2.7)),
            ),
        )
        assertEquals(listOf("he", null), query("UNWIND \$xs AS c RETURN left('hello', c)", mapOf("xs" to listOf(2.7, null))))
        // The greatest start or length is taken: a start past the text gives the empty text, written, bound or from a list.
        assertEquals(
            listOf(listOf(empty, "hello", "hello", "ello", empty)),
            query("RETURN [substring('hello', 2147483647), left('hello', 2147483647), right('hello', 2147483647), substring('hello', 1, 2147483647), substring('hello', \$m)]", mapOf("m" to 2147483647L)),
        )
        assertEquals(listOf(empty), query("UNWIND \$xs AS s RETURN substring('hello', s)", mapOf("xs" to listOf(2147483647L))))
    }

    @Test
    fun `a start or length from data is cut toward zero, and one out of range fails only on a row that reads it, with the compiler's message`() {
        // Not in the spec yet: a start or a length read from data (#263), in a WHERE and an aggregate too, and on rows filtered out.
        clear()
        seed(
            "CREATE (:Count {k: 1, f: 2.7, w: 2.0, q: -0.5, r: -1.5, m: -1, h: 2147483647.9, hp: 2147483648.5, t: 'hello'}), " +
                "(:Count {k: 2, m: 1, t: 'hello'}), (:Count {k: 3, m: -1, r: -1.5, hp: 2147483648.5})",
        )
        listOf(
            "MATCH (n:Count) RETURN left(n.t, n.m)" to outOfRange("left", "length"),
            "MATCH (n:Count) WHERE left(n.t, n.m) = 'h' RETURN n.k" to outOfRange("left", "length"),
            "MATCH (n:Count) RETURN collect(right(n.t, n.m))" to outOfRange("right", "length"),
            "MATCH (n:Count) RETURN substring(n.t, n.m)" to outOfRange("substring", "start"),
            "MATCH (n:Count) RETURN substring(n.t, 0, n.r)" to outOfRange("substring", "length"),
            // -1.5 is cut to -1, and 2147483648.5 to past the greatest.
            "MATCH (n:Count) RETURN left(n.t, n.r)" to outOfRange("left", "length"),
            "MATCH (n:Count) RETURN left(n.t, n.hp)" to outOfRange("left", "length"),
            // Written, below 0, beside a text from data: it fails on the row whose text is not null.
            "MATCH (n:Count) RETURN left(n.t, -1)" to outOfRange("left", "length"),
            // A constant the compiler does not read as given is worked out by the store, as one from data.
            "RETURN left('hello', 1 - 3)" to outOfRange("left", "length"),
            "RETURN substring('hello', toInteger('-2'))" to outOfRange("substring", "start"),
        ).forEach { (statement, message) ->
            val failed = assertThrows<Exception>(statement) { query(statement) }.message!!
            if (compiles) assertTrue(failed.contains(message), "$statement: $failed")
        }
        assertEquals(
            listOf(listOf("he", "lo", "llo", "he", "hello", "he", null, empty)),
            query("MATCH (n:Count) WHERE n.k = 1 RETURN [left(n.t, n.f), right(n.t, n.w), substring(n.t, n.f), substring(n.t, n.q, n.f), left(n.t, n.h), left(n.t, n.f * 1), left(n.none, n.f), left(n.t, n.q)]"),
        )
        assertEquals(
            listOf(listOf(empty, "hello")),
            query("MATCH (n:Count) WHERE n.k = 1 RETURN [substring(n.t, n.h), substring(n.t, 0, n.h)]"),
        )
        // Grouped by, as a key beside an aggregate.
        assertEquals(listOf(listOf("ello", 1L)), query("MATCH (n:Count) WHERE n.k = 2 RETURN substring(n.t, n.m), count(*)"))
        // Out of range beside a null text is null, as in Neo4j, and so is a null start or length.
        assertEquals(listOf(listOf(null, null, null, null)), query("MATCH (n:Count) WHERE n.k = 3 RETURN [left(n.t, n.m), substring(n.t, n.m), left(n.t, -1), right(n.t, n.r)]"))
        // A constant out of range, which the compiler does not read as given, and one past SQL's integer: null beside a null text,
        // and not refused for the row filtered out.
        assertEquals(
            listOf(listOf(null, null, null, null)),
            query("MATCH (n:Count) WHERE n.k = 3 RETURN [left(n.t, 1 - 3), substring(n.t, 0, 1 - 3), left(n.t, n.hp), left(n.t, 2147483647 + 1)]"),
        )
        assertEquals(listOf(listOf(null, null, null)), query("MATCH (n:Count) WHERE n.k = 2 RETURN [left(n.t, n.none), substring(n.t, n.none), substring(n.t, 1, n.none)]"))
        assertEquals(listOf("none", "h", "none"), query("MATCH (n:Count) RETURN CASE WHEN n.m < 0 THEN 'none' ELSE left(n.t, n.m) END ORDER BY n.k"))
    }

    /** The empty text, on Oracle too, where the compiler gives it as the spec does (#416). */
    private val empty = ""

    /** What the compiler refuses a written float start or length [what] of [function] with. */
    private fun float(function: String, what: String) = "$function() takes an integer for its $what, not a float, as in Neo4j."

    /** What the compiler refuses a start or length [what] of [function] out of range with. */
    private fun outOfRange(function: String, what: String) = "$function() takes a $what from 0 to 2147483647, as in Neo4j."

    @Test
    fun `a sum of a text the statement makes and a text or a float gives the text Cypher writes`() {
        // A side the statement makes a text is written as its own text on a SQL store (#268); a float beside it still as toString writes it.
        assertEquals(
            listOf(listOf("x1B", "aX1", "x12.5", "px1"), listOf("x2B", "aX2", "x22.5", "px2")),
            query("UNWIND [1, 2] AS i WITH 'x' + toString(i) AS t RETURN t + toUpper('b'), 'a' + toUpper(t), t + 2.5, split('p,q', ',')[0] + t ORDER BY t"),
        )
        assertEquals(listOf(listOf("x11.0E7", "bc0.5")), query("WITH 1.0E7 AS f, 0.5 AS h RETURN 'x' + toString(1) + f, substring('abc', 1) + h"))
        assertEquals(listOf("A1.5", "B1.5"), query("UNWIND ['a', 'b'] AS s WITH collect(toUpper(s)) AS ss, 1.5 AS f UNWIND ss AS u RETURN u + f ORDER BY u"))
        // A CASE, a coalesce, a list and a CALL's UNION that may give a float beside a text write the float as toString does.
        assertEquals(
            listOf(listOf("2.5x", "2.5x", "2.5x")),
            query("WITH 2.5 AS f RETURN CASE WHEN f > 1 THEN f ELSE 'a' END + 'x', coalesce(CASE WHEN f < 1 THEN 'a' END, f) + 'x', ['a', f][1] + 'x'"),
        )
        assertEquals(listOf("2.5x", "Ax"), query("CALL { RETURN 2.5 AS v UNION RETURN toUpper('a') AS v } RETURN v + 'x' AS s ORDER BY s"))
        // The least and the greatest of texts are a text, put together with a float as Cypher writes it.
        assertEquals(listOf(listOf("A2.5", "b2.5")), query("UNWIND ['b', 'a'] AS s WITH min(toUpper(s)) AS lo, max(s) AS hi RETURN lo + 2.5, hi + 2.5"))
    }

    @Test
    fun `a text past 4,000 bytes is measured, cut, changed, searched and added to whole, as a short one is`() {
        // Beside the spec's case since v0.6.17 (#298): stored and made by the statement too, and more functions and edge cases.
        // Oracle read a text from JSON as a VARCHAR2, which holds 4,000 bytes, and a longer one as null. One function a
        // statement. Past 32 KB too, given, stored and made: Oracle closed the session (ORA-03113) after statements that read such
        // a text from a property and from a parameter in turn, and its sessions held megabytes for each compiled statement the
        // driver kept, up to the instance's limit (ORA-04036, #313).
        clear()
        for (length in listOf(5_000, 40_000)) {
            val t = " " + "aB".repeat((length - 2) / 2) + " "
            val functions = mapOf(
                "size(t)" to length.toLong(), "toUpper(t)" to t.uppercase(), "toLower(t)" to t.lowercase(), "trim(t)" to t.trim(),
                "ltrim(t)" to t.trimStart(), "rtrim(t)" to t.trimEnd(), "substring(t, 1, size(t) - 2)" to t.substring(1, length - 1),
                "substring(t, 2)" to t.substring(2), "left(t, size(t) - 1)" to t.dropLast(1), "right(t, size(t) - 1)" to t.drop(1),
                "replace(t, 'B', 'bb')" to t.replace("B", "bb"), "split(t, 'B')" to t.split("B"),
                // A separator past 4,000 bytes, too, but within 32 KB, past which Oracle's REPLACE looks for none.
                "split('x' + t + 'y', left(t, 4100))" to ("x" + t + "y").split(t.take(4100)), "split('x', left(t, 4100))" to listOf("x"),
                "t STARTS WITH ' aB'" to true, "t STARTS WITH 'x'" to false, "t STARTS WITH t" to true, "t ENDS WITH 'B '" to true, "t ENDS WITH t" to true,
                "left(t, 10) STARTS WITH t" to false, "left(t, 10) ENDS WITH t" to false,
                // INSTR looks for no text past 32 KB on Oracle.
                "t CONTAINS 'BaB'" to true, "t CONTAINS 'z'" to false, "t CONTAINS left(t, 4100)" to true, "t =~ ' (aB)+ '" to true,
                "t + 'z'" to t + "z", "'z' + t" to "z" + t, "t + t" to t + t, "t + 1" to t + "1", "toString(t)" to t, "isEmpty(t)" to false,
            )
            query("CREATE (n:CyLongText {t: \$t})", mapOf("t" to t))
            val parts = mapOf("a" to t.substring(0, length / 2), "b" to t.substring(length / 2))
            for ((function, expected) in functions) {
                // Given, and stored and read in one row, and made by the statement.
                assertEquals(listOf(expected), query("WITH \$t AS t RETURN $function", mapOf("t" to t)), "$function given, $length")
                assertEquals(listOf(expected), query("MATCH (n:CyLongText) WITH n.t AS t RETURN $function"), "$function stored, $length")
                assertEquals(listOf(expected), query("WITH \$a + \$b AS t RETURN $function", parts), "$function made, $length")
            }
            clear()
        }
        // Two short texts whose sum is past 4,000 bytes.
        assertEquals(listOf(6_000L), query("WITH \$a AS a RETURN size(a + a)", mapOf("a" to "é".repeat(3_000))))
        // Sums at and around 4,000 bytes, of texts of two-byte characters and of a float, put together short on Oracle only where they fit.
        val sides = listOf("é".repeat(1_000) to "é".repeat(1_000), "a".repeat(1_968) to "a".repeat(1_968), "a".repeat(1_969) to "a".repeat(1_968), "a".repeat(2_000) to "a".repeat(2_001), "a".repeat(3_999) to 1.5)
        for ((a, b) in sides) assertEquals(listOf("$a$b"), query("WITH \$a AS a, \$b AS b RETURN a + b", mapOf("a" to a, "b" to b)), "${a.length} + $b")
        // What to replace, and what with, made by the statement, so their lengths are measured for each row: a short text made
        // past 4,000 bytes, made shorter, and made no longer.
        val twoByte = mapOf("a" to "é".repeat(1_500))
        assertEquals(listOf(listOf("é".repeat(3_000), "é".repeat(750), "é".repeat(1_500))),
            query("WITH \$a AS a RETURN replace(a, left(a, 1), left(a, 2)), replace(a, left(a, 2), left(a, 1)), replace(a, left(a, 1), right(a, 1))", twoByte))
        // A null text, and a function of a short text that gives the empty text, are not read again as long ones to give another value.
        for (function in listOf("toUpper(n)", "trim(n)", "substring(n, 1)", "replace(n, 'a', 'b')", "split(n, ',')", "size(n)", "toString(n)", "n + 'a'", "n STARTS WITH 'a'", "n ENDS WITH 'a'", "n CONTAINS 'a'", "n =~ 'a'")) {
            assertEquals(listOf(null), query("WITH \$n AS n RETURN $function", mapOf("n" to null)), function)
        }
        assertEquals(listOf(listOf(empty, empty, empty, empty)), query("WITH \$s AS s, \$w AS w RETURN substring(s, 5), left(s, 0), replace(s, 'abc', ''), trim(w)", mapOf("s" to "abc", "w" to "   ")))
        // Two empty texts put together are empty, and not read as a long one.
        assertEquals(listOf(empty), query("WITH \$e AS e RETURN e + e", mapOf("e" to "")))
    }

    @Test
    fun `a text past 4,000 bytes is reversed whole, as a short one is`() {
        // Oracle reversed a text with LISTAGG, which gives a VARCHAR2 of 4,000 bytes, and read a longer one from JSON as null
        // (#311). Given, stored and read in one row, and made by the statement, as above; reversed by its characters, so a
        // character past U+FFFF, two UTF-16 units, stays whole.
        clear()
        fun reversed(t: String) = t.codePoints().toArray().reversedArray().let { String(it, 0, it.size) }
        val texts = listOf(
            // 5,000 characters, and past 32 KB.
            " " + "aB".repeat(2_499) + "é", "aB".repeat(20_000),
            // Multibyte, under 4,000 characters and past 4,000 bytes; and at 4,000 bytes, short, and one byte past.
            "é中".repeat(1_999) + "x", "é".repeat(2_000), "é".repeat(2_000) + "x",
            // Characters past U+FFFF, two UTF-16 units each: across each 1,000th unit, where Oracle cuts a long text, and reversed,
            // across each other unit; then the other way about.
            "x" + "😀".repeat(1_500) + "aé" + "😀".repeat(1_000), "😀".repeat(5_000) + "x",
            // One that ends on a character across the 2,000th unit, so the last piece Oracle cuts is empty; and a piece of the
            // most bytes, 999 three-byte characters and one of four.
            "x" + "😀".repeat(1_000), "中".repeat(999) + "😀" + "中".repeat(1_000),
            // What JSON writes otherwise: quotes, a backslash, a line break and a control character.
            "a\"\",\"x\\\n\u0001".repeat(800),
            "abc", "a😀é中",
        )
        for (t in texts) {
            val label = "${t.length} characters, ${t.toByteArray().size} bytes"
            query("CREATE (n:CyLongText {t: \$t})", mapOf("t" to t))
            val parts = mapOf("a" to t.substring(0, t.offsetByCodePoints(0, t.codePointCount(0, t.length) / 2)))
                .let { it + ("b" to t.substring(it.getValue("a").length)) }
            assertEquals(listOf(reversed(t)), query("WITH \$t AS t RETURN reverse(t)", mapOf("t" to t)), "given, $label")
            assertEquals(listOf(reversed(t)), query("MATCH (n:CyLongText) RETURN reverse(n.t)"), "stored, $label")
            assertEquals(listOf(reversed(t)), query("MATCH (n:CyLongText) WITH n.t AS t RETURN reverse(t)"), "passed on, $label")
            assertEquals(listOf(listOf(reversed(t))), query("MATCH (n:CyLongText) RETURN collect(reverse(n.t))"), "collected, $label")
            // Not where a sum on Oracle puts a character past U+FFFF across its 4,000th UTF-16 unit: the sum gives two U+FFFD there.
            if (pm.type != DatabaseType.ORACLE || t.length == t.codePointCount(0, t.length)) {
                assertEquals(listOf(reversed(t)), query("WITH \$a + \$b AS t RETURN reverse(t)", parts), "made, $label")
            }
            assertEquals(listOf(t), query("WITH \$t AS t RETURN reverse(reverse(t))", mapOf("t" to t)), "twice, $label")
            // In a statement that writes, which Oracle runs as a PL/SQL block.
            assertEquals(listOf(reversed(t)), query("MATCH (n:CyLongText) SET n.r = reverse(n.t) RETURN n.r"), "written, $label")
            clear()
        }
        // Several in one statement, each row and each item reversed from its own text, long and short.
        val rows = listOf("aB".repeat(3_000), "abc", "x" + "😀".repeat(1_500), "é中".repeat(1_999) + "x")
        assertEquals(rows.map(::reversed), query("UNWIND \$ts AS t RETURN reverse(t)", mapOf("ts" to rows)))
        assertEquals(listOf(rows.map(::reversed)), query("RETURN [t IN \$ts | reverse(t)]", mapOf("ts" to rows)))
        // A null text is null, and an empty one empty, and not read again as a long one.
        assertEquals(listOf(null), query("WITH \$n AS n RETURN reverse(n)", mapOf("n" to null)))
        assertEquals(listOf(empty), query("WITH \$e AS e RETURN reverse(e)", mapOf("e" to "")))
        // A literal, a text or a list, whose CLOB Oracle bound without a type, and found no DBMS_LOB.SUBSTR for (PLS-307).
        assertEquals(listOf(listOf("unaeK", listOf(3L, 2L, 1L))), query("RETURN [reverse('Keanu'), reverse([1, 2, 3])]"))
    }

    @Test
    fun `a text past 32 KB reversed on two rows is reversed whole`() {
        // On Oracle reverse() read a property's kind from the property taken out as JSON, JSON_VALUE(JSON_QUERY(n1.props, '$.t'
        // RETURNING JSON), '$.type()'), and took a text past 4,000 bytes, reversed in pieces, out of the list it put them
        // together in as JSON, JSON_QUERY(list, '$[0]' RETURNING JSON): a text past 32 KB so closed the session over two rows
        // (ORA-03113, or ORA-00600 [kghfrh:ds], #538), as #255's did, on the first run of the statement or a later one. A
        // given text, bound once, ran clean. A node of another label holds the same text, and is not read.
        clear()
        val t0 = "a".repeat(40_000) + "0"
        val t1 = "a".repeat(40_000) + "1"
        query("CREATE (:CyRev {i: 0, t: \$t0}), (:CyRev {i: 1, t: \$t1}), (:CyRevOther {i: 2, t: \$t1})", mapOf("t0" to t0, "t1" to t1))
        val (r0, r1) = t0.reversed() to t1.reversed()
        val o = "MATCH (n:CyRev) WITH n ORDER BY n.i"
        fun each(value: Any?) = listOf(value, value)
        val statements = listOf(
            // The issue's: a stored text, returned, measured and searched, and in a WHERE.
            "$o RETURN reverse(n.t)" to listOf(r0, r1),
            "$o RETURN size(reverse(n.t))" to each(40_001L),
            "$o RETURN reverse(n.t) STARTS WITH '0'" to listOf(true, false),
            "$o WHERE reverse(n.t) STARTS WITH '1' RETURN n.i" to listOf(1L),
            "$o WHERE size(reverse(n.t)) > 0 RETURN n.i" to listOf(0L, 1L),
            // Passed on, in a list, collected, twice, and in an ORDER BY.
            "$o WITH reverse(n.t) AS r RETURN size(r)" to each(40_001L),
            "$o WITH n.t AS t RETURN size(reverse(t))" to each(40_001L),
            "$o RETURN [reverse(n.t)]" to listOf(listOf(r0), listOf(r1)),
            "MATCH (n:CyRev) RETURN size(head(collect(reverse(n.t))))" to listOf(40_001L),
            "$o RETURN size(reverse(reverse(n.t)))" to each(40_001L),
            "MATCH (n:CyRev) RETURN size(reverse(n.t)) ORDER BY size(reverse(n.t))" to each(40_001L),
            // Of a value a function gives, of a map, of an item of a list, and of a text made from a long one.
            "$o RETURN reverse(head([n]).t)" to listOf(r0, r1),
            "$o RETURN size(reverse(head([n]).t))" to each(40_001L),
            "$o RETURN size(reverse(properties(n).t))" to each(40_001L),
            "$o WITH properties(n) AS m RETURN size(reverse(m.t))" to each(40_001L),
            "$o RETURN size(reverse(coalesce(n.t, 'z')))" to each(40_001L),
            "$o RETURN size(reverse(split(n.t, 'x')[0]))" to each(40_001L),
            "$o RETURN size(reverse(toLower(n.t)))" to each(40_001L),
            "$o RETURN size(reverse(substring(n.t, 1)))" to each(40_000L),
            "$o RETURN size(reverse(n.t + 'z'))" to each(40_002L),
            // In a write.
            "$o SET n.r = reverse(n.t) RETURN size(n.r)" to each(40_001L),
        )
        onOneSession { query ->
            repeat(3) { run -> for ((cypher, expected) in statements) assertEquals(expected, query(cypher), "$cypher, run ${run + 1}") }
        }
        // A stored list, whose kind is read by its path too, is reversed as it was, and a property that isn't there is null.
        query("CREATE (:CyRevList {l: [1, 2, 3]})")
        assertEquals(listOf(listOf(listOf(3L, 2L, 1L), null)), query("MATCH (n:CyRevList) RETURN [reverse(n.l), reverse(n.missing)]"))
        // Over two rows too: texts past 32 KB of characters of more than one byte and past U+FFFF, reversed by character, and
        // a short, an empty and a missing text, whose kinds are read by their path as well.
        clear()
        fun reversed(t: String) = t.codePoints().toArray().reversedArray().let { String(it, 0, it.size) }
        val texts = listOf("é中😀".repeat(5_000) + "0", "x" + "😀é".repeat(6_000), "a😀é", "")
        texts.forEachIndexed { i, t -> query("CREATE (:CyRevWide {i: \$i, t: \$t})", mapOf("i" to i, "t" to t)) }
        query("CREATE (:CyRevWide {i: 4})")
        val wide = texts.map { if (it.isEmpty()) empty else reversed(it) } + listOf(null)
        onOneSession { query ->
            repeat(3) { run -> assertEquals(wide, query("MATCH (n:CyRevWide) WITH n ORDER BY n.i RETURN reverse(n.t)"), "run ${run + 1}") }
        }
        clear()
    }

    @Test
    fun `a stored text past 32 KB, read in one row, is measured and changed whole, passed on by a WITH or read where it is used`() {
        // Beside the spec's writes case since v0.6.17 (#298): read where it is used too, and by more functions.
        // On Oracle a WITH passes a property on read through its text (#255), and a function reads a text past 4,000 bytes as a
        // CLOB (#298): the two together. One node: Oracle crashes on a long property read from two rows (#255).
        clear()
        val t = "aB".repeat(20_000)
        query("CREATE (n:CyLongText {t: \$t})", mapOf("t" to t))
        val functions = listOf(
            "size(#)" to 40_000L, "toUpper(#)" to t.uppercase(), "substring(#, 2)" to t.substring(2), "replace(#, 'B', 'b')" to t.lowercase(),
            "# ENDS WITH 'aB'" to true, "size(# + 'z')" to 40_001L, "toString(#)" to t,
        )
        for ((function, expected) in functions) {
            assertEquals(listOf(expected), query("MATCH (n:CyLongText) WITH n.t AS t RETURN ${function.replace("#", "t")}"), "$function, passed on")
            assertEquals(listOf(expected), query("MATCH (n:CyLongText) RETURN ${function.replace("#", "n.t")}"), "$function, read where used")
        }
        clear()
    }

    @Test
    fun `CONTAINS finds a text past 32 KB in a text of any length, given, stored, on several rows and in a write`() {
        // On Oracle INSTR refuses to look for a text past 32,767 UTF-16 units (ORA-22828, #312). Each text is looked for as a
        // parameter, as a property on the node beside it, and of each node in a cross join, three times on one session.
        clear()
        val long = "aB".repeat(20_000)
        val pair = "\uD83D\uDE00"
        val cases = listOf(
            // A short text in a long one, and texts just within and just past what INSTR looks for.
            long to "aB", long to "zz", long to long.substring(1, 32_768), long to long.substring(1, 32_769),
            long to long.substring(0, 32_768) + "z",
            // A long text in a longer one, found only at its end, and not found.
            long + "c" to "aB".repeat(19_000) + "c", long + "c" to "aB".repeat(19_000) + "d",
            // As long: the issue's own, and one that differs in its last character.
            long to long, long to long.dropLast(1) + "b",
            // Longer than the text.
            long to long + "x", "abc" to long,
            // Empty and null.
            long to "", "" to long, long to null, null to long,
            // Three-byte characters, past 32 KB within INSTR's units and past them.
            "€".repeat(40_000) to "€".repeat(32_767), "€".repeat(40_000) to "€".repeat(33_000), "€".repeat(40_000) to "€".repeat(33_000) + "x",
            // Characters past U+FFFF: across the 1,000th unit the search starts with, across INSTR's 32,767th, and only those.
            "z" + "x".repeat(999) + pair + "y".repeat(40_000) to "x".repeat(999) + pair + "y".repeat(39_000),
            "z" + "y".repeat(32_766) + pair + "y".repeat(100) to "y".repeat(32_766) + pair + "y".repeat(10),
            "z" + pair.repeat(20_000) + "q" to pair.repeat(19_000) + "q", "z" + pair.repeat(20_000) + "q" to pair.repeat(19_000) + "z",
            // A long text whose first units are nowhere in the text, so no place is compared.
            long to "c".repeat(33_000),
        )
        // An empty text is in every text, on Oracle too (#416).
        fun expected(t: String?, x: String?) = if (t == null || x == null) null else t.contains(x)
        val parameters = cases.withIndex().flatMap { (i, case) -> listOf("t$i" to case.first, "x$i" to case.second) }.toMap()
        // One node at a time: on Oracle, UNWIND of a list of texts past 32 KB into CREATE closes the session.
        for ((i, case) in cases.withIndex()) query("CREATE (:CyContains {i: \$i, t: \$t, x: \$x})", mapOf("i" to i, "t" to case.first, "x" to case.second))
        val each = cases.map { (t, x) -> expected(t, x) }
        onOneSession(parameters) { query ->
            repeat(3) { run ->
                for ((i, case) in cases.withIndex()) {
                    val (t, x) = case
                    val described = "${x?.length} in ${t?.length}, case $i, run ${run + 1}"
                    assertEquals(listOf(expected(t, x)), query("WITH \$t$i AS t, \$x$i AS x RETURN t CONTAINS x"), "given, $described")
                }
                assertEquals(each, query("MATCH (n:CyContains) RETURN n.t CONTAINS n.x ORDER BY n.i"), "stored, run ${run + 1}")
                // The text of one node, looked for in each other's; and in a write, which runs as a block of its own.
                assertEquals(
                    cases.map { expected(it.first, long) },
                    query("MATCH (n:CyContains {i: 7}), (m:CyContains) RETURN m.t CONTAINS n.x ORDER BY m.i"),
                    "across nodes, run ${run + 1}",
                )
                assertEquals(each, query("MATCH (n:CyContains) SET n.r = n.t CONTAINS n.x WITH n ORDER BY n.i RETURN n.r"), "written, run ${run + 1}")
            }
        }
        clear()
    }

    @Test
    fun `CONTAINS of a text past 32 KB in an aggregate's argument, over an aggregate's result and beside a grouping key`() {
        // On Oracle the search of a text past 32,767 UTF-16 units is a subquery (#312): here an aggregate reads it, it reads
        // an aggregate's result, and it is a grouping key.
        clear()
        val long = "aB".repeat(20_000)
        val found = "aB".repeat(19_000) + "c"
        val texts = listOf(long + "c" to found, long to found, long + "c" to found)
        for ((i, case) in texts.withIndex()) query("CREATE (:CyContainsAgg {i: \$i, k: \$k, t: \$t, x: \$x})", mapOf("i" to i, "k" to i % 2, "t" to case.first, "x" to case.second))
        val all = "MATCH (n:CyContainsAgg)"
        assertEquals(listOf(2L), query("$all RETURN count(CASE WHEN n.t CONTAINS n.x THEN 1 END)"))
        assertEquals(listOf(listOf(0L, 2L), listOf(1L, 0L)), query("$all RETURN n.k AS k, count(CASE WHEN n.t CONTAINS n.x THEN 1 END) AS c ORDER BY k"))
        assertEquals(listOf(listOf(0L, true), listOf(1L, false)), query("$all RETURN DISTINCT n.k AS k, n.t CONTAINS n.x AS c ORDER BY k"))
        assertEquals(listOf(listOf(0L, true, 1L), listOf(1L, false, 1L), listOf(2L, true, 1L)), query("$all RETURN n.i AS i, n.t CONTAINS n.x AS c, count(*) AS m ORDER BY i"))
        assertEquals(listOf(true), query("$all WITH n ORDER BY n.i RETURN head(collect(n.t)) CONTAINS head(collect(n.x))"))
        assertEquals(listOf(listOf(0L, true), listOf(1L, false)), query("$all WITH n ORDER BY n.i RETURN n.k AS k, head(collect(n.t)) CONTAINS last(collect(n.x)) AS c ORDER BY k"))
        clear()
    }

    @Test
    fun `CONTAINS of a text past 32 KB filters in a WHERE and runs in the step of a reduce()`() {
        // On Oracle the search of a text past 32,767 UTF-16 units is a subquery (#312): here a WHERE filters by it, and a
        // reduce() runs it in its function's own query.
        clear()
        val long = "aB".repeat(20_000)
        val found = "aB".repeat(19_000) + "c"
        val texts = listOf(long + "c", long, long + "c")
        for ((i, t) in texts.withIndex()) query("CREATE (:CyContainsWhere {i: \$i, t: \$t, x: \$x})", mapOf("i" to i, "t" to t, "x" to found))
        val all = "MATCH (n:CyContainsWhere)"
        assertEquals(listOf(0L, 2L), query("$all WHERE n.t CONTAINS n.x RETURN n.i ORDER BY n.i"))
        assertEquals(listOf(1L), query("$all WHERE NOT n.t CONTAINS n.x RETURN n.i ORDER BY n.i"))
        assertEquals(
            listOf(listOf(true, false, true)),
            query("$all WITH n ORDER BY n.i WITH collect(n.t) AS ts, head(collect(n.x)) AS x RETURN reduce(acc = [], s IN ts | acc + [s CONTAINS x])"),
        )
        clear()
    }

    @Test
    fun `a stored text past 32 KB that a text function or a sum reads beside a long value, on two rows, is read whole`() {
        // On Oracle a value past SHARED_ABOVE's length is bound in a subquery, and a property beside it was bound too, taken
        // out as JSON and read as a CLOB: a text past 32 KB so closed the session from the second run on (ORA-03113, #370),
        // as #255's did. A node of another label holds the same text, and is not read.
        clear()
        val bio = "a".repeat(40_000) + "x"
        // A text past 4,000 bytes but within 32 KB, too, which a list is added to; and one of fewer than 32,767 characters
        // that is past 32 KB, each of three bytes.
        val mid = "b".repeat(20_000)
        val euros = "€".repeat(12_000)
        query(
            "CREATE (:CyBio {name: 'x', first: 'A', bio: \$bio, mid: \$mid, euros: \$euros, span: 'p1d'}), (:CyBio {name: 'x', first: 'A', bio: \$bio, mid: \$mid, euros: \$euros, span: 'p1d'}), " +
                "(:CyBioOther {name: 'x', first: 'A', bio: \$bio, mid: \$mid, euros: \$euros, span: 'p1d'})",
            mapOf("bio" to bio, "mid" to mid, "euros" to euros),
        )
        // Long to write as SQL, so bound: a coalesce of a parameter's key, trimmed and made lower case.
        fun long(text: String) = "toLower(trim(coalesce(\$p.q, $text)))"
        val each = List(4) { it }
        val statements = listOf(
            "MATCH (n:CyBio), (m:CyBio) WHERE n.bio CONTAINS ${long("m.name")} RETURN count(*)" to listOf(4L),
            "MATCH (n:CyBio), (m:CyBio) WHERE n.bio STARTS WITH ${long("m.first")} RETURN count(*)" to listOf(4L),
            "MATCH (n:CyBio), (m:CyBio) WHERE n.bio ENDS WITH ${long("m.name")} RETURN count(*)" to listOf(4L),
            "MATCH (n:CyBio), (m:CyBio) RETURN size(n.bio + ${long("m.name")})" to each.map { 40_002L },
            "MATCH (n:CyBio), (m:CyBio) RETURN size(${long("m.name")} + n.bio)" to each.map { 40_002L },
            // A sum of short texts too, which closed the session on Oracle where the property was left where it is read.
            "MATCH (n:CyBio), (m:CyBio) RETURN n.name + '->' + m.first" to each.map { "x->A" },
            "MATCH (n:CyBio), (m:CyBio) RETURN size(n.bio + '->' + m.name)" to each.map { 40_004L },
            "MATCH (n:CyBio), (m:CyBio) RETURN size(n.mid + ${long("m.name")})" to each.map { 20_001L },
            "MATCH (n:CyBio), (m:CyBio) RETURN size(last([${long("m.name")}] + n.mid))" to each.map { 20_000L },
            "MATCH (n:CyBio), (m:CyBio) RETURN size(n.euros + ${long("m.name")})" to each.map { 12_001L },
            "MATCH (n:CyBio), (m:CyBio) RETURN size(n.bio + size(${long("m.name")}))" to each.map { 40_002L },
            // A duration, added to a text as any value is.
            "MATCH (n:CyBio), (m:CyBio) RETURN size(n.bio + duration(toUpper(trim(coalesce(\$p.q, m.span)))))" to each.map { 40_004L },
            "MATCH (n:CyBio), (m:CyBio) RETURN size(split(n.bio, ${long("m.name")}))" to each.map { 2L },
            "MATCH (n:CyBio), (m:CyBio) RETURN size(replace(n.bio, ${long("m.name")}, 'yy'))" to each.map { 40_002L },
            "MATCH (n:CyBio), (m:CyBio) RETURN right(replace(n.bio, 'x', ${long("m.first")} + 'b'), 3)" to each.map { "aab" },
            "MATCH (n:CyBio) WITH n WHERE n.bio CONTAINS ${long("n.name")} RETURN count(*)" to listOf(2L),
        )
        onOneSession(mapOf("p" to mapOf("q" to null))) { query ->
            // Oracle closed the session from the second run on.
            repeat(3) { run -> for ((cypher, expected) in statements) assertEquals(expected, query(cypher), "$cypher, run ${run + 1}") }
        }
        clear()
    }

    @Test
    fun `a text past 32 KB that is an item of a list, read by its place on two rows, is read whole`() {
        // On Oracle an item of a list was taken out as JSON, JSON_QUERY(list, '$[$i]' RETURNING JSON): a text past 32 KB so
        // closed the session from the second run on (ORA-03113, #388), as #255's did, given two rows or more. A node of
        // another label holds the same values, and is not read.
        clear()
        val (a, b) = "a".repeat(40_000) to "b".repeat(33_000)
        val props = "{bio: \$bio, tags: \$tags, i: 0}"
        query("CREATE (:CyItem $props), (:CyItem $props), (:CyItemOther $props)", mapOf("bio" to a + "x" + b, "tags" to listOf(a, "y")))
        val all = "MATCH (n:CyItem)"
        fun each(value: Any?) = listOf(value, value)
        val statements = listOf(
            // The issue's: by index, of a list split makes, and of one a WITH passes on.
            "$all RETURN size(split(n.bio, 'x')[0])" to each(40_000L),
            "$all WITH split(n.bio, 'x') AS parts RETURN size(parts[0])" to each(40_000L),
            // Returned or passed on whole, counted from the end, and by an index the statement works out.
            "$all RETURN split(n.bio, 'x')[0]" to each(a),
            "$all WITH split(n.bio, 'x') AS parts RETURN parts[1]" to each(b),
            "$all WITH split(n.bio, 'x')[1] AS part RETURN size(part)" to each(33_000L),
            "$all RETURN size(split(n.bio, 'x')[-1])" to each(33_000L),
            "$all RETURN size(split(n.bio, 'x')[n.i])" to each(40_000L),
            // By head and last, and after a slice.
            "$all RETURN size(head(split(n.bio, 'x')))" to each(40_000L),
            "$all RETURN last(split(n.bio, 'x'))" to each(b),
            "$all RETURN size(split(n.bio, 'x')[0..1][0])" to each(40_000L),
            "$all RETURN size(split(n.bio, 'x')[1..][0])" to each(33_000L),
            // Unwound, which read it whole already.
            "$all UNWIND split(n.bio, 'x') AS part RETURN size(part) AS s ORDER BY s" to listOf(33_000L, 33_000L, 40_000L, 40_000L),
            // Read by text functions.
            "$all RETURN [size(split(n.bio, 'x')[0] + 'z'), split(n.bio, 'x')[1] ENDS WITH 'b', substring(split(n.bio, 'x')[0], 39998), right(toUpper(split(n.bio, 'x')[1]), 2)]" to
                each(listOf(40_001L, true, "aa", "BB")),
            // Of a stored list.
            "$all RETURN size(n.tags[0])" to each(40_000L),
            "$all RETURN n.tags[0]" to each(a),
            "$all RETURN [size(head(n.tags)), last(n.tags)]" to each(listOf(40_000L, "y")),
            "$all RETURN count(split(n.bio, 'x')[0])" to listOf(2L),
        )
        onOneSession { query ->
            // Oracle closed the session from the second run on.
            repeat(3) { run -> for ((cypher, expected) in statements) assertEquals(expected, query(cypher), "$cypher, run ${run + 1}") }
        }
        // An item of every other kind is read as it was.
        assertEquals(
            listOf(listOf(1L, "a", 2.0, listOf(3L), mapOf("k" to 4L), null, "y", 1L, null)),
            query("WITH [1, 'a', 2.0, [3], {k: 4}, null] AS l RETURN [i IN range(0, 5) | l[i]] + [head(['y']), last([2, 1]), head([])]"),
        )
        clear()
    }

    @Test
    fun `a text past 32 KB that is a property of a node, a relationship or a map a function gives, on two rows, is read whole`() {
        // On Oracle such a property was taken out as JSON, JSON_QUERY(value, '$.t' RETURNING JSON): a text past 32 KB so closed
        // the session over two rows or more (ORA-03113, or ORA-00600 [17114], #531), as #255's did, on the first run of the
        // statement or a later one. A property of a node a pattern binds was read apart already, and isn't here. A node of another
        // label holds the same values, and is not read: reading the value twice keeps each label test.
        clear()
        val t0 = "a".repeat(40_000) + "0"
        val t1 = "a".repeat(40_000) + "1"
        // Of two bytes a letter: m is 4,000 bytes, a VARCHAR2's most, and m2 one letter past it.
        val short = "e: '', f: 1.0, k: 5, l: ['a'], m: \$m, m2: \$m2"
        query(
            "CREATE (a:CyFn {i: 0, t: \$t0, day: \$t0, $short})-[:CY_FN {i: 0, t: \$t0}]->(b:CyFn {i: 1, t: \$t1, day: \$t1, $short})-[:CY_FN {i: 1, t: \$t1}]->(a), " +
                "(:CyFnOther {i: 2, t: \$t1, day: \$t1, $short})-[:CY_FN {i: 2, t: \$t1}]->(b)",
            mapOf("t0" to t0, "t1" to t1, "m" to "\u00e9".repeat(2000), "m2" to "\u00e9".repeat(2001)),
        )
        val o = "MATCH (n:CyFn) WITH n ORDER BY n.i"
        val r = "MATCH (:CyFn)-[r:CY_FN]->(:CyFn) WITH r ORDER BY r.i"
        val grouped = "MATCH (n:CyFn) WITH n.i AS i, collect(n) AS ns ORDER BY i"
        fun each(value: Any?) = listOf(value, value)
        val statements = listOf(
            // The issue's, and a node a function or an index gives, returned, passed on, measured and searched.
            "$o RETURN size(head([n]).t)" to each(40_001L),
            "$o RETURN size(coalesce(head([n]).t, 'z'))" to each(40_001L),
            "$o RETURN size(last([n]).t)" to each(40_001L),
            "$o RETURN size([n][0].t)" to each(40_001L),
            "$o RETURN head([n]).t" to listOf(t0, t1),
            "$o RETURN [head([n]).t]" to listOf(listOf(t0), listOf(t1)),
            "$o RETURN head([n]).t ENDS WITH '1'" to listOf(false, true),
            "$o RETURN size(toLower(head([n]).t))" to each(40_001L),
            "$o RETURN size(head([n]).t + 'z')" to each(40_002L),
            "$o WITH head([n]).t AS t RETURN size(t)" to each(40_001L),
            "$o WITH head([n]) AS h RETURN h.t" to listOf(t0, t1),
            "$o WITH head([n]) AS h RETURN size(h.t)" to each(40_001L),
            "$o WITH head([n]) AS h WHERE h.t ENDS WITH '1' RETURN h.i" to listOf(1L),
            "$o WITH [n] AS ns RETURN size(ns[0].t)" to each(40_001L),
            // A node coalesce() or a CASE gives, whose properties aren't a column of its row.
            "$o RETURN size(coalesce(n, n).t)" to each(40_001L),
            "$o RETURN size(CASE WHEN n.i >= 0 THEN n END.t)" to each(40_001L),
            // Of a list collect() gives.
            "$grouped RETURN size(head(ns).t)" to each(40_001L),
            "$grouped RETURN size(last(ns).t)" to each(40_001L),
            "$grouped RETURN size(ns[0].t)" to each(40_001L),
            "MATCH (n:CyFn) WITH n.i AS i, size(head(collect(n)).t) AS s ORDER BY i RETURN s" to each(40_001L),
            // Of a relationship.
            "$r RETURN size(head([r]).t)" to each(40_001L),
            "$r RETURN size(last([r]).t)" to each(40_001L),
            "$r RETURN size([r][0].t)" to each(40_001L),
            "MATCH (:CyFn)-[r:CY_FN]->(:CyFn) WITH r.i AS i, collect(r) AS rs ORDER BY i RETURN size(head(rs).t)" to each(40_001L),
            // Of a map.
            "$o RETURN properties(n).t" to listOf(t0, t1),
            "$o WITH properties(n) AS m RETURN m.t" to listOf(t0, t1),
            "$o RETURN size(head([properties(n)]).t)" to each(40_001L),
            "$o RETURN size(coalesce(properties(n), {}).t)" to each(40_001L),
            // Of a key that names a temporal value's field, which a map is read by its kind for.
            "$o RETURN size(properties(n).day)" to each(40_001L),
            "$o WITH properties(n) AS m RETURN m.day" to listOf(t0, t1),
            // In a WHERE.
            "$o WHERE size(head([n]).t) > 0 RETURN n.i" to listOf(0L, 1L),
            "$o WHERE head([n]).t ENDS WITH '1' RETURN n.i" to listOf(1L),
            "$o WHERE head([n]).t STARTS WITH 'a' RETURN n.i" to listOf(0L, 1L),
            "$o WHERE last([n]).t CONTAINS '1' RETURN n.i" to listOf(1L),
            "$o WHERE [n][0].t ENDS WITH '1' RETURN n.i" to listOf(1L),
            "$o WHERE head([n]).t > 'a' RETURN n.i" to listOf(0L, 1L),
            "$o WHERE head([n]).t IS NOT NULL RETURN n.i" to listOf(0L, 1L),
            "$r WHERE size(head([r]).t) > 0 RETURN r.i" to listOf(0L, 1L),
            // In an ORDER BY.
            "MATCH (n:CyFn) RETURN n.i ORDER BY size(head([n]).t), n.i" to listOf(0L, 1L),
            "MATCH (n:CyFn) RETURN n.i ORDER BY size(last([n]).t) DESC, n.i DESC" to listOf(1L, 0L),
            // In a write.
            "$o SET n.copy = head([n]).t RETURN size(n.copy)" to each(40_001L),
            "$o SET n.copy = properties(n).t RETURN size(n.copy)" to each(40_001L),
            "$o CREATE (c:CyFnCopy {t: last([n]).t}) RETURN size(c.t)" to each(40_001L),
            "$o MERGE (c:CyFnCopy {i: n.i}) SET c.t = [n][0].t RETURN size(c.t)" to each(40_001L),
        )
        onOneSession { query ->
            // Oracle closed the session on the first run, or from the second on.
            repeat(3) { run -> for ((cypher, expected) in statements) assertEquals(expected, query(cypher), "$cypher, run ${run + 1}") }
            // A property of every other kind, and one that isn't there, is read as it was: a text at a VARCHAR2's most and past it too.
            assertEquals(
                each(listOf("", 1.0, 5L, listOf("a"), null, 2_000L, 2_001L)),
                query("$o RETURN [head([n]).e, head([n]).f, [n][0].k, last([n]).l, head([n]).nope, size(head([n]).m), size(properties(n).m2)]"),
            )
            // And of a map the statement writes: a list of one item or of two is read whole, not as its items, and a map, a null and a quoted key as they were.
            assertEquals(
                each(listOf(listOf(5L), listOf("a", "b"), mapOf("b" to 1L), null, "q")),
                query("$o WITH head([{l: [5], l2: ['a', 'b'], p: {b: 1}, z: null, `a b`: 'q', i: n.i}]) AS m RETURN [m.l, m.l2, m.p, m.z, m.`a b`]"),
            )
            // Not worked around: Oracle sorts JSON only up to about 32 KB, as with n.t. It refuses the statement (ORA-40180), and
            // the session stays open for the statements after it.
            val sorted = "MATCH (n:CyFn) RETURN n.i ORDER BY head([n]).t"
            if (pm.type == DatabaseType.ORACLE) {
                val refused = assertThrows<Exception> { query(sorted) }
                assertTrue(generateSequence<Throwable>(refused) { it.cause }.any { "ORA-40180" in it.message.orEmpty() }, refused.toString())
                assertEquals(each(40_001L), query("$o RETURN size(head([n]).t)"))
            } else assertEquals(listOf(0L, 1L), query(sorted))
        }
        clear()
    }

    @Test
    fun `a text past 32 KB that coalesce() gives from a property, on two rows, is read whole`() {
        // On Oracle an argument of coalesce() that is a property was taken out as JSON, JSON_QUERY(props, '$.a' RETURNING JSON):
        // a text past 32 KB so closed the session over two rows or more (ORA-03113, #459), as #255's did, on the first run of
        // the statement or a later one, and in a write. A node of another label holds the same values, and is not read.
        clear()
        val bio = "a".repeat(40_000) + "x"
        val props = "{name: 'x', bio: \$bio, e: '', f: 1.0, n: 5, l: ['a'], m: \$m, m2: \$m2}"
        query(
            "CREATE (a:CyCo $props)-[:CY_CO {bio: \$bio}]->(b:CyCo $props)-[:CY_CO {bio: \$bio}]->(a), (:CyCoOther $props)-[:CY_CO {bio: \$bio}]->(b)",
            // Of two bytes a letter: m is 4,000 bytes, a VARCHAR2's most, and m2 one letter past it.
            mapOf("bio" to bio, "m" to "\u00e9".repeat(2000), "m2" to "\u00e9".repeat(2001)),
        )
        val all = "MATCH (n:CyCo)"
        fun each(value: Any?) = listOf(value, value)
        val statements = listOf(
            // The issue's, and the shapes that closed the session with it.
            "$all RETURN size(toLower(trim(coalesce(\$p.q, n.bio))))" to each(40_001L),
            "$all RETURN size(trim(coalesce(\$p.q, n.bio)))" to each(40_001L),
            "$all RETURN size(coalesce(\$p.q, n.bio))" to each(40_001L),
            "$all RETURN size(coalesce(n.bio, 'z'))" to each(40_001L),
            "$all RETURN coalesce(\$p.q, n.bio)" to each(bio),
            "$all RETURN toLower(coalesce(\$p.q, n.bio))" to each(bio),
            "$all RETURN size(toLower(coalesce(\$p.q, n.bio)) + 'z')" to each(40_002L),
            "$all RETURN coalesce(n.bio, 'z') ENDS WITH 'x'" to each(true),
            "$all RETURN size(toUpper(coalesce(n.nope, \$p.q, n.bio)))" to each(40_001L),
            "$all WITH coalesce(\$p.q, n.bio) AS b RETURN size(toLower(b))" to each(40_001L),
            "$all RETURN [size(coalesce(\$p.q, n.bio)), coalesce(n.nope, n.name)]" to each(listOf(40_001L, "x")),
            // Of a relationship, and beside a variable-length walk.
            "MATCH (:CyCo)-[r:CY_CO]->(:CyCo) RETURN size(toLower(trim(coalesce(\$p.q, r.bio))))" to each(40_001L),
            "MATCH (n:CyCo)-[:CY_CO*1..2]->(o:CyCo) RETURN size(coalesce(\$p.q, o.bio))" to List(4) { 40_001L },
            "MATCH (n:CyCo)-[:CY_CO*1..2]->(o:CyCo) RETURN size(toLower(coalesce(\$p.q, n.bio)))" to List(4) { 40_001L },
            // In a WHERE, and of two nodes' tables side by side: the CASE on the property's kind keeps each label test.
            "$all WHERE coalesce(\$p.q, n.bio) ENDS WITH 'x' RETURN size(coalesce(n.bio, 'z'))" to each(40_001L),
            "MATCH (n:CyCo), (o:CyCo) RETURN size(coalesce(\$p.q, n.bio)) + size(coalesce(\$p.q, o.bio))" to List(4) { 80_002L },
            // Of a node in a list, as a comprehension reads it, of an optional match that found none, and as a grouping key.
            "$all WITH collect(n) AS ns RETURN [x IN ns | size(coalesce(\$p.q, x.bio))]" to listOf(listOf(40_001L, 40_001L)),
            "$all OPTIONAL MATCH (n)-[:CY_NONE]->(o) RETURN coalesce(o.bio, n.name)" to each("x"),
            "$all RETURN coalesce(\$p.q, n.name) AS k, count(*) AS c" to listOf(listOf("x", 2L)),
            // A text of multibyte letters, at a VARCHAR2's most and past it.
            "$all RETURN [size(coalesce(\$p.q, n.m)), size(coalesce(\$p.q, n.m2)), coalesce(\$p.q, n.m) = n.m, coalesce(\$p.q, n.m2) = n.m2]" to
                each(listOf(2_000L, 2_001L, true, true)),
            // In a write.
            "$all SET n.copy = coalesce(\$p.q, n.bio) RETURN size(n.copy)" to each(40_001L),
        )
        onOneSession(mapOf("p" to mapOf("q" to null))) { query ->
            // Oracle closed the session on the first run, or from the second on.
            repeat(3) { run -> for ((cypher, expected) in statements) assertEquals(expected, query(cypher), "$cypher, run ${run + 1}") }
            // A property of every other kind, and one that isn't there, is read as it was.
            assertEquals(
                each(listOf("", 1.0, 5L, listOf("a"), "z", null)),
                query("$all RETURN [coalesce(n.e, 'z'), coalesce(\$p.q, n.f), coalesce(n.n, 0), coalesce(n.l, []), coalesce(n.nope, 'z'), coalesce(n.nope, \$p.q)]"),
            )
        }
        clear()
    }

    @Test
    fun `a text past 32 KB compares as equal, unequal, in a list and in order, stored, given and beside a long value, on several rows`() {
        // On Oracle two values were compared as JSON: = and IN with a text past 32 KB on either side were refused (ORA-40180,
        // #389), and <, >, <= and >= of one read from the store on two rows or more closed the session on the first run or a
        // later one (ORA-03113). A node of another label holds the same text, and is not read.
        clear()
        val long = "a".repeat(40_000) + "x"
        // Equal, equal again, differing in the last character either way, short, null, and a number.
        val values = listOf(long, long, long.dropLast(1) + "y", long.dropLast(1) + "w", "abc", null, 5L)
        // And a short text of each, to compare the long ones with through a long value.
        val shorts = listOf("abc", "zzz", "a", null, "abc", "b", "q")
        for (i in values.indices) query("CREATE (:CyCompare {i: \$i, t: \$t, s: \$s})", mapOf("i" to i, "t" to values[i], "s" to shorts[i]))
        query("CREATE (:CyCompareOther {i: 0, t: \$t})", mapOf("t" to long))
        // As Cypher compares two values: null beside null, a text and a number are not equal and are not ordered.
        fun compared(a: Any?, operator: String, b: Any?): Boolean? {
            if (a == null || b == null) return null
            val order = when {
                a is String && b is String -> a.compareTo(b)
                a is Long && b is Long -> a.compareTo(b)
                else -> return when (operator) { "=" -> false; "<>" -> true; else -> null }
            }
            return when (operator) { "=" -> order == 0; "<>" -> order != 0; "<" -> order < 0; ">" -> order > 0; "<=" -> order <= 0; else -> order >= 0 }
        }
        // An empty text, which Oracle reads as null, as a VARCHAR2 and as a CLOB, comes before any other.
        val given = mapOf("same" to long, "last" to long.dropLast(1) + "y", "short" to "abc", "empty" to "", "none" to null, "number" to 5L)
        val list = listOf(long, "abc", 5L)
        // A value too long to write as SQL, so bound beside the property: the issue's own form, of a node's short text, and of
        // a long text a parameter gives.
        val bound = "toLower(trim(coalesce(\$p.q, m.s)))"
        val boundLong = "toLower(trim(coalesce(\$p.q, \$same)))"
        val pairs = values.indices.flatMap { i -> values.indices.map { j -> i to j } }
        fun count(of: List<Boolean?>) = listOf(of.count { it == true }.toLong())
        // Texts of an unwound parameter's items, two of them long, compared in a read.
        val rows = listOf(long, long.dropLast(1) + "y", "abc")
        onOneSession(given + mapOf("p" to mapOf("q" to null), "list" to list, "prefix" to long.take(32_768), "rows" to rows.map { mapOf("a" to it) })) { query ->
            repeat(3) { run ->
                for (operator in listOf("=", "<>", "<", ">", "<=", ">=")) {
                    val described = "$operator, run ${run + 1}"
                    val stored = pairs.map { (i, j) -> compared(values[i], operator, values[j]) }
                    assertEquals(stored, query("MATCH (n:CyCompare), (m:CyCompare) RETURN n.t $operator m.t ORDER BY n.i, m.i"), "stored, $described")
                    assertEquals(count(stored), query("MATCH (n:CyCompare), (m:CyCompare) WHERE n.t $operator m.t RETURN count(*)"), "stored in a WHERE, $described")
                    val beside = pairs.map { (i, j) -> compared(values[i], operator, shorts[j]) }
                    assertEquals(beside, query("MATCH (n:CyCompare), (m:CyCompare) RETURN n.t $operator $bound ORDER BY n.i, m.i"), "beside a long value, $described")
                    assertEquals(count(beside), query("MATCH (n:CyCompare), (m:CyCompare) WHERE n.t $operator $bound RETURN count(*)"), "beside a long value in a WHERE, $described")
                    assertEquals(values.map { compared(it, operator, long) }, query("MATCH (n:CyCompare) RETURN n.t $operator $boundLong ORDER BY n.i"), "beside a long text, $described")
                    val unwound = rows.flatMap { row -> values.map { compared(it, operator, row) } }
                    assertEquals(count(unwound), query("UNWIND \$rows AS r MATCH (n:CyCompare) WHERE n.t $operator r.a RETURN count(*)"), "an unwound item's text, $described")
                    for ((name, value) in given) {
                        assertEquals(values.map { compared(it, operator, value) }, query("MATCH (n:CyCompare) RETURN n.t $operator \$$name ORDER BY n.i"), "given $name, $described")
                        for ((other, otherValue) in given) {
                            assertEquals(listOf(compared(value, operator, otherValue)), query("WITH \$$name AS a, \$$other AS b RETURN a $operator b"), "$name and $other, $described")
                        }
                    }
                }
                // IN, of a list the statement writes, of one a parameter gives, and of a bound value's.
                val inLists = pairs.map { (i, j) -> if (values[i] == null || values[j] == null) null else values[i] == values[j] }
                assertEquals(inLists, query("MATCH (n:CyCompare), (m:CyCompare) RETURN n.t IN [m.t] ORDER BY n.i, m.i"), "IN, run ${run + 1}")
                assertEquals(count(inLists), query("MATCH (n:CyCompare), (m:CyCompare) WHERE n.t IN [m.t] RETURN count(*)"), "IN in a WHERE, run ${run + 1}")
                val inBound = pairs.map { (i, j) -> if (values[i] == null || shorts[j] == null) null else values[i] == shorts[j] }
                assertEquals(inBound, query("MATCH (n:CyCompare), (m:CyCompare) RETURN n.t IN [$bound] ORDER BY n.i, m.i"), "IN beside a long value, run ${run + 1}")
                assertEquals(count(inBound), query("MATCH (n:CyCompare), (m:CyCompare) WHERE n.t IN [$bound] RETURN count(*)"), "IN beside a long value in a WHERE, run ${run + 1}")
                assertEquals(values.map { it?.let { it == long } }, query("MATCH (n:CyCompare) RETURN n.t IN [$boundLong, 'x'] ORDER BY n.i"), "IN beside a long text, run ${run + 1}")
                assertEquals(values.map { it?.let { it in list } }, query("MATCH (n:CyCompare) RETURN n.t IN \$list ORDER BY n.i"), "IN a given list, run ${run + 1}")
                assertEquals(count(values.map { it?.let { it in list } }), query("MATCH (n:CyCompare) WHERE n.t IN \$list RETURN count(*)"), "IN a given list in a WHERE, run ${run + 1}")
                // A long text the statement makes, beside no property and no long value.
                assertEquals(listOf(true), query("WITH \$same AS t, \$prefix AS x RETURN substring(t, 0, 32768) = x"), "made, run ${run + 1}")
                assertEquals(listOf(listOf(true, false, true)), query("WITH \$same AS t RETURN [substring(t, 0, 40001) = t, substring(t, 0, 40000) = t, substring(t, 0, 40000) < t]"), "made, run ${run + 1}")
            }
        }
        clear()
    }

    @Test
    fun `a text past 32 KB is in no list of short items, null where one is null, on several rows`() {
        // On Oracle, n.t IN $l with a null and a short item in $l closed the session (ORA-03113, #475): where no item was equal,
        // the property was taken out as JSON over two rows to tell null from false.
        clear()
        val long = "a".repeat(40_000)
        for (i in 0..1) query("CREATE (:CyInNull {i: \$i, t: \$t})", mapOf("i" to i, "t" to "$long$i"))
        // Short items, and an empty one and one past 4,000 bytes, which are compared with the text as texts.
        val lists = listOf(
            listOf("abc", 5L, null) to null, listOf("abc", null) to null, listOf(null) to null, listOf("abc", 5L) to false,
            listOf("", null) to null, listOf("x".repeat(5_000), null) to null, listOf("", "abc") to false,
        )
        onOneSession(lists.indices.associate { "l$it" to lists[it].first }) { query ->
            repeat(3) { run ->
                for ((i, list) in lists.withIndex()) {
                    val (items, found) = list
                    assertEquals(listOf(found, found), query("MATCH (n:CyInNull) RETURN n.t IN \$l$i ORDER BY n.i"), "$items, run ${run + 1}")
                    assertEquals(listOf(0L), query("MATCH (n:CyInNull) WHERE n.t IN \$l$i RETURN count(*)"), "$items in a WHERE, run ${run + 1}")
                }
                // And written out, which is compared item by item.
                assertEquals(listOf(null, null), query("MATCH (n:CyInNull) RETURN n.t IN ['abc', 5, null] ORDER BY n.i"), "written, run ${run + 1}")
            }
        }
        clear()
    }

    @Test
    fun `NaN is in no list of given items, null where one is null, stored and given`() {
        // On Oracle an IN of given items is decided between null and false as it compiles, its items compared by a plain
        // equality (#475), which finds a BINARY_DOUBLE NaN equal to itself: NaN is equal to nothing (#409), so NaN IN [NaN] is
        // false, and null beside a null. Postgres and SQLite store no NaN, so there it is only given.
        clear()
        try {
            val p = mapOf("p" to Double.NaN, "l" to listOf(Double.NaN), "m" to listOf(Double.NaN, null), "k" to listOf(1.0, null))
            assertEquals(
                listOf(listOf(false, null, null, false, null, false, null)),
                query("RETURN [\$p IN [\$p], \$p IN [\$p, null], 1 IN [\$p, null], 1 IN [\$p], \$p IN [1.0, null], \$p IN \$l, \$p IN \$m]", p),
            )
            assertEquals(listOf(0L), query("UNWIND [\$p] AS x WITH x WHERE x IN [\$p, 1.0] OR x IN \$l RETURN count(*)", p))
            // Lists the statement makes that hold NaN, compared as a whole and item by item.
            assertEquals(listOf(listOf(false, false, false)), query("RETURN [[\$p] = [\$p], [[\$p]] = [[\$p]], [\$p] IN [[\$p]]]", p))
            // A list given that holds NaN and a null, compared item by item as the statement is compiled with it: NaN's pair is false.
            assertEquals(
                listOf(listOf(false, false, true, false)),
                query("RETURN [[\$p, null] = \$m, \$m = \$m, \$m <> \$m, [[\$p], null] = \$n]", p + ("n" to listOf(listOf(Double.NaN), null))),
            )
            if (pm.type == DatabaseType.POSTGRES || pm.type == DatabaseType.SQLITE) return
            query("CREATE (:CyNanIn {a: \$p, l: [\$p, 1.0], k: 1}), (:CyNanIn {a: 1.0, l: [1.0], k: 2})", p)
            assertEquals(
                listOf(listOf(false, null, false, null, false), listOf(false, null, true, true, true)),
                query("MATCH (n:CyNanIn) RETURN [n.a IN [\$p], n.a IN [\$p, null], n.a IN [1.0], n.a IN \$k, n.l IN [[\$p, 1.0], [1.0]]] ORDER BY n.k", p),
            )
            assertEquals(listOf(listOf(false, false), listOf(false, true)), query("MATCH (n:CyNanIn) RETURN [n.l = [\$p, 1.0], n.l = [1.0]] ORDER BY n.k", p))
            assertEquals(listOf(0L), query("MATCH (n:CyNanIn) WHERE n.a IN \$l OR n.a IN [\$p] OR n.l = [\$p, 1.0] RETURN count(*)", p))
        } finally {
            clear()
        }
    }

    @Test
    fun `texts compare and sort by their code points, not by a locale's collation`() {
        // Beside the spec's cases since v0.6.10 (#273): Postgres compared and sorted texts by the database's collation.
        clear()
        seed(requireNotNull(CypherSpec.load("queries.yaml").graph))
        assertEquals(
            listOf(" ", "-", "A", "B", "John Wick", "Johnny Mnemonic", "Z", "_", "a", "a b", "a-c", "ab", "b", "e", "z", "~", "é"),
            query("UNWIND ['John Wick', 'Johnny Mnemonic', 'b', 'B', 'a', 'A', 'é', 'e', 'z', 'Z', '~', '_', '-', ' ', 'a b', 'ab', 'a-c'] AS t RETURN t ORDER BY t"),
        )
        assertEquals(
            listOf(listOf("é", "b", "a", "Johnny Mnemonic", "John Wick", "B")),
            query("UNWIND ['John Wick', 'Johnny Mnemonic', 'b', 'B', 'a', 'é'] AS t WITH t ORDER BY t DESC RETURN collect(t)"),
        )
        assertEquals(listOf("B", "a", "b"), query("UNWIND ['b', 'B', 'b', 'a', 'B'] AS t RETURN DISTINCT t ORDER BY t"))
        assertEquals(
            listOf(listOf(false, true, true, true, true, false)),
            query("RETURN ['a' < 'B', 'John Wick' < 'Johnny Mnemonic', 'é' > 'f', 'Z' < '_', 'a' >= 'B', 'ab' <= 'a b']"),
        )
        assertEquals(listOf(listOf("B", "é")), query("UNWIND ['b', 'B', 'a', 'é'] AS t RETURN min(t), max(t)"))
        assertEquals(
            listOf("B", "John Wick", "Johnny Mnemonic", "a", "b"),
            query("UNWIND \$ts AS t RETURN t ORDER BY t", mapOf("ts" to listOf("b", "B", "John Wick", "Johnny Mnemonic", "a"))),
        )
        // A property compared with a text, and sorted: 'The Matrix' is before 'The matrix', which a locale puts first.
        assertEquals(
            listOf("Johnny Mnemonic", "The Matrix", "The Matrix Reloaded"),
            query("MATCH (m:Movie) WHERE m.title < \$t RETURN m.title ORDER BY m.title", mapOf("t" to "The matrix")),
        )
        assertEquals(emptyList(), query("MATCH (m:Movie) WHERE m.title >= 'the' RETURN m.title"))
        assertEquals(
            listOf(listOf("The Matrix", "The Matrix Reloaded", "Johnny Mnemonic")),
            query("MATCH (m:Movie) WITH m.title AS t ORDER BY toLower(t) + 'A' DESC RETURN collect(t)"),
        )
        assertEquals(
            listOf(listOf("The Matrix", "johnny mnemonic")),
            query("MATCH (m:Movie) WITH CASE WHEN m.released < 1996 THEN toLower(m.title) ELSE m.title END AS t RETURN min(t), max(t)"),
        )
        assertEquals(listOf(0L), query("MATCH (p:Person), (q:Person) WHERE toLower(p.name) < q.name RETURN count(*)"))
        // A sort by a list, and min and max of lists, compare the texts in them so too.
        assertEquals(
            listOf(listOf("B"), listOf("John Wick"), listOf("Johnny Mnemonic"), listOf("a", "B"), listOf("a", "b"), listOf("a", "~"), listOf("a", "é"), listOf("b")),
            query("UNWIND [['a', 'b'], ['a', 'B'], ['B'], ['b'], ['John Wick'], ['Johnny Mnemonic'], ['a', 'é'], ['a', '~']] AS l RETURN l ORDER BY l"),
        )
        assertEquals(listOf(listOf(listOf("B"), listOf("b"))), query("UNWIND [['a', 'b'], ['a', 'B'], ['B'], ['b']] AS l RETURN min(l), max(l)"))
        // Long texts too: Postgres keys the first 500 characters of a text in a list by their code points.
        val (a499, a600) = "a".repeat(499) to "a".repeat(600)
        assertEquals(
            listOf("1", "2", "4", "5", "3"),
            query(
                "UNWIND \$ls AS g WITH [g[0], g[1]] AS l RETURN l[1] ORDER BY l",
                mapOf("ls" to listOf(listOf(a499 + "b", "3"), listOf(a499 + "B", "2"), listOf(a499, "1"), listOf(a600 + "b", "5"), listOf(a600, "4"))),
            ),
        )
        assertEquals(
            listOf(listOf("the matrix"), listOf("johnny mnemonic", "the matrix", "the matrix reloaded", "The Matrix"), listOf("The matrix")),
            query(
                "MATCH (m:Movie) WITH m ORDER BY m.released WITH collect(toLower(m.title)) + ['The Matrix'] AS ts " +
                    "UNWIND [ts, ['the matrix'], ['The matrix']] AS l RETURN l ORDER BY l DESC"
            ),
        )
    }

    @Test
    fun `a character above U+FFFF sorts after every one below it, as its code point says`() {
        // Beside the spec's cases since v0.6.10 (#273): Java's UTF-16 puts such a character before U+E000 to U+FFFF, as Neo4j compares a text given.
        val (smile, tilde, privateUse) = listOf("\uD83D\uDE00", "\uFF5E", "\uE000")
        assertEquals(listOf("a", "\uD7FF", privateUse, tilde, smile), query("UNWIND ['$smile', '$tilde', '$privateUse', 'a', '\uD7FF'] AS t RETURN t ORDER BY t"))
        assertEquals(listOf(listOf(false, true, true)), query("RETURN ['$smile' < '$tilde', '$smile' > '$privateUse', '$smile' > '\uD7FF']"))
        assertEquals(listOf(listOf(tilde), listOf(smile)), query("UNWIND [['$smile'], ['$tilde']] AS l RETURN l ORDER BY l"))
        // Neo4j compares a text given by its UTF-16 code units, where it compares one written or stored by its code points (neo4j/neo4j#13997).
        if (pm.type != DatabaseType.NEO4J) {
            assertEquals(listOf(listOf(privateUse, smile)), query("UNWIND \$ts AS t RETURN min(t), max(t)", mapOf("ts" to listOf(smile, tilde, privateUse))))
        }
    }

    @Test
    fun `a text in a list sorts by its code points up to and across its 500th character`() {
        // Beside the spec's cases since v0.6.10 (#273): Postgres keys a text in a list by the bits of its first 500 characters, then by the rest. 500
        // characters of four bytes are 16,000 bits, near the 16,383 places Postgres holds; the 500th may be of 1 to 4 bytes.
        val smile = "😀"
        val (s499, s500) = smile.repeat(499) to smile.repeat(500)
        val texts = listOf(s499, s499 + "a", s499 + "～", s500, s500 + "a", s500 + "b")
        val written = texts.reversed().joinToString(", ") { "['$it']" }
        assertEquals(texts.map { listOf(it) }, query("UNWIND [$written] AS l RETURN l ORDER BY l"))
        assertEquals(texts.reversed().map { listOf(it) }, query("UNWIND [$written] AS l RETURN l ORDER BY l DESC"))
        val (a499, a500) = "a".repeat(499) to "a".repeat(500)
        assertEquals(
            listOf(listOf(a499 + "B"), listOf(a500), listOf(a500 + "B"), listOf(a499 + "b"), listOf(a499 + "é")),
            query("UNWIND [['${a500}B'], ['$a500'], ['${a499}é'], ['${a499}b'], ['${a499}B']] AS l RETURN l ORDER BY l"),
        )
    }

    @Test
    fun `a text sorts beside a null and a number as before, and by its code points among the texts`() {
        // Beside the spec's cases since v0.6.10 (#273): Postgres sorts by a row of the value, each text blanked, and of the text by its code points.
        assertEquals(listOf("B", "b", null), query("UNWIND ['b', null, 'B'] AS t RETURN t ORDER BY t"))
        assertEquals(listOf(null, "b", "B"), query("UNWIND ['b', null, 'B', 'b'] AS t RETURN DISTINCT t ORDER BY t DESC"))
        assertEquals(listOf("B", "b", 1L, 2L, null), query("UNWIND [2, 'b', null, 1, 'B'] AS t RETURN t ORDER BY t"))
        assertEquals(listOf(null, 2L, 1L, "b", "B"), query("UNWIND [2, 'b', null, 1, 'B'] AS t RETURN t ORDER BY t DESC"))
        // A text compared with a value of another kind is null, and min and max of several kinds take the least text by its code points.
        assertEquals(listOf(listOf(null, null, null, false, false)), query("RETURN ['a' < 1, 'B' > null, 1 >= 'a', coalesce(null, 'a') < 'B', CASE WHEN true THEN 'a' END < 'B']"))
        assertEquals(listOf("B"), query("UNWIND ['b', 1, 'B', true] AS t WITH t WHERE t < 'a' RETURN t"))
        assertEquals(listOf(1L), query("UNWIND ['b', 1, 'B', true] AS t WITH t WHERE t > 0 RETURN t"))
        assertEquals(listOf(listOf("B", "b")), query("UNWIND ['b', 'B', 'a', 'B'] AS t RETURN min(DISTINCT t), max(DISTINCT t)"))
        assertEquals(listOf(listOf("B", 2L)), query("UNWIND ['b', 1, 'B', 2, true] AS t RETURN min(t), max(t)"))
    }

    @Test
    fun `values of several kinds sort as Cypher orders their kinds, a map, a list, a text, a truth value, a number, then null`() {
        // Beside the spec's case since v0.6.16 (#299): Oracle and SQLite sort first by where a value's kind comes, then by the value.
        // Postgres takes jsonb's order for every kind but a text: a number before a truth value, a map and a list last (#307).
        if (pm.type == DatabaseType.POSTGRES) return
        val values = "[1, {a: 1}, 'b', true, [2], 2.5, null, false, 'A', [1, 2], -1]"
        val ascending = listOf(mapOf("a" to 1L), listOf(1L, 2L), listOf(2L), "A", "b", false, true, -1L, 1L, 2.5, null)
        // Carried out of a CALL { … }, grouped by, kept distinct by another name, and sorted by when it is not returned.
        assertEquals(listOf(mapOf("a" to 1L), listOf(1L, 2L), listOf(2L), "A"), query("CALL { UNWIND $values AS t RETURN t ORDER BY t LIMIT 4 } RETURN t"))
        assertEquals(
            listOf(listOf(listOf(1L), 1L), listOf("b", 2L), listOf(true, 1L), listOf(2L, 2L)),
            query("UNWIND [2, 'b', true, 2, 'b', [1]] AS t RETURN t, count(*) ORDER BY t"),
        )
        assertEquals(listOf(2L, true, "b"), query("UNWIND [2, 'b', true, 2] AS t RETURN DISTINCT t AS u ORDER BY u DESC"))
        assertEquals(listOf("b", "true", "2"), query("UNWIND [2, 'b', true] AS t RETURN toString(t) AS s ORDER BY t"))
        // Among their own kind: texts by their code points, and whole and floating-point numbers as numbers.
        assertEquals(listOf("a", "～", "😀", 1L), query("UNWIND ['😀', '～', 1, 'a'] AS t RETURN t ORDER BY t"))
        assertEquals(listOf(true, 0L, 0.5, 1L, 1.5), query("UNWIND [1, 0.5, true, 1.5, 0] AS t RETURN t ORDER BY t"))
        // Paged by the query that returns them, and nulls first descending, carried out of a CALL { … }.
        assertEquals(listOf(listOf(2L), "A", "b", false, true), query("UNWIND $values AS t RETURN t ORDER BY t SKIP 2 LIMIT 5"))
        assertEquals(listOf(2.5, 1L, -1L, true), query("UNWIND $values AS t RETURN t ORDER BY t DESC SKIP 1 LIMIT 4"))
        assertEquals(listOf(null, null, 1L), query("CALL { UNWIND [1, null, 'a', true, null, [1]] AS t RETURN t ORDER BY t DESC LIMIT 3 } RETURN t"))
        // Collected in the order a WITH gives them, and indexed or iterated there.
        assertEquals(listOf(ascending.dropLast(1).reversed()), query("UNWIND $values AS t WITH t ORDER BY t DESC WITH collect(t) AS xs RETURN xs"))
        assertEquals(listOf(ascending.take(3)), query("UNWIND $values AS t WITH t ORDER BY t RETURN [x IN collect(t) | x][0..3]"))
        assertEquals(listOf(listOf(listOf(2L), "A", "b", false, true)), query("UNWIND $values AS t WITH t ORDER BY t SKIP 2 LIMIT 5 RETURN collect(t)"))
        // The last query of a UNION sorted, and a UNION carried out of a CALL { … } sorted and paged.
        assertEquals(listOf(2L, "b", true, mapOf("a" to 1L), listOf(1L), "a", null), query("UNWIND [2, 'b', true] AS t RETURN t UNION UNWIND [[1], {a: 1}, null, 'a'] AS t RETURN t ORDER BY t"))
        assertEquals(listOf(listOf(1L), "b", true, 2L, null), query("CALL { UNWIND [2, 'b'] AS t RETURN t UNION UNWIND [true, [1], null] AS t RETURN t } RETURN t ORDER BY t"))
        assertEquals(listOf(2L, true, "b"), query("CALL { UNWIND [2, 'b'] AS t RETURN t UNION UNWIND [true, [1], null] AS t RETURN t } WITH t ORDER BY t DESC SKIP 1 LIMIT 3 RETURN t"))
    }

    @Test
    fun `a property stored as several kinds sorts as Cypher orders their kinds`() {
        // Beside the spec's case since v0.6.16 (#299): a property read from the store may be of any kind, so its kind is ranked first.
        // Postgres puts a number before a truth value, and a list last (#307).
        if (pm.type == DatabaseType.POSTGRES) return
        clear()
        seed("CREATE (:Kind {v: 2}), (:Kind {v: 'b'}), (:Kind {v: true}), (:Kind {v: [1]}), (:Kind {v: 1.5}), (:Kind {v: 'B'}), (:Kind {v: false}), (:Kind)")
        assertEquals(listOf(null, 2L), query("CALL { MATCH (k:Kind) RETURN k.v AS v ORDER BY v DESC LIMIT 2 } RETURN v"))
        assertEquals(listOf(listOf(listOf(1L), "B", "b", false, true, 1.5, 2L)), query("MATCH (k:Kind) WITH k ORDER BY k.v WITH collect(k.v) AS vs RETURN vs"))
        assertEquals(listOf(2L, 1.5, true), query("MATCH (k:Kind) RETURN k.v ORDER BY k.v DESC SKIP 1 LIMIT 3"))
    }

    @Test
    fun `lists of several kinds of item, nested, sort item by item among values of other kinds`() {
        // Not in the spec yet (#299): a list sorts first among values of other kinds, and among lists item by item, the
        // items of each as Cypher orders their kinds at any depth. Postgres takes jsonb's order (#307), and Oracle puts a
        // number before a text and a null first within a list (#205).
        if (pm.type == DatabaseType.POSTGRES || pm.type == DatabaseType.ORACLE) return
        val values = "[[1, 'a'], 'x', [[2], 1], [[2], 'b'], [1, null], 3, [1], [[2], [1]], [{a: 1}], [true]]"
        val ascending = listOf(
            listOf(mapOf("a" to 1L)), listOf(listOf(2L), listOf(1L)), listOf(listOf(2L), "b"), listOf(listOf(2L), 1L),
            listOf(true), listOf(1L), listOf(1L, "a"), listOf(1L, null), "x", 3L,
        )
        assertEquals(ascending, query("UNWIND $values AS t RETURN t ORDER BY t"))
        assertEquals(ascending.reversed(), query("UNWIND $values AS t RETURN t ORDER BY t DESC"))
        assertEquals(ascending.take(4), query("CALL { UNWIND $values AS t RETURN t ORDER BY t LIMIT 4 } RETURN t"))
    }

    @Test
    fun `a text sorts by its code points where its sort key is long enough to be worked out in a subquery`() {
        // Beside the spec's cases since v0.6.10 (#273): Postgres binds a long term once in a subquery, which gives its sort key as a row.
        val key = "coalesce(toLower(toUpper(trim(t))), toUpper(t), 'zzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzz') + t"
        assertEquals(listOf("a", "B", "b"), query("UNWIND ['b', 'B', 'a'] AS t RETURN DISTINCT t ORDER BY $key"))
        assertEquals(listOf("b", "B", "a"), query("UNWIND ['b', 'B', 'a'] AS t RETURN DISTINCT t ORDER BY $key DESC"))
    }

    /** The Cypher of the [i]th item of a long literal, and what it gives: of seven kinds in turn, a null among them. */
    private fun longItem(i: Int): Pair<String, Any?> = when (i % 7) {
        0 -> "$i" to i.toLong()
        1 -> "'s$i'" to "s$i"
        2 -> "null" to null
        3 -> "$i.5" to i + 0.5
        4 -> (i % 2 == 0).let { "$it" to it }
        5 -> "[$i, 'n']" to listOf(i.toLong(), "n")
        else -> "{k: $i}" to mapOf("k" to i.toLong())
    }

    @Test
    fun `a list literal of more than 100 items keeps its items, in order, returned, tested with IN, unwound and in a comprehension`() {
        // Not in the spec yet (#332): Postgres and SQLite take at most 100 arguments to a function, which wrote the whole list.
        for (n in listOf(100, 101, 250, 1001)) {
            val items = (0 until n).map(::longItem)
            val list = items.joinToString(", ", "[", "]") { it.first }
            val expected = items.map { it.second }
            val lastWhole = (0 until n).last { it % 7 == 0 }
            assertEquals(listOf(expected), query("RETURN $list"), "$n items")
            assertEquals(listOf(listOf(n.toLong(), expected.last(), expected[n - 2])), query("WITH $list AS xs RETURN size(xs), xs[-1], xs[${n - 2}]"), "$n items")
            assertEquals(expected, query("UNWIND $list AS x RETURN x"), "$n items")
            assertEquals(listOf(expected.filterNotNull()), query("RETURN [x IN $list WHERE x IS NOT NULL | x]"), "$n items")
            assertEquals(listOf(n.toLong()), query("RETURN size([x IN $list | x IS NULL])"), "$n items")
            // A null among the items makes a value not found null, not false, as in Cypher. A list of numbers and nulls is
            // tested whole, as JSON.
            val numbers = (0 until n).joinToString(", ", "[", "]") { if (it % 7 == 2) "null" else "$it" }
            assertEquals(listOf(listOf(true, null)), query("RETURN $lastWhole IN $numbers, 999999 IN $numbers"), "$n items")
            // A list of several kinds: its constants are tested at once, as one list, and its nulls make a value not found null (#360).
            // One a statement: on Oracle, each copy of a 1,001-item literal takes about 180 MB of PGA to build.
            listOf("$lastWhole" to true, "999999" to null, "-1" to null).forEach { (value, found) ->
                assertEquals(listOf(found), query("RETURN $value IN $list"), "$value IN $n items")
            }
            // Two lists of several kinds are compared item by item, in a few hundred characters of SQL each. Oracle, whose memory
            // the suite's other sessions share, runs out of it reading the comparisons of 1001 (#404), so isn't asked them.
            if (n > 250 && pm.type == DatabaseType.ORACLE) continue
            // Compared with itself item by item, each pair equal but the nulls, which are null beside each other.
            assertEquals(listOf(null), query("RETURN $list = $list"), "$n items")
        }
    }

    @Test
    fun `a value of each kind tested with IN against a long list literal of several kinds, a null among them, as Cypher tests it`() {
        // Not in the spec yet (#360): on Oracle, -1 IN 1,001 such items compiled to 1.6 MB, and ran out of PGA.
        for (n in listOf(10, 101, 1001)) {
            val items = (0 until n).map(::longItem)
            val list = items.joinToString(", ", "[", "]") { it.first }
            val noNulls = items.filter { it.second != null }.joinToString(", ", "[", "]") { it.first }
            val lastWhole = (0 until n).last { it % 7 == 0 }
            // Not found beside a null is null; found, a nested list, a map, a float equal to a whole number and a truth value are true.
            // One a statement: on Oracle, each copy of a 1,001-item literal takes about 180 MB of PGA to build.
            listOf(
                "-1 IN $list" to null, "$lastWhole IN $list" to true, "null IN $list" to null, "[5, 'n'] IN $list" to true,
                "{k: 6} IN $list" to true, "7.0 IN $list" to true, "true IN $list" to true, "'s1' IN $list" to true,
                "-1 IN $noNulls" to false, "'s1' IN $noNulls" to true,
            ).forEach { (tested, expected) -> assertEquals(listOf(expected), query("RETURN $tested"), "${tested.substringBefore(" IN ")} IN $n items") }
            assertEquals(listOf(null, true, null), query("UNWIND [-1, 0, null] AS x RETURN x IN $list"), "$n items")
            assertEquals(listOf(0L, 7L, "s1"), query("UNWIND [-1, 0, 7, null, 's1'] AS x WITH x WHERE x IN $list RETURN x"), "$n items")
            assertEquals(listOf(-1L), query("UNWIND [-1, 0, 7, null, 's1'] AS x WITH x WHERE NOT x IN $noNulls RETURN x"), "$n items")
            assertEquals(emptyList(), query("UNWIND [-1, 0, 7, null, 's1'] AS x WITH x WHERE NOT x IN $list RETURN x"), "$n items")
        }
        // A truth value is no number, a float is equal to a whole number, and an item that holds a null makes its comparison null
        // where nothing else differs.
        assertEquals(
            listOf(listOf(null, false, true, null, null, false, null, true, false)),
            query("RETURN true IN [1, 's', null], true IN [1, 's'], 3.0 IN [3, 's', null], [5, null] IN [[5, null], 1, 2], " +
                "[5, 'n'] IN [[5, null], 1, 2], [5, 'n'] IN [[6, null], 1, 2], {k: 6} IN [{k: null}, 1, 2], 1 IN [1, 2, null], 1 IN [true, 1.5, 's']"),
        )
        // A value that holds a null, against constants that hold none: null where an item is equal but for the null.
        assertEquals(
            listOf(listOf(null, null, false), listOf(true, true, false), listOf(null, null, null)),
            query("UNWIND [[5, null], [6, 'n'], null] AS v RETURN [v IN [[5, 1], [6, 'n'], 3], v IN [[7, 1], [6, 'n'], 3, null], v IN [[7, 1], 3]]"),
        )
    }

    @Test
    fun `a long list or map literal without a null equals the same value given as a parameter or collected`() {
        // Not in the spec yet (#332). Text holding the brackets and commas a long literal is spliced at on Postgres.
        fun item(i: Int): Pair<String, Any?> = when (i % 4) {
            0 -> "$i" to i.toLong()
            1 -> "'a], [b}, {$i'" to "a], [b}, {$i"
            2 -> "[$i, [$i]]" to listOf(i.toLong(), listOf(i.toLong()))
            else -> "{k: [$i], m: {n: $i}}" to mapOf("k" to listOf(i.toLong()), "m" to mapOf("n" to i.toLong()))
        }
        for (n in listOf(101, 200, 201)) {
            val items = (0 until n).map(::item)
            val list = items.joinToString(", ", "[", "]") { it.first }
            val expected = items.map { it.second }
            assertEquals(listOf(expected), query("RETURN $list"), "$n items")
            assertEquals(listOf(true), query("RETURN $list = \$p", mapOf("p" to expected)), "$n items")
            assertEquals(listOf(true), query("UNWIND $list AS x WITH collect(x) AS xs RETURN xs = $list"), "$n items")
            val entries = (0 until n).map { "k$it" to item(it) }
            val map = entries.joinToString(", ", "{", "}") { (key, item) -> "$key: ${item.first}" }
            val expectedMap = entries.associate { (key, item) -> key to item.second }
            assertEquals(listOf(expectedMap), query("RETURN $map"), "$n entries")
            assertEquals(listOf(true), query("RETURN $map = \$p", mapOf("p" to expectedMap)), "$n entries")
        }
    }

    @Test
    fun `a map literal of more than 50 entries keeps its entries, in order, returned, read and projected`() {
        // Not in the spec yet (#332): two arguments each, past 50 entries a map passed the 100 Postgres and SQLite take.
        for (n in listOf(50, 51, 120)) {
            val entries = (0 until n).map { "k$it" to longItem(it) }
            val map = entries.joinToString(", ", "{", "}") { (key, item) -> "$key: ${item.first}" }
            val expected = entries.associate { (key, item) -> key to item.second }
            val returned = query("RETURN $map").single() as Map<*, *>
            assertEquals(expected, returned, "$n entries")
            // Its keys in the order written, where the store keeps them so: Neo4j and Oracle do for a few keys, not for 50.
            if (pm.type == DatabaseType.POSTGRES || pm.type == DatabaseType.SQLITE) assertEquals(expected.keys.toList(), returned.keys.toList(), "$n entries")
            assertEquals(listOf(listOf(n.toLong(), expected["k${n - 1}"], expected["k${n - 2}"])), query("WITH $map AS m RETURN size(keys(m)), m.k${n - 1}, m['k${n - 2}']"), "$n entries")
            assertEquals(listOf(null), query("RETURN $map = $map"), "$n entries")
            // Set over a map by a projection, which SQLite wrote by one call too.
            val projected = entries.joinToString(", ") { (key, item) -> "$key: ${item.first}" }
            assertEquals(listOf(mapOf("a" to 1L) + expected), query("WITH {a: 1} AS m RETURN m {.*, $projected}"), "$n entries")
        }
    }

    @Test
    fun `two lists are ordered item by item, and a pair that is not ordered makes the comparison null`() {
        // #349: the SQL stores gave null for <, <=, > and >= of two lists. The first pair that is not equal decides, a list that starts
        // the other comes first, and a pair with a null or of two kinds is not ordered, as on Neo4j.
        fun row(cypher: String) = query(cypher).single()
        assertEquals(
            listOf(false, true, true, true, false, true, true, true),
            row("WITH [1, 2] AS l RETURN [l < l, l <= l, l < [1, 3], l > [1], [] < [], [] <= [], [] < [null], [] < [1]]"),
        )
        // A null, or values of two kinds, before the pair that decides.
        assertEquals(
            listOf(true, null, null, null, null, true, true, false, null),
            row("RETURN [[1, null] < [2, 3], [null, 1] < [2, 3], [1, null] <= [1, null], [null] <= [null], [1, 'a'] < [1, 2], [1, 'a'] < [2], [1] < [1, 'a'], [1, null] < [1], [true] < [1]]"),
        )
        // Nested lists, item by item at any depth.
        assertEquals(
            listOf(true, null, true, true, null, true, true, true, true),
            row(
                "RETURN [[[1, 2]] < [[1, 3]], [[1]] < [1], [[1], 2] < [[1], 3], [[1, null]] < [[2]], [[null, 1]] < [[null, 2]], [[1]] < [[1, 0]], " +
                    "[[]] < [[], 1], [[1, 2], [3]] < [[1, 2], [3, null]], [[1, 2], 'x'] < [[1, 3], 1]]"
            ),
        )
        // Numbers of either kind as numbers, texts by their code points, false before true; two maps that are equal are equal.
        assertEquals(
            listOf(true, true, false, true, true, true, true, true),
            row("RETURN [[1] < [1.5], [2.0] <= [2], ['a'] < ['B'], [false] < [true], ['😀'] > ['～'], [{a: 1}] <= [{a: 1}], [1, 3] > [1, 2, 5], [1, 2] >= [1, 2]]"),
        )
        // A list beside null or a value of another kind.
        assertEquals(listOf(null, null, null, null), row("WITH [1, 2] AS l RETURN [l < null, null < l, l < 1, l >= 'a']"))
        // Temporal values: a zoned one as the moment it is, two of different kinds not ordered, and durations equal or not ordered.
        assertEquals(
            listOf(true, null, null, true, true, true, true, true),
            row(
                "RETURN [[date('2024-01-01')] < [date('2024-01-02')], [date('2024-01-01')] < [localdatetime('2024-01-02T00:00')], " +
                    "[duration('P1D')] < [duration('P2D')], [duration('P1D')] <= [duration('P1D')], " +
                    "[datetime('2024-01-01T10:00+02:00')] < [datetime('2024-01-01T09:00Z')], [] < [duration('P1D')], " +
                    "[time('10:00+01:00')] < [time('09:30Z')], [localtime('10:00')] < [localtime('10:00:00.5')]]"
            ),
        )
        assertEquals(
            listOf(true, true, null),
            row(
                "RETURN [[[datetime('2024-01-01T10:00+02:00')]] < [[datetime('2024-01-01T09:00Z')]], [[date('2024-01-01')]] < [[date('2024-01-01')], []], " +
                    "[[date('2024-01-01')]] < [[localdatetime('2024-01-02T00:00')]]]"
            ),
        )
        // A temporal value beside a text is not ordered, though its ISO text would be; a null beside a temporal value is not either.
        assertEquals(
            listOf(null, null, null, null, true, false, true),
            row(
                "RETURN [[date('2024-01-01')] < ['2024-01-02'], [duration('P1D')] < ['P2D'], ['2024-01-02'] > [date('2024-01-01')], " +
                    "[date('2024-01-01'), null] < [date('2024-01-01'), date('2024-01-02')], [date('2024-01-01'), null] < [date('2024-01-02'), null], " +
                    "[localdatetime('2024-01-01T10:00'), null] <= [localdatetime('2024-01-01T10:00')], " +
                    "[datetime('2024-01-01T10:00+02:00'), null] < [datetime('2024-01-01T09:00Z'), null]]"
            ),
        )
        // Three levels deep, a truth value after another, a whole number beside a float, and whole numbers past 2^53.
        assertEquals(
            listOf(true, null, null, false, true, true),
            row(
                "RETURN [[[[1]]] < [[[2]]], [[[1, null]]] < [[[1, 2]]], [null] < [1], [1] < [1.0], [9007199254740993] > [9007199254740992], " +
                    "[true, false] < [true, true]]"
            ),
        )
        // The issue's statements: a list of local moments, written and made item by item in a comprehension.
        assertEquals(
            listOf(false, true, true),
            row("WITH [localdatetime('2024-03-15T10:00:00')] AS l RETURN [l < l, l <= l, l < [localdatetime('2024-03-15T10:00:00') + duration({minutes: 1})]]"),
        )
        assertEquals(
            listOf(listOf(2L, false, true, true), listOf(1L, false, true, true), listOf(2L, false, true, true)),
            query(
                "UNWIND [2, 1, 2] AS k WITH k, [i IN range(1, k) | localdatetime('2024-03-15T10:00:00') + duration({minutes: i})] AS l " +
                    "RETURN [k, l < l, l <= l, l = l]"
            ),
        )
        // In a WHERE, of lists unwound.
        assertEquals(listOf(listOf(1L, 2L), listOf(1L), emptyList<Any>()), query("UNWIND [[1, 2], [1], [2], [1, null], []] AS l WITH l WHERE l < [1, 5] RETURN l"))
    }

    @Test
    fun `two lists are ordered in an aggregate's argument, beside a walk, against a long literal, and out of an unwound map`() {
        // #349 beside #359, which compiles an aggregate's argument once only to see, #362's literals written in parts, and #381's
        // temporal values of an unwound map: on Oracle, the query declares its function once, and calls it.
        clear()
        seed("CREATE (a:L {m: 1, l: [3]})-[:NEXT]->(b:L {m: 2, l: [1]})-[:NEXT]->(:L {m: 3, l: [1, 5]})")
        assertEquals(listOf(2L), query("MATCH (n:L) RETURN count(CASE WHEN n.l < [2] THEN 1 END)"))
        assertEquals(
            listOf(listOf(2L, 1L), listOf(1L, 2L)),
            query("MATCH (a:L)-[:NEXT*1..2]->(b:L) RETURN a.m AS a, count(*) AS c ORDER BY sum(CASE WHEN b.l < [2] THEN 1 ELSE 0 END)"),
        )
        val long = (1..150).joinToString(", ", "[", "]")
        assertEquals(listOf(true, false), query("UNWIND [[1, 2], [200]] AS l RETURN l < $long"))
        val unwound = "UNWIND [0, 1] AS k WITH k, [{l: [i IN range(1, 3) | localdatetime('2024-03-15T10:00:00') + duration({minutes: i + k})], " +
            "z: [i IN range(1, 3) | datetime('2024-03-15T10:00:00+02:00') + duration({minutes: i + k})]}] AS ms UNWIND ms AS t WITH k, t.l AS l, t.z AS z"
        // A zoned value read out of a map compares as its text on the SQL stores, as it sorts, so the one beside it keeps its offset.
        assertEquals(
            listOf(listOf(0L, true, true), listOf(1L, false, false)),
            query("$unwound RETURN [k, l < [localdatetime('2024-03-15T10:02:00')], z < [datetime('2024-03-15T10:01:30+02:00')]] ORDER BY k"),
        )
    }

    @Test
    fun `keys() gives each row's own keys, of a node, a relationship, a map or a parameter, in a comprehension, a quantifier, a DISTINCT or an order`() {
        // On Oracle every row had the first row's keys (#414): the map's data guide was worked out by a subquery in a lateral
        // view's select list, which Oracle works out once. The spec's cases read one row's keys only.
        clear()
        seed(
            "CREATE (a:Keyed {id: 1, name: 'Andres', surname: 'Lopez'}), (b:Keyed {id: 2, otherName: 'Andres', otherSurname: 'Lopez'}), " +
                "(c:Keyed {id: 3, a: 1}), (d:Keyed {id: 4, b: 2}), (a)-[:KEYED {w: 1, p: 1}]->(b), (c)-[:KEYED {w: 2, q: 2, z: 3}]->(d)"
        )
        assertEquals(
            listOf(
                listOf(1L, "id"), listOf(1L, "name"), listOf(1L, "surname"), listOf(2L, "id"), listOf(2L, "otherName"), listOf(2L, "otherSurname"),
                listOf(3L, "a"), listOf(3L, "id"), listOf(4L, "b"), listOf(4L, "id"),
            ),
            query("MATCH (n:Keyed) UNWIND keys(n) AS k RETURN n.id, k ORDER BY n.id, k"),
        )
        // The TCK's Graph8 #2.
        assertEquals(
            listOf("a", "b", "id", "name", "otherName", "otherSurname", "surname"),
            query("MATCH (n:Keyed) UNWIND keys(n) AS x RETURN DISTINCT x ORDER BY x"),
        )
        assertEquals(listOf(listOf(3L, 3L, 2L, 2L)), query("MATCH (n:Keyed) WITH n ORDER BY n.id RETURN collect(size(keys(n)))"))
        assertEquals(listOf(false, false, false, true), query("MATCH (n:Keyed) RETURN 'b' IN keys(n) ORDER BY n.id"))
        assertEquals(
            listOf(emptyList(), emptyList(), listOf("a!"), listOf("b!")),
            query("MATCH (n:Keyed) RETURN [k IN keys(n) WHERE k IN ['a', 'b'] | k + '!'] ORDER BY n.id"),
        )
        assertEquals(
            listOf(listOf(1L, "p"), listOf(1L, "w"), listOf(2L, "q"), listOf(2L, "w"), listOf(2L, "z")),
            query("MATCH (:Keyed)-[r:KEYED]->() UNWIND keys(r) AS k RETURN r.w, k ORDER BY r.w, k"),
        )
        assertEquals(listOf(listOf("a"), listOf("b")), query("UNWIND [{a: 1}, {b: 2}] AS m RETURN keys(m)"))
        assertEquals(listOf(listOf("a"), listOf("b")), query("UNWIND \$ms AS m RETURN keys(m)", mapOf("ms" to listOf(mapOf("a" to 1L), mapOf("b" to 2L)))))
        assertEquals(listOf(listOf(listOf("a"), listOf("b"))), query("WITH [{a: 1}, {b: 2}] AS ms RETURN [m IN ms | keys(m)]"))
        assertEquals(
            listOf(listOf(listOf("a"), listOf("c")), listOf(listOf("b"), listOf("c"))),
            query("UNWIND [{a: 1}, {b: 2}] AS m RETURN [x IN [m, {c: 3}] | keys(x)]"),
        )
        assertEquals(listOf(listOf("a"), listOf("b")), query("UNWIND [{b: 1}, {a: 2}, {b: 3}] AS m RETURN DISTINCT keys(m) ORDER BY keys(m)"))
        assertEquals(listOf(2L, 1L), query("UNWIND [{b: 1}, {a: 2}] AS m RETURN coalesce(m.a, m.b) ORDER BY keys(m)"))
        // A quantifier over each row's keys in a WHERE, the keys of a relationship an OPTIONAL MATCH didn't find, and of maps
        // in a list each row holds.
        assertEquals(
            listOf(4L),
            query(
                "UNWIND \$rows AS row MATCH (n:Keyed {id: row.id}) WHERE any(k IN keys(row.props) WHERE k = 'b') RETURN n.id",
                mapOf("rows" to listOf(mapOf("id" to 1L, "props" to mapOf("a" to 1L)), mapOf("id" to 4L, "props" to mapOf("b" to 2L)))),
            ),
        )
        assertEquals(
            listOf(listOf(1L, 2L), listOf(2L, null), listOf(3L, 3L), listOf(4L, null)),
            query("MATCH (n:Keyed) OPTIONAL MATCH (n)-[r:KEYED]->() RETURN n.id, size(keys(r)) ORDER BY n.id"),
        )
        assertEquals(
            listOf(listOf(1L, 2L), listOf(3L)),
            query("UNWIND [[{a: 1}, {b: 2, c: 3}], [{d: 4, e: 5, f: 6}]] AS l RETURN [x IN l | size(keys(x))]"),
        )
    }

    @Test
    fun `x IN a list each row works out by a subquery finds the row's items, in a WHERE, an EXISTS, a RETURN, a quantifier and an UNWIND`() {
        // Not in the spec yet: on Oracle such a list was worked out by a subquery in a lateral view's select list, which Oracle
        // works out once, not for each row, where that view is first in a subquery's FROM: the WHEREs found nothing (#433).
        clear()
        seed("CREATE (:K {a: 1}), (:K {b: 2}), (:K {a: 3, b: 4}), (:P {name: 'a'})-[:R]->(:Q {name: 'x'}), (:P {name: 'b'})-[:R]->(:Q {name: 'y'})")
        // The issue's statements.
        assertEquals(listOf(2L), query("UNWIND [1, 2] AS k WITH k WHERE 2 IN [i IN range(1, k) | i] RETURN k"))
        assertEquals(listOf(2L), query("MATCH (n:K) WHERE 'b' IN keys(n) RETURN count(n)"))
        assertEquals(listOf(2L), query("MATCH (n:K) WHERE 'b' IN [k IN keys(n) | k] RETURN count(n)"))
        assertEquals(
            listOf(mapOf("b" to 2L), mapOf("a" to 3L, "b" to 4L)),
            query("UNWIND [{a: 1}, {b: 2}, {a: 3, b: 4}] AS m WITH m WHERE 'b' IN keys(m) RETURN m"),
        )
        // A comprehension that filters, and a list a pattern comprehension collects, in a WHERE, an EXISTS and a RETURN.
        assertEquals(listOf(3L), query("UNWIND [1, 2, 3] AS k WITH k WHERE 3 IN [i IN range(1, k) WHERE i > 1 | i] RETURN k"))
        assertEquals(listOf("b"), query("MATCH (p:P) WHERE 'y' IN [(p)-[:R]->(q) | q.name] RETURN p.name"))
        assertEquals(listOf("b"), query("MATCH (p:P) WHERE EXISTS { MATCH (p)-[:R]->(q) WHERE 'y' IN [(p)-->(r) | r.name] } RETURN p.name"))
        assertEquals(listOf(listOf(3L, 4L)), query("MATCH (n:K) WHERE EXISTS { MATCH (m:K) WHERE m.a = n.a AND 'b' IN keys(n) } RETURN n.a, n.b"))
        assertEquals(listOf(listOf(1L, false), listOf(2L, true)), query("UNWIND [1, 2] AS k RETURN k, 2 IN [i IN range(1, k) | i] ORDER BY k"))
        assertEquals(listOf(listOf("a", false), listOf("b", true)), query("MATCH (p:P) RETURN p.name, 'y' IN [(p)-[:R]->(q) | q.name] ORDER BY p.name"))
        // Quantifiers over such a list.
        val each = "UNWIND [1, 2, 3] AS k WITH k WHERE"
        assertEquals(listOf(3L), query("$each any(i IN [j IN range(1, k) | j] WHERE i = 3) RETURN k"))
        assertEquals(listOf(1L, 2L), query("$each all(i IN [j IN range(1, k) | j] WHERE i < 3) RETURN k ORDER BY k"))
        assertEquals(listOf(1L), query("$each none(i IN [j IN range(1, k) | j] WHERE i = 2) RETURN k"))
        assertEquals(listOf(2L), query("$each single(i IN [j IN range(1, k) | j] WHERE i >= 2) RETURN k"))
        assertEquals(listOf(2L), query("MATCH (n:K) WHERE any(x IN keys(n) WHERE x = 'b') RETURN count(n)"))
        assertEquals(listOf(1L), query("MATCH (n:K) WHERE none(x IN keys(n) WHERE x = 'b') RETURN count(n)"))
        // Unwound beside the table whose row it reads.
        assertEquals(listOf(listOf(1L, 1L), listOf(2L, 1L), listOf(2L, 2L)), query("UNWIND [1, 2] AS k UNWIND [i IN range(1, k) | i] AS j RETURN k, j ORDER BY k, j"))
        assertEquals(listOf(listOf("a", "x"), listOf("b", "y")), query("MATCH (p:P) UNWIND [(p)-[:R]->(q) | q.name] AS x RETURN p.name, x ORDER BY p.name"))
        // A list that may hold temporal values, which Oracle reads by its places.
        assertEquals(listOf(2L), query("UNWIND [1, 2] AS k WITH k WHERE 2 IN [i IN range(1, k) | CASE WHEN i = 2 THEN 2 ELSE date('2024-01-01') END] RETURN k"))
        assertEquals(listOf(2L), query("UNWIND [1, 2] AS k WITH k WHERE 2 IN [i IN range(1, k) | coalesce(CASE WHEN i = 2 THEN 2 END, date('2024-01-01'))] RETURN k"))
        assertEquals(
            listOf(listOf(1L, 1L), listOf(2L, 1L), listOf(2L, 2L)),
            query("UNWIND [1, 2] AS k UNWIND [i IN range(1, k) | date('2024-01-01') + duration({days: i - 1})] AS t RETURN k, t.day ORDER BY k, t.day"),
        )
    }

    @Test
    fun `a list each row works out by a subquery is read for each row in a CALL, a WITH, an OPTIONAL MATCH, a COUNT, a comprehension and reduce`() {
        // #433: each reads keys(n) where a subquery's FROM may begin with the list's view. Before the fix, Oracle gave the OPTIONAL
        // MATCH no m.b and the COUNT 0 on every row.
        clear()
        seed("CREATE (:K {a: 1}), (:K {b: 2}), (:K {a: 3, b: 4})")
        assertEquals(listOf(2L), query("MATCH (n:K) CALL { WITH n RETURN keys(n) AS ks } WITH n, ks WHERE 'b' IN ks RETURN count(n)"))
        assertEquals(listOf(2L), query("MATCH (n:K) WITH n, [k IN keys(n) | k] AS ks WHERE 'b' IN ks RETURN count(n)"))
        assertEquals(listOf(2L), query("MATCH (n:K) WHERE size([k IN keys(n) WHERE k = 'b']) > 0 RETURN count(n)"))
        assertEquals(listOf(2L), query("MATCH (n:K) WHERE reduce(s = 0, k IN keys(n) | s + CASE WHEN k = 'b' THEN 1 ELSE 0 END) = 1 RETURN count(n)"))
        assertEquals(
            listOf(listOf(1L, null), listOf(3L, 4L), listOf(null, null)),
            query("MATCH (n:K) OPTIONAL MATCH (m:K) WHERE m.a = n.a AND 'b' IN keys(m) RETURN n.a, m.b ORDER BY n.a"),
        )
        assertEquals(
            listOf(listOf(1L, 0L), listOf(3L, 3L), listOf(null, 3L)),
            query("MATCH (n:K) RETURN n.a, COUNT { MATCH (m:K) WHERE 'b' IN keys(n) } ORDER BY n.a"),
        )
    }

    @Test
    fun `texts, text functions and arithmetic over an aggregate's result, beside grouping keys, a walk, DISTINCT and an order`() {
        // #373: an operation over an aggregate's result is worked out over the aggregate's column, where it would bind a value;
        // the three aggregates concatenated ran the compiler out of memory on Oracle, and compiled to 68 MB on Postgres.
        clear()
        seed(
            "CREATE (a:CyAgg {k: 'x', title: 'Dr', first: 'Ann', last: 'Bell', name: ' Bo ', a: 1, b: 10})-[:NEXT]->" +
                "(b:CyAgg {k: 'x', title: 'Mr', first: 'Cy', last: 'Ames', name: ' Al ', a: 3, b: 20})-[:NEXT]->" +
                "(:CyAgg {k: 'y', title: 'Ms', first: 'Di', last: 'Cole', name: ' Ed ', a: 5, b: 30})"
        )
        val all = "MATCH (n:CyAgg)"
        val ordered = "MATCH (n:CyAgg) WITH n ORDER BY n.a"
        assertEquals(listOf("Ms: Di Cole"), query("$all RETURN max(n.title) + ': ' + max(n.first) + ' ' + max(n.last)"))
        assertEquals(listOf("Dr: Ann Bell"), query("$ordered RETURN head(collect(n.title)) + ': ' + head(collect(n.first)) + ' ' + head(collect(n.last))"))
        assertEquals(
            listOf(listOf(" bo ", "Ed", "I", "bo")),
            query(
                "$ordered RETURN [toLower(toLower(toLower(toLower(collect(n.name)[0])))), trim(trim(max(n.name))), " +
                    "substring(substring(toUpper(max(n.first)), 0), 1), toLower(trim(head(collect(n.name))))]"
            ),
        )
        assertEquals(listOf(listOf(3L, 41L)), query("$all RETURN [sum(n.a) / count(*), (sum(n.a) + sum(n.b)) * 2 / count(*) - max(n.a)]"))
        // Beside a grouping key, ordered by it, and by an operation over aggregates, which Neo4j sorts by only where it is an item.
        assertEquals(listOf(listOf("x", "Mr: bell"), listOf("y", "Ms: cole")), query("$all RETURN n.k AS k, max(n.title) + ': ' + toLower(max(n.last)) AS t ORDER BY k"))
        assertEquals(
            listOf(listOf("y", "coleDi"), listOf("x", "amesCy")),
            query("$all RETURN n.k AS k, toLower(min(n.last)) + max(n.first) AS t ORDER BY toLower(min(n.last)) + max(n.first) DESC"),
        )
        assertEquals(listOf(listOf("y", 30L), listOf("x", 15L)), query("$all RETURN n.k AS k, sum(n.b) / count(*) AS m ORDER BY sum(n.b) / count(*) DESC"))
        // DISTINCT, with a key and without.
        assertEquals(listOf(listOf("x", "cy2"), listOf("y", "di1")), query("$all RETURN DISTINCT n.k AS k, toLower(max(n.first)) + toString(count(*)) AS t ORDER BY k"))
        assertEquals(listOf("Ms: Di Cole"), query("$all RETURN DISTINCT max(n.title) + ': ' + max(n.first) + ' ' + max(n.last)"))
        // Beside a variable-length walk, in an item, and in an order term too.
        val walk = "MATCH (s:CyAgg)-[:NEXT*1..2]->(e:CyAgg)"
        assertEquals(listOf("Mr: Cy Ames"), query("$walk RETURN min(e.title) + ': ' + min(e.first) + ' ' + min(e.last)"))
        val sorted = "toLower(toLower(max(e.last))) + toString(sum(e.a))"
        assertEquals(listOf(listOf("Cy", "cole5"), listOf("Ann", "cole8")), query("$walk RETURN s.first AS s, $sorted AS t ORDER BY $sorted"))
        assertEquals(listOf(listOf("Cy", "cole5")), query("$walk RETURN s.first AS s, $sorted AS t ORDER BY $sorted DESC SKIP 1 LIMIT 1"))
        // An order term that reads an item by its name beside an aggregate, with a walk and without.
        assertEquals(listOf(listOf("y", 5L), listOf("x", 4L)), query("$all RETURN n.k AS k, sum(n.a) AS m ORDER BY toString(10 - sum(n.a)) + toLower(toLower(k))"))
        assertEquals(listOf(listOf("Cy", 5L), listOf("Ann", 8L)), query("$walk RETURN s.first AS s, sum(e.a) AS c ORDER BY toLower(toLower(s)) + toString(sum(e.a)) DESC"))
        // Where a comprehension's own name hides an item's, and where the item's expression reads a name the comprehension binds.
        assertEquals(listOf(listOf("y", 5L), listOf("x", 4L)), query("$all RETURN n.k AS k, sum(n.a) AS m ORDER BY toString([k IN [10] | k - m][0]) + toString(sum(n.a))"))
        assertEquals(listOf(listOf("y", 5L), listOf("x", 4L)), query("$all RETURN n.k AS k, sum(n.a) AS m ORDER BY [n IN ['b'] | k + n][0] + toString(sum(n.a)) DESC"))
        // Beside a key that is an expression, in a CASE and in a map.
        val texts = "toLower(max(n.title)) + ': ' + toLower(max(n.last))"
        assertEquals(listOf(listOf(2L, "dr: bell"), listOf(4L, "mr: ames"), listOf(6L, "ms: cole")), query("$all RETURN n.a + 1 AS k, $texts AS t ORDER BY k"))
        assertEquals(listOf(listOf("x", "mr: bell"), listOf("y", "")), query("$all RETURN n.k AS k, CASE WHEN count(*) > 1 THEN $texts ELSE '' END AS t ORDER BY k"))
        assertEquals(
            listOf(listOf("x", mapOf("t" to "mr: bell", "c" to 3L)), listOf("y", mapOf("t" to "ms: cole", "c" to 2L))),
            query("$all RETURN n.k AS k, {t: $texts, c: count(*) + 1} AS m ORDER BY k"),
        )
        // Over no rows, the aggregate is null, and so is what is worked out over it; a count is 0.
        assertEquals(listOf(null), query("$all WHERE n.k = 'z' RETURN toLower(max(n.title)) + '!'"))
        assertEquals(listOf(listOf("0!", 1L)), query("$all WHERE n.k = 'z' RETURN [toLower(toString(count(*))) + '!', count(*) + 1]"))
    }

    @Test
    fun `an order term over an aggregate that reads a grouping key, as it is grouped by`() {
        // #413: on Oracle, `me.age` in the term read the properties, where the key is grouped by as read through its text, and
        // Oracle refused it (ORA-00979). Sorted by the key alone, A, B, C, D; by the key and the count, B, A, C, D.
        clear()
        seed(
            "CREATE (a:CyKey {name: 'A', age: 10, born: date('2000-01-01')}), (b:CyKey {name: 'B', age: 11, born: date('2000-01-05')}), " +
                "(c:CyKey {name: 'C', age: 20, born: date('2000-01-20')}), (d:CyKey {name: 'D', age: 21, born: date('2000-01-25')}), " +
                "(a)-[:K]->(b), (a)-[:K]->(c), (a)-[:K]->(d)"
        )
        val match = "MATCH (me:CyKey)--(you:CyKey)"
        val byBoth = listOf(listOf(11L, 1L), listOf(10L, 3L), listOf(20L, 1L), listOf(21L, 1L))
        assertEquals(byBoth, query("$match RETURN me.age AS age, count(you.age) AS cnt ORDER BY me.age + count(you.age)"))
        assertEquals(byBoth, query("$match WITH me.age AS age, count(you.age) AS cnt ORDER BY me.age + count(you.age) RETURN age, cnt"))
        assertEquals(byBoth, query("$match RETURN DISTINCT me.age AS age, count(you.age) AS cnt ORDER BY me.age + count(you.age)"))
        assertEquals(byBoth, query("$match RETURN me.age AS age, count(you.age) AS cnt ORDER BY age + count(you.age)"))
        // Sorted, skipped and limited before the WITH's WHERE, as Cypher reads it; a node keying the groups, read by property.
        assertEquals(listOf(20L), query("$match WITH me.age AS age, count(you.age) AS cnt ORDER BY me.age + count(you.age) SKIP 1 LIMIT 2 WHERE cnt = 1 RETURN age"))
        assertEquals(listOf("B", "C", "D", "A"), query("$match WITH me, count(you) AS cnt ORDER BY me.age * count(you) RETURN me.name"))
        // An aggregate that is no item; a comprehension that names its own variable as the key's; the key in a function.
        assertEquals(byBoth, query("$match RETURN me.age AS age, count(*) AS c ORDER BY me.age + count(you.age)"))
        assertEquals(byBoth, query("$match RETURN me.age AS age, count(you.age) AS cnt ORDER BY me.age + size([me IN [1] | me]) + count(you.age)"))
        assertEquals(
            listOf(listOf(10L, 3L), listOf(11L, 1L), listOf(20L, 1L), listOf(21L, 1L)),
            query("$match RETURN me.age AS age, count(*) AS cnt ORDER BY toString(me.age) + count(*)"),
        )
        // Two keys, one a part of the other.
        assertEquals(
            listOf(listOf(11L, 12L, 1L), listOf(10L, 11L, 3L), listOf(20L, 21L, 1L), listOf(21L, 22L, 1L)),
            query("$match RETURN me.age AS a, me.age + 1 AS b, count(*) AS cnt ORDER BY me.age + 1 + count(*), me.age * 2 - count(*)"),
        )
        // Beside a variable-length walk, where the key is read as elsewhere.
        assertEquals(
            listOf(listOf(11L, 1L), listOf(20L, 1L), listOf(21L, 1L), listOf(10L, 3L)),
            query("MATCH (me:CyKey)-[:K*1..1]-(you:CyKey) RETURN me.age AS age, count(you) AS cnt ORDER BY me.age * count(you)"),
        )
        assertEquals(
            listOf(listOf(10L, 3L), listOf(11L, 1L), listOf(20L, 1L), listOf(21L, 1L)),
            query("$match RETURN me.age AS age, count(you.age) AS cnt ORDER BY me.age"),
        )
        // A key that is an expression, and several keys.
        assertEquals(
            listOf(listOf(12L, 1L), listOf(11L, 3L), listOf(21L, 1L), listOf(22L, 1L)),
            query("$match RETURN me.age + 1 AS k, count(*) AS cnt ORDER BY me.age + 1 + count(*)"),
        )
        assertEquals(
            listOf(listOf("A", 10L, 3L), listOf("D", 21L, 1L), listOf("C", 20L, 1L), listOf("B", 11L, 1L)),
            query("$match RETURN me.name AS name, me.age AS age, count(*) AS cnt ORDER BY me.age * count(*) DESC, me.name"),
        )
        // A temporal key: A's 30 days are past C's 10.
        assertEquals(
            listOf("B", "C", "A", "D"),
            query("$match RETURN me.name AS name, me.born AS born, count(*) AS cnt ORDER BY me.born + duration({days: 10 * count(*)})").map { (it as List<*>).first() },
        )
    }

    @Test
    fun `a day and a moment are their ISO text`() {
        // A graph engine's driver gives a day and a moment as values of its own.
        if (!compiles) return
        val (day, moment) = query("RETURN [date(), localdatetime()]").single() as List<*>
        assertTrue(Regex("\\d{4}-\\d{2}-\\d{2}").matches(day as String), day)
        assertTrue(Regex("\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}(\\.\\d{3}|\\.\\d{6})?").matches(moment as String), moment)
    }

    /**
     * Runs [block] with a query of the statements it is given, each given [parameters]. On Oracle they run on one session of their
     * own, which is asked again after each: a statement that crashes the session can do so after its rows came back.
     */
    protected open fun onOneSession(parameters: Map<String, Any?> = emptyMap(), block: (query: (String) -> List<Any?>) -> Unit) = block { query(it, parameters) }

    @Test
    fun `an OPTIONAL CALL or an OPTIONAL MATCH in a COUNT or an EXISTS subquery keeps the row it finds nothing for`() {
        // Beside the spec's case since v0.6.17 (#338). Oracle refused an optional join on TRUE in a scalar subquery followed by WHERE … AND … (ORA-00907),
        // and crashed the session on one without (ORA-03113, ORA-07445 in its alert log) (#338): it is joined on 1 = 1 there.
        clear()
        seed("CREATE (:CyOpt {id: 1}), (:CyOpt {k: 'p'}), (:CyOpt {k: 'q'}), (:CyOpt {k: 'q'})")
        val none = "OPTIONAL CALL { MATCH (z:Nope) RETURN z.k AS u }"
        onOneSession { query ->
            fun counted(subquery: String) = query("MATCH (n:CyOpt {id: 1}) RETURN COUNT { $subquery }")
            // At the top of a statement, as it ran before.
            assertEquals(listOf(null), query("$none RETURN u"))
            assertEquals(listOf(2L), query("$none MATCH (y:CyOpt) WHERE y.k = 'q' RETURN count(y)"))
            // In a COUNT { }: refused on Oracle, with a WHERE … AND … after the join, and else crashed the session.
            assertEquals(listOf(2L), counted("$none MATCH (y:CyOpt) WHERE y.k = 'q' RETURN y"))
            assertEquals(listOf(1L), counted("$none RETURN u"))
            assertEquals(listOf(4L), counted("$none MATCH (y:CyOpt) RETURN y"))
            assertEquals(listOf(0L), counted("MATCH (y:CyOpt) $none WITH y, u WHERE y.k = u RETURN y"))
            // What a CALL that finds something gives is counted, and a plain CALL that finds nothing gives no row.
            assertEquals(listOf(4L), counted("OPTIONAL CALL { MATCH (z:CyOpt) WHERE z.k = 'q' RETURN z.k AS u } MATCH (y:CyOpt) WHERE y.k = u RETURN y"))
            assertEquals(listOf(0L), counted("CALL { MATCH (z:Nope) RETURN z.k AS u } MATCH (y:CyOpt) WHERE y.k = 'q' RETURN y"))
            // An OPTIONAL MATCH is the same join.
            assertEquals(listOf(2L), counted("OPTIONAL MATCH (z:Nope) MATCH (y:CyOpt) WHERE y.k = 'q' RETURN y"))
            assertEquals(listOf(1L), counted("OPTIONAL MATCH (z:Nope) RETURN z"))
            // In an EXISTS { }, and in a WHERE.
            assertEquals(listOf(listOf(true, false)), query("MATCH (n:CyOpt {id: 1}) RETURN [EXISTS { $none RETURN u }, EXISTS { CALL { MATCH (z:Nope) RETURN z.k AS u } RETURN u }]"))
            assertEquals(listOf(1L), query("MATCH (n:CyOpt) WHERE COUNT { $none RETURN u } = 1 AND n.id = 1 RETURN n.id"))
        }
    }

    @Test
    fun `an aggregate in a CALL reads the variables the CALL imports`() {
        // Not in the spec yet (#368). On Oracle, an aggregate in a CALL read a variable of an unwound row as null, so sum() gave 0
        // and collect() gave []. Postgres and SQLite refused an aggregate of an imported variable alone, count(o), as the row's
        // query's, and SQLite refused one beside a grouping key worked out first. The rows are Neo4j's (2026.10).
        clear()
        seed(requireNotNull(CypherSpec.load("queries.yaml").graph))
        val aggregates = "RETURN sum(i + o) AS s, collect(o) AS c, count(o) AS n, max(i * o) AS m } RETURN o, s, c, n, m ORDER BY o"
        val rows = listOf(listOf(1L, 9L, listOf(1L, 1L, 1L), 3L, 3L), listOf(2L, 12L, listOf(2L, 2L, 2L), 3L, 6L))
        assertEquals(listOf(12L), query("UNWIND [2] AS o CALL { WITH o UNWIND range(1, 3) AS i RETURN sum(i + o) AS s } RETURN s"))
        assertEquals(listOf(listOf(2L, 2L, 2L)), query("UNWIND [2] AS o CALL { WITH o UNWIND range(1, 3) AS i RETURN collect(o) AS s } RETURN s"))
        // Imported by a WITH, or by the CALL's scope clause.
        assertEquals(rows, query("UNWIND [1, 2] AS o CALL { WITH o UNWIND range(1, 3) AS i $aggregates"))
        assertEquals(rows, query("UNWIND [1, 2] AS o CALL (o) { UNWIND range(1, 3) AS i $aggregates"))
        assertEquals(
            listOf(listOf(1L, 9L, listOf(1L, 1L, 1L)), listOf(2L, 12L, listOf(2L, 2L, 2L))),
            query("UNWIND [1, 2] AS o OPTIONAL CALL (o) { UNWIND range(1, 3) AS i RETURN sum(i + o) AS s, collect(o) AS c } RETURN o, s, c ORDER BY o"),
        )
        // Aggregated in a WITH within the CALL.
        assertEquals(
            listOf(listOf(1L, 90L), listOf(2L, 120L)),
            query("UNWIND [1, 2] AS o CALL { WITH o UNWIND range(1, 3) AS i WITH sum(i + o) AS t RETURN t * 10 AS s } RETURN o, s ORDER BY o"),
        )
        // Grouped within the CALL, by a key worked out first where it holds a subquery or a parameter.
        val grouped = listOf(
            listOf(1L, 0L, listOf(3L, 5L), 2L), listOf(1L, 1L, listOf(2L, 4L), 2L),
            listOf(2L, 0L, listOf(4L, 6L), 4L), listOf(2L, 1L, listOf(3L, 5L), 4L),
        )
        assertEquals(grouped, query("UNWIND [1, 2] AS o CALL (o) { UNWIND range(1, 4) AS i RETURN i % 2 AS k, collect(o + i) AS xs, sum(o) AS s } RETURN o, k, xs, s ORDER BY o, k"))
        assertEquals(grouped, query("UNWIND [1, 2] AS o CALL { WITH o UNWIND range(1, 4) AS i RETURN i % 2 AS k, collect(o + i) AS xs, sum(o) AS s } RETURN o, k, xs, s ORDER BY o, k"))
        assertEquals(
            grouped,
            query("UNWIND [1, 2] AS o CALL { WITH o UNWIND range(1, 4) AS i RETURN i % \$m AS k, collect(o + i) AS xs, sum(o) AS s } RETURN o, k, xs, s ORDER BY o, k", mapOf("m" to 2L)),
        )
        // Over an imported node's property.
        assertEquals(
            listOf(
                listOf("Carrie", 3937L, listOf("Carrie", "Carrie"), 1967L), listOf("Hugo", 0L, listOf("Hugo", "Hugo"), null),
                listOf("Keanu", 3931L, listOf("Keanu", "Keanu"), 1964L), listOf("Laurence", 3925L, listOf("Laurence", "Laurence"), 1961L),
            ),
            query("MATCH (p:Person) CALL (p) { UNWIND range(1, 2) AS i RETURN sum(p.born + i) AS s, collect(p.name) AS ns, max(p.born) AS b } RETURN p.name, s, ns, b ORDER BY p.name"),
        )
        assertEquals(
            listOf(listOf("Carrie", 2L, 1997L), listOf("Hugo", 2L, null), listOf("Keanu", 2L, 1994L), listOf("Laurence", 2L, 1991L)),
            query("MATCH (p:Person) CALL { WITH p UNWIND [10, 20] AS i RETURN count(p) AS n, sum(i) + max(p.born) AS t } RETURN p.name, n, t ORDER BY p.name"),
        )
        // Each row's own values, a null among them; two imports; a map and a relationship.
        assertEquals(
            listOf(listOf(1L, 3L, listOf(1L, 1L, 1L), 1L), listOf(null, 0L, emptyList<Any>(), null)),
            query("UNWIND [1, null] AS o CALL (o) { UNWIND range(1, 3) AS i RETURN count(o) AS n, collect(o) AS c, max(o) AS s } RETURN o, n, c, s ORDER BY o"),
        )
        assertEquals(
            listOf(listOf(1L, 10L, 23L, listOf(1L, 1L), 2L), listOf(1L, 20L, 43L, listOf(1L, 1L), 2L), listOf(2L, 10L, 43L, listOf(2L, 2L), 2L), listOf(2L, 20L, 83L, listOf(2L, 2L), 2L)),
            query("UNWIND [1, 2] AS a UNWIND [10, 20] AS b CALL { WITH a, b UNWIND range(1, 2) AS i RETURN sum(a * b + i) AS s, collect(a) AS ca, count(b) AS nb } RETURN a, b, s, ca, nb ORDER BY a, b"),
        )
        assertEquals(
            listOf(listOf(1L, 5L, listOf(mapOf("a" to 1L), mapOf("a" to 1L))), listOf(2L, 7L, listOf(mapOf("a" to 2L), mapOf("a" to 2L)))),
            query("UNWIND [{a: 1}, {a: 2}] AS o CALL { WITH o UNWIND range(1, 2) AS i RETURN sum(o.a + i) AS s, collect(o) AS c } RETURN o.a, s, c ORDER BY o.a"),
        )
        assertEquals(
            listOf(listOf("Laurence", listOf("Morpheus", "Morpheus"), 2L)),
            query("MATCH (p:Person {name: 'Laurence'})-[r:ACTED_IN]->() CALL { WITH r UNWIND [1, 2] AS i RETURN collect(r.role) AS rs, count(r) AS n } RETURN p.name, rs, n"),
        )
        // In each query of a UNION in the CALL, in a CALL within the CALL, and in a CALL after a write.
        assertEquals(
            listOf(listOf(1L, 4L), listOf(1L, 5L), listOf(2L, 5L), listOf(2L, 7L)),
            query("UNWIND [1, 2] AS o CALL (o) { UNWIND [1, 2] AS i RETURN sum(i + o) AS s UNION ALL UNWIND [3] AS i RETURN sum(i + o) AS s } RETURN o, s ORDER BY o, s"),
        )
        assertEquals(
            listOf(listOf(1L, listOf(9L, 12L)), listOf(2L, listOf(12L, 18L))),
            query("UNWIND [1, 2] AS o CALL (o) { UNWIND [1, 2] AS j CALL (o, j) { UNWIND range(1, 3) AS i RETURN sum(o * j + i) AS s } RETURN collect(s) AS ss } RETURN o, ss ORDER BY o"),
        )
        assertEquals(
            listOf(listOf(1L, 5L, listOf(1L, 1L), 2L), listOf(2L, 7L, listOf(1L, 1L), 2L)),
            query("CREATE (x:CyCallWrite {v: 1}) WITH x UNWIND range(1, 2) AS o CALL { WITH o, x UNWIND range(1, 2) AS i RETURN sum(i + o) AS s, collect(x.v) AS xs, count(o) AS n } RETURN o, s, xs, n ORDER BY o"),
        )
        // Under a RETURN * after a WITH that names what it passes on; and a variable the CALL unwinds itself, of a name the row has.
        assertEquals(listOf(listOf(1L, 9L), listOf(2L, 12L)), query("UNWIND [1, 2] AS o CALL { WITH o UNWIND range(1, 3) AS i WITH sum(i + o) AS s RETURN * } RETURN o, s ORDER BY o"))
        assertEquals(
            listOf(listOf(1L, 9L, listOf(1L, 1L, 1L)), listOf(2L, 12L, listOf(2L, 2L, 2L))),
            query("UNWIND [1, 2] AS o CALL (o) { UNWIND range(1, 3) AS i WITH sum(i + o) AS s, collect(o) AS c RETURN * } RETURN o, s, c ORDER BY o"),
        )
        assertEquals(listOf(listOf(1L, 11L), listOf(2L, 11L)), query("UNWIND [1, 2] AS o CALL { UNWIND [5, 6] AS o RETURN sum(o) AS s } RETURN o, s ORDER BY o"))
        // Under a RETURN that aggregates after a WITH *; an aggregate within a comprehension or a CASE; an import renamed by the
        // first WITH; a boolean and a path imported. Found in the ports of this test (drivine#429), whose compilers failed them.
        assertEquals(listOf(listOf(1L, 9L), listOf(2L, 12L)), query("UNWIND [1, 2] AS o CALL (o) { UNWIND range(1, 3) AS i WITH * RETURN sum(i + o) AS s } RETURN o, s ORDER BY o"))
        assertEquals(
            listOf(listOf(1L, listOf(2L, 2L, 2L), "many"), listOf(2L, listOf(3L, 3L, 3L), "many")),
            query("UNWIND [1, 2] AS o CALL (o) { UNWIND range(1, 3) AS i RETURN [x IN collect(o) | x + 1] AS c, CASE WHEN count(o) > 2 THEN 'many' ELSE 'few' END AS k } RETURN o, c, k ORDER BY o"),
        )
        assertEquals(listOf(listOf(1L, 9L), listOf(2L, 12L)), query("UNWIND [1, 2] AS o CALL (o) { WITH o AS x UNWIND range(1, 3) AS i RETURN sum(x + i) AS s } RETURN o, s ORDER BY o"))
        assertEquals(
            listOf(listOf(1L, listOf(false, false), 5L), listOf(2L, listOf(true, true), 7L)),
            query("UNWIND [1, 2] AS o WITH o, o > 1 AS b CALL (o, b) { UNWIND [1, 2] AS i RETURN collect(b) AS bs, sum(i + o) AS s } RETURN o, bs, s ORDER BY o"),
        )
        assertEquals(
            listOf(listOf(2L, listOf(1L, 1L))),
            query("MATCH path = (p:Person {name: 'Laurence'})-[:ACTED_IN]->() CALL (path) { UNWIND [1, 2] AS i RETURN count(path) AS n, collect(length(path)) AS ls } RETURN n, ls"),
        )
    }

    @Test
    fun `a CALL sees only the variables it imports, and a name it does not import is a new variable in it`() {
        // Not in the spec yet (#410). A CALL saw every variable of its row, so an inner MATCH that reused a name it did not
        // import joined to the row's variable, and gave no rows, or was refused where it bound a relationship of a node's
        // name. The rows are Neo4j's (2026.10).
        clear()
        seed(requireNotNull(CypherSpec.load("queries.yaml").graph))
        val titles = listOf("Johnny Mnemonic", "The Matrix", "The Matrix Reloaded")
        // A CALL with no brackets and no leading WITH imports nothing.
        assertEquals(listOf(listOf(12L, 3L)), query("MATCH (p:Person) CALL { MATCH (p:Movie) RETURN p.title AS t } RETURN count(*) AS n, count(DISTINCT t) AS d"))
        assertEquals(
            listOf(listOf("Carrie", 3L), listOf("Hugo", 3L), listOf("Keanu", 3L), listOf("Laurence", 3L)),
            query("MATCH (p:Person) CALL { MATCH (p:Movie) RETURN count(p) AS n } RETURN p.name, n ORDER BY p.name"),
        )
        // CALL () imports nothing.
        assertEquals(
            titles.map { listOf("Keanu", it) },
            query("MATCH (p:Person {name: 'Keanu'}) CALL () { MATCH (p:Movie) RETURN p.title AS t } RETURN p.name, t ORDER BY t"),
        )
        // CALL (a) imports a alone, and a leading WITH a alone: b in it is new.
        assertEquals(
            titles.map { listOf("Carrie", it) },
            query("MATCH (a:Person {name: 'Keanu'}), (b:Person {name: 'Carrie'}) CALL (a) { MATCH (a)-[:ACTED_IN]->(b) RETURN b.title AS t } RETURN b.name, t ORDER BY t"),
        )
        assertEquals(
            titles.map { listOf("Carrie", it) },
            query("MATCH (a:Person {name: 'Keanu'}), (b:Person {name: 'Carrie'}) CALL { WITH a MATCH (a)-[:ACTED_IN]->(b) RETURN b.title AS t } RETURN b.name, t ORDER BY t"),
        )
        // A node's name, not imported, is a relationship's in the CALL.
        assertEquals(listOf(listOf("Keanu", 2L)), query("MATCH (a:Person {name: 'Keanu'}) CALL { MATCH ()-[a:KNOWS]->() RETURN count(a) AS n } RETURN a.name, n"))
        assertEquals(
            listOf(listOf("Laurence", "Carrie"), listOf("Laurence", "Keanu")),
            query("MATCH (a:Person {name: 'Laurence'}) CALL () { MATCH ()-[a:KNOWS]->(b) RETURN b.name AS k } RETURN a.name, k ORDER BY k"),
        )
        assertEquals(
            listOf(listOf("The Matrix", 4L)),
            query("MATCH (a:Person {name: 'Keanu'}), (b:Movie {title: 'The Matrix'}) CALL (a) { MATCH (a)-[b]->() RETURN count(b) AS n } RETURN b.title, n"),
        )
        // What a leading WITH imports is gone after a WITH that does not pass it on.
        assertEquals(listOf(3L), query("MATCH (a:Person {name: 'Keanu'}) CALL { WITH a WITH 1 AS one MATCH (a:Movie) RETURN count(a) AS n } RETURN n"))
        // What brackets import is seen throughout the CALL, after a WITH that does not pass it on too, as Neo4j has it.
        assertEquals(
            listOf("Carrie"),
            query("MATCH (a:Person {name: 'Keanu'}), (b:Person {name: 'Carrie'}) CALL (a, b) { WITH 1 AS one RETURN b.name AS n } RETURN n"),
        )
        assertEquals(
            listOf(3L),
            query("MATCH (a:Person {name: 'Keanu'}) CALL (a) { MATCH (a)-[:ACTED_IN]->(m) WITH m MATCH (a)-[:ACTED_IN]->(m) RETURN count(m) AS n } RETURN n"),
        )
        assertEquals(
            listOf(listOf("Carrie", 3L), listOf("Hugo", 3L), listOf("Keanu", 3L), listOf("Laurence", 3L)),
            query("MATCH (a:Person) CALL (a) { UNWIND [1, 2] AS i WITH i RETURN a.name AS n, sum(i) AS s } RETURN n, s ORDER BY n"),
        )
        // CALL (*), and a leading WITH *, import every variable.
        assertEquals(listOf(3L), query("MATCH (a:Person {name: 'Keanu'}) CALL (*) { MATCH (a)-[:ACTED_IN]->(m) RETURN count(m) AS n } RETURN n"))
        assertEquals(
            listOf(3L),
            query("MATCH (a:Person {name: 'Keanu'}) CALL (*) { MATCH (a)-[:ACTED_IN]->(m) WITH m MATCH (a)-[:ACTED_IN]->(m) RETURN count(m) AS n } RETURN n"),
        )
        assertEquals(listOf(3L), query("MATCH (a:Person {name: 'Keanu'}) CALL { WITH * MATCH (a)-[:ACTED_IN]->(m) RETURN count(m) AS n } RETURN n"))
        // In a UNION, each query imports what its own leading WITH names.
        assertEquals(
            listOf(listOf("Keanu", 3L), listOf("Keanu", 3L)),
            query(
                "MATCH (a:Person {name: 'Keanu'}) CALL { WITH a MATCH (a)-[:ACTED_IN]->(m) RETURN count(m) AS n " +
                    "UNION ALL MATCH (a:Movie) RETURN count(a) AS n } RETURN a.name, n"
            ),
        )
    }

    @Test
    fun `a WITH star at the start of a CALL passes on what the CALL imports, and nothing where nothing is bound`() {
        // #472: the star expanded to the variables the CALL's first query bound, not those it imported, so it was refused with
        // "A projection has at least one item" unless an aggregate had bound them; and a WITH * where nothing was bound was
        // refused so. The spec holds the rest. The rows are Neo4j's (2026.10).
        clear()
        seed(requireNotNull(CypherSpec.load("queries.yaml").graph))
        // Its WHERE is met still, on the rows it reads; with DISTINCT, an order, SKIP or LIMIT it is refused, not left out.
        assertEquals(listOf(1L), query("WITH * WHERE true RETURN 1 AS x"))
        // Neo4j gives [], [], [] and [1, 2] for these.
        if (pm.type != DatabaseType.NEO4J) {
            assertThrows<Exception> { query("WITH * LIMIT 0 RETURN 1 AS x") }
            assertThrows<Exception> { query("WITH * SKIP 1 RETURN 1 AS x") }
            assertThrows<Exception> { query("UNWIND [1, 2] AS i CALL (i) { WITH * LIMIT 0 RETURN i AS x } RETURN x") }
            assertThrows<Exception> { query("UNWIND [1, 2] AS i CALL (i) { WITH DISTINCT * RETURN i AS x } RETURN x") }
        }
        // Made for each row, beside a randomUUID(): not the compiler's own variables (#412), which no star shows.
        assertEquals(listOf(2L), query("UNWIND [1, 2] AS i CALL { WITH * RETURN toString(i) + randomUUID() AS u } RETURN count(DISTINCT u) AS n"))
        assertEquals(listOf(2L), query("UNWIND [1, 2] AS i CALL () { WITH * RETURN toUpper(randomUUID()) AS u } RETURN count(DISTINCT u) AS n"))
        query("UNWIND [1, 2] AS i CALL { WITH * RETURN toUpper(randomUUID()) AS u } RETURN *").let { rows ->
            assertEquals(listOf(1L, 2L), rows.map { (it as List<*>).first() })
            assertTrue(rows.all { (it as List<*>).size == 2 && (it[1] as String).length == 36 }, "$rows")
        }
        query("UNWIND [1, 2] AS i CALL { WITH * WITH i AS j, toUpper(randomUUID()) AS u RETURN * } RETURN *").let { rows ->
            assertEquals(listOf(listOf(1L, 1L), listOf(2L, 2L)), rows.map { (it as List<*>).take(2) })
            assertTrue(rows.all { (it as List<*>).size == 3 && (it[2] as String).length == 36 }, "$rows")
        }
        query("UNWIND [1, 2] AS i CALL (i) { WITH * RETURN i AS x, toUpper(randomUUID()) AS u } RETURN *").let { rows ->
            assertEquals(listOf(listOf(1L, 1L), listOf(2L, 2L)), rows.map { (it as List<*>).let { r -> listOf(r[0], r[2]) } })
            assertEquals(2, rows.map { (it as List<*>)[1] }.toSet().size, "$rows")
        }
    }

    @Test
    fun `an aggregate in the WHERE of a WITH that aggregates or is DISTINCT filters its groups, as Neo4j does`() {
        // #497: refused since #490, as an aggregate in any WHERE is, though Neo4j runs it. The spec holds the rest ("Aggregate in
        // the WHERE of a WITH that groups"). The rows are Neo4j's (2026.10.1); where it gives them in no order of the statement's,
        // they are compared in any order.
        clear()
        seed(requireNotNull(CypherSpec.load("queries.yaml").graph))
        fun rows(vararg rows: Any?) = rows.toList()
        val ordered = listOf(
            // A key's property, read through the item it is renamed to, of a map and of a node.
            "UNWIND [{a: 1}, {a: 1}, {a: 2}] AS x WITH x AS y, count(*) AS c WHERE x.a > 1 AND count(*) = 1 RETURN y.a, c" to rows(listOf(2L, 1L)),
            "MATCH (p:Person)-[:ACTED_IN]->(m) WITH p AS q, count(*) AS c WHERE p.born > 1965 RETURN q.name, c ORDER BY q.name" to rows(listOf("Carrie", 2L)),
            // A key and an aggregate compared as grouping compares them, a function's name in any case; count(DISTINCT i) is not count(i).
            "UNWIND ['a', 'A', 'b'] AS x WITH toUpper(x) AS u, count(*) AS c WHERE TOUPPER(x) = 'A' RETURN u, c" to rows(listOf("A", 2L)),
            "UNWIND [1, 1, 2] AS i WITH i, Sum(i) AS s WHERE SUM(i) > 1 RETURN i, s ORDER BY i" to rows(listOf(1L, 2L), listOf(2L, 2L)),
            "UNWIND [1, 1, 2] AS i WITH i, count(i) AS c WHERE count(DISTINCT i) = 1 AND count(i) > 1 RETURN i, c" to rows(listOf(1L, 2L)),
            // A property's name keeps its case: sum(x.A) is not sum(x.a).
            "UNWIND [{a: 1, A: 10}, {a: 2, A: 20}] AS x WITH count(*) AS c, sum(x.a) AS s WHERE sum(x.A) > 25 RETURN c, s" to rows(listOf(2L, 3L)),
        ) +(1..6).map { n ->
            // An item quoted as a made item would be named is the statement's own.
            "UNWIND [1, 1, 2] AS i WITH i, count(*) AS `#having$n` WHERE sum(i) > 1 RETURN i, `#having$n` ORDER BY i" to rows(listOf(1L, 2L), listOf(2L, 1L))
        }
        ordered.forEach { (cypher, expected) -> assertEquals(expected, query(cypher), cypher) }
        val unordered = listOf(
            "UNWIND [1, 1, 2] AS i WITH i, count(*) AS c WHERE sum(i) > 1 WITH * RETURN *" to rows(listOf(2L, 1L), listOf(1L, 2L)),
            "UNWIND [1, 1, 2] AS i WITH i, count(*) AS c WHERE sum(i) > 1 RETURN i UNION UNWIND [5] AS `#having2` RETURN `#having2` AS i" to rows(1L, 2L, 5L),
        )
        unordered.forEach { (cypher, expected) -> assertEquals(expected.map(Any?::toString).sorted(), query(cypher).map(Any?::toString).sorted(), cypher) }
    }

    @Test
    fun `a null in a map or a list and a missing key are one null, grouped, kept distinct and sorted as one`() {
        // #500: on the SQL stores a map's null is JSON's null and a missing key SQL's. The spec holds the rest ("A null in a map
        // and a missing key are one null"). The rows are Neo4j's (2026.10).
        // A UNION in a CALL, and a part beside a CALL's UNION ALL, which leaves the part's rows compared.
        assertEquals(listOf(listOf(null, 1L)), query("CALL { UNWIND [{a: null}] AS x RETURN x.a AS v UNION UNWIND [{b: 1}] AS x RETURN x.a AS v } RETURN v, count(*) AS c"))
        assertEquals(
            listOf(null),
            query("UNWIND [{a: null}] AS x CALL { RETURN 1 AS z UNION ALL RETURN 2 AS z } RETURN x.a AS v UNION UNWIND [{b: 1}] AS x RETURN x.a AS v"),
        )
        // An order ties them, so the next term decides, for a value kept distinct too, which on Oracle may be JSON's null still.
        assertEquals(listOf(3L, 2L, 1L), query("UNWIND [{a: null, i: 1}, {b: 1, i: 2}, {a: 0, i: 3}] AS x WITH DISTINCT x.a AS a, x.i AS i RETURN i ORDER BY a, i DESC"))
        clear()
        seed(requireNotNull(CypherSpec.load("queries.yaml").graph))
        // A value kept distinct, on Oracle JSON's null, is still the same null as a property a node has not.
        assertEquals(listOf(null), query("UNWIND [{a: null}] AS x WITH DISTINCT x.a AS a RETURN a AS v UNION MATCH (p:Person {name: 'Hugo'}) RETURN p.nickname AS v"))
        assertEquals(
            listOf(listOf(null, 4L)),
            query("UNWIND [{a: null}, {b: 1}] AS x WITH DISTINCT x.a AS a MATCH (p:Person) RETURN CASE WHEN p.born IS NULL THEN p.nickname ELSE a END AS v, count(*) AS c"),
        )
        // Grouped by a value of an unwound list that holds a null, and sorted by it.
        assertEquals(listOf(listOf(1L, 1L), listOf(null, 2L)), query("UNWIND [null, 1, null] AS v RETURN v, count(*) AS c ORDER BY v"))
    }

    @Test
    fun `a CALL's UNION ALL whose later part gives a list's null keeps it one null with a missing key`() {
        // #512: the column may be JSON's null where any part's value may be, not only the first's. The spec holds it in a CALL
        // (drivine-cypher-spec#45, in #42's case); here, in a part of an outer UNION, which compares rows by it. The rows are
        // Neo4j's (2026.10), in any order.
        assertEquals(
            unordered(listOf(null, 1L, 2L)),
            unordered(query("CALL { RETURN {}.a AS v UNION ALL RETURN 1 AS v UNION ALL RETURN [null][0] AS v } RETURN v UNION RETURN 2 AS v")),
        )
    }

    @Test
    fun `a CALL's UNION ALL whose first part gives a list and a later one a number or a map sorts each by its kind`() {
        // The column is a list only where every part's value is, so a number or a map a later part gives sorts by its kind, not
        // as a list would. The rows are Neo4j's (2026.10). Postgres takes jsonb's order of kinds, a number before a list (#307),
        // and refuses a written list's json beside a number's jsonb in one UNION ALL.
        if (pm.type == DatabaseType.POSTGRES) return
        assertEquals(listOf(listOf(10L), 10L), query("CALL { RETURN [10] AS v UNION ALL RETURN 10 AS v } RETURN v ORDER BY v"))
        assertEquals(listOf(listOf(1L, 2L), 10L), query("CALL { RETURN [1, 2] AS v UNION ALL RETURN 10 AS v } RETURN v ORDER BY v"))
        assertEquals(listOf(mapOf("a" to 1L), listOf(10L)), query("CALL { RETURN [10] AS v UNION ALL RETURN {a: 1} AS v } RETURN v ORDER BY v"))
        assertEquals(
            listOf(listOf(2L), listOf(9L), listOf(10L), 10L),
            query("CALL { RETURN [10] AS v UNION ALL RETURN 10 AS v UNION ALL RETURN [9] AS v UNION ALL RETURN [2] AS v } RETURN v ORDER BY v"),
        )
        // A later part's number compares as a number; a later part's null in a list makes `=` and IN null, not false; and a later
        // part's list of numbers unwinds to numbers, which sort after the first part's list. The first three give no order.
        assertEquals(unordered(listOf(null, true)), unordered(query("CALL { RETURN [1] AS v UNION ALL RETURN 1 AS v } RETURN v < 2 AS r")))
        assertEquals(unordered(listOf(true, null)), unordered(query("CALL { RETURN [1] AS v UNION ALL RETURN [null] AS v } RETURN v = [1] AS r")))
        assertEquals(
            unordered(listOf(true, null)),
            unordered(query("CALL { RETURN [1] AS v UNION ALL RETURN [null] AS v } RETURN v IN [[1], 1] AS r")),
        )
        assertEquals(listOf(listOf(1L), 1L), query("CALL { RETURN [[1]] AS v UNION ALL RETURN [1] AS v } UNWIND v AS x RETURN x AS r ORDER BY r"))
    }

    @Test
    fun `an aggregating item over a key that is a property groups by the property, as Neo4j does`() {
        // #491: beside the shapes now refused, those Neo4j takes. The spec holds the rest ("Implicit grouping key"). The rows are
        // Neo4j's (2026.10).
        clear()
        seed(requireNotNull(CypherSpec.load("queries.yaml").graph))
        val roles = listOf("Johnny", "Morpheus", "Neo", "Trinity")
        // A null key is one group; two keys of one variable group by both, not by the variable (two rows have a = 1, b = 1).
        assertEquals(
            listOf(listOf("Welcome to the Real World", mapOf("t" to "Welcome to the Real World", "n" to 1L)), listOf(null, mapOf("t" to null, "n" to 2L))),
            query("MATCH (m:Movie) RETURN m.tagline AS t, {t: m.tagline, n: count(*)} AS n ORDER BY t"),
        )
        assertEquals(
            listOf(listOf(1L, 1L, 13L), listOf(1L, 2L, 13L), listOf(2L, 2L, 23L)),
            query(
                "UNWIND [{a: 1, b: 1, c: 1}, {a: 1, b: 1, c: 2}, {a: 1, b: 2, c: 1}, {a: 2, b: 2, c: 1}] AS x " +
                    "RETURN x.a AS a, x.b AS b, x.a * 10 + x.b + count(*) AS n ORDER BY a, b",
            ),
        )
        // In a comprehension's WHERE inside another's WHERE, the key too; but not where a comprehension binds the key's variable.
        assertEquals(
            roles.zip(listOf(1L, 0L, 0L, 0L)).map { (role, n) -> listOf(role, n) },
            query("MATCH (:Person)-[r:ACTED_IN]->(m) RETURN r.role AS role, size([t IN collect(m.title) WHERE size([u IN [t] WHERE u CONTAINS r.role]) > 0]) AS n ORDER BY role"),
        )
        assertEquals(
            listOf(listOf(1L, 2L), listOf(2L, 3L)),
            query("UNWIND [{a: 1}, {a: 2}, {a: 2}] AS x RETURN x.a AS a, size([x IN [{a: 5}] WHERE x.a > 1]) + count(*) AS n ORDER BY a"),
        )
    }

    @Test
    fun `a key read in a body nested in a list comprehension's WHERE, in a body over no aggregate, in any(y IN … WHERE y = e) or in an order term groups by the property`() {
        // #505: the spec holds the rest (drivine-cypher-spec#43, in "Implicit grouping key"). The rows are Neo4j's
        // (2026.10). Two x share a = 1, so grouping by x gives a = 1 twice.
        clear()
        seed(requireNotNull(CypherSpec.load("queries.yaml").graph))
        val x = "UNWIND [{a: 1, b: 1}, {a: 1, b: 2}, {a: 2, b: 1}] AS x RETURN x.a AS a"
        // Inside a list comprehension's WHERE, the key all through.
        assertEquals(listOf(listOf(1L, 1L), listOf(2L, 0L)), query("$x, size([t IN collect(x.b) WHERE any(u IN [t] WHERE all(v IN [u] WHERE v > x.a))]) AS n ORDER BY a"))
        // Neo4j reads any(y IN list WHERE y = e) as e IN list; not all(…) or an OR.
        assertEquals(listOf(listOf(1L, true), listOf(2L, false)), query("$x, any(y IN collect(x.b) WHERE y = x.a + 0) AS n ORDER BY a"))
        assertEquals(
            listOf(listOf(1L, true), listOf(2L, false)),
            query("UNWIND [{a: 1, b: 1}, {a: 1, b: 2}, {a: 2, b: 1}] AS x WITH x.a AS a, any(y IN collect(x.b) WHERE y = x.a) AS n RETURN a, n ORDER BY a"),
        )
        assertEquals(
            listOf(listOf(1L, false), listOf(1L, true), listOf(2L, false)),
            query("$x, any(y IN collect(x.b) WHERE y = x.a OR y = 5) AS n ORDER BY a, n"),
        )
        // Nor single(…), y.p = e, y IN [e1, e2], or an e that reads y; e IN [y] is y = e. With a null in the list, as e IN list.
        assertEquals(listOf(listOf(1L, false), listOf(1L, true), listOf(2L, false)), query("$x, single(y IN collect(x.b) WHERE y = x.a) AS n ORDER BY a, n"))
        assertEquals(listOf(listOf(1L, false), listOf(1L, true), listOf(2L, false)), query("$x, any(y IN collect(x) WHERE y.b = x.a) AS n ORDER BY a, n"))
        assertEquals(listOf(listOf(1L, false), listOf(1L, true), listOf(2L, true)), query("$x, none(y IN collect(x.b) WHERE y IN [x.a, 5]) AS n ORDER BY a, n"))
        assertEquals(listOf(listOf(1L, false), listOf(1L, false), listOf(2L, false)), query("$x, any(y IN collect(x.b) WHERE y = x.a + y) AS n ORDER BY a, n"))
        // An e that reads only a y a comprehension or a reduce in it binds of its own reads no y of the quantifier's (#519);
        // the spec holds three more (drivine-cypher-spec#46). A reduce's accumulator is its own too. One that reads the quantifier's
        // y in a list or an initial value does.
        assertEquals(listOf(listOf(1L, true), listOf(2L, false)), query("$x, any(y IN collect(x.b) WHERE [y IN [x.a] | y][0] = y) AS n ORDER BY a, n"))
        assertEquals(listOf(listOf(1L, true), listOf(2L, false)), query("$x, any(y IN collect(x.b) WHERE y = reduce(y = 0, z IN [x.a] | y + z)) AS n ORDER BY a, n"))
        // A quantifier's own y too, but not where its list reads the outer one.
        assertEquals(listOf(listOf(1L, true), listOf(2L, false)), query("$x, any(y IN collect(x.b) WHERE y = CASE WHEN any(y IN [x.a] WHERE y > 0) THEN x.a END) AS n ORDER BY a, n"))
        assertEquals(
            listOf(listOf(1L, false), listOf(1L, true), listOf(2L, false)),
            query("$x, any(y IN collect(x.b) WHERE y = CASE WHEN any(y IN [y] WHERE y > 0) THEN x.a END) AS n ORDER BY a, n"),
        )
        assertEquals(listOf(listOf(1L, false), listOf(1L, false), listOf(2L, false)), query("$x, any(y IN collect(x.b) WHERE y = [z IN [y] | z + x.a][0]) AS n ORDER BY a, n"))
        assertEquals(listOf(listOf(1L, true), listOf(1L, true), listOf(2L, true)), query("$x, none(y IN collect(x.b) WHERE reduce(s = y, z IN [x.a] | s + z) = y) AS n ORDER BY a, n"))
        assertEquals(listOf(listOf(1L, true), listOf(2L, false)), query("$x, any(y IN collect(x.b) WHERE x.a IN [y]) AS n ORDER BY a, n"))
        assertEquals(listOf(listOf(1L, true), listOf(2L, null)), query("$x, any(y IN collect(x.b) + [null] WHERE y = x.a) AS n ORDER BY a, n"))
        assertEquals(listOf(listOf(1L, false), listOf(2L, null)), query("$x, none(y IN collect(x.b) + [null] WHERE y = x.a + 1) AS n ORDER BY a, n"))
        // A key that is a map's null and one that is missing are one null, read by its name in a body too (#500).
        val z = "UNWIND [{b: 1}, {a: null, b: 2}, {a: 1, b: 1}, {a: 1, b: 3}] AS x RETURN x.a AS a"
        assertEquals(listOf(listOf(1L, true), listOf(null, null)), query("$z, any(y IN collect(x.b) WHERE y = x.a) AS n ORDER BY a, n"))
        assertEquals(listOf(listOf(1L, 1L), listOf(null, 2L)), query("$z, size([t IN collect(x.b) WHERE any(u IN [t] WHERE u > coalesce(x.a, 0))]) AS n ORDER BY a, n"))
        assertEquals(listOf(listOf(1L, 3L), listOf(null, 2L)), query("$z, count(*) + [y IN [1] | coalesce(x.a, 0)][0] AS n ORDER BY a, n"))
        // An order term that aggregates reads the key as an item does.
        assertEquals(listOf(listOf(1L, 1L), listOf(1L, 1L), listOf(2L, 1L)), query("$x, count(*) AS n ORDER BY reduce(s = 0, y IN collect(x.b) | s + x.a), a"))
    }

    @Test
    fun `properties of a node beside another node's table give the rows of the pattern, and that node's values`() {
        // Not in the spec yet: Oracle's JSON table transformation lost a node's label test where the query read two of its
        // properties, or one two ways, beside another node's table, and gave a row for each two nodes (#415).
        clear()
        seed(
            """
            CREATE (a:N1 {n: 1, m: 10, s: 'x', l: [1]}) CREATE (b:N2 {n: 2, m: 20, s: 'y', l: [2]}) CREATE (c:N3 {n: 3, m: 30, s: 'z', l: [3]})
            CREATE (a)-[:R]->(b), (a)-[:R]->(c)
            """
        )
        assertEquals(listOf(listOf(3L, -1L)), query("MATCH (a:N1), (b:N2) RETURN a.n + b.n AS sum, a.n - b.n AS diff"))
        assertEquals(listOf(listOf(3L, 2L)), query("MATCH (a:N1), (b:N2) RETURN a.n + b.n, a.n * b.n"))
        assertEquals(listOf(listOf(3L, -1L)), query("MATCH (a:N1) MATCH (b:N2) RETURN a.n + b.n, a.n - b.n"))
        assertEquals(listOf(listOf(3L, true, false)), query("MATCH (a:N1), (b:N2) RETURN a.n + b.n, a.n < b.n, a.n = b.n"))
        assertEquals(listOf(3L), query("MATCH (a:N1), (b:N2) RETURN CASE WHEN a.n > 0 THEN a.n + b.n ELSE a.n - b.n END"))
        assertEquals(listOf(listOf("xy", listOf(1L, 2L), listOf(1L, 2L))), query("MATCH (a:N1), (b:N2) RETURN a.s + b.s, a.l + b.l, a.l + b.n"))
        assertEquals(listOf(listOf(-9L, listOf(1L, 10L))), query("MATCH (a:N1), (b:N2) RETURN a.n - a.m, [a.n, a.m]"))
        assertEquals(listOf(listOf("X", 1L, "1")), query("MATCH (a:N1), (b:N2) RETURN toUpper(a.s), size(a.s), toString(a.n)"))
        assertEquals(listOf(-1L), query("MATCH (a:N1), (b:N2) WHERE a.s STARTS WITH 'x' RETURN a.n - b.n"))
        assertEquals(listOf(3L), query("MATCH (a:N1), (b:N2) RETURN sum(a.n + b.n)"))
        assertEquals(listOf(listOf(3L, 1L)), query("MATCH (a:N1)-->(b:N2) RETURN b.n + 1, b.n - 1"))
        assertEquals(listOf(listOf(-9L, 2L)), query("MATCH (b:N2) WITH b MATCH (a:N1) RETURN a.n - a.m, b.n"))
        assertEquals(listOf(3L, 5L), query("MATCH (a:N1), (b:N2) RETURN a.n + b.n AS s UNION ALL MATCH (a:N2), (b:N3) RETURN a.n + b.n AS s"))
        // Beside a node of no label that a property filters, and between two nodes of one label, the label test was lost too.
        clear()
        seed(
            """
            CREATE (a:N1 {n: 1, m: 10, s: 'x', l: [1]}) CREATE (b:N2 {n: 2, m: 20, s: 'y', l: [2]}) CREATE (c:N3 {n: 3, m: 30, s: 'z', l: [3]})
            CREATE (d:N2 {n: 4, m: 40, s: 'w', l: [4]})
            CREATE (a)-[:R {w: 1}]->(b), (a)-[:R {w: 2}]->(c), (b)-[:R {w: 3}]->(d), (c)-[:R {w: 4}]->(d)
            """
        )
        assertEquals(listOf(listOf(-9L, 2L), listOf(-9L, 3L)), query("MATCH (a:N1), (b) WHERE b.n > 1 AND b.m < 35 RETURN a.n - a.m, b.n ORDER BY b.n"))
        assertEquals(listOf(listOf(-18L, -36L, 3L)), query("MATCH (a:N2)-[r:R]->(b:N2) RETURN a.n - a.m, b.n - b.m, r.w"))
    }
}

class CypherQueryNeo4jTest : CypherQueryContract() {
    companion object {
        @JvmField
        val container: Neo4jContainer<*> = SharedNeo4j.forClass()

        private lateinit var provider: Neo4jConnectionProvider
        lateinit var manager: NonTransactionalPersistenceManager

        @JvmStatic @BeforeAll
        fun setup() {
            val registry = SubtypeRegistry()
            provider = Neo4jConnectionProvider(
                name = "neo-cypher", type = DatabaseType.NEO4J,
                host = container.host, port = container.getMappedPort(7687),
                user = "neo4j", password = SharedNeo4j.PASSWORD, database = "neo4j",
                config = emptyMap(), subtypeRegistry = registry, cypherDialect = CypherDialect.NEO4J_5,
            )
            manager = NonTransactionalPersistenceManager(provider, "neo4j", DatabaseType.NEO4J, registry)
        }

        @JvmStatic @AfterAll
        fun teardown() = provider.end()
    }

    override val pm: PersistenceManager get() = manager

    override fun seed(cypher: String) = manager.execute(QuerySpecification.withStatement(cypher.trimIndent()))

    override fun clear() = manager.execute(QuerySpecification.withStatement("MATCH (n) DETACH DELETE n"))
}

@PostgresTests
class CypherQueryPostgresTest : CypherQueryContract() {
    private val manager = PostgresTestDatabase.graphManager("cypher")

    override val pm: PersistenceManager get() = manager

    override val compiles = true

    override fun seed(cypher: String) = PostgresTestDatabase.seed(manager, cypher)

    override fun clear() = PostgresTestDatabase.clear(manager)

    @Test
    fun `toInteger of NaN and the infinities is the long Java casts each to, as on Neo4j`() {
        // `numeric`'s NaN and infinities have no whole number: 0 and the long's ends, as Neo4j gives (#295).
        assertEquals(
            listOf(listOf(0L, Long.MAX_VALUE, Long.MIN_VALUE, 2L)),
            pm.query(
                QuerySpecification.withStatement(CypherStatement("RETURN [toInteger(\$p), toInteger(\$i), toInteger(\$n), toInteger(2.7)]"))
                    .bind(mapOf("p" to Double.NaN, "i" to Double.POSITIVE_INFINITY, "n" to Double.NEGATIVE_INFINITY)),
            ),
        )
    }

    @Test
    fun `sign of NaN is 0, as on Neo4j`() {
        // `numeric`'s sign of its NaN is NaN, where Java's signum casts NaN to the integer 0 (#295).
        assertEquals(
            listOf(listOf(0L, 1L, -1L, -1L)),
            pm.query(
                QuerySpecification.withStatement(CypherStatement("RETURN [sign(\$p), sign(\$i), sign(\$n), sign(-2.5)]"))
                    .bind(mapOf("p" to Double.NaN, "i" to Double.POSITIVE_INFINITY, "n" to Double.NEGATIVE_INFINITY)),
            ),
        )
    }

    @Test
    fun `a statement that writes and divides a float by zero fails, rather than store the number that stands for the infinity`() {
        // `jsonb` holds no infinity, so a write is not compiled to work one out, and `numeric` fails the division (#408).
        clear()
        try {
            val failure = assertThrows<Exception> { pm.execute(QuerySpecification.withStatement(CypherStatement("CREATE (:Dz {x: 1.0 / 0})"))) }
            assertTrue(failure.message!!.contains("division by zero"), failure.message)
            assertEquals(listOf(0L), pm.query(QuerySpecification.withStatement(CypherStatement("MATCH (n:Dz) RETURN count(n)"))))
        } finally {
            clear()
        }
    }
}

@OracleTests
class CypherQueryOracleTest : CypherQueryContract() {
    private val manager = OracleTestDatabase.graphManager("cypher")

    override val pm: PersistenceManager get() = manager

    override val compiles = true

    override fun seed(cypher: String) = OracleTestDatabase.seed(manager, cypher)

    override fun clear() = OracleTestDatabase.clear(manager)

    override fun onOneSession(parameters: Map<String, Any?>, block: (query: (String) -> List<Any?>) -> Unit) {
        val connection = OracleTestDatabase.connections(manager).connect()
        fun query(cypher: String, parameters: Map<String, Any?> = emptyMap()): List<Any?> =
            connection.query(QuerySpecification.withStatement(CypherStatement(cypher)).bind(parameters))
        try {
            block { cypher -> query(cypher, parameters).also { assertEquals(listOf(1L), query("RETURN 1"), "the session after: $cypher") } }
        } finally {
            connection.release()
        }
    }
}

class CypherQuerySqliteTest : CypherQueryContract() {
    private val manager = SqliteTestDatabase.graphManager("cypher")
    override val pm: PersistenceManager get() = manager
    override val compiles = true
    override fun seed(cypher: String) = SqliteTestDatabase.seed(manager, cypher)
    override fun clear() = SqliteTestDatabase.clear(manager)

    @Test
    fun `an infinity is rounded to itself, as on Neo4j`() {
        // SQLite stores an infinity, and rounds it by Drivine's function, in decimal, which holds none (#295).
        assertEquals(
            listOf(listOf(Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY, Double.POSITIVE_INFINITY)),
            pm.query(
                QuerySpecification.withStatement(CypherStatement("RETURN [round(\$i), round(\$n), round(\$i, 2, 'HALF_DOWN')]"))
                    .bind(mapOf("i" to Double.POSITIVE_INFINITY, "n" to Double.NEGATIVE_INFINITY)),
            ),
        )
    }

    @Test
    fun `NaN worked out from stored infinities by a statement given none comes back as NaN`() {
        // SQLite's JSON writes NaN as a map of its own, which the rows give back as NaN, whatever the statement is given (#295).
        clear()
        try {
            pm.execute(QuerySpecification.withStatement(CypherStatement("CREATE (:Inf {b: \$i, c: [\$n]})")).bind(mapOf("i" to Double.POSITIVE_INFINITY, "n" to Double.NEGATIVE_INFINITY)))
            assertEquals(listOf(listOf(Double.NaN, Double.POSITIVE_INFINITY)), pm.query(QuerySpecification.withStatement(CypherStatement("MATCH (n:Inf) RETURN [n.b + n.c[0], round(n.b)]"))))
        } finally {
            clear()
        }
    }

    @Test
    fun `NaN worked out by a statement that writes is refused, as NaN given is, and no map is stored in its place`() {
        // SQLite's JSON holds no NaN: worked out from an infinity given or stored, it would be stored as `{"$numberDouble": "NaN"}` (#295).
        clear()
        try {
            val infinity = mapOf("i" to Double.POSITIVE_INFINITY)
            pm.execute(QuerySpecification.withStatement(CypherStatement("CREATE (:Inf {b: \$i, c: [-\$i]})")).bind(infinity))
            fun refused(cypher: String, parameters: Map<String, Any?> = emptyMap()) {
                val failure = assertThrows<Exception>(cypher) { pm.execute(QuerySpecification.withStatement(CypherStatement(cypher)).bind(parameters)) }
                assertTrue(failure.message!!.contains("works out NaN"), failure.message)
            }
            refused("CREATE (:Inf {x: \$i - \$i})", infinity)
            refused("MATCH (n:Inf) SET n.x = [\$i * 0]", infinity)
            refused("MATCH (n:Inf) SET n += {x: n.b + n.c[0]}")
            assertEquals(listOf(listOf(1L, null)), pm.query(QuerySpecification.withStatement(CypherStatement("MATCH (n:Inf) RETURN [count(n), collect(n.x)[0]]"))))
            // An infinity worked out is stored, as one given is, by the statement that failed above, which runs again.
            pm.execute(QuerySpecification.withStatement(CypherStatement("MATCH (n:Inf) SET n.x = n.b + 1")))
            assertEquals(listOf(Double.POSITIVE_INFINITY), pm.query(QuerySpecification.withStatement(CypherStatement("MATCH (n:Inf) RETURN n.x"))))
        } finally {
            clear()
        }
    }
}
