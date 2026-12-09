package org.drivine.cypher

import org.drivine.cypher.sql.OracleCypherCompiler
import org.drivine.cypher.sql.OracleLongReads
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import java.util.concurrent.TimeUnit
import kotlin.random.Random
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.measureTime

/**
 * What compiling a statement for Oracle costs grows with the statement, not with each place a part of it is asked about
 * (drivine-cypher-spec#561). Compiler 0.56.0 compiled a sort by a moved moment two to three times slower than 0.54.4: each
 * term was compiled again to see whether it was costly, once for each place that asked, and an aggregate's argument once to
 * see what it binds and again to see whether it was costly; whether a query kept apart keeps its rows distinct was found
 * by a regex that tried each hint to the end of its line, and the queries kept apart (#514) are long lines of many hints;
 * and the pass over the finished statement read and split every CASE's conditions, twice, where no read asks of most, and
 * searched the whole statement by regex, which off the JVM is slow. Each is done once now, or where it is asked, and finds
 * what it found before: the corpus compiles byte for byte as it did.
 *
 * Each test is stopped after a minute on a thread of its own: a scan that stops making progress fails here, not by holding
 * the build.
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class OracleCompileCostTest {

    private fun toSee(statement: String, parameters: Map<String, Any?> = emptyMap()) =
        OracleCypherCompiler("g").let { compiler -> compiler.compile(statement, parameters); compiler.compiledToSee }

    private val moved = "MATCH (n:CyTemporal) WITH n.born + duration(\$d) AS x"

    @Test
    fun `a sort by a moved moment compiles each term to see once`() {
        // 0.56.0 compiled parts of this statement to see 6 times, the moved moment 3 times over in the sort alone.
        assertEquals(3, toSee("$moved ORDER BY x RETURN collect(toString(x))", mapOf("d" to "PT30M")))
        // And 3 times for each term more where it is sorted by more: 4, 7, 10, 13. Now twice: in all, as often as there are terms.
        val terms = (1..4).map { i ->
            val items = (1..i).joinToString { k -> "n.born + duration(\$d) + duration('PT${k}M') AS x$k" }
            toSee("MATCH (n:CyTemporal) WITH $items ORDER BY ${(1..i).joinToString { k -> "x$k" }} RETURN x1", mapOf("d" to "PT30M"))
        }
        assertEquals(listOf(2, 4, 6, 8), terms)
    }

    @Test
    fun `a compiler used again counts only the statement it compiled last`() {
        val compiler = OracleCypherCompiler("g")
        repeat(2) { compiler.compile("$moved ORDER BY x RETURN collect(toString(x))", mapOf("d" to "PT30M")) }
        assertEquals(3, compiler.compiledToSee)
    }

    @Test
    fun `an aggregate's argument is compiled to see once, not once for what it binds and again for whether it is costly`() {
        // 0.56.0: 7 and 11, and 6, 11, 16, 21 for one to four aggregates of moved moments.
        assertEquals(4, toSee("$moved RETURN toString(min(x))", mapOf("d" to "PT30M")))
        assertEquals(6, toSee("$moved RETURN [toString(min(x)), toString(max(x))]", mapOf("d" to "PT30M")))
        val aggregates = (1..4).map { i ->
            toSee("$moved RETURN [${(1..i).joinToString { k -> "toString(min(x + duration('PT${k}M')))" }}]", mapOf("d" to "PT30M"))
        }
        assertEquals(listOf(4, 7, 10, 13), aggregates)
    }

    private fun oracle(cypher: String) = OracleCypherCompiler("g").compile(cypher, emptyMap()).sql

    @Test
    fun `a read whose CASE tested its kind in an earlier branch than the last stays off the CLOB route`() {
        // The ELSE is passed two branches, 'string' then 'null': each passed branch is read, not only the last.
        assertTrue(
            "ELSE JSON_QUERY(n1.props, '\$.missing' RETURNING JSON) END" in oracle("MATCH (p:Person) RETURN DISTINCT coalesce(p.missing)"),
        )
    }

    @Test
    fun `a query hinted at its start is given more hints in the same comment`() {
        // Oracle reads only the first hint comment of a query: a second, as a query hinted already would be given, is ignored.
        val planned = oracle("MATCH (q:Person {name: 'Carrie'})-[:ACTED_IN]->(m0) CALL (*) { FOREACH (m1 IN [] | CREATE (:Tmp)) RETURN 'f' AS y } RETURN m0.title AS title, y ORDER BY title, y")
        assertTrue("SELECT /*+ CARDINALITY(r8 1) NO_JSON_TABLE_TRANSFORM */" in planned, planned)
        for (sql in listOf(planned, oracle("MATCH (n:CyWrite) DELETE n RETURN n"))) assertFalse("*/ /*+" in sql, sql)
    }

    /** The regex [OracleCypherCompiler.selectsDistinct] replaces, which it must answer as. */
    private val distinctSelect = Regex("""\bSELECT (?:/\*\+ .*? \*/ )?DISTINCT\b""")

    @Test
    fun `whether a query keeps its rows distinct is found as the regex found it`() {
        val tokens = listOf(
            "SELECT ", "SELECT /*+ ", "/*+ ", " */ ", " */", "DISTINCT", "DISTINCTx", "xSELECT ", "NO_MERGE", "a", "_", "1", " ", "(",
            "\n", "\r", "\u0085", " ", " ", "é", "́", "SELECT /*+ NO_MERGE */ ", "SELECT DISTINCT ", "*/",
        )
        val random = Random(561)
        repeat(50_000) {
            val query = (0 until random.nextInt(1, 14)).joinToString("") { tokens[random.nextInt(tokens.size)] }
            assertEquals(distinctSelect.containsMatchIn(query), OracleCypherCompiler.selectsDistinct(query), query)
        }
    }

    @Test
    fun `whether a long line of many hints keeps its rows distinct is found in time linear in its length`() {
        // 20,000 hints on a line of 1.3 million characters, none before DISTINCT: the regex tried each to the end of the line,
        // some 13 billion steps; read once, it is a few milliseconds. The bound is far from both, for a slow runner.
        val line = (1..20_000).joinToString(" ") { "(SELECT /*+ NO_MERGE */ JSON_VALUE(sh$it.v1, '$') AS v$it FROM DUAL)" }
        lateinit var answers: List<Boolean>
        val took = measureTime { answers = listOf(line, "$line SELECT /*+ NO_MERGE */ DISTINCT x", "$line\nSELECT /*+ X */ DISTINCT x").map(OracleCypherCompiler::selectsDistinct) }
        assertEquals(listOf(false, true, true), answers)
        assertTrue(took < 10.seconds, "$took")
    }

    @Test
    fun `whether a statement reads a stored value is found as the regex found it`() {
        val tokens = listOf(
            "n1", ".", "props", "_props", "a_props", "item", ".item", "cy_", "row", "context", "caller", "saved", "gathered", "12",
            "x", "_", "1", " ", "(", "'", "é", "́", "𝐀", "\$", "n1.props", "s.item", "cy_row", "cy_caller3", "propsy", "\uD834\uDD67",
        )
        val random = Random(561)
        repeat(50_000) {
            val sql = (0 until random.nextInt(1, 12)).joinToString("") { tokens[random.nextInt(tokens.size)] }
            assertEquals(OracleLongReads.STORED.containsMatchIn(sql), OracleLongReads.storedIn(sql), sql)
        }
    }

    @Test
    fun `a condition's white space is made one space outside its literals as the regex made it`() {
        val tokens = listOf("a", " ", "  ", "\t", "\n", "\u000B", "\u000C", "\r", " ", " ", "\u2029", "\u0085", "\u001C", "\u001F", "\u3000", "'", "''", "x y", "(", ")")
        val random = Random(561)
        repeat(50_000) {
            val sql = (0 until random.nextInt(0, 12)).joinToString("") { tokens[random.nextInt(tokens.size)] }
            val regex = sql.split('\'').mapIndexed { i, part -> if (i % 2 == 0) part.replace(Regex("\\s+"), " ") else part }.joinToString("'").trim()
            assertEquals(regex, OracleLongReads.normal(sql), sql)
        }
    }

    @Test
    fun `the words a pass over the statement looks for are told as upper-casing them told them, non-ASCII letters too`() {
        // Each character told a letter, or a letter or a digit, as Char tells it.
        for (code in 0..0xFFFF) {
            val c = code.toChar()
            assertEquals(c.isLetter(), OracleLongReads.letter(c), "U+%04X".format(code))
            assertEquals(c.isLetterOrDigit(), OracleLongReads.letterOrDigit(c), "U+%04X".format(code))
        }
        // Letters whose upper case is another's, or more than one: the long s is an S, the sharp s SS, the ligature FI.
        val tokens = listOf(
            "c", "C", "a", "s", "e", "E", "n", "d", "N", "D", "th", "WH", "el", "json", "_query", "ca", "se", "en", "case", "END", "then", "Else", "json_QUERY", "_", "\$", "1", ".", " ", "(",
            "\u017F", "\u00DF", "\u0131", "\u0130", "\uFB01", "\u212A", "\u00E9", "\u0301", "\uFF23", "\u1E9E", "\uD835\uDC00",
        )
        val random = Random(561)
        repeat(50_000) {
            val sql = (0 until random.nextInt(1, 8)).joinToString("") { tokens[random.nextInt(tokens.size)] }
            assertEquals(sql.uppercase().takeIf { it in OracleLongReads.SCANNED }, OracleLongReads.upper(sql, 0, sql.length)?.takeIf { it in OracleLongReads.SCANNED }, sql)
            for (at in sql.indices) for (word in listOf("CASE", "END")) {
                // The test this replaces, verbatim.
                val was = sql.regionMatches(at, word, 0, word.length, ignoreCase = true) && (at == 0 || !(sql[at - 1].isLetterOrDigit() || sql[at - 1] in "_\$.")) &&
                    (at + word.length == sql.length || !(sql[at + word.length].isLetterOrDigit() || sql[at + word.length] in "_\$"))
                assertEquals(was, OracleLongReads.word(sql, at, word), "$sql at $at")
            }
        }
    }

    @Test
    fun `reads of the graph's tables are counted as the regex counted them, to two`() {
        val oracle = OracleCypherCompiler("g")
        val graphTable = Regex("\\b(?:g_node|g_edge) \\w")
        val tokens = listOf("g_node", "g_edge", " ", "n1", "x", "_", "1", "(", "é", "́", "𝐀", "g_node n1", "g_node g_node ", ",")
        val random = Random(561)
        repeat(50_000) {
            val query = (0 until random.nextInt(1, 12)).joinToString("") { tokens[random.nextInt(tokens.size)] }
            assertEquals(graphTable.findAll(query).count().coerceAtMost(2), oracle.graphTables(query), query)
        }
        assertFalse(oracle.graphTables("SELECT 1 FROM DUAL") > 0)
    }
}
