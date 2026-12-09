package org.drivine.cypher.sql

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * A number compared, ordered and counted on Oracle by its keys, its double and what tells an integer past 2^53 apart beyond
 * it, where Oracle's JSON compares and sorts one through a decimal `NUMBER`, which holds no double nearer 0 than 1e-130 or
 * past 1e126 and rounds an integer beside a float near 2^53 (liberation-data/drivine-cypher-spec#309). A group and a
 * `DISTINCT` of a value that may be a number compare it by them alone, not its JSON, and read it of its group
 * (drivine-cypher-spec#547); a `UNION`, in `CALL { … }` and `COUNT { … }` too, keys its rows by them, and
 * `collect(DISTINCT …)` its items (drivine-cypher-spec#315). Each key is read from the stored properties by the property's
 * path, never from the property read through its text, which each read would work out again; but an order term of a group's
 * item has its keys read of the item's column after the `GROUP BY`, as no other read of it is a group's key (ORA-00979).
 */
class OracleNumberKeysTest {

    private val compiler = OracleCypherCompiler("g", true, true, emptySet())

    private fun double(props: String, path: String) = "JSON_VALUE($props, '$path' RETURNING BINARY_DOUBLE NULL ON ERROR TYPE(STRICT))"

    /** The value at [path] read as a `NUMBER` where it is one, its kind asked apart (see OracleNumberKeyPathsTest). */
    private fun exactOf(n: String, d: String) =
        "CASE WHEN ABS($n) > 9007199254740992 THEN $n - (CAST(FLOOR($d / 4294967296) AS NUMBER) * 4294967296 + CAST($d - FLOOR($d / 4294967296) * 4294967296 AS NUMBER)) ELSE 0 END"

    /** That the double [d] is a whole one from 2^53 to 2^63, either sign, where alone a `NUMBER` is read to tell numbers apart. */
    private fun pastExactDoubles(d: String) = "ABS($d) >= 9007199254740992 AND ABS($d) <= 9223372036854775808"

    /** A double worked out exactly as the `NUMBER` it is, by halves at 2^32. */
    private fun whole(d: String) = "CAST(FLOOR($d / 4294967296) AS NUMBER) * 4294967296 + CAST($d - FLOOR($d / 4294967296) * 4294967296 AS NUMBER)"

    private fun big(props: String, path: String) =
        "CASE WHEN JSON_VALUE($props, '$path.type()') = 'number' THEN JSON_VALUE($props, '$path' RETURNING NUMBER NULL ON ERROR TYPE(STRICT)) END"

    /**
     * The subquery a comparison of short properties reads their [keys] from, each once, as `sh1.v1`, `sh1.v2`…: its name, by
     * which the comparison names them (see `OracleCypherCompiler.keysBound`). Bound once: a comparison around one that bound
     * them, as `=` is around the one it compares numbers by, binds none of those columns again.
     */
    private fun keysBound(sql: String, vararg keys: String): String {
        val columns = keys.withIndex().joinToString(", ") { (i, key) -> "$key AS v${i + 1}" }
        val bound = Regex("FROM \\(SELECT /\\*\\+ NO_MERGE \\*/ ${Regex.escape(columns)}\\) (sh\\d+)\\)").find(sql)
        assertTrue(bound != null, sql)
        keys.forEach { assertEquals(1, Regex(Regex.escape(it)).findAll(sql).count(), sql) }
        assertTrue(!Regex("sh\\d+\\.v\\d+ AS v").containsMatchIn(sql), sql)
        return bound!!.groupValues[1]
    }

    /** No key is read from a value read through its text, nor from a column that carries one. */
    private fun assertNoKeyOfARoutedValue(sql: String) {
        assertTrue(!Regex("JSON_VALUE\\(JSON\\(JSON_QUERY\\(JSON_SERIALIZE[^)]*\\)[^']*'[^']*' RETURNING (BINARY_DOUBLE|NUMBER)").containsMatchIn(sql), sql)
        assertTrue(!Regex("JSON_VALUE\\([pw]\\d+\\.[sc]\\d+, '\\$[^']*' RETURNING (BINARY_DOUBLE|NUMBER)").containsMatchIn(sql), sql)
    }

    @Test
    fun aComparisonOfTwoPropertiesReadsEachKeyOnceInASubquery() {
        val sql = compiler.compile("MATCH (a:N), (b:N) WHERE a.val < b.val RETURN a, b", emptyMap()).sql
        // Each property's double and NUMBER, each read once, as columns of the subquery the comparison reads them from.
        for (node in listOf("n1", "n3").filter { "$it.props" in sql }) {
            assertEquals(1, Regex(Regex.escape(double("$node.props", "$.val"))).findAll(sql).count(), sql)
            assertEquals(1, Regex(Regex.escape(big("$node.props", "$.val"))).findAll(sql).count(), sql)
        }
        assertTrue(Regex("\\(SELECT /\\*\\+ NO_MERGE \\*/ ${Regex.escape(double("n1.props", "$.val"))} AS v1").containsMatchIn(sql), sql)
        assertNoKeyOfARoutedValue(sql)
    }

    @Test
    fun aPropertyComparedWithAParametersValueHasItsKeysReadWhereTheyAre() {
        // `$p.k` is read by its path as a property is, but is a value given: the comparison is as it was, with nothing bound.
        val sql = compiler.compile("MATCH (n:K) WHERE n.k < \$p.k RETURN n", mapOf("p" to mapOf("k" to 1))).sql
        assertTrue("NO_MERGE" !in sql && double("n1.props", "$.k") in sql, sql)
    }

    @Test
    fun aPropertyInAnotherHasOnlyItsOwnKeysBound() {
        // The list's keys are no comparison's: each of its items is compared by its own, read where it is.
        val sql = compiler.compile("MATCH (n:K), (m:K) RETURN n.k IN m.k", emptyMap()).sql
        keysBound(sql, double("n1.props", "$.k"), big("n1.props", "$.k"))
        assertTrue(double("n2.props", "$.k") !in sql && big("n2.props", "$.k") !in sql, sql)
    }

    @Test
    fun aPropertyComparedWithItselfHasItsKeysBoundOnce() {
        val sql = compiler.compile("MATCH (n:K) RETURN n.k < n.k", emptyMap()).sql
        val k = keysBound(sql, double("n1.props", "$.k"), big("n1.props", "$.k"))
        assertTrue("WHEN $k.v1 <> $k.v1 THEN" in sql, sql)
    }

    @Test
    fun anAggregatesComparisonOfTwoPropertiesIsWorkedOutFirstWithItsKeysBound() {
        // Bound in a subquery, the keys are read for each row before the aggregate, not from the group it reads.
        val sql = compiler.compile("MATCH (n:K), (m:K) RETURN count(CASE WHEN n.k < m.k THEN 1 END)", emptyMap()).sql
        keysBound(sql, double("n1.props", "$.k"), big("n1.props", "$.k"), double("n2.props", "$.k"), big("n2.props", "$.k"))
        assertTrue(Regex("count\\(CASE WHEN JSON_VALUE\\(w\\d+\\.c\\d+, '\\$\\.type\\(\\)'\\) <> 'null'").containsMatchIn(sql), sql)
    }

    @Test
    fun aComparisonOfTwoPropertiesWhereNoValueIsBoundReadsItsKeysWhereTheyAre() {
        // Beside a variable-length walk, an order term that holds a subquery is not worked out first, and binds no value.
        val sql = compiler.compile("MATCH (a:K)-[*]->(b:K) RETURN a ORDER BY CASE WHEN a.k < b.k THEN COUNT { (a)-->() } END", emptyMap()).sql
        assertTrue("NO_MERGE" !in sql && !Regex("sh\\d+\\.v\\d+").containsMatchIn(sql), sql)
        assertTrue(Regex(Regex.escape(double("n1.props", "$.k"))).findAll(sql).count() > 1, sql)
    }

    @Test
    fun anOrderByAPropertyCarriesItsKeysReadOnceFromTheProperty() {
        val sql = compiler.compile("MATCH (p:Person) RETURN p.karma ORDER BY p.karma DESC LIMIT 100", emptyMap()).sql
        assertTrue("${double("n1.props", "$.karma")} AS s1k1" in sql, sql)
        // The double and the NUMBER, each read once, and the exact key worked out of their columns in the order.
        assertTrue("${big("n1.props", "$.karma")} AS s1k2" in sql, sql)
        // The order reads the keys' columns, after the kind and before the value, which orders only a value that is no number.
        assertTrue(Regex("ORDER BY DECODE\\(.*\\) DESC, p2\\.s1k1 DESC, ${Regex.escape(exactOf("p2.s1k2", "p2.s1k1"))} DESC, CASE WHEN p2\\.s1k1 IS NULL THEN p2\\.s1 END DESC").containsMatchIn(sql), sql)
        // Each key once in the select list.
        assertEquals(1, Regex(Regex.escape("${double("n1.props", "$.karma")} AS")).findAll(sql).count(), sql)
        assertNoKeyOfARoutedValue(sql)
    }

    @Test
    fun minAndMaxOrderByTheKeysOfThePropertyAfterItsKind() {
        val sql = compiler.compile("MATCH (p:Person) RETURN [min(p.karma), max(p.karma)]", emptyMap()).sql
        // The kind, the double, then, where the double is a whole one past 2^53, the exact key: an integer past 2^53 and a float of
        // its double are told apart (drivine-cypher-spec#547); of those still equal, MIN or MAX of the JSON, as before.
        val d = double("n1.props", "$.karma")
        val exact = "CASE WHEN ${pastExactDoubles(d)} THEN ${exactOf(big("n1.props", "$.karma"), d)} END"
        assertTrue("ASC NULLS LAST, $d ASC NULLS LAST, $exact ASC NULLS LAST)" in sql, sql)
        assertTrue("DESC NULLS LAST, $d DESC NULLS LAST, $exact DESC NULLS LAST)" in sql, sql)
        // The NUMBER is read only under the guard of the double: no other read of it in the KEEP.
        Regex("KEEP \\(DENSE_RANK FIRST ORDER BY (DECODE\\(.*?'float', '5'\\)) (ASC|DESC) NULLS LAST, (.*?) (ASC|DESC) NULLS LAST\\)(, MAX| NULL ON NULL)").findAll(sql).toList().also { assertEquals(2, it.size, sql) }.forEach { keep ->
            val keys = keep.groupValues[3]
            // Twice, both in the exact key, which only a double past 2^53 reads.
            assertEquals(2, Regex(Regex.escape(big("n1.props", "$.karma"))).findAll(keys).count(), keys)
            assertTrue(keys.startsWith("$d ${keep.groupValues[2]} NULLS LAST, CASE WHEN ${pastExactDoubles(d)} THEN CASE WHEN ABS(${big("n1.props", "$.karma")})"), keys)
        }
        assertNoKeyOfARoutedValue(sql)
    }

    @Test
    fun twoPropertiesAreComparedAndOrderedByTheirKeys() {
        val equal = compiler.compile("MATCH (n:K), (m:K) RETURN n.k = m.k", emptyMap()).sql
        // Null where either is no number, and then compared as JSON.
        val e = keysBound(equal, double("n1.props", "$.k"), big("n1.props", "$.k"), double("n2.props", "$.k"), big("n2.props", "$.k"))
        assertTrue("COALESCE($e.v1 = $e.v3 AND CASE WHEN ABS($e.v2)" in equal, equal)
        assertNoKeyOfARoutedValue(equal)
        val less = compiler.compile("MATCH (n:K), (m:K) RETURN n.k < m.k", emptyMap()).sql
        // NaN is ordered against nothing; the doubles decide, and where they are equal, what an integer past 2^53 is beyond its double.
        val l = keysBound(less, double("n1.props", "$.k"), big("n1.props", "$.k"), double("n2.props", "$.k"), big("n2.props", "$.k"))
        assertTrue("WHEN $l.v1 <> $l.v3 THEN ($l.v1 < $l.v3 AND $l.v1 IS NOT NAN AND $l.v3 IS NOT NAN) ELSE (CASE WHEN ABS($l.v2)" in less, less)
        assertNoKeyOfARoutedValue(less)
    }

    @Test
    fun aCaseSubjectAndARelationshipsPropertyAreComparedByTheirKeys() {
        // A simple CASE compares its subject with each alternative as = does: by the keys, read from the properties.
        val case = compiler.compile("MATCH (n:K), (m:K) RETURN CASE n.k WHEN m.k THEN 1 END", emptyMap()).sql
        val c = keysBound(case, double("n1.props", "$.k"), big("n1.props", "$.k"), double("n2.props", "$.k"), big("n2.props", "$.k"))
        assertTrue("COALESCE($c.v1 = $c.v3 AND CASE WHEN ABS($c.v2)" in case, case)
        assertNoKeyOfARoutedValue(case)
        // A relationship's property is keyed as a node's is, from its own properties.
        val rel = compiler.compile("MATCH ()-[r:R]->() RETURN r.k ORDER BY r.k", emptyMap()).sql
        assertTrue(Regex("JSON_VALUE\\(e\\d+\\.props, '\\$\\.k' RETURNING BINARY_DOUBLE NULL ON ERROR TYPE\\(STRICT\\)\\) AS s1k1").containsMatchIn(rel), rel)
        assertNoKeyOfARoutedValue(rel)
    }

    @Test
    fun aGivenFloatAndAListOfThemAreComparedByTheirKeys() {
        val equal = compiler.compile("MATCH (n:K) WHERE n.k = \$g RETURN n.i", mapOf("g" to 1.0e-140)).sql
        assertTrue("${double("n1.props", "$.k")} = ${double("JSON(\$_cy_g EXTENDED)", "$")}" in equal, equal)
        // An IN of given items from -2^53 to 2^53 compares each with the value as their text (#512), which tells 1e-140 from 0
        // too: writes.yaml's "IN a given list of floats" pins the rows.
        val within = compiler.compile("MATCH (n:K) WHERE n.k IN \$l RETURN n.i", mapOf("l" to listOf(1.0e-140, 0.5))).sql
        assertTrue(Regex("""JSON_SERIALIZE\(i\d+\.item RETURNING VARCHAR2\(4000\)\) = JSON_SERIALIZE\(""").containsMatchIn(within), within)
        // A number past 2^53 among them, as 1e200, is compared by its keys, the integer past 2^53 told apart from the double
        // nearest it too: as text, the float 2^53 was the integer 2^53 + 1 ("An integer and a float near 2^53, compared exactly").
        val past = compiler.compile("MATCH (n:K) WHERE n.k IN \$l RETURN n.i", mapOf("l" to listOf(1.0e-140, 1.0e200))).sql
        assertTrue("${double("i2.item", "$")} = ${double("n1.props", "$.k")}" in past && "JSON_SERIALIZE(i" !in past, past)
        assertTrue("CASE WHEN ABS(${big("n1.props", "$.k")}" in past, past)
        // The integer 2^53 is past it so; 2^53 - 1 is compared as text.
        val edge = compiler.compile("MATCH (n:K) WHERE n.k IN \$l RETURN n.i", mapOf("l" to listOf(9007199254740992L))).sql
        assertTrue("CASE WHEN ABS(${big("n1.props", "$.k")}" in edge && "JSON_SERIALIZE(i" !in edge, edge)
        val below = compiler.compile("MATCH (n:K) WHERE n.k IN \$l RETURN n.i", mapOf("l" to listOf(9007199254740991L))).sql
        assertTrue("JSON_SERIALIZE(i" in below && big("n1.props", "$.k") !in below, below)
        // Where an item isn't compared so, as the text "Inf", a number among them is compared by its keys, as JSON finds 1e-200
        // equal to 0: writes.yaml's "IN a given list of 0 and the text \"Inf\"" pins the rows.
        val beside = compiler.compile("MATCH (n:K) WHERE n.k IN \$l RETURN n.i", mapOf("l" to listOf(0, "Inf"))).sql
        assertTrue(Regex("""JSON_VALUE\(i\d+\.item, '\$' RETURNING BINARY_DOUBLE NULL ON ERROR TYPE\(STRICT\)\) = """ + Regex.escape(double("n1.props", "$.k"))).containsMatchIn(beside), beside)
        assertTrue(big("n1.props", "$.k") !in beside && "JSON_SERIALIZE(i" !in beside, beside)
        // With no number among them, as JSON alone.
        val inf = compiler.compile("MATCH (n:K) WHERE n.k IN \$l RETURN n.i", mapOf("l" to listOf("Inf", null))).sql
        assertTrue("BINARY_DOUBLE NULL ON ERROR TYPE(STRICT)" !in inf && "JSON_SERIALIZE(i" !in inf, inf)
        // Beside a number from -2^53 to 2^53 the doubles alone decide.
        assertTrue(big("n1.props", "$.k") !in equal, equal)
        val ordered = compiler.compile("MATCH (n:K) RETURN n.k < \$g", mapOf("g" to 1.0e-140)).sql
        assertTrue("CASE WHEN ${double("n1.props", "$.k")} IS NOT NULL AND ${double("JSON(\$_cy_g EXTENDED)", "$")} IS NOT NULL THEN (${double("n1.props", "$.k")} < " in ordered, ordered)
        assertTrue(big("n1.props", "$.k") !in ordered, ordered)
        // A text given is compared as JSON, which compares texts as Cypher does: no number key is read.
        val text = compiler.compile("MATCH (n:K) WHERE n.k IN \$l RETURN n.i", mapOf("l" to listOf("a", "b"))).sql
        assertTrue("BINARY_DOUBLE NULL ON ERROR TYPE(STRICT)" !in text, text)
    }

    /**
     * The keys a group and a `DISTINCT` compare a value that may be a number by, of its JSON [v], its double [d] and its `NUMBER`
     * [n]: its JSON only where it is no number, its double, then its exact key past 2^53 alone.
     */
    private fun groupKeys(v: String, d: String, n: String) =
        listOf("CASE WHEN $d IS NULL THEN $v END", d, "CASE WHEN ${pastExactDoubles(d)} THEN ${exactOf(n, d)} END", containerKey(v))

    /** Oracle's whole numbers of 16 digits below 2^53, written out (drivine-cypher-spec#582). */
    private val below2p53of16 = "[1-8][0-9]{15}|900[0-6][0-9]{12}|9007[0-0][0-9]{11}|90071[0-8][0-9]{10}|900719[0-8][0-9]{9}|9007199[0-1][0-9]{8}|" +
        "90071992[0-4][0-9]{7}|900719925[0-3][0-9]{6}|9007199254[0-6][0-9]{5}|90071992547[0-3][0-9]{4}|9007199254740[0-8][0-9]{2}|" +
        "90071992547409[0-8][0-9]{1}|900719925474099[0-1]"

    /** A double Oracle writes exactly, in a list's or a map's extended text, as it is unwrapped. */
    private val exactDouble = "\\{\"\\\$numberDouble\":(-?([0-9]{1,15}|$below2p53of16)(\\.[0-9]+)?(E-[0-9]+)?)\\}"

    /** The SHA-256 of [x]'s extended text, each double Oracle writes exactly unwrapped: a list's or a map's key (drivine-cypher-spec#587). */
    private fun containerHash(x: String) =
        "NULLIF(STANDARD_HASH(REGEXP_REPLACE(JSON_SERIALIZE($x RETURNING VARCHAR2(32767) ORDERED EXTENDED NULL ON ERROR), '$exactDouble', '\\1'), 'SHA256'), HEXTORAW('E3B0C44298FC1C149AFBF4C8996FB92427AE41E4649B934CA495991B7852B855'))"

    /**
     * The key that keeps apart lists or maps of a kind the statement doesn't know, by their numbers' values, which their JSON
     * compares through a decimal `NUMBER` (drivine-cypher-spec#587); null for any other value.
     */
    private fun containerKey(v: String) = "CASE WHEN JSON_VALUE($v, '$.type()') IN ('array', 'object') THEN ${containerHash(v)} END"

    /**
     * An item grouped by its value, of its JSON [v], double [d] and `NUMBER` [n], worked out of its group: its JSON where it is
     * no number, a key; else the least `NUMBER` of its group, or its double, as JSON. No JSON is aggregated.
     */
    private fun rebuilt(v: String, d: String, n: String) =
        "COALESCE(CASE WHEN $d IS NULL THEN $v END, CASE WHEN $d IS NOT NULL THEN CASE WHEN MIN($n) IS NOT NULL THEN JSON_SCALAR(MIN($n)) ELSE JSON_SCALAR($d) END END)"

    /** A property as a group or a `DISTINCT` reads it whole, through its text. */
    private fun kept(props: String, key: String) =
        "JSON(JSON_QUERY(JSON_SERIALIZE(JSON_TRANSFORM($props, KEEP '$.$key') RETURNING CLOB EXTENDED), '$.$key' RETURNING CLOB) EXTENDED)"

    @Test
    fun aGroupOfAValueThatMayBeANumberIsKeyedByItsValueAndReadOfItsGroup() {
        // Grouped by its JSON, which Oracle compares through a decimal NUMBER, 1e200, -1e200 and 1e300 were one group, and 1e-200,
        // 1e-140 and 0 another; beside its keys, the JSON still kept the float 2^53, which Oracle writes as 9007199254740993, apart
        // from the integer 2^53 (drivine-cypher-spec#547). So a number is keyed by its value alone, the keys read from the
        // properties by the path, and the item, no key, is worked out of its keys and its group's least NUMBER: no other read
        // (ORA-00979), and no JSON aggregated, which took 15 times as long.
        val (v, d) = kept("n1.props", "k") to double("n1.props", "$.k")
        val keys = groupKeys(v, d, big("n1.props", "$.k")).joinToString(", ")
        for (cypher in listOf(
            "MATCH (n:K) RETURN n.k AS k, count(*) AS c", "MATCH (n:K) WITH n.k AS k, count(*) AS c RETURN k, c",
            "MATCH (n:K) RETURN n.k AS k, count(*) AS c, sum(n.v) AS s, collect(n.i) AS l", "MATCH (n:K) RETURN n.k AS k, count(*) AS c ORDER BY k",
        )) {
            val sql = compiler.compile(cypher, emptyMap()).sql
            val groupBy = sql.lines().single { it.trim().startsWith("GROUP BY ") }.trim()
            // Then, where the statement works out NaN, what keeps a NaN's row apart (drivine4j#688).
            assertTrue(Regex("^GROUP BY ${Regex.escape(keys)}(, CASE WHEN .* IS NAN\\)\\) THEN .* END)?$").matches(groupBy), "$cypher: $sql")
            assertTrue("SELECT ${rebuilt(v, d, big("n1.props", "$.k"))} AS c1,\n" in sql && "KEEP (DENSE_RANK" !in sql, "$cypher: $sql")
            // An order by the item reads its keys of the item's column, after the GROUP BY.
            if ("ORDER BY" !in cypher) assertNoKeyOfARoutedValue(sql)
        }
        // A value a WITH carries with its keys is grouped by those columns: nothing is read again.
        val carried = compiler.compile("MATCH (n:K) WITH n.k AS k RETURN k, count(*)", emptyMap()).sql
        assertTrue("GROUP BY ${groupKeys("w3.c1", "w3.c1k1", "w3.c1k2").joinToString(", ")}\n" in carried, carried)
        assertTrue("SELECT ${rebuilt("w3.c1", "w3.c1k1", "w3.c1k2")} AS c1," in carried, carried)
        // A DISTINCT over the groups compares each group's keys too, which the select list may read: its value alone may be
        // equal to another group's.
        val distinct = compiler.compile("MATCH (n:K) RETURN DISTINCT n.k, count(*)", emptyMap()).sql
        groupKeys(v, d, big("n1.props", "$.k")).forEachIndexed { k, key -> assertTrue("$key AS c1g${k + 1}" in distinct, distinct) }
        assertTrue("SELECT DISTINCT ${rebuilt(v, d, big("n1.props", "$.k"))} AS c1" in distinct, distinct)
    }

    @Test
    fun aDistinctOfAValueThatMayBeANumberGroupsItsRowsByItsValue() {
        // In no order seen, a GROUP BY of its items, each item worked out of its group as a group's is: no SELECT DISTINCT, which
        // compared its JSON, and no rows numbered, as their order is not seen.
        val (v, d, n) = Triple(kept("n1.props", "k"), double("n1.props", "$.k"), big("n1.props", "$.k"))
        for (cypher in listOf("MATCH (n:K) RETURN DISTINCT n.k", "MATCH (n:K) RETURN DISTINCT n.k AS k ORDER BY k", "MATCH (n:K) WITH DISTINCT n.k AS k RETURN k ORDER BY k")) {
            val sql = compiler.compile(cypher, emptyMap()).sql
            assertTrue("SELECT ${rebuilt(v, d, n)} AS c1\n" in sql, "$cypher: $sql")
            assertTrue("GROUP BY ${groupKeys(v, d, n).joinToString(", ")}\n" in sql, "$cypher: $sql")
            assertTrue("SELECT DISTINCT" !in sql && "ROWNUM" !in sql && "ROW_NUMBER" !in sql && "KEEP (DENSE_RANK" !in sql, "$cypher: $sql")
        }
        // A value a WITH carries with its keys, grouped by those columns, and worked out of them.
        val carried = compiler.compile("MATCH (n:K) WITH n.k AS k RETURN DISTINCT k", emptyMap()).sql
        assertTrue("SELECT ${rebuilt("w3.c1", "w3.c1k1", "w3.c1k2")} AS c1\n" in carried, carried)
        assertTrue("GROUP BY ${groupKeys("w3.c1", "w3.c1k1", "w3.c1k2").joinToString(", ")}\n" in carried, carried)
        // Beside an item compared as it is, a truth value, that item is a key as it is.
        val beside = compiler.compile("MATCH (n:K) RETURN DISTINCT n.k, n.s > 1 AS b", emptyMap()).sql
        assertTrue(Regex("GROUP BY ${Regex.escape(groupKeys(v, d, n).joinToString(", "))}, CASE WHEN ").containsMatchIn(beside), beside)
        // Where its order is seen, its rows are numbered in that order and grouped, each the first of its kind: its double and
        // NUMBER read where it is and carried beside it, the NUMBER only where it is one, and the item worked out of them.
        val numbered = compiler.compile("MATCH (n:K) WITH n ORDER BY n.i RETURN DISTINCT n.k LIMIT 3", emptyMap()).sql
        val q = Regex("\\) (q\\d+)\\n").find(numbered)!!.groupValues[1]
        assertTrue(Regex("${Regex.escape(double("w3.c1_props", "$.k"))} AS c1g1,\\n *${Regex.escape(big("w3.c1_props", "$.k"))} AS c1g2,\\n *ROW_NUMBER\\(\\) OVER \\(ORDER BY ").containsMatchIn(numbered), numbered)
        assertTrue("SELECT ${rebuilt("$q.c1", "$q.c1g1", "$q.c1g2")} AS c1, " in numbered && "MIN($q.rn) AS o1\n" in numbered, numbered)
        assertTrue("GROUP BY ${groupKeys("$q.c1", "$q.c1g1", "$q.c1g2").joinToString(", ")}\n" in numbered, numbered)
    }

    @Test
    fun aGroupAndADistinctOfAValueOfAKnownKindCompileAsBefore() {
        // An integer, a text, a list, a truth value: no number past a decimal's range, compared as JSON alone, with no key.
        for (cypher in listOf(
            "MATCH (n:K) RETURN DISTINCT toString(n.k)", "UNWIND [1, 2] AS x RETURN DISTINCT x",
            "MATCH (n:K) RETURN toString(n.k) AS k, count(*)", "MATCH (n:K) RETURN size(n.l) AS k, count(*)", "MATCH (n:K) RETURN DISTINCT [n.k]",
            "MATCH (n:K) RETURN n.k > 1 AS k, count(*)", "MATCH (n:K) WITH DISTINCT 1 AS k RETURN k", "MATCH (n:K) RETURN n, count(*)",
        )) {
            val sql = compiler.compile(cypher, emptyMap()).sql
            assertTrue(">= 9007199254740992" !in sql && " AS c1g1" !in sql, "$cypher: $sql")
        }
        // A long value worked out in the query, whose keys would write it out again for each, is compared alone too.
        for (cypher in listOf("UNWIND [0.0, 1.0] AS z RETURN DISTINCT z / z AS v", "MATCH (n:K) RETURN DISTINCT max(n.a) + ': ' + max(n.b)")) {
            val sql = compiler.compile(cypher, emptyMap()).sql
            assertTrue(" AS c1g1" !in sql, "$cypher: $sql")
        }
        // A group of a text is keyed by it alone, as before: no key read beside it.
        val grouped = compiler.compile("MATCH (n:K) RETURN toString(n.k) AS k, count(*)", emptyMap()).sql
        assertTrue("RETURNING BINARY_DOUBLE NULL ON ERROR TYPE(STRICT)" !in grouped.substringAfter("GROUP BY"), grouped)
    }

    @Test
    fun countDistinctCountsANumberByItsKeysAndEachNaNApart() {
        val sql = compiler.compile("MATCH (n:K) RETURN count(DISTINCT n.k)", emptyMap()).sql
        val d = double("n1.props", "$.k")
        // Any value but a number, a list or a map by its JSON; a list or a map by its numbers' values, its SHA-256 or, past 32 KB,
        // its JSON (drivine-cypher-spec#587).
        val kind = "JSON_VALUE(n1.props, '$.k.type()')"
        assertTrue("count(DISTINCT CASE WHEN $d IS NULL AND NVL($kind, 'null') NOT IN ('array', 'object') THEN CASE WHEN" in sql, sql)
        assertTrue(Regex("\\+ count\\(DISTINCT NULLIF\\(STANDARD_HASH\\(REGEXP_REPLACE\\(JSON_SERIALIZE\\(CASE WHEN ${Regex.escape(kind)} IN \\('array', 'object'\\) THEN ").containsMatchIn(sql), sql)
        assertTrue(Regex("\\+ count\\(DISTINCT CASE WHEN JSON_SERIALIZE\\(CASE WHEN ${Regex.escape(kind)} IN \\('array', 'object'\\) THEN .* RETURNING VARCHAR2\\(32767\\) ORDERED EXTENDED NULL ON ERROR\\) IS NULL THEN ").containsMatchIn(sql), sql)
        // A number whose double is a whole one past 2^53 by the NUMBER it is, an integer's read and a double's worked out of it,
        // so 2^53 + 2 and 9007199254740994.0 are counted once (drivine-cypher-spec#547); any other by its double.
        assertTrue("count(DISTINCT CASE WHEN $d IS NAN OR ${pastExactDoubles(d)} THEN NULL ELSE $d END)" in sql, sql)
        assertTrue("count(DISTINCT CASE WHEN ${pastExactDoubles(d)} THEN COALESCE(${big("n1.props", "$.k")}, ${whole(d)}) END)" in sql, sql)
        // The NUMBER is read only there, under the guard of the double.
        assertEquals(1, Regex(Regex.escape(big("n1.props", "$.k"))).findAll(sql).count(), sql)
        assertTrue("count(CASE WHEN ${double("n1.props", "$.k")} IS NAN THEN 1 END)" in sql, sql)
        assertNoKeyOfARoutedValue(sql)
    }

    @Test
    fun twoIntegersTheStatementMakesAreComparedAsJsonWithNoKey() {
        for (cypher in listOf(
            "MATCH (n:K) RETURN size(n.tags) < 3",
            "MATCH (n:K) RETURN size(n.tags) = \$g",
            "MATCH (n:K) WITH n, 2 AS two RETURN size(n.tags) >= two",
        )) {
            val sql = compiler.compile(cypher, mapOf("g" to 2L)).sql
            assertTrue("BINARY_DOUBLE NULL ON ERROR TYPE(STRICT)" !in sql, "$cypher: $sql")
        }
        // A property is no integer the statement makes: beside one, the keys are read.
        val property = compiler.compile("MATCH (n:K) RETURN n.k < 3", emptyMap()).sql
        assertTrue("BINARY_DOUBLE NULL ON ERROR TYPE(STRICT)" in property, property)
    }

    @Test
    fun anIdIsKeyedByItsColumnAndTwoIdsAreComparedAsJson() {
        // Read with JSON_VALUE of JSON_SCALAR of a key column, the statement gave no rows on Oracle (writes.yaml, "An id is not
        // used again by a later statement"): an id's keys are its column's.
        for (cypher in listOf(
            "MATCH (k:CyKeep), (:CyWrite {k: 'a'})-[t:T]->(c:CyWrite {k: 'c'}) RETURN k.node = elementId(c), k.rel = elementId(t)",
            "MATCH (n:CyWrite {id: 'a'}), (b:CyWrite {id: 'b'}) SET n.p = elementId(b) RETURN n.p = elementId(b)",
        )) {
            val sql = compiler.compile(cypher, emptyMap()).sql
            assertTrue(!Regex("JSON_VALUE\\(JSON_SCALAR\\(\\w+\\.(nid|eid)\\), '\\$(\\?[^']*)?' RETURNING (BINARY_DOUBLE|NUMBER)").containsMatchIn(sql), sql)
            assertTrue(Regex("= TO_BINARY_DOUBLE\\(\\w+\\.(nid|eid)\\)").containsMatchIn(sql), sql)
        }
        // An id carried by a WITH is an integer still: two ids are compared as JSON, with no key read.
        val carried = compiler.compile(
            "MATCH (a:CyWrite) WITH a, elementId(a) AS old DELETE a FOREACH (x IN [1] | MERGE (:CyWrite {num: 5})) WITH old MATCH (b:CyWrite) RETURN b.num, old = elementId(b)",
            emptyMap(),
        ).sql
        assertTrue(Regex("\\w+\\.c1 = JSON_SCALAR\\(n\\d+\\.nid\\)").containsMatchIn(carried) && "TO_BINARY_DOUBLE(n" !in carried, carried)
        // An id one query of a UNION in a CALL returns, beside a property another returns, is no integer the statement makes:
        // compared as JSON, the property 1e-200 would be equal to 0.
        for (cypher in listOf(
            "MATCH (m:K) CALL { MATCH (n:K) RETURN id(n) AS a UNION ALL MATCH (n:K) RETURN n.k AS a } RETURN a = 0",
            "MATCH (m:K) CALL { MATCH (n:K) RETURN n.k AS a UNION ALL MATCH (n:K) RETURN id(n) AS a } RETURN a = 0",
        )) {
            val sql = compiler.compile(cypher, emptyMap()).sql
            assertTrue(Regex("JSON_VALUE\\(c\\d+\\.c1, '\\$' RETURNING BINARY_DOUBLE NULL ON ERROR TYPE\\(STRICT\\)\\) = ").containsMatchIn(sql), "$cypher: $sql")
        }
    }

    @Test
    fun countDistinctOfAListItemCountsAStoredNaNOnce() {
        // Keyed as any value, but a NaN an item of a stored list holds is counted once where the statement works out none, as
        // collect(DISTINCT …) keeps it (writes.yaml, "MERGE of a null or NaN property").
        val sql = compiler.compile("MATCH (n:CyWrite) WHERE n.l IS NOT NULL RETURN count(DISTINCT n.l[0]), size(collect(DISTINCT n.l[0]))", emptyMap()).sql
        assertTrue("IS NAN THEN 1 END" !in sql && "BINARY_DOUBLE NULL ON ERROR TYPE(STRICT)" in sql, sql)
        // Given NaN, each is counted apart, as before.
        val given = compiler.compile("MATCH (n:CyWrite) WHERE n.l IS NOT NULL AND n.x <> \$nan RETURN count(DISTINCT n.l[0])", mapOf("nan" to Double.NaN)).sql
        assertTrue("IS NAN THEN 1 END" in given, given)
    }

    @Test
    fun aValueAWithCarriesCarriesItsKeysAsColumnsOfTheirOwn() {
        // Read once by the property's path in the WITH's query, and read of those columns after it: never of the WITH's column,
        // a property read through its text, which each read would work out again.
        for (cypher in listOf(
            "MATCH (n:K) WITH n.k AS k RETURN k ORDER BY k", "MATCH (n:K) WITH n.k AS k RETURN min(k)",
            "MATCH (n:K) WITH n.k AS k RETURN k = 0", "MATCH (n:K) WITH n.k AS k, n.j AS j RETURN k < j",
        )) {
            val sql = compiler.compile(cypher, emptyMap()).sql
            assertTrue("${double("n1.props", "$.k")} AS c1k1" in sql && Regex("w\\d+\\.c1k1").containsMatchIn(sql), "$cypher: $sql")
            // The property's keys read in the WITH's own query alone, the one that reads the node.
            val within = sql.substring(sql.lastIndexOf("SELECT ", sql.indexOf("FROM g_node n1")), sql.indexOf("FROM g_node n1"))
            assertEquals(Regex(Regex.escape(double("n1.props", "$.k"))).findAll(sql).count(), Regex(Regex.escape(double("n1.props", "$.k"))).findAll(within).count(), "$cypher: $sql")
            assertNoKeyOfARoutedValue(sql)
        }
        // Grouped after the WITH by the keys carried beside the value, the double and the NUMBER, of which the exact key is worked
        // out where it is compared, and by the value only where it is no number (drivine-cypher-spec#547).
        val grouped = compiler.compile("MATCH (n:K) WITH n.k AS k RETURN k, count(*)", emptyMap()).sql
        assertTrue(Regex("GROUP BY CASE WHEN w\\d+\\.c1k1 IS NULL THEN w\\d+\\.c1 END, w\\d+\\.c1k1, ").containsMatchIn(grouped), grouped)
        val compared = compiler.compile("MATCH (n:K) WITH n.k AS k, n.j AS j RETURN k < j", emptyMap()).sql
        assertTrue("${big("n1.props", "$.k")} AS c1k2" in compared && exactOf("w3.c1k2", "w3.c1k1") in compared, compared)
    }

    @Test
    fun countDistinctAndMinAndMaxOfAnyValueReadItsKeysWhereItIs() {
        val unwound = compiler.compile("UNWIND [1e-200, 0] AS x RETURN count(DISTINCT x)", emptyMap()).sql
        assertTrue("count(DISTINCT CASE WHEN ABS(" in unwound && double("u1.item", "$") in unwound, unwound)
        // No NaN given or worked out: a NaN an unwound item holds is counted once, as collect(DISTINCT …) keeps it.
        assertTrue("IS NAN THEN 1 END" !in unwound, unwound)
        // Without NaN apart, a number whose double is a whole one past 2^53 is still counted by the NUMBER it is, not its double
        // (drivine-cypher-spec#547).
        val d = double("u1.item", "$")
        assertTrue("count(DISTINCT CASE WHEN ${pastExactDoubles(d)} THEN NULL ELSE $d END)" in unwound, unwound)
        assertTrue("count(DISTINCT CASE WHEN ${pastExactDoubles(d)} THEN COALESCE(${big("u1.item", "$")}, ${whole(d)}) END)" in unwound, unwound)
        val worked = compiler.compile("MATCH (n:K) RETURN max(n.k + 0)", emptyMap()).sql
        assertTrue(Regex("KEEP \\(DENSE_RANK FIRST ORDER BY .* DESC NULLS LAST, JSON_VALUE\\(.* RETURNING BINARY_DOUBLE NULL ON ERROR TYPE\\(STRICT\\)\\) DESC NULLS LAST, CASE WHEN ABS\\(JSON_VALUE\\(.* END DESC NULLS LAST\\)").containsMatchIn(worked), worked)
        // Under the aggregate, nothing is bound in a subquery.
        assertTrue(!Regex("KEEP \\(DENSE_RANK FIRST ORDER BY [^)]*\\(SELECT").containsMatchIn(worked), worked)
    }

    @Test
    fun aQueryWhoseColumnsNothingReadsCarriesNoKeys() {
        // A final RETURN of a value a WITH carries with its keys gives the value alone.
        val returned = compiler.compile("MATCH (n:K) WITH n.k AS k RETURN k", emptyMap()).sql
        assertTrue(!Regex("w\\d+\\.c1k1").containsMatchIn(returned), returned)
        // A COUNT { … }'s RETURN is counted, its columns read by nothing.
        val counted = compiler.compile("MATCH (n:K) RETURN COUNT { MATCH (m:K) RETURN m.k }", emptyMap()).sql
        assertTrue("BINARY_DOUBLE NULL ON ERROR TYPE(STRICT)" !in counted, counted)
    }

    @Test
    fun eachQueryOfAUnionInACallGivesTheSameColumns() {
        // A value a WITH carries with its keys, returned by one query of the UNION beside a value with none in the other: each
        // query gives its value alone, where Oracle refuses queries of a UNION with different numbers of columns (ORA-01789).
        for (cypher in listOf(
            "MATCH (n:K) WITH n.k AS k CALL { WITH k RETURN k AS a UNION WITH k RETURN 1.5 AS a } RETURN a",
            "MATCH (n:K) WITH n.k AS k CALL (k) { RETURN k AS a UNION ALL RETURN 1.5 AS a } RETURN a ORDER BY a",
        )) {
            val sql = compiler.compile(cypher, emptyMap()).sql
            val parts = Regex("SELECT (?:/\\*\\+ NO_MERGE \\*/ )?(?:\\d+ AS part, ROWNUM AS n, )?(q\\d+\\.c1.*) FROM \\(").findAll(sql).map { it.groupValues[1].replace(Regex("q\\d+\\."), "") }.toList()
            assertEquals(listOf("c1", "c1"), parts, "$cypher: $sql")
            // Where the rows are numbered by their keys, each query works the same keys out of its columns (drivine-cypher-spec#587).
            val keyed = Regex("SELECT uk\\d+\\.\\*, (.*)").findAll(sql).map { line -> Regex(" AS c1_k\\d+").findAll(line.groupValues[1]).count() }.toList()
            assertTrue(keyed.isEmpty() || keyed.size == 2 && keyed.distinct().size == 1, "$cypher: $sql")
        }
    }

    @Test
    fun aGroupingKeyOrderedByIsReadOfItsGroupedValueNotItsPath() {
        // Read by the property's path beside a GROUP BY of its JSON, a key was no group's (ORA-00979): the order's keys are read of
        // the column the grouped value is carried in, after the GROUP BY, or of the grouped value itself.
        for (cypher in listOf(
            "MATCH (p:Person)-[:ACTED_IN]->(m) RETURN p.name, count(*) ORDER BY p.name",
            "MATCH (me:CyKey)--(you:CyKey) RETURN me.age AS age, count(you.age) AS cnt ORDER BY me.age + count(you.age)",
            "MATCH (me:CyKey)--(you:CyKey) RETURN me.age AS age, count(you.age) AS cnt ORDER BY CASE WHEN me.age > 1 THEN count(*) END",
        )) {
            val sql = compiler.compile(cypher, emptyMap()).sql
            val grouped = sql.substring(sql.lastIndexOf("SELECT ", sql.indexOf("GROUP BY")), sql.indexOf("GROUP BY"))
            assertTrue(!Regex("JSON_VALUE\\(n\\d+\\.props, '[^']*' RETURNING (BINARY_DOUBLE|NUMBER) NULL ON ERROR").containsMatchIn(grouped) ||
                Regex("GROUP BY .*JSON_VALUE\\(n\\d+\\.props").containsMatchIn(sql), "$cypher: $sql")
        }
        val ordered = compiler.compile("MATCH (p:Person)-[:ACTED_IN]->(m) RETURN p.name, count(*) ORDER BY p.name", emptyMap()).sql
        assertTrue(Regex("ORDER BY .*JSON_VALUE\\(p\\d+\\.s1, '\\$' RETURNING BINARY_DOUBLE").containsMatchIn(ordered) && " AS s1k1" !in ordered, ordered)
    }

    @Test
    fun anIntegerAndAnEqualFloatTieInAnOrderReadInPlace() {
        // As a fragment orders by a property: 36 and 36.0 tie, and only an integer past 2^53 is told apart, by its exact key: its
        // NUMBER less its double, so a float of that double comes before it, not after every integer of it (drivine-cypher-spec#547).
        val order = compiler.order("n.age", false, mapOf("n" to FragmentVariable.Node("people_"))).terms
        val n = big("people_.props", "$.age")
        val d = double("people_.props", "$.age")
        assertTrue(order.any { it == exactOf(n, d) }, "$order")
        assertTrue(order.none { it == n || it == "CASE WHEN ABS($n) > 9007199254740992 THEN $n END" }, "$order")
        // The value's JSON last, only where it is no number, its double null: a number is ordered by its keys alone.
        assertTrue(order.last().startsWith("CASE WHEN $d IS NULL THEN COALESCE(JSON_QUERY(people_.props, ") && order.last().endsWith(" END"), "$order")
    }

    @Test
    fun twoNumbersTheirKeysFindEqualTieSoTheNextTermDecides() {
        // The integer 2^53 and the float 2^53 are equal by their double and exact key; ordered by their JSON too, which Oracle
        // compares through a NUMBER it reads the float as 9007199254740993, the integer came first, and n.i never decided
        // (drivine-cypher-spec#547). The JSON orders only a value that is no number, the double null; the next item follows it.
        val sql = compiler.compile("MATCH (n:CyWrite) RETURN n.i ORDER BY n.k, n.i", emptyMap()).sql
        val k = Regex("ORDER BY DECODE\\(.*?\\), (p\\d+)\\.(s\\d+)k1, ").find(sql)
        assertTrue(k != null, sql)
        val (p, s) = k!!.destructured
        assertTrue("$p.${s}k1, ${exactOf("$p.${s}k2", "$p.${s}k1")}, CASE WHEN $p.${s}k1 IS NULL THEN $p.$s END, " in sql, sql)
        // Nowhere is the value's JSON a term of its own.
        assertTrue(!Regex("ORDER BY .*, $p\\.$s(,|$)").containsMatchIn(sql.substringAfter("ORDER BY")), sql)
        // A WITH's carried value alike, its double a column: nothing is read again.
        val carried = compiler.compile("MATCH (n:K) WITH n.k AS k RETURN k ORDER BY k", emptyMap()).sql
        assertTrue(Regex("ORDER BY .*, p4\\.s1k1, ${Regex.escape(exactOf("p4.s1k2", "p4.s1k1"))}, CASE WHEN p4\\.s1k1 IS NULL THEN p4\\.s1 END$").containsMatchIn(carried), carried)
        // A value kept DISTINCT, its keys read of its grouped column, which is ordered only where its double is null.
        for (cypher in listOf("MATCH (n:K) RETURN DISTINCT n.k ORDER BY n.k", "MATCH (n:K) RETURN n.k, count(*) ORDER BY n.k")) {
            val ordered = compiler.compile(cypher, emptyMap()).sql
            assertTrue(ordered.endsWith(", CASE WHEN ${double("p2.s1", "$")} IS NULL THEN p2.s1 END"), "$cypher: $ordered")
        }
    }

    @Test
    fun aUnionKeysAnItemThatMayBeANumberByItsDoubleAndExactKey() {
        // writes.yaml, "#309's remaining paths: a UNION's rows": 1e-200 apart from 0, which JSON finds equal through a decimal
        // NUMBER, and 1 and 1.0 one, the first row's of them given, worked out of its keys (drivine-cypher-spec#547).
        val sql = compiler.compile("RETURN 1.0e-200 AS k UNION RETURN 0 AS k UNION RETURN 1 AS k UNION RETURN 1.0 AS k", emptyMap()).sql
        val d = double("u.result", "$")
        val groupBy = sql.lines().single { it.trim().startsWith("GROUP BY ") }.trim()
        assertTrue(groupBy.startsWith("GROUP BY CASE WHEN $d IS NULL THEN u.result END, $d, CASE WHEN ${pastExactDoubles(d)} THEN CASE WHEN ABS("), sql)
        assertTrue(groupBy.endsWith(" - (CAST(FLOOR($d / 4294967296) AS NUMBER) * 4294967296 + CAST($d - FLOOR($d / 4294967296) * 4294967296 AS NUMBER)) ELSE 0 END END"), sql)
        assertTrue("SELECT COALESCE(CASE WHEN $d IS NULL THEN u.result END, CASE WHEN $d IS NOT NULL THEN CASE WHEN MIN(${big("u.result", "$")}) KEEP (DENSE_RANK FIRST ORDER BY u.part, u.n) IS NOT NULL" in sql, sql)
        // Of a row of several, each item that may be a number at its place; one that is a text is no number, and has no keys.
        val row = compiler.compile("RETURN 1 AS a, 'x' AS b UNION RETURN 1.0 AS a, 'y' AS b", emptyMap()).sql
        assertTrue(double("u.result", "$[0]") in row && "'$[1]' RETURNING BINARY_DOUBLE" !in row, row)
        // A UNION of values that are no numbers, or nodes, groups by the result alone, as before.
        for (cypher in listOf("RETURN 'a' AS k UNION RETURN 'b' AS k", "MATCH (a:A) RETURN a AS n UNION MATCH (b:B) RETURN b AS n")) {
            val plain = compiler.compile(cypher, emptyMap()).sql
            assertTrue("SELECT u.result, MIN(" in plain && "BINARY_DOUBLE" !in plain.substringAfter("GROUP BY"), "$cypher: $plain")
        }
    }

    @Test
    fun aUnionInACallOrACountKeysAnItemThatMayBeANumberByItsDoubleAndExactKey() {
        // queries.yaml, "A UNION in CALL { … } or COUNT { … } keeps a number by its value": in CALL { … }, the column grouped
        // by its keys beside it, the first row's value given; in COUNT { … }, the result grouped as a statement's UNION groups
        // it. No SQL UNION compares them.
        val called = compiler.compile("CALL { RETURN 1.0e-200 AS k UNION RETURN 0 AS k } RETURN k", emptyMap()).sql
        val c = Regex("""SELECT COALESCE\(CASE WHEN JSON_VALUE\(u\.(\w+), .* AS (\w+), MIN\(u\.part \* 1000000000\.0 \+ u\.n\) AS first_row""").find(called)
        assertTrue(c != null && c.groupValues[1] == c.groupValues[2], called)
        val column = c!!.groupValues[1]
        val d = double("u.$column", "$")
        val union = Regex("\\n\\s*UNION\\n")
        assertTrue("GROUP BY CASE WHEN $d IS NULL THEN u.$column END, $d, CASE WHEN ${pastExactDoubles(d)} THEN" in called && !union.containsMatchIn(called), called)
        val counted = compiler.compile("RETURN COUNT { RETURN 1.0e-200 AS k UNION RETURN 0 AS k }", emptyMap()).sql
        val r = double("u.result", "$")
        assertTrue("GROUP BY CASE WHEN $r IS NULL THEN u.result END, $r, CASE WHEN ${pastExactDoubles(r)} THEN" in counted && !union.containsMatchIn(counted), counted)
        // EXISTS { … }, and a UNION of values that are no numbers, as before: SQL's UNION.
        for (cypher in listOf("RETURN EXISTS { RETURN 1.0e-200 AS k UNION RETURN 0 AS k }", "CALL { RETURN 'a' AS k UNION RETURN 'b' AS k } RETURN k", "RETURN COUNT { RETURN 'a' AS k UNION RETURN 'b' AS k }")) {
            val plain = compiler.compile(cypher, emptyMap()).sql
            assertTrue(union.containsMatchIn(plain) && "GROUP BY" !in plain && "first_row" !in plain, "$cypher: $plain")
        }
    }

    @Test
    fun collectDistinctKeepsAnItemThatMayBeANumberByItsDoubleAndExactKey() {
        // queries.yaml, "collect(DISTINCT) keeps a number by its value": 1e-200 apart from 0, which JSON finds equal.
        val sql = compiler.compile("UNWIND [1.0e-200, 0, 1.0e-200] AS x RETURN collect(DISTINCT x)", emptyMap()).sql
        val d = double("e.item", "$")
        // An unwound item is of no kind the statement knows: a list or a map is keyed apart, by its numbers' values (drivine-cypher-spec#582).
        // Its keys worked out once for each item, in a query of its own, which the numbering reads (drivine-cypher-spec#587).
        assertTrue("(SELECT /*+ NO_MERGE */ e.item_no, e.item, CASE WHEN $d IS NULL AND JSON_VALUE(e.item, '$.type()') NOT IN ('array', 'object') THEN e.item END AS k1, $d AS k2, CASE WHEN ${pastExactDoubles(d)} THEN ${exactOf(big("e.item", "$"), d)} END AS k3, CASE WHEN JSON_VALUE(e.item, '$.type()') IN ('array', 'object') THEN " in sql, sql)
        assertTrue("ROW_NUMBER() OVER (PARTITION BY k.k1, k.k2, k.k3, k.k4, k.k5 ORDER BY k.item_no)" in sql, sql)
        // Of texts, by the item alone, as before.
        val texts = compiler.compile("UNWIND ['a', 'b'] AS x RETURN collect(DISTINCT x)", emptyMap()).sql
        assertTrue("PARTITION BY e.item ORDER BY e.item_no" in texts, texts)
    }

    /**
     * The gate `containersEqual` writes for [x] and [y], each of [tested] tested for a double, and where [kind] is given, a value
     * of one kind, by that read of [x]'s kind, true: see OracleCypherCompiler.
     */
    private fun gated(x: String, y: String, vararg tested: String, kind: String? = null): String {
        val scalar = if (kind != null) "WHEN $kind NOT IN ('array', 'object') THEN TRUE " else ""
        val tests = tested.joinToString(" OR ") { "INSTR(JSON_SERIALIZE($it RETURNING CLOB EXTENDED), '\"\$numberDouble\"') > 0" }
        return "CASE WHEN NOT ($x = $y) THEN FALSE ${scalar}WHEN $tests THEN (g_nulls_equal($x, $y) = 1) ELSE TRUE END"
    }

    private val written = "JSON_ARRAY(JSON_SCALAR(TO_BINARY_DOUBLE('1.0E-200')) NULL ON NULL RETURNING JSON)"
    private val zero = "JSON_ARRAY(JSON('0') NULL ON NULL RETURNING JSON)"

    @Test
    fun twoListsOrMapsJsonFindsEqualAreComparedByTheirNumbersWhereEitherHoldsADouble() {
        // writes.yaml, "#309's remaining paths: a number past a decimal's range in a list or a map": JSON compares a number in
        // a list or a map through a decimal NUMBER, and found [1.0e-200] equal to [0] (#315). Unequal as JSON, false at once;
        // equal, by the store's function where a side holds a double (spec#537). A value written of literals with no float is not
        // tested. Where the store keeps none, by the same function the query declares, once.
        val sql = compiler.compile("RETURN [[1.0e-200] = [0], {a: 1.0e-200} = {a: 0}]", emptyMap()).sql
        assertTrue("FUNCTION " !in sql, sql)
        val declared = OracleCypherCompiler("g", false, true, emptySet()).compile("RETURN [[1.0e-200] = [0], {a: 1.0e-200} = {a: 0}]", emptyMap()).sql
        assertTrue(declared.startsWith("WITH\nFUNCTION cy_nulls_equal(cy_x JSON, cy_y JSON) RETURN NUMBER IS\n"), declared)
        assertEquals(1, Regex("FUNCTION cy_nulls_equal").findAll(declared).count(), declared)
        assertTrue(gated(written, zero, written) in sql, sql)
        val map = "JSON_OBJECT('a' VALUE JSON_SCALAR(TO_BINARY_DOUBLE('1.0E-200')) NULL ON NULL RETURNING JSON)"
        assertTrue(gated(map, "JSON_OBJECT('a' VALUE JSON('0') NULL ON NULL RETURNING JSON)", map) in sql, sql)
        // Nested, as the walk is.
        val nested = compiler.compile("RETURN [[1.0e-200]] = [[0]]", emptyMap()).sql
        assertTrue("g_nulls_equal(JSON_ARRAY(JSON_ARRAY(JSON_SCALAR(TO_BINARY_DOUBLE('1.0E-200'))" in nested, nested)
    }

    @Test
    fun theQuerysFunctionFindsTwoEmptyTextsEqual() {
        // Two lists JSON finds equal that hold a double and the empty text go to the function, where the empty text is null as a
        // VARCHAR2: compared with =, two were unequal, and ['', 1.5] = ['', 1.5] was false.
        val sql = compiler.compile("RETURN ['', 1.5] = ['', 1.5]", emptyMap()).sql
        assertTrue("g_nulls_equal(" in sql, sql)
        val function = OracleCypherCompiler.nullsEqualFunction("g_nulls_equal")
        assertTrue("RETURN CASE WHEN a.to_String = b.to_String OR a.to_String IS NULL AND b.to_String IS NULL THEN 1 ELSE 0 END;" in function, function)
    }

    @Test
    fun theQuerysFunctionReadsADoublesMemberAsATextNeverThroughANumber() {
        // On Oracle, extended JSON writes a double as {"$numberDouble":1E-200}, its member a JSON number: parsed as one, the
        // member was read through a NUMBER, where 1E-200 is 0, and [1.0e-200] = [0] was true (#315). The function makes the
        // member a text before it parses the value, and reads the double from that text.
        val function = OracleCypherCompiler.nullsEqualFunction("cy_nulls_equal")
        val ext = "RETURN REGEXP_REPLACE(JSON_SERIALIZE(v RETURNING CLOB EXTENDED), " +
            "'\\{\"\\${'$'}numberDouble\":\\s*(-?[0-9][0-9.Ee+-]*)\\s*\\}', '{\"${'$'}numberDouble\":\"\\1\"}');"
        assertTrue(ext in function, function)
        assertTrue("RETURN eq(JSON_ELEMENT_T.parse(ext(cy_x)), JSON_ELEMENT_T.parse(ext(cy_y)));" in function, function)
        assertTrue("s := o.get_String('${'$'}numberDouble');" in function, function)
        // Never the value's text parsed as it is written.
        assertTrue("JSON_ELEMENT_T.parse(JSON_SERIALIZE(" !in function, function)
        // The pattern, as Kotlin's regex reads it too: a double's member, of either sign and exponent, is matched; a text,
        // NaN's or one a map holds, is not.
        val member = Regex(OracleCypherCompiler.DOUBLE_MEMBER)
        for (text in listOf("[{\"${'$'}numberDouble\":1E-200}]", "{\"a\":{\"${'$'}numberDouble\":-1.5E+200}}", "{\"${'$'}numberDouble\":2}")) {
            assertTrue(member.containsMatchIn(text), text)
        }
        assertEquals("[{\"${'$'}numberDouble\":\"1E-200\"}]", member.replace("[{\"${'$'}numberDouble\":1E-200}]", "{\"\\${'$'}numberDouble\":\"${'$'}1\"}"))
        for (text in listOf("[{\"${'$'}numberDouble\":\"Nan\"}]", "[{\"${'$'}numberDouble\":\"-Inf\"}]", "[\"{\\\"${'$'}numberDouble\\\":1}\"]")) {
            assertTrue(!member.containsMatchIn(text), text)
        }
    }

    @Test
    fun theListOrderAndListKeyFunctionsReadADoublesMemberAsATextToo() {
        // The same defect in the two other functions that parse a value's extended JSON: [0] < [1.0e-200] was false, and
        // [1.0e-200] sorted with [0] (#315). Each reads the value through the same ext, never parsing its text as written.
        val ext = "RETURN REGEXP_REPLACE(JSON_SERIALIZE(v RETURNING CLOB EXTENDED), " +
            "'\\{\"\\${'$'}numberDouble\":\\s*(-?[0-9][0-9.Ee+-]*)\\s*\\}', '{\"${'$'}numberDouble\":\"\\1\"}');"
        val order = OracleCypherCompiler.listOrderFunction("cy_list_order")
        val key = OracleCypherCompiler.LIST_KEY
        for (function in listOf(order, key)) {
            assertTrue("    FUNCTION ext(v JSON) RETURN CLOB IS\n    BEGIN\n        $ext\n    END;" in function, function)
            assertTrue("get_String('${'$'}numberDouble')" in function, function)
            assertTrue("JSON_ELEMENT_T.parse(JSON_SERIALIZE(" !in function, function)
        }
        assertTrue("RETURN cmp(JSON_ELEMENT_T.parse(ext(cy_x)), JSON_ELEMENT_T.parse(ext(cy_y)));" in order, order)
        assertTrue("e := JSON_ELEMENT_T.parse(ext(cy_x));" in key, key)
        // PL/SQL declares a block's variables before its subprograms: ext comes after the key's variables and add.
        assertTrue(key.indexOf("    r RAW(32767);") < key.indexOf("FUNCTION ext(") && key.indexOf("PROCEDURE add(") < key.indexOf("FUNCTION ext("), key)
        // A double nearer 0 than any NUMBER but 0, which TO_NUMBER makes 0, is keyed beside 0, not as it.
        assertTrue("WHEN f > 0 AND f < 1E-130D THEN UTL_RAW.CONCAT(HEXTORAW('058001'), UTL_RAW.CAST_FROM_NUMBER(TO_NUMBER(f * 1E200D)), HEXTORAW('00'))" in key, key)
        assertTrue("WHEN f < 0 AND f > -1E-130D THEN UTL_RAW.CONCAT(HEXTORAW('057FFF'), UTL_RAW.CAST_FROM_NUMBER(TO_NUMBER(f * 1E200D)), HEXTORAW('00'))" in key, key)
        // A query that orders lists declares them so.
        val compared = compiler.compile("RETURN [0] < [1.0e-200]", emptyMap()).sql
        assertTrue("FUNCTION ext(v JSON) RETURN CLOB IS" in compared && "JSON_ELEMENT_T.parse(JSON_SERIALIZE(" !in compared, compared)
        val sorted = compiler.compile("UNWIND [[1.0e-100], [0], [1.0e-200]] AS l RETURN l ORDER BY l", emptyMap()).sql
        assertTrue("FUNCTION cy_list_key(cy_x JSON) RETURN RAW IS" in sorted && "JSON_ELEMENT_T.parse(JSON_SERIALIZE(" !in sorted, sorted)
    }

    @Test
    fun twoListsWrittenWithNoFloatAreComparedAsJsonAlone() {
        // Every number in them a decimal, which JSON compares exactly: no test, no function.
        for (cypher in listOf("RETURN [1, 2] = [1, 3]", "RETURN {a: [1]} = {a: [1]}", "RETURN [1, 'a'] <> [1, 'b']")) {
            val sql = compiler.compile(cypher, emptyMap()).sql
            assertTrue("nulls_equal" !in sql && "\$numberDouble\"') > 0" !in sql, "$cypher: $sql")
        }
    }

    @Test
    fun storedAndGivenListsAreEachTestedForADouble() {
        // Two properties, which may be numbers, texts, lists or maps: where neither is a number, the gate, with a value of one
        // kind true where JSON finds it equal.
        val stored = compiler.compile("MATCH (n:N), (m:N) RETURN n.l = m.l", emptyMap()).sql
        val (l, r) = "JSON_QUERY(n1.props, '$.l' RETURNING JSON)" to "JSON_QUERY(n2.props, '$.l' RETURNING JSON)"
        val kind = "JSON_VALUE(n1.props, '$.l.type()')"
        assertTrue("COALESCE(sh1.v1 = sh1.v3 AND " in stored && gated(l, r, l, r, kind = kind) in stored, stored)
        // Beside a list given, the given one tested where it holds a float; one of integers alone holds no double.
        val given = compiler.compile("MATCH (n:N) RETURN n.l = \$p", mapOf("p" to listOf(1.5))).sql
        assertTrue(gated(l, "JSON(\$_cy_p EXTENDED)", l, "JSON(\$_cy_p EXTENDED)", kind = kind) in given, given)
        val integers = compiler.compile("MATCH (n:N) RETURN n.l = \$p", mapOf("p" to listOf(0L))).sql
        assertTrue(gated(l, "JSON(\$_cy_p)", l, kind = kind) in integers, integers)
        // IN a list of lists: each item as = compares it.
        val among = compiler.compile("MATCH (n:N) WHERE n.l IN [[0], [1.0e200]] RETURN n", emptyMap()).sql
        assertTrue("g_nulls_equal(" in among, among)
    }

    @Test
    fun aValueOfOneKindIsComparedAsBefore() {
        // Beside a number, a text or a truth value written or given, no list or map is equal: JSON alone, no function.
        for ((cypher, parameters) in listOf(
            "MATCH (n:N) RETURN n.k = 1" to emptyMap(),
            "MATCH (n:N) RETURN n.k = 1.5" to emptyMap(),
            "MATCH (n:N) RETURN n.k = 'a'" to emptyMap(),
            "MATCH (n:N) RETURN n.k = true" to emptyMap(),
            "MATCH (n:N) RETURN n.k = \$p" to mapOf("p" to 1.5),
            "MATCH (n:N) RETURN n.k = \$p" to mapOf("p" to "a"),
            "MATCH (n:N) RETURN n.k IN [1, 2.5, 'a']" to emptyMap(),
            "MATCH (n:N) RETURN toUpper(n.s) = n.t" to emptyMap(),
        )) {
            val sql = compiler.compile(cypher, parameters).sql
            assertTrue("nulls_equal" !in sql, "$cypher: $sql")
        }
    }

    @Test
    fun twoValuesThatHoldANullAndADoubleAreWalkedByTheStoresFunctionWhichComparesTheirNumbersByValue() {
        // The store's function compares numbers by their doubles and exact keys, as the query's does (spec#537), where it read
        // each as a decimal NUMBER: [1.0e-200, null] = [0, null] was null, where Cypher's is false. So it walks them alone.
        val sql = compiler.compile("WITH \$a AS a, \$b AS b RETURN a = b", mapOf("a" to listOf(1.0e-200, null), "b" to listOf(0L, null))).sql
        val (a, b) = "w2.c1" to "w2.c2"
        assertTrue("THEN FALSE ELSE (g_nulls_equal($a, $b) = 1) END" in sql && "cy_values_equal" !in sql, sql)
        // Where the store keeps no function, the query declares the one, which is the store's.
        val declared = OracleCypherCompiler("g", false, true, emptySet()).compile("WITH \$a AS a, \$b AS b RETURN a = b", mapOf("a" to listOf(1.0e-200, null), "b" to listOf(0L, null))).sql
        assertTrue("ELSE (cy_nulls_equal($a, $b) = 1) END" in declared && "FUNCTION cy_values_equal(" !in declared, declared)
        assertTrue(OracleCypherCompiler.nullsEqualFunction("cy_nulls_equal") in declared, declared)
    }

    /** A stored list compared with one that holds no double, in each place a write compares a value. */
    private val writes = listOf(
        "MATCH (n:N) WHERE n.l = [0] DELETE n",
        "MATCH (n:N) WHERE n.l = [0, null] DELETE n",
        "MERGE (n:N {i: 1}) ON MATCH SET n.e = (n.l = [0])",
        "MATCH (n:N) FOREACH (x IN [n.l] | SET n.e = (x = [0]))",
        "MATCH (n:N) SET n.e = CASE WHEN n.l = [0] THEN 1 ELSE 2 END",
        "MATCH (n:N) SET n.e = CASE n.l WHEN [0] THEN 1 ELSE 2 END",
        "MATCH (n:N) SET n.e = coalesce(n.l = [0], 3)",
    )

    @Test
    fun aWriteAndAReducesStepCompareTwoListsByTheStoresFunction() {
        // A procedure's queries call no function the query declares, nor do a reduce()'s step's: there two lists that hold a
        // double are compared by the store's function, which compares their numbers by value (spec#537). Pinned in writes.yaml,
        // "#309's remaining paths: a number past a decimal's range in a list or a map", on every store.
        for (cypher in listOf(
            "CREATE (n:N {l: [1.0e-200]}) RETURN n.l = [0]",
            "MATCH (n:N) SET n.e = n.l = [0]",
            "RETURN reduce(s = true, x IN [[1.0e-200]] | x = [0])",
            "UNWIND [[1.0e-200, null]] AS l RETURN reduce(s = true, x IN [l] | x = [0, null])",
        ) + writes) {
            // A compiler of its own for each: one that compiled a write compiles the next as a write's block.
            val compiler = OracleCypherCompiler("g", true, true, emptySet())
            val sql = compiler.compile(cypher, emptyMap()).sql
            // Called, and the query's own not declared, which a write's block and a reduce()'s function can't call.
            assertTrue(compiler.callsStoredNullsEqual && "g_nulls_equal(" in sql && "cy_nulls_equal" !in sql, "$cypher: $sql")
        }
        // Where the store keeps none, two such lists are compared as JSON there, as before: the one way left to a write.
        for (cypher in listOf("CREATE (n:N {l: [1.0e-200]}) RETURN n.l = [0]", "RETURN reduce(s = true, x IN [[1.0e-200]] | x = [0])") + writes) {
            val sql = OracleCypherCompiler("g", false, true, emptySet()).compile(cypher, emptyMap()).sql
            assertTrue("nulls_equal" !in sql, "$cypher: $sql")
        }
    }

    @Test
    fun aWriteAndAReducesStepCompareAListOrAMapGivenByTheStoresFunction() {
        // A list or a map the statement is given, as one it writes: `WHERE n.l = $p DELETE n` deleted a node whose l is
        // [1.0e-200] where $p is [0], as JSON compared them.
        for ((cypher, given) in listOf(
            "MATCH (n:N) WHERE n.l = \$p DELETE n" to listOf(0L),
            "MATCH (n:N) WHERE n.l = \$p DELETE n" to listOf(1.0e-200),
            "MATCH (n:N) SET n.e = (n.m = \$p)" to mapOf("a" to 0L),
            "RETURN reduce(s = true, x IN [[1.0e-200]] | x = \$p)" to listOf(0L),
        )) {
            val parameters = mapOf("p" to given)
            val compiler = OracleCypherCompiler("g", true, true, emptySet())
            val sql = compiler.compile(cypher, parameters).sql
            assertTrue(compiler.callsStoredNullsEqual && "g_nulls_equal(" in sql && "cy_nulls_equal" !in sql, "$cypher: $sql")
            // Where the store keeps none, as JSON, as before.
            val json = OracleCypherCompiler("g", false, true, emptySet()).compile(cypher, parameters).sql
            assertTrue("nulls_equal" !in json, "$cypher: $json")
        }
    }

    @Test
    fun aWriteComparesAPropertyThatIsntThereWithAListAsNull() {
        // No caller tests a stored property for SQL's null first in a write: the test for a double, null too, fell through to
        // TRUE, so `WHERE n.none IN $p DELETE n` deleted every node without the property.
        for ((cypher, given) in listOf(
            "MATCH (n:N) WHERE n.none = \$p DELETE n" to listOf(0L),
            "MATCH (n:N) WHERE n.none IN \$p DELETE n" to listOf(listOf(0L)),
            "MATCH (n:N) SET n.e = (n.none = \$p)" to listOf(1.5),
        )) {
            val sql = OracleCypherCompiler("g", true, true, emptySet()).compile(cypher, mapOf("p" to given)).sql
            // In the comparison that walks the two, before the walk: null where the property isn't there.
            val walk = sql.indexOf("g_nulls_equal(")
            val comparison = sql.substring(sql.lastIndexOf("CASE WHEN NOT (", walk).coerceAtLeast(0), walk.coerceAtLeast(0))
            assertTrue(walk > 0 && Regex("\\.none.* IS NULL THEN NULL WHEN").containsMatchIn(comparison), "$cypher: $sql")
        }
    }
}
