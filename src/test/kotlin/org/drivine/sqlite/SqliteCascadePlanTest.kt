package org.drivine.sqlite

import org.drivine.manager.CascadeType
import org.drivine.manager.StatelessGraphObjectManager
import org.drivine.backend.GraphBackend
import org.drivine.backend.GraphStatement
import org.drivine.backend.sqlite.SqliteBackend
import org.drivine.mapper.Neo4jObjectMapper
import org.drivine.mapper.SubtypeRegistry
import org.drivine.query.QuerySpecification
import org.drivine.query.sqlStatement
import org.drivine.schema.RangeIndexSpec
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import sample.conditiondepth.CdPeerView
import sample.mapped.view.DeletableSessionTree
import sample.mapped.view.DeletableSessionTreeDeep
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * A cascading delete on SQLite reads the nodes its walk reaches, not the store (drivine4j#1039). With no statistics,
 * as on any store Drivine makes, SQLite guessed a walk's rows many and drove its join from the node table, or from
 * every relationship of the step's type through an automatic index, so the delete and its depth check read every
 * node however small the tree: 9.2 ms at 300 documents, 34.4 ms at 3,000. The walk's joins are written as
 * `CROSS JOIN`, which SQLite keeps in the order written: each step a search of the relationship table's index on the
 * node it reached, each node a lookup of its `nid`.
 */
class SqliteCascadePlanTest {

    private val backend = SqliteBackend(pm, Neo4jObjectMapper.instance)

    /**
     * What SQLite's plan for [statement] reads, a line for each table or rows it reads, each led by the table it reads:
     * `node: SCAN c1`, `edge: SEARCH e …`, or `rows: …` for any other rows.
     */
    private fun plan(statement: GraphStatement, id: String = "t0-s0"): List<String> {
        val spec = statement.spec(mapOf(GraphBackend.ID_PARAM to id))
        // A table read by no name of its own, as in a derived table, is named as it is.
        val tables = Regex("""\b${GRAPH}_(node|edge) (\w+)""").findAll(statement.statement).associate { it.groupValues[2] to it.groupValues[1] } +
            mapOf("${GRAPH}_node" to "node", "${GRAPH}_edge" to "edge")
        return pm.query(QuerySpecification.withStatement(sqlStatement("EXPLAIN QUERY PLAN ${statement.statement}")).bind(spec.parameters))
            .map { row -> (row as List<*>).last() as String }
            .filter { it.startsWith("SCAN ") || it.startsWith("SEARCH ") }
            .map { line -> "${tables[line.split(" ")[1]] ?: "rows"}: $line" }
    }

    /** That [plan] scans neither the node table nor the relationship table, nor reads either through an automatic index. */
    private fun assertReadsOnlyWhatItReaches(what: String, plan: List<String>) {
        val shown = "$what:\n${plan.joinToString("\n")}"
        assertTrue(plan.any { it.startsWith("edge: SEARCH ") }, "reads no relationship, $shown")
        assertTrue(plan.none { it.startsWith("node: SCAN ") || it.startsWith("edge: SCAN ") }, "scans a table, $shown")
        assertTrue(plan.none { "AUTOMATIC" in it }, "reads through an automatic index, $shown")
    }

    @Test
    fun `a cascading delete reads the tree it deletes, not the store`() {
        for (view in listOf(DeletableSessionTree::class.java, DeletableSessionTreeDeep::class.java)) {
            for (cascade in listOf(CascadeType.DELETE_ALL, CascadeType.DELETE_ORPHAN)) {
                assertReadsOnlyWhatItReaches("${view.simpleName} $cascade", plan(backend.delete(view, null, cascade)))
            }
        }
    }

    @Test
    fun `the depth check before a cascading delete reads the tree, not the store`() {
        for (view in listOf(DeletableSessionTree::class.java, DeletableSessionTreeDeep::class.java)) {
            val checks = backend.cascadeDepthChecks(view, null)
            assertTrue(checks.isNotEmpty(), "${view.simpleName} has a recursive field to check")
            checks.forEach { assertReadsOnlyWhatItReaches("${view.simpleName}.${it.field}", plan(it.statement)) }
        }
    }

    @Test
    fun `a walk either way reads the relationships of the nodes it reaches, not every relationship`() {
        // A step either way reads the edge table from both ends; read as one derived table, each step read it whole.
        assertReadsOnlyWhatItReaches("CdPeerView", plan(backend.load(CdPeerView::class.java), "p5"))
        // A ring: two peers each way, and none back over the relationship it came by.
        val peers = StatelessGraphObjectManager(pm, Neo4jObjectMapper.instance, SubtypeRegistry()).load("p5", CdPeerView::class.java)?.peers
        assertEquals(listOf("p3", "p4", "p6", "p7"), peers?.map { it.id }?.sorted())
    }

    companion object {
        private const val GRAPH = "cascadeplan"

        /** The trees of the store, each a session with two levels of parts below it and a message at each level. */
        private const val TREES = 300

        private val pm by lazy { SqliteTestDatabase.graphManager(GRAPH, SubtypeRegistry()) }

        @JvmStatic
        @BeforeAll
        fun seed() {
            SqliteTestDatabase.drop(GRAPH)
            org.drivine.backend.sqlite.SqliteGraph(GRAPH).ensure(pm)
            // Every index the reads filter by, as rag-graph#99's store had: the root is found by its id.
            pm.indexes.ensure(RangeIndexSpec("Session", "id"))
            pm.indexes.ensure(RangeIndexSpec("Message", "id"))
            pm.indexes.ensure(RangeIndexSpec("CdPeer", "id"))
            val fixtures = SqliteTestDatabase.fixtures(pm)
            fixtures.execute(
                QuerySpecification.withStatement(
                    """
                    UNWIND range(0, ${TREES - 1}) AS t
                    CREATE (s0:Session {id: 't' + t + '-s0'}), (s1:Session {id: 't' + t + '-s1'}), (s2:Session {id: 't' + t + '-s2'})
                    CREATE (s1)-[:PART_OF]->(s0), (s2)-[:PART_OF]->(s1)
                    CREATE (s0)-[:HAS_MESSAGE]->(:Message {id: 't' + t + '-m0'}), (s1)-[:HAS_MESSAGE]->(:Message {id: 't' + t + '-m1'}),
                           (s2)-[:HAS_MESSAGE]->(:Message {id: 't' + t + '-m2'})
                    """.trimIndent(),
                ),
            )
            // A ring of peers, each linked to the next.
            fixtures.execute(QuerySpecification.withStatement("UNWIND range(0, ${TREES - 1}) AS i CREATE (:CdPeer {id: 'p' + i})"))
            fixtures.execute(
                QuerySpecification.withStatement(
                    "MATCH (a:CdPeer), (b:CdPeer) WHERE b.id = 'p' + ((toInteger(substring(a.id, 1)) + 1) % $TREES) CREATE (a)-[:LINK]->(b)",
                ),
            )
        }
    }
}
