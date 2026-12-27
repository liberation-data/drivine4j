package org.drivine.backend.sqlite

import org.drivine.manager.AmongNeighbours
import org.drivine.backend.sql.storedProperty
import com.fasterxml.jackson.databind.ObjectMapper
import org.drivine.annotation.Direction
import org.drivine.backend.GraphStatement
import org.drivine.backend.sql.NodeIds
import org.drivine.backend.sql.SqlBackend
import org.drivine.cypher.store.ValueLayout
import org.drivine.backend.sql.under
import org.drivine.cypher.api.FullTextSearch
import org.drivine.cypher.api.GraphOptions
import org.drivine.cypher.api.SearchStore
import org.drivine.cypher.api.VectorIndex
import org.drivine.backend.sql.SqlGraph
import org.drivine.schema.SchemaItemKind
import org.drivine.manager.PersistenceManager
import org.drivine.manager.onOneConnection
import org.drivine.query.QuerySpecification
import org.drivine.query.sqlStatement
import org.drivine.query.FullTextIndexResolver
import org.drivine.query.ScoredSearchPlan
import org.drivine.query.StampWrite
import org.drivine.query.VectorIndexResolver
import org.drivine.query.dsl.CollectionSortSpec
import org.drivine.query.dsl.GraphQuerySpec
import java.sql.SQLException

/**
 * The backend of SQLite. A graph is the two tables Oracle and Postgres keep (see [SqliteGraph]), read
 * with joins over them (see [SqliteSelect]) and written by the plan of steps the other stores carry
 * out, which a function Drivine registers on each connection carries out here (see
 * [SqliteWriteFunction]).
 *
 * A vector search measures every node it may find, through its index's side table of packed embeddings where the index is
 * made, and a full-text search reads its index's FTS5 table where the index is made, each caught up first in the search's
 * own snapshot (see [SqliteIndexedSearch]). Everything an
 * object manager asks of a store is here.
 */
internal class SqliteBackend(private val persistenceManager: PersistenceManager, objectMapper: ObjectMapper) : SqlBackend<SqliteSelect>(objectMapper) {

    /** The graph the manager names, made with the backend where it is not there yet. */
    private val graph = SqliteGraph.ensured(persistenceManager)

    /** How a plan of steps is carried out: by the write function of the connection. */
    override val blocks = SqliteWriteBlocks(graph)

    /** A transaction here begins `IMMEDIATE`, taking the write lock, and waits out another writer on the busy timeout: see [SqliteDataSource]. */
    override val writesTakeTheLock = true

    /** A partial index over the nodes of a label is the planner's to choose, so [indexed] changes nothing here. */
    override fun select(graphClass: Class<*>, collectionSorts: List<CollectionSortSpec>, depthOverrides: Map<String, Int>, indexed: Boolean): SqliteSelect =
        SqliteSelect(graph, graphClass, collectionSorts, depthOverrides)


    // ----- Searching -----

    /**
     * What the search measures is the nearest searchK, every node of the root's labels being measured, and of what is left of
     * them topK come back, as the shared module plans it. Where the catalog's record of the index names its side table of
     * packed embeddings (liberation-data/drivine-cypher-spec#834), the search reads it, catching it up first in the search's
     * own snapshot, as a full-text search catches up its FTS5 table; where it can't catch it up, the same statement runs as it
     * is, measuring each node queued since by its JSON (see [SqliteIndexedSearch]).
     */
    override fun nearest(
        graphClass: Class<*>, property: String?, query: GraphQuerySpec<*>?, vector: List<Float>,
        topK: Int, threshold: Double?, searchK: Int?, partitionLabel: String?,
    ): ScoredSearchPlan {
        val select = select(graphClass)
        val index = VectorIndexResolver.resolve(select.rootFragment, property, "_", "_", partitionLabel = partitionLabel)
        val planned = select.nearestTo(index.property, index.similarity, partitionLabel, vector, topK, searchK, vectorIndex(index.label, index.property))
        val statement = select.scored(planned.sql!!, listOfNotNull(query?.let { select.predicate(it.conditions) }), threshold, topK.takeIf { searchK != null })
        val plan = ScoredSearchPlan(statement.statement, statement.bindings, topK, searchK ?: topK, statement.language)
        val behind = planned.behind ?: return plan
        // The statement is right without the catch-up, so where the catch-up can't write it runs as it is.
        val search = SqliteIndexedSearch(behind, planned.catchUp, plan.spec(), plan.spec(), ::cannotWrite)
        return plan.copy(run = { persistenceManager.onOneConnection(plan.spec(), search::rows) ?: persistenceManager.query(plan.spec()) })
    }

    /**
     * What the catalog records of the vector index on [label]'s [property]: the size of embeddings it was made for, and its
     * side table, the record's `object_name`, where the table and its queue are there. A record an earlier version made, of
     * form 2, the record alone, names none, nor does one whose table was dropped by hand: the search then measures each node's
     * JSON. Nothing where no index is recorded.
     */
    private fun vectorIndex(label: String, property: String): VectorIndex = persistenceManager.query(
        QuerySpecification
            .withStatement(
                sqlStatement(
                    "${SqliteSql.JSON_ROWS}\nSELECT json_object('dimensions', CAST(c.details ->> '$.dimensions' AS INTEGER), 'table', CASE WHEN c.object_name IS NOT NULL " +
                        "AND (SELECT COUNT(*) FROM sqlite_master m WHERE m.type = 'table' AND m.name IN (c.object_name, c.object_name || '_q')) = 2 " +
                        "THEN c.object_name END) AS result FROM ${graph.catalog} c WHERE c.kind = \$kind AND c.label = \$label AND c.properties = \$properties",
                ),
            )
            .bind(mapOf("kind" to SchemaItemKind.VECTOR_INDEX.name, "label" to label, "properties" to SqlGraph.json(listOf(property))))
            .transform(Map::class.java),
    ).firstOrNull()?.let { VectorIndex(dimensions = (it["dimensions"] as Number?)?.toInt(), table = it["table"] as String?) } ?: VectorIndex()

    /** Each root measures the others, as there is no index to ask: exact, and [searchK] has nothing to widen. */
    override fun nearestAmong(graphClass: Class<*>, property: String?, ids: List<String>, topK: Int, threshold: Double?, searchK: Int?, neighbours: AmongNeighbours): GraphStatement {
        val select = select(graphClass)
        val index = VectorIndexResolver.resolve(select.rootFragment, property, "_", "_")
        return select.nearestAmong(index, idsJson(select, ids), topK, threshold, searchK, neighbours)
    }

    /**
     * Through the FTS5 table of the full-text index on the root's label, where the shared module's lookup of the catalog finds
     * one: the search catches the table up and reads it in one snapshot, and where it can't catch it up, runs the same search
     * without it, which reads every node of the label (see [SqliteIndexedSearch]). Without one, that search alone.
     */
    override fun matching(graphClass: Class<*>, property: String?, query: GraphQuerySpec<*>?, text: String, topK: Int, threshold: Double): ScoredSearchPlan {
        val index = FullTextIndexResolver.resolve(select(graphClass).rootFragment, property, "_", "_")
        val unindexed = matching(graphClass, index.properties, query, text, topK, threshold, fts5 = null).first
        val fts5 = fullTextTable(index.label, index.properties) ?: return unindexed
        val (indexed, matched) = matching(graphClass, index.properties, query, text, topK, threshold, fts5)
        // A query the table can't answer, as one of a word FTS5 holds cut, reads no part of it, and needs no catch-up.
        val behind = matched.behind ?: return indexed
        val search = SqliteIndexedSearch(behind, matched.catchUp, indexed.spec(), unindexed.spec(), ::cannotWrite)
        return indexed.copy(run = { persistenceManager.onOneConnection(indexed.spec(), search::rows) ?: persistenceManager.query(unindexed.spec()) })
    }

    /** The search of [text] over [properties], through the FTS5 table [fts5] or with none, and what its candidates read. */
    private fun matching(
        graphClass: Class<*>, properties: List<String>, query: GraphQuerySpec<*>?, text: String, topK: Int, threshold: Double, fts5: String?,
    ): Pair<ScoredSearchPlan, SqliteSelect.Matching> {
        val select = select(graphClass)
        val matched = select.matching(properties, text, fts5)
        val statement = select.scored(matched.candidates, listOfNotNull(query?.let { select.predicate(it.conditions) }), threshold, topK)
        return ScoredSearchPlan(statement.statement, statement.bindings, language = statement.language) to matched
    }

    /**
     * The FTS5 table of the full-text index on [label]'s [properties], as the shared module's lookup of the catalog finds it,
     * with its vocabulary and its queue there; null where the index is not made.
     */
    private fun fullTextTable(label: String, properties: List<String>): String? {
        val lookup = requireNotNull(FullTextSearch.lookup(SearchStore.SQLITE, GraphOptions(graph.name), label, properties))
        return persistenceManager.query(QuerySpecification.withStatement(sqlStatement(lookup.sql)).bind(lookup.parameters).transform(String::class.java)).firstOrNull()
    }

    /**
     * Whether [failure], of a full-text index's catch-up, is a failure to write, after which the search runs without the
     * index: the connection can't write (`SQLITE_READONLY`), or the file or a table is locked, or the search's snapshot is no
     * longer the latest ([contended]: `SQLITE_BUSY`, `SQLITE_BUSY_SNAPSHOT` among it, and `SQLITE_LOCKED`).
     */
    internal fun cannotWrite(failure: Throwable): Boolean = refusesWrite(failure)

    // ----- Writing -----

    /**
     * A stamp that is null says the node is there and has none; no row, that the node is gone. The node is found by its
     * id's JSON, as it holds it ([NodeIds]), which a range index or a uniqueness constraint answers.
     */
    override fun foundStamp(root: StampWrite): GraphStatement = GraphStatement.sql(
        "SELECT n.stamp FROM ${graph.nodes} n WHERE " +
            listOfNotNull(SqliteSql.hasId("n", ValueLayout.escape(root.idProperty), "\$id"), SqliteSql.hasLabels("n", root.labelNames)).joinToString(" AND "),
        mapOf("id" to ids.rootJson(root)),
    )

    /**
     * The file was locked by another connection for longer than the connection waits (`SQLITE_BUSY`), or
     * a table by another statement (`SQLITE_LOCKED`); or a statement outside a transaction read before
     * another connection wrote, and may not write over it. Either is told by the driver's result code,
     * or by the message SQLite gives, which is all that is left of it where the write function was
     * turned away: an error in a function reaches the statement as its message.
     */
    override fun contended(failure: Throwable): Boolean = locked(failure)

    // ----- Deleting -----

    /**
     * Deletes the roots [predicates] select, whether or not they have the relationships the view
     * requires, as the Cypher delete does, and counts them. SQLite has no delete that a query reads, so
     * the roots are selected first and deleted by the function [SqliteDeleteFunction] registers.
     */
    override fun deleting(select: SqliteSelect, predicates: List<String>): GraphStatement =
        GraphStatement.sql(deleted(select.roots(predicates)), select.bindings())

    /**
     * Deletes the roots [predicates] select, and of the nodes [cascaded] reaches from them either every
     * one, or with [orphansOnly] those not kept, in one statement, and counts them. A node is kept when a
     * node outside the cascade is related to it, or when it is one step of a relationship the cascade
     * follows below a kept one: a kept message keeps its attachments, and its session is still deleted.
     * What is kept is read before anything is deleted, so a node's relationships to the others the
     * cascade takes do not keep it.
     */
    override fun cascading(select: SqliteSelect, predicates: List<String>, cascaded: String, orphansOnly: Boolean): GraphStatement {
        val roots = "cascade_roots AS (\n    ${select.roots(predicates).under()})"
        val everything = "cascade_all AS (\n    SELECT nid FROM cascade_roots\n    UNION\n    ${cascaded.under()})"
        val text = if (orphansOnly) {
            // The far end of the edge e from the kept node k.
            val far = "CASE WHEN e.src = k.nid THEN e.dst ELSE e.src END"
            val holds = select.cascadeSteps().joinToString("\n       OR ") { step ->
                val type = SqliteSql.literal(step.type)
                when (step.direction) {
                    Direction.OUTGOING -> "(e.type = $type AND e.src = k.nid)"
                    Direction.INCOMING -> "(e.type = $type AND e.dst = k.nid)"
                    Direction.UNDIRECTED -> "(e.type = $type AND (e.src = k.nid OR e.dst = k.nid))"
                }
            }
            listOf(
                "WITH RECURSIVE $roots,",
                "$everything,",
                "cascade_targets AS (SELECT nid FROM cascade_all WHERE nid NOT IN (SELECT nid FROM cascade_roots)),",
                "cascade_kept (nid) AS (",
                "    SELECT c.nid FROM cascade_targets c",
                "    WHERE EXISTS (",
                "        SELECT 1 FROM ${graph.edges} e",
                "        WHERE (e.src = c.nid AND e.dst NOT IN (SELECT nid FROM cascade_all))",
                "           OR (e.dst = c.nid AND e.src NOT IN (SELECT nid FROM cascade_all)))",
                "    UNION",
                "    SELECT $far",
                "    FROM cascade_kept k JOIN ${graph.edges} e ON ${holds.under()}",
                "    WHERE $far IN (SELECT nid FROM cascade_targets)",
                ")",
                deleted(
                    "SELECT nid FROM cascade_roots\n" +
                        "UNION\n" +
                        "SELECT nid FROM cascade_targets WHERE nid NOT IN (SELECT nid FROM cascade_kept)",
                ),
            )
        } else {
            listOf("WITH $roots,", "$everything", deleted("SELECT nid FROM cascade_all"))
        }.joinToString("\n")
        return GraphStatement.sql(text, select.bindings())
    }

    /** The statement that deletes the nodes whose ids [nids] selects, and counts them. */
    private fun deleted(nids: String): String =
        "SELECT ${SqliteFunctions.DELETE}(${SqliteSql.literal(graph.name)}, (SELECT json_group_array(nid) FROM (\n    ${nids.under()})))"

    internal companion object {
        /** SQLite's result codes for a locked file and a locked table. */
        private const val SQLITE_BUSY = 5
        private const val SQLITE_LOCKED = 6

        /** SQLite's result code for a write to a database the connection can't write. */
        private const val SQLITE_READONLY = 8

        /** What SQLite says of a write it can't make, in a message that has lost its code. */
        private val READ_ONLY = listOf("[SQLITE_READONLY", "attempt to write a readonly database")

        /** What SQLite says of a lock, in a message that has lost its code. */
        private val CONTENTION = listOf("[SQLITE_BUSY", "[SQLITE_LOCKED", "database is locked", "database table is locked")

        /** SQLite's result code of [failure], without its extended part; null where it has none. */
        private fun code(failure: SQLException): Int? = (failure as? org.sqlite.SQLiteException)?.resultCode?.code?.and(0xff)

        /** Whether [failure] itself is a lock of the file or a table: see [contended]. */
        fun locked(failure: Throwable): Boolean {
            if (failure !is SQLException) return false
            val code = code(failure)
            return code == SQLITE_BUSY || code == SQLITE_LOCKED || CONTENTION.any { it in failure.message.orEmpty() }
        }

        /**
         * Whether [failure] itself is a write SQLite won't make now: the file or a table is locked ([locked]), or the
         * connection can't write it (`SQLITE_READONLY`). See [cannotWrite], and SqliteGraph's indexes that open a store.
         */
        fun refusesWrite(failure: Throwable): Boolean {
            if (locked(failure)) return true
            if (failure !is SQLException) return false
            return code(failure) == SQLITE_READONLY || READ_ONLY.any { it in failure.message.orEmpty() }
        }
    }
}
