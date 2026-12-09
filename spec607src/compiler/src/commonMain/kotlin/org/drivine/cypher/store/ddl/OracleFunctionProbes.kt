package org.drivine.cypher.store.ddl

import org.drivine.DrivineInternalApi
import org.drivine.cypher.sql.OracleCypherCompiler
import org.drivine.cypher.sql.TemporalArithmeticFunction

/**
 * How a library finds which of the graph's Oracle functions its session may call, so it compiles a statement to call only
 * those (liberation-data/drivine4j#808, #811): one statement for each of the compiler's flags, which calls every function the
 * flag lets the compiler call, and the errors that mean the session has no such function to call. A store an earlier version
 * made may have some and not others, and another user's may stand behind a synonym, so each is found by calling it, not by
 * looking in the catalog. drivine4j's `OracleStoredFunctions` runs these; TypeScript and Python read them through the JSON entry
 * (`storeStatements`), so the three probe alike.
 */
@DrivineInternalApi
object OracleFunctionProbes {

    /**
     * The statement that calls every function the compiler flag names calls, by the flag's name: `nullsEqualStored`,
     * `eraStored` (the era functions and the temporal key, which the compiler calls on the one flag, drivine4j#808) and
     * `temporalArithmeticStored` (which calls the era functions and the key in turn, so where they are missing it is there
     * but not valid, drivine4j#811, and the list's text, `toString()`'s, which the compiler calls on the same flag,
     * drivine-cypher-spec#346). Each gives a row where the session may call them all.
     */
    fun probes(graph: String): Map<String, String> =
        calls(graph).mapValues { (_, each) -> "SELECT ${each.values.joinToString(", ")} FROM DUAL" }

    /**
     * For each flag of [probes], each function it lets the compiler call, by its name, and a statement that calls that one
     * alone, so a library whose flag's probe finds no function to call names the one the session may not call: one flag
     * gates the function of temporal arithmetic and the list's text together (drivine-cypher-spec#346). Each statement fails
     * as its flag's does ([NO_FUNCTION]).
     */
    fun functions(graph: String): Map<String, Map<String, String>> =
        calls(graph).mapValues { (_, each) -> each.mapValues { (_, call) -> "SELECT $call FROM DUAL" } }

    /** For each flag, each function it gates, by its name, and the call of it [probes] and [functions] select, so the two agree. */
    private fun calls(graph: String): Map<String, Map<String, String>> {
        val era = OracleCypherCompiler.eraName(graph)
        val eraDate = OracleCypherCompiler.eraDateName(graph)
        val key = OracleCypherCompiler.temporalKeyName(graph)
        val nullsEqual = OracleCypherCompiler.nullsEqualName(graph)
        val arithmetic = TemporalArithmeticFunction.name(graph)
        val listText = OracleCypherCompiler.listTextName(graph)
        return linkedMapOf(
            "nullsEqualStored" to linkedMapOf(nullsEqual to "$nullsEqual(JSON('[1]'), JSON('[1]'))"),
            "eraStored" to linkedMapOf(
                era to "$era('0000-01-01')",
                eraDate to "$eraDate('-0001-01-01')",
                key to "$key('date', '2024-01-01')",
            ),
            "temporalArithmeticStored" to linkedMapOf(
                arithmetic to "JSON_SERIALIZE($arithmetic('+', JSON('{\"\$t\":\"date\",\"v\":\"2024-01-01\"}'), " +
                    "JSON('{\"\$t\":\"duration\",\"v\":\"P1D\"}')))",
                listText to "$listText(JSON('[1]'))",
            ),
        )
    }

    /**
     * The Oracle error numbers a probe that finds no function to call fails with: ORA-00904 where there is none, or none the
     * session may call (and of a synonym for one that is gone), ORA-06575 where it is not valid, and ORA-00942 or ORA-01031
     * where something it reads is not granted. Any other error, a connection lost among them, is the statement's to report.
     */
    val NO_FUNCTION: List<Int> = listOf(904, 942, 1031, 6575)
}
