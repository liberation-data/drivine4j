package org.drivine.backend.sqlite

import org.drivine.query.SqlParameters
import org.drivine.schema.FullTextIndexSpec
import org.drivine.schema.RangeIndexSpec
import org.drivine.schema.SchemaItemInfo
import org.drivine.schema.SchemaItemKind
import org.drivine.schema.SchemaStatement
import org.drivine.schema.SimilarityFunction
import org.drivine.schema.UniquenessConstraintSpec
import org.drivine.schema.VectorIndexSpec
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class SqliteSchemaGrammarTest {

    private val graph = SqliteGraph("g")
    private val grammar = SqliteSchemaGrammar(graph)

    private fun texts(statements: List<SchemaStatement>) = statements.map { (it as SchemaStatement.Cypher).statement }

    @Test
    fun `a range index is a partial index over the property's class and key as a statement reads them, for the nodes of its label`() {
        val made = texts(grammar.createIndex(RangeIndexSpec("Person", listOf("email"))))
        val name = graph.objectName("ix", listOf("Person", "email"))
        assertTrue(name.startsWith("g_ix2_"), "the name carries the store layout: $name")
        assertEquals(graph.ddl, made.take(graph.ddl.size), "the store is made first")
        // The property's class and then its key, as the module reads a value a range index holds.
        val columns = graph.store.indexColumns(listOf("email"))
        assertEquals(2, columns.size)
        assertEquals("CREATE INDEX IF NOT EXISTS $name ON g_node (${columns.joinToString(", ")}) WHERE ${SqliteSql.hasLabel("", "Person")}", made[graph.ddl.size])
        assertTrue("INSERT INTO g_schema" in made.last() && "'$name'" in made.last(), made.last())
    }

    @Test
    fun `a uniqueness constraint is that index made unique`() {
        val made = texts(grammar.createConstraint(UniquenessConstraintSpec("Person", listOf("email"))))
        assertTrue(made.any { it.startsWith("CREATE UNIQUE INDEX IF NOT EXISTS ${graph.objectName("uq", listOf("Person", "email"))} ON g_node") }, made.joinToString("\n"))
    }

    @Test
    fun `a vector index is a side table of packed embeddings, queued by the node table's triggers, and recorded under it`() {
        val vector = texts(grammar.createIndex(VectorIndexSpec("Doc", "embedding", 4, SimilarityFunction.COSINE)))
        val made = vector.drop(graph.ddl.size)
        val table = graph.objectName("v", listOf("Doc", "embedding"))
        assertTrue(made.first().startsWith("CREATE TABLE IF NOT EXISTS $table (nid INTEGER PRIMARY KEY"), made.first())
        assertTrue(made.any { it.startsWith("CREATE TABLE IF NOT EXISTS ${table}_q") }, made.joinToString("\n"))
        listOf("i" to "AFTER INSERT ON g_node", "d" to "AFTER DELETE ON g_node", "u" to "AFTER UPDATE OF labels, props ON g_node").forEach { (suffix, fires) ->
            assertTrue(made.any { it.startsWith("CREATE TRIGGER IF NOT EXISTS ${table}_$suffix $fires") }, "no trigger ${table}_$suffix")
        }
        // The nodes there already are queued as the index is made, for a catch-up to pack (liberation-data/drivine-cypher-spec#834).
        assertTrue(made.any { it.startsWith("INSERT OR IGNORE INTO ${table}_q (nid) SELECT c.nid FROM g_node c") }, made.joinToString("\n"))
        assertTrue(made.last().startsWith("INSERT INTO g_schema") && "'$table'" in made.last(), made.last())
        assertTrue("\"form\": 3, \"dimensions\": 4" in made.last(), made.last())
    }

    @Test
    fun `a full-text index is an FTS5 table of its nodes' words, kept by the node table's triggers, caught up as it is made, and recorded under it`() {
        val text = texts(grammar.createIndex(FullTextIndexSpec("Doc", listOf("title"))))
        val made = text.drop(graph.ddl.size)
        val table = graph.objectName("t", listOf("Doc", "title"))
        assertTrue(made.first().startsWith("CREATE VIRTUAL TABLE IF NOT EXISTS $table USING fts5("), made.first())
        assertTrue(made.any { it.startsWith("CREATE VIRTUAL TABLE IF NOT EXISTS ${table}_v USING fts5vocab($table, 'instance')") }, made.joinToString("\n"))
        assertTrue(made.any { it.startsWith("CREATE TABLE IF NOT EXISTS ${table}_q") }, made.joinToString("\n"))
        listOf("i" to "AFTER INSERT ON g_node", "d" to "AFTER DELETE ON g_node", "u" to "AFTER UPDATE OF labels, props ON g_node").forEach { (suffix, fires) ->
            assertTrue(made.any { it.startsWith("CREATE TRIGGER IF NOT EXISTS ${table}_$suffix $fires") }, "no trigger ${table}_$suffix")
        }
        // The nodes there already are caught up as the index is made, by the words of drivine_fts_words.
        assertTrue(made.any { it.startsWith("INSERT INTO $table (rowid, w) SELECT c.nid, drivine_fts_words(") }, made.joinToString("\n"))
        assertTrue(made.last().startsWith("INSERT INTO g_schema") && "'$table'" in made.last(), made.last())
    }

    @Test
    fun `an index is dropped by the name its kind gives it, a vector index with its side table, queue and triggers`() {
        val range = texts(grammar.dropIndex(SchemaItemInfo(SchemaItemKind.RANGE_INDEX, "Person", listOf("email"), null)))
        assertEquals("DROP INDEX IF EXISTS ${graph.objectName("ix", listOf("Person", "email"))}", range.first())
        val vector = texts(grammar.dropIndex(SchemaItemInfo(SchemaItemKind.VECTOR_INDEX, "Doc", listOf("embedding"), null)))
        val table = graph.objectName("v", listOf("Doc", "embedding"))
        assertEquals(
            listOf("i", "d", "u").map { "DROP TRIGGER IF EXISTS ${table}_$it" } + listOf("DROP TABLE IF EXISTS $table", "DROP TABLE IF EXISTS ${table}_q"),
            vector.dropLast(1),
        )
        assertTrue(vector.last().startsWith("DELETE FROM g_schema"), vector.last())
    }

    @Test
    fun `the conflicts of a constraint are read back as JSON, the nodes of a key named by their nid, the first made first`() {
        val query = grammar.sampleConflictsQuery(UniquenessConstraintSpec("Person", listOf("email", "tenant")), 5)
        assertTrue(query.startsWith(SqliteSql.JSON_ROWS), query)
        assertTrue("json_group_array(json_object('elementId', k.nid) ORDER BY k.nid) FILTER (WHERE k.position <= 5)" in query, query)
        assertEquals(emptyList(), SqlParameters.positional(query).names)
        val byUuid = grammar.sampleConflictsQuery(UniquenessConstraintSpec("Person", "email", nodeIdProperty = "it's"), 3)
        assertTrue("json_object('elementId', k.nid, 'it''s', k.sampled)" in byUuid, byUuid)
    }
}
