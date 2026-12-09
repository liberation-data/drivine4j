package org.drivine.cypher

import org.drivine.cypher.sql.OracleCypherCompiler
import org.junit.jupiter.api.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * On Oracle, a `+` whose sides the statement gives or makes as texts is the texts put together, or null where either is
 * null, with no sum of numbers or lists beside it (drivine-cypher-spec#519): the whole sum read each side again for each of
 * them, and over `toString()` of aggregates of a moved moment Oracle took over a minute to plan it, where now it takes about
 * four seconds. A side that may be a number or a list, a property, a parameter given as one or a list written, is summed as
 * any value is, as before.
 */
class OracleTextSumTest {
    private fun oracle(cypher: String, parameters: Map<String, Any?> = emptyMap()) =
        OracleCypherCompiler("g", nullsEqualStored = true, eraStored = true).compile(cypher, parameters).sql

    /** Whether [sql] holds the sum of numbers or lists beside the texts: its join of two lists, which nothing else writes. */
    private fun anySum(sql: String) = LIST_JOIN in sql

    private companion object {
        const val LIST_JOIN = "'\$[*][*]' RETURNING JSON WITH ARRAY WRAPPER"
    }

    @Test
    fun `texts the statement gives or makes are put together as texts alone`() {
        listOf(
            "UNWIND ['a', 'a', 'b'] AS i RETURN i + 'x'" to emptyMap(),
            "UNWIND range(1, 3) AS i RETURN 'value ' + toString(i)" to emptyMap(),
            "RETURN \$a + 'b'" to mapOf("a" to "x"),
            "MATCH (n:T) RETURN toLower(n.name) + toUpper(n.name)" to emptyMap(),
            // In a procedure, which reads each parameter from the one object it takes.
            "CREATE (n:T {name: \$a + 'b'}) RETURN n.name" to mapOf("a" to "x"),
        ).forEach { (cypher, parameters) ->
            val sql = oracle(cypher, parameters)
            assertFalse(anySum(sql), cypher)
            assertTrue("'string'" in sql, cypher)
        }
    }

    @Test
    fun `toString of the least and greatest of a moved moment are put together as texts alone`() {
        // The moved moment itself is any value's sum where the stored value is no moment, as a list: the texts add no sum of their own.
        val moved = "MATCH (n:CyTemporal) WITH n.born + duration('P1DT2H') AS x RETURN "
        fun sums(sql: String) = sql.split(LIST_JOIN).size - 1
        assertTrue(sums(oracle(moved + "[toString(min(x)), toString(max(x))]")) > 0)
        kotlin.test.assertEquals(sums(oracle(moved + "[toString(min(x)), toString(max(x))]")), sums(oracle(moved + "toString(min(x)) + ' ' + toString(max(x))")))
    }

    @Test
    fun `a side that may be a number or a list is summed as any value is`() {
        listOf(
            "MATCH (n:T) RETURN n.name + 'x'" to emptyMap(),
            "MATCH (n:T) RETURN 'x' + n.tags" to emptyMap(),
            "RETURN \$a + 'b'" to mapOf("a" to 1),
            "UNWIND [1, 'a'] AS i RETURN i + 'x'" to emptyMap(),
        ).forEach { (cypher, parameters) -> assertTrue(anySum(oracle(cypher, parameters)), cypher) }
    }
}
