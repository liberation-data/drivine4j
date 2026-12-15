package org.drivine.backend.postgres

import org.drivine.cypher.sql.FailFunction
import org.drivine.cypher.store.ddl.PostgresFunctionProbes
import java.sql.Connection
import java.sql.SQLException
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap

/**
 * Which of a Postgres graph's functions a statement is compiled to call: `<graph>_fail` ([fail]), and `<graph>_list_text`
 * ([listText]).
 *
 * Whether a Postgres graph's store keeps `<graph>_fail(text)`, the function a refusal as a row reaches it calls, where the
 * session may execute it ([probe]), so the statement fails with the compiler's message alone ([FailFunction],
 * drivine-cypher-spec#400). The module's ensuring block makes it where it is missing, where the user may make a function;
 * a store made before it, and not ensured since, or ensured by a user who may not, has none, and a statement is then
 * compiled to cast the message to a number, as before: Postgres's error reads
 * `invalid input syntax for type integer: "<message> …"`.
 *
 * Asked only by a statement that has such a refusal, by `to_regprocedure` and `has_function_privilege`, which read the
 * catalog and fail for nothing, so a transaction open on the connection is left as it was. Remembered as
 * [org.drivine.backend.oracle.OracleStoredFunctions] remembers its own: for the database, its user and the graph, a store
 * that has it for as long as the JVM runs (or until a statement finds it gone, [dropped]), and one that has none for
 * [ABSENT_FOR], or until the graph is ensured in this JVM ([ensured]), so a store without it is not asked on every
 * statement, and a graph ensured later gains it.
 *
 * Whether `toString()` of a list calls `<graph>_list_text`, the compiler's `listTextStored` (drivine-cypher-spec#566): the
 * module's probe ([PostgresFunctionProbes]) gives a row only where the session may call it and Postgres's JIT won't compile
 * it on every call, as it does at the default `jit_above_cost`, some 17 ms a row (drivine-cypher-spec#697); anywhere else,
 * no row or an error, the list's text is written out, which gives the same text. Asked, and remembered, as [fail] is; the
 * probe calls the function, so it fails where there is none, and is run within a savepoint where a transaction is open, so
 * the transaction is left as it was.
 */
internal object PostgresStoredFunctions {

    /** The flag, database, user and graph of each session found to call the flag's function. */
    private val present: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /** The flag, database, user and graph of each session found not to, and when ([clock]) to ask again. */
    private val absent: ConcurrentHashMap<String, Long> = ConcurrentHashMap()

    /** How long a session found to have no function is taken to have none before it is asked again. */
    val ABSENT_FOR: Duration = Duration.ofSeconds(60)

    /** Nanoseconds, as [System.nanoTime] counts them: replaced by a test that lets [ABSENT_FOR] pass. */
    internal var clock: () -> Long = System::nanoTime

    /**
     * The statement that finds the function of the graph [graph]: a row whose value is whether there is one the session may
     * execute. A function there is, that the session may not execute (its `EXECUTE` revoked from `PUBLIC`), fails every
     * statement that calls it as it starts, over rows that never reach the refusal too: such a session is compiled to cast.
     */
    fun probe(graph: String): String =
        "SELECT coalesce(has_function_privilege(to_regprocedure('${FailFunction.name(graph)}(text)'), 'EXECUTE'), false)"

    /**
     * Whether [connection]'s store keeps the function of the graph [graph] a refusal as a row reaches it calls. A probe that
     * fails, as in a transaction an earlier statement aborted, finds none and is not remembered: the statement compiled
     * without it then fails as that transaction says.
     */
    fun fail(connection: Connection, graph: String): Boolean = asked("fail", connection, graph) {
        connection.prepareStatement(probe(graph)).use { statement ->
            statement.executeQuery().use { it.next() && it.getBoolean(1) }
        }
    }

    /**
     * Whether [connection]'s session should call the graph [graph]'s `<graph>_list_text` for `toString()` of a list: the
     * module's probe gives a row. One that gives none, or fails, says no; one that fails as where there is no function to
     * call ([PostgresFunctionProbes.NO_FUNCTION]) is remembered as giving none, so a store without it is not asked on every
     * statement.
     */
    fun listText(connection: Connection, graph: String): Boolean = asked("listText", connection, graph) {
        try {
            saved(connection) {
                connection.prepareStatement(PostgresFunctionProbes.probes(graph).getValue("listTextStored")).use { statement ->
                    statement.executeQuery().use { it.next() }
                }
            }
        } catch (e: SQLException) {
            if (e.sqlState in PostgresFunctionProbes.NO_FUNCTION) false else throw e
        }
    }

    /**
     * What [probe] finds of [connection]'s session for [flag] and the graph [graph], remembered as [PostgresStoredFunctions]
     * says, by the flag too: what one flag's probe found is no answer for the other's. A probe that fails finds none, and is
     * not remembered.
     */
    private fun asked(flag: String, connection: Connection, graph: String, probe: () -> Boolean): Boolean {
        val key = "$flag|${connection.metaData.url}|${connection.metaData.userName}|$graph"
        if (key in present) return true
        val now = clock()
        if (absent[key]?.let { now - it < 0 } == true) return false
        val found = try {
            probe()
        } catch (e: SQLException) {
            return false
        }
        if (found) {
            present += key
            absent.remove(key)
        } else {
            absent[key] = now + ABSENT_FOR.toNanos()
        }
        return found
    }

    /**
     * What [probe] gives, run within a savepoint where [connection] has a transaction open, and rolled back to it where it
     * fails: Postgres aborts a transaction a statement fails in, and every statement after it would fail.
     */
    private fun <T> saved(connection: Connection, probe: () -> T): T {
        if (connection.autoCommit) return probe()
        val savepoint = connection.setSavepoint()
        val given = try {
            probe()
        } catch (e: SQLException) {
            try {
                connection.rollback(savepoint)
            } catch (rolledBack: SQLException) {
                e.addSuppressed(rolledBack)
            }
            throw e
        }
        connection.releaseSavepoint(savepoint)
        return given
    }

    /** Asks again, of every session, whether the store keeps the functions of [graph]: it has just been ensured. */
    fun ensured(graph: String) {
        absent.keys.removeIf { it.endsWith("|$graph") }
    }

    /**
     * Asks again, of every session, whether the store keeps the functions of [graph]: a statement found one gone, dropped
     * after a session found it (Postgres's `42883`, naming it), or its `EXECUTE` revoked (`42501`), so the next statement
     * is compiled without it.
     */
    fun dropped(graph: String) {
        present.removeIf { it.endsWith("|$graph") }
        absent.keys.removeIf { it.endsWith("|$graph") }
    }
}
