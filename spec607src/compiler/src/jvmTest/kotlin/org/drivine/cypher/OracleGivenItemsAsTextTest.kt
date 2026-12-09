package org.drivine.cypher

import org.drivine.cypher.sql.OracleCypherCompiler
import org.drivine.cypher.sql.PostgresCypherCompiler
import org.junit.jupiter.api.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * liberation-data/drivine-cypher-spec#512: on Oracle, an `IN` of items given, each null, a number, a truth value or a short
 * text, compares each with the value as `JSON_SERIALIZE`'s text, not as JSON, which Oracle 23.26.4 sorted in a join for a value
 * a `WITH` binds and failed past 32 KB (ORA-40180). What each store gives is the spec's, in `writes.yaml`.
 */
class OracleGivenItemsAsTextTest {

    private val oracle = OracleCypherCompiler("g")

    private fun sql(cypher: String, parameters: Map<String, Any?>) = oracle.compile(cypher, parameters).sql

    @Test
    fun `short items given are compared as text, over a WITH and a property alike`() {
        listOf(
            "MATCH (n) WITH n.t AS t WHERE t IN \$list RETURN count(*)",
            "MATCH (n) WHERE n.t IN \$list RETURN count(*)",
            "MATCH (n) WHERE n.t IN ['abc', 5, null] RETURN count(*)",
        ).forEach { cypher ->
            val sql = sql(cypher, mapOf("list" to listOf("abc", 5L, null)))
            assertTrue(Regex("""JSON_SERIALIZE\(i\d+\.item RETURNING VARCHAR2\(4000\)\) = JSON_SERIALIZE\(""").containsMatchIn(sql), "$cypher:\n$sql")
            assertTrue("RETURNING VARCHAR2(4000) NULL ON ERROR)" in sql, "$cypher:\n$sql")
        }
    }

    @Test
    fun `an item whose text could be past 4,000 bytes is compared as JSON, as before`() {
        val sql = sql("MATCH (n) WITH n.t AS t WHERE t IN \$list RETURN count(*)", mapOf("list" to listOf("a".repeat(700), "b")))
        assertFalse("JSON_SERIALIZE(i" in sql, sql)
        assertTrue(Regex("""i\d+\.item = """).containsMatchIn(sql), sql)
    }

    @Test
    fun `the fallback starts at an item whose escaped text could be past 4,000 bytes`() {
        val cypher = "MATCH (n) WITH n.t AS t WHERE t IN \$list RETURN count(*)"
        assertTrue("JSON_SERIALIZE(i" in sql(cypher, mapOf("list" to listOf("a".repeat(666)))))
        assertFalse("JSON_SERIALIZE(i" in sql(cypher, mapOf("list" to listOf("a".repeat(667)))))
    }

    @Test
    fun `an infinity, or a text JSON_SERIALIZE writes NaN or one as, is compared as JSON, as before`() {
        // Plain JSON_SERIALIZE writes a BINARY_DOUBLE NaN or infinity as the text "Nan", "Inf" or "-Inf": as text, a stored
        // 'Inf' would be in [Infinity], and a stored NaN or infinity in ['Nan'] or ['Inf'].
        for (item in listOf<Any>(Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY, "Nan", "Inf", "-Inf")) {
            val sql = sql("MATCH (n) WHERE n.t IN \$list RETURN count(*)", mapOf("list" to listOf(item, "b")))
            assertFalse("JSON_SERIALIZE(i" in sql, "$item:\n$sql")
            assertTrue(Regex("""i\d+\.item = """).containsMatchIn(sql), "$item:\n$sql")
        }
        assertTrue("JSON_SERIALIZE(i" in sql("MATCH (n) WHERE n.t IN \$list RETURN count(*)", mapOf("list" to listOf("Infinity", "NaN", 1.5))))
    }

    @Test
    fun `the other stores compare as before`() {
        val sql = PostgresCypherCompiler("g").compile("MATCH (n) WITH n.t AS t WHERE t IN \$list RETURN count(*)", mapOf("list" to listOf("abc"))).sql
        assertFalse("JSON_SERIALIZE" in sql, sql)
    }
}
