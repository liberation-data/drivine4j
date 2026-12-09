package org.drivine.cypher.sql

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * An order term Oracle works out of the items of a query that groups or keeps its rows distinct, which may be a number of a
 * kind the statement doesn't know, is worked out once in a view of its own beside the rows, and sorted by its number keys read
 * of that view's column: sorted by its JSON alone, which Oracle compares through a decimal `NUMBER`, `ORDER BY l[0]` after
 * `count(*)` put 1e200 before 1e-200 and 0 (liberation-data/drivine-cypher-spec#597). Beside a variable-length walk the term
 * binds nothing it needn't, as before; Postgres and SQLite sort by their JSON, as before.
 */
class OracleWorkedOutSortKeysTest {

    private val compiler = OracleCypherCompiler("g", true, true, emptySet())

    /** The view a term is worked out in, and its name. */
    private val sortView = Regex("""CROSS JOIN LATERAL \(SELECT /\*\+ NO_MERGE \*/ .* AS v FROM DUAL\) (sk\d+)""")

    private fun orderBy(sql: String) = sql.substring(sql.lastIndexOf("ORDER BY "))

    @Test
    fun aTermWorkedOutAfterAGroupOrADistinctIsSortedByItsNumberKeysReadOfAViewOfItsOwn() {
        for (cypher in listOf(
            "MATCH (n:K) RETURN n.l AS l, count(*) AS c ORDER BY l[0]",
            "MATCH (n:K) RETURN n.l AS l, count(*) AS c ORDER BY l[0] DESC",
            "MATCH (n:K) RETURN DISTINCT {a: n.k} AS m ORDER BY m.a",
            "MATCH (n:K) RETURN n.k AS k, count(*) AS c ORDER BY k * 2",
            "MATCH (n:K) RETURN n.k AS k, count(*) AS c ORDER BY k + count(*)",
            "MATCH (n:K) SET n.x = 1 RETURN n.l AS l, count(*) AS c ORDER BY l[0]",
        )) {
            val sql = compiler.compile(cypher, emptyMap()).sql
            val sk = sortView.find(sql)?.groupValues?.get(1) ?: error("No sort view in $cypher: $sql")
            val order = orderBy(sql)
            // Its double, then its exact key, each read of the view's column: no read of the value written out again.
            assertTrue("JSON_VALUE($sk.v, '\$' RETURNING BINARY_DOUBLE NULL ON ERROR TYPE(STRICT))" in order, "$cypher: $sql")
            assertTrue("JSON_VALUE($sk.v, '\$.type()')" in order, "$cypher: $sql")
            assertFalse("p2.c1" in order || "p3.c1" in order, "$cypher: $sql")
        }
    }

    @Test
    fun aTermAWithSortsByCarriesItsKeysOutOfTheView() {
        val sql = compiler.compile("MATCH (n:K) WITH n.l AS l, count(*) AS c ORDER BY l[0] RETURN collect(l[0]) AS ks", emptyMap()).sql
        val sk = sortView.find(sql)?.groupValues?.get(1) ?: error("No sort view: $sql")
        assertTrue(Regex("""JSON_VALUE\($sk\.v, '\$' RETURNING BINARY_DOUBLE NULL ON ERROR TYPE\(STRICT\)\) AS s1_\d""").containsMatchIn(sql), sql)
    }

    @Test
    fun eachTermHasAViewOfItsOwnJoinedBeforeTheOrderAndItsPage() {
        val sql = compiler.compile("MATCH (n:K) RETURN n.l AS l, count(*) AS c ORDER BY l[0], l[1] DESC SKIP 1 LIMIT 2", emptyMap()).sql
        val views = sortView.findAll(sql).map { it.groupValues[1] }.toList()
        assertTrue(views.size == 2 && views.distinct().size == 2, sql)
        val order = orderBy(sql)
        views.forEach { assertTrue("JSON_VALUE(${it}.v, '\$' RETURNING BINARY_DOUBLE NULL ON ERROR TYPE(STRICT))" in order, "$it: $sql") }
        assertTrue(sql.lastIndexOf("CROSS JOIN LATERAL") < sql.lastIndexOf("ORDER BY ") && sql.lastIndexOf("ORDER BY ") < sql.indexOf("OFFSET 1 ROWS"), sql)
    }

    @Test
    fun inACallOrAUnionPartTheViewIsJoinedBesideThatPartsRows() {
        for (cypher in listOf(
            "UNWIND [1, 2] AS x CALL (x) { MATCH (n:K) RETURN n.l AS l, count(*) AS c ORDER BY l[0] LIMIT 1 } RETURN x, l, c",
            "MATCH (n:K) RETURN n.l AS l, count(*) AS c ORDER BY l[0] UNION ALL MATCH (n:K) RETURN n.l AS l, 1 AS c",
        )) {
            val sql = compiler.compile(cypher, emptyMap()).sql
            val view = sortView.find(sql) ?: error("No sort view in $cypher: $sql")
            // It reads the columns of the query just before it, and is sorted by in the ORDER BY just after it.
            val rows = Regex("""\) (p\d+)\s*$""").find(sql.substring(0, view.range.first))?.groupValues?.get(1) ?: error("$cypher: $sql")
            assertTrue("$rows.c1" in view.value, "$cypher: $sql")
            assertTrue(sql.substring(view.range.last + 1).trimStart().startsWith("ORDER BY DECODE(JSON_VALUE(${view.groupValues[1]}.v"), "$cypher: $sql")
        }
    }

    @Test
    fun besideAVariableLengthWalkTheTermIsSortedAsBefore() {
        val sql = compiler.compile("MATCH (a:K)-[*1..3]->(b) RETURN b.l AS l, count(*) AS c ORDER BY l[0]", emptyMap()).sql
        assertFalse(sortView.containsMatchIn(sql), sql)
        assertFalse("BINARY_DOUBLE" in orderBy(sql), sql)
    }

    @Test
    fun aTermThatReadsAPatternOrASubqueryIsSortedAsBefore() {
        for (cypher in listOf(
            "MATCH (p:Person) RETURN p.name AS n, count(*) AS c ORDER BY COUNT { (p)-->() }, n",
            "MATCH (p:Person) RETURN p.name AS n, count(*) AS c ORDER BY COUNT { ((p)-->(b))+ () }, n",
            "MATCH (p:Person) WITH DISTINCT p AS q ORDER BY size([w IN [q] WHERE EXISTS { CALL (w) { RETURN w.name AS x } }]), q.name RETURN q.name",
            "MATCH (p:Person) WITH p AS q, count(*) AS c ORDER BY size([(p)-->(x) | x]), q.name RETURN q.name",
        )) {
            val sql = compiler.compile(cypher, emptyMap()).sql
            assertFalse(sortView.containsMatchIn(sql), "$cypher: $sql")
        }
    }

    @Test
    fun aTermThatCarriesItsKeysOrIsAnItemNeedsNoView() {
        for (cypher in listOf(
            "MATCH (n:K) RETURN n.l AS l ORDER BY l[0]",
            "MATCH (n:K) RETURN n.k AS k, count(*) AS c ORDER BY k",
            "MATCH (n:K) RETURN DISTINCT n.k AS k ORDER BY k",
        )) {
            val sql = compiler.compile(cypher, emptyMap()).sql
            assertFalse(sortView.containsMatchIn(sql), "$cypher: $sql")
        }
    }

    @Test
    fun postgresAndSqliteSortSuchATermAsBefore() {
        for (cypher in listOf("MATCH (n:K) RETURN n.l AS l, count(*) AS c ORDER BY l[0]", "MATCH (n:K) RETURN DISTINCT {a: n.k} AS m ORDER BY m.a")) {
            for (sql in listOf(PostgresCypherCompiler("g").compile(cypher).sql, SqliteCypherCompiler("g").compile(cypher).sql)) {
                assertFalse(Regex("""\bsk\d+\b""").containsMatchIn(sql), "$cypher: $sql")
            }
        }
    }
}
