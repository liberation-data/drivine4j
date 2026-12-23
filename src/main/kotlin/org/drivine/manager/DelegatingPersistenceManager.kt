package org.drivine.manager

import org.drivine.connection.DatabaseType
import org.drivine.mapper.SubtypeRegistry
import org.drivine.query.QuerySpecification
import org.drivine.query.grammar.CypherGrammar
import org.drivine.schema.SchemaGrammar
import org.drivine.schema.ConstraintManager
import org.drivine.schema.IndexManager
import org.drivine.store.StoreIdentity
import org.drivine.transaction.TransactionContextHolder
import org.slf4j.LoggerFactory

class DelegatingPersistenceManager(
    override val database: String,
    override val type: DatabaseType,
    val contextHolder: TransactionContextHolder,
    val factory: PersistenceManagerFactory,
    private val subtypeRegistry: SubtypeRegistry,
    override val grammar: CypherGrammar,
) : PersistenceManager {

    private val logger = LoggerFactory.getLogger(DelegatingPersistenceManager::class.java)

    /**
     * Schema operations always route to the non-transactional manager — DDL must run in
     * auto-commit mode regardless of any transaction in flight.
     */
    override val supportsSchemaManagement: Boolean
        get() = factory.get(database, PersistenceManagerType.NON_TRANSACTIONAL).supportsSchemaManagement

    override val graphName: String?
        get() = factory.get(database, PersistenceManagerType.NON_TRANSACTIONAL).graphName

    override val atomicBatches: Boolean
        get() = factory.get(database, PersistenceManagerType.NON_TRANSACTIONAL).atomicBatches

    override val schemaGrammar: SchemaGrammar?
        get() = factory.get(database, PersistenceManagerType.NON_TRANSACTIONAL).schemaGrammar

    /** Routed to the non-transactional manager, which caches it and never resolves it mid-transaction. */
    override val storeIdentity: StoreIdentity
        get() = factory.get(database, PersistenceManagerType.NON_TRANSACTIONAL).storeIdentity

    override val indexes: IndexManager
        get() = factory.get(database, PersistenceManagerType.NON_TRANSACTIONAL).indexes

    override val constraints: ConstraintManager
        get() = factory.get(database, PersistenceManagerType.NON_TRANSACTIONAL).constraints

    override fun <T : Any> getOne(spec: QuerySpecification<T>): T {
        return persistenceManager().getOne(spec)
    }

    override fun <T : Any> maybeGetOne(spec: QuerySpecification<T>): T? {
        return persistenceManager().maybeGetOne(spec)
    }

    override fun <T : Any> optionalGetOne(spec: QuerySpecification<T>): java.util.Optional<T> {
        return java.util.Optional.ofNullable(maybeGetOne(spec))
    }

//    override fun <T> openCursor(spec: CursorSpecification<T>): Cursor<T> {
//        return persistenceManager().openCursor(spec)
//    }

    override fun <T : Any> query(spec: QuerySpecification<T>): List<T> {
        return persistenceManager().query(spec)
    }

    override fun queryResult(spec: QuerySpecification<*>): org.drivine.query.QueryResult {
        return persistenceManager().queryResult(spec)
    }

    override fun explain(spec: QuerySpecification<*>): String = persistenceManager().explain(spec)

    override fun plan(spec: QuerySpecification<*>): org.drivine.query.QueryPlan = persistenceManager().plan(spec)

    override fun execute(spec: QuerySpecification<*>) {
        return persistenceManager().execute(spec)
    }

    override fun executeBatch(specs: List<QuerySpecification<*>>) {
        // Route to the transactional manager when in a transaction (joins it), else the
        // non-transactional one (which wraps the batch in its own single transaction).
        return persistenceManager().executeBatch(specs)
    }

    override fun queryBatch(specs: List<QuerySpecification<*>>): List<List<Any?>> =
        persistenceManager().queryBatch(specs)

    /** The manager a statement run now runs through: the transactional one inside a transaction, else the non-transactional. */
    internal fun current(): PersistenceManager = persistenceManager()

    private fun persistenceManager(): PersistenceManager {
        val type = if (contextHolder.currentTransaction != null) {
            PersistenceManagerType.TRANSACTIONAL
        } else {
            PersistenceManagerType.NON_TRANSACTIONAL
        }
        logger.trace("Using persistence manager: $type")
        return factory.get(database, type)
    }

    override fun registerSubtype(baseClass: Class<*>, labels: List<String>, subClass: Class<*>) {
        subtypeRegistry.registerWithLabels(baseClass, labels, subClass)
    }
}
