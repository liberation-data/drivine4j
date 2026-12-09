package org.drivine.cypher.host.regex

/**
 * A Java regular expression on `kotlin.text.Regex`, as Kotlin/Native and Kotlin/Wasm run one: the pattern rewritten so
 * their engine matches as Java's does with `UNICODE_CHARACTER_CLASS` ([HarmonyRewrite]), and its matches taken in turn as
 * Java's `Matcher.find` takes them. It runs on the JVM too, in the tests, where kotlin.text.Regex is java.util.regex
 * without `UNICODE_CHARACTER_CLASS`: the rewrite holds there as well (RegexOracleTest).
 */
internal class HarmonyPattern(java: String) : JavaPattern {

    private companion object {
        /**
         * The most of Harmony's nodes, each lookahead's counted again, that a match not repeating a group may pass and run
         * outside [withinStack]: on wasm some 210 bytes of stack a node at most (measured, #320), so 210 KB of the 984 KB
         * Node gives.
         */
        const val SHALLOW_PATH = 1_000L
    }

    private val rewritten = HarmonyRewrite.rewritten(java)

    private val regex = StackRoom.check(StackRoom.reserve(rewritten.path)).let { withinStack { Regex(rewritten.text) } }

    /**
     * Whether a match may take more of the stack than a host's is sure to have: where the pattern repeats a group, which
     * takes the stack again for each repetition, so for a longer text more ([HarmonyRewrite.Rewritten.deepens]), or where
     * its path is long. Only such a match is run [withinStack], which costs a call about 0.9 µs on wasm: of the patterns
     * the compiler and a full-text search write, only `Patterns.BACKREFERENCE` repeats a group, matched over a pattern
     * worked out as a statement runs (DrivinePatternsTest).
     */
    internal val deep = rewritten.deepens || rewritten.path.toLong() * (rewritten.scans + 1) > SHALLOW_PATH

    private inline fun <T> matching(crossinline block: () -> T): T = if (deep) withinStack { block() } else block()

    override fun find(text: String): List<String?>? = matching { find(text, 0)?.let { groups(it).map { group -> group?.value } } }

    /** The match's groups, Java's alone: without the groups the rewrite adds ([HarmonyRewrite.Rewritten.hidden]). */
    private fun groups(match: MatchResult): List<MatchGroup?> =
        if (rewritten.hidden.isEmpty()) match.groups.toList() else match.groups.filterIndexed { i, _ -> i !in rewritten.hidden }

    /**
     * The match from [start], the engine reading [text] through [StackRoom.guarded], at the places Java's search tries, read
     * as Java reads them. Java's search tries [start], and from there each character where its pattern has no supplementary
     * characters (Pattern.Start), or each code point (StartS, [HarmonyRewrite.Rewritten.supplementary]); Harmony's tries
     * each character. Between the halves of a pair Java reads each half as a lone surrogate (`(?=\D)` matches there, and
     * `[^\p{So}]?` and `.` take the low half), but Harmony takes no half of a pair alone, and matches there what takes no
     * character (`(?!\D)` in "😀"). So a place between halves that Java tries is tried here with the high half read as
     * U+0000 ([Unpaired]), which what looks back at it (`\b`, `$`, `(?m)^`) takes, as Java takes a lone high surrogate, for
     * no word character and no line break; and a match Harmony finds at one that Java doesn't try, or tries and fails, is
     * passed over.
     */
    private fun find(text: String, start: Int): MatchResult? {
        val read = StackRoom.guarded(text, rewritten)
        var from = start
        while (true) {
            val match = if (splits(text, from)) halves(read, from) ?: regex.find(read, from + 1) else regex.find(read, from)
            val first = match?.range?.first ?: text.length
            if (!rewritten.supplementary) for (at in from + 1..first) if (splits(text, at)) halves(read, at)?.let { return it }
            if (match == null || first == from || !splits(text, first)) return match
            from = first + 1
        }
    }

    /** The match at [at], between the halves of a pair of [read], as Java reads it there. */
    private fun halves(read: CharSequence, at: Int): MatchResult? = regex.matchAt(Unpaired(read, at - 1), at)

    /** Whether [at] is between the two halves of a pair in [text]. */
    private fun splits(text: String, at: Int) = at in 1 until text.length && text[at - 1].isHighSurrogate() && text[at].isLowSurrogate()

    /** [text] with the character at [at] read as U+0000. */
    private class Unpaired(private val text: CharSequence, private val at: Int) : CharSequence {
        override val length: Int get() = text.length

        override fun get(index: Int): Char = if (index == at) '\u0000' else text[index]

        override fun subSequence(startIndex: Int, endIndex: Int): CharSequence =
            if (at in startIndex until endIndex) toString().substring(startIndex, endIndex) else text.subSequence(startIndex, endIndex)

        override fun toString(): String = text.toString().let { it.substring(0, at) + '\u0000' + it.substring(at + 1) }
    }

    override fun count(text: String): Int = matching { matches(text).count() }

    /**
     * As Java's `Matcher.replaceAll`: each match's replacement read as `appendExpandedReplacement` reads it. Not Kotlin's
     * `Regex.replace`, which on Kotlin/Native and Kotlin/Wasm drops an empty match at the text's end after a match that ends
     * there (`x*` in "ux": Java's `<>u<><>`, theirs `<>u<>`) in Kotlin 2.2.20; and whose replacement is not Java's.
     */
    override fun replaceAll(text: String, replacement: String): String = matching { replacedAll(text, replacement) }

    private fun replacedAll(text: String, replacement: String): String {
        val out = StringBuilder()
        var at = 0
        var any = false
        for (match in matches(text)) {
            any = true
            out.append(text, at, match.range.first)
            expand(replacement, match, out)
            at = match.range.last + 1
        }
        if (!any) return text
        return out.append(text, at, text.length).toString()
    }

    /**
     * Each match in [text], as Java's `Matcher.find` takes them in turn: the next search from the last match's end, or one
     * character past an empty match, which may be inside a surrogate pair as it is in Java.
     */
    private fun matches(text: String): Sequence<MatchResult> = sequence {
        var start = 0
        while (start <= text.length) {
            val match = find(text, start) ?: break
            yield(match)
            start = if (match.range.isEmpty()) match.range.first + 1 else match.range.last + 1
        }
    }

    /** An ASCII digit's value, as Java's replacement reads one; null of any other character. */
    private fun digit(c: Char): Int? = if (c in '0'..'9') c - '0' else null

    /** Java's `Matcher.appendExpandedReplacement` of [replacement] for [match], into [out]. */
    private fun expand(replacement: String, match: MatchResult, out: StringBuilder) {
        val groups = groups(match)
        val groupCount = groups.size - 1
        var cursor = 0
        while (cursor < replacement.length) {
            val c = replacement[cursor]
            when (c) {
                '\\' -> {
                    cursor++
                    require(cursor < replacement.length) { "character to be escaped is missing" }
                    out.append(replacement[cursor++])
                }
                '$' -> {
                    cursor++
                    require(cursor < replacement.length) { "Illegal group reference: group index is missing" }
                    // Named groups ("${name}") are Java's too, but a host's replacement never writes one (JavaPatterns.javaReplacement).
                    var group = digit(replacement[cursor]) ?: throw IllegalArgumentException("Illegal group reference")
                    cursor++
                    // The largest number of a group the pattern has.
                    while (cursor < replacement.length) {
                        val next = digit(replacement[cursor]) ?: break
                        if (group * 10 + next > groupCount) break
                        group = group * 10 + next
                        cursor++
                    }
                    if (group > groupCount) throw IndexOutOfBoundsException("No group $group")
                    groups[group]?.let { out.append(it.value) }
                }
                else -> {
                    out.append(c)
                    cursor++
                }
            }
        }
    }
}

/**
 * kotlin.text.Regex's engine recurses: as it compiles a pattern, into its groups and along its nodes, and as it matches,
 * a frame or more for each node it passes, and again each time a group repeats, so `(a|b)*` over a text recurses for each
 * character. Java's does too, and throws StackOverflowError where its thread's stack runs out (`(a|b)*` over some 7,800
 * characters on a 1 MiB stack, 73,000 on 8 MiB); on Kotlin/Native an overflow is a crash that ends the host's process. So
 * on Kotlin/Native the engine compiles a pattern only where the thread has the stack left for the pattern's longest path
 * ([HarmonyRewrite.Rewritten.path]), and reads the text through [guarded], which checks the stack left as it reads; each
 * throws [StackRoomException] where there isn't. The JVM, where the tests run the rewrite, and wasm, whose stack can't be
 * read, check nothing: on wasm a match that may overflow is run [withinStack], which refuses it by name.
 */
internal object StackRoom {

    /** Stack kept beyond a path's nodes: the frames of the reads between two checks, the throw's unwinding, and SQLite's. */
    private const val MARGIN = 64L * 1024

    /** The stack a pattern of that path needs past the reads that are checked. */
    fun reserve(path: Int): Long = MARGIN + path * stackBytesPerNode()

    /** Throws where the thread has less than [reserve] bytes of stack left past this call; on Kotlin/Native alone. */
    fun check(reserve: Long) {
        val low = stackLow()
        if (low != 0L && stackHere() - low < reserve) throw StackRoomException()
    }

    /**
     * [text] as the engine reads it for [pattern]: on Kotlin/Native, checking as it reads that the stack keeps the
     * pattern's reserve, where the thread hasn't stack enough for the most the engine can take; [text] itself where it has.
     * The engine takes the pattern's path, and again in each lookaround it nests. Where the pattern repeats a group
     * ([HarmonyRewrite.Rewritten.deepens]) it takes that again for each repetition, and a group repeats only past a
     * character, so at most once for each character and the end; where it repeats none, it takes no more for a longer text.
     * That fitting, the text is read as it is, as a check at each read costs more than the match: a full-text search's
     * replace over 1,400 characters took 984 µs read through it, and takes 179 µs.
     */
    fun guarded(text: String, pattern: HarmonyRewrite.Rewritten): CharSequence {
        val low = stackLow()
        if (low == 0L) return text
        val reserve = reserve(pattern.path)
        val left = stackHere() - low
        if (left < reserve) throw StackRoomException()
        val repetitions = if (pattern.deepens) text.length + 1.0 else 1.0
        val most = repetitions * (pattern.scans + 1) * pattern.path * stackBytesPerNode() + reserve
        return if (most <= left) text else Guarded(text, low + reserve)
    }

    /**
     * The text, each read of a character, which the engine makes at each node that takes one and each time a group repeats
     * (a group repeats only past a character), checking first that the stack it is read at is above [floor].
     */
    private class Guarded(private val text: String, private val floor: Long) : CharSequence {
        override val length: Int get() = text.length

        override fun get(index: Int): Char {
            if (stackHere() < floor) throw StackRoomException()
            return text[index]
        }

        override fun subSequence(startIndex: Int, endIndex: Int): CharSequence = text.subSequence(startIndex, endIndex)

        override fun toString(): String = text
    }
}

/** Thrown where the engine would take more of the thread's stack than it has left ([StackRoom]). */
internal class StackRoomException : IllegalStateException(
    "the regular expression takes more of this thread's stack than is left on this platform, as Java's overflows its own: " +
        "repeat a group over fewer characters, or give the pattern fewer groups, nested less deeply.",
)

/**
 * [block], which runs kotlin.text.Regex's engine: on Kotlin/Wasm, where the engine overflowing the JavaScript stack is a
 * `RangeError` no Kotlin code catches, through JavaScript that catches it and throws [StackRoomException] instead, so the
 * statement fails by name, as on Kotlin/Native, at the stack the host gives (drivine-cypher-spec#320). [block] itself elsewhere.
 */
internal expect fun <T> withinStack(block: () -> T): T

/** The lowest address of this thread's stack: 0 where nothing is checked ([StackRoom]), on the JVM and wasm. */
internal expect fun stackLow(): Long

/** An address in the caller's frame, as the stack grows down; 0 where [stackLow] is. */
internal expect fun stackHere(): Long

/** The stack Harmony's nodes take at most, for each on a pattern's path ([HarmonyRewrite.Rewritten.path]). */
internal expect fun stackBytesPerNode(): Long
