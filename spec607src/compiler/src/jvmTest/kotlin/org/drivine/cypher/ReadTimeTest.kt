package org.drivine.cypher

import org.antlr.v4.kotlinruntime.BailErrorStrategy
import org.antlr.v4.kotlinruntime.CharStreams
import org.antlr.v4.kotlinruntime.CommonTokenStream
import org.antlr.v4.kotlinruntime.atn.PredictionMode
import org.drivine.cypher.grammar.CypherLexer
import org.drivine.cypher.grammar.CypherParser
import org.junit.jupiter.api.Test
import kotlin.test.assertTrue

/**
 * Reading a statement with a large literal costs about what parsing it does: walking the parse tree into the syntax tree
 * adds a fraction to it, not a multiple (#550). Testing each operator by the text of every child of a rule rebuilt the text
 * of each operand's subtree at each level of precedence, and an APOC export's batch of 1,000 node maps took twelve times as
 * long to read as to parse. The bound is a ratio of two timings taken in the same process, so a slower machine slows both.
 */
class ReadTimeTest {

    /** An APOC export's node batch of [rows] rows, as `apoc.export.cypher.all` writes it. */
    private fun nodeBatch(rows: Int): String = (0 until rows).joinToString(", ", "UNWIND [", "] AS row\n") { i ->
        "{_id:$i, properties:{active:${i % 2 == 0}, age:${i % 90}, bio:\"Lorem ipsum dolor sit amet $i\", email:\"p$i@example.com\", " +
            "id:$i, name:\"Person $i\", score:${i / 7.0}, tags:[\"alpha\", \"beta\", \"${i % 13}\"]}}"
    } + "CREATE (n:`UNIQUE IMPORT LABEL`{`UNIQUE IMPORT ID`: row._id}) SET n += row.properties SET n:Person"

    /** The statement parsed as [CypherReader.read] parses it, and not walked. */
    private fun parse(cypher: String) {
        val lexer = CypherLexer(CharStreams.fromString(cypher))
        val parser = CypherParser(CommonTokenStream(lexer))
        val caches = ParserCaches.of(lexer.atn, parser.atn)
        ParserCaches.reading(lexer, caches)
        try {
            parser.apply {
                ParserCaches.predicting(this, caches)
                removeErrorListeners()
                interpreter.predictionMode = PredictionMode.SLL
                errorHandler = BailErrorStrategy()
            }.oC_Cypher()
        } finally {
            ParserCaches.parsed(caches, lexer.atn, parser.atn)
        }
    }

    /** The least of [runs] timings of [block], in nanoseconds, after [warm] runs to warm the JIT and the caches. */
    private fun least(warm: Int = 5, runs: Int = 9, block: () -> Unit): Long {
        repeat(warm) { block() }
        return (1..runs).minOf { System.nanoTime().let { start -> block(); System.nanoTime() - start } }
    }

    @Test
    fun `a batch of 1,000 node maps is read in under four times the time it takes to parse`() {
        val cypher = nodeBatch(1_000)
        val parsing = least { parse(cypher) }
        val reading = least { CypherReader.read(cypher) }
        // Measured on the JVM: read in 165 ms and parsed in 14 before #550's fix, 12 times; read in 23 ms after, under 2 times.
        assertTrue(reading < 4 * parsing, "read in ${reading / 1_000_000} ms, parsed in ${parsing / 1_000_000} ms")
    }
}
