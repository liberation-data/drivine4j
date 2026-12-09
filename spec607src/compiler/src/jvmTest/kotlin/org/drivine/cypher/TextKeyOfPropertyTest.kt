package org.drivine.cypher

import org.drivine.cypher.sql.OracleCypherCompiler
import org.drivine.cypher.sql.PostgresCypherCompiler
import org.drivine.cypher.sql.SqliteCypherCompiler
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import kotlin.test.assertTrue

/**
 * liberation-data/drivine-cypher-spec#484: Neo4j refuses a text key of a node's or a relationship's property, which is a list or a
 * single value, never a map, when it plans the statement, whatever the store holds; and of a value the statement makes temporal.
 * The SQL stores read the property's stored layout instead, so a write by it stored the layout's text, removed the property, or
 * deleted the node. What each store gives is the spec's, in `refusals.yaml` and `writes.yaml`: this is the line the compiler draws.
 */
class TextKeyOfPropertyTest {

    private val compilers = listOf(PostgresCypherCompiler("g"), OracleCypherCompiler("g"), SqliteCypherCompiler("g"))

    private fun refused(cypher: String, parameters: Map<String, Any?> = emptyMap(), says: String) = compilers.forEach { compiler ->
        val message = assertThrows<CompilerException>("${compiler::class.simpleName}: $cypher") { compiler.compile(cypher, parameters) }.message!!
        assertTrue(message.startsWith(says), "${compiler::class.simpleName}, $cypher: $message")
    }

    private fun compiled(cypher: String, parameters: Map<String, Any?> = emptyMap()) = compilers.forEach { compiler ->
        runCatching { compiler.compile(cypher, parameters) }.onFailure { throw AssertionError("${compiler::class.simpleName}, $cypher", it) }
    }

    @Test
    fun `a property of a node or a relationship read by a key known to be a text is refused`() {
        listOf(
            "MATCH (n) RETURN n.d['days']" to emptyMap(),
            "MATCH (n) RETURN n.s['v']" to emptyMap(),
            "MATCH ()-[r]->() RETURN r.d['days']" to emptyMap(),
            "MATCH (n) RETURN n.d[\$k]" to mapOf("k" to "days"),
            "MATCH (n) WITH n, 'days' AS k RETURN n.d[k]" to emptyMap(),
            "MATCH (n) UNWIND ['days', 'v'] AS k RETURN n.d[k]" to emptyMap(),
            "OPTIONAL MATCH (n) RETURN n.d['days']" to emptyMap(),
            "MATCH (n) SET n.x = n.d['v']" to emptyMap(),
            "MATCH (n) SET n.x = coalesce(n.d[\$k], 0)" to mapOf("k" to "days"),
            "MATCH (n) WHERE n.d['days'] IS NULL DETACH DELETE n" to emptyMap(),
            "MATCH (n) UNWIND ['days'] AS k WITH n, k WHERE NOT n.d[k] = 1 DETACH DELETE n" to emptyMap(),
            // Within a subquery, a comprehension, an order and a UNION's later query, as at the top.
            "MATCH (n) CALL (n) { RETURN n.d['a'] AS x } RETURN x" to emptyMap(),
            "MATCH (n) RETURN EXISTS { MATCH (m) WHERE m.d['a'] = 1 }" to emptyMap(),
            "MATCH (n) RETURN COUNT { MATCH (n)-->(m) RETURN m.d['a'] }" to emptyMap(),
            "MATCH (n) RETURN [x IN [1] | n.d['a']]" to emptyMap(),
            "MATCH (n) WITH n ORDER BY n.d['a'] RETURN n" to emptyMap(),
            "RETURN 1 AS x UNION MATCH (n) RETURN n.d['a'] AS x" to emptyMap(),
        ).forEach { (cypher, parameters) -> refused(cypher, parameters, "A property is a list or a single value") }
    }

    @Test
    fun `a value the statement makes temporal read by a key known to be a text is refused`() {
        listOf(
            "WITH duration('P2DT3S') AS d RETURN d['days']" to emptyMap(),
            "RETURN duration('P2DT3S')['v']" to emptyMap(),
            "RETURN [date('2024-02-29')][0]['year']" to emptyMap(),
            "RETURN {x: duration('P2DT3S')}.x['days']" to emptyMap(),
            "UNWIND [duration('P2DT3S')] AS d RETURN d['days']" to emptyMap(),
            "WITH datetime('2024-02-29T10:11:12Z') AS d RETURN d[\$k]" to mapOf("k" to "s"),
            "WITH localtime('10:11:12') AS d UNWIND ['hour'] AS k RETURN d[k]" to emptyMap(),
            "WITH date('2024-02-29') AS d, 'year' AS k RETURN d[k]" to emptyMap(),
            "RETURN date.truncate('month', date('2024-02-29'))['year']" to emptyMap(),
            // Within a subquery, which imports it or reads it from outside, a WITH that renames it, and a UNION's later query.
            "WITH duration('P1D') AS d CALL (d) { RETURN d['days'] AS x } RETURN x" to emptyMap(),
            "WITH duration('P1D') AS d RETURN COUNT { MATCH (n) WHERE n.v = d['days'] }" to emptyMap(),
            "CALL () { RETURN date() AS d } RETURN d['year']" to emptyMap(),
            "WITH duration('P1D') AS d WITH d AS e RETURN e['days']" to emptyMap(),
            "RETURN 1 AS x UNION RETURN date()['year'] AS x" to emptyMap(),
        ).forEach { (cypher, parameters) -> refused(cypher, parameters, "A temporal value is not a map") }
    }

    @Test
    fun `a node, a relationship, a map, a list or an integer index, and a value only the row tells, are compiled as before`() {
        listOf(
            // Dynamic properties, not a property read.
            "MATCH (n) RETURN n['days']" to emptyMap(),
            "MATCH ()-[r]->() RETURN r['v']" to emptyMap(),
            "MATCH (n) UNWIND ['v'] AS k RETURN n[k]" to emptyMap(),
            "MATCH (n) RETURN properties(n)['days']" to emptyMap(),
            // A map's entry.
            "WITH {v: 7, s: 's', days: 9} AS m RETURN m['v']" to emptyMap(),
            "RETURN \$m[\$k]" to mapOf("m" to mapOf("v" to 7), "k" to "v"),
            "WITH {a: {b: 1}} AS n RETURN n.a['b']" to emptyMap(),
            "UNWIND [{a: {b: 1}}] AS n RETURN n.a['b']" to emptyMap(),
            "UNWIND \$rows AS r RETURN r.a['b']" to mapOf("rows" to listOf(mapOf("a" to mapOf("b" to 1)))),
            "MATCH (n) RETURN n {.*}['days']" to emptyMap(),
            // An integer index of a property.
            "MATCH (n) RETURN n.l[0]" to emptyMap(),
            "MATCH (n) RETURN n.l[\$i]" to mapOf("i" to 0),
            // A key or a subject whose kind only the row tells.
            "MATCH (n) RETURN n.d[n.k]" to emptyMap(),
            "MATCH (n) UNWIND [0, 'a'] AS k RETURN n.x[k]" to emptyMap(),
            "WITH coalesce(null, duration('P2DT3S')) AS d RETURN d['days']" to emptyMap(),
            "UNWIND [duration('P2DT3S'), 1] AS d WITH d LIMIT 1 RETURN d['days']" to emptyMap(),
            // A part read by name.
            "WITH duration('P2DT3S') AS d RETURN d.days" to emptyMap(),
            "MATCH (n) RETURN n.d.days" to emptyMap(),
            // A name bound again, as a map, within a comprehension, a CALL that imports nothing, or a later WITH.
            "MATCH (n) RETURN [n IN [{d: {a: 1}}] | n.d['a']]" to emptyMap(),
            "MATCH (n) RETURN reduce(s = 0, n IN [{d: {a: 1}}] | s + n.d['a'])" to emptyMap(),
            "MATCH (n) CALL () { WITH {d: {a: 1}} AS n RETURN n.d['a'] AS x } RETURN x" to emptyMap(),
            "MATCH (n) WITH n.d AS n RETURN n['days']" to emptyMap(),
            "WITH duration('P1D') AS d RETURN [d IN [{days: 1}] | d['days']]" to emptyMap(),
            "WITH duration('P1D') AS d CALL () { WITH {days: 1} AS d RETURN d['days'] AS x } RETURN x" to emptyMap(),
            "WITH date() AS d RETURN d.year AS y UNION WITH {year: 1} AS d RETURN d['year'] AS y" to emptyMap(),
            "UNWIND ['days'] AS k WITH {days: 1} AS d, k RETURN d[k]" to emptyMap(),
            "WITH date('2024-02-29') AS d, 'year' AS k RETURN [k IN [0] | d[k]]" to emptyMap(),
            // A key bound again as an integer, within a comprehension.
            "MATCH (n) WITH n, 'a' AS k RETURN [k IN [0] | n.l[k]]" to emptyMap(),
        ).forEach { (cypher, parameters) -> compiled(cypher, parameters) }
    }
}
