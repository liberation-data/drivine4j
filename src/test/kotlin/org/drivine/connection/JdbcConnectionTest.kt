package org.drivine.connection

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import org.drivine.DrivineException
import org.drivine.backend.postgres.PostgresStoredFunctions
import org.drivine.backend.sql.NeedsEnsuring
import org.drivine.mapper.JdbcResultMapper
import org.drivine.query.QueryLanguage
import org.drivine.query.QuerySpecification
import org.drivine.query.cypherStatement
import org.drivine.query.sqlStatement
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockito.ArgumentCaptor
import org.mockito.ArgumentMatchers.any
import org.mockito.ArgumentMatchers.anyString
import org.mockito.ArgumentMatchers.eq
import org.mockito.Mockito
import org.mockito.Mockito.inOrder
import org.mockito.Mockito.never
import org.mockito.Mockito.verify
import org.mockito.Mockito.`when`
import org.slf4j.LoggerFactory
import java.io.Reader
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.sql.ResultSetMetaData
import java.sql.SQLException
import java.sql.Types
import java.time.ZonedDateTime
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame
import kotlin.test.assertTrue

class JdbcConnectionTest {

    private lateinit var jdbc: java.sql.Connection
    private lateinit var statement: PreparedStatement
    private lateinit var connection: JdbcConnection

    @BeforeEach
    fun setUp() {
        jdbc = Mockito.mock(java.sql.Connection::class.java)
        statement = Mockito.mock(PreparedStatement::class.java)
        `when`(jdbc.prepareStatement(anyString())).thenReturn(statement)
        answers(emptyList())
        connection = JdbcConnection(jdbc, JdbcResultMapper())
    }

    /** Stubs the statement to answer, as a query does, with a result of [values]. */
    private fun answers(values: List<Long>) {
        // The result set is built first: Mockito takes a stubbing begun inside another's `thenReturn` as unfinished.
        val results = resultSet(values)
        `when`(statement.execute()).thenReturn(true)
        `when`(statement.resultSet).thenReturn(results)
    }

    /** A result of one column `V`, an integer, with a row for each of [values]. An integer is read as a `Long`. */
    private fun resultSet(values: List<Long>): ResultSet {
        val meta = Mockito.mock(ResultSetMetaData::class.java)
        `when`(meta.columnCount).thenReturn(1)
        `when`(meta.getColumnLabel(1)).thenReturn("V")
        `when`(meta.getColumnTypeName(1)).thenReturn("INTEGER")
        `when`(meta.getColumnType(1)).thenReturn(Types.INTEGER)
        val results = Mockito.mock(ResultSet::class.java)
        `when`(results.metaData).thenReturn(meta)
        if (values.isEmpty()) {
            `when`(results.next()).thenReturn(false)
        } else {
            `when`(results.next()).thenReturn(true, *Array(values.size) { it + 1 < values.size })
            `when`(results.getLong(1)).thenReturn(values.first(), *values.drop(1).toTypedArray())
        }
        return results
    }

    private fun query(sql: String, parameters: Map<String, Any?>): List<Any> =
        connection.query(QuerySpecification.withStatement(sqlStatement(sql)).bind(parameters))

    @Test
    fun `a parameter named twice is bound twice, in the order the names occur`() {
        query("SELECT * FROM t WHERE a = \$a OR a = \$a", mapOf("a" to 1))

        verify(jdbc).prepareStatement("SELECT * FROM t WHERE a = ? OR a = ?")
        val order = inOrder(statement)
        order.verify(statement).setObject(1, 1)
        order.verify(statement).setObject(2, 1)
    }

    @Test
    fun `parameters are bound by the position they occur at, not the order they were given`() {
        query("SELECT * FROM t WHERE b = \$b AND a = \$a", mapOf("a" to "x", "b" to 2))

        verify(statement).setObject(1, 2)
        verify(statement).setString(2, "x")
    }

    @Test
    fun `a parameter with no value bound to it is refused, by name`() {
        val e = assertFailsWith<DrivineException> { query("SELECT * FROM t WHERE a = \$a AND b = \$missing", mapOf("a" to 1)) }
        assertTrue(e.message!!.contains("\$missing"), e.message)
        verify(statement, never()).execute()
    }

    @Test
    fun `a null is bound as a null of no declared type`() {
        query("SELECT * FROM t WHERE a = \$a", mapOf("a" to null))

        verify(statement).setNull(1, Types.VARCHAR)
    }

    @Test
    fun `a string goes as a CLOB when its bytes are too many for a VARCHAR2, and not merely its characters`() {
        query("SELECT \$s FROM dual", mapOf("s" to "€".repeat(12_000)))
        verify(statement).setClob(eq(1), any(Reader::class.java))
        verify(statement, never()).setString(eq(1), anyString())

        Mockito.reset(statement)
        answers(emptyList())
        val ascii = "a".repeat(12_000)
        query("SELECT \$s FROM dual", mapOf("s" to ascii))
        verify(statement).setString(1, ascii)
        verify(statement, never()).setClob(eq(1), any(Reader::class.java))

        Mockito.reset(statement)
        answers(emptyList())
        query("SELECT \$s FROM dual", mapOf("s" to "a".repeat(40_000)))
        verify(statement).setClob(eq(1), any(Reader::class.java))
    }

    @Test
    fun `a long string goes to Postgres as a string, since a CLOB there would be taken for a large object`() {
        val postgres = JdbcConnection(jdbc, JdbcResultMapper(), DatabaseType.POSTGRES)
        val long = "€".repeat(12_000)
        postgres.query(QuerySpecification.withStatement(sqlStatement("SELECT \$s")).bind(mapOf("s" to long)))
        verify(statement).setString(1, long)
        verify(statement, never()).setClob(eq(1), any(Reader::class.java))
    }

    @Test
    fun `a collection or a map is bound as JSON text, and a zoned date time as its offset form`() {
        val moment = ZonedDateTime.parse("2026-03-01T10:15:30+01:00[Europe/Paris]")
        query(
            "SELECT \$ids, \$row, \$at FROM dual",
            mapOf("ids" to listOf(1, 2), "row" to mapOf("name" to "Ada"), "at" to moment),
        )

        verify(statement).setString(1, "[1,2]")
        verify(statement).setString(2, "{\"name\":\"Ada\"}")
        verify(statement).setObject(3, moment.toOffsetDateTime())
    }

    @Test
    fun `a statement the database refuses is closed, and the refusal is the caller's as the driver gave it`() {
        val refusal = SQLException("ORA-00942: table or view does not exist", "42000", 942)
        `when`(statement.execute()).thenThrow(refusal)

        val thrown = assertFailsWith<SQLException> { query("SELECT v FROM missing", emptyMap()) }

        assertSame(refusal, thrown)
        verify(statement).close()
        verify(jdbc, never()).close()
    }

    @Test
    fun `a compiled statement that calls a list's text function the store hasn't says the graph needs ensuring, and keeps the store's error`() {
        val page = NeedsEnsuring.PAGE
        val postgres = SQLException("ERROR: function people_list_text(jsonb) does not exist", "42883")
        `when`(statement.execute()).thenThrow(postgres)
        // toString() of a list, written out where it is read, holds a run-time refusal: compiling it asks whether the store
        // keeps <graph>_fail, a probe keyed by the connection's URL, which here finds no answer, as a store without it.
        val metaData = Mockito.mock(java.sql.DatabaseMetaData::class.java)
        `when`(metaData.url).thenReturn("jdbc:postgresql://mock/people")
        `when`(metaData.userName).thenReturn("people")
        `when`(jdbc.metaData).thenReturn(metaData)
        `when`(statement.executeQuery()).thenThrow(SQLException("no probe here"))
        val onPostgres = JdbcConnection(jdbc, JdbcResultMapper(), DatabaseType.POSTGRES, "people")
        val told = assertFailsWith<DrivineException> { onPostgres.query(QuerySpecification.withStatement(cypherStatement("MATCH (n) RETURN toString(n.l)"))) }
        assertEquals(
            "The graph 'people' needs ensuring by a user with DDL rights: its function people_list_text, which toString() of a " +
                "list calls, is missing (it came with the store layout drivine:17) - see $page",
            told.message,
        )
        assertSame(postgres, told.cause)
        // The store was asked for <graph>_fail, and finding none, the statement was compiled without calling it.
        val prepared = ArgumentCaptor.forClass(String::class.java)
        verify(jdbc, Mockito.atLeast(2)).prepareStatement(prepared.capture())
        val probe = PostgresStoredFunctions.probe("people")
        assertTrue(probe in prepared.allValues, prepared.allValues.toString())
        assertTrue(prepared.allValues.filter { it != probe }.none { "people_fail(" in it }, prepared.allValues.toString())
        // Plain SQL is the caller's own, and its error is left as the driver gave it.
        assertSame(postgres, assertFailsWith<SQLException> { onPostgres.query(QuerySpecification.withStatement(sqlStatement("SELECT people_list_text('[]')"))) })

        // Oracle names the function in capitals, and in a compiled write's block among its own errors.
        val oracle = SQLException("ORA-06550: line 1, column 9:\nPL/SQL: ORA-00904: \"PEOPLE_LIST_TEXT\": invalid identifier", "65000", 6550)
        Mockito.doThrow(oracle).`when`(statement).execute()
        val onOracle = JdbcConnection(jdbc, JdbcResultMapper(), DatabaseType.ORACLE, "people")
        val toldOnOracle = assertFailsWith<DrivineException> { onOracle.query(QuerySpecification.withStatement(cypherStatement("MATCH (n) RETURN n"))) }
        assertEquals(
            "The graph 'people' needs ensuring by a user with DDL rights: its function people_list_text, which toString() of a " +
                "list calls, is missing (it came with the store layout drivine:17) - see $page",
            toldOnOracle.message,
        )
        assertSame(oracle, toldOnOracle.cause)

        // A function in an invalid state, ORA-06575, is missing too, by its code or in a PL/SQL block's text.
        for (invalid in listOf(
            SQLException("ORA-06575: Package or function PEOPLE_LIST_TEXT is in an invalid state", "65000", 6575),
            SQLException("ORA-06550: line 1, column 9:\nPL/SQL: ORA-06575: Package or function PEOPLE_LIST_TEXT is in an invalid state", "65000", 6550),
        )) {
            Mockito.doThrow(invalid).`when`(statement).execute()
            val told = assertFailsWith<DrivineException> { onOracle.query(QuerySpecification.withStatement(cypherStatement("MATCH (n) RETURN n"))) }
            assertEquals(
                "The graph 'people' needs ensuring by a user with DDL rights: its function people_list_text, which toString() of a " +
                    "list calls, is missing (it came with the store layout drivine:17) - see $page",
                told.message,
            )
            assertSame(invalid, told.cause)
        }
    }

    @Test
    fun `a statement that calls the text's float function the store hasn't says the graph needs ensuring, the object manager's own too`() {
        // Worded alike in the three libraries (liberation-data/drivine#946, liberation-data/drivine-python#636).
        val postgres = SQLException("ERROR: function people_to_float(text) does not exist", "42883")
        `when`(statement.execute()).thenThrow(postgres)
        // toFloat() of a text holds a run-time refusal: compiling it asks whether the store keeps <graph>_fail, a probe keyed
        // by the connection's URL, which here finds no answer, as a store without it.
        val metaData = Mockito.mock(java.sql.DatabaseMetaData::class.java)
        `when`(metaData.url).thenReturn("jdbc:postgresql://mock/people")
        `when`(metaData.userName).thenReturn("people")
        `when`(jdbc.metaData).thenReturn(metaData)
        `when`(statement.executeQuery()).thenThrow(SQLException("no probe here"))
        val onPostgres = JdbcConnection(jdbc, JdbcResultMapper(), DatabaseType.POSTGRES, "people")
        val expected = "The graph 'people' needs ensuring by a user with DDL rights: its function people_to_float, which " +
            "toFloat() of a text calls, is missing (it came with the store layout drivine:18) - see ${NeedsEnsuring.PAGE}"
        val told = assertFailsWith<DrivineException> { onPostgres.query(QuerySpecification.withStatement(cypherStatement("MATCH (n) RETURN toFloat(n.s)"))) }
        assertEquals(expected, told.message)
        assertSame(postgres, told.cause)
        // The object manager's own SQL, as a query DSL order by div() calls the text's float, says so too.
        val own = QuerySpecification.withStatement(sqlStatement("SELECT people_to_float('1_000')")).also { it.ownStatement = true }
        assertEquals(expected, assertFailsWith<DrivineException> { onPostgres.query(own) }.message)
        // A caller's own SQL is left as the driver gave it.
        assertSame(postgres, assertFailsWith<SQLException> { onPostgres.query(QuerySpecification.withStatement(sqlStatement("SELECT people_to_float('1')"))) })
    }

    @Test
    fun `an Oracle session runs the form of the object manager's own statement that it may, the casing called or written out`() {
        // drivine-cypher-spec#919: the write block and the fill of the copies are written twice; the session asks once.
        val metaData = Mockito.mock(java.sql.DatabaseMetaData::class.java)
        `when`(metaData.url).thenReturn("jdbc:oracle:thin:@mock")
        `when`(metaData.userName).thenReturn("SCOTT")
        `when`(jdbc.metaData).thenReturn(metaData)
        val id = java.util.UUID.randomUUID().toString().replace("-", "").take(8)
        for ((graph, callable) in listOf("cased_$id" to true, "uncased_$id" to false)) {
            val probe = Mockito.mock(PreparedStatement::class.java)
            val found = resultSet(listOf(1L))
            if (callable) `when`(probe.executeQuery()).thenReturn(found)
            else `when`(probe.executeQuery()).thenThrow(SQLException("ORA-00904: invalid identifier", "42000", 904))
            val probeSql = org.drivine.cypher.store.ddl.OracleFunctionProbes.probes(graph).getValue("casingStored")
            `when`(jdbc.prepareStatement(probeSql)).thenReturn(probe)
            val onOracle = JdbcConnection(jdbc, JdbcResultMapper(), DatabaseType.ORACLE, graph)
            val stored = "BEGIN NULL; END; -- $graph stored"
            val inline = "BEGIN NULL; END; -- $graph inline"
            repeat(2) { onOracle.query(QuerySpecification.withStatement(org.drivine.query.CasingStatement(stored, lazyOf(inline)))) }
            verify(jdbc, Mockito.times(if (callable) 2 else 0)).prepareStatement(stored)
            verify(jdbc, Mockito.times(if (callable) 0 else 2)).prepareStatement(inline)
            // Asked once, and remembered for the session's database, user and graph.
            verify(probe, Mockito.times(1)).executeQuery()
        }
    }

    @Test
    fun `each function the store layout drivine 23 brought is named, with what calls it, where a store made earlier lacks it`() {
        // drivine-cypher-spec#966 and #953: a map's key's text, and the casing toLower() and toUpper() call.
        val calledBy = linkedMapOf(
            "people_key_text" to "toString() of a map",
            "people_lower_short" to "toLower() of a text, or a lowercased copy",
            "people_upper_short" to "toUpper() of a text",
            "people_lower" to "toLower() of a text, or a lowercased copy",
            "people_upper" to "toUpper() of a text",
        )
        assertTrue(NeedsEnsuring.PAGE.endsWith("/store-layout/23/"), NeedsEnsuring.PAGE)
        for ((function, by) in calledBy) {
            val expected = "The graph 'people' needs ensuring by a user with DDL rights: its function $function, which $by calls, " +
                "is missing (it came with the store layout drivine:23) - see ${NeedsEnsuring.PAGE}"
            // Postgres names it as it is, and Oracle in capitals.
            assertEquals(function, NeedsEnsuring.named("people", "ERROR: function $function(text) does not exist"))
            assertEquals(function, NeedsEnsuring.named("people", "ORA-00904: \"${function.uppercase()}\": invalid identifier"))
            assertEquals(expected, NeedsEnsuring.missing("people", function))
        }
        // The longest name that matches: an error naming <graph>_lower_short is of it, not of <graph>_lower.
        assertEquals("people_lower_short", NeedsEnsuring.named("people", "ORA-00904: \"PEOPLE_LOWER_SHORT\": invalid identifier"))
        assertEquals("people_upper_short", NeedsEnsuring.named("people", "ERROR: function people_upper_short(text) does not exist"))
        // A name is matched whole: <graph>_lower is no part of <graph>_lowered, a function of the store's own.
        assertEquals(null, NeedsEnsuring.named("people", "ERROR: function people_lowered(text) does not exist"))
    }

    @Test
    fun `a compiled statement's missing function or column that is not the list's text function is left as the driver gave it`() {
        listOf(
            DatabaseType.POSTGRES to SQLException("ERROR: function people_era(jsonb) does not exist", "42883"),
            DatabaseType.ORACLE to SQLException("ORA-00904: \"PEOPLE_ERA\": invalid identifier", "42000", 904),
            // The name alone, under another error, is not the function missing.
            DatabaseType.POSTGRES to SQLException("ERROR: permission denied for function people_list_text", "42501"),
        ).forEach { (type, refusal) ->
            Mockito.doThrow(refusal).`when`(statement).execute()
            val connection = JdbcConnection(jdbc, JdbcResultMapper(), type, "people")
            assertSame(refusal, assertFailsWith<SQLException> { connection.query(QuerySpecification.withStatement(cypherStatement("MATCH (n) RETURN n"))) })
        }
    }

    @Test
    fun `a query answers with its result set`() {
        answers(listOf(7L, 8L))

        assertEquals(listOf<Any>(7L, 8L), query("SELECT v FROM t", emptyMap()))
        verify(statement).close()
    }

    @Test
    fun `a block that hands back a result set is asked for it`() {
        val results = resultSet(listOf(42L))
        `when`(statement.execute()).thenReturn(false)
        `when`(statement.moreResults).thenReturn(true)
        `when`(statement.resultSet).thenReturn(results)

        assertEquals(listOf<Any>(42L), query("BEGIN NULL; END;", emptyMap()))
    }

    @Test
    fun `a statement that returns no result set gives no rows`() {
        `when`(statement.execute()).thenReturn(false)
        `when`(statement.moreResults).thenReturn(false)

        assertEquals(emptyList(), query("DELETE FROM t", emptyMap()))
        verify(statement, never()).resultSet
    }

    @Test
    fun `a statement that is Cypher is compiled to SQL, as is one of no language, and one that is SQL runs as it is`() {
        connection.query(QuerySpecification.withStatement(cypherStatement("MATCH (n) RETURN n")))
        connection.query(QuerySpecification.withStatement("MATCH (m) RETURN m"))
        val prepared = ArgumentCaptor.forClass(String::class.java)
        verify(jdbc, Mockito.times(2)).prepareStatement(prepared.capture())
        // What reaches the database is the compiled SQL over the graph's tables, not the Cypher.
        prepared.allValues.forEach { assertTrue(it.startsWith("SELECT ") && "_node" in it, it) }

        connection.query(QuerySpecification.withStatement(sqlStatement("SELECT 1 FROM dual")))
        verify(jdbc).prepareStatement("SELECT 1 FROM dual")
    }

    @Test
    fun `on a connection that defaults to SQL a statement of no language runs as it is, and one that is Cypher is compiled`() {
        val sql = JdbcConnection(jdbc, JdbcResultMapper(), DatabaseType.POSTGRES, defaultLanguage = QueryLanguage.SQL)

        sql.query(QuerySpecification.withStatement("SELECT 1 AS one"))
        verify(jdbc).prepareStatement("SELECT 1 AS one")

        sql.query(QuerySpecification.withStatement(cypherStatement("MATCH (n) RETURN n")))
        val prepared = ArgumentCaptor.forClass(String::class.java)
        verify(jdbc, Mockito.times(2)).prepareStatement(prepared.capture())
        assertTrue(prepared.allValues.last().startsWith("SELECT ") && "_node" in prepared.allValues.last(), prepared.allValues.last())
    }

    @Test
    fun `a connection's default language is Cypher or SQL, not none`() {
        val refused = assertFailsWith<IllegalArgumentException> { JdbcConnection(jdbc, JdbcResultMapper(), defaultLanguage = QueryLanguage.PLATFORM_DEFAULT) }
        assertEquals("A connection's default language is CYPHER or SQL.", refused.message)
    }

    @Test
    fun `on Oracle a statement compiled from Cypher is not kept in the driver's cache, and a SQL one, or one on Postgres, is`() {
        // A kept compiled statement holds megabytes of Oracle's memory (#313); Drivine's own SQL is cheap to keep.
        connection.query(QuerySpecification.withStatement(cypherStatement("MATCH (n) RETURN n")))
        verify(statement).isPoolable = false

        Mockito.reset(statement)
        answers(emptyList())
        connection.query(QuerySpecification.withStatement(sqlStatement("SELECT 1 FROM dual")))
        JdbcConnection(jdbc, JdbcResultMapper(), DatabaseType.POSTGRES).query(QuerySpecification.withStatement(cypherStatement("MATCH (n) RETURN n")))
        verify(statement, never()).isPoolable = Mockito.anyBoolean()
    }

    @Test
    fun `a Cypher statement is compiled over the tables of the connection's graph, on a store whose SQL is compiled to`() {
        JdbcConnection(jdbc, JdbcResultMapper(), DatabaseType.POSTGRES, "people")
            .query(QuerySpecification.withStatement(cypherStatement("MATCH (n) RETURN n")))
        val prepared = ArgumentCaptor.forClass(String::class.java)
        verify(jdbc).prepareStatement(prepared.capture())
        assertTrue("people_node" in prepared.value, prepared.value)

        val refused = assertFailsWith<DrivineException> {
            JdbcConnection(jdbc, JdbcResultMapper(), DatabaseType.NEO4J).query(QuerySpecification.withStatement(cypherStatement("MATCH (n) RETURN n")))
        }
        assertEquals("A Cypher statement does not run on NEO4J yet.", refused.message)
        verify(jdbc).prepareStatement(anyString())
    }

    @Test
    fun `a Cypher statement over a graph whose name cannot name tables is refused, naming the graph and why, and plain SQL runs`() {
        listOf(DatabaseType.ORACLE to "Oracle", DatabaseType.POSTGRES to "Postgres", DatabaseType.SQLITE to "SQLite").forEach { (type, engine) ->
            val connection = JdbcConnection(jdbc, JdbcResultMapper(), type, "my-graph")

            val refused = assertFailsWith<DrivineException> { connection.query(QuerySpecification.withStatement(cypherStatement("MATCH (n) RETURN n"))) }
            assertTrue(refused.message.orEmpty().startsWith("'my-graph' cannot name a graph on $engine: it names tables"), refused.message)
            connection.query(QuerySpecification.withStatement(sqlStatement("SELECT 1 AS one")))
        }
        // Only the plain SQL reached the database.
        verify(jdbc, Mockito.times(3)).prepareStatement(anyString())
    }

    @Test
    fun `a transaction is opened once, and committed or rolled back only when open`() {
        assertFailsWith<DrivineException> { connection.commitTransaction() }
        assertFailsWith<DrivineException> { connection.rollbackTransaction() }

        connection.startTransaction()
        verify(jdbc).autoCommit = false
        assertFailsWith<DrivineException> { connection.startTransaction() }

        connection.commitTransaction()
        val order = inOrder(jdbc)
        order.verify(jdbc).commit()
        order.verify(jdbc).autoCommit = true
        assertFailsWith<DrivineException> { connection.commitTransaction() }
    }

    @Test
    fun `releasing a connection with a transaction open rolls it back, restores auto-commit and closes it`() {
        connection.startTransaction()
        connection.release(null)

        val order = inOrder(jdbc)
        order.verify(jdbc).rollback()
        order.verify(jdbc).autoCommit = true
        order.verify(jdbc).close()
        verify(jdbc, never()).commit()
    }

    @Test
    fun `a commit that fails leaves the transaction open, so releasing the connection rolls it back`() {
        connection.startTransaction()
        `when`(jdbc.commit()).thenThrow(SQLException("ORA-02091: transaction rolled back"))

        assertFailsWith<SQLException> { connection.commitTransaction() }
        connection.release(null)

        val order = inOrder(jdbc)
        order.verify(jdbc).rollback()
        order.verify(jdbc).autoCommit = true
        order.verify(jdbc).close()
    }

    @Test
    fun `a connection whose rollback fails on release is closed all the same`() {
        connection.startTransaction()
        `when`(jdbc.rollback()).thenThrow(SQLException("ORA-03113: end-of-file on communication channel"))

        connection.release(null)

        verify(jdbc).close()
    }

    @Test
    fun `releasing a connection with no transaction only closes it`() {
        connection.release(RuntimeException("gone wrong"))

        verify(jdbc).close()
        verify(jdbc, never()).rollback()
    }

    /**
     * A build that fails, as an HNSW build that finds no room in `/dev/shm` does, may have run in parallel as far as it
     * got, and left its session holding shared memory: its session is closed out of its pool all the same, and not
     * given back to it (#626).
     */
    @Test
    fun `a Postgres session an index build failed on is closed out of its pool, not given back`() {
        val evicted = mutableListOf<java.sql.Connection>()
        val postgres = JdbcConnection(jdbc, JdbcResultMapper(), DatabaseType.POSTGRES).apply {
            restoresAutoCommit = true
            noEviction = null
            evictor = { evicted += it }
        }
        val failed = SQLException("could not resize shared memory segment \"/PostgreSQL.1\" to 63999616 bytes: No space left on device")

        assertSame(failed, assertFailsWith<SQLException> { postgres.buildingIndex<Unit> { throw failed } })
        postgres.release(failed)

        assertEquals(listOf(jdbc), evicted)
        verify(jdbc).close()
        // Not turned back to committing nothing of itself, as a session given back to its pool is, and never run with no parallel workers.
        verify(jdbc, never()).autoCommit = false
        verify(jdbc, never()).prepareStatement(Mockito.contains("set_config"))
        verify(jdbc, never()).createStatement()
    }

    /** The statement a session made by [postgresReading] reads its setting with, and resets it with. */
    private lateinit var read: java.sql.Statement

    /**
     * A Postgres connection whose session reads `max_parallel_maintenance_workers` as [workers], a value the session set
     * itself where [own], and sets it with [statement].
     */
    private fun postgresReading(workers: String, own: Boolean = true): JdbcConnection {
        val setting = Mockito.mock(ResultSet::class.java).also {
            `when`(it.getString(1)).thenReturn(workers)
            `when`(it.getBoolean(2)).thenReturn(own)
        }
        read = Mockito.mock(java.sql.Statement::class.java).also { `when`(it.executeQuery(anyString())).thenReturn(setting) }
        `when`(jdbc.createStatement()).thenReturn(read)
        `when`(statement.executeQuery()).thenReturn(setting)
        return JdbcConnection(jdbc, JdbcResultMapper(), DatabaseType.POSTGRES)
    }

    /**
     * A transaction Drivine began on the connection would end partway through were its session closed, so an index build
     * in it runs with no parallel workers, and the session is given back to its pool, not closed out of it (#626).
     */
    @Test
    fun `a Postgres index build in a transaction Drivine began runs with no parallel workers, and its session is not evicted`() {
        val evicted = mutableListOf<java.sql.Connection>()
        val refused = mutableListOf<String>()
        val postgres = postgresReading("2").apply {
            noEviction = null
            evictor = { evicted += it }
            evictionRefused = { refused += it }
        }
        postgres.startTransaction()

        postgres.buildingIndex { }
        postgres.commitTransaction()
        postgres.release()

        assertEquals(listOf("it is in a transaction"), refused)
        verify(statement).setString(1, "0")
        verify(statement).setString(1, "2")
        assertEquals(emptyList(), evicted)
    }

    /** A pool that fails to close a session out of it still has the session closed, rather than taken as given back sound. */
    @Test
    fun `a Postgres session whose eviction fails after an index build is closed all the same`() {
        val postgres = JdbcConnection(jdbc, JdbcResultMapper(), DatabaseType.POSTGRES).apply {
            restoresAutoCommit = true
            noEviction = null
            evictor = { throw IllegalStateException("pool closed") }
        }

        postgres.buildingIndex { }
        postgres.release()

        verify(jdbc).close()
        verify(jdbc, never()).autoCommit = false
    }

    /**
     * Should setting the workers back fail after a failed build in a caller's transaction, the build's failure is the one
     * thrown, and the transaction's end sets the workers back.
     */
    @Test
    fun `a failed Postgres index build in a caller's transaction throws its own failure, not that of setting the workers back`() {
        val postgres = postgresReading("2").apply { noEviction = "its connection is a transaction's that Drivine did not begin" }
        val failed = SQLException("could not resize shared memory segment")
        val aborted = SQLException("current transaction is aborted")
        Mockito.doThrow(aborted).`when`(statement).setString(1, "2")

        assertSame(failed, assertFailsWith<SQLException> { postgres.buildingIndex<Unit> { throw failed } })
        verify(statement).setString(1, "0")
    }

    /**
     * In a transaction, a build Postgres refuses would end it, as a refused `CONCURRENTLY` does (`25001`): the build runs
     * within a savepoint of its own, rolled back to where it fails, so the transaction goes on, the workers are set back in
     * it, and the schema planner can run the build again without `CONCURRENTLY` (#845).
     */
    @Test
    fun `a Postgres index build refused in a transaction is rolled back to its own savepoint, so the transaction goes on`() {
        val postgres = postgresReading("2").apply { noEviction = "its connection is a transaction's that Drivine did not begin" }
        val savepoint = Mockito.mock(java.sql.Savepoint::class.java)
        `when`(jdbc.autoCommit).thenReturn(false)
        `when`(jdbc.setSavepoint()).thenReturn(savepoint)
        val refused = SQLException("CREATE INDEX CONCURRENTLY cannot run inside a transaction block", "25001")

        assertSame(refused, assertFailsWith<SQLException> { postgres.buildingIndex<Unit> { throw refused } })
        val order = inOrder(jdbc, statement)
        order.verify(statement).setString(1, "0")
        order.verify(jdbc).setSavepoint()
        order.verify(jdbc).rollback(savepoint)
        order.verify(jdbc).releaseSavepoint(savepoint)
        order.verify(statement).setString(1, "2")
        verify(jdbc, never()).rollback()
    }

    @Test
    fun `a Postgres index build in a transaction that succeeds releases its savepoint`() {
        val postgres = postgresReading("2").apply { noEviction = "its connection is a transaction's that Drivine did not begin" }
        val savepoint = Mockito.mock(java.sql.Savepoint::class.java)
        `when`(jdbc.autoCommit).thenReturn(false)
        `when`(jdbc.setSavepoint()).thenReturn(savepoint)

        assertEquals("built", postgres.buildingIndex { "built" })
        verify(jdbc).releaseSavepoint(savepoint)
        verify(jdbc, never()).rollback(savepoint)
    }

    @Test
    fun `a Postgres index build outside a transaction takes no savepoint`() {
        val postgres = postgresReading("2").apply { noEviction = "its data source is not a HikariCP pool, which can close a session for good" }
        `when`(jdbc.autoCommit).thenReturn(true)
        val failed = SQLException("could not resize shared memory segment")

        assertSame(failed, assertFailsWith<SQLException> { postgres.buildingIndex<Unit> { throw failed } })
        verify(jdbc, never()).setSavepoint()
    }

    /**
     * A build that fails other than with the driver's error, as one Drivine wraps, is rolled back to its savepoint too; and
     * where the rollback fails as well, as on a connection lost, the build's failure is the one thrown, the rollback's kept
     * with it.
     */
    @Test
    fun `a Postgres index build that fails in a transaction throws its own failure, though the rollback to its savepoint fails`() {
        val postgres = postgresReading("2").apply { noEviction = "its connection is a transaction's that Drivine did not begin" }
        val savepoint = Mockito.mock(java.sql.Savepoint::class.java)
        `when`(jdbc.autoCommit).thenReturn(false)
        `when`(jdbc.setSavepoint()).thenReturn(savepoint)
        val lost = SQLException("An I/O error occurred while sending to the backend.", "08006")
        Mockito.doThrow(lost).`when`(jdbc).rollback(savepoint)
        val failed = org.drivine.DrivineException("CREATE INDEX failed", SQLException("could not resize shared memory segment"))

        val thrown = assertFailsWith<org.drivine.DrivineException> { postgres.buildingIndex<Unit> { throw failed } }
        assertSame(failed, thrown)
        assertSame(lost, thrown.suppressed.single())
        verify(statement).setString(1, "2")
    }

    /**
     * An index dropped online, as the schema planner drops an invalid one to build it again, is refused in a transaction as
     * a build online is (`25001`): on a connection that commits nothing of itself it runs within a savepoint of its own,
     * rolled back to where it fails, so the transaction goes on for the plain drop after it (#845).
     */
    @Test
    fun `a Postgres DROP INDEX CONCURRENTLY refused in a transaction is rolled back to its own savepoint`() {
        val postgres = JdbcConnection(jdbc, JdbcResultMapper(), DatabaseType.POSTGRES)
        val savepoint = Mockito.mock(java.sql.Savepoint::class.java)
        `when`(jdbc.autoCommit).thenReturn(false)
        `when`(jdbc.setSavepoint()).thenReturn(savepoint)
        val drop = "DROP INDEX CONCURRENTLY IF EXISTS person_name"
        val refused = SQLException("DROP INDEX CONCURRENTLY cannot run inside a transaction block", "25001")
        val dropping = Mockito.mock(PreparedStatement::class.java).also { `when`(it.execute()).thenThrow(refused) }
        `when`(jdbc.prepareStatement(Mockito.contains("DROP INDEX"))).thenReturn(dropping)
        val provider = Mockito.mock(ConnectionProvider::class.java)
        `when`(provider.type).thenReturn(DatabaseType.POSTGRES)
        `when`(provider.connect()).thenReturn(postgres)

        assertFailsWith<Exception> { org.drivine.schema.SchemaExecutor(provider).execute(org.drivine.schema.SchemaStatement.Cypher(drop)) }
        val order = inOrder(jdbc, dropping)
        order.verify(jdbc).setSavepoint()
        order.verify(dropping).execute()
        order.verify(jdbc).rollback(savepoint)
        order.verify(jdbc).releaseSavepoint(savepoint)
        verify(jdbc, never()).rollback()
        // A drop sets no workers: only a build does.
        verify(jdbc, never()).prepareStatement(Mockito.contains("set_config"))
    }

    /** The plain drop the schema planner runs again after a refused one is DDL as any other: it takes no savepoint. */
    @Test
    fun `a plain Postgres DROP INDEX in a transaction takes no savepoint`() {
        val postgres = JdbcConnection(jdbc, JdbcResultMapper(), DatabaseType.POSTGRES)
        `when`(jdbc.autoCommit).thenReturn(false)
        val provider = Mockito.mock(ConnectionProvider::class.java)
        `when`(provider.type).thenReturn(DatabaseType.POSTGRES)
        `when`(provider.connect()).thenReturn(postgres)

        org.drivine.schema.SchemaExecutor(provider).execute(org.drivine.schema.SchemaStatement.Cypher("DROP INDEX IF EXISTS person_name"))
        verify(jdbc).prepareStatement(Mockito.contains("DROP INDEX IF EXISTS person_name"))
        verify(jdbc, never()).setSavepoint()
    }

    // ----- A transaction Drivine joins: a Spring or JTA transaction's connection (#724) -----

    /** Runs [block] with what [JdbcConnection] logs at WARN or above, and gives back those messages. */
    private fun warnings(block: () -> Unit): List<String> {
        val logger = LoggerFactory.getLogger(JdbcConnection::class.java) as ch.qos.logback.classic.Logger
        val appender = ListAppender<ILoggingEvent>().also { it.start() }
        logger.addAppender(appender)
        try {
            block()
        } finally {
            logger.detachAppender(appender)
        }
        return appender.list.filter { it.level.isGreaterOrEqual(Level.WARN) }.map { it.formattedMessage }
    }

    @Test
    fun `a transaction on a joined connection begins nothing, commits nothing, rolls back nothing, and leaves auto-commit alone`() {
        connection.joined = true

        warnings {
            connection.startTransaction()
            query("INSERT INTO t VALUES (1)", emptyMap())
            connection.commitTransaction()
            connection.startTransaction()
            connection.rollbackTransaction()
            connection.startTransaction()
            connection.release(null)
        }

        verify(jdbc).prepareStatement("INSERT INTO t VALUES (1)")
        verify(jdbc, never()).commit()
        verify(jdbc, never()).rollback()
        verify(jdbc, never()).autoCommit = Mockito.anyBoolean()
        verify(jdbc).close()
    }

    @Test
    fun `on SQLite a transaction on a joined connection sends no COMMIT or ROLLBACK of its own`() {
        val sqlite = JdbcConnection(jdbc, JdbcResultMapper(), DatabaseType.SQLITE).also { it.joined = true }

        warnings {
            sqlite.startTransaction()
            sqlite.commitTransaction()
            sqlite.startTransaction()
            sqlite.rollbackTransaction()
        }

        verify(jdbc, never()).createStatement()
        verify(jdbc, never()).autoCommit = Mockito.anyBoolean()
    }

    @Test
    fun `a joined transaction that rolls back with no Spring transaction and no JTA registry to mark says so, once for each rollback`() {
        connection.joined = true

        val logged = warnings {
            connection.startTransaction()
            connection.rollbackTransaction()
            connection.startTransaction()
            connection.release(null)
            // A commit marks nothing, and says nothing.
            connection.startTransaction()
            connection.commitTransaction()
        }

        assertEquals(2, logged.size, logged.toString())
        logged.forEach {
            assertContains(it, "could not be marked to roll back")
            assertContains(it, JtaTransactions.REGISTRY)
        }
        verify(jdbc, never()).rollback()
    }

    /**
     * A value of `max_parallel_maintenance_workers` the session set itself is set back with `set_config` after a build
     * with no parallel workers, as the session's own again.
     */
    @Test
    fun `a Postgres session's own parallel workers are set back after an index build with none`() {
        val postgres = postgresReading("2", own = true).apply { noEviction = "its pool cannot close a session for good" }
        `when`(jdbc.autoCommit).thenReturn(true)

        postgres.buildingIndex { }

        verify(read).executeQuery(Mockito.contains("pg_settings"))
        // For the session, not a transaction: outside one, a transaction-local value would end with the statement that set it.
        verify(jdbc, Mockito.times(2)).prepareStatement("SELECT set_config('max_parallel_maintenance_workers', ?, false)")
        verify(statement).setString(1, "0")
        verify(statement).setString(1, "2")
        verify(read, never()).execute(Mockito.contains("RESET"))
    }

    /**
     * A value of `max_parallel_maintenance_workers` the session did not set, from `postgresql.conf`, the role or the
     * database, or the default, is reset after a build with no parallel workers, not set as the session's own, so that the
     * session follows a later reload or `ALTER ROLE` as it did before.
     */
    @Test
    fun `parallel workers a Postgres session did not set are reset after an index build with none, not set as its own`() {
        val postgres = postgresReading("2", own = false).apply { noEviction = "its pool cannot close a session for good" }
        `when`(jdbc.autoCommit).thenReturn(true)

        postgres.buildingIndex { }

        verify(statement).setString(1, "0")
        verify(statement, never()).setString(1, "2")
        verify(read).execute("RESET max_parallel_maintenance_workers")
    }

    /**
     * In a transaction, `max_parallel_maintenance_workers` is set to 0 and back for the transaction alone, whatever the
     * value's source, so that its end undoes both, and a value the transaction set for itself alone (`SET LOCAL`), which
     * shows as the session's too, is not made the session's own after it.
     */
    @Test
    fun `a Postgres index build in a transaction sets parallel workers to none and back for the transaction alone`() {
        val postgres = postgresReading("2", own = false).apply { noEviction = "its connection is a transaction's that Drivine did not begin" }
        `when`(jdbc.autoCommit).thenReturn(false)

        postgres.buildingIndex { }

        verify(jdbc, Mockito.times(2)).prepareStatement("SELECT set_config('max_parallel_maintenance_workers', ?, true)")
        verify(jdbc, never()).prepareStatement("SELECT set_config('max_parallel_maintenance_workers', ?, false)")
        verify(statement).setString(1, "0")
        verify(statement).setString(1, "2")
        verify(read, never()).execute(Mockito.contains("RESET"))
    }

    @Test
    fun `on Postgres a plan the database refuses inside a transaction is none, rolled back to a savepoint so the transaction goes on`() {
        val savepoint = Mockito.mock(java.sql.Savepoint::class.java)
        `when`(jdbc.autoCommit).thenReturn(false)
        `when`(jdbc.setSavepoint()).thenReturn(savepoint)
        `when`(statement.executeQuery()).thenThrow(SQLException("ERROR: syntax error at or near \"DO\"\n  Position: 9"))
        val plan = JdbcConnection(jdbc, JdbcResultMapper(), DatabaseType.POSTGRES)
            .plan(QuerySpecification.withStatement(cypherStatement("MATCH (n) RETURN n")))
        assertEquals(emptyList(), plan.lines)
        assertEquals("the database doesn't plan what it compiles to: ERROR: syntax error at or near \"DO\"", plan.none)
        val order = inOrder(jdbc)
        order.verify(jdbc).setSavepoint()
        order.verify(jdbc).rollback(savepoint)
        order.verify(jdbc).releaseSavepoint(savepoint)
        verify(jdbc, never()).rollback()
    }

    @Test
    fun `on Postgres outside a transaction a plan takes no savepoint, and gives EXPLAIN's rows`() {
        `when`(jdbc.autoCommit).thenReturn(true)
        val meta = Mockito.mock(ResultSetMetaData::class.java)
        `when`(meta.columnCount).thenReturn(1)
        val rows = Mockito.mock(ResultSet::class.java)
        `when`(rows.metaData).thenReturn(meta)
        `when`(rows.next()).thenReturn(true, true, false)
        `when`(rows.getString(1)).thenReturn("Seq Scan on drivine_node n", "  Filter: (labels @> '{}')")
        `when`(statement.executeQuery()).thenReturn(rows)
        val plan = JdbcConnection(jdbc, JdbcResultMapper(), DatabaseType.POSTGRES)
            .plan(QuerySpecification.withStatement(cypherStatement("MATCH (n) RETURN n")))
        assertEquals(listOf("Seq Scan on drivine_node n", "  Filter: (labels @> '{}')"), plan.lines)
        assertEquals(null, plan.none)
        verify(jdbc, never()).setSavepoint()
        val prepared = ArgumentCaptor.forClass(String::class.java)
        verify(jdbc).prepareStatement(prepared.capture())
        assertTrue(prepared.value.startsWith("EXPLAIN "), prepared.value)
    }

    @Test
    fun `on Oracle the plan's PLAN_TABLE rows are deleted after, though DBMS_XPLAN fails`() {
        `when`(statement.execute()).thenReturn(false)
        `when`(statement.executeQuery()).thenThrow(SQLException("ORA-00942: table or view does not exist"))
        val plan = connection.plan(QuerySpecification.withStatement(cypherStatement("MATCH (n) RETURN n")))
        assertEquals("the database doesn't plan what it compiles to: ORA-00942: table or view does not exist", plan.none)
        val prepared = ArgumentCaptor.forClass(String::class.java)
        verify(jdbc, Mockito.times(3)).prepareStatement(prepared.capture())
        val id = Regex("STATEMENT_ID = '([^']+)'").find(prepared.allValues[0])!!.groupValues[1]
        assertEquals("DELETE FROM plan_table WHERE statement_id = ?", prepared.allValues[2])
        verify(statement, Mockito.times(2)).setString(1, id)
        verify(statement).executeUpdate()
    }

    @Test
    fun `on Oracle the plan is DBMS_XPLAN's lines of the statement EXPLAIN PLAN planned, not kept in the driver's cache, and its rows are deleted after`() {
        `when`(statement.execute()).thenReturn(false)
        val rows = Mockito.mock(ResultSet::class.java)
        `when`(rows.next()).thenReturn(true, true, false)
        `when`(rows.getString(1)).thenReturn("Plan hash value: 1", "| Id | Operation |")
        `when`(statement.executeQuery()).thenReturn(rows)
        val plan = connection.plan(QuerySpecification.withStatement(cypherStatement("MATCH (n) RETURN n")))
        assertEquals(listOf("Plan hash value: 1", "| Id | Operation |"), plan.lines)
        assertEquals(null, plan.none)
        val prepared = ArgumentCaptor.forClass(String::class.java)
        verify(jdbc, Mockito.times(3)).prepareStatement(prepared.capture())
        val id = Regex("^EXPLAIN PLAN SET STATEMENT_ID = '([^']+)' FOR ").find(prepared.allValues[0])!!.groupValues[1]
        assertContains(prepared.allValues[1], "DBMS_XPLAN.DISPLAY")
        assertEquals("DELETE FROM plan_table WHERE statement_id = ?", prepared.allValues[2])
        verify(statement, Mockito.times(2)).setString(1, id)
        verify(statement).executeUpdate()
        verify(statement, Mockito.atLeastOnce()).isPoolable = false
    }

    @Test
    fun `a connection lost while planning fails, as a statement's would, rather than give no plan`() {
        `when`(jdbc.autoCommit).thenReturn(true)
        val lost = SQLException("An I/O error occurred while sending to the backend.", "08006")
        `when`(statement.executeQuery()).thenThrow(lost)
        val thrown = assertFailsWith<SQLException> {
            JdbcConnection(jdbc, JdbcResultMapper(), DatabaseType.POSTGRES)
                .plan(QuerySpecification.withStatement(cypherStatement("MATCH (n) RETURN n")))
        }
        assertSame(lost, thrown)
    }

    @Test
    fun `a plan of SQL as it is is refused, as explain refuses it`() {
        val refused = assertFailsWith<DrivineException> { connection.plan(QuerySpecification.withStatement(sqlStatement("SELECT 1 FROM dual"))) }
        assertContains(refused.message!!, "this is SQL already")
        verify(jdbc, never()).prepareStatement(anyString())
    }
}
