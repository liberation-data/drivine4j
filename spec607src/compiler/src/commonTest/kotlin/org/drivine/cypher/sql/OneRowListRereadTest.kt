package org.drivine.cypher.sql

import org.drivine.DrivineInternalApi
import org.drivine.cypher.api.Compiled
import org.drivine.cypher.api.CypherCompiler
import org.drivine.cypher.api.GraphOptions
import org.drivine.cypher.api.Store
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * On Postgres, and on Oracle by keys ([oracleComparesTheItemsReadAgainByKeys]), `x IN list` in a `WHERE`, of a list a
 * `WITH` of one row binds, reads the list again from that `WITH`'s own query, apart from the row, so Postgres joins its items to the rows once, as a hashed semi-join: read beside the row, it
 * unnested the list again for each row, and `MATCH (n:T) WITH collect(n.k) AS ks MATCH (m:T) WHERE m.k IN ks` took 14.8 s
 * over 10,000 nodes, and 0.02 s read again (drivine-cypher-spec#528). The comparison is the one it was; only where the list is
 * read from changes, and only where the `WITH`'s query gives the same one row each time it is read: queries.yaml's
 * "x IN a list a WITH of one row collects" pins the answers on every store.
 */
@OptIn(DrivineInternalApi::class)
class OneRowListRereadTest {

    private fun sql(cypher: String, store: Store = Store.POSTGRES): String =
        (CypherCompiler.compile(store, GraphOptions("g"), cypher, emptyMap()) as Compiled).sql

    /** Whether [sql] reads a `WITH`'s query again in an `EXISTS`, apart from the row. */
    private fun reread(sql: String) = Regex("EXISTS \\(SELECT 1 FROM \\(\\s*SELECT").containsMatchIn(sql)

    private val collected = "MATCH (n:T) WITH collect(n.k) AS ks MATCH (m:T) WHERE m.k IN ks RETURN count(m)"

    @Test
    fun aListAWithOfOneRowCollectsIsReadAgainApartFromTheRow() {
        val sql = sql(collected)
        assertTrue(reread(sql), sql)
        // Its query is read twice, and the EXISTS reads none of the row's list: only the row's value.
        assertEquals(2, Regex("json_agg\\(").findAll(sql).count(), sql)
        val exists = sql.substring(sql.indexOf("EXISTS ("))
        assertFalse(Regex("\\bw3\\.").containsMatchIn(exists), sql)
        // The row's list is still tested for null, beside the EXISTS: a CASE around it kept Postgres from joining it.
        assertTrue(sql.contains("NOT (COALESCE(jsonb_typeof(w3.c1), 'null') = 'null') AND EXISTS ("), sql)
        assertFalse(sql.contains("ELSE EXISTS"), sql)
    }

    @Test
    fun soIsOneOfConditionsJoinedByAndBesideOthersAWithOfOneRowGives() {
        for (cypher in listOf(
            "MATCH (n:T) WITH collect(n.k) AS ks MATCH (m:T) WHERE m.k IN ks AND m.k > 3 RETURN count(m)",
            "MATCH (n:T) WITH collect(n.k) AS ks, count(*) AS c MATCH (m:T) WHERE m.k IN ks AND c > 1 RETURN m.k",
            "MATCH (n:T) WITH 1 AS one, 'x' AS p, collect(n.k) AS ks MATCH (m:T) WHERE m.k IN ks RETURN m.k",
            "UNWIND [1, 2.0, 'x'] AS v WITH collect(v) AS ks MATCH (m:T) WHERE m.k IN ks RETURN m.k",
            "MATCH (n:T) WITH collect(n.k) AS ks OPTIONAL MATCH (m:T) WHERE m.k IN ks RETURN m.k",
        )) assertTrue(reread(sql(cypher)), cypher)
    }

    /** A parameter the `WITH`'s query reads is read twice by name, bound once, and a `WITH DISTINCT` of its one row is still one. */
    @Test
    fun aParameterTheWithReadsIsBoundOnceWhereItsQueryIsReadTwice() {
        val cypher = "MATCH (n:T) WHERE n.g = \$g WITH DISTINCT collect(n.k) AS ks MATCH (m:T) WHERE m.k IN ks RETURN m.k"
        val compiled = CypherCompiler.compile(Store.POSTGRES, GraphOptions("g"), cypher, mapOf("g" to 1)) as Compiled
        assertTrue(reread(compiled.sql), compiled.sql)
        assertEquals(2, Regex("\\\$\\w*g\\b").findAll(compiled.sql).count(), compiled.sql)
        assertEquals(1, compiled.parameters.size, compiled.parameters.toString())
    }

    /** A `WITH` of one row for each row a subquery is read for reads that row again where its list is read again: so does its query. */
    @Test
    fun aWithInASubqueryIsReadAgainForTheRowItIsReadFor() {
        val sql = sql("MATCH (p:P) RETURN COUNT { MATCH (p)-[:R]->(m:M) WITH collect(m.t) AS ts MATCH (n:M) WHERE n.t IN ts RETURN n } AS c")
        assertTrue(reread(sql), sql)
        assertEquals(2, Regex("e\\d+\\.src = n1\\.nid").findAll(sql).count(), sql)
    }

    /**
     * A list read so is the row's only where the `WITH` gives one row, the same each time its query is read, in a statement
     * that only reads, and a row is kept only where the test is true: elsewhere it is read beside the row, as before.
     */
    @Test
    fun elsewhereTheListIsReadBesideTheRowAsBefore() {
        for (cypher in listOf(
            // Not a condition every kept row passes: NOT, OR, and an item of a RETURN read null apart from false.
            "MATCH (n:T) WITH collect(n.k) AS ks MATCH (m:T) WHERE NOT m.k IN ks RETURN m.k",
            "MATCH (n:T) WITH collect(n.k) AS ks MATCH (m:T) WHERE m.k IN ks OR m.k > 3 RETURN m.k",
            "MATCH (n:T) WITH collect(n.k) AS ks MATCH (m:T) RETURN m.k IN ks",
            // A WITH of a row for each group, by a key, or by an item that holds an aggregate, which may be a subquery's own.
            "MATCH (n:T) WITH n.g AS g, collect(n.k) AS ks MATCH (m:T) WHERE m.k IN ks RETURN m.k",
            "MATCH (n:T) WITH COUNT { MATCH (n)-->(x) RETURN count(x) AS c } AS d, collect(n.k) AS ks MATCH (m:T) WHERE m.k IN ks RETURN m.k",
            "MATCH (n:T) WITH collect(n.k)[0..5] AS ks MATCH (m:T) WHERE m.k IN ks RETURN m.k",
            // Rows a query may read otherwise each time: kept after a SKIP or a LIMIT, or beside a randomUUID().
            "MATCH (n:T) WITH n ORDER BY n.k LIMIT 5 WITH collect(n.k) AS ks MATCH (m:T) WHERE m.k IN ks RETURN m.k",
            "MATCH (n:T) WITH n SKIP 5 WITH collect(n.k) AS ks MATCH (m:T) WHERE m.k IN ks RETURN m.k",
            "UNWIND range(1, 9) AS i WITH collect(randomUUID()) AS ks MATCH (m:T) WHERE m.k IN ks RETURN m.k",
            // One of a shortestPath's shortest paths, which may be another each time it is read.
            "MATCH p = shortestPath((a:T)-[*]-(b:U)) WITH collect(nodes(p)[1].k) AS ks MATCH (m:T) WHERE m.k IN ks RETURN m.k",
            // A statement that writes.
            "MATCH (n:T) WITH collect(n.k) AS ks MATCH (m:T) WHERE m.k IN ks SET m.hit = true",
            // A write before the WITH: its query is not read again, as it would make again what it made.
            "CREATE (x:T {k: 1}) WITH collect(x.k) AS ks MATCH (m:T) WHERE m.k IN ks RETURN m.k",
            "MATCH (n:T) SET n.z = 1 WITH collect(n.k) AS ks MATCH (m:T) WHERE m.k IN ks RETURN m.k",
            // A list that is the row's, not a WITH's column: a property, and one passed on by a WITH of many rows.
            "MATCH (n:T) WITH collect(n.k) AS ks MATCH (m:T) WITH m, ks MATCH (o:T) WHERE o.k IN ks RETURN o.k",
        )) {
            assertFalse(reread(sql(cypher)), "$cypher\n${sql(cypher)}")
            assertFalse(keyed(sql(cypher, Store.ORACLE)), "$cypher\n${sql(cypher, Store.ORACLE)}")
        }
    }

    /** Whether [sql], Oracle's, compares the value with the items read again by their keys, as a hashed semi-join. */
    private fun keyed(sql: String) = sql.contains("EXISTS (SELECT /*+ HASH_SJ NO_COALESCE_SQ */ 1 FROM (SELECT ")

    /**
     * On Oracle, the items read again are compared with the value by keys, each with `=` alone, so Oracle joins them once,
     * hashed: a list, a map or NaN passes that by the one item of its kind, and is compared by the EXISTS of the row's own
     * list, as before; a number, a short text or a truth value never is. writes.yaml's "x IN a list a WITH of one row
     * collects, compared exactly" pins Neo4j's answers for the values whose keys could be mistaken.
     */
    @Test
    fun oracleComparesTheItemsReadAgainByKeys() {
        val sql = sql(collected, Store.ORACLE)
        assertTrue(keyed(sql), sql)
        val keyed = sql.substring(sql.indexOf("EXISTS (SELECT /*+ HASH_SJ NO_COALESCE_SQ */"))
        // The one item every list, map and NaN matches, and the row's own list read for them alone.
        assertTrue(keyed.contains("UNION ALL SELECT 'h', 0D, 0, '0' FROM DUAL) rk WHERE rk.k = "), sql)
        assertTrue(Regex("<> 'h' OR EXISTS \\(.*JSON_TABLE\\(w3\\.c1, ").containsMatchIn(keyed), sql)
        // The EXISTS beside it reads the row's own list as an alias of its own, and compares only that alias's items.
        val beside = keyed.substring(keyed.indexOf("<> 'h' OR EXISTS"))
        val itemAlias = Regex("JSON_TABLE\\(w3\\.c1, [^)]*\\)\\) (i\\d+) WHERE").find(beside)?.groupValues?.get(1)
        assertTrue(itemAlias != null, beside)
        assertFalse(keyed.substring(0, keyed.indexOf("<> 'h' OR EXISTS")).contains("$itemAlias."), keyed)
        assertFalse(Regex("\\brk\\.|\\bw[0-9]+\\.").findAll(beside).any { !it.value.startsWith("w3") }, beside)
        // The keys alone join the items to the row, each read of one side: no subquery the row's keys are read from, and not
        // the row's list, which the EXISTS beside it alone reads.
        val join = keyed.substring(keyed.indexOf(") rk WHERE "), keyed.indexOf(" AND (CASE WHEN"))
        assertFalse(join.contains("SELECT") || join.contains("w3."), join)
        assertEquals(4, Regex("rk\\.[kdet] = ").findAll(join).count(), join)
        // A text is compared as a VARCHAR2, never as JSON, which `=` refuses past about 32 KB (ORA-40180): one past 4,000
        // bytes, or empty, which none holds, is of the kind every list and map is, and compared by the EXISTS beside it.
        assertFalse(join.contains("RETURNING JSON") || join.contains("JSON('0')"), join)
        val items = keyed.substring(0, keyed.indexOf(") rk WHERE "))
        for (side in listOf(items, join)) assertTrue(Regex("= 'string' THEN CASE WHEN JSON_VALUE\\([^()]+\\) IS NULL THEN 'h' ELSE 's' END").containsMatchIn(side), side)
    }

    /** A value that is no property, a function's or a parameter, is compared by keys too. */
    @Test
    fun oracleComparesAValueThatIsNoPropertyByKeysToo() {
        for (value in listOf("toString(m.k)", "\$p")) {
            val cypher = "MATCH (n:T) WITH collect(n.k) AS ks MATCH (m:T) WHERE $value IN ks RETURN count(m)"
            val compiled = CypherCompiler.compile(Store.ORACLE, GraphOptions("g"), cypher, mapOf("p" to 1)) as Compiled
            assertTrue(keyed(compiled.sql), compiled.sql)
        }
    }

    @Test
    fun sqliteReadsTheListBesideTheRowAsBefore() {
        assertFalse(reread(sql(collected, Store.SQLITE)))
        assertFalse(keyed(sql(collected, Store.SQLITE)))
    }
}
