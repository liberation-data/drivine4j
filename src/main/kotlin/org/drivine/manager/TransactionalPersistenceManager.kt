package org.drivine.manager

import org.drivine.DrivineException
import org.drivine.connection.DatabaseType
import org.drivine.mapper.SubtypeRegistry
import org.drivine.query.QueryResult
import org.drivine.query.QuerySpecification
import org.drivine.query.grammar.CypherGrammar
import org.drivine.schema.SchemaGrammar
import org.drivine.schema.ConstraintManager
import org.drivine.schema.IndexManager
import org.drivine.schema.ddl.SchemaCommands
import org.drivine.store.StoreIdentity
import org.drivine.transaction.DrivineTransactionObject
import org.drivine.transaction.TransactionContextHolder
import org.drivine.connection.unmarkedLanguage
import org.drivine.query.QueryLanguage
import org.slf4j.LoggerFactory


class TransactionalPersistenceManager(
    private val contextHolder: TransactionContextHolder,
    override val database: String,
    override val type: DatabaseType,
    private val subtypeRegistry: SubtypeRegistry,
    override val grammar: CypherGrammar,
    /**
     * Source of schema managers — the non-transactional manager for the same database, supplied
     * by [PersistenceManagerFactory]. Schema DDL must execute in auto-commit mode, never through
     * this manager's transactional connection.
     */
    private val schemaManagerSource: PersistenceManager? = null,
) : PersistenceManager {

    private val finderOperations: FinderOperations = FinderOperations(this)
    private val nonAtomic = NonAtomicBatches(LoggerFactory.getLogger(TransactionalPersistenceManager::class.java), database)

    override val graphName: String?
        get() = schemaManagerSource?.graphName

    override val schemaGrammar: SchemaGrammar?
        get() = schemaManagerSource?.schemaGrammar

    /**
     * As the provider this manager's transactions connect through says (see
     * [DrivineTransactionObject.getOrCreateConnection]), with or without a schema source.
     */
    override val atomicBatches: Boolean
        get() = contextHolder.databaseRegistry.connectionProvider(database)?.atomicBatches
            ?: schemaManagerSource?.atomicBatches
            ?: true

    /** The language a statement of no language runs in on this database's connections. */
    private val unmarkedLanguage: QueryLanguage
        get() = contextHolder.databaseRegistry.connectionProvider(database)?.unmarkedLanguage ?: QueryLanguage.CYPHER

    /** False when no schema source was supplied: nothing here could run DDL even if the engine could. */
    override val supportsSchemaManagement: Boolean
        get() = schemaManagerSource?.supportsSchemaManagement ?: false

    /**
     * Routed to the non-transactional manager when there is one. Assigning an identity inside a
     * caller's transaction would let a rollback discard the stamp the caller was just told about.
     */
    override val storeIdentity: StoreIdentity
        get() = schemaManagerSource?.storeIdentity ?: super<PersistenceManager>.storeIdentity

    override val indexes: IndexManager
        get() = schemaManagerSource?.indexes ?: throw DrivineException(
            "Schema management is not available on this TransactionalPersistenceManager instance. " +
                "Obtain managers through PersistenceManagerFactory, or use a non-transactional manager."
        )

    override val constraints: ConstraintManager
        get() = schemaManagerSource?.constraints ?: throw DrivineException(
            "Schema management is not available on this TransactionalPersistenceManager instance. " +
                "Obtain managers through PersistenceManagerFactory, or use a non-transactional manager."
        )

    /**
     * Runs a statement in the transaction. Neo4j schema DDL given as Cypher to Postgres, Oracle or SQLite is
     * refused here, as Drivine applies it outside any transaction (see [SchemaCommands]), save for
     * `db.awaitIndexes`, which does nothing there.
     */
    override fun <T: Any> query(spec: QuerySpecification<T>): List<T> {
        if (SchemaCommands.refusedInTransaction(type, spec, unmarkedLanguage)) return emptyList()
        val txObject = currentTransactionOrThrow()
        val connection = txObject.getOrCreateConnection(database, contextHolder)
        return try {
            connection.query(spec)
        } catch (e: Exception) {
            throw DrivineException.withRootCause(e, spec)
        }
    }

    override fun queryResult(spec: QuerySpecification<*>): QueryResult {
        QueryResults.requireUnmapped(spec)
        if (SchemaCommands.refusedInTransaction(type, spec, unmarkedLanguage)) return QueryResults.NONE
        val txObject = currentTransactionOrThrow()
        val connection = txObject.getOrCreateConnection(database, contextHolder)
        return try {
            connection.queryResult(spec)
        } catch (e: Exception) {
            throw DrivineException.withRootCause(e, spec)
        }
    }

    override fun explain(spec: QuerySpecification<*>): String {
        val connection = currentTransactionOrThrow().getOrCreateConnection(database, contextHolder)
        return try {
            connection.explain(spec)
        } catch (e: Exception) {
            throw DrivineException.withRootCause(e, spec)
        }
    }

    override fun plan(spec: QuerySpecification<*>): org.drivine.query.QueryPlan {
        val connection = currentTransactionOrThrow().getOrCreateConnection(database, contextHolder)
        return try {
            connection.plan(spec)
        } catch (e: Exception) {
            throw DrivineException.withRootCause(e, spec)
        }
    }

    override fun execute(spec: QuerySpecification<*>) {
        if (SchemaCommands.refusedInTransaction(type, spec, unmarkedLanguage)) return
        val txObject = currentTransactionOrThrow()
        val connection = txObject.getOrCreateConnection(database, contextHolder)
        try {
            connection.query(spec as QuerySpecification<Any>)
        } catch (e: Exception) {
            throw DrivineException.withRootCause(e, spec)
        }
    }

    /**
     * Runs all [specs] on the ambient transaction's connection. Atomicity is the caller's transaction:
     * a failing statement propagates and the surrounding `@Transactional` rolls the whole thing back,
     * where the store can roll back ([atomicBatches]). Where it cannot, a batch of more than one
     * statement is reported as run statement by statement (see [NonAtomicBatches]).
     */
    override fun executeBatch(specs: List<QuerySpecification<*>>) {
        queryBatch(specs)
    }

    /** [executeBatch], returning each statement's rows. */
    override fun queryBatch(specs: List<QuerySpecification<*>>): List<List<Any?>> {
        if (specs.isEmpty()) return emptyList()
        val txObject = currentTransactionOrThrow()
        val connection = txObject.getOrCreateConnection(database, contextHolder)
        if (specs.size > 1 && !atomicBatches) nonAtomic.report(specs.size)
        return specs.map { spec ->
            if (SchemaCommands.refusedInTransaction(type, spec, unmarkedLanguage)) return@map emptyList()
            try {
                @Suppress("UNCHECKED_CAST")
                connection.query(spec as QuerySpecification<Any>)
            } catch (e: Exception) {
                throw DrivineException.withRootCause(e, spec)
            }
        }
    }

    override fun <T: Any> getOne(spec: QuerySpecification<T>): T {
        return finderOperations.getOne(spec)
    }

    override fun <T: Any> maybeGetOne(spec: QuerySpecification<T>): T? {
        return finderOperations.maybeGetOne(spec)
    }

    override fun <T : Any> optionalGetOne(spec: QuerySpecification<T>): java.util.Optional<T> {
        return java.util.Optional.ofNullable(maybeGetOne(spec))
    }

//    override fun <T> openCursor(spec: CursorSpecification<T>): Cursor<T> {
//        val txObject = currentTransactionOrThrow()
//        return txObject.openCursor(spec, database)
//    }

    /** Runs [run] on the transaction's connection to this database, as [query] runs [spec]. */
    internal fun <R> onConnection(spec: QuerySpecification<*>, run: (org.drivine.connection.Connection) -> R): R {
        val connection = currentTransactionOrThrow().getOrCreateConnection(database, contextHolder)
        return try {
            run(connection)
        } catch (e: Exception) {
            throw DrivineException.withRootCause(e, spec)
        }
    }

    private fun currentTransactionOrThrow(): DrivineTransactionObject {
        val txObject = contextHolder.currentTransaction
        if (txObject == null) {
            throw DrivineException(
                "TransactionalPersistenceManager requires a transaction. Mark the transactional method with the @Transactional annotation"
            )
        }
        return txObject
    }

    override fun registerSubtype(baseClass: Class<*>, labels: List<String>, subClass: Class<*>) {
        subtypeRegistry.registerWithLabels(baseClass, labels, subClass)
    }
}
