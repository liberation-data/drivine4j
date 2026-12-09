package org.drivine.cypher.api

import org.drivine.cypher.api.SearchJson.graph
import org.drivine.cypher.api.SearchJson.text
import org.drivine.cypher.api.SearchJson.texts
import org.drivine.cypher.json.ArrayNode
import org.drivine.cypher.json.ObjectNode
import org.drivine.schema.SimilarityFunction

/**
 * A vector search asked of [CompileJson.compile], the one entry the wasm build exports as `compile` and the shared library as
 * `drivine_compile`: a request with `vector` in place of `cypher` is planned by [VectorSearch.plan].
 *
 * ```json
 * {"store": "postgres", "graph": {"name": "g"},
 *  "vector": {"labels": ["Doc"], "property": "embedding", "similarity": "COSINE", "size": 1536, "topK": 10, "index": {"dimensions": 1536}}}
 * ```
 *
 * `store` is `postgres`, `oracle`, `sqlite`, `neo4j`, `memgraph` or `falkordb`; `graph`, with its `name`, is the SQL stores'.
 * `vector` is [VectorRequest]: `labels` (or one `label`, not both), `property`, `similarity` (`COSINE` or `EUCLIDEAN`), `topK`,
 * and where they apply `searchK`, `size` (the query vector's, on a nearest search on a SQL store), `partitionLabel`, `index`
 * (`{"dimensions": …}` on Postgres and Oracle, `{"name": …}` on a graph engine, left out where there's none), `among`
 * (`{"ids": […], "idProperty": …, "threshold": …, "neighbours": …}`, `neighbours` `"all"`, as when it's left out, or
 * `"after"`: [AmongNeighbours]; each of `ids` on a SQL store a text, the id's JSON as the node holds it, on a graph engine the
 * id as the node holds it, a text, a number, `true` or `false`, or a value tagged as a request's parameter is
 * (`{"$float": …}`, `{"$temporal": …, "text": …}`): [VectorAmong.ids]), and on a graph engine `alias` and `scoreAlias` where they aren't `n` and `_score`. The answer
 * is `{"sql": …, "parameters": {…}, "vector": …, "labelCheck": …, "indexK": …, "warnings": […]}`, on a graph engine `cypher`
 * in place of `sql`, and `"timeoutMillis": …` after the warnings where the plan gives one, and on a graph
 * engine's search among ids `"places": […]` after that ([VectorPlan.places]); or `{"refusal": …}`, or
 * `{"error": …}` where the request is no request. `vector` is the parameter the library binds its query vector as, null among
 * ids; `labelCheck` is null but on a graph engine's nearest search of a root the index's label alone doesn't make. The
 * `parameters` are tagged as a compiled statement's are.
 */
@OptIn(org.drivine.DrivineInternalApi::class)
internal object VectorJson {

    fun answer(tree: ObjectNode): String {
        val written = try {
            val storeId = tree["store"]?.textValue() ?: throw IllegalArgumentException("A request names its store: $STORES.")
            val store = SearchStore.of(storeId) ?: throw IllegalArgumentException("No store $storeId: $STORES.")
            val vector = tree["vector"] as? ObjectNode ?: throw IllegalArgumentException("A request's vector is a JSON object.")
            plan(store, graph(tree, store), request(store, vector))
        } catch (e: Exception) {
            return CompileJson.error(e.message ?: e.toString())
        }
        return written
    }

    private fun plan(store: SearchStore, graph: GraphOptions, request: VectorRequest): String =
        when (val result = VectorSearch.plan(store, graph, request)) {
            is Refusal -> CompileJson.refusal(result.message)
            is VectorPlan -> StringBuilder().apply {
                if (result.sql != null) { append("{\"sql\":"); TypedJson.write(result.sql, this) } else { append("{\"cypher\":"); TypedJson.write(result.cypher, this) }
                append(",\"parameters\":"); TypedJson.write(result.parameters, this, 2)
                append(",\"vector\":"); TypedJson.write(result.vector, this)
                append(",\"labelCheck\":"); TypedJson.write(result.labelCheck, this)
                append(",\"indexK\":").append(result.indexK)
                append(",\"warnings\":"); TypedJson.write(result.warnings, this)
                result.timeoutMillis?.let { append(",\"timeoutMillis\":").append(it) }
                result.places?.let { append(",\"places\":"); TypedJson.write(it, this) }
                append('}')
            }.toString()
        }

    private fun request(store: SearchStore, vector: ObjectNode): VectorRequest {
        require(!(vector.has("labels") && vector.has("label"))) { "A request's vector names its labels or its label, not both." }
        val labels = when {
            vector.has("labels") -> texts(vector, "labels", "vector")
            else -> listOf(text(vector, "label") ?: throw IllegalArgumentException("A request's vector names its labels: \"labels\": […]."))
        }
        val similarity = text(vector, "similarity")?.let { given ->
            SimilarityFunction.entries.firstOrNull { it.name == given } ?: throw IllegalArgumentException("A request's vector gives its similarity as COSINE or EUCLIDEAN.")
        } ?: throw IllegalArgumentException("A request's vector gives its similarity as COSINE or EUCLIDEAN.")
        val index = objectAt(vector, "index")
        val among = objectAt(vector, "among")?.let { among ->
            VectorAmong(
                ids = if (store.graphEngine) ids(among) else texts(among, "ids", "among"),
                idProperty = text(among, "idProperty") ?: throw IllegalArgumentException("A request's among names its idProperty."),
                threshold = among["threshold"]?.takeUnless { it.isNull }?.let {
                    (TypedJson.value(it) as? Number)?.toDouble() ?: throw IllegalArgumentException("A request's among gives its threshold as a number.")
                },
                neighbours = when (val given = among["neighbours"]?.takeUnless { it.isNull }?.let { it.textValue() ?: it.toString() }) {
                    null, "all" -> AmongNeighbours.All
                    "after" -> AmongNeighbours.After
                    else -> throw IllegalArgumentException("A request's among gives its neighbours as \"all\" or \"after\", not $given.")
                },
            )
        }
        return VectorRequest(
            labels = labels,
            property = text(vector, "property") ?: throw IllegalArgumentException("A request's vector names its property."),
            similarity = similarity,
            topK = count(vector, "topK") ?: throw IllegalArgumentException("A request's vector gives its topK."),
            searchK = count(vector, "searchK"),
            size = count(vector, "size"),
            partitionLabel = text(vector, "partitionLabel"),
            index = VectorIndex(dimensions = index?.let { count(it, "dimensions") }, name = index?.let { text(it, "name") }),
            among = among,
            alias = text(vector, "alias") ?: "n",
            scoreAlias = text(vector, "scoreAlias") ?: "_score",
        )
    }

    /** The ids of a search among ids on a graph engine, each a value a node holds an id as: a text, a number, a truth value or a temporal value. */
    private fun ids(among: ObjectNode): List<Any> {
        val given = among["ids"] as? ArrayNode ?: throw IllegalArgumentException("A request's among gives its ids as a list.")
        return given.map { id ->
            TypedJson.value(id)?.takeUnless { it is Map<*, *> || it is List<*> || it is ByteArray }
                ?: throw IllegalArgumentException("A request's among gives each of its ids as a text, a number, true or false, or a temporal value.")
        }
    }

    /** The JSON object at [key], null where it is left out or null; refused where it is no object. */
    private fun objectAt(node: ObjectNode, key: String): ObjectNode? =
        node[key]?.takeUnless { it.isNull }?.let { it as? ObjectNode ?: throw IllegalArgumentException("A request's vector gives $key as a JSON object.") }

    /** The whole number at [key], null where it is left out or null; refused where it is none, or below 0. */
    private fun count(node: ObjectNode, key: String): Int? = node[key]?.takeUnless { it.isNull }?.let {
        val whole = CompileJson.wholeNumber(it)
        require(whole != null && whole in 0..Int.MAX_VALUE.toLong()) { "A request gives $key as a whole number." }
        whole.toInt()
    }

    private const val STORES = "postgres, oracle, sqlite, neo4j, memgraph or falkordb"
}
