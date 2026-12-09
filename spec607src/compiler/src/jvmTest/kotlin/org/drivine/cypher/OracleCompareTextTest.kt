package org.drivine.cypher

import org.drivine.cypher.oracle.OracleReads
import org.drivine.cypher.sql.OracleCypherCompiler
import org.drivine.cypher.sql.PostgresCypherCompiler
import org.drivine.cypher.sql.SqliteCypherCompiler
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * On Oracle, two texts are compared as `VARCHAR2`s, or as CLOBs by `DBMS_LOB.COMPARE` where either is past 4,000 bytes, and
 * not as JSON: `=` of JSON refused a text past about 32 KB (ORA-40180), and `<`, `>`, `<=` and `>=` of one taken out of the
 * store as JSON on two rows or more closed the session (ORA-03113, #389). A property is read by its own path.
 */
class OracleCompareTextTest {

    private fun sql(cypher: String, parameters: Map<String, Any?> = mapOf("x" to "abc")) = OracleCypherCompiler("g").compile(cypher, parameters).sql

    /** The comparison [operator] of two texts as CLOBs, [cx] and [cy], each made a CLOB by `TO_CLOB`. */
    private fun clobs(cx: String, cy: String, operator: String) =
        "NVL(DBMS_LOB.COMPARE(TO_CLOB($cx), TO_CLOB($cy)), SIGN(NVL(LENGTH(TO_CLOB($cx)), 0) - NVL(LENGTH(TO_CLOB($cy)), 0))) $operator 0"

    /** The comparison [operator] of two texts as their `VARCHAR2`s [sx] and [sy], where both are read so, else as their CLOBs [cx] and [cy]. */
    private fun texts(sx: String, sy: String, cx: String, cy: String, operator: String) =
        "CASE WHEN $sx IS NOT NULL AND $sy IS NOT NULL THEN $sx $operator $sy ELSE ${clobs(cx, cy, operator)} END"

    /** The double of the value at [path] of [json], null where it is no number (drivine-cypher-spec#309). */
    private fun double(json: String, path: String = "\$") = "JSON_VALUE($json, '$path' RETURNING BINARY_DOUBLE NULL ON ERROR TYPE(STRICT))"

    /** What tells an integer past 2^53 at [path] of [json] apart from its double, as [double] reads it. */
    private fun exact(json: String, path: String = "\$") =
        exactOf("CASE WHEN JSON_VALUE($json, '$path.type()') = 'number' THEN JSON_VALUE($json, '$path' RETURNING NUMBER NULL ON ERROR TYPE(STRICT)) END", double(json, path))

    /**
     * [exact], of the number [n] and the double [d] read already; where [equality], for `=`, the float 2^63 keyed as Long max
     * is, which Neo4j finds equal to it (drivine-cypher-spec#595).
     */
    private fun exactOf(n: String, d: String, equality: Boolean = false) =
        "CASE WHEN ABS($n) > 9007199254740992 THEN $n - (CAST(FLOOR($d / 4294967296) AS NUMBER) * 4294967296 + CAST($d - FLOOR($d / 4294967296) * 4294967296 AS NUMBER)) " +
            (if (equality) "WHEN $n IS NULL AND $d = 9223372036854775808 THEN -1 " else "") + "ELSE 0 END"

    /**
     * Two numbers [x] and [y] by their doubles [dx] and [dy], then [ex] and [ey], what tells an integer past 2^53 apart; NaN
     * ordered against nothing (#409); two values that are no numbers as JSON.
     */
    private fun numbersOrdered(x: String, y: String, dx: String, dy: String, ex: String, ey: String, operator: String) =
        "CASE WHEN $dx IS NULL OR $dy IS NULL THEN $x $operator $y WHEN $dx <> $dy THEN ($dx $operator $dy AND $dx IS NOT NAN AND $dy IS NOT NAN) ELSE ($ex $operator $ey AND $dx IS NOT NAN) END"

    /** The double and the `NUMBER` of `t` of [node], bound as the columns from `v[first]`, as a comparison of two properties binds them. */
    private fun keys(node: String, first: Int = 1) =
        "${double("$node.props", "\$.t")} AS v$first, CASE WHEN JSON_VALUE($node.props, '\$.t.type()') = 'number' THEN JSON_VALUE($node.props, '\$.t' RETURNING NUMBER NULL ON ERROR TYPE(STRICT)) END AS v${first + 1}"

    private fun property(node: String, clob: Boolean = false) = "JSON_VALUE($node.props, '\$.t'${if (clob) " RETURNING CLOB" else ""})"

    @Test
    fun `two stored texts are ordered and compared as VARCHAR2s or CLOBs, each read by its own path, and other values as JSON`() {
        val n = listOf(property("n1"), property("n2"), property("n1", clob = true), property("n2", clob = true))
        for (operator in listOf("<", ">", "<=", ">=")) {
            // Two texts, then two temporal values' tags of one kind by their sort keys (see ValueLayout).
            val ordered = sql("MATCH (n:Doc), (m:Doc) WHERE n.t $operator m.t RETURN count(*)")
            val text = texts(n[0], n[1], n[2], n[3], operator)
            // Two numbers by their keys, each read once by the property's own path, as a column the comparison names
            // (drivine-cypher-spec#309).
            val numbers = numbersOrdered(
                "JSON_QUERY(n1.props, '\$.t' RETURNING JSON)", OracleReads.routedRead("n2.props", "'\$.t'"),
                "sh1.v1", "sh1.v3", exactOf("sh1.v2", "sh1.v1"), exactOf("sh1.v4", "sh1.v3"), operator,
            )
            assertTrue(" FROM (SELECT /*+ NO_MERGE */ ${keys("n1")}, ${keys("n2", 3)}) sh1)" in ordered, ordered)
            assertTrue(ordered.contains("THEN CASE WHEN JSON_VALUE(n1.props, '\$.t.type()') = 'string' THEN $text ELSE $numbers END WHEN "), ordered)
            assertTrue(!ordered.contains("JSON_VALUE(JSON_QUERY("), ordered)
        }
        // Equal as JSON where both are read as VARCHAR2s, as is quicker than reading their kinds; else as CLOBs where both are
        // texts, null where either isn't there, and not equal where one is a text.
        val equal = sql("MATCH (n:Doc), (m:Doc) RETURN n.t = m.t, n.t <> m.t")
        // Each comparison's keys bound once, in its own subquery, `SH` here, as a pattern of any of them.
        val json = "COALESCE(SH.v1 = SH.v3 AND ${exactOf("SH.v2", "SH.v1", equality = true)} = ${exactOf("SH.v4", "SH.v3", equality = true)}, " +
            "JSON_QUERY(n1.props, '\$.t' RETURNING JSON) = JSON_QUERY(n2.props, '\$.t' RETURNING JSON))"
        val kinds = "JSON_VALUE(n1.props, '\$.t.type()') = 'string' %s JSON_VALUE(n2.props, '\$.t.type()') = 'string'"
        // Where neither is a number, text or short, two lists or maps JSON finds equal are compared by their numbers where either
        // holds a double (drivine-cypher-spec#315).
        val (l, r) = "JSON_QUERY(n1.props, '\$.t' RETURNING JSON)" to "JSON_QUERY(n2.props, '\$.t' RETURNING JSON)"
        fun holdsDouble(x: String) = "INSTR(JSON_SERIALIZE($x RETURNING CLOB EXTENDED), '\"\$numberDouble\"') > 0"
        val containers = json.replace("$l = $r)", "CASE WHEN NOT ($l = $r) THEN FALSE WHEN JSON_VALUE(n1.props, '\$.t.type()') NOT IN ('array', 'object') THEN TRUE " +
            "WHEN ${holdsDouble(l)} OR ${holdsDouble(r)} THEN (g_nulls_equal($l, $r) = 1) ELSE TRUE END)")
        val compared = "CASE WHEN ${n[0]} IS NOT NULL AND ${n[1]} IS NOT NULL THEN $json WHEN ${kinds.format("AND")} THEN ${clobs(n[2], n[3], "=")} " +
            "WHEN JSON_VALUE(n1.props, '\$.t.type()') IS NULL OR JSON_VALUE(n2.props, '\$.t.type()') IS NULL THEN NULL WHEN ${kinds.format("OR")} THEN FALSE ELSE $containers END"
        assertEquals(2, Regex(Regex.escape(compared).replace("SH", "\\E(sh\\d+)\\Q")).findAll(equal).count(), equal)
        assertEquals(2, Regex(Regex.escape(" FROM (SELECT /*+ NO_MERGE */ ${keys("n1")}, ${keys("n2", 3)}) ")).findAll(equal).count(), equal)
        assertTrue(!equal.contains("JSON_VALUE(JSON_QUERY("), equal)
        // A query of one table that compares a property is not rewritten by Oracle's JSON table transformation, which lost the
        // reads of a node's properties beside a quantifier's subquery; one that compares none is, as before.
        for (cypher in listOf("MATCH (n:Doc) WHERE n.t > \$x RETURN n", "MATCH (n:Doc) RETURN all(x IN [1] WHERE n.b > 1962) = true")) {
            assertTrue(sql(cypher).startsWith("SELECT /*+ NO_JSON_TABLE_TRANSFORM */"), cypher)
        }
        assertTrue(!sql("MATCH (n:Doc) RETURN n.t").contains("NO_JSON_TABLE_TRANSFORM"))
    }

    @Test
    fun `a stored text is compared with a given one, a list's items and a long value as texts, the property bound by its own path`() {
        // A given text of at most 4,000 bytes is compared with the property read as a text of at most 4,000 bytes alone, which a
        // longer stored text isn't, and found not equal where that read finds nothing (#287).
        val given = sql("MATCH (n:Doc) WHERE n.t = \$x RETURN n")
        assertTrue(given.contains("COALESCE(JSON_VALUE(n1.props, '\$.t' RETURNING VARCHAR2(4000) NULL ON ERROR TYPE(STRICT)) = \$_cyk_x, CASE WHEN NVL(JSON_VALUE(n1.props, '\$.t.type()'), 'null') <> 'null' THEN FALSE END)"), given)
        val longer = sql("MATCH (n:Doc) WHERE n.t = \$x RETURN n", mapOf("x" to "€".repeat(1_334)))
        assertTrue(longer.contains("THEN ${clobs(property("n1", clob = true), "JSON_VALUE(JSON(\$_cy_x), '\$' RETURNING CLOB)", "=")}"), longer)
        val number = sql("MATCH (n:Doc) WHERE n.t = 5 RETURN n")
        assertTrue(number.contains("COALESCE(JSON_VALUE(n1.props, '\$.t' RETURNING NUMBER NULL ON ERROR TYPE(STRICT)) = TO_NUMBER('5'), "), number)
        val empty = sql("MATCH (n:Doc) WHERE n.t = '' RETURN n")
        assertTrue(empty.contains("THEN ${clobs(property("n1", clob = true), "JSON_VALUE(JSON('\"\"'), '\$' RETURNING CLOB)", "=")}") && !empty.contains("ELSE FALSE END"), empty)
        // Items each read as a VARCHAR2, written or given, are compared with the property as JSON's text, where it is read as one
        // too or is no text: tested once, beside the items, and not in each item's comparison (#475, #512).
        val tested = "(${property("n1")} IS NOT NULL OR NVL(JSON_VALUE(n1.props, '\$.t.type()'), 'null') <> 'string') AND EXISTS (SELECT /*+ NO_COALESCE_SQ */ 1 FROM "
        val textItem = Regex("WHERE JSON_SERIALIZE\\(i\\d+\\.item RETURNING VARCHAR2\\(4000\\)\\) = JSON_SERIALIZE\\(" + Regex.escape(OracleReads.routedRead("n1.props", "'\$.t'")) + " RETURNING VARCHAR2\\(4000\\) NULL ON ERROR\\)\\)")
        for ((cypher, item) in listOf("MATCH (n:Doc) WHERE n.t IN \$xs RETURN n" to textItem, "MATCH (n:Doc) RETURN n.t IN \$xs" to textItem, "MATCH (n:Doc) RETURN n.t IN ['a', 5, null, \$x]" to textItem)) {
            val listed = sql(cypher, mapOf("xs" to listOf("a", "b"), "x" to "abc"))
            assertTrue(listed.contains(tested) && item.containsMatchIn(listed) && !listed.contains("DBMS_LOB"), listed)
        }
        // An empty item, or one past 4,000 bytes, isn't, and both sides are compared as texts.
        val clobItem = Regex("DBMS_LOB\\.COMPARE\\(TO_CLOB\\(JSON_VALUE\\(i\\d+\\.item, '\\$' RETURNING CLOB\\)\\), TO_CLOB\\(JSON_VALUE\\(n1\\.props, '\\$\\.t' RETURNING CLOB\\)\\)\\)")
        for (xs in listOf(listOf("a", ""), listOf("a", "€".repeat(1_334)))) {
            val listed = sql("MATCH (n:Doc) WHERE n.t IN \$xs RETURN n", mapOf("xs" to xs))
            assertTrue(clobItem.containsMatchIn(listed) && !listed.contains(tested), listed)
        }
        // The issue's: beside a value too long to write twice, which is bound, the property is bound by its own path, its JSON
        // only where it is no text past 32,767 characters, read the CLOB way, and its kind and CLOB from columns of their own.
        val beside = sql("MATCH (n:Doc), (m:Doc) WHERE n.t > toLower(trim(coalesce(\$p.q, m.name))) RETURN count(*)", mapOf("p" to mapOf("q" to null)))
        assertTrue(beside.contains("CASE WHEN JSON_VALUE(n1.props, '\$.t.length()' RETURNING NUMBER) > 32767 THEN NULL ELSE ${OracleReads.routedRead("n1.props", "'\$.t'")} END AS v1, JSON_VALUE(n1.props, '\$.t.type()') AS v2, JSON_VALUE(n1.props, '\$.t' RETURNING CLOB) AS v3"), beside)
        val (alias) = Regex("(sh\\d+)\\.v3").find(beside)!!.destructured
        // Its number keys too, bound by its own path after the other columns (drivine-cypher-spec#309); beside a text the
        // statement makes, the two are compared as JSON, with no key read.
        assertTrue(beside.contains("AS v4, ${double("n1.props", "\$.t")} AS v5, CASE WHEN JSON_VALUE(n1.props, '\$.t.type()') = 'number'"), beside)
        assertTrue(beside.contains("THEN CASE WHEN $alias.v2 = 'string' THEN ${texts("JSON_VALUE($alias.v1, '\$')", "JSON_VALUE($alias.v4, '\$')", "$alias.v3", "JSON_VALUE($alias.v4, '\$' RETURNING CLOB)", ">")} ELSE $alias.v1 > $alias.v4 END"), beside)
        // Beside a number, by its keys, read from those columns.
        val numeric = sql("MATCH (n:Doc), (m:Doc) WHERE n.t > coalesce(\$p.q, m.n, toInteger(trim(toString(m.name)))) RETURN count(*)", mapOf("p" to mapOf("q" to null)))
        val (bound) = Regex("(sh\\d+)\\.v5 <> ").find(numeric)?.destructured ?: error(numeric)
        assertTrue(numeric.contains("WHEN $bound.v5 <> ${double("$bound.v4")} THEN ($bound.v5 > ${double("$bound.v4")} AND $bound.v5 IS NOT NAN"), numeric)
        assertTrue(numeric.contains("ELSE (${exactOf("$bound.v6", "$bound.v5")} > ${exact("$bound.v4")} AND $bound.v5 IS NOT NAN)"), numeric)
        val inBeside = sql("MATCH (n:Doc), (m:Doc) RETURN n.t IN [toLower(trim(coalesce(\$p.q, m.name)))]", mapOf("p" to mapOf("q" to null)))
        assertTrue(inBeside.contains("JSON_VALUE(n1.props, '\$.t' RETURNING CLOB) AS v3") && inBeside.contains("DBMS_LOB.COMPARE("), inBeside)
    }

    @Test
    fun `beside given items, none a list or a map, an IN is null or false as the items say, and doesn't read the value for its nulls`() {
        // Where no item was equal, the value was read for its nulls and compared with each item again, a stored text past
        // 32 KB taken out as JSON over two rows, which closed the session (ORA-03113, #475). Such items are equal to no value
        // that holds a null, and a comparison with one is null only where the item is null: so null where they hold a null.
        // Items that hold none are searched as before, the value null in them only where it is null. An empty item, or one
        // past 4,000 bytes, is compared with the value as a text.
        val lists = listOf(listOf("abc", 5L, null), listOf(null), listOf("abc", null), listOf("abc", 5L), listOf("", null), listOf("x".repeat(5_000), null), listOf("", "abc"))
        for (items in lists) {
            val listed = sql("MATCH (n:Doc) RETURN n.t IN \$l", mapOf("l" to items))
            assertTrue(listed.contains(if (null in items) " THEN TRUE ELSE NULL END" else " THEN FALSE END)"), listed)
            assertTrue(listed.contains("DBMS_LOB.COMPARE(") == items.any { it is String && it.length !in 1..4_000 }, listed)
            assertTrue(!Regex("JSON_SERIALIZE\\((?!JSON_TRANSFORM\\(n1\\.props, KEEP|i\\d+\\.item RETURNING VARCHAR2\\(4000\\)\\)|COALESCE\\(JSON_QUERY\\(n1\\.props)").containsMatchIn(listed) && !listed.contains("g_nulls_equal") && !listed.contains("JSON_VALUE(JSON_QUERY("), listed)
        }
        // A value that may hold a null, beside items that hold none, is in none where none is equal, and not read for its nulls,
        // as a CLOB of its text: compared with each item, it is read as a VARCHAR2 of its text, null past 4,000 bytes (#512).
        val holding = sql("RETURN \$v IN \$l", mapOf("v" to listOf(1L, null), "l" to listOf("a", 5L)))
        assertTrue(holding.contains(" THEN TRUE ELSE FALSE END") && !holding.contains("RETURNING CLOB") && !holding.contains("g_nulls_equal"), holding)
    }

    @Test
    fun `beside a value the statement writes, only the other side is tested, and two such values are compared as JSON`() {
        // Tested on both sides, a list literal of a few hundred items compared with another item by item was about four times
        // the SQL it had been (#476).
        val written = sql("RETURN [[1, null] = [2, null], 1.5 = 2, ['a'] = {k: 'b'}]")
        assertTrue(written.contains("THEN JSON('1') = JSON('2') END") && !written.contains("JSON_VALUE(JSON('1'), '\$') IS NOT NULL"), written)
        assertTrue(written.contains("JSON_SCALAR(TO_BINARY_DOUBLE('1.5')) = JSON('2')") && !written.contains("DBMS_LOB"), written)
        // Beside a stored value, as beside a given one: equal as JSON where it is read as a VARCHAR2 or is no text, else not.
        val stored = sql("MATCH (n:Doc) RETURN n.t = [1, null]")
        // A list written with no float holds no double: only the other side is tested for one (drivine-cypher-spec#315).
        val (t, list) = "JSON_QUERY(n1.props, '\$.t' RETURNING JSON)" to "JSON_ARRAY(JSON('1'), JSON('null') NULL ON NULL RETURNING JSON)"
        val containers = "CASE WHEN NOT ($t = $list) THEN FALSE WHEN INSTR(JSON_SERIALIZE($t RETURNING CLOB EXTENDED), '\"\$numberDouble\"') > 0 THEN (g_nulls_equal($t, $list) = 1) ELSE TRUE END"
        assertTrue(stored.contains("CASE WHEN ${property("n1")} IS NOT NULL OR NVL(JSON_VALUE(n1.props, '\$.t.type()'), 'null') <> 'string' THEN $containers ELSE FALSE END"), stored)
        // Beside a written value of one kind, a list or a map is not equal, and isn't compared as JSON.
        val tags = sql("MATCH (n:Doc) WHERE 'a' IN n.tags RETURN n")
        assertTrue(Regex("NOT IN \\('string', 'array', 'object'\\) THEN i\\d+\\.item = JSON\\('\"a\"'\\) ELSE FALSE END").containsMatchIn(tags), tags)
        // An empty text and one past 4,000 bytes, which a VARCHAR2 doesn't hold, are compared as texts.
        for (text in listOf("''", "'${"x".repeat(4_001)}'")) {
            val compared = sql("MATCH (n:Doc) RETURN [$text] = [n.t]")
            assertTrue(compared.contains("DBMS_LOB.COMPARE("), compared)
        }
    }

    @Test
    fun `a stored text is compared as a text with each item of a list a subquery works out for each row`() {
        // The list worked out in a derived table inside a lateral view (#433), and the property read by its own path.
        val clobItem = Regex("DBMS_LOB\\.COMPARE\\(TO_CLOB\\(JSON_VALUE\\(i\\d+\\.item, '\\$' RETURNING CLOB\\)\\), TO_CLOB\\(JSON_VALUE\\(n1\\.props, '\\$\\.t' RETURNING CLOB\\)\\)\\)")
        val filtered = sql("MATCH (n:Doc) WHERE n.t IN [(n)-->(q) | q.t] RETURN n")
        assertTrue(Regex("LATERAL \\(SELECT i\\d+_v\\.list FROM \\(SELECT \\(SELECT").containsMatchIn(filtered) && clobItem.containsMatchIn(filtered), filtered)
        assertTrue(!filtered.contains("JSON_VALUE(JSON_QUERY("), filtered)
        // Beside such a list, too long to write twice and so bound, the property is bound by its own path, as beside a sum.
        val returned = sql("MATCH (n:Doc), (m:Doc) RETURN n.t IN keys(m)")
        // Its number keys after it, as v5 and v6 (drivine-cypher-spec#309).
        val (alias) = Regex("JSON_VALUE\\(n1\\.props, '\\$\\.t' RETURNING CLOB\\) AS v4, .*? AS v6\\) (sh\\d+)").find(returned)?.destructured ?: error(returned)
        assertTrue(Regex("DBMS_LOB\\.COMPARE\\(TO_CLOB\\(JSON_VALUE\\(i\\d+\\.item, '\\$' RETURNING CLOB\\)\\), TO_CLOB\\($alias\\.v4\\)\\)").containsMatchIn(returned), returned)
    }

    @Test
    fun `a list that holds a list or a map, written or given, has its items compared with a stored text as texts`() {
        val item = Regex("i\\d+\\.item = CASE WHEN")
        val lists = listOf(
            "MATCH (n:Doc) WHERE n.t IN ['a', \$m] RETURN n" to mapOf("m" to mapOf("k" to 1L)),
            "MATCH (n:Doc) WHERE n.t IN ['a', ['b']] RETURN n" to emptyMap(),
            "MATCH (n:Doc) WHERE n.t IN \$xs RETURN n" to mapOf("xs" to listOf("a", listOf("b"))),
        )
        for ((cypher, parameters) in lists) {
            val listed = sql(cypher, parameters)
            assertTrue(!item.containsMatchIn(listed) && listed.contains("DBMS_LOB.COMPARE("), listed)
        }
    }

    @Test
    fun `two texts the statement makes or is given are compared as texts, and on Postgres and SQLite a comparison is written as it was`() {
        val made = sql("WITH \$t AS t, \$x AS x RETURN substring(t, 0, 32768) = x", mapOf("t" to "abc", "x" to "a"))
        assertTrue(made.contains("DBMS_LOB.COMPARE(") && !Regex("THEN sh\\d+\\.v1 = sh\\d+\\.v2 END").containsMatchIn(made), made)
        val cypher = "MATCH (n:Doc), (m:Doc) WHERE n.t > m.t AND n.t = \$x RETURN n.t IN [m.t, \$x]"
        for (compiled in listOf(PostgresCypherCompiler("g").compile(cypher, mapOf("x" to "abc")).sql, SqliteCypherCompiler("g").compile(cypher, mapOf("x" to "abc")).sql)) {
            assertTrue(!compiled.contains("DBMS_LOB") && !compiled.contains("RETURNING CLOB"), compiled)
        }
    }

    @Test
    fun `in a statement that writes and in the step of a reduce, which run as PL SQL, two values are compared as JSON, as before`() {
        // There a CLOB read from an unwound row's JSON closed the session, where the JSON is refused (ORA-40180).
        val written = sql("UNWIND \$items AS t MERGE (n:Doc {a: t.a}) WITH n WHERE n.t > \$x AND n.t IN \$xs SET n.y = 1", mapOf("items" to listOf(mapOf("a" to "x")), "x" to "abc", "xs" to listOf("a")))
        assertTrue(!written.contains("DBMS_LOB.COMPARE"), written)
        // Beside a text given, as JSON alone, no number key read.
        assertTrue(written.contains("THEN ${OracleReads.routedRead("w7.c1_props", "'\$.t'")} > CASE WHEN"), written)
        val folded = sql("WITH ['a', 'b'] AS l RETURN reduce(acc = [], s IN l | acc + [s = \$x, s < \$x])")
        assertTrue(!folded.contains("DBMS_LOB.COMPARE"), folded)
    }
}
