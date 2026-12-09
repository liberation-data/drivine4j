package org.drivine.cypher

import org.drivine.cypher.api.CompileJson
import org.drivine.cypher.api.CypherCompiler
import org.drivine.cypher.api.GraphOptions
import org.drivine.cypher.api.IndexKind
import org.drivine.cypher.api.Store
import org.drivine.cypher.json.CypherJson
import org.drivine.cypher.store.OracleSql
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * liberation-data/drivine-cypher-spec#306: on Oracle, a lookup by an indexed property compares the expressions of the index the
 * store has, a uniqueness constraint's where it has one, else a range index's, and of no other: Oracle evaluated the other's as
 * a filter on each row the index gave. Where the kind isn't given, both, as before. The equality of the property is always
 * written beside them, so no comparison left out can keep a node that isn't equal.
 */
class OracleIndexKindTest {

    private val lookup = "MATCH (p:Person {born: \$b}) RETURN p.name"

    private fun sql(kinds: Set<Triple<String, String, IndexKind>>, indexed: Set<Pair<String, String>> = setOf("Person" to "born")): String =
        (CypherCompiler.compile(Store.ORACLE, GraphOptions("g", indexedProperties = indexed, indexKinds = kinds), lookup, mapOf("b" to 1907)) as org.drivine.cypher.api.Compiled).sql

    /** Whether [sql] compares a uniqueness constraint's expressions (its label and the property both tested) and a range index's. */
    private fun pairs(sql: String): Pair<Boolean, Boolean> {
        val unique = Regex("""CASE WHEN JSON_EXISTS\(n1\.labels, '\$\[\*\]\?\(@ == "Person"\)'\) AND JSON_EXISTS\(n1\.props, '\$\.born'\) THEN""").findAll(sql).count()
        val range = Regex("""CASE WHEN JSON_EXISTS\(n1\.labels, '\$\[\*\]\?\(@ == "Person"\)'\) THEN""").findAll(sql).count()
        return (unique > 0) to (range > 0)
    }

    /** The equality of the property itself, which every form writes. */
    private val equality = "JSON_VALUE(n1.props, '\$.born' RETURNING NUMBER NULL ON ERROR TYPE(STRICT)) = TO_NUMBER("

    @Test
    fun `a range index's expressions alone where the store has a range index, and a uniqueness constraint's where it has one`() {
        val range = sql(setOf(Triple("Person", "born", IndexKind.RANGE)))
        assertEquals<Pair<Boolean, Boolean>>(false to true, pairs(range), range)
        val unique = sql(setOf(Triple("Person", "born", IndexKind.UNIQUE)))
        assertEquals<Pair<Boolean, Boolean>>(true to false, pairs(unique), unique)
        listOf(range, unique).forEach { assertTrue(equality in it, it) }
    }

    @Test
    fun `a property with both a range index and a uniqueness constraint compares the constraint's, which Oracle reads through`() {
        val both = sql(setOf(Triple("Person", "born", IndexKind.RANGE), Triple("Person", "born", IndexKind.UNIQUE)))
        assertEquals<Pair<Boolean, Boolean>>(true to false, pairs(both), both)
        assertTrue(equality in both, both)
    }

    @Test
    fun `with no kind given both are compared, as before, and the SQL is shorter with one`() {
        val unknown = sql(emptySet())
        assertEquals<Pair<Boolean, Boolean>>(true to true, pairs(unknown), unknown)
        // A kind for another label or property changes nothing here.
        assertEquals(unknown, sql(setOf(Triple("Movie", "born", IndexKind.RANGE), Triple("Person", "name", IndexKind.UNIQUE))))
        assertTrue(sql(setOf(Triple("Person", "born", IndexKind.RANGE))).length < unknown.length * 2 / 3)
    }

    @Test
    fun `a property given only with its kind is indexed`() {
        assertEquals<Pair<Boolean, Boolean>>(false to true, pairs(sql(setOf(Triple("Person", "born", IndexKind.RANGE)), indexed = emptySet())))
    }

    @Test
    fun `a request gives each kind as the third item of an indexed property, a property twice for two`() {
        fun request(indexed: String) = CompileJson.compile(
            """{"store": "oracle", "graph": {"name": "g", "indexedProperties": $indexed}, "cypher": ${CypherJson.writeValueAsString(lookup)}, "parameters": {"b": 1907}}""",
        ).let { CypherJson.readTree(it)["sql"]?.textValue() ?: error(it) }
        assertEquals<Pair<Boolean, Boolean>>(false to true, pairs(request("""[["Person", "born", "range"]]""")))
        assertEquals<Pair<Boolean, Boolean>>(true to false, pairs(request("""[["Person", "born", "range"], ["Person", "born", "unique"]]""")))
        assertEquals<Pair<Boolean, Boolean>>(true to true, pairs(request("""[["Person", "born"]]""")))
        assertEquals(sql(emptySet()), request("""[["Person", "born"]]"""))
        val refused = CompileJson.compile("""{"store": "oracle", "graph": {"name": "g", "indexedProperties": [["Person", "born", "hash"]]}, "cypher": "RETURN 1"}""")
        assertTrue(refused.contains("""\"range\" or \"unique\""""), refused)
        assertThrows<Exception> { IndexKind.valueOf("HASH") }
    }

    /** Whether [sql] compares the uniqueness constraint's key column and the range index's, as [OracleSql] writes them. */
    private fun compared(sql: String, alias: String, label: String, key: String): Pair<Boolean, Boolean> =
        (OracleSql.uniqueIndex(alias, label, listOf(key), key)[1] in sql) to (OracleSql.labelledIndex(alias, label, key)[1] in sql)

    private fun compile(cypher: String, kinds: Set<Triple<String, String, IndexKind>>, parameters: Map<String, Any?>): String =
        (CypherCompiler.compile(Store.ORACLE, GraphOptions("g", indexKinds = kinds), cypher, parameters) as org.drivine.cypher.api.Compiled).sql

    @Test
    fun `a kind is found for a property held at a key of its own, one that begins with a dollar`() {
        val cypher = "MATCH (p:Person {`\$x`: \$b}) RETURN p.name"
        val range = compile(cypher, setOf(Triple("Person", "\$x", IndexKind.RANGE)), mapOf("b" to 1907))
        assertEquals<Pair<Boolean, Boolean>>(false to true, compared(range, "n1", "Person", "\$\$x"), range)
        val unique = compile(cypher, setOf(Triple("Person", "\$x", IndexKind.UNIQUE)), mapOf("b" to 1907))
        assertEquals<Pair<Boolean, Boolean>>(true to false, compared(unique, "n1", "Person", "\$\$x"), unique)
    }

    @Test
    fun `each label of a node compares its own index's`() {
        val kinds = setOf(Triple("Person", "born", IndexKind.RANGE), Triple("Author", "born", IndexKind.UNIQUE))
        val sql = compile("MATCH (p:Person:Author {born: \$b}) RETURN p.name", kinds, mapOf("b" to 1907))
        assertEquals<Pair<Boolean, Boolean>>(false to true, compared(sql, "n1", "Person", "born"), sql)
        assertEquals<Pair<Boolean, Boolean>>(true to false, compared(sql, "n1", "Author", "born"), sql)
    }

    @Test
    fun `a temporal value worked out compares the one index's too`() {
        val kinds = setOf(Triple("Person", "born", IndexKind.UNIQUE))
        val dated = compile("MATCH (p:Person {born: date(\$d)}) RETURN p.name", kinds, mapOf("d" to "1907-05-01"))
        assertEquals<Pair<Boolean, Boolean>>(true to false, compared(dated, "n1", "Person", "born"), dated)
    }

    @Test
    fun `a fragment's request takes the kinds as a statement's does`() {
        fun terms(indexed: String) = CompileJson.compile(
            """{"store": "oracle", "graph": {"name": "g", "indexedProperties": $indexed},
               "fragment": {"condition": "n.born = ${'$'}b", "variables": {"n": {"node": "people_", "labels": ["Person"]}}},
               "parameters": {"b": 1907}}""",
        ).let { answer -> (CypherJson.readTree(answer)["terms"] as? org.drivine.cypher.json.ArrayNode ?: error(answer)).joinToString("\n") { it.textValue() ?: "" } }
        val unique = terms("""[["Person", "born", "unique"]]""")
        assertTrue(OracleSql.uniqueIndex("people_", "Person", listOf("born"), "born")[1] in unique, unique)
        assertTrue(OracleSql.labelledIndex("people_", "Person", "born")[1] !in unique, unique)
        val range = terms("""[["Person", "born", "range"]]""")
        assertTrue(OracleSql.uniqueIndex("people_", "Person", listOf("born"), "born")[1] !in range, range)
        assertTrue(OracleSql.labelledIndex("people_", "Person", "born")[1] in range, range)
    }

    @Test
    fun `a request's indexed property of another size, or a kind that is no text, is refused`() {
        fun answer(indexed: String) =
            CompileJson.compile("""{"store": "oracle", "graph": {"name": "g", "indexedProperties": $indexed}, "cypher": "RETURN 1"}""")
        listOf("""[["Person", "born", "range", "x"]]""", """[["Person"]]""", """["Person"]""").forEach {
            val refused = answer(it)
            assertTrue("[label, property] or [label, property, kind]" in refused, refused)
        }
        listOf("""[["Person", "born", 1]]""", """[["Person", "born", null]]""", """[["Person", "born", "RANGE"]]""").forEach {
            val refused = answer(it)
            assertTrue("""\"range\" or \"unique\"""" in refused, refused)
        }
    }
}
