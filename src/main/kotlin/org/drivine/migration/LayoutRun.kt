package org.drivine.migration

import org.drivine.DrivineException
import org.drivine.backend.sql.SqlGraph
import org.drivine.connection.JdbcConnection
import org.drivine.connection.JdbcConnectionProvider
import org.drivine.cypher.store.marker.StoreStamp
import org.drivine.cypher.store.marker.StoreStampStatements
import org.drivine.cypher.store.migrate.MigrationAction
import org.drivine.cypher.store.migrate.MigrationOutcome
import org.drivine.query.QuerySpecification
import org.drivine.query.sqlStatement
import org.slf4j.Logger
import java.time.Instant
import java.util.UUID

/**
 * The connections of a run the shared module plans round by round, a migration's ([StoreLayoutMigration]) or a repair's
 * ([StoreLayoutRepair]), and what each of its actions comes to on them: the module decides, and this runs, so both run
 * alike. Statements run on a connection of their own that neither makes the graph's tables nor judges its layout, as
 * [JdbcConnectionProvider.connect] would; a lock is held on another, in a transaction left open until the run ends ([close]).
 * A connection of the application's transaction (a Spring or JTA one) is refused before anything runs, as that transaction
 * would hold every round's writes until it ends.
 *
 * @param what the run, as its messages name it: "store layout migration" or "store layout repair"
 * @param beforeTransaction run before each transaction's statements, for a test to write as an application does meanwhile
 */
internal class LayoutRun(
    private val provider: JdbcConnectionProvider,
    private val graph: SqlGraph,
    private val what: String,
    private val logger: Logger,
    private val beforeTransaction: (() -> Unit)? = null,
) : AutoCloseable {

    private val store = graph.store
    private val stamps = StoreStampStatements.of(store)
    private val work = provider.connectUnjudged()
    private var lock: JdbcConnection? = null

    init {
        // A transaction of the application's (Spring's, or JTA's) would hold every round's writes, and the lock's, until it
        // ends, and the lock's rollback would mark it to roll back: the run is made outside one.
        if (work.joined) {
            runCatching { work.release() }
            throw DrivineException("A $what of '${store.name}' runs on connections of its own, and was given one in a transaction of the application's: run it outside a transaction.")
        }
    }

    /** Runs a round's [actions] in order, and gives back what came of each, up to and including the first that failed. */
    fun perform(actions: List<MigrationAction>): List<MigrationOutcome> {
        val outcomes = mutableListOf<MigrationOutcome>()
        for (action in actions) {
            val outcome = try {
                run(action)
            } catch (e: Exception) {
                logger.warn("{} of '{}': {} failed: {}", what.replaceFirstChar { it.uppercase() }, store.name, describe(action), e.message)
                MigrationOutcome.Failed(e.message ?: e.toString())
            }
            outcomes += outcome
            if (outcome is MigrationOutcome.Failed) break
        }
        return outcomes
    }

    override fun close() {
        lock?.let { held -> runCatching { held.rollbackTransaction() }; runCatching { held.release() } }
        runCatching { work.release() }
    }

    private fun run(action: MigrationAction): MigrationOutcome = when (action) {
        is MigrationAction.Lock -> {
            // Kept as soon as it is had, so close() gives it back where its transaction or its statement fails, as Oracle's
            // does when another migration holds the row past its wait.
            if (lock == null) {
                val held = provider.connectUnjudged()
                lock = held
                held.startTransaction()
                held.query(QuerySpecification.withStatement(sqlStatement(action.statement)))
            }
            MigrationOutcome.Ran
        }
        is MigrationAction.Query -> MigrationOutcome.Rows(rows(action.statement, action.parameters))
        is MigrationAction.Execute -> { rows(action.statement, action.parameters); MigrationOutcome.Ran }
        is MigrationAction.Transaction -> {
            beforeTransaction?.invoke()
            work.startTransaction()
            try {
                action.statements.forEach { rows(it.statement, it.parameters) }
                work.commitTransaction()
            } catch (e: Exception) {
                runCatching { work.rollbackTransaction() }.exceptionOrNull()?.let(e::addSuppressed)
                throw e
            }
            MigrationOutcome.Ran
        }
        // The store's tables made as a first connection makes them, without the verdict it asks first, which refuses the graph.
        MigrationAction.Prepare -> { graph.ensure { work.query(QuerySpecification.withStatement(sqlStatement(it))) }; MigrationOutcome.Ran }
        MigrationAction.AssignStamp -> {
            rows(stamps.assignIfAbsent, StoreStamp.assignParameters(UUID.randomUUID().toString(), Instant.now().toString(), StoreStamp.engine(store)))
            MigrationOutcome.Ran
        }
    }

    /** The rows [statement], one of the module's, gives on the work connection, bound [parameters]: each a map where its row is a JSON object. */
    private fun rows(statement: String, parameters: Map<String, Any?>): List<Any?> =
        work.query(QuerySpecification.withStatement(sqlStatement(statement)).bind(parameters)).map { row ->
            (row as? Map<*, *>)?.entries?.associate { (k, v) -> k.toString() to v } ?: row
        }

    private fun describe(action: MigrationAction): String = when (action) {
        is MigrationAction.Query -> "a query (${action.purpose})"
        is MigrationAction.Execute -> "a statement (${action.purpose})"
        is MigrationAction.Transaction -> "a transaction of ${action.statements.size} statement(s)"
        MigrationAction.Prepare -> "making the store's tables"
        MigrationAction.AssignStamp -> "stamping the graph"
        is MigrationAction.Lock -> "the lock"
    }
}
