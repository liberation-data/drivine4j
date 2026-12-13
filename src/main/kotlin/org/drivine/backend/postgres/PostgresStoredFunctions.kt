package org.drivine.backend.postgres

import org.drivine.cypher.sql.FailFunction
import java.sql.Connection
import java.sql.SQLException
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap

/**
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
 */
internal object PostgresStoredFunctions {

    /** The database, user and graph of each session found to have the function. */
    private val present: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /** The database, user and graph of each session found to have none, and when ([clock]) to ask again. */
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
    fun fail(connection: Connection, graph: String): Boolean {
        val key = "${connection.metaData.url}|${connection.metaData.userName}|$graph"
        if (key in present) return true
        val now = clock()
        if (absent[key]?.let { now - it < 0 } == true) return false
        val found = try {
            connection.prepareStatement(probe(graph)).use { statement ->
                statement.executeQuery().use { it.next() && it.getBoolean(1) }
            }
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

    /** Asks again, of every session, whether the store keeps the function of [graph]: it has just been ensured. */
    fun ensured(graph: String) {
        absent.keys.removeIf { it.endsWith("|$graph") }
    }

    /**
     * Asks again, of every session, whether the store keeps the function of [graph]: a statement found it gone, dropped
     * after a session found it (Postgres's `42883`, naming it), or its `EXECUTE` revoked (`42501`), so the next statement
     * is compiled without it.
     */
    fun dropped(graph: String) {
        present.removeIf { it.endsWith("|$graph") }
        absent.keys.removeIf { it.endsWith("|$graph") }
    }
}
