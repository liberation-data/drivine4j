package org.drivine.cypher.api

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Of two neighbours that score alike in a search among ids, the one placed first among the ids comes first, on every store
 * and every way the search goes (liberation-data/drivine-cypher-spec#412, #416): the library gives the ids in its id type's own order, so the tie goes by
 * that order, not by which node a store wrote first. `among.yaml`'s case "A tie" pins it.
 */
@OptIn(org.drivine.DrivineInternalApi::class)
class VectorAmongTiesTest {

    private val graph = GraphOptions("g")

    private fun request(neighbours: AmongNeighbours, searchK: Int? = null, dimensions: Int? = null, ids: List<String> = listOf("a", "b", "c")) = VectorRequest(
        labels = listOf("Doc"), property = "embedding", similarity = org.drivine.schema.SimilarityFunction.COSINE, topK = 5, searchK = searchK,
        index = VectorIndex(dimensions = dimensions), among = VectorAmong(ids, "id", null, neighbours),
    )

    private fun plan(store: SearchStore, request: VectorRequest): VectorPlan = VectorSearch.plan(store, graph, request) as VectorPlan

    private val ways = listOf(null to null, 20 to null, 20 to 3)

    @Test
    fun aSqlStoreBreaksATieByPlaceThenNodeIdBothWhereItCutsAndWhereItAggregates() {
        for (store in listOf(SearchStore.POSTGRES, SearchStore.ORACLE, SearchStore.SQLITE)) for (neighbours in listOf(AmongNeighbours.All, AmongNeighbours.After)) {
            for ((searchK, dimensions) in ways) {
                val sql = plan(store, request(neighbours, searchK, dimensions)).sql!!
                val cut = if (store == SearchStore.POSTGRES) "ORDER BY score DESC, o.pos, o.nid" else "ORDER BY p.score DESC, p.pos, p.nid"
                assertTrue(cut in sql, "${store.id} $neighbours $searchK $dimensions:\n$sql")
                assertTrue("ORDER BY r.score DESC, r.pos, r.nid" in sql, "${store.id} $neighbours $searchK $dimensions:\n$sql")
                assertTrue("o.nid\"" !in sql && ", o.nid)" !in sql, sql)
                assertTrue(", g.pos\n    FROM g_node c\n    JOIN (" in sql, "${store.id}: every search reads places:\n$sql")
            }
        }
    }

    @Test
    fun aGraphEngineBreaksATieByPlaceWhicheverWayTheSearchGoes() {
        for (store in listOf(SearchStore.NEO4J, SearchStore.MEMGRAPH, SearchStore.FALKORDB)) for (neighbours in listOf(AmongNeighbours.All, AmongNeighbours.After)) {
            val exact = plan(store, request(neighbours)).cypher!!
            assertTrue("  ORDER BY _score DESC, _next\n" in exact, "${store.id} $neighbours:\n$exact")
            val indexed = plan(store, request(neighbours, searchK = 20))
            val cypher = indexed.cypher!!
            assertTrue("\nORDER BY _score DESC, _place\n" in cypher, "${store.id} $neighbours:\n$cypher")
            // The ids are read through a variable bound once: Memgraph copies a parameter at each row that reads it.
            assertTrue(cypher.startsWith("WITH \$_cy_vec1 AS _ids\n") && cypher.split("\$_cy_vec1").size == 2, cypher)
        }
    }

    @Test
    fun throughTheIndexAHitsPlaceIsItsRootsFoundByNodeSoAnIdOfAnyKindHasOne() {
        for (store in listOf(SearchStore.NEO4J, SearchStore.MEMGRAPH, SearchStore.FALKORDB)) for (neighbours in listOf(AmongNeighbours.All, AmongNeighbours.After)) {
            val given = request(neighbours, searchK = 20)
            val indexed = plan(store, given.copy(among = given.among!!.copy(ids = listOf(2L, 1.5, true), idProperty = "the id")))
            val cypher = indexed.cypher!!
            assertTrue("UNWIND [{node: seed, place: _pos}] + _hits AS _hit\nWITH _hit.node AS n, collect(DISTINCT _hit.place) AS _places, " in cypher, "${store.id}:\n$cypher")
            assertTrue("\nUNWIND _places AS _place\nUNWIND _found AS _hit\n" in cypher, "a hit that is no root has no place, and a node of two ids both, ${store.id}:\n$cypher")
            val kept = if (neighbours == AmongNeighbours.After) "_place > _pos" else "_place <> _pos"
            assertTrue("collect(CASE WHEN _score IS NOT NULL AND $kept THEN {id: n.`the id`, pos: _place, score: _score} END) AS _near" in cypher, "${store.id} $neighbours:\n$cypher")
            // No hit is filtered by label before its root's row is made: a root whose every hit is of the index's label alone
            // would have no row, and no place as another's hit.
            val labelled = plan(store, given.copy(labels = listOf("Doc", "Chunk"))).cypher!!
            assertTrue("AS _score\nWITH _pos, _seedId, seed, collect(CASE WHEN n <> seed THEN {node: n, score: _score} END) AS _hits\n" in labelled, "${store.id}:\n$labelled")
            // No map keyed by the ids' text is bound, which no id but a text is found in, and no FalkorDB client takes (#416).
            assertTrue("toString(" !in cypher && indexed.parameters.values.none { it is Map<*, *> }, "${store.id}: ${indexed.parameters}\n$cypher")
            assertEquals(listOf<Any>(2L, 1.5, true), indexed.parameters["_cy_vec1"], store.id)
            // Memgraph copies what a row carries through the index's CALL, so a row carries its root alone, and no list.
            val call = cypher.substring(cypher.indexOf("\nCALL "), cypher.indexOf("collect(CASE WHEN n <> seed"))
            assertTrue("\nWITH _pos, _seedId, seed, node AS n, " in call && "_ids" !in call, "${store.id}:\n$cypher")
        }
    }

    @Test
    fun aRepeatedIdIsPlacedOnceAtItsFirstPlace() {
        for (store in listOf(SearchStore.NEO4J, SearchStore.MEMGRAPH, SearchStore.FALKORDB)) for (neighbours in listOf(AmongNeighbours.All, AmongNeighbours.After)) {
            val repeated = plan(store, request(neighbours, searchK = 20, ids = listOf("a", "b", "a", "c", "b")))
            assertEquals(plan(store, request(neighbours, searchK = 20)).copy(places = repeated.places), repeated, store.id)
            assertEquals(listOf(0, 1, 0, 2, 1), repeated.places, store.id)
        }
    }

    @Test
    fun throughTheIndexARootsLengthIsTestedOnceByCosineAlone() {
        for (store in listOf(SearchStore.NEO4J, SearchStore.MEMGRAPH, SearchStore.FALKORDB)) for (similarity in org.drivine.schema.SimilarityFunction.entries) {
            val cypher = plan(store, request(AmongNeighbours.All, searchK = 20).copy(similarity = similarity)).cypher!!
            // Neo4j's index refuses to be asked by an embedding of no length, and the others' give one as a neighbour (#409).
            val test = if (store == SearchStore.FALKORDB) "toJSON(seed.embedding) =~ '.*[1-9].*'" else "any(_x IN seed.embedding WHERE _x <> 0)"
            val cosine = similarity == org.drivine.schema.SimilarityFunction.COSINE
            val root = "WHERE seed.id = _seedId AND seed.embedding IS NOT NULL" + (if (cosine) " AND $test" else "") + "\nCALL "
            assertTrue(root in cypher && cypher.split(test).size == (if (cosine) 2 else 1), "${store.id} $similarity:\n$cypher")
        }
    }
}
