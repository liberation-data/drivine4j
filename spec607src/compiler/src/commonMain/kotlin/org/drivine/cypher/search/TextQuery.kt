package org.drivine.cypher.search

import org.drivine.cypher.text.SearchText

/**
 * A full-text query as a SQL store is asked it: the terms that score a node, those it must hold and
 * those it must not, each a regular expression that matches the term as a whole word in lower-cased
 * text, which Oracle without a text index and Postgres both count. Through an Oracle Text index it is
 * [oracleText].
 *
 * It reads the plain core of the Lucene syntax the graph engines take: words, a `"quoted phrase"`,
 * `+must`, `-not` and `NOT not`, a `prefix*` (outside quotes: inside them, as in Lucene, a `*` is
 * text), and `field:word` as the word. `AND` makes the word
 * after it one a node must hold; `OR` is the default between words. Anything else is read as text.
 *
 * A backslash before a character that is not part of a word makes that character text: `\+must` is
 * not required, `prefix\*` is not the start of a word, `\"` does not open or close a phrase, the colon
 * of `field\:word` does not end a field, and `two\ words` is one term. Before a letter, a digit or an
 * underscore there is nothing to make text, so the backslash is itself text, and a gap between words
 * as any punctuation is: `DOMAIN\user` is the phrase `domain user`.
 *
 * A term of several words is those words in turn, however it came to hold them: `soup-graph` and
 * `soup\ graph` are each the phrase `soup graph`, where Neo4j and Memgraph may look for either word.
 *
 * FalkorDB's full-text index, RediSearch, is asked it as [redisearch].
 */
internal class TextQuery private constructor(
    val scored: List<String>,
    val required: List<String>,
    val excluded: List<String>,
    /**
     * The words of each term of [scored], in turn: a node whose text matches the term holds each of them,
     * so a store may narrow what it counts to the nodes that hold them all, by an index of their text.
     */
    val scoredWords: List<List<String>>,
    /**
     * The same query for an Oracle Text index: the scoring terms accumulated, each required one
     * conjoined and each excluded one taken away. A word is in braces, so it is a word and never one
     * of Oracle Text's operators.
     */
    val oracleText: String,
    /**
     * The same query in RediSearch's syntax, for FalkorDB's full-text index, so that it finds what Neo4j's index finds
     * (liberation-data/drivine4j#666). RediSearch ANDs the words of a query and stems each one, where Lucene ORs them and
     * matches a word as it is. So:
     * - each term is quoted, `"kiwi"` or `"soup graph"`, which RediSearch matches word for word, unstemmed; a prefix is
     *   `kiw*`, and a phrase that ends in one its words in order with nothing between them,
     *   `(("of" sou*) => { $slop: 0; $inorder: true; })`;
     * - the scoring terms are ORed, `"soup" | "kiwi"`; where some are required, those are ANDed and the rest are
     *   optional, `"short" ~"graph"`, as Lucene's `+short graph`;
     * - where several terms are ORed, all of them together are ORed too, weighted [ALL_TERMS_WEIGHT] times,
     *   `("soup" "kiwi") => { $weight: 10.0; } | "soup" | "kiwi"`, so a node that holds every term ranks above one that
     *   holds some, as BM25 tends to rank it. It finds no other node. Measured over search.yaml's ranking corpus on FalkorDB
     *   6.0.3: Neo4j's top hit for 12 of 21 queries, where the ORed terms alone gave it for 7;
     * - each excluded term follows the rest, which are in parentheses: `("graph") -"data"`. RediSearch reads a `-` after
     *   an optional term as part of it, and a query that starts with one as no query at all. An excluded prefix is in
     *   parentheses too, `-(kiw*)`: RediSearch reads a `-` before digits as a number's sign, `-44*` the start of -44, and
     *   before `inf` as minus infinity.
     *
     * A word holds letters, digits and underscores alone, none of which is RediSearch's syntax, so nothing is escaped.
     */
    val redisearch: String,
) {

    companion object {
        /**
         * Whether [cp] stands between two words, as drivine4j's `GAP` (`[^\p{IsAlphabetic}\p{Nd}_]+`) reads it: anything but
         * letters, decimal digits and underscores, as a term's expression's `[[:alnum:]_]` reads them in the text, on Postgres
         * and in Java (and so on SQLite): letters as Unicode's Alphabetic holds them, which takes in the vowel signs of Indic scripts and the letter numbers (`ⅻ`), and digits as
         * `Nd`. Read as any letter or number, a query split a Hindi word at its vowel sign, "कि" the word "क", which the text's
         * "कि" went on from, and kept "²" in a word where the text ends one at it, as Neo4j's analyzer does (drivine4j#616).
         * Oracle's `[[:alnum:]]` holds every combining mark too, so a word with a virama or a decomposed accent is one word there
         * and two here. Java's classes on every target ([SearchText]).
         */
        private fun isGap(cp: Int) = !SearchText.isWordChar(cp)

        /** The words of [text]: what stands between its gaps, as `split(GAP)` gives it, the empty parts left out. */
        private fun words(text: String): List<String> {
            val words = mutableListOf<String>()
            val word = StringBuilder()
            var i = 0
            while (i < text.length) {
                val c = text[i]
                val pair = c.isHighSurrogate() && i + 1 < text.length && text[i + 1].isLowSurrogate()
                val cp = if (pair) 0x10000 + ((c.code - 0xD800) shl 10) + (text[i + 1].code - 0xDC00) else c.code
                val next = i + if (pair) 2 else 1
                if (isGap(cp)) {
                    if (word.isNotEmpty()) { words += word.toString(); word.clear() }
                } else {
                    word.append(text, i, next)
                }
                i = next
            }
            if (word.isNotEmpty()) words += word.toString()
            return words
        }

        /**
         * How much more a node that holds every ORed term scores, for RediSearch ([redisearch]). Over search.yaml's ranking
         * corpus a weight of 5 or more gave Neo4j's top hit for 12 of 21 queries, against 9 at 2 and 7 with none; 10 is well
         * into that.
         */
        private const val ALL_TERMS_WEIGHT = "10.0"

        /** The characters that end a term. */
        private const val SPACES = " \t\n\u000B\u000C\r"

        private const val BOUNDARY_BEFORE = "(^|[^[:alnum:]_])"
        private const val BOUNDARY_AFTER = "($|[^[:alnum:]_])"

        /** Whether [pattern], a term's expression, is a prefix term's: one whose last word is the start of a word, `kiw*`. */
        fun isPrefix(pattern: String): Boolean = !pattern.endsWith(BOUNDARY_AFTER)

        /** What [BOUNDARY_AFTER] holds to, without taking the character it is: Postgres's and Java's lookahead. */
        private const val BOUNDARY_AHEAD = "(?=\$|[^[:alnum:]_])"

        /**
         * [pattern], a term's expression, ending where its last word does, the character after it held to but not taken:
         * counted, a term written again at once still has the character before it (drivine4j#607). Taken, "kiwi kiwi kiwi"
         * counted twice. For a store whose expressions look ahead.
         */
        fun lookingAhead(pattern: String): String =
            if (pattern.endsWith(BOUNDARY_AFTER)) pattern.removeSuffix(BOUNDARY_AFTER) + BOUNDARY_AHEAD else pattern

        /**
         * One character between words, as a group: for a store whose expressions don't look ahead, Oracle's. A term's
         * expression takes the character after it, which a term written again at once needs before it (drivine4j#607). Each
         * such character of the text written twice (`\1\1`), one is there for each, so the term's expression counts in it as
         * [lookingAhead] counts in the text. It is the slow way, a fifth as fast as [counted]'s over 100,000 texts on Oracle,
         * kept for the terms [counted] can't count.
         */
        const val SEPARATOR = "([^[:alnum:]_])"

        /**
         * For a store whose expressions don't look ahead, Oracle's: [pattern] ending where its last word does, and that
         * expression holding a letter, a digit or an underscore after it. The term occurs as many times as the first matches
         * less the second, and neither takes the character before the next, so it counts as [lookingAhead] does: twice as
         * slow as the one count that took it, where [SEPARATOR]'s way is five times. Null for the second where the term is
         * the start of a word, which may go on.
         *
         * Null where the term is a phrase that repeats a word, or whose last word starts its first. There an occurrence of
         * it may begin inside another, "la la" in "la la land" or "kiwis kiwi" in "kiwis kiwis kiwi", and the two counts take
         * different ones: the second took the "la la" of "la land", the first did not, and the term counted none. Any other
         * term begins inside none of its occurrences: one that did would begin at a word of it, which its first word is not.
         *
         * [pattern] itself, with null for the second, where a word holds a character that is a word's to [isGap] but may not be
         * to Oracle's `[[:alnum:]]`, which was measured on letters, decimal digits, letter numbers ("ⅻ") and combining marks (a
         * Hindi vowel sign) alone: a circled letter, the "ⓐ" of "bⓐb". An occurrence may begin at it, and neither way above
         * counts it. The one count undercounts the term only where it is written again at once, as it did before.
         */
        fun counted(pattern: String): Pair<String, String?>? {
            if (!pattern.endsWith(BOUNDARY_AFTER)) return pattern to null
            val ended = pattern.removeSuffix(BOUNDARY_AFTER)
            val words = ended.removePrefix(BOUNDARY_BEFORE).split(BETWEEN)
            if (words.any { word -> SearchText.codePoints(word).any { !SearchText.isOracleAlnum(it) && it != '_'.code } }) {
                return pattern to null
            }
            val overlaps = words.toSet().size < words.size || words.size > 1 && words.first().startsWith(words.last())
            return if (overlaps) null else ended to "$ended[[:alnum:]_]"
        }

        /** What stands between the words of a phrase in a term's expression. */
        private const val BETWEEN = "[^[:alnum:]_]+"

        /**
         * Reads [query]. It must name at least one term that scores: a query of operators and
         * punctuation alone is refused with an [IllegalArgumentException].
         */
        fun parse(query: String): TextQuery {
            val scored = mutableListOf<String>()
            val scoredWords = mutableListOf<List<String>>()
            val required = mutableListOf<String>()
            val excluded = mutableListOf<String>()
            val scoredText = mutableListOf<String>()
            val requiredText = mutableListOf<String>()
            val excludedText = mutableListOf<String>()
            val requiredSearch = mutableListOf<String>()
            val optionalSearch = mutableListOf<String>()
            val excludedSearch = mutableListOf<String>()
            var must = false
            var not = false
            Scanner(query).tokens().forEach { token ->
                when (token.operator) {
                    "AND", "&&" -> { must = true; return@forEach }
                    "OR", "||" -> return@forEach
                    "NOT", "!" -> { not = true; return@forEach }
                }
                val term = Term.of(token)
                if (term != null) {
                    when {
                        token.sign == '-' || not -> { excluded += term.pattern; excludedText += term.oracleText; excludedSearch += term.redisearch }
                        token.sign == '+' || must -> {
                            required += term.pattern; scored += term.pattern; scoredWords += term.words; requiredText += term.oracleText; scoredText += term.oracleText
                            requiredSearch += term.redisearch
                        }
                        else -> { scored += term.pattern; scoredWords += term.words; scoredText += term.oracleText; optionalSearch += term.redisearch }
                    }
                }
                // An operator applies to the token after it and to no other, whether or not that token holds a word.
                must = false
                not = false
            }
            require(scored.isNotEmpty()) { "A full-text query needs a word to look for: '$query' has none." }
            val text = (listOf("(" + scoredText.joinToString(" ACCUM ") + ")") + requiredText).joinToString(" AND ") +
                excludedText.joinToString("") { " NOT $it" }
            val sought = if (requiredSearch.isEmpty()) {
                val all = if (optionalSearch.size > 1) listOf("(${optionalSearch.joinToString(" ")}) => { \$weight: $ALL_TERMS_WEIGHT; }") else emptyList()
                (all + optionalSearch).joinToString(" | ")
            } else {
                (requiredSearch + optionalSearch.map { "~$it" }).joinToString(" ")
            }
            // An excluded prefix in parentheses, or RediSearch reads `-44*` as the start of the number -44.
            val search = "($sought)" + excludedSearch.joinToString("") { if (it.endsWith("*")) " -($it)" else " -$it" }
            return TextQuery(scored, required, excluded, scoredWords, text, search)
        }
    }

    /** One character of a query, and whether a backslash before it made it text. */
    private class Symbol(val char: Char, val escaped: Boolean) {
        val isSpace: Boolean get() = !escaped && char in SPACES

        /** Whether this is [other] with its meaning in the syntax, which a backslash takes away. */
        fun isBare(other: Char) = !escaped && char == other
    }

    /** One term as it is written: its [sign], whether it stood in quotes, and its characters after any field. */
    private class Token(val sign: Char?, val quoted: Boolean, val symbols: List<Symbol>) {

        /** The token as written when it is a word with no backslash in it, which is what an operator is. */
        val operator: String?
            get() = if (quoted || symbols.any { it.escaped }) null else CharArray(symbols.size) { symbols[it].char }.concatToString()
    }

    /**
     * Reads a query from left to right, one character at a time. This is the one place that says what
     * a backslash, a quote, a sign and a field's colon are.
     */
    private class Scanner(query: String) {
        private val symbols = symbols(query)
        private val lastQuote = symbols.indexOfLast { it.isBare('"') }
        private val lastEscapedQuote = symbols.indexOfLast { it.escaped && it.char == '"' }
        private var at = 0

        fun tokens(): List<Token> = generateSequence(::next).toList()

        /** A sign, a field the term is scoped to (which is read as the term), then a quoted phrase or a word. */
        private fun next(): Token? {
            while (at < symbols.size && symbols[at].isSpace) at++
            if (at == symbols.size) return null
            // A sign is one only when a term follows it.
            val sign = symbols[at].takeIf { (it.isBare('+') || it.isBare('-')) && hasText(at + 1) }?.char
            if (sign != null) at++
            at = pastField(at)
            phrase(sign)?.let { return it }
            val start = at
            while (hasText(at)) at++
            return Token(sign, quoted = false, symbols.subList(start, at))
        }

        private fun hasText(index: Int) = index < symbols.size && !symbols[index].isSpace

        /**
         * Where the term starts when a field stands at [from]: after the colon that ends the field.
         * [from] itself when no field does, which is when nothing stands before the colon, a quote
         * does, or nothing follows it.
         */
        private fun pastField(from: Int): Int {
            var colon = from
            while (hasText(colon) && !symbols[colon].isBare(':') && !symbols[colon].isBare('"')) colon++
            val isField = colon > from && hasText(colon) && symbols[colon].isBare(':') && hasText(colon + 1)
            return if (isField) colon + 1 else from
        }

        /** The phrase that opens where the scanner stands. Null when no quote opens one there or none closes it. */
        private fun phrase(sign: Char?): Token? {
            if (at >= symbols.size || !symbols[at].isBare('"')) return null
            val open = at
            val close = if (open < lastQuote) (open + 1..lastQuote).first { symbols[it].isBare('"') } else null
            if (close != null) {
                at = close + 1
                return Token(sign, quoted = true, symbols.subList(open + 1, close))
            }
            // No quote closes the phrase while `\"` is a quote of text. The first `\"` is then read as
            // a backslash of text and the quote that closes the phrase, so `"C:\"` is the phrase `C:\`.
            // This is read only when no quote without a backslash stands later in the query. When one
            // does, it closes the phrase, wherever it is: in `"C:\" and "D:\"` the phrase runs to the
            // quote before `D`.
            if (open >= lastEscapedQuote) return null
            val escaped = (open + 1..lastEscapedQuote).first { symbols[it].escaped && symbols[it].char == '"' }
            at = escaped + 1
            return Token(sign, quoted = true, symbols.subList(open + 1, escaped) + Symbol('\\', escaped = false))
        }

        companion object {
            /**
             * The characters of [query]. A backslash and a character after it that is not part of a
             * word are that one character, as text. Any other backslash is a character itself.
             */
            private fun symbols(query: String): List<Symbol> = buildList {
                var at = 0
                while (at < query.length) {
                    val next = query.getOrNull(at + 1)
                    if (query[at] == '\\' && next != null && isGap(next.code)) {
                        add(Symbol(next, escaped = true))
                        at += 2
                    } else {
                        add(Symbol(query[at], escaped = false))
                        at++
                    }
                }
            }
        }
    }

    /** One term of a query: its [words] in turn, the last of them the start of a word when [prefix]. */
    private class Term(val words: List<String>, prefix: Boolean) {

        /** The term for Oracle Text: its words as a phrase, or when [prefix] the last as the start of a word. */
        val oracleText: String = if (prefix) {
            (words.dropLast(1).map { "{$it}" } + "${words.last()}%").joinToString(" ")
        } else {
            "{${words.joinToString(" ")}}"
        }

        /**
         * The term for RediSearch ([TextQuery.redisearch]): its words quoted, as a phrase matched word for word; when
         * [prefix], the last the start of a word, after the others in order and with nothing between them.
         */
        val redisearch: String = when {
            !prefix -> "\"${words.joinToString(" ")}\""
            words.size == 1 -> "${words.single()}*"
            else -> "((${words.dropLast(1).joinToString(" ") { "\"$it\"" }} ${words.last()}*) => { \$slop: 0; \$inorder: true; })"
        }

        /** The expression for the term as whole words; when [prefix], the last as the start of one. */
        val pattern: String = BOUNDARY_BEFORE + words.joinToString(BETWEEN) + (if (prefix) "" else BOUNDARY_AFTER)

        companion object {
            /**
             * Reads [token]. Null when it holds no word.
             *
             * A word still holds a field up to its first colon that no backslash precedes: the second
             * field of `a:b:word`. The term is the start of a word when it is not quoted and a `*`
             * that no backslash precedes is its last character.
             */
            fun of(token: Token): Term? {
                val text = if (token.quoted) token.symbols else token.symbols.drop(token.symbols.indexOfFirst { it.isBare(':') } + 1)
                val words = words(SearchText.lowercase(CharArray(text.size) { text[it].char }.concatToString()))
                // A `*` inside quotes is text, as Lucene's parser reads it: "of sou*" is the phrase "of sou" (drivine4j#622).
                return if (words.isEmpty()) null else Term(words, prefix = !token.quoted && text.last().isBare('*'))
            }
        }
    }
}
