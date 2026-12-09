package org.drivine.cypher.sql

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * On Oracle, the keys a list or a map the statement makes is grouped, counted once and numbered by, by its numbers' values, are
 * read of columns where Oracle allows no subquery (ORA-22818): a `GROUP BY`, `count(DISTINCT …)`'s aggregate, and a `UNION`'s
 * and `collect(DISTINCT …)`'s `PARTITION BY` (liberation-data/drivine-cypher-spec#587). They are the same keys of the same
 * values, worked out where the rows are. A value of a kind the statement doesn't know is keyed where it is read, as before, and
 * so is a statement that writes; Postgres and SQLite as before.
 */
class OracleContainerKeyColumnsTest {

    private val compiler = OracleCypherCompiler("g", true, true, emptySet())

    /** Whether [sql] writes a list's or a map's key out: its text, or the hash of it. */
    private fun keyed(sql: String) = "STANDARD_HASH(" in sql || "JSON_SERIALIZE(" in sql

    private fun groupBy(sql: String) = sql.lines().single { it.trim().startsWith("GROUP BY ") }.trim()

    private fun partitions(sql: String) = Regex("""PARTITION BY (.*?) ORDER BY """).findAll(sql).map { it.groupValues[1] }.toList()

    /** The lines of [sql] that count a value once each. */
    private fun counts(sql: String) = sql.lines().filter { "count(DISTINCT" in it }

    /** The view a `count(DISTINCT …)` of a list or a map reads its keys of. */
    private val countView = Regex("""CROSS JOIN LATERAL \(SELECT /\*\+ NO_MERGE \*/ (gk\d+)t\.v, \1t\.e, NULLIF\(STANDARD_HASH\(""")

    /** How many times [sql] builds the list `[n.k]` of a node's property, as each query of these statements makes it. */
    private fun listsBuilt(sql: String) = Regex("""JSON_ARRAY\(JSON\(JSON_QUERY\(""").findAll(sql).count()

    /** How many times [sql] writes a value's text out as a list's or a map's key reads it. */
    private fun textsWritten(sql: String) = Regex("""RETURNING VARCHAR2\(32767\) ORDERED EXTENDED NULL ON ERROR\)""").findAll(sql).count()

    /** The view a list's or a map's keys are read of, its text worked out once for each row, as a group's is. */
    private val keyView = Regex("""CROSS JOIN LATERAL \(SELECT /\*\+ NO_MERGE \*/ (gk\d+)t\.v, \1t\.e, """)

    @Test
    fun aDistinctWhoseOrderIsSeenIsGroupedByKeyColumnsReadOfAViewBesideItsRows() {
        for (cypher in listOf(
            "MATCH (n:K) WITH n ORDER BY n.s RETURN DISTINCT [n.k] AS l",
            "UNWIND [[1.0e-200], [0], [1], [1.0]] AS l RETURN DISTINCT l",
        )) {
            val sql = compiler.compile(cypher, emptyMap()).sql
            val keys = groupBy(sql)
            assertTrue(Regex("""^GROUP BY (q\d+)\.c1h1, \1\.c1h2\b""").containsMatchIn(keys) && !keyed(keys), "$cypher: $sql")
            // Read of the view, which works the item's text out once for each row; the item is the view's too.
            val gk = keyView.find(sql)?.groupValues?.get(1)
            assertTrue(gk != null && "THEN CAST($gk.t AS VARCHAR2(4000)) ELSE 'h' || RAWTOHEX(STANDARD_HASH($gk.t, 'SHA256')) END AS c1h1," in sql, "$cypher: $sql")
            assertTrue("CASE WHEN $gk.e IS NULL THEN $gk.v END AS c1h2" in sql && "SELECT $gk.v AS c1," in sql, "$cypher: $sql")
            assertEquals(1, textsWritten(sql), "$cypher: $sql")
            // Read by the group alone, not carried out of it.
            assertFalse(Regex("""MIN\(q\d+\.c1h""").containsMatchIn(sql), "$cypher: $sql")
        }
        // The list built once for each row, where each key built it again (drivine-cypher-spec#587).
        assertEquals(1, listsBuilt(compiler.compile("MATCH (n:K) WITH n ORDER BY n.s RETURN DISTINCT [n.k] AS l", emptyMap()).sql))
    }

    @Test
    fun aDistinctWhoseOrderIsSeenIsKeyedAsBeforeWhereNoViewIsJoined() {
        for (cypher in listOf(
            // Beside a variable-length walk, where a sort's view is joined to none either.
            "MATCH (a:K)-[*1..2]->(n:K) WITH n ORDER BY n.s RETURN DISTINCT [n.k] AS l",
            // Its item holds a subquery.
            "UNWIND [1, 1, 2] AS k RETURN DISTINCT [x IN [k, 0.0/0.0] | x] AS l ORDER BY l[0]",
        )) {
            val sql = compiler.compile(cypher, emptyMap()).sql
            // Keyed over the item's column by the query that groups the rows, as before.
            assertTrue(Regex("""^GROUP BY NULLIF\(STANDARD_HASH\(REGEXP_REPLACE\(JSON_SERIALIZE\((q\d+)\.c1 """).containsMatchIn(groupBy(sql)), "$cypher: $sql")
            assertFalse(keyView.containsMatchIn(sql) || "c1h1" in sql, "$cypher: $sql")
        }
    }

    @Test
    fun countDistinctOfAListOrAMapReadsTheColumnsOfAViewBesideTheRows() {
        for (cypher in listOf(
            "MATCH (n:K) RETURN count(DISTINCT [n.k]) AS c",
            "MATCH (n:K) RETURN n.s AS s, count(DISTINCT {a: n.k}) AS c",
            "UNWIND [[1.0e-200], [0], [1], [1.0]] AS l RETURN count(DISTINCT l)",
        )) {
            val sql = compiler.compile(cypher, emptyMap()).sql
            val gk = countView.find(sql)?.groupValues?.get(1)
            assertTrue(gk != null && counts(sql).single().contains("(count(DISTINCT $gk.h) + count(DISTINCT CASE WHEN $gk.e IS NULL THEN $gk.v END))"), "$cypher: $sql")
            assertFalse(keyed(counts(sql).single()), "$cypher: $sql")
        }
    }

    @Test
    fun aCompilerReusedReadsTheViewsOfTheStatementItCompilesAlone() {
        // The views a compiler keeps the names of are another statement's, after it: a count's, a group's, both.
        val statements = listOf(
            "MATCH (n:K) RETURN count(DISTINCT [n.k]) AS c",
            "MATCH (n:K) RETURN [n.k] AS l, count(*) AS c",
            "MATCH (n:K) RETURN [n.s] AS l, count(DISTINCT [n.k]) AS c",
            "MATCH (n:K) OPTIONAL MATCH (n)-->(m:K) RETURN [n.k] AS l, count(DISTINCT [m.k]) AS c",
        )
        for (first in statements) for (next in statements) {
            val reused = OracleCypherCompiler("g", true, true, emptySet())
            reused.compile(first, emptyMap())
            assertEquals(OracleCypherCompiler("g", true, true, emptySet()).compile(next, emptyMap()).sql, reused.compile(next, emptyMap()).sql, "$first, then $next")
        }
    }

    @Test
    fun countDistinctOfAListOrAMapIsKeyedAsBeforeWhereNoViewIsJoined() {
        for (cypher in listOf(
            // Beside a variable-length walk, where a sort's view is joined to none either.
            "MATCH (a:K)-[*1..2]->(b:K) RETURN count(DISTINCT [b.k]) AS c",
            // With no rows to join it beside.
            "RETURN count(DISTINCT [1.0e-200]) AS c",
            // A list that holds a subquery.
            "MATCH (n:K) RETURN count(DISTINCT [(n)-->(m) | m.k]) AS c",
        )) {
            val sql = compiler.compile(cypher, emptyMap()).sql
            assertFalse(countView.containsMatchIn(sql), "$cypher: $sql")
            assertTrue("(count(DISTINCT NULLIF(STANDARD_HASH(REGEXP_REPLACE(JSON_SERIALIZE(" in sql, "$cypher: $sql")
        }
        // In a statement that writes, which keys such values by their JSON.
        val written = compiler.compile("MATCH (n:K) CREATE (:X) RETURN count(DISTINCT [n.k]) AS c", emptyMap()).sql
        assertFalse(countView.containsMatchIn(written) || "STANDARD_HASH" in written, written)
    }

    @Test
    fun aUnionNumbersItsRowsByKeyColumnsWorkedOutOfEachQuerysColumns() {
        for (cypher in listOf(
            "MATCH (n:K) RETURN [n.k] AS l UNION MATCH (m:K) RETURN [m.k] AS l",
            "MATCH (n:K) RETURN n.k AS k UNION MATCH (m:K) RETURN m.k AS k",
            "MATCH (n:K) RETURN [n.k] AS l, n.s AS s UNION MATCH (m:K) RETURN [m.k] AS l, m.s AS s",
            "RETURN COUNT { MATCH (n:K) RETURN [n.k] AS l UNION MATCH (m:K) RETURN [m.k] AS l }",
            "CALL { MATCH (n:K) RETURN [n.k] AS l UNION MATCH (m:K) RETURN [m.k] AS l } RETURN count(*)",
            "CALL { MATCH (n:K) RETURN [n.k] AS l, n.s AS s UNION MATCH (m:K) RETURN [m.k] AS l, m.s AS s } RETURN l, s",
            // Each query reads a variable of the rows before, through the query its rows are put in.
            "MATCH (a:K) CALL (a) { MATCH (n:K) WHERE n.s = a.s RETURN [n.k] AS l UNION MATCH (m:K) WHERE m.s = a.s RETURN [m.k] AS l } RETURN l",
            "MATCH (a:K) RETURN COUNT { MATCH (n:K) WHERE n.s = a.s RETURN [n.k] AS l UNION MATCH (m:K) WHERE m.s = a.s RETURN [m.k] AS l } AS c",
        )) {
            val sql = compiler.compile(cypher, emptyMap()).sql
            val read = partitions(sql)
            assertTrue(read.isNotEmpty() && read.all { keys -> keys.split(", ").all { Regex("""u\.\w+""").matches(it) } }, "$cypher: $sql")
            // Of the columns of each query's rows, which Oracle merges into none.
            val queries = Regex("""SELECT (uk\d+)\.\*, .* AS \w*k1\b""").findAll(sql).map { it.groupValues[1] }.toList()
            assertEquals(2, queries.size, "$cypher: $sql")
            assertTrue(queries.all { ") $it" in sql } && Regex("""SELECT /\*\+ NO_MERGE \*/ (\d AS part, ROWNUM AS n, )?q\d*\.""").findAll(sql).count() == 2, "$cypher: $sql")
        }
    }

    @Test
    fun aUnionReadsAListsKeysOfAViewThatWorksItsTextOutOnceForEachRow() {
        for (cypher in listOf(
            "MATCH (n:K) RETURN [n.k] AS l UNION MATCH (m:K) RETURN [m.k] AS l",
            "CALL { MATCH (n:K) RETURN [n.k] AS l UNION MATCH (m:K) RETURN [m.k] AS l } RETURN count(*)",
            "RETURN COUNT { MATCH (n:K) RETURN [n.k] AS l UNION MATCH (m:K) RETURN [m.k] AS l }",
        )) {
            val sql = compiler.compile(cypher, emptyMap()).sql
            // In CALL { … }, each query keeps its rows distinct too, by a view of its own.
            val views = keyView.findAll(sql).map { it.groupValues[1] }.toList()
            val read = views.filter { gk ->
                Regex("""THEN CAST\($gk\.t AS VARCHAR2\(4000\)\) ELSE 'h' \|\| RAWTOHEX\(STANDARD_HASH\($gk\.t, 'SHA256'\)\) END AS \w*k1, CASE WHEN $gk\.e IS NULL THEN $gk\.v END AS \w*k2""").containsMatchIn(sql)
            }
            assertEquals(2, read.size, "$cypher: $sql")
            // Each query builds its list once, and each view writes its text out once.
            assertEquals(2, listsBuilt(sql), "$cypher: $sql")
            assertEquals(views.size, textsWritten(sql), "$cypher: $sql")
        }
        // A value of a kind the statement doesn't know is keyed over its column, with no view (drivine-cypher-spec#598).
        val open = compiler.compile("MATCH (n:K) RETURN n.k AS k UNION MATCH (m:K) RETURN m.k AS k", emptyMap()).sql
        assertFalse(keyView.containsMatchIn(open), open)
        assertTrue(Regex("""JSON_SERIALIZE\(uk\d+\.result RETURNING""").containsMatchIn(open), open)
    }

    @Test
    fun aUnionKeysEachItemAsItsKindHasIt() {
        // A node beside a list: the node by its identity, the list by the view's columns.
        val node = compiler.compile("MATCH (n:K) RETURN [n.k] AS l, n AS x UNION MATCH (m:K) RETURN [m.k] AS l, m AS x", emptyMap()).sql
        assertEquals(listOf("u.k1, u.k2, u.k3, u.identity"), partitions(node), node)
        assertEquals(2, keyView.findAll(node).count(), node)
        // A list in one query, a value of a kind the statement doesn't know in the other: keyed over the column, with no view.
        val mixed = compiler.compile("MATCH (n:K) RETURN [n.k] AS l UNION MATCH (m:K) RETURN m.l AS l", emptyMap()).sql
        assertTrue(partitions(mixed).single().startsWith("u.k1, u.k2") && !keyView.containsMatchIn(mixed), mixed)
        assertEquals(2, Regex("""JSON_SERIALIZE\((uk\d+)\.result RETURNING""").findAll(mixed).map { it.groupValues[1] }.toSet().size, mixed)
        // UNION ALL keeps each row, keyed by nothing.
        val all = compiler.compile("MATCH (n:K) RETURN [n.k] AS l UNION ALL MATCH (m:K) RETURN [m.k] AS l", emptyMap()).sql
        assertFalse(Regex("""\b(uk|gk)\d+\b""").containsMatchIn(all) || "NO_MERGE" in all, all)
    }

    @Test
    fun aUnionIsKeyedAsBeforeWhereAQueryMayJoinNoViewBesideItsRows() {
        for (cypher in listOf(
            // With no rows to join it beside.
            "RETURN [1.0] AS l UNION MATCH (m:K) RETURN [m.k] AS l",
            // Beside a variable-length walk.
            "MATCH (a:K)-[*1..2]->(n:K) RETURN [n.k] AS l UNION MATCH (m:K) RETURN [m.k] AS l",
            // An item that holds a subquery.
            "MATCH (n:K) RETURN [(n)-->(o) | o.k] AS l UNION MATCH (m:K) RETURN [m.k] AS l",
            "CALL { RETURN [1.0] AS l UNION MATCH (m:K) RETURN [m.k] AS l } RETURN count(*)",
        )) {
            val sql = compiler.compile(cypher, emptyMap()).sql
            // Numbered by the keys written out over each row's result, as before.
            val read = partitions(sql)
            assertTrue(read.isNotEmpty() && read.all { keys -> "JSON_SERIALIZE(u." in keys }, "$cypher: $sql")
            assertFalse(Regex("""\buk\d+\b""").containsMatchIn(sql), "$cypher: $sql")
        }
    }

    @Test
    fun collectDistinctNumbersItsItemsByKeyColumnsOfAViewOverThem() {
        for (cypher in listOf(
            "MATCH (n:K) RETURN n.s AS s, size(collect(DISTINCT [n.k])) AS c",
            "MATCH (n:K) RETURN collect(DISTINCT n.k) AS c",
            "UNWIND [{a: 1.0e200}, {a: -1.0e200}] AS m RETURN collect(DISTINCT m)",
        )) {
            val sql = compiler.compile(cypher, emptyMap()).sql
            assertTrue("FROM (SELECT /*+ NO_MERGE */ e.item_no, e.item, " in sql, "$cypher: $sql")
            val read = partitions(sql)
            assertTrue(read.isNotEmpty() && read.all { keys -> keys.split(", ").all { Regex("""k\.k\d+""").matches(it) } }, "$cypher: $sql")
        }
    }

    @Test
    fun aValueOfAKindTheStatementDoesNotKnowIsKeyedWhereItIsReadAsBefore() {
        // A view beside each row cost a group of scalars about twice as long (drivine-cypher-spec#598), so these stay as they are.
        for (cypher in listOf("MATCH (n:K) RETURN n.l AS l, count(*) AS c", "MATCH (n:K) RETURN DISTINCT n.l AS l")) {
            val sql = compiler.compile(cypher, emptyMap()).sql
            assertTrue("IN ('array', 'object') THEN NULLIF(STANDARD_HASH(REGEXP_REPLACE(JSON_SERIALIZE(" in groupBy(sql), "$cypher: $sql")
            assertFalse("LATERAL (SELECT /*+ NO_MERGE */ gk" in sql, "$cypher: $sql")
        }
        val counted = compiler.compile("MATCH (n:K) RETURN count(DISTINCT n.l) AS c", emptyMap()).sql
        assertTrue("count(DISTINCT NULLIF(STANDARD_HASH(REGEXP_REPLACE(JSON_SERIALIZE(CASE WHEN " in counted, counted)
        assertFalse("LATERAL (SELECT /*+ NO_MERGE */ gk" in counted, counted)
    }

    @Test
    fun postgresAndSqliteKeyAsBefore() {
        for (cypher in listOf(
            "MATCH (n:K) WITH n ORDER BY n.s RETURN DISTINCT [n.k] AS l",
            "MATCH (n:K) RETURN count(DISTINCT [n.k]) AS c",
            "MATCH (n:K) RETURN [n.k] AS l UNION MATCH (m:K) RETURN [m.k] AS l",
            "RETURN COUNT { MATCH (n:K) RETURN [n.k] AS l UNION MATCH (m:K) RETURN [m.k] AS l }",
            "CALL { MATCH (n:K) RETURN [n.k] AS l UNION MATCH (m:K) RETURN [m.k] AS l } RETURN count(*)",
            "MATCH (n:K) RETURN n.s AS s, size(collect(DISTINCT [n.k])) AS c",
        )) {
            for (sql in listOf(PostgresCypherCompiler("g").compile(cypher, emptyMap()).sql, SqliteCypherCompiler("g").compile(cypher, emptyMap()).sql)) {
                assertFalse("NO_MERGE" in sql || Regex("""\bc1h\d|\bu\.(\w+_)?k\d|\bk\.k\d|\bgk\d""").containsMatchIn(sql), "$cypher: $sql")
            }
        }
    }
}
