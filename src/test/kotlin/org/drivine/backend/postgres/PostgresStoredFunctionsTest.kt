package org.drivine.backend.postgres

import org.drivine.connection.DatabaseType
import org.drivine.connection.JdbcConnection
import org.drivine.mapper.JdbcResultMapper
import org.drivine.query.QuerySpecification
import org.drivine.query.cypherStatement
import org.drivine.query.sqlStatement
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.mockito.ArgumentMatchers.anyString
import org.mockito.Mockito
import org.mockito.Mockito.`when`
import java.lang.reflect.Proxy
import java.sql.Connection
import java.sql.DatabaseMetaData
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.sql.SQLException
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * Whether a Postgres session may call the graph's `<graph>_fail` is asked once and remembered: a store that has it until a
 * statement finds it gone, one that has none for [PostgresStoredFunctions.ABSENT_FOR] or until the graph is ensured, and a
 * probe that fails not at all (drivine-cypher-spec#400). No database is needed: a connection records what it is asked.
 */
class PostgresStoredFunctionsTest {

    /** A graph of its own for each test: what a session found is remembered for the process. */
    private val graph = "Psf_${UUID.randomUUID().toString().replace("-", "").take(12)}"

    @AfterEach
    fun clockBack() {
        PostgresStoredFunctions.clock = System::nanoTime
    }

    /** A session of the user [user] that finds the function where [found], and records each statement it prepares; [error] is thrown in place of a row. */
    private class Session(val found: Boolean, val user: String = "app", val error: SQLException? = null) {
        val statements = mutableListOf<String>()
        private val metaData = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(DatabaseMetaData::class.java)) { _, method, _ ->
            when (method.name) {
                "getURL" -> "jdbc:postgresql://db/app"
                "getUserName" -> user
                else -> throw UnsupportedOperationException(method.name)
            }
        } as DatabaseMetaData
        private val rows = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(ResultSet::class.java)) { _, method, _ ->
            when (method.name) {
                "next" -> true
                "getBoolean" -> found
                "close" -> Unit
                else -> throw UnsupportedOperationException(method.name)
            }
        } as ResultSet
        private val statement = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(PreparedStatement::class.java)) { _, method, _ ->
            when (method.name) {
                "executeQuery" -> error?.let { throw it } ?: rows
                "close" -> Unit
                else -> throw UnsupportedOperationException(method.name)
            }
        } as PreparedStatement
        val connection = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(Connection::class.java)) { _, method, args ->
            when (method.name) {
                "getMetaData" -> metaData
                "prepareStatement" -> statement.also { statements += args[0] as String }
                else -> throw UnsupportedOperationException(method.name)
            }
        } as Connection
    }

    @Test
    fun `a session found to have the function is not asked again, and one of another user is asked of its own`() {
        val first = Session(found = true)
        assertTrue(PostgresStoredFunctions.fail(first.connection, graph))
        assertEquals(listOf(PostgresStoredFunctions.probe(graph)), first.statements)
        val again = Session(found = false)
        assertTrue(PostgresStoredFunctions.fail(again.connection, graph))
        assertEquals(emptyList(), again.statements)
        // Another user may not execute it: asked of its own.
        val other = Session(found = false, user = "reader")
        assertFalse(PostgresStoredFunctions.fail(other.connection, graph))
        assertEquals(1, other.statements.size)
    }

    @Test
    fun `a session found to have none is asked again once ABSENT_FOR has passed, or the graph is ensured`() {
        var now = 0L
        PostgresStoredFunctions.clock = { now }
        assertFalse(PostgresStoredFunctions.fail(Session(found = false).connection, graph))
        val within = Session(found = true)
        assertFalse(PostgresStoredFunctions.fail(within.connection, graph))
        assertEquals(emptyList(), within.statements)
        now += PostgresStoredFunctions.ABSENT_FOR.toNanos()
        assertTrue(PostgresStoredFunctions.fail(Session(found = true).connection, graph))

        val ensured = "${graph}_e"
        assertFalse(PostgresStoredFunctions.fail(Session(found = false).connection, ensured))
        PostgresStoredFunctions.ensured(ensured)
        assertTrue(PostgresStoredFunctions.fail(Session(found = true).connection, ensured))
    }

    @Test
    fun `a probe that fails, as in a transaction an earlier statement aborted, finds none and is not remembered`() {
        val aborted = SQLException("ERROR: current transaction is aborted", "25P02")
        assertFalse(PostgresStoredFunctions.fail(Session(found = true, error = aborted).connection, graph))
        assertTrue(PostgresStoredFunctions.fail(Session(found = true).connection, graph))
    }

    @Test
    fun `a compiled statement that finds the function gone has the next asked again, and one missing another function doesn't`() {
        assertTrue(PostgresStoredFunctions.fail(Session(found = true).connection, graph))
        // Another function missing, or plain SQL naming this one, leaves what was found.
        run(SQLException("ERROR: function ${graph}_era(jsonb) does not exist", "42883"), cypher = true)
        run(SQLException("ERROR: function ${graph}_fail(text) does not exist", "42883"), cypher = false)
        assertTrue(PostgresStoredFunctions.fail(Session(found = false).connection, graph))
        // A compiled statement that calls it, dropped since: Postgres folds the graph's name to lower case.
        run(SQLException("ERROR: function ${graph.lowercase()}_fail(text) does not exist", "42883"), cypher = true)
        assertFalse(PostgresStoredFunctions.fail(Session(found = false).connection, graph))
    }

    @Test
    fun `a compiled statement refused EXECUTE on the function has the next asked again, and one refused a table doesn't`() {
        assertTrue(PostgresStoredFunctions.fail(Session(found = true).connection, graph))
        // Refused something else, or another graph's function whose name begins with this one's, leaves what was found.
        run(SQLException("ERROR: permission denied for table ${graph.lowercase()}_node", "42501"), cypher = true)
        run(SQLException("ERROR: permission denied for function ${graph.lowercase()}_fail_fail", "42501"), cypher = true)
        assertTrue(PostgresStoredFunctions.fail(Session(found = false).connection, graph))
        // Its EXECUTE revoked since: Postgres names it without its arguments.
        run(SQLException("ERROR: permission denied for function ${graph.lowercase()}_fail", "42501"), cypher = true)
        assertFalse(PostgresStoredFunctions.fail(Session(found = false).connection, graph))
    }

    /** Runs a statement on [graph] that fails with [error], compiled from Cypher where [cypher]. */
    private fun run(error: SQLException, cypher: Boolean) {
        val jdbc = Mockito.mock(Connection::class.java)
        val statement = Mockito.mock(PreparedStatement::class.java)
        `when`(jdbc.prepareStatement(anyString())).thenReturn(statement)
        `when`(statement.execute()).thenThrow(error)
        val connection = JdbcConnection(jdbc, JdbcResultMapper(), DatabaseType.POSTGRES, graph)
        val spec = QuerySpecification.withStatement(if (cypher) cypherStatement("MATCH (n) RETURN n") else sqlStatement("SELECT 1"))
        assertSame(error, assertFailsWith<SQLException> { connection.query(spec) })
    }
}
