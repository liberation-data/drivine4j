package org.drivine.oracle

import org.drivine.DrivineException
import org.drivine.backend.oracle.OracleGraph
import org.drivine.backend.oracle.OracleLowerCopies
import org.drivine.backend.oracle.OracleSelect
import org.drivine.backend.oracle.OracleStoredFunctions
import org.drivine.connection.DatabaseType
import org.drivine.connection.JdbcConnectionProvider
import org.drivine.manager.NonTransactionalPersistenceManager
import org.drivine.manager.StatelessGraphObjectManager
import org.drivine.mapper.Neo4jObjectMapper
import org.drivine.query.CasingStatement
import org.drivine.query.dsl.GraphQuerySpec
import org.drivine.query.dsl.containsIgnoreCase
import org.drivine.query.dsl.eqIgnoreCase
import org.drivine.query.dsl.query as dsl
import sample.caseinsensitive.CiAccount
import sample.caseinsensitive.CiAccountQueryDsl
import sample.patch.ClaimQueryDsl
import org.drivine.mapper.SubtypeRegistry
import org.drivine.query.CypherStatement
import org.drivine.query.QuerySpecification
import org.drivine.query.dsl.ComparisonOperator
import org.drivine.query.dsl.WhereCondition.PropertyCondition
import org.drivine.query.sqlStatement
import org.drivine.schema.SchemaVersionStore
import org.drivine.store.StoreIdentityResolver
import org.drivine.test.OracleTestContainer
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import sample.stateless.Claim
import java.sql.DriverManager
import java.sql.SQLException
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import kotlin.concurrent.thread
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Drivine's own nodes on a graph nothing has made yet: an application that enforces its schema, or
 * reads the store's identity, before it builds an object manager speaks to a graph with no tables.
 */
@OracleTests
class OracleFreshGraphTest {

    private val graph = "fresh"

    /** A manager for [graph], which is dropped first and made by nothing here. */
    private val manager = NonTransactionalPersistenceManager(
        JdbcConnectionProvider(graph, DatabaseType.ORACLE, OracleTestDatabase.provider.nativeDriver, graphName = graph), graph, DatabaseType.ORACLE, SubtypeRegistry(),
    )

    @BeforeEach
    fun dropGraph() {
        // The provider makes the graph's tables, and its function, before its first connection: that one
        // is had first, so the graph is dropped after it, and what is asked here finds no tables, as it
        // would through a provider of the application's own.
        manager.query(QuerySpecification.withStatement(sqlStatement("SELECT 1 FROM dual")))
        OracleTestDatabase.drop("PROPERTY GRAPH $graph", "TABLE ${graph}_edge", "TABLE ${graph}_node", "TABLE ${graph}_schema", "FUNCTION ${graph}_nulls_equal", "FUNCTION ${graph}_era", "FUNCTION ${graph}_era_date")
    }

    @Test
    fun `the schema marker is read and kept on a graph nothing has made`() {
        val store = SchemaVersionStore(manager)
        assertNull(store.storedVersion())
        store.ensureSingleton()
        store.record("v1", listOf("a", "b"))
        assertEquals("v1", store.storedVersion())
        assertEquals(listOf("a", "b"), store.storedInventory())
    }

    /**
     * What a startup does for an owner whose catalog has no version: the marker's key is not
     * constrained first, so nothing indexes the scope the marker is found by.
     */
    @Test
    fun `an owner with no version records its marker, and records it again, on a graph nothing has made`() {
        val store = SchemaVersionStore(manager, "an-owner")
        assertNull(store.storedInventory())

        store.record(null, listOf("a"))
        assertNull(store.storedVersion())
        assertEquals(listOf("a"), store.storedInventory())

        store.record("v1", listOf("a", "b"))
        assertEquals("v1", store.storedVersion())
        assertEquals(listOf("a", "b"), store.storedInventory())
        assertNull(SchemaVersionStore(manager).storedInventory(), "another owner's marker is its own")
    }

    @Test
    fun `the graph is made with the function a Cypher statement compares values that may hold a null by`() {
        OracleGraph(graph).ensure(manager)
        val f = OracleGraph(graph).nullsEqual
        val compared = "NVL(TO_CHAR($f(JSON('[null]'), JSON('[1]'))), 'null') || ',' || TO_CHAR($f(JSON('[1, null]'), JSON('[2, null]'))) || ',' || TO_CHAR($f(JSON('{\"x\": [1]}'), JSON('{\"x\": [1]}')))"
        assertEquals(listOf("null,0,1"), manager.query(QuerySpecification.withStatement(sqlStatement("SELECT $compared AS r FROM DUAL"))))
    }

    @Test
    fun `the graph is made with the functions a Cypher statement renumbers a year BC by`() {
        // drivine#572: each reads its text once, where the SQL it stands for read it three or four times.
        OracleGraph(graph).ensure(manager)
        val era = OracleGraph(graph).era
        val eraDate = OracleGraph(graph).eraDate
        val read = listOf("'0000-03-15'", "'-0044-03-15T12:00:00'", "'0999-12-31'", "'2024-03-15'", "NULL").joinToString(" || ',' || ") { "NVL($era($it), 'null')" }
        val written = listOf("'-0001-03-15'", "'-0045-03-15T12:00:00'", "'0999-12-31'", "'2024-03-15'", "NULL").joinToString(" || ',' || ") { "NVL($eraDate($it), 'null')" }
        assertEquals(
            listOf("-0001-03-15,-0045-03-15T12:00:00,0999-12-31,2024-03-15,null", "0000-03-15,-0044-03-15T12:00:00,0999-12-31,2024-03-15,null"),
            manager.query(QuerySpecification.withStatement(sqlStatement("SELECT $read AS r FROM DUAL UNION ALL SELECT $written FROM DUAL"))),
        )
    }

    @Test
    fun `a store an earlier version made gains the functions it lacks when the graph is ensured`() = withSession("fresh_upgrade") { connection ->
        // A store made before drivine#572 has its nulls_equal and not the era functions: ensured, it gains them, and keeps the other.
        val g = "fresh_upgrade"
        val ensuring = NonTransactionalPersistenceManager(
            JdbcConnectionProvider(g, DatabaseType.ORACLE, OracleTestDatabase.provider.nativeDriver, graphName = g), g, DatabaseType.ORACLE, SubtypeRegistry(),
        )
        OracleGraph(g).ensure(ensuring)
        OracleTestDatabase.drop("FUNCTION ${OracleGraph(g).era}", "FUNCTION ${OracleGraph(g).eraDate}")
        assertFalse(OracleStoredFunctions.era(connection, g))
        assertTrue(OracleStoredFunctions.nullsEqual(connection, g))
        OracleGraph(g).ensure(ensuring)
        assertTrue(OracleStoredFunctions.era(connection, g))
        fun made() = connection.createStatement().use { s ->
            s.executeQuery("SELECT LISTAGG(object_name, ',') WITHIN GROUP (ORDER BY object_name) FROM user_objects WHERE object_type = 'FUNCTION' AND status = 'VALID' AND object_name LIKE 'FRESH\\_UPGRADE\\_%' ESCAPE '\\'")
                .use { it.next(); it.getString(1) }
        }
        // Layout 2's store keeps a temporal value's key function beside them (drivine-cypher-spec#161), its function of
        // temporal arithmetic (drivine4j#418), the list's text function (drivine-cypher-spec#346), the text's float
        // function (drivine-cypher-spec#624), the function a map's text writes each key by (drivine-cypher-spec#971), the function a
        // refusal as a row reaches it fails by (drivine-cypher-spec#400), and the function the lowercased copies are lowered by,
        // compiled toLower()'s lowering (drivine-cypher-spec#953).
        assertEquals("FRESH_UPGRADE_ERA,FRESH_UPGRADE_ERA_DATE,FRESH_UPGRADE_FAIL,FRESH_UPGRADE_KEY_TEXT,FRESH_UPGRADE_LIST_TEXT,FRESH_UPGRADE_LOWER,FRESH_UPGRADE_LOWER_SHORT,FRESH_UPGRADE_NULLS_EQUAL,FRESH_UPGRADE_TEMPORAL_ARITH,FRESH_UPGRADE_TEMPORAL_KEY,FRESH_UPGRADE_TEXT_FLOAT,FRESH_UPGRADE_UPPER,FRESH_UPGRADE_UPPER_SHORT", made())
        // One of the two missing is made on its own; asked of together, the two are callable once both are there.
        OracleTestDatabase.drop("FUNCTION ${OracleGraph(g).eraDate}")
        OracleGraph(g).ensure(ensuring)
        assertEquals("FRESH_UPGRADE_ERA,FRESH_UPGRADE_ERA_DATE,FRESH_UPGRADE_FAIL,FRESH_UPGRADE_KEY_TEXT,FRESH_UPGRADE_LIST_TEXT,FRESH_UPGRADE_LOWER,FRESH_UPGRADE_LOWER_SHORT,FRESH_UPGRADE_NULLS_EQUAL,FRESH_UPGRADE_TEMPORAL_ARITH,FRESH_UPGRADE_TEMPORAL_KEY,FRESH_UPGRADE_TEXT_FLOAT,FRESH_UPGRADE_UPPER,FRESH_UPGRADE_UPPER_SHORT", made())
    }

    @Test
    fun `a session that may call only one of the era functions is taken to call neither`() = withSession("fresh_half") { connection ->
        val g = "fresh_half"
        connection.createStatement().use { it.execute(OracleGraph(g).functions.single { "FUNCTION ${OracleGraph(g).era}(" in it }) }
        assertFalse(OracleStoredFunctions.era(connection, g))
    }

    @Test
    fun `a store with the era functions and no temporal key function is taken to call none of the three, and sorts moments inline`() =
        withSession("fresh_key") { connection ->
            // The compiler calls the era functions and the temporal key function on the one flag (#808): a store that has
            // the first two and not the third would be given statements that call it.
            val g = "fresh_key"
            val manager = NonTransactionalPersistenceManager(
                JdbcConnectionProvider(g, DatabaseType.ORACLE, OracleTestDatabase.provider.nativeDriver, graphName = g), g, DatabaseType.ORACLE, SubtypeRegistry(),
            )
            // As a store an earlier version made, before the key function: no session has asked of the functions yet.
            OracleGraph(g).ensure(manager)
            OracleTestDatabase.drop("FUNCTION ${OracleGraph(g).temporalKey}")
            assertFalse(OracleStoredFunctions.era(connection, g))
            fun query(cypher: String) = manager.query(QuerySpecification.withStatement(CypherStatement(cypher)))
            query("UNWIND [2, 3, 1] AS i CREATE (:Moment {i: i, at: datetime({year: 2024, month: 1, day: i, timezone: '+02:00'})})")
            assertEquals(listOf(1L, 2L, 3L), query("MATCH (n:Moment) RETURN n.i ORDER BY n.at"))
            assertEquals(listOf(2L, 3L), query("MATCH (n:Moment) WHERE n.at > datetime('2024-01-01T21:00:00Z') RETURN n.i ORDER BY n.i"))
        }

    @Test
    fun `a store without the function of temporal arithmetic has its statements compiled to fail by name, and gains it when ensured`() =
        withSession("fresh_arith") { connection ->
            val g = "fresh_arith"
            val manager = NonTransactionalPersistenceManager(
                JdbcConnectionProvider(g, DatabaseType.ORACLE, OracleTestDatabase.provider.nativeDriver, graphName = g), g, DatabaseType.ORACLE, SubtypeRegistry(),
            )
            // As a store an earlier version made, before the function: no session has asked of it yet.
            OracleGraph(g).ensure(manager)
            OracleTestDatabase.drop("FUNCTION ${OracleGraph(g).temporalArithmetic}")
            fun query(cypher: String) = manager.query(QuerySpecification.withStatement(CypherStatement(cypher)))
            query("CREATE (:Moment {at: datetime('2024-01-01T10:00:00Z'), d: duration('PT30M')})")
            // The statement is compiled not to call it, and fails by name.
            assertFalse(OracleStoredFunctions.temporalArithmetic(connection, g))
            val refused = assertFails { query("MATCH (n:Moment) RETURN toString(n.at + n.d)") }
            assertTrue("compiled to SQL yet (drivine4j#418)" in generateSequence(refused) { it.cause }.joinToString { it.message.orEmpty() }, refused.toString())
            // Ensured again, the store gains it, and the sessions ask of it again.
            OracleGraph(g).ensure(manager)
            assertTrue(OracleStoredFunctions.temporalArithmetic(connection, g))
            assertEquals(listOf("2024-01-01T10:30:00Z"), query("MATCH (n:Moment) RETURN toString(n.at + n.d)"))
        }

    @Test
    fun `a store without the list's text function writes a stored list's text inline, and gains the function when ensured`() =
        withSession("fresh_list_text") { connection ->
            val g = "fresh_list_text"
            val manager = NonTransactionalPersistenceManager(
                JdbcConnectionProvider(g, DatabaseType.ORACLE, OracleTestDatabase.provider.nativeDriver, graphName = g), g, DatabaseType.ORACLE, SubtypeRegistry(),
            )
            // As a store drivine:16 made, before the function (drivine-cypher-spec#346): no session has asked of it yet.
            OracleGraph(g).ensure(manager)
            OracleTestDatabase.drop("FUNCTION ${OracleGraph(g).store.listText}")
            fun query(cypher: String) = manager.query(QuerySpecification.withStatement(CypherStatement(cypher)))
            query("CREATE (:Box {id: 'a', l: [1, 2]}), (:Box {id: 'b', l: ['x', 'y']})")
            // The flag that gates it gates temporal arithmetic too, and its probe calls both: the statement is compiled to
            // call neither, and writes the list's text inline, the same text.
            assertFalse(OracleStoredFunctions.temporalArithmetic(connection, g))
            assertEquals(listOf("[1, 2]", "[x, y]"), query("MATCH (n:Box) RETURN toString(n.l) ORDER BY n.id"))
            // Ensured again, the store gains it, and the sessions ask of it again.
            OracleGraph(g).ensure(manager)
            assertTrue(OracleStoredFunctions.temporalArithmetic(connection, g))
            assertEquals(listOf("[1, 2]", "[x, y]"), query("MATCH (n:Box) RETURN toString(n.l) ORDER BY n.id"))
        }

    @Test
    fun `a function of the graph's name that is not valid is made again`() {
        val f = OracleGraph(graph).nullsEqual
        OracleTestDatabase.run("BEGIN EXECUTE IMMEDIATE 'CREATE OR REPLACE FUNCTION $f RETURN NUMBER IS BEGIN RETURN nope; END;'; EXCEPTION WHEN OTHERS THEN NULL; END;")
        OracleGraph(graph).ensure(manager)
        assertEquals(listOf("0"), manager.query(QuerySpecification.withStatement(sqlStatement("SELECT TO_CHAR($f(JSON('[1, null]'), JSON('[2, null]'))) AS r FROM DUAL"))))
    }

    @Test
    fun `a user who may not make a function has the graph made without it, and a statement compiled to call none`() {
        // #270: making a function takes CREATE PROCEDURE, which this user lacks (ORA-01031).
        val user = "drivine_no_procedure"
        val password = OracleTestContainer.getConnectionPassword()
        fun asSystem(vararg statements: String) = DriverManager.getConnection(OracleTestContainer.getJdbcUrl(), "system", password).use { connection ->
            connection.createStatement().use { statement -> statements.forEach(statement::execute) }
        }
        asSystem(
            "DROP USER IF EXISTS $user CASCADE",
            "CREATE USER $user IDENTIFIED BY \"$password\" DEFAULT TABLESPACE users QUOTA UNLIMITED ON users",
            "GRANT CREATE SESSION, CREATE TABLE, CREATE SEQUENCE, CREATE PROPERTY GRAPH TO $user",
        )
        val provider = JdbcConnectionProvider.pooled("no-procedure", DatabaseType.ORACLE, OracleTestContainer.getJdbcUrl(), user, password, graphName = graph)
        try {
            val restricted = NonTransactionalPersistenceManager(provider, graph, DatabaseType.ORACLE, SubtypeRegistry())
            OracleGraph(graph).ensure(restricted)
            fun query(cypher: String) = restricted.query(QuerySpecification.withStatement(CypherStatement(cypher)))
            assertEquals(listOf(listOf(false, "null")), query("CREATE (n:CyWrite) WITH n, [null] AS a, [1] AS b, [null] AS c RETURN [coalesce(a = b, 'null'), coalesce(a = c, 'null')]"))
            assertEquals(listOf(listOf("null", "null")), query("WITH [null] AS a, [1] AS b, [null] AS c RETURN [coalesce(a = b, 'null'), coalesce(a = c, 'null')]"))
            // A year BC is renumbered inline, as before the store kept its era functions (drivine#572).
            assertEquals(listOf(listOf("0000-12-31", "-0044-03-16", -44L)), query("RETURN [toString(date('0001-01-01') - duration('P1D')), toString(date('-0044-03-15') + duration('P1D')), date('-0044-03-15').year]"))
            assertEquals(listOf("-0044-03-16"), query("CREATE (n:CyTemporal {day: date('-0044-03-15') + duration('P1D')}) RETURN toString(n.day)"))
            // toLower() and toUpper() write the casing out, and the fill of the lowercased copies lowers by that SQL written out,
            // where it would fail on <graph>_lower (drivine-cypher-spec#919).
            assertEquals(listOf(listOf("SS", "\u03b1\u03c2")), query("RETURN [toUpper('\u00df'), toLower('\u0391\u03a3')]"))
            query("CREATE (n:CyCased {name: '\u039f\u0394\u039f\u03a3'})")
            // The fill is written twice, and the session runs the form that writes the lowering out.
            val copies = OracleLowerCopies(OracleGraph(graph))
            val fill = QuerySpecification.withStatement(CasingStatement(copies.fill("CyCased", "name"), lazyOf(copies.fillCasingInline("CyCased", "name"))))
                .bind(mapOf("batch" to 100)).transform(Number::class.java)
            assertEquals(1L, restricted.getOne(fill).toLong())
            assertEquals(listOf("\u03bf\u03b4\u03bf\u03c2"), query("MATCH (n:CyCased) RETURN n.`__drivine.lower.name`"))
            // The query DSL's lookups that ignore case aren't refused where the session may not call the graph's functions of
            // casing: compiled to write the casing out, as a Cypher statement is, they find the node, by its copy and by its
            // property lowered alike (the DSL's `query`, here `dsl`, as `query` is the test's Cypher); and a save writes the copy by the write block that writes the lowering out (drivine-cypher-spec#919).
            val objects = StatelessGraphObjectManager(restricted, Neo4jObjectMapper.instance, SubtypeRegistry())
            objects.save(CiAccount("a1", email = "\u00c9mile@X.COM"))
            objects.save(CiAccount("a2", email = "ann@y.com"))
            assertEquals(listOf("\u00e9mile@x.com"), query("MATCH (n:CiAccount {id: 'a1'}) RETURN n.`__drivine.lower.email`"))
            fun accounts(spec: GraphQuerySpec<CiAccountQueryDsl>.() -> Unit) = objects.loadAll(CiAccount::class.java, CiAccountQueryDsl.INSTANCE, spec).map { it.id }
            assertEquals(listOf("a1"), accounts { where { dsl.email eqIgnoreCase "\u00c9MILE@x.com" } })
            assertEquals(listOf("a1"), accounts { where { dsl.email containsIgnoreCase "\u00c9mile@x" } })
            assertEquals(listOf("a2"), accounts { where { dsl.email containsIgnoreCase "ANN@" } })
            objects.save(Claim("cased", "Ada FOUNDED \u00c9clair"))
            fun claims(spec: GraphQuerySpec<ClaimQueryDsl>.() -> Unit) = objects.loadAll(Claim::class.java, ClaimQueryDsl.INSTANCE, spec).map { it.id }
            assertEquals(listOf("cased"), claims { where { dsl.text eqIgnoreCase "ada founded \u00e9CLAIR" } })
            assertEquals(listOf("cased"), claims { where { dsl.text containsIgnoreCase "founded \u00e9" } })
            // Saved again, the copy is written anew.
            objects.save(CiAccount("a1", email = "\u00d6ZIL@X.COM"))
            assertEquals(listOf("\u00f6zil@x.com"), query("MATCH (n:CiAccount {id: 'a1'}) RETURN n.`__drivine.lower.email`"))
            assertEquals(listOf("a1"), accounts { where { dsl.email eqIgnoreCase "\u00f6zil@x.com" } })
            // toUpper() and toLower() of a stored value answer.
            assertEquals(listOf(listOf("\u00d6ZIL@X.COM", "\u00f6zil@x.com")), query("MATCH (n:CiAccount {id: 'a1'}) RETURN [toUpper(n.email), toLower(n.email)]"))
            // The object manager's SQL can't be compiled again without the function its fragments call: it is refused, saying
            // why, where it failed with ORA-00904 (#973).
            fun filtered(): QuerySpecification<Any> {
                val select = OracleSelect(OracleGraph(graph), Claim::class.java)
                val predicate = assertNotNull(select.predicate(listOf(PropertyCondition("n.meta", ComparisonOperator.EQUALS, mapOf("a" to null)))))
                return select.load(listOf(predicate)).spec()
            }
            val refused = assertFailsWith<DrivineException> { restricted.query(filtered()) }
            assertTrue("calls ${graph}_nulls_equal or ${graph}_text_float, a function the Oracle graph '$graph' keeps, which this session may not call" in refused.message.orEmpty(), refused.message)
        } finally {
            provider.end()
            asSystem("DROP USER IF EXISTS $user CASCADE")
        }
    }

    /** The statement that makes the graph [graph]'s function [name] (see [OracleGraph.functions]). */
    private fun making(graph: String, name: String): String = OracleGraph(graph).functions.single { it.startsWith("CREATE OR REPLACE FUNCTION $name(") }

    /** A connection of the test user's own, as a statement's session is, and [graph]'s function made by nothing. */
    private fun withSession(graph: String, block: (java.sql.Connection) -> Unit) {
        val functions = OracleGraph(graph).functions.map { "FUNCTION " + it.removePrefix("CREATE OR REPLACE FUNCTION ").substringBefore('(') }.toTypedArray()
        OracleTestDatabase.drop(*functions)
        val clock = OracleStoredFunctions.clock
        try {
            DriverManager.getConnection(OracleTestContainer.getJdbcUrl(), OracleTestContainer.getConnectionUsername(), OracleTestContainer.getConnectionPassword()).use(block)
        } finally {
            OracleStoredFunctions.clock = clock
            OracleTestDatabase.drop("PROPERTY GRAPH $graph", "TABLE ${graph}_edge", "TABLE ${graph}_node", "TABLE ${graph}_schema", *functions)
        }
    }

    @Test
    fun `a session found to call no function is not asked again until a minute passes`() = withSession("fresh_absent") { connection ->
        // #270: a store without the function would otherwise pay a query and a second compile on every statement.
        val g = "fresh_absent"
        assertFalse(OracleStoredFunctions.nullsEqual(connection, g))
        // The flag gates the text's float too (drivine-cypher-spec#624): both are made.
        connection.createStatement().use { s -> listOf(OracleGraph(g).nullsEqual, OracleGraph(g).store.textFloat).forEach { s.execute(making(g, it)) } }
        assertFalse(OracleStoredFunctions.nullsEqual(connection, g), "a session found to call none is remembered")
        val now = System.nanoTime()
        OracleStoredFunctions.clock = { now + OracleStoredFunctions.ABSENT_FOR.toNanos() + 1 }
        assertTrue(OracleStoredFunctions.nullsEqual(connection, g), "and asked again once the minute has passed")
    }

    @Test
    fun `a session found to call no function is asked again once the graph is ensured`() = withSession("fresh_ensured") { connection ->
        val g = "fresh_ensured"
        assertFalse(OracleStoredFunctions.nullsEqual(connection, g))
        val ensuring = NonTransactionalPersistenceManager(
            JdbcConnectionProvider(g, DatabaseType.ORACLE, OracleTestDatabase.provider.nativeDriver, graphName = g), g, DatabaseType.ORACLE, SubtypeRegistry(),
        )
        OracleGraph(g).ensure(ensuring)
        assertTrue(OracleStoredFunctions.nullsEqual(connection, g))
    }

    @Test
    fun `a function that is not valid is taken as missing`() = withSession("fresh_invalid") { connection ->
        // Calling it gives ORA-06575. The text's float, which the probe calls too, is made and valid.
        connection.createStatement().use {
            it.execute(making("fresh_invalid", OracleGraph("fresh_invalid").store.textFloat))
            it.execute("CREATE OR REPLACE FUNCTION ${OracleGraph("fresh_invalid").nullsEqual}(a JSON, b JSON) RETURN NUMBER IS BEGIN RETURN nope; END;")
        }
        assertFalse(OracleStoredFunctions.nullsEqual(connection, "fresh_invalid"))
    }

    @Test
    fun `a function that fails for another reason than not being there is not taken as missing`() = withSession("fresh_failing") { connection ->
        // Only the errors of a function there is none of (ORA-00904, ORA-06575…) mean none: this one, like a connection lost, is reported.
        // The text's float, which the probe calls too, is made, as otherwise the probe fails as ORA-00904 before either is run.
        val g = "fresh_failing"
        connection.createStatement().use {
            it.execute(making(g, OracleGraph(g).store.textFloat))
            it.execute("CREATE OR REPLACE FUNCTION ${OracleGraph(g).nullsEqual}(a JSON, b JSON) RETURN NUMBER IS BEGIN RAISE_APPLICATION_ERROR(-20001, 'failed'); END;")
        }
        assertEquals(20001, assertFailsWith<SQLException> { OracleStoredFunctions.nullsEqual(connection, g) }.errorCode)
    }

    @Test
    fun `sessions that make the function at once, while others call it, all succeed`() {
        // #270: two pools first ensuring a graph whose function is missing both run CREATE OR REPLACE FUNCTION.
        OracleGraph(graph).ensure(manager)
        val f = OracleGraph(graph).nullsEqual
        val ensuring = OracleGraph(graph).ensuring
        // The sessions are opened once, before the rounds: a round's worth of new connections each time, 90 in a few
        // seconds, is more than CI's Oracle's listener hands out (ORA-12516), and has nothing to do with the race.
        // Reused sessions are what a pool hands out, and after the first round each caller holds a cursor on the function
        // dropped since, so the rounds after it are the harder case, not an easier one.
        val connections = mutableListOf<java.sql.Connection>()
        try {
            // Opened inside the try, so the ones made before one that is refused are still closed.
            repeat(6) {
                connections += DriverManager.getConnection(OracleTestContainer.getJdbcUrl(), OracleTestContainer.getConnectionUsername(), OracleTestContainer.getConnectionPassword())
            }
            repeat(15) {
                OracleTestDatabase.drop("FUNCTION $f")
                val start = CountDownLatch(1)
                val errors = ConcurrentLinkedQueue<Throwable>()
                val threads = connections.mapIndexed { i, connection ->
                    thread {
                        try {
                            start.await()
                            if (i % 2 == 0) {
                                connection.createStatement().use { it.execute(ensuring) }
                            } else repeat(20) {
                                try {
                                    connection.createStatement().use { s -> s.executeQuery("SELECT $f(JSON('[1, null]'), JSON('[2, null]')) FROM DUAL").use { r -> r.next() } }
                                } catch (e: SQLException) {
                                    if (e.errorCode !in setOf(904, 6575)) throw e
                                }
                            }
                        } catch (e: Throwable) {
                            errors += e
                        }
                    }
                }
                start.countDown()
                threads.forEach(Thread::join)
                assertTrue(errors.isEmpty(), errors.joinToString())
                assertEquals(listOf("0"), manager.query(QuerySpecification.withStatement(sqlStatement("SELECT TO_CHAR($f(JSON('[1, null]'), JSON('[2, null]'))) AS r FROM DUAL"))))
            }
        } finally {
            connections.forEach { runCatching { it.close() } }
        }
    }

    @Test
    fun `the store's identity is minted on a graph nothing has made`() {
        val identity = StoreIdentityResolver(manager).resolve()
        assertEquals(identity.id, StoreIdentityResolver(manager).resolve().id)
    }
}
