package org.drivine.sqlite

import com.zaxxer.hikari.HikariDataSource
import org.drivine.DrivineException
import org.drivine.connection.DatabaseType
import org.drivine.connection.JdbcConnection
import org.drivine.connection.JdbcConnectionProvider
import org.drivine.mapper.JdbcResultMapper
import org.drivine.query.QuerySpecification
import org.drivine.query.sqlStatement
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Proxy
import java.nio.file.Files
import java.sql.DriverManager
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNotSame
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * A SQLite connection's account of its transaction is SQLite's own, after whatever a begin, a commit, a rollback or a
 * statement gave: a transaction SQLite rolled back itself is refused the rest of its statements and its commit until it
 * is rolled back, a `BEGIN` turned away leaves no transaction taken to be open, and a connection is never given back to
 * its pool inside a transaction, nor committing nothing of itself outside one.
 */
class SqliteTransactionStateTest {

    private val path = Files.createTempDirectory("drivine-sqlite-state").resolve("state.db").toString()
    private val providers = mutableListOf<JdbcConnectionProvider>()

    /** A pool of one connection over the file, so the connection given back is the one the next caller has. */
    private fun provider(busyTimeoutMillis: Int? = null): JdbcConnectionProvider =
        JdbcConnectionProvider.sqlite("state", path, poolMax = 1, busyTimeoutMillis = busyTimeoutMillis).also { providers += it }

    @AfterEach
    fun end() = providers.forEach { it.end() }

    private fun run(connection: org.drivine.connection.Connection, sql: String) = connection.query(QuerySpecification.withStatement(sqlStatement(sql)))
    private fun insert(connection: org.drivine.connection.Connection, v: String) =
        connection.query(QuerySpecification.withStatement(sqlStatement("INSERT INTO t (v) VALUES (\$v)")).bind(mapOf("v" to v)))

    /** The values of `t` as committed to the file, read on a connection of its own, outside Drivine. */
    private fun written(): List<String> = DriverManager.getConnection("jdbc:sqlite:$path").use { raw ->
        raw.createStatement().use { statement ->
            statement.executeQuery("SELECT v FROM t ORDER BY rowid").use { rows -> generateSequence { if (rows.next()) rows.getString(1) else null }.toList() }
        }
    }

    /** `t`, and a trigger that has SQLite roll back the transaction an insert of 'abort' is made in. */
    private fun tables(provider: JdbcConnectionProvider) = provider.connect().let { connection ->
        try {
            run(connection, "CREATE TABLE t (v TEXT)")
            run(connection, "CREATE TRIGGER t_abort BEFORE INSERT ON t WHEN NEW.v = 'abort' BEGIN SELECT RAISE(ROLLBACK, 'aborted'); END")
        } finally {
            connection.release()
        }
    }

    /** Whether the pooled connection [connection] commits each statement, and SQLite has no transaction open on it. */
    private fun assertClean(connection: java.sql.Connection) {
        assertTrue(connection.autoCommit, "the driver commits each statement")
        connection.createStatement().use { it.execute("BEGIN IMMEDIATE"); it.execute("ROLLBACK") }
    }

    private fun failureOf(block: () -> Unit): Throwable = assertFails(block)

    @Test
    fun `a write after SQLite rolled the transaction back itself is refused, and so is its commit, until it is rolled back`() {
        val provider = provider()
        tables(provider)
        val connection = provider.connect()
        try {
            connection.startTransaction()
            insert(connection, "a")
            assertTrue(failureOf { insert(connection, "abort") }.message.orEmpty().contains("aborted"))

            val later = failureOf { insert(connection, "after") }
            assertIs<DrivineException>(later)
            assertTrue(later.message.orEmpty().contains("rolled back by SQLite"), later.message)
            assertTrue(later.message.orEmpty().contains("aborted"), later.message)
            assertTrue(later.rootCause?.message.orEmpty().contains("aborted"))
            assertTrue(failureOf { run(connection, "SELECT v FROM t") }.message.orEmpty().contains("rolled back by SQLite"), "a read too")
            assertEquals(emptyList(), written())

            assertTrue(failureOf { connection.commitTransaction() }.message.orEmpty().contains("rolled back by SQLite"))
            assertTrue(assertFailsWith<DrivineException> { connection.startTransaction() }.message.orEmpty().contains("rolled back by SQLite"))
            assertEquals(emptyList(), written())

            connection.rollbackTransaction()
            assertEquals(emptyList(), written())

            connection.startTransaction()
            insert(connection, "ok")
            connection.commitTransaction()
        } finally {
            connection.release()
        }
        assertEquals(listOf("ok"), written())
        provider.nativeDriver.connection.use(::assertClean)
    }

    @Test
    fun `a full disk that ends the transaction (SQLITE_FULL) refuses the rest of it`() {
        val provider = provider()
        tables(provider)
        val connection = provider.connect()
        try {
            val pages = (run(connection, "PRAGMA page_count").single() as Number).toLong()
            run(connection, "PRAGMA max_page_count = ${pages + 2}")
            connection.startTransaction()
            insert(connection, "a")
            assertTrue(failureOf { insert(connection, "x".repeat(1_000_000)) }.message.orEmpty().contains("full"))
            assertTrue(failureOf { insert(connection, "after") }.message.orEmpty().contains("rolled back by SQLite"))
            assertTrue(failureOf { connection.commitTransaction() }.message.orEmpty().contains("rolled back by SQLite"))
            connection.rollbackTransaction()
            run(connection, "PRAGMA max_page_count = 1073741823")
        } finally {
            connection.release()
        }
        assertEquals(emptyList(), written())
    }

    @Test
    fun `SQLite ending the transaction as a row is read, not as the statement runs, refuses the rest of it alike`() {
        val provider = provider()
        tables(provider)
        // A function that, at its second row, writes what the trigger rolls the whole transaction back for.
        fun abortingAtTwo(driver: java.sql.Connection) {
            val sqlite = driver.unwrap(org.sqlite.SQLiteConnection::class.java)
            org.sqlite.Function.create(sqlite, "abort_at_two", object : org.sqlite.Function() {
                override fun xFunc() {
                    if (value_int(0) == 2) sqlite.createStatement().use { it.execute("INSERT INTO t (v) VALUES ('abort')") }
                    result(value_int(0))
                }
            })
        }
        val select = "SELECT abort_at_two(column1) FROM (VALUES (1), (2), (3))"

        // The statement runs, and gives its first row, before the second row's step fails.
        DriverManager.getConnection("jdbc:sqlite:$path").use { raw ->
            abortingAtTwo(raw)
            raw.autoCommit = false
            raw.prepareStatement(select).use { statement ->
                assertTrue(statement.execute())
                statement.resultSet.use { rows ->
                    assertTrue(rows.next())
                    assertFails { rows.next() }
                }
            }
            runCatching { raw.rollback() }
        }

        val connection = provider.connect() as JdbcConnection
        try {
            connection.onDriver(::abortingAtTwo)
            connection.startTransaction()
            insert(connection, "a")
            assertFails { run(connection, select) }
            assertTrue(failureOf { insert(connection, "after") }.message.orEmpty().contains("rolled back by SQLite"))
            assertTrue(failureOf { connection.commitTransaction() }.message.orEmpty().contains("rolled back by SQLite"))
            connection.rollbackTransaction()
            insert(connection, "ok")
        } finally {
            connection.release()
        }
        assertEquals(listOf("ok"), written())
    }

    @Test
    fun `a connection released without a rollback after SQLite ended its transaction goes back to its pool in none`() {
        val provider = provider()
        tables(provider)
        val connection = provider.connect()
        connection.startTransaction()
        insert(connection, "a")
        assertFails { insert(connection, "abort") }
        connection.release()
        provider.connect().let { next ->
            try {
                insert(next, "ok")
            } finally {
                next.release()
            }
        }
        assertEquals(listOf("ok"), written())
        provider.nativeDriver.connection.use(::assertClean)
    }

    @Test
    fun `a rollback that finds the transaction ended, where no statement of it said so, fails saying so`() {
        val provider = provider()
        tables(provider)
        val connection = provider.connect() as JdbcConnection
        try {
            connection.startTransaction()
            insert(connection, "a")
            // Ended behind the connection's back: no failure of a statement of its own told it so.
            connection.onDriver { driver -> driver.createStatement().use { it.execute("ROLLBACK") } }
            val failure = assertFailsWith<DrivineException> { connection.rollbackTransaction() }
            assertTrue(failure.message.orEmpty().contains("had ended before it was rolled back"), failure.message)
            assertFailsWith<DrivineException> { connection.rollbackTransaction() }
        } finally {
            connection.release()
        }
        assertEquals(emptyList(), written())
        provider.nativeDriver.connection.use(::assertClean)
    }

    @Test
    fun `a BEGIN turned away by another writer's lock leaves no transaction taken to be open, and the next begin opens one`() {
        val provider = provider(busyTimeoutMillis = 0)
        tables(provider)
        val connection = provider.connect() as JdbcConnection
        try {
            DriverManager.getConnection("jdbc:sqlite:$path").use { holder ->
                holder.createStatement().use { it.execute("BEGIN IMMEDIATE") }
                assertTrue(failureOf { connection.startTransaction() }.message.orEmpty().contains("SQLITE_BUSY"))
                assertTrue(connection.onDriver { it.autoCommit }, "the driver commits each statement, as SQLite does")
                holder.createStatement().use { it.execute("ROLLBACK") }
            }
            connection.startTransaction()
            insert(connection, "a")
            assertEquals(emptyList(), written(), "written in a transaction, not committed as it ran")
            connection.rollbackTransaction()
        } finally {
            connection.release()
        }
        assertEquals(emptyList(), written())
    }

    @Test
    fun `a connection whose BEGIN was turned away goes back to its pool committing each statement`() {
        val provider = provider(busyTimeoutMillis = 0)
        tables(provider)
        DriverManager.getConnection("jdbc:sqlite:$path").use { holder ->
            holder.createStatement().use { it.execute("BEGIN IMMEDIATE") }
            provider.connect().let { connection ->
                assertFails { connection.startTransaction() }
                connection.release()
            }
            holder.createStatement().use { it.execute("ROLLBACK") }
        }
        provider.nativeDriver.connection.use(::assertClean)
    }

    /**
     * A connection of [provider]'s pool whose `ROLLBACK` statements fail, [failing] times, with SQLite still in the
     * transaction: as an I/O error can. It is closed out of the pool where its own close is asked for.
     */
    private fun failingRollbacks(provider: JdbcConnectionProvider, failing: Int): Pair<JdbcConnection, java.sql.Connection> {
        val pooled = provider.nativeDriver.connection
        var left = failing
        fun statement(real: java.sql.Statement): java.sql.Statement =
            Proxy.newProxyInstance(javaClass.classLoader, arrayOf(java.sql.Statement::class.java)) { _, method, args ->
                if (method.name == "execute" && (args?.firstOrNull() as? String)?.trim()?.uppercase() == "ROLLBACK" && left > 0) {
                    left--
                    throw java.sql.SQLException("the rollback failed")
                }
                try {
                    method.invoke(real, *(args ?: emptyArray()))
                } catch (e: InvocationTargetException) {
                    throw e.targetException
                }
            } as java.sql.Statement
        val failingConnection = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(java.sql.Connection::class.java)) { _, method, args ->
            try {
                val result = method.invoke(pooled, *(args ?: emptyArray()))
                if (method.name == "createStatement") statement(result as java.sql.Statement) else result
            } catch (e: InvocationTargetException) {
                throw e.targetException
            }
        } as java.sql.Connection
        val connection = JdbcConnection(failingConnection, JdbcResultMapper(), DatabaseType.SQLITE)
        connection.evictor = { (provider.nativeDriver as HikariDataSource).evictConnection(pooled) }
        return connection to pooled.unwrap(java.sql.Connection::class.java)
    }

    @Test
    fun `a rollback that fails as the connection is given back closes it, and never commits what the transaction wrote`() {
        val provider = provider()
        tables(provider)
        val (connection, physical) = failingRollbacks(provider, Int.MAX_VALUE)
        connection.startTransaction()
        insert(connection, "a")
        connection.release()
        assertEquals(emptyList(), written())
        assertTrue(physical.isClosed, "closed, not handed out inside its transaction")
        provider.nativeDriver.connection.use { next ->
            assertNotSame(physical, next.unwrap(java.sql.Connection::class.java))
            assertClean(next)
        }
    }

    @Test
    fun `a rollback that fails with the transaction still open leaves it open, for the release to roll back`() {
        val provider = provider()
        tables(provider)
        val (connection, physical) = failingRollbacks(provider, 1)
        connection.startTransaction()
        insert(connection, "a")
        assertTrue(failureOf { connection.rollbackTransaction() }.message.orEmpty().contains("the rollback failed"))
        assertFailsWith<DrivineException> { connection.startTransaction() }
        connection.release()
        assertEquals(emptyList(), written())
        provider.nativeDriver.connection.use { next ->
            assertSame(physical, next.unwrap(java.sql.Connection::class.java), "given back healthy, not closed")
            assertClean(next)
        }
    }

    @Test
    fun `a commit SQLite refuses, released at once, is rolled back and the connection goes back in no transaction`() {
        val provider = provider()
        provider.connect().let { connection ->
            run(connection, "CREATE TABLE parent (id INTEGER PRIMARY KEY)")
            run(connection, "CREATE TABLE t (v TEXT, parent INTEGER REFERENCES parent (id) DEFERRABLE INITIALLY DEFERRED)")
            connection.release()
        }
        provider.connect().let { connection ->
            connection.startTransaction()
            run(connection, "INSERT INTO t (v, parent) VALUES ('orphan', 1)")
            assertFails { connection.commitTransaction() }
            connection.release()
        }
        assertEquals(emptyList(), written())
        provider.nativeDriver.connection.use(::assertClean)
        provider.connect().let { connection ->
            connection.startTransaction()
            run(connection, "INSERT INTO parent (id) VALUES (1)")
            run(connection, "INSERT INTO t (v, parent) VALUES ('child', 1)")
            connection.commitTransaction()
            connection.release()
        }
        assertEquals(listOf("child"), written())
    }

    @Test
    fun `a transaction a statement's own BEGIN opened is rolled back as the connection is given back`() {
        val provider = provider()
        tables(provider)
        provider.connect().let { connection ->
            run(connection, "BEGIN")
            insert(connection, "a")
            assertTrue(failureOf { connection.startTransaction() }.message.orEmpty().contains("within a transaction"))
            connection.release()
        }
        assertEquals(emptyList(), written())
        provider.nativeDriver.connection.use(::assertClean)
    }

    @Test
    fun `a transaction a statement's own SAVEPOINT opened, or a BEGIN after a comment, is rolled back as the connection is given back`() {
        val provider = provider()
        tables(provider)
        for (begin in listOf("SAVEPOINT s", "/* a note */ BEGIN", "-- a note\nBEGIN")) {
            provider.connect().let { connection ->
                run(connection, begin)
                insert(connection, "a")
                connection.release()
            }
            assertEquals(emptyList(), written(), begin)
            provider.nativeDriver.connection.use(::assertClean)
        }
    }

    @Test
    fun `a statement that opens with a long run of whitespace or comments runs, read for whether it begins a transaction`() {
        val provider = provider()
        val connection = provider.connect()
        try {
            assertEquals(1, run(connection, " ".repeat(100_000) + "SELECT 1 AS one").size)
            assertEquals(1, run(connection, "-- a note\n".repeat(20_000) + "SELECT 1 AS one").size)
        } finally {
            connection.release()
        }
    }

    @Test
    fun `a statement's own COMMIT ends the transaction, and a later failure is not blamed on SQLite`() {
        val provider = provider()
        tables(provider)
        provider.connect().let { connection ->
            try {
                connection.startTransaction()
                insert(connection, "a")
                run(connection, "COMMIT")
                // Outside a transaction, the trigger's rollback fails only its own statement: the next runs.
                val failure = failureOf { insert(connection, "abort") }
                assertTrue(failure.message.orEmpty().contains("aborted"))
                assertFalse(failure.message.orEmpty().contains("rolled back by SQLite"))
                insert(connection, "b")
                assertTrue(failureOf { connection.commitTransaction() }.message.orEmpty().contains("no transaction to commit"))
            } finally {
                connection.release()
            }
        }
        assertEquals(listOf("a", "b"), written())
        provider.nativeDriver.connection.use(::assertClean)
    }

    @Test
    fun `a statement's own ROLLBACK ends the transaction, and the next begins as it should`() {
        val provider = provider()
        tables(provider)
        provider.connect().let { connection ->
            try {
                connection.startTransaction()
                insert(connection, "a")
                run(connection, "ROLLBACK")
                connection.startTransaction()
                insert(connection, "b")
                assertEquals(emptyList(), written(), "written in a transaction, not committed as it ran")
                connection.commitTransaction()
            } finally {
                connection.release()
            }
        }
        assertEquals(listOf("b"), written())
    }

    /**
     * The driver prepares a string's first statement and runs only that: a `BEGIN` or `COMMIT` after it, which the check
     * for transaction control does not read, never runs. Pinned, so a driver that ran the rest fails here rather than
     * leaving a transaction open on a pooled connection, or committing one Drivine takes to be open.
     */
    @Test
    fun `a statement after the first in a string, a BEGIN or a COMMIT, is not run`() {
        val provider = provider()
        tables(provider)
        provider.connect().let { connection ->
            try {
                run(connection, "INSERT INTO t (v) VALUES ('a'); BEGIN")
                // Committed as it ran: a BEGIN that had run would hold the next insert uncommitted.
                insert(connection, "b")
                assertEquals(listOf("a", "b"), written())
                connection.startTransaction()
                insert(connection, "c")
                run(connection, "SELECT 1 AS one; COMMIT")
                assertEquals(listOf("a", "b"), written(), "nothing of the transaction committed")
                connection.rollbackTransaction()
                run(connection, "SELECT 1 AS one; INSERT INTO t (v) VALUES ('d'); BEGIN")
                insert(connection, "e")
                assertEquals(listOf("a", "b", "e"), written())
            } finally {
                connection.release()
            }
        }
        provider.nativeDriver.connection.use(::assertClean)
    }

    @Test
    fun `a SQLite provider's connections can be closed out of the pool`() {
        val provider = provider()
        val connection = provider.connect() as JdbcConnection
        try {
            assertNotNull(connection.evictor)
        } finally {
            connection.release()
        }
    }
}
