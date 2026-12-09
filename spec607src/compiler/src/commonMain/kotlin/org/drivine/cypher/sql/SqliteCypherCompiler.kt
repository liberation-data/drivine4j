package org.drivine.cypher.sql

import org.drivine.cypher.store.ValueLayout
import org.drivine.cypher.CompilerException
import org.drivine.cypher.store.SqliteCypherValues
import org.drivine.cypher.store.StoreValues
import org.drivine.cypher.api.Store
import org.drivine.cypher.store.SqliteFunctions
import org.drivine.cypher.store.SqliteSql
import org.drivine.cypher.json.CypherEncoder
import org.drivine.cypher.json.CypherJson
import org.drivine.cypher.store.Stamps
import org.drivine.cypher.store.schema.SqlText
import org.drivine.cypher.text.JavaText

/**
 * Compiles a Cypher statement to SQL over a graph's tables on SQLite: see [SqlCypherCompiler]. A statement it
 * compiles is read with its text values as JSON: the connection gives it `/* drivine:json */` to open with.
 *
 * - **A value** is JSON text, which SQLite's JSON functions read: SQLite has no JSON type, and a value that passes
 *   through a subquery is text again, so a value put into a list or a map is read as JSON there with `json(…)`.
 * - **What Cypher does with values** that SQLite's JSON does not, functions Drivine registers on each connection do
 *   (see [SqliteFunctions]): values compare as Cypher compares them, `1` equal to `1.0` and a map to a map of the
 *   same entries in any order, and lists and texts are added. A value orders by the SQL value `->>` reads of it.
 * - **Temporal values** are worked out by [SqliteTemporalSql].
 * - **A lateral query** (an `OPTIONAL MATCH`, a `CALL { … }`, a shortest path, a walk) is not one SQLite joins: its
 *   rows are gathered as a JSON list of maps in a subquery, which may read the row it is in, and that list is joined
 *   with `json_each`, whose argument may read the row too. Each column is read back out of the map.
 * - **A list of ids** is text, each id between commas (`,1,2,`), as on Oracle.
 * - **Sources are joined with `JOIN … ON TRUE`**, not `CROSS JOIN`, which SQLite takes as an order it must keep
 *   ([crossJoin]): a step's two nodes would be paired before its relationship was read. The one `CROSS JOIN` is the
 *   source after an `UNWIND`'s rows, or those a write left, that is read by them, so they are read first ([rowsJoin]).
 * - **A relationship of either direction** is joined with an OR across its two directions, which SQLite probes by
 *   index, not read both ways round as on Postgres and Oracle ([undirectedBothWays]).
 *
 * A statement that writes is a procedure, as on the other stores, which a function Drivine registers carries out:
 * see [procedure].
 *
 * An infinity is the number SQLite's JSON writes for one, `9.0e+999`, which it reads as the infinity. NaN SQLite's JSON holds as no
 * number, so a statement given one ([nonFinite]) writes it as `{"${'$'}numberDouble": "NaN"}` ([SqliteCypherValues.NAN]), which it
 * takes for a number ([typeOf]), equal to nothing and ordered with nothing; arithmetic over it gives it, as does arithmetic over an
 * infinity that gives NaN, and it is written as Java writes it. The rows give it back as NaN (see
 * [org.drivine.mapper.JdbcResultMapper]). A statement that writes refuses NaN, as the store would keep that map in its place, and
 * fails where it writes NaN it works out ([finite]).
 */
class SqliteCypherCompiler(graph: String, encoder: CypherEncoder?) : SqlCypherCompiler(graph, encoder) {

    override val searchStore = org.drivine.cypher.api.SearchStore.SQLITE

    // The constructor drivine4j's compiler had, kept so that what was compiled against it still links.
    constructor(graph: String) : this(graph, null)

    override fun literalJson(value: Any?) = literal(parameterText(value))

    /**
     * As JSON, NaN and the infinities as the class writes them: as the store layout holds a value ([StoreValues.text], which a
     * library's save writes too, but not widened: a list the statement stores is widened as it writes it, #377), where a
     * statement that writes refuses NaN first.
     */
    override fun parameterText(value: Any?): String = StoreValues.sqlite(value, encoder)

    /** NaN, which SQLite's JSON holds as no number: an infinity it holds, as the number it writes for one. */
    override fun refuseNonFiniteWrite(parameters: Map<String, Any?>) {
        parameters.values.firstNotNullOfOrNull { StoreValues.nonFiniteRefusal(Store.SQLITE, it, encoder) }?.let { throw CompilerException(it) }
    }

    /** Whether the JSON [json] is NaN, as a statement given one writes it: see the class. */
    private fun isNaN(json: String) = "(json_type($json) = 'object' AND json_extract($json, '\$.\"\$numberDouble\"') = 'NaN')"

    /** Only where the statement is given or works out NaN ([nonFinite]): SQLite's JSON holds none. */
    override fun nanOf(json: String) = if (nonFinite) isNaN(json) else null

    /** SQLite's JSON holds an infinity, given, worked out or stored, as a real past any double. */
    override fun infiniteOf(json: String) = "(json_type($json) = 'real' AND abs($json ->> '\$') > 1.7976931348623157e308)"

    /** Where the statement is given or works out NaN or an infinity ([nonFinite]): SQLite's JSON holds no NaN, whose write is refused. */
    override fun bareNaN(json: String) = if (!nonFinite) null else isNaN(json)

    /** Whether the JSON [json] is a number, an integer or a float: SQLite's `json_type` tells the two apart. */
    private fun isNumber(json: String) = "json_type($json) IN ('integer', 'real')"

    /**
     * A number by its value as SQLite reads it out of the JSON, `->>`, an `INTEGER` or a `REAL`, and any other value by its JSON
     * text: SQLite groups a value by its text, where `1` and `1.0`, and `0`, `0.0` and `-0.0`, are equal numbers, as in Neo4j,
     * and other stores, keep them (drivine-cypher-spec#309). SQLite compares an integer with a float exactly, so an integer
     * past 2^53 stays apart from the double nearest it. A list or a map is keyed by [SqliteFunctions.VALUE_KEY], each number
     * in it by its value, so `[1]` and `[1.0]` are one too ([keysContainers]). A `DISTINCT`, a `UNION` and `collect(DISTINCT …)`
     * key a number so too ([distinctByValue], [unionKeys], [distinctItems]; drivine-cypher-spec#315).
     */
    override fun groupedValue(json: String) =
        listOf("CASE WHEN ${isNumber(json)} THEN NULL ${keyedContainer(json)} ELSE $json END", "CASE WHEN ${isNumber(json)} THEN $json ->> '\$' END")

    /** Lists and maps are keyed by [SqliteFunctions.VALUE_KEY], each number in them by its value: see [groupedValue]. */
    override val keysContainers = true

    /**
     * The `WHEN` of a `CASE` that keys the JSON [json], where it is a list or a map, by [SqliteFunctions.VALUE_KEY]: whose
     * text, each number in it written one way for its value, keeps `[1]` with `[1.0]`, where SQLite's JSON text kept them apart
     * (drivine-cypher-spec#315). A scalar is keyed as before, by SQL alone.
     */
    private fun keyedContainer(json: String, type: String = "json_type($json)") =
        "WHEN $type IN ('array', 'object') THEN ${SqliteFunctions.VALUE_KEY}($json)"

    /** SQLite's `SELECT DISTINCT` compares the JSON text, which kept `1` from `1.0`: so a number is kept distinct by its value. */
    override val distinctByValue = true

    /**
     * Each item that may be a number by its value ([groupedValue]), of a row of several the item at its place in the JSON list,
     * and the result else, by its text: so `RETURN 1 AS k UNION RETURN 1.0 AS k` gives one row, as in Neo4j (drivine-cypher-spec#315).
     * The result, then no key, is the group's first row's: SQLite reads a column that is no key beside the query's single min(),
     * the least place, from the row that gives it (sqlite.org/lang_select.html, "Bare columns in an aggregate query").
     */
    override fun unionKeys(result: String, items: Int, numbers: List<Boolean>, containers: List<Boolean>): List<String> = when {
        numbers.none { it } -> listOf(result)
        items == 1 -> groupedValue(result)
        else -> numbers.withIndex().flatMap { (i, number) -> (result + " -> '\$[$i]'").let { if (number) groupedValue(it) else listOf(it) } }
    }

    /**
     * As [groupedValue] keys it: the numbers by their values, counted apart from any other value, by its JSON text, a list or a
     * map by [SqliteFunctions.VALUE_KEY]. NaN, which a statement given one holds as a value of its own ([bareNaN]), is counted
     * each time, as before.
     */
    override fun distinctCount(json: String, counted: String): String {
        val nan = bareNaN(counted)
        val others = "CASE WHEN ${nan?.let { "$it OR " }.orEmpty()}${isNumber(json)} THEN NULL ${keyedContainer(json)} ELSE $counted END"
        return "(count(DISTINCT $others) + count(DISTINCT CASE WHEN ${isNumber(json)} THEN $json ->> '\$' END)" +
            "${nan?.let { " + count(CASE WHEN $it THEN 1 END)" }.orEmpty()})"
    }

    override fun parameterJson(marker: String, text: String?) = marker

    override fun parameterCount(marker: String) = "CAST($marker AS INTEGER)"

    /** A map or a list the statement builds with its maps' keys in order, so two of the same entries group and are kept once as one. */
    override fun comparable(value: Value.Json) = if (value.ordered) "${SqliteFunctions.CANONICAL}(${value.sql})" else value.sql

    /** Null as SQL's null, where `json_quote` writes it as JSON's. */
    override fun scalar(sql: String) = "NULLIF(json_quote($sql), 'null')"

    /**
     * The vector as the library's similarity function reads it, its JSON array. Where it is null, not a list of numbers, of
     * another size than the index's, or of no length measured by cosine, the statement fails as it runs ([failure]).
     */
    override fun queryVector(json: String, index: org.drivine.schema.VectorIndexSpec): String {
        val name = index.effectiveName
        val noLength = if (index.similarity == org.drivine.schema.SimilarityFunction.COSINE) {
            "WHEN NOT EXISTS (SELECT 1 FROM json_each($json) e WHERE e.value <> 0) THEN ${failure("The index '$name' measures by cosine, which a vector of no length has none of:", json)} "
        } else ""
        return "CASE WHEN ${isJsonNull(json)} THEN ${failure("db.index.vector.queryNodes() takes its vector as a list of numbers, not", "'null'")} " +
            "WHEN json_type($json) <> 'array' OR EXISTS (SELECT 1 FROM json_each($json) e WHERE e.type NOT IN ('integer', 'real')) " +
            "THEN ${failure("db.index.vector.queryNodes() takes its vector as a list of numbers, not", json)} " +
            "WHEN json_array_length($json) <> ${index.dimensions} THEN ${failure("The index '$name' is of vectors of ${index.dimensions} dimensions, and the query vector has", "json_array_length($json)")} " +
            noLength + "ELSE $json END"
    }

    /** SQLite's `CASE` takes a value of any type in each branch. */
    override fun failed(failure: String) = failure

    /** SQLite has no failing expression of its own: Drivine's function fails with the text. */
    override fun failure(message: String, value: String) = "${SqliteFunctions.FAIL}(${literal("$message ")} || $value)"

    /** NaN, where the statement is given one, is a number: see the class. */
    override fun typeOf(json: String) = if (nonFinite) shared(json) { (x) -> "(CASE WHEN ${isNaN(x)} THEN 'number' ELSE ${kindOf(x)} END)" } else kindOf(json)

    /** The kind of the JSON [json], as [typeOf] names it, but for NaN. */
    private fun kindOf(json: String) =
        "(CASE json_type($json) WHEN 'integer' THEN 'number' WHEN 'real' THEN 'number' WHEN 'text' THEN 'string' WHEN 'true' THEN 'boolean' " +
            "WHEN 'false' THEN 'boolean' WHEN 'array' THEN 'array' WHEN 'object' THEN 'object' WHEN 'null' THEN 'null' END)"

    override fun isTruth(json: String) = "json_type($json) IN ('true', 'false')"

    override fun isJsonNull(json: String) = "COALESCE(json_type($json), 'null') = 'null'"

    override fun nullIfJsonNull(json: String) = "NULLIF($json, 'null')"

    override fun number(json: String) = shared(json) { (x) -> "CASE WHEN json_type($x) IN ('integer', 'real') THEN $x ->> '$' END" }

    /**
     * Where the statement is given or works out NaN ([nonFinite]), NaN is a number too, as [sum] gives it, which SQLite's JSON holds
     * as an object ([isNaN]). [isNaN] is null for an object with no such key, so it is read as false there: else a map would pass as
     * a number.
     */
    override fun notNumber(json: String) = shared(json) { (x) ->
        "(COALESCE(json_type($x), 'null') NOT IN ('null', 'integer', 'real')" + (if (nonFinite) " AND NOT COALESCE(${isNaN(x)}, FALSE)" else "") + ")"
    }

    override fun integral(json: String) = "(json_type($json) = 'integer')"

    override fun text(json: String) = shared(json) { (x) -> "CASE WHEN json_type($x) = 'text' THEN $x ->> '$' END" }

    override fun boolOf(json: String) = "(CASE json_type($json) WHEN 'true' THEN 1 WHEN 'false' THEN 0 END)"

    override fun boolJson(sql: String) = "(CASE ($sql) WHEN 1 THEN 'true' WHEN 0 THEN 'false' END)"

    override fun float(sql: String) = "($sql + 0.0)"

    /**
     * SQLite takes no more than 100 arguments to a function (#332): past them, the first 100 items are a `json_array`, and
     * the rest are appended to it in parts, each by a `json_insert` of as many as it takes.
     */
    override fun jsonArray(items: List<String>): String =
        items.drop(MOST_ARGUMENTS).chunked((MOST_ARGUMENTS - 1) / 2).fold("json_array(${items.take(MOST_ARGUMENTS).joinToString(", ") { "json($it)" }})") { list, part ->
            "json_insert($list, ${part.joinToString(", ") { "'$[#]', json($it)" }})"
        }

    override fun listSize(json: String) = "json_array_length($json)"

    /** NaN, an object here where the statement is given or works one out ([nonFinite]), is a number, and so null, not a map. */
    override fun conditionRead(json: String, maps: Boolean) = shared(json) { (x) ->
        val number = if (nonFinite) " AND NOT COALESCE(${isNaN(x)}, 0)" else ""
        "CASE json_type($x) WHEN 'true' THEN 1 WHEN 'false' THEN 0 WHEN 'array' THEN ${listSize(x)} > 0 " +
            (if (maps) "WHEN 'object' THEN CASE WHEN ${tagKind(x)} IS NULL$number THEN 1 END " else "") + "END"
    }

    override fun tagKind(json: String) = "($json ->> '\$.\"\$t\"')"

    /** Its keys in the order SQLite's store writes an object's, by their text, so a tag worked out is the same text as one stored. */
    override fun tagObject(entries: List<Pair<String, String>>) = jsonObject(entries.sortedBy { it.first })

    override fun tagText(json: String) = "($json ->> '\$.v')"

    override fun tagKey(json: String) = "($json ->> '\$.s')"

    /** Past 50 entries, as for [jsonArray], the rest are set over the first 50 by [withEntries]. */
    override fun jsonObject(entries: List<Pair<String, String>>) =
        withEntries("json_object(${entries.take(MOST_ARGUMENTS / 2).joinToString(", ") { (key, value) -> "${literal(key)}, json($value)" }})", entries.drop(MOST_ARGUMENTS / 2))

    /** In parts, as for [jsonArray]: a `json_set` of as many entries as it takes, each set over the last. */
    override fun withEntries(json: String, entries: List<Pair<String, String>>) = setOver(json, entries.map { (key, value) -> key to "json($value)" })

    /** The map [json] with [entries] set over it, each value SQL as `json_set` takes it, in parts as [withEntries] sets them. */
    private fun setOver(json: String, entries: List<Pair<String, String>>) =
        entries.chunked((MOST_ARGUMENTS - 1) / 2).fold(json) { map, part ->
            "json_set($map, ${part.joinToString(", ") { (key, value) -> "${path(key)}, $value" }})"
        }

    override fun propertyOf(json: String, key: String) = "($json -> ${path(key)})"

    /** Counted from the end where negative, as SQLite's `->` counts an index. */
    override fun element(json: String, index: String) = "($json -> CAST($index ->> '$' AS INTEGER))"

    override fun keyed(json: String, key: String) = "($json -> ('$.' || json_quote(${escapedKey("($key ->> '$')")})))"

    /** The test a partial index over the label's nodes is made with: see [SqliteSql.hasLabel]. */
    override fun hasLabel(labels: String, label: String) = SqliteSql.holdsLabel(labels, label)

    /**
     * The property's text, as a range index or a uniqueness constraint reads it (see [SqliteSql.propertyText]), compared
     * with the value's: a string's text, or a truth value's JSON. A value [shared] would bind is bound beside the test, not
     * around it: the index's class and key are compared as a row with a subquery that gives the value's, which SQLite splits
     * into an equality of each and searches the index by (a row value compared by `=` is split into its
     * columns' equalities, https://sqlite.org/rowvalue.html). Bound around the test, the index's expressions were within a
     * subquery SQLite reads for each node, and each row scanned the label (liberation-data/drivine-cypher-spec#358).
     */
    override fun indexedEquality(property: String, value: String, of: IndexedProperty?): String? =
        SqlText.arrowRead(property)?.let { (props, path) ->
            val (held, key) = SqliteSql.indexClass(props, path) to SqliteSql.indexKey(props, path)
            if (binds(value)) "($held, $key) = ${sharedBound(value) { (x) -> "${SqliteSql.valueClass(x)}, ${SqliteSql.valueKey(x)}" }}"
            else "$held = ${SqliteSql.valueClass(value)} AND $key = ${SqliteSql.valueKey(value)}"
        }

    /** The property's class and key beside the kind's word and the value's key, a subquery of its own where it is long. */
    override fun indexedTagEquality(property: String, kind: Temporal, key: String, of: IndexedProperty?): String? =
        SqlText.arrowRead(property)?.let { (props, path) ->
            "${SqliteSql.indexClass(props, path)} = '${kind.function}' AND ${SqliteSql.indexKey(props, path)} = ${if (binds(key)) "(SELECT $key)" else key}"
        }

    /**
     * As [indexedEquality], for a value of any kind: its class and key are worked out as the index's are. A list's key is its
     * JSON text, which differs where its items don't (`[1.0,2.5]` and `[1,2.5]`, or a temporal item's tag written with its key
     * and without), so a list is let through by its class alone, to be compared as JSON (liberation-data/drivine-cypher-spec#354).
     * The key is tested as a range, from the value's key to itself, or for a list from the empty text to the empty blob, which
     * holds every text: SQLite reads the index by a range as by an equality, where an `OR` beside the key had it read every node
     * of the label for each row. Where the value is known to be no list or map ([scalar]) the key is compared as it is.
     * A value [shared] would bind is bound beside each side of the test, in a subquery of its own, as in [indexedEquality]:
     * SQLite splits no row compared as a range, so the class and each end of the range are each read from the value apart.
     */
    override fun indexedEqualityOfAny(property: String, value: String, of: IndexedProperty?, scalar: Boolean, numbers: Boolean): String? {
        if (scalar) return indexedEquality(property, value, of)
        return SqlText.arrowRead(property)?.let { (props, path) ->
            val held = SqliteSql.indexKey(props, path)
            val side: (String, (String) -> String) -> String = { x, read -> if (binds(x)) sharedBound(x) { (v) -> read(v) } else read(x) }
            val low: (String) -> String = { x -> "CASE WHEN json_type($x) = 'array' THEN '' ELSE ${SqliteSql.valueKey(x)} END" }
            val high: (String) -> String = { x -> "CASE WHEN json_type($x) = 'array' THEN X'' ELSE ${SqliteSql.valueKey(x)} END" }
            "${SqliteSql.indexClass(props, path)} = ${side(value, SqliteSql::valueClass)} AND $held >= ${side(value, low)} AND $held <= ${side(value, high)}"
        }
    }

    /** SQLite compares an `INTEGER PRIMARY KEY` with a float by its value, so `5.0` reads the row whose key is `5`. */
    override fun keyValue(json: String) = shared(json) { (x) -> "(CASE WHEN json_type($x) IN ('integer', 'real') THEN $x ->> '\$' END)" }

    override fun elements(json: String, alias: String) = "json_each($json) AS $alias"

    /** `json_each` gives a string, a number or a truth value as the SQL value it is, and a list or a map as JSON. */
    override fun item(alias: String) =
        "(CASE $alias.type WHEN 'true' THEN 'true' WHEN 'false' THEN 'false' WHEN 'null' THEN 'null' WHEN 'array' THEN $alias.value " +
            "WHEN 'object' THEN $alias.value ELSE json_quote($alias.value) END)"

    override fun itemNo(alias: String) = "($alias.key + 1)"

    override fun jsonEquals(x: String, y: String) = "${SqliteFunctions.EQUAL}($x, $y)"

    /** [SqliteFunctions.EQUAL] compares a value that holds a null as Cypher does, null where no item or entry differs. */
    override fun holdsNull(json: String): String? = null

    /** `json_each` gives each item of a list, and each entry of a map, with its JSON type. */
    override fun nullItem(json: String, entries: Boolean): String =
        shared(json) { (x) ->
            val held = "EXISTS (SELECT 1 FROM json_each(${if (entries) "ni.value" else x}) AS nj WHERE nj.type = 'null')"
            if (entries) "(json_type($x) = 'object' AND EXISTS (SELECT 1 FROM json_each($x) AS ni WHERE ni.type = 'array' AND $held))"
            else "(json_type($x) = 'array' AND $held)"
        }

    /**
     * As Postgres's: a value's type read once, [json]'s own or, of a map of properties, each entry's as `json_each` gives it,
     * so a text entry is never read as JSON.
     */
    override fun unstorableItem(json: String, entries: Boolean): String {
        // NaN, held as a map ([isNaN]), is a number here, so the write fails for it, as [finite] fails it.
        fun tag(x: String) = "COALESCE(json_extract($x, '\$.\"${ValueLayout.KIND}\"') IN ($tagWords) AND json_type($x, '\$.${ValueLayout.TEXT}') = 'text', 0)" +
            if (nonFinite) " OR COALESCE(${isNaN(x)}, 0)" else ""
        // An item's value is JSON only where it is a map or a list: a text item's is its text, which no JSON function reads.
        fun item(type: String, x: String) = "CASE $type WHEN 'object' THEN CASE WHEN ${tag(x)} THEN 0 ELSE $UNSTORABLE_MAP END " +
            "WHEN 'array' THEN (SELECT CASE WHEN MAX(CASE ui.type WHEN 'array' THEN 1 WHEN 'object' THEN NOT (${tag("ui.value")}) ELSE 0 END) THEN $UNSTORABLE_NESTED " +
            "WHEN COUNT(DISTINCT CASE ui.type WHEN 'object' THEN CASE WHEN ${if (nonFinite) "COALESCE(${isNaN("ui.value")}, 0)" else "0"} THEN 'number' ELSE json_extract(ui.value, '\$.\"${ValueLayout.KIND}\"') END " +
            "WHEN 'integer' THEN 'number' WHEN 'real' THEN 'number' WHEN 'true' THEN 'boolean' WHEN 'false' THEN 'boolean' WHEN 'null' THEN NULL ELSE ui.type END) > 1 THEN $UNSTORABLE_MIXED ELSE 0 END " +
            "FROM json_each($x) ui) ELSE 0 END"
        return if (!entries) item("json_type($json)", json)
        else "CASE WHEN json_type($json) = 'object' THEN COALESCE((SELECT uc.c FROM (SELECT ${item("ue.type", "ue.value")} AS c FROM json_each($json) ue) uc WHERE uc.c > 0 LIMIT 1), 0) ELSE 0 END"
    }

    /**
     * A list's numbers each a float, where they are all numbers and one is a float (`real`): a whole number made one by its text
     * with `.0`, and each other item its text as it was, read by its path. A map of properties has each of its values so.
     */
    override fun widenedNumbers(json: String, entries: Boolean, keys: Set<String>): String {
        fun list(x: String) = "CASE WHEN json_type($x) = 'array' AND NOT EXISTS (SELECT 1 FROM json_each($x) wn WHERE wn.type NOT IN ('integer', 'real')) " +
            "AND EXISTS (SELECT 1 FROM json_each($x) wf WHERE wf.type = 'real') " +
            "THEN (SELECT json_group_array(json(CASE wi.type WHEN 'integer' THEN wi.atom || '.0' ELSE $x -> wi.fullkey END)) " +
            "FROM (SELECT * FROM json_each($x) ORDER BY key) wi) ELSE $x END"
        return if (entries) "CASE WHEN json_type($json) = 'object' THEN (SELECT json_group_object(we.key, json(CASE WHEN we.type = 'array' " +
            "THEN ${list("($json -> we.fullkey)")} ELSE $json -> we.fullkey END)) FROM json_each($json) we) ELSE $json END"
        else list(json)
    }

    override fun nullsEqual(x: String, y: String, equals: (String, String) -> String) = equals(x, y)

    /** A text, a number or a truth value the statement gives is compared without the function that compares any two values. */
    override fun givenEquals(x: String, y: String, given: Any) = when (given) {
        is String -> shared(x, y) { (a, b) -> "(json_type($a) = 'text' AND ($a ->> '$') = ($b ->> '$'))" }
        is Number -> shared(x, y) { (a, b) -> "(json_type($a) IN ('integer', 'real') AND ($a ->> '$') = ($b ->> '$'))" }
        is Boolean -> "(json_type($x) = json_type($y))"
        else -> jsonEquals(x, y)
    }

    /** NaN, where the statement is given one, is ordered with nothing: the comparison is false, as in Cypher. */
    override fun ordered(x: String, operator: String, y: String) =
        if (nonFinite) "(CASE WHEN ${isNaN(x)} OR ${isNaN(y)} THEN 0 ELSE (($x ->> '$') $operator ($y ->> '$')) END)"
        else "(($x ->> '$') $operator ($y ->> '$'))"

    /**
     * Where the statement is given NaN or an infinity, or may work one out, NaN where either number is NaN, or where an infinity
     * makes the result NaN, which SQLite gives as null: `∞ - ∞`, `∞ * 0`, `∞ / ∞`. A number divided by a float zero, which SQLite
     * gives as null too, is NaN for zero, and else the infinity of the dividend's sign, as in Java (#408). By an integer zero it
     * fails ([byIntegerZero]), a float, NaN or an infinity too, as on Neo4j, where SQLite gives null (drivine4j#554).
     */
    override fun arithmetic(a: String, b: String, operator: String): String {
        if (!nonFinite) return super.arithmetic(a, b, operator)
        return shared(a, b) { (x, y) ->
            val result = super.arithmetic(x, y, operator)
            val infinite = "(abs(${number(x)}) = $INFINITY OR abs(${number(y)}) = $INFINITY)" + if (operator == "/") " AND ${number(y)} <> 0" else ""
            val byZero = if (operator != "/") "" else "WHEN ${typeOf(x)} = 'number' AND ${number(y)} = 0 AND NOT ${integral(y)} THEN CASE WHEN ${number(x)} > 0 THEN json_quote($INFINITY) " +
                "WHEN ${number(x)} < 0 THEN json_quote(-$INFINITY) ELSE $NAN_JSON END "
            "CASE ${if (operator == "/") byIntegerZero(x, y) else ""}WHEN ${typeOf(x)} = 'number' AND ${typeOf(y)} = 'number' AND (${isNaN(x)} OR ${isNaN(y)} OR ($result IS NULL AND $infinite)) " +
                "THEN $NAN_JSON ${byZero}ELSE $result END"
        }
    }

    /**
     * The `WHEN` of a `CASE` that fails the statement where the JSON number [x], NaN and the infinities among them, is divided or
     * taken % by the JSON integer zero [y], as Neo4j fails ("/ by zero"), where SQLite gives null (drivine4j#554). Neo4j works a
     * float written in the statement divided by an integer zero written out as it plans, as Java does (`1.0 / 0` is an
     * infinity): there [y] is a float already (see `divisor` in [SqlCypherCompiler]), so this passes it by.
     */
    private fun byIntegerZero(x: String, y: String) = "WHEN ${typeOf(x)} = 'number' AND ${integral(y)} AND ${number(y)} = 0 THEN $BY_ZERO_FAILS "

    /**
     * Where the statement is given NaN or an infinity, or may work one out, NaN where either number is NaN, the first is an
     * infinity, or a number is taken by a float zero, as in Java, which SQLite gives as null (#408). By an integer zero it fails
     * ([byIntegerZero]), as on Neo4j (drivine4j#554).
     */
    override fun remainder(a: String, b: String): String {
        if (!nonFinite) return super.remainder(a, b)
        return shared(a, b) { (x, y) ->
            "CASE ${byIntegerZero(x, y)}WHEN ${typeOf(x)} = 'number' AND ${typeOf(y)} = 'number' AND (${isNaN(x)} OR ${isNaN(y)} OR abs(${number(x)}) = $INFINITY " +
                "OR (${number(y)} = 0 AND NOT ${integral(y)})) THEN $NAN_JSON ELSE ${super.remainder(x, y)} END"
        }
    }

    /** In a statement that writes too: an infinity it works out is stored, and NaN fails ([finite]), as for one given. */
    override fun nonFiniteWorkedOut(writes: Boolean) = true

    /** An infinity, which SQLite's JSON holds: NaN worked out of one read (`n.inf + n.negative`) is compiled for (drivine4j#668). */
    override val infinitiesStored = true

    /**
     * NaN, where it holds both infinities, whatever the statement is given, as an infinity may be stored (#544); and where the
     * statement is given NaN or an infinity, or may work one out, where a number of the group is NaN. SQLite's own `sum` passes
     * NaN by, and gives null for `∞ + -∞`, which `COALESCE` would make 0.
     */
    override fun sum(json: String, distinct: String) = nanOfGroup(json, super.sum(json, distinct))

    /** NaN where [sum] is. */
    override fun avg(json: String, distinct: String) = nanOfGroup(json, super.avg(json, distinct))

    /** [summed], of the JSON values [json] of a group, or NaN as [sum] gives it. */
    private fun nanOfGroup(json: String, summed: String) = "(CASE WHEN " + (if (nonFinite) "max(${isNaN(json)}) = 1 OR " else "") +
        "max(${number(json)}) = $INFINITY AND min(${number(json)}) = -$INFINITY THEN $NAN_JSON ELSE $summed END)"

    /** By [SqliteFunctions.LIST_ORDER], which walks the two as Cypher does. */
    override fun listOrder(x: String, y: String) = "${SqliteFunctions.LIST_ORDER}($x, $y)"

    /** A list as [SqliteFunctions.SORT_KEY] writes it, which orders as Cypher orders lists; any other value as the SQL value `->>` reads. */
    override fun sortKey(json: String) = shared(json) { (x) -> "CASE WHEN json_type($x) = 'array' THEN ${SqliteFunctions.SORT_KEY}($x) ELSE ${sortValue(x)} END" }

    /** A text by the SQL value `->>` reads, as [sortKey] reads any value but a temporal value's tag. */
    override fun textSortKey(json: String) = shared(json) { (x) -> "CASE WHEN json_type($x) = 'array' THEN ${SqliteFunctions.SORT_KEY}($x) ELSE ($x ->> '$') END" }

    /**
     * The SQL value the JSON [x] sorts by among values of its kind: a temporal value's tag by its sort key, a duration, which has
     * none, by its text; any other as `->>` reads it.
     */
    private fun sortValue(x: String) = "CASE WHEN ${tagKind(x)} IS NOT NULL THEN COALESCE(${tagKey(x)}, ${tagText(x)}) ELSE ($x ->> '$') END"

    /**
     * Where the kind comes, then the SQL value `->>` reads, which orders a number before a text, and a truth value, 1 or 0, among
     * the numbers. The first term is a text: the kind's rank, a list's `2!` followed by itself as [SqliteFunctions.SORT_KEY]
     * writes it, so a list is ordered by it, and a temporal value's tag's, `2~` and its kind's place followed by its sort key (a
     * duration's text), so the value's term reads no tag; the character after the `2` puts every list before every tag, whatever
     * text a library's [SqliteFunctions.SORT_KEY] writes; and null for null. The value is read once more, not twice, as [sortKey] reads
     * it, and each term is a value JSON holds, as a `CALL { … }` carries it out. NaN, where the statement is given it, is a
     * number, whose text the value is, which comes after every number.
     */
    override fun openSortKey(json: String) = shared(json) { (x) ->
        (if (nonFinite) "CASE WHEN ${isNaN(x)} THEN '5' ELSE " else "") + "CASE json_type($x) WHEN 'object' THEN ${tagRank(x, "'1'") { "'2~$it' || COALESCE(${tagKey(x)}, ${tagText(x)})" }} WHEN 'array' THEN '2!' || ${SqliteFunctions.SORT_KEY}($x) WHEN 'text' THEN '3' " +
            "WHEN 'true' THEN '4' WHEN 'false' THEN '4' WHEN 'integer' THEN '5' WHEN 'real' THEN '5' END" + if (nonFinite) " END" else ""
    }.let { rank -> listOf(rank, shared(json) { (x) -> "($x ->> '$')" }) }

    /** SQLite puts null first when ascending, and Cypher last. */
    override fun orderTerm(term: String, descending: Boolean) = if (descending) "$term DESC NULLS FIRST" else "$term NULLS LAST"

    /**
     * SQLite divides one whole number by another to a whole number, toward zero. By zero it gives null, so that fails, as on Neo4j
     * (drivine4j#554), where the statement may divide by zero ([nonFinite]): else each divisor is a number it is given, not zero.
     */
    override fun wholeQuotient(a: String, b: String) = if (!nonFinite) "($a / $b)" else shared(b) { (y) -> "CASE WHEN $y = 0 THEN $BY_ZERO_FAILS ELSE ($a / $y) END" }

    override fun aggregateList(value: String, order: String?) = "json_group_array(json($value)${order?.let { " ORDER BY $it" }.orEmpty()})"

    override fun collect(value: String, order: String?) =
        "json_group_array(json($value)${order?.let { " ORDER BY $it" }.orEmpty()}) FILTER (WHERE $value IS NOT NULL)"

    override fun joinedTexts(text: String, order: String) = "group_concat($text, '' ORDER BY $order)"

    /**
     * Each item where it is first among those equal to it, and each that is NaN, which is equal to nothing ([bareNaN]). Where
     * an item may be a number ([numbers]), a number is grouped by its value as `json_each` reads it, an `INTEGER` or a `REAL`,
     * as [groupedValue] groups one, a list or a map by [SqliteFunctions.VALUE_KEY], so `[1]` is one with `[1.0]`, and any other
     * item by its canonical text: SQLite's text kept `1` apart from `1.0` (drivine-cypher-spec#315). The item, then no key, is
     * the group's first, read beside its single min(), as SQLite reads a column that is no key (sqlite.org/lang_select.html,
     * "Bare columns in an aggregate query").
     */
    override fun distinctItems(list: String, temporal: Boolean, numbers: Boolean, containers: Boolean): String {
        val number = "e.type IN ('integer', 'real')"
        val keys = if (!numbers) "${SqliteFunctions.CANONICAL}(${item("e")})"
        else "CASE WHEN $number THEN NULL ${keyedContainer("e.value", "e.type")} ELSE ${SqliteFunctions.CANONICAL}(${item("e")}) END, CASE WHEN $number THEN e.value END"
        return "(SELECT json_group_array(json(d.item) ORDER BY d.first) FROM (SELECT min(${itemNo("e")}) AS first, ${item("e")} AS item " +
            "FROM ${elements(list, "e")} GROUP BY $keys" +
            "${bareNaN(item("e"))?.let { ", CASE WHEN $it THEN ${itemNo("e")} END" }.orEmpty()}) d)"
    }

    /** Each item read at its place: `json_each` is no table a join can look a place up in, so a join reads it whole for each. */
    override fun firstOfEach(list: String, identities: String) =
        "(SELECT json_group_array(json($list -> ('\$[' || f.first || ']')) ORDER BY f.first) " +
            "FROM (SELECT min(e.key) AS first FROM ${elements(identities, "e")} GROUP BY ${SqliteFunctions.CANONICAL}(${item("e")})" +
            "${bareNaN(item("e"))?.let { ", CASE WHEN $it THEN ${itemNo("e")} END" }.orEmpty()}) f)"

    /** The first of the values in order, the nulls left out: SQLite's `min` and `max` order no JSON. */
    override fun extreme(value: String, min: Boolean, key: String?): String {
        val direction = if (min) "ASC" else "DESC"
        // A tag's sort key in its kind's rank, so a value of any other kind reads no tag (see [openSortKey]).
        val order = if (key != null) "${kindOrder(value)} $direction, $key $direction" else
            "CASE ${typeOf(value)} WHEN 'object' THEN ${tagRank(value, "'1'") { "'2~$it' || COALESCE(${tagKey(value)}, ${tagText(value)})" }} WHEN 'array' THEN '2' WHEN 'string' THEN '3' " +
                "WHEN 'boolean' THEN '4' WHEN 'number' THEN '5' END $direction, " +
                // A list by its items, as [sortKey] orders one, not as its text, which put [3] after [10] (drivine4j#271).
                "CASE WHEN ${typeOf(value)} = 'array' THEN ${SqliteFunctions.SORT_KEY}($value) ELSE ($value ->> '$') END $direction"
        return "(json_group_array(json($value) ORDER BY $order) FILTER (WHERE NOT ${isJsonNull(value)}) -> 0)"
    }

    override fun idTokens(ids: String, key: String) = shared(ids) { (x) ->
        "CASE WHEN $x IS NOT NULL THEN (SELECT json_group_array(CASE WHEN t.type = 'null' THEN json('null') ELSE json_object(${literal(key)}, t.value) END ORDER BY t.key) FROM json_each($x) t) END"
    }

    override fun add(a: String, b: String, given: Pair<Any?, Any?>, truths: Boolean) = "${SqliteFunctions.ADD}($a, $b)"

    /** `%` of two whole numbers, and of any other two `mod`, which keeps the fraction: SQLite's `%` takes whole numbers alone. */
    override fun modulo(a: String, b: String) = shared(a, b) { (x, y) -> "CASE WHEN typeof($x) = 'integer' AND typeof($y) = 'integer' THEN $x % $y ELSE mod($x, $y) END" }

    override fun startsWith(a: String, b: String) = shared(a, b) { (x, y) -> "CASE WHEN $x IS NOT NULL AND $y IS NOT NULL THEN substr($x, 1, length($y)) = $y END" }

    override fun endsWith(a: String, b: String) =
        shared(a, b) { (x, y) -> "CASE WHEN $x IS NOT NULL AND $y IS NOT NULL THEN ($y = '' OR substr($x, -length($y)) = $y) END" }

    override fun containsText(a: String, b: String) = "(instr($a, $b) > 0)"

    override fun function(name: String, json: String): String? = when (name) {
        "keys" -> shared(json) { (x) -> keysOrFailure(x, typeOf(x), "(SELECT json_group_array(u.k ORDER BY u.k) FROM (SELECT ${unescapedKey("k.key")} AS k FROM json_each($x) k) u)") }
        "size" -> shared(json) { (x) -> "CASE json_type($x) WHEN 'array' THEN json_quote(json_array_length($x)) WHEN 'text' THEN json_quote(length($x ->> '$')) END" }
        "tolower" -> scalar("${SqliteFunctions.LOWER}(${text(json)})")
        "toupper" -> scalar("${SqliteFunctions.UPPER}(${text(json)})")
        "trim" -> scalar("trim(${text(json)}, $WHITESPACE)")
        // A string is itself; anything else is the text of its JSON.
        "tostring" -> shared(json) { (x) ->
            (if (nonFinite) "CASE WHEN ${isNaN(x)} THEN '\"NaN\"' ELSE " else "") +
            "CASE json_type($x) WHEN 'text' THEN $x WHEN 'null' THEN NULL WHEN 'real' THEN json_quote(${SqliteFunctions.FLOAT_TEXT}($x ->> '$')) ELSE json_quote('' || $x) END" + if (nonFinite) " END" else ""
        }
        // NaN, where the statement is given it, as Java casts it to a long, as Neo4j does: 0. An infinity is cast so already.
        "tointeger" -> shared(json) { (x) ->
            (if (nonFinite) "CASE WHEN ${isNaN(x)} THEN '0' ELSE " else "") +
            "CASE json_type($x) WHEN 'integer' THEN $x WHEN 'real' THEN json_quote(CAST($x ->> '$' AS INTEGER)) WHEN 'true' THEN '1' WHEN 'false' THEN '0' " +
                "WHEN 'text' THEN CASE WHEN ($x ->> '$') REGEXP ${literal(WHOLE_TEXT)} THEN json_quote(CAST(($x ->> '$') AS INTEGER)) " +
                "WHEN ($x ->> '$') REGEXP ${literal(DECIMAL_TEXT)} THEN json_quote(CAST(CAST(trim($x ->> '$') AS REAL) AS INTEGER)) " +
                "WHEN ($x ->> '$') REGEXP ${literal(CYPHER_NUMBER_TEXT)} THEN json_quote(${cypherInteger("($x ->> '$')")}) END END" +
                if (nonFinite) " END" else ""
        }
        // A text is read first as Java reads it, then as a number Cypher writes, as Neo4j reads it: see [textFloat].
        "tofloat" -> shared(json) { (x) ->
            (if (nonFinite) "CASE WHEN ${isNaN(x)} THEN $x ELSE " else "") +
            "CASE json_type($x) WHEN 'integer' THEN json_quote(CAST($x ->> '$' AS REAL)) WHEN 'real' THEN $x " +
                "WHEN 'text' THEN ${textFloat("($x ->> '$')")} END" + if (nonFinite) " END" else ""
        }
        "head" -> "($json -> 0)"
        "last" -> "($json -> -1)"
        "abs" -> scalar("abs(${number(json)})")
        else -> null
    }

    /**
     * `toFloat` of the text [text], as JSON, as Neo4j reads it: as Java's `Double.parseDouble` does, on the text with the
     * characters up to a space taken off its ends, and else as a number written in Cypher, with Cypher's spaces around it.
     *
     * - **A decimal**, with ASCII's spaces around it, is read by SQLite's `CAST`, which skips those and no others: a text
     *   with any other space before it `CAST` reads as 0.0 (drivine4j#693), so it is no decimal here.
     * - **A name of NaN or an infinity**, as Java writes it, is that float, where the statement may work one out (#545),
     *   with what Java takes off a text's ends around it ([JAVA_SPACE]), but no Unicode space, which leaves it no name.
     * - **A number Cypher writes**, with Cypher's spaces around it ([CYPHER_SPACE]), Unicode's among them, is read by `CAST`
     *   once those before it are taken off, which reads as far as the number goes: a float, past a double's range an
     *   infinity, or a whole number in a long's range ([CYPHER_NUMBER_TEXT]).
     *
     * Any other text is null, though Neo4j reads some of them (drivine4j#696). The decimal is matched first, so a text that
     * is one is read as cheaply as before.
     */
    private fun textFloat(text: String) =
        "CASE WHEN $text REGEXP ${literal(DECIMAL_TEXT)} THEN json_quote(CAST(trim($text) AS REAL)) " +
            (if (nonFinite) "WHEN $text REGEXP ${literal(NAN_TEXT)} THEN $NAN_JSON WHEN $text REGEXP ${literal(INFINITY_TEXT)} THEN json_quote($INFINITY) " +
                "WHEN $text REGEXP ${literal(NEGATIVE_INFINITY_TEXT)} THEN json_quote(-$INFINITY) " else "") +
            "WHEN $text REGEXP ${literal(CYPHER_NUMBER_TEXT)} THEN json_quote(CAST(ltrim($text, $CYPHER_SPACE_CHARS) AS REAL)) END"

    /**
     * `toInteger` of the text [text], a number Cypher writes with Cypher's spaces around it ([CYPHER_NUMBER_TEXT]), as SQL:
     * a whole number as itself, and a float cut to a whole number, as a decimal is, once the spaces before it, which `CAST`
     * reads as 0, are taken off, as [textFloat] takes them (drivine4j#693).
     */
    private fun cypherInteger(text: String) =
        "CASE WHEN $text GLOB '*[.eE]*' THEN CAST(CAST(ltrim($text, $CYPHER_SPACE_CHARS) AS REAL) AS INTEGER) ELSE CAST(ltrim($text, $CYPHER_SPACE_CHARS) AS INTEGER) END"

    override fun page(skip: String?, limit: String?) =
        if (skip == null && limit == null) emptyList() else listOf("LIMIT ${limit ?: "-1"}${skip?.let { " OFFSET $it" }.orEmpty()}")

    override fun ids(id: String) = "(',' || $id || ',')"

    override fun joinIds(lists: List<String>) = "(${lists.first()}${lists.drop(1).joinToString("") { " || substr($it, 2)" }})"

    override fun storeIds(json: String) = shared(json) { (ids) ->
        "CASE WHEN $ids IS NOT NULL THEN (SELECT ',' || COALESCE(group_concat(x.value, ',' ORDER BY x.key) || ',', '') FROM json_each($ids) x) END"
    }

    override val noIds = "','"

    override fun idIn(id: String, list: String) = "instr($list, ',' || $id || ',') > 0"

    override fun idsOverlap(a: String, b: String) = "EXISTS (SELECT 1 FROM ${idRows(a, "ov")} WHERE instr($b, ',' || ${rowId("ov")} || ',') > 0)"

    override fun idCount(list: String) = shared(list) { (l) -> "json_quote(length($l) - length(replace($l, ',', '')) - 1)" }

    override fun idRows(list: String, alias: String) = "json_each('[' || trim($list, ',') || ']') AS $alias"

    override fun rowId(alias: String) = "$alias.value"

    override fun rowOrd(alias: String) = "($alias.key + 1)"

    /**
     * A join SQLite may reorder: it reads `CROSS JOIN` as an order it must keep, so a step's two nodes would be scanned
     * pair by pair before its relationship was read (drivine4j#571). A `json_each` whose argument reads a source before
     * it is still read after that source, as its argument needs.
     */
    override fun crossJoin(source: String) = "JOIN $source ON TRUE"

    /**
     * The source after an `UNWIND`'s rows, or those a write left, joined with `CROSS JOIN`, so SQLite reads each row before
     * it. Joined as any other source, SQLite read the rows innermost, as a lookup by `json_each`'s argument looks cheap,
     * and scanned the nodes each `MATCH` after them reads around them: `UNWIND $rows AS row MATCH (a:Person {id: row.s})
     * MATCH (b:Person {id: row.d})` read nodes × nodes × rows, 78 s and 3 GB for 40 rows over 800 nodes (drivine#654),
     * where read row by row it took 0.09 s; the same `MATCH`es after a write of each row, 37 s against 0.08 s. Only the
     * source just after the rows is pinned so, and only where a condition reads both: SQLite then reads what follows after
     * them too, by its cost.
     */
    override fun rowsJoin(source: String) = "CROSS JOIN $source"

    /**
     * A relationship of either direction keeps its OR across the two directions here, which SQLite plans as a
     * `MULTI-INDEX OR`, probing the index on each end. Read both ways round, as on Postgres and Oracle (#570), SQLite
     * builds an index over all of it for each statement: at 20,000 nodes a walk from 20 of them took 59 ms, against
     * 9.5 ms with the OR, and a single step 66 ms against 30.
     */
    override val undirectedBothWays = false

    /**
     * A walk's step tests a relationship's one type as a range, `type BETWEEN 'T' AND 'T'`, which holds where `=` does.
     * SQLite plans a subquery in `json_each`'s argument, where a walk's rows are gathered ([lateral]), as one run many
     * times, and so built an automatic index for the step. It builds one only on columns tested with `=` or `IS`, and none
     * on an index's leftmost column, which `src` and `dst` are, so it keyed it on the type alone: each step read every
     * relationship of the type, and tested each against the ids the walk had taken, which grew cubically with a walk's
     * length (drivine4j#766). With no `=` to key one on, the step is read by the index on the end it is at and the type: a
     * walk of 2,000 hops along a chain took 69 ms, against 18.9 s, and a branching `*..6` 11 ms, against 1,780. That SQLite
     * keys no automatic index on a range is how its planner works (`termCanDriveIndex` in `where.c`), not a rule it
     * documents, so a library's test of the walk's plan is what notices it change.
     */
    override fun stepType(type: String, name: String) = "$type BETWEEN ${literal(name)} AND ${literal(name)}"

    /**
     * A JSON list of maps, a map for each row of [query], gathered in a subquery that may read the row it is in, and
     * joined as `json_each` gives its items: SQLite joins no lateral query. SQLite reads a `json_each` after the sources its
     * argument reads, so the plain join [crossJoin] gives keeps that order.
     */
    override fun lateral(query: String, name: String, optional: Boolean, columns: List<Pair<String, Boolean>>): String {
        val rows = gathered(query, name, columns)
        return if (optional) "LEFT JOIN $rows ON TRUE" else crossJoin(rows)
    }

    /**
     * The rows of [query], of the columns [columns], as `json_each` gives the JSON list of maps they are gathered in, named [name]:
     * see [lateral]. Past 50 columns, as for [jsonObject], the rest are set over the map of the first 50 (drivine4j#375).
     */
    private fun gathered(query: String, name: String, columns: List<Pair<String, Boolean>>): String {
        val entries = columns.map { (column, json) -> column to if (json) "json(q.$column)" else "q.$column" }
        val first = entries.take(MOST_ARGUMENTS / 2).joinToString(", ") { (column, value) -> "${literal(column)}, $value" }
        val map = setOver("json_object($first)", entries.drop(MOST_ARGUMENTS / 2))
        return "json_each((SELECT json_group_array($map) FROM (\n${indent(query)}\n) q)) AS $name"
    }

    /** JSON's null, which a column of SQL's null is in the map, as SQL's null again: a list of nodes that is null is not the list `[null]`. */
    override fun lateralColumn(name: String, column: String, json: Boolean) = if (json) "NULLIF($name.value -> '$.$column', 'null')" else "($name.value ->> '$.$column')"

    /**
     * A recursive query from the node walked from, which reads its row, its rows gathered as [lateral] gathers a query's:
     * each the node a walk reached, and the ids of the nodes and relationships it took to get there.
     */
    override fun walk(walk: Walk): Walked {
        val w = walk.step
        val (joins, reached, distinct) = steps(walk, "$w.nid")
        val eids = walk.hops.map { "${it.edge}.eid" }
        val conditions = eids.map { "instr($w.eids, ',' || $it || ',') = 0" } + distinct + listOfNotNull(walk.max?.let { "$w.depth < $it" }) + walk.conditions
        val text = listOf(
            "WITH RECURSIVE $w (nid, depth, nids, eids) AS (",
            "    SELECT ${walk.from}, 0, ',', ','",
            "    UNION ALL",
            // Walked backwards, each node it leaves goes first, so its nodes end with the one it started from.
            if (walk.backwards) "    SELECT ${reached.single()}, $w.depth + 1, ',' || $w.nid || $w.nids, ',' || ${eids.single()} || $w.eids"
            else "    SELECT ${reached.last()}, $w.depth + 1, $w.nids${reached.joinToString("") { " || $it || ','" }}, $w.eids${eids.joinToString("") { " || $it || ','" }}",
            "    FROM $w",
            joins.joinToString("\n") { "    $it" },
            "    WHERE ${conditions.joinToString(" AND ")}",
            ")",
            "SELECT nid, nids, eids FROM $w WHERE depth >= ${walk.min}",
        ).joinToString("\n")
        val name = walk.name
        val rows = gathered(text, name, listOf("nid" to false, "nids" to false, "eids" to false))
        return Walked(rows, "${lateralColumn(name, "nid", json = false)} = ${walk.to}", lateralColumn(name, "eids", json = false), lateralColumn(name, "nids", json = false))
    }

    override fun nodeJson(node: Value.Node) =
        "CASE WHEN ${node.nid} IS NOT NULL THEN CASE WHEN ${node.stamp} IS NULL THEN ${node.props} ELSE json_set(${node.props}, ${path(Stamps.PROPERTY)}, ${node.stamp}) END END"

    /** A recursive query, a row for each item taken, that reads the row it is in, as SQLite's may. */
    override fun reduce(
        name: String,
        initial: String,
        list: String,
        step: (accumulator: String, item: String) -> String,
        context: () -> String,
        contextStep: (accumulator: String, item: String, context: String) -> String,
    ): String = shared(list) { (items) ->
        val text = listOf(
            "WITH RECURSIVE $name (i, acc) AS (",
            "    SELECT 0, $initial",
            "    UNION ALL",
            "    SELECT $name.i + 1, ${step("$name.acc", "($items -> $name.i)")} FROM $name WHERE $name.i < json_array_length($items)",
            ")",
            "SELECT acc FROM $name ORDER BY i DESC LIMIT 1",
        ).joinToString("\n")
        "CASE WHEN json_type($items) = 'array' THEN (\n${indent(text)}\n) END"
    }

    /** A recursive query, a row for each number: SQLite's `generate_series` is an extension its build leaves out. */
    override fun range(from: String, to: String, step: String) = shared(from, to, step) { (first, last, by) ->
        val within = { g: String -> "CASE WHEN $by > 0 THEN $g <= CAST($last AS INTEGER) ELSE $g >= CAST($last AS INTEGER) END" }
        val text = listOf(
            "WITH RECURSIVE r (g, o) AS (",
            "    SELECT CAST($first AS INTEGER), 1",
            "    UNION ALL",
            "    SELECT r.g + CAST($by AS INTEGER), r.o + 1 FROM r WHERE ${within("r.g + CAST($by AS INTEGER)")}",
            ")",
            "SELECT json_group_array(r.g ORDER BY r.o) FROM r WHERE ${within("r.g")}",
        ).joinToString("\n")
        // A step of 0 would never end, and Cypher refuses it.
        "CASE WHEN CAST($by AS INTEGER) <> 0 THEN (\n${indent(text)}\n) END"
    }

    override val rowNumber = "ROW_NUMBER() OVER ()"

    override fun uuid() = "${SqliteFunctions.UUID}()"

    /** Materialized, as SQLite otherwise flattens the query into the one that reads it, and makes a `randomUUID()` again for each read. */
    override fun once(query: String) = "WITH once AS MATERIALIZED (\n${indent(query)}\n)\nSELECT * FROM once"

    /**
     * By Java's `Math`, as Neo4j works these out: see [org.drivine.backend.sqlite.SqliteMathFunction]. SQLite's own give
     * null where Neo4j gives NaN or negative infinity.
     */
    override fun math(name: String, numbers: List<String>) = "${SqliteFunctions.MATH}(${literal(name)}, ${numbers.joinToString(", ")})"

    /** In decimal, as Neo4j rounds: see [org.drivine.backend.sqlite.SqliteRoundFunction]. SQLite's numbers are binary, and 2.345 is below 2.345 there. */
    override fun roundTo(number: String, precision: String, mode: RoundingMode) = "${SqliteFunctions.ROUND}($number, $precision, ${literal(mode.name)})"

    /**
     * Half up, as Neo4j rounds by two arguments, by Drivine's function as a mode rounds: SQLite's `ROUND` keeps no more
     * than 15 places of a fraction, so 1.0E-100 to 120 places would be 0.
     */
    override fun roundPlaces(number: String, precision: String) = roundTo(number, precision, RoundingMode.HALF_UP)

    /** Half toward +infinity, by Drivine's function as a mode rounds: half up above 0, half down below. */
    override fun roundWhole(number: String) = shared(number) { (n) ->
        "CASE WHEN $n < 0 THEN ${roundTo(n, "0", RoundingMode.HALF_DOWN)} ELSE ${roundTo(n, "0", RoundingMode.HALF_UP)} END"
    }

    override fun rightText(text: String, count: String) = shared(text, count) { (t, n) ->
        "CASE WHEN $t IS NULL OR $n IS NULL THEN NULL WHEN $n >= length($t) THEN $t WHEN $n > 0 THEN substr($t, -$n) ELSE '' END"
    }

    override val temporalSql = SqliteTemporalSql(sharedList)

    /** The host function of temporal arithmetic each library registers on its connections (HOST_VERSION 2): see [storedArithmetic]. */
    override fun storedArithmetic(operator: String, x: String, y: String) = "${TemporalArithmeticFunction.HOST}('$operator', $x, $y)"

    /**
     * A list's text, as `toString()` writes it, by the host function each library registers (`HostFunctions.listText`), which
     * writes it as the compiler's own text of a list does on the other stores: written out where it is read, it cost every
     * `toString()` of a property some 8,000 characters (drivine-cypher-spec#346).
     */
    override fun storedListText(x: String) = "${SqliteFunctions.LIST_TEXT}($x)"

    /** SQLite's own type of the JSON, which names a list as Cypher does: no need of [typeOf]'s renaming of the others. */
    override fun isArray(json: String) = "json_type($json) = 'array'"

    /**
     * A duration scaled by a number, by the host function too: SQLite's SQL works its parts out in doubles, which left a tail of
     * a nanosecond or two in its seconds (`P1Y / 2.5` was `…16.800000002S`), where the host function works them out in decimals
     * as Postgres and Oracle do (drivine-cypher-spec#262). The duration is given as its tag, the number as SQL's; null where
     * either is.
     */
    override fun scaled(operator: String, duration: String, number: String) =
        "(${storedArithmetic(operator, tagged(Temporal.DURATION, duration).sql, number)} ->> '\$.v')"

    /**
     * Two durations added or taken one from the other, by the host function too: SQLite's SQL adds their parts in doubles, which
     * lost a nanosecond beside seconds as many as ten thousand years of hours hold (`PT87660000H + PT0.000000001S` was
     * `PT87660000H`), where the host function adds them in decimals as Postgres and Oracle do (drivine-cypher-spec#275).
     */
    override fun summed(a: String, b: String, sign: Int) =
        "(${storedArithmetic(if (sign < 0) "-" else "+", tagged(Temporal.DURATION, a).sql, tagged(Temporal.DURATION, b).sql)} ->> '\$.v')"

    /**
     * The whole of the text matches, as `=~` asks: `REGEXP` finds a match anywhere. It ends at `\z`, the text's end,
     * where Java's `$` would match before a line break that ends the text too.
     */
    override fun matches(text: String, pattern: String) = "($text REGEXP (${literal(MATCHES_BEFORE)} || $pattern || ${literal(MATCHES_AFTER)}))"

    override fun holdsBackreference(text: String) = "($text REGEXP ${literal(Patterns.BACKREFERENCE)})"

    override fun split(text: String, separator: String) = "${SqliteFunctions.SPLIT}($text, $separator)"

    /** A null text is cut into no characters, and an empty one into itself, so the empty text is asked for first. */
    override fun spaced(text: String, replacement: String) = shared(text, replacement) { (t, r) ->
        scalar("CASE WHEN $t = '' THEN $r ELSE (SELECT $r || group_concat(cut.value || $r, '') FROM json_each(${characters(t)}) AS cut) END")
    }

    override fun reverseText(text: String) = "${SqliteFunctions.REVERSE}($text)"

    /**
     * The procedure's steps carried out one by one by the function Drivine registers on each connection, under a savepoint
     * of its own, so the statement is applied whole or not at all (see `SqliteCypherFunction`): SQLite has no procedural
     * language. The steps are given as JSON, each with its SQL, in which each variable of the procedure it reads is a
     * numbered parameter, `?1`, and the variables bound to them in turn. The rows it returns are JSON's, in a list.
     *
     * The steps are written into the statement, as a literal, unless that makes it longer than SQLite takes: then they are
     * bound, at [PROGRAM] (drivine4j#427). The function reads the same text either way.
     */
    override fun procedure(program: List<ProcedureStep>): String {
        val steps = CypherJson.writeValueAsString(mapOf("steps" to program.map(::step)), encoder = encoder)
        val c = "cy"
        fun called(steps: String) = "SELECT ${item(c)} AS result FROM json_each(${SqliteFunctions.CYPHER}($steps, \$${Parameters.OBJECT})) AS $c ORDER BY $c.key"
        val written = called(literal(steps))
        if (JavaText.utf8(written).size <= MOST_STATEMENT_BYTES - HOST_ADDS) return written
        boundSteps = steps
        return called("\$$PROGRAM")
    }

    /** The steps [procedure] binds, where it binds them, which [finished] binds at [PROGRAM]. */
    private var boundSteps: String? = null

    override fun finished(compiled: CompiledCypher): CompiledCypher {
        val steps = boundSteps ?: return compiled
        boundSteps = null
        return compiled.copy(parameters = compiled.parameters + (PROGRAM to steps))
    }

    /** [step] as the function that carries it out reads it. */
    private fun step(step: ProcedureStep): Map<String, Any?> = when (step) {
        is ProcedureStep.Select -> sql("select", "SELECT ${step.expression}${step.from}") + ("variable" to step.variable)
        is ProcedureStep.Let -> sql("select", "SELECT ${step.expression}") + ("variable" to step.variable)
        is ProcedureStep.Loop -> sql("loop", step.query) + mapOf("record" to "${step.record}.item", "body" to step.body.map(::step))
        is ProcedureStep.If -> sql("if", "SELECT CASE WHEN ${step.condition} THEN 1 ELSE 0 END") + ("body" to step.body.map(::step))
        is ProcedureStep.Raise -> mapOf("op" to "raise", "message" to step.message)
        is ProcedureStep.Execute -> sql("execute", step.statement) + ("variable" to step.into)
        is ProcedureStep.Kept -> mapOf("op" to "kept", "variable" to step.list)
        is ProcedureStep.Keep -> sql("keep", "SELECT ${step.item}") + ("variable" to step.list)
        is ProcedureStep.Return -> sql("return", step.query)
    }

    /** The function keeps the rows in a list of its own, and binds it as the JSON list it is where a step reads it: see `SqliteCypherFunction`. */
    override fun keptRows(list: String) = list

    /** The step [op] of the SQL [sql], each variable it reads a numbered parameter, and the variables, in the parameters' order. */
    private fun sql(op: String, sql: String): Map<String, Any?> {
        val variables = mutableListOf<String>()
        val written = StringBuilder(sql.length)
        var i = 0
        while (i < sql.length) {
            val c = sql[i]
            when {
                // A literal or a quoted name is read past whole: a text may hold what reads as a variable.
                c == '\'' || c == '"' -> {
                    var end = i + 1
                    while (end < sql.length) {
                        if (sql[end] != c) end++ else if (end + 1 < sql.length && sql[end + 1] == c) end += 2 else break
                    }
                    written.append(sql, i, minOf(end + 1, sql.length))
                    i = end + 1
                }
                (c.isLetter() || c == '_') && (i == 0 || !(sql[i - 1].isLetterOrDigit() || sql[i - 1] == '_' || sql[i - 1] == '.')) -> {
                    var end = i
                    while (end < sql.length && (sql[end].isLetterOrDigit() || sql[end] == '_')) end++
                    var name = sql.substring(i, end)
                    if (name in RECORDS && sql.startsWith(".item", end) && (end + 5 >= sql.length || !(sql[end + 5].isLetterOrDigit() || sql[end + 5] == '_'))) {
                        name += ".item"
                        end += 5
                    }
                    if (name in VARIABLES || name in RECORDS.map { "$it.item" }) {
                        if (name !in variables) variables += name
                        written.append('?').append(variables.indexOf(name) + 1)
                    } else {
                        written.append(name)
                    }
                    i = end
                }
                else -> written.append(c).also { i++ }
            }
        }
        return mapOf("op" to op, "sql" to written.toString(), "variables" to variables)
    }

    override fun idOf(json: String, key: String?) = "CAST($json ->> ${key?.let(::path) ?: "'$'"} AS INTEGER)"

    override fun appended(list: String, item: String) = "json_insert($list, '$[#]', json($item))"

    /** A merge patch onto an empty map leaves out each entry whose value is null. */
    override fun stripNulls(json: String) = "json_patch('{}', ${finite(json)})"

    override fun merged(props: String, map: String) = "json_patch($props, ${finite(map)})"

    /**
     * The JSON map [json], which a statement writes, failing where it holds NaN: worked out from an infinity given or stored
     * (`${'$'}i - ${'$'}i`, `n.inf + n.negative`), it is the map the class writes for it, which the store would keep in its place.
     */
    private fun finite(json: String) = shared(json) { (x) ->
        "CASE WHEN instr($x, $NAN_JSON) > 0 THEN ${SqliteFunctions.FAIL}(${literal(NAN_WRITTEN)}) ELSE $x END"
    }

    override fun withoutLabel(labels: String, label: String) =
        "(SELECT json_group_array(l.value ORDER BY l.key) FROM json_each($labels) l WHERE l.value <> ${literal(label)})"

    /** The path of the key [key] of a map, as SQLite's JSON functions read one: a key of any characters, in quotes. */
    private fun path(key: String) = literal("$.${SqliteSql.quoted(key)}")

    internal companion object {
        /**
         * The most bytes of a statement SQLite takes, `SQLITE_LIMIT_SQL_LENGTH`, on a connection xerial's sqlite-jdbc opens
         * (3.53.2.1): it refuses a longer one with SQLITE_TOOBIG, "statement too long". The sqlite3 shell's and Python's take 1,000,000,000.
         */
        const val MOST_STATEMENT_BYTES = 1_000_000

        /**
         * The bytes a host may add to a statement before it runs it, which [procedure] leaves room for: drivine4j writes
         * `/* drivine:json */` and a line break before it, and `?` for each marker, 9 bytes more in all. SQLite counts the
         * bytes it is given, with no terminator, and refuses only past its limit.
         */
        const val HOST_ADDS = 1_000

        /** The marker a procedure's steps are bound at where they would make the statement too long: see [procedure]. */
        const val PROGRAM = "_cy_program"

        /** The variables of a procedure: see [SqlCypherCompiler.ROWS] and the rest. */
        val VARIABLES = setOf(PARAMS, ROWS, OUT, ROW, VALUE, ID, COUNT, FOUND) + (1..NESTING).flatMap { listOf("$SAVED$it", "$GATHERED$it", "$CALLER$it", "$RETURNED$it") }

        /** The records of a procedure's loops, whose `item` a step reads. */
        val RECORDS = setOf(RECORD, MATCHED)

        /**
         * ASCII's spaces, tab to CR and the space, the only ones SQLite's `CAST` to a number skips. Written out, as `\s` is
         * each host's: on drivine4j's, Unicode's spaces too (drivine4j#693).
         */
        const val ASCII_SPACE = """[\t\n\x0B\f\r ]"""

        /**
         * A decimal, with ASCII's spaces around it: a text SQLite's `CAST` reads as Java's `Double.parseDouble` does. Each of
         * these patterns ends at `\z`, the text's end, as [matches] does: Java's `$` matches before a line break that ends the
         * text too, and JavaScript's does not.
         */
        const val DECIMAL_TEXT = """^$ASCII_SPACE*[+-]?([0-9]+\.?[0-9]*|\.[0-9]+)([eE][+-]?[0-9]+)?$ASCII_SPACE*\z"""

        /** What [matches] puts around a pattern, so it matches the whole text, to its end: `^(?:` and `)\z`. */
        const val MATCHES_BEFORE = "^(?:"
        const val MATCHES_AFTER = ")\\z"

        /** A whole number, with ASCII's spaces around it, which `CAST` reads as itself, as Neo4j's `toInteger` does. */
        const val WHOLE_TEXT = """^$ASCII_SPACE*[+-]?[0-9]+$ASCII_SPACE*\z"""

        /** What Java's `String.trim` takes off a text's ends, U+0000 to the space, around a name of NaN or an infinity. */
        const val JAVA_SPACE = """[\x00-\x20]"""

        /** The names of NaN and the infinities, as [SqlCypherCompiler.NAN_NAME] and the others, with [JAVA_SPACE] around them. */
        val NAN_TEXT = javaName(NAN_NAME)
        val INFINITY_TEXT = javaName(INFINITY_NAME)
        val NEGATIVE_INFINITY_TEXT = javaName(NEGATIVE_INFINITY_NAME)

        private fun javaName(name: String) = name.replace("""\s""", JAVA_SPACE).removeSuffix("$") + """\z"""

        /** [CYPHER_SPACES] as SQL text, the characters `trim` takes off. */
        val CYPHER_SPACE_CHARS = "char(${CYPHER_SPACES.flatten().joinToString(", ")})"

        /** [cypherNumberText] ending in `\z`, which reads alike in each library's host, where `$` does not (drivine4j#693). */
        val CYPHER_NUMBER_TEXT = cypherNumberText("\\z")

        /** The characters `trim` takes off a text's ends, as Cypher's does: SQLite's own takes spaces alone. */
        const val WHITESPACE = "char(32, 9, 10, 11, 12, 13)"

        /** An infinity, as SQLite reads the number its JSON writes for one. */
        const val INFINITY = SqliteCypherValues.INFINITY

        /** Why a number divided or taken % by an integer zero fails, in Neo4j's words: see [byIntegerZero]. */
        const val BY_ZERO = "/ by zero"

        /** What fails the statement where a number is divided or taken % by an integer zero: see [byIntegerZero]. */
        val BY_ZERO_FAILS = "${SqliteFunctions.FAIL}(${literal(BY_ZERO)})"

        /** Why a statement that writes NaN it works out fails: see [finite]. */
        const val NAN_WRITTEN = "A statement that writes works out NaN, which SQLite's JSON holds as no number: it would store another value in its place."

        /** NaN, as a statement given it writes it, as SQL: see the class. */
        val NAN_JSON = literal(SqliteCypherValues.write(SqliteCypherValues.NAN))
    }
}
