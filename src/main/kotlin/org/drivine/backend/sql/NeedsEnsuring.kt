package org.drivine.backend.sql

import org.drivine.cypher.sql.OracleCypherCompiler
import org.drivine.cypher.store.ddl.PostgresDdl
import java.sql.SQLException

/**
 * The failure of a store made in an earlier layout, used by a user who may not bring it up to date: the graph needs
 * ensuring by a user with DDL rights, and until then a compiled statement may call a function the store hasn't:
 * `<graph>_list_text`, which `toString()` of a list calls and which came with the store layout drivine:17
 * (drivine-cypher-spec#346), `<graph>_to_float`, which `toFloat()` of a text calls on Postgres and which came with
 * drivine:18 (drivine-cypher-spec#633), or those that came with drivine:23: `<graph>_key_text`, which a map's text writes
 * each key by (drivine-cypher-spec#966), and the casing compiled `toLower()` and `toUpper()` call, `<graph>_lower` on
 * Postgres and Oracle, and Oracle's `<graph>_lower_short`, `<graph>_upper` and `<graph>_upper_short` (#953). Worded alike in the three libraries, and ending with the current layout's page,
 * so the error says what to do. The store's own error is kept as the cause.
 */
internal object NeedsEnsuring {

    /** The store layout whose functions a store made earlier lacks: what the node table's mark names, as `drivine:19`. */
    const val LAYOUT: String = PostgresDdl.VERSION

    /** The page that says what the layout [LAYOUT] brought and how a store is brought to it. */
    val PAGE: String = "https://drivine.org/store-layout/${LAYOUT.substringAfter(':')}/"

    /**
     * Why ensuring the graph [graph] failed: its user may not bring it to the layout [LAYOUT], [function], a function a
     * compiled statement calls, among what that makes.
     */
    fun ensuring(graph: String, function: String): String {
        val calledBy = functions(graph)[function]?.first ?: "a compiled statement"
        return "The graph '$graph' needs ensuring by a user with DDL rights: this user may not bring its tables and functions " +
            "to the store layout $LAYOUT, among them $function, which $calledBy calls - see $PAGE"
    }

    /**
     * The functions of the graph [graph] a compiled statement may call that a store made in an earlier layout lacks, by
     * name: what calls each, and the store layout it came with.
     */
    private fun functions(graph: String): Map<String, Pair<String, String>> {
        // Oracle's are named alike; Oracle keeps the casing of a short text, and toUpper()'s, besides.
        val casing = OracleCypherCompiler.casingNames(graph)
        return mapOf(
            PostgresDdl.listTextName(graph) to ("toString() of a list" to "drivine:17"),
            PostgresDdl.toFloatName(graph) to ("toFloat() of a text" to "drivine:18"),
            PostgresDdl.keyTextName(graph) to ("toString() of a map" to "drivine:23"),
            casing.lowerShort to ("toLower() of a text, or a lowercased copy" to "drivine:23"),
            casing.upperShort to ("toUpper() of a text" to "drivine:23"),
            casing.lower to ("toLower() of a text, or a lowercased copy" to "drivine:23"),
            casing.upper to ("toUpper() of a text" to "drivine:23"),
        )
    }

    /**
     * Why a statement failed on the graph [graph]: its store has no [function], which a statement called. Each function
     * is named with what calls it and the layout it came with, alike in the three libraries.
     */
    fun missing(graph: String, function: String): String {
        val (calledBy, layout) = functions(graph)[function] ?: ("a compiled statement" to LAYOUT)
        return "The graph '$graph' needs ensuring by a user with DDL rights: its function $function, which $calledBy " +
            "calls, is missing (it came with the store layout $layout) - see $PAGE"
    }

    /**
     * The function of the graph [graph] that [message], a store's error for a function it has none of, names, among those
     * a store made in an earlier layout lacks ([functions]); null where it names none.
     */
    fun named(graph: String, message: String): String? =
        // The longest that matches, whatever the order, and each as a whole name, so `<graph>_lower` is no part of
        // `<graph>_lower_short` or `<graph>_lowered`.
        functions(graph).keys.sortedByDescending { it.length }.firstOrNull { Regex("(?<![A-Za-z0-9_$#])${Regex.escape(it)}(?![A-Za-z0-9_$#])", RegexOption.IGNORE_CASE).containsMatchIn(message) }

    /** Whether [failure], or a cause under it, is Postgres's insufficient privilege (`42501`). */
    fun refusedOnPostgres(failure: Throwable): Boolean =
        generateSequence(failure) { it.cause }.take(10).any { it is SQLException && it.sqlState == "42501" }
}
