package org.drivine.cypher.api

import org.drivine.cypher.json.ArrayNode
import org.drivine.cypher.json.CypherJson
import org.drivine.cypher.json.JsonNode
import org.drivine.cypher.json.ObjectNode
import org.drivine.cypher.number.oracleFile
import org.drivine.cypher.number.target
import org.drivine.cypher.store.bulk.BulkImportStatements
import org.drivine.cypher.store.bulk.BulkImportStatements.End
import org.drivine.cypher.store.ddl.PostgresDdl
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The statements of a bulk import through the JSON entry ([BulkJson], liberation-data/drivine-cypher-spec#435), as TypeScript
 * and Python ask for them: `bulk.yaml`'s `json` request answered with the statements it pins, on every target.
 */
class BulkJsonTest {

    private val spec: JsonNode = CypherJson.readTree(oracleFile("bulk.json"))

    private fun answer(request: JsonNode): JsonNode = CypherJson.readTree(CompileJson.compile(CypherJson.writeValueAsString(request)))

    private fun answer(request: String): JsonNode = CypherJson.readTree(CompileJson.compile(request))

    @Test
    fun bulkYamlsRequestIsAnsweredWithTheStatementsItPins() {
        val pinned = spec["statements"]!!["postgres"] as ObjectNode
        val given = answer(spec["json"]!!["request"]!!) as ObjectNode
        assertEquals(null, given["error"], "on $target: $given")
        val perNode = setOf("takenKeys", "makeNodes")
        val perRelationship = setOf("ambiguousKeys", "findEnds", "missingEnds", "makeEdges", "relink")
        // Each statement pinned once is answered once, as it is pinned.
        val once = pinned.fieldNames().asSequence().toList() - perNode - perRelationship
        for (name in once) assertEquals(pinned[name], given[name], "on $target: $name")
        assertEquals(once.toSet() + setOf("nodes", "relationships"), given.fieldNames().asSequence().toSet(), "on $target")
        // The request's one call of nodes, and its one of relationships, each answered with the statements pinned for them.
        val node = (given["nodes"] as ArrayNode).single() as ObjectNode
        assertEquals(perNode, node.fieldNames().asSequence().toSet(), "on $target")
        for (name in perNode) assertEquals(pinned[name], node[name], "on $target: $name")
        val relationship = (given["relationships"] as ArrayNode).single() as ObjectNode
        assertEquals(perRelationship, relationship.fieldNames().asSequence().toSet(), "on $target")
        for (name in perRelationship) assertEquals(pinned[name], relationship[name], "on $target: $name")
    }

    @Test
    fun eachCallIsAnsweredInOrderWithItsOwnStatements() {
        val given = answer(
            """{"bulkStatements": {"store": "postgres", "graph": "g", "nodes": [{"label": "Person", "key": "id"}, {"label": "Repo", "key": "${'$'}slug"}],
            |"relationships": [{"from": {"label": "Person", "key": "email"}, "to": {"label": "Repo", "key": "${'$'}slug"}}, {"from": {"label": "Repo", "key": "${'$'}slug"}, "to": {"label": "Person", "key": "id"}}],
            |"maintenanceMegabytes": 256}}""".trimMargin(),
        )
        val statements = BulkImportStatements.of(PostgresDdl("g")) as BulkImportStatements.Postgres
        val (person, repo, byEmail) = listOf(End("Person", "id"), End("Repo", "\$slug"), End("Person", "email"))
        assertEquals(listOf(statements.takenKeys("Person", "id"), statements.takenKeys("Repo", "\$slug")), (given["nodes"] as ArrayNode).map { it["takenKeys"]!!.textValue() }, "on $target")
        assertEquals(listOf(statements.makeNodes("Person", "id"), statements.makeNodes("Repo", "\$slug")), (given["nodes"] as ArrayNode).map { it["makeNodes"]!!.textValue() }, "on $target")
        val relationships = given["relationships"] as ArrayNode
        assertEquals(statements.findEnds(byEmail, "src"), relationships[0]!!["findEnds"]!!["src"]!!.textValue(), "on $target")
        assertEquals(statements.ambiguousKeys(person, "dst"), relationships[1]!!["ambiguousKeys"]!!["dst"]!!.textValue(), "on $target")
        assertEquals(statements.makeEdges(repo, person), relationships[1]!!["makeEdges"]!!.textValue(), "on $target")
        assertEquals(statements.rebuild(256), (given["rebuild"] as ArrayNode).map { it.textValue() }, "on $target")
    }

    @Test
    fun aRequestOfNoCallsIsAnsweredWithTheStatementsOfEveryImport() {
        // nodes and relationships left out: an import of none still locks, stages and analyses, and maintenance memory is 1024 MB.
        val given = answer("""{"bulkStatements": {"store": "postgres", "graph": "g"}}""")
        assertEquals(0, (given["nodes"] as ArrayNode).size(), "on $target: $given")
        assertEquals(0, (given["relationships"] as ArrayNode).size(), "on $target")
        assertEquals("SET LOCAL maintenance_work_mem = '1024MB'", given["rebuild"]!![0]!!.textValue(), "on $target")
    }

    @Test
    fun eachRequestBulkYamlRefusesIsAnsweredWithAnError() {
        for (case in spec["json"]!!["refused"] as ArrayNode) {
            val given = answer(case["request"]!!)
            val error = given["error"]?.textValue()
            val expected = case["error"]!!.textValue()!!
            assertTrue(error != null && expected in error, "on $target: ${CypherJson.writeValueAsString(case["request"]!!)} gave ${CypherJson.writeValueAsString(given)}, not an error with \"$expected\"")
        }
    }

    @Test
    fun eachMalformedRequestIsAnsweredWithItsError() {
        val pg = "\"store\": \"postgres\", \"graph\": \"g\""
        val megabytes = "A bulkStatements request gives maintenanceMegabytes as a whole number, 1 or more."
        for ((request, expected) in listOf(
            """{"bulkStatements": 3}""" to "A bulkStatements request gives {\"store\": …, \"graph\": …, …}.",
            """{"bulkStatements": {"store": "postgres"}}""" to "A bulkStatements request on postgres names its graph.",
            """{"bulkStatements": {"store": "postgres", "graph": "1g"}}""" to null,
            """{"bulkStatements": {$pg, "nodes": {}}}""" to "A bulkStatements request gives nodes as a list.",
            """{"bulkStatements": {$pg, "relationships": "r"}}""" to "A bulkStatements request gives relationships as a list.",
            """{"bulkStatements": {$pg, "nodes": [3]}}""" to "Each of nodes gives {\"label\": …, \"key\": …}.",
            """{"bulkStatements": {$pg, "nodes": [{"label": "A", "key": "k", "type": "T"}]}}""" to "Each of nodes gives no type: it gives label and key.",
            """{"bulkStatements": {$pg, "nodes": [{"label": 1, "key": "k"}]}}""" to "Each of nodes gives its label as text.",
            """{"bulkStatements": {$pg, "relationships": [[]]}}""" to "Each of relationships gives {\"from\": {\"label\", \"key\"}, \"to\": {\"label\", \"key\"}}.",
            """{"bulkStatements": {$pg, "relationships": [{"from": {"label": "A", "key": "k"}, "to": {"label": "B", "key": "k"}, "type": "T"}]}}""" to "Each of relationships gives no type: it gives from and to.",
            """{"bulkStatements": {$pg, "relationships": [{"from": {"label": "A", "key": "k"}}]}}""" to "A relationship's to gives {\"label\": …, \"key\": …}.",
            """{"bulkStatements": {$pg, "relationships": [{"from": {"label": "A"}, "to": {"label": "B", "key": "k"}}]}}""" to "A relationship's from gives its key as text.",
            """{"bulkStatements": {$pg, "maintenanceMegabytes": "1024"}}""" to megabytes,
            """{"bulkStatements": {$pg, "maintenanceMegabytes": 1024.5}}""" to megabytes,
            """{"bulkStatements": {$pg, "maintenanceMegabytes": 2147483648}}""" to megabytes,
            // Past a long's range: read as its low 64 bits, 1024, it would be taken.
            """{"bulkStatements": {$pg, "maintenanceMegabytes": 18446744073709552640}}""" to megabytes,
        )) {
            val error = answer(request)["error"]?.textValue()
            // A graph name the store refuses is answered with the store's own refusal.
            if (expected == null) assertTrue(error != null && "1g" in error, "on $target: $request gave $error") else assertEquals(expected, error, "on $target: $request")
        }
    }

    @Test
    fun aKeyNeedingEscapingIsAnsweredAsTheStatementsGiveIt() {
        // maintenanceMegabytes null is left out: 1024 MB.
        val given = answer("""{"bulkStatements": {"store": "postgres", "graph": "g", "nodes": [{"label": "O'Brien", "key": "it's"}], "maintenanceMegabytes": null}}""")
        val statements = BulkImportStatements.of(PostgresDdl("g")) as BulkImportStatements.Postgres
        assertEquals(statements.makeNodes("O'Brien", "it's"), given["nodes"]!![0]!!["makeNodes"]!!.textValue(), "on $target: $given")
        assertEquals("SET LOCAL maintenance_work_mem = '1024MB'", given["rebuild"]!![0]!!.textValue(), "on $target")
    }

    @Test
    fun aBulkRequestIsOneKindOfRequest() {
        val given = answer("""{"bulkStatements": {"store": "postgres", "graph": "g"}, "storeStatements": {"store": "postgres", "graph": "g"}}""")
        assertTrue(given["error"]?.textValue()?.contains("bulkStatements") == true, "on $target: $given")
    }
}
