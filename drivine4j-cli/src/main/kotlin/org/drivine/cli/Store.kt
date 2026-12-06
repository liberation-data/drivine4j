package org.drivine.cli

import com.zaxxer.hikari.HikariDataSource
import org.drivine.Drivine
import org.drivine.connection.ConnectionProperties
import org.drivine.connection.DataSourceMap
import org.drivine.connection.DatabaseType
import org.drivine.connection.NativeDriverSource
import org.drivine.manager.PersistenceManager
import org.drivine.query.CypherStatement
import org.drivine.query.QuerySpecification
import org.drivine.schema.ddl.SchemaDdl
import org.drivine.schema.ddl.SchemaDdlResult
import org.drivine.transaction.Propagation
import org.neo4j.driver.Driver
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CompletionStage

/**
 * What a statement gave: its columns, by name, and a row of values for each, in the columns' order; what it wrote, as the
 * store [counts] it (see [org.drivine.query.QueryResult.counts]); how long it took, in milliseconds, which `table` prints;
 * and the lines it has for stderr, as a schema command that FalkorDB makes in part (see [GraphSchema]).
 */
data class Result(
    val columns: List<String>,
    val rows: List<List<Any?>>,
    val counts: Map<String, Int> = emptyMap(),
    val millis: Long = 0,
    val warnings: List<String> = emptyList(),
)

/** The store couldn't be reached, or it refused the user and password: exit code [ExitCode.UNREACHABLE]. */
class Unreachable(cause: Throwable) : Exception(cause.message ?: cause.javaClass.name, cause)

/**
 * A schema command the CLI translated for Memgraph or FalkorDB ([GraphSchema]) failed: it fails as a statement does, and
 * isn't skipped as a command in Neo4j's form that the store refuses is.
 */
class SchemaCommandFailed(cause: Throwable) : Exception(cause.message ?: cause.javaClass.name, cause)

/**
 * One store, reached as an application reaches it: [Drivine] over the [ConnectionProperties] the address gives, and
 * the [PersistenceManager] that makes. So a statement runs as it would in an application, and on Postgres, Oracle and
 * SQLite Drivine compiles it to SQL over the graph's tables, which the provider makes when the store has none.
 */
class Store private constructor(private val drivine: Drivine, private val scratch: Scratch?, val type: StoreType) : AutoCloseable {

    private val manager: PersistenceManager = drivine.persistenceManager(NAME)

    /** Whether the store has multi-statement transactions, as all but FalkorDB have: there `:begin` opens none. */
    val transactions: Boolean get() = type != StoreType.FALKORDB

    /**
     * Runs [cypher], given [parameters], in a transaction of its own, or in the one [transaction] has open, and gives its
     * columns, as the store names them, and its rows, with each
     * node, relationship and path in them as a [org.drivine.query.GraphNode], [org.drivine.query.GraphRelationship] and
     * [org.drivine.query.GraphPath], as [PersistenceManager.queryResult] gives them, on every store. A failure the store
     * gave because it couldn't be reached is thrown as [Unreachable]; any other is the statement's, and is thrown as it is.
     */
    fun run(cypher: String, parameters: Map<String, Any?> = emptyMap()): Result {
        val started = System.nanoTime()
        translated(cypher)?.let { return it.copy(millis = (System.nanoTime() - started) / 1_000_000) }
        val result = try {
            manager.queryResult(QuerySpecification.withStatement(CypherStatement(cypher)).bind(parameters))
        } catch (e: Exception) {
            throw if (Failures.unreachable(e)) Unreachable(e) else e
        }
        return Result(result.columns, result.rows, result.counts, (System.nanoTime() - started) / 1_000_000)
    }

    /** The SQL [cypher] compiles to on this store, given [parameters], with nothing run: see [PersistenceManager.explain]. */
    fun explain(cypher: String, parameters: Map<String, Any?> = emptyMap()): String = try {
        manager.explain(QuerySpecification.withStatement(CypherStatement(cypher)).bind(parameters))
    } catch (e: Exception) {
        throw if (Failures.unreachable(e)) Unreachable(e) else e
    }

    /**
     * The store's plan of [cypher], given [parameters], with nothing run: see [PersistenceManager.plan]. Its lines are the
     * store's, or none and why, where the store can't plan what the statement compiles to.
     */
    fun plan(cypher: String, parameters: Map<String, Any?> = emptyMap()): org.drivine.query.QueryPlan = try {
        manager.plan(QuerySpecification.withStatement(CypherStatement(cypher)).bind(parameters))
    } catch (e: Exception) {
        throw if (Failures.unreachable(e)) Unreachable(e) else e
    }

    /**
     * Whether [cypher] is a schema command this store can't run inside a transaction: on Postgres, Oracle and SQLite,
     * where Drivine applies one on connections of its own, any but `CALL db.awaitIndexes`, which does nothing there; on
     * Memgraph, any in Neo4j's form, which it runs or the CLI translates for it.
     * Inside `:begin`, the session runs it with [runAlone], as the contract's "Files" says.
     */
    fun schemaCommandAlone(cypher: String): Boolean = when {
        !runsCypher -> when (SchemaDdl.translate(cypher)) {
            is SchemaDdlResult.NotDdl, is SchemaDdlResult.AwaitIndexes -> false
            else -> true
        }
        // Memgraph refuses index and constraint changes in an explicit transaction itself.
        type == StoreType.MEMGRAPH -> neo4jSchemaCommand(cypher)
        else -> false
    }

    /**
     * Whether [cypher] is a schema command in Neo4j's form, as an `apoc.export.cypher` file writes them, on Memgraph or
     * FalkorDB, which take few of them: where the store refuses it, the session skips it with a warning, as the
     * contract's "Files" says. One the CLI translates ([GraphSchema]) is sent as it is, and so skipped, only where
     * it is a `DROP` of a name nothing goes by; its own failure is a [SchemaCommandFailed], which isn't skipped.
     */
    fun skipsRefusedSchemaCommand(cypher: String): Boolean = graphSchema != null && neo4jSchemaCommand(cypher)

    /**
     * Neo4j's schema commands that the CLI translates for Memgraph and FalkorDB, through Drivine's schema API, which
     * knows each one's own form (#928): null on the other stores, which take Neo4j's. Made at the first such command.
     */
    private val graphSchema: GraphSchema? by lazy {
        if (type in setOf(StoreType.MEMGRAPH, StoreType.FALKORDB)) {
            GraphSchema(displayName, type == StoreType.FALKORDB, manager.indexes, manager.constraints)
        } else {
            null
        }
    }

    /**
     * What [cypher] gave, where it is a schema command [graphSchema] translates: null where it isn't one, or is to be
     * sent to the store as it is. A failure is [Unreachable] or [SchemaCommandFailed].
     */
    private fun translated(cypher: String): Result? {
        val schema = graphSchema ?: return null
        val command = GraphSchemaCommand.of(cypher) ?: return null
        return try {
            schema.run(command)
        } catch (e: Exception) {
            throw if (Failures.unreachable(e)) Unreachable(e) else SchemaCommandFailed(e)
        }
    }

    /**
     * Whether [cypher] reads as one of Neo4j's schema commands, `CALL db.awaitIndexes` among them: inside `:begin`, not a
     * statement of the transaction that a schema command after it can't run on its own after.
     */
    fun neo4jSchemaCommand(cypher: String): Boolean = SchemaDdl.translate(cypher) !is SchemaDdlResult.NotDdl

    /** Runs [cypher] as [run] does, outside the transaction that is open, committed as it runs. */
    fun runAlone(cypher: String, parameters: Map<String, Any?> = emptyMap()): Result =
        drivine.transaction(Propagation.NOT_SUPPORTED) { run(cypher, parameters) }

    /**
     * The function that gives a node's or a relationship's id in Cypher here: `elementId` on Neo4j, where `id` is
     * deprecated, and `id` on the others, which have no `elementId` or give it as `id` does. `--export` reads the graph
     * in pages by it, and tells nodes apart by it.
     */
    val idFunction: String get() = if (type == StoreType.NEO4J) "elementId" else "id"

    /**
     * The store's indexes and its constraints, as Drivine's schema API lists them, each with the aliases its record
     * keeps, the names a statement gave it, on the SQL stores: see [org.drivine.schema.RecordedItem]. Read on connections
     * of the schema API's own, outside any transaction.
     */
    fun schema(): List<org.drivine.schema.RecordedItem> = try {
        manager.indexes.recorded() + manager.constraints.recorded()
    } catch (e: Exception) {
        throw if (Failures.unreachable(e)) Unreachable(e) else e
    }

    /** The store's name, as a message names it: `Postgres`, `SQLite`. */
    val displayName: String get() = when (type) {
        StoreType.NEO4J -> "Neo4j"
        StoreType.MEMGRAPH -> "Memgraph"
        StoreType.FALKORDB -> "FalkorDB"
        StoreType.POSTGRES -> "Postgres"
        StoreType.ORACLE -> "Oracle"
        StoreType.SQLITE -> "SQLite"
    }

    /** Whether this store runs Cypher itself, as Neo4j, Memgraph and FalkorDB do, so has no SQL to show. */
    val runsCypher: Boolean get() = type in setOf(StoreType.NEO4J, StoreType.MEMGRAPH, StoreType.FALKORDB)

    /**
     * Runs [block] in one transaction, which [run] joins: committed where [block] returns, and rolled back where it throws,
     * the throw then [block]'s. Where the store can't be reached as it begins or ends, that is [Unreachable].
     */
    fun <T> transaction(block: () -> T): T = try {
        drivine.transaction { block() }
    } catch (e: Exception) {
        throw if (e !is Unreachable && Failures.unreachable(e)) Unreachable(e) else e
    }

    /**
     * Whether each transaction `:begin` opens runs on a session of its own, the sessions it leaves closed once it has
     * committed or rolled back ([renewSessions]): on Oracle, where a session keeps the memory of each compiled statement
     * it ran, which a replay of an `apoc.export.cypher` file, each batch's literal statement its own, grew past the
     * instance's `PGA_AGGREGATE_LIMIT` in about 2,000 nodes (ORA-04036, liberation-data/drivine4j#955). Closing the
     * session gives it back. It doesn't cap one transaction's: its statements all run on its session, and one transaction
     * of that replay reached 1.36 GB of the instance's 2 GB. A statement outside `:begin` runs on the session as before.
     * Settable for the tests.
     */
    internal var sessionPerTransaction: Boolean = type == StoreType.ORACLE

    /** How many times [renewSessions] has run: for the tests. */
    internal var renewals = 0
        private set

    /**
     * Closes the sessions the store's pool holds, with what each session keeps of the statements it ran, so that the
     * next statement runs on a new one, set up as each new session is (HikariCP's `softEvictConnections`: an idle
     * session is closed now, and one in use as it is given back). The pool opens new ones as it needs them. Nothing runs
     * on a store that pools no sessions, a graph engine's.
     */
    fun renewSessions() {
        val pool = (drivine.databaseRegistry.connectionProvider(NAME) as? NativeDriverSource<*>)?.nativeDriver as? HikariDataSource ?: return
        pool.hikariPoolMXBean?.softEvictConnections() ?: return
        renewals++
    }

    /** The store's sessions, on a SQL store: for the tests, which ask Oracle which session a statement runs on. */
    internal val dataSource: javax.sql.DataSource?
        get() = (drivine.databaseRegistry.connectionProvider(NAME) as? NativeDriverSource<*>)?.nativeDriver as? javax.sql.DataSource

    /** Whether [close] has run: for the tests of `:use`, which closes the store it leaves. */
    internal var closed = false
        private set

    /**
     * The Neo4j driver's close, on Neo4j and Memgraph, once [close] has begun it: it ends as the driver's threads stop, after
     * [close] has returned. Null on the other stores, and before [close].
     */
    internal var closing: CompletionStage<Void>? = null
        private set

    /**
     * Closes the store's connections. On Neo4j and Memgraph the driver is closed without waiting for it to end: its close
     * closes its connections, and then waits 200 ms for its Netty threads to be quiet before it stops them, which was most
     * of a run's time where a statement was quick (#946). Nothing is in flight by then, as each statement and transaction
     * has ended, committed or rolled back, before the store is closed; the connections are closed as the close begins, and
     * the threads, which hold no connection, stop on their own, or with the process where it ends first. The core's
     * [org.drivine.connection.Neo4jConnectionProvider.end], which waits, is left as it is for applications.
     */
    override fun close() {
        closed = true
        try {
            val driver = neo4jDriver()
            if (driver != null) closing = driver.closeAsync() else drivine.close()
        } finally {
            scratch?.delete()
        }
    }

    /** The Neo4j driver Drivine reaches Neo4j and Memgraph with: null on the other stores. */
    private fun neo4jDriver(): Driver? =
        (drivine.databaseRegistry.connectionProvider(NAME) as? NativeDriverSource<*>)?.nativeDriver as? Driver

    /**
     * The directory that holds `sqlite::memory:`'s file, deleted when the run ends. A run that ends by a signal, as
     * Ctrl-C or `kill` ends it, runs no `finally`, so a shutdown hook deletes it then; the native image runs the hook
     * on a signal because it's built with `--install-exit-handlers`. Only a `kill -9` leaves it behind, in the temp dir.
     */
    internal class Scratch private constructor(val dir: Path) {
        private val hook = Thread { removeDir() }

        /**
         * Deletes [dir] and what's in it, again and again until [dir] itself is gone or [patience] runs out. On a
         * signal the hook runs while the store is still open: the pool may open a connection between one pass's listing
         * and its removal of [dir], and SQLite, whose log is a write-ahead one, makes the file and its `-wal` and `-shm`
         * again, so [dir] isn't empty (#913). Once [dir] is gone nothing makes it again, as SQLite makes no directory.
         */
        internal fun removeDir(patience: java.time.Duration = java.time.Duration.ofSeconds(5)) {
            val file = dir.toFile()
            val deadline = System.nanoTime() + patience.toNanos()
            while (!file.deleteRecursively() && file.exists() && System.nanoTime() < deadline) {
                Thread.sleep(10)
            }
        }

        fun delete() {
            removeDir()
            try {
                Runtime.getRuntime().removeShutdownHook(hook)
            } catch (e: IllegalStateException) {
                // Already shutting down: the hook deletes it too.
            }
        }

        companion object {
            fun create(): Scratch = Scratch(Files.createTempDirectory("drivine-")).also { Runtime.getRuntime().addShutdownHook(it.hook) }

            /** A scratch in [dir], with no shutdown hook: for its tests. */
            internal fun at(dir: Path): Scratch = Scratch(dir)
        }
    }

    companion object {
        /** The one datasource's name. */
        private const val NAME = "cli"

        /**
         * The store [plan] addresses, connected. Postgres and Oracle connect here, as their pools are made; the graph
         * engines connect at the first statement. A store that can't be reached either way is [Unreachable].
         */
        fun open(plan: Plan): Store {
            // Drivine keeps a SQLite graph in a file, which each connection of the pool opens: an in-memory database
            // would be one per connection. So sqlite::memory: is a file of the run's own, deleted when the run ends.
            val scratch = if (plan.address.inMemory) Scratch.create() else null
            val properties = properties(plan, scratch?.dir?.resolve("memory.db")?.toString())
            return try {
                Store(Drivine(DataSourceMap(mapOf(NAME to properties))), scratch, plan.address.store)
            } catch (e: Exception) {
                scratch?.delete()
                throw Unreachable(e)
            }
        }

        /**
         * The connection properties of [plan]'s address. A store that needs a user is given an empty one where none is
         * given, so that the store, not the CLI, refuses it: no user and no password connect as nobody, as in
         * cypher-shell, and fail as a connection does.
         */
        internal fun properties(plan: Plan, file: String? = null): ConnectionProperties {
            val address = plan.address
            return ConnectionProperties(
                type = when (address.store) {
                    StoreType.NEO4J -> DatabaseType.NEO4J
                    StoreType.MEMGRAPH -> DatabaseType.MEMGRAPH
                    StoreType.FALKORDB -> DatabaseType.FALKORDB
                    StoreType.POSTGRES -> DatabaseType.POSTGRES
                    StoreType.ORACLE -> DatabaseType.ORACLE
                    StoreType.SQLITE -> DatabaseType.SQLITE
                },
                host = address.host,
                port = address.port,
                userName = if (address.store in setOf(StoreType.FALKORDB, StoreType.SQLITE)) null else plan.user.orEmpty(),
                password = if (address.store == StoreType.SQLITE) null else plan.password,
                protocol = address.protocol,
                // A database or service the address names wins, as Invocation.check says. FalkorDB's graph is
                // its database, as Drivine names it; the SQL stores' is the graph's path.
                databaseName = when (address.store) {
                    StoreType.SQLITE -> file ?: address.database
                    // As libpq does, a Postgres address that names no database names the user's.
                    StoreType.POSTGRES -> address.database ?: plan.database ?: plan.user?.ifEmpty { null } ?: "postgres"
                    StoreType.ORACLE -> address.database ?: plan.database
                    StoreType.NEO4J, StoreType.MEMGRAPH -> plan.database
                    StoreType.FALKORDB -> plan.graph
                },
                defaultGraphPath = plan.graph?.takeIf { address.store in setOf(StoreType.POSTGRES, StoreType.ORACLE, StoreType.SQLITE) },
                // One statement runs at a time. SQLite's provider makes the graph's tables on a connection of its own.
                poolMax = 2,
            )
        }
    }
}
