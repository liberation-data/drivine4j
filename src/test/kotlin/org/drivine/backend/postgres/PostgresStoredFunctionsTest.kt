package org.drivine.backend.postgres

import org.drivine.connection.DatabaseType
import org.drivine.cypher.store.ddl.PostgresFunctionProbes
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
 * probe that fails not at all (drivine-cypher-spec#400). So is whether it should call `<graph>_list_text`, the module's
 * probe giving a row (drivine-cypher-spec#566). No database is needed: a connection records what it is asked.
 */
class PostgresStoredFunctionsTest {

    /** A graph of its own for each test: what a session found is remembered for the process. */
    private val graph = "Psf_${UUID.randomUUID().toString().replace("-", "").take(12)}"

    @AfterEach
    fun clockBack() {
        PostgresStoredFunctions.clock = System::nanoTime
    }

    /**
     * A session of the user [user] that finds the function where [found], and records each statement it prepares; [error] is
     * thrown in place of a row. Its probe of `<graph>_list_text` gives a row where [found]. Where it has a transaction open
     * ([autoCommit] false), it records each savepoint it sets, rolls back to and releases, as `SAVEPOINT`, `ROLLBACK TO` and
     * `RELEASE`; [savepointError] is thrown in place of setting one, as in a transaction an earlier statement aborted, and
     * [rollbackError] in place of rolling back to one.
     */
    private class Session(
        val found: Boolean,
        val user: String = "app",
        val error: SQLException? = null,
        val autoCommit: Boolean = true,
        val savepointError: SQLException? = null,
        val rollbackError: SQLException? = null,
    ) {
        val statements = mutableListOf<String>()
        private val savepoint = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(java.sql.Savepoint::class.java)) { _, method, _ ->
            throw UnsupportedOperationException(method.name)
        } as java.sql.Savepoint
        private val metaData = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(DatabaseMetaData::class.java)) { _, method, _ ->
            when (method.name) {
                "getURL" -> "jdbc:postgresql://db/app"
                "getUserName" -> user
                else -> throw UnsupportedOperationException(method.name)
            }
        } as DatabaseMetaData
        private val rows = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(ResultSet::class.java)) { _, method, _ ->
            when (method.name) {
                // The fail probe always gives a row, whose value is whether it found the function; the list's text's gives one where it should be called.
                "next" -> statements.last().startsWith("SELECT coalesce(") || found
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
                "getAutoCommit" -> autoCommit
                "setSavepoint" -> savepointError?.let { throw it } ?: savepoint.also { statements += "SAVEPOINT" }
                "rollback" -> rollbackError?.let { throw it } ?: Unit.also { statements += if (args[0] === savepoint) "ROLLBACK TO" else "ROLLBACK ${args[0]}" }
                "releaseSavepoint" -> Unit.also { statements += if (args[0] === savepoint) "RELEASE" else "RELEASE ${args[0]}" }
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

    /** The module's probe of whether a session should call the graph's `<graph>_list_text`. */
    private fun listTextProbe(graph: String) = PostgresFunctionProbes.probes(graph).getValue("listTextStored")

    @Test
    fun `whether a session should call the graph's function of a list's text is its probe giving a row, asked once`() {
        val first = Session(found = true)
        assertTrue(PostgresStoredFunctions.listText(first.connection, graph))
        assertEquals(listOf(listTextProbe(graph)), first.statements)
        val again = Session(found = false)
        assertTrue(PostgresStoredFunctions.listText(again.connection, graph))
        assertEquals(emptyList(), again.statements)

        // No row, as where JIT would compile it on every call: remembered as no, until ABSENT_FOR has passed.
        var now = 0L
        PostgresStoredFunctions.clock = { now }
        val jit = "${graph}_jit"
        assertFalse(PostgresStoredFunctions.listText(Session(found = false).connection, jit))
        val within = Session(found = true)
        assertFalse(PostgresStoredFunctions.listText(within.connection, jit))
        assertEquals(emptyList(), within.statements)
        now += PostgresStoredFunctions.ABSENT_FOR.toNanos()
        assertTrue(PostgresStoredFunctions.listText(Session(found = true).connection, jit))
    }

    @Test
    fun `a probe of the list's text that finds no function is remembered as no, and one that fails otherwise is not remembered`() {
        listOf("42883", "42501").forEachIndexed { i, state ->
            val missing = "${graph}_$i"
            assertFalse(PostgresStoredFunctions.listText(Session(found = true, error = SQLException("no function", state)).connection, missing))
            val after = Session(found = true)
            assertFalse(PostgresStoredFunctions.listText(after.connection, missing))
            assertEquals(emptyList(), after.statements, state)
        }
        val aborted = SQLException("ERROR: current transaction is aborted", "25P02")
        assertFalse(PostgresStoredFunctions.listText(Session(found = true, error = aborted).connection, graph))
        assertTrue(PostgresStoredFunctions.listText(Session(found = true).connection, graph))
    }

    @Test
    fun `in a transaction the probe of the list's text runs within a savepoint, rolled back to where it fails`() {
        val found = Session(found = true, autoCommit = false)
        assertTrue(PostgresStoredFunctions.listText(found.connection, graph))
        assertEquals(listOf("SAVEPOINT", listTextProbe(graph), "RELEASE"), found.statements)

        val missing = Session(found = true, error = SQLException("function does not exist", "42883"), autoCommit = false)
        assertFalse(PostgresStoredFunctions.listText(missing.connection, "${graph}_m"))
        assertEquals(listOf("SAVEPOINT", listTextProbe("${graph}_m"), "ROLLBACK TO"), missing.statements)

        // The fail probe reads the catalog alone, and fails for nothing: no savepoint.
        val fail = Session(found = true, autoCommit = false)
        assertTrue(PostgresStoredFunctions.fail(fail.connection, graph))
        assertEquals(listOf(PostgresStoredFunctions.probe(graph)), fail.statements)
    }

    @Test
    fun `in a transaction a probe of the list's text that fails otherwise, or can't set its savepoint, finds none and is not remembered`() {
        // Failing otherwise: rolled back to its savepoint, and asked again.
        val refused = SQLException("ERROR: canceling statement due to statement timeout", "57014")
        val failed = Session(found = true, error = refused, autoCommit = false)
        assertFalse(PostgresStoredFunctions.listText(failed.connection, graph))
        assertEquals(listOf("SAVEPOINT", listTextProbe(graph), "ROLLBACK TO"), failed.statements)
        assertTrue(PostgresStoredFunctions.listText(Session(found = true).connection, graph))

        // A transaction an earlier statement aborted refuses the savepoint: the probe isn't run, and is asked again.
        val g = "${graph}_a"
        val aborted = SQLException("ERROR: current transaction is aborted", "25P02")
        val abortedSession = Session(found = true, autoCommit = false, savepointError = aborted)
        assertFalse(PostgresStoredFunctions.listText(abortedSession.connection, g))
        assertEquals(emptyList(), abortedSession.statements)
        assertTrue(PostgresStoredFunctions.listText(Session(found = true).connection, g))

        // A rollback to the savepoint that fails too: still none; a missing function is still remembered as none.
        val m = "${graph}_rb"
        val missing = Session(
            found = true, autoCommit = false,
            error = SQLException("function does not exist", "42883"), rollbackError = SQLException("connection lost", "08006"),
        )
        assertFalse(PostgresStoredFunctions.listText(missing.connection, m))
        val after = Session(found = true)
        assertFalse(PostgresStoredFunctions.listText(after.connection, m))
        assertEquals(emptyList(), after.statements)
    }

    @Test
    fun `a session found not to call the function of a list's text is asked again once the graph is ensured`() {
        assertFalse(PostgresStoredFunctions.listText(Session(found = false).connection, graph))
        PostgresStoredFunctions.ensured(graph)
        val again = Session(found = true)
        assertTrue(PostgresStoredFunctions.listText(again.connection, graph))
        assertEquals(listOf(listTextProbe(graph)), again.statements)
    }

    @Test
    fun `what a session found of one function is no answer for the other`() {
        assertTrue(PostgresStoredFunctions.fail(Session(found = true).connection, graph))
        val listText = Session(found = false)
        assertFalse(PostgresStoredFunctions.listText(listText.connection, graph))
        assertEquals(listOf(listTextProbe(graph)), listText.statements)
    }

    @Test
    fun `a compiled statement that finds the function of a list's text gone, or refused, has the next asked again`() {
        assertTrue(PostgresStoredFunctions.listText(Session(found = true).connection, graph))
        run(SQLException("ERROR: function ${graph.lowercase()}_list_text(jsonb) does not exist", "42883"), cypher = true)
        assertFalse(PostgresStoredFunctions.listText(Session(found = false).connection, graph))

        val revoked = "${graph}_r"
        assertTrue(PostgresStoredFunctions.listText(Session(found = true).connection, revoked))
        run(SQLException("ERROR: permission denied for function ${revoked.lowercase()}_list_text", "42501"), cypher = true, on = revoked)
        assertFalse(PostgresStoredFunctions.listText(Session(found = false).connection, revoked))
    }

    /** Runs a statement on [graph] that fails with [error], compiled from Cypher where [cypher]. */
    private fun run(error: SQLException, cypher: Boolean, on: String = graph) {
        val jdbc = Mockito.mock(Connection::class.java)
        val statement = Mockito.mock(PreparedStatement::class.java)
        `when`(jdbc.prepareStatement(anyString())).thenReturn(statement)
        `when`(statement.execute()).thenThrow(error)
        val connection = JdbcConnection(jdbc, JdbcResultMapper(), DatabaseType.POSTGRES, on)
        val spec = QuerySpecification.withStatement(if (cypher) cypherStatement("MATCH (n) RETURN n") else sqlStatement("SELECT 1"))
        val thrown = assertFailsWith<Exception> { connection.query(spec) }
        // As it is, or as the graph's needing ensuring where the function is one the store layout makes.
        assertSame(error, thrown as? SQLException ?: thrown.cause)
    }
}
