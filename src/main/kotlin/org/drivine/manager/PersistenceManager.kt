package org.drivine.manager

//import drivine.cursor.Cursor
//import drivine.cursor.CursorSpecification
import org.drivine.DrivineException
import org.drivine.connection.DatabaseType
import org.drivine.query.QuerySpecification
import org.drivine.query.grammar.CypherGrammar
import org.drivine.schema.SchemaGrammar
import org.drivine.schema.ConstraintManager
import org.drivine.schema.IndexManager
import org.drivine.store.StoreIdentity
import org.drivine.store.StoreIdentityResolver
import java.util.*

interface PersistenceManager {

    val database: String
    val type: DatabaseType

    /**
     * Cypher grammar for this database, controlling dialect-specific query generation. A store that
     * does not speak Cypher ([DatabaseType.speaksCypher]) still gives one, its provider's default,
     * and nothing reads it: the object managers ask such a store's backend for SQL.
     */
    val grammar: CypherGrammar

    /**
     * Index management (vector / range) for this database.
     *
     * Operations are idempotent and drift-aware, and always execute in auto-commit mode —
     * schema DDL cannot run inside an open data transaction.
     *
     * ```kotlin
     * persistenceManager.indexes.ensure(VectorIndexSpec("Proposition", "embedding", 1536))
     * persistenceManager.indexes.ensure(RangeIndexSpec("Proposition", "contextId"))
     * ```
     */
    val indexes: IndexManager

    /**
     * Constraint management (uniqueness) for this database.
     *
     * Operations are idempotent and drift-aware, and always execute in auto-commit mode.
     *
     * ```kotlin
     * persistenceManager.constraints.ensure(UniquenessConstraintSpec("ChatSession", "sessionId"))
     * ```
     */
    val constraints: ConstraintManager

    /**
     * Whether [indexes] and [constraints] can actually do anything on this database.
     *
     * Some engines have no schema DDL — Neptune and generic openCypher resolve to
     * [org.drivine.schema.UnsupportedSchemaGrammar], which throws on every operation by design.
     * Callers that provision schema at startup need to know that BEFORE issuing DDL, and asking
     * the engine's identity is the wrong question: it is the grammar that can or cannot, and an
     * engine the caller has never heard of may be perfectly capable. Ask this instead of
     * matching [type] against a set of known-good engines.
     *
     * Defaults to true so existing implementations keep compiling; an engine without schema
     * management must say so.
     */
    val supportsSchemaManagement: Boolean
        get() = true

    /**
     * Stable identity of the store behind this manager — see [StoreIdentity].
     *
     * Ask this, not the connection string, when something must decide whether it is pointed at the
     * store its data came from. An application that stamps its own artifacts with this value turns
     * "is this the right database?" into an equality check; without it, a process wired to a
     * different store than the one holding its data has no way to notice, and will provision fresh
     * state beside data it simply cannot see.
     *
     * Resolved on first access and assigned if the store has never been stamped. Implementations
     * that hold a connection cache it; the default resolves on every call.
     */
    val storeIdentity: StoreIdentity
        get() = StoreIdentityResolver(this).resolve()

    /**
     * Whether a batch of more than one statement ([executeBatch], [queryBatch]) is applied whole: all
     * of it or none. True on an engine with transactions to roll back (Neo4j, Memgraph, Oracle).
     * False on FalkorDB, which commits each statement as it runs: there a batch of several statements
     * is run statement by statement, or, in [org.drivine.connection.FalkorDbTransactionMode.STRICT],
     * refused with [org.drivine.NonAtomicBatchException] before any of it runs. A batch of one
     * statement is applied whole on every engine.
     *
     * Ask this, as [supportsSchemaManagement], rather than matching [type] against known engines.
     */
    val atomicBatches: Boolean
        get() = true

    /** The graph this manager reads and writes, where the store names it. See [org.drivine.connection.ConnectionProvider.graphName]. */
    val graphName: String?
        get() = null

    /**
     * The grammar of the store's schema statements, and of the nodes Drivine keeps for itself: see
     * [org.drivine.schema.SchemaGrammar.versionMarker]. Null where this manager has no connection
     * provider of its own to ask, in which case the store speaks Cypher.
     */
    val schemaGrammar: SchemaGrammar?
        get() = null

    /**
     * Queries for a set of results according to the supplied specification.
     * @param spec
     * TODO: Return Map type.
     */
    fun <T: Any> query(spec: QuerySpecification<T>): List<T>

    /**
     * Runs [spec] and gives its result as it is: its columns, named as the store names them, and each row a list of one value
     * per column, with each node, relationship and path a [org.drivine.query.GraphNode], [org.drivine.query.GraphRelationship]
     * or [org.drivine.query.GraphPath] that keeps its labels and type. See [org.drivine.query.QueryResult].
     *
     * It is [query] for a caller that shows a result rather than maps it, such as the drivine CLI: needing no framework, it
     * gives the same columns and values on every store, a result with no rows its columns too. A spec that maps its
     * results (`transform`, `filter`, `map`) is refused: [query] gives mapped results. A manager that can't give it, as one
     * written before this call was added, refuses it.
     */
    fun queryResult(spec: QuerySpecification<*>): org.drivine.query.QueryResult =
        throw UnsupportedOperationException("${this::class.simpleName} gives no QueryResult: use query.")

    /**
     * The SQL the Cypher statement [spec] compiles to, which runs nothing: what Postgres, Oracle and SQLite would run for
     * it, its parameters bound apart. A graph engine runs Cypher as it is, and refuses it, as does a manager written before
     * this call was added. It is for a caller that shows what a statement compiles to, as the drivine CLI's `--explain` does.
     */
    fun explain(spec: QuerySpecification<*>): String =
        throw UnsupportedOperationException("${this::class.simpleName} gives no SQL: it runs Cypher as it is.")

    /**
     * The store's plan of the statement [spec], which runs nothing: on Postgres, Oracle and SQLite, the database's plan of
     * the SQL a Cypher statement compiles to, and on Neo4j, Memgraph and FalkorDB, the store's plan of the Cypher. Where the
     * store can't plan what the statement compiles to, as Oracle and Postgres can't plan what a write compiles to, the plan
     * says why, with no lines. It is for a caller that shows a plan, as the drivine CLI's `--explain=plan` does. A manager
     * written before this call was added refuses it.
     */
    fun plan(spec: QuerySpecification<*>): org.drivine.query.QueryPlan =
        throw UnsupportedOperationException("${this::class.simpleName} gives no plan.")

    /**
     * Execute a statement and disregard any results that are returned.
     * @param spec
     */
    fun execute(spec: QuerySpecification<*>)

    /**
     * Executes a list of statements together, in order. When already inside a transaction the
     * statements join it; otherwise they run in a single transaction on one connection (fewer round
     * trips than N separate [execute] calls). Used by batch operations such as
     * [GraphObjectManager.saveAll] and [StatelessGraphObjectManager.saveAll].
     *
     * The batch is **atomic** — all succeed or none do — on an engine with multi-statement
     * transactions (Neo4j, Memgraph, Oracle), and a batch of one statement is atomic on every engine.
     * FalkorDB has no such transactions ([atomicBatches] is false): there a batch of one statement
     * runs with no transaction, and a batch of more, in
     * [org.drivine.connection.FalkorDbTransactionMode.WARN], is committed statement by statement, so
     * a failure midway leaves the earlier statements applied; the first such batch logs a warning. In
     * [org.drivine.connection.FalkorDbTransactionMode.STRICT] a batch of more is refused with
     * [org.drivine.NonAtomicBatchException] before any statement runs.
     *
     * The default loops [execute] (no extra atomicity — a fallback for impls that don't override);
     * the real managers override to run the statements in one transaction.
     */
    fun executeBatch(specs: List<QuerySpecification<*>>) {
        specs.forEach { execute(it) }
    }

    /**
     * [executeBatch] that also returns each statement's rows, in the order of [specs]. On the managers
     * Drivine provides the statements run the same way, and so are atomic on the same engines and no
     * others.
     *
     * **The default is not atomic.** It loops [query], each statement on its own, and does not go
     * through [executeBatch]: an implementation that overrides only [executeBatch] to run its
     * statements in one transaction must override this too, or
     * [StatelessGraphObjectManager.saveAll], which calls this, saves a batch that can be applied in part.
     */
    fun queryBatch(specs: List<QuerySpecification<*>>): List<List<Any?>> =
        @Suppress("UNCHECKED_CAST")
        specs.map { query(it as QuerySpecification<Any>) }

    /**
     * Queries for a single result according to the supplied specification. Expects exactly one result or throws.
     * @param spec
     * @throws DrivineError
     */
    fun <T: Any> getOne(spec: QuerySpecification<T>): T

    /**
     * Queries for a single result according to the supplied specification. Expects zero or one result, otherwise
     * throws.
     * @param spec
     * @throws DrivineError
     */
    fun <T: Any> maybeGetOne(spec: QuerySpecification<T>): T?

    /**
     * Queries for a single result according to the supplied specification. Returns Optional.empty() if no result.
     * Expects zero or one result, otherwise throws.
     * @param spec
     * @throws DrivineError
     */
    fun <T : Any> optionalGetOne(spec: QuerySpecification<T>): Optional<T>

    /**
     * Returns an object that streams results.
     * @param spec
     */
//    fun <T> openCursor(spec: CursorSpecification<T>): Cursor<T>

    /**
     * Registers a subtype for polymorphic deserialization.
     * This allows Jackson to correctly deserialize class hierarchies based on Neo4j labels.
     *
     * Example:
     * ```kotlin
     * // Define hierarchy
     * interface SessionUser {
     *     val id: String
     *     val displayName: String
     * }
     *
     * @NodeFragment(labels = ["SessionUser", "GuideUser"])
     * data class GuideUser(
     *     override val id: String,
     *     override val displayName: String,
     *     val guideProgress: Int
     * ) : SessionUser
     *
     * // Register subtype with its Neo4j labels
     * manager.registerSubtype(
     *     SessionUser::class.java,
     *     listOf("SessionUser", "GuideUser"),
     *     GuideUser::class.java
     * )
     *
     * // Now queries using .transform(SessionUser::class.java) will correctly deserialize to GuideUser
     * ```
     *
     * @param baseClass The base class or interface
     * @param labels The Neo4j labels that identify this subtype (order doesn't matter)
     * @param subClass The concrete subtype class
     */
    fun registerSubtype(baseClass: Class<*>, labels: List<String>, subClass: Class<*>)
}

/**
 * Refuses to speak Cypher for [purpose] to a store that does not: a manager with no grammar of its
 * own, built by hand without a schema source, would otherwise send Cypher to Oracle and fail there.
 */
internal fun PersistenceManager.requireCypher(purpose: String) {
    if (!type.speaksCypher) {
        throw DrivineException(
            "$type does not speak Cypher, and this PersistenceManager has no schema grammar to write $purpose with. " +
                "Obtain managers through PersistenceManagerFactory, or use a non-transactional manager."
        )
    }
}

/**
 * Runs [block] on the one connection [spec] runs on, as a statement would: a caller's transaction's where the manager runs in one,
 * otherwise one borrowed for the block (or held for a schema command), given back as it ends. A failure is thrown as the
 * manager throws a statement's, a [DrivineException] with its root cause. Null where the manager has no connection of its own to
 * give, as one an application wrote: the caller then runs its statements one by one. For a search that must read one snapshot
 * in several statements (`org.drivine.backend.sqlite.SqliteIndexedSearch`).
 */
internal fun <R> PersistenceManager.onOneConnection(spec: QuerySpecification<*>, block: (org.drivine.connection.Connection) -> R): R? = when (this) {
    is DelegatingPersistenceManager -> current().onOneConnection(spec, block)
    is NonTransactionalPersistenceManager -> onConnection(spec, block)
    is TransactionalPersistenceManager -> onConnection(spec, block)
    else -> null
}
