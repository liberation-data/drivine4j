package org.drivine.cypher.sql

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * A group, a `DISTINCT` and `count(DISTINCT …)` on Oracle key a list or a map by its numbers' values, where its JSON, which
 * Oracle compares through a decimal `NUMBER`, kept `[1.0e-200]` once with `[0]` (liberation-data/drivine-cypher-spec#587). One
 * the statement makes is read through its text once, in a view of its own beside the rows; one of a kind it doesn't know is
 * keyed by its text's SHA-256 beside its number keys. A statement that writes and a `reduce()`'s step, and Postgres and SQLite,
 * as before.
 */
class OracleContainerGroupsTest {

    private val compiler = OracleCypherCompiler("g", true, true, emptySet())

    /** The view a group reads a list's or a map's keys from, and its name. */
    private val keyView = Regex("""CROSS JOIN LATERAL \(SELECT /\*\+ NO_MERGE \*/ (gk\d+)t\.v, \1t\.e, CASE WHEN INSTR\(""")

    private fun view(sql: String) = keyView.find(sql)?.groupValues?.get(1) ?: error("No key view in $sql")

    private fun groupBy(sql: String) = sql.lines().single { it.trim().startsWith("GROUP BY ") }.trim()

    @Test
    fun aListOrAMapTheStatementMakesIsGroupedByItsKeysReadOnceInAViewOfItsOwn() {
        for (cypher in listOf(
            "UNWIND [[1.0e-200], [0], [1.0e-200]] AS l RETURN l, count(*) AS c",
            "MATCH (n:K) RETURN [n.k] AS l, count(*) AS c",
            "MATCH (n:K) RETURN {a: n.k} AS m, count(*) AS c",
            "MATCH (n:K) RETURN DISTINCT [n.k] AS l",
            "MATCH (n:K) WITH DISTINCT [n.k] AS l RETURN count(*)",
        )) {
            val sql = compiler.compile(cypher, emptyMap()).sql
            val gk = view(sql)
            // Its text to 4,000 bytes, else its SHA-256; its JSON where its text is past 32 KB; the item, any of its group's.
            val keys = groupBy(sql)
            assertTrue("CASE WHEN LENGTHB($gk.t) <= 4000 THEN CAST($gk.t AS VARCHAR2(4000)) ELSE 'h' || RAWTOHEX(STANDARD_HASH($gk.t, 'SHA256')) END" in keys, "$cypher: $sql")
            assertTrue("CASE WHEN $gk.e IS NULL THEN $gk.v END" in keys, "$cypher: $sql")
            assertTrue("MIN($gk.v)" in sql && "SELECT DISTINCT" !in sql, "$cypher: $sql")
            // Its text written once, in the view: no key reads it again.
            assertTrue(Regex("ORDERED EXTENDED").findAll(sql).count() == 1, "$cypher: $sql")
        }
    }

    @Test
    fun aListOrAMapOfAKindTheStatementDoesNotKnowIsKeyedByItsTextsHashBesideItsNumberKeys() {
        val sql = compiler.compile("MATCH (n:K) RETURN n.l AS l, count(*) AS c", emptyMap()).sql
        val keys = groupBy(sql)
        assertTrue(Regex("""CASE WHEN JSON_VALUE\(.*, '\$\.type\(\)'\) IN \('array', 'object'\) THEN NULLIF\(STANDARD_HASH\(REGEXP_REPLACE\(JSON_SERIALIZE\(""").containsMatchIn(keys), sql)
        assertFalse(keyView.containsMatchIn(sql), sql)
    }

    @Test
    fun countDistinctCountsAListOrAMapByItsTextsHashAndAnyPast32KbByItsJson() {
        // Each worked out once for each row, in a view of its own beside the rows: the hash, `h`, and the text, `e`
        // (drivine-cypher-spec#587).
        for (cypher in listOf("MATCH (n:K) RETURN count(DISTINCT [n.k])", "MATCH (n:K) RETURN count(DISTINCT {a: n.k})")) {
            val sql = compiler.compile(cypher, emptyMap()).sql
            val gk = Regex("""CROSS JOIN LATERAL \(SELECT /\*\+ NO_MERGE \*/ (gk\d+)t\.v, \1t\.e, NULLIF\(STANDARD_HASH\(REGEXP_REPLACE\(\1t\.e, """).find(sql)?.groupValues?.get(1)
            assertTrue(gk != null && "(count(DISTINCT $gk.h) + count(DISTINCT CASE WHEN $gk.e IS NULL THEN $gk.v END))" in sql, "$cypher: $sql")
            assertTrue(Regex("""SELECT /\*\+ NO_MERGE \*/ ${gk}v\.v, JSON_SERIALIZE\(${gk}v\.v RETURNING VARCHAR2\(32767\) ORDERED EXTENDED NULL ON ERROR\) AS e FROM """).containsMatchIn(sql), "$cypher: $sql")
            assertFalse(keyView.containsMatchIn(sql), "$cypher: $sql")
        }
    }

    @Test
    fun noValueThatIsNoListOrMapIsCountedByTheHashOracleGivesOfNull() {
        // Oracle's STANDARD_HASH of null is the empty text's: unguarded, a value that is no list or map, or one past 32 KB, was
        // counted once more by it.
        for (cypher in listOf(
            "MATCH (n:K) RETURN count(DISTINCT n.k)",
            "MATCH (n:K) RETURN count(DISTINCT [n.k])",
            "UNWIND [\$p, \$p, 1.0] AS x RETURN count(DISTINCT x)",
        )) {
            val sql = compiler.compile(cypher, mapOf("p" to listOf(1))).sql
            val hashes = Regex("""STANDARD_HASH\(REGEXP_REPLACE\(""").findAll(sql).count()
            val guarded = Regex("""NULLIF\(STANDARD_HASH\(REGEXP_REPLACE\(""").findAll(sql).count()
            assertTrue(hashes > 0 && hashes == guarded, "$cypher: $sql")
            assertEquals(hashes, Regex("""'SHA256'\), HEXTORAW\('E3B0C44298FC1C149AFBF4C8996FB92427AE41E4649B934CA495991B7852B855'\)\)""").findAll(sql).count(), "$cypher: $sql")
        }
    }

    @Test
    fun aDistinctOfAnImportedMapInACallIsNotDecorrelated() {
        // Decorrelated, Oracle read the imported value of its group as null, as it read a SELECT DISTINCT's (drivine4j#502).
        for (cypher in listOf(
            "UNWIND [{a: 1}, {a: 1}] AS r CALL (r) { WITH DISTINCT r RETURN r.a AS j } RETURN j",
            "UNWIND [[1], [1]] AS r CALL (r) { WITH DISTINCT r RETURN r[0] AS j } RETURN j",
            "UNWIND [{a: 1}, {a: 1}] AS r CALL (r) { WITH r, count(*) AS c RETURN r.a AS j } RETURN j",
        )) {
            val sql = compiler.compile(cypher, emptyMap()).sql
            assertTrue("SELECT /*+ NO_MERGE NO_DECORRELATE */ * FROM (" in sql, "$cypher: $sql")
        }
    }

    @Test
    fun eachListOrMapOfAGroupHasAViewOfItsOwn() {
        val sql = compiler.compile("MATCH (n:K) RETURN [n.k] AS a, {a: n.k} AS b, count(*) AS c", emptyMap()).sql
        val views = keyView.findAll(sql).map { it.groupValues[1] }.toSet()
        assertEquals(2, views.size, sql)
        for (gk in views) assertTrue("CASE WHEN $gk.e IS NULL THEN $gk.v END" in groupBy(sql), sql)
    }

    @Test
    fun aListWithNoRowsToJoinAViewBesideIsKeyedByItsTextsHash() {
        val sql = compiler.compile("RETURN [1.0e-200] AS l, count(*) AS c", emptyMap()).sql
        assertFalse(keyView.containsMatchIn(sql), sql)
        assertTrue("GROUP BY NULLIF(STANDARD_HASH(REGEXP_REPLACE(JSON_SERIALIZE(" in groupBy(sql), sql)
    }

    @Test
    fun aDistinctWhoseOrderIsSeenKeepsEachGroupsFirstListAsItIs() {
        val sql = compiler.compile("UNWIND [[1.0e-200], [0], [1], [1.0]] AS l RETURN DISTINCT l", emptyMap()).sql
        assertTrue(Regex("""MIN\(q\d+\.c1\) KEEP \(DENSE_RANK FIRST ORDER BY q\d+\.rn\)""").containsMatchIn(sql), sql)
    }

    @Test
    fun aStatementThatWritesComparesItsListsAsBefore() {
        val sql = compiler.compile("UNWIND [[1.0e-200], [0]] AS l WITH DISTINCT l CREATE (:X {l: l}) RETURN count(*)", emptyMap()).sql
        assertFalse(keyView.containsMatchIn(sql) || "STANDARD_HASH" in sql, sql)
    }

    @Test
    fun postgresAndSqliteGroupAListAsBefore() {
        for (other in listOf(PostgresCypherCompiler("g"), SqliteCypherCompiler("g"))) {
            val sql = other.compile("MATCH (n:K) RETURN [n.k] AS l, count(*) AS c", emptyMap()).sql
            assertFalse("LATERAL (SELECT /*+ NO_MERGE */" in sql || "STANDARD_HASH" in sql, sql)
        }
    }
}
