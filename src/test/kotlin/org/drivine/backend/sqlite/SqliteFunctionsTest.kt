package org.drivine.backend.sqlite

import org.junit.jupiter.api.Test
import java.lang.reflect.Modifier
import java.sql.DriverManager
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.drivine.cypher.store.SqliteFunctions as Shared

/**
 * The compiler names the functions its SQL calls on SQLite ([Shared]), and drivine4j registers them ([SqliteFunctions.register]):
 * a name the compiler gains when the pin moves fails here, not in the first statement that calls it.
 */
class SqliteFunctionsTest {

    @Test
    fun `every function the compiler's SQL calls is registered on a connection`() {
        val names = Shared::class.java.declaredFields
            .filter { Modifier.isStatic(it.modifiers) && it.type == String::class.java }
            .map { it.get(null) as String }
            .toSet()
        assertTrue(names.size > 20, "Found only $names in the compiler's SqliteFunctions")
        val registered = DriverManager.getConnection("jdbc:sqlite::memory:").use { connection ->
            SqliteFunctions.register(connection)
            connection.createStatement().executeQuery("SELECT name FROM pragma_function_list").use { rows ->
                generateSequence { if (rows.next()) rows.getString(1) else null }.toSet()
            }
        }
        assertEquals(emptySet(), names - registered, "Functions the compiler calls that SqliteFunctions.register doesn't register")
    }

    @Test
    fun `toLower and toUpper are the module's, as Java's ROOT locale and Neo4j's JVM have them`() {
        // On every connection the data source opens: drivine4j has no lower or upper of its own (spec v0.70.0).
        SqliteDataSource(":memory:").connection.use { connection ->
            fun one(sql: String) = connection.createStatement().executeQuery(sql).use { it.next(); it.getString(1) }
            assertEquals("SS", one("SELECT ${SqliteFunctions.UPPER}('ß')"))
            assertEquals("FI", one("SELECT ${SqliteFunctions.UPPER}('ﬁ')"))
            assertEquals("οδος και", one("SELECT ${SqliteFunctions.LOWER}('ΟΔΟΣ ΚΑΙ')"))
            assertEquals("i\u0307stanbul", one("SELECT ${SqliteFunctions.LOWER}('İstanbul')"))
            // Unicode 16, newer than JDK 21's own tables: the module's answer whatever JDK runs it.
            assertEquals("\u0264", one("SELECT ${SqliteFunctions.LOWER}('\uA7CB')"))
            assertEquals("\uA7CB", one("SELECT ${SqliteFunctions.UPPER}('\u0264')"))
            assertEquals(null, one("SELECT ${SqliteFunctions.LOWER}(NULL)"))
        }
    }
}
