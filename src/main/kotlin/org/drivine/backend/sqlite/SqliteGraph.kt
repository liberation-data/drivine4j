package org.drivine.backend.sqlite

import org.drivine.backend.sql.SqlGraph
import org.drivine.connection.ReusedIdsException
import org.drivine.cypher.store.ddl.SqliteDdl
import org.drivine.manager.PersistenceManager
import org.slf4j.LoggerFactory

/**
 * A graph as SQLite keeps it: the tables of a [SqlGraph], with `labels`, `props` and a relationship's
 * `props` as JSON text. Text and not SQLite's binary `jsonb`, so that Drivine for TypeScript and for
 * Python read the same file as it is.
 *
 * There is no index over the labels: SQLite has none that answers whether a JSON array holds a value.
 * A label is tested on the text of the array (see [SqliteSql.hasLabel]), which a partial index of the
 * schema grammar answers for the nodes of a label (see [SqliteSchemaGrammar]).
 *
 * Every statement here is safe to run again, so the store is made by running them all where it is not
 * all there, on a provider's first connection (see [org.drivine.connection.JdbcConnectionProvider])
 * and each time a backend is made: SQLite opens a transaction for a schema statement as for any other,
 * and two processes that each find the store missing make it one after the other.
 *
 * A node's `nid` and a relationship's `eid` are `AUTOINCREMENT` keys, so an id is never given again once its row
 * is deleted, as Oracle's and Postgres's identity keys are never given again: without it SQLite gives a new row the
 * greatest key plus one, which is the key of the last row deleted when it had the greatest (#713). A file whose
 * tables were made without it, by an earlier Drivine, is refused as the store is looked for (see [ensure]): there is
 * no migration, as SQLite cannot change a table's key in place.
 *
 * The tables and the look for them are the module's ([SqliteDdl]); running them, and refusing a store whose tables
 * give an id again, are drivine4j's.
 *
 * SQLite reads a table's name without regard to case, so a graph called `Contracts` is the same graph as
 * one called `contracts`, as on Postgres, which folds both to lower case. The tables keep the case of the
 * name that made them.
 */
internal class SqliteGraph(name: String) : SqlGraph(name) {

    override val store = SqliteDdl(name)

    override val tablesMade = "SELECT count(*) AS made FROM sqlite_master WHERE type = 'table' AND name = '${store.nodes}'"

    /** What makes the store, when it is not there. */
    val ddl: List<String> = store.ddl

    /**
     * Counts what of the [ddl] makes is there, or gives [REUSES_IDS] for tables made without `AUTOINCREMENT`: see
     * [SqliteDdl.made]. A user who may only read the file is refused a `CREATE ... IF NOT EXISTS` even over a table that
     * is there, so the store is looked for first.
     */
    val made: String = store.made

    /**
     * Runs the [ddl], each statement on its own, unless [made] finds all it makes there, then the [SqliteDdl.openIndexes]
     * where [SqliteDdl.indexesMade] finds fewer. A store whose tables give a deleted row's id again is refused with
     * [ReusedIdsException], naming its file ([FILE]), before anything is made.
     */
    override fun ensure(run: (String) -> List<Any?>) {
        val found = refused(run)
        if (found != ddl.size) ddl.forEach { run(it) }
        openIndexes(run)
    }

    /**
     * The index of each of Drivine's own two labels, the store stamp's and the schema marker's, which their statements read,
     * so opening a store doesn't read every node (liberation-data/drivine-cypher-spec#936): made where [SqliteDdl.indexesMade]
     * finds fewer than all. They are not in the [ddl], so a store made before them is still [made]. A connection that may
     * not write the file now (`SQLITE_READONLY`, `SQLITE_BUSY`, `SQLITE_LOCKED`) opens the store without them, as before,
     * and a connection that may makes them.
     */
    private fun openIndexes(run: (String) -> List<Any?>) {
        val there = (run(store.indexesMade).singleOrNull() as? Number)?.toInt() ?: 0
        if (there >= store.openIndexes.size) return
        try {
            store.openIndexes.forEach { run(it) }
        } catch (e: Exception) {
            if (!cannotWrite(e)) throw e
            logger.debug("The indexes of graph '{}' that open its store were not made: this connection may not write the file now.", name, e)
        }
    }

    /** A store whose tables give a deleted row's id again, refused with [ReusedIdsException] as [ensure] refuses it. */
    override fun refuse(run: (String) -> List<Any?>) {
        refused(run)
    }

    /** What [made] counts, once a store whose tables give a deleted row's id again is refused. */
    private fun refused(run: (String) -> List<Any?>): Int? {
        val found = (run(made).singleOrNull() as? Number)?.toInt()
        if (found == REUSES_IDS) throw ReusedIdsException(name, (run(FILE).singleOrNull() as? String)?.ifEmpty { null })
        return found
    }

    companion object {
        private val logger = LoggerFactory.getLogger(SqliteGraph::class.java)

        /** SQLite's result codes for a locked file, a locked table and a file the connection may not write. */
        private val CANNOT_WRITE = setOf(5, 6, 8)

        /** What SQLite says of a write it may not make, in a message that has lost its code. */
        private val CANNOT_WRITE_MESSAGES = listOf(
            "[SQLITE_READONLY", "attempt to write a readonly database", "[SQLITE_BUSY", "[SQLITE_LOCKED", "database is locked", "database table is locked",
        )

        /** Whether [failure], or what caused it, is SQLite's refusal to write now: see [openIndexes]. */
        internal fun cannotWrite(failure: Throwable): Boolean = generateSequence(failure) { it.cause }.take(8).any { e ->
            val code = (e as? org.sqlite.SQLiteException)?.resultCode?.code?.and(0xff)
            code in CANNOT_WRITE || CANNOT_WRITE_MESSAGES.any { it in e.message.orEmpty() }
        }

        /** Why [name] cannot name a graph here; null where it can (see [SqliteDdl.refusal]). */
        fun refusal(name: String): String? = SqliteDdl.refusal(name)

        /** What [made] gives for a store whose tables give a deleted row's id again: see [ReusedIdsException]. */
        internal const val REUSES_IDS = SqliteDdl.REUSES_IDS

        /** The file of the database a connection is on: an empty text for an in-memory or temporary one, which [ReusedIdsException] holds as null. */
        internal const val FILE = SqliteDdl.FILE

        /** The graph [persistenceManager] speaks to, made in the store if it is not there. */
        fun ensured(persistenceManager: PersistenceManager): SqliteGraph =
            SqliteGraph(persistenceManager.graphName ?: DEFAULT_NAME).also { it.ensure(persistenceManager) }
    }
}
