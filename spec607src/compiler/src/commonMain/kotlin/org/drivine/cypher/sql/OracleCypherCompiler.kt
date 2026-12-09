package org.drivine.cypher.sql

import org.drivine.DrivineInternalApi
import org.drivine.cypher.json.JsonNode
import org.drivine.cypher.json.ObjectNode
import org.drivine.cypher.CompilerException
import org.drivine.cypher.store.OracleSql
import org.drivine.cypher.ast.RelationshipPattern
import org.drivine.cypher.json.CypherEncoder
import org.drivine.cypher.json.CypherJson
import org.drivine.cypher.store.StoreValues
import org.drivine.cypher.store.Stamps
import org.drivine.cypher.store.ValueLayout
import org.drivine.cypher.store.ddl.SqlStoreDdl
import org.drivine.cypher.store.schema.SqlText

/**
 * Compiles a Cypher statement to SQL over a graph's tables on Oracle: see [SqlCypherCompiler].
 *
 * A value is Oracle's `JSON`, which compares, groups and orders as JSON and keeps a map's keys in the
 * order written. Oracle keeps a number as a number, so a stored `2.0` reads as `2`; a floating-point
 * number the statement writes, or a parameter's that is a whole number, is a `BINARY_DOUBLE`, and stays one. A text Oracle reads out of JSON is a
 * `VARCHAR2` of at most 4,000 bytes, and one longer is read as a CLOB where it is measured, cut, changed, searched or reversed (see
 * [texts]), or compared (see [jsonEquals] and [ordered]). An empty text is null, as Oracle's empty text is. `reduce` is a function the query
 * declares, and does not run in a statement that writes, in the step of a `reduce`, or where its step reads a path.
 *
 * A list of ids is text, each id between commas (`,1,2,`), where the statement's longest fits in a `VARCHAR2`, and else
 * a JSON list (`[1,2]`), which a recursive query grows only `RETURNING JSON` (see [idsAtMost]): Oracle has no array. A
 * recursive query reads no row outside it, so a walk
 * starts from every node that meets what the node walked from meets of its own, and carries the node
 * it started from.
 *
 * @param nullsEqualStored whether two values that may hold a null, and two lists or maps JSON finds equal where either holds
 * a double, are compared by the function the store keeps beside the graph's tables, [nullsEqualName]: see [nullsEqual] and
 * [containersEqual].
 * @param eraStored whether a text or a timestamp whose year may be BC is renumbered by the functions the store keeps beside
 * the graph's tables, [eraName] and [eraDateName]: see [OracleTemporalSql.era].
 * @param temporalArithmeticStored whether `+`, `-`, `*` and `/` of a temporal value read from the store are worked out by the
 * function the store keeps beside the graph's tables, [TemporalArithmeticFunction.name]: where it is not, they fail by name
 * as the statement runs (drivine4j#418).
 */
class OracleCypherCompiler(
    graph: String,
    private val nullsEqualStored: Boolean,
    eraStored: Boolean,
    /**
     * The labels and properties a range index or a one-property uniqueness constraint is over, each as `label to key`: a
     * node a pattern finds by one is read through that index ([indexedEquality]). Empty, as a statement compiled without
     * the store's catalog is, no node is: its labels tested as the index over them answers, a property with no index of its
     * own would read every node of the graph in place of those of the label (#617).
     */
    private val indexedProperties: Set<Pair<String, String>>,
    /** The host's writing of the values it gives as JSON: see [CypherEncoder]. */
    encoder: CypherEncoder?,
    /**
     * Whether a statement that writes returns its rows as one row of JSON text, in place of a row of `JSON` each: see
     * [returnRows], and [org.drivine.cypher.api.GraphOptions.oracleRowsAsText]. False where it is left out, as the other
     * constructors leave it.
     */
    private val rowsAsText: Boolean,
    /**
     * Whether each value a statement returns is encoded again, `JSON_TRANSFORM(value, KEEP '$')`: see [returned], and
     * [org.drivine.cypher.api.GraphOptions.oracleReencodeJson]. False where it is left out, as the other constructors leave it.
     */
    private val reencodeJson: Boolean,
    /**
     * Whether a statement that only reads returns each row's value as its extended JSON text, in place of `JSON`: see
     * [readAsText], and [org.drivine.cypher.api.GraphOptions.oracleReadsAsText]. False where it is left out, as the other
     * constructors leave it.
     */
    private val readsAsText: Boolean,
    temporalArithmeticStored: Boolean,
) : SqlCypherCompiler(graph, encoder) {

    override val searchStore = org.drivine.cypher.api.SearchStore.ORACLE

    // The constructor with readsAsText and without temporalArithmeticStored, kept so that what was compiled against it still links.
    constructor(
        graph: String,
        nullsEqualStored: Boolean,
        eraStored: Boolean,
        indexedProperties: Set<Pair<String, String>>,
        encoder: CypherEncoder?,
        rowsAsText: Boolean,
        reencodeJson: Boolean,
        readsAsText: Boolean,
    ) : this(graph, nullsEqualStored, eraStored, indexedProperties, encoder, rowsAsText, reencodeJson, readsAsText, true)

    // The constructor with reencodeJson and without readsAsText, kept so that what was compiled against it still links.
    constructor(
        graph: String,
        nullsEqualStored: Boolean,
        eraStored: Boolean,
        indexedProperties: Set<Pair<String, String>>,
        encoder: CypherEncoder?,
        rowsAsText: Boolean,
        reencodeJson: Boolean,
    ) : this(graph, nullsEqualStored, eraStored, indexedProperties, encoder, rowsAsText, reencodeJson, false)

    // The constructor with rowsAsText and without reencodeJson, kept so that what was compiled against it still links.
    constructor(
        graph: String,
        nullsEqualStored: Boolean,
        eraStored: Boolean,
        indexedProperties: Set<Pair<String, String>>,
        encoder: CypherEncoder?,
        rowsAsText: Boolean,
    ) : this(graph, nullsEqualStored, eraStored, indexedProperties, encoder, rowsAsText, false, false)

    // The constructor drivine4j's compiler had, its defaults among it, kept so that what was compiled against it still links.
    constructor(
        graph: String,
        nullsEqualStored: Boolean = true,
        eraStored: Boolean = true,
        indexedProperties: Set<Pair<String, String>> = emptySet(),
    ) : this(graph, nullsEqualStored, eraStored, indexedProperties, null, false, false, false)

    // The constructor with an encoder and without rowsAsText, kept so that what was compiled against it still links.
    constructor(
        graph: String,
        nullsEqualStored: Boolean,
        eraStored: Boolean,
        indexedProperties: Set<Pair<String, String>>,
        encoder: CypherEncoder?,
    ) : this(graph, nullsEqualStored, eraStored, indexedProperties, encoder, false, false, false)

    /**
     * The kind of each index over a label's property, as the store's catalog records it: see `GraphOptions.indexKinds`. Set
     * before [compile]; none by default, so a lookup compares the expressions of a range index and of a uniqueness constraint
     * alike, as before #306 ([labelledHeld]).
     */
    var indexKinds: Set<Triple<String, String, org.drivine.cypher.api.IndexKind>> = emptySet()
        set(value) {
            field = value
            kindsByKey = value.groupBy({ (label, property) -> label to SqlStoreDdl.storedKeys(listOf(property)).single() }) { it.third }
                .mapValues { it.value.toSet() }
        }

    /** [indexKinds] by the label and the key a node's `props` holds the property at, as [indexedKeys] has them. */
    private var kindsByKey: Map<Pair<String, String>, Set<org.drivine.cypher.api.IndexKind>> = emptyMap()

    /** [indexedProperties] by the keys a node's `props` holds them at ([SqlStoreDdl.storedKeys]), as a pattern's property is read. */
    private val indexedKeys = indexedProperties.map { (label, property) -> label to SqlStoreDdl.storedKeys(listOf(property)).single() }.toSet()

    /** The function the store keeps that compares two values that may hold a null: see [nullsEqual]. */
    private val storedNullsEqual = nullsEqualName(graph)

    /**
     * Whether the statement compiled calls [nullsEqualName]'s function, which a store made by an earlier version, or by a
     * user who may not make a function, does not have: compiled again with `nullsEqualStored = false`, it calls none.
     */
    var callsStoredNullsEqual = false
        private set

    /**
     * Whether the statement compiled calls [eraName]'s or [eraDateName]'s function, which a store made by an earlier
     * version, or by a user who may not make a function, does not have: compiled again with `eraStored = false`, it calls
     * neither, and renumbers a year BC inline, as it gives the same rows but takes Oracle longer to plan.
     */
    var callsStoredEra = false
        private set

    /** The function the store keeps that works out temporal arithmetic of a value read from it, where it keeps one: see [storedArithmetic]. */
    private val storedTemporalArithmetic = if (temporalArithmeticStored) TemporalArithmeticFunction.name(graph) else null

    /**
     * Whether the statement compiled calls [TemporalArithmeticFunction.name]'s function or [listTextName]'s, which a store made
     * by an earlier version, or by a user who may not make a function, does not have: compiled again with
     * `temporalArithmeticStored = false`, it calls neither, such arithmetic fails by name as it runs, and a list's text is
     * written out where it is read (drivine-cypher-spec#346).
     */
    var callsStoredTemporalArithmetic = false
        private set

    override fun storedArithmetic(operator: String, x: String, y: String) =
        storedTemporalArithmetic?.let { name -> callsStoredTemporalArithmetic = true; "$name('$operator', $x, $y)" }

    /**
     * A list's text, as `toString()` writes it, by the store's function ([listTextName]), whose body is the compiler's own
     * ([listTextBody]): written out where it is read, it cost every `toString()` of a property some 9,000 characters
     * (drivine-cypher-spec#346). The store makes it beside the function of temporal arithmetic, so a session that may call
     * that one ([callsStoredTemporalArithmetic], `temporalArithmeticStored`, whose probe calls both) calls it; else the text is
     * written out where it is read.
     */
    override fun storedListText(x: String) =
        storedTemporalArithmetic?.let { callsStoredTemporalArithmetic = true; "$storedListText($x)" }

    /** Oracle's own type of the JSON, which names a list as Cypher does: no need of [typeOf]'s renaming of the doubles. */
    override fun isArray(json: String) = "${kind(json)} = 'array'"

    /** The store's function [storedListText] calls, where the session may call it. */
    private val storedListText = listTextName(graph)

    override fun literalJson(value: Any?) =
        if (value is Double) "JSON_SCALAR(TO_BINARY_DOUBLE(${literal(org.drivine.cypher.json.jvmDoubleText(value))}))"
        else "JSON(${textLiteral(CypherJson.writeValueAsString(value, encoder = encoder))})"

    /**
     * A text that holds an extended JSON double is read as extended JSON, and only one: else a map of the parameter's whose
     * key is `${'$'}numberDouble` would be read as a double.
     */
    override fun parameterJson(marker: String, text: String?) = if (text != null && extended.any { it === text }) "JSON($marker EXTENDED)" else "JSON($marker)"

    /**
     * The parameters' texts that hold a float as Oracle's extended JSON writes one: see [parameterText]. Kept by identity, as
     * a map parameter `{"${'$'}numberDouble": "2.0"}` is written as the same text as the float 2.0.
     */
    private val extended: MutableList<String> = mutableListOf()

    /** The names of a procedure's parameters that hold a float as Oracle's extended JSON writes one: see [propertyOf]. */
    private val extendedParameters = mutableSetOf<String>()

    /**
     * A float, `2.0` or `1.5`, written as Oracle's extended JSON writes a double, `{"${'$'}numberDouble": "2.0"}`, which
     * `JSON(… EXTENDED)` reads as one: Oracle reads JSON's `2.0` as the number 2, a whole number, as it reads `2`, and JSON's `1.5`
     * as a `NUMBER`, where the store layout holds every float as a binary double (#146). So are NaN and
     * the infinities, `{"${'$'}numberDouble": "NaN"}`, which JSON writes as no number, and `BINARY_DOUBLE` holds. Not in a
     * value that holds a map with a key as extended JSON's are, `{"${'$'}numberLong": "5"}`, which `JSON(… EXTENDED)` would read as
     * the value it writes: such a value is written as JSON is, its floats that are whole numbers read as whole numbers. A
     * statement that writes binds all its parameters as one text, and reads as extended JSON only those of them with such
     * a double in them: see [propertyOf], and [parametersText] for one where a parameter holds such a key. The floats are
     * written as the store layout holds them ([StoreValues.text], which a library's save writes too, and which refuses a
     * value keyed as extended JSON's where this writes it as JSON), but not widened: a list the statement stores is widened
     * as it writes it (#377).
     */
    override fun parameterText(value: Any?): String {
        val tree = CypherJson.valueToTree(value, encoder)
        if (keyedAsExtended(tree)) return CypherJson.writeValueAsString(tree, encoder = encoder)
        var doubled = false
        val written = StoreValues.oracleDoubles(tree) { doubled = true }
        // A procedure's parameters are one map: those of its entries with a double in them are read as extended JSON.
        if (doubled && written is ObjectNode) extendedParameters += written.properties().filter { keyedAsExtended(it.value) }.map { it.key }
        return CypherJson.writeValueAsString(written, encoder = encoder).also { if (doubled) extended += it }
    }

    /**
     * A statement's parameters, one map, as [parameterText] writes them, but where one of them holds a map with a key as
     * extended JSON's are (`${'$'}k`): the map can't then be read as extended JSON whole, which would read that key as
     * the value it writes, so each other parameter that holds a float that is a whole number, or past a long's range, is
     * written as extended JSON's double and read so on its own (see [propertyOf]). Before, the map was written as JSON
     * is, so such a float was read as a whole number: `1e20` was stored as `100000000000000000000` (#200). A float in the
     * parameter that holds such a key is still written as JSON is: that parameter is read as JSON.
     */
    override fun parametersText(parameters: Any?): String {
        val tree = CypherJson.valueToTree(parameters, encoder)
        if (tree !is ObjectNode || !keyedAsExtended(tree)) return parameterText(parameters)
        for ((key, value) in tree.properties().toList()) {
            if (keyedAsExtended(value)) continue
            var doubled = false
            tree.set<JsonNode>(key, StoreValues.oracleDoubles(value) { doubled = true })
            if (doubled) extendedParameters += key
        }
        return CypherJson.writeValueAsString(tree, encoder = encoder)
    }

    /** Whether [node] holds a map with a key that starts with one `$`, as extended JSON's keys do: see [StoreValues.keyedAsExtended]. */
    private fun keyedAsExtended(node: JsonNode): Boolean = StoreValues.keyedAsExtended(node)

    override fun parameterCount(marker: String) = "CAST($marker AS NUMBER)"

    override fun comparable(value: Value.Json) = value.sql

    /** A CLOB that [texts] gives its body is null where it is empty, as a `VARCHAR2` is, and as Oracle's empty text is. */
    override fun scalar(sql: String) = if (long) "JSON_SCALAR(CASE WHEN LENGTH($sql) > 0 THEN $sql END)" else "JSON_SCALAR($sql)"

    /** A floating-point number is a number, as JSON has it. */
    override fun typeOf(json: String) = shared(json) { (x) -> "DECODE(${kind(x)}, 'double', 'number', 'float', 'number', ${kind(x)})" }

    override fun isJsonNull(json: String) = "NVL(${kind(json)}, 'null') = 'null'"

    override fun nullIfJsonNull(json: String) = shared(json) { (x) -> "CASE WHEN ${kind(x)} <> 'null' THEN $x END" }

    /**
     * Where the kind comes ([sortRank]), null for null, then the value as `JSON` orders it, which is Cypher's order within a
     * kind: `JSON` orders a number before a text, a truth value after both, and a map and a list last. A null is ranked null,
     * so the value needs no [nullIfJsonNull], which would read it again: as fast as [sortKey] over 100,000 rows. A temporal
     * value's tag has its sort key (a duration its text) in its rank, after its kind's, so only an object reads a tag, and any
     * other value is ordered by itself, as before there were tags: read in the value's term, the tag cost an ordering of stored
     * texts or numbers a third as long again (#161).
     * A list of a kind left open, as a property may hold, is sorted as `JSON` sorts it, not by [listSortKeys]' key: that key
     * would declare its function and read each row's kind again in every sort of a value left open.
     */
    override fun openSortKey(json: String) = shared(json) { (x) -> sortRank(x) }.let { rank -> listOf(rank, json) }

    /**
     * [openSortKey], a number ordered by its [numberKeys], [keys], after its kind, and by them alone: its JSON orders only a value
     * that is no number ([notNumbered]).
     */
    override fun openSortKey(json: String, keys: List<String>) =
        openSortKey(json).let { (rank, value) -> listOf(rank) + numberOrder(keys) + notNumbered(value, keys) }

    /**
     * [openSortKey]'s rank of the JSON [x], a text: `1` for a map, `2` for a list, `2` and the place of a temporal value's kind in
     * [TAG_ORDER] then its sort key (a duration's text) for its tag, after every list and before every text, `3`; `4` for a truth
     * value, `5` for a number, and null for null.
     */
    private fun sortRank(x: String) =
        "DECODE(${kind(x)}, 'object', ${tagRank(x, "'1'") { "'2$it' || COALESCE(${tagKey(x)}, ${tagText(x)})" }}, 'array', '2', 'string', '3', 'boolean', '4', 'number', '5', 'double', '5', 'float', '5')"

    /**
     * A list sorts as Cypher sorts lists, item by item, where `JSON` sorts a null item first and a number before a text
     * (drivine4j#205): by [LIST_KEY]'s key, then, where a key cut short at 2,000 bytes may tie, by the list's text, its first
     * 4,000 bytes: `JSON` sorts no value past 32 KB (ORA-40180), and its text's bytes are a text's code points in order.
     * A statement that writes is a block, whose queries call no function it declares, so there a list sorts as `JSON` sorts
     * it, as before. Oracle's [listSortKey] is [sortKey]'s, which only `min` and `max` would read, and don't ([extremesByListKey]).
     */
    override fun listSortKeys(json: String) =
        if (procedural) listOf(sortKey(json)) else listOf(listKey(json), "JSON_SERIALIZE($json RETURNING VARCHAR2(4000) TRUNCATE)")

    /** [LIST_KEY]'s key of the JSON [json], its function declared: see [listSortKeys]. */
    private fun listKey(json: String): String {
        declare(LIST_KEY)
        return "cy_list_key($json)"
    }

    /** JSON's null is ranked null, as SQL's is, but `JSON` orders it apart from SQL's: so the value is read as [groupedNull] has it (#500). */
    override fun jsonNullSortKey(json: String) = openSortKey(json).let { (rank) -> listOf(rank, groupedNull(json)) }

    /** [jsonNullSortKey], a number ordered by its [numberKeys], [keys], as [openSortKey] orders it. */
    override fun jsonNullSortKey(json: String, keys: List<String>) =
        jsonNullSortKey(json).let { (rank, value) -> listOf(rank) + numberOrder(keys) + notNumbered(value, keys) }

    /**
     * The term [value] that orders a value after its [numberKeys], [keys], where it is no number, which its double, null for
     * any value that is no number ([doubleKey]), tells: a number is ordered by its keys alone, so two numbers they find equal
     * tie, as in Neo4j, and a term after them decides. Ordered by its JSON too, the integer 2^53 came before the float 2^53,
     * which Oracle's JSON compares through a `NUMBER` it reads as 9007199254740993, and so before a later term was read
     * (drivine-cypher-spec#547). Of a column a query carries, the double is a column too, and nothing is read again.
     */
    private fun notNumbered(value: String, keys: List<String>) = if (keys.isEmpty()) value else "CASE WHEN ${keys[0]} IS NULL THEN $value END"

    /**
     * The terms a number is ordered by, of its [numberKeys], [keys], the double and the `NUMBER`: where they are columns a query
     * carries, the double, then the exact key worked out of the two ([exactOf]), with no read of the value; where they are reads
     * of it, the double, then the exact key of the `NUMBER` read ([exactOf]), which reads the double again only where the
     * value is an integer past 2^53: within ±2^53 an integer and a float of one value tie, as in Neo4j (36 and 36.0 were
     * ordered apart by the `NUMBER` of the one, the other's null). Keyed by the `NUMBER` alone, a float of an integer's double
     * came after every integer of that double, where it may be between two (drivine-cypher-spec#547).
     */
    private fun numberOrder(keys: List<String>): List<String> {
        if (keys.isEmpty()) return keys
        val (d, n) = keys
        return listOf(d, exactOf(n, d))
    }

    /** Oracle groups by no subquery, so the value is not bound in one, as [nullIfJsonNull] binds a long one: it is read twice. */
    override fun comparedNull(json: String) = "CASE WHEN ${kind(json)} <> 'null' THEN $json END"

    /**
     * SQL's null read as JSON's, which reads the value once, and reads no kind of it: [comparedNull] reads both, and kept
     * `DISTINCT` over 300,000 maps' values 67% longer than without it, and an order by them 39% longer; this, 8% and 3% (#500).
     */
    override fun groupedNull(json: String) = "NVL($json, ${literalJson(null)})"

    override fun number(json: String) = shared(json) { (x) -> "CASE WHEN ${typeOf(x)} = 'number' THEN JSON_VALUE($x, '$' RETURNING NUMBER) END" }

    /** A double or a float is a number too, as [sum] adds it, NaN and the infinities among them, which [number] reads as no `NUMBER`. */
    override fun notNumber(json: String) = "NVL(${kind(json)}, 'null') NOT IN ('null', 'number', 'double', 'float')"

    /** A whole number, and no floating-point number, as Cypher has an integer. */
    override fun integral(json: String) = shared(json) { (x) ->
        "(${kind(x)} = 'number' AND JSON_VALUE($x, '$' RETURNING NUMBER) = TRUNC(JSON_VALUE($x, '$' RETURNING NUMBER)))"
    }

    /** A `VARCHAR2`, which holds 4,000 bytes: a longer text is null. See [texts], which reads one as a CLOB. */
    override fun text(json: String) = shared(json) { (x) -> "CASE WHEN ${kind(x)} = 'string' THEN JSON_VALUE($x, '$') END" }

    /**
     * A text past 4,000 bytes, which [text] reads as null, fails by name, where `toString()` of a list or a map would write it
     * as nothing (drivine4j#420); an empty one, null as both, is empty (#416).
     */
    override fun wholeText(json: String) = shared(json) { (x) ->
        "COALESCE(${text(x)}, CASE WHEN LENGTH(${longText(x)}) > 0 THEN TO_CHAR(${failure(LONG_ITEM_TEXT, "LENGTH(${longText(x)})")}) END)"
    }

    /** The JSON [json] as a CLOB, where it is a string: a text of any length, slower to read than [text]'s `VARCHAR2`. */
    private fun longText(json: String) = shared(json) { (x) -> "CASE WHEN ${kind(x)} = 'string' THEN JSON_VALUE($x, '$' RETURNING CLOB) END" }

    /**
     * [body] over the texts as [text] reads them, `VARCHAR2`s, and where it gives null, over them as CLOBs (#298). A text
     * past 4,000 bytes is null as a `VARCHAR2`, where Neo4j measures it, cuts it and searches it whole. [body] gives null
     * where a text it is given is null, and where what it gives would not fit in a `VARCHAR2`: see [replaceText] and
     * [split]. A short text is not read as a CLOB, which is slower: `COALESCE` reads its second value only where the first
     * is null. [body] knows which it is given by [long].
     *
     * A property beside a long value, which is bound in a subquery, has its texts bound beside it, each read by the
     * property's own path (see [direct]): Oracle closed the session (ORA-03113) where a text past 32 KB was read as a
     * CLOB, and searched or compared, beside such a subquery for each of two rows or more (#370), where the property was
     * left where it is read, and where it was bound as JSON and read as a CLOB from that.
     */
    override fun texts(vararg jsons: String, body: (List<String>) -> String): String = texts(*jsons, lengths = null, body = body)

    /**
     * [texts], and where [lengths] is given, where [body] gives null over them as `VARCHAR2`s and as CLOBs, [lengths] over
     * the texts' lengths, as [textLength] reads them: null where a value is no text. An empty text is null as a `VARCHAR2`
     * and as a CLOB, as Oracle's empty text is, so [body] gives null where one is: [lengths] answers for it (#416). It is
     * read only there, as `COALESCE` reads a value only where those before it are null.
     */
    private fun texts(vararg jsons: String, lengths: ((List<String>) -> String)?, guarded: Boolean = false, whereSecondEmpty: ((List<String>) -> String)? = null, body: (List<String>) -> String): String {
        val properties = jsons.map(::besideLong)
        if (!binds(*jsons) || properties.none { it }) return shared(*jsons) { xs -> textsOf(xs.map { textsOf(it, lengths != null) }, lengths, guarded, whereSecondEmpty, body) }
        // Within a body given CLOBs, a property's CLOB alone: its VARCHAR2 is not read. Its length, where it is asked for.
        val columns = jsons.withIndex().flatMap { (i, json) ->
            fun rest() = listOfNotNull(lengths?.let { textLengthOf(json) }, whereSecondEmpty?.let { writtenOf(json) })
            when {
                !properties[i] -> listOf(json)
                long -> listOf(textOf(json, clob = true)) + rest()
                else -> listOf(textOf(json, clob = false), textOf(json, clob = true)) + rest()
            }
        }
        return sharedBound(*columns.toTypedArray()) { names ->
            val next = names.iterator()
            val texts = jsons.indices.map { i ->
                fun length() = if (lengths != null) next.next() else "NULL"
                fun written() = if (whereSecondEmpty != null) next.next() else "NULL"
                when {
                    !properties[i] -> textsOf(next.next(), lengths != null)
                    long -> next.next().let { whole -> Texts(whole, whole, length(), written()) }
                    else -> Texts(next.next(), next.next(), length(), written())
                }
            }
            textsOf(texts, lengths, guarded, whereSecondEmpty, body)
        }
    }

    /** A text as a `VARCHAR2`, null past 4,000 bytes, and as a CLOB; its [length]; and [written], as JSON: see [texts] and [writtenOf]. */
    private data class Texts(val short: String, val whole: String, val length: String, val written: String)

    /** The JSON [json]'s texts, and where [length], its length: see [textOf] and [textLengthOf]. */
    private fun textsOf(json: String, length: Boolean) = Texts(textOf(json, clob = false), textOf(json, clob = true), if (length) textLengthOf(json) else "NULL", writtenOf(json))

    /**
     * [body] over [texts] as `VARCHAR2`s, and where it gives null, as CLOBs, and then [lengths] over their lengths: see [texts].
     * Where [guarded], it is null unless each text is one, its length not null: a null among them is null, not an empty text,
     * as Oracle's `REPLACE('ab', 'a', NULL)` is `'b'`. Where the second text is empty and the others are texts, and a
     * [whereSecondEmpty] is given, it is that over them as [writtenOf] writes them: asked for first where [guarded], as the lengths are read for
     * every row there, and [body] may give a text; else last, where [body] gives null, so a text it answers costs no more.
     */
    private fun textsOf(texts: List<Texts>, lengths: ((List<String>) -> String)?, guarded: Boolean, whereSecondEmpty: ((List<String>) -> String)?, body: (List<String>) -> String): String {
        val empty = lengths?.invoke(texts.map { it.length })
        val apart = whereSecondEmpty?.let { asClobs { it(texts.map(Texts::written)) } }
        fun guard(sql: String) = when {
            guarded -> {
                val given = if (apart == null) sql else "CASE WHEN ${texts[1].length} = 0 THEN $apart ELSE $sql END"
                "CASE WHEN ${texts.joinToString(" AND ") { "${it.length} IS NOT NULL" }} THEN $given END"
            }
            apart == null -> sql
            else -> "COALESCE($sql, CASE WHEN ${texts[1].length} = 0 AND ${texts[0].length} IS NOT NULL THEN $apart END)"
        }
        // Within a body given CLOBs, as CLOBs alone.
        if (long) return guard(body(texts.map { it.whole }).let { whole -> if (empty == null) whole else "COALESCE($whole, $empty)" })
        val read = body(texts.map { it.short })
        val whole = asClobs { body(texts.map { it.whole }) }
        return guard("COALESCE(${listOfNotNull(read, whole, empty).joinToString(", ")})")
    }

    /** What [body] gives, the texts it is given being CLOBs: see [long]. */
    private fun asClobs(body: () -> String): String {
        val before = long
        long = true
        return try { body() } finally { long = before }
    }

    /** The JSON [json] as text, where it is a string: a CLOB where [clob], else as [text] reads it; a property by its own path (see [direct]). */
    private fun textOf(json: String, clob: Boolean) = direct(if (clob) longText(json) else text(json), json)

    /**
     * The length of the JSON [json], where it is a string, an empty one too, and of any length; a property by its own path
     * (see [direct]). Oracle counts it in UTF-8 bytes, not characters (a character past U+FFFF is 4), so only whether it
     * is 0 is read.
     */
    private fun textLengthOf(json: String) = direct(textLength(json), json)

    /**
     * The JSON [json], where it is a string, as JSON writes it in ASCII, its quotes too; a property by its own path, as
     * [direct] reads one. Not made of its CLOB: `JSON_SCALAR` gives a character past U+FFFF whose two units are the 4,000th
     * and the 4,001st of one as two U+FFFD (see [reversedPieces]).
     */
    private fun writtenOf(json: String) = propertyRead(json)?.let { (props, path) -> "JSON_QUERY($props, $path RETURNING CLOB ASCII)" }
        ?: "JSON_SERIALIZE($json RETURNING CLOB ASCII)"

    private fun textLength(json: String) = shared(json) { (x) -> "CASE WHEN ${kind(x)} = 'string' THEN JSON_VALUE($x, '\$.length()' RETURNING NUMBER) END" }

    /**
     * Any text starts with, ends with and holds the empty text, and the empty text no other, as in Cypher: Oracle's empty
     * text is null as a `VARCHAR2` and as a CLOB, so [search] gives null where either is empty, and the texts' lengths
     * answer there (#416). A text compared with a value of another kind is still null.
     */
    override fun searchedTexts(a: String, b: String, search: (List<String>) -> String) =
        texts(a, b, lengths = { (x, y) -> "CASE WHEN $y = 0 AND $x IS NOT NULL THEN TRUE WHEN $x = 0 AND $y IS NOT NULL THEN FALSE END" }, body = search)

    /**
     * The empty text is matched as Java matches it, as Neo4j does: Oracle's is null as a `VARCHAR2` and as a CLOB, and no
     * regular expression of Oracle's matches its empty CLOB, so where the text is empty the pattern is asked of a lone line
     * break that it must leave ([matchesEmpty]) (#416). A pattern that is no text, null or another kind, makes null, as on
     * the other stores: the pattern's text is null for the empty pattern too, and [matchesEmpty] reads a null one as empty,
     * so its JSON kind tells them apart.
     */
    override fun matchedText(json: String, pattern: String) = shared(pattern) { (p) ->
        val matched = texts(json, lengths = { (x) -> "CASE WHEN $x = 0 THEN ${matchesEmpty(text(p))} END" }) { (x) -> matches(x, text(p)) }
        "CASE WHEN ${kind(p)} = 'string' THEN $matched END"
    }

    /**
     * Whether [pattern] matches the empty text, as Java's `matches` would: whether it matches the start of a lone line break
     * and leaves it, `\A(pattern)\n\z`. Oracle's `$` and `\Z` match before a line break that ends the text, as they match at
     * the end of an empty one; an unescaped `\z` is read as `\Z` here, for the same. A pattern of Java's that reads a line
     * break of its own reads this one, and finds no second (`\n`, `\s`, `[^a]`, `(?s).`): it matches no empty text, as in
     * Java. The line break the pattern must leave is written as a class, `[[:cntrl:]]`, which `(?x)` doesn't skip, as it
     * skips a line break written as it is. A pattern given that starts with `^` under `(?m)` matches no empty text. Each `(?:` is written `(`, as [matches] writes it (#242). queries.yaml's "A regular
     * expression over the empty text" checks it against Neo4j.
     */
    private fun matchesEmpty(pattern: String) = if (patternGiven?.let(Patterns::startsAtLine) == true) "FALSE" else shared(pattern) { (p) ->
        val flags = "REGEXP_SUBSTR($p, '^\\(\\?([a-z]+)\\)', 1, 1, NULL, 1)"
        val written = """REGEXP_REPLACE(REGEXP_REPLACE($p, '^\(\?[a-z]+\)', ''), '(^|[^\\])((\\\\)*)\\z', '\1\2\\Z')"""
        "REGEXP_LIKE(CHR(10), '\\A(' || ${backreferencesShifted(noncapturingAsGroups(written))} || ')[[:cntrl:]]\\z', NVL(REPLACE($flags, 's', 'n'), 'c'))"
    }

    /**
     * Oracle's empty text is null as a `VARCHAR2` and as a CLOB, so a function that makes an empty text, as `toUpper('')`
     * and `left('ab', 0)` do, gives null there: where each text is one, its length not null, and each count not null, it gives
     * [empty] instead (#416). A text whose function gives null for another reason, as `substring('ab', 1, null)`, is still null,
     * and a count out of range, as in `left('', -1)`, still fails. Where [guarded], a null text makes null, though Oracle's
     * `REPLACE` with a null replacement takes it as the empty text and removes what it replaces: the texts' lengths are then
     * read first, on every row, where the other functions read them only where both reads give null. Where the second text,
     * what to replace or the separator, is empty, [whereSecondEmpty] answers: see [textsOf].
     */
    override fun madeText(vararg jsons: String, counts: (String) -> List<String>, empty: Any, whereFirstEmpty: Boolean, guarded: Boolean, whereSecondEmpty: ((List<String>) -> String)?, body: (List<String>) -> String) =
        texts(*jsons, lengths = { lengths ->
            val given = (if (whereFirstEmpty) listOf("${lengths.first()} = 0") else emptyList()) +
                lengths.map { "$it IS NOT NULL" } + counts(lengths.first()).map { "$it IS NOT NULL" }
            "CASE WHEN ${given.joinToString(" AND ")} THEN ${literalJson(empty)} END"
        }, guarded = guarded, whereSecondEmpty = whereSecondEmpty, body = body)

    /** Whether [json] is a property as [propertyOf] reads it, short beside a long value: see [texts] and [sharedSum]. */
    private fun besideLong(json: String) = json.length <= SHARED_ABOVE && propertyRead(json) != null

    /**
     * A side of a `+` that is a property, beside a long value, is bound by the property's own path, as [texts] binds its
     * texts: its kind and its CLOB, each a column the body's reads of them are rewritten to, and the property as JSON only where it is no text past [BOUND_TEXT] characters. Bound as
     * JSON whole and read as a CLOB from that, a text past 32 KB closed the session on two rows or more (ORA-03113, #370);
     * left where it is read beside the subquery, as [direct] reads it, a sum of short texts closed it on one,
     * `a.id + '->' + b.id`. A text past [BOUND_TEXT] characters is summed with a text or a number from its CLOB, and is null
     * added to a list, which takes it as JSON: read as JSON beside the subquery, it closed the session.
     */
    override fun sharedSum(a: String, b: String, body: (List<String>) -> String): String = sharedSum(a, b, keyed = false, body = body)

    /**
     * [sharedSum], and where [keyed], a property's [numberKeys] bound by its own path too, each a column the body's reads of
     * them are rewritten to: read from its JSON so bound, they would read it through its text ([itemProperty]). Where neither
     * side is long and both are properties, neither a parameter's, only their keys are bound ([keysBound]).
     */
    private fun sharedSum(a: String, b: String, keyed: Boolean, body: (List<String>) -> String): String {
        val sides = listOf(a, b)
        val properties = sides.map(::besideLong)
        // Two properties' keys bound once: beside a value given or written, one read of a few, the form is as it was (#309's cost).
        // A parameter's value, `$p.k`, is read by its path as a property is, from its marker: it is a value given.
        if (keyed && !binds(a, b) && properties.all { it } && sides.none { propertyRead(it)!!.first.startsWith("$") }) return keysBound(sides, body(sides))
        if (!binds(a, b) || properties.none { it }) return shared(a, b, body = body)
        val columns = sides.withIndex().flatMap { (i, json) ->
            if (!properties[i]) return@flatMap listOf(json)
            val (props, path) = propertyRead(json)!!
            fun at(method: String) = "${path.dropLast(1)}$method'"
            listOf("CASE WHEN JSON_VALUE($props, ${at(".length()")} RETURNING NUMBER) > $BOUND_TEXT THEN NULL ELSE $json END", "JSON_VALUE($props, ${at(".type()")})", "JSON_VALUE($props, $path RETURNING CLOB)")
        }
        // A property's keys after every other column, so those are named as they were before there were keys.
        val keys = if (!keyed) emptyList() else sides.withIndex().filter { properties[it.index] }.flatMap { (_, json) ->
            val (props, path) = propertyRead(json)!!
            listOf(doubleKey(props, path), numberRead(props, path))
        }
        return sharedBound(*(columns + keys).toTypedArray()) { names ->
            val next = names.iterator()
            val bound = properties.map { property -> if (property) listOf(next.next(), next.next(), next.next()) else listOf(next.next()) }
            val keyColumns = if (keyed) bound.filter { it.size == 3 }.map { listOf(next.next(), next.next()) } else null
            // A property's kind, CLOB and keys are read from their own columns: its JSON is null past BOUND_TEXT characters.
            bound.filter { it.size == 3 }.withIndex().fold(body(bound.map { it.first() })) { sql, (i, columns) ->
                val (json, kindColumn, clob) = columns
                // The keys' reads first: the number's read asks its kind as [kind] does.
                val keyed = keyColumns?.get(i)?.let { (d, n) -> sql.replace(doubleKey(json), d).replace(numberRead(json, "'\$'"), n) } ?: sql
                keyed.replace(kind(json), kindColumn).replace("JSON_VALUE($json, '\$' RETURNING CLOB)", clob)
            }
        }
    }

    /**
     * [sql], a comparison of two short properties, with each of the [properties]' [numberKeys] read once, by its own path, a column of a
     * subquery the comparison reads them by name from: written where each is used, a property was read up to a dozen times in
     * one comparison of two (drivine-cypher-spec#309); read once, they avoid an Oracle server crash (ORA-07445) seen in the
     * TCK. Only the keys are bound, numbers both: a property's JSON bound so and read as a CLOB, a text
     * past 32 KB closed the session (#370), so it is still read where it is, as [direct] reads it. Where [sql] reads no key, as
     * where neither side may be a number, it is as it was.
     */
    private fun keysBound(properties: List<String>, sql: String): String {
        val keys = properties.flatMap { json -> propertyRead(json)!!.let { (props, path) -> listOf(doubleKey(props, path), numberRead(props, path)) } }
            .distinct().filter { it in sql }
        // Bound once already, by a comparison [sql] holds: `=` asks of its sides first, then compares them by keys it binds.
        if (keys.isEmpty() || !bindsHere || keys.all { key -> sql.split(key).size == 2 && "$key AS v" in sql }) return sql
        return sharedBound(*keys.toTypedArray()) { names -> keys.zip(names).fold(sql) { body, (key, name) -> body.replace(key, name) } }
    }

    /**
     * The sides of a comparison, an `IN` among them, bound as a sum's are (see [sharedSum]), and each property read by its own
     * path where it is not bound (see [direct]): [jsonEquals] and [ordered] read a text as a `VARCHAR2` or a CLOB, and not as
     * JSON, which Oracle refuses to compare past about 32 KB (ORA-40180, #389). Two short properties have their number keys
     * bound once, the properties still read where they are ([keysBound]). Taken out as JSON and compared, a stored text
     * past 32 KB, on two rows or more, closed the session on the first run or a later one (ORA-03113), as #255's did.
     *
     * Not in a statement that writes, nor in the step of a `reduce()`, where two values are compared as JSON, as before (see
     * [asJson]).
     */
    override fun sharedCompared(a: String, b: String, body: (List<String>) -> String): String {
        if (asJson) return shared(a, b, body = body)
        if (propertyRead(a) != null || propertyRead(b) != null) readsCompared = true
        return sharedSum(a, b, keyed = true) { sides ->
            // What each side stands for, where it is bound under a name: see [doubleFree].
            // Only while the body is written: a name is bound again for another value elsewhere.
            val bound = sides.zip(listOf(a, b)).filter { (side, value) -> side != value && side !in boundSides }
            bound.forEach { (side, value) -> boundSides[side] = value }
            try {
                sides.fold(body(sides)) { sql, side -> direct(sql, side) }
            } finally {
                bound.forEach { (side, _) -> boundSides -= side }
            }
        }
    }

    /** The value each name [sharedCompared] binds a side under stands for, so a value the statement writes is known by it. */
    private val boundSides = mutableMapOf<String, String>()

    /**
     * Whether a comparison reads a property by its own path (see [sharedCompared]): the statement is then not rewritten by
     * Oracle's JSON table transformation (see [planned]), which read the reads of one node's properties together, and lost
     * them where a quantifier's subquery, bound as a comparison's side, read them: `all(x IN [1] WHERE p.born > 1962) = true`
     * was null for each person (the spec's "Quantifiers of null"), and right with the hint, or with the property taken out
     * as JSON first.
     */
    private var readsCompared = false

    /**
     * Whether an item of a list is read by its place, a path's `$i` passed in (see [element]): the statement is then not
     * rewritten by Oracle's JSON table transformation (see [planned]), which read the item, its kind and the list's size
     * from a stored column by one `JSON_TABLE` and lost the value passed in: `MATCH (n:Kept) RETURN labels(n)[0]` was
     * null, and so was `WITH labels(n) AS ls RETURN ls[0]` and `labels(n)[$i]`, where `head(labels(n))`, of a path with
     * no variable, and `labels(n)[-1]`, whose index was bound apart, gave the label (drivine4j#784). Seen on Oracle 23.26
     * (gvenzl/oracle-free 23); the hint, or the column taken out as JSON first, gave the label. Only a query that reads the
     * graph's tables is hinted so: one that reads none has no stored column to lose it from.
     */
    private var readsByPlace = false

    /**
     * Whether two values are compared as JSON, as [jsonEquals] and [ordered] compared them before #389: in a statement that
     * writes and in the step of a `reduce()`, which run as PL/SQL. There a CLOB read from an unwound row's JSON closed the
     * session (ORA-03113), where the JSON was refused (ORA-40180) and the session stayed open: `UNWIND $items AS t MERGE (n {a:
     * t.a})` with a text past 32 KB, `CypherWriteContract`'s "a text past 32 KB from an unwound parameter…". So a text past
     * 32 KB is refused there, as before.
     */
    private val asJson get() = procedural || folding

    /**
     * As JSON, but where either is a text past 4,000 bytes, or empty, which a `VARCHAR2` doesn't hold: then two texts as
     * [textOrder] compares them, and a text is equal to no value of another kind, and is compared with SQL's null, a property
     * that isn't there, as null. `=` of JSON refuses a value past about 32 KB,
     * a text among them, whatever the other is (ORA-40180, #389): `n.bio = 'abc'` failed where one node's bio was so long. Each
     * is read as a `VARCHAR2` first, and its kind only where that is null. A list or a map that holds a long text is compared as
     * JSON, and refused. Each side is read more than once, so a long one is bound, as [sharedCompared] binds it.
     *
     * Beside a value the statement writes (see [written]), as beside one it is given (see [givenEquals]), only the other side is
     * tested, and two such values are compared as JSON: tested on both sides, `list = list` of a few hundred literal items,
     * compared item by item, was about four times the SQL it had been (#476).
     *
     * Neither holds NaN, which is equal to nothing (#409): Oracle's JSON finds a `BINARY_DOUBLE` NaN equal to itself. Two values
     * that are equal as JSON hold NaN only where both do, so one side is tested, and neither beside a literal, which holds none
     * (see [nanFree]).
     *
     * Two numbers are compared by their keys, not as JSON, which compares them through a decimal `NUMBER` (see [valuesEqual]).
     */
    override fun jsonEquals(x: String, y: String) = jsonEquals(x, y, oneNaNFree = false)

    /**
     * [jsonEquals], where [oneNaNFree] says one side holds no NaN, and so neither is tested for it; where not [numbers], one
     * side is known to be no number, and no number key is read ([valuesEqual]); and where [small], one side is a number from -2^53
     * to 2^53 or no number, beside which the doubles alone decide ([numbersEqual]). Where not [containers], one side is known to
     * be no list or map, so the two are not compared as lists or maps are ([containersEqual]).
     */
    private fun jsonEquals(x: String, y: String, oneNaNFree: Boolean, numbers: Boolean = true, small: Boolean = false, containers: Boolean = true): String {
        fun guarded(equal: String, json: String) = if (oneNaNFree) equal else notNaN(equal, json)
        // Beside a value of one kind the statement writes, which may be bound under another name below, no list or map is equal.
        val lists = containers && listOf(x, y).none { writtenScalar(boundSides[it] ?: it) == true }
        fun scalarsEqual(a: String, b: String, held: Boolean = lists) = when {
            numbers -> valuesEqual(a, b, small, held)
            !held || writtenScalar(a) == true || writtenScalar(b) == true -> "$a = $b"
            else -> containersEqual(a, b, scalars = writtenScalar(a) == null && writtenScalar(b) == null)
        }
        if (asJson || written(x) && written(y)) {
            if (oneNaNFree || nanFree(x) || nanFree(y)) return scalarsEqual(x, y)
            return sharedCompared(x, y) { (a, b) -> guarded(scalarsEqual(a, b), a) }
        }
        if (written(x) || written(y)) {
            val (other, value) = if (written(y)) x to y else y to x
            if (writtenScalar(value) == false) return sharedCompared(other, value) { (a, b) -> if (nanFree(value)) oneSided(a, b, equal = scalarsEqual(a, b)) else guarded(oneSided(a, b, equal = scalarsEqual(a, b)), b) }
            // Beside a value of one kind, a list or a map is not equal, and isn't compared as JSON, which refuses one that holds a
            // text past 32 KB.
            return sharedCompared(other, value) { (a, b) -> oneSided(a, b, containers = false, equal = scalarsEqual(a, b)) }
        }
        return sharedCompared(x, y) { (a, b) ->
            // Read as VARCHAR2s, both are of one kind, no list or map.
            guarded("CASE WHEN ${short(a)} IS NOT NULL AND ${short(b)} IS NOT NULL THEN ${scalarsEqual(a, b, held = false)} " +
                "WHEN ${kind(a)} = 'string' AND ${kind(b)} = 'string' THEN ${clobOrder(a, "=", b)} " +
                "WHEN ${kind(a)} IS NULL OR ${kind(b)} IS NULL THEN NULL WHEN ${kind(a)} = 'string' OR ${kind(b)} = 'string' THEN FALSE ELSE ${scalarsEqual(a, b)} END", a)
        }
    }

    /**
     * [jsonEquals], but where [given] is a number, a truth value, or a text of 1 to 4,000 bytes, which is read as a `VARCHAR2`:
     * then only the other side is tested (see [oneSided]), and beside a value the statement writes (see [written]), neither. A
     * property read from the store is not null as JSON, and so needs no test of its own. Where [given] is or holds NaN, as
     * [jsonEquals] (#409). A number given is compared by its keys ([numbersEqual]), a text or a truth value as JSON, and a list
     * or a map as [containersEqual] compares it, in a statement that writes and a `reduce()`'s step too.
     */
    override fun givenEquals(x: String, y: String, given: Any): String {
        if (holdsNonFinite(given, encoder, Double::isNaN)) return jsonEquals(x, y)
        // A whole number from 2^53 on, a float or an integer, by the exact key an index holds a number by: Oracle compares a NUMBER
        // with a binary double as a double, so 2^53 + 1 was equal to the float 2^53 (#161). Below it, every integer is a double's.
        val past = (given as? Double)?.let { it == kotlin.math.floor(it) && kotlin.math.abs(it) >= EXACT_DOUBLES } ?: (given is Long && (given >= EXACT_DOUBLES || given <= -EXACT_DOUBLES))
        if (!asJson && past) {
            // Long max and the float 2^63, which Neo4j finds equal (see exactOf), have keys of their own: each is equal to the other's too.
            val other = when (given) {
                Long.MAX_VALUE -> "'d' || TO_CHAR(${LONG_BOUND}D)"
                is Double -> "'$LONG_MAX_TEXT'".takeIf { given == LONG_BOUND.toDouble() }
                else -> null
            }
            return sharedCompared(x, y) { (a, b) ->
                val key = if (other == null) "= ${OracleSql.valueKey(b)}" else "IN (${OracleSql.valueKey(b)}, $other)"
                "(${OracleSql.valueClass(a)} = ${OracleSql.valueClass(b)} AND ${OracleSql.valueKey(a)} $key)"
            }
        }
        // A number by its keys (see numbersEqual), and a text or a truth value as JSON, which compares them as Cypher does.
        val equal = if (given is Number) { a: String, b: String -> if (decimalExact(a) && decimalExact(b)) "$a = $b" else numbersEqual(a, b, small(given), containers = false) }
            else { a: String, b: String -> "$a = $b" }
        val container = given is List<*> || given is Map<*, *>
        if (asJson && !container) return equal(x, y)
        if (!readShort(given)) {
            // A list or a map given whose numbers are all integers holds no double: it is not tested for one ([containersEqual]).
            if (integral(given)) givenIntegral += y
            try {
                // In a statement that writes and a reduce()'s step, as JSON, or by the store's function where JSON finds the two
                // equal and either holds a double, as beside a list or a map the statement writes (spec#537).
                return if (asJson) containersEqual(x, y, scalars = false)
                else jsonEquals(x, y, oneNaNFree = false, numbers = false, containers = container)
            } finally {
                givenIntegral -= y
            }
        }
        if (written(x)) return equal(x, y)
        return sharedCompared(x, y) { (a, b) -> oneSided(a, b, equal = equal(a, b)) }
    }

    /**
     * A property compared with a text of 1 to [SHORT_TEXT] bytes, a truth value or a whole number below 2^53 the statement gives,
     * outside a write: by [keyEquals], one read of the property that only a value of the given kind passes (#287). Where the
     * property is SQL's null or not there, it is null; and elsewhere false where that read finds nothing.
     */
    override fun comparesByKey(x: String, given: Any): Boolean =
        !asJson && propertyRead(x) != null && (given is String || given is Boolean || wholeNumber(given)?.let { it > -EXACT_DOUBLES && it < EXACT_DOUBLES } == true)

    /**
     * [given] as a long where it is a whole number held as one, a Long, an Int, a Short or a Byte, as a caller gives one (an
     * object manager's `priority = 1` is an Int), which `IndexKey.of` keys alike; else null. A float is not, even where whole.
     */
    private fun wholeNumber(given: Any): Long? = when (given) {
        is Long -> given
        is Int -> given.toLong()
        is Short -> given.toLong()
        is Byte -> given.toLong()
        else -> null
    }

    /**
     * Whether the property [x] is equal to the value of the class [kind] bound at [key], as Cypher compares them, three-valued:
     * the property read as that kind alone, `TYPE(STRICT)`, which reads a value of another kind, a list or a map
     * among them, as null; compared with the key; and where that read gives nothing, false unless the property is null or not there. Measured
     * over 250,000 rows, `state = 'open' AND priority = 1` took 50 ms so, against 137 ms as [oneSided] compares them and 45 ms
     * for layout 1's one read, which told no number from a text (#287). A list read by a path into it (`JSON_EXISTS` with
     * `PASSING`), in Oracle's lax mode, found `['open']` equal to `'open'` and the text `'1'` to the number 1.
     */
    override fun keyEquals(x: String, kind: String, key: String, given: Any): String? {
        val read = when (kind) {
            "string" -> "JSON_VALUE($x, '\$' RETURNING VARCHAR2($SHORT_TEXT) NULL ON ERROR TYPE(STRICT)) = $key"
            // A double nearer 0 than a NUMBER holds (1e-130) is read as a NUMBER as 0, and was equal to 0: compared with 0 as a
            // binary double, which holds it. A larger one isn't read as a NUMBER at all, and the kind's test finds it unequal. As
            // a binary double the read took 11 ms longer over 250,000 rows, so only 0 is compared so (#287).
            "number" -> if (wholeNumber(given) == 0L) "JSON_VALUE($x, '\$' RETURNING BINARY_DOUBLE NULL ON ERROR TYPE(STRICT)) = TO_BINARY_DOUBLE($key)"
                else "JSON_VALUE($x, '\$' RETURNING NUMBER NULL ON ERROR TYPE(STRICT)) = TO_NUMBER($key)"
            "boolean" -> "JSON_VALUE($x, '\$' RETURNING BOOLEAN NULL ON ERROR TYPE(STRICT)) = ($key = 'true')"
            else -> return null
        }
        // A property read by its own path, as [sharedCompared] reads one: the statement keeps its hint (#415).
        readsCompared = true
        return "COALESCE($read, CASE WHEN NVL(${kind(x)}, 'null') <> 'null' THEN FALSE END)"
    }

    /**
     * Whether the JSON value [a] is equal to [b], a value that is no text, or a text read as a `VARCHAR2`: as [equal] compares
     * them, by default [valuesEqual], where [a] is read as a `VARCHAR2` too or is no text; else [a] is a text that is longer, or
     * empty, and not equal.
     */
    private fun oneSided(a: String, b: String, containers: Boolean = true, equal: String = valuesEqual(a, b)) = "CASE WHEN ${shortOrNoText(a, containers)} THEN $equal ELSE FALSE END"

    /**
     * Whether the JSON value [json] is read as a `VARCHAR2`, a text of 1 to [SHORT_TEXT] bytes, or is no text; SQL's null is no
     * text. Where not [containers], a list or a map doesn't pass either: beside a value of one kind it is not equal.
     */
    private fun shortOrNoText(json: String, containers: Boolean = true) =
        "${short(json)} IS NOT NULL OR NVL(${kind(json)}, 'null') ${if (containers) "<> 'string'" else "NOT IN ('string', 'array', 'object')"}"

    /**
     * Where each of [items] is null or read as a `VARCHAR2` (see [givenEquals]), whether a value is read as one too, or is no
     * text: then each item is compared with it as [givenItemMatches] compares them, and where it is a text that isn't,
     * it is longer than any of them, or empty, and in none. Tested once for the value, beside the `EXISTS` over the items, and
     * not in each item's comparison: over 20,000 rows `n.name IN ['n1', 'n2', 'n3']` took 8.8 ms so, against 14.4 ms with
     * the test in each item's comparison (#475). Not where an item is NaN, which a plain equality finds equal to itself: each
     * item is then compared as [jsonEquals] compares them, which finds NaN equal to nothing (#409).
     */
    override fun givenItemsTest(items: List<Any?>): ((String) -> String)? =
        if (asJson || !items.all { it == null || readShort(it) && !holdsNonFinite(it, encoder, Double::isNaN) }) null else { value -> "(${shortOrNoText(value)})" }

    /** Not in a statement that writes, nor in the step of a `reduce()`, which compare as before (see [asJson]). */
    override val givenItemsDecided get() = !asJson

    /**
     * An item and the value compared as JSON's text, each as `JSON_SERIALIZE` writes it, which is the same for two values equal
     * as JSON: as [givenItemsTest] has it, each item is null, a number, a truth value or a short text, and the value one of
     * those or a text too long to be any. Compared as JSON, Oracle 23.26.4 unnested the `EXISTS` of an `IN` over a value a
     * `WITH` binds into a join it sorts or groups by that JSON, and failed for a stored text past 32 KB (ORA-40180,
     * liberation-data/drivine-cypher-spec#512). As text, no JSON is sorted, and a value whose text is past 4,000 bytes is null
     * and equal to no item, as none is that long. Not where an item's text could be: its characters each escaped, as
     * `\u0000`, with its quotes, past [SHORT_TEXT] bytes; nor where an item is an infinity, or a text `JSON_SERIALIZE` writes
     * NaN or one as (`"Nan"`, `"Inf"`, `"-Inf"`): a text and a float it wrote alike would be equal. Over 20,000 rows, `IN` of 3 and of 1,000 texts took as long as
     * compared as JSON on 23.26.3, and on 23.26.4 too, and the two agreed on numbers (`1` and `1.0`, `-0.0` and `0`, `1e20`,
     * `0.1`), truth values, texts that escape and null, in `IN`, `NOT IN` and over a `WITH`, but not on a number past 2^53, which
     * is compared by [numbersEqual]. Where not as text, a number among the items is compared by [numbersEqual] too, as JSON finds
     * 1e-200 equal to 0 (drivine-cypher-spec#309).
     */
    override fun givenItemMatches(item: String, value: String, items: List<Any?>) = when {
        // As text, the float 2^53 was the stored integer 2^53 + 1 and not the integer 2^53 (writes.yaml, "An integer and a float
        // near 2^53, compared exactly"): a number past 2^53 among them is compared by its keys.
        items.any { it is Number && !small(it) } -> numbersEqual(item, value, small = false, containers = false)
        items.any { it is String && (it.length * 6 + 2 > SHORT_TEXT || it in NON_FINITE_TEXTS) || holdsNonFinite(it, encoder) } ->
            if (items.any { it is Number }) numbersEqual(item, value, small = true, containers = false) else super.givenItemMatches(item, value, items)
        else -> "JSON_SERIALIZE($item RETURNING VARCHAR2($SHORT_TEXT)) = JSON_SERIALIZE($value RETURNING VARCHAR2($SHORT_TEXT) NULL ON ERROR)"
    }

    /**
     * As [jsonEquals], but where none of [items] is NaN, neither side is tested for it: the item holds none, and two values
     * equal as JSON hold NaN only where both do. Tested, a stored text past 32 KB was taken out as JSON (#475).
     */
    override fun givenItemEquals(item: String, value: String, items: List<Any?>) =
        jsonEquals(item, value, oneNaNFree = items.none { holdsNonFinite(it, encoder, Double::isNaN) }, containers = items.any(::container))

    /** Whether [item], an item of a list the statement writes or is given, is a list or a map, to which alone a list or a map is equal. */
    private fun container(item: Any?) = item is List<*> || item is Map<*, *>

    /** [equal], a comparison of [json] with a value, but false where [json] is or holds NaN, which is equal to nothing (#409). */
    private fun notNaN(equal: String, json: String) = "($equal AND NOT ${holdsNaN(json)})"

    /**
     * Whether [json] is a literal the statement writes ([literalJson]), or a list or a map it makes of them, which hold no NaN:
     * Cypher writes none, and a float literal past a double's range is refused. Tested for NaN, two list literals of a hundred
     * items, compared item by item, were half as long again (#476).
     */
    private fun nanFree(json: String): Boolean {
        if (!written(json) || json.contains("TO_BINARY_DOUBLE('NaN')")) return false
        // A list or a map the statement makes of literals alone: no word but its own and theirs outside a quoted text.
        val words = withoutLiterals(json).split(WRITTEN_SEPARATORS)
        return words.all { it.isEmpty() || it in WRITTEN_WORDS }
    }

    /** Whether the value [given] is a number, a truth value or a text of 1 to [SHORT_TEXT] bytes, which `JSON_VALUE` reads as a `VARCHAR2`. */
    private fun readShort(given: Any) =
        given is Number || given is Boolean || given is String && given.isNotEmpty() && org.drivine.cypher.text.JavaText.utf8(given).size <= SHORT_TEXT

    /**
     * Whether [json] is a value the statement writes that is no text, or a text of 1 to [SHORT_TEXT] bytes, which `JSON_VALUE`
     * reads as a `VARCHAR2`: a literal as [literalJson] writes it, a float among them, or a list or a map the statement makes
     * ([jsonArray], [jsonObject]), which is never SQL's null, whatever it holds, and is compared as JSON, as before. Beside it
     * the other side alone is tested (see [jsonEquals]), as beside a value the statement is given.
     */
    private fun written(json: String) = writtenScalar(json) != null

    /** Whether [json], where it is [written], is a value of one kind (true) or a list or a map (false); null where it isn't written. */
    private fun writtenScalar(json: String): Boolean? {
        if (json.startsWith("JSON('") && json.endsWith("')")) {
            // One literal, its quotes doubled: not two, `JSON('1') = JSON('2')`.
            val text = json.substring(6, json.length - 2)
            if (!text.replace("''", "").contains('\'')) {
                val value = runCatching { CypherJson.readTree(text.replace("''", "'")) }.getOrNull() ?: return null
                return when {
                    value.isContainerNode -> false
                    !value.isTextual || readShort(value.textValue()!!) -> true
                    else -> null
                }
            }
        }
        // A list or a map, one call whose parentheses close only at its end.
        if ((json.startsWith("JSON_ARRAY(") || json.startsWith("JSON_OBJECT(")) && json.endsWith(")") && balanced(json.substring(json.indexOf('(') + 1, json.length - 1))) return false
        return if (WRITTEN_FLOAT.matches(json)) true else null
    }

    /** As [ordered] where the statement does not make both sides integers. */
    override fun ordered(x: String, operator: String, y: String) = ordered(x, operator, y, numbers = true)

    /**
     * Two texts, as [textOrder] orders them: JSON ordered a text past 32 KB, read from the store on two rows or more, and
     * closed the session on the first run or a later one (ORA-03113, #389). Two numbers by their keys ([numbersOrdered]), as
     * Oracle's JSON orders them through a decimal `NUMBER`, which holds no double nearer 0 than 1e-130 or past 1e126 and rounds
     * an integer beside a float near 2^53 (drivine-cypher-spec#309); NaN, which Cypher orders with nothing, is false (#409).
     * Where they are not two numbers that may differ so ([numbers]), as two integers the statement makes, or beside a text or a
     * truth value, as JSON, which orders them exactly and reads each once. Two truth values as JSON. Its sides are bound, and a
     * property read by its own path, by [sharedCompared].
     */
    override fun ordered(x: String, operator: String, y: String, numbers: Boolean): String {
        val ordered = shared(x, y) { (a, b) -> if (numbers) numbersOrdered(a, operator, b) else "$a $operator $b" }
        return if (asJson) ordered else "CASE WHEN ${kind(x)} = 'string' THEN ${textOrder(x, operator, y)} ELSE $ordered END"
    }

    /**
     * Whether the JSON texts [x] and [y] stand as [operator] says, `=`, `<`, `>=`…: as `VARCHAR2`s where both are read so, which
     * compare by their bytes, so by their code points; else as CLOBs, by `DBMS_LOB.COMPARE`, which compares the whole of each,
     * a shorter one that starts the other first. An empty text, null as a CLOB, comes before any other. A CLOB is compared by
     * its UTF-16 units, so where either text is past 4,000 bytes, between two that first differ where one has a character past
     * U+FFFF and the other one from U+E000 to U+FFFF, the order is the other way round from Cypher's.
     */
    private fun textOrder(x: String, operator: String, y: String) =
        "CASE WHEN ${short(x)} IS NOT NULL AND ${short(y)} IS NOT NULL THEN ${short(x)} $operator ${short(y)} ELSE ${clobOrder(x, operator, y)} END"

    /**
     * Whether the JSON texts [x] and [y] stand as [operator] says, as CLOBs: see [textOrder]. Each is a CLOB by `TO_CLOB` too:
     * `JSON_VALUE(JSON('null'), '$' RETURNING CLOB)`, of a null a list writes, is a null of no type to `DBMS_LOB.COMPARE`, which
     * then matched more than one of its declarations (PLS-307).
     */
    private fun clobOrder(x: String, operator: String, y: String): String {
        val (cx, cy) = "TO_CLOB(JSON_VALUE($x, '\$' RETURNING CLOB))" to "TO_CLOB(JSON_VALUE($y, '\$' RETURNING CLOB))"
        return "NVL(DBMS_LOB.COMPARE($cx, $cy), SIGN(NVL(LENGTH($cx), 0) - NVL(LENGTH($cy), 0))) $operator 0"
    }

    /** The JSON [json] as a `VARCHAR2`, where it is a text of at most 4,000 bytes, a number or a truth value; else null. */
    private fun short(json: String) = "JSON_VALUE($json, '\$')"

    /**
     * A property's keys, read from the properties by its path, and a short value's, are read where it is; a long value's, and
     * one a subquery works out, are read of the column that carries it, as each key would write the value out again, and work
     * the subquery out again for each.
     */
    override fun carriesNumberKeys(json: String) =
        (propertyRead(json) ?: keptRead(json)) != null || json.length <= SHARED_ABOVE && !json.contains("SELECT", ignoreCase = true)

    override val keepsNumberKeys = true

    /** A property's, read by its path: read of the column after, they would read it through its text ([itemProperty]). */
    override fun carriesKeysAfter(json: String) = (propertyRead(json) ?: keptRead(json)) != null

    /**
     * The keys a number is compared, ordered and counted by (drivine-cypher-spec#309), where Oracle's JSON compares and sorts one
     * through a decimal `NUMBER`, which holds magnitudes from 1e-130 to about 1e126: so 1e-200 was equal to 0, 1e200 to -1e200,
     * and an integer beside a float near 2^53 was rounded. The double, [doubleKey], then the `NUMBER` where it is one, an
     * integer ([numberRead]), of which, with the double, [exactKey] is worked out. A property is read by its own path, once for
     * each key, from the stored properties: never from its value read through its text ([itemProperty]), which each read would
     * work out again (an order by such keys read so took twice as long and more, where read from the property it took 11 to 18%
     * longer than JSON's order). Where [json] is no number, both are null. A group and a `DISTINCT` compare a value that may be a
     * number by them too ([groupedValue], [distinctKeys]; drivine-cypher-spec#547), a `UNION`'s rows ([unionKeys]), and
     * `collect(DISTINCT …)`'s items ([distinctItems]).
     */
    override fun numberKeys(json: String): List<String> {
        carriedKeys[json]?.let { return it }
        val (x, path) = propertyRead(json) ?: keptRead(json) ?: (json to "'\$'")
        return listOf(doubleKey(x, path), numberRead(x, path))
    }

    /**
     * The value at the path [path] of the JSON [json] as a `BINARY_DOUBLE`, which holds every double, NaN and the infinities
     * among them, and an integer as the double nearest it; null where it is no number, as `TYPE(STRICT)` reads a text or a
     * truth value, which Oracle's lax read would make a number of.
     */
    private fun doubleKey(json: String, path: String = "'\$'") = carried(json, path, 0)
        ?: idColumn(json, path)?.let { "TO_BINARY_DOUBLE($it)" } ?: "JSON_VALUE($json, $path RETURNING BINARY_DOUBLE NULL ON ERROR TYPE(STRICT))"

    /** The column a query carries the key at [index] of [json] in ([carriedKeys]), where [path] reads it whole. */
    private fun carried(json: String, path: String, index: Int) = if (path != "'\$'") null else carriedKeys[json]?.get(index)

    /**
     * The key column [json] is the id of, `JSON_SCALAR(n3.nid)`, as `id()` and `elementId()` give it, where [path] reads it
     * whole: its keys are read of the column, a `NUMBER`. Read with `JSON_VALUE` of `JSON_SCALAR` of a column of the graph's
     * tables, the statement gave no rows on Oracle (23.26), `RETURN k.node = elementId(c)` among them, where the same read
     * of a value an unwound row holds gave the right ones (drivine-cypher-spec#309).
     */
    private fun idColumn(json: String, path: String) = if (path != "'\$'") null else ID_COLUMN.matchEntire(json)?.groupValues?.get(1)

    /**
     * What tells numbers apart that [doubleKey] finds equal: an integer past 2^53, held as a `NUMBER`, less the double nearest
     * it, worked out exactly ([OracleSql.wholeNumber]); 0 for any other number, and for a value that is no number. Two numbers with one double differ only where
     * one is such an integer, as a double past 2^53 is a whole number and any integer to 2^53 is a double's. Not the double
     * read as a `NUMBER`, which Oracle does not make exactly: it reads the double 2^53 as 9007199254740993 (see [OracleSql.indexKey]).
     * The number is read as a `NUMBER` where it is one ([numberRead]); its double is [doubleKey]'s, which a `NUMBER` read so is.
     */
    private fun exactKey(json: String, path: String = "'\$'", equality: Boolean = false): String {
        carried(json, path, 1)?.let { n -> return exactOf(n, carried(json, path, 0)!!, equality) }
        // The value bound where it is long, not its number's read, which a property's path would bind for each row.
        return shared(json) { (x) -> exactOf(numberRead(x, path), doubleKey(x, path), equality) }
    }

    override val rereadsOneRowLists get() = true

    /**
     * `x IN list` of a list a `WITH` of one row binds, read again ([rereadsOneRowLists]), as two conditions, so Oracle joins
     * the list's items to the rows once, as a hashed semi-join: Oracle joins a subquery so only where each condition between
     * it and the row is a plain comparison, and [jsonEquals]'s comparison is not one. `MATCH (n:T) WITH collect(n.k) AS ks
     * MATCH (m:T) WHERE m.k IN ks` took 979 s over 10,000 nodes read so with that comparison, and takes 0.22 s; 1.1 s over
     * 50,000 (drivine-cypher-spec#528).
     *
     * The first is an `EXISTS` of the items' [rereadKeys] equal to the value's, each key with `=`. The keys of a number, a
     * text of 1 to 4,000 bytes and a truth value are equal where Cypher finds the two equal, and only there: measured against Neo4j, pair by pair,
     * for 1 and 1.0, -0.0 and 0.0, integers past 2^53 beside the floats near them, texts past 4,000 bytes and texts that differ
     * only in how an accented letter is written. A list, a map, a temporal value, a text past 4,000 bytes or empty, and NaN
     * are of the kind `h`, and of the items only one, written beside them, is: so every such value but NaN passes the first,
     * and the second, today's `EXISTS` of the row's own list ([beside]), compares it, as before; a number, a short text or a
     * truth value is never read by it. NaN, whose double is equal to none of the items', fails the first, as it is in no list;
     * JSON's null is of the kind `z`, which no item is.
     */
    override fun rereadMembership(items: String, item: String, value: String, beside: () -> String): String {
        val (x, path) = propertyRead(value) ?: (value to "'\$'")
        val (kind, double, exact, text) = rereadKeys(x, path)
        val keyed = rereadKeys(item, "'\$'").let { (k, d, e, t) ->
            "SELECT $k AS k, $d AS d, $e AS e, $t AS t FROM $items WHERE $k IN ('n', 's', 'b') UNION ALL SELECT 'h', 0D, 0, '0' FROM DUAL"
        }
        // HASH_SJ: without it Oracle joined the rows to the items' keys made distinct, each row with each key, and the
        // statement above took 74 s over 10,000 nodes; with it, a hashed semi-join, 0.22 s. Not to be taken away as noise.
        return "(EXISTS (${predicateQuery("SELECT /*+ HASH_SJ */ 1 FROM ($keyed) rk WHERE rk.k = $kind AND rk.d = $double AND rk.e = $exact AND rk.t = $text")})" +
            " AND ($kind <> 'h' OR ${beside()}))"
    }

    /**
     * The keys of the JSON value at the path [path] of [json] that [rereadMembership] compares with `=` alone, each read of the
     * value itself, as a join compares no key a subquery reads ([shared]): its kind, `n` a number, `s` a text, `b` a truth
     * value, `z` null and `h` any other value and NaN; its double ([doubleKey]), plus `0D`, so -0.0 is 0.0, and 0 where it is
     * none; its [exactOf] for `=`, which tells an integer past 2^53 from the double nearest it, 0 where it is none; and a text or a
     * truth value as a `VARCHAR2`, which compares them exactly, by their bytes, and `'0'` for any other value. Not as JSON,
     * which `=` refuses past about 32 KB (ORA-40180, #389): a text past 4,000 bytes, or empty, which no `VARCHAR2` holds, is of
     * the kind `h`, and compared by [rereadMembership]'s `EXISTS` of the row's own list, as before.
     */
    private fun rereadKeys(json: String, path: String): List<String> {
        val type = "JSON_VALUE($json, ${path.dropLast(1)}.type()')"
        val double = doubleKey(json, path)
        val short = "JSON_VALUE($json, $path)"
        val kind = "CASE WHEN $type = 'number' THEN 'n' WHEN $type IN ('double', 'float') THEN CASE WHEN $double IS NAN THEN 'h' ELSE 'n' END " +
            "WHEN $type = 'string' THEN CASE WHEN $short IS NULL THEN 'h' ELSE 's' END WHEN $type = 'boolean' THEN 'b' WHEN $type = 'null' OR $type IS NULL THEN 'z' ELSE 'h' END"
        val text = "NVL(CASE WHEN $type IN ('string', 'boolean') THEN $short END, '0')"
        return listOf(kind, "NVL($double + 0D, 0D)", exactOf(numberRead(json, path), double, equality = true), text)
    }

    /**
     * [exactKey] of the `NUMBER` [n] ([numberRead]) and the double [d] ([doubleKey]) of one value, read already. Where
     * [equality], for `=` alone, the float 2^63 is keyed as Long max is, -1 (Long max less its double, 2^63): Neo4j finds the
     * two equal, as it casts the float to a long to compare it with one past 2^53, and the cast saturates there; a float past
     * 2^63, `1e19`, it finds equal to no integer, and keyed 0 it is equal to none (drivine-cypher-spec#595). Not where the two
     * are ordered: Neo4j orders Long max before the float 2^63, as this key without it does, though it finds them equal.
     */
    private fun exactOf(n: String, d: String, equality: Boolean = false): String {
        val saturated = if (equality) "WHEN $n IS NULL AND $d = $LONG_BOUND THEN -1 " else ""
        return "CASE WHEN ABS($n) > $EXACT_DOUBLES THEN $n - (${OracleSql.wholeNumber(d)}) ${saturated}ELSE 0 END"
    }

    /**
     * That the double [d] ([doubleKey]) is a whole number from 2^53 to 2^63, either sign: the doubles an integer past 2^53 may
     * be equal to, or round to, and so the only numbers whose `NUMBER` need be read to tell them apart. 2^53 is among them, as
     * 2^53 + 1 rounds to it, and so is 2^63, past a long's range, as 2^63 - 1 rounds to it. Each such double is worked out
     * exactly ([OracleSql.wholeNumber]); NaN,
     * which Oracle orders past every number, and the infinities are not among them, nor is a value that is no number.
     */
    private fun pastExactDoubles(d: String) = "ABS($d) >= $EXACT_DOUBLES AND ABS($d) <= $LONG_BOUND"

    /**
     * The keys that tell the numbers apart that the JSON [json] may be, written out, as nothing is bound under an aggregate or
     * in a `GROUP BY` (ORA-22818): its double ([doubleKey]), then, only where that double is a whole one past 2^53
     * ([pastExactDoubles]), its exact key ([exactOf]), so the `NUMBER` is read of no other value. Null, both, where [json] is
     * no number. Equal for two numbers that are equal in Cypher: an integer and a float of one value, 1 and 1.0, the integer
     * 2^53 and the float 2^53; apart for any two that are not, which Oracle's JSON, compared through a decimal `NUMBER`, found
     * equal: 1e200 and -1e200, 1e-200 and 0, the integer 2^53 + 1 and the float 2^53 (drivine-cypher-spec#547).
     */
    private fun exactNumberKeys(json: String) =
        groupedNumberKeys(json).let { (d, n) -> listOf(d, "CASE WHEN ${pastExactDoubles(d)} THEN ${exactOf(n, d)} END") }

    /**
     * A value that may be a number grouped by its value alone: a number by its [exactNumberKeys], any other value by its JSON,
     * which is null for a number. Grouped by its JSON, which Oracle compares through a decimal `NUMBER`, 1e200, -1e200 and 1e300
     * were one group, and so were 1e-200, 1e-140 and 0; and beside its keys, the JSON still kept the float 2^53, which Oracle
     * writes as 9007199254740993, apart from the integer 2^53 (drivine-cypher-spec#547). So the value is no key of its group,
     * and is read of it ([groupedItem]). A value the statement knows to be no such number, an integer, a text, a list, is
     * grouped by its JSON alone, as before; so is one whose keys are not read cheaply ([carriesNumberKeys]), a long value
     * worked out in the query or one a subquery works out, which each key would write out again: keyed, `RETURN DISTINCT` of
     * three texts added grew past 280,000 characters, and a group of `i % 2` beside a list of temporal values to twice its size.
     */
    override fun groupedValue(json: String) = if (!carriesNumberKeys(json)) null else numberItem(json, null).first

    /**
     * An item grouped by its value ([groupedValue]), which is no key of its group, worked out of its keys and of its group: a
     * value that is no number is its JSON, the first key; a number is the least `NUMBER` of its group where any is one, an
     * integer, and else its double, each as JSON, so each keeps the kind it is stored as. Read so, no JSON is aggregated:
     * as the least JSON of its group, `MIN(…) KEEP (…)`, a group or a `DISTINCT` of 250,000 properties took 15 times as long,
     * and this, a third as long as grouped by the JSON (drivine-cypher-spec#547). A group of the integer 2^53 and the float
     * 2^53 is the integer; NaN and the infinities are the doubles they are; SQL's null is null.
     */
    override fun groupedItem(json: String) = if (!carriesNumberKeys(json)) json else numberItem(json, null).second

    /**
     * A group, a `DISTINCT` and `count(DISTINCT …)` key a list or a map that may hold a number by its numbers' values, as a `UNION`
     * and `collect(DISTINCT …)` do ([containerKeys]): grouped by its JSON, which Oracle compares through a decimal `NUMBER`,
     * `[1.0e-200]` was one group with `[0]`, and `{a: 1.0e200}` with `{a: -1.0e200}` (drivine-cypher-spec#587). Not in a
     * statement that writes, nor in the step of a `reduce()` ([asJson]), which key such values by their JSON, as before.
     */
    override val groupsContainers get() = !asJson

    /** The names of the sources [containerKeyView] made, whose `v` a group of a list or a map reads ([groupedContainer]). */
    override val viewsContainerKeys get() = groupsContainers

    /**
     * A value an order term works out after a group or a `DISTINCT` that may be a number, long or worked out by a subquery, is
     * worked out once for each row in a query of its own that Oracle merges into none (`NO_MERGE`), and sorted by that column
     * and the number keys read of it ([numberKeys]), as an item carried out is: sorted by its JSON alone, which Oracle compares
     * through a decimal `NUMBER`, `ORDER BY l[0]` after `count(*)` put 1e200 before 1e-200 and 0, where its keys, read of the
     * value itself, would write it out again for each (drivine-cypher-spec#597). In a statement that writes too, whose number
     * keys sort such a value as they sort an item.
     */
    override fun sortValueView(json: String, alias: String) = "LATERAL (SELECT /*+ NO_MERGE */ $json AS v FROM DUAL) $alias"

    override val viewsSortValues get() = true

    private val keyViews = mutableSetOf<String>()

    /**
     * The list or the map [json] worked out once for each row, `v`, beside its text as [containerKeys] reads it, `e`, and that
     * text with each double Oracle writes exactly unwrapped, `t`, each in a query of its own that Oracle merges into none
     * (`NO_MERGE`): each mention of the value's text worked it out again, and written out over the value, the nine of the key
     * made a `DISTINCT` of 250,000 lists three times as long as of their JSON, a `count(…)` of it six times; read of this source,
     * a fifth less and a quarter more (drivine-cypher-spec#587).
     */
    override fun containerKeyView(json: String, alias: String): String {
        keyViews += alias
        val text = "${alias}t"
        val value = "${alias}v"
        return "LATERAL (SELECT /*+ NO_MERGE */ $text.v, $text.e, ${exactDoublesUnwrapped("$text.e")} AS t FROM (" +
            "SELECT /*+ NO_MERGE */ $value.v, ${extendedText("$value.v", LONG_TEXT)} AS e FROM (" +
            "SELECT /*+ NO_MERGE */ $json AS v FROM DUAL) $value) $text) $alias"
    }

    /**
     * The keys of a list or a map, [json], that a group, a `DISTINCT` and `count(DISTINCT …)` keep apart as Neo4j does: read of
     * the source [containerKeyView] made, as [containerKeys] has them; else, a column worked out already, its text's SHA-256
     * ([containerHash]), and past 32,767 bytes its JSON, as before.
     */
    override fun groupedContainer(json: String): List<String> =
        if (keyView(json) != null) containerKeys(json).toList()
        else listOf(containerHash(json), "CASE WHEN ${extendedText(json, LONG_TEXT)} IS NULL THEN $json END")

    /** The source [containerKeyView] made whose `v` [json] reads, or null where it reads none. */
    private fun keyView(json: String) = json.removeSuffix(".v").takeIf { json.endsWith(".v") && it in keyViews }

    /** A list or a map of its group: the least JSON of the group, each of which its keys find equal ([groupedContainer]). */
    override fun groupedContainerItem(json: String) = "MIN($json)"

    /**
     * A value that may be a number, and, where [container], a list or a map, as a value of a kind the statement doesn't know may
     * be: as [groupedValue] keys it, and a list or a map by its text's SHA-256 too ([containerHash]), beside the JSON a value that
     * is no number is keyed by. So `[1.0e-200]` is apart from `[0]` (drivine-cypher-spec#587); a scalar's kind alone is asked
     * again, which took a group of 250,000 properties a tenth as long again.
     */
    override fun groupedValue(json: String, container: Boolean): List<String>? {
        val keys = groupedValue(json) ?: return null
        return if (!container) keys else keys + "CASE WHEN ${kind(json)} IN ('array', 'object') THEN ${containerHash(json)} END"
    }

    /**
     * The SHA-256 of the list or the map [x]'s text as [containerKeys] reads it, each double Oracle writes exactly unwrapped: null
     * past 32,767 bytes, where [x] is compared as JSON, as before. Its text mentioned once, as each mention worked it out again;
     * hashed whatever its length, not kept as it is up to 4,000 bytes, as that mentions it three times (drivine-cypher-spec#587).
     * Oracle's `STANDARD_HASH` of null is the empty text's, no null, which no list's or map's text is: so that hash is null here,
     * or `count(DISTINCT …)` counted one more where any value was no list or map, or was past 32,767 bytes.
     */
    private fun containerHash(x: String) = hashOfText(extendedText(x, LONG_TEXT))

    /** [containerHash] of a list's or a map's [text], as [extendedText] writes it. */
    private fun hashOfText(text: String) =
        "NULLIF(STANDARD_HASH(REGEXP_REPLACE($text, '$EXACT_DOUBLE_MEMBER', '\\1'), 'SHA256'), HEXTORAW('$EMPTY_SHA256'))"

    /**
     * `count(DISTINCT …)` of a list or a map that may hold a number, each counted once by its numbers' values ([containerHash]),
     * and past 32,767 bytes by its JSON, as before: counted by its JSON, `[1.0e-200]` and `[0]` were one (drivine-cypher-spec#587).
     * Read of the source [containerCountView] made, where [counted] is its `v`: its hash `h` and its text `e`, worked out there.
     */
    override fun containerCount(json: String, counted: String): String {
        val view = counted.removeSuffix(".v").takeIf { counted.endsWith(".v") && it in countViews }
            ?: return "(count(DISTINCT ${containerHash(counted)}) + count(DISTINCT CASE WHEN ${extendedText(counted, LONG_TEXT)} IS NULL THEN $counted END))"
        return "(count(DISTINCT $view.h) + count(DISTINCT CASE WHEN $view.e IS NULL THEN $view.v END))"
    }

    private val countViews = mutableSetOf<String>()

    /**
     * The list or the map [json] that `count(DISTINCT …)` counts ([containerCount]) worked out once for each row, `v`, beside its
     * text as [containerKeys] reads it, `e`, and the SHA-256 of that text with each double Oracle writes exactly unwrapped, `h`,
     * as [containerHash] has it, each in a query of its own that Oracle merges into none (`NO_MERGE`), as [containerKeyView]
     * works a group's out: so the aggregate reads columns, where Oracle allows no subquery (ORA-22818), which such a key may
     * come to hold (drivine-cypher-spec#587).
     */
    override fun containerCountView(json: String, alias: String): String {
        countViews += alias
        val text = "${alias}t"
        val value = "${alias}v"
        return "LATERAL (SELECT /*+ NO_MERGE */ $text.v, $text.e, ${hashOfText("$text.e")} AS h FROM (" +
            "SELECT /*+ NO_MERGE */ $value.v, ${extendedText("$value.v", LONG_TEXT)} AS e FROM (" +
            "SELECT /*+ NO_MERGE */ $json AS v FROM DUAL) $value) $text) $alias"
    }

    /**
     * The keys of the JSON [item], which may be a number, as [groupedValue] has them, and the item worked out of its group, as
     * [groupedItem] has it: a number the `NUMBER` of the first row of its group by the place [first] where it is one, or else the
     * double, and where none is seen, the least `NUMBER` of the group ([GROUPED_ITEM]). A value that is no number, a list or a
     * map among them, is keyed by its JSON, as before, and is that key. The JSON of an aggregate is never put beside the key or
     * `JSON_SCALAR`'s: Oracle refuses such a `COALESCE` (ORA-00932, JSON incompatible with JSON).
     */
    private fun numberItem(item: String, first: String?): Pair<List<String>, String> {
        val (d, n) = groupedNumberKeys(item)
        val other = "CASE WHEN $d IS NULL THEN $item END"
        val keys = listOf(other) + exactNumberKeys(item)
        val number = firstOf(n, first)
        val shown = "COALESCE($other, CASE WHEN $d IS NOT NULL THEN CASE WHEN $number IS NOT NULL THEN JSON_SCALAR($number) ELSE JSON_SCALAR($d) END END)"
        return keys to shown
    }

    /**
     * A `DISTINCT` of a value that may be a number keeps its rows distinct by its value ([groupedValue]), as a group does, not by
     * its JSON ([distinctByValue]); where no order is seen, as a `GROUP BY` of its items ([distinctGrouped]).
     */
    override val distinctByValue = true

    override val distinctGrouped = true

    /**
     * The double and the `NUMBER` of a value a `DISTINCT` keeps by its value in an order seen ([numberKeys]), read where the value
     * is, by a property's path: the query that numbers and groups the rows reads them as the keys carried beside it
     * ([carriedKeys]), and works the item out of them ([groupedItem]). The `NUMBER` is read only where the value is one.
     */
    override fun distinctKeys(json: String) = if (groupedValue(json) == null) emptyList() else groupedNumberKeys(json)

    /**
     * Of a row whose items may be numbers ([numbers]), or lists or maps that hold one ([containers]), each such item by its value
     * ([unionItem]), of a row of several the item at its place, and any other item by its JSON: not by the result, whose JSON
     * compares a number through a decimal `NUMBER`, and so found 1e-200 equal to 0 (drivine-cypher-spec#315) and the integer
     * 2^53 apart from the float 2^53, which it reads as 9007199254740993 (drivine-cypher-spec#547), and kept `[1.0e-200]` once
     * with `[0]` (drivine-cypher-spec#582). Any other row by its result, as before.
     */
    override fun unionKeys(result: String, items: Int, numbers: List<Boolean>, containers: List<Boolean>): List<String> =
        unionKeys(result, items, numbers, containers) { null }

    /**
     * [unionKeys], each item that is a list or a map ([containerKeys]) read of the source [view] makes of it, which works its text
     * out once for each row ([containerKeyView]): not an item that may be a number too, a value of a kind the statement doesn't
     * know, mostly no list, whose source of its own took a group of 250,000 scalars twice as long (drivine-cypher-spec#598).
     */
    override fun unionKeys(result: String, items: Int, numbers: List<Boolean>, containers: List<Boolean>, view: (String) -> String?): List<String> {
        val keyed = containersKeyed(containers, items)
        if (numbers.none { it } && keyed.none { it }) return listOf(result)
        return (0 until items).flatMap { i ->
            val item = if (items == 1) result else itemAt(result, i)
            unionItem((if (keyed[i] && !numbers[i]) view(item) else null) ?: item, numbers[i], keyed[i], null).first
        }
    }

    /**
     * A `UNION` whose items may be lists or maps keyed by their numbers' values ([containerKeys]) numbers its rows, and keeps each
     * group's first as it is: its keys leave the JSON out, and the first row's JSON read of each group, `MIN(…) KEEP (…)`, took
     * five times as long over 250,000 lists as numbered, which took less than grouping by the JSON, as before (drivine-cypher-spec#582).
     */
    override fun unionNumbered(containers: List<Boolean>) = containersKeyed(containers, containers.size).any { it }

    /**
     * Of each of [items] items, whether it is keyed as a list or a map by its numbers' values ([containerKeys]): where [containers]
     * says it may be one, but not in a statement that writes, nor in the step of a `reduce()` ([asJson]), which compare such
     * values as JSON, as before.
     */
    private fun containersKeyed(containers: List<Boolean>, items: Int) = (0 until items).map { i -> !asJson && containers.getOrElse(i) { false } }

    /**
     * Of a group of rows its [unionKeys] find equal, the first row's, by its place [first], or any where none is seen: of one item,
     * worked out of its keys ([numberItem]), so no JSON is aggregated; of several, the result of the first, as before.
     */
    override fun unionResult(result: String, first: String?, numbers: List<Boolean>) = when {
        numbers.none { it } -> result
        numbers.size > 1 -> firstOf(result, first)
        else -> numberItem(result, first).second
    }

    /** The value [value] of the first row of a group by its place [first], or where none is seen, the least. */
    private fun firstOf(value: String, first: String?) = if (first == null) "MIN($value)" else firstRow(value, first)

    override fun firstRow(value: String, first: String) = "MIN($value) KEEP (DENSE_RANK FIRST ORDER BY $first)"

    /**
     * The keys a `UNION` or `collect(DISTINCT …)` keeps the JSON [item] once by, and what it gives of each group, by the place
     * [first]: where it may be a number ([number]), its [numberItem], as a group keys and works one out; where it is a list or a
     * map ([container]), its [containerKeys]; where it may be either, a value of a kind the statement does not know, each where
     * it is one, a number's JSON key null where it is a list or a map; else its JSON, a key, given as it is. What is given of a
     * group is read only where no item is a list or a map, whose rows are numbered ([unionNumbered]).
     */
    private fun unionItem(item: String, number: Boolean, container: Boolean, first: String?): Pair<List<String>, String> = when {
        container && number -> {
            val d = groupedNumberKeys(item).first()
            val isContainer = "${kind(item)} IN ('array', 'object')"
            val (text, _) = containerKeys(item)
            listOf("CASE WHEN $d IS NULL AND ${kind(item)} NOT IN ('array', 'object') THEN $item END") + exactNumberKeys(item) +
                listOf("CASE WHEN $isContainer THEN $text END", "CASE WHEN $isContainer AND ${extendedText(item, LONG_TEXT)} IS NULL THEN $item END") to
                numberItem(item, first).second
        }
        container -> containerKeys(item).toList() to item
        number -> numberItem(item, first)
        else -> listOf(item) to item
    }

    /**
     * The keys a list or a map, the JSON [x], is kept once by in a `UNION` or `collect(DISTINCT …)`, each number in it by its
     * value, as Neo4j compares them: its text as `JSON_SERIALIZE(… ORDERED EXTENDED)` writes it, a map's keys in order and each
     * double as `{"${'$'}numberDouble":…}`, with each double whose text is exact written as the number it is
     * ([exactDoublesUnwrapped]), so `[1.0]` is `[1]`, `[1.0e-200]` stays `[1E-200]` apart from `[0]`, and `{a: 1.0e200}` apart
     * from `{a: -1.0e200}`. Its JSON, compared through a decimal `NUMBER`, found those equal (drivine-cypher-spec#582). Of a
     * text up to 4,000 bytes, the text; past that, its SHA-256, `h` and its hex, which no text of a value begins with; past
     * 32,767 bytes, where the text is null (`NULL ON ERROR`), the JSON, as before, the second key, null for any other value,
     * which Oracle refuses to compare past about 32 KB (ORA-40180), as it did before:
     * that length is the text's before its doubles are unwrapped, so a list of 2,000 floats, past it, is kept apart from the
     * list of the integers equal to them, whose text is not (`writes.yaml`, its step `except: [oracle]`). A whole double from 2^53 (`1.0e18`, the float 2^53) stays written as a double, as Oracle writes some of those inexactly,
     * the float 2^53 as 9007199254740993: so a list holding one is kept apart from one holding the integer equal to it, as
     * NaN and the infinities, which plain text writes as texts (`"Nan"`), stay doubles. No function is declared: one that
     * walked each value (`JSON_ELEMENT_T`) made a `UNION` of 250,000 lists 14 times as long, where this is as long as the
     * JSON's comparison. A map's keys that begin with `$` are held escaped (`$$`), so no map is written as a double is.
     */
    private fun containerKeys(x: String): Pair<String, String> {
        // Read of the source [containerKeyView] made, which worked its text out once for the row.
        keyView(x)?.let { view -> return shortOrHashed("$view.t") to "CASE WHEN $view.e IS NULL THEN $view.v END" }
        return shortOrHashed(exactDoublesUnwrapped(extendedText(x, LONG_TEXT))) to "CASE WHEN ${extendedText(x, LONG_TEXT)} IS NULL THEN $x END"
    }

    /** The text [text] of a list or a map as a key: as it is up to 4,000 bytes, and past that its SHA-256, `h` and its hex ([containerKeys]). */
    private fun shortOrHashed(text: String) =
        "CASE WHEN LENGTHB($text) <= $SHORT_TEXT THEN CAST($text AS VARCHAR2($SHORT_TEXT)) ELSE 'h' || RAWTOHEX(STANDARD_HASH($text, 'SHA256')) END"

    /** The JSON [x] as extended JSON's text of at most [bytes] bytes, a map's keys in order, or null where it is longer: see [containerKeys]. */
    private fun extendedText(x: String, bytes: Int) = "JSON_SERIALIZE($x RETURNING VARCHAR2($bytes) ORDERED EXTENDED NULL ON ERROR)"

    /**
     * The extended JSON text [s] with each double that Oracle writes exactly written as the number it is, `{"${'$'}numberDouble":0.5}`
     * as `0.5`: each below 2^53 in magnitude, a whole one of up to 16 digits ([BELOW_2P53_OF_16]), with a fraction or a negative
     * exponent, its text as plain JSON writes it, and an integer's. Read only where [s] holds a double.
     */
    private fun exactDoublesUnwrapped(s: String) =
        "CASE WHEN INSTR($s, '$EXTENDED_DOUBLE') = 0 THEN $s ELSE REGEXP_REPLACE($s, '$EXACT_DOUBLE_MEMBER', '\\1') END"

    /**
     * The value at the path [path] of [json] as the `NUMBER` it is, where it is a `NUMBER` (an integer, not a double); else null:
     * see [exactKey]. Its kind is asked first, apart, and the value read only where it is a number,
     * as an earlier form caused an Oracle server crash (ORA-00600): see OracleNumberKeyPathsTest.
     */
    private fun numberRead(json: String, path: String) = idColumn(json, path)
        ?: "CASE WHEN JSON_VALUE($json, ${path.dropLast(1)}.type()') = 'number' THEN JSON_VALUE($json, $path RETURNING NUMBER NULL ON ERROR TYPE(STRICT)) END"

    /**
     * The properties and the path of [json] where it is a property read through its text, as [itemProperty] reads one
     * ([keptText]): so its [numberKeys] are read from the properties by the path, not from that text.
     */
    private fun keptRead(json: String): Pair<String, String>? {
        // Where rows are grouped, such a value is a group's key as it is: its keys are read of it (see groupedTerms).
        if (groupedTerms) return null
        if (!json.startsWith(KEPT_HEAD)) return null
        var keep = json.indexOf(KEPT_KEEP)
        while (keep > 0) {
            val props = json.substring(KEPT_HEAD.length, keep)
            val close = SqlText.scanQuoted(json, keep + KEPT_KEEP.length, '\'', SqlText.Escape.DOUBLED)
            if (close > 0) {
                val path = json.substring(keep + KEPT_KEEP.length, close)
                if (keptText(props, path) == json) return props to path
            }
            keep = json.indexOf(KEPT_KEEP, keep + 1)
        }
        return null
    }

    /**
     * Whether the JSON values [a] and [b] are equal, numbers as Cypher compares them: by their keys ([numberKeys]), not as JSON.
     * Any other two as JSON. Where [small], one is a number from -2^53 to 2^53, or NaN or an infinity, beside which the doubles
     * alone decide: no integer past 2^53 has its double. NaN is equal to itself as a `BINARY_DOUBLE`: each caller tests for it,
     * as [jsonEquals] does, where both sides may hold it. Each side is read more than once, so a long one is bound ([shared]).
     * Where either is no number, as JSON; but two lists or maps, where [containers] says both may be, by [containersEqual], which
     * compares the numbers in them so too (#315).
     */
    private fun numbersEqual(a: String, b: String, small: Boolean = false, containers: Boolean = true): String = shared(a, b) { (x, y) ->
        val (dx, dy) = doubleKey(x) to doubleKey(y)
        // Null where either is no number, a double read of no other value (TYPE(STRICT)): the two are then compared as JSON.
        val equal = if (small) "$dx = $dy" else "$dx = $dy AND ${exactKey(x, equality = true)} = ${exactKey(y, equality = true)}"
        "COALESCE($equal, ${if (containers) containersEqual(x, y, scalars = true) else "$x = $y"})"
    }

    /**
     * Whether the JSON values [a] and [b] are equal, as [numbersEqual] compares them; but as JSON alone where either is a text
     * or a truth value the statement writes, which is no number, and by [containersEqual] where either is a list or a map it
     * writes.
     */
    private fun valuesEqual(a: String, b: String, small: Boolean = false, containers: Boolean = true) = when {
        writtenScalar(a) == true && writtenNumberless(a) || writtenScalar(b) == true && writtenNumberless(b) -> "$a = $b"
        writtenScalar(a) == false || writtenScalar(b) == false -> if (containers) containersEqual(a, b, scalars = false) else "$a = $b"
        // Two numbers written, each 0 or of a magnitude a decimal NUMBER holds exactly enough to tell doubles apart, and short of
        // 2^53: as JSON, which compares them so, as before.
        decimalExact(a) && decimalExact(b) -> "$a = $b"
        // Beside a number written, the other is a list or a map only where the two are not equal, which JSON finds.
        else -> numbersEqual(a, b, small = small || writtenSmall(a) || writtenSmall(b), containers = containers && !written(a) && !written(b))
    }

    /**
     * Whether the JSON values [x] and [y] are equal, where both may be lists or maps (and where [scalars], values of one kind
     * too, which are compared as JSON), with each number in them compared as Cypher compares numbers (#315): JSON compares
     * one through a decimal `NUMBER`, which holds no double nearer 0 than 1e-130 or past 1e126, so `[1.0e-200] = [0]`,
     * `{a: 1.0e-200} = {a: 0}` and `[1.0e200] = [-1.0e200]` were true. Compared as JSON first, which finds two values unequal only
     * where Cypher does: a number it finds unequal to another differs from it in its decimal, so in its double too, and two of
     * one kind are otherwise compared as Cypher compares them (`1` and `1.0`, `-0.0` and `0` are equal). Where JSON finds them
     * equal and neither holds a double, its answer is exact, as every number in them is a decimal; where one does (extended
     * JSON writes it as `{"${'$'}numberDouble": …}`), by the function the store keeps, or where it keeps none by the same,
     * [NULLS_EQUAL], the query declares ([walkedEqual]): it walks the two and compares each pair of
     * numbers by its double and exact key, as [numbersEqual] does, and is null where a pair holds a null and none differs. So
     * the function runs only for two values JSON finds equal that hold a double. A value the statement writes of literals
     * alone, with no float, holds none, and is not tested for it.
     *
     * In a statement that writes, and in the step of a `reduce()` ([asJson]), whose queries call no function the query
     * declares, by the store's alone (spec#537), and null where a side that may hold a double is SQL's null, which no caller
     * there tests for first; where the store has none there, and in a fragment, whose SQL the library writes and declares none
     * in, as JSON alone, as before.
     */
    private fun containersEqual(x: String, y: String, scalars: Boolean): String {
        if (fragmentary || asJson && !nullsEqualStored) return "$x = $y"
        val tested = listOf(x, y).filter { !doubleFree(it) }
        if (tested.isEmpty()) return "$x = $y"
        val walked = walkedEqual(x, y)
        // In a write and a reduce()'s step no caller tests a side for SQL's null first, as a property that isn't there is: null,
        // as JSON gives, where the test for a double, null too, fell through to TRUE (`n.none IN $p`, `n.none = $p`).
        val unknown = if (asJson) "WHEN ${tested.joinToString(" OR ") { "$it IS NULL" }} THEN NULL " else ""
        // Two equal values of one kind, as no list or map is, hold no double where JSON compares them (see numbersEqual).
        val scalar = if (scalars) "WHEN ${kind(x)} NOT IN ('array', 'object') THEN TRUE " else ""
        return "CASE WHEN NOT ($x = $y) THEN FALSE $unknown${scalar}WHEN ${tested.joinToString(" OR ") { holdsDouble(it) }} THEN $walked ELSE TRUE END"
    }

    /**
     * [x] and [y] walked by [nullsEqualFunction], which compares their numbers as Cypher does: the store's ([nullsEqualName])
     * where it has it, the one a statement that writes and the step of a `reduce()` ([asJson]) can call, as their queries call
     * no function the query declares (spec#537); where it has none, the same, [NULLS_EQUAL], the query declares, once however
     * often it is called, and again where a compile only to see gave its declaration back. 1 where they are equal, 0 where
     * they differ, null where a pair holds a null and none differs, compared with 1.
     */
    private fun walkedEqual(x: String, y: String): String {
        if (nullsEqualStored) {
            callsStoredNullsEqual = true
            return "($storedNullsEqual($x, $y) = 1)"
        }
        declare(nullsEqualFunction(NULLS_EQUAL))
        return "($NULLS_EQUAL($x, $y) = 1)"
    }

    /** Whether the JSON [json] is or holds a double, by its text as extended JSON writes it: see [containersEqual]. */
    private fun holdsDouble(json: String) = "INSTR(JSON_SERIALIZE($json RETURNING CLOB EXTENDED), '$EXTENDED_DOUBLE') > 0"

    /**
     * Whether [json] holds no double: a value the statement writes of literals alone, with no float among them ([nanFree]), or
     * one it is given whose numbers are all integers ([givenIntegral]).
     */
    private fun doubleFree(json: String): Boolean = json in givenIntegral || boundSides[json]?.let(::doubleFree) == true ||
        nanFree(json) && "TO_BINARY_DOUBLE" !in withoutLiterals(json)

    /** The JSON of a value given that [givenEquals] compares, while it does, where its numbers are all integers ([integral]). */
    private val givenIntegral = mutableSetOf<String>()

    /** Whether each number in [value], a value given, at any depth, is an integer, which the store holds as a decimal `NUMBER`. */
    private fun integral(value: Any?): Boolean = when (value) {
        is List<*> -> value.all(::integral)
        is Map<*, *> -> value.values.all(::integral)
        is Number -> wholeNumber(value) != null
        else -> value == null || value is String || value is Boolean
    }

    /**
     * Whether [json] is a number the statement writes that JSON compares as Cypher does: 0, or from 1e-129 to 2^53 in magnitude,
     * which a decimal `NUMBER` holds, with every digit that tells two such doubles apart.
     */
    private fun decimalExact(json: String): Boolean {
        val value = if (WRITTEN_FLOAT.matches(json)) json.substringAfter("('").substringBefore("')").toDoubleOrNull()
            else writtenLiteral(json)?.takeIf { it.isNumber }?.doubleValue()
        return value != null && (value == 0.0 || kotlin.math.abs(value) >= 1e-129 && kotlin.math.abs(value) < EXACT_DOUBLES)
    }

    /** Whether [json] is a value the statement writes that is no number: a list or a map, a text or a truth value. */
    private fun writtenNumberless(json: String): Boolean = when (writtenScalar(json)) {
        false -> true
        true -> writtenLiteral(json)?.isNumber == false
        null -> false
    }

    /** Whether [json] is a number the statement writes from -2^53 to 2^53 (see [small]). */
    private fun writtenSmall(json: String): Boolean {
        if (WRITTEN_FLOAT.matches(json)) return small(json.substringAfter("('").substringBefore("')").toDoubleOrNull())
        return writtenLiteral(json)?.takeIf { it.isNumber }?.let { small(it.doubleValue()) } == true
    }

    /** The value of [json] where it is one literal as [literalJson] writes it, `JSON('…')`. */
    private fun writtenLiteral(json: String) =
        if (json.startsWith("JSON('") && json.endsWith("')")) runCatching { CypherJson.readTree(json.substring(6, json.length - 2).replace("''", "'")) }.getOrNull() else null

    /**
     * Whether [number] is from -2^53 to 2^53, NaN or an infinity: beside it two numbers' doubles alone decide, as no integer past
     * 2^53, the one kind of number whose double tells it from another apart by less than it is, has the same double.
     */
    private fun small(number: Any?): Boolean = when (number) {
        is Double -> number.isNaN() || number.isInfinite() || kotlin.math.abs(number) < EXACT_DOUBLES
        is Float -> small(number.toDouble())
        is Number -> wholeNumber(number)?.let { it > -EXACT_DOUBLES && it < EXACT_DOUBLES } ?: false
        else -> false
    }

    /**
     * Whether the JSON numbers [a] and [b] stand as [operator] says, `<`, `>=`…, by their keys ([numberKeys]): the doubles,
     * and where they are equal, what tells an integer past 2^53 apart. NaN is ordered against nothing, so false (#409). Two
     * values that are no numbers, truth values, as JSON. Each side is read more than once, so a long one is bound ([shared]).
     */
    private fun numbersOrdered(a: String, operator: String, b: String): String = shared(a, b) { (x, y) ->
        val (dx, dy) = doubleKey(x) to doubleKey(y)
        "CASE WHEN $dx IS NULL OR $dy IS NULL THEN $x $operator $y WHEN $dx <> $dy THEN ($dx $operator $dy AND $dx IS NOT NAN AND $dy IS NOT NAN) " +
            "ELSE (${exactKey(x)} $operator ${exactKey(y)} AND $dx IS NOT NAN) END"
    }

    /**
     * Beside a number written or given from -2^53 to 2^53, NaN or an infinity ([small]): by the doubles alone, which decide there,
     * and only where the other is a number too, read so as `TYPE(STRICT)` reads no other value; null where it is no number, as
     * Cypher orders no two values of two kinds. NaN is ordered against nothing, so false (#409). Null beside any other value,
     * which [ordered] compares.
     */
    override fun orderedPast(x: String, operator: String, y: String, left: Any?, right: Any?): String? {
        if (!(left is Number && small(left) || right is Number && small(right))) return null
        return sharedCompared(x, y) { (a, b) ->
            val (da, db) = doubleKey(a) to doubleKey(b)
            "CASE WHEN $da IS NOT NULL AND $db IS NOT NULL THEN ($da $operator $db AND $da IS NOT NAN AND $db IS NOT NAN) END"
        }
    }

    /**
     * As [jsonEquals], each number written from -2^53 to 2^53 ([small]), beside which the doubles alone decide; where no item is
     * a list or a map, none is compared as one ([containersEqual]).
     */
    override fun writtenItemEquals(item: String, value: String, items: List<Any?>) =
        jsonEquals(item, value, oneNaNFree = false, small = items.all { it !is Number || small(it) }, containers = items.any(::container))

    /** As [jsonEquals], but with no number key read, beside a value that is no number. */
    override fun numberlessEquals(x: String, y: String) = jsonEquals(x, y, oneNaNFree = false, numbers = false)

    /** As [numberlessEquals], beside a text or a truth value, which no list or map is equal to: as JSON, as before. */
    override fun numberlessScalarEquals(x: String, y: String) = jsonEquals(x, y, oneNaNFree = false, numbers = false, containers = false)

    /** As JSON, which compares two integers exactly, and reads each once (see [numbersEqual]). */
    override fun integerEquals(x: String, y: String, otherwise: () -> String) = "$x = $y"

    /**
     * Each value once, a number by its keys ([numberKeys]), read where the value is, written out as nothing is bound under an
     * aggregate: any other value as JSON, a number by its double, and an integer past 2^53 by the `NUMBER` it is, each read once
     * for each row. A number whose double is a whole one past 2^53 ([pastExactDoubles]) is counted by the `NUMBER` it is, an
     * integer's read and a double's worked out of it ([OracleSql.wholeNumber]), so such an integer and the double equal to it
     * are counted once (drivine-cypher-spec#547); the `NUMBER` is read of no other. NaN, equal to nothing, is counted each time
     * (drivine4j#558), where a double, which Oracle finds equal to itself, would count it once: a property's, and any where the
     * statement is given or works out NaN ([bareNaN]). Else, as of an item of a stored list, a NaN is counted once, as
     * `collect(DISTINCT …)` keeps it, as before (writes.yaml, "MERGE of a null or NaN property").
     */
    override fun distinctCount(json: String, counted: String) = distinctCount(json, counted, container = false)

    /**
     * As [distinctCount], and where [container], of a value of a kind the statement doesn't know, a list or a map counted by its
     * numbers' values ([containerCount]), not by its JSON, which counted `[1.0e-200]` and `[0]` once (drivine-cypher-spec#587).
     */
    override fun distinctCount(json: String, counted: String, container: Boolean): String {
        val (d, n) = groupedNumberKeys(json)
        val isContainer = "${kind(json)} IN ('array', 'object')"
        val others = if (!container) "count(DISTINCT CASE WHEN $d IS NULL THEN $counted END)"
            else "count(DISTINCT CASE WHEN $d IS NULL AND NVL(${kind(json)}, 'null') NOT IN ('array', 'object') THEN $counted END) + " +
                containerCount(json, "CASE WHEN $isContainer THEN $counted END").removeSurrounding("(", ")")
        // A NaN apart where it is a property's, or the statement is given or works out NaN ([bareNaN]); else once.
        val apart = (propertyRead(json) ?: keptRead(json)) != null || bareNaN(counted) != null
        val big = pastExactDoubles(d)
        val doubles = if (apart) "CASE WHEN $d IS NAN OR $big THEN NULL ELSE $d END" else "CASE WHEN $big THEN NULL ELSE $d END"
        return "($others + count(DISTINCT $doubles) + " +
            "count(DISTINCT CASE WHEN $big THEN COALESCE($n, ${OracleSql.wholeNumber(d)}) END)" +
            "${if (apart) " + count(CASE WHEN $d IS NAN THEN 1 END)" else ""})"
    }

    /**
     * The properties and the path of [json] where it is a property as [propertyOf] reads it, `JSON_QUERY(props, '$.a' RETURNING
     * JSON)`, the path a literal whose quotes are doubled. The properties are what is before the last `, '$` from which the
     * path's literal closes just before ` RETURNING JSON)`, on one line, as the regex `JSON_QUERY\((.+), ('\$…') RETURNING
     * JSON\)` read them; and their parentheses must close each other. The literal is read by [SqlText.scanQuoted], not by a
     * regex, which recursed on a long or quote-heavy key (drivine-cypher-spec#258).
     */
    private fun propertyRead(json: String): Pair<String, String>? {
        if (!json.startsWith(READ_HEAD) || !json.endsWith(READ_TAIL)) return null
        val close = json.length - READ_TAIL.length
        // A regex's `.` reads no line break, so the properties end before the first.
        var limit = READ_HEAD.length
        while (limit < json.length && json[limit] !in LINE_BREAKS) limit++
        var comma = json.lastIndexOf(READ_PATH, minOf(limit, close - READ_PATH.length))
        while (comma > READ_HEAD.length) {
            if (SqlText.scanQuoted(json, comma + 2, '\'', SqlText.Escape.DOUBLED) == close + 1) {
                val properties = json.substring(READ_HEAD.length, comma)
                return if (balanced(properties)) properties to json.substring(comma + 2, close + 1) else null
            }
            comma = json.lastIndexOf(READ_PATH, comma - 1)
        }
        return null
    }

    /** Whether [sql]'s parentheses outside its literals close each other: so it is the one argument, not two calls. */
    private fun balanced(sql: String): Boolean {
        var depth = 0
        var quoted = false
        for (c in sql) {
            when {
                c == '\'' -> quoted = !quoted
                quoted -> {}
                c == '(' -> depth++
                c == ')' -> if (--depth < 0) return false
            }
        }
        return depth == 0 && !quoted
    }

    /** Whether the texts [texts] gives its body are CLOBs: see [scalar], [startsWith], [endsWith], [containsText], [split], [replaceText] and [reversedText], which read them otherwise. */
    private var long = false

    override fun isTruth(json: String) = "${kind(json)} = 'boolean'"

    override fun boolOf(json: String) = shared(json) { (x) -> "CASE WHEN ${kind(x)} = 'boolean' THEN JSON_VALUE($x, '$' RETURNING BOOLEAN) END" }

    override fun float(sql: String) = "TO_BINARY_DOUBLE($sql)"

    override fun jsonArray(items: List<String>) =
        if (items.isEmpty()) "JSON('[]')" else "JSON_ARRAY(${items.joinToString(", ")} NULL ON NULL RETURNING JSON)"

    /** Its kind read once by [kind]; within its `'object'` branch the tag is read by its key alone, as [tagKind] tests the kind first. */
    override fun conditionRead(json: String, maps: Boolean) = shared(json) { (x) ->
        "CASE ${kind(x)} WHEN 'boolean' THEN JSON_VALUE($x, '$' RETURNING BOOLEAN) WHEN 'array' THEN CASE WHEN ${listSize(x)} > 0 THEN TRUE ELSE FALSE END " +
            (if (maps) "WHEN 'object' THEN CASE WHEN JSON_VALUE($x, '\$.\"\$t\"') IS NULL THEN TRUE END " else "") + "END"
    }

    /**
     * Of an object alone: Oracle's path is lax, and reads the key `$t` of a list's items, so a list that holds a temporal value
     * was taken for that value's tag, and a duration added to it as to the value (#161).
     */
    override fun tagKind(json: String) = shared(json) { (x) -> "CASE WHEN JSON_VALUE($x, '\$.type()') = 'object' THEN JSON_VALUE($x, '\$.\"\$t\"') END" }

    override fun tagText(json: String) = "JSON_VALUE($json, '\$.v')"

    override fun tagKey(json: String) = "JSON_VALUE($json, '\$.s')"

    override fun jsonObject(entries: List<Pair<String, String>>) =
        if (entries.isEmpty()) "JSON('{}')"
        else "JSON_OBJECT(${entries.joinToString(", ") { (key, value) -> "${literal(key)} VALUE $value" }} NULL ON NULL RETURNING JSON)"

    override fun withEntries(json: String, entries: List<Pair<String, String>>) =
        if (entries.isEmpty()) json else "JSON_TRANSFORM($json, ${entries.joinToString(", ") { (key, value) -> "SET ${OracleSql.path(key)} = $value" }})"

    /**
     * The node's property read as the labelled index over its label holds it, [OracleSql.labelled], equal to the [value]'s
     * text, for each label the pattern names for it: Oracle had no such test, so even a parameter's value was compared only
     * as JSON, inside a `CASE`, which no index answers, and a node found by a property was found by reading every node of
     * the label (#617).
     */
    override fun indexedEquality(property: String, value: String, of: IndexedProperty?): String? = labelledEquals(of, value)

    /**
     * Not an empty text, nor one past [SHORT_TEXT] bytes, which the index's `JSON_VALUE` reads as null: see [readShort]. A
     * temporal value is held, by its tag's kind and key. Nor Long max or the float 2^63, which Neo4j finds equal ([exactOf]), whose
     * index keys are another's (the one's digits, the other's `d` and its digits): the index's test of the one key would leave the
     * other out of the answer (drivine-cypher-spec#595); the comparison finds both ([givenEquals]).
     */
    override fun indexHolds(given: Any) = Temporal.ofValue(given) != null ||
        readShort(given) && given != Long.MAX_VALUE && !(given is Double && given == LONG_BOUND.toDouble())

    /**
     * As [indexedEquality], for a value of any kind: `JSON_VALUE` gives a number's text as Oracle holds the number, so `1` and
     * `1.0` are the same text. A list has no text, and neither does the property a list is in the labelled index, which holds
     * none: it is let through, to be compared as JSON, so no list a node holds is left out (#617). Oracle reads no index
     * beside that `OR`, so where the value is known to be no list or map ([scalar]) it is left out.
     */
    override fun indexedEqualityOfAny(property: String, value: String, of: IndexedProperty?, scalar: Boolean, numbers: Boolean): String? {
        val labelled = labelledEquals(of, value) ?: return null
        if (scalar) return labelled
        // The value let through by its key's null is let through only for a node of each label the index is read for, as the
        // index's own columns are null for any other: a library reads that index's test as its label's, and tests the label
        // no more (drivine-cypher-spec#373). By the labels' text, as no index answers it, so Oracle reads no index over labels.
        val alias = of!!.props.removeSuffix(".props")
        val labels = indexedLabels(of)!!.joinToString(" AND ") { OracleSql.carriesLabel(alias, it) }
        return shared(value) { (x) -> "(${labelledEquals(of, x)} OR (${OracleSql.valueKey(x)} IS NULL AND $labels))" }
    }

    /**
     * Where no index answers the [property], the [rereadKeys] of it equal to the [value]'s, each with `=` alone, so that Oracle
     * joins the two by them, hashed: the comparison beside it, a `CASE` around a subquery, is no plain comparison, and Oracle
     * joined each row of the one with each of the other, `MATCH (a:T), (b:U) WHERE a.k = b.k` taking 104 s over 10,000 nodes
     * each (drivine-cypher-spec#602). Each pair of values the comparison finds equal has equal keys, and a list, a map, a
     * temporal value, a long or empty text and NaN are of one kind, `h`, with one key, so the test leaves out no row the
     * comparison keeps; and where either is null, which the comparison finds neither equal nor unequal, every key is null, so
     * the test is too, and `NOT` of the two together is null as the comparison's is. Only for two nodes' properties
     * ([joinedNodes]), which [hashJoin] has Oracle join by a hash: null for any other.
     */
    private fun joinedKeys(property: String, value: String): String {
        val (px, pp) = propertyRead(property)!!
        val (vx, vp) = propertyRead(value)!!
        fun keys(json: String, path: String) = rereadKeys(json, path).let { keys -> keys.map { "CASE WHEN ${keys[0]} <> 'z' THEN $it END" } }
        return keys(px, pp).zip(keys(vx, vp)).joinToString(" AND ", "(", ")") { (a, b) -> "$a = $b" }
    }

    /**
     * `USE_HASH` of the two nodes whose properties [joinedKeys] joins: Oracle estimates the rows of each as few and joined each
     * with each of the other, though their keys are each one side's (104 s over 10,000 nodes each, 0.14 s hashed;
     * drivine-cypher-spec#602). None where an index answers the property, which finds each row's by its key.
     */
    override fun hashJoin(property: String, value: String, of: IndexedProperty?): Pair<String, String>? =
        joinedNodes(property, value)?.let { (a, b) -> joinedKeys(property, value) to "USE_HASH($a $b)" }

    /** The aliases of two nodes, `n1` and `n2`, where [property] and [value] are a property of each ([propertyRead]); null else. */
    private fun joinedNodes(property: String, value: String): Pair<String, String>? {
        val (a, b) = listOf(property, value).map { json -> propertyRead(json)?.first?.let(NODE_PROPS::matchEntire)?.groupValues?.get(1) ?: return null }
        return if (a == b) null else a to b
    }

    /**
     * The labels of [of]'s node each of whose index over the property [labelledHeld] compares, so that each term it writes is
     * true only of a node with every one of them; null where there are none, as [labelledHeld] writes none.
     */
    private fun indexedLabels(of: IndexedProperty?): List<String>? {
        if (of == null || of.labels.isEmpty() || !of.props.endsWith(".props")) return null
        return of.labels.filter { (it to of.key) in indexedKeys }.ifEmpty { null }
    }

    override fun impliedLabels(of: IndexedProperty): List<String> = indexedLabels(of).orEmpty()

    override val indexKeyStore = org.drivine.cypher.api.Store.ORACLE

    /**
     * A value given as the statement compiles: the labelled indexes' class and key columns beside its class's word and its key,
     * bound once (#286), where written over the bound value ([labelledEquals]) each of the index's columns read the value again
     * in each branch of its `CASE`, 59 times for a lookup by id of a label with a range index and a uniqueness constraint.
     */
    override fun indexedKeyEquality(property: String, kind: String, key: String, of: IndexedProperty?): String? =
        labelledHeld(of, listOf(OracleSql.literal(kind), key))

    override fun indexAnswers(of: IndexedProperty?) = labelledHeld(of, emptyList()) != null

    /** A temporal value the statement works out: the labelled indexes' class and key columns beside its kind's word and its key. */
    override fun indexedTagEquality(property: String, kind: Temporal, key: String, of: IndexedProperty?): String? =
        labelledHeld(of, listOf("'${kind.function}'", if (binds(key)) "(SELECT $key FROM dual)" else key))

    /**
     * The [value]'s class and key ([OracleSql.valueClass], [OracleSql.valueKey]) equal to the property's, as [labelledHeld] reads it.
     * A long value, as `toLower($p)` is, is worked out in a query of its own beside each of the index's columns ([sharedBound]),
     * which Oracle reads once, as it reads a bound value: [shared] around the whole comparison would put the columns inside
     * that query, where no index is read, and a lookup by a lowercased copy read every node of the label (#238).
     */
    private fun labelledEquals(of: IndexedProperty?, value: String): String? {
        if (labelledHeld(of, emptyList()) == null) return null
        if (!binds(value)) return labelledHeld(of, listOf(OracleSql.valueClass(value), OracleSql.valueKey(value)))
        return labelledHeld(of, listOf(sharedBound(value) { (x) -> OracleSql.valueClass(x) }, sharedBound(value) { (x) -> OracleSql.valueKey(x) }))
    }

    /**
     * The class and the key [held] equal to the property [of] names, as each index a label of its node has over it holds
     * them: a uniqueness constraint's over the one property, where [indexKinds] says the label has one, as Oracle reads through
     * it; else a range index's labelled one, where it says the label has that. Where it says neither, both are written, as
     * before #306: on a node with the label and the property they are the same value, and Oracle reads through whichever index
     * is there. Only one is written where the kind is known, as Oracle evaluates the other's expressions over `props` as a
     * filter on each row the index gives: a lookup of 100 nodes by a range index took 4.18 ms on Oracle 23.26.4 so, and 1.37 ms
     * with the range index's alone (#306). Neither drops a node: the equality of the property itself is always written beside
     * it. Null where [indexedProperties] names no label of the node with an index over the property.
     */
    private fun labelledHeld(of: IndexedProperty?, held: List<String>): String? {
        val indexed = indexedLabels(of) ?: return null
        val alias = of!!.props.removeSuffix(".props")
        return indexed.joinToString(" AND ") { label ->
            val kinds = kindsByKey[label to of.key].orEmpty()
            val unique = OracleSql.uniqueIndex(alias, label, listOf(of.key), of.key)
            val range = OracleSql.labelledIndex(alias, label, of.key)
            val columns = when {
                org.drivine.cypher.api.IndexKind.UNIQUE in kinds -> unique
                org.drivine.cypher.api.IndexKind.RANGE in kinds -> range
                else -> range + unique
            }
            columns.zip(held + held).joinToString(" AND ") { (column, it) -> "$column = $it" }
        }
    }

    /**
     * A procedure's parameter is read from the text its parameters are bound as, each where it is read, and one that holds
     * a double as extended JSON (see [parameterText]) from its own text, as extended JSON. Oracle crashes the session
     * (ORA-07445 `ksmem_malloc`, then ORA-00600 `kghfrempty:ds`) where a statement run more than once reads a value past
     * 32 KB from JSON it parsed, a `JSON` variable or `JSON(… EXTENDED)` of all the parameters, and not from the text.
     */
    override fun propertyOf(json: String, key: String) =
        if (json == PARAMS && key in extendedParameters) "JSON(JSON_QUERY($PARAMS, ${OracleSql.path(key)} RETURNING CLOB) EXTENDED)"
        else "JSON_QUERY($json, ${OracleSql.path(key)} RETURNING JSON)"

    /**
     * A property returned or passed on by a `RETURN` or a `WITH`, read through its text: only the key is kept
     * (`JSON_TRANSFORM … KEEP`), written out as extended JSON, then read back from that text as extended JSON, so a float
     * that is a whole number stays a float.
     *
     * **A workaround for an Oracle server bug (#255), to be removed once Oracle fixes it.** Seen on Oracle 23.26.3
     * (gvenzl/oracle-free 23). Where a statement takes a string value past about 32 KB from a node's properties with
     * `JSON_QUERY(props, '$.a' RETURNING JSON)` over two or more rows, as the compiled SQL does and then feeds it on
     * (an outer `SELECT`, an `ORDER BY`, a `JSON_ARRAY`), the long value is written over the server process's heap and
     * the process dies: the client sees ORA-03113 (end-of-file on communication channel), and the alert log shows
     * ORA-00600 `[17114]` and `[kghfrh1]`, and ORA-07445 in `kghalo`, `kghsrch_new` or `kxsFreePages`, faulting at
     * `0x78787878787878`, the bytes of the string. One row doesn't crash it, nor 30,000 characters, nor a long list,
     * nor a map that holds the long string. A plain-SQL repro is in `docs/oracle-long-json-string-crash.md`.
     *
     * It costs about 2.4 to 3.8 times the plain read on short values: 100,000 rows of `RETURN n.name` took 493 ms against
     * 147 ms. Cheaper forms were tried and rejected: each crashed, read a CLOB column back as text (5.0 as 5), or, as a
     * `CASE` on `$.a.type()` or on the value's length that reads the properties twice, made Oracle drop the row's label
     * test and return nodes it had ruled out. Only an item that is the property itself is read so, and a property that is a
     * direct member of a list or a map an item is (`[n.i, n.a]`, `{a: n.a}`, `n {.a}`, `collect(n.a)`, `[x IN [n] | x.a]`): a
     * long text property read as such a member is routed so on Oracle, to avoid an Oracle server defect (#670). Any other
     * read of a stored value as JSON that may give a long text, beside a variable-length walk among them, takes the guarded
     * route the last pass, [finished], gives it, to avoid the same defect. Read so, a text past 32 KB still can't be sorted by, grouped by or made `DISTINCT`: Oracle refuses it
     * (ORA-40180), as it does any JSON that large, and the session stays open. A write's block is worked around too, where
     * it takes a text from the row it is writing: see [rowValue]; so is an unwound item's value an item gives: see [itemValue];
     * so is an item of a list read by its place: see [listItem]; and so is a property that is an argument of `coalesce()`:
     * see [coalescedProperty]; and so is a property of a value the statement works out, a node a function gives or a map: see
     * [valueProperty]; and so is a text `reverse()` gives, and the kind of a property it is given: see [reversedPieces] and
     * [reversedKind].
     *
     * To remove it, delete this override, so the item is read as [propertyOf] reads it, `JSON_QUERY … RETURNING JSON`,
     * once an Oracle release no longer crashes on the repro, and `CypherWriteOracleTest`'s "a property past 32 KB read on
     * two nodes" test still passes without it. `OracleItemPropertyTest`, which pins this SQL, goes with it.
     */
    override fun itemProperty(props: String, key: String) = keptText(props, OracleSql.path(key))

    /**
     * A property that is an argument of `coalesce()`, `coalesce(${'$'}p.q, n.a)`, by its kind, read by the property's own path: a
     * text of at most 4,000 bytes as a `VARCHAR2`, a longer one (and an empty one, null as a `VARCHAR2`) through its text as
     * [itemProperty] reads it, JSON's null as null, and anything else, or nothing, as JSON, as before.
     *
     * **A workaround for the Oracle bug of [itemProperty] (#459), to be removed with it.** Taken out as JSON, `CASE WHEN
     * JSON_VALUE(JSON_QUERY(n1.props, '$.a' RETURNING JSON), '$.type()') <> 'null' THEN JSON_QUERY(n1.props, '$.a' RETURNING
     * JSON) END`, a text past 32 KB closed the session over two rows or more (ORA-03113, and ORA-00600 `[kghfrempty:ds]` in
     * a write), on the first run of the statement or a later one: returned, passed on, measured, read by a text function,
     * of a node or of a relationship, beside a variable-length walk and in a write. A property of a map, or of a node a
     * function gives (`coalesce(m.a, …)`, `coalesce(head([n]).a, …)`), is read as [valueProperty] reads one, and one of an
     * unwound item as before. The `CASE` on the property's kind, which made Oracle drop a label test where an item read a
     * node's properties twice (see [itemProperty]), kept each one here, in a `WHERE` and beside another node's table
     * (`CypherQueryContract`'s "a text past 32 KB that coalesce() gives").
     * [itemProperty]'s form alone cost about twice the read it replaced on short texts; a short text read as a `VARCHAR2`
     * costs none: 20,000 rows of `RETURN coalesce(${'$'}p.q, n.name)` took 72 ms either way, and of `RETURN
     * toLower(trim(coalesce(${'$'}p.q, n.name)))` 93 ms against 109 ms.
     *
     * To remove it, delete this override with [itemProperty]'s, once an Oracle release no longer crashes on the repro in
     * `docs/oracle-long-json-string-crash.md`, and `CypherQueryOracleTest`'s "a text past 32 KB that coalesce() gives"
     * test still passes without it.
     */
    override fun coalescedProperty(props: String, key: String) = shared(props) { (p) ->
        val path = OracleSql.path(key)
        "CASE JSON_VALUE($p, ${OracleSql.path(key, ".type()")}) WHEN 'string' THEN COALESCE(JSON_SCALAR(JSON_VALUE($p, $path)), ${itemProperty(p, key)}) " +
            "WHEN 'null' THEN NULL ELSE JSON_QUERY($p, $path RETURNING JSON) END"
    }

    /**
     * A property of a value the statement works out, a node or a relationship a function or an index gives (`head([n]).a`,
     * `[n][0].a`, `last(ns).a`) or a map (`properties(n).a`, `head([properties(n)]).a`): as JSON, as before, by a path whose
     * filter leaves out a text past 4,000 characters, `'$.a?(@.type() != "string" || @.length() <= 4000)'`, and such a text
     * through its text, as [itemProperty] reads it. Where the value is long, it is bound in a subquery, and the property read
     * there by its own path.
     *
     * **A workaround for the Oracle bug of [itemProperty] (#531), to be removed with it.** Taken out as JSON, `JSON_QUERY(value,
     * '$.a' RETURNING JSON)`, a text past 32 KB closed the session over two rows or more (ORA-03113, or ORA-00600 `[17114]`),
     * on the first run of the statement or a later one: returned, passed on, measured, searched, compared, in a `WHERE` and
     * in an `ORDER BY`. A property of an unwound item, which `JSON_TABLE` takes out, is read as before, and so is a key of a
     * map that is itself a property (`n.m.a`), which [direct] reads from the map where a text function, a measure or a
     * comparison reads it, and elsewhere by its whole path from the properties, as [finished] routes it, as it routes a map
     * made of a long property and then read (`head([n {.a}]).a`), and `=` of a long property with a value that may hold a null
     * (`head([n]).a = n.a`) (#533, #534, #536). Read by its kind, as
     * [coalescedProperty] reads one, a property of a map a `WITH` passes on cost about 1.5 times the plain read on short
     * texts, as the map was worked out again for each of the reads; read so, 20,000 rows of `WITH properties(n) AS m RETURN
     * m.t` take as long as before.
     *
     * To remove it, delete this override with [itemProperty]'s, once an Oracle release no longer crashes on the repro in
     * `docs/oracle-long-json-string-crash.md`, and `CypherQueryOracleTest`'s "a text past 32 KB that is a property of a node,
     * a relationship or a map a function gives" test still passes without it.
     */
    override fun valueProperty(json: String, key: String) =
        if (propertyRead(json) != null) propertyOf(json, key)
        else shared(json) { (x) ->
            val short = OracleSql.path(key, "?(@.type() != \"string\" || @.length() <= $SHORT_TEXT)")
            "COALESCE(JSON_QUERY($x, $short RETURNING JSON), ${itemProperty(x, key)})"
        }

    /**
     * A value that a write takes from the row it is writing, to work out what it writes (`SET n.a = t.a`, `CREATE (:X {a:
     * t.a})`, `MERGE … SET n.a = t.a`, where `t` is an item of an unwound parameter): a text read with one path from the
     * row written out as text, anything else with that path from the row as JSON, as before.
     *
     * **A workaround for the Oracle bug of [itemProperty] (#309), to be removed with it.** The block crashed the session where
     * it took a text past 32 KB from the row, a `JSON` variable, with `JSON_QUERY(JSON_QUERY(cy_row, '$.v1' RETURNING JSON),
     * '$.a' RETURNING JSON)`, for each of two or more rows. Read as [itemProperty] reads a property, through
     * `JSON_TRANSFORM(cy_row, KEEP …)`, it crashed too; written out whole, `JSON_SERIALIZE(cy_row …)`, it didn't. A text is
     * read from text that isn't extended JSON, which has no float to keep; anything else is read as JSON, as before, so a map
     * of the row with a key as extended JSON's are (`{"${'$'}numberLong": "5"}`) stays a map. A list or a map that holds a long
     * text is so read as JSON, which didn't crash: `SET n += t` sets such a map whole. The `CASE` on the value's type, which
     * in a read made Oracle drop a label test (see [itemProperty]), doesn't here: it reads the row variable, one value for the
     * whole statement, after the rows were matched, and a labelled pattern in a subquery of that statement keeps its test
     * (`CypherWriteContract`'s "an unwound item's text … written only to the nodes a labelled pattern matches").
     *
     * To remove it, delete this override, so the value is read as [propertyOf] reads each key, once an Oracle release no
     * longer crashes on the repro in `docs/oracle-long-json-string-crash.md`, and `CypherWriteOracleTest`'s "a text past
     * 32 KB set from an unwound parameter" test still passes without it.
     */
    override fun rowValue(keys: List<String>) = throughText(ROW, keys)

    /**
     * A value of an item of an unwound list, or of a row a write carries on, that a `RETURN` or a `WITH` returns or passes on
     * (`UNWIND ${'$'}items AS t RETURN t.a`, `WITH t.a AS a`, `SET n.a = t.a RETURN t.a`): read as [rowValue] reads one, a text
     * from the item written out as text, anything else from the item as JSON, as before.
     *
     * **A workaround for the Oracle bug of [itemProperty] (#322), to be removed with it.** Such a statement crashed the session
     * where it took a text past 32 KB from the item, `JSON_QUERY(u1.item, '$.a' RETURNING JSON)`, for each of two or more rows.
     * [itemProperty]'s form, and the item written out whole as extended JSON, ran clean, but read a map with a key as extended
     * JSON's are (`{"${'$'}numberLong": "5"}`) as the number it writes. The `CASE` on the value's type, which made Oracle drop a
     * label test where it read a node's properties twice (see [itemProperty]), reads the item here, a column of the list it
     * is unwound from, and the labelled patterns beside it kept their tests (`CypherWriteContract`'s "an unwound item's text
     * … returned only for the nodes a labelled pattern matches"). So only a value read from such an item is read so (see
     * [Value.Json.fromList]); a map made of a node's properties and not unwound (`WITH n {.a} AS m`, `properties(n)`) is read as [valueProperty] reads one. It cost about
     * 1.3 times the plain read on short values: 100,000 rows of `UNWIND ${'$'}items AS t RETURN t.a` took 860 to 880 ms against
     * 650 to 670 ms.
     *
     * A pattern that matches on such a text (`MERGE (n:X {a: t.a})`) still compares it as JSON: Oracle refuses that
     * (ORA-40180), as it refuses to sort or group a text past 32 KB, and the session stays open. To remove the workaround,
     * delete this override with [itemProperty]'s, once an Oracle release no longer crashes on the repro in
     * `docs/oracle-long-json-string-crash.md`, and `CypherWriteOracleTest`'s "a text past 32 KB from an unwound parameter
     * returned or passed on" test still passes without it.
     */
    override fun itemValue(json: String, key: String) = throughText(json, listOf(key))

    /** The value at [keys] in the JSON [json]: a text read with one path from [json] written out as text, anything else as JSON. */
    private fun throughText(json: String, keys: List<String>) = shared(json) { (x) -> throughText(x, OracleSql.path(keys), OracleSql.path(keys, ".type()")) }

    /**
     * The item at the path [path] of the JSON list [json], `'$[0]'`, read as [throughText] reads a value: a text from the list
     * written out as text, anything else as JSON, as before.
     *
     * **A workaround for the Oracle bug of [itemProperty] (#388), to be removed with it.** A statement crashed the session where
     * it took a text past 32 KB from a list as JSON, `JSON_QUERY(list, '$[$i]' RETURNING JSON)`, for each of two or more rows,
     * from the second run on: an item of a list `split` made, read by index, by `head` or `last`, or after a slice, of a stored
     * list, and of one a `WITH` passed on. Its text read straight from the list by its path, `JSON_VALUE(list, '$[0]'
     * RETURNING CLOB)`, ran clean too, but a value the item is read as whole, returned or passed on, needs it as JSON. An
     * item is read as text only where it is a text: the list is written out whole for it, so a short text of a long list
     * costs that list's length. An item of a list of moments, never a text, is read as JSON with no test (see [element]). To
     * remove it, read the item with `JSON_QUERY(… RETURNING JSON)` again, once an Oracle release no longer crashes on the repro
     * in `docs/oracle-long-json-string-crash.md`, and `CypherQueryOracleTest`'s "a text past 32 KB that is an item of a list"
     * test still passes without it.
     */
    private fun listItem(json: String, path: String, passing: String = "") = throughText(json, path, "${path.dropLast(1)}.type()'", passing)

    /**
     * A value in a parameter that is a map, `${'$'}p.text`, read with one path from the text the parameter is bound as, and
     * not from the parameter read as JSON first: Oracle crashed the session (#256) where a statement read a value from a
     * parameter past 32 KB, taken as JSON, for each of two rows. Read as extended JSON where the parameter is (see
     * [parameterText]) and the value holds such a double.
     */
    override val parameterPath = { marker: String, text: String?, keys: List<String>, value: Any? ->
        val readsExtended = if (marker == PARAMS) keys.first() in extendedParameters else text != null && extended.any { it === text }
        val path = OracleSql.path(keys)
        if (readsExtended && doubled(value)) "JSON(JSON_QUERY($marker, $path RETURNING CLOB) EXTENDED)" else "JSON_QUERY($marker, $path RETURNING JSON)"
    }

    /** Whether [value] holds a float, as extended JSON's double: see [StoreValues.oracleDoubles]. */
    private fun doubled(value: Any?): Boolean {
        var doubled = false
        StoreValues.oracleDoubles(CypherJson.valueToTree(value, encoder)) { doubled = true }
        return doubled
    }

    /**
     * Counted from the end where negative: a JSON path counts from the start. Read as [listItem] reads an item, but for an
     * item of a list of moments. The statement is then not rewritten by Oracle's JSON table transformation (see [readsByPlace]).
     */
    override fun element(json: String, index: String) = element(json, index, null)

    /**
     * An item of a list of moments ([items]) is a tag, a JSON object, never a text, so it is read as JSON with no test of
     * its kind: [listItem]'s text branch, which writes the whole list out as text, made Oracle's hard parse of the min and
     * max of a list of moments worked out in the query, each read by index, 6.2 seconds where 0.53 without (#244).
     */
    override fun element(json: String, index: String, items: Temporal?) = shared(json, index) { (list, i) ->
        readsByPlace = true
        val at = "JSON_VALUE($i, '$' RETURNING NUMBER)"
        val passing = " PASSING CASE WHEN $at < 0 THEN JSON_VALUE($list, '\$.size()' RETURNING NUMBER) + $at ELSE $at END AS \"i\""
        if (items != null) "JSON_QUERY($list, '\$[\$i]'$passing RETURNING JSON)" else listItem(list, "'\$[\$i]'", passing)
    }

    /**
     * The entry of a map, a node or a relationship at a key an expression gives (`m[k]`, `n['nam' + 'e']`, `r[key]`): a JSON
     * path names a key only as it is written, so the map's entries are taken as `keyvalue()` gives them, a list of `{"key":
     * …, "value": …}`, and the entry whose key is [key], passed in as the variable `k`, read from it by
     * `'$[*]?(@.key == $k).value'`. Matched so, a key is compared as the text it is, whatever it holds: a quote, a dot, a
     * `$`, a space, a bracket, a backslash or any other character. A key the map doesn't hold is null, as on Neo4j. Only a
     * map's entries are taken, so a list given here is null, as on Postgres, and not each of its items' entries, as a lax
     * path reads them (drivine4j#417); a list read by a text fails before it is given here, as in Neo4j (drivine4j#698).
     * Oracle (23.26) reads nothing by a filter after `keyvalue()` in the same path, nor any item method after it: hence the
     * list, and the filter over it.
     *
     * The entry is read as [listItem] reads an item, a text from the list written out as text, anything else as JSON: a text
     * past 32 KB taken out as JSON, for two rows or more, crashes the session (see [itemProperty]).
     *
     * Each read lists the map's entries again, and a text writes that list out whole, so a read costs the map's size, not
     * the entry's: 20,000 rows of `WITH n, 'name' AS k RETURN n[k]` took 474 ms against 127 ms for `n.name`; over 2,000
     * nodes of 50 keys `[k IN keys(n) | n[k]]` took 16 s against 35 ms for `keys(n)`, and a node of 1,000 keys read at each
     * took 33 s. A short text first read as a `VARCHAR2` saved about a quarter of that and cost as much on a number, so it was
     * left out. The cost is drivine4j#702.
     */
    override fun keyed(json: String, key: String): String {
        val entries = "JSON_QUERY($json, '\$.keyvalue()' RETURNING JSON WITH ARRAY WRAPPER)"
        // The key as the map holds it: see escapedKey.
        val entry = shared(entries) { (e) -> listItem(e, KEYED, " PASSING ${escapedKey("JSON_VALUE($key, '\$')")} AS \"k\"") }
        return "CASE WHEN ${kind(json)} = 'object' THEN $entry END"
    }

    override fun hasLabel(labels: String, label: String) = "JSON_EXISTS($labels, ${literal("\$[*]?(@ == ${OracleSql.quoted(label)})")})"

    /**
     * The first label as the index over labels answers it, and the rest by the labels' text: when two tests
     * of the labels are answered by that index, Oracle (23.26) finds no node the open transaction has written
     * and not yet committed.
     */
    override fun hasLabels(labels: String, all: List<String>) =
        (listOf(hasLabel(labels, all.first())) + all.drop(1).map { OracleSql.holdsLabel(labels, it) }).joinToString(" AND ")

    /**
     * The keys compared with `+ 0` on one side, and again the other way round, for a node equal to a node and for the test
     * beside `id(a) = id(b)`. Compared column to column, Oracle (23.26) rewrites the join and finds no row, in two ways. Where
     * a node is joined to a relationship's end by the edge table's foreign key, it drops that node from the join, and still reads the other node by
     * the key of the node it dropped: `MATCH (p)-[:KNOWS]->(q) MATCH (c:Person) WHERE id(c) = id(q)` gave none (#575). And it
     * drops the later node's join on the primary key equal to a primary key, moving that node's label test onto the other
     * node as the multivalue index's filter, row by row, which misses a node with more than one label:
     * `MATCH (p)-[:KNOWS]->(q) MATCH (c:Person) WHERE c = q` gave none (#576). A key equal to an expression, not to a column,
     * is not carried across the join and can't eliminate it, and the bare key is still read by its index. Both ways round, so
     * either node is read by its key, whichever Oracle reads first: with `+ 0` on [b] alone, `MATCH (a) WHERE id(a) = $id
     * MATCH (b) WHERE a = b` read every node for `b`.
     */
    override fun sameKey(a: String, b: String) = "($a = $b + 0 AND $b = $a + 0)"

    /**
     * The key with `+ 0`, as [sameKey] has it: Oracle (23.26) unnests `nid IN (SELECT n1.nid FROM <nodes> n1 WHERE <label test>)`
     * into the table itself, the label test answered by the multivalue index, and finds no row, so `MATCH (g:Gone) DETACH
     * DELETE g` deleted nothing, and a `COUNT(*)` of the same found none (#587). The key of an expression is not rewritten so.
     */
    override fun inKey(key: String) = "$key + 0"

    /**
     * Each label by the labels' text ([OracleSql.holdsLabel]), the form for a node found some other way, which the index over
     * labels can't answer. With the first in the index's form ([hasLabels]), Oracle (23.26) read that index again for each row
     * of the node the key is equal to, and filtered it on the key, rather than read the one row by the primary key, whichever
     * way round [sameKey] writes the comparison: `MATCH (a:Big) MATCH (b:Big) WHERE a = b` took 406 ms over 2,000 nodes and
     * 1,537 ms over 4,000, and about 2 ms and 3 ms in this form (#578). A hint naming the key's index did as well, but names
     * the node's alias in the query block that reads it, which a statement's subqueries and `WITH`s move. The same index read
     * once for each id had `UNWIND $ids AS i MATCH (n:L) WHERE id(n) = i` take 183 ms for 100 ids over 8,000 nodes (#580), and
     * once for each edge had `MATCH (x:A)-[:R]->(y:B)` take 1.3 s over 8,000 edges (#581): 1.6 ms and 7 ms in this form.
     *
     * Each test so written is noted ([keyed]), and a query that holds one is planned without statistics feedback (see
     * [planned]).
     */
    override fun keyedLabels(labels: String, all: List<String>) =
        all.joinToString(" AND ") { OracleSql.holdsLabel(labels, it) }.also { keyed += it }

    /**
     * [FEW_ROWS] rows for the `JSON_TABLE` [alias]: Oracle (23.26) estimates one over a value given at 8,168, and so read every
     * node once and hashed it to a list of 100 ids, rather than read each node by its key: 12 ms over 8,000 nodes, and 1.6 ms
     * with this hint, 2.6 ms for 500 ids (#580). It is an estimate, not a limit: a longer list is read whole, each id by the
     * key, which takes time linear in the ids.
     */
    override fun fewRows(alias: String) = "CARDINALITY($alias $FEW_ROWS)"

    /**
     * Each label by the labels' text ([OracleSql.holdsLabel]), which the index over labels can't answer, for a node a `MATCH`
     * finds after a `WITH` that groups its rows. Answered by that index, Oracle (23.26) sometimes crashed the session building
     * the cursor (ORA-00600 `[QJSNMV_GET_MVI_MD:2]`, ORA-03113 to the client), after planning, as it put the label test it had
     * rewritten onto the index's column back as it was: `MATCH (p:Person)-[r:ACTED_IN]->() WITH p, collect(DISTINCT [r]) AS l,
     * count(DISTINCT [r]) AS n MATCH (p)-[r2:ACTED_IN]->(:Movie {title: 'The Matrix'}) RETURN …` (#601, #320,
     * liberation-data/drivine#620); after a rolled-back delete of nodes of the label it crashed in the same index as a
     * `DELETE`'s read did (ORA-07445 `[qjsnmvFindOpt()+16]`, #597). The nodes before the `WITH` keep the index's form. Such a
     * node is mostly found from a node the `WITH` passed on, by its key, so only a node found by its label and nothing else is
     * read without the index.
     */
    override fun groupedLabels(labels: String, all: List<String>) = all.joinToString(" AND ") { OracleSql.holdsLabel(labels, it) }

    /**
     * Each test of a node's labels [keyedLabels] wrote. Kept as text, and looked for in the query [planned] is given, so a
     * trial compile that writes one and is thrown away, or a step of a procedure that holds none, is planned as before.
     */
    private val keyed = mutableSetOf<String>()

    /** A number, as the key's `NUMBER`; anything else, or a number past one, null. */
    override fun keyValue(json: String) = "JSON_VALUE($json, '\$' RETURNING NUMBER NULL ON ERROR)"

    /**
     * A list that holds a subquery is read from a lateral view first, [listView]: a subquery in `JSON_TABLE`'s argument
     * reads no table beside it in the `FROM`.
     *
     * The rows of a `FOREACH` or a `CALL { … }` written for each row alone ([rowAlone]) are noted ([oneRow]), and the query
     * that reads them is planned for one row: see [oneRowPlanned].
     */
    override fun elements(json: String, alias: String): String {
        val items = "COLUMNS (item_no FOR ORDINALITY, item JSON PATH '\$')) $alias"
        if (json == ROWS && rowAlone > 0) oneRow += alias
        if (!json.contains("SELECT", ignoreCase = true)) return "JSON_TABLE($json, '\$[*]' $items"
        return "${listView(json, alias, hint = "")} ${alias}_l CROSS JOIN JSON_TABLE(${alias}_l.list, '\$[*]' $items"
    }

    /**
     * A lateral view of one column, `list`, the list [json] that holds a subquery, worked out in a derived table inside it.
     * Oracle 23 works out a subquery that reads the row outside it once, and not for each row, where it is in the lateral
     * view's own select list and that view is first in the `FROM` of a subquery: `WHERE 'b' IN keys(n)` then found nothing
     * (#433). Worked out in a derived table, it is worked out for each row. A derived table alone reads no table beside it
     * in the `FROM`, as `UNWIND` puts the list, so the lateral view stays around it. [hint] goes in both select lists.
     */
    private fun listView(json: String, alias: String, hint: String) =
        "LATERAL (SELECT $hint${alias}_v.list FROM (SELECT $hint$json AS list FROM DUAL) ${alias}_v)"

    /**
     * Each item read by its place, from as many rows as the list has items, as [range] makes them: Oracle 23 takes many
     * seconds, or minutes, to parse a `JSON_TABLE` over a list of temporal values worked out with temporal arithmetic, item
     * by item in a comprehension (#331), and neither a query timeout nor a kill ends the parse. `JSON_QUERY` reads the same
     * list in moments, at about ten times the cost of `JSON_TABLE` for a short list, so a list of other values is read by
     * [elements]. The list is worked out once, in a lateral view of its own ([listView] where it holds a subquery), and its
     * places counted in another: where they are counted over the list's own view, or the list is written out again where it
     * is read, Oracle reads an `EXISTS` over its items with the wrong row's columns. It reads as `JSON_TABLE`'s `$[*]` does:
     * no rows for null, and one for a value that is no list.
     */
    override fun temporalElements(json: String, alias: String): String {
        val (list, place) = "${alias}_l" to "${alias}_r"
        val size = "JSON_VALUE($list.list, '\$.size()' RETURNING NUMBER)"
        val view = if (json.contains("SELECT", ignoreCase = true)) listView(json, alias, hint = "/*+ NO_MERGE */ ") else "LATERAL (SELECT /*+ NO_MERGE */ $json AS list FROM DUAL)"
        return "$view $list CROSS JOIN " +
            "LATERAL (SELECT $place.n AS item_no, JSON_QUERY($list.list, '\$[\$i]' PASSING $place.n - 1 AS \"i\" RETURNING JSON) AS item " +
            "FROM (SELECT LEVEL n FROM DUAL CONNECT BY LEVEL <= GREATEST(NVL($size, 0), 1)) $place WHERE $place.n <= $size) $alias"
    }

    override fun aggregateList(value: String, order: String?) =
        "COALESCE(JSON_ARRAYAGG($value${order?.let { " ORDER BY $it" }.orEmpty()} NULL ON NULL RETURNING JSON), JSON('[]'))"

    /** `JSON_ARRAYAGG` leaves nulls out. */
    override fun collect(value: String, order: String?) =
        "COALESCE(JSON_ARRAYAGG($value${order?.let { " ORDER BY $it" }.orEmpty()} RETURNING JSON), JSON('[]'))"

    /** At most 4,000 bytes, as a `VARCHAR2`: the rest is left off, where it would fail the statement. */
    override fun joinedTexts(text: String, order: String) = "LISTAGG($text ON OVERFLOW TRUNCATE '' WITHOUT COUNT) WITHIN GROUP (ORDER BY $order)"

    /**
     * Each item where it is first among those equal to it as `JSON` compares them, kept as it is: not by its text, which is
     * at most 4,000 bytes and keeps a map's keys in the order written, and not read back from it, which would read a float
     * that is a whole number, `2.0`, as the number 2. Each that is NaN, equal to nothing, is kept ([bareNaN]). Where an item
     * may be a number ([numbers]), by its value, as a `UNION` keys one ([unionItem]): JSON compares a number through a decimal
     * `NUMBER`, and so found 1e-200 equal to 0 (drivine-cypher-spec#315), and the integer 2^53 apart from the float 2^53
     * (drivine-cypher-spec#547). Where an item may be a list or a map ([containers]), by its numbers' values too ([containerKeys]),
     * where its JSON kept `[1.0e-200]` once with `[0]` (drivine-cypher-spec#582). Those keys are worked out once for each item, as
     * columns of a query of their own that Oracle merges into none (`NO_MERGE`), which the numbering reads: Oracle allows no
     * subquery in a `PARTITION BY` (ORA-22818), which such a key may come to hold (drivine-cypher-spec#587).
     */
    override fun distinctItems(list: String, temporal: Boolean, numbers: Boolean, containers: Boolean): String {
        val container = containersKeyed(listOf(containers && !temporal), 1).single()
        val items = if (container) "k" else "e"
        val keys = unionItem("e.item", numbers, container, null).first
        val partition = if (!container) keys.joinToString(", ") else keys.indices.joinToString(", ") { "k.k${it + 1}" }
        val elements = elements(list, "e", temporal).let { e ->
            if (!container) e else "(SELECT /*+ NO_MERGE */ e.item_no, e.item, ${keys.withIndex().joinToString(", ") { (i, key) -> "$key AS k${i + 1}" }} FROM $e) k"
        }
        return "(SELECT COALESCE(JSON_ARRAYAGG(d.item ORDER BY d.item_no RETURNING JSON), JSON('[]')) " +
            "FROM (SELECT $items.item_no, $items.item, ROW_NUMBER() OVER (PARTITION BY $partition${bareNaN("$items.item")?.let { ", CASE WHEN $it THEN $items.item_no END" }.orEmpty()} " +
            "ORDER BY $items.item_no) AS n FROM $elements) d WHERE d.n = 1)"
    }

    override fun firstOfEach(list: String, identities: String) =
        "(SELECT ${aggregateList("v.item", "v.item_no")} FROM ${elements(list, "v")} JOIN (SELECT d.item_no FROM (SELECT e.item_no, " +
            "ROW_NUMBER() OVER (PARTITION BY e.item${bareNaN("e.item")?.let { ", CASE WHEN $it THEN e.item_no END" }.orEmpty()} ORDER BY e.item_no) AS n " +
            "FROM ${elements(identities, "e")}) d WHERE d.n = 1) f ON f.item_no = v.item_no)"

    /** Of the values of the kind that comes first, or last, as [kindOrder] orders them; by [key] first where there is one. */
    override fun extreme(value: String, min: Boolean, key: String?): String {
        val direction = if (min) "ASC" else "DESC"
        // A temporal value's tag of a kind the statement does not know by its sort key, which its rank holds ([sortRank]), as MIN
        // reads no tag's order; any other value by its kind, and then as MIN orders it.
        // A number by its double after its kind (see numberKeys), then, where the double is a whole one past 2^53
        // ([pastExactDoubles]), by its exact key ([exactOf]), so an integer past 2^53 and a float of its double are told apart
        // (drivine-cypher-spec#547); of those still equal, MIN or MAX of the JSON, as before. The NUMBER is read of no other
        // value: read for each, the property was named five times, and min() and max() took 17% longer.
        val order = if (key == null) (listOf(sortRank(value)) + exactNumberKeys(value)).joinToString(", ") { "$it $direction NULLS LAST" }
            else "${kindOrder(value)} $direction NULLS LAST, $key $direction NULLS LAST"
        return "${if (min) "MIN" else "MAX"}(${nullIfJsonNull(value)}) KEEP (DENSE_RANK FIRST ORDER BY $order)"
    }

    /**
     * A float, `BINARY_DOUBLE`, where any value summed is one, a double or a number with a fraction, as in Cypher: `NUMBER`
     * keeps no such kind, so a sum of floats that is whole, 0.5 + 1.0 + 0.5, would be the integer 2. Floats are summed as
     * doubles, as Neo4j sums them: as `NUMBER`s, 1e300 would be dropped, and 0.1 + 0.2 would be 0.3. Nothing is bound under
     * an aggregate, so each value is written out where it is read: each read is one path that tests the value's kind
     * itself, a text not summed and a number with a fraction written with a point, or with a negative exponent, `1E-41`,
     * as Oracle writes one of more than 40 digits, so a sum reads it four times, once more than [number] alone does. A
     * path compares no item to another, `@ != @.floor()` failing with ORA-40597, so a fraction is told by how it is
     * written. Integers are summed as `NUMBER`s, exactly, and as doubles where their sum is past a long's range: see
     * [passesLong].
     */
    override fun sum(json: String, distinct: String): String {
        fun summed(type: String) = "JSON_VALUE($json, '\$?(@.type() != \"string\")' RETURNING $type)"
        val fraction = "@.string() has substring \".\" || @.string() has substring \"E-\""
        val float = "MAX(JSON_VALUE($json, '\$?(@.type() == \"double\" || (@.type() == \"number\" && ($fraction)))')) IS NOT NULL"
        return "CASE WHEN $float OR ${passesLong(summed("NUMBER"), distinct)} THEN JSON_SCALAR(sum($distinct${summed("BINARY_DOUBLE")})) " +
            "ELSE JSON_SCALAR(COALESCE(sum($distinct${summed("NUMBER")}), 0)) END"
    }

    /**
     * In `BINARY_DOUBLE` where the group holds a double, as [sum] adds it: NaN and the infinities are doubles, which [number] reads
     * as no `NUMBER`, so the average would pass them by (#295).
     */
    override fun avg(json: String, distinct: String): String {
        val double = "MAX(JSON_VALUE($json, '\$?(@.type() == \"double\")')) IS NOT NULL"
        return "CASE WHEN $double THEN JSON_SCALAR(avg(${distinct}JSON_VALUE($json, '\$?(@.type() != \"string\")' RETURNING BINARY_DOUBLE))) " +
            "ELSE ${super.avg(json, distinct)} END"
    }

    /** Oracle's floats hold NaN and the infinities, so it compiles no statement as given one: wherever one may be worked out. */
    override fun foldsWrittenDivisor() = nanWorkedOut

    /**
     * In `BINARY_DOUBLE` where either is one, so a float stays a float, as in Cypher: `NUMBER` keeps no such kind. Each is read as
     * a `BINARY_DOUBLE` there, which NaN and the infinities are, where [number] reads them as no `NUMBER`.
     *
     * A number divided by an integer zero fails, as Neo4j fails one at run time ("/ by zero"), where `BINARY_DOUBLE`'s division
     * gives a float NaN or an infinity (drivine4j#559): NaN and the infinities too. An integer divided by one fails already, as
     * `NUMBER`'s division does. Neo4j gives an infinity or NaN where it works a float and an integer zero written in the
     * statement out as it plans, as Java does (`1.0 / 0`), and fails on `pi() / 0`: the divisor of the first comes here a float
     * ([foldsWrittenDivisor], drivine4j#686). A divisor written as any other number isn't tested.
     */
    override fun arithmetic(a: String, b: String, operator: String): String {
        val result = "CASE WHEN ${kind(a)} = 'double' OR ${kind(b)} = 'double' " +
            "THEN JSON_SCALAR(${binaryDouble(a)} $operator ${binaryDouble(b)}) " +
            "ELSE JSON_SCALAR(${number(a)} $operator ${number(b)}) END"
        if (operator != "/") return result
        return when (writtenNumber(b)) {
            WrittenNumber.ZERO -> byZero(a, b)
            null -> "CASE WHEN ${kind(b)} = 'number' AND ${number(b)} = 0 THEN ${byZero(a, b)} ELSE $result END"
            else -> result
        }
    }

    /**
     * The JSON [json] as a `BINARY_DOUBLE`, where it is a number: a double, NaN and the infinities among them, as it is, and a
     * `NUMBER` made one. A value of no other kind is read so: a list so read beside a list closed the session.
     */
    private fun binaryDouble(json: String) = shared(json) { (x) ->
        "CASE ${kind(x)} WHEN 'double' THEN JSON_VALUE($x, '\$' RETURNING BINARY_DOUBLE) WHEN 'float' THEN JSON_VALUE($x, '\$' RETURNING BINARY_DOUBLE) ELSE TO_BINARY_DOUBLE(${number(x)}) END"
    }

    /**
     * A side that is a property is read from the properties by its own path: see [direct]. Two sides the statement gives or
     * makes as texts ([MadeText]) are only put together as texts, or null where either is null: a sum read as a number or a
     * list too, over `toString()` of aggregates of a moved moment, took Oracle over a minute to plan (drivine-cypher-spec#519).
     */
    override fun add(a: String, b: String, given: Pair<Any?, Any?>, truths: Boolean) = if (listOf(given.first, given.second).all { it is String || it === MadeText }) {
        direct(direct("CASE WHEN ${typeOf(a)} = 'string' AND ${typeOf(b)} = 'string' THEN ${textSum(a, b, given)} END", a), b)
    } else direct(direct(
        "CASE WHEN ${typeOf(a)} = 'number' AND ${typeOf(b)} = 'number' THEN ${arithmetic(a, b, "+")} " +
            "WHEN ${kind(a)} = 'array' AND ${kind(b)} = 'array' THEN JSON_QUERY(JSON_ARRAY($a, $b RETURNING JSON), '\$[*][*]' RETURNING JSON WITH ARRAY WRAPPER) " +
            "WHEN ${kind(a)} = 'array' THEN JSON_TRANSFORM($a, APPEND '\$' = $b) " +
            "WHEN ${kind(b)} = 'array' THEN JSON_TRANSFORM($b, INSERT '\$[0]' = $a) " +
            "WHEN ${textSummed(typeOf(a), typeOf(b), truths)} THEN ${textSum(a, b, given)} END",
        a), b)

    /**
     * [sql] with each value it reads out of the JSON [json] with `JSON_VALUE(json, '$…')` read from the properties by the
     * property's own path instead, where [json] is a property as [propertyOf] reads it, `JSON_QUERY(props, '$.a' RETURNING
     * JSON)`. Oracle closed the session (ORA-03113) on statements, one row each, that took a text past 32 KB out of a
     * node's properties so and read it as a CLOB or put it together with another, and a later statement in the session lost
     * its rows: the memory corruption of #255. A value used whole, as a list a sum joins, still takes the property out.
     * It costs about a quarter more on short texts: 100,000 rows of `size(n.name)` took 208 ms against 162 ms, and of
     * `toUpper(n.name)` 196 ms against 164 ms.
     */
    private fun direct(sql: String, json: String): String {
        val (props, path) = propertyRead(json) ?: return sql
        return sql.replace("JSON_VALUE($json, '\$", "JSON_VALUE($props, ${path.dropLast(1)}")
    }

    /**
     * Two texts put together, as `VARCHAR2`s where both are read so and their sum fits in one, 4,000 bytes; else as a CLOB
     * (#298), where a text past 4,000 bytes was left out as null, and a longer sum failed. Whether they fit is told from the
     * sides' own texts, short to read: a number may be written otherwise ([asText]), though in at most [NUMBER_TEXT] bytes.
     * A text the statement gives is as long as it is, and not read for each row.
     */
    private fun textSum(a: String, b: String, given: Pair<Any?, Any?>): String {
        val swapped = given.second to given.first
        fun bytes(json: String, given: Any?) = (given as? String)?.let(org.drivine.cypher.text.JavaText::utf8)?.size?.toString() ?: "LENGTHB(JSON_VALUE($json, '\$'))"
        val fits = "${bytes(a, given.first)} + ${bytes(b, given.second)} <= ${SHORT_TEXT - 2 * NUMBER_TEXT}"
        val short = "${summedText(a, given, short = true)} || ${summedText(b, swapped, short = true)}"
        val whole = "TO_CLOB(${summedText(a, given, short = false)}) || ${summedText(b, swapped, short = false)}"
        // Two empty texts are an empty text, as in Cypher, though Oracle's is null as a VARCHAR2 and as a CLOB (#416).
        val empty = "JSON_VALUE($a, '\$.length()') = 0 AND JSON_VALUE($b, '\$.length()') = 0"
        return "CASE WHEN $empty THEN ${literalJson("")} WHEN $fits THEN JSON_SCALAR($short) ELSE JSON_SCALAR($whole) END"
    }

    /**
     * The side [json] of a `+` whose sides the statement gives as [given], this side first, as text: see [summedText]. A text
     * as a `VARCHAR2` where [short], null past 4,000 bytes, and else as a CLOB; a number's text is short.
     */
    private fun summedText(json: String, given: Pair<Any?, Any?>, short: Boolean) =
        summedText(json, given.first, given.second, { if (short) "JSON_VALUE($it, '\$')" else "JSON_VALUE($it, '\$' RETURNING CLOB)" }) {
            if (short) asText(it) else "CASE WHEN ${kind(it)} = 'string' THEN JSON_VALUE($it, '\$' RETURNING CLOB) ELSE TO_CLOB(${asText(it)}) END"
        }

    /**
     * The JSON [json], a text, a number or a truth value, as `toString` gives it: a float (a double, or a number with a
     * fraction) as Java writes a double, from the shortest decimal Oracle writes it as, with no exponent from 10^-3 up to
     * 10^7, and else as `1.0E7`, `1.2E-4`; NaN and the infinities by Java's names. A double past a `NUMBER`'s range,
     * `1e300`, is written from Oracle's own text of it, its shortest digits, `1E+300`.
     */
    private fun asText(json: String) = shared(json) { (x) ->
        val written = "JSON_VALUE($x, '\$')"
        val float = "${kind(x)} = 'double' OR (${kind(x)} = 'number' AND NOT ${integral(x)})"
        val n = "TO_NUMBER($written DEFAULT NULL ON CONVERSION ERROR)"
        val double = "JSON_VALUE($x, '\$' RETURNING BINARY_DOUBLE)"
        // Past a NUMBER's range, which reads 1e-200 as 0, the double's own text, with a point where it has none: `1E-310`.
        // TO_CHAR of the double writes 15 digits, so 1e-310 as 9.99999999999997E-311.
        val scientific = scientific("NVL(TO_CHAR(NULLIF($n, 0), 'FM9.9999999999999999EEEE'), REGEXP_REPLACE($written, '^(-?[0-9]+)E', '\\1.0E'))")
        "CASE WHEN ${kind(x)} = 'double' AND $written IN ('Nan', 'Inf', '-Inf') THEN DECODE($written, 'Nan', 'NaN', 'Inf', 'Infinity', '-Infinity') " +
            "WHEN $float THEN CASE WHEN $double = 0 THEN '0.0' WHEN ABS($n) >= 0.001 AND ABS($n) < 10000000 THEN TO_CHAR($n, '$PLAIN_FLOAT') ELSE $scientific END " +
            "ELSE $written END"
    }

    /** `collect(CASE WHEN … THEN [r] ELSE [m.title] END)` fails with ORA-00979, or closes the session: see `casesFirst`. */
    override val aggregatesCaseSubqueries = false

    /** `min` and `max` of lists grouped and ordered by [listSortKey] close the session (ORA-03113): `JSON` orders them by itself. */
    override val extremesByListKey = false

    /** `TO_CHAR`'s scientific notation, `1.E+07`, `-1.2E-04`, as Java's: `1.0E7`, `-1.2E-4`. */
    private fun scientific(text: String) = "REGEXP_REPLACE(REPLACE($text, '.E', '.0E'), 'E\\+?(-?)0*([0-9])', 'E\\1\\2')"

    /** Whether the JSON [json] is NaN: a `BINARY_DOUBLE` that is. */
    private fun isNaN(json: String) = shared(json) { (x) -> "(${kind(x)} = 'double' AND JSON_VALUE($x, '\$' RETURNING BINARY_DOUBLE) IS NAN)" }

    /** Oracle's JSON holds NaN, which a write may store. */
    override fun writtenNaN(json: String) = isNaN(json)

    /** Oracle's floats hold NaN, given, worked out or stored. */
    override fun nanOf(json: String) = isNaN(json)

    /**
     * Oracle's floats hold the infinities, given, worked out or stored. A float of 1e28 or more either way is read so too, as it
     * passes a duration's range in any unit, the nanosecond among them, where [number], a `NUMBER`, holds none past 1e126 and
     * read 1e300 days as null, so as no field.
     */
    override fun infiniteOf(json: String) = shared(json) { (x) ->
        "(${kind(x)} = 'double' AND (JSON_VALUE($x, '\$' RETURNING BINARY_DOUBLE) IS INFINITE OR ABS(JSON_VALUE($x, '\$' RETURNING BINARY_DOUBLE)) >= 1e28))"
    }

    /**
     * Only where the statement is given or may work out NaN or an infinity ([nanWorkedOut]), as on the other stores: a NaN stored
     * and read by a statement that works none out is kept once, where Neo4j keeps each apart, as testing every value read made
     * `count(DISTINCT …)` 2.6 times as slow (see writes.yaml, "MERGE of a null or NaN property"). None in what the statement
     * writes alone.
     */
    override fun bareNaN(json: String) = if (!nanWorkedOut || nanFree(json)) null else isNaN(json)

    /**
     * Whether the JSON [json] is or holds NaN, at any depth: a list or a map by its text as extended JSON writes it, where a
     * double is `{"${'$'}numberDouble": "Nan"}`, which no text it holds can hold unescaped. Oracle's JSON path walks no list
     * within a list.
     */
    private fun holdsNaN(json: String) = shared(json) { (x) ->
        "(${isNaN(x)} OR ${kind(x)} IN ('array', 'object') AND INSTR(JSON_SERIALIZE($x RETURNING CLOB EXTENDED), '$EXTENDED_NAN') > 0)"
    }

    /** `JSON_EQUAL`, which compares values larger than `=` does, with ORA-40180 past about 32 KB. */
    override fun identityEquals(x: String, y: String) = "JSON_EQUAL($x, $y)"

    override fun idTokens(ids: String, key: String) = "JSON(REGEXP_REPLACE(JSON_SERIALIZE($ids RETURNING CLOB), '(-?[0-9]+)', ${literal("{\"$key\": \\1}")}))"

    override fun itemAt(json: String, index: Int) = "JSON_QUERY($json, '\$[$index]' RETURNING JSON)"

    override fun listSize(json: String) = "JSON_VALUE($json, '\$.size()' RETURNING NUMBER)"

    /**
     * A null as JSON's text writes one in a list or a map, its texts and keys taken out first, so a text that holds a null's
     * text (`"a,null]"`) does not say so: Oracle's JSON path walks no descendants. Read as a `VARCHAR2`, faster than as a
     * `CLOB`, which a value whose text is past 4,000 bytes is read as instead. It is exact, as a procedure's [nullsEqual] needs.
     */
    override fun holdsNull(json: String) = serializedHolds(json, "[[,:]null[],}]")

    /**
     * JSON's text of a list that holds null writes `[null` or `,null` in it, as no map does, which writes a key first, its texts
     * and keys taken out as [holdsNull] takes them out; a list starts with `[`, a map with `{`. A list held in it that holds null
     * says so too, as one written in a map of properties does: neither is a property either. Read only as a CLOB, once, with no
     * kind read by `$.type()` and no `VARCHAR2` of it: a write of a text past 32 KB on two rows or more, read so, closed the
     * session (ORA-03113, drivine4j#531, #255).
     */
    override fun nullItem(json: String, entries: Boolean) =
        "EXISTS (${predicateQuery("SELECT 1 FROM (SELECT JSON_SERIALIZE($json RETURNING CLOB) AS t FROM DUAL) ni " +
            "WHERE DBMS_LOB.SUBSTR(ni.t, 1, 1) = '${if (entries) "{" else "["}' AND ${serializedNulls("ni.t", "[[,]null[],]")}")})"

    override fun unstorableItem(json: String, entries: Boolean): String = unstorableItem(json, entries, nullItem = false)

    /** Read as its text, as [unstorableItem] reads it: a value past 32 KB read as JSON, on two rows or more, closes the session. A tag is short. */
    override fun noMap(json: String) =
        "EXISTS (${predicateQuery("SELECT 1 FROM (SELECT JSON_SERIALIZE($json RETURNING CLOB) AS t FROM DUAL) nm " +
            "WHERE nm.t IS NULL OR DBMS_LOB.SUBSTR(nm.t, 1, 1) <> '{' OR DBMS_LOB.GETLENGTH(nm.t) <= 4000 AND REGEXP_LIKE(nm.t, '^${tagPattern()}$')")})"

    /** A tag's text, its keys in any order, as a regular expression whose fourth group is the word of its kind. */
    private fun tagPattern(): String {
        val string = "\"([^\"\\\\]|\\\\.)*\""
        val words = Temporal.entries.joinToString("|") { ValueLayout.word(it) }
        return "\\{(\"(${ValueLayout.TEXT}|${ValueLayout.KEY})\":$string,)*\"\\${ValueLayout.KIND}\":\"($words)\"(,\"(${ValueLayout.TEXT}|${ValueLayout.KEY})\":$string)*\\}"
    }

    /**
     * The value read once, as its extended JSON's text, `JSON_SERIALIZE … RETURNING CLOB EXTENDED`, as [nullItem] reads it
     * as text: no part of it is read as JSON, as `type()` or a `JSON_TABLE` read of a text past 32 KB, on two rows or more, closes the session (ORA-03113,
     * drivine4j#531). The text is worked down to its shape: each tag to a letter of its kind (a `$t` is always a tag's, as
     * [ValueLayout] escapes a map's), each text to `t`, each number to `n`, each truth value to `b`, each null to `z`. A map is
     * then a `{` left, a list that holds a map or a list a `[` with one before its `]`, and a list of more than one kind one
     * left once each list `[k(,k)*]` of one letter is taken out. [nullItem]'s test is the one it makes, on the text with each
     * text left empty.
     */
    override fun unstorableItem(json: String, entries: Boolean, nullItem: Boolean): String {
        val string = "\"([^\"\\\\]|\\\\.)*\""
        val words = Temporal.entries.map { ValueLayout.word(it) }
        val letters = words.zip(listOf("P", "Q", "R", "S", "U", "V"))
        val tag = tagPattern()
        // A value written as extended JSON's, a float (`{"$numberDouble":2}`, and NaN and the infinities `{"$numberDouble":"Nan"}`,
        // where plain JSON writes the text "Nan") or another of Oracle's scalars, to a number first; then each tag to its kind's
        // word between @s, the texts and the rest; the words, kept whole by their @s, to their letters.
        var shape = "REGEXP_REPLACE(REGEXP_REPLACE(ni.t, '\\{\"\\\$(number|oracle)[A-Za-z]+\":(\"[^\"]*\"|[^{}\",]*)\\}', '0'), '$tag', '@\\4@')"
        shape = "REGEXP_REPLACE($shape, '$string', 't')"
        shape = "REGEXP_REPLACE(REPLACE(REPLACE(REPLACE($shape, 'true', 'b'), 'false', 'b'), 'null', 'z'), '-?[0-9][0-9.eE+-]*', 'n')"
        letters.forEach { (word, letter) -> shape = "REPLACE($shape, '@$word@', '$letter')" }
        val one = (listOf("n", "t", "b", "z") + letters.map { it.second }).joinToString("|") { "$it(,$it)*" }
        val open = if (entries) "{" else "["
        val cases = listOfNotNull(
            "WHEN DBMS_LOB.SUBSTR(ns.t, 1, 1) <> '$open' THEN 0",
            if (nullItem) "WHEN DBMS_LOB.SUBSTR(ns.t, 1, 1) = '$open' AND ${serializedNulls("ns.t", "[[,]null[],]")} THEN $UNSTORABLE_NULL" else null,
            if (entries) null else "WHEN DBMS_LOB.SUBSTR(ns.c, 1, 1) = '{' THEN $UNSTORABLE_MAP",
            "WHEN REGEXP_LIKE(ns.c, '\\[[^]]*[[{]') THEN $UNSTORABLE_NESTED",
            if (entries) "WHEN REGEXP_LIKE(ns.c, ':\\{') THEN $UNSTORABLE_MAP" else null,
            // Each list of one kind taken out: a list left is of more than one.
            "WHEN REGEXP_LIKE(REGEXP_REPLACE(ns.c, '\\[($one)?\\]', 'n'), '\\[[^][{}]*\\]') THEN $UNSTORABLE_MIXED",
        )
        // Not entries: a value that is no list (its text opens with no `[`) is no map either where its text opens with `{`
        // only as a tag's: the first case leaves a map to the shape's test, so it opens with `[` or `{`.
        val first = if (entries) cases.first() else "WHEN DBMS_LOB.SUBSTR(ns.t, 1, 1) NOT IN ('[', '{') THEN 0"
        return "(${predicateQuery("SELECT CASE ${(listOf(first) + cases.drop(1)).joinToString(" ")} ELSE 0 END FROM (SELECT ni.t, $shape AS c " +
            "FROM (SELECT JSON_SERIALIZE($json RETURNING CLOB EXTENDED) AS t FROM DUAL) ni) ns")})"
    }

    /**
     * A list's numbers each a float, where they are all numbers and one is a float (a `double`): each `number` made a binary
     * double, as a float is held. A map of properties has each of its values at [keys] so, set where it has one.
     */
    override fun widenedNumbers(json: String, entries: Boolean, keys: Set<String>): String {
        fun list(x: String) = "CASE WHEN JSON_VALUE($x, '\$.type()') = 'array' AND JSON_EXISTS($x, '\$[*]?(@.type() == \"double\" || @.type() == \"float\")') " +
            "AND NOT JSON_EXISTS($x, '\$[*]?(@.type() != \"number\" && @.type() != \"double\" && @.type() != \"float\")') " +
            "THEN (SELECT JSON_ARRAYAGG(CASE WHEN wi.t = 'number' THEN JSON_SCALAR(TO_BINARY_DOUBLE(wi.n)) ELSE wi.j END ORDER BY wi.o RETURNING JSON) " +
            "FROM JSON_TABLE($x, '\$[*]' COLUMNS (o FOR ORDINALITY, t VARCHAR2(16) PATH '\$.type()', n NUMBER PATH '\$', j JSON PATH '\$')) wi) ELSE $x END"
        return if (entries) "JSON_TRANSFORM($json, ${keys.joinToString(", ") { key ->
            "SET ${OracleSql.path(key)} = ${list("JSON_QUERY($json, ${OracleSql.path(key)} RETURNING JSON)")} IGNORE ON MISSING"
        }} RETURNING JSON)"
        else list(json)
    }

    /** Whether JSON's text of [json], its texts and keys taken out, matches [pattern]: see [holdsNull]. */
    private fun serializedHolds(json: String, pattern: String): String {
        val short = "JSON_SERIALIZE($json RETURNING VARCHAR2(4000) NULL ON ERROR)"
        return "($short IS NOT NULL AND ${serializedNulls(short, pattern)} OR $short IS NULL AND ${serializedNulls("JSON_SERIALIZE($json RETURNING CLOB)", pattern)})"
    }

    /** Whether JSON's text [text], its texts and keys taken out, matches [pattern]. */
    private fun serializedNulls(text: String, pattern: String) = "REGEXP_LIKE(REGEXP_REPLACE($text, '\"([^\"\\\\]|\\\\.)*\"', '\"\"'), '$pattern')"

    /**
     * Two values written as the same JSON text are null, as one holds a null and so its pair in the other does: that needs
     * no walk. The text is read as a `VARCHAR2`, as [holdsNull] reads it; a value past 4,000 bytes has none, and `=` and
     * `JSON_EQUAL` fail on one past about 32 KB (ORA-40180), so such a value is walked. Any other two are walked together by a
     * function, as Oracle's recursive queries take no `JSON`: the store's own ([nullsEqualName]), which the graph is made
     * with, so a procedure's queries and a `reduce`'s step's call it too. Where the store has none (see
     * [callsStoredNullsEqual]), a query declares it (see [reduce]); a procedure's queries call no function it declares, nor
     * do a `reduce`'s step's, so there two equal as JSON are null and any other two false, as before null was compared item
     * by item: `[null] = [1]` is false there, where Cypher's is null. Two of different kinds, a list beside a map or a
     * number, are false before either is walked: one that holds a null is a list or a map, and the function parses each
     * as one, which a number, a text or a truth value fails with ORA-40587 (drivine4j#518). The function compares their numbers
     * as Cypher does, by their doubles and exact keys, where the store's made before spec#537 read each as a decimal `NUMBER` (#315).
     */
    override fun nullsEqual(x: String, y: String, equals: (String, String) -> String): String {
        if (!nullsEqualStored && asJson) return "CASE WHEN ${equals(x, y)} THEN NULL ELSE FALSE END"
        val walked = walkedEqual(x, y)
        fun text(json: String) = "JSON_SERIALIZE($json RETURNING VARCHAR2(4000) NULL ON ERROR)"
        // Two of one text that hold NaN are not equal where it is: the pair it is in is not (#409).
        return "CASE WHEN ${text(x)} = ${text(y)} AND ${holdsNaN(x)} THEN FALSE WHEN ${text(x)} = ${text(y)} THEN NULL WHEN ${kind(x)} <> ${kind(y)} THEN FALSE ELSE $walked END"
    }

    /**
     * By [LIST_ORDER], a function the query declares, which walks the two with `JSON_ELEMENT_T`, as [nullsEqual]'s does: Oracle's
     * recursive queries take no `JSON`. A procedure's queries call no function it declares, nor do a `reduce`'s step's, so two
     * lists are not compared there.
     */
    override fun listOrder(x: String, y: String): String {
        if (procedural) throw CompilerException("Two lists compared with <, <=, > or >= do not run on Oracle in a statement that writes: its block calls no function of its own from SQL.")
        if (folding) throw CompilerException("Two lists compared with <, <=, > or >= do not run on Oracle in the step of a reduce(): its function calls no function of the query's from SQL.")
        // Declared once, however often it is called; and again where a compile only to see gave its declaration back.
        declare(listOrderFunction(LIST_ORDER))
        return "$LIST_ORDER($x, $y)"
    }

    override fun modulo(a: String, b: String) = "MOD($a, $b)"

    /**
     * As Java's `%` gives it, as Neo4j does, where [modulo]'s `MOD` of `NUMBER`s gives otherwise:
     * - Where either side is NaN or an infinity, which `NUMBER`s hold neither of, so `%` gave null (drivine4j#683): a finite
     *   number taken % by an infinity is that number, as a float, and NaN or an infinity taken % by any number, or any number
     *   taken % by NaN, is NaN.
     * - By an integer zero it fails, as `/` by one does (ORA-01476), where `MOD` gives the number taken (drivine4j#550): a
     *   float too, as Neo4j fails at run time. Neo4j gives NaN where it works a float and an integer zero written in the
     *   statement out as it plans, as Java does (`5.0 % 0`), and fails on `pi() % 0`: the divisor of the first comes here a
     *   float ([foldsWrittenDivisor], drivine4j#686).
     * - Where either side is a float, in `BINARY_DOUBLE`, so the remainder is a float, as in Cypher (drivine4j#427): `NUMBER`
     *   keeps no such kind, so `64.0 % 8.0` and `7 % 2.5` were the integers 0 and 2. By a float zero it is NaN.
     *
     * A number the statement writes ([writtenNumber]) is finite and of a kind known here, so it isn't tested for what it is not,
     * and `%` of two integers written, the divisor not zero, is `MOD`'s alone, as before.
     */
    override fun remainder(a: String, b: String): String {
        val (left, right) = writtenNumber(a) to writtenNumber(b)
        // By an integer zero written: `NUMBER`'s division by zero, which fails as `1 / 0` does, where `MOD` would give the number
        // taken. A null taken % by zero is null.
        if (right == WrittenNumber.ZERO) return byZero(a, b)
        val floats = left == WrittenNumber.FLOAT || right == WrittenNumber.FLOAT
        val byFloatZero = right != WrittenNumber.INTEGER
        if (left != null && right != null) return if (floats) "JSON_SCALAR(${floatRemainder(writtenDouble(a), writtenDouble(b), byFloatZero)})" else super.remainder(a, b)
        val (dividend, divisor) = mayBeNonFinite(a) to mayBeNonFinite(b)
        return shared(a, b) { (x, y) ->
            fun double(json: String) = "JSON_VALUE($json, '\$' RETURNING BINARY_DOUBLE)"
            val numbers = "${typeOf(x)} = 'number' AND ${typeOf(y)} = 'number'"
            val nan = listOfNotNull(
                "(${kind(x)} = 'double' AND (${double(x)} IS NAN OR ${double(x)} IS INFINITE))".takeIf { dividend },
                isNaN(y).takeIf { divisor },
            ).joinToString(" OR ")
            val nonFinite = if (nan.isEmpty()) "" else "WHEN $nan THEN CASE WHEN $numbers THEN JSON_SCALAR(BINARY_DOUBLE_NAN) END "
            val infinite = if (divisor) "WHEN ${kind(y)} = 'double' AND ${double(y)} IS INFINITE THEN CASE WHEN $numbers THEN JSON_SCALAR(${binaryDouble(x)}) END " else ""
            // The divisor isn't written, so it may be an integer zero, which is tested first: Neo4j fails on one whatever is taken % by it.
            val zero = if (right == null) "WHEN ${kind(y)} = 'number' AND ${number(y)} = 0 THEN ${byZero(x, y)} " else ""
            // A side written is a number of a kind known here, which isn't tested: a float makes the remainder one, and an integer
            // leaves it to the other side. Its double is written out, short, as `TO_BINARY_DOUBLE('2')`.
            val tests = listOfNotNull(
                "${typeOf(x)} = 'number'".takeIf { left == null }, "${typeOf(y)} = 'number'".takeIf { right == null },
                if (floats) null else "NOT (${listOfNotNull(integral(x).takeIf { left == null }, integral(y).takeIf { right == null }).joinToString(" AND ")})",
            ).joinToString(" AND ")
            val doubles = (if (left == null) binaryDouble(x) else writtenDouble(a)) to (if (right == null) binaryDouble(y) else writtenDouble(b))
            val float = "WHEN $tests THEN JSON_SCALAR(${floatRemainder(doubles.first, doubles.second, byFloatZero)}) "
            "CASE $zero$nonFinite$infinite${float}ELSE ${super.remainder(x, y)} END"
        }
    }

    /**
     * `a % b` or `a / b` of the JSON values [a] and [b], [b] an integer zero: where [a] is a number, NaN and the infinities among
     * them, `NUMBER`'s division by zero, which fails as `1 / 0` does (ORA-01476); else null, as `MOD` or `/` of no number gives.
     */
    private fun byZero(a: String, b: String) = shared(a, b) { (x, y) -> "JSON_SCALAR(CASE WHEN ${typeOf(x)} = 'number' THEN TRUNC(1 / ${number(y)}) END)" }

    /** The `BINARY_DOUBLE` of the JSON [json], a finite number the statement writes ([writtenNumber]). */
    private fun writtenDouble(json: String) =
        if (WRITTEN_FLOAT.matches(json)) json.removePrefix("JSON_SCALAR(").removeSuffix(")") else "TO_BINARY_DOUBLE(${json.removePrefix("JSON(").removeSuffix(")")})"

    /**
     * `x % y` of the finite `BINARY_DOUBLE`s [x] and [y], as Java's: NaN by zero, where `MOD` gives [x], unless [y] can't be
     * zero ([byZero] false). A zero is 0.0, whatever the sign of [x]: Oracle holds no negative zero, so `-7.5 % 2.5` is 0.0
     * where Java's is -0.0 (drivine4j#552).
     */
    private fun floatRemainder(x: String, y: String, byZero: Boolean) = if (byZero) "CASE WHEN $y = 0 THEN BINARY_DOUBLE_NAN ELSE MOD($x, $y) END" else "MOD($x, $y)"

    /** Whether the JSON [json] may be NaN or an infinity: where it is no value the statement writes, which is neither, or one written so. */
    private fun mayBeNonFinite(json: String) = !written(json) || json.contains("TO_BINARY_DOUBLE('NaN')") || json.contains("Infinity')")

    /** The kind of number the JSON [json] is, where the statement writes it as a finite one ([literalJson]); else null. */
    private fun writtenNumber(json: String): WrittenNumber? {
        if (WRITTEN_FLOAT.matches(json)) {
            val value = org.drivine.cypher.json.parseDoubleOrNull(json.substringAfter("('").substringBefore("')"))
            return WrittenNumber.FLOAT.takeIf { value != null && value.isFinite() }
        }
        if (writtenScalar(json) != true || !json.startsWith("JSON('")) return null
        val value = runCatching { CypherJson.readTree(json.substring(6, json.length - 2).replace("''", "'")) }.getOrNull() ?: return null
        return when {
            !value.isIntegralNumber -> null
            value.bigIntegerValue().isZero() -> WrittenNumber.ZERO
            else -> WrittenNumber.INTEGER
        }
    }

    /** What [writtenNumber] finds a side of `%` or `/` written as. */
    private enum class WrittenNumber { FLOAT, ZERO, INTEGER }

    /** CLOBs, which `=` does not compare (ORA-22848), by `DBMS_LOB.COMPARE`: see [texts]. */
    override fun startsWith(a: String, b: String) = shared(b) { (x) ->
        if (long) "(DBMS_LOB.COMPARE($a, $x, LENGTH($x), 1, 1) = 0)" else "(SUBSTR($a, 1, LENGTH($x)) = $x)"
    }

    override fun endsWith(a: String, b: String) =
        if (long) shared(a, b) { (t, x) -> "(LENGTH($t) >= LENGTH($x) AND DBMS_LOB.COMPARE($t, $x, LENGTH($x), LENGTH($t) - LENGTH($x) + 1, 1) = 0)" }
        else shared(b) { (x) -> "(SUBSTR($a, -LENGTH($x)) = $x)" }

    /**
     * By `INSTR`, of `VARCHAR2`s, and of CLOBs (see [texts]) where the text looked for is at most [SEARCHED_TEXT] UTF-16
     * units: `INSTR` refuses a longer one (ORA-22828, #312), and `DBMS_LOB.INSTR` one past 4,000 bytes (ORA-22835). A
     * longer one is in the text where the two are as long and `DBMS_LOB.COMPARE` finds them equal, and where it is
     * shorter, where [searched] finds it. The CLOBs are bound, so a property is read inside the bound subquery: see [texts].
     *
     * Each way gives a number, 1 where the text is found, and only the `CASE` that chooses between them is compared with 1:
     * `(SELECT … MODEL …) = 1` and `> 0` were false where the subquery alone gave 1, as was a `CASE` with the comparison
     * in a branch; a `CASE` of numbers compared outside gave the right answer in a select, a `WHERE`, a cross join, a
     * `COUNT(CASE …)` and a PL/SQL block.
     */
    override fun containsText(a: String, b: String) =
        if (!long) "(INSTR($a, $b) > 0)"
        else bound(a, b) { (t, x) ->
            "(CASE WHEN $t IS NULL OR $x IS NULL THEN NULL WHEN LENGTH($x) <= $SEARCHED_TEXT THEN SIGN(INSTR($t, $x)) " +
                "WHEN LENGTH($x) >= LENGTH($t) THEN CASE WHEN LENGTH($x) = LENGTH($t) AND DBMS_LOB.COMPARE($t, $x) = 0 THEN 1 ELSE 0 END " +
                "ELSE ${searched(t, x)} END = 1)"
        }

    /**
     * 1 where the CLOB [x], longer than [SEARCHED_TEXT] units and shorter than the CLOB [t], is in [t], else -1. At each
     * place in turn where its first [SEARCHED_PREFIX] units are, `INSTR` finding each from the one before, it is compared
     * whole by `DBMS_LOB.COMPARE`. A recursive `WITH` would carry the place from one to the next, but reads no column of
     * the row it is in (ORA-00904); the `MODEL` clause carries it, and does. So the time grows with the length of [t] and
     * with how many places are compared, each as far as the two are equal: as `INSTR`'s own, which compares at each place.
     *
     * The first units may end on the first of a pair, which `SUBSTR` of a CLOB cuts where `DBMS_LOB.SUBSTR` refuses to
     * (ORA-22831): `INSTR` finds the half where the whole pair is, and the comparison is of the whole text.
     */
    private fun searched(t: String, x: String): String {
        val prefix = "SUBSTR($x, 1, $SEARCHED_PREFIX)"
        val found = "CASE WHEN cs_at[0] = 0 OR cs_at[0] > LENGTH($t) - LENGTH($x) + 1 THEN -1 " +
            "WHEN DBMS_LOB.COMPARE($t, $x, LENGTH($x), cs_at[0], 1) = 0 THEN 1 ELSE 0 END"
        return "(SELECT cs_found FROM DUAL MODEL DIMENSION BY (0 cs_i) MEASURES (INSTR($t, $prefix) cs_at, 0 cs_found) " +
            "RULES ITERATE ($SEARCHED_PLACES) UNTIL (cs_found[0] <> 0) " +
            "(cs_found[0] = $found, cs_at[0] = CASE WHEN cs_found[0] = 0 THEN INSTR($t, $prefix, cs_at[0] + 1) ELSE cs_at[0] END))"
    }

    /** Of a property, read from the properties by its own path: see [direct]. */
    override fun function(name: String, json: String): String? = functionOf(name, json)?.let { direct(it, json) }

    private fun functionOf(name: String, json: String): String? = when (name) {
        // A text past 4,000 bytes, null as a VARCHAR2, is measured as a CLOB (#298); a text null as both is empty (#416).
        "size" -> "CASE ${kind(json)} WHEN 'array' THEN JSON_SCALAR(JSON_VALUE($json, '\$.size()' RETURNING NUMBER)) " +
            "WHEN 'string' THEN JSON_SCALAR(COALESCE(LENGTH(JSON_VALUE($json, '\$')), LENGTH(JSON_VALUE($json, '\$' RETURNING CLOB)), 0)) END"
        "tolower" -> madeText(json) { (t) -> scalar("LOWER($t)") }
        "toupper" -> madeText(json) { (t) -> scalar("UPPER($t)") }
        "trim" -> madeText(json) { (t) -> scalar("TRIM($t)") }
        // A text past 4,000 bytes, which asText reads as null, is read as a CLOB; an empty one, null as both, is empty (#416).
        "tostring" -> "COALESCE(JSON_SCALAR(${asText(json)}), JSON_SCALAR(${longText(json)}), CASE WHEN ${kind(json)} = 'string' THEN ${literalJson("")} END)"
        // NaN and the infinities, which no NUMBER holds, as Java casts them to a long, as Neo4j does: 0, and the long's ends.
        "tointeger" -> shared(json) { (x) ->
            val double = "JSON_VALUE($x, '\$' RETURNING BINARY_DOUBLE)"
            "CASE WHEN ${kind(x)} = 'boolean' THEN JSON_SCALAR(DECODE(JSON_VALUE($x, '\$'), 'true', 1, 0)) " +
                "WHEN ${kind(x)} <> 'double' THEN JSON_SCALAR(TRUNC(TO_NUMBER(JSON_VALUE($x, '\$') DEFAULT NULL ON CONVERSION ERROR))) " +
                "WHEN $double IS NAN THEN JSON_SCALAR(0) WHEN $double = BINARY_DOUBLE_INFINITY THEN JSON_SCALAR(${Long.MAX_VALUE}) " +
                "WHEN $double = -BINARY_DOUBLE_INFINITY THEN JSON_SCALAR(${Long.MIN_VALUE}) " +
                "ELSE JSON_SCALAR(TRUNC(TO_NUMBER(JSON_VALUE($x, '\$') DEFAULT NULL ON CONVERSION ERROR))) END"
        }
        // TO_BINARY_DOUBLE reads 'nan', 'inf' and 'INFINITY' too, and Neo4j only Java's names, on the text with U+0000 to the
        // space taken off its ends (drivine4j#551): a name is read so trimmed, as TO_BINARY_DOUBLE takes ASCII's spaces alone
        // off. A text with no N in it, a decimal, is read as before; so is any but a text.
        "tofloat" -> shared(json) { (x) ->
            val text = "JSON_VALUE($x, '\$')"
            val trimmed = "LTRIM(RTRIM($text, $JAVA_SPACES), $JAVA_SPACES)"
            val read = "TO_BINARY_DOUBLE($text DEFAULT NULL ON CONVERSION ERROR)"
            "JSON_SCALAR(CASE WHEN ${kind(x)} = 'string' AND INSTR(UPPER($text), 'N') > 0 THEN " +
                "CASE WHEN REGEXP_LIKE($trimmed, '$JAVA_NAMES', 'c') THEN TO_BINARY_DOUBLE($trimmed) END ELSE $read END)"
        }
        // An item read so where it is a text past 32 KB crashed the session: see [listItem].
        "head" -> listItem(json, "'\$[0]'")
        "last" -> listItem(json, "'\$[last]'")
        "abs" -> "CASE WHEN ${kind(json)} = 'double' THEN JSON_SCALAR(ABS(TO_BINARY_DOUBLE(${number(json)}))) ELSE JSON_SCALAR(ABS(${number(json)})) END"
        "keys" -> keys(json)
        else -> null
    }

    /**
     * A JSON path reads no map's keys, so they are read from the map's data guide: each path it lists one step
     * from the top is a key, written `$.name`, or `$."…"` as JSON writes a string where the name is any other.
     * The map is bound first: the data guide's query reads a column of a row outside it, and not an expression of one.
     * The guide's paths are read by their places, as [temporalElements] reads them: a `JSON_TABLE` over the guide of a map
     * that holds a list of temporal values worked out item by item stalls the parse as one over the list does (#331, #347).
     * They are so read for every map, not only one the statement makes hold such a list.
     * The guide is worked out by the lateral view itself, as its one aggregate over `DUAL`: a subquery that works it out,
     * in that view's select list, is worked out once, and every row then had the first row's keys (#414). The keys of
     * 100,000 maps so take 7 s, where a `JSON_TABLE` over each guide takes 4.4 s.
     * Null has no keys, and gives null; a value of another kind fails, as in Neo4j.
     */
    private fun keys(json: String): String = bound(json) { (map) -> keysOrFailure(map, kind(map), keysOf(map)) }

    private fun keysOf(json: String): String {
        val key = """CASE WHEN SUBSTR(d.p, 3, 1) = '"' THEN JSON_VALUE(JSON(SUBSTR(d.p, 3)), '${'$'}') ELSE SUBSTR(d.p, 3) END"""
        val paths = temporalElements("JSON_DATAGUIDE($json, 2)", "dg")
        val guide = """(SELECT JSON_VALUE(dg.item, '${'$'}."o:path"' RETURNING VARCHAR2(4000)) AS p FROM $paths) d"""
        val topLevel = """REGEXP_LIKE(d.p, '^\${'$'}\.(\w+|"([^"\\]|\\.)*")${'$'}')"""
        return "(SELECT COALESCE(JSON_ARRAYAGG(g.k ORDER BY g.k RETURNING JSON), JSON('[]')) FROM (SELECT ${unescapedKey("e.k")} AS k FROM (SELECT $key AS k FROM $guide WHERE $topLevel) e) g)"
    }

    override fun page(skip: String?, limit: String?) = listOfNotNull(skip?.let { "OFFSET $it ROWS" }, limit?.let { "FETCH NEXT $it ROWS ONLY" })

    /**
     * How the statement compiled holds its lists of ids: as text, each id between commas (`,1,2,`), where its longest list
     * fits in a `VARCHAR2`, else as a JSON list (`[1,2]`), which has no limit. One choice for the whole statement, made as it
     * starts ([idsAtMost]), so that every list of it, and every helper over one, is of one form: a path joins a walk's lists
     * to the ids of the pattern's other relationships, and is read back from a row by [storeIds].
     */
    private var idsAsJson = false

    /**
     * Text where [most] ids fit in a `VARCHAR2(4000)`, as [ID_TEXT] bytes each after the first comma, so a walk past 4,000
     * bytes of ids does not fail (ORA-01489, drivine4j#177); JSON for a walk with no bound or one too long, and where
     * [jsonIdsForced]. Text is two to three times the faster to walk.
     */
    override fun idsAtMost(most: Long?) {
        idsAsJson = jsonIdsForced || most == null || most > (SHORT_TEXT - 1) / ID_TEXT
    }

    override fun ids(id: String) = if (idsAsJson) "JSON_ARRAY($id RETURNING JSON)" else "(',' || $id || ',')"

    /** As JSON, each list's ids in turn, a list's in its order: JSON's path reads them in the order they are written. */
    override fun joinIds(lists: List<String>) = when {
        idsAsJson && lists.size == 1 -> lists.single()
        idsAsJson -> "JSON_QUERY(JSON_ARRAY(${lists.joinToString(", ")} RETURNING JSON), '\$[*][*]' RETURNING JSON WITH ARRAY WRAPPER EMPTY ARRAY ON EMPTY)"
        else -> "(${lists.first()}${lists.drop(1).joinToString("") { " || SUBSTR($it, 2)" }})"
    }

    /** As JSON, the list is the JSON list itself. */
    override fun storeIds(json: String) = if (idsAsJson) json else shared(json) { (ids) ->
        val listed = "LISTAGG(x.id, ',') WITHIN GROUP (ORDER BY x.ord)"
        "CASE WHEN $ids IS NOT NULL THEN (SELECT NVL2($listed, ',' || $listed || ',', ',') FROM JSON_TABLE($ids, '\$[*]' COLUMNS (ord FOR ORDINALITY, id NUMBER PATH '\$')) x) END"
    }

    override val noIds get() = if (idsAsJson) "JSON('[]')" else "','"

    override fun idIn(id: String, list: String) =
        if (idsAsJson) "JSON_EXISTS($list, '\$[*]?(@ == \$id)' PASSING $id AS \"id\")" else "INSTR($list, ',' || $id || ',') > 0"

    override fun idsOverlap(a: String, b: String) =
        "EXISTS (${predicateQuery("SELECT 1 FROM ${idRows(a, "ov")} WHERE ${if (idsAsJson) idIn("ov.id", b) else "INSTR($b, ',' || ov.id || ',') > 0"}")})"

    override fun idCount(list: String) =
        if (idsAsJson) "JSON_SCALAR(JSON_VALUE($list, '\$.size()' RETURNING NUMBER))" else "JSON_SCALAR(REGEXP_COUNT($list, ',') - 1)"

    override fun idRows(list: String, alias: String) =
        "JSON_TABLE(${if (idsAsJson) list else "JSON('[' || TRIM(BOTH ',' FROM $list) || ']')"}, '\$[*]' COLUMNS (ord FOR ORDINALITY, id NUMBER PATH '\$')) $alias"

    /** Oracle's recursive queries read nothing of the row they are in. */
    override val walksReadRow = false

    /**
     * A recursive query from each node that meets the seed, each row carrying the node it started from, and the lists of the
     * ids of the nodes it reached and the relationships it took, in the form [idsAsJson] says.
     */
    override fun walk(walk: Walk): Walked {
        val w = walk.step
        val n = "${walk.name}_n"
        val (joins, reached, distinct) = steps(walk, "$w.nid")
        val eids = walk.hops.map { "${it.edge}.eid" }
        val unique = eids.map { if (idsAsJson) "NOT ${idIn(it, "$w.eids")}" else "INSTR($w.eids, ',' || $it || ',') = 0" }
        val conditions = unique + distinct + listOfNotNull(walk.max?.let { "$w.depth < $it" }) + walk.conditions
        // Oracle adapts a step's plan as the statement runs, and a second session that runs the statement then finds no
        // rows where a walk either way goes around a cycle (#182): no plan adapts.
        val select = "SELECT /*+ NO_ADAPTIVE_PLAN */"
        val none = if (idsAsJson) "JSON('[]')" else "CAST(',' AS VARCHAR2(4000))"
        // A JSON list grown in a recursive query is one only RETURNING JSON: without, it is text, and not the seed's JSON (ORA-01790).
        fun appended(list: String, ids: List<String>) = "JSON_TRANSFORM($list, ${ids.joinToString(", ") { "APPEND '\$' = $it" }} RETURNING JSON)"
        val step = when {
            // Walked backwards, each node it leaves goes first, so its nodes end with the one it started from.
            walk.backwards && idsAsJson ->
                "$w.depth + 1, JSON_TRANSFORM($w.nids, INSERT '\$[0]' = $w.nid RETURNING JSON), JSON_TRANSFORM($w.eids, INSERT '\$[0]' = ${eids.single()} RETURNING JSON)"
            walk.backwards -> "$w.depth + 1, ',' || $w.nid || $w.nids, ',' || ${eids.single()} || $w.eids"
            idsAsJson -> "$w.depth + 1, ${appended("$w.nids", reached)}, ${appended("$w.eids", eids)}"
            else -> "$w.depth + 1, $w.nids${reached.joinToString("") { " || $it || ','" }}, $w.eids${eids.joinToString("") { " || $it || ','" }}"
        }
        val text = listOf(
            "WITH $w (src, nid, depth, nids, eids) AS (",
            "    SELECT $n.nid, $n.nid, 0, $none, $none",
            "    FROM $nodes $n${walk.seed?.let { " WHERE ${it(n)}" }.orEmpty()}",
            "    UNION ALL",
            "    $select $w.src, ${if (walk.backwards) reached.single() else reached.last()}, $step",
            "    FROM $w",
            joins.joinToString("\n") { "    $it" },
            "    WHERE ${conditions.joinToString(" AND ")}",
            // A walk may come back to a node it left, which Oracle takes for a cycle unless told what one is (ORA-32044, a
            // quantified path pattern's walk of two hops a step among them): a step takes no relationship twice, so no row's
            // relationships are an earlier row's. A JSON list is no cycle column, so a JSON walk names its depth, which no
            // row has the same of as a row before it: its relationships are kept apart by JSON_EXISTS.
            ") CYCLE ${if (idsAsJson) "depth" else "eids"} SET looped TO 'Y' DEFAULT 'N'",
            "SELECT src, nid, nids, eids FROM $w WHERE depth >= ${walk.min}",
        ).joinToString("\n")
        return Walked(
            "(\n${indent(text)}\n) ${walk.name}",
            "${walk.name}.src = ${walk.from} AND ${walk.name}.nid = ${walk.to}",
            "${walk.name}.eids",
            "${walk.name}.nids",
        )
    }

    override fun nodeJson(node: Value.Node) =
        "CASE WHEN ${node.nid} IS NOT NULL THEN JSON_TRANSFORM(${node.props}, SET ${OracleSql.path(Stamps.PROPERTY)} = ${node.stamp} IGNORE ON NULL) END"

    /**
     * A function the query declares, `WITH FUNCTION`, that folds the list: Oracle's recursive queries read nothing
     * of the row they are in. The step reads what it reads of the row from the map it is given. A procedure's
     * queries call no function it declares, so a statement that writes takes no `reduce`; nor does the step of one,
     * whose queries are its function's own.
     */
    override fun reduce(
        name: String,
        initial: String,
        list: String,
        step: (accumulator: String, item: String) -> String,
        context: () -> String,
        contextStep: (accumulator: String, item: String, context: String) -> String,
    ): String {
        if (procedural) throw CompilerException("reduce() does not run on Oracle in a statement that writes: its block calls no function of its own from SQL.")
        if (folding) throw CompilerException("reduce() does not run on Oracle in the step of a reduce(): its function calls no function of the query's from SQL.")
        val function = "cy_$name"
        val given = context()
        folding = true
        val folded = try {
            contextStep("cy_value", "cy_step.item", "cy_context")
        } finally {
            folding = false
        }
        declare(
            listOf(
                "FUNCTION $function(cy_initial JSON, cy_list JSON, cy_context JSON) RETURN JSON IS",
                "    cy_value JSON := cy_initial;",
                "    cy_kind VARCHAR2(20);",
                "BEGIN",
                "    SELECT JSON_VALUE(cy_list, '\$.type()') INTO cy_kind FROM DUAL;",
                "    IF cy_kind IS NULL OR cy_kind <> 'array' THEN RETURN NULL; END IF;",
                "    FOR cy_step IN (SELECT s.item FROM JSON_TABLE(cy_list, '\$[*]' COLUMNS (item_no FOR ORDINALITY, item JSON PATH '\$')) s ORDER BY s.item_no) LOOP",
                indent("    SELECT $folded INTO cy_value FROM DUAL;"),
                "    END LOOP;",
                "    RETURN cy_value;",
                "END;",
            ).joinToString("\n")
        )
        return "$function($initial, $list, $given)"
    }

    /** Whether the step of a `reduce` is being written, as its function's own: see [reduce]. */
    private var folding = false

    /** As many rows as the range has numbers, from a hierarchical query of one row. */
    override fun range(from: String, to: String, step: String) = shared(from, to, step) { (first, last, by) ->
        val count = "FLOOR(($last - $first) / $by) + 1"
        "(SELECT COALESCE(JSON_ARRAYAGG($first + (r.n - 1) * $by ORDER BY r.n RETURNING JSON), JSON('[]')) " +
            "FROM (SELECT LEVEL n FROM DUAL CONNECT BY LEVEL <= GREATEST($count, 1)) r WHERE r.n <= $count)"
    }

    override val temporalSql = OracleTemporalSql(sharedList, { procedural }, if (eraStored) graph else null, { callsStoredEra = true }) {
        if (procedural || folding) null else TEMPORAL_KEY
    }

    /** The query's own [TEMPORAL_KEY], where it calls it: see [OracleTemporalSql.storedKeyOf]. */
    override fun calledFunctions(sql: String) = if (sql.contains("$TEMPORAL_KEY(")) listOf(temporalKeyFunction(TEMPORAL_KEY)) else emptyList()

    /**
     * Oracle merges a view of no table into the subquery that reads it, and where that subquery is bound in
     * another and the row reads another property, the merged query reads the value as null: each is kept apart.
     */
    override fun boundSelect(columns: String) = "SELECT /*+ NO_MERGE */ $columns"

    /**
     * A value worked out by temporal arithmetic inline is costly ([costly]): merged into the query that reads it, it was written
     * out again at each read, and Oracle took minutes to plan a `min()` of a moved moment over three rows (drivine-cypher-spec#514;
     * `oracle/moved-min/`).
     */
    override val marksInlineTemporalArithmetic get() = true

    /** Kept apart as [called] keeps a query apart, by `NO_MERGE`. */
    override fun fenced(query: String) = called(query)

    override val calledKeepsApart get() = true

    override val elementsOfJsonNull get() = true

    /**
     * Read only of an object, as [keyed] reads a key the row gives: a written or given key's path is lax, and read into a list's
     * items, so a list of one map gave that map's entry, where Postgres and SQLite give null (drivine-cypher-spec#488).
     */
    override fun objectKeyed(json: String, read: (String) -> String) = shared(json) { (x) -> "CASE WHEN ${kind(x)} = 'object' THEN ${read(x)} END" }

    /**
     * Oracle merges a `CALL { … }` query into the row's query that joins it, and a value bound in that row from what
     * the query returns is then read as null (`CALL { WITH n RETURN n.day AS d } RETURN d + duration('P1D')`).
     *
     * One that keeps its rows distinct is not decorrelated either (`NO_DECORRELATE`): where it keeps distinct a value of the
     * row's own `UNWIND`, or one worked out of it, Oracle reads the outer value as null when it decorrelates the lateral
     * (drivine4j#502). `UNWIND [1, 1, 2] AS i CALL (i) { WITH DISTINCT i RETURN i AS j } RETURN i, j` gave j null on each row,
     * and the `WHERE` of a `WITH DISTINCT i WHERE i > 1` kept none; a node or a property of the row was read right. Seen on
     * Oracle 23.26 (gvenzl/oracle-free 23). Any other query is decorrelated as before. Such a query is told by its text, a
     * `SELECT DISTINCT` at any depth ([selectsDistinct]), so the parts of a `UNION` in a `CALL` and `db.labels()`'s query are
     * hinted too, though each read right without, and so are a query [once] keeps apart, a `WITH`'s query kept apart, as
     * one that passes a path on is, and one whose string holds those words: the hint changes a plan, not its rows. `count(DISTINCT …)` read right, and is not hinted.
     * A `DISTINCT` that keeps the order of its rows is written as no `SELECT DISTINCT`, but numbers its rows and groups them
     * (#316): it is told by its text too, at any depth ([NUMBERED_DISTINCT]); and so is one that groups its rows by an item's
     * value, a `DISTINCT` written as a `GROUP BY` ([distinctGrouped]), or a group, by the item it works out of its group
     * ([GROUPED_ITEM]; drivine-cypher-spec#547), or by a list's or a map's keys ([CONTAINER_GROUPED]; drivine-cypher-spec#587).
     */
    override fun called(query: String) =
        "SELECT /*+ NO_MERGE${if (selectsDistinct(query) || NUMBERED_DISTINCT.containsMatchIn(query) || GROUPED_ITEM in query ||
            CONTAINER_GROUPED.containsMatchIn(query)) " NO_DECORRELATE" else ""} */ * FROM (\n${indent(query)}\n)"

    /** A fragment's term [sql] with its reads routed as a statement's are: see [finished]. */
    override fun finishedTerm(sql: String) = OracleLongReads.routed(sql)

    /**
     * Each read of a stored value as JSON left off the CLOB route is routed it: a long text property read as a direct member of
     * a list or a map, or as a nested property, is routed the CLOB way on Oracle, to avoid an Oracle server defect
     * (drivine4j#670). See [OracleLongReads].
     */
    override fun finished(compiled: CompiledCypher): CompiledCypher {
        val routed = finishedTerm(compiled.sql)
        return compiled.copy(sql = if (readsAsText && !procedural && !typed) readAsText(routed) else routed)
    }

    /**
     * The read [query] with each row's value, its `result`, given as its text in Oracle's extended JSON, as a `CLOB`:
     * `JSON_SERIALIZE(… RETURNING CLOB EXTENDED)`, as a write's rows are with [rowsAsText]. A whole number keeps its
     * digits, and a float is marked as one (`{"${'$'}numberDouble": 2}`), where a host's driver reads a `JSON` value's
     * numbers through a double of its own: node-oracledb does (liberation-data/drivine-cypher-spec#198). The rows are
     * numbered in [query]'s order and given in it. A hint [query] starts with is the statement's, so it starts the
     * statement still. The functions [query] declares before it (`WITH FUNCTION …`, a `reduce`'s) start it still too: Oracle
     * refuses them in a subquery (ORA-32034). Not where the statement is compiled typed, whose rows hold more columns than
     * `result`.
     */
    private fun readAsText(query: String): String {
        val declared = if (query.startsWith("WITH\nFUNCTION ")) query.lastIndexOf(DECLARED_END) + DECLARED_END.length else 0
        val read = query.substring(declared)
        val hint = LEADING_HINT.find(read)
        val (head, inner) = if (hint == null) "SELECT" to read else "SELECT ${hint.groupValues[1]}" to "SELECT " + read.substring(hint.range.last + 1)
        val numbered = "SELECT cy_q.result, ROWNUM AS cy_n FROM (\n${indent(inner)}\n) cy_q"
        return query.substring(0, declared) +
            "$head JSON_SERIALIZE(cy_r.result RETURNING CLOB EXTENDED) AS result FROM (\n${indent(numbered)}\n) cy_r\nORDER BY cy_r.cy_n"
    }

    /**
     * A fragment's hints: `NO_JSON_TABLE_TRANSFORM` always, and [NO_FEEDBACK] where a term tests a node's labels as one read by
     * its key, as [planned] gives a statement. [planned] hints a statement against Oracle's JSON table transformation where a
     * comparison reads a property by its own path, an item of a list is read by its place, or the graph's tables are read
     * twice or more: a fragment is a part of the library's query, whose FROM the module doesn't see, and which reads the graph's
     * tables beside the fragment's own reads, so it is hinted whatever it reads. The cost is a rewrite Oracle doesn't make,
     * which a statement that compares a property forgoes too; without it Oracle 23 may give a comparison the wrong truth.
     */
    override fun fragmentHints(terms: List<String>): List<String> {
        val text = terms.joinToString("\n")
        return listOfNotNull(NO_JSON_TABLE_TRANSFORM, NO_FEEDBACK.takeIf { keyed.any { it in text } })
    }

    /**
     * Sets Oracle's per-statement reads back, so a compiler reused after a statement compiles the next as a fresh one does
     * (drivine-cypher-spec#540): which of the graph's stored functions it calls ([callsStoredNullsEqual], [callsStoredEra],
     * [callsStoredTemporalArithmetic], read back as [org.drivine.cypher.api.StoredFunctions]); its parameters read as extended
     * JSON ([extended], [extendedParameters]), whose leak read a later write's same-named `{"${'$'}numberLong": …}` map as a float,
     * the wrong value; and the reads it hints ([readsCompared], [readsByPlace], [keyed]) and plans for one row ([oneRow]).
     */
    override fun started() {
        super.started()
        callsStoredNullsEqual = false
        callsStoredEra = false
        callsStoredTemporalArithmetic = false
        extended.clear()
        extendedParameters.clear()
        readsCompared = false
        readsByPlace = false
        keyed.clear()
        oneRow.clear()
    }

    override fun startHints(): Any? = (readsCompared to readsByPlace).also { readsCompared = false; readsByPlace = false }

    override fun endHints(saved: Any?) {
        val (compared, byPlace) = saved as Pair<*, *>
        readsCompared = compared as Boolean
        readsByPlace = byPlace as Boolean
    }

    /**
     * A query that reads the graph's tables twice or more is not rewritten by Oracle's JSON table transformation
     * (`NO_JSON_TABLE_TRANSFORM`), which reads several JSON values of a column, `n1.props`, by one `JSON_TABLE`: so
     * rewritten, a node's table beside another table, or beside a subquery of one, lost the tests of that node's labels
     * and properties, and the query gave rows its pattern doesn't have, and values of the wrong node (#415):
     * `MATCH (a:N1), (b:N2) RETURN a.n + b.n` gave a row for each two nodes, and so did `a.n - a.m`, `toUpper(a.s),
     * size(a.s)` and `a.l + b.l`. Seen on Oracle 23.26.3 (gvenzl/oracle-free 23). The hint is the statement's, whichever
     * query of it holds it, so the outermost one holds it. A query of one table reads as it did, none lost a test, but where
     * a comparison reads a property by its own path (see [readsCompared]), or an item of a list is read by its place (see
     * [readsByPlace]).
     *
     * A query that tests a node's labels as [keyedLabels] writes them, to read it by its key, is planned without statistics
     * feedback (`OPT_PARAM('_optimizer_use_feedback' 'false')`, [NO_FEEDBACK]). Oracle (23.26) estimates one row from the
     * index over labels, and plans the keyed read on a cursor's first run; the run's feedback then corrects that one row to
     * the label's count, and Oracle plans the next two runs again, reading every node in the label's text form and the index
     * once for each, before it went back to the keyed plan for the fourth run and after: `MATCH (a:Big) MATCH (b:Big) WHERE
     * a = b` took 7 ms, then 1,482 ms and 1,526 ms, then 7 ms over 4,000 nodes, so each new cursor paid the cost #578 took
     * away twice (#585). The hint leaves the first run's plan as it was. It is the statement's, so the outermost query holds it.
     *
     * A query of a procedure that reads the rows of a `FOREACH` or a `CALL { … }` written for each row alone is planned for
     * one row of them first: see [oneRowPlanned].
     */
    override fun planned(query: String): String {
        val estimated = oneRowPlanned(query)
        val hints = listOfNotNull(
            NO_JSON_TABLE_TRANSFORM.takeIf { readsCompared || graphTables(estimated).let { it >= 2 || readsByPlace && it == 1 } },
            NO_FEEDBACK.takeIf { keyed.any { it in estimated } },
        ).joinToString(" ")
        if (hints.isEmpty()) return estimated
        // SPIKE: MatchGroup.range is not in common Kotlin; group 1 of HINTED runs from after `SELECT /*+ ` to before ` */`.
        // Only a query that starts so is hinted at 0, as HINTED's match is asked to be: searched for whole, a long query with no
        // hint at its start took time off the JVM (drivine-cypher-spec#561).
        val given = if (estimated.startsWith("SELECT /*+ ")) HINTED.find(estimated)?.takeIf { it.range.first == 0 } else null
        return if (given != null) estimated.replaceRange("SELECT /*+ ".length, given.range.last + 1 - " */".length, "${given.groupValues[1]} $hints")
        else estimated.replaceFirst(Regex("^SELECT "), "SELECT /*+ $hints */ ")
    }

    /**
     * The aliases of the `JSON_TABLE`s that read [ROWS] where a `FOREACH` or a `CALL { … }` is written for each row alone
     * ([rowAlone]): kept as text, as [keyed] is, and looked for in the query [planned] is given.
     */
    private val oneRow = mutableSetOf<String>()

    /**
     * [query] with each query of it that reads the rows of a `FOREACH` or a `CALL { … }` written for each row alone
     * ([oneRow]) told they are one row (`CARDINALITY(r 1)`), in its own query's hint, where Oracle reads it: one in the
     * statement's outermost query left the plan as it was. Oracle estimates 8,168 rows for a `JSON_TABLE` over a variable,
     * and joined the node table to them by a hash join over all its nodes, so a `CALL (n) { SET … RETURN n.i AS j }`
     * read every node for each row (191 buffers a row over 10,000 nodes, 38 over 2,000), and took 20 s over 10,000 rows
     * where it took 1 s over 2,000 (#588). Told of one row, Oracle reads each node by its key: 3 buffers a row, at any size.
     */
    private fun oneRowPlanned(query: String): String =
        oneRow.fold(query) { text, alias ->
            val read = Regex("""FROM JSON_TABLE\(${Regex.escape(ROWS)}, '\$\[\*]' COLUMNS \(item_no FOR ORDINALITY, item JSON PATH '\$'\)\) ${Regex.escape(alias)}\b""")
            // An alias names one source of the statement, so one query reads it.
            val select = read.find(text)?.let { owningSelect(text, it.range.first) } ?: return@fold text
            val hint = "CARDINALITY($alias 1)"
            val after = select + "SELECT ".length
            if (text.startsWith("/*+ ", after)) text.indexOf(" */", after).let { end -> text.replaceRange(end, end, " $hint") }
            else text.replaceRange(after, after, "/*+ $hint */ ")
        }

    /**
     * Where the `SELECT` whose `FROM` is at [from] in [query] begins: read back from there, past the brackets of its select
     * list and the quotes of its texts; null where a bracket opens before it.
     */
    private fun owningSelect(query: String, from: Int): Int? {
        var depth = 0
        var at = from - 1
        while (at >= 0) {
            when (query[at]) {
                '\'' -> at = query.lastIndexOf('\'', at - 1).takeIf { it >= 0 } ?: return null
                ')' -> depth++
                '(' -> if (depth == 0) return null else depth--
                'S' -> if (depth == 0 && query.startsWith("SELECT ", at) && (at == 0 || !query[at - 1].isLetterOrDigit() && query[at - 1] != '_')) return at
            }
            at--
        }
        return null
    }

    /**
     * Each label test of a node's labels the index over labels would answer ([hasLabel]) written by the labels' text instead
     * ([OracleSql.holdsLabel]), in each query of the subquery, a `LATERAL`'s too. Oracle (23.26) crashed the session (ORA-07445
     * `[qjsnmvFindOpt()+16] [SIGSEGV]`, in the multivalue index over labels; ORA-03113 to the client) planning `DELETE FROM
     * <edges> WHERE eid IN (SELECT … FROM <nodes> n1 LEFT JOIN LATERAL (… <nodes> n2 …) …)` of `MATCH (a:X) OPTIONAL MATCH
     * (a)-[r:R]->(:X {k: 2}) DELETE r`, and the `DETACH DELETE m` of `OPTIONAL MATCH (a)-[:R]->(m:X {k: 3})` alike, where
     * transactions that deleted and read nodes of the label had rolled back (#595). Off the index it ran clean; with
     * `NO_ADAPTIVE_PLAN` (already the session's) or `NO_INDEX` on the outer node alone it crashed as often. The subquery
     * then reads the outer node's table whole, once, and the lateral's node by its key.
     */
    override fun deletedIds(query: String): String {
        val sql = super.deletedIds(query)
        val out = StringBuilder(sql.length)
        var done = 0
        var from = 0
        while (true) {
            val test = INDEXED_LABEL.find(sql, from) ?: break
            // The label's JSON string, read by its escapes, then `")')` after it.
            val open = test.range.last
            val end = SqlText.scanQuoted(sql, open, '"', SqlText.Escape.BACKSLASH)
            if (end < 0 || !sql.startsWith(")')", end)) {
                from = test.range.first + 1
                continue
            }
            val label = sql.substring(open + 1, end - 1).replace("''", "'").replace(Regex("""\\(.)"""), "$1")
            out.appendRange(sql, done, test.range.first).append(OracleSql.holdsLabel(test.groupValues[1], label))
            done = end + ")')".length
            from = done
        }
        return if (done == 0) sql else out.appendRange(sql, done, sql.length).toString()
    }

    /** A read of the graph's node or relationship table: see [planned]. */
    private val graphTable = Regex("\\b(?:${Regex.escape(nodes)}|${Regex.escape(edges)}) \\w")

    /**
     * How many reads of the graph's tables [query] holds, as [graphTable]'s `findAll` counts them, but no more than 2, which is
     * all [planned] asks: each is looked for where the table's name is ([graphTable] in a window of it and the characters its
     * `\b` reads), not by the regex over the whole query, which off the JVM took a third of a compile's time over a statement
     * that writes (drivine-cypher-spec#561).
     */
    internal fun graphTables(query: String): Int {
        var count = 0
        var from = 0
        while (count < 2) {
            val at = listOf(query.indexOf(nodes, from), query.indexOf(edges, from)).filter { it >= 0 }.minOrNull() ?: break
            val name = if (query.startsWith(nodes, at)) nodes else edges
            var before = at - 1
            while (before > 0 && query[before].code >= 0x80) before--
            val end = at + name.length + 2
            if (end <= query.length && graphTable.find(query.substring(maxOf(0, before), end))?.let { it.range.last + 1 == end - maxOf(0, before) } == true) {
                count++
                from = end
            } else from = at + 1
        }
        return count
    }

    /**
     * An optional join is on `1 = 1`, not `ON TRUE`: in a scalar subquery, as a `COUNT { … }` is, Oracle refuses a join on
     * `TRUE` followed by a `WHERE … AND …` (ORA-00907), and crashes the session on one without (ORA-07445 in `qcsjccqb`,
     * ORA-03113 to the client) (#338). See docs/oracle-on-true-in-scalar-subquery-crash.md.
     */
    override fun lateral(query: String, name: String, optional: Boolean, columns: List<Pair<String, Boolean>>): String =
        if (optional) "LEFT JOIN LATERAL (\n${indent(query)}\n) $name ON 1 = 1" else super.lateral(query, name, optional = false, columns)

    /**
     * Oracle refuses an `ORDER BY` that ends the query of an `EXISTS` (ORA-00907), and the query of an `EXISTS { UNWIND … }`
     * ends in one, the order of the list's items, as does one whose body has its own `ORDER BY` (drivine4j#449). It is read
     * from a derived table, as a `COUNT { … }`'s is, where Oracle takes an `ORDER BY`, and where one that a `LIMIT` or a `SKIP`
     * of the body reads still picks the rows they keep.
     */
    override fun existsQuery(query: String) = "SELECT 1 FROM (\n${indent(query)}\n)"

    /**
     * Oracle 23.26 gets the `EXISTS` of a query that reads no table, only the row it is in, wrong where its truth is a value (an
     * item, a `CASE`, an order) rather than a `WHERE`'s: false or null, whatever the query finds. `EXISTS { MATCH (m:Movie) RETURN
     * m.title }` of a node `m` bound already, `EXISTS { (m:Movie) }` and `EXISTS { WITH m WHERE m:Movie RETURN m }` compile to
     * such a query: a test of the row's labels in a `SELECT` with no `FROM`, or a derived table of one. `FROM DUAL`, `NO_UNNEST`
     * and `ROWNUM` don't help. So its truth is its rows counted, as a `COUNT { … }`'s query is, which Oracle gets right; a query
     * of the row alone has few. An `EXISTS` is written as it was only where both its Cypher ([readsTable]) and its SQL
     * ([OracleSql.readsTable]) read a table for certain: either may miss one, which costs a count, and a word of the SQL taken
     * for a source wrongly, as the `FROM` of an `EXTRACT` once was, is not enough alone. The spec's case "EXISTS { } and COUNT { } of the row alone" holds each form to Neo4j's answers.
     */
    override fun existsOf(query: String, laidOut: Boolean, readsTable: Boolean): String =
        if (readsTable && OracleSql.readsTable(query)) super.existsOf(query, laidOut, true)
        else "((${OracleSql.uncoalesced("SELECT count(*) FROM (\n${indent(query)}\n) ex")}) > 0)"

    /**
     * Each subquery a condition reads is hinted against Oracle's subquery coalescing, `SELECT /*+ NO_COALESCE_SQ */`, in its
     * own `SELECT` ([OracleSql.uncoalesced]). Oracle 23.26 merged an `OR` of two correlated subqueries wrongly and kept only
     * the rows the first one matched: `MATCH (g:GuideUser) WHERE EXISTS { (g)-[:IS_WEB_USER]->(:Anonymous) } OR EXISTS {
     * (g)-[:IS_WEB_USER]->(:Registered) } RETURN g.uuid` gave one guide where Neo4j gives two (drivine-cypher-spec#252). The
     * hint helps only in the subquery itself, not given to the statement. `OraclePredicateSubqueryTest` holds every compiled
     * statement of the spec to it.
     */
    override fun predicateQuery(query: String) = OracleSql.uncoalesced(query)

    /**
     * Flags the pattern opens with, `(?i)`, are Oracle's match parameter, Java's `s` its `n`. The whole of the text
     * matches, as `=~` asks: it starts at `\A` and ends at `\z`, the text's start and end, which `(?m)` leaves as they are,
     * and Oracle's `$` also matches before a line break that ends the text. Under `(?m)`, Oracle's own `^` and `$` match
     * at a line break only where nothing in the pattern reads past it: `x$\n^ab` matches no text. Each `(?:` is written `(`
     * ([noncapturingAsGroups], #242).
     */
    override fun matches(text: String, pattern: String) = shared(pattern) { (p) ->
        val flags = "REGEXP_SUBSTR($p, '^\\(\\?([a-z]+)\\)', 1, 1, NULL, 1)"
        "REGEXP_LIKE($text, '\\A(' || ${backreferencesShifted(noncapturingAsGroups("REGEXP_REPLACE($p, '^\\(\\?[a-z]+\\)', '')"))} || ')\\z', NVL(REPLACE($flags, 's', 'n'), 'c'))"
    }

    /**
     * [pattern] with each group that captures nothing, `(?:`, that no backslash escapes, written `(`: Oracle reads no such
     * group, and matched nothing where a pattern wrote one (drivine-cypher-spec#242). A group that captures is the same match
     * where the pattern writes no backreference, as one that writes both is refused ([Patterns.refusal]); and one written in
     * a character class, or any other group of its own syntax, is refused too ([storeRefusal]). Twice over, as a `(?:` just
     * after another, `(?:(?:a))`, is not found until the one before it is. A pattern that writes none is left as it is.
     */
    private fun noncapturingAsGroups(pattern: String) =
        if (patternGiven?.let(Patterns::holdsNoncapturing) != true) pattern else (1..2).fold(pattern) { x, _ ->
            """REGEXP_REPLACE($x, '(^|[^\\])((\\\\)*)\(\?:', '\1\2(')"""
        }

    /** A pattern the statement gives that writes a group of its own syntax Oracle can't read as Java does: see [Patterns.oracleRefusal]. */
    override fun storeRefusal(pattern: String) = Patterns.oracleRefusal(pattern)

    /**
     * A pattern worked out as the statement runs that writes a group of its own syntax, `(?` that no backslash escapes, but for
     * a leading flag group: Oracle can't be given it to read as Java does, as the compiler can't read its form (#242).
     */
    override fun refusedComputed(text: String) =
        """REGEXP_LIKE(REGEXP_REPLACE($text, '^\(\?[a-z]+\)', ''), '(^|[^\\])(\\\\)*\(\?')"""

    /**
     * [pattern] with each backreference that no backslash escapes, `\1` to `\8`, numbered one more: Oracle has no group that
     * captures nothing, so the group [matches] holds the pattern in is the first, and the pattern's own are numbered from the
     * second (#236). Each number is moved from the highest down, so none is moved twice; and twice over, as a backreference
     * just after another, `(a)\1\1`, is not found until the one before it is. Only a pattern the statement gives writes a
     * backreference here: one past `\8`, or otherwise out of what the stores answer as Java does, is refused as it is
     * compiled ([Patterns.refusal]), and one worked out as the statement runs is refused as it runs. A pattern that writes
     * none, as most don't, is left as it is: the sixteen calls would triple the SQL of each `=~`.
     */
    private fun backreferencesShifted(pattern: String) =
        if (patternGiven?.let(Patterns::holdsBackreference) != true) pattern else (8 downTo 1).fold(pattern) { x, n ->
            (1..2).fold(x) { y, _ -> """REGEXP_REPLACE($y, '(^|[^\\])((\\\\)*)\\$n', '\1\2\\${n + 1}')""" }
        }

    /** An escape of Java's that Oracle reads as its letter, one in a class, where Oracle has none, a class within a class, and `^` or `$` under `m`: [PatternWriter]. */
    override fun misreadComputed(text: String) =
        "REGEXP_LIKE($text, ${literal(Patterns.ORACLE_MISREAD)}) OR REGEXP_LIKE($text, ${literal(Patterns.ORACLE_LINES)}, 'n')"

    override val patternDialect = PatternWriter.Dialect.ORACLE

    override fun holdsBackreference(text: String) = "REGEXP_LIKE($text, ${literal(Patterns.BACKREFERENCE)})"

    /**
     * The text as JSON writes it, with each separator as JSON writes it made the end of one string and the start of the next.
     * A `VARCHAR2` is cut off past 4,000 bytes where `REPLACE` makes it longer, so a text is split as one only where what it
     * is made cannot be longer, each of its bytes written as six at most (`\u0001`), and else as a CLOB: see [texts].
     */
    override fun split(text: String, separator: String) = shared(text, separator) { (t, s) ->
        // A separator past 4,000 bytes is a CLOB too, and written as one (ORA-40478).
        fun serialized(x: String) = if (long) "JSON_SERIALIZE(JSON_SCALAR($x) RETURNING CLOB)" else "JSON_SERIALIZE(JSON_SCALAR($x))"
        val written = serialized(t)
        val separatorWritten = "SUBSTR(${serialized(s)}, 2, LENGTH(${serialized(s)}) - 2)"
        val fits = if (long) "" else " AND LENGTHB($t) <= ${(SHORT_TEXT - 2) / 6}"
        "CASE WHEN $t IS NOT NULL AND $s IS NOT NULL$fits THEN JSON('[' || REPLACE($written, $separatorWritten, '\",\"') || ']') END"
    }

    /**
     * A `VARCHAR2` is cut off past 4,000 bytes where `REPLACE` makes it longer: as one only where it cannot be, as each
     * [search] made [replacement] grows the text by their ratio at most, and else null, so [texts] replaces in a CLOB. Their
     * lengths are worked out here where the statement gives them, and not for each row.
     */
    override fun replaceText(text: String, search: String, replacement: String, searchBytes: Int?, replacementBytes: Int?): String {
        val replaced = "REPLACE($text, $search, $replacement)"
        if (long) return replaced
        if (searchBytes != null && replacementBytes != null) {
            return if (replacementBytes <= searchBytes) replaced else "CASE WHEN LENGTHB($text) * $replacementBytes <= ${SHORT_TEXT * searchBytes} THEN $replaced END"
        }
        val (s, r) = (searchBytes?.toString() ?: "LENGTHB($search)") to (replacementBytes?.toString() ?: "LENGTHB($replacement)")
        return "CASE WHEN $r <= $s OR LENGTHB($text) * $r <= $SHORT_TEXT * $s THEN $replaced END"
    }

    /** What to replace is null where it is empty, so [textsOf] has told it apart, by its length: see [madeText]. */
    override fun replaced(text: String, search: String, replacement: String, searchBytes: Int?, replacementBytes: Int?) =
        scalar(replaceText(text, search, replacement, searchBytes, replacementBytes))

    /** Each character of the text, as [writtenOf] writes it, is made a string of its own: see [perCharacter]. The text is not empty: see [textsOf]. */
    override fun characters(text: String) = "JSON('[' || SUBSTR(${perCharacter(text, ",\"\\1\"")}, 2) || ']')"

    /**
     * Made of the texts as [writtenOf] writes them, as [characters] is, and put together by `REPLACE`: each character with
     * `","` after it, which is in no text JSON writes but there, as a quote is written `\"`, and each of those made the
     * replacement. `REPLACE` takes no replacement past 32 KB (ORA-22828), here of the replacement as it is written.
     */
    override fun spaced(text: String, replacement: String) =
        "JSON('\"' || ${unquoted(replacement)} || REPLACE(${perCharacter(text, "\\1\",\"")}, '\",\"', ${unquoted(replacement)}) || '\"')"

    private fun unquoted(written: String) = "SUBSTR($written, 2, LENGTH($written) - 2)"

    /**
     * The characters of the text [written] as JSON, each made [made], in which `\1` is the character. A character past U+FFFF
     * is two escapes, a high surrogate's and a low one's, which are one character here, as in Neo4j.
     */
    private fun perCharacter(written: String, made: String) =
        "REGEXP_REPLACE(${unquoted(written)}, '(\\\\u[Dd][89ABab]..\\\\u....|\\\\u....|\\\\.|.)', '$made')"

    /** Oracle has no reverse of a text that it documents: its characters, read from the last, put together by `LISTAGG`. */
    override fun reverseText(text: String) = shared(text) { (t) ->
        "(SELECT LISTAGG(SUBSTR($t, LEVEL, 1)) WITHIN GROUP (ORDER BY LEVEL DESC) FROM DUAL CONNECT BY LEVEL <= LENGTH($t))"
    }

    /**
     * `LISTAGG` gives a `VARCHAR2`, and fails past 4,000 bytes (ORA-01489), so a CLOB that [texts] gives (#311) is reversed in
     * pieces, as JSON: see [reversedPieces]. The CLOB is bound once, as each piece reads it, and bound as a CLOB by `TO_CLOB`:
     * of a literal, `reverse('Keanu')` or `reverse([1, 2, 3])`, Oracle otherwise finds no one `DBMS_LOB.SUBSTR` to call (PLS-307).
     */
    override fun reversedText(text: String) = if (long) bound("TO_CLOB($text)") { (t) -> reversedPieces(t) } else super.reversedText(text)

    /**
     * The kind of a property `reverse()` is given, read by the property's own path, `JSON_VALUE(n1.props, '$.t.type()')`, as
     * [texts] reads its text (see [direct]); of any other value, as [typeOf] reads it.
     *
     * **A workaround for the Oracle bug of [itemProperty] (#538), to be removed with it.** Read from the property taken out as
     * JSON, `JSON_VALUE(JSON_QUERY(n1.props, '$.t' RETURNING JSON), '$.type()')`, the kind of a text past 32 KB closed the
     * session over two rows or more (ORA-03113, or ORA-00600 `[kghfrh:ds]`), as #255's did: returned, measured, searched, in
     * a `WHERE`, passed on and in a write. Read by its path, a short text's kind costs a little less than before: 20,000
     * rows of `RETURN reverse(n.name)` take about 310 ms, against 335 to 340 ms. To remove it, delete this override with
     * [itemProperty]'s, once an Oracle release no longer crashes on the repro in `docs/oracle-long-json-string-crash.md`,
     * and `CypherQueryOracleTest`'s "a text past 32 KB reversed" test still passes without it.
     */
    override fun reversedKind(json: String) = direct(typeOf(json), json)

    /**
     * The CLOB [text] reversed as a JSON text: cut into pieces of [REVERSED_PIECE] of its UTF-16 units, each a `VARCHAR2`
     * reversed by [reverseText], and the pieces put together last to first.
     *
     * A CLOB counts a character past U+FFFF as two units, and refuses a cut that starts between them (ORA-22831), so a piece
     * that would end on the first of two takes the second too, and the next starts after it: `REGEXP_SUBSTR` reads the
     * character at a unit, two units where one starts there, and from that unit, not from the text's start, so each piece of
     * a long text takes as long.
     *
     * The pieces are put together as a JSON list, each after an `x`, written in ASCII: a `","x` in it is then only ever
     * between two of them, as a quote in a text is written `\"`, so removing each, and the first `x`, leaves a list of one
     * text, which is taken out of it as text, in ASCII, and read as JSON, as [listItem] takes a text out through its text.
     * A null text has one piece, as a hierarchical query has a first row, which is left out, so the list is null, and so is
     * the text. Written otherwise, a character past U+FFFF whose two units are the 4,000th and the 4,001st of a CLOB Oracle
     * has made, as a CLOB put together or cut is, comes out of `JSON_SCALAR`, `JSON_ARRAY` and `JSON_OBJECT` as two U+FFFD;
     * in ASCII it is written `\uD83D\uDE00`, and read back whole. The pieces are `VARCHAR2`s.
     *
     * **A workaround for the Oracle bug of [itemProperty] (#538), to be removed with it.** Taken out of the list as JSON,
     * `JSON_QUERY(list, '$[0]' RETURNING JSON)`, a text past 32 KB closed the session over two rows (ORA-03113, or ORA-00600
     * `[kghfrh:ds]`), as #255's did. To remove it, take the text out as JSON again, once an Oracle release no longer crashes on
     * the repro in `docs/oracle-long-json-string-crash.md`, and `CypherQueryOracleTest`'s "a text past 32 KB reversed" test
     * still passes without it.
     */
    private fun reversedPieces(text: String): String {
        fun pairStarts(unit: String) = "LENGTH(REGEXP_SUBSTR($text, '.', $unit, 1, 'n')) = 2"
        val first = "((LEVEL - 1) * $REVERSED_PIECE + 1 + CASE WHEN LEVEL > 1 AND ${pairStarts("(LEVEL - 1) * $REVERSED_PIECE")} THEN 1 ELSE 0 END)"
        val last = "(LEVEL * $REVERSED_PIECE + CASE WHEN ${pairStarts("LEVEL * $REVERSED_PIECE")} THEN 1 ELSE 0 END)"
        val cut = "SELECT LEVEL n, DBMS_LOB.SUBSTR($text, $last - $first + 1, $first) s FROM DUAL CONNECT BY LEVEL <= CEIL(LENGTH($text) / $REVERSED_PIECE)"
        val joined = "JSON_SERIALIZE(JSON_ARRAYAGG('x' || rv_reversed.r ORDER BY rv_reversed.n DESC RETURNING JSON) RETURNING CLOB ASCII)"
        return "(SELECT JSON(JSON_QUERY(REPLACE(REPLACE($joined, '\",\"x'), '[\"x', '[\"'), '\$[0]' RETURNING CLOB ASCII)) " +
            "FROM (SELECT rv_piece.n, ${reverseText("rv_piece.s")} r FROM ($cut) rv_piece WHERE rv_piece.s IS NOT NULL) rv_reversed)"
    }

    /** `ROW_NUMBER()` takes an order of its own; `ROWNUM` counts the rows as the query gives them. */
    override val rowNumber = "ROWNUM"

    /**
     * Oracle's `UUID()`, a random version 4 UUID, as Neo4j's is, written in lower case with hyphens (#401). Oracle added it
     * in 23.9, which is why Drivine needs 23.9 or later: see `JdbcConnectionProvider.oracleRefusal`. Not `SYS_GUID()`, whose
     * consecutive values share all but a counter's digits, which left a stamp's token about 16 bits that changed, in order.
     * Short enough not to be bound once for the statement (see [SHARED_ABOVE]), so each row gets a UUID of its own.
     */
    override fun uuid() = "LOWER(REGEXP_REPLACE(RAWTOHEX(UUID()), '(.{8})(.{4})(.{4})(.{4})(.{12})', '\\1-\\2-\\3-\\4-\\5'))"

    /**
     * Worked out as a `NUMBER`, then made the nearest double: Oracle fails where Neo4j gives NaN or an infinity, `LN(0)`,
     * `SQRT(-1)`, `ASIN(2)` and `1 / TAN(0)` among them, and where a `NUMBER` overflows, past 1e126, as `EXP(300)` does.
     * One too small for a `NUMBER`, below 1e-130, is 0, as `EXP(-1000)` is in Java, and `EXP(-300)` is not.
     * A `BINARY_DOUBLE` would give NaN or an infinity, which JSON holds neither of.
     */
    override fun math(name: String, numbers: List<String>): String {
        val x = numbers[0]
        return float(
            when (name) {
                "log" -> "LN($x)"
                "log10" -> "LOG(10, $x)"
                "cot" -> "(1 / TAN($x))"
                // In doubles from the one nearest the cosine, as Java works it out: near 0, that loses digits a NUMBER keeps.
                "haversin" -> "((1 - TO_BINARY_DOUBLE(COS($x))) / 2)"
                // In doubles, by the ratio Java multiplies by: see [RADIANS_TO_DEGREES].
                "degrees" -> "(TO_BINARY_DOUBLE($x) * $RADIANS_TO_DEGREES)"
                "radians" -> "(TO_BINARY_DOUBLE($x) * $DEGREES_TO_RADIANS)"
                // Oracle overflows at ATAN2(0, 0), which Java gives as 0.0: a NUMBER has no negative zero to give π for.
                "atan2" -> shared(x, numbers[1]) { (y, z) -> "CASE WHEN $y = 0 AND $z = 0 THEN 0 ELSE ATAN2($y, $z) END" }
                else -> "${name.uppercase()}($x)"
            }
        )
    }

    /** SUBSTR from the end gives null where it is asked for more than there is. */
    override fun rightText(text: String, count: String) =
        shared(text, count) { (t, n) -> "CASE WHEN $n >= LENGTH($t) THEN $t WHEN $n > 0 THEN SUBSTR($t, -$n) END" }

    /** An anonymous block, which returns its rows as an implicit result. */
    override fun procedure(program: List<ProcedureStep>) = keptLists(program).let { kept -> (listOf(
        "DECLARE",
        // Text, read as JSON where each parameter is read: see [propertyOf].
        "    $PARAMS CLOB := \$${Parameters.OBJECT};",
        "    $ROWS JSON;",
        // A list in memory, which a row is appended to in place: see [keep].
        "    $OUT ${if (OUT in kept) "JSON_ARRAY_T" else "JSON"};",
        "    $ROW JSON;",
        "    $VALUE JSON;",
        "    $ID NUMBER;",
        "    $COUNT NUMBER;",
        "    $FOUND BOOLEAN;",
        "    $CURSOR SYS_REFCURSOR;",
        "    ${OracleTemporalSql.NOW} TIMESTAMP;",
    ) + (1..NESTING).flatMap { listOf("    $SAVED$it JSON;", "    $GATHERED$it JSON;", "    $CALLER$it JSON;") } +
        kept.filter { it != OUT }.map { "    $it JSON_ARRAY_T;" } +
        // The rows it returns as text, read in the block: see [returnRows].
        (if (rowsAsText && program.any { it is ProcedureStep.Return }) listOf("    $RESULT JSON;") else emptyList()) + listOf(
        "BEGIN",
        // The clock is read once, by a query: see [OracleTemporalSql.now].
        "    SELECT ${OracleTemporalSql.CLOCK} INTO ${OracleTemporalSql.NOW} FROM DUAL;",
        indent(statements(program).joinToString("\n")),
        "END;",
    )).joinToString("\n") }

    /**
     * With [reencodeJson], [json] encoded again. A document updated in place, as a write updates a node's properties, is
     * kept as OSON version 2, and is read back so, where nothing the statement does to it makes it anew: as a node that has no
     * stamp is returned (see [nodeJson]). The thin drivers read only versions 1 and 3: python-oracledb gives `DPY-3021: OSON
     * version 2 is not supported` (oracle/python-oracledb#622), node-oracledb `NJS-126` (oracle/node-oracledb#1796). JDBC
     * reads it, so drivine4j leaves it false. `KEEP '$'` keeps all of the value, and writes it as a new document.
     */
    override fun returned(json: String) = if (reencodeJson) "JSON_TRANSFORM($json, KEEP '$')" else json

    /**
     * The rows of [query], returned as an implicit result: a row of `JSON` each, or with [rowsAsText] all of them as one
     * row, a JSON list in their order, as text in a column named [ROWS_AS_TEXT]. Its text is extended JSON, so a value
     * plain JSON has no text for is read back as it is: a `BINARY_DOUBLE` is `{"$numberDouble": 2}` (`"Nan"`, `"Inf"` and
     * `"-Inf"` for NaN and the infinities), as a whole float written `2` would be read as the whole number 2. One row, as
     * node-oracledb's thin mode gives only the prefetched rows of an implicit result with a `JSON` or a `CLOB` column
     * (oracle/node-oracledb#1795), and a row's text may be longer than a `VARCHAR2`.
     *
     * Either way every row's result is worked out inside the block, before the cursor is opened
     * (liberation-data/drivine-cypher-spec#292). A cursor opened over [query] alone runs it only as the host fetches, once
     * the block's writes are done and, with auto-commit, committed: a returned item that fails as it runs, a `failure()`,
     * then fails the fetch and keeps the writes, where Neo4j, Postgres and SQLite keep nothing. Worked out in the block, it
     * fails the block, and Oracle's statement-level rollback undoes all of it. The rows are read in their order, numbered by
     * `ROWNUM` over [query]: its `ORDER BY` is kept, so a sort key that fails fails there too, where a count of [query]
     * alone lets Oracle drop an order it doesn't need, and the key with it.
     *
     * A row each, the block counts the rows by their result, which Oracle works out to tell whether it is null, and adds
     * the last row's number, which keeps the order, into [COUNT]; the cursor then runs [query] a second time, as it did
     * before, a row of `JSON` each: no value holds them all, so there is no limit on their total size, and the cursor's rows
     * are what they were. The count and the cursor are two queries, each reading what is committed as it starts, with the
     * block's own writes: a row another session commits between them, or a value made anew each time, as `rand()` gives,
     * can still fail only in the cursor, as it did before. As text, they are gathered into the one JSON list [RESULT], in their order, which the cursor
     * writes out from `DUAL`. A `JSON` value is at most 32 MB ("Total size of a JSON type instance: 32M bytes", Oracle's
     * JSON Developer's Guide, Appendix B, JSON Capabilities Specification), so with [rowsAsText] a write whose returned rows
     * together pass that fails, as it did when the cursor gathered them.
     */
    override fun returnRows(query: String): List<String> {
        // The statement's own hints that [query] starts with start the statement too: see [planned]. Its query's own
        // (`CARDINALITY(r 1)`, `NO_MERGE`) stay where they are, which name its query's sources.
        val given = LEADING_HINT.find(query)?.groupValues?.get(1).orEmpty()
        val hints = listOf(NO_JSON_TABLE_TRANSFORM, NO_FEEDBACK).filter { it in given }
        val head = if (hints.isEmpty()) "SELECT" else "SELECT /*+ ${hints.joinToString(" ")} */"
        val numbered = "SELECT cy_q.result, ROWNUM AS cy_n FROM (\n${indent(query)}\n) cy_q"
        if (!rowsAsText) return listOf(
            "$head COUNT(cy_r.result) + MAX(cy_r.cy_n) INTO $COUNT FROM (\n${indent(numbered)}\n) cy_r;",
            "OPEN $CURSOR FOR\n${indent(query)};",
            "DBMS_SQL.RETURN_RESULT($CURSOR);",
        )
        val rows = "COALESCE(JSON_ARRAYAGG(cy_r.result ORDER BY cy_r.cy_n NULL ON NULL RETURNING JSON), JSON('[]'))"
        return listOf(
            "$head $rows INTO $RESULT FROM (\n${indent(numbered)}\n) cy_r;",
            "OPEN $CURSOR FOR SELECT JSON_SERIALIZE($RESULT RETURNING CLOB EXTENDED) AS \"$ROWS_AS_TEXT\" FROM DUAL;",
            "DBMS_SQL.RETURN_RESULT($CURSOR);",
        )
    }

    /**
     * Oracle's `SIGN` gives 0 for a positive number under 1.0E-128, from 1.0E-130 up, which NUMBER holds and compares
     * as greater than 0, and is right from 1.0E-128 up, for a negative number, 0, and null. So the number is held to
     * between -1 and 1, where a thousand times it cannot overflow, and that is signed, past 1.0E-128 where it is not 0:
     * [number] is read once, so a sign of a sign does not write it out twice at each level.
     */
    override fun signOf(number: String) = "SIGN(GREATEST(LEAST($number, 1), -1) * 1000)"

    override fun roundPlaces(number: String, precision: String) = pastItsDigits(number, precision) { n, p -> super.roundPlaces(n, p) }

    override fun roundTo(number: String, precision: String, mode: RoundingMode) = pastItsDigits(number, precision) { n, p -> super.roundTo(n, p, mode) }

    /**
     * [round] of [number] to [precision] places, or [number] itself where those places are past its digits: Oracle's NUMBER
     * stops near 10^126, so `ROUND(n, 400)`, and the scale `10^p` a mode rounds by, overflow (ORA-01426) where Neo4j gives
     * the number back. Neo4j rounds a double, of [DOUBLE_DIGITS] significant digits at most, so rounding it to places past
     * its last digit changes nothing; a number Oracle holds to more digits is a double again once rounded. Oracle works
     * out only the branch of a CASE a row takes, so the overflowing one is never reached. A null precision makes the test
     * null, so the row takes the rounding, which gives null. The digits are compared in decimal, not by `LOG(10, ABS(n))`,
     * which fails (ORA-01428) on 0 and on the least numbers NUMBER holds, near 1.0E-130; zero is given back where
     * `10^(17 - p)` underflows to it, and rounded to 0 short of that.
     * Short of its digits, a tiny number may still take more than [MOST_PLACES] places, as 1.0E-120 to 130 does: it is
     * rounded moved that many places fewer to the right, then moved back, which is exact in decimal.
     */
    private fun pastItsDigits(number: String, precision: String, round: (String, String) -> String) = shared(number, precision) { (n, p) ->
        val past = "GREATEST($p - $MOST_PLACES, 0)"
        val shift = "POWER(10, $past)"
        "CASE WHEN ABS($n) >= POWER(10, $DOUBLE_DIGITS - $p) THEN $n ELSE ${round("($n * $shift)", "($p - $past)")} / $shift END"
    }

    /**
     * NUMBER holds no infinity, so `JSON_VALUE(… RETURNING NUMBER)` of a stored one is null: round() gives an infinity
     * back, as Neo4j does, from the `BINARY_DOUBLE` it is (drivine4j#669). Its precision and mode are still read, by a
     * round of 0 by them, as Postgres and SQLite read them for an infinity: a null one gives null, and a precision out of
     * range fails.
     */
    override fun infinitiesKept(value: Value, json: () -> String, round: (Value) -> Value.Json): Value.Json =
        Value.Json(shared(json()) { (x) ->
            val zero = round(Value.Json(literalJson(0))).sql
            "CASE WHEN ${kind(x)} = 'double' AND JSON_VALUE($x, '\$' RETURNING BINARY_DOUBLE) IS INFINITE " +
                "THEN CASE WHEN NOT (${isJsonNull(zero)}) THEN $x END ELSE ${round(Value.Json(x)).sql} END"
        })

    /**
     * The vector as `TO_VECTOR` reads it, its JSON text, as a CLOB: `JSON_SERIALIZE` gives a `VARCHAR2(4000)` by default,
     * which an embedding of a few hundred dimensions outgrows (ORA-40478), so each branch is a CLOB, as the stored embedding
     * is read ([OracleSql.embedding]). Where it is null, no list, of another size than the index's, or of no length measured
     * by cosine, the statement fails as it runs ([failure]); a list of anything but numbers fails as `TO_VECTOR` reads it.
     */
    override fun queryVector(json: String, index: org.drivine.schema.VectorIndexSpec): String {
        val name = index.effectiveName
        val size = "JSON_VALUE($json, '$.size()' RETURNING NUMBER)"
        val noLength = if (index.similarity == org.drivine.schema.SimilarityFunction.COSINE) {
            "WHEN NOT JSON_EXISTS($json, '$[*]?(@ != 0)') THEN TO_CLOB(TO_CHAR(${failure("The index '$name' measures by cosine, which a vector of no length has none of:", "JSON_SERIALIZE($json)")})) "
        } else ""
        return "CASE WHEN ${isJsonNull(json)} THEN TO_CLOB(TO_CHAR(${failure("db.index.vector.queryNodes() takes its vector as a list of numbers, not", "'null'")})) " +
            "WHEN ${typeOf(json)} <> 'array' THEN TO_CLOB(TO_CHAR(${failure("db.index.vector.queryNodes() takes its vector as a list of numbers, not", "JSON_SERIALIZE($json)")})) " +
            "WHEN $size <> ${index.dimensions} THEN TO_CLOB(TO_CHAR(${failure("The index '$name' is of vectors of ${index.dimensions} dimensions, and the query vector has", size)})) " +
            noLength + "ELSE JSON_SERIALIZE($json RETURNING CLOB) END"
    }

    override fun failed(failure: String) = "JSON_SCALAR($failure)"

    /** A text that is no number, read as one: Oracle fails with ORA-01722, whose ORA-03302 detail gives the text. */
    override fun failure(message: String, value: String) = "TO_NUMBER(${literal("$message ")} || TO_CHAR($value))"

    /** A text is joined to the message as it is: `TO_CHAR` writes a number, which it isn't. */
    override fun textFailure(message: String, text: String) = "TO_NUMBER(${literal("$message ")} || $text)"

    override fun raise(message: String) = "RAISE_APPLICATION_ERROR(-20000, ${literal(message)});"

    override fun idOf(json: String, key: String?) = "JSON_VALUE($json, ${key?.let { OracleSql.path(it) } ?: "'$'"} RETURNING NUMBER)"

    override fun appended(list: String, item: String) = "JSON_TRANSFORM($list, APPEND '\$' = $item)"

    override fun emptyKept() = "JSON_ARRAY_T()"

    /**
     * A `JSON_ARRAY_T` is a list held in memory, which `append` adds to in place: `JSON_TRANSFORM`'s `APPEND` on a `JSON`
     * list made the list anew for each row (#588).
     */
    override fun keep(list: String, item: String) = "$list.append($item);"

    override fun keptRows(list: String) = "$list.to_json"

    override fun stripNulls(json: String) = "JSON_MERGEPATCH(JSON('{}'), $json RETURNING JSON)"

    override fun merged(props: String, map: String) = "JSON_MERGEPATCH($props, $map RETURNING JSON)"

    override fun withoutLabel(labels: String, label: String) = "JSON_TRANSFORM($labels, REMOVE ${literal("\$[*]?(@ == ${OracleSql.quoted(label)})")})"

    /** The kind of the JSON [json] as Oracle names it, a floating-point number by its own name. */
    private fun kind(json: String) = "JSON_VALUE($json, '\$.type()')"

    companion object {
        /** A hint a query starts with: `SELECT /*+ … */ `. */
        private val LEADING_HINT = Regex("""^SELECT (/\*\+.*?\*/) """)

        /** What `toString()` of a list or a map that holds a text past 4,000 bytes fails with, before its length: see [wholeText]. */
        private const val LONG_ITEM_TEXT = "toString() of a list or a map that holds a text past 4,000 bytes is not compiled to SQL on Oracle yet: its length is"

        /** How the last function a query declares before it ends (see [readAsText]): its `END;`, on a line of its own. */
        private const val DECLARED_END = "\nEND;\n"

        /**
         * Whether every statement holds its lists of ids as JSON ([idsAsJson]), whatever its walks' bounds: for tests only, so
         * that the JSON form is run over every walk and path a spec has, not only over a walk with no bound. False but in a
         * test, and the same for every compiler while it is set.
         */
        @DrivineInternalApi
        var jsonIdsForced: Boolean = false

        /**
         * The bytes an id takes in a list of ids as text, its comma after it among them: a node's or a relationship's id is
         * an identity column's `NUMBER`, at most 28 digits (its `MAXVALUE`, 10^28 - 1), and positive.
         */
        private const val ID_TEXT = 29

        /** The cursor a procedure returns its rows by. */
        private const val CURSOR = "cy_cursor"

        /** The rows a procedure returns with `rowsAsText`, a JSON list read in the block before its cursor writes it out: see [returnRows]. */
        private const val RESULT = "cy_result"

        /**
         * The column a statement that writes returns its rows in with `rowsAsText`, as one JSON list's text: see [returnRows].
         * A host reads a column named `<name>:json` as JSON text, named `<name>`.
         */
        const val ROWS_AS_TEXT = "rows:json"

        /** What a property as [propertyOf] reads it starts with, its path's start, and what it ends with, its path's closing quote: see [propertyRead]. */
        private const val READ_HEAD = "JSON_QUERY("

        /** An id as `id()` and `elementId()` give it, `JSON_SCALAR` of a node's or a relationship's key column: see [idColumn]. */
        private val ID_COLUMN = Regex("""JSON_SCALAR\(([A-Za-z_]\w*\.(?:\w+_)?(?:nid|eid))\)""")

        /** How a property read through its text starts, and what comes before its path: see [keptText] and [keptRead]. */
        private const val KEPT_HEAD = "JSON(JSON_QUERY(JSON_SERIALIZE(JSON_TRANSFORM("
        private const val KEPT_KEEP = ", KEEP "
        private const val READ_PATH = ", '\$"
        private const val READ_TAIL = "' RETURNING JSON)"

        /** The characters a regex's `.` doesn't read, as the JVM's and the stdlib's engines have them. */
        private const val LINE_BREAKS = "\n\r\u0085\u2028\u2029"

        /**
         * A float [literalJson] writes: see [written]. Not NaN, written for an item of a list the statement is given, which is
         * equal to nothing, where Oracle's JSON finds it equal to itself: beside it the other side is tested for NaN (#409).
         */
        private val WRITTEN_FLOAT = Regex("""JSON_SCALAR\(TO_BINARY_DOUBLE\('(?!NaN')[^']*'\)\)""")

        /** The characters Java's `Double.parseDouble` takes off a text's ends, U+0000 to the space: see `toFloat` in [functionOf]. */
        private val JAVA_SPACES = "UNISTR('${(0..0x20).joinToString("") { "\\" + it.toString(16).padStart(4, '0') }}')"

        /** NaN and the infinities by Java's names, as `Double.parseDouble` reads them: see `toFloat` in [functionOf]. */
        private const val JAVA_NAMES = "^([+-]?NaN|[+]?Infinity|-Infinity)\$"

        /**
         * [json] without its quoted SQL texts, their quotes doubled, as a regex's `replace` of `'[^']*(?:''[^']*)*'` left it,
         * an unclosed one read as [SqlText.greedyClose] reads it: see [nanFree]. Read by a loop, not that regex, which
         * recursed for each character, and once unrolled, for each doubled quote: it overflowed the stack on a piece of 4,000,
         * then on a text of a few thousand quotes (drivine-cypher-spec#258).
         */
        private fun withoutLiterals(json: String): String {
            val out = StringBuilder(json.length)
            var done = 0
            while (true) {
                val open = json.indexOf('\'', done)
                if (open < 0) break
                val close = SqlText.greedyClose(json, open)
                if (close < 0) break
                out.appendRange(json, done, open)
                done = close + 1
            }
            return out.appendRange(json, done, json.length).toString()
        }

        /** What separates the words of a value the statement writes: see [nanFree]. */
        private val WRITTEN_SEPARATORS = Regex("[\\s(),]+")

        /**
         * The words of a literal ([literalJson]), a long text's `TO_CLOB` pieces among them ([textLiteral]), and of a list or a
         * map made of them ([jsonArray], [jsonObject]): see [nanFree].
         */
        private val WRITTEN_WORDS = setOf("JSON", "JSON_SCALAR", "TO_BINARY_DOUBLE", "TO_CLOB", "||", "JSON_ARRAY", "JSON_OBJECT", "VALUE", "NULL", "ON", "RETURNING")

        /**
         * The value at the path [path] in the JSON [json], with [passing] its `PASSING` clause where it has one: a text read with
         * that path from [json] written out as text, anything else as JSON. [typed] is the path to its kind, `.type()`. Read so
         * by [itemValue], [rowValue] and [listItem], and by [OracleLongReads] for an item's or a row's value.
         */
        internal fun throughText(json: String, path: String, typed: String, passing: String = "") =
            "CASE WHEN JSON_VALUE($json, $typed$passing) = 'string' " +
                "THEN JSON(JSON_QUERY(JSON_SERIALIZE($json RETURNING CLOB), $path$passing RETURNING CLOB)) ELSE JSON_QUERY($json, $path$passing RETURNING JSON) END"

        /**
         * The value at the path [path] in the stored properties [props], read through its text as [itemProperty] reads one:
         * only that path kept, written out as extended JSON, and read back from that text. Read so by [OracleLongReads] too.
         */
        internal fun keptText(props: String, path: String) =
            "JSON(JSON_QUERY(JSON_SERIALIZE(JSON_TRANSFORM($props, KEEP $path) RETURNING CLOB EXTENDED), $path RETURNING CLOB) EXTENDED)"

        /** The path of the value of the entry, among a map's entries as `keyvalue()` lists them, whose key the variable `k` holds: see [keyed]. */
        private const val KEYED = "'\$[*]?(@.key == \$k).value'"

        /** The most bytes a `VARCHAR2` holds in SQL, as a database is made by default (`MAX_STRING_SIZE = STANDARD`). */
        const val SHORT_TEXT = 4000

        /**
         * [text] as SQL text: one string literal where it is written in at most [SHORT_TEXT] bytes, its quotes doubled, as Oracle
         * takes no longer one (ORA-01704, drivine4j#419); else a CLOB, `TO_CLOB` of literals of at most [SHORT_TEXT] bytes each,
         * joined with `||`. A piece ends only between two characters, never within a surrogate pair or a JSON escape (`\n`,
         * `\u0001`), and its quotes are doubled after the text is cut, so none is cut in two.
         */
        private fun textLiteral(text: String): String {
            if (literalBytes(text) <= SHORT_TEXT) return OracleSql.literal(text)
            val pieces = mutableListOf<String>()
            var start = 0
            var bytes = 0
            var i = 0
            while (i < text.length) {
                val end = when {
                    text[i] == '\\' && i + 1 < text.length -> if (text[i + 1] == 'u') minOf(i + 6, text.length) else i + 2
                    text[i].isHighSurrogate() && i + 1 < text.length && text[i + 1].isLowSurrogate() -> i + 2
                    else -> i + 1
                }
                val size = literalBytes(text.substring(i, end))
                if (bytes + size > SHORT_TEXT) {
                    pieces += text.substring(start, i)
                    start = i
                    bytes = 0
                }
                bytes += size
                i = end
            }
            pieces += text.substring(start)
            return pieces.joinToString(" || ") { "TO_CLOB(${OracleSql.literal(it)})" }
        }

        /** The bytes [text] is written in as a SQL string literal: its UTF-8, a quote doubled, and not the quotes around it. */
        private fun literalBytes(text: String) = org.drivine.cypher.text.JavaText.utf8(text).size + text.count { it == '\'' }

        /** The hint that turns Oracle's JSON table transformation off: see [planned]. */
        private const val NO_JSON_TABLE_TRANSFORM = "NO_JSON_TABLE_TRANSFORM"

        /** The hint that plans a statement without statistics feedback: see [planned]. */
        @DrivineInternalApi
        const val NO_FEEDBACK = "OPT_PARAM('_optimizer_use_feedback' 'false')"

        /** The rows [fewRows] estimates a list of ids at: few enough that Oracle reads each node it gives by its key. */
        @DrivineInternalApi
        const val FEW_ROWS = 10

        /**
         * A test of a column of labels, `n1.labels`, as [hasLabel] writes it, `JSON_EXISTS(n1.labels, '$[*]?(@ == "X")')`, up to
         * the label's opening quote. The label, written as JSON writes a string and then as SQL quotes one, is read by
         * [SqlText.scanQuoted], not by a regex, which recursed on a long or quote-heavy one (drivine-cypher-spec#258): see
         * [deletedIds].
         */
        private val INDEXED_LABEL = Regex("""JSON_EXISTS\(([\w.]+\.labels), '\$\[\*\]\?\(@ == """")

        /** A node's properties as a statement reads them, `n1.props`, its alias the group: see [hashJoin]. */
        private val NODE_PROPS = Regex("""(\w+)\.props""")

        /** A query, or a subquery of one, that keeps its rows distinct, with no hint: see [selectsDistinct]. */
        private val PLAIN_DISTINCT = Regex("""\bSELECT DISTINCT\b""")

        /** The opening of a hint comment of a query, as [selectsDistinct] reads one. */
        private val HINT_OPENED = Regex("""\bSELECT /\*\+ """)

        /** The end of a hint comment, before `DISTINCT`, as [selectsDistinct] reads one. */
        private val HINT_CLOSED_DISTINCT = Regex(""" \*/ DISTINCT\b""")

        /**
         * Whether [query] holds a `SELECT DISTINCT` at any depth, hinted or not, as the regex this replaces found one: the words
         * `SELECT`, then a hint comment where there is one, its text read by `.*?`, then `DISTINCT`. The same are found: a
         * `SELECT DISTINCT`, or a hint's opening and, later on its line (`.` reads none of Java's line terminators), the end of a
         * hint before `DISTINCT`; but in time linear in the query's length. The regex tried each hint's `.*?` to the end of its
         * line, and a query's values are written on one: over a sort by a moved moment kept apart (drivine-cypher-spec#514), 56
         * hints on a line of 233,000 characters took 40 ms of a 56 ms compile on the JVM, and more on native (#561).
         */
        internal fun selectsDistinct(query: String): Boolean {
            if (PLAIN_DISTINCT.containsMatchIn(query)) return true
            var from = 0
            // The first end of a hint before DISTINCT from where the last opening ended: an opening after it, before that end, ends there too.
            var closed: MatchResult? = null
            while (true) {
                val opened = HINT_OPENED.find(query, from) ?: return false
                val after = opened.range.last + 1
                var lineEnd = after
                while (lineEnd < query.length && query[lineEnd] !in LINE_BREAKS) lineEnd++
                if (closed == null || closed.range.first < after) closed = HINT_CLOSED_DISTINCT.find(query, after) ?: return false
                if (closed.range.first < lineEnd) return true
                from = lineEnd
            }
        }

        /** A query, or a subquery of one, that keeps its rows distinct in the order they came, by their least number: see [called]. */
        private val NUMBERED_DISTINCT = Regex("""\bMIN\(q\d+\.rn\) AS o1\b""")

        /** What an item kept by its value is worked out of its group by, and only it: see [groupedItem], [unionResult] and [called]. */
        private const val GROUPED_ITEM = " IS NOT NULL THEN CASE WHEN MIN("

        /**
         * A query that groups its rows by a list's or a map's keys ([groupedContainer], [groupedValue]): see [called]. Its item is
         * `MIN(…)` of its group, which no other marker tells, and a `WITH DISTINCT r` of an imported map, decorrelated, read `r`
         * as null (drivine-cypher-spec#587).
         */
        private val CONTAINER_GROUPED = Regex("""\bGROUP BY .*(NULLIF\(STANDARD_HASH\(|LENGTHB\(gk\d+\.t\))""")

        /** A query that opens with hints, and those hints: Oracle reads the first hint comment of a query alone. */
        private val HINTED = Regex("""SELECT /\*\+ (.*?) \*/""")

        /**
         * The most UTF-16 units of a text `INSTR` looks for in a CLOB: 32,767 of one byte, or of three, or 16,385 pairs, each
         * two units; one more it refuses (ORA-22828). See [containsText].
         */
        const val SEARCHED_TEXT = 32_767

        /** How many units of a longer text [containsText] looks for first, with `INSTR`, before comparing it whole there. */
        const val SEARCHED_PREFIX = 1000

        /**
         * The most places [containsText] compares a long text at, as `MODEL`'s `ITERATE` takes a number: 2^32 - 1, far more
         * than a stored text has units, so the search stops where the text is found or no place is left first.
         */
        const val SEARCHED_PLACES = 4_294_967_295L

        /**
         * The most characters of a text [sharedSum] binds as JSON: one of 40,001, bound as JSON beside a long value, closed the
         * session (#370), where one of 12,000 three-byte characters, 36 KB, did not, so a text is counted in characters, as
         * `.length()` counts them. One as long or shorter is bound as it was.
         */
        const val BOUND_TEXT = 32_767

        /**
         * How many UTF-16 units of a CLOB [reversedPieces] reverses as one `VARCHAR2`: with one more, where a pair is not cut,
         * and the `x` the piece is put together after, at most 3,002 bytes, as a unit is three bytes at most and a pair four.
         */
        const val REVERSED_PIECE = 1000

        /** The most bytes [asText] writes a number in: Java's text of a double, `-2.2250738585072014E-308`, and some to spare. */
        const val NUMBER_TEXT = 32

        /** NaN and the infinities as plain `JSON_SERIALIZE` writes a `BINARY_DOUBLE` of them, as texts: see [givenItemMatches]. */
        private val NON_FINITE_TEXTS = setOf("Nan", "Inf", "-Inf")

        /** NaN, as `JSON_SERIALIZE(… EXTENDED)` writes it: see [holdsNaN]. */
        private const val EXTENDED_NAN = "{\"\$numberDouble\":\"Nan\"}"

        /** The function a query declares that compares two values that may hold a null, where the store keeps none: see [nullsEqual]. */
        private const val NULLS_EQUAL = "cy_nulls_equal"

        /** The longest text `JSON_SERIALIZE` writes as a `VARCHAR2`, of a list or a map keyed by its text: see [containerKeys]. */
        private const val LONG_TEXT = 32767

        /** The SHA-256 of the empty text, which Oracle's `STANDARD_HASH` gives of null: see [containerHash]. */
        private const val EMPTY_SHA256 = "E3B0C44298FC1C149AFBF4C8996FB92427AE41E4649B934CA495991B7852B855"

        /**
         * Whole numbers of 16 digits below 2^53, 9007199254740992, as an Oracle regular expression's alternatives by their
         * leading digits: `[1-8][0-9]{15}|900[0-6][0-9]{12}|…|900719925474099[0-1]`. See [exactDoublesUnwrapped].
         */
        private val BELOW_2P53_OF_16: String = run {
            val bound = EXACT_DOUBLES.toString()
            (bound.indices).mapNotNull { i ->
                val digit = bound[i] - '0'
                val least = if (i == 0) 1 else 0
                if (digit - 1 < least) null
                else bound.substring(0, i) + "[$least-${digit - 1}]" + (if (bound.length - 1 - i > 0) "[0-9]{${bound.length - 1 - i}}" else "")
            }.joinToString("|")
        }

        /**
         * A double extended JSON writes, `{"${'$'}numberDouble":0.5}`, whose text Oracle writes exactly, as an Oracle regular
         * expression whose group 1 is that text: below 2^53 in magnitude, up to 15 whole digits or 16 below 2^53, a fraction,
         * a negative exponent. Not a whole double from 2^53, an exponent past `E+`, NaN or an infinity. See [exactDoublesUnwrapped].
         */
        private val EXACT_DOUBLE_MEMBER = "\\{\"\\\$numberDouble\":(-?([0-9]{1,15}|$BELOW_2P53_OF_16)(\\.[0-9]+)?(E-[0-9]+)?)\\}"

        /** 2^53: an integer past it may be no double's, and is compared with one exactly. */
        private const val EXACT_DOUBLES = 9_007_199_254_740_992L

        /** 2^63, past a long's range, written as a literal: see [pastExactDoubles]. */
        private const val LONG_BOUND = "9223372036854775808"

        /** Long max, as [OracleSql.valueKey] writes it. */
        private const val LONG_MAX_TEXT = "9223372036854775807"

        /** The name a query that works out a temporal value's sort key, on a store that keeps no function for it, declares its own by. */
        private const val TEMPORAL_KEY = "cy_temporal_key"

        /** The key extended JSON writes a double under, `{"${'$'}numberDouble": …}`, as a text: see [holdsDouble]. */
        private const val EXTENDED_DOUBLE = "\"\$numberDouble\""

        /**
         * A double as extended JSON writes it, `{"${'$'}numberDouble":1E-200}`, its member a JSON number (NaN and the infinities are
         * texts), as an Oracle regular expression whose group 1 is the number's text: see [nullsEqualFunction].
         */
        internal const val DOUBLE_MEMBER = "\\{\"\\\$numberDouble\":\\s*(-?[0-9][0-9.Ee+-]*)\\s*\\}"

        /** The function a query declares that compares two lists as Cypher orders them: see [listOrder]. */
        private const val LIST_ORDER = "cy_list_order"

        /** How many significant digits a double holds at most, as Neo4j rounds one. */
        private const val DOUBLE_DIGITS = 17

        /** The most places [pastItsDigits] rounds to, whose scale `10^p` is well inside the NUMBER range. */
        private const val MOST_PLACES = 100

        /** The function the store keeps beside the graph [graph]'s tables that compares two values that may hold a null: see [nullsEqual]. */
        @DrivineInternalApi
        fun nullsEqualName(graph: String) = "${graph}_nulls_equal"

        /** The function the store keeps beside the graph [graph]'s tables that renumbers the year of an ISO text as Oracle does: see [eraFunction]. */
        @DrivineInternalApi
        fun eraName(graph: String) = "${graph}_era"

        /** The function the store keeps beside the graph [graph]'s tables that works out a temporal value's sort key: see [temporalKeyFunction]. */
        @DrivineInternalApi
        fun temporalKeyName(graph: String) = "${graph}_temporal_key"

        /** The function the store keeps beside the graph [graph]'s tables that writes a list's text as `toString()` does: see [listTextFunction]. */
        @DrivineInternalApi
        fun listTextName(graph: String) = "${graph}_list_text"

        /**
         * The function [listTextName] names for the graph [graph], which gives the text of a JSON list as `toString()` writes it,
         * item by item, as Neo4j writes a list (`[1, a]`): the query the compiler writes for it (`SqlCypherCompiler.listTextBody`)
         * over its argument, where Oracle gave null, as `JSON_VALUE` of a list is (drivine-cypher-spec#346). A `VARCHAR2`, as
         * the text written out where it is read is, which `LISTAGG` cuts at 4,000 bytes.
         *
         * The store's copy is part of the store layout the three libraries share: `CREATE OR REPLACE ` and this text, its version
         * comment after its first line's end ([org.drivine.cypher.store.ddl.OracleDdl.versions]), which changes with its body.
         */
        @DrivineInternalApi
        fun listTextFunction(graph: String): String = listOf(
            "FUNCTION ${listTextName(graph)}(cy_list JSON) RETURN VARCHAR2 IS",
            "    r VARCHAR2(32767);",
            "BEGIN",
            "    SELECT ${lines(OracleCypherCompiler(graph).listTextBody("cy_list"), "        ")}",
            "        INTO r FROM DUAL;",
            "    RETURN r;",
            "END;",
        ).joinToString("\n")

        /**
         * The SQL [sql] in lines of about [LINE] characters, each after the first begun with [indent], broken at a space outside
         * a quoted text, so a function's source keeps no line past what `user_source` holds of one.
         */
        private fun lines(sql: String, indent: String): String {
            val out = StringBuilder()
            var quoted = false
            var since = 0
            for (c in sql) {
                if (c == '\'') quoted = !quoted
                if (c == ' ' && !quoted && since >= LINE) {
                    out.append('\n').append(indent)
                    since = 0
                } else {
                    out.append(c)
                    since++
                }
            }
            return out.toString()
        }

        /** How long a line [lines] writes is, about: well within the 4,000 bytes `user_source` holds of one. */
        private const val LINE = 200

        /**
         * The function [name], which gives the sort key `s` of the canonical text `t` of a temporal value of the kind `k`, its
         * word (`date`, `datetime` …), as `Temporals.key` works it out in Kotlin and `Temporals.sortKey` in SQL: by text and
         * integer arithmetic on the text alone. Null for a duration, and for null. See `OracleTemporalSql.storedKey`, which calls it
         * where the store keeps it: written inline, the key of a zoned moment is some 3,000 characters, for each value a
         * statement works out. Never in an index's expression: the store makes it again with `CREATE OR REPLACE`, which would
         * disable such an index (ORA-30554).
         *
         * The store's copy is part of the store layout the three libraries share, as [eraFunction]'s is: it is
         * `CREATE OR REPLACE ` and this text with [name] as [temporalKeyName] gives it, its lines joined by `\n` with no
         * newline after the last.
         */
        @DrivineInternalApi
        fun temporalKeyFunction(name: String): String = listOf(
            "FUNCTION $name(k VARCHAR2, t VARCHAR2) RETURN VARCHAR2 DETERMINISTIC IS",
            "    l PLS_INTEGER := LENGTH(t);",
            "    p PLS_INTEGER := INSTR(t, 'T');",
            "    z PLS_INTEGER := 0;",
            "    o NUMBER := 0;",
            "    y NUMBER;",
            "    m NUMBER;",
            "    d NUMBER;",
            "    u NUMBER;",
            "    c NUMBER;",
            "    tm VARCHAR2(40);",
            "    f VARCHAR2(9);",
            "    FUNCTION days(yy NUMBER, mm NUMBER) RETURN NUMBER IS",
            "    BEGIN",
            "        IF mm IN (4, 6, 9, 11) THEN RETURN 30; END IF;",
            "        IF mm = 2 THEN",
            "            IF MOD(yy, 4) = 0 AND (MOD(yy, 100) <> 0 OR MOD(yy, 400) = 0) THEN RETURN 29; END IF;",
            "            RETURN 28;",
            "        END IF;",
            "        RETURN 31;",
            "    END;",
            "    FUNCTION digits(n NUMBER, w PLS_INTEGER) RETURN VARCHAR2 IS",
            "    BEGIN",
            "        RETURN LPAD(TO_CHAR(n), w, '0');",
            "    END;",
            "BEGIN",
            "    IF t IS NULL OR k IS NULL OR k = 'duration' THEN RETURN NULL; END IF;",
            "    IF k IN ('time', 'datetime') THEN",
            "        IF SUBSTR(t, l, 1) = 'Z' THEN",
            "            z := 1;",
            "        ELSE",
            "            z := 6;",
            "            o := CASE WHEN SUBSTR(t, l - 5, 1) = '-' THEN -1 ELSE 1 END * (TO_NUMBER(SUBSTR(t, l - 4, 2)) * 3600 + TO_NUMBER(SUBSTR(t, l - 1, 2)) * 60);",
            "        END IF;",
            "    END IF;",
            "    IF k = 'date' THEN",
            "        RETURN digits(TO_NUMBER(SUBSTR(t, 1, l - 6)) + ${Temporals.YEAR_BIAS}, 10) || SUBSTR(t, l - 4, 2) || SUBSTR(t, l - 1, 2);",
            "    ELSIF k IN ('localdatetime', 'datetime') THEN",
            "        y := TO_NUMBER(SUBSTR(t, 1, p - 7));",
            "        m := TO_NUMBER(SUBSTR(t, p - 5, 2));",
            "        d := TO_NUMBER(SUBSTR(t, p - 2, 2));",
            "        tm := SUBSTR(t, p + 1, l - p - z);",
            "    ELSE",
            "        tm := SUBSTR(t, 1, l - z);",
            "    END IF;",
            "    f := SUBSTR(SUBSTR(tm, 10) || '000000000', 1, 9);",
            "    u := TO_NUMBER(SUBSTR(tm, 1, 2)) * 3600 + TO_NUMBER(SUBSTR(tm, 4, 2)) * 60 + TO_NUMBER(SUBSTR(tm, 7, 2));",
            "    IF k = 'localtime' THEN RETURN digits(u * ${Temporals.NANOS} + TO_NUMBER(f), 14); END IF;",
            "    IF k = 'time' THEN RETURN digits(u * ${Temporals.NANOS} + TO_NUMBER(f) - o * ${Temporals.NANOS} + ${Temporals.TIME_BIAS}, 15) || digits(o + ${Temporals.OFFSET_BIAS}, 6); END IF;",
            "    IF k = 'localdatetime' THEN",
            "        RETURN digits(y + ${Temporals.YEAR_BIAS}, 10) || SUBSTR(t, p - 5, 2) || SUBSTR(t, p - 2, 2) || SUBSTR(tm, 1, 2) || SUBSTR(tm, 4, 2) || SUBSTR(tm, 7, 2) || f;",
            "    END IF;",
            "    u := u - o;",
            "    c := CASE WHEN u < 0 THEN -1 WHEN u >= 86400 THEN 1 ELSE 0 END;",
            "    u := u - c * 86400;",
            "    IF c < 0 THEN",
            "        IF d > 1 THEN d := d - 1; ELSIF m > 1 THEN m := m - 1; d := days(y, m); ELSE y := y - 1; m := 12; d := 31; END IF;",
            "    ELSIF c > 0 THEN",
            "        IF d < days(y, m) THEN d := d + 1; ELSIF m < 12 THEN m := m + 1; d := 1; ELSE y := y + 1; m := 1; d := 1; END IF;",
            "    END IF;",
            "    RETURN digits(y + ${Temporals.YEAR_BIAS}, 10) || digits(m, 2) || digits(d, 2) || digits(TRUNC(u / 3600), 2) || digits(MOD(TRUNC(u / 60), 60), 2) || " +
                "digits(MOD(u, 60), 2) || f || digits(o + ${Temporals.OFFSET_BIAS}, 6);",
            "END;",
        ).joinToString("\n")

        /** The function the store keeps beside the graph [graph]'s tables that renumbers the year Oracle writes as ISO 8601 does: see [eraDateFunction]. */
        @DrivineInternalApi
        fun eraDateName(graph: String) = "${graph}_era_date"

        /**
         * The function [name], which gives the ISO 8601 text `t` of a date or a moment whose year may be BC as Oracle numbers
         * that year, with no year 0: the year `0000` (1 BC) as `-0001`, and `-0044` (45 BC) as `-0045`. A text whose fraction of
         * a second goes past the microsecond, which Oracle's timestamp would drop, it refuses, raising -20421 with
         * [Temporals.SUB_MICRO] and the text (drivine4j#421). Any other text, and null, it gives as it is. A text whose first character's code is below [TemporalSql.BC_BELOW] starts with `-` or `0`,
         * as one with a year BC does. See `OracleTemporalSql.era`, which calls it where the store keeps it: the text is
         * written once, where the test and the regular expression it stands for wrote it four times, and Oracle's hard parse
         * of a statement grows with each copy (drivine#572).
         *
         * The store's copy is part of the store layout the three libraries share (see AGENTS.md), as [nullsEqualFunction]'s
         * is: it is `CREATE OR REPLACE ` and this text with [name] as [eraName] gives it, the graph's name as written and then
         * `_era`, its lines joined by `\n` with no newline after the last. Changing a byte of it changes the layout for all
         * three, so it changes in all three together.
         */
        @DrivineInternalApi
        fun eraFunction(name: String): String = listOf(
            "FUNCTION $name(t VARCHAR2) RETURN VARCHAR2 DETERMINISTIC IS",
            "BEGIN",
            // A nanosecond past the microsecond, which Oracle's timestamp as it is written (FF6) would drop: drivine4j#421.
            "    IF INSTR(t, '.') > 0 AND REGEXP_LIKE(t, '${Temporals.SUB_MICRO_DIGITS}') THEN",
            "        RAISE_APPLICATION_ERROR(-20421, '${Temporals.SUB_MICRO.replace("'", "''")} ' || t);",
            "    END IF;",
            "    IF ASCII(t) < ${TemporalSql.BC_BELOW} THEN",
            "        RETURN REGEXP_REPLACE(t, '^(-[0-9]{4}|0000)', TO_CHAR(TO_NUMBER(REGEXP_SUBSTR(t, '^-?[0-9]{4}')) - 1, 'FM0000'));",
            "    END IF;",
            "    RETURN t;",
            "END;",
        ).joinToString("\n")

        /**
         * The function [name], which gives the text `t` that `LTRIM(TO_CHAR(…, 'SYYYY-MM-DD…'))` writes of a timestamp,
         * its year numbered as ISO 8601 numbers it where it is BC: Oracle's `-0001` (1 BC) as `0000`, and `-0045` (45 BC) as
         * `-0044`. Any other text, and null, it gives as it is. See `OracleTemporalSql.date`, which calls it where the store
         * keeps it: the timestamp is written once, where the test and the regular expression it stands for wrote it three times.
         *
         * The store's copy is part of the store layout the three libraries share (see AGENTS.md), as [nullsEqualFunction]'s
         * is: it is `CREATE OR REPLACE ` and this text with [name] as [eraDateName] gives it, the graph's name as written and
         * then `_era_date`, its lines joined by `\n` with no newline after the last. Changing a byte of it changes the layout
         * for all three, so it changes in all three together.
         */
        @DrivineInternalApi
        fun eraDateFunction(name: String): String = listOf(
            "FUNCTION $name(t VARCHAR2) RETURN VARCHAR2 DETERMINISTIC IS",
            "BEGIN",
            "    IF SUBSTR(t, 1, 1) = '-' THEN",
            "        RETURN TO_CHAR(TO_NUMBER(SUBSTR(t, 1, 5)) + 1, 'FM0000') || SUBSTR(t, 6);",
            "    END IF;",
            "    RETURN t;",
            "END;",
        ).joinToString("\n")

        /**
         * The lines of `ext`, a function nested in a declared one: the value as extended JSON writes it, a double
         * `{"${'$'}numberDouble": 1E-200}`, its member a JSON number, made a text, `{"${'$'}numberDouble": "1E-200"}`, as NaN's
         * "Nan" and the infinities' "Inf" and "-Inf" are. Parsed as a number, the member would be read through a NUMBER, where
         * 1E-200 is 0 (#315). No text holds the pattern: its quotes are escaped. [nullsEqualFunction], [listOrderFunction] and
         * [LIST_KEY] parse a value's text through it, never as `JSON_SERIALIZE` writes it.
         */
        private fun extendedText() = listOf(
            "    FUNCTION ext(v JSON) RETURN CLOB IS",
            "    BEGIN",
            "        RETURN REGEXP_REPLACE(JSON_SERIALIZE(v RETURNING CLOB EXTENDED), '$DOUBLE_MEMBER', '{\"\$numberDouble\":\"\\1\"}');",
            "    END;",
        )

        /**
         * The function a query declares to sort a list as Cypher sorts lists (drivine4j#205): a key of bytes, compared
         * byte by byte, as `RAW` is ordered. Each item is where its kind comes ([kindOrder]'s ranks, null last), then the
         * item: a list its items' keys and a byte 0, so a list that another starts with comes first; a text its UTF-8 bytes,
         * which are in its code points' order, and a byte 0 (a 0 in the text is written as the bytes 1 and 1, and a 1 as 1 and 2, so the two keep their order); a truth value false before true;
         * a number its `NUMBER` bytes, which Oracle keeps in the number's order, and a byte 0, below any of them, so `1` comes before `1.04` whatever follows it.
         * The list is read as extended JSON, so a double is one, not a map: -Infinity comes before any `NUMBER`, and a double
         * past one's range before or after them all, one nearer 0 than any `NUMBER` but 0 beside 0, Infinity after that and NaN
         * last, as Cypher orders them; its member is read as its text ([extendedText]), never through a `NUMBER`. A text is cut at
         * 2,000 characters, more than the key holds, so one too long for a `VARCHAR2` is read. A temporal value's tag
         * (layout 2's `{"${'$'}t", "v", "s"}`) comes after every list and before every text, as Cypher orders them: the list's
         * byte 2 and then 255, above any item's rank or a list's end, then its kind's place in [TAG_ORDER] and its sort key
         * (a duration, which has none, its text) and a byte 0. Any other map is where maps come, and no store orders two maps
         * here yet. JSON's null, and SQL's, is no key, so it sorts where null does. Past 2,000 bytes,
         * as long a `RAW` as SQL takes, a key is cut short, so lists that differ only after that are sorted by the term after
         * it: by their text ([listSortKeys]). It is the query's own,
         * declared with `WITH FUNCTION`, not the store's.
         */
        internal val LIST_KEY = (listOf(
            "FUNCTION cy_list_key(cy_x JSON) RETURN RAW IS",
            "    r RAW(32767);",
            "    e JSON_ELEMENT_T;",
            "    too_long EXCEPTION;",
            "    PRAGMA EXCEPTION_INIT(too_long, -40478);",
            "    PROCEDURE add(b RAW) IS BEGIN IF UTL_RAW.LENGTH(NVL(r, HEXTORAW('00'))) < 2000 THEN r := UTL_RAW.CONCAT(r, b); END IF; END;",
        ) + extendedText() + listOf(
            // The double, the text its member holds (see ext), NaN "Nan" and the infinities "Inf" and "-Inf"; null for any other value.
            "    FUNCTION dbl(v JSON_ELEMENT_T) RETURN VARCHAR2 IS",
            "        o JSON_OBJECT_T;",
            "    BEGIN",
            "        IF NOT v.is_Object THEN RETURN NULL; END IF;",
            "        o := TREAT(v AS JSON_OBJECT_T);",
            "        IF o.get_Size <> 1 OR NOT o.has('\$numberDouble') THEN RETURN NULL; END IF;",
            "        RETURN o.get_String('\$numberDouble');",
            "    END;",
            // A text, read from its list as itself: `to_String` writes it as JSON, with its quotes and escapes. One past
            // 32,767 bytes, which `get_String` refuses (ORA-06502), is read from its CLOB, as far as the key keeps it.
            "    PROCEDURE txt(a JSON_ARRAY_T, i PLS_INTEGER) IS",
            "        s VARCHAR2(32767);",
            "    BEGIN",
            "        BEGIN",
            "            s := a.get_String(i);",
            "        EXCEPTION WHEN too_long OR VALUE_ERROR THEN",
            "            s := DBMS_LOB.SUBSTR(a.get_Clob(i), 2000, 1);",
            "        END;",
            "        add(UTL_RAW.CONCAT(HEXTORAW('03'), UTL_RAW.CAST_TO_RAW(REPLACE(REPLACE(SUBSTR(s, 1, 2000), CHR(1), CHR(1) || CHR(2)), CHR(0), CHR(1) || CHR(1))), HEXTORAW('00')));",
            "    END;",
            // A temporal value's tag, after every list and before every text; any other map where maps come.
            "    PROCEDURE obj(v JSON_ELEMENT_T) IS",
            "        o JSON_OBJECT_T := TREAT(v AS JSON_OBJECT_T);",
            "        t VARCHAR2(32);",
            "        n PLS_INTEGER;",
            "    BEGIN",
            "        IF o.has('${'$'}t') AND o.has('v') THEN",
            "            IF o.get('${'$'}t').is_String AND o.get('v').is_String THEN t := o.get_String('${'$'}t'); END IF;",
            "        END IF;",
            "        n := CASE t ${TAG_ORDER.withIndex().joinToString(" ") { (i, kind) -> "WHEN '${kind.function}' THEN ${i + 1}" }} END;",
            "        IF n IS NULL THEN add(HEXTORAW('01')); RETURN; END IF;",
            "        add(UTL_RAW.CONCAT(HEXTORAW('02FF' || TO_CHAR(n, 'FM0X')),",
            "            UTL_RAW.CAST_TO_RAW(CASE WHEN o.has('s') AND o.get('s').is_String THEN o.get_String('s') ELSE o.get_String('v') END), HEXTORAW('00')));",
            "    END;",
            "    PROCEDURE k(v JSON_ELEMENT_T) IS",
            "        a JSON_ARRAY_T;",
            "        d VARCHAR2(64) := dbl(v);",
            "        f BINARY_DOUBLE;",
            "    BEGIN",
            "        IF v.is_Null THEN add(HEXTORAW('06'));",
            "        ELSIF v.is_Array THEN",
            "            a := TREAT(v AS JSON_ARRAY_T);",
            "            add(HEXTORAW('02'));",
            "            FOR i IN 0 .. a.get_Size - 1 LOOP IF a.get(i).is_String THEN txt(a, i); ELSE k(a.get(i)); END IF; END LOOP;",
            "            add(HEXTORAW('00'));",
            "        ELSIF v.is_Object AND d IS NULL THEN obj(v);",
            "        ELSIF v.is_Boolean THEN",
            "            add(CASE WHEN TREAT(v AS JSON_SCALAR_T).to_Boolean THEN HEXTORAW('0401') ELSE HEXTORAW('0400') END);",
            "        ELSIF d IS NOT NULL THEN",
            "            f := TO_BINARY_DOUBLE(CASE WHEN d = 'Nan' THEN 'NaN' ELSE d END DEFAULT NULL ON CONVERSION ERROR);",
            "            add(CASE WHEN f IS NAN THEN HEXTORAW('05FFFF01') WHEN f = BINARY_DOUBLE_INFINITY THEN HEXTORAW('05FFFF00')",
            "                WHEN f = -BINARY_DOUBLE_INFINITY THEN HEXTORAW('050000') WHEN f >= 1E126D THEN HEXTORAW('05FFFE')",
            "                WHEN f <= -1E126D THEN HEXTORAW('050001')",
            // A double nearer 0 than any NUMBER but 0, which TO_NUMBER makes 0 (#315): between 0's bytes, 80, and the least
            // NUMBER above it, 80 02, or the greatest below it, 7F 64 66; ordered among its kind by itself times 1E200, a NUMBER.
            "                WHEN f > 0 AND f < 1E-130D THEN UTL_RAW.CONCAT(HEXTORAW('058001'), UTL_RAW.CAST_FROM_NUMBER(TO_NUMBER(f * 1E200D)), HEXTORAW('00'))",
            "                WHEN f < 0 AND f > -1E-130D THEN UTL_RAW.CONCAT(HEXTORAW('057FFF'), UTL_RAW.CAST_FROM_NUMBER(TO_NUMBER(f * 1E200D)), HEXTORAW('00'))",
            "                ELSE UTL_RAW.CONCAT(HEXTORAW('05'), UTL_RAW.CAST_FROM_NUMBER(TO_NUMBER(f)), HEXTORAW('00')) END);",
            "        ELSE",
            "            add(UTL_RAW.CONCAT(HEXTORAW('05'), UTL_RAW.CAST_FROM_NUMBER(TREAT(v AS JSON_SCALAR_T).to_Number), HEXTORAW('00')));",
            "        END IF;",
            "    END;",
            "BEGIN",
            "    IF cy_x IS NULL THEN RETURN NULL; END IF;",
            "    e := JSON_ELEMENT_T.parse(ext(cy_x));",
            "    IF e.is_Null THEN RETURN NULL; END IF;",
            "    k(e);",
            "    RETURN UTL_RAW.SUBSTR(r, 1, LEAST(UTL_RAW.LENGTH(r), 2000));",
            "END;",
        )).joinToString("\n")

        /**
         * The function [name], which compares two JSON values as Cypher compares them, values that may hold a null too (#315):
         * 1 where they are equal, 0 where they differ, and null where a pair of their items holds a null and no pair differs,
         * walking the two together with `JSON_ELEMENT_T` at any depth. They are read as extended JSON, as [listOrderFunction]
         * reads them, so a double is one: two numbers are compared by their doubles, NaN equal to none, and where the doubles are
         * equal, an integer past 2^53, held as a `NUMBER`, by what tells it from its double, worked out exactly
         * (`OracleSql.wholeNumber`), as [numbersEqual] compares two; two `NUMBER`s as they are, which is exact. An empty text
         * is one, where `VARCHAR2` reads it as null. The store's read each number as a decimal `NUMBER`, which holds no double
         * nearer 0 than 1e-130 or past 1e126, so `[1.0e-200, null] = [0, null]` was null where Cypher's is false (spec#537).
         *
         * A query declares it with `WITH FUNCTION` where the store has none; the store keeps it, made with the graph
         * ([org.drivine.cypher.store.ddl.OracleDdl.functions]), which each library runs from the module, and which is made
         * again where its body has changed (its version, `-- drivine:<hash>`), so a store made before this compares so too.
         */
        @DrivineInternalApi
        fun nullsEqualFunction(name: String): String = (listOf(
            "FUNCTION $name(cy_x JSON, cy_y JSON) RETURN NUMBER IS",
        ) + extendedText() + listOf(
            // The double, read from the text its member holds (see ext), NaN "Nan" and the infinities "Inf" and "-Inf"; null for any other value.
            "    FUNCTION dbl(a JSON_ELEMENT_T) RETURN BINARY_DOUBLE IS",
            "        o JSON_OBJECT_T;",
            "        s VARCHAR2(64);",
            "    BEGIN",
            "        IF NOT a.is_Object THEN RETURN NULL; END IF;",
            "        o := TREAT(a AS JSON_OBJECT_T);",
            "        IF o.get_Size <> 1 OR NOT o.has('\$numberDouble') THEN RETURN NULL; END IF;",
            "        s := o.get_String('\$numberDouble');",
            "        RETURN TO_BINARY_DOUBLE(CASE WHEN s = 'Nan' THEN 'NaN' ELSE s END DEFAULT NULL ON CONVERSION ERROR);",
            "    END;",
            // What tells an integer past 2^53, a NUMBER, from its double; 0 for a double, and for any other NUMBER.
            "    FUNCTION past(a JSON_ELEMENT_T, d BINARY_DOUBLE) RETURN NUMBER IS",
            "        n NUMBER;",
            "    BEGIN",
            "        IF NOT a.is_Number THEN RETURN 0; END IF;",
            "        n := a.to_Number;",
            "        IF ABS(n) <= $EXACT_DOUBLES THEN RETURN 0; END IF;",
            "        RETURN n - (${org.drivine.cypher.store.OracleSql.wholeNumber("d")});",
            "    END;",
            "    FUNCTION eq(a JSON_ELEMENT_T, b JSON_ELEMENT_T) RETURN NUMBER IS",
            "        r NUMBER := 1;",
            "        e NUMBER;",
            "        la JSON_ARRAY_T;",
            "        lb JSON_ARRAY_T;",
            "        oa JSON_OBJECT_T;",
            "        ob JSON_OBJECT_T;",
            "        ks JSON_KEY_LIST;",
            "        too_long EXCEPTION;",
            "        PRAGMA EXCEPTION_INIT(too_long, -40478);",
            "        da BINARY_DOUBLE;",
            "        db BINARY_DOUBLE;",
            "    BEGIN",
            "        IF a.is_Null OR b.is_Null THEN RETURN NULL; END IF;",
            "        IF (dbl(a) IS NOT NULL OR a.is_Number) AND (dbl(b) IS NOT NULL OR b.is_Number) THEN",
            "            IF a.is_Number AND b.is_Number THEN RETURN CASE WHEN a.to_Number = b.to_Number THEN 1 ELSE 0 END; END IF;",
            "            da := NVL(dbl(a), TO_BINARY_DOUBLE(a.to_Number));",
            "            db := NVL(dbl(b), TO_BINARY_DOUBLE(b.to_Number));",
            "            IF da IS NAN OR db IS NAN OR da <> db THEN RETURN 0; END IF;",
            "            RETURN CASE WHEN past(a, da) = past(b, db) THEN 1 ELSE 0 END;",
            "        END IF;",
            "        IF a.is_Array AND b.is_Array THEN",
            "            la := TREAT(a AS JSON_ARRAY_T);",
            "            lb := TREAT(b AS JSON_ARRAY_T);",
            "            IF la.get_Size <> lb.get_Size THEN RETURN 0; END IF;",
            "            FOR i IN 0 .. la.get_Size - 1 LOOP",
            "                e := eq(la.get(i), lb.get(i));",
            "                IF e = 0 THEN RETURN 0; END IF;",
            "                IF e IS NULL THEN r := NULL; END IF;",
            "            END LOOP;",
            "            RETURN r;",
            "        END IF;",
            "        IF a.is_Object AND b.is_Object AND dbl(a) IS NULL AND dbl(b) IS NULL THEN",
            "            oa := TREAT(a AS JSON_OBJECT_T);",
            "            ob := TREAT(b AS JSON_OBJECT_T);",
            "            IF oa.get_Size <> ob.get_Size THEN RETURN 0; END IF;",
            "            ks := oa.get_Keys;",
            "            FOR i IN 1 .. ks.COUNT LOOP",
            "                IF NOT ob.has(ks(i)) THEN RETURN 0; END IF;",
            "                e := eq(oa.get(ks(i)), ob.get(ks(i)));",
            "                IF e = 0 THEN RETURN 0; END IF;",
            "                IF e IS NULL THEN r := NULL; END IF;",
            "            END LOOP;",
            "            RETURN r;",
            "        END IF;",
            // As VARCHAR2s, as CLOBs where one is past 32 KB, which to_String raises on (ORA-40478). The
            // empty text is null as a VARCHAR2, so two are equal where both are null, as listOrderFunction finds them.
            "        IF a.is_String AND b.is_String THEN",
            "            BEGIN",
            "                RETURN CASE WHEN a.to_String = b.to_String OR a.to_String IS NULL AND b.to_String IS NULL THEN 1 ELSE 0 END;",
            "            EXCEPTION WHEN too_long THEN",
            "                RETURN CASE WHEN DBMS_LOB.COMPARE(a.to_Clob, b.to_Clob) = 0 THEN 1 ELSE 0 END;",
            "            END;",
            "        END IF;",
            "        IF a.is_Boolean AND b.is_Boolean THEN RETURN CASE WHEN a.to_Boolean = b.to_Boolean THEN 1 ELSE 0 END; END IF;",
            "        RETURN 0;",
            "    END;",
            "BEGIN",
            "    RETURN eq(JSON_ELEMENT_T.parse(ext(cy_x)), JSON_ELEMENT_T.parse(ext(cy_y)));",
            "END;",
        )).joinToString("\n")

        /**
         * The function [name], which gives where the JSON list `cy_x` comes beside the JSON list `cy_y` as Cypher orders two values in
         * a comparison (see `SqlCypherCompiler.listOrder`): -1, 0 or 1, and null where the pair that decides is not ordered. It walks
         * the two together with `JSON_ELEMENT_T`, as [nullsEqualFunction]'s does. A text is compared as a `VARCHAR2`, by its bytes,
         * which in UTF-8 order as its code points do; Oracle's empty text is null there, and comes before any other.
         */
        internal fun listOrderFunction(name: String): String = (listOf(
            "FUNCTION $name(cy_x JSON, cy_y JSON) RETURN NUMBER IS",
        ) + extendedText() + listOf(
            // The double, read from the text its member holds (see ext), NaN "Nan" and the infinities "Inf" and "-Inf"; null for any other value.
            "    FUNCTION dbl(a JSON_ELEMENT_T) RETURN BINARY_DOUBLE IS",
            "        o JSON_OBJECT_T;",
            "        s VARCHAR2(64);",
            "    BEGIN",
            "        IF NOT a.is_Object THEN RETURN NULL; END IF;",
            "        o := TREAT(a AS JSON_OBJECT_T);",
            "        IF o.get_Size <> 1 OR NOT o.has('\$numberDouble') THEN RETURN NULL; END IF;",
            "        s := o.get_String('\$numberDouble');",
            "        RETURN TO_BINARY_DOUBLE(CASE WHEN s = 'Nan' THEN 'NaN' ELSE s END DEFAULT NULL ON CONVERSION ERROR);",
            "    END;",
            "    FUNCTION cmp(a JSON_ELEMENT_T, b JSON_ELEMENT_T) RETURN NUMBER IS",
            "        c NUMBER;",
            "        sa VARCHAR2(32767);",
            "        sb VARCHAR2(32767);",
            "        la JSON_ARRAY_T;",
            "        lb JSON_ARRAY_T;",
            "        oa JSON_OBJECT_T;",
            "        ob JSON_OBJECT_T;",
            "        ks JSON_KEY_LIST;",
            "        too_long EXCEPTION;",
            "        PRAGMA EXCEPTION_INIT(too_long, -40478);",
            "        da BINARY_DOUBLE;",
            "        db BINARY_DOUBLE;",
            "    BEGIN",
            "        IF a.is_Null OR b.is_Null THEN RETURN NULL; END IF;",
            // A double, as extended JSON writes it, beside a number: NaN is ordered with nothing, and an infinity after any other.
            "        IF (dbl(a) IS NOT NULL OR a.is_Number) AND (dbl(b) IS NOT NULL OR b.is_Number) AND (dbl(a) IS NOT NULL OR dbl(b) IS NOT NULL) THEN",
            "            da := NVL(dbl(a), TO_BINARY_DOUBLE(a.to_Number));",
            "            db := NVL(dbl(b), TO_BINARY_DOUBLE(b.to_Number));",
            "            IF da IS NAN OR db IS NAN THEN RETURN NULL; END IF;",
            "            RETURN CASE WHEN da < db THEN -1 WHEN da > db THEN 1 ELSE 0 END;",
            "        END IF;",
            "        IF a.is_Array AND b.is_Array THEN",
            "            la := TREAT(a AS JSON_ARRAY_T);",
            "            lb := TREAT(b AS JSON_ARRAY_T);",
            "            FOR i IN 0 .. LEAST(la.get_Size, lb.get_Size) - 1 LOOP",
            "                c := cmp(la.get(i), lb.get(i));",
            "                IF c IS NULL OR c <> 0 THEN RETURN c; END IF;",
            "            END LOOP;",
            "            RETURN SIGN(la.get_Size - lb.get_Size);",
            "        END IF;",
            // Two maps are equal or not ordered: Cypher orders maps, which the compiler does not yet.
            "        IF a.is_Object AND b.is_Object THEN",
            "            oa := TREAT(a AS JSON_OBJECT_T);",
            "            ob := TREAT(b AS JSON_OBJECT_T);",
            "            IF oa.get_Size <> ob.get_Size THEN RETURN NULL; END IF;",
            "            ks := oa.get_Keys;",
            "            FOR i IN 1 .. ks.COUNT LOOP",
            "                IF NOT ob.has(ks(i)) THEN RETURN NULL; END IF;",
            "                IF NVL(cmp(oa.get(ks(i)), ob.get(ks(i))), 1) <> 0 THEN RETURN NULL; END IF;",
            "            END LOOP;",
            "            RETURN 0;",
            "        END IF;",
            "        IF a.is_Number AND b.is_Number THEN RETURN SIGN(a.to_Number - b.to_Number); END IF;",
            "        IF a.is_String AND b.is_String THEN",
            "            BEGIN",
            "                sa := a.to_String;",
            "                sb := b.to_String;",
            "            EXCEPTION WHEN too_long THEN",
            "                RETURN SIGN(DBMS_LOB.COMPARE(a.to_Clob, b.to_Clob));",
            "            END;",
            "            IF sa IS NULL OR sb IS NULL THEN RETURN CASE WHEN sb IS NOT NULL THEN -1 WHEN sa IS NOT NULL THEN 1 ELSE 0 END; END IF;",
            "            RETURN CASE WHEN sa = sb THEN 0 WHEN sa < sb THEN -1 ELSE 1 END;",
            "        END IF;",
            "        IF a.is_Boolean AND b.is_Boolean THEN RETURN CASE WHEN a.to_Boolean = b.to_Boolean THEN 0 WHEN b.to_Boolean THEN -1 ELSE 1 END; END IF;",
            "        RETURN NULL;",
            "    END;",
            "BEGIN",
            "    RETURN cmp(JSON_ELEMENT_T.parse(ext(cy_x)), JSON_ELEMENT_T.parse(ext(cy_y)));",
            "END;",
        )).joinToString("\n")
    }
}
