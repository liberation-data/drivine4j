package org.drivine.query

import org.drivine.annotation.Direction
import org.drivine.annotation.GraphProperty
import org.drivine.annotation.GraphRelationship
import org.drivine.annotation.GraphView
import org.drivine.annotation.NodeFragment
import org.drivine.annotation.NodeId
import org.drivine.annotation.NodeStamp
import org.drivine.annotation.RelationshipFragment
import org.drivine.annotation.Root
import org.drivine.manager.CascadeType
import org.drivine.manager.NullPolicy
import org.drivine.manager.RemovedTargets
import org.drivine.mapper.Neo4jObjectMapper
import org.drivine.model.FragmentModel
import org.drivine.session.SessionManager
import org.junit.jupiter.api.Test
import sample.graphproperty.DollarScoredNode
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** A stamped node with a dollar-named id and property, which a checked save compares as it was loaded. */
@NodeFragment(labels = ["DollarStamped"])
data class DollarStampedNode(
    @NodeId @GraphProperty("\$key") val key: String,
    @GraphProperty("\$score") val score: Long? = null,
    @NodeStamp val stamp: String? = null,
)

/** A view whose root and targets are found by an id stored under a name that begins with `$`. */
@GraphView
data class DollarScoredLinks(
    @Root val root: DollarScoredNode,
    @GraphRelationship(type = "NEXT", direction = Direction.OUTGOING)
    val next: List<DollarScoredNode> = emptyList(),
)

/** A relationship whose property is named by a field whose name begins with `$`, to a fragment and to a view. */
@RelationshipFragment
data class DollarWeighted(val `$weight`: Long?, val target: DollarScoredNode)

@RelationshipFragment
data class DollarWeightedView(val `$weight`: Long?, val target: DollarScoredLinks)

@GraphView
data class DollarWeightedLinks(
    @Root val root: DollarScoredNode,
    @GraphRelationship(type = "WEIGHS", direction = Direction.OUTGOING)
    val weighed: List<DollarWeighted> = emptyList(),
    @GraphRelationship(type = "WEIGHS_VIEW", direction = Direction.OUTGOING)
    val weighedViews: List<DollarWeightedView> = emptyList(),
)

/**
 * The graph engines' save statements write a property or id whose name is no plain identifier, such as one that
 * begins with `$`, quoted, as one identifier (#951): bare, Neo4j refuses `$` and Memgraph reads it as a parameter.
 */
class DollarNamedSaveStatementsTest {

    private val mapper = Neo4jObjectMapper.instance

    private fun node(key: String, score: Long? = 1) = DollarScoredNode(key, "/p", score)

    private fun assertNoBareDollarName(statement: String) {
        assertFalse(Regex("""[.{]\s*\$(key|score|weight)\b""").containsMatchIn(statement), statement)
    }

    @Test
    fun `a fragment's merge keys on, sets, clears and compares a dollar-named property quoted`() {
        val builder = FragmentMergeBuilder(FragmentModel.from(DollarScoredNode::class.java), mapper)
        val set = builder.buildMergeStatement(node("a", 3), dirtyFields = null).statement
        assertTrue("MERGE (n:DollarScored {`\$key`: \$key})" in set, set)
        assertTrue("n.`\$score` = \$score" in set, set)
        assertNoBareDollarName(set)

        val cleared = builder.buildMergeStatement(node("a", null), dirtyFields = null, nullPolicy = NullPolicy.CLEAR).statement
        assertTrue("n.`\$score` = \$score" in cleared, cleared)
        assertNoBareDollarName(cleared)

        val checked = FragmentMergeBuilder(FragmentModel.from(DollarStampedNode::class.java), mapper, stamping = Stamping(checked = true))
        val loaded = DollarStampedNode("a", 3, "0000000000000000:0000000000000000")
        val asLoaded = checked.buildMergeStatement(loaded, dirtyFields = null, asLoaded = mapOf("key" to "a", "score" to 2L)).statement
        assertTrue("n.`\$score` IS NOT NULL AND NOT coalesce(n.`\$score` <>" in asLoaded, asLoaded)
        assertNoBareDollarName(asLoaded)
    }

    @Test
    fun `a whole save merges, and removes the targets of, nodes found by a dollar-named id quoted`() {
        val builder = SaveStatementBuilder(mapper, null, null)
        val view = DollarScoredLinks(node("a"), next = listOf(node("b"), node("c")))
        val statement = builder.build(SaveRequest(view, checked = true, NullPolicy.IGNORE, replaced = { RemovedTargets.DELETE_UNREFERENCED })).statement
        assertTrue("{`\$key`: row.id}" in statement, statement)
        assertTrue("target.`\$key` IN" in statement, statement)
        assertNoBareDollarName(statement)
    }

    @Test
    fun `a whole save sets and compares a relationship's dollar-named property quoted, bound by a parameter it can name`() {
        val builder = SaveStatementBuilder(mapper, null, null)
        val view = DollarWeightedLinks(
            node("a"),
            weighed = listOf(DollarWeighted(4, node("b"))),
            weighedViews = listOf(DollarWeightedView(5, DollarScoredLinks(node("c")))),
        )
        val statement = builder.build(SaveRequest(view, checked = true, NullPolicy.CLEAR)).statement
        assertTrue("row.rel.`\$weight`" in statement, "a fragment target's relationship: $statement")
        assertTrue("r += {`\$weight`: " in statement, "a view target's relationship: $statement")
        assertNoBareDollarName(statement)
        assertFalse(Regex("""\${'$'}p\d+_rel_\$""").containsMatchIn(statement), statement)
    }

    @Test
    fun `a view's relationship statements match the root and its targets by a dollar-named id quoted`() {
        val sessions = SessionManager(mapper)
        val before = DollarScoredLinks(node("a"), next = listOf(node("b"), node("c")))
        sessions.snapshot(before, FragmentModel.from(DollarScoredNode::class.java), "root")
        val after = DollarScoredLinks(node("a"), next = listOf(node("b"), node("d")))

        listOf(CascadeType.NONE, CascadeType.DELETE_ALL, CascadeType.DELETE_ORPHAN).forEach { cascade ->
            val statements = GraphObjectMergeBuilder.forClass(DollarScoredLinks::class.java, mapper, sessions)
                .buildMergeStatements(after, cascade, NullPolicy.IGNORE).map { it.statement }
            assertTrue(statements.any { "MATCH (target:DollarScored {`\$key`: \$targetId})" in it }, "$cascade: $statements")
            statements.forEach(::assertNoBareDollarName)
        }
    }
}
