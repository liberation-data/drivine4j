package org.drivine.cypher.sql

import org.drivine.cypher.CompilerException
import org.drivine.cypher.store.ValueLayout

/**
 * The parameters of a statement as the SQL binds them. A Cypher parameter is a value, so it is bound as
 * the JSON text of its value and read as JSON, and compares as a property it is compared with does.
 * A count (`SKIP`, `LIMIT`) is bound as the number it is. A parameter the statement names and the caller
 * did not bind is refused, as on a graph engine.
 *
 * With [inObject], every parameter is bound at once, as one JSON object at [OBJECT], and [asJson] and
 * [asCount] are given a parameter's name and read it from there: a procedure takes its parameters so.
 */
class Parameters(
    private val given: Map<String, Any?>,
    /**
     * The bound JSON text at a marker, or with [inObject] the parameter of a name, as the store's JSON: given the marker,
     * and the text bound at it, or the name and null.
     */
    private val asJson: (String, String?) -> String,
    /** The bound whole number at a marker, or with [inObject] the parameter of a name, as the store's number. */
    private val asCount: (String) -> String,
    private val inObject: Boolean = false,
    /**
     * The JSON text a value is bound as, with [inObject] the map of all the parameters: the store's, see
     * [SqlCypherCompiler.parameterText] and [SqlCypherCompiler.parametersText].
     */
    private val text: (Any?) -> String,
    /**
     * The value at a path of keys in a parameter that is a map, read straight from the text it is bound as: given the
     * marker and the text as [asJson] is given them, the keys, and the value at them as the caller gave it; null where
     * the store reads the parameter, then each key of it.
     */
    private val asPath: ((String, String?, List<String>, Any?) -> String)? = null,
    /**
     * The bound JSON text at a marker, read as a constant literal the statement writes is ([literal]): as [asJson] reads it,
     * but of the type the literal compiles to where the store has two (Postgres's `json`, which keeps its keys' order).
     */
    private val asLiteral: (String, String?) -> String = asJson,
) {
    private val bound = linkedMapOf<String, Any?>()

    /** The constant literals bound as parameters ([literal]), by their names, and those names by the literals' text. */
    private val literals = linkedMapOf<String, Any?>()
    private val literalNames = mutableMapOf<String, String>()

    /** What the SQL binds. */
    val values: Map<String, Any?>
        get() = if (inObject) mapOf(OBJECT to text(if (literals.isEmpty()) given else given + literals)) else bound

    /** Whether a constant literal is bound ([literal]): a procedure's object then holds it too. */
    val bindsLiterals: Boolean get() = literals.isNotEmpty()

    /**
     * The constant [value] of a list or a map literal the statement writes, bound as a parameter of its own and read as one, so
     * that statements that differ only in such a literal are one SQL text (liberation-data/drivine4j#955). It is named
     * `_cyl_<n>`, which no name a caller gives is: a parameter is bound as `_cy_<name>`, and with [inObject], where it is an
     * entry of the one object by its own name, a caller's name is passed over. The same value is bound once.
     */
    fun literal(value: Any?): String {
        val written = text(value)
        val name = literalNames.getOrPut(written) {
            generateSequence(literals.size) { it + 1 }.map { "_cyl_$it" }.first { it !in given && it !in literals }
        }
        literals[name] = value
        if (inObject) {
            // Written as an entry of the object on its own first, so that a store that reads some entries as it writes them
            // (Oracle's, of doubles, as extended JSON) reads this one so.
            text(mapOf(name to value))
            return asJson(name, null)
        }
        bound[name] = written
        unread += name
        return asLiteral("\$$name", written)
    }

    /** The parameter [name], as JSON. */
    fun json(name: String): String {
        given(name)
        if (inObject) return asJson(name, null)
        val key = "_cy_$name"
        val written = given(name)?.let(text)
        bound[key] = written
        return asJson("\$$key", written)
    }

    /**
     * The value at [keys] in the parameter [name], as JSON, where the store reads it from the text the parameter is
     * bound as (see [asPath]) and the parameter is a map that holds a map at each key but the last; null otherwise.
     */
    fun json(name: String, keys: List<String>): String? {
        val read = asPath ?: return null
        var map = given(name)
        // The keys as the statement reads them, escaped as the bound text holds them; the caller's map has them as written.
        for (key in keys.dropLast(1)) map = (map as? Map<*, *>)?.get(ValueLayout.unescape(key))
        if (map !is Map<*, *>) return null
        val value = map[ValueLayout.unescape(keys.last())]
        if (inObject) return read(name, null, keys, value)
        val key = "_cy_$name"
        val written = text(given(name))
        bound[key] = written
        return read("\$$key", written, keys, value)
    }

    /** The parameter [name], as a whole number. */
    fun count(name: String): String {
        given(name)
        if (inObject) return asCount(name)
        val key = "_cyn_$name"
        bound[key] = given(name)
        return asCount("\$$key")
    }

    /**
     * Marks the parameter [name]'s own marker, `_cy_<name>`, as one the SQL may not read: a comparison by the value's key
     * ([derived]) reads the key in its place (liberation-data/drivine-cypher-spec#287), and `replace` of the empty
     * text given, which its SQL needn't read (drivine4j#416). [valuesOf] binds it only where the SQL
     * holds it, so no statement binds a name its SQL doesn't hold. Its key ([derived]) and its count ([count]) are marked so
     * too, as a value compiled where no row reads it binds them (`CASE WHEN n.k = ${'$'}k THEN n.n END AND false`,
     * drivine-cypher-spec#555).
     */
    fun mayLeaveUnread(name: String) {
        if (!inObject) unread += listOf("_cy_$name", "_cyk_$name", "_cyn_$name")
    }

    private val unread = mutableSetOf<String>()

    /** What the SQL [sql] binds: [values], but a marker [mayLeaveUnread] names only where [sql] holds it. */
    fun valuesOf(sql: String): Map<String, Any?> =
        if (inObject || unread.isEmpty()) values else bound.filterKeys { it !in unread || Regex("\\$" + Regex.escape(it) + "(?![A-Za-z0-9_])").containsMatchIn(sql) }

    /** The value bound to the parameter [name], as the caller gave it. */
    fun value(name: String): Any? = given(name)

    /**
     * The text [text], which the compiler works out of the value of the parameter [name], bound once as itself beside the
     * parameters, and its marker, `_cyk_<name>`: named after the parameter, as `_cy_<name>` is, so the fragments of one
     * statement, which a library gives parameters of names no other uses, bind theirs apart. Null where every parameter is
     * bound as one map ([inObject]), which holds only the caller's, so the SQL works it out of the parameter instead. A key a
     * lookup compares with an index's is bound so (`IndexKey`, liberation-data/drivine-cypher-spec#286).
     */
    fun derived(name: String, text: String): String? {
        given(name)
        if (inObject) return null
        val key = "_cyk_$name"
        bound[key] = text
        return "\$$key"
    }

    /**
     * The pattern [text], which the value of the parameter [name] is written over as for the store's regular expressions
     * (`PatternWriter`), bound beside it at `_cyp_<name>` as [derived] binds a key: null [inObject].
     */
    fun pattern(name: String, text: String): String? {
        mayLeaveUnread(name)
        if (inObject) return null
        val key = "_cyp_$name"
        unread += key
        bound[key] = text
        return "\$$key"
    }

    private fun given(name: String): Any? {
        if (!given.containsKey(name)) throw CompilerException("The statement has a parameter \$$name, and no value is bound to it.")
        return given[name]
    }

    companion object {
        /** The marker every parameter is bound at, as one JSON object, [inObject]. */
        const val OBJECT = "_cy_params"

        /**
         * How many leaves (texts, truth values and numbers) a constant list or map literal holds at least to be bound as a
         * parameter ([literal], [SqlCypherCompiler.bindLiterals]) rather than written into the SQL, where it is the outermost
         * literal (liberation-data/drivine4j#955).
         *
         * Measured over the spec's corpus, binding from 1 leaf changed about 950 statements on each store, from 2 about 560,
         * from 4 128, from 8 20, and from 16 one, a list of 17 texts. In 19 representative statements, binding changed no plan's
         * shape on Postgres or Oracle: only the subquery that built the literal went. What it slowed came only from binding tiny
         * literals: one Oracle statement of a long list of small items holding nulls went from 2.4 s to 29.7 s with hundreds of
         * binds, and one failed with ORA-00979. What it is for is long: a replay's batches are 100 rows, each a map of several
         * leaves, so far past 16, and bound they are one SQL text a batch shape, which Oracle parses once: a 7.9 MB export
         * replayed in one session went from 4,270 hard parses and ORA-04036 after 34 s to 1,615 and a 65.1 s run, its PGA at 135 MB.
         */
        const val BOUND_LITERAL_LEAVES = 16
    }
}

/** SPIKE: `String.format` with `%s` alone, which common Kotlin has no `format` for. */
internal fun String.formatted(vararg args: Any?): String {
    var i = 0
    return Regex("%s").replace(this) { args[i++].toString() }
}
