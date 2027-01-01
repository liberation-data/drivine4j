package org.drivine.connection

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import org.drivine.DrivineException
import org.drivine.backend.oracle.OracleGraph
import org.drivine.backend.oracle.OracleSchemaGrammar
import org.drivine.backend.postgres.PostgresGraph
import org.drivine.backend.postgres.PostgresSchemaGrammar
import org.drivine.backend.sqlite.SqliteGraph
import org.drivine.query.QuerySpecification
import org.drivine.query.cypherStatement
import org.drivine.query.sqlStatement
import org.drivine.schema.SchemaVersionStore
import org.drivine.schema.UnsupportedSchemaGrammar
import org.junit.jupiter.api.Test
import org.mockito.Mockito
import org.mockito.Mockito.never
import org.mockito.Mockito.times
import org.mockito.Mockito.verify
import org.mockito.Mockito.`when`
import org.slf4j.LoggerFactory
import org.springframework.core.Ordered
import org.springframework.jdbc.datasource.ConnectionHolder
import org.springframework.jdbc.datasource.TransactionAwareDataSourceProxy
import org.springframework.transaction.UnexpectedRollbackException
import org.springframework.transaction.support.TransactionSynchronization
import org.springframework.transaction.support.TransactionSynchronizationManager
import java.io.PrintWriter
import java.sql.DatabaseMetaData
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.sql.ResultSetMetaData
import java.sql.SQLException
import java.sql.Types
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.logging.Logger
import javax.sql.DataSource
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** What a [JdbcConnectionProvider] says of itself and does with its data source, and what the builder asks before it makes one for Oracle. */
class JdbcConnectionProviderTest {

    /** A data source that can be closed, as a pool can, and says whether it was. */
    private class ClosableDataSource(private val connection: java.sql.Connection) : DataSource, AutoCloseable {
        var closed = false
        override fun close() {
            closed = true
        }

        override fun getConnection(): java.sql.Connection = connection
        override fun getConnection(username: String?, password: String?): java.sql.Connection = connection
        override fun getLogWriter(): PrintWriter? = null
        override fun setLogWriter(out: PrintWriter?) = Unit
        override fun setLoginTimeout(seconds: Int) = Unit
        override fun getLoginTimeout(): Int = 0
        override fun getParentLogger(): Logger = Logger.getGlobal()
        override fun <T : Any?> unwrap(iface: Class<T>?): T = throw SQLException("not a wrapper")
        override fun isWrapperFor(iface: Class<*>?): Boolean = false
    }

    private val statement = Mockito.mock(java.sql.Statement::class.java)
    private val jdbc = Mockito.mock(java.sql.Connection::class.java).also { `when`(it.createStatement()).thenReturn(statement) }
    private val dataSource = Mockito.mock(DataSource::class.java).also { `when`(it.connection).thenReturn(jdbc) }

    // ----- The provider -----

    @Test
    fun `a session of the application's Oracle data source is set to make no adaptive plan, once`() {
        val provider = JdbcConnectionProvider("default", DatabaseType.ORACLE, dataSource)

        provider.connect()
        provider.connect()

        // The data source hands out the same session twice, as a pool does: it is set the first time only, to make no
        // adaptive plan and to compare text by its code points (drivine-cypher-spec#372), each statement in turn.
        assertEquals(2, JdbcConnectionProvider.ORACLE_SESSION.size)
        for (set in JdbcConnectionProvider.ORACLE_SESSION) verify(statement, times(1)).execute(set)
        verify(statement, times(1)).close()
    }

    @Test
    fun `a session of the application's Oracle data source that cannot be set is closed, and not given out`() {
        val refused = SQLException("ORA-02248: invalid option for ALTER SESSION")
        `when`(statement.execute(JdbcConnectionProvider.NO_ADAPTIVE_PLANS)).thenThrow(refused)

        assertSame(refused, assertFailsWith<SQLException> { JdbcConnectionProvider("default", DatabaseType.ORACLE, dataSource).connect() })
        verify(jdbc).close()
    }

    @Test
    fun `a session of the application's Oracle data source that cannot be set to compare text by its code points is closed, not given out, and set again on the next connect`() {
        val refused = SQLException("ORA-12705: Cannot access NLS data files or invalid environment specified")
        `when`(statement.execute(JdbcConnectionProvider.ORACLE_SESSION.last())).thenThrow(refused).thenReturn(false)
        val provider = JdbcConnectionProvider("default", DatabaseType.ORACLE, dataSource)

        assertSame(refused, assertFailsWith<SQLException> { provider.connect() })
        verify(jdbc).close()
        provider.connect()

        // Not taken for set after its first statement alone: both run again on the next connect.
        verify(statement, times(2)).execute(JdbcConnectionProvider.NO_ADAPTIVE_PLANS)
        verify(statement, times(2)).execute(JdbcConnectionProvider.ORACLE_SESSION.last())
    }

    @Test
    fun `a session of a pool the provider made, or of another store, is not set again on connect`() {
        JdbcConnectionProvider("default", DatabaseType.ORACLE, dataSource, ownsDataSource = true).connect()
        JdbcConnectionProvider("default", DatabaseType.POSTGRES, dataSource, ownsDataSource = true).connect()
        JdbcConnectionProvider("default", DatabaseType.SQLITE, dataSource).connect()

        verify(jdbc, never()).createStatement()
    }

    @Test
    fun `a session of the application's Postgres data source is set to a high JIT threshold, once`() {
        val provider = JdbcConnectionProvider("default", DatabaseType.POSTGRES, dataSource)

        provider.connect()
        provider.connect()

        // drivine-cypher-spec#697: the data source's own connections were opened without Drivine's startup options, so the
        // threshold is set as Drivine first takes each session, and reaches the plans made after.
        assertEquals(listOf("SET jit_above_cost = -1"), JdbcConnectionProvider.POSTGRES_SESSION)
        verify(statement, times(1)).execute("SET jit_above_cost = -1")
        verify(statement, times(1)).close()
    }

    @Test
    fun `a session of the application's Postgres data source is left as it is when the application asks for that`() {
        JdbcConnectionProvider("default", DatabaseType.POSTGRES, dataSource, setsJitThreshold = false).connect()

        verify(jdbc, never()).createStatement()
    }

    @Test
    fun `a session of the application's Postgres data source that cannot be set is closed, and not given out`() {
        val refused = SQLException("ERROR: unrecognized configuration parameter", "42704")
        `when`(statement.execute(JdbcConnectionProvider.POSTGRES_SESSION.single())).thenThrow(refused)

        assertSame(refused, assertFailsWith<SQLException> { JdbcConnectionProvider("default", DatabaseType.POSTGRES, dataSource).connect() })
        verify(jdbc).close()
    }

    @Test
    fun `a session of the application's Postgres data source set inside a transaction it leaves open is set again on the next connect`() {
        // A distributed (JTA) transaction's: Postgres undoes a SET where the transaction it ran in rolls back, so the
        // session is not taken for set until the SET is committed.
        `when`(jdbc.autoCommit).thenReturn(false)
        Mockito.doThrow(SQLException("Cannot set autocommit during a global transaction")).`when`(jdbc).autoCommit = true
        val provider = JdbcConnectionProvider("default", DatabaseType.POSTGRES, dataSource)

        // As connect() hands out a session once the graph's tables are made, which this transaction would hold.
        provider.connectUnjudged()
        provider.connectUnjudged()

        verify(statement, times(2)).execute(JdbcConnectionProvider.POSTGRES_SESSION.single())
    }

    @Test
    fun `a session of the application's Postgres data source already committing each statement is set once, its SET committed as it ran`() {
        val session = moded(committing = true)
        val source = Mockito.mock(DataSource::class.java).also { `when`(it.connection).thenReturn(session) }
        val provider = JdbcConnectionProvider("default", DatabaseType.POSTGRES, source, graphName = "my-graph")

        provider.connect().release()
        provider.connect().release()

        verify(session, times(1)).createStatement()
        verify(session, never()).autoCommit = Mockito.anyBoolean()
    }

    @Test
    fun `a Spring transaction's Postgres session is set again on each connect, as the transaction's rollback undoes the SET`() {
        val held = moded(committing = false)
        val source = Mockito.mock(DataSource::class.java)
        val provider = JdbcConnectionProvider("default", DatabaseType.POSTGRES, TransactionAwareDataSourceProxy(source), graphName = "my-graph")

        TransactionSynchronizationManager.initSynchronization()
        TransactionSynchronizationManager.setActualTransactionActive(true)
        TransactionSynchronizationManager.bindResource(source, ConnectionHolder(held))
        try {
            provider.connect().release()
            provider.connect().release()
        } finally {
            TransactionSynchronizationManager.unbindResource(source)
            TransactionSynchronizationManager.setActualTransactionActive(false)
            TransactionSynchronizationManager.clearSynchronization()
        }

        verify(held, times(2)).createStatement()
        verify(held, never()).autoCommit = Mockito.anyBoolean()
    }

    @Test
    fun `a session of the application's Oracle data source is left as it is when the application asks for that`() {
        JdbcConnectionProvider("default", DatabaseType.ORACLE, dataSource, setsNoAdaptivePlans = false).connect()

        verify(jdbc, never()).createStatement()
    }

    @Test
    fun `a session of the application's Oracle data source is set when the application asks for that, as by default`() {
        JdbcConnectionProvider("default", DatabaseType.ORACLE, dataSource, setsNoAdaptivePlans = true).connect()

        verify(statement, times(1)).execute(JdbcConnectionProvider.NO_ADAPTIVE_PLANS)
    }

    @Test
    fun `a session a pool hands out under a new handle is known by the driver's connection behind it, and set once`() {
        val handles = List(2) { Mockito.mock(java.sql.Connection::class.java) }
        handles.forEach {
            `when`(it.unwrap(java.sql.Connection::class.java)).thenReturn(jdbc)
            `when`(it.createStatement()).thenReturn(statement)
        }
        val pool = Mockito.mock(DataSource::class.java)
        `when`(pool.connection).thenReturn(handles[0], handles[1])
        val provider = JdbcConnectionProvider("default", DatabaseType.ORACLE, pool)

        provider.connect()
        provider.connect()

        verify(statement, times(1)).execute(JdbcConnectionProvider.NO_ADAPTIVE_PLANS)
    }

    @Test
    fun `a session that could not be set, handed out again by the application's pool, is set on the next connect`() {
        `when`(statement.execute(JdbcConnectionProvider.NO_ADAPTIVE_PLANS)).thenThrow(SQLException("ORA-03113")).thenReturn(false)
        val provider = JdbcConnectionProvider("default", DatabaseType.ORACLE, dataSource)

        assertFailsWith<SQLException> { provider.connect() }
        provider.connect()
        provider.connect()

        verify(statement, times(2)).execute(JdbcConnectionProvider.NO_ADAPTIVE_PLANS)
    }

    @Test
    fun `a session of the application's HikariCP pool that already runs the statement as it opens one is not set again`() {
        val pool = object : com.zaxxer.hikari.HikariDataSource() {
            override fun getConnection(): java.sql.Connection = jdbc
        }.apply { connectionInitSql = JdbcConnectionProvider.ORACLE_SESSION_INIT }

        JdbcConnectionProvider("default", DatabaseType.ORACLE, pool).connect()

        verify(jdbc, never()).createStatement()
    }

    @Test
    fun `a session of the application's HikariCP pool that only makes no adaptive plan as it opens one is set to compare text by its code points`() {
        val pool = object : com.zaxxer.hikari.HikariDataSource() {
            override fun getConnection(): java.sql.Connection = jdbc
        }.apply { connectionInitSql = JdbcConnectionProvider.NO_ADAPTIVE_PLANS }

        JdbcConnectionProvider("default", DatabaseType.ORACLE, pool).connect()

        verify(statement, times(1)).execute("ALTER SESSION SET NLS_COMP = BINARY NLS_SORT = BINARY")
    }

    @Test
    fun `the block a pool runs as it opens a session runs each statement of the session in turn`() {
        assertEquals(
            "BEGIN EXECUTE IMMEDIATE 'ALTER SESSION SET OPTIMIZER_ADAPTIVE_PLANS = FALSE'; " +
                "EXECUTE IMMEDIATE 'ALTER SESSION SET NLS_COMP = BINARY NLS_SORT = BINARY'; END;",
            JdbcConnectionProvider.ORACLE_SESSION_INIT,
        )
    }

    @Test
    fun `the thin-driver URL of an Oracle service names the host, the port and the service`() {
        assertEquals("jdbc:oracle:thin:@//db.example.com:1521/FREEPDB1", JdbcConnectionProvider.oracleUrl("db.example.com", 1521, "FREEPDB1"))
        assertEquals("jdbc:oracle:thin:@//localhost:11521/orcl", JdbcConnectionProvider.oracleUrl("localhost", 11521, "orcl"))
    }

    @Test
    fun `a provider for Oracle manages a schema with Oracle's grammar, over the graph it names or the default one`() {
        val named = JdbcConnectionProvider("default", DatabaseType.ORACLE, dataSource, graphName = "ledger")
        val defaulted = JdbcConnectionProvider("default", DatabaseType.ORACLE, dataSource)

        assertIs<OracleSchemaGrammar>(named.schemaGrammar)
        assertTrue(named.supportsSchemaManagement)
        assertEquals("ledger", named.graphName)
        assertEquals("drivine", defaulted.graphName)
        // The grammar writes for the graph the provider names: its statements make that graph first.
        assertContains(named.schemaGrammar.versionMarker(SchemaVersionStore.LABEL, SchemaVersionStore.SCOPE_PROPERTY).prepare.orEmpty(), "graph_name = 'LEDGER'")
        assertContains(defaulted.schemaGrammar.versionMarker(SchemaVersionStore.LABEL, SchemaVersionStore.SCOPE_PROPERTY).prepare.orEmpty(), "graph_name = 'DRIVINE'")
        assertSame(named.schemaGrammar, named.schemaGrammar)
    }

    @Test
    fun `a provider for Postgres manages the schema of the graph it names`() {
        val postgres = JdbcConnectionProvider("default", DatabaseType.POSTGRES, dataSource, graphName = "g")

        assertIs<PostgresSchemaGrammar>(postgres.schemaGrammar)
        assertTrue(postgres.supportsSchemaManagement)
    }

    @Test
    fun `a provider whose graph name cannot name tables manages no schema, says why, and gives no grammar`() {
        listOf(DatabaseType.ORACLE to "Oracle", DatabaseType.POSTGRES to "Postgres", DatabaseType.SQLITE to "SQLite").forEach { (type, engine) ->
            val provider = JdbcConnectionProvider("default", type, dataSource, graphName = "my-graph")

            val refusal = provider.schemaRefusal
            assertTrue(refusal.orEmpty().startsWith("'my-graph' cannot name a graph on $engine: it names tables"), refusal)
            assertFalse(provider.supportsSchemaManagement)
            assertEquals(refusal, assertFailsWith<IllegalArgumentException> { provider.schemaGrammar }.message)
        }
        assertNull(JdbcConnectionProvider("default", DatabaseType.POSTGRES, dataSource, graphName = "g").schemaRefusal)
        assertNull(JdbcConnectionProvider("default", DatabaseType.NEO4J, dataSource, graphName = "my-graph").schemaRefusal)
    }

    @Test
    fun `a provider for a store that keeps no graph over JDBC has none to manage a schema for`() {
        val other = JdbcConnectionProvider("default", DatabaseType.NEO4J, dataSource)

        assertIs<UnsupportedSchemaGrammar>(other.schemaGrammar)
        assertFalse(other.supportsSchemaManagement)
    }

    @Test
    fun `a graph name Oracle cannot take is refused when the grammar is first asked for, and names the graph`() {
        val provider = JdbcConnectionProvider("default", DatabaseType.ORACLE, dataSource, graphName = "my-graph")

        val refused = assertFailsWith<IllegalArgumentException> { provider.schemaGrammar }
        assertContains(refused.message.orEmpty(), "'my-graph' cannot name a graph on Oracle")
    }

    @Test
    fun `each connection is a new one from the data source, which is the provider's native driver`() {
        // Connections whose statements run: tables that fail to be made would be tried again on the next connection.
        val source = Mockito.mock(DataSource::class.java).also { `when`(it.connection).thenAnswer { recording() } }
        val provider = JdbcConnectionProvider("default", DatabaseType.ORACLE, source)

        val first = provider.connect()
        val second = provider.connect()

        assertIs<JdbcConnection>(first)
        assertNotSame(first, second)
        // And one before them, which the graph's tables are made on.
        verify(source, times(3)).connection
        assertSame(source, provider.nativeDriver)
    }

    // ----- The graph's tables, made before the first connection -----

    /**
     * A connection whose statements run and return nothing, and which records them; an Oracle session it sets is set. The
     * look of the store's catalog for the graph's table of nodes ([looksForTables]), which the store layout's check asks
     * first, finds none: the graph is new, so its layout has nothing to judge and its tables are made.
     */
    private fun recording(): java.sql.Connection = Mockito.mock(java.sql.Connection::class.java).also { connection ->
        `when`(connection.prepareStatement(Mockito.anyString())).thenAnswer { invocation ->
            if (looksForTables(invocation.getArgument(0))) noTables() else Mockito.mock(PreparedStatement::class.java)
        }
        `when`(connection.createStatement()).thenAnswer { Mockito.mock(java.sql.Statement::class.java) }
    }

    /**
     * A [recording] connection whose first statements after the look for the tables ([looksForTables]) fail with
     * [failures], one each, in turn; the look and every statement after them run.
     */
    private fun failingFirst(vararg failures: SQLException): java.sql.Connection = recording().also { connection ->
        val left = ArrayDeque(failures.toList())
        `when`(connection.prepareStatement(Mockito.anyString())).thenAnswer { invocation ->
            val statement: String = invocation.getArgument(0)
            val failure = synchronized(left) { if (looksForTables(statement)) null else left.removeFirstOrNull() }
            when {
                looksForTables(statement) -> noTables()
                failure != null -> throw failure
                else -> Mockito.mock(PreparedStatement::class.java)
            }
        }
    }

    /** Whether [statement] is a graph's look of the store's catalog for its table of nodes: one count, `made`. */
    private fun looksForTables(statement: String) = statement.startsWith("SELECT") && " AS made FROM " in statement

    /** A statement whose one row is a count, `made`, of none. */
    private fun noTables(): PreparedStatement {
        val meta = Mockito.mock(ResultSetMetaData::class.java).also {
            `when`(it.columnCount).thenReturn(1)
            `when`(it.getColumnLabel(1)).thenReturn("made")
            `when`(it.getColumnType(1)).thenReturn(Types.BIGINT)
        }
        val rows = Mockito.mock(ResultSet::class.java).also {
            `when`(it.metaData).thenReturn(meta)
            `when`(it.next()).thenReturn(true, false)
            `when`(it.getObject(1)).thenReturn(0L)
        }
        return Mockito.mock(PreparedStatement::class.java).also {
            `when`(it.execute()).thenReturn(true)
            `when`(it.resultSet).thenReturn(rows)
        }
    }

    /** The statements run on [connection] to make the graph's tables, after the look for them ([looksForTables]), which is asked first. */
    private fun madeOn(connection: java.sql.Connection): List<String> {
        val statements = statementsOn(connection)
        assertTrue(statements.isNotEmpty() && looksForTables(statements.first()), "The store's catalog is looked in first: $statements")
        return statements.drop(1)
    }

    private fun statementsOn(connection: java.sql.Connection): List<String> =
        Mockito.mockingDetails(connection).invocations.filter { it.method.name == "prepareStatement" }.map { it.getArgument(0) }

    @Test
    fun `the graph's tables are made once, on a connection of its own, before the first connection is handed out`() {
        val ensuring = recording()
        val handedOut = recording()
        val source = Mockito.mock(DataSource::class.java).also { `when`(it.connection).thenReturn(ensuring, handedOut) }
        val provider = JdbcConnectionProvider("default", DatabaseType.ORACLE, source, graphName = "ledger")

        repeat(3) { provider.connect().release() }

        // The statement as it is sent: trimmed of the blank its text begins with.
        assertEquals(listOf(OracleGraph("ledger").ensuring.trim()), madeOn(ensuring))
        verify(ensuring).close()
        assertEquals(emptyList(), statementsOn(handedOut))
        verify(source, times(4)).connection
    }

    @Test
    fun `on the application's Oracle data source the session the tables are made on is set to make no adaptive plan and to compare text by its code points first, as is the one handed out`() {
        val ensuringStatement = Mockito.mock(java.sql.Statement::class.java)
        val handedOutStatement = Mockito.mock(java.sql.Statement::class.java)
        val ensuring = recording().also { `when`(it.createStatement()).thenReturn(ensuringStatement) }
        val handedOut = recording().also { `when`(it.createStatement()).thenReturn(handedOutStatement) }
        val source = Mockito.mock(DataSource::class.java).also { `when`(it.connection).thenReturn(ensuring, handedOut) }

        JdbcConnectionProvider("default", DatabaseType.ORACLE, source).connect()

        val order = Mockito.inOrder(ensuringStatement, ensuring)
        for (set in JdbcConnectionProvider.ORACLE_SESSION) order.verify(ensuringStatement).execute(set)
        order.verify(ensuring, Mockito.atLeastOnce()).prepareStatement(Mockito.anyString())
        for (set in JdbcConnectionProvider.ORACLE_SESSION) verify(handedOutStatement, times(1)).execute(set)
    }

    @Test
    fun `a store layout migration's connection makes no tables and judges no layout, its Oracle session set as a connection's is`() {
        val sessionStatement = Mockito.mock(java.sql.Statement::class.java)
        val unjudged = recording().also { `when`(it.createStatement()).thenReturn(sessionStatement) }
        val source = Mockito.mock(DataSource::class.java).also { `when`(it.connection).thenReturn(unjudged) }
        val provider = JdbcConnectionProvider("default", DatabaseType.ORACLE, source, graphName = "ledger")

        provider.connectUnjudged().release()

        // The migration's statements compare text, as the compiler's do, by code points (drivine-cypher-spec#372).
        for (set in JdbcConnectionProvider.ORACLE_SESSION) verify(sessionStatement, times(1)).execute(set)
        assertEquals(emptyList(), statementsOn(unjudged))
        verify(source, times(1)).connection
        assertEquals("ledger", assertIs<OracleGraph>(provider.sqlGraph).name)
        assertNull(JdbcConnectionProvider("neo4j", DatabaseType.NEO4J, dataSource).sqlGraph)
    }

    @Test
    fun `on SQLite the tables are looked for, and made only when they are not all there`() {
        val ensuring = recording()
        val handedOut = recording()
        val source = Mockito.mock(DataSource::class.java).also { `when`(it.connection).thenReturn(ensuring, handedOut) }

        JdbcConnectionProvider("default", DatabaseType.SQLITE, source, graphName = "g").connect()

        val graph = SqliteGraph("g")
        // A store an earlier Drivine made is refused by the look first, then the store layout's check looks in the catalog for
        // the table of nodes, and the store is looked for again as it is made, then the indexes that open it
        // (drivine-cypher-spec#936), which aren't in the ddl.
        val statements = statementsOn(ensuring)
        assertEquals(graph.made, statements[0])
        assertTrue(looksForTables(statements[1]), statements[1])
        assertEquals(listOf(graph.made) + graph.ddl + graph.store.indexesMade + graph.store.openIndexes, statements.drop(2))
        assertContains(graph.made, "'g_node', 'g_edge', 'g_schema', 'g_edge_src', 'g_edge_dst'")
    }

    @Test
    fun `the tables are made for the graph the provider names, on Postgres as on Oracle`() {
        val ensuring = recording()
        val handedOut = recording()
        val source = Mockito.mock(DataSource::class.java).also { `when`(it.connection).thenReturn(ensuring, handedOut) }

        JdbcConnectionProvider("default", DatabaseType.POSTGRES, source, graphName = "tenant_a").connect()

        assertEquals(listOf(PostgresGraph("tenant_a").ensuring.trim()), madeOn(ensuring))
    }

    @Test
    fun `threads that first connect at once make the tables once`() {
        val ensuring = recording()
        val handedOut = recording()
        val source = Mockito.mock(DataSource::class.java).also { `when`(it.connection).thenReturn(ensuring, handedOut) }
        val provider = JdbcConnectionProvider("default", DatabaseType.ORACLE, source)

        val pool = Executors.newFixedThreadPool(8)
        try {
            val start = CountDownLatch(1)
            (1..8).map { pool.submit { start.await(); provider.connect().release() } }.also { start.countDown() }.forEach { it.get(1, TimeUnit.MINUTES) }
        } finally {
            pool.shutdown()
        }

        assertEquals(1, madeOn(ensuring).size)
        verify(source, times(9)).connection
    }

    /** The graph is not taken as made after a failure, so the provider's next connection makes the tables (#450). */
    @Test
    fun `tables that cannot be made are logged, the connection is handed out, and the next connection makes them`() {
        val refusing = Mockito.mock(java.sql.Connection::class.java).also {
            `when`(it.prepareStatement(Mockito.anyString())).thenThrow(SQLException("ORA-04021: timeout occurred while waiting to lock object", "61000", 4021))
            `when`(it.createStatement()).thenAnswer { Mockito.mock(java.sql.Statement::class.java) }
        }
        val ensuring = recording()
        val handedOut = recording()
        val source = Mockito.mock(DataSource::class.java).also { `when`(it.connection).thenReturn(refusing, handedOut, ensuring, handedOut) }
        val provider = JdbcConnectionProvider("default", DatabaseType.ORACLE, source)

        assertIs<JdbcConnection>(provider.connect())
        // A failure that is not another session's is not run again within the connect.
        verify(refusing, times(1)).prepareStatement(Mockito.anyString())
        verify(refusing).close()

        provider.connect()
        provider.connect()

        assertEquals(listOf(OracleGraph(JdbcConnectionProvider.DEFAULT_GRAPH).ensuring.trim()), madeOn(ensuring))
        verify(ensuring).close()
        assertEquals(emptyList(), statementsOn(handedOut))
        verify(source, times(5)).connection
    }

    /**
     * A user that may not make tables, or a store that may not have them made (a read-only database, a hot standby), is
     * refused alike on every connection: the block is not run again on each, and later connects cost a read of a flag.
     */
    @Test
    fun `tables the user may not make, or the store may not have made, are not tried again`() {
        val refusals = listOf(
            DatabaseType.ORACLE to SQLException("ORA-01031: insufficient privileges", "42000", 1031),
            DatabaseType.ORACLE to SQLException("ORA-16000: database or pluggable database open for read-only access", "72000", 16000),
            DatabaseType.POSTGRES to SQLException("ERROR: permission denied for schema public", "42501"),
            DatabaseType.POSTGRES to SQLException("ERROR: cannot execute CREATE TABLE in a read-only transaction", "25006"),
        )
        for ((type, refusal) in refusals) {
            val refusing = recording().also { `when`(it.prepareStatement(Mockito.anyString())).thenThrow(refusal) }
            val handedOut = recording()
            val source = Mockito.mock(DataSource::class.java).also { `when`(it.connection).thenReturn(refusing, handedOut) }
            val provider = JdbcConnectionProvider("default", type, source)

            repeat(3) { provider.connect().release() }

            verify(refusing, times(1)).prepareStatement(Mockito.anyString())
            assertEquals(emptyList(), statementsOn(handedOut), refusal.message)
            verify(source, times(4)).connection
        }
    }

    /** As when the DDL of one pool's first connection and other pools' first writes each wait on the other's lock (#450). */
    @Test
    fun `tables turned away by another session's on Oracle are made again on the same connection, and once made are not made again`() {
        val deadlock = SQLException("ORA-04020: deadlock detected while trying to lock object DRIVINE.DRIVINE_NODE", "61000", 4020)
        val ensuring = failingFirst(deadlock)
        val handedOut = recording()
        val source = Mockito.mock(DataSource::class.java).also { `when`(it.connection).thenReturn(ensuring, handedOut) }
        val provider = JdbcConnectionProvider("default", DatabaseType.ORACLE, source)

        repeat(3) { provider.connect().release() }

        assertEquals(List(2) { OracleGraph(JdbcConnectionProvider.DEFAULT_GRAPH).ensuring.trim() }, madeOn(ensuring))
        verify(ensuring).close()
        verify(source, times(4)).connection
    }

    /**
     * A busy lock (`ORA-00054`) the block has waited out for as long as it allows is run again by no retry around it:
     * neither the object manager's own making of the tables nor a save's. Run again, each would wait as long again.
     */
    @Test
    fun `a first connection whose block found a lock busy is run again by no retry around it`() {
        val busy = SQLException("ORA-00054: resource busy and acquire with NOWAIT specified or timeout expired", "61000", 54)
        val busyAlways = recording().also { `when`(it.prepareStatement(Mockito.anyString())).thenThrow(busy) }
        val source = Mockito.mock(DataSource::class.java).also { `when`(it.connection).thenReturn(busyAlways) }
        val provider = JdbcConnectionProvider("default", DatabaseType.ORACLE, source)

        // The object manager's making: the provider's block once on its first connection, then the object manager's own once.
        val schema = org.drivine.schema.SchemaExecutor(provider)
        assertFailsWith<SQLException> { OracleGraph(JdbcConnectionProvider.DEFAULT_GRAPH).ensure { schema.query(it) } }
        assertEquals(2, statementsOn(busyAlways).size)

        // A save whose backend would run a busy lock again: the provider's block fails within the connect and is logged,
        // so the busy lock never reaches the save's retry; only the save's own statement, on the connection handed out, does.
        val missing = SQLException("ORA-00942: table or view does not exist", "42000", 942)
        val ensuring = recording().also { `when`(it.prepareStatement(Mockito.anyString())).thenThrow(busy) }
        val handedOut = recording().also { `when`(it.prepareStatement(Mockito.anyString())).thenThrow(missing) }
        val saving = Mockito.mock(DataSource::class.java).also { `when`(it.connection).thenReturn(ensuring, handedOut) }
        val pm = org.drivine.manager.NonTransactionalPersistenceManager(
            JdbcConnectionProvider("default", DatabaseType.ORACLE, saving), "default", DatabaseType.ORACLE, org.drivine.mapper.SubtypeRegistry(),
        )
        val backend = Mockito.mock(org.drivine.backend.GraphBackend::class.java).also {
            `when`(it.contended(Mockito.any() ?: busy)).thenAnswer { call -> (call.getArgument<Throwable>(0) as? SQLException)?.errorCode in setOf(54, 60) }
        }
        assertFails {
            org.drivine.manager.SaveExecutor(pm, backend).whenNotContended { pm.query(QuerySpecification.withStatement(sqlStatement("SELECT 1 FROM drivine_node"))) }
        }
        assertEquals(1, statementsOn(ensuring).size)
    }

    /**
     * An object manager makes the tables itself, through a retry of its own, on connections the provider makes them for
     * first (see [OracleGraph.ensured]): where every block deadlocks, the provider's runs once within each of the object
     * manager's attempts, and the attempts don't multiply.
     */
    @Test
    fun `a first connection asked for within a retry of making the tables runs its block once per attempt`() {
        val deadlocked = recording().also {
            `when`(it.prepareStatement(Mockito.anyString()))
                .thenThrow(SQLException("ORA-04020: deadlock detected while trying to lock object DRIVINE.DRIVINE_NODE", "61000", 4020))
        }
        val source = Mockito.mock(DataSource::class.java).also { `when`(it.connection).thenReturn(deadlocked) }
        val provider = JdbcConnectionProvider("default", DatabaseType.ORACLE, source)
        val schema = org.drivine.schema.SchemaExecutor(provider)

        val thrown = assertFailsWith<SQLException> { OracleGraph(JdbcConnectionProvider.DEFAULT_GRAPH).ensure { schema.query(it) } }

        assertEquals(4020, thrown.errorCode)
        // Each attempt: the provider's block on its first connection, once, then the object manager's own.
        assertEquals(2 * org.drivine.backend.sql.DdlContention.ATTEMPTS, statementsOn(deadlocked).size)
        assertTrue(org.drivine.backend.sql.DdlContention.gaveUp(thrown))
    }

    @Test
    fun `tables turned away by a deadlock on Postgres are made again on the same connection`() {
        val deadlock = SQLException("ERROR: deadlock detected", "40P01")
        val ensuring = failingFirst(deadlock)
        val handedOut = recording()
        val source = Mockito.mock(DataSource::class.java).also { `when`(it.connection).thenReturn(ensuring, handedOut) }
        val provider = JdbcConnectionProvider("default", DatabaseType.POSTGRES, source, graphName = "tenant_a")

        repeat(2) { provider.connect().release() }

        assertEquals(List(2) { PostgresGraph("tenant_a").ensuring.trim() }, madeOn(ensuring))
        verify(source, times(3)).connection
    }

    /**
     * Threads that wait while the first makes the tables are each handed a connection whether it failed or not, and after
     * a failure the first of them makes the tables: the graph is never taken as made after a failure (#450).
     */
    @Test
    fun `threads waiting on a first connection whose tables failed are handed out, and the first of them makes the tables`() {
        val shared = failingFirst(SQLException("ORA-04021: timeout occurred while waiting to lock object", "61000", 4021))
        val source = Mockito.mock(DataSource::class.java).also { `when`(it.connection).thenReturn(shared) }
        val provider = JdbcConnectionProvider("default", DatabaseType.ORACLE, source)

        val pool = Executors.newFixedThreadPool(8)
        try {
            val start = CountDownLatch(1)
            (1..8).map { pool.submit { start.await(); provider.connect().release() } }.also { start.countDown() }.forEach { it.get(1, TimeUnit.MINUTES) }
        } finally {
            pool.shutdown()
        }
        provider.connect().release()

        // Once failed, once made, each after a look for the tables; then a flag is read.
        assertEquals(2, statementsOn(shared).count { !looksForTables(it) })
        verify(source, times(11)).connection
    }

    @Test
    fun `a data source that gives no connection for the tables fails the connect, and the next connect makes them`() {
        val refused = SQLException("ORA-12541: no listener")
        val ensuring = recording()
        val handedOut = recording()
        val source = Mockito.mock(DataSource::class.java).also { `when`(it.connection).thenThrow(refused).thenReturn(ensuring, handedOut) }
        val provider = JdbcConnectionProvider("default", DatabaseType.ORACLE, source)

        assertSame(refused, assertFailsWith<SQLException> { provider.connect() })
        provider.connect()

        assertEquals(1, madeOn(ensuring).size)
    }

    @Test
    fun `a connection the tables were made on that cannot be closed fails the connect, and the next connect makes them again`() {
        val broken = SQLException("closed by the network")
        val unclosable = recording().also { Mockito.doThrow(broken).`when`(it).close() }
        val ensuring = recording()
        val handedOut = recording()
        val source = Mockito.mock(DataSource::class.java).also { `when`(it.connection).thenReturn(unclosable, ensuring, handedOut) }
        val provider = JdbcConnectionProvider("default", DatabaseType.ORACLE, source)

        assertSame(broken, assertFailsWith<SQLException> { provider.connect() })
        provider.connect()

        assertEquals(1, madeOn(unclosable).size)
        assertEquals(1, madeOn(ensuring).size)
        assertEquals(emptyList(), statementsOn(handedOut))
    }

    @Test
    fun `a graph name that cannot name tables leaves every connection working, as it did before the provider made tables, and is not tried again`() {
        listOf(DatabaseType.ORACLE, DatabaseType.POSTGRES, DatabaseType.SQLITE).forEach { type ->
            val handedOut = recording()
            val source = Mockito.mock(DataSource::class.java).also { `when`(it.connection).thenReturn(handedOut) }
            val provider = JdbcConnectionProvider("default", type, source, graphName = "my-graph")

            assertIs<JdbcConnection>(provider.connect())
            assertIs<JdbcConnection>(provider.connect())

            // No connection is taken for tables that cannot be named.
            verify(source, times(2)).connection
            assertEquals(emptyList(), statementsOn(handedOut))
        }
    }

    @Test
    fun `the tables are made committing each statement on a data source whose connections commit none, and the connection is put back as it was`() {
        val ensuring = recording()
        val handedOut = recording()
        val source = Mockito.mock(DataSource::class.java).also { `when`(it.connection).thenReturn(ensuring, handedOut) }
        `when`(ensuring.autoCommit).thenReturn(false)

        JdbcConnectionProvider("default", DatabaseType.POSTGRES, source).connect()

        val order = Mockito.inOrder(ensuring)
        order.verify(ensuring).autoCommit = true
        order.verify(ensuring, times(2)).prepareStatement(Mockito.anyString())
        order.verify(ensuring).autoCommit = false
        order.verify(ensuring).close()
    }

    @Test
    fun `the tables are made on a connection that commits each statement already, which is left so`() {
        val ensuring = recording()
        val handedOut = recording()
        val source = Mockito.mock(DataSource::class.java).also { `when`(it.connection).thenReturn(ensuring, handedOut) }
        `when`(ensuring.autoCommit).thenReturn(true)

        JdbcConnectionProvider("default", DatabaseType.POSTGRES, source).connect()

        assertEquals(1, madeOn(ensuring).size)
        verify(ensuring, never()).autoCommit = Mockito.anyBoolean()
    }

    @Test
    fun `a connection whose mode cannot be set for the tables fails the connect, is closed, and the next connect makes them`() {
        val broken = SQLException("closed by the network")
        val unsettable = recording().also { Mockito.doThrow(broken).`when`(it).autoCommit = true }
        val ensuring = recording().also { `when`(it.autoCommit).thenReturn(true) }
        val handedOut = recording()
        val source = Mockito.mock(DataSource::class.java).also { `when`(it.connection).thenReturn(unsettable, ensuring, handedOut) }
        val provider = JdbcConnectionProvider("default", DatabaseType.POSTGRES, source)

        assertSame(broken, assertFailsWith<SQLException> { provider.connect() })
        verify(unsettable).close()
        assertEquals(emptyList(), statementsOn(unsettable))
        provider.connect()

        assertEquals(1, madeOn(ensuring).size)
    }

    @Test
    fun `tables that cannot be made on a connection that commits none put it back as it was, and the next connection tries again`() {
        val refusing = recording().also {
            `when`(it.prepareStatement(Mockito.anyString())).thenThrow(SQLException("ERROR: canceling statement due to statement timeout", "57014"))
        }
        val ensuring = recording()
        val handedOut = recording()
        val source = Mockito.mock(DataSource::class.java).also { `when`(it.connection).thenReturn(refusing, handedOut, ensuring, handedOut) }
        val provider = JdbcConnectionProvider("default", DatabaseType.POSTGRES, source)

        assertIs<JdbcConnection>(provider.connect())
        provider.connect()

        val order = Mockito.inOrder(refusing)
        order.verify(refusing).autoCommit = true
        order.verify(refusing).prepareStatement(Mockito.anyString())
        order.verify(refusing).autoCommit = false
        order.verify(refusing).close()
        assertEquals(1, madeOn(ensuring).size)
        verify(source, times(4)).connection
    }

    @Test
    fun `a connection that cannot be put back as it was after the tables fails the connect, is closed, and the next connect makes them`() {
        val broken = SQLException("closed by the network")
        val unrestorable = recording().also { Mockito.doThrow(broken).`when`(it).autoCommit = false }
        val ensuring = recording().also { `when`(it.autoCommit).thenReturn(true) }
        val handedOut = recording()
        val source = Mockito.mock(DataSource::class.java).also { `when`(it.connection).thenReturn(unrestorable, ensuring, handedOut) }
        val provider = JdbcConnectionProvider("default", DatabaseType.POSTGRES, source)

        assertSame(broken, assertFailsWith<SQLException> { provider.connect() })
        verify(unrestorable).close()
        provider.connect()

        assertEquals(1, madeOn(unrestorable).size)
        assertEquals(1, madeOn(ensuring).size)
        assertEquals(emptyList(), statementsOn(handedOut))
    }

    @Test
    fun `a provider for a store that keeps no graph over JDBC makes no tables`() {
        val handedOut = recording()
        val source = Mockito.mock(DataSource::class.java).also { `when`(it.connection).thenReturn(handedOut) }

        JdbcConnectionProvider("default", DatabaseType.NEO4J, source).connect()

        assertEquals(emptyList(), statementsOn(handedOut))
        verify(source, times(1)).connection
    }

    @Test
    fun `a data source that cannot give a connection fails the connect with its own error`() {
        val refused = SQLException("ORA-12541: no listener")
        val down = Mockito.mock(DataSource::class.java).also { `when`(it.connection).thenThrow(refused) }

        assertSame(refused, assertFailsWith<SQLException> { JdbcConnectionProvider("default", DatabaseType.ORACLE, down).connect() })
    }

    @Test
    fun `ending the provider closes a data source it made, and leaves the application's own open`() {
        val applications = ClosableDataSource(jdbc)
        val own = ClosableDataSource(jdbc)

        JdbcConnectionProvider("default", DatabaseType.ORACLE, applications).end()
        JdbcConnectionProvider("default", DatabaseType.ORACLE, own, ownsDataSource = true).end()

        assertFalse(applications.closed)
        assertTrue(own.closed)
        verify(jdbc, never()).close()
    }

    @Test
    fun `ending a provider that owns a data source which cannot be closed does nothing`() {
        JdbcConnectionProvider("default", DatabaseType.ORACLE, dataSource, ownsDataSource = true).end()

        Mockito.verifyNoInteractions(dataSource)
    }

    // ----- Connections whose pool gives them committing nothing of themselves (#395) -----

    /** A [recording] connection whose mode is as it was last set, from [committing]. */
    private fun moded(committing: Boolean): java.sql.Connection = recording().also { connection ->
        var mode = committing
        `when`(connection.autoCommit).thenAnswer { mode }
        Mockito.doAnswer { mode = it.getArgument(0); null }.`when`(connection).autoCommit = Mockito.anyBoolean()
    }

    /** A provider over [connections] in turn, for a graph whose name makes no tables, so no connection is taken for them. */
    private fun handingOut(vararg connections: java.sql.Connection): JdbcConnectionProvider {
        val source = Mockito.mock(DataSource::class.java).also { `when`(it.connection).thenReturn(connections.first(), *connections.drop(1).toTypedArray()) }
        return JdbcConnectionProvider("default", DatabaseType.POSTGRES, source, graphName = "my-graph")
    }

    private val insert = QuerySpecification.withStatement(sqlStatement("INSERT INTO t VALUES (1)"))

    @Test
    fun `a connection its pool gives committing nothing commits each statement run outside a transaction, and is given back as the pool gave it`() {
        val handedOut = moded(committing = false)

        handingOut(handedOut).connect().apply {
            query(insert)
            release()
        }

        val order = Mockito.inOrder(handedOut)
        order.verify(handedOut).autoCommit = true
        order.verify(handedOut).prepareStatement(Mockito.anyString())
        order.verify(handedOut).autoCommit = false
        order.verify(handedOut).close()
    }

    @Test
    fun `a connection that commits each statement already is handed out and given back as it is`() {
        val handedOut = moded(committing = true)

        handingOut(handedOut).connect().apply {
            query(insert)
            release()
        }

        verify(handedOut).prepareStatement(Mockito.anyString())
        verify(handedOut, never()).autoCommit = Mockito.anyBoolean()
        verify(handedOut).close()
    }

    @Test
    fun `a Drivine transaction on a connection its pool gives committing nothing is committed by Drivine, and the connection given back as the pool gave it`() {
        val handedOut = moded(committing = false)

        handingOut(handedOut).connect().apply {
            startTransaction()
            query(insert)
            commitTransaction()
            release()
        }

        val order = Mockito.inOrder(handedOut)
        order.verify(handedOut).autoCommit = true
        order.verify(handedOut).autoCommit = false
        order.verify(handedOut).prepareStatement(Mockito.anyString())
        order.verify(handedOut).commit()
        order.verify(handedOut).autoCommit = true
        order.verify(handedOut).autoCommit = false
        order.verify(handedOut).close()
    }

    @Test
    fun `a connection that refuses to commit each statement, as one in a distributed transaction does, is left to that transaction`() {
        val enlisted = recording().also {
            `when`(it.autoCommit).thenReturn(false)
            Mockito.doThrow(SQLException("Cannot set autocommit during a global transaction")).`when`(it).autoCommit = true
        }
        val provider = handingOut(enlisted, enlisted)

        repeat(2) {
            provider.connect().apply {
                query(insert)
                release()
            }
        }

        verify(enlisted, times(2)).prepareStatement(Mockito.anyString())
        verify(enlisted, never()).autoCommit = false
        verify(enlisted, never()).commit()
        verify(enlisted, times(2)).close()
    }

    @Test
    fun `a connection whose mode cannot be read fails the connect with its error, and is closed`() {
        val broken = SQLException("closed by the network")
        val unreadable = recording().also { `when`(it.autoCommit).thenThrow(broken) }

        assertSame(broken, assertFailsWith<SQLException> { handingOut(unreadable).connect() })
        verify(unreadable).close()
    }

    @Test
    fun `a connection whose mode cannot be read, and which cannot be closed, fails the connect with its error, the close's kept with it`() {
        val broken = SQLException("closed by the network")
        val unclosable = SQLException("already closed")
        val unreadable = recording().also {
            `when`(it.autoCommit).thenThrow(broken)
            Mockito.doThrow(unclosable).`when`(it).close()
        }

        val failure = assertFailsWith<SQLException> { handingOut(unreadable).connect() }
        assertSame(broken, failure)
        assertEquals(listOf<Throwable>(unclosable), failure.suppressed.toList())
    }

    @Test
    fun `a connection that cannot be given back committing nothing is closed all the same`() {
        val handedOut = moded(committing = false).also { Mockito.doThrow(SQLException("closed by the network")).`when`(it).autoCommit = false }

        handingOut(handedOut).connect().apply {
            query(insert)
            release()
        }

        verify(handedOut).close()
    }

    /**
     * Spring's transaction-aware data source hands out the connection a Spring transaction on the thread holds. It is not
     * turned to commit each statement, nor are the tables made on it: either would commit the transaction partway through.
     * Once the transaction is over, the proxy hands out a connection of the pool's, which is.
     */
    @Test
    fun `a Spring transaction's connection from a transaction-aware data source is left to the transaction, and the tables are made after it`() {
        val held = moded(committing = false)
        val fresh = moded(committing = false)
        val ensuring = moded(committing = false)
        val source = Mockito.mock(DataSource::class.java).also { `when`(it.connection).thenReturn(ensuring, fresh) }
        val provider = JdbcConnectionProvider("default", DatabaseType.POSTGRES, TransactionAwareDataSourceProxy(source))

        TransactionSynchronizationManager.initSynchronization()
        TransactionSynchronizationManager.setActualTransactionActive(true)
        TransactionSynchronizationManager.bindResource(source, ConnectionHolder(held))
        try {
            provider.connect().apply {
                query(insert)
                release()
            }
        } finally {
            TransactionSynchronizationManager.unbindResource(source)
            TransactionSynchronizationManager.setActualTransactionActive(false)
            TransactionSynchronizationManager.clearSynchronization()
        }

        verify(held, never()).autoCommit = Mockito.anyBoolean()
        verify(held, never()).commit()
        verify(held, never()).close()
        // Only read there: the look for the tables, which the store layout's check asks, and the application's own.
        val onHeld = statementsOn(held)
        assertTrue(looksForTables(onHeld.first()), onHeld.first())
        assertEquals(listOf("INSERT INTO t VALUES (1)"), onHeld.drop(1))

        provider.connect().apply {
            query(insert)
            release()
        }
        assertEquals(1, madeOn(ensuring).size)
        val order = Mockito.inOrder(fresh)
        order.verify(fresh).autoCommit = true
        order.verify(fresh).prepareStatement(Mockito.anyString())
        order.verify(fresh).autoCommit = false
        order.verify(fresh).close()
    }

    /**
     * With the tables left unmade on a Spring transaction's connection, a Cypher statement that finds them missing fails
     * saying why and what makes them; any other failure is thrown as it is.
     */
    @Test
    fun `on a Spring transaction's connection, Cypher that finds no tables fails saying they are not made on it, and another failure is thrown as it is`() {
        val missing = SQLException("relation \"drivine_node\" does not exist", "42P01")
        // A failure the fail channel maps to none of Neo4j's (a serialization failure), so it is thrown as it is.
        val other = SQLException("could not serialize access due to concurrent update", "40001")
        // The look for the tables, which the store layout's check asks on each such connection, finds none; the statements fail in turn.
        val failures = ArrayDeque(listOf(missing, other, missing))
        val held = moded(committing = false).also { c ->
            `when`(c.prepareStatement(Mockito.anyString())).thenAnswer { invocation ->
                if (looksForTables(invocation.getArgument(0))) noTables() else throw failures.removeFirst()
            }
        }
        val source = Mockito.mock(DataSource::class.java)
        val provider = JdbcConnectionProvider("default", DatabaseType.POSTGRES, TransactionAwareDataSourceProxy(source))
        val create = QuerySpecification.withStatement(org.drivine.query.CypherStatement("CREATE (:Person {name: 'Ada'})"))

        TransactionSynchronizationManager.initSynchronization()
        TransactionSynchronizationManager.setActualTransactionActive(true)
        TransactionSynchronizationManager.bindResource(source, ConnectionHolder(held))
        try {
            val first = assertFailsWith<DrivineException> { provider.connect().apply { try { query(create) } finally { release() } } }
            assertContains(first.message!!, "not made on a Spring transaction's connection")
            assertSame(missing, first.cause)
            assertSame(other, assertFailsWith<SQLException> { provider.connect().apply { try { query(create) } finally { release() } } })
            // Plain SQL over a missing table is the application's own statement: its error is thrown as it is.
            assertSame(missing, assertFailsWith<SQLException> { provider.connect().apply { try { query(insert) } finally { release() } } })
        } finally {
            TransactionSynchronizationManager.unbindResource(source)
            TransactionSynchronizationManager.setActualTransactionActive(false)
            TransactionSynchronizationManager.clearSynchronization()
        }
    }

    /**
     * On SQLite a Spring transaction's connection is looked at for a store to refuse (#713). A look that fails is not a
     * refusal: the connection is handed out, as where the tables are made, and the next connection looks again.
     */
    @Test
    fun `on SQLite a Spring transaction's connection whose look for a store to refuse fails is handed out, and the next connection looks again`() {
        val look = SqliteGraph(JdbcConnectionProvider.DEFAULT_GRAPH).made
        val held = moded(committing = false).also { c ->
            `when`(c.prepareStatement(look)).thenThrow(SQLException("database is locked", null, 5))
        }
        val source = Mockito.mock(DataSource::class.java)
        val provider = JdbcConnectionProvider("default", DatabaseType.SQLITE, TransactionAwareDataSourceProxy(source))

        TransactionSynchronizationManager.initSynchronization()
        TransactionSynchronizationManager.setActualTransactionActive(true)
        TransactionSynchronizationManager.bindResource(source, ConnectionHolder(held))
        try {
            repeat(2) {
                provider.connect().apply {
                    query(insert)
                    release()
                }
            }
        } finally {
            TransactionSynchronizationManager.unbindResource(source)
            TransactionSynchronizationManager.setActualTransactionActive(false)
            TransactionSynchronizationManager.clearSynchronization()
        }

        verify(held, never()).autoCommit = Mockito.anyBoolean()
        verify(held, never()).commit()
        assertEquals(listOf(look, "INSERT INTO t VALUES (1)", look, "INSERT INTO t VALUES (1)"), statementsOn(held))
    }

    /** [inner] in a wrapper of another library's, as a statement logger wraps a data source's connections, which unwraps to it. */
    private fun wrapping(inner: java.sql.Connection): java.sql.Connection =
        java.lang.reflect.Proxy.newProxyInstance(javaClass.classLoader, arrayOf(java.sql.Connection::class.java)) { _, method, args ->
            when (method.name) {
                "isWrapperFor" -> (args[0] as Class<*>).isInstance(inner) || inner.isWrapperFor(args[0] as Class<*>)
                "unwrap" -> if ((args[0] as Class<*>).isInstance(inner)) inner else inner.unwrap(args[0] as Class<*>)
                else -> try {
                    method.invoke(inner, *(args ?: emptyArray()))
                } catch (e: java.lang.reflect.InvocationTargetException) {
                    throw e.cause!!
                }
            }
        } as java.sql.Connection

    @Test
    fun `a Spring transaction's connection wrapped again by another data source is left to the transaction`() {
        val held = moded(committing = false)
        val source = Mockito.mock(DataSource::class.java)
        val aware = TransactionAwareDataSourceProxy(source)
        val wrapped = Mockito.mock(DataSource::class.java).also { `when`(it.connection).thenAnswer { wrapping(aware.connection) } }
        val provider = JdbcConnectionProvider("default", DatabaseType.POSTGRES, wrapped, graphName = "my-graph")

        TransactionSynchronizationManager.initSynchronization()
        TransactionSynchronizationManager.setActualTransactionActive(true)
        TransactionSynchronizationManager.bindResource(source, ConnectionHolder(held))
        try {
            provider.connect().apply {
                query(insert)
                release()
            }
        } finally {
            TransactionSynchronizationManager.unbindResource(source)
            TransactionSynchronizationManager.setActualTransactionActive(false)
            TransactionSynchronizationManager.clearSynchronization()
        }

        verify(held, never()).autoCommit = Mockito.anyBoolean()
        verify(held, never()).commit()
        verify(held, never()).close()
        assertEquals(listOf("INSERT INTO t VALUES (1)"), statementsOn(held))
    }

    /**
     * A Drivine transaction on a Spring transaction's connection joins it (#724): it commits nothing and rolls back nothing
     * of itself. One that rolls back, or is released open, marks the Spring transaction to roll back through the
     * `ConnectionHolder` bound for it, which `DataSourceTransactionManager` reads as it ends it. A connection of the pool's
     * own, once the Spring transaction is over, is not joined.
     */
    @Test
    fun `a Spring transaction's connection is joined, and a Drivine rollback on it marks the Spring transaction to roll back`() {
        val held = moded(committing = false)
        val fresh = moded(committing = false)
        val source = Mockito.mock(DataSource::class.java).also { `when`(it.connection).thenReturn(fresh) }
        val provider = JdbcConnectionProvider("default", DatabaseType.POSTGRES, TransactionAwareDataSourceProxy(source), graphName = "my-graph")
        val holder = ConnectionHolder(held)
        val logger = LoggerFactory.getLogger(JdbcConnection::class.java) as ch.qos.logback.classic.Logger
        val appender = ListAppender<ILoggingEvent>().also { it.start() }
        logger.addAppender(appender)

        TransactionSynchronizationManager.initSynchronization()
        TransactionSynchronizationManager.setActualTransactionActive(true)
        TransactionSynchronizationManager.bindResource(source, holder)
        try {
            (provider.connect() as JdbcConnection).apply {
                assertTrue(joined)
                startTransaction()
                query(insert)
                commitTransaction()
                assertFalse(holder.isRollbackOnly, "a commit marks nothing")
                startTransaction()
                rollbackTransaction()
                assertTrue(holder.isRollbackOnly)
                holder.resetRollbackOnly()
                startTransaction()
                release()
                assertTrue(holder.isRollbackOnly, "released with a transaction open, as after a failure")
            }
        } finally {
            logger.detachAppender(appender)
            TransactionSynchronizationManager.unbindResource(source)
            TransactionSynchronizationManager.setActualTransactionActive(false)
            TransactionSynchronizationManager.clearSynchronization()
        }

        assertEquals(emptyList(), appender.list.filter { it.level.isGreaterOrEqual(Level.WARN) }.map { it.formattedMessage })
        verify(held, never()).autoCommit = Mockito.anyBoolean()
        verify(held, never()).commit()
        verify(held, never()).rollback()

        (provider.connect() as JdbcConnection).apply {
            assertFalse(joined)
            release()
        }
    }

    /**
     * Managers such as `JpaTransactionManager` don't read the `ConnectionHolder`'s mark, so a Drivine rollback on a
     * Spring transaction's connection also registers a synchronization whose `beforeCommit` fails the commit (#724):
     * once for each transaction, though Drivine rolls back twice in it, and again for a transaction that suspends it,
     * whose synchronizations are its own. A commit registers nothing, and the veto fails a commit only while the holder
     * is still marked.
     */
    @Test
    fun `a Drivine rollback in a Spring transaction registers, once for each transaction, a synchronization that fails its commit`() {
        val held = moded(committing = false)
        val source = Mockito.mock(DataSource::class.java)
        val provider = JdbcConnectionProvider("default", DatabaseType.POSTGRES, TransactionAwareDataSourceProxy(source), graphName = "my-graph")
        val holder = ConnectionHolder(held)

        TransactionSynchronizationManager.initSynchronization()
        TransactionSynchronizationManager.setActualTransactionActive(true)
        TransactionSynchronizationManager.bindResource(source, holder)
        try {
            val connection = provider.connect() as JdbcConnection
            connection.startTransaction()
            connection.commitTransaction()
            assertEquals(emptyList(), TransactionSynchronizationManager.getSynchronizations(), "a commit registers nothing")

            connection.startTransaction()
            connection.rollbackTransaction()
            connection.startTransaction()
            connection.rollbackTransaction()
            val registered = TransactionSynchronizationManager.getSynchronizations()
            assertEquals(1, registered.size, "registered once, though Drivine rolled back twice")
            val veto = registered.single()

            val failed = assertFailsWith<UnexpectedRollbackException> { veto.beforeCommit(false) }
            assertContains(failed.message!!, "a Drivine transaction that joined this one rolled back")
            // A rollback to a savepoint, as of a NESTED transaction that failed, clears the holder's mark: Spring then
            // commits the transaction, and the veto lets it.
            holder.resetRollbackOnly()
            veto.beforeCommit(false)
            holder.setRollbackOnly()
            assertEquals(Ordered.HIGHEST_PRECEDENCE, veto.order)
            assertTrue(veto == veto)
            assertFalse(veto.equals(Any()))
            assertEquals(System.identityHashCode(veto), veto.hashCode())
            assertContains(veto.toString(), "Drivine")
            // The interface's other methods do nothing.
            veto.beforeCompletion()
            veto.afterCompletion(TransactionSynchronization.STATUS_ROLLED_BACK)
            veto.suspend()
            veto.resume()

            // A transaction that suspends this one has synchronizations of its own, so it gets a veto of its own.
            TransactionSynchronizationManager.clearSynchronization()
            TransactionSynchronizationManager.initSynchronization()
            connection.startTransaction()
            connection.rollbackTransaction()
            assertEquals(1, TransactionSynchronizationManager.getSynchronizations().size)
            connection.release(null)
        } finally {
            TransactionSynchronizationManager.unbindResource(source)
            TransactionSynchronizationManager.setActualTransactionActive(false)
            TransactionSynchronizationManager.clearSynchronization()
        }
        assertTrue(holder.isRollbackOnly)
    }

    // ----- The Oracle version, read on the first connection -----

    /** Metadata of an Oracle whose driver gives [major] and [minor], and [full] in its product version. */
    private fun oracle(major: Int, minor: Int, full: String): DatabaseMetaData = Mockito.mock(DatabaseMetaData::class.java).also {
        `when`(it.databaseMajorVersion).thenReturn(major)
        `when`(it.databaseMinorVersion).thenReturn(minor)
        `when`(it.databaseProductVersion).thenReturn("Oracle Database 23ai Free Release $full - Develop, Learn, and Run for Free\nVersion $full")
    }

    @Test
    fun `an Oracle older than 23_9 is refused with the version it is and why, and 23_9 or later is not`() {
        assertEquals(
            "Drivine needs Oracle 23.9 or later (it uses UUID()); this database is 23.8.0.25.04. " +
                "Upgrade, or use an Oracle Free image 23.9 or newer. Plain SQL over this provider still runs; Cypher does not.",
            JdbcConnectionProvider.oracleRefusal(oracle(23, 8, "23.8.0.25.04")),
        )
        assertContains(JdbcConnectionProvider.oracleRefusal(oracle(19, 0, "19.3.0.0.0")).orEmpty(), "this database is 19.3.0.0.0")
        assertNull(JdbcConnectionProvider.oracleRefusal(oracle(23, 9, "23.9.0.25.07")))
        // As the driver gives Oracle Free 23.26.3: minor version 26.
        assertNull(JdbcConnectionProvider.oracleRefusal(oracle(23, 26, "23.26.3.0.0")))
        assertNull(JdbcConnectionProvider.oracleRefusal(oracle(26, 1, "26.1.0.0.0")))
        // A product version with no number in it names the version by the driver's major and minor.
        val bare = oracle(21, 3, "").also { `when`(it.databaseProductVersion).thenReturn(null) }
        assertContains(JdbcConnectionProvider.oracleRefusal(bare).orEmpty(), "this database is 21.3.")
    }

    @Test
    fun `on an Oracle older than 23_9 a connection is handed out and runs SQL, and Cypher is refused with why, the version read once`() {
        val old = oracle(23, 8, "23.8.0.25.04")
        val ensuring = recording().also { `when`(it.metaData).thenReturn(old) }
        val handedOut = recording().also { `when`(it.metaData).thenReturn(old) }
        val source = Mockito.mock(DataSource::class.java).also { `when`(it.connection).thenReturn(ensuring, handedOut) }
        val provider = JdbcConnectionProvider("default", DatabaseType.ORACLE, source)

        val connection = provider.connect()
        assertEquals(emptyList(), connection.query(QuerySpecification.withStatement(sqlStatement("SELECT 1 FROM dual"))))
        val refused = assertFailsWith<DrivineException> { connection.query(QuerySpecification.withStatement(cypherStatement("RETURN randomUUID()"))) }
        assertContains(refused.message.orEmpty(), "Drivine needs Oracle 23.9 or later (it uses UUID()); this database is 23.8.0.25.04.")
        assertFailsWith<DrivineException> { provider.connect().query(QuerySpecification.withStatement(cypherStatement("RETURN 1"))) }

        verify(ensuring, times(1)).metaData
        verify(handedOut, never()).metaData
    }

    @Test
    fun `an Oracle whose metadata cannot be read is not refused Cypher`() {
        val ensuring = recording().also { `when`(it.metaData).thenThrow(SQLException("closed")) }
        val handedOut = recording()
        val source = Mockito.mock(DataSource::class.java).also { `when`(it.connection).thenReturn(ensuring, handedOut) }

        JdbcConnectionProvider("default", DatabaseType.ORACLE, source).connect().query(QuerySpecification.withStatement(cypherStatement("RETURN 1")))

        verify(handedOut).prepareStatement(Mockito.anyString())
    }

    /**
     * An index build on Postgres whose session cannot be closed out of its pool after it runs with no parallel workers
     * (#626): that it does is logged once for the provider, with why, at debug, not for each build, which an application
     * that ensures its schema on each start would see again and again.
     */
    @Test
    fun `a Postgres index build on a pool that cannot close a session logs once that it runs with no parallel workers`() {
        val setting = Mockito.mock(java.sql.ResultSet::class.java).also {
            `when`(it.getString(1)).thenReturn("2")
            `when`(it.getBoolean(2)).thenReturn(true)
        }
        val read = Mockito.mock(java.sql.Statement::class.java).also { `when`(it.executeQuery(Mockito.anyString())).thenReturn(setting) }
        val set = Mockito.mock(PreparedStatement::class.java).also { `when`(it.executeQuery()).thenReturn(setting) }
        val session = Mockito.mock(java.sql.Connection::class.java).also {
            `when`(it.autoCommit).thenReturn(true)
            `when`(it.createStatement()).thenReturn(read)
            `when`(it.prepareStatement(Mockito.anyString())).thenReturn(set)
        }
        val source = Mockito.mock(DataSource::class.java).also { `when`(it.connection).thenReturn(session) }
        val provider = JdbcConnectionProvider("default", DatabaseType.POSTGRES, source)
        val logger = LoggerFactory.getLogger(JdbcConnectionProvider::class.java) as ch.qos.logback.classic.Logger
        val appender = ListAppender<ILoggingEvent>().also { it.start() }
        val level = logger.level
        logger.level = Level.DEBUG
        logger.addAppender(appender)
        try {
            repeat(3) { (provider.connect() as JdbcConnection).buildingIndex { } }
        } finally {
            logger.detachAppender(appender)
            logger.level = level
        }

        val logged = appender.list.filter { "no parallel workers" in it.formattedMessage }
        assertEquals(listOf(Level.DEBUG), logged.map { it.level })
        assertContains(logged.single().formattedMessage, "its data source is not a HikariCP pool")
        // Each build ran so all the same: its setting turned to 0, and back.
        verify(set, times(3)).setString(1, "0")
        verify(set, times(3)).setString(1, "2")
    }

    /**
     * A HikariCP pool behind a wrapper that hands its sessions out wrapped, as Spring's `TransactionAwareDataSourceProxy`
     * does outside a transaction, cannot have one closed out of it, so an index build on one runs with no parallel
     * workers, for that reason (#626).
     */
    @Test
    fun `a Postgres index build on a session a HikariCP pool's wrapper hands out wrapped runs with no parallel workers`() {
        val setting = Mockito.mock(java.sql.ResultSet::class.java).also {
            `when`(it.getString(1)).thenReturn("2")
            `when`(it.getBoolean(2)).thenReturn(true)
        }
        val read = Mockito.mock(java.sql.Statement::class.java).also { `when`(it.executeQuery(Mockito.anyString())).thenReturn(setting) }
        val set = Mockito.mock(PreparedStatement::class.java).also { `when`(it.executeQuery()).thenReturn(setting) }
        val session = Mockito.mock(java.sql.Connection::class.java).also {
            `when`(it.autoCommit).thenReturn(true)
            `when`(it.createStatement()).thenReturn(read)
            `when`(it.prepareStatement(Mockito.anyString())).thenReturn(set)
        }
        val pool = Mockito.mock(com.zaxxer.hikari.HikariDataSource::class.java)
        val source = Mockito.mock(DataSource::class.java).also {
            `when`(it.connection).thenReturn(session)
            `when`(it.isWrapperFor(com.zaxxer.hikari.HikariDataSource::class.java)).thenReturn(true)
            `when`(it.unwrap(com.zaxxer.hikari.HikariDataSource::class.java)).thenReturn(pool)
        }
        val refused = mutableListOf<String>()
        val connection = JdbcConnectionProvider("default", DatabaseType.POSTGRES, source).connect() as JdbcConnection
        connection.evictionRefused = { refused += it }

        connection.buildingIndex { }
        connection.release()

        assertEquals(listOf("its data source hands out HikariCP's sessions wrapped, and only one of HikariCP's own can be closed for good"), refused)
        verify(set).setString(1, "0")
        verify(pool, never()).evictConnection(Mockito.any())
    }

    /**
     * The schema statements that build an index on Postgres, a uniqueness constraint's `CREATE UNIQUE INDEX` among them,
     * run as an index build (#626); others run as they are.
     */
    @Test
    fun `a Postgres schema statement that builds an index, unique or not, runs as an index build, and no other does`() {
        val setting = Mockito.mock(java.sql.ResultSet::class.java).also {
            `when`(it.getString(1)).thenReturn("2")
            `when`(it.getBoolean(2)).thenReturn(true)
        }
        val read = Mockito.mock(java.sql.Statement::class.java).also { `when`(it.executeQuery(Mockito.anyString())).thenReturn(setting) }
        val session = Mockito.mock(java.sql.Connection::class.java).also {
            `when`(it.autoCommit).thenReturn(true)
            `when`(it.createStatement()).thenReturn(read)
            `when`(it.prepareStatement(Mockito.anyString())).thenAnswer {
                Mockito.mock(PreparedStatement::class.java).also { st -> `when`(st.executeQuery()).thenReturn(setting) }
            }
        }
        val source = Mockito.mock(DataSource::class.java).also { `when`(it.connection).thenReturn(session) }
        val schema = org.drivine.schema.SchemaExecutor(JdbcConnectionProvider("default", DatabaseType.POSTGRES, source))
        fun builds() = statementsOn(session).count { "set_config" in it }

        schema.execute(org.drivine.schema.SchemaStatement.Cypher("DROP INDEX IF EXISTS drivine_unique_x"))
        assertEquals(0, builds())
        schema.execute(org.drivine.schema.SchemaStatement.Cypher("CREATE UNIQUE INDEX IF NOT EXISTS drivine_unique_x ON drivine_node ((props->>'x'))"))
        assertEquals(2, builds(), "the workers set to 0, and back")
        schema.execute(org.drivine.schema.SchemaStatement.Cypher("  create index IF NOT EXISTS drivine_range_x ON drivine_node ((props->>'x'))"))
        assertEquals(4, builds())
    }

    // ----- The builder -----

    private fun builder() = ConnectionProviderBuilder(DatabaseRegistry(DataSourceMap())).withType(DatabaseType.ORACLE)

    @Test
    fun `Oracle is not built without a host, a user and the service to connect to, each asked for by name`() {
        val noHost = assertFailsWith<IllegalArgumentException> { builder().userName("u").databaseName("FREEPDB1").register() }
        val noUser = assertFailsWith<IllegalArgumentException> { builder().host("localhost").databaseName("FREEPDB1").register() }
        val noService = assertFailsWith<IllegalArgumentException> { builder().host("localhost").userName("u").register() }

        assertEquals("Host config is required", noHost.message)
        assertEquals("Oracle requires a username", noUser.message)
        assertEquals("Oracle requires a databaseName: the service to connect to, such as FREEPDB1", noService.message)
    }

    @Test
    fun `Postgres is not built without a user and the database to connect to, each asked for by name`() {
        val postgres = { ConnectionProviderBuilder(DatabaseRegistry(DataSourceMap())).withType(DatabaseType.POSTGRES).host("localhost") }
        val noUser = assertFailsWith<IllegalArgumentException> { postgres().databaseName("drivine").register() }
        val noDatabase = assertFailsWith<IllegalArgumentException> { postgres().userName("u").register() }

        assertEquals("Postgres requires a username", noUser.message)
        assertEquals("Postgres requires a databaseName: the database to connect to", noDatabase.message)
    }

    @Test
    fun `a provider that is registered already is the one handed back, and nothing is built or asked for`() {
        val registry = DatabaseRegistry(DataSourceMap())
        val registered = JdbcConnectionProvider("ora", DatabaseType.ORACLE, dataSource)
        registry.register(registered)

        // Neither a host nor a user is given: an Oracle provider could not be built from this.
        assertSame(registered, ConnectionProviderBuilder(registry).withType(DatabaseType.ORACLE).register("ora"))
    }
}
