package org.drivine.cypher.api

import org.drivine.cypher.store.IdSql
import org.drivine.cypher.store.IndexKey
import org.drivine.schema.SimilarityFunction
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * On a SQL store a search among ids finds each root as a lookup by its id finds it (drivine4j#868): the ids are each id's
 * JSON, the roots are found through the index over the id, joined to their places by the index's own expressions, and each
 * id is read back as [IdSql.keyText] reads it, so a temporal id is found by its tag and an integer as an integer.
 * `among.yaml`'s case "Ids of another type" pins it on every store.
 */
@OptIn(org.drivine.DrivineInternalApi::class)
class VectorAmongTypedIdsTest {

    private fun request(neighbours: AmongNeighbours, searchK: Int?, dimensions: Int?, idProperty: String) = VectorRequest(
        labels = listOf("Doc"), property = "embedding", similarity = SimilarityFunction.COSINE, topK = 5, searchK = searchK,
        index = VectorIndex(dimensions = dimensions), among = VectorAmong(listOf("\"a\"", "7"), idProperty, null, neighbours),
    )

    @Test
    fun eachRootIsFoundThroughTheIndexOverItsIdAndItsIdReadAsAKeyText() {
        val stores = mapOf(SearchStore.POSTGRES to Store.POSTGRES, SearchStore.ORACLE to Store.ORACLE, SearchStore.SQLITE to Store.SQLITE)
        for ((search, store) in stores) for (idProperty in listOf("id", "\$i'd")) for (neighbours in listOf(AmongNeighbours.All, AmongNeighbours.After)) {
            for ((searchK, dimensions) in listOf(null to null, 20 to 3)) {
                val sql = (VectorSearch.plan(search, GraphOptions("g"), request(neighbours, searchK, dimensions, idProperty)) as VectorPlan).sql!!
                val key = org.drivine.cypher.store.ValueLayout.escape(idProperty)
                val what = "${search.id} $idProperty $neighbours $searchK:\n$sql"
                assertTrue("${IdSql.keyText(store, "c", key)} AS id" in sql, what)
                val nodes = if (store == Store.SQLITE) "g_node" else null
                assertTrue(IdSql.hasIdIn(store, "c", key, "\$_cy_vec1", nodes, listOf("Doc"), uncoalesced = store == Store.ORACLE) in sql, what)
                val columns = IndexKey.column(store, "c", key)
                val on = if (store == Store.POSTGRES) "${columns.single()} = g.json" else "${columns[0]} = g.id_class AND ${columns[1]} = g.id_key"
                assertTrue(") g ON $on\n" in sql, what)
                // No id is compared as text any more: a temporal id's tag, or an integer, would not be equal to it.
                assertTrue("g.id =" !in sql, what)
            }
        }
    }

    @Test
    fun theStampIsNoIdOfASearchAmongIdsOnASqlStore() {
        // No index of an id is made over the stamp, so a lookup by id refuses it, and a search among ids is refused so (IdSql.hasIdIn).
        for (store in listOf(SearchStore.POSTGRES, SearchStore.ORACLE, SearchStore.SQLITE)) {
            val result = VectorSearch.plan(store, GraphOptions("g"), request(AmongNeighbours.All, null, null, org.drivine.cypher.store.Stamps.PROPERTY))
            assertEquals(Refusal("An id is a property of the node, not its stamp (${org.drivine.cypher.store.Stamps.PROPERTY})."), result, store.id)
        }
    }

    private fun json(store: String, ids: String, searchK: String) = CompileJson.compile(
        "{\"store\": \"$store\", \"graph\": {\"name\": \"g\"}, \"vector\": {\"labels\": [\"Doc\"], \"property\": \"embedding\", \"similarity\": \"COSINE\", " +
            "\"topK\": 5$searchK, \"among\": {\"ids\": $ids, \"idProperty\": \"id\"}}}",
    )

    @Test
    fun onAGraphEngineOverJsonEachIdIsBoundAsTheValueItIs() {
        val ids = "[1,\"1\",true,{\"${'$'}float\":\"1.5\"},{\"${'$'}temporal\":\"DATE\",\"text\":\"2024-02-29\"}]"
        for (store in listOf("neo4j", "memgraph", "falkordb")) for (searchK in listOf("", ", \"searchK\": 20")) {
            // A repeat once, as the value it is: the text "1" is no repeat of the number.
            val repeated = ids.dropLast(1) + ",1,\"1\",{\"${'$'}temporal\":\"DATE\",\"text\":\"2024-02-29\"}]"
            for (given in listOf(ids, repeated)) assertTrue("\"parameters\":{\"_cy_vec1\":$ids," in json(store, given, searchK), "$store$searchK: ${json(store, given, searchK)}")
        }
    }

    @Test
    fun onAGraphEngineOverJsonAnIdThatNoNodeHoldsIsRefused() {
        for (store in listOf("neo4j", "memgraph", "falkordb")) for (id in listOf("null", "[1]", "{\"a\": 1}", "{\"${'$'}bytes\": \"AQ==\"}")) {
            val answer = json(store, "[\"a\", $id]", "")
            assertTrue(answer.startsWith("{\"error\":\"A request's among gives each of its ids as a text, a number, true or false, or a temporal value.\""), "$store $id: $answer")
        }
        assertTrue("gives its ids as a list" in json("neo4j", "\"a\"", ""))
    }

    @Test
    fun onAGraphEngineANumberIsOneIdWhateverItsType() {
        // 1 = 1.0 on a graph engine, so both kept would place a root twice, and make it its own neighbour.
        val given = listOf<Any>(1L, 1.0, 1, 1.5f, 1.5, "1", -0.0, 0L, Long.MAX_VALUE, 9.223372036854775808E18, true)
        val once = listOf<Any>(1L, 1.5f, "1", -0.0, Long.MAX_VALUE, 9.223372036854775808E18, true)
        for (store in listOf(SearchStore.NEO4J, SearchStore.MEMGRAPH, SearchStore.FALKORDB)) for (searchK in listOf(null, 20)) {
            val request = request(AmongNeighbours.All, searchK, null, "id").let { it.copy(among = it.among!!.copy(ids = given)) }
            assertEquals<Any?>(once, (VectorSearch.plan(store, GraphOptions("g"), request) as VectorPlan).parameters["_cy_vec1"], store.id)
        }
    }

    @Test
    fun aSqlStoreTakesEachIdAsItsJsonAlone() {
        for (store in listOf(SearchStore.POSTGRES, SearchStore.ORACLE, SearchStore.SQLITE)) {
            val request = request(AmongNeighbours.All, null, null, "id").let { it.copy(among = it.among!!.copy(ids = listOf("1", 1L))) }
            val failure = kotlin.test.assertFailsWith<IllegalArgumentException> { VectorSearch.plan(store, GraphOptions("g"), request) }
            assertEquals("A search among ids on ${store.id} gives each id as its JSON, a text.", failure.message)
            assertTrue("gives its ids as" in json(store.id, "[1]", ""), store.id)
        }
    }

    @Test
    fun onOracleEachIdIsReadAsExtendedJsonWhereItIsFoundAndWhereItIsPlaced() {
        // A float id's JSON there is {"${'$'}numberDouble": …}, an object to plain JSON(), so no root was found by one (#474).
        for (neighbours in listOf(AmongNeighbours.All, AmongNeighbours.After)) for ((searchK, dimensions) in listOf(null to null, 20 to 3)) {
            val sql = (VectorSearch.plan(SearchStore.ORACLE, GraphOptions("g"), request(neighbours, searchK, dimensions, "id")) as VectorPlan).sql!!
            assertTrue("JSON(i.v EXTENDED)" in sql && "JSON(v.json EXTENDED)" in sql && "JSON(i.v)" !in sql && "JSON(v.json)" !in sql, sql)
        }
    }

    @Test
    fun eachGivenIdHasThePlaceOfItsIdAmongTheBoundOnesAndARowSaysItsRootsAndNeighboursPlaces() {
        for (store in listOf(SearchStore.NEO4J, SearchStore.MEMGRAPH, SearchStore.FALKORDB)) for (searchK in listOf(null, 20)) for (similarity in SimilarityFunction.entries) {
            val request = request(AmongNeighbours.All, searchK, null, "id").let { it.copy(similarity = similarity, among = it.among!!.copy(ids = listOf(1L, "1", 1.0, 2, 2L, 0.5))) }
            val planned = VectorSearch.plan(store, GraphOptions(""), request) as VectorPlan
            assertEquals(listOf<Any>(1L, "1", 2, 0.5), planned.parameters["_cy_vec1"], "${store.id} $searchK")
            assertEquals(listOf(0, 1, 0, 2, 2, 3), planned.places, "${store.id} $searchK")
            // A root is no neighbour of its own, told as a node: an engine can take two of the ids for one.
            val apart = if (searchK == null) " AND n <> seed AND " else "collect(CASE WHEN n <> seed THEN {node: n, "
            assertTrue(apart in planned.cypher!!, planned.cypher)
            assertTrue("RETURN {seed: _seedId, pos: _pos, near: " in planned.cypher!! && Regex("\\{id: n\\.id, pos: (_next|_place), score: _score}").containsMatchIn(planned.cypher!!), planned.cypher)
        }
    }

    @Test
    fun onNeo4jARootIsToldFromItsNeighboursAsANodeOnlyWhereAnIdCanBeTakenForAnother() {
        // Neo4j takes the two of each of these for one id, so a node would be its own neighbour; at each pair the test took 27% longer.
        val temporal = { kind: String, text: String -> "{\"${'$'}temporal\":\"$kind\",\"text\":\"$text\"}" }
        val alike = listOf(
            "[9223372036854775807,{\"${'$'}float\":\"9.223372036854775808E18\"}]",
            "[${temporal("DURATION", "PT60S")},${temporal("DURATION", "PT1M")}]",
            "[${temporal("DATE_TIME", "2024-01-01T00:00Z")},${temporal("DATE_TIME", "2024-01-01T00:00:00+00:00")}]",
        )
        for (ids in alike) for (store in listOf("neo4j", "memgraph", "falkordb")) assertTrue(" AND n <> seed AND " in json(store, ids, ""), json(store, ids, ""))
        val apart = json("neo4j", "[\"a\",1,\"1\",true]", "")
        assertTrue("\"cypher\"" in apart && "n <> seed" !in apart, apart)
    }

    @Test
    fun overJsonAGraphEnginesSearchAmongIdsGivesThePlacesAndNoOtherSearchDoes() {
        for (store in listOf("neo4j", "memgraph", "falkordb")) for (searchK in listOf("", ", \"searchK\": 20")) {
            assertTrue(json(store, "[1, \"1\", {\"${'$'}float\": \"1.0\"}]", searchK).endsWith(",\"places\":[0,1,0]}"), "$store$searchK")
            assertTrue(json(store, "[]", searchK).endsWith(",\"places\":[]}"), "$store$searchK")
        }
        for (store in listOf("postgres", "oracle", "sqlite")) assertTrue("\"places\"" !in json(store, "[\"1\"]", ""), store)
        assertTrue("\"places\"" !in CompileJson.compile("{\"store\": \"neo4j\", \"vector\": {\"labels\": [\"Doc\"], \"property\": \"e\", \"similarity\": \"COSINE\", \"topK\": 5}}"))
    }
}
