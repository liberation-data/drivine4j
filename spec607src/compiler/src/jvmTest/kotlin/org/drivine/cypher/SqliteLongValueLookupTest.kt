package org.drivine.cypher

import com.fasterxml.jackson.databind.ObjectMapper
import org.drivine.cypher.sql.SqlCypherCompiler
import org.drivine.cypher.sql.SqliteCypherCompiler
import org.drivine.cypher.store.ddl.DdlStatement
import org.drivine.cypher.store.ddl.SqliteDdl
import org.drivine.schema.UniquenessConstraintSpec
import org.junit.jupiter.api.Test
import java.sql.Connection
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * liberation-data/drivine-cypher-spec#358: on SQLite a node matched by a value written out longer than
 * [SqlCypherCompiler.SHARED_ABOVE], as an APOC batch's `row.start._id`, had the index's test bound in a subquery around it,
 * which SQLite reads for each row: each row of a batch then scanned the label's index. The value is now bound beside the
 * test, in a subquery of its own on the test's right, so SQLite searches the index by it.
 */
class SqliteLongValueLookupTest {

    private val label = "UNIQUE IMPORT LABEL"

    /** A store in memory with APOC's uniqueness constraint over `UNIQUE IMPORT ID`, and 2,000 nodes of the label, so the plan is a real one. */
    private fun store(): Connection = SqliteHost.connection().also { c ->
        val ddl = SqliteDdl("g")
        c.createStatement().use { s ->
            ddl.ddl.forEach { s.execute(it) }
            ddl.createConstraint(UniquenessConstraintSpec(label, "UNIQUE IMPORT ID")).forEach { s.execute((it as DdlStatement.Text).statement) }
            s.execute("WITH RECURSIVE r(i) AS (SELECT 0 UNION ALL SELECT i + 1 FROM r WHERE i < 1999) " +
                "INSERT INTO g_node (labels, props) SELECT '[\"$label\"]', json_object('UNIQUE IMPORT ID', i, 'k', 1000 + i) FROM r")
            s.execute("""INSERT INTO g_node (labels, props) VALUES ('["$label"]', '{"UNIQUE IMPORT ID":"7","k":7}')""")
            s.execute("""INSERT INTO g_node (labels, props) VALUES ('["$label"]', '{"UNIQUE IMPORT ID":[1.0,2],"k":8}')""")
        }
    }

    /** The batch as APOC exports one, written out in the statement, from [ids] to the id after each. */
    private fun batch(ids: List<String>) =
        ids.joinToString(", ", "[", "]") { "{start: {_id: $it}, end: {_id: ${it.toIntOrNull()?.plus(1) ?: it}}, properties: {}}" }

    private fun Connection.rows(sql: String): List<String> =
        createStatement().use { s -> s.executeQuery(sql).use { r -> buildList { while (r.next()) add(r.getString(1) ?: "NULL") } } }

    /** The detail of each line of the statement's query plan. */
    private fun Connection.plan(sql: String): List<String> =
        createStatement().use { s -> s.executeQuery("EXPLAIN QUERY PLAN $sql").use { r -> buildList { while (r.next()) add(r.getString(4)) } } }

    /** The SQL of the first step of the procedure [sql] compiles a write to: the step that matches the batch's nodes. */
    private fun firstStep(sql: String): String {
        val literal = Regex("""drivine_cypher\('((?:[^']++|'')*+)'""").find(sql)!!.groupValues[1].replace("''", "'")
        return ObjectMapper().readTree(literal)["steps"][0]["sql"].asText()
    }

    private fun assertSearched(plan: List<String>, context: String) {
        listOf("n2", "n3").forEach { node ->
            assertTrue(plan.any { Regex("""SEARCH $node USING INDEX g_uq2_\w+ \(<expr>=\? AND <expr>=\?\)""").matches(it) }, "$node: $context\n$plan")
            assertTrue(plan.none { Regex("""SCAN $node\b.*""").matches(it) }, "$node: $context\n$plan")
        }
    }

    @Test
    fun `a batch of relationships as APOC exports it finds each row's nodes by a search of the index`() = store().use { c ->
        val match = "UNWIND ${batch(listOf("0", "41", "1998"))} AS row " +
            "MATCH (start:`$label` {`UNIQUE IMPORT ID`: row.start._id}) MATCH (finish:`$label` {`UNIQUE IMPORT ID`: row.end._id}) "
        val read = SqliteCypherCompiler("g").compile(match + "RETURN [start.k, finish.k]", emptyMap()).sql
        assertTrue(read.contains(Regex("""AS v1\) sh\d+""")), "the value is long enough to be bound\n$read")
        assertEquals(listOf("[1000,1001]", "[1041,1042]", "[2998,2999]"), c.rows(read), read)
        assertSearched(c.plan(read), read)
        // The write APOC exports: its first step matches the nodes, by the same test.
        val write = firstStep(SqliteCypherCompiler("g").compile(match + "CREATE (start)-[r:NEXT_CHUNK]->(finish) SET r += row.properties", emptyMap()).sql)
        assertSearched(c.plan(write), write)
    }

    @Test
    fun `a long value of any kind is still found by its class and key, a text apart from a number, and a list by its class`() = store().use { c ->
        val match = "UNWIND ${batch(listOf("7", "'7'", "[1, 2]"))} AS row MATCH (start:`$label` {`UNIQUE IMPORT ID`: row.start._id}) RETURN start.k"
        val sql = SqliteCypherCompiler("g").compile(match, emptyMap()).sql
        // A value of any kind: the key tested as a range, a list's from the empty text to the empty blob.
        assertTrue("X''" in sql && sql.contains(Regex("""AS v1\) sh\d+""")), sql)
        assertEquals(listOf("1007", "7", "8"), c.rows(sql), sql)
        val plan = c.plan(sql)
        assertTrue(plan.any { Regex("""SEARCH n2 USING INDEX g_uq2_\w+ \(<expr>=\? AND <expr>>\? AND <expr><\?\)""").matches(it) }, "$sql\n$plan")
        assertTrue(plan.none { it.startsWith("SCAN n2") }, "$sql\n$plan")
    }

    @Test
    fun `a long value that is missing finds no node, a float finds its integer, and a long text is searched for as given`() = store().use { c ->
        // A row with no id compares a null, by the row form and by the range form alike: the optional match keeps the row, empty.
        for ((ids, found) in listOf(listOf("41.0", "-", "0", "1", "2") to listOf("1041", "NULL", "1000", "1001", "1002"), listOf("'7'", "-", "[1, 2.0]") to listOf("7", "NULL", "8"))) {
            val list = ids.joinToString(", ", "[", "]") { if (it == "-") "{start: {}}" else "{start: {_id: $it}}" }
            val sql = SqliteCypherCompiler("g").compile("UNWIND $list AS row OPTIONAL MATCH (start:`$label` {`UNIQUE IMPORT ID`: row.start._id}) RETURN start.k", emptyMap()).sql
            assertTrue(sql.contains(Regex("""AS v1\) sh\d+""")), sql)
            assertEquals(found, c.rows(sql), sql)
            assertTrue(c.plan(sql).any { it.startsWith("SEARCH n2 USING INDEX g_uq2_") }, sql)
        }
        val long = "y".repeat(300)
        c.createStatement().use { it.execute("""INSERT INTO g_node (labels, props) VALUES ('["$label"]', '{"UNIQUE IMPORT ID":"$long","k":9}')""") }
        val sql = SqliteCypherCompiler("g").compile("MATCH (s:`$label` {`UNIQUE IMPORT ID`: '$long'}) RETURN s.k", emptyMap()).sql
        assertEquals(listOf("9"), c.rows(sql), sql)
        assertTrue(c.plan(sql).any { Regex("""SEARCH n1 USING INDEX g_uq2_\w+ \(<expr>=\? AND <expr>=\?\)""").matches(it) }, sql)
    }
}
