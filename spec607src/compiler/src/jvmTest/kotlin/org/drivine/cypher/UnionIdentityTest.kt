package org.drivine.cypher

import org.drivine.cypher.sql.OracleCypherCompiler
import org.drivine.cypher.sql.PostgresCypherCompiler
import org.drivine.cypher.sql.SqliteCypherCompiler
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * A `UNION` without `ALL` compares a row that holds a node or a relationship by its identity, carried beside the row's
 * `result`, so two different nodes or relationships with equal properties are two rows, as on a graph engine
 * (drivine4j#213); a row that holds none is compared by its value alone, its SQL as it was. What the stores give is the
 * spec's, in `writes.yaml` ("A UNION keeps different nodes with equal properties apart" and the cases after it) and
 * `queries.yaml` ("UNION of different relationships with equal properties").
 */
class UnionIdentityTest {

    private val compilers = listOf(PostgresCypherCompiler("g"), OracleCypherCompiler("g"), SqliteCypherCompiler("g"))

    private fun each(check: (name: String, sql: (String) -> String) -> Unit) =
        compilers.forEach { compiler -> check(compiler::class.simpleName!!) { cypher -> compiler.compile(cypher).sql } }

    /**
     * The terms the statement's `UNION` groups its rows by, as `GROUP BY …`. Where an item may be a number, Oracle groups by its keys
     * beside the result, and SQLite by its value in its place (drivine-cypher-spec#315). Where one may be a list or a map, Oracle
     * numbers its rows by its keys, each group's first kept (drivine-cypher-spec#582): those keys, written as a `GROUP BY`.
     */
    private fun unionGroupBy(sql: String): String {
        sql.lines().lastOrNull { it.trim().startsWith("GROUP BY ") && "u.result" in it }?.let { return it.trim() }
        val keys = Regex("""ROW_NUMBER\(\) OVER \(PARTITION BY (.*) ORDER BY u\.part \* 1000000000\.0 \+ u\.n\) AS rn""").find(sql)!!.groupValues[1]
        // Oracle's keys are worked out of each query's columns, `k1`, …, some read of a view that works a list's text out once
        // for each row (drivine-cypher-spec#587): read back over the result, as the numbering wrote them before.
        val head = Regex("""SELECT (uk\d+)\.\*, (.*)\n""").find(sql) ?: return "GROUP BY $keys"
        val worked = keyColumns(head.groupValues[2]).mapValues { (_, key) -> overResult(sql, key).replace("${head.groupValues[1]}.", "u.") }
        return "GROUP BY " + Regex("""\bu\.(k\d+)\b""").replace(keys) { worked[it.groupValues[1]] ?: it.value }
    }

    /** The key [key], each read of a view's `v`, `e` or `t` written out over the value the view works out, as before. */
    private fun overResult(sql: String, key: String): String = Regex("""\b(gk\d+)\.([vet])\b""").replace(key) { read ->
        val gk = read.groupValues[1]
        val value = Regex("""\(SELECT /\*\+ NO_MERGE \*/ ((?:(?!SELECT).)*?) AS v FROM DUAL\) ${gk}v\)""").find(sql)!!.groupValues[1]
        val text = "JSON_SERIALIZE($value RETURNING VARCHAR2(32767) ORDERED EXTENDED NULL ON ERROR)"
        when (read.groupValues[2]) {
            "v" -> value
            "e" -> text
            else -> Regex("""${gk}t\.e, (.*?) AS t FROM \(SELECT""").find(sql)!!.groupValues[1].replace("${gk}t.e", text)
        }
    }

    /** Of the keys [keys] a query works out, `… AS k1, … AS k2`, each named. */
    private fun keyColumns(keys: String): Map<String, String> {
        val named = linkedMapOf<String, String>()
        var at = 0
        while (true) {
            val name = (if (at > keys.length) null else Regex(""" AS (k${named.size + 1})(?=, |$)""").find(keys, at)) ?: return named
            named[name.groupValues[1]] = keys.substring(at, name.range.first)
            at = name.range.last + 3
        }
    }

    /** The select list of each query of the statement's `UNION`, as the union reads it. */
    private fun partHeads(sql: String): List<String> =
        Regex("""SELECT (?:/\*\+ NO_MERGE \*/ )?(\d+ AS part, .*?) FROM \(\n""").findAll(sql).map { it.groupValues[1] }.toList()

    @Test
    fun `a UNION of values holds no identity, and groups its rows by their result alone`() {
        each { store, sql ->
            listOf(
                "UNWIND [3, 1] AS x RETURN x AS v UNION UNWIND [2, 3] AS x RETURN x AS v",
                "MATCH (p:Person) RETURN {name: p.name} AS row UNION MATCH (m:Movie) RETURN {name: m.title} AS row",
                "MATCH (p:Person) RETURN p.name AS n, p.born AS b UNION MATCH (p:Person) RETURN p.name AS n, null AS b",
            ).forEach { cypher ->
                val compiled = sql(cypher)
                assertFalse("identity" in compiled, "$store: $compiled")
                // Of values that may be numbers, by the result alone on Postgres. SQLite keys a map, which may hold a number, by
                // drivine_value_key, so {name: 1} is one with {name: 1.0} (drivine-cypher-spec#315); Oracle by its text, each double
                // it writes exactly unwrapped (drivine-cypher-spec#582).
                if (store == "PostgresCypherCompiler") assertEquals("GROUP BY u.result", unionGroupBy(compiled), "$store: $compiled")
                if ("{name:" in cypher && store == "SqliteCypherCompiler") assertTrue("drivine_value_key(u.result)" in unionGroupBy(compiled), "$store: $compiled")
                if ("{name:" in cypher && store == "OracleCypherCompiler") assertTrue("JSON_SERIALIZE(u.result RETURNING VARCHAR2(32767) ORDERED EXTENDED NULL ON ERROR)" in unionGroupBy(compiled), "$store: $compiled")
            }
        }
    }

    @Test
    fun `a UNION of nodes or relationships gives each row's identity after its result, and groups by both`() {
        each { store, sql ->
            listOf(
                "MATCH (a:A) RETURN a AS n UNION MATCH (b:B) RETURN b AS n",
                "MATCH ()-[r:R]->() RETURN r AS e UNION MATCH ()-[s:S]->() RETURN s AS e",
                "MATCH (a:A) RETURN {x: a} AS m UNION MATCH (b:B) RETURN {x: b} AS m",
                "MATCH (c:C) RETURN [{x: [c]}] AS m UNION MATCH (d:D) RETURN [{x: [d]}] AS m",
                "MATCH (c:C) RETURN collect(c) AS m UNION MATCH (d:D) RETURN collect(d) AS m",
                "MATCH (c:C) RETURN c AS n, c.x AS k UNION MATCH (d:D) RETURN d AS n, d.x AS k",
            ).forEach { cypher ->
                val compiled = sql(cypher)
                val heads = partHeads(compiled)
                assertEquals(2, heads.size, "$store: $compiled")
                heads.forEachIndexed { i, head ->
                    assertTrue(head.startsWith("${i + 1} AS part, "), "$store: $head")
                    assertTrue(head.endsWith(" AS result, q.identity AS identity"), "$store: $head")
                }
                // An item that may be a number, `c.x`, is keyed before the identity on Oracle and SQLite (drivine-cypher-spec#315).
                val groupBy = unionGroupBy(compiled)
                if ("c.x" !in cypher || store == "PostgresCypherCompiler") assertEquals("GROUP BY u.result, u.identity", groupBy, "$store: $compiled")
                else assertTrue(groupBy.startsWith("GROUP BY ") && groupBy.endsWith(", u.identity"), "$store: $compiled")
                // What the statement gives is the result alone, as before.
                assertTrue(Regex("""^SELECT (/\*\+ [A-Z_ ]+ \*/ )?d\.result FROM \(\n""").containsMatchIn(compiled), "$store: $compiled")
            }
        }
    }

    @Test
    fun `a query whose rows hold no node beside one whose rows do gives its value as its identity`() {
        each { store, sql ->
            val compiled = sql("MATCH (c:C) RETURN c AS n UNION RETURN {x: 1} AS n")
            val (first, second) = partHeads(compiled)
            assertTrue(first.endsWith(" AS result, q.identity AS identity"), "$store: $first")
            val result = second.removePrefix("2 AS part, ").substringAfter(" AS n, ").substringBefore(" AS result")
            assertEquals("$result AS result, $result AS identity", second.substringAfter(" AS n, "), "$store: $second")
        }
    }

    @Test
    fun `where a query may give a node without its identity, the UNION compares each by its value, as before`() {
        each { store, sql ->
            listOf(
                "MATCH (c:C) RETURN c AS n UNION MATCH (c:C) RETURN head(collect(c)) AS n",
                "MATCH (c:C) RETURN c AS n UNION MATCH (c:C) RETURN coalesce(c, c) AS n",
                "MATCH (c:C) RETURN COUNT { RETURN c AS n UNION RETURN coalesce(c, c) AS n }",
            ).forEach { cypher ->
                val compiled = sql(cypher)
                assertFalse("AS identity FROM" in compiled, "$store: $compiled")
            }
            // In a CALL, each query gives its value as its identity, and the CALL's value has none.
            val called = sql("MATCH (c:C) CALL (c) { RETURN {x: c} AS m UNION RETURN {x: head(collect(c))} AS m } RETURN count(DISTINCT m)")
            assertEquals(2, Regex("""q\d+\.c1\)? AS c1_identity""").findAll(called).count(), "$store: $called")
            assertFalse(Regex("""DISTINCT [^\n]*c1_identity""").containsMatchIn(called), "$store: $called")
        }
    }

    @Test
    fun `UNION ALL holds no identity`() {
        each { store, sql ->
            val compiled = sql("MATCH (a:A) RETURN {x: a} AS m UNION ALL MATCH (a:A) RETURN {x: a} AS m")
            assertFalse(" AS identity" in compiled, "$store: $compiled")
        }
    }

    @Test
    fun `a UNION in COUNT compares its rows by identity, and one in EXISTS, which keeps no row once, holds none`() {
        each { store, sql ->
            val counted = sql("MATCH (c:C), (d:D) RETURN COUNT { RETURN c AS n UNION RETURN d AS n }")
            assertEquals(2, Regex("""AS result, q\.identity AS identity FROM""").findAll(counted).count(), "$store: $counted")
            val plain = sql("MATCH (p:Person) RETURN COUNT { MATCH (p)-[:KNOWS]-(f) RETURN f.name AS n UNION MATCH (p)-[:ACTED_IN]->(m) RETURN m.title AS n }")
            assertFalse("identity" in plain, "$store: $plain")
            val exists = sql("MATCH (p:Person) WHERE EXISTS { MATCH (p)-[:KNOWS]->(f) RETURN f UNION MATCH (p)-[:ACTED_IN]->(f) RETURN f } RETURN p.name")
            assertFalse("identity" in exists, "$store: $exists")
        }
    }

    @Test
    fun `in a CALL, a query whose map holds no node gives its value as its identity beside one whose map does`() {
        val postgres = PostgresCypherCompiler("g")
        fun heads(cypher: String) = Regex("""SELECT (q\d+\..*?) FROM \(\n""").findAll(postgres.compile(cypher).sql).map { it.groupValues[1].replace(Regex("""q\d+\."""), "q.") }.toList()
        assertEquals(
            listOf("q.c1, q.c1_identity", "q.c1, q.c1 AS c1_identity"),
            heads("MATCH (c:C) CALL (c) { RETURN {x: c} AS m UNION RETURN {x: {x: 1}} AS m } RETURN count(*)"),
        )
        // The first query's too, where it is the one without, and after the CALL the value is read by that identity.
        val first = postgres.compile("MATCH (c:C) CALL (c) { RETURN {x: 1} AS m UNION ALL RETURN {x: c} AS m } RETURN count(DISTINCT m)").sql
        assertTrue("CAST(q" in first && ".c1 AS jsonb) AS c1_identity" in first, first)
        assertTrue(Regex("""count\(DISTINCT NULLIF\(c\d+\.c1_identity""").containsMatchIn(first), first)
    }
}
