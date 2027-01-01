package org.drivine.sqlite

import org.drivine.backend.sqlite.SqliteWriteFloor
import org.drivine.query.CypherStatement
import org.drivine.query.QuerySpecification
import org.drivine.query.sqlStatement
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.sql.DriverManager
import java.sql.SQLException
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
    fun `SQL that binds a temporal tag holding a zone, as a save's plan does, raises the floor`() {
        val plan = """[{"op":"node","props":{"at":{"${'$'}t":"datetime","v":"2024-01-01T10:00:00+01:00","s":"10000020240101090000000000000068400 Europe/Paris","z":"Europe/Paris"}}}]"""
        pm.query(QuerySpecification.withStatement(sqlStatement("SELECT length(\$plan)")).bind(mapOf("plan" to plan)).transform(Long::class.java))
        assertEquals(setOf("${graph}_floor", "${graph}_floor_nu", "${graph}_floor_eu"), floor())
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
