package org.drivine.query

import org.drivine.manager.module
import org.drivine.manager.AmongNeighbours
import org.drivine.annotation.GraphView
import org.drivine.cypher.api.FullTextSearch
import org.drivine.cypher.api.GraphOptions
import org.drivine.cypher.api.Refusal
import org.drivine.cypher.api.SearchIndex
import org.drivine.cypher.api.SearchPlan
import org.drivine.cypher.api.SearchRequest
import org.drivine.cypher.api.SearchStore
import org.drivine.cypher.api.VectorAmong
import org.drivine.cypher.api.VectorIndex
import org.drivine.cypher.api.VectorPlan
import org.drivine.cypher.api.VectorRequest
import org.drivine.cypher.api.VectorSearch
import org.drivine.backend.GraphStatement
import org.drivine.annotation.NodeFragment
import org.drivine.model.FragmentModel
import org.drivine.model.GraphViewModel
import org.drivine.query.dsl.CypherGenerator
import org.drivine.query.dsl.GraphQuerySpec
import org.drivine.query.grammar.CypherGrammar
import org.drivine.query.grammar.FalkorDbCypherGrammar
import org.drivine.query.grammar.MemgraphGrammar
import org.drivine.query.grammar.Neo4j5Grammar
import org.drivine.query.grammar.FullTextQuerySpec
import org.drivine.query.grammar.VectorQuerySpec
import org.slf4j.LoggerFactory

/**
 * A planned scored search: the engine-specific Cypher plus its parameter bindings, ready to run.
 * Both search kinds ([VectorSearchPlanner], [FullTextSearchPlanner]) produce this; the manager's
 * shared executor turns it into `List<Scored<T>>`.
 */
/**
 * A planned scored search: the Cypher, its bindings, and what was asked of the index versus what the
 * caller wanted back.
 *
 * The two counts exist so the executor can report a short result. Note what is deliberately absent: the
 * number of rows the index yielded *before* the filter. Observing that would mean restructuring the
 * query to aggregate pre-filter, changing the plan shape and costing every caller on every query. It is
 * also redundant in the only case that matters — when the result is short of [requestedRows] the
 * trailing LIMIT never bound, so the rows returned *are* the post-filter survivors.
 *
 * @param requestedRows rows the caller asked for (`topK`), or null for searches that do not track it
 * @param indexK what the index was actually asked for — `searchK` when over-fetching, else `topK`; for
 *   a full-text search, the [FullTextSearchLimits.indexLimit] its `CALL` was cut to
 */
internal data class ScoredSearchPlan(
    val cypher: String,
    val bindings: Map<String, Any?>,
    val requestedRows: Int? = null,
    val indexK: Int? = null,
    /** The language [cypher] is in: SQL from a backend over a SQL store, none for a graph engine's Cypher. */
    val language: QueryLanguage = QueryLanguage.PLATFORM_DEFAULT,
    /**
     * How the search's rows are had where [cypher] can't be run on its own; null where it can. On SQLite a search through a
     * full-text index's FTS5 table first catches the table up with the nodes written since, in the search's own snapshot
     * (see `SqliteIndexedSearch`): the rows are [cypher]'s, or where the table can't be caught up, the rows of the same
     * search without the table.
     */
    val run: (() -> List<Any?>)? = null,
) {
    /** [cypher] as a statement whose rows are each a map, `{value, score}`. */
    fun spec(): QuerySpecification<Map<*, *>> =
        QuerySpecification.withStatement(Statement(cypher, language)).bind(bindings).transform(Map::class.java)
}

/**
 * Builds vector (approximate nearest-neighbour) search queries — the query-construction half of
 * `GraphObjectManager.loadNearest`, extracted so the manager only wires up support checks, subtype
 * registration, and execution. Pure: no session or persistence state, only the grammar + inputs.
 */
internal object VectorSearchPlanner {
    const val TOP_K_PARAM = "_vectorTopK"
    const val QUERY_PARAM = "_vectorQuery"
    const val THRESHOLD_PARAM = "_vectorThreshold"
    const val ROW_LIMIT_PARAM = "_vectorRowLimit"
    const val INDEX_NAME_PARAM = "_vectorIndexName"
    const val LABEL_PARAM = "_vectorLabel"

    /** Logs, at DEBUG, what the shared module warns of a search among ids. */
    private val logger = LoggerFactory.getLogger(VectorSearchPlanner::class.java)

    /** Unfiltered vector search over a `@GraphView` (projected) or a bare `@NodeFragment` (itself). */
    fun plan(
        graphClass: Class<*>,
        property: String?,
        vector: List<Float>,
        topK: Int,
        threshold: Double?,
        grammar: CypherGrammar,
        searchK: Int? = null,
        partitionLabel: String? = null,
    ): ScoredSearchPlan {
        requireSupport(grammar)
        // The resolved spec is captured, not just its Cypher: when a partition is targeted the index
        // name is a bound value, and it must be the resolver's derivation rather than a second one.
        lateinit var resolved: VectorQuerySpec
        val cypher = when {
            graphClass.isAnnotationPresent(GraphView::class.java) -> {
                // A view searches its root fragment's embedding and returns the projected view.
                val rootFragmentType = GraphViewModel.from(graphClass).rootFragment.fragmentType
                resolved = resolveSpec(rootFragmentType, property, searchK, partitionLabel)
                GraphViewQueryBuilder.forView(graphClass, grammar).buildVectorQuery(resolved, thresholdParam(threshold))
            }

            graphClass.isAnnotationPresent(NodeFragment::class.java) -> {
                // A fragment searches and returns itself — no relationships, no required-rel filter.
                resolved = resolveSpec(graphClass, property, searchK, partitionLabel)
                FragmentVectorSearchBuilder(FragmentModel.from(graphClass), grammar).build(resolved, thresholdParam(threshold))
            }

            else -> throw IllegalArgumentException(
                "loadNearest requires a @GraphView or @NodeFragment; ${graphClass.simpleName} is neither"
            )
        }
        return ScoredSearchPlan(cypher, bindings(vector, topK, threshold, emptyMap(), searchK, resolved), topK, searchK ?: topK)
    }

    /** Vector search over a `@GraphView` with a caller `where { }` predicate AND-ed into the filter. */
    fun <Q : Any> planFiltered(
        graphClass: Class<*>,
        querySpec: GraphQuerySpec<Q>,
        vector: List<Float>,
        topK: Int,
        threshold: Double?,
        grammar: CypherGrammar,
        searchK: Int? = null,
        partitionLabel: String? = null,
    ): ScoredSearchPlan {
        requireSupport(grammar)

        val cypher: String
        val callerBindings: Map<String, Any?>
        lateinit var resolved: VectorQuerySpec
        when {
            graphClass.isAnnotationPresent(GraphView::class.java) -> {
                val viewModel = GraphViewModel.from(graphClass)
                // Projected-collection mode: property predicates read the projected root map, and
                // relationship quantifiers become list predicates over the projected relationship
                // collection — both run in the post-projection WHERE without traversing the node.
                val whereResult = if (querySpec.conditions.isNotEmpty()) {
                    CypherGenerator.buildWhereClause(querySpec.conditions, viewModel, grammar, projectedCollectionMode = true)
                } else null
                callerBindings = CypherGenerator.extractBindings(querySpec.conditions, viewModel)
                resolved = resolveSpec(viewModel.rootFragment.fragmentType, null, searchK, partitionLabel)
                cypher = GraphViewQueryBuilder.forView(graphClass, grammar)
                    .buildVectorQuery(resolved, thresholdParam(threshold), whereResult?.whereClause)
            }

            graphClass.isAnnotationPresent(NodeFragment::class.java) -> {
                // Fragment predicates render against the node alias `n` (viewModel == null), which the
                // vector head bound the matched node to — applied directly, no projection. The mirror
                // of the filtered full-text fragment path.
                val whereResult = if (querySpec.conditions.isNotEmpty()) {
                    CypherGenerator.buildWhereClause(querySpec.conditions, null, grammar)
                } else null
                callerBindings = CypherGenerator.extractBindings(querySpec.conditions, null)
                resolved = resolveSpec(graphClass, null, searchK, partitionLabel)
                cypher = FragmentVectorSearchBuilder(FragmentModel.from(graphClass), grammar)
                    .build(resolved, thresholdParam(threshold), whereResult?.whereClause)
            }

            else -> throw IllegalArgumentException(
                "loadNearest requires a @GraphView or @NodeFragment; ${graphClass.simpleName} is neither"
            )
        }
        return ScoredSearchPlan(cypher, bindings(vector, topK, threshold, callerBindings, searchK, resolved), topK, searchK ?: topK)
    }

    /**
     * The search, for each of [ids] whose node holds the embedding, for its [topK] nearest among the
     * others, as the shared module writes it (`VectorSearch`, with an among): one statement on every
     * graph engine, as on the SQL stores. A view searches its root fragment, as [plan] does; its
     * relationships play no part, as the set is named by id. The index is asked for [searchK] for each; with no [searchK],
     * every pair of the set is measured through no index, exactly, and on FalkorDB under the plan's own timeout. Each id is
     * bound as [valueOf] makes it, the value a node holds it as; one it gives no value for names no root, and is left out
     * (liberation-data/drivine-cypher-spec#422).
     */
    fun planAmong(
        graphClass: Class<*>,
        property: String?,
        ids: List<String>,
        topK: Int,
        threshold: Double?,
        searchK: Int?,
        grammar: CypherGrammar,
        neighbours: AmongNeighbours = AmongNeighbours.ALL,
        valueOf: (FragmentModel, String) -> Any? = { _, id -> id },
    ): GraphStatement {
        requireSupport(grammar)
        val fragment = rootFragment(graphClass)
        val model = FragmentModel.from(fragment)
        require(model.labels.isNotEmpty()) { "No labels defined for fragment ${model.className}. @NodeFragment must specify at least one label." }
        val resolved = VectorIndexResolver.resolve(fragment, property, TOP_K_PARAM, QUERY_PARAM)
        val store = requireNotNull(grammar.searchStore) { "loadNearestAmong is not written for ${grammar::class.simpleName}" }
        val idProperty = requireNotNull(model.nodeIdProperty) { "${model.className} has no @NodeId field to find a node by." }
        // The shared module writes the whole statement (VectorSearch, liberation-data/drivine-cypher-spec#100), as for the SQL
        // stores, so every library searches among ids alike.
        val given = ids.mapNotNull { text -> valueOf(model, text)?.let { text to it } }
        val request = VectorRequest(
            labels = model.labels, property = resolved.property,
            similarity = resolved.similarity, topK = topK, searchK = searchK, index = VectorIndex(name = resolved.indexName),
            among = VectorAmong(given.map { it.second }, idProperty, threshold, neighbours.module),
        )
        return when (val planned = VectorSearch.plan(store, GRAPH_ENGINE, request)) {
            is VectorPlan -> {
                // At DEBUG, as a short vector search is logged (docs/0.0.79-vector-search-k.md): only a searchK the caller
                // gives goes through the index, and it is the caller's choice of an approximate answer.
                planned.warnings.forEach { logger.debug(it) }
                GraphStatement(
                    requireNotNull(planned.cypher) { "The search among ids on ${store.id} gave no Cypher." }, planned.parameters,
                    timeoutMillis = planned.timeoutMillis,
                    places = given.map { it.first }.zip(requireNotNull(planned.places) { "The search among ids on ${store.id} gave no places." }).toMap(),
                )
            }
            is Refusal -> throw IllegalArgumentException(planned.message)
        }
    }

    /** The fragment whose embedding a search of [graphClass] measures: the class itself, or a view's root. */
    private fun rootFragment(graphClass: Class<*>): Class<*> = when {
        graphClass.isAnnotationPresent(GraphView::class.java) -> GraphViewModel.from(graphClass).rootFragment.fragmentType
        graphClass.isAnnotationPresent(NodeFragment::class.java) -> graphClass
        else -> throw IllegalArgumentException(
            "loadNearestAmong requires a @GraphView or @NodeFragment; ${graphClass.simpleName} is neither"
        )
    }

    private fun requireSupport(grammar: CypherGrammar) {
        if (!grammar.supportsVectorSearch) {
            throw UnsupportedOperationException(
                "Vector search is not supported on this backend (${grammar::class.simpleName} has no native vector index)."
            )
        }
    }

    private fun thresholdParam(threshold: Double?): String? = if (threshold != null) THRESHOLD_PARAM else null

    /**
     * The trailing `LIMIT` parameter name, or null when the caller did not over-fetch.
     *
     * Null keeps the emitted Cypher byte-identical to what an untuned search has always produced, so
     * turning the knob off is genuinely a no-op rather than a differently-shaped query.
     */
    private fun rowLimitParam(searchK: Int?): String? = if (searchK != null) ROW_LIMIT_PARAM else null

    /**
     * Resolves the index to search, binding the index name and label as parameters when — and only
     * when — a partition was targeted at runtime. See [VectorQuerySpec.indexNameParam] for why they
     * are bound rather than interpolated there, and left literal otherwise.
     */
    private fun resolveSpec(
        fragmentClass: Class<*>,
        property: String?,
        searchK: Int?,
        partitionLabel: String?,
    ): VectorQuerySpec = VectorIndexResolver.resolve(
        fragmentClass,
        property,
        TOP_K_PARAM,
        QUERY_PARAM,
        rowLimitParam(searchK),
        partitionLabel,
        indexNameParam = if (partitionLabel != null) INDEX_NAME_PARAM else null,
        labelParam = if (partitionLabel != null) LABEL_PARAM else null,
    )

    private fun bindings(
        vector: List<Float>,
        topK: Int,
        threshold: Double?,
        caller: Map<String, Any?>,
        searchK: Int? = null,
        resolved: VectorQuerySpec? = null,
    ) = buildMap<String, Any?> {
        // TOP_K_PARAM is what the index is asked for — the beam width. When the caller over-fetches it
        // carries searchK, and topK moves to the post-filter LIMIT.
        put(TOP_K_PARAM, searchK ?: topK)
        put(QUERY_PARAM, vector)
        if (searchK != null) put(ROW_LIMIT_PARAM, topK)
        // Present only under runtime partition targeting; the ordinary path keeps these as literals.
        resolved?.indexNameParam?.let { put(it, resolved.indexName) }
        resolved?.labelParam?.let { put(it, resolved.label) }
        if (threshold != null) put(THRESHOLD_PARAM, threshold)
        putAll(caller)
    }
}

/**
 * Builds full-text search queries — the query-construction half of `GraphObjectManager.loadMatching`,
 * the full-text mirror of [VectorSearchPlanner]. Differences from vector: the threshold is always
 * bound (`[0, 1]`, never null), and the filtered form also supports a bare `@NodeFragment` (predicates
 * render against the node alias `n`, which the search head bound the matched node to).
 *
 * The search's head — the index's `CALL`, the hits cut to the index limit and their scores scaled —
 * is the shared module's ([FullTextSearch]) on the engines it writes for, Neo4j, Memgraph and
 * FalkorDB, with the values it binds, named `_cy_ft<n>`; this keeps the projection, the threshold,
 * the caller's filter and the trailing `LIMIT`.
 */
internal object FullTextSearchPlanner {
    const val TOP_K_PARAM = "_fullTextTopK"
    const val THRESHOLD_PARAM = "_fullTextThreshold"

    /** What a grammar's own head ([CypherGrammar.fullTextSearchHead]) binds the query as, on an engine the module doesn't write for. */
    const val QUERY_PARAM = "_fullTextQuery"

    /** What a grammar's own head binds the index limit as, on an engine the module doesn't write for. */
    const val INDEX_LIMIT_PARAM = "_fullTextIndexLimit"

    /** Unfiltered full-text search over a `@GraphView` (projected) or a bare `@NodeFragment` (itself). */
    fun plan(
        graphClass: Class<*>,
        property: String?,
        query: String,
        topK: Int,
        threshold: Double,
        grammar: CypherGrammar,
    ): ScoredSearchPlan {
        requireSupport(grammar)
        val cypher: String
        val head: SearchHead
        when {
            graphClass.isAnnotationPresent(GraphView::class.java) -> {
                val viewModel = GraphViewModel.from(graphClass)
                val spec = resolveSpec(viewModel.rootFragment.fragmentType, property)
                head = SearchHead(grammar, spec, query, topK, prunedAfterIndex(graphClass))
                cypher = GraphViewFullTextSearchBuilder(viewModel, grammar, BuildContext()).build(spec, head, THRESHOLD_PARAM)
            }

            graphClass.isAnnotationPresent(NodeFragment::class.java) -> {
                val spec = resolveSpec(graphClass, property)
                head = SearchHead(grammar, spec, query, topK, prunedAfterIndex(graphClass))
                cypher = FragmentFullTextSearchBuilder(FragmentModel.from(graphClass)).build(spec, head, THRESHOLD_PARAM)
            }

            else -> throw IllegalArgumentException(
                "loadMatching requires a @GraphView or @NodeFragment; ${graphClass.simpleName} is neither"
            )
        }
        return plan(cypher, head, topK, threshold, emptyMap())
    }

    /** Full-text search over a view or fragment with a caller `where { }` predicate AND-ed in. */
    fun <Q : Any> planFiltered(
        graphClass: Class<*>,
        querySpec: GraphQuerySpec<Q>,
        query: String,
        topK: Int,
        threshold: Double,
        grammar: CypherGrammar,
    ): ScoredSearchPlan {
        requireSupport(grammar)

        val cypher: String
        val callerBindings: Map<String, Any?>
        val filtered = querySpec.conditions.isNotEmpty() || prunedAfterIndex(graphClass)
        val head: SearchHead
        when {
            graphClass.isAnnotationPresent(GraphView::class.java) -> {
                val viewModel = GraphViewModel.from(graphClass)
                // Projected-collection mode: property predicates read the projected root map.
                val whereResult = if (querySpec.conditions.isNotEmpty()) {
                    CypherGenerator.buildWhereClause(querySpec.conditions, viewModel, grammar, projectedCollectionMode = true)
                } else null
                callerBindings = CypherGenerator.extractBindings(querySpec.conditions, viewModel)
                val spec = resolveSpec(viewModel.rootFragment.fragmentType, null)
                head = SearchHead(grammar, spec, query, topK, filtered)
                cypher = GraphViewFullTextSearchBuilder(viewModel, grammar, BuildContext())
                    .build(spec, head, THRESHOLD_PARAM, whereResult?.whereClause)
            }

            graphClass.isAnnotationPresent(NodeFragment::class.java) -> {
                // Fragment predicates render against the node alias `n` (viewModel == null), which the
                // search head bound the matched node to — applied directly, no projection.
                val whereResult = if (querySpec.conditions.isNotEmpty()) {
                    CypherGenerator.buildWhereClause(querySpec.conditions, null, grammar)
                } else null
                callerBindings = CypherGenerator.extractBindings(querySpec.conditions, null)
                val spec = resolveSpec(graphClass, null)
                head = SearchHead(grammar, spec, query, topK, filtered)
                cypher = FragmentFullTextSearchBuilder(FragmentModel.from(graphClass))
                    .build(spec, head, THRESHOLD_PARAM, whereResult?.whereClause)
            }

            else -> throw IllegalArgumentException(
                "loadMatching requires a @GraphView or @NodeFragment; ${graphClass.simpleName} is neither"
            )
        }
        return plan(cypher, head, topK, threshold, callerBindings)
    }

    private fun requireSupport(grammar: CypherGrammar) {
        if (!grammar.supportsFullTextSearch) {
            throw UnsupportedOperationException(
                "Full-text search is not supported on this backend (${grammar::class.simpleName} has no native full-text index)."
            )
        }
    }

    /**
     * Whether the hits of [graphClass]'s index are pruned after it, as a caller filter prunes them: by a
     * required relationship, or by the root's labels beyond the one the index is on. The labels are
     * those the search checks: a fragment's with those it inherits, as [FragmentFullTextSearchBuilder]
     * checks them, and a view root's own, as a load of the view matches them.
     */
    private fun prunedAfterIndex(graphClass: Class<*>): Boolean {
        val rootLabels =
            if (graphClass.isAnnotationPresent(NodeFragment::class.java)) FragmentModel.labelsFor(graphClass)
            else GraphTypeLabels.labelsForType(graphClass)
        return hasRequiredRelationship(graphClass) || rootLabels.size > 1
    }

    /**
     * Whether [graphClass] is a view with a required relationship — one neither nullable nor a
     * collection — whose `IS NOT NULL` check prunes the hits after the index, as a caller filter does.
     * A view with none keeps every hit, as a fragment does, so its index is asked for `topK` alone.
     */
    private fun hasRequiredRelationship(graphClass: Class<*>): Boolean =
        graphClass.isAnnotationPresent(GraphView::class.java) &&
            GraphViewModel.from(graphClass).relationships.any { !it.isNullable && !it.isCollection }

    private fun resolveSpec(fragmentClass: Class<*>, property: String?): FullTextQuerySpec =
        FullTextIndexResolver.resolve(fragmentClass, property, QUERY_PARAM, TOP_K_PARAM)
            .copy(indexLimitParam = INDEX_LIMIT_PARAM)

    private fun plan(
        cypher: String,
        head: SearchHead,
        topK: Int,
        threshold: Double,
        caller: Map<String, Any?>,
    ): ScoredSearchPlan {
        val bindings = buildMap<String, Any?> {
            put(TOP_K_PARAM, topK)
            put(THRESHOLD_PARAM, threshold)
            putAll(head.bindings)
            caller.forEach { (name, value) ->
                require(name !in head.bindings) { "The full-text search's head binds $name already." }
                put(name, value)
            }
        }
        return ScoredSearchPlan(cypher, bindings, topK, head.indexLimit)
    }

    /**
     * The head of the search for [spec] on [grammar]'s engine, written once a builder says which labels a hit must have and
     * what the head names its node and score: the shared module's, with the values it binds, on Neo4j, Memgraph and FalkorDB;
     * on any other engine with a full-text index of its own, its grammar's [CypherGrammar.fullTextSearchHead], bound as
     * [QUERY_PARAM] and [INDEX_LIMIT_PARAM].
     *
     * @param filtered whether the hits are pruned after the index, by a caller's filter or by the view: the index is then
     *   asked for [FullTextSearchLimits.FILTERED_OVER_FETCH] times [topK]
     */
    private class SearchHead(
        private val grammar: CypherGrammar,
        private val spec: FullTextQuerySpec,
        private val query: String,
        private val topK: Int,
        private val filtered: Boolean,
    ) : FullTextHead {
        /** What the head binds, once it is written. */
        var bindings: Map<String, Any?> = emptyMap()
            private set

        /** How many hits the index is asked for, once the head is written. */
        var indexLimit: Int = FullTextSearch.indexLimit(topK, filtered)
            private set

        override fun write(labels: List<String>, rootAlias: String, scoreAlias: String): String {
            // The index is on the spec's label, which a builder's labels begin with; a hit has every one of them.
            val searched = (listOf(spec.label) + labels).distinct()
            indexLimit = FullTextSearch.indexLimit(topK, filtered || searched.size > 1)
            val store = grammar.searchStore
            if (store == null) {
                bindings = mapOf(QUERY_PARAM to query, INDEX_LIMIT_PARAM to indexLimit)
                @Suppress("DEPRECATION")
                return grammar.fullTextSearchHead(spec.copy(labels = labels), rootAlias, scoreAlias)
            }
            val request = SearchRequest(
                labels = searched,
                properties = spec.properties,
                query = query,
                index = SearchIndex(name = spec.indexName),
                topK = topK,
                filtered = filtered,
                alias = rootAlias,
                scoreAlias = scoreAlias,
            )
            return when (val planned = FullTextSearch.plan(store, GRAPH_ENGINE, request)) {
                is SearchPlan -> {
                    planned.warnings.forEach { logger.warn(it) }
                    bindings = planned.parameters
                    requireNotNull(planned.cypher) { "The full-text search on ${store.id} gave no Cypher." }
                }
                is Refusal -> throw IllegalArgumentException(planned.message)
            }
        }
    }

    /** Logs what the shared module warns of, as the SQL stores' search does (`SqlViewSelect.ranked`). */
    private val logger = LoggerFactory.getLogger(FullTextSearchPlanner::class.java)
}

/** The graph a graph engine's search is over: its head names no table, so the module reads nothing of it. */
private val GRAPH_ENGINE = GraphOptions("")

/** The store the shared module writes [CypherGrammar]'s search for; null for a grammar it doesn't know. */
private val CypherGrammar.searchStore: SearchStore?
    get() = when (this) {
        is Neo4j5Grammar -> SearchStore.NEO4J
        is MemgraphGrammar -> SearchStore.MEMGRAPH
        is FalkorDbCypherGrammar -> SearchStore.FALKORDB
        else -> null
    }

/**
 * Writes the head of a full-text search: the index's `CALL`, the hits that have every one of `labels`, cut to the index
 * limit and best first, each node bound as `rootAlias` and its score against the best, in `[0, 1]`, as `scoreAlias`. The
 * rest of a search's query (threshold, projection, `RETURN`, the trailing `LIMIT topK`) composes on it, and may rely on
 * the order it yields its rows in.
 */
internal fun interface FullTextHead {
    fun write(labels: List<String>, rootAlias: String, scoreAlias: String): String
}

/**
 * How many hits a full-text index `CALL` may yield for a search that wants `topK` rows: the shared module's
 * ([FullTextSearch.indexLimit]), which writes the `CALL`.
 *
 * Where nothing removes a hit after the index — a fragment, or a view without a required
 * relationship, whose root has one label, searched with at most a score threshold, which keeps a
 * prefix of the ranking — the best `topK` hits are the answer, and the index is asked for exactly
 * those. Where something does — a caller `where { }`, a view's required relationships, or a root's
 * labels beyond the first, which the index is on — the index is asked for [FILTERED_OVER_FETCH] times as many, and the filters choose the `topK` among
 * them. A filter that keeps fewer than one hit in [FILTERED_OVER_FETCH] of the best can then return
 * fewer than `topK` rows while the index holds more that pass it; a result that is short of `topK`
 * while the index yielded its whole limit is the one that may be missing rows.
 *
 * The bound is not optional, because the cost of a search is set by it: the head collects every hit
 * the index yields to normalize the scores, and an ordinary English query matches most of a corpus.
 */
object FullTextSearchLimits {
    /** The over-fetch for a full-text search whose hits are filtered after the index. */
    const val FILTERED_OVER_FETCH: Int = FullTextSearch.FILTERED_OVER_FETCH

    /** The index limit for a search wanting [topK] rows, given whether its hits are [filtered] afterwards. */
    fun indexLimit(topK: Int, filtered: Boolean): Int = FullTextSearch.indexLimit(topK, filtered)
}
