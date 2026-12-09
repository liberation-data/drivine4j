package org.drivine.cypher.sql

import org.drivine.DrivineInternalApi
import org.drivine.cypher.api.Compiled
import org.drivine.cypher.api.CypherCompiler
import org.drivine.cypher.api.GraphOptions
import org.drivine.cypher.api.Store
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * `=` of an integer and a whole float past 2^53 as Neo4j compares them: equal where the float, cast to a long, is the integer,
 * the cast saturating at 2^63, so Long max is the float 2^63 (drivine-cypher-spec#595). writes.yaml's "An integer and a whole
 * float past 2^53, equal as Neo4j finds them" and "Long max and the float 2^63, equal as Neo4j finds them" pin the answers on
 * each store; this pins where each store writes the exact comparison, and where it keeps the plain one it had.
 */
@OptIn(DrivineInternalApi::class)
class IntegerFloatPastExactEqualityTest {

    private fun sql(store: Store, cypher: String, parameters: Map<String, Any?> = emptyMap()): String =
        (CypherCompiler.compile(store, GraphOptions("g"), cypher, parameters) as Compiled).sql

    private fun postgres(cypher: String, parameters: Map<String, Any?> = emptyMap()) = sql(Store.POSTGRES, cypher, parameters)

    private fun oracle(cypher: String, parameters: Map<String, Any?> = emptyMap()) = sql(Store.ORACLE, cypher, parameters)

    /** Whether Postgres's [sql] compares a number by its exact integer (`exactJson`): the float 2^63's decimal is its mark. */
    private fun exact(sql: String) = sql.contains("= 9223372036854776000 THEN '9223372036854775807'::jsonb")

    private val twoTo60 = 1152921504606846976L

    @Test
    fun postgresComparesAValueThatMayBeAWholeNumberPast2To53ByItsExactInteger() {
        for (sql in listOf(
            postgres("MATCH (a:T), (b:T) WHERE a.k = b.k RETURN a"),
            postgres("MATCH (n:T) WHERE n.k = \$g RETURN n", mapOf("g" to twoTo60)),
            postgres("MATCH (n:T) WHERE n.k = \$g RETURN n", mapOf("g" to twoTo60.toDouble())),
            postgres("MATCH (n:T) WHERE n.k = 1152921504606846976 RETURN n"),
            postgres("MATCH (n:T) WHERE n.k = 1152921504606846976.0 RETURN n"),
            postgres("MATCH (n:T) WHERE n.k IN [1152921504606846976, 3] RETURN n"),
            postgres("MATCH (n:T) WHERE n.k IN \$ks RETURN n", mapOf("ks" to listOf(twoTo60))),
            postgres("MATCH (n:T) WHERE \$g IN n.list RETURN n", mapOf("g" to twoTo60)),
            postgres("MATCH (n:T) WITH collect(n.k) AS ks MATCH (m:T) WHERE m.k IN ks RETURN m"),
        )) assertTrue(exact(sql), sql)
    }

    /** Each test of the value's kind and spelling is a `CASE` before any cast: a text cast to `numeric` fails, and `AND` takes its sides in no order. */
    @Test
    fun postgresCastsNoValueToANumberBeforeItsKindIsTested() {
        val sql = postgres("MATCH (a:T), (b:T) WHERE a.k = b.k RETURN a")
        assertTrue(sql.contains("CASE WHEN jsonb_typeof((n1.props -> 'k')) = 'number' AND ((n1.props -> 'k') #>> '{}') !~ '^-?[0-9]+\$' THEN CASE WHEN abs(CAST((n1.props -> 'k') #>> '{}' AS numeric)) < 9007199254740992 THEN (n1.props -> 'k') "), sql)
        // Past 2^63 a float is equal to no integer, and -2^63 is Long min.
        assertTrue(sql.contains("WHEN abs(CAST((n1.props -> 'k') #>> '{}' AS numeric)) >= 9223372036854775808 THEN (n1.props -> 'k') ELSE to_jsonb(CAST(CAST(CAST((n1.props -> 'k') #>> '{}' AS numeric) AS float8) AS bigint)) END ELSE (n1.props -> 'k') END"), sql)
        assertTrue(sql.contains("= -9223372036854776000 THEN '-9223372036854775808'::jsonb"), sql)
    }

    /** Beside the property, the index of it answers one of the value's two spellings, `IN`, where its exact integer it doesn't. */
    @Test
    fun postgresLetsAPropertysIndexAnswerEitherSpelling() {
        val given = postgres("MATCH (n:T) WHERE n.k = \$g RETURN n", mapOf("g" to twoTo60))
        assertTrue(given.contains("((n1.props -> 'k') IN (CAST(\$_cy_g AS jsonb), CASE WHEN jsonb_typeof(CAST(\$_cy_g AS jsonb)) = 'number' AND (CAST(\$_cy_g AS jsonb) #>> '{}') ~ '^-?[0-9]+\$' THEN "), given)
        val unwound = postgres("UNWIND \$ks AS k MATCH (n:T) WHERE n.k = k RETURN n", mapOf("ks" to listOf(1L)))
        assertTrue(unwound.contains("((n2.props -> 'k') IN (u1.item, CASE WHEN jsonb_typeof(u1.item) = 'number' AND (u1.item #>> '{}') ~ '^-?[0-9]+\$' THEN "), unwound)
        // A row's text is no number: its index test is the plain one (indexedEqualityOfAny's numbers).
        val text = postgres("UNWIND \$ks AS k MATCH (n:T) WHERE n.k = toString(k) RETURN n", mapOf("ks" to listOf(1L)))
        assertFalse(text.contains("(n2.props -> 'k') IN ("), text)
        assertFalse(exact(text), text)
    }

    /**
     * Beside the index's `IN`, the two exact integers equal, which Postgres joins two tables by, hashed or merged: of the `IN`
     * alone it could do neither, and `MATCH (a:T), (b:U) WHERE a.k = b.k` took 174 s over 10,000 nodes each, in a nested loop.
     */
    @Test
    fun postgresJoinsTwoPropertiesByTheirExactIntegers() {
        val sql = postgres("MATCH (a:T), (b:U) WHERE a.k = b.k RETURN count(*)")
        val conjunct = Regex("\\(\\(n1\\.props -> 'k'\\) IN \\(\\(n2\\.props -> 'k'\\), .*?\\) AND (CASE WHEN jsonb_typeof\\(\\(n1\\.props -> 'k'\\)\\) = 'number' .*?) = (CASE WHEN jsonb_typeof\\(\\(n2\\.props -> 'k'\\)\\) = 'number' .*?)\\) AND ", RegexOption.DOT_MATCHES_ALL)
        assertTrue(conjunct.containsMatchIn(sql), sql)
    }

    /** Where neither side can be a whole number past 2^53, `jsonb`'s own `=` is Cypher's, and is kept. */
    @Test
    fun postgresKeepsJsonEqualityWhereNoNumberPast2To53IsCompared() {
        for ((sql, plain) in listOf(
            postgres("MATCH (n:T) WHERE n.k = \$g RETURN n", mapOf("g" to 5L)) to "(n1.props -> 'k') = CAST(\$_cy_g AS jsonb)",
            postgres("MATCH (n:T) WHERE n.k = 1 RETURN n") to "(n1.props -> 'k') = CAST('1' AS jsonb)",
            postgres("MATCH (n:T) WHERE n.k = 'x' RETURN n") to "(n1.props -> 'k') = CAST('\"x\"' AS jsonb)",
            postgres("MATCH (n:T) WHERE n.k IN [1, 3] RETURN n") to "i2.item = (n1.props -> 'k')",
            postgres("MATCH (n:T) WHERE n.k IN \$ks RETURN n", mapOf("ks" to listOf(1L))) to "i2.item = (n1.props -> 'k')",
            postgres("MATCH (n:T) WHERE \$g IN n.list RETURN n", mapOf("g" to 5L)) to "i2.item = CAST(\$_cy_g AS jsonb)",
            postgres("MATCH (a:T), (b:T) WHERE a.k = toString(b.k) RETURN a") to "((n1.props -> 'k') = ",
        )) {
            assertTrue(sql.contains(plain), sql)
            assertFalse(exact(sql), sql)
        }
    }

    /**
     * Where a label's property is indexed, a statement that finds a node by it (a MATCH, and a MERGE, which finds one before it
     * makes one) tests the index's key beside the comparison: not for Long max, whose key is not the float 2^63's, which Neo4j
     * finds equal to it, so a MERGE of the one would make a node beside the other's.
     */
    @Test
    fun oracleTestsNoIndexKeyOfLongMax() {
        val indexed = GraphOptions("g", indexedProperties = setOf("T" to "k"))
        fun compiled(cypher: String, g: Any) = (CypherCompiler.compile(Store.ORACLE, indexed, cypher, mapOf("g" to g)) as Compiled).sql
        for (cypher in listOf("MATCH (n:T {k: \$g}) RETURN n", "MERGE (n:T {k: \$g})", "MATCH (n:T) WHERE n.k = \$g RETURN n")) {
            val max = compiled(cypher, Long.MAX_VALUE)
            assertFalse(max.contains("_cyk_g"), max)
            // A write compares the two by their exact keys, which key the float 2^63 as Long max (exactOf).
            assertTrue(max.contains(", 'd' || TO_CHAR(9223372036854775808D)") || max.contains("THEN -1 ELSE 0 END"), max)
        }
        // Nor the float 2^63, which an index holds beside Long max by another key: the statement then reads no index (its hint).
        val float = compiled("MATCH (n:T {k: \$g}) RETURN n", 9223372036854775808.0)
        assertFalse(float.contains("OPT_PARAM"), float)
        assertTrue(compiled("MATCH (n:T {k: \$g}) RETURN n", twoTo60.toDouble()).contains("OPT_PARAM"))
        // Any other integer past 2^53 is the same key as the float of its value, where it has one, and keeps the index's test.
        assertTrue(compiled("MATCH (n:T {k: \$g}) RETURN n", twoTo60).contains("= \$_cyk_g"))
    }

    /** Oracle keys the float 2^63 as Long max is, -1, for `=` alone: Neo4j orders Long max first, though `=` finds the two equal. */
    @Test
    fun oracleKeysTheFloat2To63AsLongMaxForEqualityAlone() {
        val saturated = "= 9223372036854775808 THEN -1 ELSE 0 END"
        for (sql in listOf(
            oracle("MATCH (a:T), (b:T) WHERE a.k = b.k RETURN a"),
            oracle("MATCH (n:T) WITH collect(n.k) AS ks MATCH (m:T) WHERE m.k IN ks RETURN m"),
        )) assertTrue(sql.contains(saturated), sql)
        val ordered = oracle("MATCH (a:T), (b:T) WHERE a.k < b.k RETURN a")
        assertFalse(ordered.contains("THEN -1"), ordered)
    }

    /** A value given that is Long max or the float 2^63 is equal to the other's index key too; any other has its own alone. */
    @Test
    fun oracleFindsLongMaxGivenByEitherKey() {
        val cypher = "MATCH (n:T) WHERE n.k = \$g RETURN n"
        val max = oracle(cypher, mapOf("g" to Long.MAX_VALUE))
        assertTrue(max.contains(", 'd' || TO_CHAR(9223372036854775808D)))"), max)
        val float = oracle(cypher, mapOf("g" to 9223372036854775808.0))
        assertTrue(float.contains(", '9223372036854775807'))"), float)
        for (g in listOf<Any>(twoTo60, twoTo60.toDouble(), Long.MIN_VALUE, -9223372036854775808.0)) {
            val sql = oracle(cypher, mapOf("g" to g))
            assertFalse(sql.contains("TO_CHAR(9223372036854775808D)") || sql.contains("'9223372036854775807'"), sql)
        }
    }
}
