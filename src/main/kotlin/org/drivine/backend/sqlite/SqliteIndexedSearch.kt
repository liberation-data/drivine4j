package org.drivine.backend.sqlite

import org.drivine.connection.Connection
import org.drivine.connection.JdbcConnection
import org.drivine.query.QuerySpecification

/**
 * A full-text search through the FTS5 table of a full-text index on SQLite (liberation-data/drivine-cypher-spec#834), as the
 * shared module's README says each library runs it ("Full-text search"): [behind], then [catchUp] only where it gives 1, then
 * [indexed], all on one connection and in one snapshot of the store.
 *
 * The node table's triggers take a written node out of the table and move the label's figures as the write is made, and
 * queue the node for [catchUp] to write its words again. Run as statements apart, [behind] and [indexed] could read two states
 * of the store, and [indexed] miss a node the write never changed. So:
 *
 * - with no transaction of the caller's on the connection, the search begins its own, `BEGIN DEFERRED`, which takes no lock
 *   until it writes (not the driver's `IMMEDIATE`, which [SqliteDataSource] sets for Drivine's transactions, and which would
 *   make every search a writer); inside a caller's, which Drivine begins `IMMEDIATE`, a savepoint of its own;
 * - [catchUp] runs under a savepoint of its own, with a busy timeout of 0, so that it asks for the write lock without waiting
 *   for it: slower, not stalled. Where it fails because it can't write ([cannotWrite]: a connection that can't write,
 *   `SQLITE_BUSY`, `SQLITE_LOCKED`, or a snapshot no longer the latest, `SQLITE_BUSY_SNAPSHOT`), it is rolled back to its
 *   savepoint and the search runs without the index ([unindexed]) in the same snapshot. Where such a failure has ended the
 *   search's own transaction, [unindexed] runs in a new one; where it has ended a caller's, or the failure is of anything but
 *   writing (an I/O error, a full disk), the search fails.
 *
 * A search made through a connection that isn't Drivine's JDBC connection runs [unindexed] alone.
 *
 * A nearest search through a vector index's side table of packed embeddings is run alike (liberation-data/drivine-cypher-spec#834),
 * its [indexed] and [unindexed] one statement: it measures each node queued since by its JSON, so it is right without its
 * catch-up, only slower.
 */
internal class SqliteIndexedSearch(
    private val behind: String,
    private val catchUp: List<String>,
    private val indexed: QuerySpecification<Map<*, *>>,
    private val unindexed: QuerySpecification<Map<*, *>>,
    private val cannotWrite: (Throwable) -> Boolean,
) {

    /** The search's rows, each `{value, score}`, on [connection]. */
    fun rows(connection: Connection): List<Any?> {
        if (connection !is JdbcConnection) return connection.query(unindexed)
        return connection.onDriver { driver -> rows(connection, driver) }
    }

    private fun rows(connection: JdbcConnection, driver: java.sql.Connection): List<Any?> {
        // The driver commits nothing of itself only inside a transaction it holds open: the caller's.
        val caller = !driver.autoCommit
        driver.run(if (caller) "SAVEPOINT $SEARCH" else "BEGIN DEFERRED")
        try {
            val rows = when (caughtUp(driver, caller)) {
                CaughtUp.YES -> connection.query(indexed)
                CaughtUp.NO -> connection.query(unindexed)
                CaughtUp.ENDED -> {
                    driver.run("BEGIN DEFERRED")
                    connection.query(unindexed)
                }
            }
            driver.run(if (caller) "RELEASE $SEARCH" else "COMMIT")
            return rows
        } catch (e: Throwable) {
            if (caller) {
                runCatching { driver.run("ROLLBACK TO $SEARCH"); driver.run("RELEASE $SEARCH") }.exceptionOrNull()?.let(e::addSuppressed)
            } else {
                // Where SQLite has ended the transaction already there is nothing to roll back.
                runCatching { driver.run("ROLLBACK") }
            }
            throw e
        }
    }

    /** Whether the FTS5 table, or the side table, is caught up, after [behind] and, where it reads 1, [catchUp]. */
    private fun caughtUp(driver: java.sql.Connection, caller: Boolean): CaughtUp {
        val queued = driver.createStatement().use { statement -> statement.executeQuery(behind).use { it.next() && it.getLong(1) == 1L } }
        afterBehind.get()?.invoke()
        if (!queued) return CaughtUp.YES
        val timeout = driver.createStatement().use { statement -> statement.executeQuery("PRAGMA busy_timeout").use { if (it.next()) it.getLong(1) else 0L } }
        driver.run("PRAGMA busy_timeout = 0")
        val caught = runCatching { catchingUp(driver, caller) }
        // A restore that fails is kept with the failure that ended the catch-up, not thrown in its place.
        runCatching { driver.run("PRAGMA busy_timeout = $timeout") }.exceptionOrNull()?.let { restore ->
            caught.exceptionOrNull()?.addSuppressed(restore) ?: throw restore
        }
        return caught.getOrThrow()
    }

    /** [catchUp] under a savepoint of its own: see [caughtUp]. */
    private fun catchingUp(driver: java.sql.Connection, caller: Boolean): CaughtUp {
        driver.run("SAVEPOINT $CATCH_UP")
        try {
            catchUp.forEach { driver.run(it) }
            driver.run("RELEASE $CATCH_UP")
            return CaughtUp.YES
        } catch (e: Exception) {
            if (!cannotWrite(e)) throw e
            // Rolled back to the savepoint where the transaction is still there; where SQLite ended it, the savepoint went with it.
            val kept = runCatching { driver.run("ROLLBACK TO $CATCH_UP"); driver.run("RELEASE $CATCH_UP") }
            if (kept.isSuccess) return CaughtUp.NO
            if (caller) throw e.apply { kept.exceptionOrNull()?.let(::addSuppressed) }
            return CaughtUp.ENDED
        }
    }

    /** Caught up; not, the transaction still open; or not, SQLite having ended the search's own transaction. */
    private enum class CaughtUp { YES, NO, ENDED }

    private fun java.sql.Connection.run(sql: String) {
        createStatement().use { it.execute(sql) }
    }

    internal companion object {
        /**
         * Called on this thread after [behind] is read, before the catch-up and the search's statement run: for a test that
         * writes on another connection between them.
         */
        internal val afterBehind = ThreadLocal<(() -> Unit)?>()

        /** The savepoint of a search inside a caller's transaction, and of its catch-up. */
        private const val SEARCH = "drivine_search"
        private const val CATCH_UP = "drivine_search_catch_up"
    }
}
