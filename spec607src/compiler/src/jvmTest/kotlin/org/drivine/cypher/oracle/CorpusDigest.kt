package org.drivine.cypher.oracle

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.security.MessageDigest
import kotlin.system.exitProcess

/**
 * The corpus's digest, `compiler/corpus/<store>.tsv` (`./gradlew corpusDigest`, checked by `./gradlew corpusDigestCheck`):
 * a line for each distinct request of `build/oracle/corpus.jsonl`, in a file for its store (`postgres`, `oracle`, `sqlite`,
 * and `other` for the graph engines' refusals and the requests that are no request), sorted by the request's hash:
 *
 *     <sha256(request)[:12]> TAB <sha256(answer)[:16]> TAB <variant> TAB <cypher>
 *
 * The hashes are of the request's and the answer's JSON text exactly as `corpus.jsonl` writes it, read as bytes, so no text
 * is encoded again. The variant is the request's options, its keys beside `store`, `graph`, `cypher` and `parameters` and
 * its graph's beside `name` (`typed`, `oracleReadsAsText`, …), or `-`; the cypher is its statement (or its search, or the
 * request itself where it has neither), its whitespace collapsed and cut to [CYPHER_LENGTH] code points. A statement whose
 * SQL changes changes only its answer's hash, so the digest's diff names each statement a change touches, and moving spec
 * cases about changes nothing.
 *
 * A request the corpus repeats with the same answer is one line. One it repeats with another answer fails: the corpus
 * isn't deterministic.
 *
 * Where the digest isn't the corpus's, the check fails, and writes `build/oracle/corpus-digest.md`: the counts for each
 * store, and each statement changed, added or removed.
 *
 *     CorpusDigest write|check <corpus.jsonl> <digest directory> <report>
 */
object CorpusDigest {
    /** The digest's files, a store's each, in this order. */
    val STORES = listOf("postgres", "oracle", "sqlite", "other")

    /** How many code points of a statement a line keeps. */
    const val CYPHER_LENGTH = 100

    private val json = ObjectMapper()
    private val REQUEST = "{\"request\":\"".toByteArray()
    private val ANSWER = ",\"answer\":\"".toByteArray()

    /** A line of the digest, in [store]'s file. */
    data class Line(val store: String, val request: String, val answer: String, val variant: String, val cypher: String) {
        val text get() = "$request\t$answer\t$variant\t$cypher"
    }

    /** What the digest pins and the corpus gives differently: [changed] by the corpus's line, [removed] by the digest's. */
    data class Difference(val changed: List<Line>, val added: List<Line>, val removed: List<Line>) {
        val none get() = changed.isEmpty() && added.isEmpty() && removed.isEmpty()
        val message get() =
            "The compiled SQL of ${changed.size} statements changed (${added.size} added, ${removed.size} removed). If you meant it, " +
                "run `./gradlew corpusDigest` and commit compiler/corpus/. Where compiler/corpus/ conflicts in a merge, run, in compiler/, " +
                "`git checkout --theirs corpus && ./gradlew corpusDigest`."
    }

    class NotDeterministic(message: String) : IllegalStateException(message)

    /** The digest of [corpus], `corpus.jsonl`'s bytes: each store's lines, sorted. */
    fun digest(corpus: InputStream): Map<String, List<Line>> {
        // By the request's whole hash, with the answer's.
        val lines = HashMap<String, Pair<String, Line>>()
        var number = 0
        forEachLine(corpus) { bytes ->
            number++
            val (request, answer) = literals(bytes, number)
            val requestHash = sha256(bytes, request)
            val answerHash = sha256(bytes, answer)
            val kept = lines[requestHash]
            if (kept == null) {
                lines[requestHash] = answerHash to line(requestHash, answerHash, decode(bytes, request))
            } else if (kept.first != answerHash) {
                throw NotDeterministic(
                    "corpus.jsonl answers request ${requestHash.take(12)} (${kept.second.store}, ${kept.second.variant}: " +
                        "${kept.second.cypher}) twice, and differently (line $number): the corpus isn't deterministic.",
                )
            }
        }
        val byShortHash = lines.values.map { it.second }.groupBy { it.request }
        byShortHash.values.firstOrNull { it.size > 1 }?.let { same ->
            error("Two requests of corpus.jsonl share the hash ${same[0].request}: lengthen the digest's request hash.")
        }
        return STORES.associateWith { store -> byShortHash.values.map { it[0] }.filter { it.store == store }.sortedBy { it.request } }
    }

    /** Writes [digest] into [dir], a file for each store. */
    fun write(digest: Map<String, List<Line>>, dir: File) {
        dir.mkdirs()
        for (store in STORES) File(dir, "$store.tsv").writeText(digest.getValue(store).joinToString("") { it.text + "\n" }, Charsets.UTF_8)
    }

    /** The digest in [dir]: each store's lines, as written. Fails on a file missing or a line that isn't the digest's. */
    fun read(dir: File): Map<String, List<Line>> = STORES.associateWith { store ->
        val file = File(dir, "$store.tsv")
        check(file.isFile) { "No $file: run `./gradlew corpusDigest`." }
        file.readText(Charsets.UTF_8).split('\n').dropLastWhile { it.isEmpty() }.mapIndexed { i, text ->
            val columns = text.split('\t')
            check(columns.size == 4 && HASH.matches(columns[0]) && ANSWER_HASH.matches(columns[1])) {
                "Line ${i + 1} of $file isn't a line of the digest. Where it is a merge's conflict, run, in compiler/, " +
                    "`git checkout --theirs corpus && ./gradlew corpusDigest`."
            }
            Line(store, columns[0], columns[1], columns[2], columns[3])
        }
    }

    private val HASH = Regex("[0-9a-f]{12}")
    private val ANSWER_HASH = Regex("[0-9a-f]{16}")

    /** What [pinned], the digest, and [actual], the corpus's, give differently, in [STORES]' order and then the hash's. */
    fun compare(pinned: Map<String, List<Line>>, actual: Map<String, List<Line>>): Difference {
        val changed = mutableListOf<Line>()
        val added = mutableListOf<Line>()
        val removed = mutableListOf<Line>()
        for (store in STORES) {
            val before = pinned.getValue(store).associateBy { it.request }
            val after = actual.getValue(store).associateBy { it.request }
            for (line in actual.getValue(store)) {
                val was = before[line.request]
                if (was == null) added += line else if (was != line) changed += line
            }
            removed += pinned.getValue(store).filter { it.request !in after }
        }
        return Difference(changed, added, removed)
    }

    /** [difference] as Markdown: the counts for each store, then each statement changed, added or removed. */
    fun report(difference: Difference): String = buildString {
        append("## The corpus's compiled SQL\n\n").append(difference.message).append("\n\n")
        append("| Store | Changed | Added | Removed |\n| --- | ---: | ---: | ---: |\n")
        for (store in STORES) {
            append("| $store | ${difference.changed.count { it.store == store }} | ${difference.added.count { it.store == store }} | ")
            append("${difference.removed.count { it.store == store }} |\n")
        }
        append("| All | ${difference.changed.size} | ${difference.added.size} | ${difference.removed.size} |\n")
        for ((heading, lines) in listOf("Changed" to difference.changed, "Added" to difference.added, "Removed" to difference.removed)) {
            if (lines.isEmpty()) continue
            append("\n### $heading\n\n")
            for (line in lines) append("- ${line.store} · ${html(line.variant)} · <code>${html(line.cypher)}</code>\n")
        }
    }

    private fun html(text: String) = text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("|", "&#124;")

    /** The line of a request, whose JSON text is [request] (null where it isn't text). */
    private fun line(requestHash: String, answerHash: String, request: String?): Line {
        val tree = request?.let { runCatching { json.readTree(it) }.getOrNull() }?.takeIf { it.isObject }
        val store = tree?.get("store")?.takeIf { it.isTextual }?.textValue()?.takeIf { it in STORES && it != "other" } ?: "other"
        val options = tree?.properties()?.filter { it.key !in REQUEST_KEYS }.orEmpty()
        val graph = tree?.get("graph")?.takeIf { it.isObject }?.properties()?.filter { it.key != "name" }.orEmpty()
        val variant = column((options + graph).joinToString(",") { it.key }, Int.MAX_VALUE).ifEmpty { "-" }
        val cypher = tree?.get("cypher")?.takeIf { it.isTextual }?.textValue()
            ?: options.firstOrNull { it.key != "typed" }?.let { (key, value) -> "$key: ${text(value)}" }
            ?: request.orEmpty()
        return Line(store, requestHash.take(12), answerHash.take(16), variant, column(cypher, CYPHER_LENGTH).ifEmpty { "-" })
    }

    private val REQUEST_KEYS = setOf("store", "graph", "cypher", "parameters")

    private fun text(value: JsonNode): String = json.writeValueAsString(value)

    /**
     * [text] for a column: each run of whitespace one space, trimmed, a control character or a lone surrogate U+FFFD, then
     * cut to [length] code points, so a character outside the BMP is kept whole or left out.
     */
    fun column(text: String, length: Int): String {
        val out = StringBuilder()
        var space = false
        var i = 0
        var points = 0
        while (i < text.length && points < length) {
            val point = text.codePointAt(i)
            i += Character.charCount(point)
            if (Character.isWhitespace(point) || Character.isSpaceChar(point)) {
                space = out.isNotEmpty()
                continue
            }
            if (space) {
                // No space last: the text is cut where it would be.
                if (points + 1 == length) break
                out.append(' ')
                points++
                space = false
            }
            out.appendCodePoint(if (Character.isISOControl(point) || Character.getType(point) == Character.SURROGATE.toInt()) 0xFFFD else point)
            points++
        }
        return out.toString()
    }

    /** The bytes of a line's request and answer literals, between their quotes: `{"request":"…","answer":"…"}`. */
    private fun literals(bytes: ByteArray, number: Int): Pair<IntRange, IntRange> {
        fun fail(): Nothing = error("Line $number of corpus.jsonl isn't {\"request\": …, \"answer\": …}.")
        if (!startsWith(bytes, 0, REQUEST)) fail()
        val requestEnd = literalEnd(bytes, REQUEST.size) ?: fail()
        if (!startsWith(bytes, requestEnd + 1, ANSWER)) fail()
        val answerStart = requestEnd + 1 + ANSWER.size
        val answerEnd = literalEnd(bytes, answerStart) ?: fail()
        if (answerEnd + 2 != bytes.size || bytes[answerEnd + 1] != '}'.code.toByte()) fail()
        return (REQUEST.size until requestEnd) to (answerStart until answerEnd)
    }

    private fun startsWith(bytes: ByteArray, at: Int, prefix: ByteArray) =
        at + prefix.size <= bytes.size && prefix.indices.all { bytes[at + it] == prefix[it] }

    /** Where the string literal whose text begins at [start] ends: its closing quote. */
    private fun literalEnd(bytes: ByteArray, start: Int): Int? {
        var i = start
        while (i < bytes.size) {
            when (bytes[i]) {
                '\\'.code.toByte() -> i += 2
                '"'.code.toByte() -> return i
                else -> i++
            }
        }
        return null
    }

    /** The literal's text at [range], or null where JSON reads none. */
    private fun decode(bytes: ByteArray, range: IntRange): String? =
        runCatching { json.readValue(bytes, range.first - 1, range.last - range.first + 3, String::class.java) }.getOrNull()

    private fun sha256(bytes: ByteArray, range: IntRange): String {
        val digest = MessageDigest.getInstance("SHA-256")
        digest.update(bytes, range.first, range.last - range.first + 1)
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    /** Each line of [input], without its `\n`. */
    private fun forEachLine(input: InputStream, each: (ByteArray) -> Unit) {
        val line = ByteArrayOutputStream()
        val buffer = ByteArray(1 shl 16)
        input.buffered().use { stream ->
            while (true) {
                val n = stream.read(buffer)
                if (n < 0) break
                var from = 0
                for (i in 0 until n) if (buffer[i] == '\n'.code.toByte()) {
                    line.write(buffer, from, i - from)
                    each(line.toByteArray())
                    line.reset()
                    from = i + 1
                }
                line.write(buffer, from, n - from)
            }
        }
        if (line.size() > 0) each(line.toByteArray())
    }

    /** Writes the digest, or checks it, writing [report] where it differs; see [CorpusDigest]. */
    @JvmStatic
    fun main(args: Array<String>) {
        require(args.size == 4) { "CorpusDigest write|check <corpus.jsonl> <digest directory> <report>" }
        val (mode, corpus, dir, report) = args
        val reportFile = File(report).apply { delete() }
        try {
            run(mode, File(corpus), File(dir), reportFile)
        } catch (e: IllegalStateException) {
            // The corpus not deterministic, or a line of it or of the digest unread: the message says what to do.
            System.err.println(e.message)
            exitProcess(1)
        }
    }

    private fun run(mode: String, corpus: File, dir: File, reportFile: File) {
        val actual = corpus.inputStream().use(::digest)
        val count = actual.values.sumOf { it.size }
        when (mode) {
            "write" -> {
                write(actual, dir)
                println("corpusDigest: $count statements, written into $dir (${STORES.joinToString { "$it ${actual.getValue(it).size}" }}).")
            }
            "check" -> {
                val difference = compare(read(dir), actual)
                if (difference.none) {
                    println("corpusDigestCheck: $count statements, each as $dir pins it.")
                } else {
                    reportFile.parentFile.mkdirs()
                    reportFile.writeText(report(difference), Charsets.UTF_8)
                    System.err.println(difference.message)
                    System.err.println("Each statement is listed in $reportFile.")
                    exitProcess(1)
                }
            }
            else -> throw IllegalArgumentException("CorpusDigest write|check <corpus.jsonl> <digest directory> <report>, not $mode.")
        }
    }
}
