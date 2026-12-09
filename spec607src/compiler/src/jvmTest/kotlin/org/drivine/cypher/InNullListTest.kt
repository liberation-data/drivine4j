package org.drivine.cypher

import org.drivine.cypher.sql.OracleCypherCompiler
import org.drivine.cypher.sql.PostgresCypherCompiler
import org.drivine.cypher.sql.SqliteCypherCompiler
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * `x IN s` read by a WHERE, where `s` may be JSON's null (written, or a map's entry given): null, which keeps no row by it or
 * by its NOT, as Neo4j has it (drivine-cypher-spec#460). Oracle's lax `JSON_TABLE` read JSON's null as a list of one null, which
 * a null value was equal to, and kept the row; Postgres's `jsonb_array_elements` refused it as a scalar. So on those two the list
 * is tested for it before its elements are read; SQLite's `json_each` gives none, and its SQL is as it was. A list the statement
 * writes, or a property read from the store, which is SQL's null where it is not there, is read as before.
 */
class InNullListTest {
    private val guard = Regex("""THEN NULL ELSE \(*EXISTS""")

    private fun oracle(cypher: String, p: Map<String, Any?> = emptyMap()) = OracleCypherCompiler("g", nullsEqualStored = true, eraStored = true).compile(cypher, p).sql
    private fun postgres(cypher: String, p: Map<String, Any?> = emptyMap()) = PostgresCypherCompiler("g").compile(cypher, p).sql
    private fun sqlite(cypher: String, p: Map<String, Any?> = emptyMap()) = SqliteCypherCompiler("g").compile(cypher, p).sql

    @Test
    fun `a list that may be JSON's null is tested for it before its elements are read, on Oracle and Postgres`() {
        listOf(
            "WITH null AS x, null AS s WHERE x IN s RETURN 1" to emptyMap<String, Any?>(),
            "WITH 1 AS x, null AS s WHERE x IN s RETURN 1" to emptyMap(),
            "WITH null AS x, \$m.s AS s WHERE x IN s RETURN 1" to mapOf("m" to mapOf("s" to null)),
            "WITH 1 AS x, \$m.s AS s WHERE x IN s RETURN 1" to mapOf("m" to mapOf("s" to null)),
        ).forEach { (cypher, p) ->
            assertTrue(guard.containsMatchIn(oracle(cypher, p)), "oracle: $cypher")
            assertTrue(guard.containsMatchIn(postgres(cypher, p)), "postgres: $cypher")
            assertFalse(guard.containsMatchIn(sqlite(cypher, p)), "sqlite: $cypher")
        }
    }

    @Test
    fun `on Oracle a number is compared with the items by its keys inside the test, which is made once`() {
        // A number past 1e126 is compared by its double and exact key (drivine-cypher-spec#309) where the list is no null, by IN and
        // by its NOT alike, and the list is tested once, not again around the comparison the keys are read for.
        listOf(
            "MATCH (n:K) WITH n, CASE WHEN n.i = 1 THEN null ELSE [1e200] END AS s WHERE n.k IN s RETURN n.i",
            "MATCH (n:K) WITH n, CASE WHEN n.i = 1 THEN null ELSE [1e200] END AS s WHERE NOT n.k IN s RETURN n.i",
            "MATCH (n:K) WITH n, \$m.s AS s WHERE n.k IN s RETURN n.i",
        ).forEach { cypher ->
            val sql = oracle(cypher, mapOf("m" to mapOf("s" to null)))
            val tested = Regex("""CASE WHEN NVL\(JSON_VALUE\((w\d+\.c\d+), '\$\.type\(\)'\), 'null'\) = 'null' THEN NULL""").findAll(sql).toList()
            assertEquals(1, tested.size, "oracle: $cypher\n$sql")
            val after = sql.substring(tested.single().range.last)
            assertTrue("RETURNING BINARY_DOUBLE" in after && "> 9007199254740992" in after, "oracle: $cypher\n$sql")
        }
    }

    @Test
    fun `a list written or a property read from the store is read as before`() {
        listOf(
            "WITH 1 AS x WHERE x IN [1, 2] RETURN 1",
            "MATCH (n:T) WHERE 1 IN n.s RETURN n",
            "MATCH (n:T) WITH n.x AS x WHERE x IN [1] RETURN x",
        ).forEach { cypher ->
            assertFalse(guard.containsMatchIn(oracle(cypher)), "oracle: $cypher")
            assertFalse(guard.containsMatchIn(postgres(cypher)), "postgres: $cypher")
        }
    }
}
