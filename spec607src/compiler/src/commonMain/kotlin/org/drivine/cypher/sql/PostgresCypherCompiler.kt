package org.drivine.cypher.sql

import org.drivine.cypher.store.ValueLayout
import org.drivine.DrivineInternalApi
import org.drivine.cypher.CompilerException
import org.drivine.cypher.ast.RelationshipPattern
import org.drivine.cypher.json.CypherEncoder
import org.drivine.cypher.json.CypherJson
import org.drivine.cypher.store.PostgresSql
import org.drivine.cypher.store.StoreValues
import org.drivine.cypher.api.Store
import org.drivine.cypher.store.ddl.PostgresDdl
import org.drivine.cypher.store.Stamps
import com.ionspin.kotlin.bignum.decimal.BigDecimal
import org.drivine.cypher.json.sha256
import org.drivine.cypher.store.schema.SqlText

/**
 * Compiles a Cypher statement to SQL over a graph's tables on Postgres: see [SqlCypherCompiler].
 *
 * A value is `jsonb`, which compares, groups and orders as JSON. A map or a list the statement builds is
 * `json`, which keeps its keys in the order written, and is cast to `jsonb` where it is compared. A list
 * of ids is an array of `bigint`. A statement that writes carries its rows as `jsonb`, so a map carried
 * past a write has its keys in `jsonb`'s order.
 *
 * `jsonb` holds no NaN and no infinity. A statement given one ([nonFinite]) writes each as a number past any double's, which no
 * double is equal to: an infinity as [INFINITY], just past [INFINITE], and NaN as [NOT_A_NUMBER], past that.
 * So they are numbers, and order as Cypher orders them, NaN after the infinity; they are read as `numeric`'s NaN and infinities,
 * which arithmetic keeps, and a result that is one is written back so ([scalar]). NaN is equal to nothing and ordered with
 * nothing, and each is written as Java writes it ([asText]). The rows give each back as the double it is (see
 * [org.drivine.mapper.JdbcResultMapper]). A statement that writes refuses them, as the store would keep that number in their place.
 */
class PostgresCypherCompiler(graph: String, encoder: CypherEncoder?) : SqlCypherCompiler(graph, encoder) {

    override val searchStore = org.drivine.cypher.api.SearchStore.POSTGRES

    // The constructor drivine4j's compiler had, kept so that what was compiled against it still links.
    constructor(graph: String) : this(graph, null)

    override fun literalJson(value: Any?) = "CAST(${literal(parameterText(value))} AS jsonb)"

    override fun parameterJson(marker: String, text: String?) = "CAST($marker AS jsonb)"

    /** A constant literal bound as a parameter is read as the `json` it compiles to, which keeps its keys' order. */
    override fun literalParameterJson(marker: String, text: String?) = "CAST($marker AS json)"

    /** A procedure reads its parameters, the literals it binds among them, from `jsonb`, which orders keys its own way. */
    override val procedureLiteralsOrdered = false

    /**
     * [value] as JSON text, as the store layout holds it ([StoreValues.text], which a library's save writes too, but not widened:
     * a list the statement stores is widened as it writes it, #377): each float
     * in it that is a whole number written out in full with a fraction, `10000000.0`, which `jsonb` keeps a float. NaN and
     * the infinities are the numbers that stand for them (see the class), which a statement that writes refuses first.
     */
    override fun parameterText(value: Any?): String = StoreValues.postgres(value, encoder)

    override fun parameterCount(marker: String) = "CAST($marker AS bigint)"

    override fun comparable(value: Value.Json) = if (value.ordered) "CAST(${value.sql} AS jsonb)" else value.sql

    override fun orderedJson(json: String) = "CAST($json AS json)"

    /**
     * Where the statement is given NaN or an infinity, a `numeric` or a `double precision` that is one, which `to_jsonb` writes as
     * a text, `"NaN"`, as the number that stands for it: see the class.
     */
    override fun scalar(sql: String) = if (!nonFinite) "to_jsonb($sql)" else shared(sql) { (s) ->
        "CASE WHEN pg_typeof($s) IN ('numeric'::regtype, 'double precision'::regtype) AND jsonb_typeof(to_jsonb($s)) = 'string' " +
            "THEN CASE to_jsonb($s) #>> '{}' WHEN 'NaN' THEN $NOT_A_NUMBER_JSON WHEN 'Infinity' THEN $INFINITY_JSON ELSE $NEGATIVE_INFINITY_JSON END " +
            "ELSE to_jsonb($s) END"
    }

    override fun typeOf(json: String) = "jsonb_typeof($json)"

    override fun isJsonNull(json: String) = "COALESCE(jsonb_typeof($json), 'null') = 'null'"

    override fun nullIfJsonNull(json: String) = "NULLIF($json, 'null'::jsonb)"

    /** Where the statement is given NaN or an infinity, a number past any double's is `numeric`'s NaN or infinity: see the class. */
    override fun number(json: String) = shared(json) { (x) ->
        val read = "CAST($x #>> '{}' AS numeric)"
        if (!nonFinite) "CASE WHEN jsonb_typeof($x) = 'number' THEN $read END"
        else "CASE WHEN jsonb_typeof($x) = 'number' THEN CASE WHEN $x = $NOT_A_NUMBER_JSON THEN 'NaN'::numeric " +
            "WHEN $x >= '$INFINITE'::jsonb THEN 'Infinity'::numeric WHEN $x <= '-$INFINITE'::jsonb THEN '-Infinity'::numeric ELSE $read END END"
    }

    /** By its JSON type alone: NaN and the infinities, as a statement given one writes them, are JSON numbers too ([number]). */
    override fun notNumber(json: String) = "COALESCE(jsonb_typeof($json), 'null') NOT IN ('null', 'number')"

    /** Whether the JSON [json] is NaN, as a statement given one writes it: see the class. */
    private fun isNaN(json: String) = "($json = $NOT_A_NUMBER_JSON)"

    /** Only where the statement is given or works out NaN or an infinity ([nonFinite]): Postgres's JSON holds none. */
    override fun nanOf(json: String) = if (nonFinite) isNaN(json) else null

    /** A number past any double's, which stands for an infinity, or for NaN, which [nanOf] reads first: see the class. */
    override fun infiniteOf(json: String) =
        if (nonFinite) "(jsonb_typeof($json) = 'number' AND ($json >= '$INFINITE'::jsonb OR $json <= '-$INFINITE'::jsonb))" else null

    /** Whether the JSON [json] is or holds NaN, at any depth, as a statement given one writes it: see the class. */
    private fun holdsNaN(json: String) = "jsonb_path_exists($json, '\$.** ? (@ == \$n)', jsonb_build_object('n', $NOT_A_NUMBER_JSON))"

    /** Only where the statement is given or works out NaN or an infinity ([nonFinite]): Postgres's JSON holds no NaN. */
    override fun bareNaN(json: String) = if (nonFinite) isNaN(json) else null

    /** Postgres joins `x IN list` of a list read again as a semi-join, by its equality of JSON, which hashes alike what is equal. */
    override val rereadsOneRowLists get() = true

    /**
     * Equal as Cypher compares them: each as its [exactJson], equal as JSON, which compares the `numeric`s exactly; and where
     * the statement is given NaN or an infinity, holding no NaN, which is equal to nothing.
     */
    override fun jsonEquals(x: String, y: String): String {
        // Beside a literal that is no whole number past 2^53, JSON's equality is Cypher's: no float is stored beside it as another number.
        if (!pastExactLiteral(x) || !pastExactLiteral(y)) return plainEquals(x, y)
        return shared(x, y) { (a, b) ->
            val exact = plainEquals(exactJson(a), exactJson(b), a)
            // A property's JSON is one of the other's two spellings wherever the two are equal: the index of it answers that, where
            // it answers no comparison of the property's exactJson.
            val (property, other) = (if (SqlText.arrowRead(a) != null) a to b else b to a).takeIf { SqlText.arrowRead(it.first) != null } ?: return@shared exact
            "($property IN ($other, ${otherSpelling(other)}) AND $exact)"
        }
    }

    /**
     * Whether [json] may be a whole number past 2^53 ([exactJson]): any value but a literal ([literalJson]) that isn't one.
     */
    private fun pastExactLiteral(json: String): Boolean {
        val text = LITERAL_JSON.matchEntire(json)?.groupValues?.get(1)?.replace("''", "'") ?: return true
        val value = runCatching { CypherJson.readTree(text) }.getOrNull() ?: return true
        val d = value.doubleValue()
        return value.isNumber && (value.isIntegralNumber || d == kotlin.math.floor(d)) && kotlin.math.abs(d) >= EXACT_DOUBLES
    }

    /** Equal as JSON, and where the statement is given NaN or an infinity, [nan] holding none: see [jsonEquals]. */
    private fun plainEquals(x: String, y: String, nan: String = x) = if (!nonFinite) "$x = $y" else "($x = $y AND NOT ${holdsNaN(nan)})"

    /**
     * As [jsonEquals] where the value given is a whole number past 2^53, which a float may be stored beside as another
     * `numeric` ([exactJson]); as JSON beside any other, which is equal to such a float only where JSON finds it so. Where the
     * value given is or holds NaN or an infinity, no other is equal to NaN as JSON.
     */
    override fun givenEquals(x: String, y: String, given: Any) = when {
        pastExactDoubles(given) -> jsonEquals(x, y)
        !nonFinite || !holdsNonFinite(given, encoder) -> super.givenEquals(x, y, given)
        else -> plainEquals(x, y)
    }

    /** As [givenEquals]: JSON's equality, unless [given] is a whole number past 2^53. */
    override fun givenMemberEquals(item: String, value: String, given: Any) = givenEquals(item, value, given)

    /** Two integers the statement makes are equal as JSON, which compares them exactly: neither is a float ([exactJson]). */
    override fun integerEquals(x: String, y: String, otherwise: () -> String) = "$x = $y"

    /** Beside a text or a truth value the statement makes or is given, as JSON: neither is a number ([exactJson]). */
    override fun numberlessEquals(x: String, y: String) = plainEquals(x, y)

    /** As JSON, unless an item is a whole number past 2^53: see [givenEquals]. */
    override fun givenItemEquals(item: String, value: String, items: List<Any?>) =
        if (items.any(::pastExactDoubles)) jsonEquals(item, value) else plainEquals(item, value)

    /** As JSON, unless an item is a whole number past 2^53: see [givenEquals]. */
    override fun writtenItemEquals(item: String, value: String, items: List<Any?>) =
        if (items.any(::pastExactDoubles)) jsonEquals(item, value) else plainEquals(item, value)

    /**
     * The JSON [json] as Cypher compares it with `=`: a float that is a whole number past 2^53 as the integer it is, any other
     * value as it is. Postgres holds a float as its double's shortest decimal, `1152921504606847000.0` for 2^60, which is
     * 1152921504606846976: so the integer 2^60 was not equal to it, and the integer 1152921504606847000 was, where Neo4j finds
     * the first equal and the second not (drivine-cypher-spec#595). Neo4j compares an integer with a float past 2^53 as the
     * long it casts the float to, exactly, and the cast saturates at 2^63: the float 2^63, whose shortest decimal is
     * 9223372036854776000, is Long max, and -2^63 Long min; a float past them is equal to no integer, and stays itself. Below
     * 2^53 every whole float's decimal is the integer it is, and no other float is equal to an integer. A float is a number
     * with a point ([integral]); each test is a `CASE` of its own, as SQL takes an `AND`'s sides in no order, and a text cast
     * to a number fails.
     */
    private fun exactJson(json: String) = shared(json) { (x) ->
        val n = "CAST($x #>> '{}' AS numeric)"
        "CASE WHEN jsonb_typeof($x) = 'number' AND ($x #>> '{}') !~ '^-?[0-9]+$' THEN CASE WHEN abs($n) < $EXACT_DOUBLES THEN $x " +
            "WHEN $n = $FLOAT_2_63 THEN '$LONG_MAX'::jsonb WHEN $n = -$FLOAT_2_63 THEN '$LONG_MIN'::jsonb " +
            "WHEN abs($n) >= $TWO_TO_63 THEN $x ELSE to_jsonb(CAST(CAST($n AS float8) AS bigint)) END ELSE $x END"
    }

    /**
     * The other way the JSON [json] may be held beside an integer or a float Cypher finds equal to it: an integer past 2^53 as
     * the float it rounds to is written ([exactJson]), a float as [exactJson] gives it; any other value as it is. So an index
     * of the JSON finds both, `IN` the two.
     */
    private fun otherSpelling(json: String) = shared(json) { (x) ->
        val n = "CAST($x #>> '{}' AS numeric)"
        "CASE WHEN jsonb_typeof($x) = 'number' AND ($x #>> '{}') ~ '^-?[0-9]+$' THEN CASE WHEN abs($n) >= $EXACT_DOUBLES AND abs($n) <= $TWO_TO_63 " +
            "THEN to_jsonb(CAST(CAST(CAST($n AS float8) AS text) AS numeric)) ELSE $x END ELSE ${exactJson(x)} END"
    }

    /** Whether [given] is a whole number from 2^53 on, either sign, an integer or a float: see [exactJson]. */
    private fun pastExactDoubles(given: Any?): Boolean = when (given) {
        is Long -> given >= EXACT_DOUBLES || given <= -EXACT_DOUBLES
        is Int, is Short, is Byte -> false
        is Double -> given.isFinite() && given == kotlin.math.floor(given) && kotlin.math.abs(given) >= EXACT_DOUBLES
        else -> false
    }

    override fun integral(json: String) = shared(json) { (x) -> "(jsonb_typeof($x) = 'number' AND ($x #>> '{}') ~ '^-?[0-9]+$')" }

    override fun text(json: String) = shared(json) { (x) -> "CASE WHEN jsonb_typeof($x) = 'string' THEN $x #>> '{}' END" }

    /** Of the type `text`, which a function of any type, `to_jsonb` among them, takes as it takes a text read. */
    override fun textLiteralOf(text: String) = "CAST(${literal(text)} AS text)"

    override fun tagKind(json: String) = "($json ->> '\$t')"

    override fun tagText(json: String) = "($json ->> 'v')"

    override fun tagKey(json: String) = "($json ->> 's')"

    /** `jsonb`, as a stored value is: a tag the statement makes compares with one it reads with no cast. */
    override fun tagObject(entries: List<Pair<String, String>>) = "jsonb_build_object(${entries.joinToString(", ") { (key, value) -> "${literal(key)}, $value" }})"

    override fun boolOf(json: String) = shared(json) { (x) -> "CASE WHEN jsonb_typeof($x) = 'boolean' THEN CAST($x AS boolean) END" }

    /**
     * A `numeric` with a fraction, so a whole one is written `2.0`, as a graph engine writes a float, and stays one in arithmetic;
     * without the zeros its scale leaves after its digits (`trim_scale`), so `avg` of whole numbers is `1999.0`, not
     * `1999.0000000000000000`.
     */
    override fun float(sql: String) = "(trim_scale(CAST($sql AS numeric)) + 0.0)"

    /**
     * Summed as `numeric`, exactly, and past a long's range ([passesLong]) a double: through `double precision` and its
     * text, which keeps the digits Java writes, where a cast to `numeric` would keep 15.
     */
    override fun sum(json: String, distinct: String): String {
        val numbers = number(json)
        val sum = "sum($distinct$numbers)"
        return "CASE WHEN ${passesLong(numbers, distinct)} THEN ${scalar(float("CAST(CAST($sum AS double precision) AS text)"))} " +
            "ELSE ${scalar("COALESCE($sum, 0)")} END"
    }

    /**
     * As any store works it out, in `numeric`, and a quotient without the zeros `numeric`'s division leaves after its digits:
     * `4.0 / 2` is `2.0`, not `2.0000000000000000`. Postgres works a float out exactly, so a result may differ from a double's
     * in the last digits: `0.1 * 3` is `0.3`, where Cypher gives `0.30000000000000004` (#188). Where the statement may work NaN or
     * an infinity out ([nonFinite]), a number divided by a float zero is one, as in Java: NaN for zero or NaN, else the infinity of
     * the dividend's sign, where `numeric` fails (#408). A float zero has a scale, an integer none: by an integer zero it fails
     * still, as on Neo4j.
     */
    override fun arithmetic(a: String, b: String, operator: String) = when {
        operator != "/" -> super.arithmetic(a, b, operator)
        !nonFinite -> scalar(float("(${number(a)} / ${number(b)})"))
        else -> scalar(float(shared(number(a), number(b)) { (x, y) ->
            "CASE WHEN $y = 0 AND scale($y) > 0 THEN CASE WHEN $x = 'NaN' OR $x = 0 THEN 'NaN'::numeric WHEN $x > 0 THEN 'Infinity'::numeric " +
                "WHEN $x < 0 THEN '-Infinity'::numeric END ${nanByIntegerZero(x, y, "/")}ELSE $x / $y END"
        }))
    }

    override fun jsonArray(items: List<String>) = spliced(items, MOST_ARGUMENTS) { "json_build_array(${it.joinToString(", ")})" }

    override fun jsonObject(entries: List<Pair<String, String>>) =
        spliced(entries, MOST_ARGUMENTS / 2) { part -> "json_build_object(${part.joinToString(", ") { (key, value) -> "${literal(key)}, $value" }})" }

    /**
     * What [build] writes of [items], where they are at most [most]; past them, as Postgres takes no more than 100 arguments
     * to a function (#332), what it writes of each part of them, spliced as text into the text one call would write of
     * them all: the first part without its closing bracket, the last without its opening one, and those between without
     * either, joined as `json_build_array` and `json_build_object` join their items. It stays `json`, so the keys of a map
     * keep their order, where `jsonb`'s `||` would sort them.
     */
    private fun <T> spliced(items: List<T>, most: Int, build: (List<T>) -> String): String {
        if (items.size <= most) return build(items)
        val parts = items.chunked(most)
        return parts.withIndex().joinToString(" || ', ' || ", "CAST(", " AS json)") { (i, part) ->
            val text = "CAST(${build(part)} AS text)"
            when (i) {
                0 -> "left($text, -1)"
                parts.lastIndex -> "right($text, -1)"
                else -> "right(left($text, -1), -1)"
            }
        }
    }

    override fun withEntries(json: String, entries: List<Pair<String, String>>) = "($json || CAST(${jsonObject(entries)} AS jsonb))"

    override fun propertyOf(json: String, key: String) = "($json -> ${literal(key)})"

    override fun element(json: String, index: String) = "($json -> CAST($index #>> '{}' AS int))"

    override fun keyed(json: String, key: String) = "$json -> ${escapedKey("($key #>> '{}')")}"

    /** The test a partial index over the label's nodes is made with: see [PostgresSql.holdsLabel]. */
    override fun hasLabel(labels: String, label: String) = PostgresSql.holdsLabel(labels, label, encoder)

    /**
     * A probe of the key for each row, which Postgres plans as a scan of the primary key's index whatever the table's
     * statistics say. As a plain join, a table whose statistics say it is empty while it still has pages, as an ANALYZE just
     * after a `DELETE` leaves it, was planned to compare each row with every row of a scan materialized, so a write over
     * 20,000 rows took 19 s where it takes under one (#644). A probe rescanned as a scan of the whole table is costed by
     * the table's pages, so the index is taken. `OFFSET 0` keeps the subquery from being pulled up into a plain join.
     */
    override fun keyJoin(table: String, row: String, key: String, id: String): String =
        lateral("SELECT * FROM $table $row WHERE $row.$key = $id OFFSET 0", row, optional = true, columns = emptyList())

    /**
     * A probe of the relationships of one end for each row, which Postgres plans as a scan of that end's index whatever the
     * table's statistics say. Joined plainly, a `MERGE`'s read of its pattern in a loop was planned, with the relationship
     * table analyzed while the loop's own rows were uncommitted (as an autovacuum or an autoanalyze landing mid-loop leaves
     * it: pages, no rows), as a scan of the whole of an index by the relationship's type alone, filtered for the row's node:
     * `MATCH (n) MERGE (n)-[:R]->(n)` took 18 s over 20,000 nodes where it takes 0.5 s (drivine4j#663, drivine#671). In the
     * probe the end's equality is the only condition an index can answer. `OFFSET 0` keeps the subquery from being pulled
     * up into a plain join.
     */
    override fun endProbe(rows: String, row: String, end: String, id: String): String =
        lateral("SELECT * FROM $rows $row WHERE $row.$end = $id OFFSET 0", row, optional = false, columns = emptyList())

    /**
     * None: a range index or a uniqueness constraint holds the property's JSON ([PostgresSql.indexed]), whose equality is the
     * compiler's own, `(props -> 'k') = $p`, which the index answers as it is.
     */
    override fun indexedEquality(property: String, value: String, of: IndexedProperty?): String? = null

    /**
     * The property's JSON, as its index holds it, equal to the [value]'s or, where it may be a number ([numbers]), to its [otherSpelling], `(props -> 'k') IN (x, …)`,
     * which the index answers for each row where a `CASE` around the comparison is not (#617): it holds wherever the comparison
     * does, as `jsonb`'s equality is the comparison's but for a whole number past 2^53 beside a float ([exactJson]), `1` equal
     * to `1.0` and `[1]` to `[1.0]`, and leaves the comparison to say where either is null.
     *
     * Where it may be a number, beside the `IN` the two [exactJson]s equal, which Postgres hashes or sorts to join two tables
     * by, as it did `=` of the two: of the `IN`, whose second side is worked out of the other row's value, it can do neither,
     * and `MATCH (a:T), (b:U) WHERE a.k = b.k` over 10,000 nodes each took 174 s in a nested loop, where it took 0.014 s
     * merged (drivine-cypher-spec#595). Not to be taken away as redundant: the `IN` is for the index, this for the join.
     */
    override fun indexedEqualityOfAny(property: String, value: String, of: IndexedProperty?, scalar: Boolean, numbers: Boolean): String? =
        SqlText.arrowRead(property)?.let {
            if (!numbers) "$property = $value"
            else shared(value) { (v) -> "($property IN ($v, ${otherSpelling(v)}) AND ${exactJson(property)} = ${exactJson(v)})" }
        }

    /** The JSON [json]'s text, where it is a text: a property's read with `->>`, which costs less than `#>>`. */
    private fun textOf(json: String) = SqlText.arrowRead(json)?.let { (props, key) -> PostgresSql.propertyText(props, key) } ?: "($json #>> '{}')"

    /**
     * A whole number as the `bigint` the key is: a key compared with a `numeric` is cast to one, and read by no index. A number
     * that isn't whole, or is past a `bigint`, is no key. Each test is a `CASE` of its own, as SQL takes an `AND`'s sides in no
     * order, and a text cast to a number fails.
     */
    override fun keyValue(json: String) = shared(json) { (x) ->
        "(CASE WHEN jsonb_typeof($x) = 'number' THEN CASE WHEN ($x)::numeric = trunc(($x)::numeric) AND abs(($x)::numeric) <= 9223372036854775807 " +
            "THEN ($x)::numeric::bigint END END)"
    }

    override fun elements(json: String, alias: String) = "jsonb_array_elements($json) WITH ORDINALITY $alias (item, item_no)"

    /** `jsonb_array_elements` fails for a value that is no list: a text, a number or a truth value is read as a list of it (#457). */
    override fun oneAsList(json: String) = shared(json) { (x) -> "CASE WHEN jsonb_typeof($x) IN ('string', 'number', 'boolean') THEN jsonb_build_array($x) ELSE $x END" }

    override fun itemAt(json: String, index: Int) = "($json -> $index)"

    override fun listSize(json: String) = "jsonb_array_length($json)"

    override fun conditionRead(json: String, maps: Boolean) = shared(json) { (x) ->
        "CASE jsonb_typeof($x) WHEN 'boolean' THEN CAST($x AS boolean) WHEN 'array' THEN ${listSize(x)} > 0 " +
            (if (maps) "WHEN 'object' THEN CASE WHEN ${tagKind(x)} IS NULL THEN TRUE END " else "") + "END"
    }

    override fun holdsNull(json: String) = "jsonb_path_exists($json, '$.** ? (@ == null)')"

    /** A list that holds JSON's null contains `[null]`, as `@>` reads it: a list held in it, or a map, does not. */
    override fun nullItem(json: String, entries: Boolean): String =
        if (entries) "EXISTS (SELECT 1 FROM jsonb_each(CASE WHEN jsonb_typeof($json) = 'object' THEN $json END) ni WHERE ${nullItem("ni.value", false)})"
        else shared(json) { (x) -> "(jsonb_typeof($x) = 'array' AND $x @> '[null]')" }

    /** PL/pgSQL works out an expression that reads no table without a query of its own. */
    override fun containerGuard(json: String) = "jsonb_typeof($json) IN ('array', 'object')"

    /**
     * A map is no tag where its kind isn't a tag's word or its text no text; a list's items read in one pass, its kinds counted
     * apart, whole and fractional numbers one, a tag by its kind. A map of properties has its first such value's number.
     */
    override fun unstorableItem(json: String, entries: Boolean): String {
        fun tag(x: String) = "COALESCE($x ->> '${ValueLayout.KIND}' IN ($tagWords) AND jsonb_typeof($x -> '${ValueLayout.TEXT}') = 'string', false)"
        fun item(x: String) = "CASE jsonb_typeof($x) WHEN 'object' THEN CASE WHEN ${tag(x)} THEN 0 ELSE $UNSTORABLE_MAP END " +
            "WHEN 'array' THEN (SELECT CASE WHEN bool_or(jsonb_typeof(ui) = 'array' OR jsonb_typeof(ui) = 'object' AND NOT ${tag("ui")}) THEN $UNSTORABLE_NESTED " +
            "WHEN COUNT(DISTINCT CASE jsonb_typeof(ui) WHEN 'object' THEN ui ->> '${ValueLayout.KIND}' WHEN 'null' THEN NULL ELSE jsonb_typeof(ui) END) > 1 THEN $UNSTORABLE_MIXED ELSE 0 END " +
            "FROM jsonb_array_elements($x) ui) ELSE 0 END"
        return if (!entries) item(json)
        else "CASE WHEN jsonb_typeof($json) = 'object' THEN COALESCE((SELECT uc.c FROM (SELECT ${item("ue.value")} AS c FROM jsonb_each($json) ue) uc WHERE uc.c > 0 LIMIT 1), 0) ELSE 0 END"
    }

    /**
     * A list's numbers each a float, where they are all numbers and one is a float: `jsonb` keeps a number's text, so a float
     * is one written with a fraction or an exponent (as [StoreValues.postgres] writes each), and a whole number is made one by
     * its text with `.0`, as a float that is a whole number is held. A map of properties has each of its values so.
     */
    override fun widenedNumbers(json: String, entries: Boolean, keys: Set<String>): String =
        if (entries) "CASE WHEN jsonb_typeof($json) = 'object' THEN (SELECT COALESCE(jsonb_object_agg(we.key, ${widenedNumbers("we.value", false, keys)}), '{}'::jsonb) FROM jsonb_each($json) we) ELSE $json END"
        else "CASE WHEN jsonb_typeof($json) = 'array' AND NOT EXISTS (SELECT 1 FROM jsonb_array_elements($json) wn WHERE jsonb_typeof(wn) <> 'number') " +
            "AND EXISTS (SELECT 1 FROM jsonb_array_elements($json) wf WHERE CAST(wf AS text) ~ '[.eE]') " +
            "THEN (SELECT jsonb_agg(CASE WHEN CAST(wi.v AS text) ~ '[.eE]' THEN wi.v ELSE to_jsonb(CAST(CAST(wi.v AS text) || '.0' AS numeric)) END ORDER BY wi.n) " +
            "FROM jsonb_array_elements($json) WITH ORDINALITY wi (v, n)) ELSE $json END"

    /**
     * The pairs of [x]'s and [y]'s items, and of their items', at any depth, walked together: a list's by place, a map's by key, where
     * the two are lists or maps both. A place or a key that one has and the other has not pairs a value with SQL's null. Each
     * one's items and keys are arrays unnested, as [listKey]'s are, so the planner's estimate brings in no JIT.
     */
    override fun nullsEqual(x: String, y: String, equals: (String, String) -> String): String {
        fun entries(json: String, alias: String) =
            "SELECT CAST(${alias}e.n AS text) AS k, ${alias}e.v FROM unnest(ARRAY(SELECT jsonb_array_elements(CASE WHEN jsonb_typeof($json) = 'array' THEN $json END))) WITH ORDINALITY ${alias}e (v, n) " +
                "UNION ALL SELECT ${alias}o.key, $json -> ${alias}o.key FROM unnest(ARRAY(SELECT jsonb_object_keys(CASE WHEN jsonb_typeof($json) = 'object' THEN $json END))) ${alias}o (key)"
        val pair = "CASE WHEN eqw.a IS NULL OR eqw.b IS NULL THEN FALSE WHEN jsonb_typeof(eqw.a) = 'null' OR jsonb_typeof(eqw.b) = 'null' THEN NULL " +
            "WHEN jsonb_typeof(eqw.a) <> jsonb_typeof(eqw.b) THEN FALSE WHEN jsonb_typeof(eqw.a) IN ('array', 'object') THEN TRUE ELSE ${equals("eqw.a", "eqw.b")} END"
        return "(WITH RECURSIVE eqw (a, b) AS (SELECT $x, $y UNION ALL " +
            "SELECT eqp.a, eqp.b FROM eqw CROSS JOIN LATERAL (SELECT eqa.v AS a, eqb.v AS b FROM (${entries("eqw.a", "eqa")}) eqa FULL JOIN (${entries("eqw.b", "eqb")}) eqb ON eqa.k = eqb.k) eqp " +
            "WHERE jsonb_typeof(eqw.a) = jsonb_typeof(eqw.b) AND jsonb_typeof(eqw.a) IN ('array', 'object')) " +
            "SELECT CASE WHEN bool_or(NOT eqt.v) THEN FALSE WHEN bool_or(eqt.v IS NULL) THEN NULL ELSE TRUE END FROM (SELECT $pair AS v FROM eqw) eqt)"
    }

    override fun aggregateList(value: String, order: String?) = "COALESCE(json_agg($value${order?.let { " ORDER BY $it" }.orEmpty()}), '[]'::json)"

    override fun collect(value: String, order: String?) =
        "COALESCE(json_agg($value${order?.let { " ORDER BY $it" }.orEmpty()}) FILTER (WHERE $value IS NOT NULL), '[]'::json)"

    override fun joinedTexts(text: String, order: String) = "string_agg($text, '' ORDER BY $order)"

    /** Each item where it is first among those equal to it, and each that is NaN, which is equal to nothing ([bareNaN]). */
    override fun distinctItems(list: String, temporal: Boolean, numbers: Boolean, containers: Boolean) =
        "(SELECT COALESCE(json_agg(d.item ORDER BY d.first), '[]'::json) FROM (SELECT min(e.item_no) AS first, e.item FROM ${elements(list, "e")} " +
            "GROUP BY e.item${bareNaN("e.item")?.let { ", CASE WHEN $it THEN e.item_no END" }.orEmpty()}) d)"

    override fun firstOfEach(list: String, identities: String) =
        "(SELECT ${aggregateList("v.item", "v.item_no")} FROM ${elements(list, "v")} " +
            "JOIN (SELECT min(e.item_no) AS first FROM ${elements(identities, "e")} " +
            "GROUP BY e.item${bareNaN("e.item")?.let { ", CASE WHEN $it THEN e.item_no END" }.orEmpty()}) f ON f.first = v.item_no)"

    /**
     * Postgres has no min or max of jsonb, which orders: the first of the values in order is the least. Texts are first ordered
     * by their code points ([codePointText]), as Cypher orders them, where `jsonb` orders them by the database's collation.
     */
    override fun extreme(value: String, min: Boolean, key: String?): String {
        val direction = if (min) "ASC" else "DESC"
        // Where the kind comes ([kindOrder], `2.1` … for a tag) and, in one text, a text by its code points and a temporal value's tag by
        // its sort key's bytes, a text of fixed width for each kind: so a value is ordered by one text compared, and a tag not as `jsonb`
        // compares objects of three keys, which took a third as long again over every moment of a label (#161). A duration, a number,
        // a truth value and a map are ordered then as `jsonb` orders them, and a list by its items ([flatListKey]).
        val ranked = if (key != null) null else shared(value) { (x) ->
            val tag = "CASE ${tagKind(x)} ${TAG_ORDER.withIndex().joinToString(" ") { (i, kind) -> "WHEN '${kind.function}' THEN '2.${i + 1}'" }} END"
            "(CASE jsonb_typeof($x) WHEN 'object' THEN COALESCE($tag || COALESCE(${tagKey(x)}, ''), '1') WHEN 'array' THEN '2' WHEN 'string' THEN '3' || ${textOf(x)} " +
                "WHEN 'boolean' THEN '4' WHEN 'number' THEN '5' END) COLLATE \"C\""
        }
        // A list among them by its items, as [sortKey] orders one (drivine4j#271).
        val within = if (ranked != null) shared(value) { (x) -> "CASE WHEN jsonb_typeof($x) = 'array' THEN CAST(${flatListKey(x)} AS jsonb) ELSE $x END" } else null
        val order = (if (ranked != null) listOf(ranked, within!!) else listOfNotNull(kindOrder(value), key)).joinToString(", ") { "$it $direction" }
        return "(array_agg($value ORDER BY $order) FILTER (WHERE COALESCE(jsonb_typeof($value), 'null') <> 'null'))[1]"
    }

    /**
     * The JSON [json]'s text, where it is one, by its code points, as Cypher compares texts: `jsonb`, and text of the database's
     * collation, compare them as the locale does (`'a' < 'B'`, and `'John Wick'` after `'Johnny Mnemonic'`). The `C` collation
     * compares a text's bytes in the database's encoding: in a UTF-8 database, as `initdb` and Postgres's images make one, they
     * order as its code points do; in another, as that encoding's bytes do. Null where [json] is not a text.
     */
    private fun codePointText(json: String) = "(CASE WHEN jsonb_typeof($json) = 'string' THEN ${textOf(json)} END) COLLATE \"C\""

    override fun bytewise(text: String) = "($text) COLLATE \"C\""

    /**
     * Texts by their code points ([codePointText]); values of any other kind as `jsonb` compares them. Where the statement is
     * given NaN or an infinity, NaN is ordered with nothing: the comparison is false, as in Cypher.
     */
    override fun ordered(x: String, operator: String, y: String) =
        "CASE WHEN jsonb_typeof($x) = 'string' THEN ${textOf(x)} COLLATE \"C\" $operator ${textOf(y)} " +
            (if (nonFinite) "WHEN ${isNaN(x)} OR ${isNaN(y)} THEN FALSE " else "") + "ELSE $x $operator $y END"

    /**
     * The pairs of [x]'s and [y]'s items, and of their items' where both are lists, at any depth, walked together by place, as
     * [nullsEqual] walks them, each with its place, a list of where it is in each list it is in. A place that one list has
     * and the other has not pairs an item with SQL's null: the list without it is the shorter. The pair first by place that is
     * not equal decides; none, the two are equal.
     */
    override fun listOrder(x: String, y: String): String {
        fun items(json: String, alias: String) = "SELECT ${alias}e.v, ${alias}e.n FROM unnest(ARRAY(SELECT jsonb_array_elements($json))) WITH ORDINALITY ${alias}e (v, n)"
        val kind = "jsonb_typeof(low.a)"
        // A pair with NaN in it, where the statement is given one, is not equal, nor ordered.
        val nan = if (nonFinite) " OR ${isNaN("low.a")} OR ${isNaN("low.b")}" else ""
        val unequal = "low.a IS NULL OR low.b IS NULL OR $kind <> jsonb_typeof(low.b) OR $kind = 'null' " +
            "OR $kind <> 'array' AND (low.a <> low.b OR $kind = 'object' AND ${holdsNull("low.a")})$nan"
        val order = "CASE WHEN low.a IS NULL THEN -1 WHEN low.b IS NULL THEN 1 WHEN $kind <> jsonb_typeof(low.b) OR $kind NOT IN ('number', 'string', 'boolean')$nan THEN NULL " +
            "WHEN ${ordered("low.a", "<", "low.b")} THEN -1 ELSE 1 END"
        return "(WITH RECURSIVE low (a, b, place) AS (SELECT $x, $y, CAST(ARRAY[] AS bigint[]) UNION ALL " +
            "SELECT lop.a, lop.b, low.place || lop.n FROM low CROSS JOIN LATERAL (SELECT loa.v AS a, lob.v AS b, COALESCE(loa.n, lob.n) AS n " +
            "FROM (${items("low.a", "loa")}) loa FULL JOIN (${items("low.b", "lob")}) lob ON loa.n = lob.n) lop " +
            "WHERE jsonb_typeof(low.a) = 'array' AND jsonb_typeof(low.b) = 'array') " +
            "SELECT CASE WHEN COUNT(*) = 0 THEN 0 ELSE MIN(los.o) END FROM (SELECT $order AS o FROM low WHERE $unequal ORDER BY low.place LIMIT 1) los)"
    }

    /**
     * A value as `jsonb` orders it, but a text after the other texts by its code points ([codePointText]): a row of the value, each
     * text in it the empty text, which comes where texts come among the other kinds, then its text by its code points, null for
     * any other kind. A row of nulls, a null's, comes after every other ascending, and before them descending, as null does.
     * A temporal value's tag is the object of its kind's rank ([tagRank]) and then its sort key (its text, a duration's), so
     * values of several temporal kinds sort by kind first, as Cypher sorts them: as its own object, `jsonb` compares a tag's
     * keys in its own order, its sort key `s` first, and so sorted by time alone, whatever its kind. A list is its items as
     * [flatListKey] writes them, as `jsonb` orders a list the shorter first (drivine4j#271).
     *
     * The kind is read once, by one `jsonb_typeof`, and the tag only of an object: a number or a truth value, the commonest
     * kinds sorted after texts, went through three tests before its own value, and a sort of 100,000 numbers to its first 100
     * took a fifth as long again as one of texts (#284). A map that is no tag is itself, as `jsonb` orders it.
     */
    override fun sortKey(json: String) = sortKey(json, ranked = false)

    /**
     * [sortKey] where the statement leaves the kind open (drivine4j#307): each value with where its kind comes, as [kindOrder]
     * ranks them, ahead of it, as the list `[rank, value]`, so values of several kinds sort as Cypher sorts them, a map, a list,
     * the temporal kinds, a text, a truth value, a number, where `jsonb` sorts a text first and a number before a truth value.
     * `jsonb` compares lists of one length item by item, so the rank decides first. In the one `CASE` over the kind that
     * [sortKey] reads already, and not a second order term: an extra test of the kind in an order of 100,000 rows to its first
     * 100 took a fifth as long again (#284). JSON's null is SQL's, ranked nowhere, so it ties with SQL's null still (#500).
     */
    override fun openSortKey(json: String) = listOf(sortKey(json, ranked = true))

    /** [sortKey], each value with [ranked] the list of its kind's rank and itself: see [openSortKey]. */
    private fun sortKey(json: String, ranked: Boolean) = shared(json) { (x) ->
        fun rank(rank: String, value: String) = if (ranked) "jsonb_build_array($rank, $value)" else value
        val text = if (ranked) "'[3, \"\"]'::jsonb" else "'\"\"'::jsonb"
        // Ranked, a tag's rank is its kind's already, so only its sort key follows it.
        val tag = if (ranked) "jsonb_build_array(${tagRank(x, "0")}, COALESCE($x -> 's', $x -> 'v'))"
        else "jsonb_build_object('k', ${tagRank(x, "0") { "$it" }}, 's', COALESCE($x -> 's', $x -> 'v'))"
        "ROW(CASE jsonb_typeof($x) WHEN 'string' THEN $text " +
            "WHEN 'object' THEN CASE WHEN ${tagKind(x)} IS NOT NULL THEN $tag ELSE ${rank("1", x)} END " +
            "WHEN 'array' THEN ${rank("2", "CAST(${flatListKey(x)} AS jsonb)")} " +
            (if (ranked) "WHEN 'boolean' THEN jsonb_build_array(4, $x) WHEN 'number' THEN jsonb_build_array(5, $x) END" else "ELSE ${nullIfJsonNull(x)} END") +
            ", ${codePointText(x)})"
    }

    /**
     * A list whose kind the statement leaves open, as one read from a property, as `jsonb` that orders as Cypher orders lists:
     * as [listSortKey] writes it, each item where its kind comes, the item, and what follows it, read in one pass over its items,
     * not walked: a property's list holds no list, and the walk the planner costs at thousands a row. An item that is a list is
     * compared as `jsonb` compares it, the shorter first (drivine4j#271).
     *
     * A call of the store's function (`PostgresDdl.listKey`), whose body is [flatListKeyBody], and not that query written out:
     * the planner costs a subquery in a sort key on every row, though no row holds a list, and so brings in its JIT and gives up
     * a parallel plan, which made a sort of 100,000 rows to the first 100 four times as slow (drivine-cypher-spec#284). The
     * function's cost is declared low, and it is parallel safe.
     */
    private fun flatListKey(list: String) = "$storedListKey($list)"

    /** The store's function [flatListKey] calls. */
    private val storedListKey = PostgresDdl.listKeyName(graph)

    /**
     * A list's text, as `toString()` writes it, by the store's function (`PostgresDdl.listText`), whose body is the compiler's
     * own ([listTextBody]): written out where it is read, it cost every `toString()` of a property some 5,000 characters
     * (drivine-cypher-spec#346). Not in a statement given NaN or an infinity ([nonFinite]): the numbers that stand for them
     * there are the statement's, which the function, one for every statement, can't tell from numbers, so the text is written
     * out where it is read, which writes them as Java does.
     */
    override fun storedListText(x: String) = if (nonFinite) null else "$storedListText($x)"

    /** The store's function [storedListText] calls. */
    private val storedListText = PostgresDdl.listTextName(graph)

    /** The query [flatListKey]'s function gives, of the list [list]: its body, as `PostgresDdl.listKey` makes it. */
    internal fun flatListKeyBody(list: String) =
        "SELECT COALESCE(string_agg('[' || ${itemRank("fe.item")} || ', ' || CASE jsonb_typeof(fe.item) " +
            "WHEN 'string' THEN ${codePoints("(fe.item #>> '{}')")} ELSE CAST(fe.item AS text) END || ', ', '' ORDER BY fe.item_no), '') " +
            "|| '[]' || repeat(']', COUNT(*)::int) FROM jsonb_array_elements($list) WITH ORDINALITY fe (item, item_no)"

    /** A text as [sortKey] sorts it, by its code points: a value the statement makes a text is no tag, so none is read apart. */
    override fun textSortKey(json: String) = shared(json) { (x) ->
        "ROW(CASE WHEN jsonb_typeof($x) = 'string' THEN '\"\"'::jsonb ELSE ${nullIfJsonNull(x)} END, ${codePointText(x)})"
    }

    override fun add(a: String, b: String, given: Pair<Any?, Any?>, truths: Boolean) =
        "CASE WHEN jsonb_typeof($a) = 'number' AND jsonb_typeof($b) = 'number' THEN ${scalar("${number(a)} + ${number(b)}")} " +
            "WHEN jsonb_typeof($a) = 'array' AND jsonb_typeof($b) = 'array' THEN $a || $b " +
            "WHEN jsonb_typeof($a) = 'array' THEN $a || jsonb_build_array($b) " +
            "WHEN jsonb_typeof($b) = 'array' THEN jsonb_build_array($a) || $b " +
            "WHEN ${textSummed("jsonb_typeof($a)", "jsonb_typeof($b)", truths)} THEN to_jsonb(${summedText(a, given)} || ${summedText(b, given.second to given.first)}) END"

    /** The side [json] of a `+` whose sides the statement gives as [given], this side first, as text: see [summedText]. */
    private fun summedText(json: String, given: Pair<Any?, Any?>) = summedText(json, given.first, given.second, { "($it #>> '{}')" }, ::asText)

    /**
     * The JSON [json], a text, a number or a truth value, as `toString` gives it: a float, a `numeric` with a fraction, without
     * the zeros `numeric`'s scale leaves after its digits (`trim_scale`), as Java writes a double: with no exponent from 10^-3 up
     * to 10^7, a point and a digit after it at least, `2.0`, and else as `1.0E7`, `1.2E-4`. Postgres works a float out in
     * `numeric`, exactly, so its digits may differ from a double's in the last places: `0.1 * 3` is `0.3`. NaN and the infinities,
     * where the statement is given one, by Java's names, alone and in a list or a map.
     */
    private fun asText(json: String) = shared(json) { (x) ->
        val exact = "trim_scale(CAST($x #>> '{}' AS numeric))"
        val nonFinite = if (!nonFinite) "" else "WHEN ${isNaN(x)} THEN 'NaN' WHEN jsonb_typeof($x) = 'number' AND $x >= '$INFINITE'::jsonb THEN 'Infinity' " +
            "WHEN jsonb_typeof($x) = 'number' AND $x <= '-$INFINITE'::jsonb THEN '-Infinity' "
        // A list or a map writes the number that stands for NaN or an infinity in it out in full: by Java's name instead.
        val text = if (!this.nonFinite) "$x #>> '{}'" else listOf(NEGATIVE_INFINITY_TEXT to "-Infinity", INFINITY_TEXT to "Infinity", NOT_A_NUMBER_TEXT to "NaN")
            .fold("$x #>> '{}'") { text, (standIn, name) -> "replace($text, '$standIn', '$name')" }
        "CASE ${nonFinite}WHEN jsonb_typeof($x) = 'number' AND NOT ${integral(x)} THEN ${shared(exact) { (n) -> floatText(n) }} ELSE $text END"
    }

    /** The `numeric` [n], a float without trailing zeros, as Java writes a double: see [asText]. */
    private fun floatText(n: String): String {
        // `to_char` writes 17 digits and the exponent, ` 1.0000000000000000e+07`: the digits without the zeros after them, a point and one at least.
        val scientific = "to_char($n, '9.9999999999999999EEEE')"
        val mantissa = "regexp_replace(rtrim(btrim(split_part($scientific, 'e', 1)), '0'), '\\.$', '.0')"
        return "CASE WHEN $n = 0 THEN '0.0' WHEN abs($n) >= 0.001 AND abs($n) < 10000000 THEN to_char($n, '$PLAIN_FLOAT') " +
            "ELSE $mantissa || 'E' || CAST(split_part($scientific, 'e', 2) AS int) END"
    }

    /**
     * A list as `jsonb` that Postgres orders as Cypher orders lists, item by item: each item, from the first, a list of three, of
     * where its kind comes ([itemRank]), the item (a text by its code points, as [codePoints] writes it), and what follows it so
     * written, the end an empty list. `jsonb` orders the
     * shorter of two lists first, and every list here but the last is of three. An item that is a list is followed by its own
     * items, at any depth, then by its end, which comes before any item. Any other value sorts as itself, as before. Only a
     * value the statement makes a list is walked so: the planner costs the walk at thousands a row, which brings in its JIT for a
     * sort of more than a few dozen rows. A list whose kind the statement leaves open is keyed by [flatListKey], which walks no
     * list it holds.
     */
    override fun listSortKey(json: String) = shared(json) { (x) ->
        "CASE WHEN jsonb_typeof($x) = 'array' THEN CAST(${listKey(x)} AS jsonb) ELSE ${nullIfJsonNull(x)} END"
    }

    /**
     * The list [list] as [sortKey] writes it, as text: its items and the items of each that is a list, all the way down, by
     * their places, each list held in it as its kind, then its items, then its end, ranked 0.
     */
    private fun listKey(list: String): String {
        // Each list's items as an array unnested: the planner takes an array it cannot see for 10 items, and a set-returning
        // function's for 100, which it multiplies through the walk, to a cost 150 times as high.
        fun items(json: String) = "unnest(ARRAY(SELECT jsonb_array_elements($json)))"
        val items = "SELECT ARRAY[ke.item_no] AS place, ke.item FROM ${items(list)} WITH ORDINALITY ke (item, item_no) " +
            "UNION ALL SELECT kn.place || kc.item_no, kc.item FROM kn, " +
            "${items("CASE WHEN jsonb_typeof(kn.item) = 'array' THEN kn.item ELSE '[]'::jsonb END")} WITH ORDINALITY kc (item, item_no)"
        val ends = "SELECT kn.place || CAST(jsonb_array_length(kn.item) + 1 AS bigint), 0, 'null' FROM kn WHERE jsonb_typeof(kn.item) = 'array'"
        val tokens = "SELECT kn.place, ${itemRank("kn.item")} AS rank, CASE jsonb_typeof(kn.item) WHEN 'array' THEN 'null' " +
            "WHEN 'string' THEN ${codePoints("(kn.item #>> '{}')")} ELSE CAST(kn.item AS text) END AS item FROM kn UNION ALL $ends"
        return "(WITH RECURSIVE kn (place, item) AS ($items) " +
            "SELECT COALESCE(string_agg('[' || kt.rank || ', ' || kt.item || ', ', '' ORDER BY kt.place), '') || '[]' || repeat(']', COUNT(*)::int) FROM ($tokens) kt)"
    }

    /**
     * The text [text] as JSON text that `jsonb` orders as Cypher orders texts, by their code points, where `jsonb` orders a text by
     * the database's collation: a list of a number and what follows it. The number is 0, a point, and the bits of the UTF-8 bytes
     * of the text's first [CODE_POINT_PREFIX] characters, which order as its code points do; a text that is the start of another
     * comes first, as the other's next byte has a bit set. What follows is an empty list, or one of the rest of the text, which
     * `jsonb` orders by the collation: past [CODE_POINT_PREFIX] characters, where a number would have more places than Postgres
     * holds. Of strings, not a subquery a character: the planner costs a subquery for each item, and so brings in its JIT for
     * the sort, and `jsonb` compares lists nested a character deep ten times slower.
     */
    private fun codePoints(text: String): String {
        val bits = "CAST(CAST('x' || encode(convert_to(left($text, $CODE_POINT_PREFIX), 'UTF8'), 'hex') AS varbit) AS text)"
        return "'[' || CASE WHEN $text = '' THEN '0' ELSE '0.' || $bits END || ', ' || " +
            "CASE WHEN length($text) > $CODE_POINT_PREFIX THEN '[' || CAST(to_jsonb(substr($text, ${CODE_POINT_PREFIX + 1})) AS text) || ']' ELSE '[]' END || ']'"
    }

    override fun idTokens(ids: String, key: String) = "CAST(regexp_replace(CAST($ids AS text), '(-?[0-9]+)', ${literal("{\"$key\": \\1}")}, 'g') AS jsonb)"

    /**
     * Where the statement may work NaN or an infinity out ([nonFinite]), NaN for a number by a float zero, as in Java, where `numeric`
     * fails: a float has a scale, an integer none (#408). By an integer zero it fails still, as on Neo4j. By an infinity, the
     * number as a float, as in Java, where `numeric` keeps an integer's scale of 0 (drivine4j#555).
     */
    override fun modulo(a: String, b: String) = if (!nonFinite) "($a % $b)" else shared(a, b) { (x, y) ->
        "CASE WHEN $y = 0 AND $x IS NOT NULL AND scale($y) > 0 THEN 'NaN'::numeric ${nanByIntegerZero(x, y, "%")}" +
            "WHEN $y IN ('Infinity'::numeric, '-Infinity'::numeric) THEN ${float("$x % $y")} ELSE $x % $y END"
    }

    /**
     * NaN divided or taken % by an integer zero fails, as any number does on Neo4j (`/ by zero`), where `numeric` gives NaN:
     * the store's own failure of a division by zero, of 1 by it (drivine4j#687). A branch of [arithmetic]'s and [modulo]'s CASE,
     * after a float zero's.
     */
    private fun nanByIntegerZero(x: String, y: String, operator: String) = "WHEN $y = 0 AND $x = 'NaN' THEN 1 $operator $y "

    override fun startsWith(a: String, b: String) = "starts_with($a, $b)"

    override fun endsWith(a: String, b: String) = shared(b) { (x) -> "right($a, length($x)) = $x" }

    override fun containsText(a: String, b: String) = "strpos($a, $b) > 0"

    override fun function(name: String, json: String): String? = when (name) {
        "keys" -> shared(json) { (x) ->
            keysOrFailure(x, "jsonb_typeof($x)", "(SELECT COALESCE(jsonb_agg(u.k ORDER BY u.k), '[]'::jsonb) FROM (SELECT ${unescapedKey("o.k")} AS k FROM jsonb_object_keys($x) o (k)) u)")
        }
        "size" -> "CASE jsonb_typeof($json) WHEN 'array' THEN to_jsonb(jsonb_array_length($json)) WHEN 'string' THEN to_jsonb(length($json #>> '{}')) END"
        "tolower" -> "to_jsonb(lower(${text(json)}))"
        "toupper" -> "to_jsonb(upper(${text(json)}))"
        "trim" -> "to_jsonb(btrim(${text(json)}))"
        "tostring" -> "to_jsonb(${asText(json)})"
        // NaN and the infinities, where the statement is given one, as Java casts them to a long, as Neo4j does: 0, and the long's ends.
        // A truth value is 1 or 0.
        "tointeger" -> if (!nonFinite) "to_jsonb(trunc(${numeric(json, truths = true)}))" else shared(numeric(json, truths = true)) { (n) ->
            "to_jsonb(CASE $n WHEN 'NaN' THEN 0 WHEN 'Infinity' THEN ${Long.MAX_VALUE} WHEN '-Infinity' THEN ${Long.MIN_VALUE} ELSE trunc($n) END)"
        }
        // A text that names NaN or an infinity, as Java reads it, is that float, where the statement may work one out (#545),
        // and one Cypher writes a number in is that number, with Cypher's spaces around it (drivine4j#692).
        "tofloat" -> scalar(float(if (!nonFinite) numeric(json, cypher = true) else shared(json) { (x) ->
            "CASE WHEN jsonb_typeof($x) = 'string' THEN CASE WHEN ($x #>> '{}') ~ ${literal(JAVA_NAN)} THEN 'NaN'::numeric " +
                "WHEN ($x #>> '{}') ~ ${literal(JAVA_INFINITY)} THEN 'Infinity'::numeric WHEN ($x #>> '{}') ~ ${literal(JAVA_NEGATIVE_INFINITY)} " +
                "THEN '-Infinity'::numeric ELSE ${numeric(x, cypher = true)} END ELSE ${numeric(x)} END"
        }))
        "head" -> "($json -> 0)"
        "last" -> "($json -> -1)"
        "abs" -> scalar("abs(${number(json)})")
        else -> null
    }

    /**
     * The JSON [json] as a `numeric`, where it is a number (as [number] reads it) or a text that writes one: null for any
     * other text, as Cypher converts it.
     *
     * - **A decimal**, with ASCII's spaces around it ([NUMERIC_TEXT]), is read by `CAST`, which skips those and no others.
     *   Postgres's `\s` takes Unicode's spaces too, which `CAST` fails on (drivine4j#692), so the pattern names ASCII's.
     * - **A number Cypher writes**, where [cypher], as `toFloat` reads one, with Cypher's spaces around it, Unicode's among
     *   them ([CYPHER_NUMBER_TEXT]), is read by `CAST` once `btrim` takes those off.
     *
     * Where [cypher], either is read as [textAsFloat] reads it. `toInteger`'s is not: Neo4j fails a text past a long's range,
     * and `numeric`'s failure is the nearer (drivine4j#694). Any other text is null, though Neo4j reads some of them
     * (drivine4j#696). Where [truths], true is 1 and false 0, as `toInteger` reads them.
     */
    private fun numeric(json: String, cypher: Boolean = false, truths: Boolean = false) = shared(json) { (x) ->
        "CASE WHEN jsonb_typeof($x) = 'number' THEN ${number(x)} WHEN ($x #>> '{}') ~ ${literal(NUMERIC_TEXT)} " +
            "THEN ${if (cypher) textAsFloat("$x #>> '{}'") else "CAST($x #>> '{}' AS numeric)"} " +
            (if (cypher) "WHEN ($x #>> '{}') ~ ${literal(CYPHER_NUMBER_TEXT)} THEN ${textAsFloat("btrim($x #>> '{}', $CYPHER_SPACE_CHARS)")} " else "") +
            (if (truths) "WHEN jsonb_typeof($x) = 'boolean' THEN CASE WHEN $x = 'true'::jsonb THEN 1 ELSE 0 END " else "") +
            "END"
    }

    /**
     * The text [text], a number, as a `numeric` that reads as the double Neo4j's `toFloat` gives (drivine4j#692):
     * - its exponent held to [EXPONENT_BOUND] ([bounded]), past which `numeric` fails;
     * - from [DOUBLE_OVERFLOW], where Java rounds to an infinity (`'1.7976931348623159e308'`), the infinity: where the
     *   statement is compiled as one given NaN or an infinity, `numeric`'s, which [scalar] writes as the number that stands
     *   for it, so it is equal to one given; else [INFINITE], which reads as the infinity, where the number itself, `1e10000`
     *   written out, would be past the digits Drivine reads a JSON number in, and `'Infinity'::numeric` would be written as
     *   a text;
     * - up to [DOUBLE_UNDERFLOW], where Java rounds to 0.0 (`'2e-324'`), 0, so it is equal to 0.0;
     * - else rounded to [MOST_PLACES], past which a double has no digit, so it is written in few enough digits to be read.
     *
     * The number is bound once ([sharedBound]), however short, so its `regexp_replace` runs once a row.
     */
    private fun textAsFloat(text: String) = sharedBound("CAST(${bounded(text)} AS numeric)") { (n) ->
        val (infinity, negativeInfinity) = if (nonFinite) "'Infinity'::numeric" to "'-Infinity'::numeric" else INFINITE to "-$INFINITE"
        "CASE WHEN $n >= $DOUBLE_OVERFLOW THEN $infinity WHEN $n <= -$DOUBLE_OVERFLOW THEN $negativeInfinity " +
            "WHEN abs($n) <= $DOUBLE_UNDERFLOW THEN 0 ELSE round($n, $MOST_PLACES) END"
    }

    /**
     * The text [text], a number, with an exponent of more than [EXPONENT_BOUND] held to it: `numeric` fails past about
     * 10^131072 and 10^-16383, where a double is long since an infinity or 0.0, and so is the number held, which is read
     * so (`'1e5000000000'` is an infinity, as in Neo4j).
     */
    private fun bounded(text: String) = "regexp_replace($text, ${literal(LARGE_EXPONENT)}, ${literal("\\1$EXPONENT_BOUND")})"

    /** A statement that reads only: one that writes would store the number that stands for one, and fails as `numeric` does. */
    override fun nonFiniteWorkedOut(writes: Boolean) = !writes

    override fun refuseNonFiniteWrite(parameters: Map<String, Any?>) {
        parameters.values.firstNotNullOfOrNull { StoreValues.nonFiniteRefusal(Store.POSTGRES, it, encoder) }?.let { throw CompilerException(it) }
    }

    override fun page(skip: String?, limit: String?) = listOfNotNull(skip?.let { "OFFSET $it" }, limit?.let { "LIMIT $it" })

    override fun ids(id: String) = "ARRAY[$id]"

    override fun joinIds(lists: List<String>) = lists.joinToString(" || ", "(", ")")

    override fun storeIds(json: String) = shared(json) { (ids) ->
        "CASE WHEN $ids IS NOT NULL THEN ARRAY(SELECT CAST(x.id AS bigint) FROM jsonb_array_elements_text($ids) WITH ORDINALITY x (id, ord) ORDER BY x.ord) END"
    }

    override val noIds = "CAST(ARRAY[] AS bigint[])"

    override fun idIn(id: String, list: String) = "$id = ANY ($list)"

    override fun idsOverlap(a: String, b: String) = "$a && $b"

    override fun idCount(list: String) = "to_jsonb(cardinality($list))"

    override fun idRows(list: String, alias: String) = "unnest($list) WITH ORDINALITY $alias (id, ord)"

    /** A lateral recursive query from the node walked from, which reads its row. */
    override fun walk(walk: Walk): Walked {
        val w = walk.step
        val (joins, reached, distinct) = steps(walk, "$w.nid")
        val eids = walk.hops.map { "${it.edge}.eid" }
        val conditions = eids.map { "$it <> ALL ($w.eids)" } + distinct + listOfNotNull(walk.max?.let { "$w.depth < $it" }) + walk.conditions
        val text = listOf(
            "WITH RECURSIVE $w (nid, depth, nids, eids) AS (",
            "    SELECT ${walk.from}, 0, $noIds, $noIds",
            "    UNION ALL",
            // Walked backwards, each node it leaves goes first, so its nodes end with the one it started from.
            if (walk.backwards) "    SELECT ${reached.single()}, $w.depth + 1, $w.nid || $w.nids, ${eids.single()} || $w.eids"
            else "    SELECT ${reached.last()}, $w.depth + 1, $w.nids || ARRAY[${reached.joinToString(", ")}], $w.eids || ARRAY[${eids.joinToString(", ")}]",
            "    FROM $w",
            joins.joinToString("\n") { "    $it" },
            "    WHERE ${conditions.joinToString(" AND ")}",
            ")",
            "SELECT nid, nids, eids FROM $w WHERE depth >= ${walk.min}",
        ).joinToString("\n")
        return Walked("LATERAL (\n${indent(text)}\n) ${walk.name}", "${walk.name}.nid = ${walk.to}", "${walk.name}.eids", "${walk.name}.nids")
    }

    override fun nodeJson(node: Value.Node) =
        "CASE WHEN ${node.nid} IS NOT NULL THEN ${node.props} || jsonb_strip_nulls(jsonb_build_object(${literal(Stamps.PROPERTY)}, ${node.stamp})) END"

    /** A recursive query, a row for each item taken, that reads the row it is in, as Postgres's may. */
    override fun reduce(
        name: String,
        initial: String,
        list: String,
        step: (accumulator: String, item: String) -> String,
        context: () -> String,
        contextStep: (accumulator: String, item: String, context: String) -> String,
    ): String = shared(list) { (items) -> fold(name, initial, items, step) }

    private fun fold(name: String, initial: String, list: String, step: (accumulator: String, item: String) -> String): String {
        val text = listOf(
            "WITH RECURSIVE $name (i, acc) AS (",
            "    SELECT 0, CAST($initial AS jsonb)",
            "    UNION ALL",
            "    SELECT $name.i + 1, CAST(${step("$name.acc", "($list -> $name.i)")} AS jsonb) FROM $name WHERE $name.i < jsonb_array_length($list)",
            ")",
            "SELECT acc FROM $name ORDER BY i DESC LIMIT 1",
        ).joinToString("\n")
        return "CASE WHEN jsonb_typeof($list) = 'array' THEN (\n${indent(text)}\n) END"
    }

    override fun range(from: String, to: String, step: String) =
        "(SELECT COALESCE(jsonb_agg(g ORDER BY o), '[]'::jsonb) FROM generate_series(CAST($from AS bigint), CAST($to AS bigint), CAST($step AS bigint)) WITH ORDINALITY r (g, o))"

    override val rowNumber = "ROW_NUMBER() OVER ()"

    /**
     * Postgres pulls a subquery of no table up into the query that reads it, and writes each of its values out
     * again where it is read: values bound in one another so grow exponentially as it plans, and a duration added
     * to a date read from the store took the server's memory. `OFFSET 0` keeps the subquery apart.
     */
    override fun boundSelect(columns: String) = "SELECT $columns OFFSET 0"

    override val temporalSql = PostgresTemporalSql(sharedList, graph)

    /** The store's function of temporal arithmetic, which every store this layout makes keeps: see [storedArithmetic]. */
    private val storedArithmetic = TemporalArithmeticFunction.name(graph)

    override fun storedArithmetic(operator: String, x: String, y: String) = "$storedArithmetic('$operator', $x, $y)"

    /**
     * A `+` or `-` of temporal values is the store's function's call: inline, the planner costs its SQL high enough to compile it
     * with JIT, which took minutes and gigabytes over a thousand rows (drivine-cypher-spec#448). The call costs little to plan and
     * about as much to run, and makes nothing as the statement runs, so it is read in a transaction that only reads, and on a standby.
     */
    override val routesTemporalArithmetic get() = true

    override fun storedArithmeticCalled(sql: String) = "$storedArithmetic(" in sql

    override val elementsOfJsonNull get() = true

    /** Kept apart by `OFFSET 0`, which Postgres merges no subquery past, as [boundSelect] keeps its own. */
    override fun fenced(query: String) = "SELECT * FROM (\n${indent(query)}\n) kept OFFSET 0"

    /**
     * Flags the pattern opens with, `(?i)`, are put before the anchors, where Postgres reads them, after `p`: a dot
     * matches no line break, as Java's does, unless the pattern says `(?s)`. The anchors are `\A` and `\Z`, the text's
     * start and end, which `(?m)` leaves as they are: it lets the pattern's own `^` and `$` match at a line break.
     * Postgres's `s` and `m` each undo the other, so the two together end in `w`, which keeps both. Java's `\z`, the
     * text's end, is Postgres's `\Z`, which it has no `\z` for: an unescaped one is written so (#416). The pattern is held
     * between the anchors by a group that captures nothing, `(?:…)`, so its own groups keep their numbers, as a backreference
     * reads them (#236). Under `(?m)` each `^` of its own is written so that it matches no end of the text ([lineStarts]).
     */
    override fun matches(text: String, pattern: String) =
        "($text ~ regexp_replace(regexp_replace(${javaEnds(lineStarts(pattern))}, '^(\\(\\?([a-z]+)\\))?(.*)\$', '(?p\\2)\\\\A(?:\\3)\\\\Z'), " +
            "'^\\(\\?([a-z]*(s[a-z]*m|m[a-z]*s)[a-z]*)\\)', '(?\\1w)'))"

    /**
     * [pattern] with, where the flags it opens with have `m`, each `^` that anchors written `^(?!\Z)`: Java's `^` under
     * `(?m)` matches at no end of the text, so nowhere in the empty one, and Postgres's does (#227). A `^` that is escaped,
     * or in a character class, anchors nothing. A lookahead holds no group and no text, so nothing else of the match changes.
     * A pattern the statement gives that has no such `^` is left as it is. In one worked out as the statement runs, a negated
     * class that names no line break, as it is asked of it alone, is written to match one too, as [PatternWriter] writes a given one's (#504).
     */
    private fun lineStarts(pattern: String) =
        if (patternGiven?.let(Patterns::mayAnchorLines) == false) pattern else shared(pattern) { (p) ->
            val lines = "$p ~ '^\\(\\?[a-z]*m[a-z]*\\)'"
            val classes = "$p ~ '\\[\\^' AND $p !~ '^\\(\\?[a-z]*s[a-z]*\\)'"
            val (test, piece) = if (patternGiven != null) lines to "CASE WHEN m[1] = '^' THEN '^(?!\\Z)' ELSE m[1] END" else
                "($lines OR $classes)" to "CASE WHEN m[1] = '^' AND $lines THEN '^(?!\\Z)' WHEN m[1] LIKE '[^%' AND $classes AND chr(10) ~ m[1] THEN '(?:' || m[1] || '|\\n)' ELSE m[1] END"
            "CASE WHEN $test THEN (SELECT string_agg($piece, '' ORDER BY o) " +
                "FROM regexp_matches($p, CASE WHEN $p ~ '^\\(\\?[a-z]*x[a-z]*\\)' THEN ${literal("($TOKEN_X)")} ELSE ${literal("($TOKEN)")} END, 'g') WITH ORDINALITY x (m, o)) ELSE $p END"
        }

    /** [pattern] with each `\z` that no backslash escapes written `\Z`, Postgres's end of the text. */
    private fun javaEnds(pattern: String) = "regexp_replace($pattern, '(^|[^\\\\])((\\\\\\\\)*)\\\\z', '\\1\\2\\\\Z', 'g')"

    /**
     * `\b`, `\B`, `\v`, `\H` and `\V`, which Postgres reads as something else; `\x61b`, where it reads every digit, and `\0141`,
     * where it reads three; `\c` before what isn't `@` or a capital; half of a surrogate pair; `\Z` but at the end; and a class that holds another, but POSIX's, or an intersection: [PatternWriter].
     */
    override fun misreadComputed(text: String) = "$text ~ ${literal(Patterns.POSTGRES_MISREAD)}"

    override val patternDialect = PatternWriter.Dialect.POSTGRES

    override fun textOfMarker(marker: String) = "CAST($marker AS text)"

    override fun holdsBackreference(text: String) = "($text ~ ${literal(Patterns.BACKREFERENCE)})"

    /**
     * An empty separator cuts the text at each character, as Cypher's does: `string_to_array` does so for a null one.
     * The empty text is a list of itself, where `string_to_array` gives an empty one.
     */
    override fun split(text: String, separator: String) = shared(text, separator) { (t, s) ->
        "CASE WHEN $s IS NOT NULL THEN CASE WHEN $t = '' THEN jsonb_build_array($t) ELSE to_jsonb(string_to_array($t, NULLIF($s, ''))) END END"
    }

    /** A null separator cuts the text at each character, as in [split]. */
    override fun spaced(text: String, replacement: String) = shared(text, replacement) { (t, r) ->
        scalar("CASE WHEN $t = '' THEN $r ELSE $r || array_to_string(string_to_array($t, CAST(NULL AS text)), $r) || $r END")
    }

    override fun reverseText(text: String) = "reverse($text)"

    override fun uuid() = "CAST(gen_random_uuid() AS text)"

    /**
     * Worked out as a `double precision`, as Neo4j works it out as a Java double, and written back as the text of that
     * double: a cast to `numeric` would keep 15 of its digits. Postgres fails where Neo4j gives NaN or an infinity,
     * `ln(0)`, `sqrt(-1)`, `asin(2)`, `exp(1000)` and `1 / tan(0)` among them, but for an exponent too small for a double,
     * which Neo4j gives as 0.0, and Postgres would fail on as an underflow.
     */
    override fun math(name: String, numbers: List<String>): String {
        val doubles = numbers.map { "CAST($it AS double precision)" }
        val x = doubles[0]
        val result = when (name) {
            "exp" -> shared(x) { (d) -> "CASE WHEN $d < $EXP_UNDERFLOW THEN 0 ELSE exp($d) END" }
            "log" -> "ln($x)"
            "log10" -> "log($x)"
            "cot" -> "(1 / tan($x))"
            "haversin" -> "((1 - cos($x)) / 2)"
            // By the ratio Java multiplies by, where Postgres divides by its inverse: see [RADIANS_TO_DEGREES].
            "degrees" -> "($x * CAST($RADIANS_TO_DEGREES AS double precision))"
            "atan2" -> "atan2($x, ${doubles[1]})"
            else -> "$name($x)"
        }
        return float("CAST($result AS text)")
    }

    override fun rightText(text: String, count: String) = "right($text, $count)"

    /**
     * A function of the session's own, `pg_temp`, made for the procedure and called: Postgres runs a block
     * that returns rows or takes parameters no other way. It is named for its text, so a statement run
     * again replaces it with itself.
     */
    override fun procedure(program: List<ProcedureStep>): String {
        val nestedLoops = program.any(::plannedAsNestedLoops)
        val body = program.flatMap { step ->
            if (!plannedAsNestedLoops(step)) statements(listOf(step))
            else listOf(
                "$PLANNER := ARRAY[${JOIN_METHODS.joinToString { "current_setting('$it')" }}];",
                "PERFORM ${JOIN_METHODS.joinToString { "set_config('$it', 'off', true)" }};",
            ) + statements(listOf(step)) +
                "PERFORM ${JOIN_METHODS.withIndex().joinToString { (i, setting) -> "set_config('$setting', $PLANNER[${i + 1}], true)" }};"
        }
        val kept = keptLists(program)
        val text = (listOf(
            "#variable_conflict use_column",
            "DECLARE",
            "    $ROWS jsonb;",
            // An array, which array_append extends in place: see [keep].
            "    $OUT ${if (OUT in kept) "jsonb[]" else "jsonb"};",
            "    $ROW jsonb;",
            "    $VALUE jsonb;",
            "    $ID bigint;",
            "    $COUNT bigint;",
            "    $FOUND boolean;",
            "    $RECORD record;",
            "    $MATCHED record;",
        ) + (1..NESTING).flatMap { listOf("    $SAVED$it jsonb;", "    $GATHERED$it jsonb;", "    $CALLER$it jsonb;") } +
            kept.filter { it != OUT }.map { "    $it jsonb[];" } + listOfNotNull("    $PLANNER text[];".takeIf { nestedLoops }) + listOf(
            "BEGIN",
            indent(body.joinToString("\n")),
            "END",
        )).joinToString("\n")
        val digest = sha256(org.drivine.cypher.text.JavaText.utf8(text)).joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') }
        val function = "pg_temp.drivine_cypher_${digest.take(24)}"
        // The body is quoted with dollars, by a tag no text in it holds: a text of `$cy$` would end it early.
        val quote = (sequenceOf("\$cy\$") + generateSequence(1) { it + 1 }.map { "\$cy$it\$" }).first { it !in text }
        return "CREATE OR REPLACE FUNCTION $function($PARAMS jsonb) RETURNS SETOF json LANGUAGE plpgsql AS $quote\n$text\n$quote;\n" +
            "SELECT cy.result FROM $function(CAST(\$${Parameters.OBJECT} AS jsonb)) AS cy (result)"
    }

    /**
     * Whether [step], a step of the procedure outside any loop, is a loop whose statements for each row are planned as nested
     * loops over the tables' indexes: with [JOIN_METHODS] off while it runs, and as they were after it (#609).
     * Postgres plans a statement the loop runs for each row on its first runs, and may keep that plan for all the rows
     * after. Two of the loop's reads were planned to scan a whole table, so each row read all of it, and the loop took
     * time in step with the square of its rows:
     *
     * - A read of a table by its key, where the loop adds to the table: a `MERGE` reading its pattern, a `SET` of what the
     *   loop made, in an `ON CREATE`, a `CALL { … }` or a `FOREACH`. A table vacuumed while empty, as autovacuum leaves one,
     *   has statistics that say it holds nothing, and its plan from the first rows, a scan of the few rows there, was kept
     *   as the loop filled the table. `MATCH (n) MERGE (n)-[:R]->(n)` took 28.6 s over 20,000 nodes, and 0.4 s on a table
     *   never vacuumed, which Postgres takes to have ten pages.
     * - A read of the rows of a `CALL { … }` for one row, which `jsonb_array_elements` gives, joined to a table: Postgres
     *   takes such a list to hold 100 rows, and below some 20,000 nodes plans to hash a scan of the whole table. A
     *   `MATCH (n) CALL (n) { SET n.y = n.i RETURN n.i AS j } RETURN count(j)` took 17 s over 20,000 nodes just made, and
     *   0.6 s over the same nodes once a `SET` of each had grown the table past that. With seq scans and hash and merge
     *   joins off, a table analyzed while empty but not yet truncated, as an autoanalyze that runs just after a `DELETE`
     *   of every node leaves it, was taken to hold one row, and the read was planned to materialize a scan of the whole of
     *   its key's index and filter that for the row's node: 91 s over 20,000 nodes (#631, drivine-python#430).
     *   Materialization is off with them, so the index is read by the row's key.
     *
     * So planned, each read is by an index, and the loops take 0.4 s to 0.7 s over 20,000 rows. A loop with neither read is
     * planned as it was, and its procedure is the same text: `MATCH (n) SET n.x = 1` reads its nodes by their keys from a
     * table it adds nothing to. A loop outside all others reads only the procedure's own rows, no table, so the settings
     * change the plans of the statements it runs for each row alone. Set with `set_config(…, true)`, they are put back by no
     * exception block where the loop fails: the failure aborts the transaction, or the savepoint it is rolled back to, and
     * Postgres undoes the settings with it.
     *
     * A read for each row that no index answers is no faster for it: one that counted 20,000 nodes for each of 2,000 rows
     * took 1.2 s to 2.0 s either way, and one that joined 20,000 relationships to their nodes for each row 1.7 times as long.
     */
    private fun plannedAsNestedLoops(step: ProcedureStep): Boolean {
        if (step !is ProcedureStep.Loop) return false
        val statements = sqlOf(step.body)
        val tables = listOf(nodes, edges)
        fun inserts(statement: String, table: String) = statement.startsWith("INSERT INTO $table ")
        fun reads(statement: String, table: String) = !inserts(statement, table) && Regex("""\b${Regex.escape(table)}\b""").containsMatchIn(statement)
        val grown = tables.filter { table -> statements.any { inserts(it, table) } }
        return statements.any { statement -> tables.any { reads(statement, it) && (it in grown || JSON_LIST in statement) } }
    }

    /** The SQL of each step of [program], and of the steps in its loops and conditions. */
    private fun sqlOf(program: List<ProcedureStep>): List<String> = program.flatMap { step ->
        when (step) {
            is ProcedureStep.Select -> listOf("SELECT ${step.expression}${step.from}")
            is ProcedureStep.Loop -> listOf(step.query) + sqlOf(step.body)
            is ProcedureStep.If -> listOf(step.condition) + sqlOf(step.body)
            is ProcedureStep.Execute -> listOf(step.statement)
            is ProcedureStep.Return -> listOf(step.query)
            is ProcedureStep.Let, is ProcedureStep.Raise, is ProcedureStep.Kept, is ProcedureStep.Keep -> emptyList()
        }
    }

    override fun returnRows(query: String) = listOf("RETURN QUERY SELECT CAST(cy_q.result AS json) FROM (\n${indent(query)}\n) cy_q;")

    /**
     * Places past [MOST_PLACES] change no double, the least of which is near 4.9E-324, and Postgres's `numeric` overflows
     * on a precision as large as a billion: so a precision is held to them, as Neo4j gives the number back. A CASE, not
     * `LEAST`, which passes over a null where a null precision rounds to null.
     */
    override fun roundPlaces(number: String, precision: String) = super.roundPlaces(number, heldPlaces(precision))

    /** Where the statement is given NaN or an infinity, 0 for NaN, as Neo4j casts Java's signum of it: `numeric`'s `SIGN` gives NaN. */
    override fun signOf(number: String) =
        if (!nonFinite) super.signOf(number) else shared(number) { (n) -> "CASE WHEN $n = 'NaN' THEN 0 ELSE ${super.signOf(n)} END" }

    override fun roundTo(number: String, precision: String, mode: RoundingMode) = super.roundTo(number, heldPlaces(precision), mode)

    private fun heldPlaces(precision: String) = shared(precision) { (p) -> "CASE WHEN $p > $MOST_PLACES THEN $MOST_PLACES ELSE $p END" }

    /**
     * The vector as pgvector reads it, its text: `[1.0, 0.0, 0.0]` as JSON writes a list is a vector's text. Where it is null,
     * of another size than the index's, or of no length measured by cosine, the statement fails as it runs ([failure]); a
     * list of anything but numbers fails as pgvector reads it.
     */
    override fun queryVector(json: String, index: org.drivine.schema.VectorIndexSpec): String {
        val text = "CAST($json AS text)"
        val vector = "CAST($text AS vector)"
        val name = index.effectiveName
        val noLength = if (index.similarity == org.drivine.schema.SimilarityFunction.COSINE) {
            "WHEN vector_norm($vector) = 0 THEN CAST(${failure("The index '$name' measures by cosine, which a vector of no length has none of:", text)} AS text) "
        } else ""
        return "CASE WHEN ${isJsonNull(json)} THEN CAST(${failure("db.index.vector.queryNodes() takes its vector as a list of numbers, not", "'null'")} AS text) " +
            "WHEN vector_dims($vector) <> ${index.dimensions} THEN CAST(${failure("The index '$name' is of vectors of ${index.dimensions} dimensions, and the query vector has", "vector_dims($vector)")} AS text) " +
            noLength + "ELSE $text END"
    }

    override fun failed(failure: String) = "to_jsonb($failure)"

    /**
     * A text that is no whole number, cast to one: Postgres fails with the text in its message. Joined by `concat`, which
     * is stable, not immutable, so the planner does not work out a failure of constants alone before any row, as it
     * works out an immutable `||` and cast in a branch of a CASE no row takes: `round(1.5, -2)` over no rows.
     */
    override fun failure(message: String, value: String) = "CAST(concat(${literal("$message ")}, $value) AS integer)"

    /**
     * [failure] with an empty text read out of [of] beside it: `concat` keeps an `IF` or a `CASE` from working out a failure
     * of constants, but not the planner's estimate of a comparison, which works out a stable function of constants in each
     * branch of a `CASE` whose test it can't: a relationship's properties matched against `1 / n.i` failed every row, in a
     * `MERGE` and an `OPTIONAL MATCH`, where no truth value was read (drivine-cypher-spec#399). Read out of the row, it is not
     * a constant, so it is worked out only where a row takes its branch; it is no volatile function, which would keep the
     * comparison from an index.
     */
    override fun failureOf(message: String, text: String, of: String) = "CAST(concat(${literal("$message ")}, $text, left(CAST($of AS text), 0)) AS integer)"

    override fun raise(message: String) = "RAISE EXCEPTION USING MESSAGE = ${literal(message)};"

    override fun idOf(json: String, key: String?) = if (key != null) "CAST($json ->> ${literal(key)} AS bigint)" else "CAST($json #>> '{}' AS bigint)"

    override fun appended(list: String, item: String) = "($list || jsonb_build_array($item))"

    override fun emptyKept() = "'{}'"

    /**
     * PL/pgSQL extends a local array in place where it is assigned `array_append` of itself, so each row is a step that
     * does not grow with the rows kept: `||` on a `jsonb` list copied the list for each (#588). Not by `SELECT … INTO`,
     * which is a query, and passes the array as a copy.
     */
    override fun keep(list: String, item: String) = "$list := array_append($list, CAST($item AS jsonb));"

    override fun keptRows(list: String) = "to_jsonb($list)"

    override fun stripNulls(json: String) = "jsonb_strip_nulls(CAST($json AS jsonb))"

    override fun merged(props: String, map: String) = "jsonb_strip_nulls($props || CAST($map AS jsonb))"

    override fun withoutLabel(labels: String, label: String) = "($labels - ${literal(label)})"

    companion object {
        /** The planner's settings a loop's statements for each row are planned with off: see [plannedAsNestedLoops]. */
        private val JOIN_METHODS = listOf("enable_seqscan", "enable_hashjoin", "enable_mergejoin", "enable_material")

        /** The procedure's variable that holds [JOIN_METHODS] as they were before a loop planned with them off. */
        private const val PLANNER = "cy_planner"

        /** How a query reads the rows of a JSON list: see [plannedAsNestedLoops]. */
        private const val JSON_LIST = "jsonb_array_elements("

        /**
         * The characters of a text in a list that [codePoints] orders by their code points: at most 4 bytes each, 32 bits, which
         * are 16,000 places, and Postgres holds 16,383 after a number's point.
         */
        private const val CODE_POINT_PREFIX = 500

        /** The most places `round()` rounds to: past them, a double, the least of which is near 4.9E-324, has no digit. */
        private const val MOST_PLACES = 400

        /** A text Postgres reads as a `numeric`, with the ASCII spaces around it that `CAST` skips: tab to CR, and the space. */
        private const val NUMERIC_TEXT = """^[\x09-\x0d ]*[+-]?([0-9]+\.?[0-9]*|\.[0-9]+)([eE][+-]?[0-9]+)?[\x09-\x0d ]*$"""

        /** A number Cypher writes, as [cypherNumberText] gives it, ending where Postgres's `$` ends a text: at its end alone. */
        private val CYPHER_NUMBER_TEXT = cypherNumberText("$")

        /** Cypher's spaces, as the characters `btrim` takes off. */
        private val CYPHER_SPACE_CHARS = CYPHER_SPACES.flatten().joinToString(" || ", "(", ")") { "chr($it)" }

        /**
         * What Java's `String.trim` takes off a text's ends, U+0000 to the space, but U+0000, which Postgres's texts hold
         * none of: Postgres's `\s` takes Unicode's spaces too, which leave a name of NaN or an infinity no name.
         */
        private const val JAVA_SPACE = """[\x01-\x20]"""

        /** The names of NaN and the infinities, as [SqlCypherCompiler.NAN_NAME] and the others, with [JAVA_SPACE] around them. */
        private val JAVA_NAN = NAN_NAME.replace("""\s""", JAVA_SPACE)
        private val JAVA_INFINITY = INFINITY_NAME.replace("""\s""", JAVA_SPACE)
        private val JAVA_NEGATIVE_INFINITY = NEGATIVE_INFINITY_NAME.replace("""\s""", JAVA_SPACE)

        /**
         * A piece of a regular expression as Postgres reads it, one of which is every `^` that anchors, and none any other `^`:
         * an escape, `\cX`'s character with it, a character class, with what it names, `[:alpha:]`, `[.-.]` and `[=a=]`, and
         * its own escapes, or one character.
         */
        private const val TOKEN = """\\c.|\\.|\[\^?\]?(?:\[:[a-z]+:\]|\[\.\]?[^\]]*\.\]|\[=\]?[^\]]*=\]|\\c.|\\[^c]|[^\]\\])*\]|."""

        /** [TOKEN] under the flag `x`, where a `#` starts a comment, which a `[` in it opens no class in. */
        private const val TOKEN_X = "#[^\\n]*|$TOKEN"

        /** An exponent of [EXPONENT_BOUND] or more, its sign kept as its first group, 0s before it allowed. */
        private const val LARGE_EXPONENT = """([eE][+-]?)0*[1-9][0-9]{4,}"""

        /** The exponent [bounded] holds a larger one to: past a double's range either way, and well within `numeric`'s. */
        private const val EXPONENT_BOUND = 10000

        /**
         * Where a decimal rounds to an infinity as a double, half an ulp past the greatest, 2^1024 - 2^970
         * (1.797693134862315807937…e308), here a little past it, so a text between the two is read as the number it is.
         */
        private const val DOUBLE_OVERFLOW = "1.79769313486231580794e308"

        /**
         * Up to which a decimal rounds to 0.0 as a double, half the least, 2^-1075 (2.470328229206232720882…e-324), here a
         * little past it.
         */
        private const val DOUBLE_UNDERFLOW = "2.4703282292062327209e-324"

        /**
         * Below it, `exp` is nearer 0 than the least double, half of 2^-1074, and Java gives 0.0: ln(2^-1075) is
         * -745.13321910194120…, and this is the least double Java's `exp` gives more than 0.0 for.
         */
        private const val EXP_UNDERFLOW = "-745.1332191019411"

        /** A literal as [literalJson] writes it, its text's quotes doubled. */
        private val LITERAL_JSON = Regex("CAST\\('((?:[^']|'')*)' AS jsonb\\)")

        /** 2^53, from which a whole float may be stored as another number than it is ([exactJson]). */
        private const val EXACT_DOUBLES = 9_007_199_254_740_992L

        /** 2^63, past a long's range. */
        private const val TWO_TO_63 = "9223372036854775808"

        /** The float 2^63 as Postgres holds it, its shortest decimal. */
        private const val FLOAT_2_63 = "9223372036854776000"

        /** Long max, the integer [exactJson] makes of the float 2^63. */
        private const val LONG_MAX = "9223372036854775807"

        /** Long min, the integer [exactJson] makes of the float -2^63. */
        private const val LONG_MIN = "-9223372036854775808"

        /** Where the numbers that stand for the infinities begin, past any double's, which is under 1.8e308: see the class. */
        private const val INFINITE = "1e309"

        /** The numbers that stand for NaN and the infinities, written as JSON: see the class. */
        private const val NOT_A_NUMBER_JSON = "to_jsonb(2e309 + 0.5)"
        private const val INFINITY_JSON = "to_jsonb(1e309 + 0.5)"
        private const val NEGATIVE_INFINITY_JSON = "to_jsonb(-1e309 - 0.5)"

        private val NOT_A_NUMBER: BigDecimal = BigDecimal.parseString("2e309").add(BigDecimal.parseString("0.5"))
        private val INFINITY: BigDecimal = BigDecimal.parseString(INFINITE).add(BigDecimal.parseString("0.5"))
        private val NEGATIVE_INFINITY: BigDecimal = INFINITY.negate()

        // Their texts, written out in full, once: bignum writes a number of 310 digits slowly, off the JVM 0.1 ms or more
        // a time, and a statement given NaN writes them for each value it turns into text.
        private val NOT_A_NUMBER_TEXT: String by lazy { NOT_A_NUMBER.toPlainString() }
        private val INFINITY_TEXT: String by lazy { INFINITY.toPlainString() }
        private val NEGATIVE_INFINITY_TEXT: String by lazy { NEGATIVE_INFINITY.toPlainString() }

        /** The text of the number [standIn] gives [value]. */
        internal fun standInText(value: Double): String = when {
            value.isNaN() -> NOT_A_NUMBER_TEXT
            value > 0 -> INFINITY_TEXT
            else -> NEGATIVE_INFINITY_TEXT
        }

        /**
         * SPIKE: `BigDecimal.valueOf(d).setScale(1).toPlainString()` from the double's JVM text, `1.0E7` → `10000000.0`, for a
         * whole double: the shortest decimal, written out in full with one place.
         */
        internal fun wholePlain(text: String): String {
            val negative = text.startsWith("-")
            val (mantissa, exponent) = text.removePrefix("-").split('E').let { it[0] to (it.getOrNull(1)?.toInt() ?: 0) }
            val (whole, fraction) = mantissa.split('.').let { it[0] to it.getOrElse(1) { "" } }
            val digits = whole + fraction
            val at = whole.length + exponent
            val integer = (if (at >= digits.length) digits + "0".repeat(at - digits.length) else digits.substring(0, maxOf(at, 0))).trimStart('0')
            return if (integer.isEmpty()) "0.0" else (if (negative) "-" else "") + integer + ".0"
        }

        /** The number a statement given [value], NaN or an infinity, writes for it: see the class. */
        internal fun standIn(value: Double): BigDecimal = when {
            value.isNaN() -> NOT_A_NUMBER
            value > 0 -> INFINITY
            else -> NEGATIVE_INFINITY
        }

        /**
         * The double the number [number] in the rows of a statement given NaN or an infinity is: NaN where it stands for it, as
         * [standIn] writes it, and an infinity where it is past any double's, as the number that stands for one is.
         */
        @DrivineInternalApi
        fun read(number: BigDecimal): Double = when {
            number.compareTo(NOT_A_NUMBER) == 0 -> Double.NaN
            number >= BigDecimal.parseString(INFINITE) -> Double.POSITIVE_INFINITY
            number <= BigDecimal.parseString(INFINITE).negate() -> Double.NEGATIVE_INFINITY
            else -> number.doubleValue(exactRequired = false)
        }
    }
}
