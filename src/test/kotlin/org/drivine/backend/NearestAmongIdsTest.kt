package org.drivine.backend

import org.drivine.annotation.NodeFragment
import org.drivine.annotation.NodeId
import org.drivine.annotation.VectorIndex
import org.drivine.connection.DatabaseType
import org.drivine.manager.StatelessGraphObjectManager
import org.drivine.mapper.Neo4jObjectMapper
import org.drivine.mapper.SubtypeRegistry
import org.drivine.query.grammar.CypherDialect
import org.drivine.test.RecordingStore
import org.junit.jupiter.api.Test
import java.time.Instant
import java.time.ZoneOffset
import java.util.Date
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * A graph engine is given each id of a search among ids as a save writes it, and its row says which id it is by the id's
 * place among those bound, so no id an engine gives back is compared (liberation-data/drivine-cypher-spec#422).
 */
class NearestAmongIdsTest {

    @NodeFragment(labels = ["KeyedDoc"]) data class KeyedDoc(@NodeId val id: Date, @VectorIndex val embedding: List<Float>?)
    @NodeFragment(labels = ["KeyedWeight"]) data class KeyedWeight(@NodeId val id: Double, @VectorIndex val embedding: List<Float>?)

    private val dialects = listOf(CypherDialect.NEO4J_5, CypherDialect.MEMGRAPH, CypherDialect.FALKORDB)

    private fun backend(dialect: CypherDialect) = CypherBackend(RecordingStore(DatabaseType.NEO4J), dialect.grammar(), Neo4jObjectMapper.instance)

    @Test
    fun `the ids are bound as a save writes them, each once, and text that is no value is left out`() {
        for (dialect in dialects) for (searchK in listOf(null, 3)) {
            val (a, again, b) = listOf("2030-01-01T10:00:00Z", "2030-01-01T10:00:00.000Z", "2030-01-02T10:00:00Z")
            val statement = backend(dialect).nearestAmong(KeyedDoc::class.java, null, listOf(a, "abc", again, b), 2, null, searchK)
            val moments = listOf(a, b).map { Date.from(Instant.parse(it)) }
            assertTrue(moments in statement.bindings.values, "${statement.bindings}")
            assertTrue(moments.map { it.toInstant().atOffset(ZoneOffset.UTC) } in statement.spec().parameters.values, "${statement.spec().parameters}")
            assertEquals(mapOf(a to 0, again to 0, b to 1), statement.places, "$dialect $searchK")
            assertEquals(statement.places, statement.bindingId { it }.places)
        }
    }

    /** FalkorDB gives both of these floats back as 0.3: only their places tell them apart. */
    @Test
    fun `an id is given back as the caller's text by its place, whatever the engine gives it back as`() {
        val rows = { _: Any? ->
            listOf(
                mapOf("seed" to 0.3, "pos" to 1L, "near" to listOf(mapOf("id" to 0.3, "pos" to 0L, "score" to 0.9), mapOf("id" to 7.0, "pos" to 2L, "score" to 0.5))),
                mapOf("seed" to 0.3, "pos" to 0L, "near" to listOf(mapOf("id" to 0.3, "pos" to 1L, "score" to 0.9))),
            )
        }
        val manager = StatelessGraphObjectManager(RecordingStore(DatabaseType.NEO4J) { rows(it) }, Neo4jObjectMapper.instance, SubtypeRegistry())

        val found = manager.loadNearestAmong(KeyedWeight::class.java, listOf("0.30000000000000004", "abc", "0.3", "0.30", "7"), 5)

        // In the caller's order; an id given as two texts is under each, and given back as the first; 7 had no row.
        assertEquals(listOf("0.30000000000000004", "0.3", "0.30"), found.keys.toList())
        assertEquals(listOf("0.3", "7"), found.getValue("0.30000000000000004").map { it.value })
        assertEquals(listOf("0.30000000000000004"), found.getValue("0.3").map { it.value })
        assertEquals(found.getValue("0.3"), found.getValue("0.30"))
    }
}
