package org.drivine.backend.postgres

import org.drivine.DrivineException
import org.drivine.backend.oracle.OracleGraph
import org.drivine.backend.sql.NeedsEnsuring
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.sql.SQLException
import kotlin.test.assertEquals
import kotlin.test.assertSame
import kotlin.test.assertTrue

class PostgresGraphTest {

    @Test
    fun `the graph names its tables after itself, as Oracle's does`() {
        val graph = PostgresGraph("drivine")
        assertEquals("drivine_node", graph.nodes)
        assertEquals("drivine_edge", graph.edges)
        assertEquals("drivine_schema", graph.catalog)
        val oracle = OracleGraph("drivine")
        assertEquals(listOf(oracle.nodes, oracle.edges, oracle.catalog), listOf(graph.nodes, graph.edges, graph.catalog))
    }

    @Test
    fun `a graph's name is as long as leaves room within Postgres's 63 for what it names`() {
        // A table beside the nodes, `_uq2__` (a kind and the layout) and an 8-digit hash with nothing readable, and its `_t` trigger.
        val longest = "g" + "x".repeat(46)
        assertEquals(longest, PostgresGraph(longest).name)
        val failure = assertThrows<IllegalArgumentException> { PostgresGraph(longest + "x") }
        assertTrue("Postgres" in failure.message.orEmpty() && "47" in failure.message.orEmpty(), failure.message)
        assertThrows<IllegalArgumentException> { PostgresGraph("1graph") }
        assertThrows<IllegalArgumentException> { PostgresGraph("my-graph") }
    }

    @Test
    fun `an object's name fits within 63 with what is made beside it`() {
        val graph = PostgresGraph("g" + "x".repeat(46))
        val labels = listOf("A".repeat(60), "embedding".repeat(5))
        // A table beside the nodes has a trigger and an index named after it; an index on the nodes stands alone.
        for (side in listOf(graph.vectors(labels[0], labels[1]), graph.texts(labels[0], labels))) {
            assertTrue(side.length + "_t".length <= 63, "$side is ${side.length} long")
        }
        assertTrue(graph.objectName("uq", labels).length <= 63)
    }

    @Test
    fun `an object a store of either kind makes for the same parts has the same name, where the name fits`() {
        assertEquals(OracleGraph("drivine").vectors("Doc", "embedding"), PostgresGraph("drivine").vectors("Doc", "embedding"))
    }

    @Test
    fun `the store is made by one block that takes a lock, and is marked with its version last`() {
        val ensuring = PostgresGraph("g").ensuring
        assertTrue(ensuring.startsWith("DO \$ensure\$"), ensuring)
        assertTrue("pg_advisory_xact_lock(hashtext('drivine:g'))" in ensuring, ensuring)
        // Looked for again once the lock is had: a session that waited for another making it makes nothing.
        val look = "IF obj_description(to_regclass('g_node'), 'pg_class') IS DISTINCT FROM '${PostgresGraph.VERSION}' THEN"
        assertTrue(ensuring.indexOf(look, ensuring.indexOf("pg_advisory_xact_lock")) > 0, ensuring)
        assertTrue(ensuring.indexOf(look) < ensuring.indexOf("pg_advisory_xact_lock"), ensuring)
        assertTrue("USING GIN (labels jsonb_path_ops)" in ensuring, ensuring)
        assertTrue(ensuring.indexOf("COMMENT ON TABLE g_node IS '${PostgresGraph.VERSION}'") > ensuring.indexOf("CREATE INDEX IF NOT EXISTS g_node_labels"), ensuring)
    }

    @Test
    fun `a user who may not make the store is told the graph needs ensuring by a user with DDL rights, and another failure is left as it is`() {
        val denied = SQLException("ERROR: must be owner of table g_node", "42501")
        // The driver's error may be under another, as a block's is.
        val failure = assertThrows<DrivineException> { PostgresGraph("g").ensure { throw RuntimeException(denied) } }
        assertEquals(
            "The graph 'g' needs ensuring by a user with DDL rights: this user may not bring its tables and functions to the " +
                "store layout ${PostgresGraph.VERSION}, among them g_to_float, which toFloat() of a text calls - see " +
                NeedsEnsuring.PAGE,
            failure.message,
        )
        assertSame(denied, failure.cause?.cause)

        val other = SQLException("ERROR: relation \"g_node\" already exists", "42P07")
        assertSame(other, assertThrows<SQLException> { PostgresGraph("g").ensure { throw other } })
    }
}
