package org.drivine.sqlite

import org.drivine.backend.sql.WritePlan
import org.drivine.backend.sqlite.SqliteFunctions
import org.drivine.backend.sqlite.SqliteWriteFloor
import org.drivine.connection.DatabaseType
import org.drivine.connection.JdbcConnectionProvider
import org.drivine.manager.NonTransactionalPersistenceManager
import org.drivine.mapper.SubtypeRegistry
import org.drivine.query.CypherStatement
import org.drivine.query.QuerySpecification
import org.drivine.query.sqlStatement
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.sqlite.SQLiteConfig
import org.sqlite.SQLiteDataSource
import java.sql.DriverManager
import java.sql.SQLException
import javax.sql.DataSource
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * SQLite's write floor (liberation-data/drivine-cypher-spec#255): a statement that may write a moment in a time zone by name
 * raises it first ([SqliteWriteFloor]), so a client of an earlier layout, which hasn't `drivine_writes_1`, is refused its updates,
 * which would write such a moment back with its zone lost; and a statement that can't write one leaves the store as it was.
 */
class SqliteWriteFloorTest {

    private val graph = "wfloor"
    private val pm = SqliteTestDatabase.graphManager(graph)

    /** A moment in the zone Europe/Paris, as the store layout's tag holds it. */
    private val ZONED = """{"${'$'}t":"datetime","v":"2024-01-01T10:00:00+01:00","s":"10000020240101090000000000000068400 Europe/Paris","z":"Europe/Paris"}"""

    private fun cypher(text: String) = pm.query(QuerySpecification.withStatement(CypherStatement(text)))

    /** The names of the floor's table and triggers the store has. */
    private fun floor(): Set<String> = pm.query(
        QuerySpecification.withStatement(sqlStatement("SELECT name FROM sqlite_master WHERE name LIKE '${graph}_floor%'")).transform(String::class.java),
    ).toSet()

    @BeforeEach
    fun clean() {
        SqliteTestDatabase.clear(pm)
        SqliteTestDatabase.run("DROP TRIGGER IF EXISTS ${graph}_floor_nu", "DROP TRIGGER IF EXISTS ${graph}_floor_eu", "DROP TABLE IF EXISTS ${graph}_floor")
    }

    @Test
    fun `a statement that writes no moment in a zone by name leaves the store with no floor`() {
        cypher("CREATE (:E {at: datetime('2024-01-01T10:00:00+01:00'), n: 1})")
        cypher("MATCH (e:E) SET e.n = 2")
        assertEquals(emptySet(), floor())
    }

    @Test
    fun `a compiled statement that writes a moment in a zone by name raises the floor, and a client without drivine_writes_1 is refused its updates`() {
        cypher("CREATE (:E {at: datetime({year: 2024, month: 1, day: 1, timezone: 'Europe/Paris'})})")
        assertEquals(setOf("${graph}_floor", "${graph}_floor_nu", "${graph}_floor_eu"), floor())
        assertEquals(listOf(1L), pm.query(QuerySpecification.withStatement(sqlStatement("SELECT writes FROM ${graph}_floor")).transform(Long::class.java)))
        // Drivine itself, which registers drivine_writes_1, updates as before.
        cypher("MATCH (e:E) SET e.n = 1")
        // A connection of an earlier client, without the function: its update is refused as SQLite prepares it, its reads go on.
        DriverManager.getConnection("jdbc:sqlite:${SqliteTestDatabase.path}").use { earlier ->
            earlier.createStatement().use { it.executeQuery("SELECT COUNT(*) FROM ${graph}_node").close() }
            val refused = assertFailsWith<SQLException> { earlier.createStatement().use { it.executeUpdate("UPDATE ${graph}_node SET props = props") } }
            assertContains(refused.message!!, "drivine_writes_1")
        }
        // Raised again, it is as it was.
        cypher("CREATE (:E {at: datetime({year: 2024, month: 6, day: 1, timezone: 'Europe/Paris'})})")
        assertEquals(listOf(1L), pm.query(QuerySpecification.withStatement(sqlStatement("SELECT COUNT(*) FROM ${graph}_floor")).transform(Long::class.java)))
    }

    @Test
    fun `SQL that binds a save's plan holding a temporal tag with a zone raises the floor`() {
        val plan = """[{"op":"node","props":{"at":$ZONED}}]"""
        pm.query(QuerySpecification.withStatement(sqlStatement("SELECT length(\$${WritePlan.PLAN})")).bind(mapOf(WritePlan.PLAN to plan)).transform(Long::class.java))
        assertEquals(setOf("${graph}_floor", "${graph}_floor_nu", "${graph}_floor_eu"), floor())
    }

    @Test
    fun `an object manager's save of a ZonedDateTime in a zone by name raises the floor, and one at an offset raises none`() {
        val stateless = org.drivine.manager.StatelessGraphObjectManager(pm, org.drivine.mapper.Neo4jObjectMapper.instance, SubtypeRegistry())
        val node = org.drivine.manager.TemporalsNode.at("floor")
        stateless.save(node)
        assertEquals(emptySet(), floor())
        val zoned = node.copy(zoned = node.instant.atZone(java.time.ZoneId.of("Europe/Paris")))
        stateless.save(zoned)
        assertEquals(setOf("${graph}_floor", "${graph}_floor_nu", "${graph}_floor_eu"), floor())
        assertContains(pm.query(QuerySpecification.withStatement(sqlStatement("SELECT props FROM ${graph}_node")).transform(String::class.java)).single(), "Europe/Paris")
    }

    @Test
    fun `a read that binds a temporal tag with a zone, as a load by such an id does, raises no floor, and runs on a connection that can't write`() {
        val read = QuerySpecification.withStatement(sqlStatement("SELECT length(\$id)")).bind(mapOf("id" to ZONED)).transform(Long::class.java)
        pm.query(read)
        assertEquals(emptySet(), floor())
        val readOnly = SQLiteDataSource(SQLiteConfig().apply { setReadOnly(true) }).apply { url = "jdbc:sqlite:${SqliteTestDatabase.path}" }
        val registered = object : DataSource by readOnly {
            override fun getConnection(): java.sql.Connection = readOnly.connection.also(SqliteFunctions::register)
        }
        val reader = NonTransactionalPersistenceManager(JdbcConnectionProvider("reader", DatabaseType.SQLITE, registered, graphName = graph), "reader", DatabaseType.SQLITE, SubtypeRegistry())
        assertEquals(listOf(ZONED.length.toLong()), reader.query(read))
    }

    // The write floor's shared scenarios, which each library runs alike. drivine4j keeps no record of a floor raised: it raises
    // the floor in the transaction immediately before each statement that needs it. So a floor and the write after it are
    // undone together, and each scenario holds by the floor the store has alone.

    private val zonedWrite = "CREATE (:E {at: datetime({year: 2024, month: 1, day: 1, timezone: 'Europe/Paris'})})"

    /** [work] on a connection of the graph [pm] speaks to, in a transaction, committed unless it [rolledBack]. */
    private fun transaction(rolledBack: Boolean = false, work: (org.drivine.connection.Connection) -> Unit) {
        val connection = SqliteTestDatabase.connections(pm).connect()
        try {
            connection.startTransaction()
            work(connection)
            if (rolledBack) connection.rollbackTransaction() else connection.commitTransaction()
        } finally {
            connection.release()
        }
    }

    private fun org.drivine.connection.Connection.cypher(text: String) = query(QuerySpecification.withStatement(CypherStatement(text)))
    private fun org.drivine.connection.Connection.sql(text: String) = query(QuerySpecification.withStatement(sqlStatement(text)))

    private fun zonedRows(): Long = pm.query(QuerySpecification.withStatement(CypherStatement("MATCH (e:E) RETURN count(e)")).transform(Long::class.java)).single()

    private val raised get() = setOf("${graph}_floor", "${graph}_floor_nu", "${graph}_floor_eu")

    @Test
    fun `a zoned write rolled back to a savepoint, then another, commits with the floor`() {
        transaction { c ->
            c.sql("SAVEPOINT s"); c.cypher(zonedWrite); c.sql("ROLLBACK TO s"); c.sql("RELEASE s")
            c.cypher(zonedWrite)
        }
        assertEquals(raised, floor())
        assertEquals(1L, zonedRows())
    }

    @Test
    fun `a zoned write rolled back to a savepoint, and nothing after it, commits no floor, and the next zoned write raises it`() {
        transaction { c -> c.sql("SAVEPOINT s"); c.cypher(zonedWrite); c.sql("ROLLBACK TO s"); c.sql("RELEASE s") }
        assertEquals(emptySet(), floor())
        assertEquals(0L, zonedRows())
        cypher(zonedWrite)
        assertEquals(raised, floor())
    }

    @Test
    fun `a transaction that drops the graph's tables after a zoned write commits, as nothing runs at its commit`() {
        val other = "wfloor_dropped"
        val dropped = SqliteTestDatabase.graphManager(other)
        val connection = SqliteTestDatabase.connections(dropped).connect()
        try {
            connection.startTransaction()
            connection.cypher(zonedWrite)
            listOf("${other}_floor", "${other}_node", "${other}_edge").forEach { connection.sql("DROP TABLE IF EXISTS $it") }
            connection.commitTransaction()
        } finally {
            connection.release()
        }
        assertEquals(emptyList(), dropped.query(QuerySpecification.withStatement(sqlStatement("SELECT name FROM sqlite_master WHERE name = '${other}_node'")).transform(String::class.java)))
        org.drivine.backend.sqlite.SqliteGraph(other).ensure(dropped)
    }

    @Test
    fun `a zoned write rolled back leaves no floor`() {
        transaction(rolledBack = true) { c -> c.cypher(zonedWrite) }
        assertEquals(emptySet(), floor())
        assertEquals(0L, zonedRows())
    }

    @Test
    fun `a zoned write committed by the caller's own COMMIT leaves the floor, and the next raises it again harmlessly`() {
        val connection = SqliteTestDatabase.connections(pm).connect()
        try {
            connection.sql("BEGIN")
            connection.cypher(zonedWrite)
            connection.sql("COMMIT")
        } finally {
            connection.release()
        }
        assertEquals(raised, floor())
        cypher(zonedWrite)
        assertEquals(raised, floor())
        assertEquals(2L, zonedRows())
    }

    @Test
    fun `two graphs in one file each raise their own floor`() {
        val other = SqliteTestDatabase.graphManager("wfloor_other")
        SqliteTestDatabase.run("DROP TRIGGER IF EXISTS wfloor_other_floor_nu", "DROP TRIGGER IF EXISTS wfloor_other_floor_eu", "DROP TABLE IF EXISTS wfloor_other_floor")
        cypher(zonedWrite)
        assertEquals(raised, floor())
        assertEquals(emptyList(), other.query(QuerySpecification.withStatement(sqlStatement("SELECT name FROM sqlite_master WHERE name LIKE 'wfloor_other_floor%'")).transform(String::class.java)))
        other.query(QuerySpecification.withStatement(CypherStatement(zonedWrite)))
        assertEquals(3, other.query(QuerySpecification.withStatement(sqlStatement("SELECT name FROM sqlite_master WHERE name LIKE 'wfloor_other_floor%'")).transform(String::class.java)).size)
    }

    @Test
    fun `a value holds a zone only as a temporal tag's z, at any depth`() {
        assertTrue(SqliteWriteFloor.holdsZone(listOf("""{"a":[{"${'$'}t":"datetime","v":"2024-01-01T10:00:00+01:00","s":"1","z":"Europe/Paris"}]}""")))
        // A user's map with a key z, and a tag without one, are no zone.
        assertFalse(SqliteWriteFloor.holdsZone(listOf("""{"z":"Europe/Paris"}""")))
        assertFalse(SqliteWriteFloor.holdsZone(listOf("""{"${'$'}t":"datetime","v":"2024-01-01T10:00:00+01:00","s":"1"}""")))
        // A text that is no JSON, and values that are no text, are passed over.
        assertFalse(SqliteWriteFloor.holdsZone(listOf("\"z\" is not JSON {", 1L, null)))
    }
}
