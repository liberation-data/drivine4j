package org.drivine.migration

import org.drivine.DrivineException
import org.drivine.connection.DatabaseType
import org.drivine.connection.JdbcConnectionProvider
import org.drivine.manager.NonTransactionalPersistenceManager
import org.drivine.mapper.SubtypeRegistry
import org.drivine.migration.MigrationReport.Status
import org.drivine.oracle.OracleTestDatabase
import org.drivine.oracle.OracleTests
import org.drivine.postgres.PostgresTestDatabase
import org.drivine.postgres.PostgresTests
import org.drivine.query.CypherStatement
import org.drivine.query.QuerySpecification
import org.drivine.test.OracleTestContainer
import org.drivine.test.PostgresTestContainer
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.mockito.Mockito
import org.springframework.jdbc.datasource.ConnectionHolder
import org.springframework.jdbc.datasource.TransactionAwareDataSourceProxy
import org.springframework.transaction.support.TransactionSynchronizationManager
import java.io.File
import java.nio.file.Path
import java.sql.Connection
import java.sql.DriverManager
import java.util.concurrent.TimeUnit
import javax.sql.DataSource
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * A store layout repair ([StoreLayoutRepair]) on each SQL store, of a graph migrated to layout 2 that drivine4j 0.7.0, the
 * last release of layout 1, writes to after (drivine-cypher-spec#623): R5, end to end, a query that passes over what 0.7.0
 * wrote until one repair puts it right, and a second that changes nothing; R4, the rows a repair reads are exactly those
 * it changes, on the store's own predicate; a row the application writes between a repair's read and its write left as
 * it is; and a graph of layout 1, refused.
 */
abstract class StoreLayoutRepairStoreTest(private val type: DatabaseType) {

    /** The store a graph [graph] is kept in, as 0.7.0's fixture is given it after its store's name. */
    protected abstract fun fixtureArguments(graph: String): List<String>

    protected abstract fun provider(graph: String): JdbcConnectionProvider

    /** A plain connection to the store, as an application's own, which neither Drivine nor its layout knows of. */
    protected abstract fun connection(graph: String): Connection

    /** A statement that adds `note: 1` to the node named [name] of [graph]. */
    protected abstract fun note(graph: String, name: String): String

    /** A statement that adds a node labelled `P` of the JSON text `?` to [graph]. */
    protected abstract fun insert(graph: String): String

    private val declarations = listOf(
        Declaration("Person", "born", Kind.DATE),
        Declaration("KNOWS", "since", Kind.DATE),
        Declaration("Event", "at", Kind.DATE_TIME),
        Declaration("Person", "height", Kind.FLOAT),
    )

    protected fun graph(name: String) = "rep_${name}_${System.nanoTime().toString().takeLast(8)}"

    private fun execute(graph: String, statement: String) = connection(graph).use { c -> c.autoCommit = true; c.createStatement().use { it.executeUpdate(statement) } }

    /** Runs 0.7.0 on [graph]: with no [statements], it writes its graph in layout 1; given some, it runs those alone. */
    private fun run070(graph: String, vararg statements: String): String {
        val lib = File(checkNotNull(System.getProperty("drivine.migration.fixture070")))
        val java = File(System.getProperty("java.home"), "bin/java").path
        val output = File.createTempFile("fixture070-", ".log").apply { deleteOnExit() }
        val process = ProcessBuilder(listOf(java, "-cp", "${lib.path}/*", "FixtureKt", type.name.lowercase()) + fixtureArguments(graph) + statements)
            .redirectErrorStream(true).redirectOutput(output).start()
        check(process.waitFor(5, TimeUnit.MINUTES)) { "0.7.0 didn't end in 5 minutes: ${output.readText()}" }
        val text = output.readText()
        check(process.exitValue() == 0 && "refused:" !in text) { "0.7.0 failed: $text" }
        return text
    }

    /** A graph 0.7.0 wrote, migrated to layout 2: the Event whose moment collides in layout 2 taken away first. */
    private fun migrated(name: String): String {
        val graph = graph(name)
        run070(graph)
        execute(graph, "DELETE FROM ${graph}_node WHERE nid = (SELECT MAX(nid) FROM ${graph}_node)")
        val report = StoreLayoutMigration(provider(graph)).migrate(declarations)
        assertEquals(Status.MIGRATED, report.status, report.message)
        return graph
    }

    private fun one(graph: String, cypher: String): Any? =
        NonTransactionalPersistenceManager(provider(graph), graph, type, SubtypeRegistry()).query(QuerySpecification.withStatement(CypherStatement(cypher))).singleOrNull()

    private fun bornBefore1850(graph: String) = one(graph, "MATCH (p:Person) WHERE p.born < date('1850-01-01') RETURN collect(p.name)") as List<*>

    private fun MigrationReport.read() = tables.values.sumOf { it.rows }
    private fun MigrationReport.changed() = tables.values.sumOf { it.changed }

    @Test
    fun `what 0_7_0 writes after the migration is passed over until a repair re-encodes it, and a second repair changes nothing`() {
        val graph = migrated("late")
        val clean = StoreLayoutRepair(provider(graph)).repair(declarations)
        assertEquals(Status.REPAIRED, clean.status, clean.message)
        assertEquals(0L, clean.read(), "a graph layout 2 wrote alone holds no row to read: ${clean.tables}")

        run070(
            graph,
            "CREATE (:Person {name: 'Late', born: date('1800-01-01'), height: 3.0, `\$x`: 1})",
            "MATCH (:Person {name: 'Bob'})-[k:KNOWS]->() SET k.since = date('2021-01-01')",
        )
        assertTrue("Late" !in bornBefore1850(graph), "before a repair, the date 0.7.0 wrote as text is passed over")

        val dry = StoreLayoutRepair(provider(graph)).repair(declarations, dryRun = true)
        assertEquals(Status.DRY_RUN, dry.status, dry.message)
        assertEquals(2L, dry.changed(), dry.message)
        assertTrue("Late" !in bornBefore1850(graph), "a dry run writes nothing")

        val repaired = StoreLayoutRepair(provider(graph)).repair(declarations, batchSize = 1)
        assertEquals(Status.REPAIRED, repaired.status, repaired.message)
        assertEquals(mapOf("nodes" to 1L, "edges" to 1L), repaired.tables.mapValues { it.value.changed }, repaired.message)
        assertEquals(repaired.changed(), repaired.read(), "the rows read are exactly those changed: ${repaired.tables}")
        assertTrue("Late" in bornBefore1850(graph), "after a repair, it is found: ${bornBefore1850(graph)}")
        assertEquals(1L, one(graph, "MATCH ()-[k:KNOWS]->() WHERE k.since = date('2021-01-01') RETURN count(k)"))
        assertEquals(1L, one(graph, "MATCH (p:Person {name: 'Late'}) RETURN p.`\$x`"))
        assertEquals(3.0, one(graph, "MATCH (p:Person {name: 'Late'}) RETURN p.height"))

        val again = StoreLayoutRepair(provider(graph)).repair(declarations)
        assertEquals(Status.REPAIRED, again.status, again.message)
        assertEquals(0L, again.read(), "a repaired graph holds no row to read: ${again.tables}")
    }

    @Test
    fun `a row the application writes between a repair's read and its write is left as it is, for the next repair`() {
        val graph = migrated("cas")
        run070(graph, "CREATE (:Person {name: 'Late', born: date('1800-01-01')})")
        val report = StoreLayoutRepair(provider(graph)).repair(declarations, 1000, false) { execute(graph, note(graph, "Late")) }
        assertEquals(Status.REPAIRED, report.status, report.message)
        assertEquals(1L, one(graph, "MATCH (p:Person {name: 'Late'}) RETURN p.note"), "the application's write is kept")
        assertTrue("Late" !in bornBefore1850(graph), "and the row it wrote is not repaired")

        val next = StoreLayoutRepair(provider(graph)).repair(declarations)
        assertEquals(1L, next.changed(), next.message)
        assertEquals(1L, one(graph, "MATCH (p:Person {name: 'Late'}) WHERE p.born < date('1850-01-01') RETURN p.note"))
    }

    @Test
    fun `a key $t at any depth is read and escaped where its object is no tag, and a tag is never read`() {
        val graph = graph("tkey")
        provider(graph).connect().release()
        val d = "$"
        val tags = listOf(
            """{"b":{"${d}t":"date","v":"2024-01-01","s":"k"}}""",
            """{"d":[{"${d}t":"date","v":"2024-01-01","s":"k"},{"${d}t":"datetime","v":"2024-01-01T00:00:00Z","s":"k"}]}""",
            """{"m":{"${d}${d}t":1}}""",
            """{"x":1,"m":{"v":"2024-01-01","s":"k","${d}t":"date"}}""",
        )
        val keys = listOf(
            """{"m":{"${d}t":"foo"}}""",
            """{"m":{"${d}t":"date"}}""",
            """{"m":[{"${d}t":"date","v":1}]}""",
            """{"m":{"a":{"${d}t":"nope","v":"x"}}}""",
            """{"m":{"${d}t":["date"],"v":"x"}}""",
        )
        connection(graph).use { c ->
            c.autoCommit = true
            (tags + keys).forEach { props -> c.prepareStatement(insert(graph)).use { it.setString(1, props); it.executeUpdate() } }
        }
        // Rows written past Drivine carry no stamp: a connection stamps them, as the repair's refusal says.
        provider(graph).connect().release()
        val report = StoreLayoutRepair(provider(graph)).repair(emptyList())
        assertEquals(Status.REPAIRED, report.status, report.message)
        assertEquals(keys.size.toLong(), report.tables.getValue("nodes").rows, "only the rows of a key \$t that is no tag are read: ${report.tables}")
        assertEquals(keys.size.toLong(), report.tables.getValue("nodes").changed, report.message)
        assertEquals(0L, StoreLayoutRepair(provider(graph)).repair(emptyList()).read(), "and once escaped, none is")
    }

    @Test
    fun `a graph of layout 1 is refused, to be migrated, and nothing is written`() {
        val graph = graph("one")
        run070(graph)
        val report = StoreLayoutRepair(provider(graph)).repair(declarations)
        assertEquals(Status.REFUSED, report.status, report.message)
        assertTrue("migrate it to layout 2" in report.message.orEmpty(), report.message)
        assertEquals(Status.DRY_RUN, StoreLayoutMigration(provider(graph)).migrate(declarations, dryRun = true).status, "still a graph of layout 1")
    }
}

@PostgresTests
class StoreLayoutRepairPostgresTest : StoreLayoutRepairStoreTest(DatabaseType.POSTGRES) {
    private val dataSource: DataSource get() = PostgresTestDatabase.provider.nativeDriver
    override fun fixtureArguments(graph: String) =
        listOf(PostgresTestContainer.getJdbcUrl(), PostgresTestContainer.getConnectionUsername(), PostgresTestContainer.getConnectionPassword(), graph)
    override fun provider(graph: String) = JdbcConnectionProvider(graph, DatabaseType.POSTGRES, dataSource, graphName = graph)
    override fun connection(graph: String): Connection = dataSource.connection
    override fun note(graph: String, name: String) = "UPDATE ${graph}_node SET props = props || '{\"note\": 1}' WHERE props->>'name' = '$name'"
    override fun insert(graph: String) = "INSERT INTO ${graph}_node (labels, props) VALUES ('[\"P\"]'::jsonb, CAST(? AS jsonb))"
}

@OracleTests
class StoreLayoutRepairOracleTest : StoreLayoutRepairStoreTest(DatabaseType.ORACLE) {
    private val dataSource: DataSource get() = OracleTestDatabase.provider.nativeDriver
    override fun fixtureArguments(graph: String) =
        listOf(OracleTestContainer.getJdbcUrl(), OracleTestContainer.getConnectionUsername(), OracleTestContainer.getConnectionPassword(), graph)
    override fun provider(graph: String) = JdbcConnectionProvider(graph, DatabaseType.ORACLE, dataSource, graphName = graph)
    override fun connection(graph: String): Connection = dataSource.connection
    override fun note(graph: String, name: String) =
        "UPDATE ${graph}_node n SET n.props = JSON_TRANSFORM(n.props, SET '\$.note' = 1) WHERE JSON_VALUE(n.props, '\$.name') = '$name'"
    override fun insert(graph: String) = "INSERT INTO ${graph}_node (labels, props) VALUES (JSON('[\"P\"]'), JSON(?))"
}

class StoreLayoutRepairSqliteTest : StoreLayoutRepairStoreTest(DatabaseType.SQLITE) {
    @TempDir
    lateinit var directory: Path

    private fun path(graph: String) = directory.resolve("$graph.sqlite").toString()
    override fun fixtureArguments(graph: String) = listOf(path(graph), graph)
    override fun provider(graph: String) = JdbcConnectionProvider.sqlite(graph, path(graph), graphName = graph)
    override fun connection(graph: String): Connection = DriverManager.getConnection("jdbc:sqlite:${path(graph)}")
    override fun note(graph: String, name: String) =
        "UPDATE ${graph}_node SET props = json_set(props, '\$.note', 1) WHERE json_extract(props, '\$.name') = '$name'"
    override fun insert(graph: String) = "INSERT INTO ${graph}_node (labels, props) VALUES ('[\"P\"]', json(?))"

    @Test
    fun `a request the module refuses, and a store that keeps no graph, are refused before any connection`() {
        val provider = provider(graph("bad"))
        assertFailsWith<IllegalArgumentException> { StoreLayoutRepair(provider).repair(emptyList(), batchSize = 0) }
        assertFailsWith<IllegalArgumentException> {
            StoreLayoutRepair(provider).repair(listOf(Declaration("Person", "born", Kind.DATE), Declaration("Person", "born", Kind.DATE_TIME)))
        }
        assertFailsWith<IllegalArgumentException> { StoreLayoutRepair(provider).repair(listOf(Declaration("DrivineStore", "at", Kind.DATE_TIME))) }
        provider.end()
        val neo4j = JdbcConnectionProvider("neo4j", DatabaseType.NEO4J, Mockito.mock(DataSource::class.java))
        assertFailsWith<DrivineException> { StoreLayoutRepair(neo4j) }
    }

    @Test
    fun `a repair is refused on a connection of the application's transaction, which would hold its writes`() {
        val graph = graph("tx")
        val held = DriverManager.getConnection("jdbc:sqlite:${path(graph)}").apply { autoCommit = false }
        val source = Mockito.mock(DataSource::class.java)
        val provider = JdbcConnectionProvider(graph, DatabaseType.SQLITE, TransactionAwareDataSourceProxy(source), graphName = graph)
        TransactionSynchronizationManager.initSynchronization()
        TransactionSynchronizationManager.setActualTransactionActive(true)
        TransactionSynchronizationManager.bindResource(source, ConnectionHolder(held))
        try {
            val refused = assertFailsWith<DrivineException> { StoreLayoutRepair(provider).repair(emptyList()) }
            assertTrue(refused.message.orEmpty().contains("store layout repair") && refused.message.orEmpty().contains("outside a transaction"), refused.message)
        } finally {
            TransactionSynchronizationManager.unbindResource(source)
            TransactionSynchronizationManager.setActualTransactionActive(false)
            TransactionSynchronizationManager.clearSynchronization()
            held.rollback()
            held.close()
        }
    }
}
