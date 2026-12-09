package org.drivine.cypher

import org.drivine.cypher.sql.OracleCypherCompiler
import org.drivine.cypher.sql.PostgresCypherCompiler
import org.drivine.cypher.sql.SqliteCypherCompiler
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import java.math.BigInteger

/**
 * `id(n) IN` a list the statement gives, where the row must pass it, is decided by the key's test alone where each item is a
 * whole number or null: the list's own comparison beside it read the list again for each row the key kept, quadratic in the
 * list (drivine-cypher-spec#477). A float, a text or another kind keeps it.
 */
class IdInListTest {
    private val compilers = listOf(PostgresCypherCompiler("g"), OracleCypherCompiler("g"), SqliteCypherCompiler("g"))

    /** How many times [sql] reads a list's items: the key's test, and the comparison where it stands. */
    private fun reads(sql: String) = Regex("""\b(?:json_each|jsonb_array_elements|JSON_TABLE)\(""").findAll(sql).count()

    /** Whether [sql] tests a node's key against a list's items, beside or in place of the comparison. */
    private fun keyed(sql: String) = Regex("""nid IN \(SELECT""").containsMatchIn(sql)

    private fun sql(compiler: Any, cypher: String, l: List<Any?>, x: Any? = null) = mapOf("l" to l, "x" to x).let { p ->
        when (compiler) {
            is PostgresCypherCompiler -> compiler.compile(cypher, p).sql
            is OracleCypherCompiler -> compiler.compile(cypher, p).sql
            else -> (compiler as SqliteCypherCompiler).compile(cypher, p).sql
        }
    }

    @Test
    fun `a list of whole numbers and nulls is read once, by the key`() {
        listOf(listOf(1L, 2L, 3L), listOf(1L, null), listOf<Any?>(null), emptyList(), listOf(Long.MAX_VALUE, -1L)).forEach { l ->
            compilers.forEach { c ->
                // Read once, and by the key, not by the comparison alone.
                sql(c, "MATCH (a:P) WHERE id(a) IN \$l RETURN a", l).let { assertEquals(1, reads(it), "$c $l"); assertTrue(keyed(it), "$c $l") }
                assertEquals(1, reads(sql(c, "MATCH (a:P) WHERE elementId(a) IN \$l RETURN a", l)), "$c $l")
                assertEquals(2, reads(sql(c, "MATCH (a:P)-[r]->(b) WHERE id(a) IN \$l AND id(b) IN \$l RETURN count(r)", l)), "$c $l")
            }
        }
        compilers.forEach { c -> assertEquals(1, reads(sql(c, "MATCH (a:P) WHERE id(a) IN [1, 2, null] RETURN a", emptyList()))) }
        // A literal list whose item is a parameter is decided by that parameter's value.
        compilers.forEach { c -> assertEquals(1, reads(sql(c, "MATCH (a:P) WHERE id(a) IN [\$x, 2] RETURN a", emptyList(), 1L)), "$c") }
    }

    @Test
    fun `a float, a text or another kind keeps the list's comparison`() {
        listOf(listOf(1.0, 2L), listOf("1", 2L), listOf(true, 2L), listOf(listOf(1L), 2L), listOf(BigInteger.TWO.pow(64), 2L)).forEach { l ->
            compilers.forEach { c -> assertEquals(2, reads(sql(c, "MATCH (a:P) WHERE id(a) IN \$l RETURN a", l)), "$c $l") }
        }
        compilers.forEach { c -> assertEquals(2, reads(sql(c, "MATCH (a:P) WHERE id(a) IN [1, 2.0] RETURN a", emptyList()))) }
        compilers.forEach { c -> assertEquals(2, reads(sql(c, "MATCH (a:P) WHERE id(a) IN [\$x, 2] RETURN a", emptyList(), 1.5)), "$c") }
    }

    @Test
    fun `where the row needn't pass it, the IN is compared as before`() {
        compilers.forEach { c ->
            listOf(
                "MATCH (a:P) WHERE NOT id(a) IN \$l RETURN a",
                "MATCH (a:P) WHERE id(a) IN \$l OR a.k = 1 RETURN a",
                "MATCH (a:P) RETURN id(a) IN \$l",
            ).forEach { cypher ->
                val sql = sql(c, cypher, listOf(1L, 2L))
                assertEquals(1, reads(sql), "$c $cypher")
                assertFalse(keyed(sql), "$c $cypher")
            }
        }
    }
}
