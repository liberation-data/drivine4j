package org.drivine.cypher

import org.drivine.cypher.sql.OracleCypherCompiler
import org.drivine.cypher.sql.PostgresCypherCompiler
import org.drivine.cypher.sql.SqliteCypherCompiler
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import kotlin.test.assertEquals

/**
 * drivine4j#566, drivine-cypher-spec#54: a list index given as a parameter whose value is a list or a map, and a list given
 * as a parameter indexed by a parameter of another kind, compiled and gave null, or on SQLite an item, where Neo4j refuses
 * each when it plans the statement. The statement is compiled for each call, so each parameter's kind is its value's: each
 * SQL store refuses it as it compiles (refusals.yaml, "Index of another kind"). A float index of 1.0 is refused too, as
 * Neo4j refuses it, where Oracle and SQLite read item 1; YAML can't carry it to every library, so it is pinned here.
 */
class IndexOfParameterKindTest {

    private val compilers = listOf(PostgresCypherCompiler("g"), OracleCypherCompiler("g"), SqliteCypherCompiler("g"))

    private fun refused(cypher: String, parameters: Map<String, Any?>): List<String> = compilers.map { compiler ->
        assertThrows<CompilerException>("${compiler::class.simpleName}: $cypher $parameters") { compiler.compile(cypher, parameters) }.message!!
    }

    private val list = listOf(1L, 2L, 3L)

    @Test
    fun `a list or a map given as the index of a list is refused`() {
        refused("RETURN [1, 2, 3][\$i]", mapOf("i" to listOf(1L))).forEach { assertEquals("A list is indexed by an integer, not a list, as in Neo4j.", it) }
        refused("RETURN [1, 2, 3][\$i]", mapOf("i" to mapOf("a" to 1L))).forEach { assertEquals("A list is indexed by an integer, not a map, as in Neo4j.", it) }
    }

    @Test
    fun `a list given as a parameter is refused an index of another kind`() {
        val kinds = mapOf<Any, String>("1" to "a text", true to "a truth value", 1.7 to "a float", 1.0 to "a float", listOf(1L) to "a list", mapOf("a" to 1L) to "a map")
        kinds.forEach { (index, noun) ->
            refused("RETURN \$l[\$i]", mapOf("l" to list, "i" to index)).forEach { assertEquals("A list is indexed by an integer, not $noun, as in Neo4j.", it, "i: $index") }
        }
    }

    @Test
    fun `a list given as a parameter is read by an integer one`() {
        compilers.forEach { it.compile("RETURN \$l[\$i]", mapOf("l" to list, "i" to 1L)) }
    }
}
