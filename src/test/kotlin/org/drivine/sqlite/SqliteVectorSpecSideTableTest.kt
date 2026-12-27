package org.drivine.sqlite

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import org.drivine.backend.sqlite.SqliteGraph
import org.drivine.connection.DatabaseType
import org.drivine.connection.JdbcConnectionProvider
import org.drivine.cypher.spec.CypherSpec
import org.drivine.cypher.spec.CypherSpec.Companion.expanded
import org.drivine.cypher.store.SqliteSql
import org.drivine.cypher.store.ValueLayout
import org.drivine.manager.NonTransactionalPersistenceManager
import org.drivine.mapper.SubtypeRegistry
import org.drivine.query.QuerySpecification
import org.drivine.query.sqlStatement
import org.drivine.schema.VectorIndexSpec
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.sql.DriverManager
import kotlin.math.abs
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Each step of the Cypher spec's `vector.yaml` gives on SQLite, through each vector index's side table of packed embeddings, what
 * it gives through each node's JSON, every number within 1e-6, as the file compares them, before the side tables' catch-up and
 * after it (liberation-data/drivine-cypher-spec#834). The indexes are made as the schema API ensures them; the graph searched
 * through the JSON has each index's record alone, as a version before #834 made it. A step that fails through the JSON, as one
 * the SQL stores don't compile yet, is passed over; one whose failure is Neo4j's fails through the side tables too.
 */
class SqliteVectorSpecSideTableTest {

    @TempDir
    lateinit var directory: Path

    private val spec = CypherSpec.load("vector.yaml")
    private val indexes = spec.vectorIndexes()
    private val mapper = ObjectMapper()
    private lateinit var path: String
    private lateinit var side: JdbcConnectionProvider
    private lateinit var json: JdbcConnectionProvider
    private lateinit var bySide: NonTransactionalPersistenceManager
    private lateinit var byJson: NonTransactionalPersistenceManager

    @BeforeEach
    fun open() {
        path = directory.resolve("vector.db").toString()
        side = JdbcConnectionProvider.sqlite("side", path, graphName = "side")
        json = JdbcConnectionProvider("json", DatabaseType.SQLITE, side.nativeDriver, graphName = "json")
        bySide = NonTransactionalPersistenceManager(side, "side", DatabaseType.SQLITE, SubtypeRegistry())
        byJson = NonTransactionalPersistenceManager(json, "json", DatabaseType.SQLITE, SubtypeRegistry())
        // The indexes are made first, so that the graph's nodes are each queued for a catch-up no step makes.
        indexes.forEach { bySide.indexes.ensure(it) }
        for (pm in listOf(bySide, byJson)) pm.execute(QuerySpecification.withStatement(requireNotNull(spec.graph)))
        DriverManager.getConnection("jdbc:sqlite:$path").use { c ->
            c.createStatement().use { s ->
                indexes.forEach { index ->
                    s.executeUpdate(
                        "INSERT INTO ${SqliteGraph("json").catalog} (kind, label, properties, name, object_name, details) VALUES ('VECTOR_INDEX', " +
                            "'${index.label}', '[\"${index.property}\"]', '${index.effectiveName}', NULL, " +
                            "'{\"form\": 2, \"dimensions\": ${index.dimensions}, \"similarity\": \"${index.similarity}\"}')",
                    )
                }
            }
        }
    }

    @AfterEach
    fun close() = side.end()

    /** The side table of [index], as the catalog records it. */
    private fun table(index: VectorIndexSpec): String = bySide.query(
        QuerySpecification.withStatement(sqlStatement("SELECT object_name FROM ${SqliteGraph("side").catalog} WHERE kind = 'VECTOR_INDEX' AND name = \$name"))
            .bind(mapOf("name" to index.effectiveName)).transform(String::class.java),
    ).single()

    /** How many nodes the queue of [index]'s side table holds. */
    private fun queued(index: VectorIndexSpec): Long =
        bySide.query(QuerySpecification.withStatement(sqlStatement("SELECT COUNT(*) FROM ${table(index)}_q")).transform(Long::class.java)).single()

    /** Each side table caught up, as a nearest search catches it up. */
    private fun catchUp() {
        val graph = SqliteGraph("side")
        indexes.forEach { index ->
            val table = table(index)
            SqliteSql.vectorCatchUp(graph.nodes, table, index.label, ValueLayout.escape(index.property), index.dimensions)
                .forEach { bySide.execute(QuerySpecification.withStatement(sqlStatement(it))) }
        }
    }

    /** What [cypher] gives on [pm], as JSON, or its failure. */
    private fun run(pm: NonTransactionalPersistenceManager, cypher: String, parameters: Map<String, Any?>): Result<JsonNode> = runCatching {
        mapper.valueToTree(pm.query(QuerySpecification.withStatement(cypher).bind(expanded(parameters))))
    }

    /** [a] and [b] alike: each number within 1e-6, all else equal. */
    private fun alike(a: JsonNode, b: JsonNode): Boolean = when {
        a.isNumber && b.isNumber -> abs(a.asDouble() - b.asDouble()) <= 1e-6
        a.isArray && b.isArray -> a.size() == b.size() && a.zip(b).all { (x, y) -> alike(x, y) }
        a.isObject && b.isObject -> a.fieldNames().asSequence().toSet() == b.fieldNames().asSequence().toSet() && a.fieldNames().asSequence().all { alike(a[it], b[it]) }
        else -> a == b
    }

    @Test
    fun `each step gives through the side tables what it gives through the JSON, before the catch-up and after it`() {
        for (caughtUp in listOf(false, true)) {
            if (caughtUp) catchUp()
            indexes.forEach { assertEquals(caughtUp, queued(it) == 0L, "${it.effectiveName}'s queue, caught up: $caughtUp") }
            var compared = 0
            var failed = 0
            spec.cases.forEach { case ->
                case.steps.forEachIndexed { i, step ->
                    if (!step.runsOn("sqlite")) return@forEachIndexed
                    val where = "${case.name}, step ${i + 1}, caught up: $caughtUp"
                    if (step.error == true) {
                        assertTrue(run(bySide, step.cypher, step.parameters).isFailure, "$where: fails through the side tables as on Neo4j")
                        failed++
                        return@forEachIndexed
                    }
                    if (step.rows == null) return@forEachIndexed
                    val expected = run(byJson, step.cypher, step.parameters).getOrNull() ?: return@forEachIndexed
                    val found = run(bySide, step.cypher, step.parameters).getOrThrow()
                    assertTrue(alike(expected, found), "$where\nJSON: $expected\nside: $found")
                    compared++
                }
            }
            assertTrue(compared > 10, "compared $compared steps, caught up: $caughtUp")
            assertTrue(failed > 5, "failed $failed steps, caught up: $caughtUp")
        }
    }

    @Test
    fun `a query vector worked out as the statement runs, of another size or of no length, fails through the side tables as through the JSON`() {
        for (caughtUp in listOf(false, true)) {
            if (caughtUp) catchUp()
            for (id in listOf("e", "z")) {
                val cypher = "MATCH (q:Chunk {id: '$id'}) CALL db.index.vector.queryNodes('chunk_cos', 2, q.embedding) YIELD node, score RETURN node.id, score"
                val throughJson = run(byJson, cypher, emptyMap()).exceptionOrNull()
                val throughSide = run(bySide, cypher, emptyMap()).exceptionOrNull()
                assertTrue(throughJson != null, "$id by JSON")
                assertTrue(throughSide != null, "$id through the side table, caught up: $caughtUp")
                kotlin.test.assertEquals(throughJson.message, throughSide.message, "$id, caught up: $caughtUp")
            }
        }
    }
}
