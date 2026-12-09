package org.drivine.cypher.api

import org.drivine.DrivineInternalApi
import org.drivine.cypher.json.ArrayNode
import org.drivine.cypher.json.JsonNode
import org.drivine.cypher.json.ObjectNode
import org.drivine.cypher.store.bulk.BulkImportStatements
import org.drivine.cypher.store.ddl.SqlStoreDdl
import org.drivine.cypher.store.plan.PlanJson

/**
 * The statements of a bulk import ([BulkImportStatements], liberation-data/drivine4j#684) for a host with no Kotlin types,
 * asked of the JSON entry ([CompileJson]), so TypeScript and Python import a graph with the statements drivine4j runs
 * (liberation-data/drivine-cypher-spec#435):
 *
 * ```json
 * {"bulkStatements": {"store": "postgres", "graph": "g",
 *   "nodes": [{"label": "Person", "key": "id"}],
 *   "relationships": [{"from": {"label": "Person", "key": "id"}, "to": {"label": "Repo", "key": "$slug"}}],
 *   "maintenanceMegabytes": 1024}}
 * ```
 *
 * `nodes` and `relationships` may be left out, or empty, and `maintenanceMegabytes` is 1024 where it is left out. A key the request
 * doesn't know is refused. Answered with the statements for that graph, by the names `bulk.yaml` pins:
 * - `lock`, `lockTables`, `createStages`, `defer`, `copyNodes`, `clearNodes`, `copyEdges`, `clearEdges`, `rebuild` (with
 *   `maintenanceMegabytes`) and `analyze`, once each;
 * - `nodes`, one `{"takenKeys", "makeNodes"}` for each of the request's `nodes`, in order;
 * - `relationships`, one `{"ambiguousKeys": {"src", "dst"}, "findEnds": {"src", "dst"}, "missingEnds", "makeEdges", "relink"}`
 *   for each of the request's `relationships`, in order.
 *
 * The order a host runs them in, and the parameters each binds, are `bulk.yaml`'s header's. A store other than Postgres is
 * refused by name, as [BulkImportStatements.of] refuses it.
 */
@DrivineInternalApi
internal object BulkJson {

    const val KIND = "bulkStatements"

    private val KEYS = listOf("store", "graph", "nodes", "relationships", "maintenanceMegabytes")

    fun answer(tree: ObjectNode): String = try {
        val given = tree[KIND] as? ObjectNode ?: throw IllegalArgumentException("A $KIND request gives {\"store\": …, \"graph\": …, …}.")
        // A key it doesn't know, "relationship" mistyped say, is refused: read past, the host would import with no statements for it.
        val unknown = given.properties().map { it.key }.filter { it !in KEYS }
        require(unknown.isEmpty()) { "A $KIND request gives no ${unknown.joinToString()}: it gives ${KEYS.joinToString()}." }
        val ddl = StoreJson.ddl(given, KIND).let {
            it as? SqlStoreDdl ?: throw IllegalArgumentException("No bulk import on ${it.engine}: it is made for Postgres first.")
        }
        val statements = BulkImportStatements.of(ddl) as BulkImportStatements.Postgres
        val nodes = list(given["nodes"], "nodes").map { end(it, "Each of nodes") }
        val relationships = list(given["relationships"], "relationships").map {
            require(it is ObjectNode) { "Each of relationships gives {\"from\": {\"label\", \"key\"}, \"to\": {\"label\", \"key\"}}." }
            val extra = it.properties().map { p -> p.key }.filter { k -> k != "from" && k != "to" }
            require(extra.isEmpty()) { "Each of relationships gives no ${extra.joinToString()}: it gives from and to." }
            end(it["from"], "A relationship's from") to end(it["to"], "A relationship's to")
        }
        val megabytes = given["maintenanceMegabytes"]?.takeUnless { it.isNull }?.let {
            CompileJson.wholeNumber(it)?.takeIf { n -> n in 1..Int.MAX_VALUE }?.toInt()
                ?: throw IllegalArgumentException("A $KIND request gives maintenanceMegabytes as a whole number, 1 or more.")
        } ?: 1024
        val answer = linkedMapOf<String, Any?>(
            "lock" to statements.lock, "lockTables" to statements.lockTables, "createStages" to statements.createStages,
            "defer" to statements.defer, "copyNodes" to statements.copyNodes, "clearNodes" to statements.clearNodes,
            "copyEdges" to statements.copyEdges, "clearEdges" to statements.clearEdges,
            "rebuild" to statements.rebuild(megabytes), "analyze" to statements.analyze,
            "nodes" to nodes.map { linkedMapOf("takenKeys" to statements.takenKeys(it.label, it.key), "makeNodes" to statements.makeNodes(it.label, it.key)) },
            "relationships" to relationships.map { (from, to) ->
                linkedMapOf(
                    "ambiguousKeys" to linkedMapOf("src" to statements.ambiguousKeys(from, "src"), "dst" to statements.ambiguousKeys(to, "dst")),
                    "findEnds" to linkedMapOf("src" to statements.findEnds(from, "src"), "dst" to statements.findEnds(to, "dst")),
                    "missingEnds" to statements.missingEnds(from, to),
                    "makeEdges" to statements.makeEdges(from, to),
                    "relink" to statements.relink(from, to),
                )
            },
        )
        PlanJson.writePlain(answer)
    } catch (e: Exception) {
        // As every other request answers a failure: a host is answered, never thrown at.
        CompileJson.error(e.message ?: e.toString())
    }

    private fun list(node: JsonNode?, name: String): List<JsonNode> = when {
        node == null || node.isNull -> emptyList()
        node is ArrayNode -> node.toList()
        else -> throw IllegalArgumentException("A $KIND request gives $name as a list.")
    }

    /** A node's label and the property it is found by, `{"label": …, "key": …}`, as [what] gives it. */
    private fun end(node: JsonNode?, what: String): BulkImportStatements.End {
        require(node is ObjectNode) { "$what gives {\"label\": …, \"key\": …}." }
        val extra = node.properties().map { it.key }.filter { it != "label" && it != "key" }
        require(extra.isEmpty()) { "$what gives no ${extra.joinToString()}: it gives label and key." }
        fun text(key: String) = node[key]?.takeIf { it.isTextual }?.textValue() ?: throw IllegalArgumentException("$what gives its $key as text.")
        return BulkImportStatements.End(text("label"), text("key"))
    }
}
