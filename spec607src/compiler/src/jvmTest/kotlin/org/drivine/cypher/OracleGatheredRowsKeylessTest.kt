package org.drivine.cypher

import org.drivine.cypher.sql.OracleCypherCompiler
import org.junit.jupiter.api.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Where a statement that writes gathers a projection's rows into the procedure's rows (`cy_rows`), as JSON, no query after
 * reads the number keys (drivine-cypher-spec#309) of its items: the projection works out none, as a `CALL { … }`'s `RETURN`
 * or a `WITH` before a write, and stays one row read in the query that reads it.
 */
class OracleGatheredRowsKeylessTest {

    private val compiler = OracleCypherCompiler("g")

    private fun keyColumns(sql: String) = Regex("""\bc\d+k\d+\b""").findAll(sql).map { it.value }.toSet()

    @Test
    fun aWritingCallsReturnGathersNoKeys() {
        val sql = compiler.compile("MATCH (n:CyLoop) CALL (n) { SET n.y = n.i RETURN n.i AS j } RETURN count(j)", emptyMap()).sql
        assertTrue(keyColumns(sql).isEmpty(), sql)
        assertTrue(
            Regex("""SELECT /\*\+ CARDINALITY\((r\d+) 1\) \*/ JSON\(JSON_QUERY\(JSON_SERIALIZE\(JSON_TRANSFORM\(n\d+\.props, KEEP '\$\.i'\)[^\n]*\n\s*r\d+\.item_no AS o1\n""")
                .containsMatchIn(sql),
            sql,
        )
    }

    @Test
    fun aWithBeforeAWriteGathersNoKeys() {
        for (cypher in listOf(
            "MATCH (n:CyLoop) WITH n, n.i AS j SET n.y = j RETURN count(*)",
            // After the write, k is read from the row's JSON.
            "MATCH (n:K) WITH n, n.k AS k SET n.y = 1 RETURN k = 0",
            "MATCH (n:CyLoop) CALL (n) { WITH n, n.i AS j SET n.y = j RETURN j } RETURN count(j)",
        )) {
            val sql = compiler.compile(cypher, emptyMap()).sql
            assertTrue(keyColumns(sql).isEmpty(), "$cypher: $sql")
        }
    }

    @Test
    fun aWithReadInSqlAfterKeepsItsKeys() {
        // The MATCH after the WITH reads j in the query, by its keys: they stay.
        val sql = compiler.compile("MATCH (n:CyLoop) WITH n, n.i AS j MATCH (m:CyLoop) WHERE m.i < j SET m.y = 1 RETURN count(*)", emptyMap()).sql
        assertFalse(keyColumns(sql).isEmpty(), sql)
    }
}
