package org.drivine.backend.sqlite

import org.drivine.connection.JdbcConnection
import org.drivine.connection.JdbcConnectionProvider
import org.drivine.query.QuerySpecification
import org.drivine.query.sqlStatement
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.sql.SQLException
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * [SqliteIndexedSearch]'s paths through a catch-up that fails, on one connection, the catch-up's statements given here: each
 * leaves the connection as it found it, committing each statement or in the caller's transaction, with its busy timeout back.
 * `t` stands for the FTS5 table the catch-up writes.
 */
class SqliteIndexedSearchTest {

    @TempDir
    lateinit var directory: Path

    private lateinit var provider: JdbcConnectionProvider
    private lateinit var connection: JdbcConnection

    @BeforeEach
    fun open() {
        provider = JdbcConnectionProvider.sqlite("search", directory.resolve("search.db").toString(), graphName = "g")
        connection = provider.connect() as JdbcConnection
        driver { it.createStatement().use { s -> s.execute("CREATE TABLE t (x)") } }
    }

    @AfterEach
    fun close() {
        connection.release()
        provider.end()
    }

    private fun <T> driver(block: (java.sql.Connection) -> T): T = connection.onDriver(block)

    /** A statement whose one row is [value]: the search's rows are its, untransformed. */
    @Suppress("UNCHECKED_CAST")
    private fun rowsOf(value: String, from: String? = null): QuerySpecification<Map<*, *>> =
        QuerySpecification.withStatement(sqlStatement("SELECT '$value'" + (from?.let { " FROM $it" } ?: ""))) as QuerySpecification<Map<*, *>>

    private fun search(behind: Int, catchUp: List<String>, cannotWrite: Boolean): String {
        val rows = SqliteIndexedSearch("SELECT $behind", catchUp, rowsOf("indexed"), rowsOf("unindexed"), { cannotWrite }).rows(connection)
        return rows.single().toString()
    }

    private fun written(): Long = driver { it.createStatement().use { s -> s.executeQuery("SELECT COUNT(*) FROM t").use { r -> r.next(); r.getLong(1) } } }

    private fun busyTimeout(): Long = driver { it.createStatement().use { s -> s.executeQuery("PRAGMA busy_timeout").use { r -> r.next(); r.getLong(1) } } }

    /** Whether SQLite holds a transaction open on the connection: a `BEGIN` then fails. */
    private fun inTransaction(): Boolean = driver { d ->
        val begun = runCatching { d.createStatement().use { it.execute("BEGIN") } }
        if (begun.isSuccess) d.createStatement().use { it.execute("ROLLBACK") }
        begun.isFailure
    }

    /** Left committing each statement, with no transaction open and its busy timeout back. */
    private fun assertLeftAsFound() {
        assertTrue(driver { it.autoCommit })
        assertFalse(inTransaction(), "a transaction was left open")
        assertEquals(SqliteDataSource.DEFAULT_BUSY_TIMEOUT.toLong(), busyTimeout())
    }

    private val failing = "INSERT INTO missing VALUES (1)"

    @Test
    fun `a table not behind is read with no catch-up`() {
        assertEquals("indexed", search(behind = 0, catchUp = listOf(failing), cannotWrite = false))
        assertLeftAsFound()
    }

    @Test
    fun `a catch-up that can't write is rolled back, and the search runs without the index in its own transaction`() {
        assertEquals("unindexed", search(behind = 1, catchUp = listOf("INSERT INTO t VALUES (1)", failing), cannotWrite = true))
        assertEquals(0, written())
        assertLeftAsFound()
    }

    @Test
    fun `a catch-up's hard failure fails the search, and its own transaction is rolled back`() {
        assertFailsWith<SQLException> { search(behind = 1, catchUp = listOf("INSERT INTO t VALUES (1)", failing), cannotWrite = false) }
        assertEquals(0, written())
        assertLeftAsFound()
    }

    @Test
    fun `where a failure to write has ended the search's own transaction, it runs without the index in a new one`() {
        assertEquals("unindexed", search(behind = 1, catchUp = listOf("INSERT INTO t VALUES (1)", "ROLLBACK", failing), cannotWrite = true))
        assertEquals(0, written())
        assertLeftAsFound()
    }

    @Test
    fun `in a caller's transaction a catch-up that can't write is rolled back to its savepoint, and the transaction goes on`() {
        connection.startTransaction()
        driver { it.createStatement().use { s -> s.execute("INSERT INTO t VALUES (0)") } }
        assertEquals("unindexed", search(behind = 1, catchUp = listOf("INSERT INTO t VALUES (1)", failing), cannotWrite = true))
        assertEquals(1, written(), "the caller's write is kept, the catch-up's undone")
        assertFalse(driver { it.autoCommit })
        assertNoSavepointLeft()
        connection.rollbackTransaction()
        assertEquals(0, written(), "the search committed nothing of the caller's")
        assertLeftAsFound()
    }

    @Test
    fun `in a caller's transaction a catch-up's hard failure fails the search, and the transaction goes on`() {
        connection.startTransaction()
        driver { it.createStatement().use { s -> s.execute("INSERT INTO t VALUES (0)") } }
        assertFailsWith<SQLException> { search(behind = 1, catchUp = listOf("INSERT INTO t VALUES (1)", failing), cannotWrite = false) }
        assertEquals(1, written())
        assertNoSavepointLeft()
        assertEquals(SqliteDataSource.DEFAULT_BUSY_TIMEOUT.toLong(), busyTimeout())
        connection.commitTransaction()
        assertEquals(1, written())
        assertLeftAsFound()
    }

    @Test
    fun `where a failure to write has ended a caller's transaction, the search fails, and so does the next until it is rolled back`() {
        connection.startTransaction()
        assertFailsWith<SQLException> { search(behind = 1, catchUp = listOf("ROLLBACK", failing), cannotWrite = true) }
        val next = assertFailsWith<org.drivine.DrivineException> { search(behind = 0, catchUp = emptyList(), cannotWrite = false) }
        assertContains(next.message.orEmpty(), "rolled back by SQLite")
        connection.rollbackTransaction()
        // Its busy timeout back too.
        assertLeftAsFound()
    }

    private fun failingSearch(): SqliteIndexedSearch = SqliteIndexedSearch(
        "SELECT 1", listOf("INSERT INTO t VALUES (1)"), rowsOf("indexed", from = "missing"), rowsOf("unindexed"), { false },
    )

    @Test
    fun `a search's own statement that fails rolls back its transaction and its catch-up, and the connection is left as found`() {
        assertFailsWith<SQLException> { failingSearch().rows(connection) }
        assertEquals(0, written())
        assertLeftAsFound()
    }

    @Test
    fun `in a caller's transaction a search's own statement that fails rolls back to its savepoint, and the transaction goes on`() {
        connection.startTransaction()
        driver { it.createStatement().use { s -> s.execute("INSERT INTO t VALUES (0)") } }
        assertFailsWith<SQLException> { failingSearch().rows(connection) }
        assertEquals(1, written(), "the caller's write is kept, the catch-up's undone")
        assertNoSavepointLeft()
        assertTrue(inTransaction(), "the caller's transaction is still open")
        driver { it.createStatement().use { s -> s.execute("INSERT INTO t VALUES (2)") } }
        assertEquals(2, written())
        connection.rollbackTransaction()
        assertEquals(0, written(), "nothing was committed")
        assertLeftAsFound()
    }

    @Test
    fun `a behind that fails fails the search and leaves the connection as found`() {
        val search = SqliteIndexedSearch("SELECT * FROM missing", listOf(failing), rowsOf("indexed"), rowsOf("unindexed"), { true })
        assertFailsWith<SQLException> { search.rows(connection) }
        assertLeftAsFound()
    }

    private fun assertNoSavepointLeft() {
        val released = runCatching { driver { it.createStatement().use { s -> s.execute("RELEASE drivine_search") } } }
        assertContains(released.exceptionOrNull()?.message.orEmpty(), "no such savepoint")
    }
}
