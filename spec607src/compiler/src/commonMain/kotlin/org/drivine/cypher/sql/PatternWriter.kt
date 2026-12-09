package org.drivine.cypher.sql

/**
 * A regular expression of `=~` that the statement gives, read as Java reads it, as Neo4j does, and written as the regular
 * expressions of Postgres or Oracle read the same: their escapes and classes are their own, and each takes many of Java's for
 * something else with no error (#504, #506). What a store has nothing for is refused by name. A pattern that needs nothing
 * written over is left as it is, and so is one that isn't read here, as one Java refuses: the store answers for it.
 *
 * What is written is still given to the store's `=~` (`SqlCypherCompiler.matches`), which holds it to the whole text, with its
 * flags, the line starts of `(?m)`, `\z`, `(?:` and the backreferences as the store reads them.
 *
 * What is written, refused and left is listed in the module's README, "`=~`'s patterns".
 *
 * Java's line terminators are `\n`, `\r`, `\r\n`, U+0085, U+2028 and U+2029, where the stores know `\n` alone: `.` is written as
 * the class of what isn't one, and on Postgres `$` and `\Z` as matching before one that ends the text too; Oracle, which has
 * no lookahead, refuses a `$` or `\Z` that more of the pattern follows (#505).
 *
 * Left as the stores read them, alike on every SQL store: `\w`, `\b` and `\d` over Unicode's letters, POSIX's `[[:alpha:]]`,
 * and `\n` as the one line terminator `^` and `$` know under the flag `m`.
 */
internal class PatternWriter private constructor(private val given: String, private val store: Dialect) {

    /** The pattern given with what it quotes, `\Q…\E`, escaped: Java writes it so before it reads it, in a class and a comment too. */
    private val pattern = unquoted(given)

    /** How a store's regular expressions are written. */
    enum class Dialect { POSTGRES, ORACLE }

    /** What the pattern is refused for: the refusal's text. */
    private class Refused(message: String) : Exception(message)

    /** What isn't read here: the pattern is left as it is. */
    private class Unread : Exception()

    /** The pattern written over, null where it needs none; or why it is refused. */
    class Written(val pattern: String?, val refusal: String?)

    private val out = StringBuilder()
    private var i = 0
    private var dotAll = false
    private var comments = false
    private var multiline = false
    private var backreferences = false

    /** Where what is written ended when a quantifier was last written, or -1, and when the `{` of one was. */
    private var quantified = -1
    private var counted = -1

    /** Where what is written ended when a backreference was last written, or -1. */
    private var referenced = -1

    /** Where the last `(` that opens a group ends in [out]. */
    private var opened = -1

    /** Whether a group that captures nothing was written that the pattern doesn't have. */
    private var grouped = false

    private fun write(): String {
        val flags = FLAGS.matchAt(pattern, 0)?.groupValues?.get(1)
        if (flags != null) {
            i = flags.length + 3
            dotAll = 's' in flags
            comments = 'x' in flags
            multiline = 'm' in flags
        }
        val unchanged = i
        while (i < pattern.length) one()
        // Under x nothing is written over but where something else is, as the stores skip what Java skips: with it, the flag is gone.
        val kept = if (flags == null) "" else (if (comments) flags.filter { it != 'x' } else flags).let { if (it.isEmpty()) "" else "(?$it)" }
        if (grouped && backreferences && store == Dialect.ORACLE) refuse("a class or an escape beside a backreference", "which Oracle's groups, numbered anew, don't answer")
        // An empty pattern is null to Oracle.
        if (needed && out.isEmpty()) out.append("()")
        if (!comments) return pattern.substring(0, unchanged) + out
        return if (needed) kept + out else given
    }

    /** Whether something was written over, apart from what the flag `x` skips. */
    private var needed = pattern != given

    private fun over(text: String) {
        needed = true
        out.append(text)
    }

    private fun one() {
        val c = pattern[i]
        when {
            comments && c in SPACES -> i++
            comments && c == '#' -> comment()
            c == '\\' -> escape()
            c == '[' -> charClass()
            // Java's matches before a line break that ends the text too, as Oracle's does: at a pattern's end, nothing is left to read it.
            (c == '^' || c == '$') && multiline && store == Dialect.ORACLE -> lineAnchor(c)
            c == '$' && store == Dialect.POSTGRES && !multiline && i < pattern.length - 1 -> { over(BEFORE_END); i++ }
            // Java's matches before a line terminator that ends the text too, which what follows it may read: Oracle has no lookahead.
            c == '$' && store == Dialect.ORACLE && !multiline && followed(i + 1) -> refuse("$ with more of the pattern after it", "which Java matches before a line terminator that ends the text")
            // Java's matches no line terminator, where the stores' match all but \n.
            c == '.' && !dotAll -> { over(bracket(true, LINE_TERMINATORS, emptyList())); counted = -1; i++ }
            else -> {
                // Two pieces x set apart that would be read as one without it.
                if (comments && c == '?' && out.length == opened && pattern[i - 1] != '(') refuse("a space between ( and ? under the flag x", "which is read its own way")
                // Oracle reads it as a quantifier of a quantifier; Postgres refuses it.
                if (c == '+' && store == Dialect.ORACLE && out.length == quantified) refuse("a possessive quantifier", "which gives nothing back")
                if (c in '0'..'9' && out.length == referenced) over("[$c]") else out.append(c)
                when (c) {
                    '(' -> opened = out.length
                    '*', '+', '?' -> if (out.length - 1 != opened) quantified = out.length
                    '{' -> counted = out.length
                    '}' -> if (counted >= 0 && COUNT.matches(out.substring(counted, out.length - 1))) quantified = out.length
                }
                if (c != '}' && c !in '0'..'9' && c != ',' && c != '{') counted = -1
                i++
            }
        }
    }

    /**
     * `^` or `$` under the flag `m`, which Oracle matches at a line break only where nothing reads past it: answered where the
     * pattern starts or ends with it, in no group and beside no alternative. There `$` is always so, and `^` is, but over the
     * empty text, which Oracle's `=~` tells apart ([Patterns.startsAtLine]).
     */
    private fun lineAnchor(c: Char) {
        val body = FLAGS.matchAt(pattern, 0)!!.value.length
        if ('|' in pattern || i != (if (c == '^') body else pattern.length - 1)) refuse("$c under the flag m but as its first or last character", "which Oracle matches its own way")
        if (c == '^') out.append(c) else over("")
        i++
    }

    /**
     * Whether more of the pattern than a group's close follows the anchor that ends before [from]: an alternative after it is
     * passed over to its group's close, as what follows that group follows the anchor too (`((a$)|b)\r`).
     */
    private fun followed(from: Int): Boolean {
        var at = from
        // How deep in an alternative passed over, or -1.
        var passing = -1
        while (at < pattern.length) {
            val c = pattern[at]
            when {
                comments && c in SPACES -> at++
                comments && c == '#' -> while (at < pattern.length && pattern[at] !in LINE_ENDS) at++
                c == ')' -> { passing = if (passing > 0) passing - 1 else -1; at++ }
                c == '|' -> { if (passing < 0) passing = 0; at++ }
                passing < 0 -> return true
                c == '\\' -> at += 2
                c == '[' -> at = classEnd(at)
                else -> { if (c == '(') passing++; at++ }
            }
        }
        return false
    }

    /** Past the `]` that closes the class whose `[` is at [from], a class within it held, as [classBody] reads one. */
    private fun classEnd(from: Int): Int {
        var at = from + if (pattern.startsWith("^", from + 1)) 2 else 1
        // A `]` first is itself.
        if (pattern.getOrNull(at) == ']') at++
        var depth = 1
        while (at < pattern.length && depth > 0) {
            when (pattern[at]) {
                '\\' -> at++
                '[' -> depth++
                ']' -> depth--
            }
            at++
        }
        return at
    }

    private fun comment() {
        needed = true
        while (i < pattern.length && pattern[i] !in LINE_ENDS) i++
    }

    private fun refuse(what: String, why: String): Nothing =
        throw Refused("The regular expression '$given' writes $what, $why: " + (if (store == Dialect.ORACLE) "Oracle" else "Postgres") + " has nothing that reads it as Java does (drivine-cypher-spec#506).")

    /** An escape outside a class. */
    private fun escape() {
        val start = i
        when (val next = pattern.getOrNull(i + 1) ?: throw Unread()) {
            'b', 'B' -> {
                if (pattern.startsWith("{", i + 2)) refuse("\\$next{…}", "a boundary of its own kind")
                if (store == Dialect.ORACLE) refuse("\\$next", "a word boundary")
                over(if (next == 'b') "\\y" else "\\Y")
                i += 2
            }
            'G', 'X', 'N' -> refuse("\\$next", "an escape of Java's own")
            'Z' -> when {
                store == Dialect.POSTGRES -> { over(BEFORE_END); i += 2 }
                // As `$` is, above: Oracle's \Z matches before a \n that ends the text alone.
                followed(i + 2) -> refuse("\\Z with more of the pattern after it", "which Java matches before a line terminator that ends the text")
                else -> raw(2)
            }
            'R' -> {
                grouped = true
                i += 2
                // One that repeats never parts "\r\n", as Java's doesn't: one that doesn't may.
                val repeats = repeats(start)
                if (repeats && store == Dialect.ORACLE) refuse("\\R repeated", "which takes \\r\\n for one line break alone")
                over("(?:\r\n|" + (if (repeats) "(?!\r\n)" else "") + bracket(false, VERTICAL, emptyList()) + ")")
            }
            'h', 'v', 'H', 'V', 'p', 'P' -> {
                val (ranges, negated) = property()
                over(outside(negated, ranges))
            }
            'n', 't', 'r', 'f' -> if (store == Dialect.POSTGRES) raw(2) else { over(literal(char())) }
            'x', 'u', '0', 'c', 'a', 'e' -> {
                val text = char()
                // A digit straight after a backreference would be read as its number's next: in a class it isn't.
                over(if (out.length == referenced && text.single0to9()) "[$text]" else literal(text))
            }
            else -> {
                val reference = next in '1'..'9'
                if (reference) backreferences = true
                // What was quoted is written as itself.
                if (pattern != given && next.code < 128 && !next.isLetterOrDigit()) { over(literal(next.toString())); i += 2 } else raw(2)
                if (reference) referenced = out.length
            }
        }
        check(i > start)
    }

    private fun String.single0to9() = length == 1 && this[0] in '0'..'9'

    /**
     * Whether a quantifier follows, or closes the group that what starts at [start] is all of: but `?` or `{0,1}` of a group,
     * which Java may take back, as it takes nothing else repeated here.
     */
    private fun repeats(start: Int): Boolean {
        val before = pattern.substring(0, start)
        if (pattern.startsWith(")", i) && (before.endsWith("(") || before.endsWith("(?:"))) return pattern.getOrElse(i + 1) { ' ' } in "*+{" && !OPTIONAL.matchesAt(pattern, i + 1)
        while (comments && i < pattern.length && (pattern[i] in SPACES || pattern[i] == '#')) if (pattern[i] == '#') comment() else i++
        return pattern.getOrElse(i) { ' ' } in "*+?{"
    }

    private fun raw(length: Int) {
        out.append(pattern, i, i + length)
        i += length
    }

    /** [text], one character, as itself outside a class. */
    private fun literal(text: String) = if (text.length == 1 && text[0] in META) "\\$text" else text

    /** The character the escape at [i] writes, past it. */
    private fun char(): String = text(codePoint())

    private fun text(code: Int) = if (code > 0xFFFF) charArrayOf((0xD7C0 + (code shr 10)).toChar(), (0xDC00 + (code and 0x3FF)).toChar()).concatToString() else code.toChar().toString()

    private fun codePoint(): Int {
        val kind = pattern[i + 1]
        i += 2
        val code = when (kind) {
            'n' -> 0x0A
            't' -> 0x09
            'r' -> 0x0D
            'f' -> 0x0C
            'a' -> 0x07
            'e' -> 0x1B
            'c' -> (pattern.getOrNull(i++) ?: throw Unread()).code xor 64
            'x' -> if (pattern.startsWith("{", i)) {
                val end = pattern.indexOf('}', i).also { if (it < 0) throw Unread() }
                hex(pattern.substring(i + 1, end)).also { i = end + 1 }
            } else digits(2)
            'u' -> {
                val first = digits(4)
                // A pair of surrogates is one character.
                val low = if (first in 0xD800..0xDBFF && pattern.startsWith("\\u", i)) pattern.substring(i + 2, minOf(i + 6, pattern.length)).toIntOrNull(16) else null
                if (low != null && low in 0xDC00..0xDFFF) {
                    i += 6
                    0x10000 + ((first - 0xD800) shl 10) + (low - 0xDC00)
                } else first
            }
            else -> {
                // Octal, \0 then one to three digits, the first of three at most 3.
                var n = 0
                var read = 0
                while (read < 3 && pattern.getOrNull(i) in '0'..'7' && n * 8 + (pattern[i] - '0') <= 255) {
                    n = n * 8 + (pattern[i++] - '0')
                    read++
                }
                if (read == 0) throw Unread()
                n
            }
        }
        if (code !in 0..0x10FFFF) throw Unread()
        if (code == 0) refuse("the character U+0000", "which no text there holds")
        if (code in 0xD800..0xDFFF) refuse("half of a surrogate pair", "which is no character")
        return code
    }

    private fun digits(count: Int): Int = hex(pattern.substring(i, minOf(i + count, pattern.length)).also { if (it.length < count) throw Unread() }).also { i += count }

    private fun hex(digits: String): Int = digits.takeIf { d -> d.isNotEmpty() && d.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' } }?.toIntOrNull(16) ?: throw Unread()

    /** The characters `\h`, `\v`, `\p{…}` or its negation at [i] names, past it, and whether it is negated. */
    private fun property(): Pair<List<IntRange>, Boolean> {
        val kind = pattern[i + 1]
        i += 2
        if (kind in "hH") return HORIZONTAL to (kind == 'H')
        if (kind in "vV") return VERTICAL to (kind == 'V')
        val name = if (pattern.startsWith("{", i)) {
            val end = pattern.indexOf('}', i).also { if (it < 0) throw Unread() }
            pattern.substring(i + 1, end).also { i = end + 1 }
        } else (pattern.getOrNull(i++) ?: throw Unread()).toString()
        return (POSIX[name] ?: refuse("\\$kind{$name}", "a class of characters by a name other than POSIX's")) to (kind == 'P')
    }

    /** A class of [ranges] outside any other: one negated is written to match a line break on Postgres as Java's does. */
    private fun outside(negated: Boolean, ranges: List<IntRange>): String {
        val text = bracket(negated, ranges, emptyList())
        if (store == Dialect.ORACLE || !negated || dotAll || ranges.any { '\n'.code in it }) return text
        grouped = true
        return "(?:$text|\\n)"
    }

    /** A class, read as Java reads it: what it holds, joined, as a class within a class is, and whether all of it is negated. */
    private inner class Read {
        val ranges = mutableListOf<IntRange>()

        /** The classes it names that the stores write as they are: `\d`, `\w`, `\s`, `[:alpha:]`. */
        val named = mutableListOf<String>()

        /** What it holds that is all characters but some: `\D`, `\W`, `\S`, and `\P`, `\H` and `\V`, as they are written outside a class. */
        val negatives = mutableListOf<String>()
        var rewritten = false
    }

    private fun charClass() {
        val start = i
        val negated = pattern.startsWith("^", i + 1)
        val read = Read()
        classBody(read, if (negated) i + 2 else i + 1)
        val raw = pattern.substring(start, i)
        val inOracle = store == Dialect.ORACLE
        val held = read.ranges.any { '\n'.code in it } || read.named.any { it == "\\s" || it == "[:space:]" || it == "[:cntrl:]" } || "\\D" in read.negatives || "\\W" in read.negatives
        when {
            !read.rewritten && !comments && !(inOracle && '\\' in raw) && (inOracle || !negated || dotAll || held) -> out.append(raw)
            // Postgres's negated class matches no line break, but under s.
            !read.rewritten && !comments && !inOracle -> { grouped = true; over("(?:$raw|\\n)") }
            read.negatives.isEmpty() || (!inOracle && !read.rewritten) || !negated && store == Dialect.POSTGRES && read.negatives.all { it.length == 2 } -> {
                val text = bracket(negated, read.ranges, read.named + if (inOracle) emptyList() else read.negatives)
                val rewrite = !inOracle && negated && !dotAll && !held
                val written = if (rewrite) "(?:$text|\\n)" else text
                if (rewrite) grouped = true
                if (comments && !read.rewritten && !rewrite && !(inOracle && '\\' in raw)) out.append(written) else over(written)
            }
            !negated -> {
                val parts = read.negatives + if (read.ranges.isEmpty() && read.named.isEmpty()) emptyList() else listOf(bracket(false, read.ranges, read.named))
                if (parts.size > 1) grouped = true
                over(if (parts.size == 1) parts.single() else "(?:" + parts.joinToString("|") + ")")
            }
            // The word characters but `_`, the one set of them written so often.
            read.negatives == listOf("\\W") && read.named.isEmpty() && read.ranges.isNotEmpty() && read.ranges.all { it == '_'.code..'_'.code } -> over("[[:alnum:]]")
            read.negatives.size == 1 && read.ranges.isEmpty() && read.named.isEmpty() && read.negatives.single() in OPPOSITE -> over(OPPOSITE.getValue(read.negatives.single()))
            else -> refuse("the class $raw", "a negated class that holds a negated one")
        }
    }

    /** Reads a class from [from], past its `[` or `[^`, to past its `]`, into [read]. */
    private fun classBody(read: Read, from: Int, depth: Int = 1) {
        if (depth > MAX_DEPTH) refuse("more than $MAX_DEPTH classes within a class", "each joined to the next")
        i = from
        var first = true
        while (true) {
            val c = pattern.getOrNull(i) ?: throw Unread()
            when {
                comments && c in SPACES -> { needed = true; i++; continue }
                comments && c == '#' -> { comment(); continue }
                c == ']' && !first -> { i++; return }
                c == '&' && pattern.startsWith("&&", i) -> refuse("&& in a class", "an intersection of classes")
                // Java drops it.
                comments && c == '&' && (pattern.getOrElse(i + 1) { 'a' } in SPACES || pattern.startsWith("#", i + 1)) -> refuse("& before a space in a class under the flag x", "which is read its own way")
                c == '[' -> {
                    val posix = NAMED.matchAt(pattern, i)
                    if (posix != null) {
                        read.named += posix.value
                        i += posix.value.length
                    } else {
                        if (pattern.startsWith("^", i + 1)) refuse("a negated class within a class", "which is joined to it")
                        read.rewritten = true
                        classBody(read, i + 1, depth + 1)
                    }
                }
                c == '\\' && pattern.getOrElse(i + 1) { ' ' } in "dws" -> { read.named += pattern.substring(i, i + 2); i += 2 }
                c == '\\' && pattern.getOrElse(i + 1) { ' ' } in "DWS" -> { read.negatives += pattern.substring(i, i + 2); i += 2 }
                // `\v` before a hyphen is the one character U+000B, to Java.
                c == '\\' && pattern.getOrElse(i + 1) { ' ' } in "hvHVpP" && !pattern.startsWith("\\v-", i) -> {
                    read.rewritten = true
                    val (ranges, negated) = property()
                    if (negated) read.negatives += outside(true, ranges) else read.ranges += ranges
                }
                else -> {
                    // A hyphen that isn't first or last, which each store reads its own way.
                    if (c == '-' && i > from && pattern.getOrNull(i + 1) != ']') read.rewritten = true
                    val low = member(read)
                    if (comments) while (pattern.getOrElse(i) { 'a' } in SPACES || pattern.getOrElse(i) { 'a' } == '#') {
                        if (pattern[i] == '#') comment() else { needed = true; i++ }
                    }
                    val after = pattern.getOrNull(i + 1)
                    if (pattern.getOrNull(i) == '-' && after != null && after != ']' && after != '[') {
                        i++
                        if (comments && (after in SPACES || after == '#')) refuse("a range with a space in it under the flag x", "which is read its own way")
                        if (after == '\\' && pattern.getOrElse(i + 1) { ' ' } in "dwsDWShHVpP") throw Unread()
                        val high = member(read)
                        if (high < low) throw Unread()
                        read.ranges += low..high
                    } else read.ranges += low..low
                }
            }
            first = false
        }
    }

    /** One character of a class at [i], past it: itself, or the one its escape writes. */
    private fun member(read: Read): Int {
        val c = pattern[i]
        if (c != '\\') {
            val code = codePoints(pattern.substring(i, minOf(i + 2, pattern.length))).first()
            i += if (code > 0xFFFF) 2 else 1
            return code
        }
        val next = pattern.getOrNull(i + 1) ?: throw Unread()
        if (next in "ntrf") return codePoint()
        if (next == 'v') {
            read.rewritten = true
            i += 2
            return 0x0B
        }
        if (next in "xu0cae") {
            read.rewritten = true
            return codePoint()
        }
        if (next.isLetterOrDigit() && next.code < 128) throw Unread()
        val code = codePoints(pattern.substring(i + 1, minOf(i + 3, pattern.length))).first()
        i += if (code > 0xFFFF) 3 else 2
        return code
    }

    private fun codePoints(text: String): List<Int> {
        val codes = mutableListOf<Int>()
        var at = 0
        while (at < text.length) {
            val c = text[at++]
            if (c.isHighSurrogate() && at < text.length && text[at].isLowSurrogate()) codes += 0x10000 + ((c.code - 0xD800) shl 10) + (text[at++].code - 0xDC00) else codes += c.code
        }
        return codes
    }

    /** A class of [ranges] and [named], as the store reads one. */
    private fun bracket(negated: Boolean, ranges: List<IntRange>, named: List<String>): String {
        val open = if (negated) "[^" else "["
        if (store == Dialect.POSTGRES) {
            fun one(code: Int) = text(code).let { if (it in POSTGRES_CLASS) "\\$it" else it }
            return open + ranges.joinToString("") { if (it.first == it.last) one(it.first) else one(it.first) + "-" + one(it.last) } + named.joinToString("") + "]"
        }
        // Oracle has no escape in a class: what it reads there by its place is put where it reads it as itself, never a range's end.
        val alone = mutableSetOf<Int>()
        val spans = mutableListOf<IntRange>()
        for (range in ranges) {
            var (low, high) = range.first to range.last
            while (low <= high && low in ORACLE_PLACED) alone += low++
            while (high > low && high in ORACLE_PLACED) alone += high--
            if (low == high) alone += low else if (low < high) spans += low..high
        }
        fun at(c: Char) = if (c.code in alone) c.toString() else ""
        val names = named.map { ORACLE_NAMED[it] ?: it }
        val rest = alone.filter { it !in ORACLE_PLACED }.sorted().joinToString("") { text(it) }
        val body = spans.joinToString("") { text(it.first) + "-" + text(it.last) } + rest + names.joinToString("")
        if (alone == setOf('^'.code) && spans.isEmpty() && names.isEmpty()) return if (negated) "[^^]" else "\\^"
        // `]` first, `^` not first, `-` last, and neither `[` nor a backslash before what would join it.
        val (caret, hyphen) = at('^') to at('-')
        val placed = at(']') + body + at('\\') + at('[')
        return if (placed.isEmpty() && caret.isNotEmpty() && !negated) "$open$hyphen$caret]" else "$open$placed$caret$hyphen]"
    }

    companion object {
        private val FLAGS = Regex("""\(\?([a-z]+)\)""")
        private val COUNT = Regex("[0-9]+(,[0-9]*)?")

        /** How deep classes within a class are read, a call for each: a pattern has few. */
        private const val MAX_DEPTH = 100
        private val OPTIONAL = Regex("""\{0+,0*1\}""")
        private val NAMED = Regex("""\[:[a-z]+:\]""")
        private const val SPACES = " \t\n\u000B\u000C\r"
        private const val LINE_ENDS = "\n\r\u0085  "
        /**
         * Where Java's `$` without the flag `m`, and its `\Z`, match on Postgres: the text's end, or before a line terminator that
         * ends it, `\r\n` one of them, so never between its `\r` and `\n`. Postgres's own `\Z` is the end alone.
         */
        private const val BEFORE_END = "(?:(?=(?:\r\n|[\r\u0085\u2028\u2029])?\\Z)|(?<!\r)(?=\n\\Z))"
        private const val META = "\\.[]{}()*+?^$|"
        private const val POSTGRES_CLASS = "\\[]^-"
        private val ORACLE_PLACED = "\\[]^-".map { it.code }.toSet()
        private val ORACLE_NAMED = mapOf("\\d" to "[:digit:]", "\\w" to "[:alnum:]_", "\\s" to "[:space:]")
        private val OPPOSITE = mapOf("\\D" to "\\d", "\\W" to "\\w", "\\S" to "\\s")

        private fun ranges(text: String): List<IntRange> = text.chunked(2).map { it[0].code..it[1].code }
        /** Java's line terminators but `\r\n`, which is two of them: what `.` matches none of, but under the flag `s`. */
        private val LINE_TERMINATORS = ranges("\n\n\r\r\u0085\u0085\u2028\u2029")
        private val VERTICAL = ranges("\n\r\u0085\u0085  ")
        private val HORIZONTAL = ranges("  \t\t    ᠎᠎      　　")

        /** POSIX's classes as Java's `\p{…}` reads them, of ASCII. */
        private val POSIX = mapOf(
            "Lower" to ranges("az"), "Upper" to ranges("AZ"), "ASCII" to listOf(1..0x7F), "Alpha" to ranges("azAZ"), "Digit" to ranges("09"),
            "Alnum" to ranges("azAZ09"), "Punct" to ranges("!/:@[`{~"), "Graph" to ranges("!~"), "Print" to ranges(" ~"),
            "Blank" to ranges("  \t\t"), "Cntrl" to listOf(1..0x1F, 0x7F..0x7F), "XDigit" to ranges("09afAF"), "Space" to ranges("  \t\r"),
        )

        /**
         * [pattern] with each text it quotes, `\Q…\E`, written with its characters escaped, as Java's `Pattern` first writes it:
         * a digit that starts one as `\x3d`, which a backreference before it doesn't read on.
         */
        private fun unquoted(pattern: String): String {
            val text = StringBuilder()
            var at = 0
            while (at < pattern.length) {
                if (pattern[at] != '\\' || pattern.getOrNull(at + 1) != 'Q') {
                    val end = minOf(pattern.length, at + if (pattern[at] == '\\') 2 else 1)
                    text.append(pattern, at, end)
                    at = end
                    continue
                }
                val end = pattern.indexOf("\\E", at + 2).let { if (it < 0) pattern.length else it }
                for (k in at + 2 until end) {
                    val c = pattern[k]
                    when {
                        c in '0'..'9' -> text.append(if (k == at + 2) "\\x3$c" else "$c")
                        c.code < 128 && !c.isLetter() -> text.append('\\').append(c)
                        else -> text.append(c)
                    }
                }
                at = minOf(pattern.length, end + 2)
            }
            return text.toString()
        }

        fun written(pattern: String, store: Dialect): Written =
            try {
                val writer = PatternWriter(pattern, store)
                try {
                    writer.write().let { Written(it.takeIf { written -> written != pattern }, null) }
                } catch (unread: Unread) {
                    // Java skips a space in an escape too (`\x6 1`), where the stores don't.
                    if (writer.comments) writer.refuse("an escape or a class under the flag x that isn't read here", "as it may hold a space")
                    throw unread
                }
            } catch (refused: Refused) {
                Written(null, refused.message)
            } catch (unread: Unread) {
                Written(null, null)
            }
    }
}
