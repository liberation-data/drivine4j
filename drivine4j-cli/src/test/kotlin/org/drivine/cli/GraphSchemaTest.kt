package org.drivine.cli

import org.drivine.schema.FalkorDbSchemaGrammar
import org.drivine.schema.MemgraphSchemaGrammar
import org.drivine.schema.RangeIndexSpec
import org.drivine.schema.SchemaItemInfo
import org.drivine.schema.SchemaItemKind
import org.drivine.schema.SchemaStatement
import org.drivine.schema.UniquenessConstraintSpec
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * Which of Neo4j's schema commands the CLI translates for Memgraph and FalkorDB, and what each store is sent for them
 * (#928), short of a store: the statements are those of Drivine's schema API, which [GraphSchema] runs. The cases in
 * cli.yaml run them on each store.
 */
class GraphSchemaTest {

    private val label = "L"

    @Test
    fun `an export's range index, a plain index and Neo4j 4's form read as an index, under the name given or the schema API's`() {
        val index = RangeIndexSpec(label, listOf("p"))
        assertEquals(GraphSchemaCommand.Create(index, "L_p_range", false), GraphSchemaCommand.of("CREATE RANGE INDEX FOR (n:L) ON (n.p)"))
        assertEquals(GraphSchemaCommand.Create(index, "l_p", true), GraphSchemaCommand.of("CREATE INDEX l_p IF NOT EXISTS FOR (n:L) ON (n.p)"))
        assertEquals(GraphSchemaCommand.Create(index, "L_p_range", false), GraphSchemaCommand.of("CREATE INDEX ON :L(p)"))
        assertEquals(
            GraphSchemaCommand.Create(RangeIndexSpec(label, listOf("a", "b")), "L_a_b_range", false),
            GraphSchemaCommand.of("CREATE INDEX FOR (n:L) ON (n.a, n.b)"),
        )
    }

    @Test
    fun `an export's uniqueness constraints, APOC's import constraint and a composite one read as a constraint`() {
        assertEquals(
            GraphSchemaCommand.Create(UniquenessConstraintSpec(label, "p"), "l_p", false),
            GraphSchemaCommand.of("CREATE CONSTRAINT l_p FOR (node:L) REQUIRE (node.p) IS UNIQUE"),
        )
        assertEquals(
            GraphSchemaCommand.Create(GraphSchemaCommand.IMPORT, GraphSchemaCommand.IMPORT_NAME, false),
            GraphSchemaCommand.of("CREATE CONSTRAINT UNIQUE_IMPORT_NAME FOR (node:`UNIQUE IMPORT LABEL`) REQUIRE (node.`UNIQUE IMPORT ID`) IS UNIQUE;"),
        )
        assertEquals(
            GraphSchemaCommand.Create(UniquenessConstraintSpec(label, listOf("a", "b")), "L_a_b_unique", true),
            GraphSchemaCommand.of("CREATE CONSTRAINT IF NOT EXISTS FOR (n:L) REQUIRE (n.a, n.b) IS UNIQUE"),
        )
        assertEquals(
            GraphSchemaCommand.Create(UniquenessConstraintSpec(label, "p"), "L_p_unique", false),
            GraphSchemaCommand.of("CREATE CONSTRAINT ON (n:L) ASSERT n.p IS UNIQUE"),
        )
    }

    @Test
    fun `a drop by name, APOC's among them, and db awaitIndexes are translated`() {
        assertEquals(GraphSchemaCommand.Drop(true, GraphSchemaCommand.IMPORT_NAME, false), GraphSchemaCommand.of("DROP CONSTRAINT UNIQUE_IMPORT_NAME;"))
        assertEquals(GraphSchemaCommand.Drop(false, "l_p", true), GraphSchemaCommand.of("DROP INDEX l_p IF EXISTS"))
        assertEquals(GraphSchemaCommand.Await, GraphSchemaCommand.of("CALL db.awaitIndexes(300)"))
        assertEquals(GraphSchemaCommand.Await, GraphSchemaCommand.of("CALL db.awaitIndex('l_p')"))
    }

    @Test
    fun `anything else is sent as it is`() {
        listOf(
            "CREATE FULLTEXT INDEX doc_text FOR (d:Doc) ON EACH [d.text]",
            "CREATE VECTOR INDEX v FOR (d:Doc) ON (d.e) OPTIONS {indexConfig: {`vector.dimensions`: 3}}",
            "CREATE CONSTRAINT FOR (n:L) REQUIRE n.p IS NOT NULL",
            "CREATE CONSTRAINT FOR (n:L) REQUIRE n.p IS NODE KEY",
            "CREATE INDEX FOR ()-[r:R]-() ON (r.p)",
            // Neo4j 4's and Memgraph's drop by label and properties, which Memgraph runs itself.
            "DROP INDEX ON :L(p)",
            "DROP CONSTRAINT ON (n:L) ASSERT n.p IS UNIQUE",
            // Drivine's own nodes' constraint.
            "CREATE CONSTRAINT FOR (n:_DrivineSchema) REQUIRE n.scope IS UNIQUE",
            "MATCH (n) RETURN n",
            "CREATE (index:L)",
        ).forEach { assertNull(GraphSchemaCommand.of(it), it) }
    }

    @Test
    fun `Memgraph is sent its own forms`() {
        val memgraph = MemgraphSchemaGrammar()
        assertEquals(listOf(SchemaStatement.Cypher("CREATE INDEX ON :L(p)")), memgraph.createIndex(RangeIndexSpec(label, listOf("p"))))
        assertEquals(listOf(SchemaStatement.Cypher("DROP INDEX ON :L(p)")), memgraph.dropIndex(info(SchemaItemKind.RANGE_INDEX, "p")))
        assertEquals(
            listOf(SchemaStatement.Cypher("CREATE CONSTRAINT ON (n:L) ASSERT n.p IS UNIQUE")),
            memgraph.createConstraint(UniquenessConstraintSpec(label, "p")),
        )
        assertEquals(
            listOf(SchemaStatement.Cypher("CREATE CONSTRAINT ON (n:L) ASSERT n.a, n.b IS UNIQUE")),
            memgraph.createConstraint(UniquenessConstraintSpec(label, listOf("a", "b"))),
        )
        assertEquals(
            listOf(SchemaStatement.Cypher("CREATE CONSTRAINT ON (n:`UNIQUE IMPORT LABEL`) ASSERT n.`UNIQUE IMPORT ID` IS UNIQUE")),
            memgraph.createConstraint(GraphSchemaCommand.IMPORT),
        )
        assertEquals(
            listOf(SchemaStatement.Cypher("DROP CONSTRAINT ON (n:L) ASSERT n.p IS UNIQUE")),
            memgraph.dropConstraint(info(SchemaItemKind.UNIQUENESS_CONSTRAINT, "p")),
        )
        // Memgraph's constraint names any property, so APOC's is made as it is.
        assertEquals(GraphSchemaCommand.IMPORT, GraphSchema.made(GraphSchemaCommand.IMPORT, memgraph))
    }

    @Test
    fun `FalkorDB is sent its index, and GRAPH CONSTRAINT over it, and APOC's import constraint as its index alone`() {
        val falkordb = FalkorDbSchemaGrammar()
        assertEquals(listOf(SchemaStatement.Cypher("CREATE INDEX FOR (n:L) ON (n.p)")), falkordb.createIndex(RangeIndexSpec(label, listOf("p"))))
        assertEquals(listOf(SchemaStatement.Cypher("DROP INDEX FOR (n:L) ON (n.p)")), falkordb.dropIndex(info(SchemaItemKind.RANGE_INDEX, "p")))
        assertEquals(
            listOf(SchemaStatement.Native(listOf("GRAPH.CONSTRAINT", "CREATE", SchemaStatement.Native.GRAPH_NAME, "UNIQUE", "NODE", "L", "PROPERTIES", "1", "p"))),
            falkordb.createConstraint(UniquenessConstraintSpec(label, "p")),
        )
        assertEquals(
            listOf(SchemaStatement.Native(listOf("GRAPH.CONSTRAINT", "CREATE", SchemaStatement.Native.GRAPH_NAME, "UNIQUE", "NODE", "L", "PROPERTIES", "2", "a", "b"))),
            falkordb.createConstraint(UniquenessConstraintSpec(label, listOf("a", "b"))),
        )
        assertEquals(
            listOf(SchemaStatement.Native(listOf("GRAPH.CONSTRAINT", "DROP", SchemaStatement.Native.GRAPH_NAME, "UNIQUE", "NODE", "L", "PROPERTIES", "1", "p"))),
            falkordb.dropConstraint(info(SchemaItemKind.UNIQUENESS_CONSTRAINT, "p")),
        )
        val plain = UniquenessConstraintSpec(label, "p")
        assertEquals(plain, GraphSchema.made(plain, falkordb))
        // GRAPH.CONSTRAINT can't name `UNIQUE IMPORT ID` (FalkorDB/FalkorDB#551): its index is made, and serves the replay's lookups.
        assertEquals(RangeIndexSpec("UNIQUE IMPORT LABEL", listOf("UNIQUE IMPORT ID")), GraphSchema.made(GraphSchemaCommand.IMPORT, falkordb))
        assertEquals(
            listOf(SchemaStatement.Cypher("CREATE INDEX FOR (n:`UNIQUE IMPORT LABEL`) ON (n.`UNIQUE IMPORT ID`)")),
            falkordb.createIndex(RangeIndexSpec("UNIQUE IMPORT LABEL", listOf("UNIQUE IMPORT ID"))),
        )
        assertEquals(
            RangeIndexSpec(label, listOf("a key")),
            GraphSchema.made(UniquenessConstraintSpec(label, "a key"), falkordb),
        )
    }

    @Test
    fun `a DROP by the schema API's name finds an index FalkorDB lists with the label's other indexed properties`() {
        val listed = info(SchemaItemKind.RANGE_INDEX, "key", "a")
        assertEquals(
            listOf(RangeIndexSpec(label, listOf("key", "a")), RangeIndexSpec(label, listOf("key")), RangeIndexSpec(label, listOf("a"))),
            GraphSchema.specsOf(listed, falkorDb = true),
        )
        assertEquals(listOf("L_key_a_range", "L_key_range", "L_a_range"), GraphSchema.specsOf(listed, falkorDb = true).map { it.defaultName() })
        // Memgraph lists each index as it is, so an item on two properties is one index on both.
        assertEquals(listOf(RangeIndexSpec(label, listOf("key", "a"))), GraphSchema.specsOf(listed, falkorDb = false))
        assertEquals(
            listOf(UniquenessConstraintSpec(label, listOf("key", "a"))),
            GraphSchema.specsOf(info(SchemaItemKind.UNIQUENESS_CONSTRAINT, "key", "a"), falkorDb = true),
        )
    }

    private fun info(kind: SchemaItemKind, vararg properties: String) =
        SchemaItemInfo(kind = kind, label = label, properties = properties.toList(), name = null)
}
