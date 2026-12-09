package org.drivine.cypher

import org.drivine.cypher.sql.OracleCypherCompiler
import org.drivine.cypher.sql.PostgresCypherCompiler
import org.drivine.cypher.sql.SqliteCypherCompiler
import org.drivine.cypher.store.SqliteFunctions
import org.junit.jupiter.api.Test
import org.sqlite.Function
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * `split` by the empty text and `replace` of it have a form of their own (drivine4j#416), written only where the statement
 * doesn't give a text that isn't empty, so one that gives its separator, or what to replace, costs what it did.
 */
class EmptySearchTest {

    private val stores = listOf(OracleCypherCompiler("g") to "REGEXP_REPLACE(", PostgresCypherCompiler("g") to "array_to_string(", SqliteCypherCompiler("g") to "group_concat(cut.")

    private fun check(cypher: String, written: Boolean, parameters: Map<String, Any?> = mapOf("t" to "ab", "s" to "b", "e" to "")) =
        stores.forEach { (compiler, form) ->
            val sql = compiler.compile(cypher, parameters).sql
            assertTrue(sql.contains(form) == written, sql)
        }

    @Test
    fun `replace of a text the statement gives is written as it was`() {
        check("MATCH (n:N) RETURN replace(n.t, 'a', 'b')", written = false)
        check("MATCH (n:N) RETURN replace(n.t, \$s, n.r)", written = false)
    }

    @Test
    fun `replace of the empty text, or of one the statement doesn't give, has the empty text's form`() {
        check("MATCH (n:N) RETURN replace(n.t, '', 'b')", written = true)
        check("MATCH (n:N) RETURN replace(n.t, \$e, 'b')", written = true)
        check("MATCH (n:N) RETURN replace(n.t, n.s, 'b')", written = true)
    }

    @Test
    fun `on Postgres and SQLite, replace of the empty text given asks nothing as it runs`() {
        for ((compiler, _) in stores.drop(1)) {
            val sql = compiler.compile("MATCH (n:N) RETURN replace(n.t, '', 'b')", emptyMap()).sql
            assertTrue(!Regex("REPLACE\\(", RegexOption.IGNORE_CASE).containsMatchIn(sql.replace("JSON_REPLACE(", "")), sql)
        }
    }

    @Test
    fun `replace of the empty text binds no parameter its statement doesn't hold`() {
        val parameters = mapOf("e" to "", "p" to mapOf("e" to ""))
        for ((compiler, _) in stores) for (search in listOf("\$e", "\$p.e")) {
            val bound = compiler.compile("MATCH (n:N) RETURN replace(n.t, $search, 'b')", parameters)
            val united = compiler.compile("RETURN replace('ab', $search, 'b') AS r UNION RETURN 'c' AS r", parameters)
            // Read elsewhere in the statement too, it is bound.
            val read = compiler.compile("MATCH (n:N) WHERE n.s = $search RETURN replace(n.t, $search, 'b')", parameters)
            for (compiled in listOf(bound, united, read)) {
                val held = Regex("\\$(_cy\\w*)").findAll(compiled.sql).map { it.groupValues[1] }.toSet()
                assertEquals(held, compiled.parameters.keys, compiled.sql)
            }
        }
    }

    @Test
    fun `on Oracle, split has the empty text's form only where the statement doesn't give a separator, and last`() {
        val oracle = OracleCypherCompiler("g")
        fun sql(cypher: String) = oracle.compile(cypher, mapOf("s" to ",", "e" to "")).sql
        for (given in listOf("','", "\$s")) assertTrue(!sql("MATCH (n:N) RETURN split(n.t, $given)").contains("REGEXP_REPLACE("))
        for (open in listOf("''", "\$e", "n.s")) {
            val sql = sql("MATCH (n:N) RETURN split(n.t, $open)")
            assertTrue(sql.indexOf("REGEXP_REPLACE(") > sql.lastIndexOf("JSON('[\"\"]')"), sql)
            // The text's JSON, read by its own path, and not its CLOB, which gives a character past U+FFFF as two U+FFFD.
            assertTrue(sql.contains("JSON_QUERY(n1.props, '\$.t' RETURNING CLOB ASCII)"), sql)
        }
    }

    @Test
    fun `on Oracle, beside a long value, a stored text as JSON writes it is bound beside its length, read by its own path`() {
        val oracle = OracleCypherCompiler("g")
        for (call in listOf("split(n.t, SEARCH)", "replace(n.t, SEARCH, '-')")) {
            val sql = oracle.compile("MATCH (n:N) RETURN " + call.replace("SEARCH", "toLower(trim(coalesce(\$p.q, n.s)))"), mapOf("p" to mapOf("q" to null))).sql
            val column = Regex("JSON_QUERY\\(n1.props, '\\\$.t' RETURNING CLOB ASCII\\) AS (v\\d+)").find(sql)?.groupValues?.get(1)
            assertTrue(column != null, sql)
            assertTrue(Regex("REGEXP_REPLACE\\(SUBSTR\\(sh\\d+\\.$column, 2, ").containsMatchIn(sql), sql)
        }
    }

    @Test
    fun `on SQLite, replace puts the replacement before each code point and at the end, and a null makes null`() {
        // A null argument as a value the statement gives and as one it doesn't, the text's and the replacement's both.
        val rows = listOf(
            "RETURN replace('a\uD83D\uDE00', '', '-')" to "\"-a-\uD83D\uDE00-\"",
            "RETURN replace('', '', 'x')" to "\"x\"",
            "RETURN replace('12', '', '3')" to "\"31323\"",
            "RETURN replace('abc', '', null)" to null,
            "RETURN replace(null, '', 'x')" to null,
            "UNWIND [''] AS s RETURN replace('ab', s, 'x')" to "\"xaxbx\"",
            "UNWIND ['a'] AS s RETURN replace('ab', s, 'x')" to "\"xb\"",
            "UNWIND [null] AS s RETURN replace('ab', s, 'x')" to null,
            "UNWIND [''] AS s RETURN replace('ab', s, null)" to null,
            "UNWIND ['cd', 'ab'] AS t RETURN replace(min(t), '', max(t))" to "\"cdacdbcd\"",
            "UNWIND ['ab', 'ab'] AS t WITH replace(t, '', '-') AS a, count(*) AS n RETURN a + n" to "\"-a-b-2\"",
        )
        SqliteHost.connection().use { c ->
            // Each library's own drivine_split, which the module doesn't implement: as an empty separator asks it.
            Function.create(c, SqliteFunctions.SPLIT, object : Function() {
                override fun xFunc() {
                    val text = value_text(0) ?: return result()
                    val parts = if (text.isEmpty()) listOf("") else text.codePoints().toArray().map { String(Character.toChars(it)) }
                    result(parts.joinToString(",", "[", "]") { "\"$it\"" })
                }
            }, 2, Function.FLAG_DETERMINISTIC)
            for ((cypher, expected) in rows) {
                val row = c.createStatement().use { s -> s.executeQuery(SqliteCypherCompiler("g").compile(cypher).sql).use { it.next(); it.getString(1) } }
                assertEquals(expected, row, cypher)
            }
        }
    }
}
