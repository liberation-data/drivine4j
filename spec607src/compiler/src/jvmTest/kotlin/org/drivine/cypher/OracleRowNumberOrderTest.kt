package org.drivine.cypher

import com.fasterxml.jackson.databind.ObjectMapper
import org.drivine.cypher.api.CompileJson
import org.drivine.cypher.oracle.Oracle
import org.drivine.cypher.sql.OracleCypherCompiler
import org.junit.jupiter.api.Test
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Oracle numbers a window's rows only in an order of its own: `ROW_NUMBER() OVER ()` is refused (ORA-30485). A `DISTINCT` kept
 * by its items' values whose rows come in no order seen is a GROUP BY of its items, and numbers none; where their order is
 * seen, it numbers them in that order (drivine-cypher-spec#547).
 */
class OracleRowNumberOrderTest {

    private val json = ObjectMapper()

    /** The spec's files, as the test's resources hold them. */
    private val spec = File(requireNotNull(javaClass.getResource("/cypher/queries.yaml")) { "No spec file cypher/queries.yaml" }.toURI()).parentFile

    @Test
    fun `no Oracle statement of the corpus numbers rows in a window with no order`() {
        val statements = Oracle.corpusRequests(spec).mapNotNull { request ->
            val read = runCatching { json.readTree(request) }.getOrNull()?.takeIf { it.isObject } ?: return@mapNotNull null
            if (read["store"]?.textValue() != "oracle" || !read.has("cypher")) return@mapNotNull null
            val sql = json.readTree(CompileJson.compile(request))["sql"]?.textValue() ?: return@mapNotNull null
            read["cypher"].textValue() to sql
        }
        assertTrue(statements.size > 1_000, "${statements.size} statements on Oracle")
        // Some are kept distinct by value, so the scan reads the paths that group their rows.
        assertTrue(statements.count { (cypher, sql) -> "DISTINCT" in cypher && " IS NOT NULL THEN CASE WHEN MIN(" in sql } > 10, "statements kept distinct by value")
        assertEquals(emptyList(), statements.filter { (_, sql) -> "ROW_NUMBER() OVER ()" in sql }.map { it.first }.take(20))
    }

    @Test
    fun `a DISTINCT kept by value numbers no rows where no order is seen, and in their order where it is`() {
        val compiler = OracleCypherCompiler("g")
        listOf(
            "MATCH (n:K) RETURN DISTINCT n.k",
            "UNWIND [1, 1, 2] AS i CALL (i) { MATCH (n:K) WHERE n.i = i WITH DISTINCT n.k AS k RETURN k } RETURN i, k",
            "MATCH (n:K) CALL (n) { RETURN n.k AS k UNION RETURN n.j AS k } WITH DISTINCT k RETURN count(*)",
            "MATCH (n:K) RETURN COUNT { MATCH (m:K) RETURN DISTINCT m.k }",
        ).forEach { cypher ->
            val sql = compiler.compile(cypher).sql
            assertTrue(" IS NOT NULL THEN CASE WHEN MIN(" in sql, "$cypher\n$sql")
            // A CALLed UNION whose item may be a list or a map numbers its own rows by their keys (drivine-cypher-spec#582); the
            // DISTINCT after it, none.
            assertTrue(!Regex("""ROW_NUMBER\(\) OVER \((?!PARTITION BY .* ORDER BY u\.part, u\.n\) AS rn)""").containsMatchIn(sql) && "ROWNUM AS rn" !in sql, "$cypher\n$sql")
        }
        listOf(
            "MATCH (n:K) WITH n ORDER BY n.i WITH DISTINCT n.k AS k SKIP 1 LIMIT 2 RETURN k",
            "MATCH (n:K) WITH n ORDER BY n.i RETURN DISTINCT n.k LIMIT 3",
        ).forEach { cypher ->
            val sql = compiler.compile(cypher).sql
            assertTrue("AS c1g1" in sql && "ROW_NUMBER() OVER (ORDER BY " in sql && "ROW_NUMBER() OVER ()" !in sql, "$cypher\n$sql")
        }
    }
}
