package org.drivine.cypher.spec

import com.fasterxml.jackson.annotation.JsonIgnore
import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory
import com.fasterxml.jackson.module.kotlin.readValue
import com.fasterxml.jackson.module.kotlin.registerKotlinModule
import org.drivine.connection.DatabaseType
import org.drivine.schema.SimilarityFunction
import org.drivine.schema.VectorIndexSpec
import org.junit.jupiter.api.DynamicTest
import kotlin.test.assertEquals
import kotlin.test.fail

/**
 * A file of the Cypher spec, read from `cypher/` on the classpath (`src/test/resources/cypher` here): the statements
 * each store runs, and what each gives. The three Drivine libraries run the same files; README.md there describes them.
 *
 * Published in drivine4j's test-jar (classifier `tests`), with the spec's files a store of any kind can be held to, so
 * a store Drivine reaches by a `ConnectionProvider` of its own is run against the same cases: see [CypherSpecHarness].
 */
data class CypherSpec(
    /** The spec file, in `src/test/resources/cypher`, this was read from. */
    @JsonIgnore val file: String = "",
    /** The label every node the spec writes carries. */
    val label: String? = null,
    /** The Cypher that writes the graph each case starts from. */
    val graph: String? = null,
    /**
     * In vector.yaml, the indexes each case searches by name, each as the schema API's spec has it: `kind`, `label`,
     * `properties`, `name` and `options`, which a runner makes before the file's cases (SqliteVectorSpecSideTableTest).
     */
    val indexes: List<Map<String, Any?>> = emptyList(),
    val cases: List<Case> = emptyList(),
) {
    data class Case(val name: String, val description: String? = null, val steps: List<Step>)

    /** The vector indexes of [indexes], as the schema API ensures them, each under its `name`. */
    fun vectorIndexes(): List<VectorIndexSpec> = indexes.map { index ->
        require(index["kind"] == "VECTOR_INDEX") { "$file makes vector indexes alone, not ${index["kind"]}" }
        val options = index["options"] as Map<*, *>
        VectorIndexSpec(
            index["label"] as String, (index["properties"] as List<*>).single() as String, (options["dimensions"] as Number).toInt(),
            SimilarityFunction.valueOf(options["similarity"] as String), index["name"] as String,
        )
    }

    // A step's `today`, in vector.yaml, says what a store gives until an issue's fix lands, and is not read.
    @JsonIgnoreProperties("today")
    data class Step(
        val cypher: String,
        val note: String? = null,
        val parameters: Map<String, Any?> = emptyMap(),
        /** The rows expected; with no rows and no error, the statement is run and what it gives is not read. */
        val rows: List<Any?>? = null,
        /** The message expected of the statement's failure, a list of messages any one of which it may give, or true for any failure. */
        val error: Any? = null,
        /** The stores or groups the step is run on, or that it is not. */
        val only: List<String>? = null,
        val except: List<String> = emptyList(),
        /** The rows are compared in any order. */
        val unordered: Boolean = false,
        /** Each list in the rows is compared in any order: not the rows, which [unordered] is for. */
        val unorderedLists: Boolean = false,
        /** Each map in the rows has its keys in the order expected. */
        val keyOrder: Boolean = false,
        /** In `results.yaml`, the result's column names, which its runner checks. */
        val columns: List<String>? = null,
    ) {
        fun runsOn(store: String): Boolean {
            fun named(names: List<String>) = names.any { it == store || GROUPS[it]?.contains(store) == true }
            return (only == null || named(only)) && !named(except)
        }
    }

    companion object {
        /** The groups a step may name for its stores: the graph engines, and the stores Cypher is compiled to SQL for. */
        val GROUPS = mapOf(
            "graph" to setOf("neo4j", "memgraph", "falkordb", "neptune"),
            "sql" to setOf("postgres", "oracle", "sqlite"),
        )

        private val yaml = ObjectMapper(YAMLFactory()).registerKotlinModule()
            .enable(DeserializationFeature.USE_LONG_FOR_INTS)

        fun load(file: String): CypherSpec {
            val resource = requireNotNull(CypherSpec::class.java.getResource("/cypher/$file")) { "No spec file cypher/$file" }
            return yaml.readValue<CypherSpec>(resource).copy(file = file)
        }

        /**
         * The steps of a spec tag that a fix here has yet to make pass, by file and case: the steps (from 1), or every
         * step of the case where none are named, the stores or groups they are held on, and the issue that makes them
         * pass, named by repository (`owner/repo#n`), as it may be the spec's or a library's. Each is run, and fails as
         * the issue says it does; one that passes fails the case, so that its hold is taken out when the fix lands. One
         * that would [skip][Hold.skip] is not run, whatever other hold names it, and one that [may pass][Hold.mayPass] is run
         * but fails the case neither by failing nor by passing.
         */
        private val HELD: Map<String, Map<String, List<Hold>>> = mapOf(
            "queries.yaml" to mapOf(
                // The Oracle server sometimes ends the session in this case on CI (ORA-03113): skipped there, not checked to fail.
                "collect skips nulls" to listOf(Hold("liberation-data/drivine4j#838", on = listOf("oracle"), skip = true)),
            ),
            "writes.yaml" to mapOf(
                // Answers that hold on Neo4j only where it gives a CREATE's nodes or relationships rising ids in the order it
                // makes them, which it doesn't once it reuses the ids of those deleted before, as a database that has run
                // other cases does. The steps that compare the ids themselves run as they are.
                "Nodes ordered by their identity" to listOf(
                    Hold("liberation-data/drivine-cypher-spec#983", listOf("neo4j"), listOf(2, 3, 7, 8, 9, 10, 11, 12, 13, 14), mayPass = NEO4J_ID_ORDER),
                ),
                "Relationships ordered by their identity" to listOf(
                    Hold("liberation-data/drivine-cypher-spec#983", listOf("neo4j"), listOf(2, 3, 4), mayPass = NEO4J_ID_ORDER),
                ),
            ),
        )

        private const val NEO4J_ID_ORDER = "Neo4j's ids come in CREATE order on a database whose freed ids it hasn't reused"

        /** The name a step gives [type] by. */
        fun storeOf(type: DatabaseType): String = type.name.lowercase()

        /**
         * [value] with each `{$repeat: text, times: n}` in it written out, [text] repeated [n] times, and each `{$float: "NaN"}`,
         * `{$float: "Infinity"}` and `{$float: "-Infinity"}` the double it names.
         */
        @Suppress("UNCHECKED_CAST")
        fun <T> expanded(value: T): T = when (value) {
            is Map<*, *> -> (
                when (value.keys) {
                    setOf("\$repeat", "times") -> (value["\$repeat"] as String).repeat((value["times"] as Number).toInt())
                    setOf("\$float") -> (value["\$float"] as String).toDouble()
                    else -> value.mapValues { (_, item) -> expanded(item) }
                }
            ) as T
            is List<*> -> value.map { expanded(it) } as T
            else -> value
        }
    }

    /**
     * Steps held for [issue], named by repository (`liberation-data/drivine4j#418`), on the stores or groups [on]: [steps]
     * (from 1), or every step of the case where null. Where [skip], the step is not run, and the case ends there on that
     * store, as the steps after it read what it would have written: running it harms the store for what runs after it,
     * or it fails only at times, so it can't be checked to fail. A store held to the spec by a runner of its own may name
     * in [issue] a capability it lacks instead of an issue, so each step it passes over says why. Where [mayPass], why the
     * step may pass where it is held, as whether it fails depends on where it runs, not on the code: it is run, and
     * neither its failure nor its passing fails the case, though the runner's own crash still does.
     */
    data class Hold(
        val issue: String,
        val on: List<String>,
        val steps: List<Int>? = null,
        val skip: Boolean = false,
        val mayPass: String? = null,
    )

    /** The steps of this file held on a store everywhere ([HELD]), to which a runner of a store of its own adds its own. */
    fun held(): Map<String, List<Hold>> = HELD[file].orEmpty()

    /**
     * A test for each case, run on [store]: [before] readies the graph, and [run] gives a step's rows, or fails as
     * the store fails. A step not run on [store] is passed over; one held there ([held], by case name) is checked to
     * fail, by an assertion or as the store fails, not as the runner crashes. A hold naming a case or a step the
     * file does not have fails at once, so that a typo or a renamed case holds nothing unseen, and so does one on a step
     * that runs on none of the hold's stores, as when the spec moves a held step off them (`only: [sql]`).
     */
    fun tests(
        store: String,
        before: () -> Unit,
        held: Map<String, List<Hold>> = HELD[file].orEmpty(),
        run: (Step) -> List<Any?>,
    ): List<DynamicTest> {
        held.forEach { (name, holds) ->
            val case = requireNotNull(cases.find { it.name == name }) { "$file has no case \"$name\" to hold" }
            holds.flatMap { it.steps.orEmpty() }.filter { it !in 1..case.steps.size }.let { missing ->
                require(missing.isEmpty()) { "$file, $name has no step $missing to hold: it has ${case.steps.size}" }
            }
            holds.forEach { hold ->
                val stores = hold.on.flatMap { GROUPS[it] ?: setOf(it) }
                fun runs(step: Int) = stores.any(case.steps[step - 1]::runsOn)
                val idle = hold.steps?.filter { it in 1..case.steps.size && !runs(it) }
                    ?: (1..case.steps.size).toList().takeIf { all -> all.none(::runs) }.orEmpty()
                require(idle.isEmpty()) { "$file, $name holds step $idle on ${hold.on}, where it doesn't run: take the hold out" }
            }
        }
        return cases.map { case -> test(case, store, before, held[case.name].orEmpty(), run) }
    }

    private fun test(case: Case, store: String, before: () -> Unit, holds: List<Hold>, run: (Step) -> List<Any?>) =
        DynamicTest.dynamicTest(case.name) {
            before()
            val passing = mutableListOf<String>()
            for ((index, step) in case.steps.withIndex()) {
                if (!step.runsOn(store)) continue
                val hold = holds.filter { hold ->
                    Step(cypher = "", only = hold.on).runsOn(store) && (hold.steps == null || index + 1 in hold.steps)
                }.let { matching -> matching.firstOrNull { it.skip } ?: matching.firstOrNull() }
                if (hold == null) check(case, index, step, store, run)
                else if (hold.skip) break
                else if (!stillFails(case, index, step, store, run) && hold.mayPass == null) passing += "step ${index + 1} (${hold.issue})"
            }
            if (passing.isNotEmpty()) {
                fail("$file, ${case.name}: ${passing.joinToString()} held on $store, and passing: take them out of HELD, or of the runner's own holds.")
            }
        }

    /**
     * Whether a held step still fails: by an assertion (rows or a message not as the spec says), or as the store fails
     * in [run]. Anything else the runner throws, such as a spec value it cannot read, is thrown on, so a hold does not
     * hide the runner's own crash.
     */
    private fun stillFails(case: Case, index: Int, step: Step, store: String, run: (Step) -> List<Any?>): Boolean {
        var storeFailed = false
        val failure = runCatching {
            check(case, index, step, store) { runCatching { run(it) }.onFailure { storeFailed = true }.getOrThrow() }
        }.exceptionOrNull() ?: return false
        if (failure is AssertionError || storeFailed) return true
        throw failure
    }

    private fun check(case: Case, index: Int, step: Step, store: String, run: (Step) -> List<Any?>) {
        val where = "${case.name}, step ${index + 1}, on $store: ${step.cypher.trim()}"
        if (step.error != null) {
            val failure = runCatching { run(step.copy(parameters = expanded(step.parameters))) }.exceptionOrNull() ?: fail("Expected a failure: $where")
            when (val error = step.error) {
                is String -> assertEquals(error, failure.message, where)
                is List<*> -> if (failure.message !in error) fail("Expected one of $error, but was <${failure.message}>: $where")
            }
            return
        }
        val rows = run(step.copy(parameters = expanded(step.parameters)))
        val expected = step.rows ?: return
        assertEquals(canonical(expanded(expected), step, step.unordered), canonical(rows, step, step.unordered), where)
    }

    /**
     * [value] in a form that compares as the step says: a map as its entries in order where key order counts,
     * and a list sorted where its order does not. A whole number is a Long, whatever the driver gave.
     */
    private fun canonical(value: Any?, step: Step, sorted: Boolean = step.unorderedLists): Any? = when (value) {
        is Int -> value.toLong()
        is Short -> value.toLong()
        is Float -> value.toDouble()
        is Map<*, *> -> {
            val entries = value.mapValues { (_, item) -> canonical(item, step) }
            if (step.keyOrder) entries.toList() else entries
        }
        is List<*> -> value.map { canonical(it, step) }.let { items -> if (sorted) items.sortedBy(::sortKey) else items }
        else -> value
    }

    /**
     * [value]'s text with each map's keys in order, so items that are equal maps sort the same whatever order their keys are in;
     * a map whose key order counts, a list of its entries, keeps its order.
     * A text is quoted, so it never sorts as a number, null or a truth value of the same text does: the text `"7"` and the integer
     * `7`, both written `7`, would otherwise tie, and keep the order each side gave them, so one row order passed and the other failed
     * (#1024). The other libraries' runners already tell them apart: Python's by `repr()`, TypeScript's by `JSON.stringify`.
     */
    private fun sortKey(value: Any?): String = when (value) {
        is Map<*, *> -> value.entries.map { (key, item) -> "$key=${sortKey(item)}" }.sorted().joinToString(prefix = "{", postfix = "}")
        is List<*> -> value.joinToString(prefix = "[", postfix = "]", transform = ::sortKey)
        is Pair<*, *> -> "${value.first}=${sortKey(value.second)}"
        is String -> "\"$value\""
        else -> value.toString()
    }
}
