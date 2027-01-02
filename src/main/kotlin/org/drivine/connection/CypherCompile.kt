package org.drivine.connection

import org.drivine.DrivineException
import org.drivine.backend.oracle.OracleStoredFunctions
import org.drivine.backend.sqlite.SqliteSql
import org.drivine.cypher.CompilerException
import org.drivine.cypher.api.Store
import org.drivine.cypher.sql.CompiledCypher
import org.drivine.cypher.sql.FailFunction
import org.drivine.cypher.sql.FragmentVariable
import org.drivine.cypher.sql.OracleCypherCompiler
import org.drivine.cypher.sql.PostgresCypherCompiler
import org.drivine.cypher.sql.SqlCypherCompiler
import org.drivine.cypher.sql.SqlFragment
import org.drivine.cypher.sql.SqliteCypherCompiler
import org.drivine.cypher.store.StoreValues
import org.drivine.cypher.store.ddl.PostgresDdl
import org.drivine.query.JdbcParameterCoercer
import org.drivine.schema.VectorIndexSpec
import java.time.ZoneOffset
import java.time.ZonedDateTime

/**
 * A Cypher statement compiled to a SQL store's statement over a graph's tables, as [JdbcConnection] runs it: the one
 * place drivine4j calls the compiler to compile.
 *
 * It is the boundary between the two. The parameters are written as drivine4j's mapper writes them ([JacksonEncoder]), and
 * the compiler's refusal, a [CompilerException], comes out as the [DrivineException] drivine4j has always thrown for it: the
 * same message, causes and stack trace, so a caller that catches DrivineException catches it as before.
 *
 * With `typed`, a statement is compiled for [org.drivine.query.QueryResult]: its nodes and relationships tagged with their
 * labels and type (see [org.drivine.cypher.sql.ColumnKind]), which [org.drivine.mapper.JdbcTypedValues] reads.
 */
internal object CypherCompile {

    /**
     * [cypher] compiled for Postgres. A refusal as a row reaches it calls the graph's `<graph>_fail`, which fails with the
     * compiler's message alone ([FailFunction], drivine-cypher-spec#400), where the statement has one and [failStored]
     * says the store keeps the function: asked only of such a statement, which is compiled again to cast the message to a
     * number, as before, where it doesn't. `toString()` of a list calls the graph's `<graph>_list_text` where the statement
     * has one and [listTextStored] says the session should (drivine-cypher-spec#566): asked only of such a statement, which
     * is compiled again to write the list's text out where it shouldn't. See PostgresStoredFunctions.
     */
    fun postgres(
        graph: String,
        cypher: String,
        parameters: Map<String, Any?>,
        typed: Boolean = false,
        failStored: () -> Boolean = { false },
        listTextStored: () -> Boolean = { false },
    ): CompiledCypher = refusing(parameters) {
        val values = drained(parameters)
        fun compiled(fail: Boolean, listText: Boolean) = PostgresCypherCompiler(graph, JacksonEncoder, listText)
            .apply { this.failStored = fail }
            .compile(cypher, values, typed)
        val first = compiled(fail = true, listText = true)
        // The list's text first: written out, it may hold a refusal that calls <graph>_fail, so whether the store keeps
        // that is asked of the statement as it will run.
        val listText = !calls(first, PostgresDdl.listTextName(graph)) || listTextStored()
        val compiled = if (listText) first else compiled(fail = true, listText = false)
        val fail = !calls(compiled, FailFunction.name(graph)) || failStored()
        if (fail) compiled else compiled(fail = false, listText = listText)
    }

    /**
     * Whether [compiled] calls the function [function]. Read from its SQL, as the module's `storedFunctions` reads it: the
     * compiler may write a failure into SQL it then sets aside, which its flag still counts.
     */
    private fun calls(compiled: CompiledCypher, function: String): Boolean = "$function(" in compiled.sql

    /**
     * Whether [compiled], which [compiler] compiled for the graph [graph], calls one of the graph's functions of casing, read
     * from its SQL as [calls] reads the function of failure: the compiler's flag is not set back between statements.
     */
    private fun callsCasing(graph: String, compiler: OracleCypherCompiler, compiled: CompiledCypher): Boolean =
        compiler.callsStoredCasing && OracleCypherCompiler.casingNames(graph).all.any { calls(compiled, it) }

    /**
     * Its text values are JSON: see JdbcResultMapper.sqliteRows. [vectorIndexes] are the graph's vector indexes, which
     * `db.index.vector.queryNodes` searches by name, and [vectorTables] the side table of packed embeddings each one's record
     * names, by the index's name, which the search then reads (liberation-data/drivine-cypher-spec#834); an index not named
     * there is searched by each node's JSON.
     */
    fun sqlite(
        graph: String,
        cypher: String,
        parameters: Map<String, Any?>,
        typed: Boolean = false,
        vectorIndexes: List<VectorIndexSpec> = emptyList(),
        vectorTables: Map<String, String> = emptyMap(),
    ): CompiledCypher = refusing {
        SqliteCypherCompiler(graph, JacksonEncoder)
            .apply { this.vectorIndexes = vectorIndexes; this.vectorTables = vectorTables }
            .compile(cypher, drained(parameters), typed).let { it.copy(sql = "${SqliteSql.JSON_ROWS}\n${it.sql}") }
    }

    /**
     * [cypher] compiled for Oracle, calling the functions the graph's store keeps where the statement needs one and the
     * session may call it, and compiled again to call none where it may not: [nullsEqualStored], [eraStored],
     * [temporalArithmeticStored], [failStored] and [casingStored] are asked only of a statement that calls that function. See
     * OracleStoredFunctions. [failStored] is the graph's `<graph>_fail`, which a refusal as a row reaches it calls, so Oracle
     * fails with `ORA-20419` and the compiler's message rather than `ORA-01722` (drivine-cypher-spec#400). [indexedProperties] are the leading
     * property of each labelled index the graph's store has, by label, so a key equality is read through its index: compiled
     * without them, a keyed `MATCH` read every node of the label (#805). See OracleIndexedProperties. [casingStored] is the
     * graph's functions of casing, which `toLower()` and `toUpper()` call: compiled again without them, they write the casing
     * out, the same text, which Oracle may take past `PGA_AGGREGATE_LIMIT` to parse where a statement groups and orders by
     * one (drivine-cypher-spec#919).
     */
    fun oracle(
        graph: String,
        cypher: String,
        parameters: Map<String, Any?>,
        nullsEqualStored: () -> Boolean,
        eraStored: () -> Boolean,
        temporalArithmeticStored: () -> Boolean,
        typed: Boolean = false,
        indexedProperties: Set<Pair<String, String>> = emptySet(),
        failStored: () -> Boolean = { false },
        casingStored: () -> Boolean = { true },
    ): CompiledCypher = refusing(parameters) {
        val values = drained(parameters)
        val compiler = OracleCypherCompiler(graph, nullsEqualStored = true, eraStored = true, indexedProperties = indexedProperties, encoder = JacksonEncoder)
            .apply { this.failStored = true }
        val compiled = compiler.compile(cypher, values, typed)
        // Each is asked of apart: a store an earlier version made may have the one and not the others.
        val nullsEqual = !compiler.callsStoredNullsEqual || nullsEqualStored()
        val era = !compiler.callsStoredEra || eraStored()
        val arithmetic = !compiler.callsStoredTemporalArithmetic || temporalArithmeticStored()
        val casing = !callsCasing(graph, compiler, compiled) || casingStored()
        val failCallable = lazy(failStored)
        fun callsFail(compiler: OracleCypherCompiler, compiled: CompiledCypher) = compiler.callsStoredFail && calls(compiled, FailFunction.name(graph))
        val fail = !callsFail(compiler, compiled) || failCallable.value
        if (nullsEqual && era && arithmetic && fail && casing) return@refusing compiled
        fun again(fail: Boolean) = OracleCypherCompiler(graph, nullsEqual, era, indexedProperties, JacksonEncoder, false, false, false, arithmetic)
            .apply { this.failStored = fail; this.casingStored = casing }
            .let { it to it.compile(cypher, values, typed) }
        val (recompiler, recompiled) = again(fail)
        // Compiled without a function it calls, a statement may refuse a row where it didn't, as a year read inline that the
        // store can't hold: it calls the function of failure only where the session may call it.
        if (!fail || !callsFail(recompiler, recompiled) || failCallable.value) return@refusing recompiled
        again(false).second
    }

    /** The compiler of one Postgres statement's fragments over the graph [graph]: see [FragmentCompiler]. */
    fun postgresFragments(graph: String): FragmentCompiler = refusing { FragmentCompiler(PostgresCypherCompiler(graph, JacksonEncoder)) }

    /** The compiler of one SQLite statement's fragments over the graph [graph]: see [FragmentCompiler]. */
    fun sqliteFragments(graph: String): FragmentCompiler = refusing { FragmentCompiler(SqliteCypherCompiler(graph, JacksonEncoder)) }

    /**
     * The compiler of one Oracle statement's fragments over the graph [graph], which reads an equality of a label's
     * property through the labelled index of each of [indexedProperties]: see [FragmentCompiler]. A fragment is written
     * into the object manager's own SQL, which calls the functions the store keeps as its statements always have: the
     * statement says which ([FragmentCompiler.calls], noted by `OracleSelect.hint`), and is refused, saying why, where the
     * session may not call one ([org.drivine.backend.oracle.OracleStoredFunctions.refusal]). The graph's functions of casing,
     * which `toLower()` and `toUpper()` call, are the exception: [casingStored] is asked of a fragment that calls them, and
     * where the session may not call them, the fragment, and every one after it, is compiled again with the compiler flag
     * `casingStored` false, so it writes the casing out, as a Cypher statement is compiled again ([oracle]), and isn't
     * refused (drivine-cypher-spec#919).
     */
    fun oracleFragments(graph: String, indexedProperties: Set<Pair<String, String>>, casingStored: () -> Boolean = { true }): FragmentCompiler = refusing {
        FragmentCompiler(OracleCypherCompiler(graph, nullsEqualStored = true, eraStored = true, indexedProperties = indexedProperties, encoder = JacksonEncoder), casingStored)
    }

    /**
     * The module's compiler of the fragments of one statement the object manager writes (see
     * `org.drivine.backend.sql.Fragments`): a condition, a value or an order's terms, each compiled as [SqlCypherCompiler]
     * compiles it, and its refusal thrown as drivine4j's, as [refusing] throws a whole statement's.
     */
    class FragmentCompiler internal constructor(
        private val compiler: SqlCypherCompiler,
        /** On Oracle, whether the session may call the graph's functions of casing, asked once, of a fragment that calls them: see [cased]. */
        casingStored: () -> Boolean = { true },
    ) {
        private val casingCallable by lazy(LazyThreadSafetyMode.NONE, casingStored)

        /**
         * The stored functions of the graph that the fragments compiled so far call, by the names
         * [org.drivine.backend.oracle.OracleStoredFunctions.refusal] reads: on Oracle, which compiles a fragment to call those
         * the store keeps, as no fragment can be compiled again without them as a statement is (drivine4j#973), but for the
         * functions of casing, which it compiles again without where the session may not call them ([cased]). Empty
         * elsewhere. Each fragment starts the compiler's own flags afresh, so they are read after each.
         */
        val calls: Set<String> get() = called

        private val called = linkedSetOf<String>()

        /** See [SqlCypherCompiler.condition]. */
        fun condition(cypher: String, variables: Map<String, FragmentVariable>, parameters: Map<String, Any?> = emptyMap()): SqlFragment =
            noted { compiler.condition(cypher, variables, drained(parameters)) }

        /** See [SqlCypherCompiler.value]. */
        fun value(cypher: String, variables: Map<String, FragmentVariable>, parameters: Map<String, Any?> = emptyMap()): SqlFragment =
            noted { compiler.value(cypher, variables, drained(parameters)) }

        /** See [SqlCypherCompiler.order]. */
        fun order(cypher: String, descending: Boolean, variables: Map<String, FragmentVariable>, parameters: Map<String, Any?> = emptyMap()): SqlFragment =
            noted { compiler.order(cypher, descending, variables, drained(parameters)) }

        /** The fragment [compile] gives ([cased]), once the stored functions it calls are kept in [calls]. */
        private fun noted(compile: () -> SqlFragment): SqlFragment {
            val fragment = cased(compile)
            (compiler as? OracleCypherCompiler)?.let { oracle ->
                if (oracle.callsStoredNullsEqual) called += OracleStoredFunctions.NULLS_EQUAL
                if (oracle.callsStoredEra) called += OracleStoredFunctions.ERA
                if (oracle.callsStoredTemporalArithmetic) called += OracleStoredFunctions.TEMPORAL_ARITHMETIC
            }
            return fragment
        }

        /**
         * The fragment [compile] gives: on Oracle, where it calls the graph's functions of casing and the session may not call
         * them, compiled again with `casingStored` false, which writes the casing out, as the module holds a fragment so
         * compiled to its terms before the functions (drivine-cypher-spec#919). The flag stays false for the fragments after it.
         */
        private fun cased(compile: () -> SqlFragment): SqlFragment {
            val fragment = refusing(compile)
            val oracle = compiler as? OracleCypherCompiler ?: return fragment
            if (!oracle.callsStoredCasing || casingCallable) return fragment
            oracle.casingStored = false
            return refusing(compile)
        }
    }

    /**
     * [parameters], with each [Iterator] or [Sequence] in a value turned into the list of its items, at any depth in a list,
     * an array or a map. An iterator gives its items only once, and the compiler asks [JacksonEncoder] for a parameter's tree
     * and then for its text, so the text it binds would be an empty list (drivine4j#722); a sequence that can be consumed
     * only once, as `iterator.asSequence()` makes, throws the second time. A value with neither in it is kept as it is.
     */
    @Suppress("UNCHECKED_CAST")
    fun drained(parameters: Map<String, Any?>): Map<String, Any?> =
        if (holdsIterator(parameters)) drainedValue(parameters) as Map<String, Any?> else parameters

    /** Whether [value] is, or holds at any depth in a list, an array or a map, an [Iterator] or a [Sequence]. */
    private fun holdsIterator(value: Any?): Boolean = when (value) {
        is Iterator<*>, is Sequence<*> -> true
        is Map<*, *> -> value.values.any(::holdsIterator)
        is Collection<*> -> value.any(::holdsIterator)
        is Array<*> -> value.any(::holdsIterator)
        else -> false
    }

    /** [value], with each iterator or sequence in it the list of its items, as [drained]; a value with none in it is itself. */
    private fun drainedValue(value: Any?): Any? = when {
        value is Iterator<*> -> value.asSequence().map(::drainedValue).toList()
        value is Sequence<*> -> value.map(::drainedValue).toList()
        !holdsIterator(value) -> value
        value is Map<*, *> -> value.mapValues { (_, item) -> drainedValue(item) }
        value is Collection<*> -> value.map(::drainedValue)
        value is Array<*> -> value.map(::drainedValue)
        else -> value
    }

    /**
     * [value] as [store]'s layout holds it, written by the module as a compiled statement that writes binds a parameter
     * (`StoreValues.text`), each collection in it a list: what a save's plan and an id a node is found by are bound as
     * (`WritePlan.bindings`, `NodeIds.json`). A value the store holds as no number is refused as a `CREATE` given it is.
     */
    fun storeText(value: Any?, store: Store): String = refusing(value) { StoreValues.text(JdbcParameterCoercer.listed(value), store, JacksonEncoder) }

    /**
     * [compile], with the compiler's refusal thrown as drivine4j's. A refusal's [CompilerException.detail] is null until
     * the spec's refusals have one (drivine-cypher-spec#62), and DrivineException has no place for it yet. The schema
     * grammars' calls of the module's DDL generators, which refuse what a store cannot make the same way, go through it
     * too (see `org.drivine.schema.statementsOf`).
     */
    inline fun <T> refusing(compile: () -> T): T = try {
        compile()
    } catch (refusal: CompilerException) {
        throw DrivineException(refusal.message, refusal.rootCause).also { it.stackTrace = refusal.stackTrace }
    }

    /**
     * [compile], as [refusing] runs it, over [values], the parameters or the value a save writes: where the compiler refuses a
     * time zone by name that a [ZonedDateTime] among them is in, its refusal says too how to store the value, as Postgres and
     * Oracle hold no zone by name yet (liberation-data/drivine-cypher-spec#255).
     */
    inline fun <T> refusing(values: Any?, compile: () -> T): T = try {
        compile()
    } catch (refusal: CompilerException) {
        throw DrivineException(zoneHinted(refusal.message, values), refusal.rootCause).also { it.stackTrace = refusal.stackTrace }
    }

    /** The compiler's refusal of a time zone by name, in its own words. */
    private val ZONE_REFUSED = Regex("""The time zone '([^']+)' is Cypher, and is not compiled to SQL yet\.""")

    /**
     * [message], with how to store the value after it where it refuses the time zone of a [ZonedDateTime] among [values], at any
     * depth of their lists and maps: a value the caller gave in a zone by name, which the store can hold at its offset.
     */
    @PublishedApi
    internal fun zoneHinted(message: String?, values: Any?): String? {
        val zone = message?.let { ZONE_REFUSED.find(it) }?.groupValues?.get(1) ?: return message
        return if (zone in zones(values)) "$message $ZONE_HINT" else message
    }

    /** What a refusal of a [ZonedDateTime]'s zone by name says after the compiler's words: the same text in the three libraries but for the host's types. */
    const val ZONE_HINT = "Postgres and Oracle don't hold a time zone by name yet (liberation-data/drivine-cypher-spec#255). " +
        "Pass an OffsetDateTime, or the value's withZoneSameInstant(ZoneOffset.UTC), to store it at its offset."

    /** The ids of the zones by name of the [ZonedDateTime]s [value] holds, at any depth of its lists and maps. */
    private fun zones(value: Any?): Set<String> = when (value) {
        is ZonedDateTime -> if (value.zone is ZoneOffset) emptySet() else setOf(value.zone.id)
        is Map<*, *> -> value.values.flatMapTo(mutableSetOf(), ::zones)
        is Iterable<*> -> value.flatMapTo(mutableSetOf(), ::zones)
        is Array<*> -> value.flatMapTo(mutableSetOf(), ::zones)
        else -> emptySet()
    }
}
