package org.drivine.cypher.spec

import org.drivine.connection.ConnectionProvider
import org.drivine.cypher.spec.CypherSpec.Hold
import org.drivine.cypher.sql.Temporal
import org.drivine.cypher.sql.Temporals
import org.drivine.cypher.store.ValueLayout
import org.drivine.manager.NonTransactionalPersistenceManager
import org.drivine.manager.PersistenceManager
import org.drivine.mapper.SubtypeRegistry
import org.drivine.query.CypherStatement
import org.drivine.query.GraphNode
import org.drivine.query.GraphPath
import org.drivine.query.GraphRelationship
import org.drivine.query.QuerySpecification
import org.junit.jupiter.api.DynamicContainer
import org.junit.jupiter.api.DynamicNode
import kotlin.test.assertEquals

/**
 * Runs the Cypher spec's files that any Cypher store can be held to ([FILES]) on the store [manager] reaches, one JUnit
 * container a file and one test a case: each case's graph written, each step run through [PersistenceManager.query]
 * (`results.yaml`'s through [PersistenceManager.queryResult], its columns checked too), and its rows, or its failure,
 * compared with the spec's.
 *
 * The steps are chosen as the spec's runner chooses them for [store]: a step `only` on other stores, or `except` this one,
 * is passed over. A store that compiles Cypher to no SQL and means to give what Neo4j gives runs as `neo4j`, the default,
 * so it is held to Neo4j's rows wherever the spec gives the SQL stores others. A step the store can't yet pass is held
 * ([holds]), by file and case, with why: a tracked issue, or a capability the store lacks. A held step is run and must
 * still fail, so a hold that a fix makes pass is said so; one with [Hold.skip] is not run, nor the rest of its case.
 *
 * Use it from a JUnit 5 `@TestFactory`:
 * ```kotlin
 * @TestFactory
 * fun spec() = CypherSpecHarness(provider, holds = mapOf(
 *     "writes.yaml" to mapOf("A case's name" to listOf(CypherSpec.Hold("no MERGE yet", on = listOf("neo4j"), steps = listOf(3)))),
 * )).tests()
 * ```
 *
 * The tests jar holds the runner and these files, not their dependencies: a build that uses it adds JUnit Jupiter's API,
 * `kotlin-test`, and Jackson's YAML format and Kotlin module (see docs/12-testing.md, "Holding a store to the Cypher spec").
 */
class CypherSpecHarness(
    private val manager: PersistenceManager,
    private val store: String = NEO4J,
    private val holds: Map<String, Map<String, List<Hold>>> = emptyMap(),
    /** Removes every node and relationship, before each case: by default `MATCH (n) DETACH DELETE n`. */
    private val clear: () -> Unit = { manager.execute(QuerySpecification.withStatement(CypherStatement("MATCH (n) DETACH DELETE n"))) },
    /** Writes a file's graph, a Cypher `CREATE`, before each of its cases that starts from it: by default as a statement. */
    private val seed: (String) -> Unit = { cypher -> manager.execute(QuerySpecification.withStatement(CypherStatement(cypher.trimIndent()))) },
) {

    /** A harness over a manager made for [provider], which each case's statements run through. */
    constructor(
        provider: ConnectionProvider,
        store: String = NEO4J,
        holds: Map<String, Map<String, List<Hold>>> = emptyMap(),
    ) : this(NonTransactionalPersistenceManager(provider, provider.name, provider.type, SubtypeRegistry()), store, holds)

    /** A container of the tests of each of [files], by default all of [FILES]. */
    fun tests(files: List<String> = FILES): List<DynamicNode> {
        holds.keys.filter { it !in files }.let { require(it.isEmpty()) { "Holds name files this run leaves out, or the spec has none of: $it" } }
        return files.map { file -> DynamicContainer.dynamicContainer(file, tests(file)) }
    }

    private fun tests(file: String): List<DynamicNode> {
        require(file in FILES) { "$file is not among the files any store can be held to: $FILES" }
        val spec = CypherSpec.load(file)
        val seeded = file in SEEDED
        val before = { clear(); if (seeded) seed(requireNotNull(spec.graph) { "$file writes no graph" }) }
        // A store's own holds join those drivine4j holds everywhere, case by case: one naming the same case adds to them.
        val held = (spec.held().keys + holds[file].orEmpty().keys).associateWith { case ->
            spec.held()[case].orEmpty() + holds[file]?.get(case).orEmpty()
        }
        return spec.tests(store, before = before, held = held) { step ->
            if (file == RESULTS) results(step) else query(step.cypher, step.parameters)
        }
    }

    private fun query(cypher: String, parameters: Map<String, Any?>): List<Any?> =
        manager.query(QuerySpecification.withStatement(CypherStatement(cypher.trimIndent())).bind(parameters))

    private fun results(step: CypherSpec.Step): List<Any?> {
        val result = manager.queryResult(QuerySpecification.withStatement(CypherStatement(step.cypher.trimIndent())).bind(step.parameters))
        step.columns?.let { assertEquals(it, result.columns, "The columns of ${step.cypher.trim()} on $store") }
        // A row of one column is its value, as the spec writes it.
        return result.rows.map { row -> asWritten(if (row.size == 1) row.single() else row) }
    }

    companion object {
        /** The store a step is chosen for by default: Neo4j, whose rows the spec gives wherever a store's differ. */
        const val NEO4J = "neo4j"

        private const val RESULTS = "results.yaml"

        /**
         * The spec's files any Cypher store can be held to, through Drivine alone: statements and their rows. Not the
         * files of a SQL store's own (its refusals, tables, migration, bulk loads, SQL fragments, host functions and plans),
         * nor those run through Drivine's API rather than a statement (its full-text and vector search, its nearest-among,
         * its schema marker and declarations), each of which has a runner of its own in drivine4j's tests.
         */
        val FILES: List<String> = listOf("queries.yaml", "writes.yaml", "temporal.yaml", RESULTS)

        /** The files whose cases each start from the file's graph, written after the store is cleared. */
        private val SEEDED = setOf("queries.yaml", RESULTS)

        /**
         * A temporal value as `results.yaml` writes it: its kind and its canonical text, as layout 2 holds it, from [text] as Java
         * writes it, which drops a time's zero seconds (`12:00`) (drivine-cypher-spec#483).
         */
        private fun temporal(kind: Temporal, text: String) =
            mapOf("\$t" to ValueLayout.word(kind), "v" to (Temporals.canonical(text, kind) ?: text))

        /**
         * [value] as `results.yaml` writes it: a node, a relationship, a path and a temporal value as a map tagged `$t`, and a
         * map with a `$t` key of its own as `{$map: …}`. A path's directions are not in the spec yet (liberation-data/drivine-cypher-spec#163).
         */
        fun asWritten(value: Any?): Any? = when (value) {
            is GraphNode -> mapOf("\$t" to "node", "labels" to value.labels, "properties" to asWritten(value.properties))
            is GraphRelationship -> mapOf("\$t" to "relationship", "type" to value.type, "properties" to asWritten(value.properties))
            is GraphPath -> mapOf("\$t" to "path", "nodes" to value.nodes.map(::asWritten), "relationships" to value.relationships.map(::asWritten))
            is java.time.LocalDate -> temporal(Temporal.DATE, value.toString())
            is java.time.LocalTime -> temporal(Temporal.LOCAL_TIME, value.toString())
            is java.time.OffsetTime -> temporal(Temporal.TIME, value.toString())
            is java.time.LocalDateTime -> temporal(Temporal.LOCAL_DATE_TIME, value.toString())
            is java.time.ZonedDateTime -> temporal(Temporal.DATE_TIME, value.toOffsetDateTime().toString())
            is java.time.OffsetDateTime -> temporal(Temporal.DATE_TIME, value.toString())
            // The driver writes a duration as its months, days and seconds (P14M3DT14706.7S); the spec as layout 2 holds it.
            is org.neo4j.driver.types.IsoDuration -> temporal(Temporal.DURATION, value.toString())
            is Map<*, *> -> value.mapValues { asWritten(it.value) }.let { if ("\$t" in value) mapOf("\$map" to it) else it }
            is List<*> -> value.map(::asWritten)
            else -> value
        }
    }
}
