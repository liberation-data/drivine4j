package org.drivine.cypher.oracle

import com.fasterxml.jackson.databind.ObjectMapper
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.security.MessageDigest
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** The corpus's digest, over a made-up corpus written as `jvmOracle` writes `corpus.jsonl` (spec#576). */
class CorpusDigestTest {
    private val json = ObjectMapper()

    private fun request(store: String, cypher: String, graph: Map<String, Any?> = mapOf("name" to "g")) =
        json.writeValueAsString(linkedMapOf("store" to store, "graph" to graph, "cypher" to cypher, "parameters" to emptyMap<String, Any?>()))

    private fun corpus(vararg lines: Pair<String, String>) =
        lines.joinToString("") { (request, answer) -> json.writeValueAsString(linkedMapOf("request" to request, "answer" to answer)) + "\n" }

    private fun digest(text: String) = CorpusDigest.digest(text.byteInputStream(Charsets.UTF_8))

    private fun sha256(text: String) = MessageDigest.getInstance("SHA-256").digest(text.toByteArray()).joinToString("") { "%02x".format(it) }

    private val one = request("postgres", "RETURN 1")
    private val two = request("oracle", "RETURN 2")
    private val three = request("sqlite", "RETURN 3")

    @Test
    fun `a line is the request's hash, the answer's, the variant and the statement, in its store's file`() {
        val text = corpus(one to """{"sql":"SELECT 1"}""", request("neo4j", "RETURN 1") to """{"refusal":"no"}""", "" to """{"refusal":"none"}""")
        val digest = digest(text)
        // The hashes are of the JSON text as corpus.jsonl writes it: here the request's text, escaped as a JSON string.
        val literal = json.writeValueAsString(one).removeSurrounding("\"")
        val answer = json.writeValueAsString("""{"sql":"SELECT 1"}""").removeSurrounding("\"")
        assertEquals(listOf("${sha256(literal).take(12)}\t${sha256(answer).take(16)}\t-\tRETURN 1"), digest.getValue("postgres").map { it.text })
        // A graph engine's request, and a request that is no request, are other's.
        assertEquals(listOf("-", "RETURN 1"), digest.getValue("other").map { it.cypher }.sorted())
        assertTrue(digest.getValue("oracle").isEmpty() && digest.getValue("sqlite").isEmpty())
    }

    @Test
    fun `the variant names the request's options and its graph's`() {
        val typed = request("oracle", "MATCH (n) RETURN n", mapOf("name" to "g", "oracleReadsAsText" to true)).replaceFirst("{", "{\"typed\":true,")
        val search = """{"store":"postgres","graph":{"name":"g"},"search":{"labels":["A"],"query":"x"}}"""
        val digest = digest(corpus(typed to "{}", search to "{}"))
        assertEquals("typed,oracleReadsAsText", digest.getValue("oracle").single().variant)
        assertEquals("search" to """search: {"labels":["A"],"query":"x"}""", digest.getValue("postgres").single().let { it.variant to it.cypher })
    }

    @Test
    fun `lines are sorted by the request's hash, whatever the corpus's order`() {
        val requests = (1..40).map { request("postgres", "RETURN $it") }
        val forward = digest(corpus(*requests.map { it to "{}" }.toTypedArray())).getValue("postgres")
        val backward = digest(corpus(*requests.reversed().map { it to "{}" }.toTypedArray())).getValue("postgres")
        assertEquals(forward.map { it.request }.sorted(), forward.map { it.request })
        assertEquals(forward, backward)
    }

    @Test
    fun `a request repeated with the same answer is one line, and with another fails`() {
        assertEquals(1, digest(corpus(one to "{}", two to "{}", one to "{}")).getValue("postgres").size)
        val failure = assertFailsWith<CorpusDigest.NotDeterministic> { digest(corpus(one to "{}", two to "{}", one to """{"sql":"x"}""")) }
        assertTrue("isn't deterministic" in failure.message!! && "line 3" in failure.message!!, failure.message)
    }

    @Test
    fun `a statement's whitespace is collapsed, and it is cut to 100 code points`() {
        assertEquals("MATCH (n) RETURN n", CorpusDigest.column("  MATCH (n)\n\t  RETURN\r\nn \n", 100))
        assertEquals("x".repeat(100), CorpusDigest.column("x".repeat(250), 100))
        // Cut after the collapse: the 100 kept are the collapsed text's.
        assertEquals("a " + "b".repeat(98), CorpusDigest.column("a\n\n\n\n" + "b".repeat(200), 100))
        // No space is left last.
        assertEquals("x".repeat(99), CorpusDigest.column("x".repeat(99) + "   y", 100))
        // A character outside the BMP is one code point, kept whole: no surrogate pair is split.
        val emoji = "😀"
        assertEquals("é".repeat(60) + emoji.repeat(40), CorpusDigest.column("é".repeat(60) + emoji.repeat(50), 100))
        assertEquals(emoji.repeat(100), CorpusDigest.column(emoji.repeat(101), 100))
        // A lone surrogate or a control character is U+FFFD, so the file is UTF-8 throughout.
        assertEquals("a�b�", CorpusDigest.column("a\uD800b\u0000", 100))
        val line = digest(corpus(request("sqlite", "RETURN '" + emoji.repeat(120) + "'") to "{}")).getValue("sqlite").single()
        assertEquals(100, line.cypher.codePointCount(0, line.cypher.length))
        assertTrue(line.cypher.toByteArray(Charsets.UTF_8).toString(Charsets.UTF_8) == line.cypher)
    }

    @Test
    fun `the check names each statement changed, added and removed, with each store's counts`(@TempDir dir: File) {
        CorpusDigest.write(digest(corpus(one to "{\"sql\":\"1\"}", two to "{\"sql\":\"2\"}")), dir)
        assertTrue(CorpusDigest.compare(CorpusDigest.read(dir), digest(corpus(two to "{\"sql\":\"2\"}", one to "{\"sql\":\"1\"}"))).none)
        val difference = CorpusDigest.compare(CorpusDigest.read(dir), digest(corpus(one to "{\"sql\":\"1 changed\"}", three to "{\"sql\":\"3\"}")))
        assertEquals(listOf("RETURN 1"), difference.changed.map { it.cypher })
        assertEquals(listOf("RETURN 3"), difference.added.map { it.cypher })
        assertEquals(listOf("RETURN 2"), difference.removed.map { it.cypher })
        assertEquals(
            "The compiled SQL of 1 statements changed (1 added, 1 removed). If you meant it, run `./gradlew corpusDigest` and commit " +
                "compiler/corpus/. Where compiler/corpus/ conflicts in a merge, run, in compiler/, `git checkout --theirs corpus && ./gradlew corpusDigest`.",
            difference.message,
        )
        val report = CorpusDigest.report(difference)
        assertTrue("| postgres | 1 | 0 | 0 |" in report && "| oracle | 0 | 0 | 1 |" in report && "| sqlite | 0 | 1 | 0 |" in report, report)
        assertTrue("| All | 1 | 1 | 1 |" in report, report)
        assertTrue("### Changed\n\n- postgres · - · <code>RETURN 1</code>" in report, report)
        assertTrue("### Added\n\n- sqlite · - · <code>RETURN 3</code>" in report, report)
        assertTrue("### Removed\n\n- oracle · - · <code>RETURN 2</code>" in report, report)
    }

    @Test
    fun `a digest line that isn't one, as a merge's conflict leaves, fails the read and says how to regenerate`(@TempDir dir: File) {
        CorpusDigest.write(digest(corpus(one to "{}")), dir)
        File(dir, "postgres.tsv").appendText("<<<<<<< HEAD\n")
        val failure = assertFailsWith<IllegalStateException> { CorpusDigest.read(dir) }
        assertTrue("git checkout --theirs corpus && ./gradlew corpusDigest" in failure.message!!, failure.message)
    }

    @Test
    fun `the files are written alike each time`(@TempDir dir: File) {
        val text = corpus(one to "{}", two to "{}", three to "{}", request("neo4j", "RETURN 4") to "{}")
        CorpusDigest.write(digest(text), File(dir, "a"))
        CorpusDigest.write(digest(text), File(dir, "b"))
        for (store in CorpusDigest.STORES) {
            assertTrue(File(dir, "a/$store.tsv").readBytes().contentEquals(File(dir, "b/$store.tsv").readBytes()), store)
            assertTrue(File(dir, "a/$store.tsv").readText().endsWith("\n"), store)
        }
    }
}
