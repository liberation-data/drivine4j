package org.drivine.backend.sql

import org.drivine.cypher.store.ddl.PostgresDdl
import java.sql.SQLException

/**
 * The failure of a store made in an earlier layout, used by a user who may not bring it up to date: the graph needs
 * ensuring by a user with DDL rights, and until then a compiled statement may call a function the store hasn't, as
 * `<graph>_list_text`, which `toString()` of a list calls and which came with the store layout drivine:17
 * (drivine-cypher-spec#346). Worded alike in the three libraries, and ending with the layout's page, so the error says
 * what to do. The store's own error is kept as the cause.
 */
internal object NeedsEnsuring {

    /** The store layout whose functions a store made earlier lacks: what the node table's mark names, as `drivine:17`. */
    const val LAYOUT: String = PostgresDdl.VERSION

    /** The page that says what the layout [LAYOUT] brought and how a store is brought to it. */
    val PAGE: String = "https://drivine.org/store-layout/${LAYOUT.substringAfter(':')}/"

    /** Why ensuring the graph [graph] failed: its user may not make [function] and the rest of the layout. */
    fun ensuring(graph: String, function: String): String =
        "The graph '$graph' needs ensuring by a user with DDL rights: this user may not bring its tables and functions to the " +
            "store layout $LAYOUT, which brought $function, which toString() of a list calls - see $PAGE"

    /** Why a statement failed on the graph [graph]: its store has no [function], which a statement called. */
    fun missing(graph: String, function: String): String =
        "The graph '$graph' needs ensuring by a user with DDL rights: its function $function, which toString() of a list " +
            "calls, is missing (it came with the store layout $LAYOUT) - see $PAGE"

    /** Whether [failure], or a cause under it, is Postgres's insufficient privilege (`42501`). */
    fun refusedOnPostgres(failure: Throwable): Boolean =
        generateSequence(failure) { it.cause }.take(10).any { it is SQLException && it.sqlState == "42501" }
}
