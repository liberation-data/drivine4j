package org.drivine.cypher

import org.drivine.cypher.sql.SqliteCypherCompiler
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

/** `toInteger` of a truth value is 1 or 0, as Neo4j gives it. What each store gives is the spec's, in `queries.yaml`: this is SQLite's, in memory. */
class ToIntegerOfTruthTest {

    private fun sqlite(cypher: String): String = SqliteHost.connection().use { c ->
        c.createStatement().use { s ->
            s.executeQuery(SqliteCypherCompiler("g").compile(cypher).sql).use { r -> generateSequence { if (r.next()) r.getString(1) ?: "null" else null }.toList().toString() }
        }
    }

    @Test
    fun `a truth value is one or zero`() {
        for ((cypher, expected) in listOf(
            "UNWIND [true, false, 'true', 'x', 2.7, '3', null] AS x RETURN toInteger(x)" to "[1, 0, null, null, 2, 3, null]",
            "RETURN toInteger(true)" to "[1]",
            "RETURN toInteger(1 = 2)" to "[0]",
            // Where the statement may work NaN out.
            "UNWIND [true, false, 1.0] AS x RETURN toInteger(x) + toInteger(0.0 / toFloat('0'))" to "[1, 0, 1]",
        )) assertEquals(expected, sqlite(cypher), cypher)
    }
}
