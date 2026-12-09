package org.drivine.cypher.sql

/**
 * Oracle's SQL for temporal values: see [TemporalSql]. Oracle reads ISO 8601 text as a JSON value's moment,
 * and has no time of day apart from a day, so a time of day is read on 1970-01-01. Its intervals keep months
 * apart from days. `ADD_MONTHS` and `MONTHS_BETWEEN` take the last day of a month to the last day of another,
 * where Cypher keeps the day of the month, so months are added and counted from the first of the month.
 *
 * @param procedural whether the statement is a block, which reads its own clock
 * @param storedEra the graph whose store keeps the functions [era] and [date] call (see `OracleCypherCompiler.eraFunction`),
 * or null where it may keep none: then each renumbers a year BC inline
 * @param callsStored called where [era] or [date] calls one of the store's functions
 * @param declaredKey where the store keeps no [storedKey] function, the name of one the query declares for itself, declared
 * by the call; null where it may declare none, in a block or a reduce()'s step, and the key is written inline
 */
class OracleTemporalSql(
    shared: (List<String>, (List<String>) -> String) -> String,
    private val procedural: () -> Boolean,
    storedEra: String? = null,
    private val callsStored: () -> Unit = {},
    private val declaredKey: () -> String? = { null },
) : TemporalSql(shared) {

    /** The store's function [era] calls, where it keeps one. */
    private val storedEraText = storedEra?.let(OracleCypherCompiler::eraName)

    /** The store's function [date] calls, where it keeps one. */
    private val storedEraDate = storedEra?.let(OracleCypherCompiler::eraDateName)

    /** The store's function [storedKey] calls, where it keeps one. */
    private val storedTemporalKey = storedEra?.let(OracleCypherCompiler::temporalKeyName)


    /** Oracle holds no date before 4712 BC, as its timestamp is read. */
    override val firstYear = -4711
    override fun local(text: String, kind: Temporal) = when (kind) {
        Temporal.DATE -> "TO_TIMESTAMP(${eraOf(text)}, 'SYYYY-MM-DD')"
        Temporal.LOCAL_DATE_TIME -> iso(eraOf(text), "TIMESTAMP")
        Temporal.DATE_TIME -> iso(eraOf(text, zoned = true), "TIMESTAMP")
        Temporal.LOCAL_TIME -> iso("'1970-01-01T' || $text", "TIMESTAMP")
        Temporal.TIME -> iso("'1970-01-01T' || ${unzoned(text)}", "TIMESTAMP")
        Temporal.DURATION -> error("a duration is no moment")
    }

    /**
     * Where the store keeps the era functions, its era function refuses a nanosecond past the microsecond as it reads the
     * text, once (drivine4j#421): a moment's text is read through it where the test of a year from 1000 on leaves it, which
     * a text past the microsecond is ([Temporal.adPattern]), and a time of day's, which has no such test, is given through it.
     * A text that may be either is tested by [Temporals] instead: the function renumbers a moment's year BC, which [local]
     * would renumber again, so `-0044-02-29` read as a time of day's base was `-0046-02-29`, no date.
     */
    override fun heldMicros(text: String, kinds: List<Temporal>): String? {
        val era = storedEraText ?: return null
        val times = kinds.filter { it == Temporal.LOCAL_TIME || it == Temporal.TIME }
        if (times.isEmpty()) return text
        if (times.size < kinds.size) return null
        callsStored()
        return "$era($text)"
    }

    override fun utc(text: String, kind: Temporal) = when (kind) {
        Temporal.DATE_TIME -> "CAST(SYS_EXTRACT_UTC(${iso(eraOf(text), "TIMESTAMP WITH TIME ZONE")}) AS TIMESTAMP)"
        Temporal.TIME -> "CAST(SYS_EXTRACT_UTC(${iso("'1970-01-01T' || $text", "TIMESTAMP WITH TIME ZONE")}) AS TIMESTAMP)"
        else -> local(text, kind)
    }

    /**
     * Oracle numbers a year BC from -1, with no year 0, in ISO text as in its own: so 1 BC, the year `0000`, is `-0001`,
     * and 45 BC, the year `-0044`, is `-0045`. See [bcOnly]. Where the store keeps it, a function does that, the text
     * written once: the test and the regular expression wrote it four times, and Oracle's hard parse of a statement grows
     * with each copy, to over a minute for a subquery's temporal arithmetic (drivine#572). A function a query declares,
     * `WITH FUNCTION`, would add its own compile to every such statement's parse, and runs in no block, nor a reduce's step.
     */
    override fun era(text: String): String {
        if (storedEraText != null) {
            if (readsAd(text)) return text
            callsStored()
            return "$storedEraText($text)"
        }
        return shared(listOf(text)) { (t) ->
            bcOnly(t, "ASCII($t) < $BC_BELOW", "REGEXP_REPLACE($t, '^(-[0-9]{4}|0000)', TO_CHAR(TO_NUMBER(REGEXP_SUBSTR($t, '^-?[0-9]{4}')) - 1, 'FM0000'))")
        }
    }

    /**
     * The digits the text opens with, and their sign; but the year of the timestamp where the text is [knownAd], whose year
     * Oracle numbers so too, as reading the timestamp's is quicker on Oracle than a regular expression.
     */
    override fun textYear(text: String, kind: Temporal) = when {
        kind != Temporal.DATE && kind != Temporal.LOCAL_DATE_TIME && kind != Temporal.DATE_TIME -> null
        readsAd(text) -> extract("YEAR", local(text, kind))
        else -> "TO_NUMBER(REGEXP_SUBSTR($text, '^-?[0-9]+'))"
    }

    /**
     * Where it may be BC ([bcOnly]), `SYYYY` writes a year with its sign, as Oracle numbers it. Where the store keeps it, a
     * function renumbers it, the timestamp written once (see [era]).
     */
    override fun date(timestamp: String, then: String): String {
        if (storedEraDate != null && !readsAd(timestamp)) {
            callsStored()
            return "$storedEraDate(LTRIM(TO_CHAR($timestamp, 'SYYYY-MM-DD$then')))"
        }
        return bcOnly(
            timestamp, "$timestamp < TIMESTAMP '0001-01-01 00:00:00'",
            "REGEXP_REPLACE(LTRIM(TO_CHAR($timestamp, 'SYYYY-MM-DD$then')), '^-[0-9]{4}', TO_CHAR(EXTRACT(YEAR FROM $timestamp) + 1, 'FM0000'))",
            super.date(timestamp, then),
        )
    }

    /**
     * The clock as a query starts. A block reads it once, into its variable [NOW], where each statement of the block
     * would read it as that statement starts, and a statement's clock is one in Cypher.
     */
    override val now get() = if (procedural()) NOW else CLOCK

    /** The store's [OracleCypherCompiler.temporalKeyFunction], where it keeps the era's functions: the inline SQL is long. */
    override fun storedKey(text: String, kind: Temporal): String? = storedKeyOf(text, "'${kind.function}'")

    /**
     * Where the store keeps none, the query's own copy of it, declared before the query as `WITH FUNCTION`, which takes no
     * privilege to make: written inline, Oracle took minutes to plan a statement that worked out a key of a sum of a kind it
     * reads from the store (#161).
     */
    override fun storedKeyOf(text: String, kind: String): String? =
        storedTemporalKey?.let { callsStored(); "$it($kind, $text)" } ?: declaredKey()?.let { "$it($kind, $text)" }

    override fun integer(text: String) = "TO_NUMBER($text)"

    override fun digits(n: String, width: Int) = "LPAD(TO_CHAR($n), $width, '0')"

    override fun div(a: String, b: String) = "TRUNC($a / $b)"

    override fun matches(text: String, pattern: String) = "REGEXP_LIKE($text, $pattern)"

    override fun group(text: String, pattern: String, group: Int) = "REGEXP_SUBSTR($text, $pattern, 1, 1, NULL, $group)"

    override fun number(text: String) = "TO_NUMBER($text)"

    override fun sortable(timestamp: String) = "TO_CHAR($timestamp, 'YYYY-MM-DD\"T\"HH24:MI:SS.FF6')"

    override fun micros(timestamp: String) = "TO_CHAR($timestamp, 'FF6')"

    override fun dayOfWeek(timestamp: String) =
        shared(listOf(timestamp)) { (t) -> "(TRUNC(CAST($t AS DATE)) - TRUNC(CAST($t AS DATE), 'IW') + 1)" }

    /**
     * The first of the month [months] later, by `ADD_MONTHS`, which takes a day; then the day of the month, or the
     * month's last where it has fewer, and the time of day with the fraction of a second.
     */
    override fun addMonths(timestamp: String, months: String) = shared(listOf(timestamp, months)) { (t, m) ->
        shared(listOf("ADD_MONTHS(TRUNC(CAST($t AS DATE), 'MM'), $m)")) { (first) ->
            "(CAST($first AS TIMESTAMP) + NUMTODSINTERVAL(LEAST(EXTRACT(DAY FROM $t), EXTRACT(DAY FROM LAST_DAY($first))) - 1, 'DAY') + " +
                "($t - CAST(TRUNC(CAST($t AS DATE)) AS TIMESTAMP)))"
        }
    }

    override fun addTime(timestamp: String, days: String, seconds: String) =
        "($timestamp + NUMTODSINTERVAL($days, 'DAY') + NUMTODSINTERVAL($seconds, 'SECOND'))"

    /** The months between the calendar months, less one where [to]'s day and time of the month are short of [from]'s. */
    override fun monthsBetween(from: String, to: String) = shared(listOf(from, to)) { (f, t) ->
        val (since, until) = listOf(f, t).map { "TO_CHAR($it, 'DDHH24MISSFF6')" }
        shared(listOf("((${year(t)} - ${year(f)}) * 12 + EXTRACT(MONTH FROM $t) - EXTRACT(MONTH FROM $f))")) { (m) ->
            "($m - CASE WHEN $m > 0 AND $until < $since THEN 1 WHEN $m < 0 AND $until > $since THEN -1 ELSE 0 END)"
        }
    }

    override fun secondsBetween(from: String, to: String) = shared(listOf(from, to)) { (f, t) ->
        val interval = "($t - $f)"
        "(EXTRACT(DAY FROM $interval) * 86400 + EXTRACT(HOUR FROM $interval) * 3600 + EXTRACT(MINUTE FROM $interval) * 60 + EXTRACT(SECOND FROM $interval))"
    }

    /**
     * `TRUNC` of a date to a format model: `IYYY` is the first day of the ISO week-based year. A millennium, a century
     * and a decade are the year less its years into the span (see [YEARS_OF]), as months before the year's first day.
     */
    override fun truncate(unit: String, timestamp: String): String? {
        val format = mapOf(
            "year" to "YYYY", "weekYear" to "IYYY", "quarter" to "Q", "month" to "MM", "week" to "IW", "day" to "DD", "hour" to "HH24", "minute" to "MI",
        )[unit]
        return when {
            format != null -> "CAST(TRUNC(CAST($timestamp AS DATE), '$format') AS TIMESTAMP)"
            unit == "second" -> "CAST(CAST($timestamp AS DATE) AS TIMESTAMP)"
            unit == "millisecond" -> "TO_TIMESTAMP(TO_CHAR($timestamp, 'SYYYY-MM-DD HH24:MI:SS.FF3'), 'SYYYY-MM-DD HH24:MI:SS.FF3')"
            unit == "microsecond" -> timestamp
            unit in YEARS_OF -> shared(listOf(timestamp)) { (t) ->
                "CAST(ADD_MONTHS(TRUNC(CAST($t AS DATE), 'YYYY'), -12 * MOD(${year(t)}, ${YEARS_OF.getValue(unit)})) AS TIMESTAMP)"
            }
            else -> null
        }
    }

    /** The moment the ISO 8601 text [text] writes, as Oracle reads it out of JSON, as [type]. */
    private fun iso(text: String, type: String) = "JSON_VALUE(JSON_SCALAR($text), '\$' RETURNING $type)"

    companion object {
        /** The clock as the query that reads it starts, in UTC. */
        const val CLOCK = "CAST(SYS_EXTRACT_UTC(SYSTIMESTAMP) AS TIMESTAMP)"

        /** The variable a block reads [CLOCK] into as it starts. */
        const val NOW = "cy_now"
    }
}
