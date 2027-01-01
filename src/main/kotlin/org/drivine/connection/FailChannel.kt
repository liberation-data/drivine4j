package org.drivine.connection

import org.drivine.DrivineException
import org.drivine.cypher.sql.Carried
import org.drivine.cypher.sql.FailCode
import org.drivine.query.QuerySpecification
import org.neo4j.driver.Values
import org.neo4j.driver.exceptions.ClientException
import org.neo4j.driver.exceptions.Neo4jException
import java.sql.SQLException
import java.util.Collections
import java.util.IdentityHashMap

/**
 * The fail channel (liberation-data/drivine-cypher-spec#1019): a statement compiled from Cypher that fails as it runs, where
 * Neo4j fails the same statement over the same row, carries Neo4j's code at the start of its message, `<code>[;<neo4j>]|<message>`,
 * through each store's carrier. Here that code is read out of the store's error, as the spec's host.yaml `failures` says, and
 * raised as the error Neo4j's driver raises for the same failure ([raised]): a [ClientException] with the code's GQLSTATE, a
 * [Neo4jException] beneath it for each of its causes, and Neo4j's error code, as a statement run on Neo4j fails. So a caller
 * tells a failure by its GQLSTATE or its error code alike on every store. `DRIVINE_NOT_HELD`, Drivine's own, where Neo4j answers
 * the statement and the store can't hold the value or the compiler can't work it out yet, is raised as a [DrivineException],
 * never as one of Neo4j's errors. An error that carries no code is the store's own: those host.yaml's `failures.native` names
 * ([NATIVE]) are raised with their code too, and every other is left as it was.
 */
internal object FailChannel {

    /** An error a store raises itself that host.yaml's `failures.native` maps to a code, with Neo4j's error code for it where it isn't the code's. */
    data class Native(val store: DatabaseType, val errors: List<String>, val code: FailCode, val neo4j: String? = null, val message: String? = null)

    /** host.yaml's `failures.native`, entry by entry: HostSpecTest holds the two alike. */
    val NATIVE = listOf(
        Native(DatabaseType.POSTGRES, listOf("22012"), FailCode.DIVISION_BY_ZERO),
        Native(DatabaseType.ORACLE, listOf("ORA-01476"), FailCode.DIVISION_BY_ZERO),
        Native(DatabaseType.POSTGRES, listOf("23505"), FailCode.UNIQUE_CONSTRAINT),
        Native(DatabaseType.ORACLE, listOf("ORA-00001"), FailCode.UNIQUE_CONSTRAINT),
        Native(DatabaseType.SQLITE, listOf("SQLITE_CONSTRAINT_UNIQUE"), FailCode.UNIQUE_CONSTRAINT),
        Native(DatabaseType.POSTGRES, listOf("2201B"), FailCode.INVALID_VALUE, FailCode.REGEX_INVALID),
        Native(DatabaseType.ORACLE, (12725..12733).map { "ORA-$it" }, FailCode.INVALID_VALUE, FailCode.REGEX_INVALID),
        Native(DatabaseType.POSTGRES, listOf("22008"), FailCode.INVALID_VALUE, FailCode.TEMPORAL_TEXT_INVALID, "date/time field value out of range"),
        Native(DatabaseType.ORACLE, listOf("ORA-01839", "ORA-01843", "ORA-01847"), FailCode.INVALID_VALUE, FailCode.TEMPORAL_TEXT_INVALID),
    )

    /** What the driver gives Neo4j's errors for their classification, which Neo4j gives each of these. */
    private val CLIENT_ERROR = mapOf("_classification" to Values.value("CLIENT_ERROR"))

    /** What a [DrivineException] for `DRIVINE_NOT_HELD` says before the failure's message. */
    const val NOT_HELD = "This store can't hold or work out what Neo4j gives here: "

    private val PATTERN = Regex(FailCode.PATTERN)
    private val BY_CODE = FailCode.entries.associateBy { it.code }

    /**
     * The error to raise for [error], which a statement compiled from Cypher failed with on a store of [type]: Neo4j's for a code
     * the error or one of its causes carries, else Neo4j's for a store's own error host.yaml's `failures.native` maps, else null,
     * and [error] is raised as it is. Each error's cause alone is followed (never one it was raised while handling, which is
     * no cause of it), and each visited once, by identity, as causes can form a cycle.
     */
    fun raised(error: Throwable, type: DatabaseType, spec: QuerySpecification<*>? = null): RuntimeException? {
        val chain = causes(error)
        for (each in chain) {
            val (text, whole) = text(each) ?: continue
            val carried = carried(text, whole) ?: continue
            return raise(carried, message(text, whole), error, spec)
        }
        for (each in chain) {
            val sql = each as? SQLException ?: continue
            val native = native(sql, type) ?: continue
            val message = text(sql)?.first ?: native.code.name
            return raise(Carried(native.code, native.neo4j ?: native.code.neo4j), message, error, spec)
        }
        return null
    }

    /** [error] and each error beneath it by its cause, each once. */
    private fun causes(error: Throwable): List<Throwable> {
        val seen = Collections.newSetFromMap(IdentityHashMap<Throwable, Boolean>())
        return generateSequence(error) { it.cause }.takeWhile { seen.add(it) }.toList()
    }

    /**
     * The text a code is read in from [error], and whether it is read whole: Postgres's message apart from its context, where
     * its driver hands it apart (`PSQLException.getServerErrorMessage().getMessage()`), and SQLite's, which writes none, are
     * read whole; every other is read up to its context ([FailCode.beforeContext]). Null where the error gives no text.
     */
    private fun text(error: Throwable): Pair<String, Boolean>? {
        postgresMessage(error)?.let { return it to true }
        val message = error.message ?: return null
        return message to (error.javaClass.name == SQLITE_EXCEPTION)
    }

    private const val SQLITE_EXCEPTION = "org.sqlite.SQLiteException"

    /**
     * Postgres's message alone, without its context, where [error] is the Postgres driver's and the server sent one. Neither
     * store's driver is a dependency of Drivine's, so each is asked by reflection, as a user of one store needn't have the
     * other's on the classpath.
     */
    private fun postgresMessage(error: Throwable): String? =
        if (error.javaClass.name != "org.postgresql.util.PSQLException") null
        else runCatching {
            val detail = error.javaClass.getMethod("getServerErrorMessage").invoke(error) ?: return null
            detail.javaClass.getMethod("getMessage").invoke(detail) as String?
        }.getOrNull()

    /**
     * SQLite's result codes of [error], by the names the driver gives them (`SQLITE_CONSTRAINT_UNIQUE`), where it is SQLite's
     * driver's: its own, and that of each error of the driver's its text opens with inside the one before's brackets. A compiled
     * write runs in a function of Drivine's on the connection, whose statement's error SQLite raises as the function's,
     * `SQLITE_ERROR`, with the store's own inside it: `[SQLITE_ERROR] SQL error or missing database (org.sqlite.SQLiteException:
     * [SQLITE_CONSTRAINT_UNIQUE] …)`. A name in brackets anywhere else in the text is none: a function's message there may quote
     * a value of the user's.
     */
    private fun sqliteResults(error: SQLException): List<String> {
        if (error.javaClass.name != SQLITE_EXCEPTION) return emptyList()
        val own = runCatching { (error.javaClass.getMethod("getResultCode").invoke(error) as Enum<*>).name }.getOrNull()
        val text = error.message.orEmpty()
        val nested = generateSequence(SQLITE_NESTED.matchAt(text, 0)) { SQLITE_NESTED.matchAt(text, it.groups[1]!!.range.first - 1) }
        return listOfNotNull(own) + nested.map { it.groupValues[1] }
    }

    /** An error of SQLite's driver, its result code's name in brackets and its words, with another of the driver's inside its brackets, whose name is group 1. */
    private val SQLITE_NESTED = Regex("""\[SQLITE_[A-Z_]+] [^(\[]*\(org\.sqlite\.SQLiteException: \[(SQLITE_[A-Z_]+)]""")

    /** The code [text] carries: anywhere in it where [whole], else before its context, as host.yaml's `failures.excludes` says. */
    fun carried(text: String, whole: Boolean = false): Carried? =
        if (!whole) FailCode.carried(text)
        else PATTERN.findAll(text).firstNotNullOfOrNull { match ->
            BY_CODE[match.groupValues[1]]?.let { code -> Carried(code, code.neo4j?.let { own -> match.groupValues[2].ifEmpty { own } }) }
        }

    /**
     * The message after the bar in [text], to the end of its line, without the closing quote or brackets of the carrier's words
     * around it: Postgres's cast quotes the text (`invalid input syntax for type integer: "<code>|<message>"`), and SQLite's
     * JDBC driver writes its error in brackets (`SQL error or missing database (<code>|<message>)`), once more for each
     * function of Drivine's the failure is raised through, as a compiled write's is (`(…SQLiteException: [SQLITE_ERROR] … (<code>|<message>))`).
     */
    private fun message(text: String, whole: Boolean): String {
        val read = if (whole) text else FailCode.beforeContext(text)
        val match = PATTERN.findAll(read).first { BY_CODE[it.groupValues[1]] != null }
        val before = read.substring(0, match.range.first + 1)
        var message = read.substring(match.range.last + 1).substringBefore('\n').trimEnd()
        if (before.count { it == '"' } % 2 == 1) message = message.removeSuffix("\"")
        repeat(before.count { it == '(' } - before.count { it == ')' }) { message = message.removeSuffix(")") }
        return message
    }

    /** The entry of [NATIVE] that [error], a store's own of [type], is, or null. */
    fun native(error: SQLException, type: DatabaseType): Native? {
        val names = when (type) {
            DatabaseType.POSTGRES -> listOfNotNull(error.sqlState)
            DatabaseType.ORACLE -> listOfNotNull(error.errorCode.takeIf { it > 0 }?.let { "ORA-%05d".format(it) })
            DatabaseType.SQLITE -> sqliteResults(error)
            else -> emptyList()
        }
        if (names.isEmpty()) return null
        val message = text(error)?.first.orEmpty()
        return NATIVE.firstOrNull { it.store == type && names.any(it.errors::contains) && (it.message == null || it.message in message) }
    }

    /**
     * Neo4j's error for [carried], as its driver raises it: a [ClientException] of the code's GQLSTATE and Neo4j's error code, a
     * [Neo4jException] of each cause's GQLSTATE beneath it in order, its cause the next, and the store's [error] beneath the last;
     * or, for Drivine's own code, a [DrivineException].
     */
    private fun raise(carried: Carried, message: String, error: Throwable, spec: QuerySpecification<*>?): RuntimeException {
        val code = carried.code
        if (code == FailCode.DRIVINE_NOT_HELD) {
            return DrivineException("$NOT_HELD$message", error, spec)
        }
        val causes = code.causes.foldRight<String, Throwable>(error) { gqlStatus, beneath ->
            Neo4jException(gqlStatus, "error: $gqlStatus", "N/A", "$gqlStatus: $message", CLIENT_ERROR, beneath)
        }
        return ClientException(code.gqlStatus, "error: ${code.gqlStatus}", requireNotNull(carried.neo4j), message, CLIENT_ERROR, causes)
    }
}
