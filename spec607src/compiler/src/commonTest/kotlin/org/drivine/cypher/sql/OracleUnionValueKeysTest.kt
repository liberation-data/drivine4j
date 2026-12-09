package org.drivine.cypher.sql

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * A `UNION`, in `CALL { … }` and `COUNT { … }` too, and `collect(DISTINCT …)` on Oracle keep an item that may be a number by its
 * double and exact key, not led by its JSON, which Oracle compares through a decimal `NUMBER` and so kept the integer 2^53 apart
 * from the float 2^53; the value given worked out of its group's first row, no JSON aggregated (liberation-data/drivine-cypher-spec#547).
 * A list or a map is keyed by its text with each double Oracle writes exactly unwrapped, its rows numbered and each group's
 * first kept as it is, where its JSON kept `[1.0e-200]` once with `[0]` (drivine-cypher-spec#582). Postgres and SQLite as before.
 */
class OracleUnionValueKeysTest {

    private val compiler = OracleCypherCompiler("g", true, true, emptySet())

    private fun double(json: String, path: String = "$") = "JSON_VALUE($json, '$path' RETURNING BINARY_DOUBLE NULL ON ERROR TYPE(STRICT))"

    private fun big(json: String, path: String = "$") =
        "CASE WHEN JSON_VALUE($json, '$path.type()') = 'number' THEN JSON_VALUE($json, '$path' RETURNING NUMBER NULL ON ERROR TYPE(STRICT)) END"

    private fun groupBy(sql: String) = sql.lines().single { it.trim().startsWith("GROUP BY ") }.trim()

    private val union = Regex("\\n\\s*UNION\\n")

    /** The probe's (drivine-cypher-spec#582) whole numbers of 16 digits below 2^53, written out. */
    private val below2p53of16 = "[1-8][0-9]{15}|900[0-6][0-9]{12}|9007[0-0][0-9]{11}|90071[0-8][0-9]{10}|900719[0-8][0-9]{9}|9007199[0-1][0-9]{8}|" +
        "90071992[0-4][0-9]{7}|900719925[0-3][0-9]{6}|9007199254[0-6][0-9]{5}|90071992547[0-3][0-9]{4}|9007199254740[0-8][0-9]{2}|" +
        "90071992547409[0-8][0-9]{1}|900719925474099[0-1]"

    private fun ext(x: String) = "JSON_SERIALIZE($x RETURNING VARCHAR2(32767) ORDERED EXTENDED NULL ON ERROR)"

    private val pattern = "\\{\"\\\$numberDouble\":(-?([0-9]{1,15}|$below2p53of16)(\\.[0-9]+)?(E-[0-9]+)?)\\}"

    /** The probe's key of the list or map [x], its text to 4,000 bytes or its SHA-256, and its JSON past 32,767 bytes. */
    private fun containerKeys(x: String): List<String> {
        val t = "CASE WHEN INSTR(${ext(x)}, '\"\$numberDouble\"') = 0 THEN ${ext(x)} ELSE REGEXP_REPLACE(${ext(x)}, '$pattern', '\\1') END"
        return listOf(
            "CASE WHEN LENGTHB($t) <= 4000 THEN CAST($t AS VARCHAR2(4000)) ELSE 'h' || RAWTOHEX(STANDARD_HASH($t, 'SHA256')) END",
            "CASE WHEN ${ext(x)} IS NULL THEN $x END",
        )
    }

    /** What a row is numbered by in a statement's UNION, as each group's first is kept. */
    private fun partition(sql: String) = Regex("""ROW_NUMBER\(\) OVER \(PARTITION BY (.*?) ORDER BY (u\.part \* 1000000000\.0 \+ u\.n|NULL|u\.part, u\.n|[ek]\.item_no)\) AS (rn|n)""")
        .find(sql)?.groupValues?.get(1) ?: error("No ROW_NUMBER in $sql")

    /** The keys [keys] as each query of a UNION works them out, columns of its own named [name]1, … (drivine-cypher-spec#587). */
    private fun keyColumns(keys: List<String>, name: String = "k") = keys.withIndex().joinToString(", ") { (i, key) -> "$key AS $name${i + 1}" }

    /** The [n] key columns named [name]1, … the numbering reads. */
    private fun keyReads(n: Int, name: String = "u.k") = (1..n).joinToString(", ") { "$name$it" }

    /** The select list that works the keys of the first query of a statement's UNION out of its columns. */
    private fun keyedPart(sql: String) = sql.lines().first { Regex("""^SELECT uk\d+\.\*, """).containsMatchIn(it.trim()) }.trim()

    @Test
    fun aUnionKeysANumberByItsValueAloneAndWorksOutTheFirstRowsValue() {
        // writes.yaml, "#547's UNION and collect(DISTINCT)": the integer 2^53 once with the float 2^53, which the JSON, led by,
        // kept apart; no JSON aggregated.
        val sql = compiler.compile("RETURN 9007199254740992 AS k UNION RETURN 9007199254740992.0 AS k", emptyMap()).sql
        val d = double("u.result")
        assertTrue(groupBy(sql).startsWith("GROUP BY CASE WHEN $d IS NULL THEN u.result END, $d, CASE WHEN ABS($d) >= 9007199254740992 AND "), sql)
        val first = "MIN(${big("u.result")}) KEEP (DENSE_RANK FIRST ORDER BY u.part, u.n)"
        assertTrue(
            "SELECT COALESCE(CASE WHEN $d IS NULL THEN u.result END, CASE WHEN $d IS NOT NULL THEN CASE WHEN $first IS NOT NULL " +
                "THEN JSON_SCALAR($first) ELSE JSON_SCALAR($d) END END) AS result, MIN(u.part * 1000000000.0 + u.n) AS k" in sql,
            sql,
        )
        assertFalse("MIN(u.result)" in sql || "GROUP BY u.result" in sql || "FUNCTION" in sql, sql)
    }

    @Test
    fun aValueOfOpenKindIsKeyedAsANumberAsAListOrAMapAndElseByItsJson() {
        // n.k may be a number, keyed by its value; a list or a map, keyed by its numbers' values (drivine-cypher-spec#582), its
        // JSON key null; or any other value, keyed by its JSON, as before. Each group's first row kept as it is.
        // Its keys worked out in each query, as columns the numbering reads (drivine-cypher-spec#587).
        val sql = compiler.compile("MATCH (n:K) RETURN n.k AS k UNION MATCH (m:K) RETURN m.k AS k", emptyMap()).sql
        val uk = Regex("""SELECT (uk\d+)\.\*, """).find(sql)?.groupValues?.get(1) ?: error(sql)
        val d = double("$uk.result")
        val kind = "JSON_VALUE($uk.result, '$.type()')"
        val (text, json) = containerKeys("$uk.result")
        val keys = keyedPart(sql)
        assertTrue(keys.startsWith("SELECT $uk.*, CASE WHEN $d IS NULL AND $kind NOT IN ('array', 'object') THEN $uk.result END AS k1, $d AS k2, CASE WHEN ABS($d) >= 9007199254740992 AND "), sql)
        // Of the columns of a query Oracle merges into none, the item worked out once for each row.
        assertTrue("SELECT /*+ NO_MERGE */ 1 AS part, ROWNUM AS n, q.result AS result FROM (" in sql, sql)
        assertTrue(keys.endsWith(" AS k3, CASE WHEN $kind IN ('array', 'object') THEN $text END AS k4, CASE WHEN $kind IN ('array', 'object') AND ${json.removePrefix("CASE WHEN ")} AS k5"), sql)
        assertEquals(keyReads(5), partition(sql), sql)
        assertTrue("WHERE d.rn = 1\nORDER BY d.k" in sql && "GROUP BY" !in sql && "KEEP (DENSE_RANK" !in sql && "FUNCTION" !in sql, sql)
    }

    @Test
    fun aRowOfSeveralIsKeyedItemByItemAndGivesItsFirstRowsResult() {
        val sql = compiler.compile("RETURN 9007199254740992 AS a, 'x' AS b UNION RETURN 9007199254740992.0 AS a, 'x' AS b", emptyMap()).sql
        // Each item's keys read at its place: the number's by its path, the text by its JSON.
        val a = "JSON_QUERY(u.result, '$[0]' RETURNING JSON)"
        val b = "JSON_QUERY(u.result, '$[1]' RETURNING JSON)"
        val d = double("u.result", "$[0]")
        val groupBy = groupBy(sql)
        assertTrue(groupBy.startsWith("GROUP BY CASE WHEN $d IS NULL THEN $a END, $d, ") && groupBy.endsWith(", $b"), sql)
        assertTrue("SELECT MIN(u.result) KEEP (DENSE_RANK FIRST ORDER BY u.part, u.n) AS result" in sql, sql)
    }

    @Test
    fun aCalledUnionOfSeveralColumnsKeysEachNumberColumnByItsValue() {
        // In CALL { … }, each column its own: the number's keyed by its value and worked out of its group's first row, the text's
        // a key as it is.
        val sql = compiler.compile("CALL { RETURN 9007199254740992 AS a, 'x' AS b UNION RETURN 9007199254740992.0 AS a, 'x' AS b } RETURN a, b", emptyMap()).sql
        val read = Regex("""SELECT COALESCE\(CASE WHEN JSON_VALUE\(u\.(\w+), .*\) AS (\w+), u\.(\w+), MIN\(u\.part \* 1000000000\.0 \+ u\.n\) AS first_row""").find(sql)
        assertTrue(read != null && read.groupValues[1] == read.groupValues[2], sql)
        val (a, b) = read!!.groupValues[1] to read.groupValues[3]
        val d = double("u.$a")
        val groupBy = sql.lines().single { it.trim().startsWith("GROUP BY CASE WHEN $d ") }.trim()
        assertTrue(groupBy.startsWith("GROUP BY CASE WHEN $d IS NULL THEN u.$a END, $d, CASE WHEN ABS($d) >= 9007199254740992 AND ") && groupBy.endsWith(", u.$b"), sql)
        assertTrue("MIN(${big("u.$a")}) KEEP (DENSE_RANK FIRST ORDER BY u.part, u.n)" in read.value && !union.containsMatchIn(sql), sql)
    }

    @Test
    fun aUnionInACountGivesTheGroupsLeastNumber() {
        // No order is seen: worked out of its keys, the least NUMBER of its group, as a group's item is.
        val sql = compiler.compile("RETURN COUNT { RETURN 9007199254740992 AS k UNION RETURN 9007199254740992.0 AS k }", emptyMap()).sql
        assertTrue("THEN CASE WHEN MIN(${big("u.result")}) IS NOT NULL THEN JSON_SCALAR(MIN(${big("u.result")}))" in sql && !union.containsMatchIn(sql), sql)
        // Of a row of several, keyed item by item, so the result, no key, is read as any row's of its group.
        val row = compiler.compile("RETURN COUNT { RETURN 9007199254740992 AS a, 'x' AS b UNION RETURN 9007199254740992.0 AS a, 'x' AS b }", emptyMap()).sql
        val d = double("u.result", "$[0]")
        assertTrue("SELECT MIN(u.result) AS result FROM (" in row && !union.containsMatchIn(row), row)
        assertTrue(groupBy(row).startsWith("GROUP BY CASE WHEN $d IS NULL THEN JSON_QUERY(u.result, '$[0]' RETURNING JSON) END, $d, ") &&
            groupBy(row).endsWith(", JSON_QUERY(u.result, '$[1]' RETURNING JSON)"), row)
    }

    @Test
    fun collectDistinctKeepsANumberByItsValueAlone() {
        val d = double("e.item")
        val sql = compiler.compile("UNWIND [1, 2] AS i RETURN collect(DISTINCT toFloat(i))", emptyMap()).sql
        assertTrue("PARTITION BY CASE WHEN $d IS NULL THEN e.item END, $d, CASE WHEN ABS($d) >= 9007199254740992 AND " in sql, sql)
        assertFalse("ORDERED EXTENDED" in sql, sql)
        // A value of open kind, as an unwound item or a property, may be a list or a map too, keyed by its numbers' values
        // (drivine-cypher-spec#582), its JSON key null: each key worked out once for each item, in a query of its own the
        // numbering reads (drivine-cypher-spec#587).
        val kind = "JSON_VALUE(e.item, '$.type()')"
        for (cypher in listOf("UNWIND [9007199254740992, 9007199254740992.0, 9007199254740993] AS x RETURN collect(DISTINCT x)", "MATCH (n:K) RETURN collect(DISTINCT n.k)")) {
            val open = compiler.compile(cypher, emptyMap()).sql
            assertTrue("(SELECT /*+ NO_MERGE */ e.item_no, e.item, CASE WHEN $d IS NULL AND $kind NOT IN ('array', 'object') THEN e.item END AS k1, $d AS k2, CASE WHEN ABS($d) >= 9007199254740992 AND " in open, "$cypher: $open")
            assertTrue(" AS k3, CASE WHEN $kind IN ('array', 'object') THEN ${containerKeys("e.item")[0]} END AS k4, " in open, "$cypher: $open")
            assertEquals(keyReads(5, "k.k"), partition(open), "$cypher: $open")
        }
    }

    @Test
    fun aListOrAMapIsKeyedByItsNumbersValuesItsRowsNumbered() {
        // drivine-cypher-spec#582: a known list or map keyed by its text, each double Oracle writes exactly unwrapped, and its JSON
        // past 32 KB; each group's first row kept as it is, numbered: no GROUP BY, no JSON aggregated, no function declared. With
        // no source to join a view of its keys beside, a query's keys are written out over the result where it is numbered, as
        // before (drivine-cypher-spec#587).
        for (cypher in listOf(
            "RETURN [1.0e-200] AS k UNION RETURN [0] AS k",
            "RETURN {a: 1.0e200} AS k UNION RETURN {a: -1.0e200} AS k",
        )) {
            val sql = compiler.compile(cypher, emptyMap()).sql
            assertEquals(containerKeys("u.result").joinToString(", "), partition(sql), sql)
            assertTrue(sql.startsWith("SELECT d.result FROM (\n    SELECT u.result, u.part * 1000000000.0 + u.n AS k, ROW_NUMBER() OVER ("), sql)
            assertTrue(sql.endsWith(") d\nWHERE d.rn = 1\nORDER BY d.k"), sql)
            assertTrue("GROUP BY" !in sql && "KEEP" !in sql && "MIN(" !in sql && "FUNCTION" !in sql, "$cypher: $sql")
        }
        // In COUNT { … }, any row of each group; in CALL { … }, each column keyed, the first row's columns as they are.
        val counted = compiler.compile("RETURN COUNT { RETURN [1.0e-200] AS k UNION RETURN [0] AS k }", emptyMap()).sql
        assertEquals(containerKeys("u.result").joinToString(", "), partition(counted), counted)
        assertTrue("WHERE d.rn = 1" in counted && !union.containsMatchIn(counted) && "GROUP BY" !in counted && "FUNCTION" !in counted, counted)
        val called = compiler.compile("CALL { RETURN [1.0e-200] AS k UNION RETURN [0] AS k } RETURN count(*)", emptyMap()).sql
        val column = Regex("""SELECT u\.(\w+), u\.part \* 1000000000\.0 \+ u\.n AS first_row FROM \(""").find(called)?.groupValues?.get(1)
        assertTrue(column != null && "SELECT u.*, ROW_NUMBER() OVER (PARTITION BY ${containerKeys("u.$column").joinToString(", ")} ORDER BY u.part, u.n) AS rn" in called, called)
        assertTrue("WHERE u.rn = 1" in called && !union.containsMatchIn(called) && "KEEP" !in called, called)
        // Each part keeps its lists apart by their numbers' values too, not by SELECT DISTINCT, which compared their JSON
        // (drivine-cypher-spec#587).
        assertTrue("SELECT DISTINCT" !in called, called)
        // collect(DISTINCT …) of lists numbers its items by the same keys, worked out once for each item in a query of its own.
        for (cypher in listOf("UNWIND [[1.0e-200], [0], [1], [1.0]] AS l RETURN collect(DISTINCT l)", "UNWIND [{a: 1.0e200}, {a: -1.0e200}] AS m RETURN collect(DISTINCT m)")) {
            val items = compiler.compile(cypher, emptyMap()).sql
            assertTrue("(SELECT /*+ NO_MERGE */ e.item_no, e.item, ${keyColumns(containerKeys("e.item"))} FROM " in items, "$cypher: $items")
            assertTrue("ROW_NUMBER() OVER (PARTITION BY k.k1, k.k2 ORDER BY k.item_no)" in items && "FUNCTION" !in items, "$cypher: $items")
        }
    }

    @Test
    fun aRowOfSeveralKeysItsListByItsNumbersValuesAndItsOtherItemsAsBefore() {
        // With no source beside its rows, each key written out over the result where it is numbered.
        val sql = compiler.compile("RETURN [1] AS a, 'x' AS b, 1.0 AS c UNION RETURN [1.0] AS a, 'x' AS b, 1 AS c", emptyMap()).sql
        val a = "JSON_QUERY(u.result, '$[0]' RETURNING JSON)"
        val b = "JSON_QUERY(u.result, '$[1]' RETURNING JSON)"
        val c = "JSON_QUERY(u.result, '$[2]' RETURNING JSON)"
        val d = double("u.result", "$[2]")
        val keys = partition(sql)
        assertTrue(keys.startsWith(containerKeys(a).joinToString(", ") + ", $b, CASE WHEN $d IS NULL THEN $c END, $d, "), sql)
        assertTrue("WHERE d.rn = 1" in sql && "GROUP BY" !in sql && "KEEP" !in sql, sql)
    }

    @Test
    fun aRowOfSeveralReadsItsListsKeysOfAViewAndItsOtherItemsKeysOfItsColumn() {
        // Each query's rows have a source: the list item's keys read of a view that works its text out once for each row, the
        // others' over the result's column, one level up from where it is worked out (drivine-cypher-spec#587).
        val sql = compiler.compile("MATCH (n:K) RETURN [n.k] AS a, n.s AS b UNION MATCH (m:K) RETURN [m.k] AS a, m.s AS b", emptyMap()).sql
        val uk = Regex("""SELECT (uk\d+)\.\*, """).find(sql)?.groupValues?.get(1) ?: error(sql)
        val gk = Regex("""CROSS JOIN LATERAL \(SELECT /\*\+ NO_MERGE \*/ (gk\d+)t\.v, """).find(sql)?.groupValues?.get(1) ?: error(sql)
        assertTrue("(SELECT /*+ NO_MERGE */ JSON_QUERY($uk.result, '$[0]' RETURNING JSON) AS v FROM DUAL) ${gk}v" in sql, sql)
        val keys = keyedPart(sql)
        assertTrue(keys.startsWith("SELECT $uk.*, CASE WHEN LENGTHB($gk.t) <= 4000 THEN CAST($gk.t AS VARCHAR2(4000)) ELSE 'h' || RAWTOHEX(STANDARD_HASH($gk.t, 'SHA256')) END AS k1, CASE WHEN $gk.e IS NULL THEN $gk.v END AS k2, "), sql)
        assertTrue("JSON_QUERY($uk.result, '$[1]' RETURNING JSON)" in keys, sql)
        assertTrue(partition(sql).startsWith("u.k1, u.k2, u.k3"), sql)
    }

    @Test
    fun theUnwrappedDoublesAreThoseOracleWritesExactly() {
        // The pattern as the compiler writes it, read as Oracle's REGEXP_REPLACE reads it: each double below 2^53 in magnitude
        // unwrapped, any other left a double (drivine-cypher-spec#582's probe).
        val sql = compiler.compile("RETURN [1.0] AS k UNION RETURN [1] AS k", emptyMap()).sql
        assertTrue("'$pattern', '\\1'" in sql, sql)
        val regex = Regex(pattern)
        fun unwrapped(text: String) = regex.replace(text, "$1")
        fun wrapped(v: String) = "{\"\$numberDouble\":$v}"
        for (v in listOf("1", "0", "-3", "0.5", "1E-200", "-1.5E-7", "9007199254740991", "-9007199254740991", "8999999999999999", "4503599627370497", "1000000000000000.5")) {
            assertEquals("[$v]", unwrapped("[${wrapped(v)}]"), v)
        }
        for (v in listOf("9007199254740992", "9007199254740993", "-9007199254740993", "9223372036854775808", "1000000000000000000", "1E+200", "-1E+200", "\"Nan\"", "\"Inf\"", "\"-Inf\"", "99999999999999999")) {
            assertEquals("[${wrapped(v)}]", unwrapped("[${wrapped(v)}]"), v)
        }
        // A text holding the form, escaped in its JSON, and a map's key held escaped (`$$`), are left as they are.
        for (text in listOf("[\"{\\\"\$numberDouble\\\":1}\"]", "{\"\$\$numberDouble\":1}")) assertEquals(text, unwrapped(text))
    }

    @Test
    fun aMapsKeyThatBeginsWithADollarIsHeldEscapedSoNoMapIsKeyedAsADouble() {
        // A map literal's key, and one a map is made with of a value, are written as the layout holds them (`$$`, StoreValues).
        for (cypher in listOf("RETURN {`\$numberDouble`: 1} AS m", "WITH 1 AS one RETURN {`\$numberDouble`: one} AS m")) {
            val sql = compiler.compile(cypher, emptyMap()).sql
            assertTrue("'\$\$numberDouble'" in sql && "'\$numberDouble'" !in sql, "$cypher: $sql")
        }
    }

    @Test
    fun aStatementThatWritesComparesAListOrAMapAsJsonAsBefore() {
        // Its block compares such values as JSON, as it does elsewhere ([asJson]).
        val sql = compiler.compile("CREATE (n:X) WITH n UNWIND [[1.0e-200], [0]] AS l RETURN collect(DISTINCT l)", emptyMap()).sql
        assertTrue("ROW_NUMBER() OVER (PARTITION BY e.item ORDER BY e.item_no)" in sql && "ORDERED EXTENDED" !in sql, sql)
    }

    @Test
    fun aListOfTextsAndANumberAloneAreKeyedAsBefore() {
        // Known scalars, texts and lists of texts take no container key.
        for (cypher in listOf(
            "RETURN 1.0e200 AS k UNION RETURN -1.0e200 AS k",
            "RETURN 'a' AS k UNION RETURN 'b' AS k",
            "RETURN ['a'] AS k UNION RETURN ['b'] AS k",
            "UNWIND [1, 2] AS i RETURN collect(DISTINCT toFloat(i))",
        )) {
            val sql = compiler.compile(cypher, emptyMap()).sql
            assertTrue("ORDERED EXTENDED" !in sql && "d.rn = 1" !in sql, "$cypher: $sql")
        }
    }

    @Test
    fun noValueGivenPutsAnAggregatesJsonBesideAColumnsOrJsonScalars() {
        // Oracle refuses a COALESCE of a column's or JSON_SCALAR's JSON beside an aggregate's (ORA-00932, JSON incompatible with JSON).
        listOf(
            "MATCH (n:K) RETURN n.k AS k UNION MATCH (m:K) RETURN m.k AS k",
            "RETURN COUNT { MATCH (n:K) RETURN n.k AS k UNION MATCH (m:K) RETURN m.k AS k }",
            "CALL { MATCH (n:K) RETURN n.k AS k UNION MATCH (m:K) RETURN m.k AS k } RETURN k",
            "RETURN 9007199254740992 AS k UNION RETURN 9007199254740992.0 AS k",
            "UNWIND [{a: null}] AS x RETURN x.a AS v UNION RETURN null AS v",
        ).forEach { cypher ->
            val sql = compiler.compile(cypher, emptyMap()).sql
            Regex("""COALESCE\(.*""").findAll(sql).forEach { m ->
                assertFalse(Regex("""M(IN|AX)\(u\.\w+\)""").containsMatchIn(m.value), "$cypher: $sql")
            }
        }
    }

    @Test
    fun postgresAndSqliteCompareAsBefore() {
        assertEquals("GROUP BY u.result", groupBy(PostgresCypherCompiler("g").compile("RETURN 9007199254740992 AS k UNION RETURN 9007199254740992.0 AS k", emptyMap()).sql))
        for (cypher in listOf(
            "RETURN [1.0e-200] AS k UNION RETURN [0] AS k",
            "MATCH (n:K) RETURN n.k AS k UNION MATCH (m:K) RETURN m.k AS k",
            "RETURN COUNT { RETURN [1.0e-200] AS k UNION RETURN [0] AS k }",
            "CALL { RETURN [1.0e-200] AS k UNION RETURN [0] AS k } RETURN count(*)",
            "UNWIND [[1.0e-200], [0], [1], [1.0]] AS l RETURN collect(DISTINCT l)",
        )) {
            for (sql in listOf(PostgresCypherCompiler("g").compile(cypher, emptyMap()).sql, SqliteCypherCompiler("g").compile(cypher, emptyMap()).sql)) {
                assertTrue("KEEP (DENSE_RANK" !in sql && "BINARY_DOUBLE" !in sql && "rn = 1" !in sql && "ORDERED EXTENDED" !in sql, "$cypher: $sql")
            }
        }
    }
}
