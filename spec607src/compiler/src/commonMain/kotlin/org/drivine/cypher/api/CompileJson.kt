package org.drivine.cypher.api

import com.ionspin.kotlin.bignum.integer.BigInteger
import org.drivine.cypher.json.ArrayNode
import org.drivine.cypher.json.BigIntegerNode
import org.drivine.cypher.json.CypherJson
import org.drivine.cypher.json.DecimalNode
import org.drivine.cypher.json.MAX_DEPTH
import org.drivine.cypher.json.JsonNode
import org.drivine.cypher.json.LongNode
import org.drivine.cypher.json.ObjectNode
import org.drivine.cypher.json.TemporalValue
import org.drivine.cypher.json.jvmDoubleText
import org.drivine.cypher.json.parseDouble
import org.drivine.cypher.sql.Temporal
import org.drivine.schema.SimilarityFunction
import org.drivine.schema.VectorIndexSpec
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

/**
 * The compiler for a host that has no Kotlin types: a request as JSON text, and back the answer as JSON text. The wasmJs
 * build exports this as `compile`, and the native shared library as `drivine_compile`.
 *
 * The request:
 *
 * ```json
 * {"store": "postgres", "graph": {"name": "g"}, "cypher": "MATCH (p:Person {name: $name}) RETURN p", "parameters": {"name": "Ada"}}
 * ```
 *
 * `store` is `postgres`, `oracle` or `sqlite`. `graph` is [GraphOptions]: `name`, and on Oracle `nullsEqualStored`,
 * `eraStored` (true where left out), `temporalArithmeticStored` (true where left out), `indexedProperties` (`[["Person", "name"], …]`), `oracleRowsAsText`,
 * `oracleReencodeJson` and `oracleReadsAsText` (false where left out), and on every store `bindLiterals` (true where left out).
 * `parameters` may be left out. With `"typed": true` (false where left out),
 * the rows' nodes and relationships are tagged with their labels and type: see [org.drivine.cypher.sql.ColumnKind].
 *
 * The answer is [Compiled] (`sql`, `parameters`, `setup`, `warnings`, `nonFinite`, and on Oracle `storedFunctions`:
 * `{"nullsEqual": …, "era": …, "temporalArithmetic": …}`, and with `typed` `columns`: `[{"name": "p", "kind": "node"}, …]`), `{"refusal": "<message>"}` where the compiler refuses the statement, or
 * `{"error": "<message>"}` where the request is no request.
 *
 * A request with `search` or `searchIndex` in place of `cypher` is a full-text search, answered by [FullTextSearch]: see
 * [SearchJson]. One with `vector` is a vector search, answered by [VectorSearch]: see [VectorJson]. One with `read`,
 * `temporalKey`, `layout`, `expand`, `write` or `rewrite` asks the store layout's questions: a column's value read, a temporal value's sort key, a
 * graph's layout judged, a statement of `store.yaml` with its generated functions written out, a value as the layout holds it, a
 * layout-1 row as layout 2 holds it; see [LayoutJson]. One with `fragment` asks for a part of a statement a library writes itself, a
 * condition, a value or an order's terms: see [FragmentJson]. One with `storeStatements` asks for a store's DDL and the statements of
 * its stamps and schema marker: see [StoreJson]. One with `schemaPlan` asks the schema planner for a round of statements to
 * run, or a host's runtime catalogs: see [SchemaPlanJson]. One with `idSql` asks for the SQL that finds a node by its id as the
 * store's index is made over it: see [IdSqlJson]. One with `bulkStatements` asks for the statements of a bulk import into a
 * graph: see [BulkJson]. A request that gives more than one kind is an error.
 *
 * Values, in the parameters given and those bound, are plain JSON, tagged only where JSON, or a host's reading of it, loses
 * what the SQL depends on:
 * - a JSON integer is a whole number, a Long (or past a Long, a big integer); a JSON number with a fraction or an exponent is
 *   a float, a Double;
 * - `{"$float": "2.0" | 2 | "NaN" | "Infinity" | "-Infinity"}` is the float, for a host that can't write a whole float as
 *   one (JavaScript), and for NaN and the infinities, which JSON has no number for;
 * - `{"$temporal": "DATE" | "LOCAL_TIME" | "TIME" | "LOCAL_DATE_TIME" | "DATE_TIME" | "DURATION", "text": "<ISO 8601>"}`
 *   is a temporal value of that kind;
 * - `{"$bytes": "<base64>"}` is a byte array, bound as the list of its signed values, `[1, 2, -1]`, as the store layout holds it;
 * - `{"$map": {...}}` is the map it holds, its keys taken as they are: how a map with a key that starts with `$` is written;
 * - any other map is the map it is.
 *
 * A bound value is written likewise, except that every float is tagged, whole or not: `{"$float": "2.0"}`,
 * `{"$float": "2.5"}`, `{"$float": "NaN"}`, its text as Java writes it. JavaScript's `JSON.parse` reads `2.0` as the
 * integer 2, and Postgres types a parameter by it. A host that writes a request does likewise for a float its JSON writer
 * can't write with a fraction (JavaScript's `JSON.stringify(2.0)` is `2`): an untagged JSON number with a fraction or an
 * exponent is read as a float, and one without as a whole number. A decimal a Kotlin host binds is `{"$decimal": "2.5"}`,
 * so an untagged number in the answer is always whole.
 *
 * A request nests its arrays and objects at most [org.drivine.cypher.json.MAX_DEPTH] deep; a deeper one is an error.
 */
object CompileJson {

    /**
     * The process's compiler settings, `{"settings": {"parserCacheStates": 20000}}`, each one given set, and all of them
     * answered as they are then, with the parser's caches' renewals and the states they hold:
     * `{"settings": {"parserCacheStates": 20000, "parserCacheRenewals": 3, "parserCacheHeld": 4211}}`. `{"settings": {}}`
     * asks them and sets none. See [CypherCompiler.parserCacheStates].
     */
    private fun settings(given: JsonNode?): String {
        if (given !is ObjectNode) return error("A request's settings are a JSON object.")
        val unknown = given.properties().map { it.key }.filter { it != "parserCacheStates" }
        if (unknown.isNotEmpty()) return error("A request's settings give no ${unknown.joinToString()}: parserCacheStates is the one setting.")
        given["parserCacheStates"]?.let { states ->
            val value = (states as? LongNode)?.value?.takeIf { it in 1..Int.MAX_VALUE }?.toInt()
            if (value == null) return error("A request's settings give parserCacheStates as a whole number, 1 or more.")
            CypherCompiler.parserCacheStates = value
        }
        return "{\"settings\":{\"parserCacheStates\":${CypherCompiler.parserCacheStates}," +
            "\"parserCacheRenewals\":${CypherCompiler.parserCacheRenewals},\"parserCacheHeld\":${CypherCompiler.parserCacheHeld}}}"
    }

    fun compile(request: String): String {
        val tree = try {
            CypherJson.readTree(request) as? ObjectNode ?: throw IllegalArgumentException("A request is a JSON object.")
        } catch (e: Exception) {
            return error(e.message ?: e.toString())
        }
        // A full-text search, asked of the same entry: a request with "search" or "searchIndex" in place of "cypher", and a
        // vector search, with "vector". A request asks one thing: one that gives two would have the other read past as though
        // it were not there.
        val kinds = listOf("cypher", "search", "searchIndex", "vector", "settings", "fragment") + LayoutJson.KINDS + StoreJson.KIND + SchemaPlanJson.KIND + IdSqlJson.KIND + MigrateJson.KIND + BulkJson.KIND
        if (kinds.count { tree.has(it) } > 1) {
            return error("A request gives one of ${kinds.dropLast(1).joinToString()} and ${kinds.last()}.")
        }
        if (tree.has("search") || tree.has("searchIndex")) return SearchJson.answer(tree)
        if (tree.has("vector")) return VectorJson.answer(tree)
        // The store layout's questions, asked of the same entry: see LayoutJson.
        if (LayoutJson.KINDS.any { tree.has(it) }) return LayoutJson.answer(tree)
        // A store's own statements, its DDL, stamp and marker: see StoreJson.
        if (tree.has(StoreJson.KIND)) return StoreJson.answer(tree)
        // The schema planner, a round at a time: see SchemaPlanJson.
        if (tree.has(SchemaPlanJson.KIND)) return SchemaPlanJson.answer(tree)
        // A lookup of a node by its id, as the store's index is made over it: see IdSqlJson.
        if (tree.has(IdSqlJson.KIND)) return IdSqlJson.answer(tree)
        // A store's layout migrated, a round at a time: see MigrateJson.
        if (tree.has(MigrateJson.KIND)) return MigrateJson.answer(tree)
        // The statements of a bulk import: see BulkJson.
        if (tree.has(BulkJson.KIND)) return BulkJson.answer(tree)
        if (tree.has("settings")) return settings(tree["settings"])
        if (tree.has("fragment")) return FragmentJson.answer(tree)
        val call = try {
            read(tree)
        } catch (e: Exception) {
            return error(e.message ?: e.toString())
        }
        // A value bound is one given, or text, so it nests no deeper than the request: writing it can't be refused.
        return when (val result = CypherCompiler.compile(call.store, call.graph, call.cypher, call.parameters, call.typed)) {
            is Refusal -> refusal(result.message)
            is Compiled -> StringBuilder().apply {
                append("{\"sql\":"); TypedJson.write(result.sql, this)
                append(",\"parameters\":"); TypedJson.write(result.parameters, this, 2)
                append(",\"setup\":"); TypedJson.write(result.setup, this)
                append(",\"warnings\":"); TypedJson.write(result.warnings, this)
                append(",\"nonFinite\":").append(result.nonFinite)
                result.storedFunctions?.let { append(",\"storedFunctions\":{\"nullsEqual\":").append(it.nullsEqual).append(",\"era\":").append(it.era).append(",\"temporalArithmetic\":").append(it.temporalArithmetic).append('}') }
                // Only where asked, so an answer to a request without it is byte for byte as before.
                if (call.typed) {
                    append(",\"columns\":[")
                    result.columns.forEachIndexed { i, column ->
                        if (i > 0) append(',')
                        append("{\"name\":"); TypedJson.write(column.name, this)
                        append(",\"kind\":"); TypedJson.write(column.kind.id, this)
                        append('}')
                    }
                    append(']')
                }
                append('}')
            }.toString()
        }
    }

    private class Call(val store: Store, val graph: GraphOptions, val cypher: String, val parameters: Map<String, Any?>, val typed: Boolean)

    private fun read(tree: ObjectNode): Call {
        val store = store(tree)
        val options = graph(tree)
        val cypher = tree["cypher"]?.textValue() ?: throw IllegalArgumentException("A request gives its statement as cypher.")
        val parameters = parameters(tree)
        val typedGiven = tree["typed"]?.takeUnless { it.isNull }
        require(typedGiven == null || typedGiven.isBoolean) { "A request gives typed as true or false." }
        return Call(store, options, cypher, parameters, typedGiven?.booleanValue() ?: false)
    }

    /** The store a request names. */
    internal fun store(tree: ObjectNode): Store {
        val storeId = tree["store"]?.textValue() ?: throw IllegalArgumentException("A request names its store: postgres, oracle or sqlite.")
        return Store.of(storeId) ?: throw IllegalArgumentException("No store $storeId: postgres, oracle or sqlite.")
    }

    /** The graph a request gives, as [GraphOptions]. */
    internal fun graph(tree: ObjectNode): GraphOptions {
        val graph = tree["graph"] as? ObjectNode ?: throw IllegalArgumentException("A request gives its graph: {\"name\": …}.")
        val name = graph["name"]?.textValue() ?: throw IllegalArgumentException("A request's graph has a name.")
        val indexedGiven = graph["indexedProperties"]?.takeUnless { it.isNull }
        require(indexedGiven == null || indexedGiven is ArrayNode) { "A request's indexedProperties are [[label, property] or [label, property, kind], …]." }
        // Each [label, property], or [label, property, kind] with the kind of the index, "range" or "unique" (#306): a property
        // with both is given twice, once with each.
        val entries = (indexedGiven as ArrayNode?)?.map { entry ->
            val sized = entry.isArray && (entry.size() == 2 || entry.size() == 3)
            val label = if (sized) entry[0]?.textValue() else null
            val property = if (sized) entry[1]?.textValue() else null
            require(label != null && property != null) { "An indexed property is [label, property] or [label, property, kind]." }
            val kind = if (entry.size() == 3) {
                val word = entry[2]?.textValue()
                requireNotNull(word?.let(IndexKind::of)) { "An indexed property's kind is \"range\" or \"unique\", not ${CypherJson.writeValueAsString(entry[2])}." }
            } else {
                null
            }
            Triple(label, property, kind)
        }.orEmpty()
        val indexed = entries.map { (label, property) -> label to property }.toSet()
        val indexKinds = entries.mapNotNull { (label, property, kind) -> kind?.let { Triple(label, property, it) } }.toSet()
        val vectorGiven = graph["vectorIndexes"]?.takeUnless { it.isNull }
        require(vectorGiven == null || vectorGiven is ArrayNode) {
            "A request's vectorIndexes are [{name, label, property, dimensions, similarity}, …]."
        }
        val vectorIndexes = (vectorGiven as ArrayNode?)?.map(::vectorIndex).orEmpty()
        return GraphOptions(
            name = name,
            nullsEqualStored = flag(graph, "nullsEqualStored"),
            eraStored = flag(graph, "eraStored"),
            indexedProperties = indexed,
            oracleRowsAsText = flag(graph, "oracleRowsAsText", default = false),
            oracleReencodeJson = flag(graph, "oracleReencodeJson", default = false),
            oracleReadsAsText = flag(graph, "oracleReadsAsText", default = false),
            vectorIndexes = vectorIndexes,
            temporalArithmeticStored = flag(graph, "temporalArithmeticStored"),
            indexKinds = indexKinds,
            bindLiterals = flag(graph, "bindLiterals"),
        )
    }

    /** The parameters a request gives, as the compiler takes them: none where it gives none. */
    internal fun parameters(tree: ObjectNode): Map<String, Any?> = when (val given = tree["parameters"]) {
        null -> emptyMap()
        is ObjectNode -> given.properties().associate { (key, value) -> key to TypedJson.value(value, 3) }
        else -> if (given.isNull) emptyMap() else throw IllegalArgumentException("A request's parameters are a JSON object.")
    }

    /**
     * A vector index of a request's `graph.vectorIndexes`: `{name, label, property, dimensions, similarity}`, its name left out
     * where it is `<label>_<property>_vector`, its similarity `COSINE` or `EUCLIDEAN`.
     */
    private fun vectorIndex(given: JsonNode): VectorIndexSpec {
        require(given is ObjectNode) { "A vector index is {name, label, property, dimensions, similarity}." }
        val label = given["label"]?.textValue() ?: throw IllegalArgumentException("A vector index names its label.")
        val property = given["property"]?.textValue() ?: throw IllegalArgumentException("A vector index names its property.")
        val dimensions = wholeNumber(given["dimensions"])?.takeIf { it in 1..Int.MAX_VALUE }?.toInt()
            ?: throw IllegalArgumentException("A vector index gives its dimensions as a whole number.")
        val similarity = given["similarity"]?.textValue()?.let { name -> SimilarityFunction.entries.firstOrNull { it.name == name } }
            ?: throw IllegalArgumentException("A vector index gives its similarity as COSINE or EUCLIDEAN.")
        val name = given["name"]?.takeUnless { it.isNull }
        require(name == null || name.isTextual) { "A vector index's name is a string, or left out." }
        return VectorIndexSpec(label, property, dimensions, similarity, name = name?.textValue())
    }

    /** The graph's option [name], [default] where it is left out; refused where it is no boolean, as `"false"` would be read as true. */
    private fun flag(graph: ObjectNode, name: String, default: Boolean = true): Boolean {
        val given = graph[name]?.takeUnless { it.isNull } ?: return default
        require(given.isBoolean) { "A request's graph gives $name as true or false." }
        return given.booleanValue()
    }

    /**
     * [node]'s whole number, where it gives one a long holds, else null: a number past a long's range is no such number,
     * where `longValue` would read it as its low 64 bits, and so might take it as one in range
     * (liberation-data/drivine-cypher-spec#462).
     */
    internal fun wholeNumber(node: JsonNode?): Long? = (node as? LongNode)?.value

    internal fun error(message: String) = StringBuilder().apply { append("{\"error\":"); TypedJson.write(message, this); append('}') }.toString()

    internal fun refusal(message: String) = StringBuilder().apply { append("{\"refusal\":"); TypedJson.write(message, this); append('}') }.toString()
}

/** The tagged JSON of values that [CompileJson] reads and writes. */
object TypedJson {

    /**
     * [node] as the value the compiler takes, refused where its arrays and objects nest past [MAX_DEPTH], counting [node]
     * at [depth]: a request's parameter is at 3, inside the request's object and its `parameters`.
     */
    @OptIn(ExperimentalEncodingApi::class)
    fun value(node: JsonNode, depth: Int = 1): Any? = when {
        node.isNull -> null
        node.isContainerNode && depth > MAX_DEPTH -> throw IllegalArgumentException(VALUE_TOO_DEEP)
        node is ObjectNode && node.size() == 1 && node.has(FLOAT) -> node[FLOAT]!!.let {
            if (it.isNumber) it.doubleValue()
            else parseDouble(it.textValue() ?: throw IllegalArgumentException("{\"$FLOAT\": …} holds a number or its text."))
        }
        node is ObjectNode && node.size() == 2 && node.has(TEMPORAL) && node.has("text") -> {
            val kind = node[TEMPORAL]!!.textValue(); val text = node["text"]!!.textValue()
            require(kind != null && text != null) { "{\"$TEMPORAL\": <kind>, \"text\": …} holds text." }
            TemporalValue(temporal(kind), text)
        }
        node is ObjectNode && node.size() == 1 && node.has(BYTES) ->
            Base64.decode(node[BYTES]!!.textValue() ?: throw IllegalArgumentException("{\"$BYTES\": …} holds base64 text."))
        node is ObjectNode && node.size() == 1 && node.has(MAP) ->
            (node[MAP] as? ObjectNode ?: throw IllegalArgumentException("{\"$MAP\": …} holds a map.")).properties().associate { (k, v) -> k to value(v, depth + 2) }
        node is ObjectNode -> node.properties().associate { (k, v) -> k to value(v, depth + 1) }
        node is ArrayNode -> node.map { value(it, depth + 1) }
        node.isTextual -> node.textValue()
        node.isBoolean -> node.booleanValue()
        node is BigIntegerNode -> node.value
        node.isIntegralNumber -> node.longValue()
        node.isNumber -> node.doubleValue()
        else -> null
    }

    /**
     * [value], a value the compiler binds, as tagged JSON, refused where its lists and maps nest past [MAX_DEPTH], counting
     * [value] at [depth].
     */
    @OptIn(ExperimentalEncodingApi::class)
    fun write(value: Any?, out: StringBuilder, depth: Int = 1) {
        require(depth <= MAX_DEPTH || (value !is Map<*, *> && value !is Iterable<*> && value !is Array<*>)) { VALUE_TOO_DEEP }
        when (value) {
            null -> out.append("null")
            is String -> quote(value, out)
            is Boolean -> out.append(value)
            is Long, is Int, is Short, is Byte -> out.append(value.toString())
            // Every float tagged, a whole one too: JavaScript's JSON.parse reads 2.0 as the integer 2.
            is Double -> { out.append("{\"$FLOAT\":"); quote(jvmDoubleText(value), out); out.append('}') }
            is Float -> write(value.toDouble(), out)
            is BigInteger -> out.append(value.toString())
            is ByteArray -> { out.append("{\"$BYTES\":"); quote(Base64.encode(value), out); out.append('}') }
            is TemporalValue -> { out.append("{\"$TEMPORAL\":"); quote(value.kind.name, out); out.append(",\"text\":"); quote(value.text, out); out.append('}') }
            is Map<*, *> -> {
                val tagged = value.keys.any { it.toString().startsWith("$") }
                if (tagged) out.append("{\"$MAP\":")
                out.append('{')
                var first = true
                for ((k, v) in value) {
                    if (!first) out.append(',')
                    first = false
                    quote(k.toString(), out); out.append(':'); write(v, out, if (tagged) depth + 2 else depth + 1)
                }
                out.append('}')
                if (tagged) out.append('}')
            }
            is Iterable<*> -> {
                out.append('[')
                var first = true
                for (item in value) { if (!first) out.append(','); first = false; write(item, out, depth + 1) }
                out.append(']')
            }
            is Array<*> -> write(value.asList(), out, depth)
            // A decimal (bignum's, or on the JVM java.math's) is tagged, as a host's JSON may read it as a double and lose
            // digits, and an untagged number in the answer is whole: `{"$decimal": "2.5"}`, its plain text
            // (java.math's with its scale, `"2.50"`; bignum's keeps none).
            else -> when (val tree = CypherJson.valueToTree(value)) {
                is DecimalNode -> { out.append("{\"$DECIMAL\":"); quote(tree.plain, out); out.append('}') }
                else -> out.append(CypherJson.writeValueAsString(tree))
            }
        }
    }

    /** The kind of temporal value [name] names, refused with the same message on every target (`valueOf`'s isn't). */
    private fun temporal(name: String): Temporal = Temporal.entries.firstOrNull { it.name == name }
        ?: throw IllegalArgumentException("No temporal kind $name: ${Temporal.entries.joinToString { it.name }}.")

    /**
     * [text] as a JSON string, as Jackson quotes one, except that a lone surrogate is escaped (`\uD800`): written as it
     * is, the native library's UTF-8 would carry U+FFFD in its place, and the answer would differ from the wasm build's.
     */
    private fun quote(text: String, out: StringBuilder) {
        val quoted = CypherJson.writeValueAsString(text)
        if (quoted.none { it.isSurrogate() }) {
            out.append(quoted)
            return
        }
        var i = 0
        while (i < quoted.length) {
            val c = quoted[i]
            if (c.isHighSurrogate() && i + 1 < quoted.length && quoted[i + 1].isLowSurrogate()) {
                out.append(c).append(quoted[i + 1])
                i += 2
                continue
            }
            if (c.isSurrogate()) out.append("\\u").append(c.code.toString(16).uppercase()) else out.append(c)
            i++
        }
    }

    private const val FLOAT = "\$float"
    private const val TEMPORAL = "\$temporal"
    private const val BYTES = "\$bytes"
    private const val MAP = "\$map"
    private const val DECIMAL = "\$decimal"
    private const val VALUE_TOO_DEEP = "A value nests its lists and maps at most $MAX_DEPTH deep."
}
