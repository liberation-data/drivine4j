package org.drivine.backend.oracle

import org.drivine.cypher.sql.FailFunction
import org.drivine.cypher.sql.OracleCypherCompiler
import org.drivine.cypher.sql.TemporalArithmeticFunction
import org.drivine.cypher.store.ddl.OracleDdl
import org.drivine.cypher.store.ddl.OracleFunctionProbes
import org.slf4j.LoggerFactory
import java.sql.Connection
import java.sql.SQLException
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap

/**
 * Whether a session may call the functions a graph's store keeps beside its tables (see [OracleGraph.functions]). A store
 * made by an earlier version lacks those added since until the graph is ensured again, and a user who may not make a function
 * (`CREATE PROCEDURE`) has none at all: a Cypher statement is then compiled to call none of those it lacks, and says so
 * once for each graph and function.
 *
 * Asked only by a statement that would call one. A session that may call it is remembered for the database, its user and
 * the graph, for as long as the JVM runs: a function dropped after that is not noticed, and a statement that calls it fails
 * until the graph is ensured again (or the JVM restarts). One that may not is remembered for [ABSENT_FOR], or until the
 * graph is ensured in this JVM (see [OracleGraph.ensure]), so a store without the function is not asked on every statement,
 * and a graph ensured later still gains it.
 */
internal object OracleStoredFunctions {

    private val logger = LoggerFactory.getLogger(OracleStoredFunctions::class.java)

    /** The function, and the database, user and graph, of each session found to call it. */
    private val callable: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /** The function, and the database, user and graph, of each session found to call none, and when ([clock]) to ask again. */
    private val absent: ConcurrentHashMap<String, Long> = ConcurrentHashMap()

    /** The function, and the database, user and graph, of each session that was said to have none. */
    private val warned: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /** How long a session found to call no function is taken to call none before it is asked again. */
    val ABSENT_FOR: Duration = Duration.ofSeconds(60)

    /** Nanoseconds, as [System.nanoTime] counts them: replaced by a test that lets [ABSENT_FOR] pass. */
    internal var clock: () -> Long = System::nanoTime

    /**
     * The errors calling a function there is none of gives: `ORA-00904` where there is none, or none the session may call
     * (Oracle says the same of one it may not execute, and of a synonym for one that is gone), `ORA-06575` where it is not
     * valid, and `ORA-00942` or `ORA-01031` where something it reads is not granted. Any other error, a connection lost
     * among them, is the statement's to report.
     */
    private val NO_FUNCTION = OracleFunctionProbes.NO_FUNCTION.toSet()

    /**
     * The shared module's statement that calls every function the compiler flag [flag] lets it call, so the session is
     * asked of exactly the functions a statement compiled under that flag calls, as Drivine for TypeScript and drivine-python
     * ask (drivine4j#961): the flag `temporalArithmeticStored` gates the list's text function too
     * (drivine-cypher-spec#346), which a store an earlier version made may lack.
     */
    private fun probe(graph: String, flag: String): String = OracleFunctionProbes.probes(graph).getValue(flag)

    /**
     * Whether [connection] may call the function the graph [graph] compares two values that may hold a null by. It calls
     * the function: a function another user's store keeps, read through a synonym, is called as the graph's tables are.
     * A query that fails rolls back only itself, so a transaction open on [connection] is left as it was. The graph's
     * `<graph>_text_float`, which `toFloat()` of a text calls and a store made before the layout drivine:18 lacks, is asked
     * of with it, as the compiler calls both or neither (drivine-cypher-spec#624): where either is missing, the warning
     * names both (#977).
     *
     * @throws SQLException where calling it fails for any reason but there being no function it may call
     */
    fun nullsEqual(connection: Connection, graph: String): Boolean =
        callable(connection, graph, nullsEqualNames(graph), probe(graph, "nullsEqualStored")) {
            "Until the graph is ensured by such a user, a Cypher statement that writes, or the step of a reduce(), compares two " +
                "lists or maps that hold a null and differ as JSON as false, where Cypher may give null, and reads a text in " +
                "toFloat() that isn't a plain decimal, such as '1_000' or '0x10', as null."
        }

    /** The functions of the graph [graph] that nulls_equal's flag gates, as a warning and a refusal name them: either may be missing. */
    private fun nullsEqualNames(graph: String): String =
        "${OracleCypherCompiler.nullsEqualName(graph)} or ${OracleCypherCompiler.textFloatName(graph)}"

    /**
     * Whether [connection] may call both the functions the graph [graph] renumbers a year that may be BC by, and its function
     * of a temporal value's sort key, as [nullsEqual] asks of its own. The compiler calls all three on the one flag,
     * `eraStored`, so they are asked of together: a statement that calls any is compiled to call none where the session may
     * not call one (#808). A store that has none gives the same rows, planned more slowly. They are asked of apart from
     * [nullsEqual]'s, which a store made by a version before them has.
     *
     * @throws SQLException where calling them fails for any reason but there being no function it may call
     */
    fun era(connection: Connection, graph: String): Boolean {
        val era = OracleCypherCompiler.eraName(graph)
        val eraDate = OracleCypherCompiler.eraDateName(graph)
        val temporalKey = OracleCypherCompiler.temporalKeyName(graph)
        return callable(connection, graph, "$era, $eraDate and $temporalKey", probe(graph, "eraStored")) {
            "Until the graph is ensured by such a user, Oracle takes longer to plan a Cypher statement that reads or writes " +
                "a date or a moment whose year may be before 1000; it gives the same rows."
        }
    }

    /**
     * Whether [connection] may call the function the graph [graph] works out `+`, `-`, `*` and `/` of a temporal value read
     * from the store by (drivine4j#418), as [era] asks of its own. It calls the era functions and the temporal key function,
     * so a store without those has it, but not valid, and a statement is compiled to call it only where it may be called:
     * else such arithmetic fails by name as the statement runs (drivine-cypher-spec#250). The graph's `<graph>_list_text`,
     * which a store made before the layout drivine:17 lacks, is asked of with it, as the compiler calls both or neither
     * (drivine-cypher-spec#346): where it is missing, the warning names it too.
     *
     * @throws SQLException where calling it fails for any reason but there being no function it may call
     */
    fun temporalArithmetic(connection: Connection, graph: String): Boolean {
        val name = "${TemporalArithmeticFunction.name(graph)} or ${OracleCypherCompiler.listTextName(graph)}"
        return callable(connection, graph, name, probe(graph, "temporalArithmeticStored")) {
            "Until the graph is ensured by such a user, `+`, `-`, `*` and `/` of a temporal value read from the store fail by " +
                "name, and toString() of a list whose items' kinds a statement doesn't know is written inline, the same text."
        }
    }

    /**
     * Whether [connection] may call the function the graph [graph] fails a statement by, with the compiler's message, as a
     * row reaches a refusal ([FailFunction], drivine-cypher-spec#400), as [era] asks of its own. A store made before the
     * module had it gains it when it is next ensured; until then such a statement fails by reading the message as a
     * number, and Oracle's `ORA-01722` names only its first character.
     *
     * @throws SQLException where calling it fails for any reason but there being no function it may call
     */
    fun fail(connection: Connection, graph: String): Boolean =
        callable(connection, graph, FailFunction.name(graph), probe(graph, "failStored")) {
            "Until the graph is ensured by such a user, a Cypher statement refused as a row reaches the refusal fails with " +
                "ORA-01722, which names only the first character of the refusal's message, and not with ORA-20419 and the message."
        }

    /**
     * Whether [connection] may call the graph [graph]'s functions of casing, `<graph>_lower`, `<graph>_lower_short`,
     * `<graph>_upper` and `<graph>_upper_short` ([OracleCypherCompiler.casingNames]), which compiled `toLower()` and
     * `toUpper()` call with the compiler flag `casingStored` (drivine-cypher-spec#919), as [era] asks of its own. A store made
     * before them, or by a user who may not make a function, has none: a statement is then compiled with the casing written
     * out, which gives the same text, and the lowercased copies are lowered by the same SQL written out ([lowering]).
     *
     * @throws SQLException where calling them fails for any reason but there being no function it may call
     */
    fun casing(connection: Connection, graph: String): Boolean =
        callable(connection, graph, casingNames(graph), probe(graph, "casingStored")) {
            "Until the graph is ensured by such a user, toLower() and toUpper() write the casing out where they are read, the " +
                "same text, which Oracle may take past PGA_AGGREGATE_LIMIT to parse (ORA-04036) where a statement groups and " +
                "orders by one, and the lowercased copies are lowered by that SQL written out."
        }

    /** The functions of the graph [graph] that `casingStored` gates, as a warning and a refusal name them: any may be missing. */
    private fun casingNames(graph: String): String =
        OracleCypherCompiler.casingNames(graph).all.let { it.dropLast(1).joinToString(", ") + " or " + it.last() }

    /**
     * The note the object manager's statements that lower a copy carry ([LOWERS]): the fill of the copies and the write block,
     * each written to lower by the graph's `<graph>_lower` ([org.drivine.cypher.store.ddl.OracleDdl.lowered],
     * [org.drivine.cypher.store.ddl.OracleDdl.loweredInto] with `casingStored`), for [lowering] to write out as it runs.
     */
    const val LOWERS = "/*drivine:lowers*/"

    /**
     * [sql], a statement of the object manager's, as [connection] may run it on the graph [graph]. One noted [LOWERS] lowers
     * each copy by `<graph>_lower`, `casingStored`'s form; where the session may not call the graph's functions of casing
     * ([casing]), each call of it is written out as the module writes it with `casingStored` false, so the copies are lowered
     * by the same SQL as a lookup compiled without the functions lowers its value (drivine-cypher-spec#919). Any other is
     * [sql] as it is, asking nothing.
     *
     * @throws SQLException where asking fails for any reason but there being no function it may call
     */
    fun lowering(connection: Connection, graph: String, sql: String): String =
        if (!sql.contains(LOWERS) || casing(connection, graph)) sql else writtenOut(graph, sql)

    /**
     * [sql] with each call of the graph [graph]'s `<graph>_lower` written out, as the module's lowering with `casingStored`
     * false writes it: a PL/SQL assignment of the call to a variable by [OracleDdl.loweredInto], and any other call by
     * [OracleDdl.lowered], its argument read to its closing parenthesis outside a quoted literal.
     */
    internal fun writtenOut(graph: String, sql: String): String {
        val ddl = OracleDdl(graph)
        val call = "${ddl.lower}("
        val assigned = Regex("""(\w+) := ${Regex.escape(call)}([A-Za-z_][\w.]*)\);""")
        val statements = assigned.replace(sql) { m -> ddl.loweredInto(m.groupValues[1], m.groupValues[2], casingStored = false) }
        val out = StringBuilder()
        var at = 0
        while (true) {
            val start = statements.indexOf(call, at)
            // A call of the graph's own function, not of one whose name ends with it.
            if (start < 0) break
            if (start > 0 && (statements[start - 1].isLetterOrDigit() || statements[start - 1] == '_' || statements[start - 1] == '$')) {
                out.append(statements, at, start + call.length)
                at = start + call.length
                continue
            }
            val end = closing(statements, start + call.length)
            out.append(statements, at, start).append(ddl.lowered(statements.substring(start + call.length, end), casingStored = false))
            at = end + 1
        }
        return out.append(statements, at, statements.length).toString()
    }

    /** The index of the parenthesis in [sql] that closes the one before [from], read outside quoted literals. */
    private fun closing(sql: String, from: Int): Int {
        var depth = 0
        var i = from
        var quoted = false
        while (i < sql.length) {
            val c = sql[i]
            when {
                quoted -> if (c == '\'') {
                    if (i + 1 < sql.length && sql[i + 1] == '\'') i++ else quoted = false
                }
                c == '\'' -> quoted = true
                c == '(' -> depth++
                c == ')' -> if (depth == 0) return i else depth--
            }
            i++
        }
        throw IllegalArgumentException("A call of the graph's function of lowering is not closed: $sql")
    }

    /** Whether [connection] may call [name], the function or functions of [graph] that [query] calls, saying [lost] once where it may not. */
    private fun callable(connection: Connection, graph: String, name: String, query: String, lost: () -> String): Boolean {
        val key = "$name|${connection.metaData.url}|${connection.metaData.userName}|$graph"
        if (key in callable) return true
        val now = clock()
        if (absent[key]?.let { now - it < 0 } == true) return false
        val found = try {
            connection.prepareStatement(query).use { statement -> statement.executeQuery().use { it.next() } }
        } catch (e: SQLException) {
            if (e.errorCode !in NO_FUNCTION) throw e
            false
        }
        if (found) {
            callable += key
            absent.remove(key)
        } else {
            absent[key] = now + ABSENT_FOR.toNanos()
        }
        if (!found && warned.add(key)) {
            logger.warn(
                "The Oracle graph '{}' has no function {}, which the graph is made with where its user may make a function " +
                    "(CREATE PROCEDURE, which the RESOURCE role grants). {}",
                graph, name, lost(),
            )
        }
        return found
    }

    /** The name a statement notes it calls [nullsEqual]'s function by: see [noted]. */
    const val NULLS_EQUAL = "nullsEqual"

    /** The name a statement notes it calls [era]'s functions by: see [noted]. */
    const val ERA = "era"

    /** The name a statement notes it calls [temporalArithmetic]'s functions by: see [noted]. */
    const val TEMPORAL_ARITHMETIC = "temporalArithmetic"

    /** The name a statement notes it calls [casing]'s functions by: see [noted]. */
    const val CASING = "casing"

    /** A note of a stored function a statement calls, as [noted] writes it. */
    private val NOTE = Regex("""/\*drivine:calls (\w+)\*/""")

    /**
     * The comment that says a statement calls [calls], the functions the object manager's fragments in it call (see
     * `CypherCompile.FragmentCompiler.calls`), for [refusal] to read as it runs: empty where they call none. TypeScript and
     * Python note them the same way.
     */
    fun noted(calls: Set<String>): String = calls.joinToString("") { "/*drivine:calls $it*/" }

    /**
     * Why [connection] may not run [sql], a statement of the object manager's whose fragments call the functions of the
     * graph [graph] that it notes ([noted]); null where it may call each, or calls none. The module compiles a fragment to
     * call those the store keeps, and the object manager's SQL can't be compiled again without them, as a Cypher statement
     * is: run, it would fail by name (ORA-00904) where the store was made by a user who may not make a function (drivine4j#973).
     *
     * @throws SQLException where asking fails for any reason but there being no function it may call
     */
    fun refusal(connection: Connection, graph: String, sql: String): String? {
        // Every Oracle statement of the object manager comes here, a bulk save's block several MB: most carry no note.
        if (!sql.contains("/*drivine:calls ")) return null
        val calls = NOTE.findAll(sql).map { it.groupValues[1] }.toSet()
        if (calls.isEmpty()) return null
        val missing = buildList {
            if (NULLS_EQUAL in calls && !nullsEqual(connection, graph)) add(nullsEqualNames(graph))
            if (ERA in calls && !era(connection, graph)) {
                addAll(listOf(OracleCypherCompiler.eraName(graph), OracleCypherCompiler.eraDateName(graph), OracleCypherCompiler.temporalKeyName(graph)))
            }
            if (TEMPORAL_ARITHMETIC in calls && !temporalArithmetic(connection, graph)) add(TemporalArithmeticFunction.name(graph))
            if (CASING in calls && !casing(connection, graph)) add(casingNames(graph))
        }
        if (missing.isEmpty()) return null
        val named = if (missing.size == 1) missing.single() else missing.dropLast(1).joinToString(", ") + " and " + missing.last()
        return "The query DSL's statement calls $named, ${if (missing.size > 1) "functions" else "a function"} the Oracle graph " +
            "'$graph' keeps, which this session may not call. Ensure the graph as a user who may make a function " +
            "(CREATE PROCEDURE, which the RESOURCE role grants), or compare the value in a Cypher statement."
    }

    /** Asks again, of every session, whether it may call the functions of [graph]: it has just been ensured. */
    fun ensured(graph: String) {
        absent.keys.removeIf { it.endsWith("|$graph") }
    }
}
