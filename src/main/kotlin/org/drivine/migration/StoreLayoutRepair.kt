package org.drivine.migration

import org.drivine.DrivineException
import org.drivine.connection.JdbcConnectionProvider
import org.drivine.cypher.store.migrate.LayoutRepairer
import org.drivine.cypher.store.migrate.RepairRequest
import org.drivine.cypher.store.migrate.RepairStep
import org.slf4j.LoggerFactory

/**
 * Re-encodes, in a graph of store layout 2 on Postgres, Oracle or SQLite, the values a client of layout 1 wrote to it
 * after its migration, as layout 2 holds them (liberation-data/drivine-cypher-spec#623): a text in a property declared a
 * date or a moment, a whole number in one declared a float, base64 text or an unsigned list in one declared bytes, and a
 * name or map key of one `$`. Such a value is otherwise silently wrong: `WHERE p.born < date(…)` passes over a date held
 * as text. The shared module's [LayoutRepairer] decides each round, as every library repairs alike; this runs what it
 * decides on the provider's store, and gives back what it reports, as a [MigrationReport].
 *
 * Unlike a [StoreLayoutMigration], a repair is safe to run at any time, while the graph is in use, and as often as wanted:
 * it changes no layout, holds no lock, and keeps no checkpoint. It reads only the rows that may hold a value in layout 1's
 * shape, batch by batch, and writes a row only where it changes it, and only where the row still holds what it read, so a
 * row the application writes meanwhile is left as it is, for the next repair. A value layout 2 wrote is never changed,
 * and a repair repaired again changes nothing.
 *
 * It is told by [declarations] which properties hold dates, moments, floats and bytes, the same ones a migration is told
 * ([StoreLayoutMigration.declarationsOf]). The report lists, and keeps, a declared value of the rows it reads that is
 * neither of its kind nor in layout 1's shape of it; a migration's dry run, which reads every row, lists every one. A
 * repair runs only on a graph judged of layout 2: one of layout 1 is migrated, not repaired.
 *
 * No store refuses a client of layout 1's write yet: Postgres and Oracle are to, by a version gate (spec #623), and a
 * repair will then be the safety net for writes that came before it; on SQLite, which can have no gate, a repair is how
 * such a write is put right.
 *
 * @param provider the store and graph to repair
 */
class StoreLayoutRepair(private val provider: JdbcConnectionProvider) {

    private val graph = provider.sqlGraph
        ?: throw DrivineException("A store layout repair runs on Postgres, Oracle or SQLite, which keep a graph in tables, not on ${provider.type}.")
    private val store = graph.store

    /**
     * Repairs the graph, or with [dryRun] reports what a repair would change and writes nothing, by [declarations], reading
     * [batchSize] rows at a time. A declaration is refused before anything runs, with an [IllegalArgumentException], where
     * one label's property is declared two kinds, or where it is Drivine's own label's, and so is a [batchSize] under 1.
     * The report ends `repaired`, `dryRun`, or, on a graph there is nothing to repair in, `empty`; one it can't repair,
     * `refused`, with the reason; and a statement that failed, `failed`, with the store's message: run it again.
     */
    @JvmOverloads
    fun repair(
        declarations: List<Declaration>,
        batchSize: Int = 1000,
        dryRun: Boolean = false,
    ): MigrationReport = repair(declarations, batchSize, dryRun, null)

    /** [repair], with [meanwhile] run before each batch's writes: a test's write, as an application's between a read and a write. */
    internal fun repair(declarations: List<Declaration>, batchSize: Int, dryRun: Boolean, meanwhile: (() -> Unit)?): MigrationReport {
        val repairer = LayoutRepairer(store)
        val request = RepairRequest(declarations.map { it.toModule() }, batchSize, dryRun)
        repairer.validate(request)?.let { throw IllegalArgumentException(it) }
        return LayoutRun(provider, graph, "store layout repair", logger, meanwhile).use { run ->
            var step = repairer.start(request)
            while (step is RepairStep.Run) step = repairer.resume(step.state, run.perform(step.actions))
            val report = MigrationReport.of((step as RepairStep.Done).report)
            logger.info("Store layout repair of '{}': {}: {}", store.name, report.status?.word, report.message)
            report
        }
    }

    private companion object {
        private val logger = LoggerFactory.getLogger(StoreLayoutRepair::class.java)
    }
}
