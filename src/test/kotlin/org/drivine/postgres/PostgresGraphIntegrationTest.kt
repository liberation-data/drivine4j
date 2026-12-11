package org.drivine.postgres

import org.drivine.backend.postgres.PostgresGraph
import org.drivine.connection.DatabaseType
import org.drivine.connection.JdbcConnectionProvider
import org.drivine.manager.NonTransactionalPersistenceManager
import org.drivine.mapper.SubtypeRegistry
import org.drivine.query.QuerySpecification
import org.drivine.query.sqlStatement
import org.drivine.test.SqlCypherFixtures
import org.drivine.test.TestCleanup
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The tables of a graph on Postgres: made once, by however many processes, and read and written by the test kit's fixtures. */
@PostgresTests
class PostgresGraphIntegrationTest {

    private val graph = "made"

    /** A manager for [graph], which is dropped first and made by nothing but what a test does. */
    private val manager = NonTransactionalPersistenceManager(
        JdbcConnectionProvider(graph, DatabaseType.POSTGRES, PostgresTestDatabase.provider.nativeDriver, graphName = graph), graph, DatabaseType.POSTGRES, SubtypeRegistry(),
    )

    private fun spec(sql: String) = QuerySpecification.withStatement(sqlStatement(sql.trimIndent()))
    private fun cypher(statement: String) = QuerySpecification.withStatement(statement)

    private fun tables(): List<String> = PostgresTestDatabase.pm.query(
        spec("SELECT table_name FROM information_schema.tables WHERE table_name LIKE '${graph}\\_%' ORDER BY table_name").transform(String::class.java)
    )

    @BeforeEach
    fun dropGraph() = PostgresTestDatabase.drop(graph)

    @Test
    fun `ensuring makes the tables and marks them, and ensuring again changes nothing`() {
        PostgresGraph(graph).ensure(manager)
        assertEquals(org.drivine.connection.layoutTables("made"), tables())
        val comment = PostgresTestDatabase.pm.getOne(spec("SELECT obj_description(to_regclass('made_node'), 'pg_class')").transform(String::class.java))
        assertEquals(PostgresGraph.VERSION, comment)

        manager.execute(spec("INSERT INTO made_node (labels, props) VALUES ('[\"Person\"]', '{\"id\": \"ada\"}')"))
        PostgresGraph(graph).ensure(manager)
        assertEquals(listOf(1L), manager.query(spec("SELECT COUNT(*) FROM made_node")))
    }

    @Test
    fun `a store an earlier version made is made again over its rows, with the functions this version adds`() {
        PostgresGraph(graph).ensure(manager)
        manager.execute(spec("INSERT INTO made_node (labels, props) VALUES ('[\"Person\"]', '{\"id\": \"ada\"}')"))
        // As drivine:6 left it: no function for the lowercased copies (@CaseInsensitive).
        manager.execute(spec("DROP FUNCTION made_lowered(jsonb, jsonb)"))
        manager.execute(spec("COMMENT ON TABLE made_node IS 'drivine:6'"))

        PostgresGraph(graph).ensure(manager)
        val comment = PostgresTestDatabase.pm.getOne(spec("SELECT obj_description(to_regclass('made_node'), 'pg_class')").transform(String::class.java))
        assertEquals(PostgresGraph.VERSION, comment)
        assertEquals(listOf(true), manager.query(spec("SELECT to_regprocedure('made_lowered(jsonb, jsonb)') IS NOT NULL").transform(Boolean::class.java)))
        assertEquals(listOf(1L), manager.query(spec("SELECT COUNT(*) FROM made_node")))
    }

    /**
     * A store drivine:8 made has the write function's find that took the id as text, which no layout-2 index answers and
     * a temporal id's tag never matched (drivine-cypher-spec#245). Ensured by this version, it has only the find that
     * takes the id's JSON, and a LocalDate id saved twice is one node.
     */
    @Test
    fun `a store whose find took the id as text is given the find by the id's JSON when it is ensured`() {
        PostgresGraph(graph).ensure(manager)
        // As drivine:8 left it: the find took the id as text, and the node table says drivine:8.
        manager.execute(spec("DROP FUNCTION made_find(jsonb, text, jsonb)"))
        manager.execute(spec(
            """
            CREATE FUNCTION made_find(p_labels jsonb, p_key text, p_id text) RETURNS made_node AS ${'$'}fn${'$'}
            BEGIN
                RETURN NULL;
            END
            ${'$'}fn${'$'} LANGUAGE plpgsql
            """
        ))
        manager.execute(spec("COMMENT ON TABLE made_node IS 'drivine:8'"))

        PostgresGraph(graph).ensure(manager)
        fun defined(signature: String) =
            manager.query(spec("SELECT to_regprocedure('$signature') IS NOT NULL").transform(Boolean::class.java)).single()
        assertTrue(defined("made_find(jsonb, text, jsonb)"), "the find by the id's JSON is made")
        assertTrue(!defined("made_find(jsonb, text, text)"), "the find by the id's text is gone")

        val objects = org.drivine.manager.StatelessGraphObjectManager(manager, org.drivine.mapper.Neo4jObjectMapper.instance, SubtypeRegistry())
        val day = java.time.LocalDate.of(2026, 1, 2)
        objects.save(org.drivine.manager.LookupDate(day, "first"))
        objects.save(org.drivine.manager.LookupDate(day, "second"))
        assertEquals(listOf(1L), manager.query(spec("SELECT COUNT(*) FROM made_node WHERE labels @> '[\"LookupDate\"]'")))
    }

    @Test
    fun `processes that each find the store missing make it one after the other`() {
        val pool = Executors.newFixedThreadPool(8)
        try {
            val made = (1..8).map { pool.submit { PostgresGraph(graph).ensure(manager) } }
            made.forEach { it.get(1, TimeUnit.MINUTES) }
        } finally {
            pool.shutdown()
        }
        assertEquals(org.drivine.connection.layoutTables("made"), tables())
    }

    /**
     * A store drivine:10 made has no function a sort of a list read from a property calls (drivine-cypher-spec#284). Ensured by
     * this version, it has it, and lists sort item by item, as Cypher sorts them, where `jsonb` would sort the shorter first.
     */
    @Test
    fun `a store without the function a sort of a list calls gains it when it is ensured, and sorts lists by their items`() {
        PostgresGraph(graph).ensure(manager)
        // As drivine:10 left it: no function for a list's sort key.
        manager.execute(spec("DROP FUNCTION made_list_key(jsonb)"))
        manager.execute(spec("COMMENT ON TABLE made_node IS 'drivine:10'"))

        PostgresGraph(graph).ensure(manager)
        assertEquals(listOf(true), manager.query(spec("SELECT to_regprocedure('made_list_key(jsonb)') IS NOT NULL").transform(Boolean::class.java)))

        val fixtures = SqlCypherFixtures.over(manager)
        fixtures.execute(cypher("CREATE (:Box {id: 'a', l: [10]}), (:Box {id: 'b', l: [2, 1]}), (:Box {id: 'c', l: [1]}), (:Box {id: 'd', l: [1, 5]})"))
        assertEquals(listOf("c", "d", "b", "a"), fixtures.query(cypher("MATCH (n:Box) RETURN n.id ORDER BY n.l").transform(String::class.java)))
        assertEquals(listOf("a", "b", "d", "c"), fixtures.query(cypher("MATCH (n:Box) RETURN n.id ORDER BY n.l DESC").transform(String::class.java)))
    }

    /**
     * A store drivine:16 made has no function toString() of a list of open kind calls (drivine-cypher-spec#346). Ensured by
     * this version, it has it, and a stored list's text is written as Neo4j writes it, where Postgres gave its JSON text.
     */
    @Test
    fun `a store without the function toString of a list calls gains it when it is ensured, and writes a list as Neo4j does`() {
        PostgresGraph(graph).ensure(manager)
        // As drivine:16 left it: no function for a list's text.
        manager.execute(spec("DROP FUNCTION made_list_text(jsonb)"))
        manager.execute(spec("COMMENT ON TABLE made_node IS 'drivine:16'"))

        PostgresGraph(graph).ensure(manager)
        assertEquals(listOf(true), manager.query(spec("SELECT to_regprocedure('made_list_text(jsonb)') IS NOT NULL").transform(Boolean::class.java)))

        val fixtures = SqlCypherFixtures.over(manager)
        fixtures.execute(cypher("CREATE (:Box {id: 'a', l: [1, 2]}), (:Box {id: 'b', l: ['x', 'y']})"))
        assertEquals(listOf("[1, 2]", "[x, y]"), fixtures.query(cypher("MATCH (n:Box) RETURN toString(n.l) ORDER BY n.id").transform(String::class.java)))
    }

    /**
     * A store drivine:17 made has no function toFloat() of a text calls (drivine-cypher-spec#633). Ensured by this version,
     * it has it, and a stored text is read as Neo4j reads it, `'1_000'` as 1000.0.
     */
    @Test
    fun `a store without the function toFloat of a text calls gains it when it is ensured, and reads a text as Neo4j does`() {
        PostgresGraph(graph).ensure(manager)
        // As drivine:17 left it: no function for a text's float.
        manager.execute(spec("DROP FUNCTION made_to_float(text)"))
        manager.execute(spec("COMMENT ON TABLE made_node IS 'drivine:17'"))

        PostgresGraph(graph).ensure(manager)
        assertEquals(listOf(true), manager.query(spec("SELECT to_regprocedure('made_to_float(text)') IS NOT NULL").transform(Boolean::class.java)))

        val fixtures = SqlCypherFixtures.over(manager)
        fixtures.execute(cypher("CREATE (:Box {id: 'a', s: '1_000'}), (:Box {id: 'b', s: '0x10'})"))
        assertEquals(listOf(1000.0, 16.0), fixtures.query(cypher("MATCH (n:Box) RETURN toFloat(n.s) ORDER BY n.id").transform(Double::class.java)))
    }

    @Test
    fun `a node carries any number of labels, and the index over labels answers whether it carries one`() {
        PostgresGraph(graph).ensure(manager)
        SqlCypherFixtures.run(manager, "CREATE (:Person:Author {id: 'ada'}), (:Person {id: 'bob'}), (:Robot {id: 'r2'})")

        val authors = "SELECT props ->> 'id' FROM made_node WHERE labels @> '[\"Person\", \"Author\"]' ORDER BY 1"
        assertEquals(listOf<Any>("ada"), manager.query(spec(authors)))
        assertEquals(listOf<Any>("ada", "bob"), manager.query(spec("SELECT props ->> 'id' FROM made_node WHERE labels @> '[\"Person\"]' ORDER BY 1")))

        // With a scan of the table ruled out, the label is found through the index: so the index can answer it.
        val connection = PostgresTestDatabase.provider.connect()
        try {
            connection.startTransaction()
            connection.query(spec("SET LOCAL enable_seqscan = off"))
            val plan = connection.query(spec("EXPLAIN $authors")).joinToString("\n")
            assertTrue("made_node_labels" in plan, plan)
        } finally {
            connection.release()
        }
    }

    @Test
    fun `the fixtures write nodes and relationships, and read them back in Cypher`() {
        PostgresGraph(graph).ensure(manager)
        val fixtures = SqlCypherFixtures.over(manager)
        fixtures.execute(cypher("CREATE (a:Person {id: 'ada', name: 'Ada'})-[:KNOWS {since: 2020}]->(b:Person {id: 'bob'})"))
        fixtures.execute(cypher("MATCH (p:Person {id: 'bob'}) SET p.name = 'Bob'"))

        assertEquals(listOf("Ada", "Bob"), fixtures.query(cypher("MATCH (p:Person) RETURN p.name ORDER BY p.name").transform(String::class.java)))
        assertEquals(listOf<Any>(2020L), fixtures.query(cypher("MATCH (:Person {id: 'ada'})-[k:KNOWS]->(:Person {id: 'bob'}) RETURN k.since")))
        assertEquals(listOf<Any>(listOf("KNOWS", mapOf("since" to 2020L))), manager.query(spec("SELECT type, props FROM made_edge")))

        fixtures.execute(cypher("MATCH (n) DETACH DELETE n"))
        assertEquals(listOf<Any>(0L), manager.query(spec("SELECT COUNT(*) FROM made_node")))
    }

    @Test
    fun `a test's cleanup deletes the nodes it tagged, on a graph it makes if it must`() {
        TestCleanup.beforeEach(manager, "tagged")
        assertEquals(org.drivine.connection.layoutTables("made"), tables())
        SqlCypherFixtures.run(manager, "CREATE (:Thing {createdBy: 'tagged'}), (:Thing {createdBy: 'kept'})")

        TestCleanup.beforeEach(manager, "tagged")
        assertEquals(listOf<Any>("kept"), manager.query(spec("SELECT props ->> 'createdBy' FROM made_node")))
    }
}
