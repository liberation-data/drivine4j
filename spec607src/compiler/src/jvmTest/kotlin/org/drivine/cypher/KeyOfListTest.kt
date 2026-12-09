package org.drivine.cypher

import org.drivine.cypher.sql.OracleCypherCompiler
import org.drivine.cypher.sql.PostgresCypherCompiler
import org.drivine.cypher.sql.SqliteCypherCompiler
import org.junit.jupiter.api.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * A text key of a list is null on the SQL stores, where Neo4j fails it (drivine-cypher-spec#488). Oracle's lax path `'$.a'` read
 * into a list's items, so a key of a list of one map gave that map's entry; so there a key read of a value that may be a list is
 * tested for an object first. Not where the statement makes the value a map, nor where each row it is given holds a map there,
 * so a bulk write of rows given is compiled as it was, nor of a property a node stores, which is never a map nor a list of maps.
 * Postgres's `->` and SQLite's `->` read nothing of a list, and are as they were.
 */
class KeyOfListTest {
    // The test of an object before a key's read, as each read starts: not before a temporal value's tag's, JSON_VALUE of $t.
    private val guard = Regex("""\.type\(\)'\) = 'object' THEN (CASE|JSON_QUERY|COALESCE|JSON\()""")

    private fun oracle(cypher: String, p: Map<String, Any?>) = OracleCypherCompiler("g", nullsEqualStored = true, eraStored = true).compile(cypher, p).sql
    private fun postgres(cypher: String, p: Map<String, Any?>) = PostgresCypherCompiler("g").compile(cypher, p).sql
    private fun sqlite(cypher: String, p: Map<String, Any?>) = SqliteCypherCompiler("g").compile(cypher, p).sql

    private val listOfOne = mapOf("p" to mapOf("l" to listOf(mapOf("a" to 1))))
    private val rowsWithAList = mapOf("rows" to listOf(listOf(mapOf("a" to 1)), mapOf("a" to 2)))
    private val rowsHoldingAList = mapOf("rows" to listOf(mapOf("a" to listOf(mapOf("b" to 1))), mapOf("a" to mapOf("b" to 2))))

    @Test
    fun `a key of a value that may be a list is read only of an object, on Oracle`() {
        listOf(
            "UNWIND [[{a: 1}], {a: 2}] AS x RETURN x['a']" to emptyMap<String, Any?>(),
            "UNWIND [[{a: 1}], {a: 2}] AS x RETURN x[\$k]" to mapOf("k" to "a"),
            "UNWIND [[{a: 1}], {a: 2}] AS x RETURN x.a" to emptyMap(),
            "UNWIND [[{a: 1}], {a: 2}] AS x WITH x WHERE x.a = 1 RETURN count(*)" to emptyMap(),
            // In an aggregate's argument, compiled with no value bound, and in a grouping key.
            "UNWIND [[{a: 1}], {a: 2}] AS x RETURN sum(x.a), collect(x['a'])" to emptyMap(),
            "UNWIND [[{a: 1}], {a: 2}] AS x RETURN x.a, count(*)" to emptyMap(),
            "RETURN \$p.l['a']" to listOfOne,
            "RETURN \$p.l.a" to listOfOne,
            "UNWIND \$rows AS x RETURN x.a" to rowsWithAList,
            // A key of a key of rows given that are maps, where the first key is a list of one map in a row.
            "UNWIND \$rows AS t RETURN t.a.b" to rowsHoldingAList,
            "UNWIND \$rows AS t WITH t.a AS u RETURN u.b" to rowsHoldingAList,
            // A temporal field's name read of a value that is no temporal value, and a map projection's key.
            "UNWIND [[{year: 1}], {year: 2}] AS x RETURN x.year" to emptyMap(),
            "UNWIND [[{a: 1}], {a: 2}] AS x RETURN x {.a}" to emptyMap(),
        ).forEach { (cypher, p) ->
            assertTrue(guard.containsMatchIn(oracle(cypher, p)), "oracle: $cypher")
            assertFalse(guard.containsMatchIn(postgres(cypher, p)), "postgres: $cypher")
            assertFalse(guard.containsMatchIn(sqlite(cypher, p)), "sqlite: $cypher")
        }
    }

    @Test
    fun `the identity a key of a value holding a node keeps beside it is read only of an object, on Oracle`() {
        // v is a list of one map holding n, or a map: its key's identity, which `v.a = n` compares, was the map's entry's.
        val sql = oracle("MATCH (n:T) WITH n, CASE WHEN n.x THEN [{a: n}] ELSE {a: n} END AS v RETURN v.a = n", emptyMap())
        val identity = Regex("""THEN \w+\.v2 ELSE (.*?) END FROM""").find(sql)?.groupValues?.get(1) ?: error("no identity read: $sql")
        assertTrue(identity.startsWith("CASE WHEN JSON_VALUE(") && "'\$.type()') = 'object' THEN JSON_QUERY(" in identity, identity)
    }

    @Test
    fun `a key of a map the statement makes, of rows given that are maps, or of a node or a property it stores is read as before`() {
        val rows = mapOf("rows" to listOf(mapOf("a" to 1), null, mapOf("a" to 2)))
        listOf(
            "WITH {a: 1} AS m RETURN m.a" to emptyMap<String, Any?>(),
            "UNWIND \$rows AS t RETURN t.a" to rows,
            "UNWIND \$rows AS t RETURN sum(t.a)" to rows,
            "UNWIND \$rows AS t CREATE (:T {a: t.a})" to rows,
            "UNWIND \$rows AS t RETURN t['a']" to rows,
            "UNWIND \$rows AS t RETURN t.year" to rows,
            "UNWIND \$rows AS t CREATE (:T {y: t.year})" to rows,
            "UNWIND \$rows AS t RETURN t {.a}" to rows,
            "UNWIND \$rows AS t CREATE (n:T) SET n = t {.a}" to rows,
            "UNWIND [{a: date()}, {a: date()}] AS x RETURN x.a" to emptyMap(),
            "RETURN \$p.a" to mapOf("p" to mapOf("a" to 1)),
            "MATCH (n:T) RETURN n.a" to emptyMap(),
            "MATCH (n:T) RETURN n.m.a" to emptyMap(),
            "MATCH ()-[r:R]->() RETURN r.m.a" to emptyMap(),
        ).forEach { (cypher, p) -> assertFalse(guard.containsMatchIn(oracle(cypher, p)), "oracle: $cypher") }
    }
}
