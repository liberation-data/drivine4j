package org.drivine.connection

import org.drivine.DrivineException
import org.drivine.backend.oracle.OracleStoredFunctions
import org.drivine.cypher.api.Store
import org.drivine.cypher.sql.FragmentVariable
import org.drivine.cypher.store.OracleSql as StoreSql
import org.junit.jupiter.api.Test
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.ZonedDateTime
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * [CypherCompile.oracle] asks whether the store keeps each of its functions only of a statement that calls it, and
 * compiles again, calling none of those it doesn't keep, where it keeps one the statement calls not.
 */
class CypherCompileTest {

    private val graph = "g"
    private val nullsEqual = "${graph}_nulls_equal("
    private val era = "${graph}_era("

    /** Compares a list that may hold a null in a reduce's step, which calls no function of its own: the store's walks it. */
    private val comparing = "MATCH (c:Claim) WITH [c.a, null] AS l RETURN reduce(acc = true, x IN [[1]] | acc AND x = l) AS same"

    /** A moment's arithmetic, which the store's era functions read and write. */
    /** Before 1600, so it is renumbered through the era functions: one from 1600 on is read as it is (drivine-cypher-spec#870). */
    private val moments = "RETURN datetime.truncate('second', datetime('1517-10-11T12:31:14+01:00'), {hour: 3}).hour AS h"

    /** [cypher] compiled with each function kept as [kept] says, and which of them was asked of. */
    private fun compiled(cypher: String, parameters: Map<String, Any?>, kept: Boolean): Pair<String, List<String>> {
        val asked = mutableListOf<String>()
        val sql = CypherCompile.oracle(
            graph, cypher, parameters,
            nullsEqualStored = { asked += "nullsEqual"; kept },
            eraStored = { asked += "era"; kept },
            temporalArithmeticStored = { asked += "arithmetic"; kept },
        ).sql
        return sql to asked
    }

    @Test
    fun `a statement that calls neither function asks of neither`() {
        val (sql, asked) = compiled("MATCH (n:Person) RETURN n.name", emptyMap(), kept = false)
        assertEquals(emptyList(), asked)
        assertFalse(nullsEqual in sql || era in sql, sql)
    }

    @Test
    fun `a statement that compares lists asks of the nulls-equal function alone, and calls it only where it is kept`() {
        val (kept, keptAsked) = compiled(comparing, emptyMap(), kept = true)
        assertEquals(listOf("nullsEqual"), keptAsked)
        assertTrue(nullsEqual in kept, kept)
        val (missing, missingAsked) = compiled(comparing, emptyMap(), kept = false)
        assertEquals(listOf("nullsEqual"), missingAsked)
        assertFalse(nullsEqual in missing, missing)
    }

    @Test
    fun `a statement of moments asks of the era functions alone, and calls them only where they are kept`() {
        val (kept, keptAsked) = compiled(moments, emptyMap(), kept = true)
        assertEquals(listOf("era"), keptAsked)
        assertTrue(era in kept, kept)
        val (missing, missingAsked) = compiled(moments, emptyMap(), kept = false)
        assertEquals(listOf("era"), missingAsked)
        assertFalse(era in missing, missing)
    }

    @Test
    fun `arithmetic of values read from the store asks of the temporal arithmetic function alone, and calls it only where it is kept`() {
        // drivine4j#418: a store without it, as one an earlier version made, has the statement fail by name as it runs.
        val cypher = "MATCH (n:Claim) RETURN n.at + n.d AS later"
        val function = "${graph}_temporal_arith("
        val asked = mutableListOf<String>()
        val kept = CypherCompile.oracle(graph, cypher, emptyMap(), { asked += "nullsEqual"; true }, { asked += "era"; true }, { asked += "arithmetic"; true }).sql
        assertEquals(listOf("arithmetic"), asked)
        assertTrue(function in kept, kept)
        val missing = CypherCompile.oracle(graph, cypher, emptyMap(), { true }, { true }, { false }).sql
        assertFalse(function in missing, missing)
        assertTrue("compiled to SQL yet (drivine4j#418)" in missing, missing)
        // A statement that does no such arithmetic doesn't ask of it.
        asked.clear()
        CypherCompile.oracle(graph, "MATCH (n:Claim) RETURN n.a + 1 AS b, duration('P1D') * 2 AS d", emptyMap(), { true }, { true }, { asked += "arithmetic"; true })
        assertEquals(listOf("arithmetic"), asked, "n.a + 1 may be a tag's, so the statement calls the function")
        asked.clear()
        CypherCompile.oracle(graph, "MATCH (n:Claim) RETURN size(n.l) + 1 AS b", emptyMap(), { true }, { true }, { asked += "arithmetic"; true })
        assertEquals(emptyList(), asked)
    }

    @Test
    fun `a refusal as a row reaches it asks of the graph's function of failure alone, and calls it only where it is kept (drivine-cypher-spec#400)`() {
        // #706's: the key of a list, refused only as the row reaches it.
        val cypher = "MATCH (n:T) RETURN keys(collect(n.vn)[0]) AS k"
        val function = "${graph}_fail("
        val asked = mutableListOf<String>()
        val kept = CypherCompile.oracle(graph, cypher, emptyMap(), { true }, { true }, { true }, failStored = { asked += "fail"; true }).sql
        assertEquals(listOf("fail"), asked)
        assertTrue(function in kept, kept)
        assertFalse("TO_NUMBER('" in kept, kept)
        val missing = CypherCompile.oracle(graph, cypher, emptyMap(), { true }, { true }, { true }, failStored = { false }).sql
        assertFalse(function in missing, missing)
        assertTrue("TO_NUMBER('" in missing, missing)
        // On Postgres alike: the function where it is kept, the cast where it is not.
        asked.clear()
        val postgres = CypherCompile.postgres(graph, cypher, emptyMap(), failStored = { asked += "fail"; true }).sql
        assertEquals(listOf("fail"), asked)
        assertTrue(function in postgres, postgres)
        val postgresMissing = CypherCompile.postgres(graph, cypher, emptyMap(), failStored = { false }).sql
        assertFalse(function in postgresMissing, postgresMissing)
        assertTrue("AS integer)" in postgresMissing, postgresMissing)
        // A statement with no such refusal doesn't ask, on either store.
        asked.clear()
        CypherCompile.oracle(graph, "MATCH (n:T) RETURN n.vn AS v", emptyMap(), { true }, { true }, { true }, failStored = { asked += "fail"; true })
        CypherCompile.postgres(graph, "MATCH (n:T) RETURN n.vn AS v", emptyMap(), failStored = { asked += "fail"; true })
        assertEquals(emptyList(), asked)
    }

    @Test
    fun `on Postgres toString() of a list calls the graph's function of a list's text where the session should, asked only of such a statement`() {
        val cypher = "MATCH (n:T) RETURN toString(n.v) AS t"
        val function = "${graph}_list_text("
        val asked = mutableListOf<String>()
        val stored = CypherCompile.postgres(graph, cypher, emptyMap(), listTextStored = { asked += "listText"; true }).sql
        assertEquals(listOf("listText"), asked)
        assertTrue(function in stored, stored)
        val written = CypherCompile.postgres(graph, cypher, emptyMap(), listTextStored = { false }).sql
        assertFalse(function in written, written)
        // A statement that writes no list's text doesn't ask.
        asked.clear()
        CypherCompile.postgres(graph, "MATCH (n:T) RETURN n.v AS v", emptyMap(), listTextStored = { asked += "listText"; true })
        assertEquals(emptyList(), asked)
        // Each function asked of alone where a statement calls both, and each kept or left as its answer says.
        val both = "MATCH (n:T) WITH collect(n.vn) AS vs, collect(n.v) AS v RETURN [toString(v[0]), keys(vs[0])] AS k"
        val fail = "${graph}_fail("
        val compiled = { failStored: Boolean, listTextStored: Boolean ->
            CypherCompile.postgres(graph, both, emptyMap(), failStored = { failStored }, listTextStored = { listTextStored }).sql
        }
        compiled(true, true).let { assertTrue(fail in it && function in it, it) }
        compiled(true, false).let { assertTrue(fail in it && function !in it, it) }
        compiled(false, true).let { assertTrue(fail !in it && function in it, it) }
        compiled(false, false).let { assertTrue(fail !in it && function !in it, it) }
        // A list's text written out holds a refusal that calls <graph>_fail, which the statement that calls <graph>_list_text
        // doesn't: whether the store keeps it is asked of the statement written out, and it is left out where it isn't kept.
        asked.clear()
        val outWritten = CypherCompile.postgres(graph, cypher, emptyMap(), failStored = { asked += "fail"; false }, listTextStored = { asked += "listText"; false }).sql
        assertEquals(listOf("listText", "fail"), asked)
        assertFalse(fail in outWritten || function in outWritten, outWritten)
    }

    @Test
    fun `a statement compiled again without a function, that then refuses a row, asks of the function of failure then`() {
        // Without the function of temporal arithmetic, a date's arithmetic in a write is refused by name as the row reaches it,
        // a refusal a session without the function of failure may not call. (Compiled with it, the statement refuses a year
        // the store doesn't hold as the row reaches it too, so both call it where it is stored.)
        val cypher = "CREATE (n:CyTemporal {day: date('-0044-03-15') + duration('P1D')}) RETURN toString(n.day)"
        val function = "${graph}_fail("
        val withArithmetic = CypherCompile.oracle(graph, cypher, emptyMap(), { true }, { true }, { true }, failStored = { true }).sql
        assertTrue(function in withArithmetic, withArithmetic)
        val asked = mutableListOf<String>()
        val missing = CypherCompile.oracle(graph, cypher, emptyMap(), { true }, { true }, { false }, failStored = { asked += "fail"; false }).sql
        assertEquals(listOf("fail"), asked)
        assertFalse(function in missing, missing)
        val kept = CypherCompile.oracle(graph, cypher, emptyMap(), { true }, { true }, { false }, failStored = { true }).sql
        assertTrue(function in kept, kept)
    }

    @Test
    fun `a fragment compiler keeps the stored functions each fragment calls, the compiler's own flags read after each (#973)`() {
        val fragments = CypherCompile.oracleFragments(graph, emptySet())
        val n = mapOf("n" to FragmentVariable.Node("n_", listOf("Claim")))
        fragments.condition("n.text = ${'$'}t", n, mapOf("t" to "x"))
        assertEquals(emptySet(), fragments.calls)
        fragments.condition("n.meta = ${'$'}m", n, mapOf("m" to mapOf("a" to null)))
        assertEquals(setOf(OracleStoredFunctions.NULLS_EQUAL), fragments.calls)
        // A fragment that calls none after it, which starts the flags afresh, keeps what the one before called.
        fragments.condition("n.text = ${'$'}t", n, mapOf("t" to "x"))
        assertEquals(setOf(OracleStoredFunctions.NULLS_EQUAL), fragments.calls)
        fragments.value("n.at + n.d", n)
        assertTrue(OracleStoredFunctions.TEMPORAL_ARITHMETIC in fragments.calls, fragments.calls.toString())
        // A moment plus a duration given renumbers the year through the era functions.
        val era = CypherCompile.oracleFragments(graph, emptySet())
        era.value("n.at + ${'$'}d", n, mapOf("d" to java.time.Duration.ofDays(1)))
        assertEquals(setOf(OracleStoredFunctions.ERA), era.calls)
        // toLower() of a value calls the graph's functions of casing (drivine-cypher-spec#919), noted as none: a fragment that
        // calls them is compiled again to write the casing out where the session may not, not refused.
        val cased = CypherCompile.oracleFragments(graph, emptySet())
        cased.condition("n.text = toLower(${'$'}t)", n, mapOf("t" to "X"))
        assertEquals(emptySet(), cased.calls)
    }

    @Test
    fun `a fragment that calls the functions of casing asks of them once, and where the session may not call them is compiled as casingStored false writes it`() {
        // drivine-cypher-spec#919: the module holds a fragment compiled so to its terms before the functions.
        val n = mapOf("n" to FragmentVariable.Node("n_", listOf("Claim")))
        val names = org.drivine.cypher.sql.OracleCypherCompiler.casingNames(graph).all
        fun module(casingStored: Boolean) = org.drivine.cypher.sql.OracleCypherCompiler(graph, nullsEqualStored = true, eraStored = true, indexedProperties = emptySet(), encoder = JacksonEncoder)
            .apply { this.casingStored = casingStored }
        val fragments = listOf<Triple<String, String, Map<String, Any?>>>(
            Triple("condition", "n.text = toLower(${'$'}t)", mapOf("t" to "X")),
            Triple("condition", "toUpper(n.text) CONTAINS ${'$'}t", mapOf("t" to "X")),
            Triple("value", "toLower(n.text)", emptyMap()),
            Triple("order", "toUpper(n.text)", emptyMap()),
        )
        fun compile(compiler: CypherCompile.FragmentCompiler, kind: String, cypher: String, parameters: Map<String, Any?>) = when (kind) {
            "condition" -> compiler.condition(cypher, n, parameters)
            "value" -> compiler.value(cypher, n, parameters)
            else -> compiler.order(cypher, false, n, parameters)
        }
        fun compile(compiler: org.drivine.cypher.sql.OracleCypherCompiler, kind: String, cypher: String, parameters: Map<String, Any?>) = when (kind) {
            "condition" -> compiler.condition(cypher, n, parameters)
            "value" -> compiler.value(cypher, n, parameters)
            else -> compiler.order(cypher, false, n, parameters)
        }
        var asked = 0
        val missing = CypherCompile.oracleFragments(graph, emptySet()) { asked++; false }
        val kept = CypherCompile.oracleFragments(graph, emptySet()) { true }
        for ((kind, cypher, parameters) in fragments) {
            val inline = compile(missing, kind, cypher, parameters)
            assertEquals(compile(module(false), kind, cypher, parameters).terms, inline.terms, cypher)
            assertTrue(inline.terms.none { term -> names.any { "$it(" in term } }, inline.terms.toString())
            val stored = compile(kept, kind, cypher, parameters)
            assertEquals(compile(module(true), kind, cypher, parameters).terms, stored.terms, cypher)
            assertTrue(stored.terms.any { term -> names.any { "$it(" in term } }, stored.terms.toString())
        }
        assertEquals(1, asked, "asked once, of the first fragment that calls them")
        assertEquals(emptySet(), missing.calls)
        // A fragment that calls none doesn't ask.
        CypherCompile.oracleFragments(graph, emptySet()) { kotlin.test.fail("asked of a fragment that calls no function of casing") }
            .condition("n.text = ${'$'}t", n, mapOf("t" to "x"))
    }

    @Test
    fun `toLower() and toUpper() ask of the functions of casing alone, call them where they are kept, and write the casing out where not`() {
        // drivine-cypher-spec#919: grouped and ordered by toUpper(), written out, Oracle took the statement past its PGA to parse.
        val cypher = "MATCH (p:Person) RETURN toUpper(p.name) AS k, toLower(p.name) AS l, count(*) AS c ORDER BY k"
        val names = org.drivine.cypher.sql.OracleCypherCompiler.casingNames(graph).all
        val asked = mutableListOf<String>()
        val kept = CypherCompile.oracle(graph, cypher, emptyMap(), { true }, { true }, { true }, casingStored = { asked += "casing"; true }).sql
        assertEquals(listOf("casing"), asked)
        assertTrue(names.all { "$it(" in kept }, kept)
        assertFalse("UPPER(" in kept.replace("${graph}_upper", ""), kept)
        val missing = CypherCompile.oracle(graph, cypher, emptyMap(), { true }, { true }, { true }, casingStored = { false }).sql
        assertTrue(names.none { "$it(" in missing }, missing)
        assertTrue("UPPER(" in missing && "LOWER(" in missing, missing)
        // The same SQL the module writes with casingStored false.
        val written = org.drivine.cypher.sql.OracleCypherCompiler(graph, nullsEqualStored = true, eraStored = true, indexedProperties = emptySet(), encoder = JacksonEncoder).apply { casingStored = false }
        assertEquals(written.compile(cypher, emptyMap()).sql, missing)
        // A statement with neither doesn't ask.
        asked.clear()
        CypherCompile.oracle(graph, "MATCH (p:Person) RETURN p.name AS n", emptyMap(), { true }, { true }, { true }, casingStored = { asked += "casing"; true })
        assertEquals(emptyList(), asked)
    }

    @Test
    fun `each function is asked of apart, so a store with one and not the other keeps calling the one`() {
        val cypher = "MATCH (c:Claim) WITH [c.a, null] AS l RETURN reduce(acc = true, x IN [[1]] | acc AND x = l) AS same, " +
            "datetime.truncate('second', datetime('1517-10-11T12:31:14+01:00'), {hour: 3}).hour AS h"
        val asked = mutableListOf<String>()
        // The era functions kept, nulls-equal not.
        val sql = CypherCompile.oracle(graph, cypher, emptyMap(), { asked += "nullsEqual"; false }, { asked += "era"; true }, { true }).sql
        assertEquals(listOf("nullsEqual", "era"), asked)
        assertFalse(nullsEqual in sql, sql)
        assertTrue(era in sql, sql)
        // And the other way about.
        val other = CypherCompile.oracle(graph, cypher, emptyMap(), { true }, { false }, { true }).sql
        assertTrue(nullsEqual in other, other)
        assertFalse(era in other, other)
    }

    @Test
    fun `a statement compiled again, for a store without a function it calls, is still read through the graph's indexes`() {
        // A keyed MATCH that compares lists: compiled again for a store with no nulls-equal function (#805).
        val cypher = "MATCH (c:Claim {id: \$id}) WITH [c.a, null] AS l RETURN reduce(acc = true, x IN [[1]] | acc AND x = l) AS same"
        val throughIndex = StoreSql.labelledIndex("n1", "Claim", "id")
        for (kept in listOf(true, false)) {
            val sql = CypherCompile.oracle(graph, cypher, mapOf("id" to "a"), { kept }, { kept }, { kept }, indexedProperties = setOf("Claim" to "id")).sql
            assertTrue(throughIndex.all { it in sql }, sql)
            assertEquals(kept, nullsEqual in sql, sql)
        }
        val unindexed = CypherCompile.oracle(graph, cypher, mapOf("id" to "a"), { true }, { true }, { true }).sql
        assertFalse(throughIndex.any { it in unindexed }, unindexed)
    }

    @Test
    fun `a compiled statement given NaN or an infinity binds no double of its own, so its values never reach the driver's NUMBER bind (#906)`() {
        val given = mapOf("n" to Double.NaN, "i" to Double.POSITIVE_INFINITY, "f" to Float.NEGATIVE_INFINITY, "l" to listOf(Double.NaN))
        val compiled = CypherCompile.oracle(graph, "RETURN \$n AS n, \$i AS i, \$f AS f, \$l AS l", given, { true }, { true }, { true })
        assertTrue(compiled.nonFinite)
        assertFalse(compiled.parameters.values.any { it is Double || it is Float }, "${compiled.parameters}")
    }

    @Test
    fun `a ZonedDateTime in a zone by name is refused on Postgres and Oracle, saying how to store it, and kept on SQLite`() {
        // Postgres and Oracle hold no zone by name yet (liberation-data/drivine-cypher-spec#255): the compiler's refusal, then
        // drivine4j's words for a ZonedDateTime, which Drivine for TypeScript and drivine-python give with their own types.
        val paris = ZonedDateTime.of(2024, 1, 1, 10, 0, 0, 0, ZoneId.of("Europe/Paris"))
        val refused = "The time zone 'Europe/Paris' is Cypher, and is not compiled to SQL yet. Postgres and Oracle don't hold a time zone " +
            "by name yet (liberation-data/drivine-cypher-spec#255). Pass an OffsetDateTime, or the value's withZoneSameInstant(ZoneOffset.UTC), " +
            "to store it at its offset."
        val parameters = mapOf("t" to listOf(mapOf("at" to paris)))
        assertEquals(refused, assertFailsWith<DrivineException> { CypherCompile.postgres("g", "CREATE (:E {at: \$t[0].at})", parameters) }.message)
        assertEquals(refused, assertFailsWith<DrivineException> {
            CypherCompile.oracle("g", "CREATE (:E {at: \$t[0].at})", parameters, { true }, { true }, { true })
        }.message)
        // As a save writes it.
        assertEquals(refused, assertFailsWith<DrivineException> { CypherCompile.storeText(mapOf("at" to paris), Store.POSTGRES) }.message)
        // The zone by name UTC is a zone by name, refused alike; the offset UTC, and a value at the same instant at its offset, are held.
        val utc = paris.withZoneSameInstant(ZoneId.of("UTC"))
        assertContains(assertFailsWith<DrivineException> { CypherCompile.storeText(utc, Store.POSTGRES) }.message!!, "The time zone 'UTC' is Cypher")
        CypherCompile.storeText(paris.withZoneSameInstant(ZoneOffset.UTC), Store.POSTGRES)
        CypherCompile.storeText(paris.toOffsetDateTime(), Store.ORACLE)
        // A zone by name the statement writes itself comes from no ZonedDateTime: the compiler's words alone.
        assertEquals(
            "The time zone 'Europe/Paris' is Cypher, and is not compiled to SQL yet.",
            assertFailsWith<DrivineException> { CypherCompile.postgres("g", "RETURN datetime({year: 2024, timezone: 'Europe/Paris'})", emptyMap()) }.message,
        )
        // SQLite keeps the zone.
        CypherCompile.sqlite("g", "CREATE (:E {at: \$t})", mapOf("t" to paris))
    }
}
