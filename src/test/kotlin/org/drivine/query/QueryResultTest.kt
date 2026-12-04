package org.drivine.query

import org.drivine.DrivineException
import org.drivine.connection.Connection
import org.drivine.connection.DataSourceMap
import org.drivine.connection.DatabaseRegistry
import org.drivine.connection.DatabaseType
import org.drivine.connection.JdbcConnectionProvider
import org.drivine.cypher.sql.ColumnKind
import org.drivine.cypher.sql.ResultColumn
import org.drivine.cypher.sql.Temporal
import org.drivine.manager.PersistenceManagerFactory
import org.drivine.manager.PersistenceManagerType
import org.drivine.mapper.JdbcTypedValues
import org.drivine.mapper.SubtypeRegistry
import org.drivine.query.sqlStatement
import org.drivine.sqlite.SqliteTestDatabase
import org.drivine.test.SqlCypherFixtures
import org.drivine.transaction.TransactionContextHolder
import org.drivine.transaction.Transactions
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals

/**
 * [QueryResult] and its values, read with no store but SQLite's file: a node's labels sorted, equality by value, a path's
 * shape checked, a compiled row's tags read only in the columns that hold them, and a mapped spec refused.
 */
class QueryResultTest {

    @Test
    fun `a node's labels are sorted, so two nodes the stores give in other orders are equal`() {
        val a = GraphNode(listOf("Person", "CyTest"), mapOf("name" to "Keanu"))
        val b = GraphNode(setOf("CyTest", "Person"), mapOf("name" to "Keanu"))
        assertEquals(listOf("CyTest", "Person"), a.labels)
        assertEquals(a, b)
        assertEquals(a.hashCode(), b.hashCode())
        assertNotEquals(a, GraphNode(listOf("Person"), mapOf("name" to "Keanu")))
        assertEquals("GraphNode(labels=[CyTest, Person], properties={name=Keanu})", a.toString())
    }

    @Test
    fun `values are copied, so changing what they were made of changes nothing`() {
        val properties = mutableMapOf<String, Any?>("a" to 1L)
        val labels = mutableListOf("A")
        val node = GraphNode(labels, properties)
        properties["b"] = 2L
        labels += "B"
        assertEquals(mapOf("a" to 1L), node.properties)
        assertEquals(listOf("A"), node.labels)
        val row = mutableListOf<Any?>(1L)
        val result = QueryResult(listOf("n"), listOf(row))
        row += 2L
        assertEquals(listOf(listOf(1L)), result.rows)
    }

    @Test
    fun `a path has one more node than relationships, and a direction for each relationship`() {
        val n = GraphNode(listOf("A"), emptyMap())
        val r = GraphRelationship("R", emptyMap())
        assertEquals(listOf(false), GraphPath(listOf(n, n), listOf(r), listOf(false)).forward)
        assertEquals(GraphPath(listOf(n), emptyList(), emptyList()), GraphPath(listOf(n), emptyList(), emptyList()))
        assertThrows<IllegalArgumentException> { GraphPath(listOf(n), listOf(r), listOf(true)) }
        assertThrows<IllegalArgumentException> { GraphPath(listOf(n, n), listOf(r), emptyList()) }
    }

    @Test
    fun `a compiled row's tags are read only in a column of nodes or relationships`() {
        val node = mapOf("\$t" to "node", "labels" to listOf("B", "A"), "properties" to mapOf("x" to 1L))
        val relationship = mapOf("\$t" to "relationship", "type" to "R", "properties" to emptyMap<String, Any?>())
        val result = JdbcTypedValues.result(
            listOf(
                ResultColumn("n", ColumnKind.NODE), ResultColumn("r", ColumnKind.RELATIONSHIP),
                ResultColumn("ns", ColumnKind.NODES), ResultColumn("m", ColumnKind.VALUE),
            ),
            listOf(listOf(node, relationship, listOf(node, null), node), listOf(null, null, null, null)),
        )
        val graphNode = GraphNode(listOf("A", "B"), mapOf("x" to 1L))
        assertEquals(listOf("n", "r", "ns", "m"), result.columns)
        assertEquals(listOf(graphNode, GraphRelationship("R", emptyMap()), listOf(graphNode, null), node), result.rows[0])
        assertEquals(listOf(null, null, null, null), result.rows[1])
    }

    @Test
    fun `a compiled row of one column is its value, and a statement of no columns gives no rows`() {
        assertEquals(QueryResult(listOf("x"), listOf(listOf(listOf(1L, 2L)))), JdbcTypedValues.result(listOf(ResultColumn("x", ColumnKind.VALUE)), listOf(listOf(1L, 2L))))
        assertEquals(QueryResult(emptyList(), emptyList()), JdbcTypedValues.result(emptyList(), listOf(1L)))
        assertThrows<IllegalStateException> { JdbcTypedValues.result(listOf(ResultColumn("n", ColumnKind.NODE)), listOf(mapOf("\$t" to "map"))) }
        assertThrows<IllegalStateException> { JdbcTypedValues.result(listOf(ResultColumn("n", ColumnKind.NODE)), listOf("a node")) }
    }

    @Test
    fun `a temporal tag is read as the value the Neo4j driver gives, a Z offset and a time's too`() {
        assertEquals(java.time.LocalDate.parse("2024-02-29"), JdbcTypedValues.temporal(Temporal.DATE, "2024-02-29"))
        assertEquals(java.time.LocalDate.of(10000, 1, 1), JdbcTypedValues.temporal(Temporal.DATE, "+10000-01-01"))
        assertEquals(java.time.LocalDate.of(1, 1, 1).minusYears(2), JdbcTypedValues.temporal(Temporal.DATE, "-0001-01-01"))
        assertEquals(java.time.LocalTime.of(1, 2, 3), JdbcTypedValues.temporal(Temporal.LOCAL_TIME, "01:02:03"))
        assertEquals(java.time.OffsetTime.of(12, 0, 0, 0, java.time.ZoneOffset.UTC), JdbcTypedValues.temporal(Temporal.TIME, "12:00Z"))
        assertEquals(java.time.OffsetTime.of(12, 34, 56, 0, java.time.ZoneOffset.ofHours(1)), JdbcTypedValues.temporal(Temporal.TIME, "12:34:56+01:00"))
        assertEquals(java.time.LocalDateTime.of(2024, 2, 29, 12, 34, 56, 123456789), JdbcTypedValues.temporal(Temporal.LOCAL_DATE_TIME, "2024-02-29T12:34:56.123456789"))
        // As the driver gives a datetime of an offset: a ZonedDateTime whose zone is the offset, Z as UTC's.
        assertEquals(java.time.ZonedDateTime.of(2024, 2, 29, 12, 0, 0, 0, java.time.ZoneOffset.UTC), JdbcTypedValues.temporal(Temporal.DATE_TIME, "2024-02-29T12:00Z"))
        assertEquals(java.time.ZonedDateTime.of(2024, 2, 29, 12, 34, 56, 789_000_000, java.time.ZoneOffset.ofHoursMinutes(5, 30)), JdbcTypedValues.temporal(Temporal.DATE_TIME, "2024-02-29T12:34:56.789+05:30"))
        assertEquals(java.time.ZonedDateTime.of(2024, 1, 1, 0, 0, 0, 0, java.time.ZoneId.of("Europe/Stockholm")), JdbcTypedValues.temporal(Temporal.DATE_TIME, "2024-01-01T00:00+01:00[Europe/Stockholm]"))
    }

    @Test
    fun `a duration's text is read as the driver's IsoDuration of the same parts, negative and fractional too`() {
        // The driver's IsoDuration, as Neo4j gives one: its nanoseconds 0 to 999999999, the seconds below a negative fraction.
        fun iso(months: Long, days: Long, seconds: Long, nanos: Int) = org.neo4j.driver.Values.isoDuration(months, days, seconds, nanos).asIsoDuration()
        assertEquals(iso(14, 3, 14706, 700_000_000), JdbcTypedValues.temporal(Temporal.DURATION, "P1Y2M3DT4H5M6.7S"))
        assertEquals(iso(0, 0, 0, 0), JdbcTypedValues.temporal(Temporal.DURATION, "PT0S"))
        assertEquals(iso(0, 0, 0, 1), JdbcTypedValues.temporal(Temporal.DURATION, "PT0.000000001S"))
        assertEquals(iso(-1, 2, 0, 0), JdbcTypedValues.temporal(Temporal.DURATION, "P-1M2D"))
        assertEquals(iso(-14, -3, 0, 0), JdbcTypedValues.temporal(Temporal.DURATION, "P-1Y-2M-3D"))
        assertEquals(iso(0, 0, -1, 500_000_000), JdbcTypedValues.temporal(Temporal.DURATION, "PT-0.5S"))
        assertEquals(iso(0, 0, -5401, 500_000_000), JdbcTypedValues.temporal(Temporal.DURATION, "PT-1H-30M-0.5S"))
        assertEquals(iso(0, -1, -2, 500_000_000), JdbcTypedValues.temporal(Temporal.DURATION, "-P1DT1.5S"))
        assertEquals(iso(0, 0, 1, 500_000_000), JdbcTypedValues.temporal(Temporal.DURATION, "-PT-1.5S"))
        assertEquals("P14M3DT14706.700000000S", JdbcTypedValues.temporal(Temporal.DURATION, "P1Y2M3DT4H5M6.7S").toString())
        // A store holds a duration's text past nanoseconds as given; the driver's has none, so they are cut toward zero.
        assertEquals(iso(0, 0, 0, 0), JdbcTypedValues.temporal(Temporal.DURATION, "PT0.0000000001S"))
        assertEquals(iso(0, 0, -2, 876_543_211), JdbcTypedValues.temporal(Temporal.DURATION, "PT-1.1234567891S"))
        assertEquals(iso(0, 0, 43201, 123_456_789), JdbcTypedValues.temporal(Temporal.DURATION, "PT12H1.12345678912345S"))
        // The driver's months and days are a long each, past an int's range too.
        assertEquals(iso(36_000_000_000, 3_000_000_000, 0, 0), JdbcTypedValues.temporal(Temporal.DURATION, "P3000000000Y3000000000D"))
        val pm = SqliteTestDatabase.graphManager("result_nanos")
        // The compiler refuses a duration's text past nanoseconds (drivine-cypher-spec#491), so the store gives one to the nanosecond.
        assertEquals(
            listOf(listOf(iso(0, 0, 0, 1))),
            pm.queryResult(QuerySpecification.withStatement(CypherStatement("RETURN duration('PT0.000000001S') AS d"))).rows,
        )
        assertEquals(
            listOf(listOf(iso(0, 3_000_000_000, 0, 0))),
            pm.queryResult(QuerySpecification.withStatement(CypherStatement("RETURN duration({days: 3000000000}) AS d"))).rows,
        )
    }

    @Test
    fun `a compiled row's temporal tags are read typed at any depth and in a node's properties, and a map with a $t key of its own is a map`() {
        val date = mapOf("\$t" to "date", "v" to "2024-02-29", "s" to "x")
        val day = java.time.LocalDate.parse("2024-02-29")
        val node = mapOf(
            "\$t" to "node", "labels" to listOf("A"),
            "properties" to mapOf("d" to date, "ds" to listOf(date, date), "\$\$k" to mapOf("\$\$t" to "date", "v" to "2024-02-29")),
        )
        val held = mapOf("\$\$t" to "map", "v" to mapOf("\$\$t" to "date", "v" to date))
        val result = JdbcTypedValues.result(
            listOf(ResultColumn("n", ColumnKind.NODE), ResultColumn("v", ColumnKind.VALUE), ResultColumn("s", ColumnKind.VALUE)),
            listOf(listOf(node, mapOf("a" to listOf(date, mapOf("b" to held))), "2024-02-29")),
        )
        assertEquals(
            listOf(
                GraphNode(listOf("A"), mapOf("d" to day, "ds" to listOf(day, day), "\$k" to mapOf("\$t" to "date", "v" to "2024-02-29"))),
                mapOf("a" to listOf(day, mapOf("b" to mapOf("\$t" to "map", "v" to mapOf("\$t" to "date", "v" to day))))),
                "2024-02-29",
            ),
            result.rows[0],
        )
    }

    @Test
    fun `a spec that maps its results is refused, and plain SQL gives the driver's columns, a result with no rows too, and none for no result set`() {
        val pm = SqliteTestDatabase.graphManager("result")
        val mapped = QuerySpecification.withStatement(CypherStatement("RETURN 1 AS n")).transform(String::class.java)
        val failure = assertThrows<DrivineException> { pm.queryResult(mapped) }
        assertContains(failure.message!!, "use query for mapped results")
        assertEquals(QueryResult(listOf("a", "b"), listOf(listOf(1L, "x"))), pm.queryResult(QuerySpecification.withStatement(sqlStatement("SELECT 1 AS a, 'x' AS b"))))
        assertEquals(QueryResult(listOf("a"), emptyList()), pm.queryResult(QuerySpecification.withStatement(sqlStatement("SELECT 1 AS a WHERE 1 = 0"))))
        // One that gives no result set names no columns.
        assertEquals(QueryResult(emptyList(), emptyList()), pm.queryResult(QuerySpecification.withStatement(sqlStatement("DROP TABLE IF EXISTS result_none"))))
    }

    @Test
    fun `in a transaction it runs on the transaction's connection, a write with RETURN gives its nodes, and a schema command is refused`() {
        val graph = "result_tx"
        SqliteTestDatabase.graphManager(graph)
        val registry = DatabaseRegistry(DataSourceMap()).also {
            it.register(JdbcConnectionProvider(graph, DatabaseType.SQLITE, SqliteTestDatabase.provider.nativeDriver, SubtypeRegistry(), graphName = graph))
        }
        val holder = TransactionContextHolder(registry)
        val factory = PersistenceManagerFactory(registry, holder)
        val transactions = Transactions(holder)
        val tpm = factory.get(graph, PersistenceManagerType.TRANSACTIONAL)
        val delegating = factory.get(graph)
        fun cypher(text: String) = QuerySpecification.withStatement(CypherStatement(text))
        val count = cypher("MATCH (n:Thing) RETURN count(n) AS n")
        SqlCypherFixtures.clear(SqliteTestDatabase.graphManager(graph))
        val mapped = cypher("RETURN 1 AS n").transform(String::class.java)
        assertContains(assertThrows<DrivineException> { tpm.queryResult(mapped) }.message!!, "use query for mapped results")

        val created = transactions.transaction(rollback = true) {
            tpm.queryResult(cypher("CREATE (n:Thing:Kept {name: 'a'}) RETURN n")).also {
                // The write is seen on the transaction's connection, before it commits.
                assertEquals(QueryResult(listOf("n"), listOf(listOf(1L))), delegating.queryResult(count))
            }
        }
        assertEquals(QueryResult(listOf("n"), listOf(listOf(GraphNode(listOf("Thing", "Kept"), mapOf("name" to "a"))))), created)
        assertEquals(QueryResult(listOf("n"), listOf(listOf(0L))), delegating.queryResult(count))
        assertEquals(QueryResult(emptyList(), emptyList()), transactions.transaction(rollback = true) { tpm.queryResult(cypher("CREATE (:Thing)")) })

        val refused = assertThrows<DrivineException> { transactions.transaction(rollback = true) { tpm.queryResult(cypher("CREATE INDEX FOR (t:Thing) ON (t.name)")) } }
        assertContains(refused.message!!, "not run inside a transaction")
        assertEquals(QueryResult(emptyList(), emptyList()), transactions.transaction(rollback = true) { tpm.queryResult(cypher("CALL db.awaitIndexes(300)")) })
        // Outside a transaction a schema command is applied, and names no columns.
        assertEquals(QueryResult(emptyList(), emptyList()), delegating.queryResult(cypher("CREATE INDEX IF NOT EXISTS FOR (t:Thing) ON (t.name)")))
        assertEquals(QueryResult(emptyList(), emptyList()), delegating.queryResult(cypher("DROP INDEX Thing_name_range IF EXISTS")))
    }

    @Test
    fun `a connection written before queryResult refuses it`() {
        val connection = object : Connection {
            override fun sessionId() = "old"
            override fun <T : Any> query(spec: QuerySpecification<T>): List<T> = emptyList()
            override fun startTransaction() {}
            override fun commitTransaction() {}
            override fun rollbackTransaction() {}
            override fun release(err: Throwable?) {}
        }
        val spec = QuerySpecification.withStatement("RETURN 1")
        assertContains(assertThrows<UnsupportedOperationException> { connection.queryResult(spec) }.message!!, "use query")
    }

    @Test
    fun `a result's counts are its own copy, one made without them has none, and counts don't take part in equality`() {
        val counts = linkedMapOf("nodesCreated" to 1)
        val result = QueryResult(listOf("n"), emptyList(), counts)
        counts["nodesDeleted"] = 2
        assertEquals(mapOf("nodesCreated" to 1), result.counts)
        assertEquals(QueryResult(listOf("n"), emptyList()), QueryResult(listOf("n"), emptyList(), emptyMap()))
        // A store that counts and one that doesn't give equal results for the same statement, as they did before counts.
        assertEquals(QueryResult(listOf("n"), emptyList()), result)
        assertEquals(QueryResult(listOf("n"), emptyList()).hashCode(), result.hashCode())
        assertEquals("QueryResult(columns=[n], rows=[], counts={nodesCreated=1})", result.toString())
        assertEquals("QueryResult(columns=[n], rows=[])", QueryResult(listOf("n"), emptyList()).toString())
    }

    @Test
    fun `explain gives the SQL a Cypher statement compiles to and runs nothing, refuses SQL as it is, and runs in a transaction too`() {
        val graph = "explained"
        val pm = SqliteTestDatabase.graphManager(graph)
        SqlCypherFixtures.clear(pm)
        val cypher = QuerySpecification.withStatement(CypherStatement("CREATE (n:Explained {x: \$x}) RETURN n")).bind(mapOf("x" to 1L))
        val sql = pm.explain(cypher)
        assertContains(sql, "${graph}_node")
        assertEquals(QueryResult(listOf("c"), listOf(listOf(0L))), pm.queryResult(QuerySpecification.withStatement(CypherStatement("MATCH (n) RETURN count(n) AS c"))))
        assertContains(assertThrows<DrivineException> { pm.explain(QuerySpecification.withStatement(sqlStatement("SELECT 1"))) }.message!!, "SQL already")
        val registry = DatabaseRegistry(DataSourceMap()).also {
            it.register(JdbcConnectionProvider(graph, DatabaseType.SQLITE, SqliteTestDatabase.provider.nativeDriver, SubtypeRegistry(), graphName = graph))
        }
        val holder = TransactionContextHolder(registry)
        val tpm = PersistenceManagerFactory(registry, holder).get(graph, PersistenceManagerType.TRANSACTIONAL)
        assertEquals(sql, Transactions(holder).transaction(rollback = true) { tpm.explain(cypher) })
        assertEquals(sql, PersistenceManagerFactory(registry, holder).get(graph).explain(cypher))
    }

    @Test
    fun `a connection written before explain or plan refuses each`() {
        val connection = object : Connection {
            override fun sessionId() = "old"
            override fun <T : Any> query(spec: QuerySpecification<T>): List<T> = emptyList()
            override fun startTransaction() {}
            override fun commitTransaction() {}
            override fun rollbackTransaction() {}
            override fun release(err: Throwable?) {}
        }
        assertContains(assertThrows<UnsupportedOperationException> { connection.explain(QuerySpecification.withStatement("RETURN 1")) }.message!!, "gives no SQL")
        assertContains(assertThrows<UnsupportedOperationException> { connection.plan(QuerySpecification.withStatement(CypherStatement("RETURN 1"))) }.message!!, "gives no plan")
    }
}
