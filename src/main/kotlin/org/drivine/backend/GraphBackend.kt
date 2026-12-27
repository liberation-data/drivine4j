package org.drivine.backend

import org.drivine.manager.AmongNeighbours
import com.fasterxml.jackson.databind.JsonNode
import org.drivine.annotation.Direction
import org.drivine.manager.CascadeType
import org.drivine.manager.NodeRef
import org.drivine.manager.NullPolicy
import org.drivine.manager.RelateMode
import org.drivine.manager.RemovedTargets
import org.drivine.model.RelationshipModel
import org.drivine.query.CasingStatement
import org.drivine.query.PatchRow
import org.drivine.query.QueryLanguage
import org.drivine.query.QuerySpecification
import org.drivine.query.SaveRequest
import org.drivine.query.SaveStatement
import org.drivine.query.ScoredSearchPlan
import org.drivine.query.StampWrite
import org.drivine.query.Statement
import org.drivine.query.StoredPropertyKeys
import org.drivine.query.dsl.GraphQuerySpec
import org.drivine.query.dsl.GroupQuerySpec
import org.drivine.query.dsl.OrderTerm
import org.drivine.query.dsl.WhereCondition
import org.drivine.query.grammar.CypherGrammar

/**
 * A statement in the store's own language, and the values its parameters take.
 *
 * @param id what the statement binds the id an object manager gives it as [GraphBackend.ID_PARAM] as, where the store
 *   holds an id otherwise than it is given: a SQL store finds a node by the JSON it holds its id as (see
 *   `org.drivine.backend.sql.NodeIds`), and a graph engine by the value a save wrote for the `@NodeId` field
 *   ([GivenIds]). Null to bind the id as it is given.
 */
internal class GraphStatement(
    val statement: String,
    val bindings: Map<String, Any?> = emptyMap(),
    private val id: ((Any?) -> Any?)? = null,
    /** How long the store may take to run it, where the shared module's plan asks for longer: see [QuerySpecification.timeoutMillis]. */
    val timeoutMillis: Long? = null,
    /**
     * The language [statement] is in: SQL for a backend over a SQL store, which marks it so ([sql]), since a statement of no
     * language is Cypher on every store; none for a graph engine's, which runs it as the Cypher it is.
     */
    val language: QueryLanguage = QueryLanguage.PLATFORM_DEFAULT,
    /**
     * On a graph engine's search among ids, each given id's text to its place among the ids the statement binds, which is the
     * `pos` a row and each of its neighbours give; text that is no value of the `@NodeId`'s type has none. So no id the engine
     * gives back is compared: an engine can give one back as another value than was bound (drivine-cypher-spec#422).
     */
    val places: Map<String, Int>? = null,
    /**
     * [statement] as written for a session that may not call the graph's functions of casing, which it calls: Oracle's write
     * block, which lowers each copy by `<graph>_lower` (drivine-cypher-spec#919). Null where it calls none. See [CasingStatement].
     */
    val casingInline: Lazy<String>? = null,
) {
    /** The specification that runs the statement, with [more] bound beside its own values: an id, where the statement names one. */
    fun spec(more: Map<String, Any?> = emptyMap()): QuerySpecification<Any> {
        val given = if (id != null && GraphBackend.ID_PARAM in more) more + (GraphBackend.ID_PARAM to id.invoke(more[GraphBackend.ID_PARAM])) else more
        val statement = if (casingInline == null) Statement(statement, language) else CasingStatement(statement, casingInline)
        return QuerySpecification.withStatement(statement).bind(bindings + given).also {
            it.timeoutMillis = timeoutMillis
            it.ownStatement = language == QueryLanguage.SQL
        }
    }

    /** This statement, binding the id it is given as [id] says: see the class. */
    fun bindingId(id: (Any?) -> Any?): GraphStatement = GraphStatement(statement, bindings, id, timeoutMillis, language, places, casingInline)

    companion object {
        /** A statement in SQL, as a backend over a SQL store writes one. */
        fun sql(
            statement: String,
            bindings: Map<String, Any?> = emptyMap(),
            id: ((Any?) -> Any?)? = null,
            timeoutMillis: Long? = null,
            casingInline: Lazy<String>? = null,
        ): GraphStatement = GraphStatement(statement, bindings, id, timeoutMillis, QueryLanguage.SQL, casingInline = casingInline)
    }
}

/**
 * A recursive relationship a cascading delete follows, to [maxDepth] levels, and the read that counts
 * the nodes one level further that the delete would leave behind: a node there is related to one
 * the cascade deletes, and keeps everything it holds. [view] declares [field].
 */
internal class CascadeDepthCheck(val view: String, val field: String, val maxDepth: Int, val statement: GraphStatement)

/**
 * The statement of a load through the query DSL, with what the object manager needs to advise on
 * indexes: the orders on the root, and whether the load seeks from a cursor.
 */
internal class LoadPlan(val statement: GraphStatement, val rootOrders: List<OrderTerm>, val keyset: Boolean)

/**
 * What the object managers ask of a store. An object manager knows the model, hydrates what comes
 * back and decides which stamps to hand on; a backend writes each operation as a statement in the
 * store's language. [CypherBackend] does so for the graph engines.
 *
 * Every statement returns one column, as the Cypher statements always have:
 *
 * - a load, one map for each root; a scored search, `{value, score}` for each;
 * - a count, one number; a delete, the number deleted;
 * - a save, one string of stamps (see [SaveStatement]), or no row when a checked root is stale;
 * - `relate`, `unrelate` and `unrelateAll`, the number of relationships.
 *
 * A raw `where` is a predicate in the store's language, as the caller wrote it.
 */
internal interface GraphBackend {

    /** The grammar of a backend that speaks Cypher; null for one that does not. What only Cypher does asks for it. */
    val cypherGrammar: CypherGrammar?

    /** Whether a save or delete can cascade to the nodes nothing else refers to (`DELETE_ORPHAN`). */
    val supportsOrphanDelete: Boolean

    /**
     * Whether a statement that writes is run in a transaction of its own, which takes the store's write lock as it
     * begins, rather than as it is: see [org.drivine.manager.SaveExecutor.written]. SQLite: a statement run on its own
     * reads before it writes, and is turned away (`SQLITE_BUSY_SNAPSHOT`, or `SQLITE_BUSY` without the busy timeout's
     * wait) where another connection wrote in between, so writers on many connections ran out of tries under load (#330).
     */
    val writesTakeTheLock: Boolean get() = false

    /** What to tell a caller refused `DELETE_ORPHAN`: which engine cannot, and why. */
    val orphanDeleteLimit: String?

    /**
     * Whether an index can serve an order, so that a load ordered without one is worth a word of
     * advice. Where it is false the object manager advises nothing.
     */
    val supportsIndexBackedOrdering: Boolean

    /**
     * Reads the property keys, and the labels recorded as an open `@NodeLabels` field's own, that a
     * stored node has, for a save that clears the stale ones. A backend whose save clears them where
     * it writes the node reads nothing here.
     */
    val storedKeys: StoredPropertyKeys

    // ----- Reading -----

    /** The load of every [graphClass] object, or of those that meet [where]. */
    fun loadAll(graphClass: Class<*>, where: String? = null): GraphStatement

    /**
     * The load of the [graphClass] objects [query] selects, in its order and its page. A seek and a
     * skip are refused together: a cursor says where the page begins.
     */
    fun loadAll(graphClass: Class<*>, query: GraphQuerySpec<*>): LoadPlan

    /** The load of the object whose id is bound as [ID_PARAM]. */
    fun load(graphClass: Class<*>): GraphStatement

    /** The count of every [graphClass] object, or of those that meet [where]. */
    fun count(graphClass: Class<*>, where: String? = null): GraphStatement

    /** The count of the [graphClass] objects that meet the conditions of [query]. A seek is refused: a count walks no order. */
    fun count(graphClass: Class<*>, query: GraphQuerySpec<*>): GraphStatement

    /**
     * The grouped read [query] asks of the [graphClass] nodes: one map for each group, a key under
     * `k0…` and an aggregate under `a0…`, as its handle names its column. A node key is the map a load
     * of its fragment returns. Refused before anything is written: a source that is a view, a read
     * with no key, and a condition that is not on the grouped nodes' own properties.
     */
    fun groups(graphClass: Class<*>, query: GroupQuerySpec<*>): GraphStatement

    /**
     * The search for the roots nearest [vector] by the embedding [property] names; null for the only
     * one the fragment declares. The index is asked for [searchK] candidates, or for [topK] when
     * that is null; [query], [threshold] and a view's required relationships then filter them, and
     * at most [topK] come back. [partitionLabel] names the label whose index is searched, in place
     * of the fragment's own.
     */
    fun nearest(
        graphClass: Class<*>, property: String?, query: GraphQuerySpec<*>?, vector: List<Float>,
        topK: Int, threshold: Double?, searchK: Int?, partitionLabel: String?,
    ): ScoredSearchPlan

    /**
     * The search, for each root among [ids] that holds the embedding [property] names (null for the only
     * one the fragment declares), for its nearest among the other [ids]: one row for each such root,
     * `{seed, near}`, `near` up to [topK] of `{id, score}`, best first, none of them the seed, none
     * scoring under [threshold]. A root with no neighbour left still has its row, with `near` empty. A graph engine's
     * row and each of its neighbours have their `pos` beside ([GraphStatement.places]). The
     * score is the one [nearest] gives for the same pair. The [ids] come in the `@NodeId` type's own order
     * (`AmongOrder`), which breaks a tie of two scores; with [AmongNeighbours.AFTER] a root keeps only the ids after it there.
     *
     * Where the store searches through an approximate index, the index is asked for [searchK] for each
     * root and the set is a filter on what it finds, as [nearest]'s filters are; where it measures every
     * node, only the set is measured, and the answer is exact. With no [searchK], every store measures every
     * pair of the set through no index, exactly (drivine4j#868).
     */
    fun nearestAmong(graphClass: Class<*>, property: String?, ids: List<String>, topK: Int, threshold: Double?, searchK: Int?, neighbours: AmongNeighbours = AmongNeighbours.ALL): GraphStatement

    /**
     * How [nearestAmong]'s ids of [graphClass] are told apart: each given or found id's text as the id the store finds a root
     * by, so two texts of one id, `2030-01-01T10:00` and `2030-01-01T10:00:00`, are the same id; null for text that finds no
     * root. A graph engine's statement tells them apart by their places instead ([GraphStatement.places]).
     */
    fun nearestAmongIds(graphClass: Class<*>): (String) -> Any? = { it }

    /**
     * The search for the roots whose indexed text meets [text], by the full-text index that covers
     * [property]; null for the only one the fragment declares. [query] filters what the search finds,
     * and the [topK] best that score [threshold] or more come back.
     */
    fun matching(graphClass: Class<*>, property: String?, query: GraphQuerySpec<*>?, text: String, topK: Int, threshold: Double): ScoredSearchPlan

    // ----- Deleting -----

    /** The delete of the object whose id is bound as [ID_PARAM], if it also meets [where]. */
    fun delete(graphClass: Class<*>, where: String?, cascade: CascadeType): GraphStatement

    /**
     * The reads a cascading [delete] of the same object runs first, one for each recursive
     * relationship it follows, each giving how many nodes lie below that relationship's depth: see
     * [CascadeDepthCheck]. Empty when the cascade follows none.
     */
    fun cascadeDepthChecks(graphClass: Class<*>, where: String?): List<CascadeDepthCheck>

    /** The delete of every [graphClass] root, or of those that meet [where]. Nothing a root is related to is deleted. */
    fun deleteAll(graphClass: Class<*>, where: String? = null): GraphStatement

    /**
     * The delete of the [graphClass] roots that meet the conditions of [query]. A seek is refused: it
     * would be ignored, and the delete would take every match.
     */
    fun deleteAll(graphClass: Class<*>, query: GraphQuerySpec<*>): GraphStatement

    // ----- Saving -----

    /** A whole save as one statement. */
    fun save(request: SaveRequest): SaveStatement

    /**
     * How [fragments] are saved several at a time, unchecked, each under its index: which go together
     * and by what statements is the backend's to say, as it is what its store can write so. See
     * [FragmentBatch]. The caller gives [fragments] in the order to take their locks in (see
     * [org.drivine.manager.inLockOrder]), and the fragments of each class are written in that order,
     * [FragmentBatch.alone] among them. The classes may go in another, so long as the classes alone
     * fix it: a Cypher store writes first the unstamped ones an `UNWIND` cannot write.
     *
     * @param writeFields the only fields to write of a fragment of the class it is asked of, by field
     *   name; null for all of them
     */
    fun saveTogether(fragments: List<IndexedValue<Any>>, nullPolicy: NullPolicy, writeFields: (Class<*>) -> Set<String>? = { null }): FragmentBatch

    /**
     * The statements that write named properties of many [graphClass] nodes, and make none. Each
     * returns a row for every node it found, `index/changed=stamp`, which [org.drivine.query.PatchOutcomes]
     * reads. A row whose node is not there gives nothing back. The nodes are written in the order of
     * [rows], which the caller gives in the order to take their locks in: see [PatchRow.inLockOrder].
     *
     * @param graphClass the fragment the nodes are of
     * @param properties the stored names of the properties written, which every row holds
     * @param clears whether a null in a row clears the property; when false, it leaves it as it is
     */
    fun patchAll(graphClass: Class<*>, properties: List<String>, rows: List<PatchRow>, clears: Boolean): List<QuerySpecification<String>>

    /**
     * The statement that writes properties of the one [graphClass] node whose id is [id], if the node
     * meets [conditions], and makes no node. It returns a row for the node, `0/flag=stamp`, the flag
     * being [org.drivine.query.PatchOutcomes.CHANGED], [org.drivine.query.PatchOutcomes.UNCHANGED] or,
     * where the node does not meet the conditions, [org.drivine.query.PatchOutcomes.UNMET]. No row
     * says no node has the id.
     *
     * The conditions are read under the node's lock, so what they compare is what the last writer
     * committed. A node that changes gets a new first token in its stamp, and one that never had a
     * stamp is given one whatever the patch did to it.
     *
     * @param graphClass the fragment the node is of, or a view whose root it is
     * @param values what to write, by stored property name, in the order to write it: a null removes
     *   the property
     * @param conditions the predicate of the query DSL, which for a view may name a relationship
     */
    fun patch(graphClass: Class<*>, id: Any, values: Map<String, Any?>, conditions: List<WhereCondition>): GraphStatement

    /** Reads the stamp the node of [root] carries, as `''` when it has none; no row when the node is gone. */
    fun foundStamp(root: StampWrite): GraphStatement

    /**
     * Whether [failure] is the store turning a statement away because another writer was changing
     * the same node at that moment: a conflict or a deadlock, which a second attempt can get past.
     * A lost connection is not: the statement may have been applied.
     */
    fun contended(failure: Throwable): Boolean

    // ----- Relationships on their own -----

    /**
     * Joins [from] to [to] with a relationship of [type] that carries [properties]: once under
     * [RelateMode.MERGE], one more each time under [RelateMode.CREATE]. Neither node is made: the
     * statement returns 0, and has written nothing, when either is not there.
     */
    fun relate(from: NodeRef, to: NodeRef, type: String, properties: Map<String, Any?>, mode: RelateMode): GraphStatement

    /** Removes the relationships of [type] from [from] to [to], and returns how many there were. */
    fun unrelate(from: NodeRef, to: NodeRef, type: String): GraphStatement

    /** Removes the relationships of [type] that [from] has in [direction], and returns how many there were. */
    fun unrelateAll(from: NodeRef, type: String, direction: Direction): GraphStatement

    /** The load of the [targetClass] fragments [from] is related to. */
    fun related(from: NodeRef, type: String, direction: Direction, targetClass: Class<*>): GraphStatement

    companion object {
        /** The parameter [load] and [delete] name the object's id by. */
        const val ID_PARAM = "id"
    }
}

/**
 * The fragments of a batch as a backend saves them.
 *
 * @param unstamped the statements that save fragments no stamp is handed back for. Their rows say nothing
 * @param stamped the statements that save fragments whose stamp is handed back. Each returns a row
 *   for every such fragment it saves, `index/found=stamp`: `found` the stamp the node carried before,
 *   empty when it had none. One may also save fragments no stamp is handed back for, and returns no
 *   row for them
 * @param alone the fragments no statement here saves: each is saved by a statement of its own, as
 *   an object saved by itself is
 */
internal class FragmentBatch(
    val unstamped: List<QuerySpecification<*>> = emptyList(),
    val stamped: List<QuerySpecification<String>> = emptyList(),
    val alone: List<IndexedValue<Any>> = emptyList(),
)
