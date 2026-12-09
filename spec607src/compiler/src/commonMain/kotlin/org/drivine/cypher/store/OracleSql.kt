package org.drivine.cypher.store

import org.drivine.DrivineInternalApi
import org.drivine.schema.SimilarityFunction

/**
 * The Oracle SQL the compiler writes that drivine4j's `org.drivine.backend.oracle.OracleSql` writes too, and the
 * expressions the store's DDL (`store.ddl.OracleDdl`) makes its indexes, side tables and property graph over: drivine4j's
 * calls these, so each is written once.
 */
@DrivineInternalApi
object OracleSql {
    fun literal(text: String): String = "'${text.replace("'", "''")}'"

    /**
     * [text] as a `CLOB` literal, in pieces a PL/SQL string literal holds (32,767 bytes at most): a function's DDL that
     * `EXECUTE IMMEDIATE` runs may be longer, as the graph's function of temporal arithmetic is. A text that fits is [literal].
     */
    fun clob(text: String): String =
        if (text.length <= CLOB_PIECE) literal(text) else text.chunked(CLOB_PIECE).joinToString(" || ") { "TO_CLOB(${literal(it)})" }

    /** The characters each piece of [clob] holds: a quarter of a PL/SQL literal's bytes, as a character may take four. */
    private const val CLOB_PIECE = 8_000

    /** One step of a JSON path: a key, quoted when it must be, so a key with a dot in it is one key. */
    fun step(key: String): String =
        if (PLAIN_KEY.matches(key) && key !in JSON_WORDS) key else "\"${key.replace("\\", "\\\\").replace("\"", "\\\"")}\""

    /** A key a JSON path writes bare: what SQL would take for an identifier. */
    private val PLAIN_KEY = Regex("[A-Za-z_][A-Za-z0-9_]*")

    /** The words a JSON path reads as values, not keys. */
    private val JSON_WORDS = setOf("true", "false", "null")

    /** The path of the property [key], as a SQL literal. */
    fun path(key: String, suffix: String = ""): String {
        require(key.isNotEmpty()) { "A property name is empty: an empty name is no property a statement can read." }
        return literal("$.${step(key)}$suffix")
    }

    /**
     * The path of the property the keys [keys] lead to, each of a map in the one before, as a SQL literal: `'$.p.text'`, or
     * with [suffix] after it, `'$.p.text.type()'`.
     */
    fun path(keys: List<String>, suffix: String = ""): String = path(keys.first(), keys.drop(1).joinToString("") { key ->
        require(key.isNotEmpty()) { "A property name is empty: an empty name is no property a statement can read." }
        ".${step(key)}"
    } + suffix)

    /** The property [key] of the node or relationship [alias], read as text. The stamp ([Stamps.PROPERTY]) is a column of its own. */
    fun property(alias: String, key: String): String =
        if (key == Stamps.PROPERTY) "$alias.stamp" else "JSON_VALUE($alias.props, ${path(key)})"

    /**
     * The property [key] of [alias] read as a number, and null where it is none: what the schema marker is ordered by
     * (`store.marker`).
     */
    fun number(alias: String, key: String): String = "JSON_VALUE($alias.props, ${path(key)} RETURNING NUMBER)"

    /**
     * Whether the node [alias] carries [label], written so the index over labels can answer it: the
     * form for a statement that reads every node of a label. A label is data, so it is written into
     * the path, quoted.
     */
    fun hasLabel(alias: String, label: String): String =
        "JSON_EXISTS($alias.labels, ${literal("$[*]?(@ == ${quoted(label)})")})"

    /**
     * Whether the node [alias] carries [label], written so the index over labels cannot answer it:
     * the form for a node that is found some other way, by its id or at the end of a relationship.
     * Given the choice, Oracle reads every node of the label and tests each for the id, where the
     * index over the id gives the one node. The label is looked for by its text: see [holdsLabel].
     */

    /**
     * Whether the JSON array of labels [labels] holds [label], told by its text. `JSON_SERIALIZE` writes the array
     * compactly, `["A","B"]`; with its brackets made commas and `,"` put after it, `,"A","B","`, each label is
     * `,"label","`, and the label is looked for as that. The trims take one bracket at each end, since a label's quote
     * stands beside each, and no labels at all leave `,,"`, which holds no label. Matched there, the needle is a whole
     * label. Its first quote follows a comma, so isn't escaped: it opens a label or closes one. If it opens one, the
     * label's text runs to the first unescaped quote, which is the one that closes the needle's label. If it closes one, a comma and an opening quote
     * follow, which the needle has only when the label is `,`, and then the quote after that closes a label `,`.
     * The label is written as `JSON_SERIALIZE` writes it ([serialized]), so one holding a control character is
     * found, and one holding `","` is not taken for two.
     */
    fun holdsLabel(labels: String, label: String): String =
        "INSTR(',' || LTRIM(RTRIM(JSON_SERIALIZE($labels), ']'), '[') || ',\"', ${literal(",${serialized(label)},\"")}) > 0"

    /**
     * The class of the property [key] of the JSON [props], as a range index or a uniqueness constraint holds it beside its
     * [indexKey], written with Oracle's built-ins alone, as an index over a function of the store's would be disabled where
     * the function is made again (ORA-30554): a temporal value's tag's kind (`$t`), else the JSON's kind by its `type()`, a
     * binary double and a number as one, `number`. A `VARCHAR2(16)`, so the two fit an index's key. Null where the key is,
     * so a value the index holds no key of (a list, an empty text, a text past 4,000 bytes) is constrained by none, as before.
     * Two values are equal, as Neo4j has them, where their classes and their keys are.
     */
    fun indexClass(props: String, key: String): String = classAt(props, "$.${step(key)}")

    /** [indexClass] of the JSON value [json] itself, as a statement compares a value with a property its index holds. */
    fun valueClass(json: String): String = classAt(json, "$")

    /** [indexClass] of the value at the JSON path [at], written bare, of [json]. */
    private fun classAt(json: String, at: String): String =
        "CASE WHEN ${keyAt(json, at)} IS NOT NULL THEN CASE ${type(json, at)} WHEN 'object' THEN JSON_VALUE($json, ${literal("$at.\"${ValueLayout.KIND}\"")} RETURNING VARCHAR2(16)) " +
            "WHEN 'double' THEN 'number' ELSE ${type(json, at)} END END"

    /**
     * The key of the property [key] of the JSON [props], beside its [indexClass]: a temporal value's tag's sort key `s`, or its
     * text `v` where it has none, a duration's; a number's exact digits, `TO_CHAR(…, 'TM9')`, so that a `NUMBER` and a binary
     * double of the same whole value are one key, and integers past 2^53 stay apart; any other double as `d` and its 17
     * significant digits, which tell any two doubles apart; any other value as `JSON_VALUE` reads it. A tag's key and text are
     * read only where the value is an object: Oracle's path is lax, and reads `s` of a list's one item, so a list that holds
     * one temporal value would be keyed as that value, and a unique index refuse the two side by side.
     *
     * A binary double is read whole to its digits by halves at 2^32: Oracle makes no `NUMBER` of a double exactly, `CAST` and
     * `TO_NUMBER` rounding to 17 digits, and `JSON_SERIALIZE` and `RETURNING NUMBER` write the double 2^53 as
     * `9007199254740993`; each half, worked out in binary double, is exact, and so is `NUMBER`'s arithmetic of the two. Kept to
     * the range of a long, so no `CAST` overflows: `CASE` takes its branches in order.
     */
    fun indexKey(props: String, key: String): String = keyAt(props, "$.${step(key)}")

    /** [indexKey] of the JSON value [json] itself, as a statement compares a value with a property its index holds. */
    fun valueKey(json: String): String = keyAt(json, "$")

    /** [indexKey] of the value at the JSON path [at], written bare, of [json]. */
    private fun keyAt(json: String, at: String): String {
        val d = "JSON_VALUE($json, ${literal(at)} RETURNING BINARY_DOUBLE)"
        val whole = "TO_CHAR(${wholeNumber(d)}, 'TM9')"
        // A tag's key and text are read of an object alone: Oracle's path is lax, and `$.k.s` of a list of one tag is its item's.
        return "CASE ${type(json, at)} WHEN 'object' THEN COALESCE(JSON_VALUE($json, ${literal("$at.${ValueLayout.KEY}")}), JSON_VALUE($json, ${literal("$at.${ValueLayout.TEXT}")})) " +
            "WHEN 'number' THEN TO_CHAR(JSON_VALUE($json, ${literal(at)} RETURNING NUMBER), 'TM9') " +
            "WHEN 'double' THEN CASE WHEN $d = FLOOR($d) AND $d >= -9223372036854775808 AND $d < 9223372036854775808 THEN $whole ELSE 'd' || TO_CHAR($d) END " +
            "ELSE JSON_VALUE($json, ${literal(at)}) END"
    }

    /**
     * The binary double [d], a whole number within a long's range, as the `NUMBER` it is, exactly: by halves at 2^32, as
     * [indexKey] reads one, for Oracle makes no `NUMBER` of a double exactly (see [indexKey]).
     */
    fun wholeNumber(d: String): String = "CAST(FLOOR($d / 4294967296) AS NUMBER) * 4294967296 + CAST($d - FLOOR($d / 4294967296) * 4294967296 AS NUMBER)"

    /** The JSON kind of the value at [at] of [json], by the `type()` item method: `string`, `number`, `double`, `boolean` … */
    private fun type(json: String, at: String) = "JSON_VALUE($json, ${literal("$at.type()")} RETURNING VARCHAR2(16))"

    /**
     * [indexClass] and [indexKey] of the property [key] of the node [alias], where the node carries [label], and null where
     * it does not: the two expressions of the index a range index makes over the nodes of its label (see `OracleDdl`). A
     * comparison with them is met only by a node of the label, so the one index answers both the label and the property.
     */
    fun labelledIndex(alias: String, label: String, key: String): List<String> =
        listOf(indexClass(props(alias), key), indexKey(props(alias), key)).map { "CASE WHEN ${hasLabel(alias, label)} THEN $it END" }

    /**
     * The property [key] of the node [alias] read as text where it carries [label], and null where it does not: what a labelled
     * index held in the store layout 1, which no index of layout 2 holds ([labelledIndex]). drivine4j's own reads of a node by a
     * property call it until they compare the property's class and key, as the compiler does.
     */
    fun labelled(alias: String, label: String, key: String): String =
        "CASE WHEN ${hasLabel(alias, label)} THEN JSON_VALUE($alias.props, ${path(key)}) END"

    /**
     * [indexClass] and [indexKey] of the property [key] of the node [alias], where the node carries [label] and has each of
     * [keys], and null where it does not: the expressions of a uniqueness constraint's index over [keys], two for each. A
     * unique index skips a row only where every column is null, so a node without the label or one of the properties is not
     * constrained. Of a constraint over the one property [key], the same values as [labelled] on every node.
     */
    fun uniqueIndex(alias: String, label: String, keys: List<String>, key: String): List<String> {
        val constrained = (listOf(hasLabel(alias, label)) + keys.map { "JSON_EXISTS(${props(alias)}, ${path(it)})" }).joinToString(" AND ")
        return listOf(indexClass(props(alias), key), indexKey(props(alias), key)).map { "CASE WHEN $constrained THEN $it END" }
    }

    /**
     * The text a full-text search reads of the property [key] of [alias], a CLOB: a temporal value's tag's text `v` (see
     * [ValueLayout]), any other value's as `JSON_VALUE` reads it. Oracle Text's document, a side table's payload, reads it so too.
     */
    fun searchedText(alias: String, key: String): String =
        "COALESCE(JSON_VALUE(${props(alias)}, ${path(key, ".${ValueLayout.TEXT}")} RETURNING CLOB), JSON_VALUE(${props(alias)}, ${path(key)} RETURNING CLOB))"

    /** The `props` column of [alias], or of the table itself for the empty alias. */
    private fun props(alias: String) = if (alias.isEmpty()) "props" else "$alias.props"

    /**
     * Whether the node [alias] carries [label], written so the index over labels cannot answer it: the form for a node
     * that is found some other way, by its id or at the end of a relationship, and the test a side table's trigger makes.
     * The label is looked for by its text: see [holdsLabel].
     */
    fun carriesLabel(alias: String, label: String): String = holdsLabel("$alias.labels", label)

    /** The embedding stored under [key] of the node [alias], as a vector. */
    fun embedding(alias: String, key: String): String = "TO_VECTOR(JSON_QUERY($alias.props, ${path(key)} RETURNING CLOB))"

    /**
     * Whether the embedding stored under [key] of [alias] is of [dimensions]: a search measures only those, as Oracle
     * refuses to measure vectors of two sizes against each other, and a vector index holds only those, so a node written
     * with another is left out of it and not refused.
     */
    fun holdsEmbedding(alias: String, key: String, dimensions: Int): String = "VECTOR_DIMENSION_COUNT(${embedding(alias, key)}) = $dimensions"

    /** The distance a vector index is built with for [similarity], and a search by it must name. */
    fun metric(similarity: SimilarityFunction): String = when (similarity) {
        SimilarityFunction.COSINE -> "COSINE"
        SimilarityFunction.EUCLIDEAN -> "EUCLIDEAN_SQUARED"
    }

    /**
     * The score the graph engines give for a [distance] by [similarity], measured by [metric]: in `[0, 1]`, higher the nearer.
     * Oracle's cosine distance is `1 - cos`, so the score is `(1 + cos) / 2`; its squared Euclidean distance is `d²`, so the
     * score is `1 / (1 + d²)`.
     */
    fun score(similarity: SimilarityFunction, distance: String): String = when (similarity) {
        SimilarityFunction.COSINE -> "(2 - $distance) / 2"
        SimilarityFunction.EUCLIDEAN -> "1 / (1 + $distance)"
    }

    /** Whether the node or relationship [alias] has the property [key] at all. The stamp ([Stamps.PROPERTY]) is a column of its own. */
    fun hasProperty(alias: String, key: String): String =
        if (key == Stamps.PROPERTY) "$alias.stamp IS NOT NULL" else "JSON_EXISTS($alias.props, ${path(key)})"

    /**
     * Whether the node [alias] carries every one of [labels]: with [scanned], the first as the index over labels answers it
     * ([hasLabel]), for a statement that reads every node of it, and the rest, or every one without it, by their text
     * ([carriesLabel]).
     */
    fun hasLabels(alias: String, labels: List<String>, scanned: Boolean = false): String {
        require(labels.isNotEmpty()) { "A node is tested for one label or more." }
        return labels.withIndex().joinToString(" AND ") { (i, label) -> if (scanned && i == 0) hasLabel(alias, label) else carriesLabel(alias, label) }
    }

    /** One node in a `GRAPH_TABLE`'s `MATCH`, named [variable], that meets [where]. */
    fun node(variable: String, where: String): String = "($variable IS node WHERE $where)"

    /** The columns a row of a node has in the property graph: those of the table, and the map the graph makes of them ([transform]). */
    val NODE_COLUMNS: List<String> = listOf("nid", "labels", "props", "stamp", "doc")

    /**
     * The query [query] of a subquery that a condition reads, `EXISTS (…)`, `x IN (…)` or the count a `COUNT { … }` or a
     * quantifier compares, with Oracle's subquery coalescing turned off for it ([NO_COALESCE_SQ]). The hint is written in the
     * query's first hint comment, beside any it has (`SELECT /*+ CARDINALITY(i1 1) NO_COALESCE_SQ */`), as Oracle reads that
     * comment alone. A query that does not open with a `SELECT` is read from a derived table whose `SELECT` holds the hint.
     *
     * Oracle 23.26 merges two subqueries of one condition into one, and merged an `OR` of two correlated ones wrongly, keeping
     * only the rows the first one matched: `MATCH (g:GuideUser) WHERE EXISTS { (g)-[:IS_WEB_USER]->(:Anonymous) } OR EXISTS {
     * (g)-[:IS_WEB_USER]->(:Registered) } RETURN g.uuid` gave one guide where Neo4j gives two (drivine-cypher-spec#252). The
     * hint helps only where it is written in the subquery itself: given to the statement, it is not, and neither are
     * `NO_OR_EXPAND`, `NO_UNNEST` or `NO_JSON_TABLE_TRANSFORM`. A query already hinted so is given back as it is.
     */
    fun uncoalesced(query: String): String {
        // Only a query that starts so holds one: searched for whole, a long one took time off the JVM (drivine-cypher-spec#561).
        val hinted = if (query.startsWith("SELECT /*+ ")) HINTS.find(query) else null
        return when {
            hinted != null && NO_COALESCE_SQ in hinted.groupValues[1].split(' ') -> query
            hinted != null -> "SELECT /*+ ${hinted.groupValues[1]} $NO_COALESCE_SQ */" + query.substring(hinted.value.length)
            query.startsWith("SELECT ") -> "SELECT /*+ $NO_COALESCE_SQ */ " + query.removePrefix("SELECT ")
            else -> "SELECT /*+ $NO_COALESCE_SQ */ * FROM (\n${query.prependIndent("    ")}\n)"
        }
    }

    /** The hint that keeps Oracle from merging a subquery with another of the same condition: see [uncoalesced]. */
    const val NO_COALESCE_SQ = "NO_COALESCE_SQ"

    /** The first hint comment of a query that opens with one, and the hints it holds. */
    private val HINTS = Regex("""^SELECT /\*\+ (.*?) \*/""")

    /**
     * Whether the rows of [query] are read from a table: a source named after a `FROM` or a `JOIN` of it, a table of the
     * graph's or `JSON_TABLE(…)`, and not `DUAL`, in it or in a derived table or a lateral query (`LATERAL`, `CROSS APPLY`,
     * `OUTER APPLY`) it reads from, outside its quoted texts and the `FROM` of an `EXTRACT(MONTH FROM …)`, which a temporal's
     * field is read by. A subquery within an expression of it, an `EXISTS (SELECT …)`, an `IN (SELECT …)` or a scalar
     * `(SELECT …)`, makes none of its rows, and what it reads is not counted. A query that reads no table reads only the row
     * it is in.
     */
    internal fun readsTable(query: String): Boolean {
        val text = query.split('\'').filterIndexed { i, _ -> i % 2 == 0 }.joinToString("''")
        fun wordBefore(at: Int): String {
            var end = at
            while (end > 0 && text[end - 1].isWhitespace()) end--
            var start = end
            while (start > 0 && (text[start - 1].isLetterOrDigit() || text[start - 1] == '_')) start--
            return text.substring(start, end)
        }
        fun subqueryAt(at: Int): Boolean {
            var start = at
            while (start < text.length && text[start].isWhitespace()) start++
            return text.startsWith("SELECT", start) || text.startsWith("WITH", start)
        }
        val sources = StringBuilder()
        var i = 0
        while (i < text.length) {
            if (text[i] == '(' && wordBefore(i) !in SOURCE_WORDS && subqueryAt(i + 1)) {
                var depth = 0
                while (i < text.length) {
                    if (text[i] == '(') depth++ else if (text[i] == ')' && --depth == 0) break
                    i++
                }
                sources.append(' ')
            } else {
                sources.append(text[i])
            }
            i++
        }
        return TABLE_READ.containsMatchIn(EXTRACTED.replace(sources, "EXTRACT("))
    }

    /** A source named after a `FROM` or a `JOIN`: see [readsTable]. */
    private val TABLE_READ = Regex("""\b(?:FROM|JOIN)\s+(?!\(|DUAL\b|LATERAL\s*\()\w""")

    /** The field and `FROM` of an `EXTRACT(… FROM …)`, which name no source: see [readsTable]. */
    private val EXTRACTED = Regex("""\bEXTRACT\s*\(\s*\w+\s+FROM\b""")

    /** The words before a derived table's or a lateral query's opening bracket: see [readsTable]. */
    private val SOURCE_WORDS = setOf("FROM", "JOIN", "LATERAL", "APPLY")

    /**
     * The ids bound as [parameter], a JSON array of each id's JSON text, as rows: each id's class and key, `id_class` and `id_key`,
     * as [IdSql.hasIdIn] reads them, so the index over a node's id ([IndexKey.column]) answers a join on them, beside its place
     * in the array, `pos`, counted from 1. Each is read as extended JSON, which a float id is written as (#474).
     */
    fun placedIds(parameter: String): String =
        "SELECT ${valueClass("JSON(v.json EXTENDED)")} AS id_class, ${valueKey("JSON(v.json EXTENDED)")} AS id_key, v.pos " +
            "FROM JSON_TABLE($parameter, '$[*]' COLUMNS (pos FOR ORDINALITY, json VARCHAR2(4000) PATH '$')) v"

    /** A JSON object of [entries], each a key and the expression for its value, laid out under the key. */
    fun jsonObject(entries: List<Pair<String, String>>): String =
        entries.joinToString(",\n    ", "JSON_OBJECT(\n    ", "\n    RETURNING JSON)") { (key, value) -> "${literal(key)} VALUE ${value.replace("\n", "\n    ")}" }

    /** The JSON array of [value] over the rows a query reads, in [order]. */
    fun arrayOf(value: String, order: String): String = "JSON_ARRAYAGG($value ORDER BY $order RETURNING JSON)"

    /** An empty JSON array. */
    const val EMPTY_ARRAY: String = "JSON('[]')"

    /**
     * The map a load returns for a node, put together from the columns of the row [alias] (`""` for the columns
     * themselves): its properties, with its labels under `labels` and its stamp under the property the graph engines store
     * it as. What the property graph's `doc` property is.
     */
    fun transform(alias: String): String {
        val of = if (alias.isEmpty()) "" else "$alias."
        return "JSON_TRANSFORM(${of}props, SET '$.labels' = ${of}labels, SET ${path(Stamps.PROPERTY)} = ${of}stamp)"
    }

    /** [text] as JSON writes a string. */
    fun quoted(text: String): String = "\"${text.replace("\\", "\\\\").replace("\"", "\\\"")}\""

    /**
     * [text] as Oracle's `JSON_SERIALIZE` writes a string, checked on Oracle Free 23 for every character: `"` and `\`
     * escaped; backspace, tab, newline, form feed and carriage return as `\b`, `\t`, `\n`, `\f` and `\r`; every other
     * character below U+0020, and U+007F, as `\u00XX` in upper case; U+2028 and U+2029 as `\u2028` and `\u2029`; and
     * every other character as it is.
     */
    fun serialized(text: String): String = buildString {
        append('"')
        for (c in text) {
            when (c) {
                '"' -> append("\\\"")
                '\\' -> append("\\\\")
                '\b' -> append("\\b")
                '\t' -> append("\\t")
                '\n' -> append("\\n")
                '\u000C' -> append("\\f")
                '\r' -> append("\\r")
                else -> if (c < ' ' || c == '\u007F' || c == '\u2028' || c == '\u2029') append("\\u").append(c.code.toString(16).uppercase().padStart(4, '0')) else append(c)
            }
        }
        append('"')
    }
}
