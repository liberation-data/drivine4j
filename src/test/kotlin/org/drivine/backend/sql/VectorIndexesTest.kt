package org.drivine.backend.sql

import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import org.drivine.connection.DatabaseType
import org.drivine.schema.SimilarityFunction
import org.drivine.schema.VectorIndexSpec
import org.junit.jupiter.api.Test
import org.mockito.ArgumentMatchers.anyString
import org.mockito.Mockito
import org.mockito.Mockito.`when`
import org.slf4j.LoggerFactory
import java.sql.Connection
import java.sql.SQLException
import java.sql.Savepoint
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The vector indexes a graph's catalog records, as each SQL store gives them to the compiler (liberation-data/drivine4j#1013):
 * the rules of names every store shares, from rows as a store reads them.
 */
class VectorIndexesTest {

    /** A record of [label], its details written of [dimensions], JSON, [similarity], a name, and [aliases], each left out where null. */
    private fun record(
        label: String?, name: String? = null, aliases: List<String>? = null, dimensions: String? = "3", similarity: String? = "COSINE",
        properties: String? = "[\"embedding\"]", table: String? = null,
    ): VectorIndexes.Record {
        val details = listOfNotNull(
            dimensions?.let { "\"dimensions\": $it" },
            similarity?.let { "\"similarity\": \"$it\"" },
            aliases?.let { list -> "\"aliases\": " + list.joinToString(",", "[", "]") { "\"$it\"" } },
        ).joinToString(", ", "{", "}")
        return VectorIndexes.Record(name, label, properties, details, table)
    }

    private fun names(indexes: VectorIndexes) = indexes.indexes.map { it.effectiveName }

    /** Which record's label each name is given for. */
    private fun labels(indexes: VectorIndexes) = indexes.indexes.associate { it.effectiveName to it.label }

    @Test
    fun `a statement is read for only where it names the procedure, in any case`() {
        assertTrue(VectorIndexes.searched("CALL db.index.vector.queryNodes('i', 2, \$v) YIELD node RETURN node"))
        assertTrue(VectorIndexes.searched("call DB.INDEX.VECTOR.QUERYNODES('i', 2, \$v)"))
        // The compiler reads a backticked name, or one spaced about its dots, as the procedure: the name's last part is still there.
        assertTrue(VectorIndexes.searched("CALL `db`.index . vector.`queryNodes`('i', 2, \$v) YIELD node RETURN node"))
        assertFalse(VectorIndexes.searched("MATCH (n) RETURN n"))
    }

    @Test
    fun `a record gives its own name and each alias, its size, measure, label and property`() {
        val found = VectorIndexes.of(listOf(record("Chunk", "chunk_api", listOf("chunk_cos"), similarity = "EUCLIDEAN")), "g")
        assertEquals(
            listOf(
                VectorIndexSpec("Chunk", "embedding", 3, SimilarityFunction.EUCLIDEAN, "chunk_api"),
                VectorIndexSpec("Chunk", "embedding", 3, SimilarityFunction.EUCLIDEAN, "chunk_cos"),
            ),
            found.indexes,
        )
        assertEquals(emptyMap(), found.tables)
    }

    @Test
    fun `a record of no name, or a blank one, is given by its default name, and one of no similarity measures by cosine`() {
        val found = VectorIndexes.of(listOf(record("Chunk"), record("Blank", name = " "), record("Plain", "plain_vec", similarity = null)), "g")
        assertEquals(listOf("Chunk_embedding_vector", "Blank_embedding_vector", "plain_vec"), names(found))
        assertNull(found.indexes[0].name)
        assertEquals(SimilarityFunction.COSINE, found.indexes[2].similarity)
    }

    @Test
    fun `a name is given once, a record's own before another's alias of it, whichever the catalog reads first`() {
        // The record read first also answers to the second's own name.
        val found = VectorIndexes.of(
            listOf(record("First", "first_vec", listOf("second_vec"), table = "t1"), record("Second", "second_vec", table = "t2")),
            "g",
        )
        assertEquals(listOf("first_vec", "second_vec"), names(found))
        assertEquals(mapOf("first_vec" to "First", "second_vec" to "Second"), labels(found))
        assertEquals(mapOf("first_vec" to "t1", "second_vec" to "t2"), found.tables)
    }

    @Test
    fun `an alias two records carry is given for the record the catalog reads first, with its side table`() {
        val found = VectorIndexes.of(
            listOf(record("First", "first_vec", listOf("shared"), table = "t1"), record("Second", "second_vec", listOf("shared"), table = "t2")),
            "g",
        )
        assertEquals(listOf("first_vec", "second_vec", "shared"), names(found))
        assertEquals("First", labels(found)["shared"])
        assertEquals("t1", found.tables["shared"])
    }

    @Test
    fun `an alias of no text or only whitespace is left out, and the record's others given`() {
        val found = VectorIndexes.of(listOf(record("Chunk", "chunk_vec", listOf("  ", "", "ok_alias"))), "g")
        assertEquals(listOf("chunk_vec", "ok_alias"), names(found))
    }

    @Test
    fun `a record the compiler can't take is left out but holds its name, so another's alias of it isn't given`() {
        val found = VectorIndexes.of(
            listOf(
                record("Dot", "dot_vec", similarity = "DOT"),
                record("Zero", "zero_vec", dimensions = "0"),
                record("Unsized", dimensions = null),
                record("Half", "half_vec", dimensions = "2.5"),
                record("Pair", "pair_vec", properties = "[\"a\", \"b\"]"),
                record("Left", similarity = "DOT"),
                record("Good", "good_vec", listOf("dot_vec", "zero_vec", "Unsized_embedding_vector", "half_vec", "pair_vec", "Left_embedding_vector", "free")),
            ),
            "g",
        )
        assertEquals(listOf("good_vec", "free"), names(found))
    }

    @Test
    fun `a record of no label or property and no name holds none, and its alias holder is given`() {
        val found = VectorIndexes.of(
            listOf(record(null, properties = null), record("Good", "good_vec", listOf("null_embedding_vector"))),
            "g",
        )
        assertEquals(listOf("good_vec", "null_embedding_vector"), names(found))
    }

    /** What a record is given as: its size, similarity and aliases; or, where null, left out. */
    private data class Given(val dimensions: Int, val similarity: SimilarityFunction = SimilarityFunction.COSINE, val aliases: List<String> = emptyList())

    /**
     * Every odd value a record's JSON may hold, read alike on every store, as each reads only the record's text and [VectorIndexes.parse]
     * reads its JSON: the store tests of `VectorQueryNodesContract` prove each store's text, this its reading. Each row is its
     * details, its properties, and what it is given as, or null where it is left out, a search of it refused as of an index not made.
     */
    @Test
    fun `a record's properties and details are read by one rule for every store`() {
        val embedding = "[\"embedding\"]"
        val rows: List<Triple<String?, String?, Given?>> = listOf(
            // The similarity: no key or null is cosine; a name exactly; anything else is one Drivine doesn't know.
            Triple("""{"dimensions": 3, "similarity": "COSINE"}""", embedding, Given(3)),
            Triple("""{"dimensions": 3, "similarity": "EUCLIDEAN"}""", embedding, Given(3, SimilarityFunction.EUCLIDEAN)),
            Triple("""{"dimensions": 3}""", embedding, Given(3)),
            Triple("""{"dimensions": 3, "similarity": null}""", embedding, Given(3)),
            Triple("""{"dimensions": 3, "similarity": ""}""", embedding, null),
            Triple("""{"dimensions": 3, "similarity": " "}""", embedding, null),
            Triple("""{"dimensions": 3, "similarity": "cosine"}""", embedding, null),
            Triple("""{"dimensions": 3, "similarity": " COSINE"}""", embedding, null),
            Triple("""{"dimensions": 3, "similarity": "DOT"}""", embedding, null),
            Triple("""{"dimensions": 3, "similarity": 1}""", embedding, null),
            Triple("""{"dimensions": 3, "similarity": true}""", embedding, null),
            Triple("""{"dimensions": 3, "similarity": ["COSINE"]}""", embedding, null),
            Triple("""{"dimensions": 3, "similarity": {"name": "COSINE"}}""", embedding, null),
            // The size: a whole number from 1 to Int's last, a JSON number or a string of one.
            Triple("""{"dimensions": 3.0}""", embedding, Given(3)),
            Triple("""{"dimensions": 3e0}""", embedding, Given(3)),
            Triple("""{"dimensions": 2147483647}""", embedding, Given(Int.MAX_VALUE)),
            Triple("""{"dimensions": "3"}""", embedding, Given(3)),
            Triple("""{"dimensions": " 3 "}""", embedding, Given(3)),
            Triple("""{"dimensions": "3.0"}""", embedding, Given(3)),
            Triple("""{"dimensions": 1e2}""", embedding, Given(100)),
            Triple("""{"dimensions": "1e2"}""", embedding, Given(100)),
            Triple("""{"dimensions": "+3"}""", embedding, Given(3)),
            Triple("""{"dimensions": ".5e1"}""", embedding, Given(5)),
            Triple("""{"dimensions": "3."}""", embedding, Given(3)),
            Triple("""{"dimensions": 3.5}""", embedding, null),
            Triple("""{"dimensions": 3.0000000000000000001}""", embedding, null),
            Triple("""{"dimensions": "3.0000000000000000001"}""", embedding, null),
            Triple("""{"dimensions": 2147483648}""", embedding, null),
            Triple("""{"dimensions": 1e1000000}""", embedding, null),
            Triple("""{"dimensions": 0}""", embedding, null),
            Triple("""{"dimensions": -3}""", embedding, null),
            Triple("""{"dimensions": "3.5"}""", embedding, null),
            Triple("""{"dimensions": "three"}""", embedding, null),
            Triple("""{"dimensions": "0x10"}""", embedding, null),
            Triple("""{"dimensions": "3 3"}""", embedding, null),
            Triple("""{"dimensions": "\u0663"}""", embedding, null),
            Triple("""{"dimensions": "-3"}""", embedding, null),
            Triple("""{"dimensions": "0"}""", embedding, null),
            Triple("""{"dimensions": ""}""", embedding, null),
            Triple("""{"dimensions": true}""", embedding, null),
            Triple("""{"dimensions": false}""", embedding, null),
            Triple("""{"dimensions": null}""", embedding, null),
            Triple("""{"dimensions": [3]}""", embedding, null),
            Triple("""{"dimensions": {"n": 3}}""", embedding, null),
            Triple("""{"similarity": "COSINE"}""", embedding, null),
            // The aliases: a list's strings, but for blank ones; anything else is none.
            Triple("""{"dimensions": 3, "aliases": ["a", " ", "", 1, null, true, ["b"], {"c": "d"}, "e"]}""", embedding, Given(3, aliases = listOf("a", "e"))),
            Triple("""{"dimensions": 3, "aliases": {"x": "a"}}""", embedding, Given(3)),
            Triple("""{"dimensions": 3, "aliases": "a"}""", embedding, Given(3)),
            Triple("""{"dimensions": 3, "aliases": null}""", embedding, Given(3)),
            Triple("""{"dimensions": 3, "aliases": "[\"a\"]"}""", embedding, Given(3)),
            // The details: JSON other than a map, or text that isn't JSON, are a map of no keys, so give no size.
            Triple("not json", embedding, null),
            Triple("", embedding, null),
            Triple(null, embedding, null),
            Triple("null", embedding, null),
            Triple("3", embedding, null),
            Triple("""[{"dimensions": 3}]""", embedding, null),
            Triple("""{"dimensions": 3} and more""", embedding, null),
            Triple("""{"dimensions": 3, "dimensions": 4}""", embedding, Given(4)),
            // The properties: a JSON list of exactly one string.
            Triple("""{"dimensions": 3}""", "[\"a\", \"b\"]", null),
            Triple("""{"dimensions": 3}""", "[]", null),
            Triple("""{"dimensions": 3}""", "[1]", null),
            Triple("""{"dimensions": 3}""", "[null]", null),
            Triple("""{"dimensions": 3}""", "\"embedding\"", null),
            Triple("""{"dimensions": 3}""", "embedding", null),
            Triple("""{"dimensions": 3}""", "{\"p\": \"embedding\"}", null),
            Triple("""{"dimensions": 3}""", null, null),
        )
        rows.forEach { (details, properties, expected) ->
            // A record taken is given by its own name and each alias; one left out still holds its name, so another's alias of it
            // isn't given.
            val found = VectorIndexes.of(
                listOf(VectorIndexes.Record("x_vec", "X", properties, details), record("Good", "good_vec", listOf("x_vec"))),
                "table",
            )
            val given = found.indexes.filter { it.label == "X" }
            val case = "details $details, properties $properties"
            if (expected == null) {
                assertEquals(emptyList(), given, case)
                assertEquals(listOf("good_vec"), names(found), case)
            } else {
                assertEquals(
                    (listOf("x_vec") + expected.aliases).map { VectorIndexSpec("X", "embedding", expected.dimensions, expected.similarity, it) },
                    given,
                    case,
                )
            }
        }
    }

    @Test
    fun `a similarity Drivine doesn't know is warned of once for each graph, index and similarity`() {
        val logger = LoggerFactory.getLogger(VectorIndexes::class.java) as Logger
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        logger.addAppender(appender)
        try {
            val graph = "warned${System.nanoTime()}"
            repeat(3) { VectorIndexes.of(listOf(record("Dot", "dot_vec", similarity = "DOT"), record("Good", "good_vec")), graph) }
            val warnings = appender.list.map { it.formattedMessage }.filter { "dot_vec" in it }
            assertEquals(1, warnings.size, "$warnings")
            assertTrue("'DOT'" in warnings.single() && "'$graph'" in warnings.single(), warnings.single())
            VectorIndexes.of(listOf(record("Dot", "dot_vec", similarity = "MANHATTAN")), graph)
            assertEquals(2, appender.list.count { "dot_vec" in it.formattedMessage })
        } finally {
            logger.detachAppender(appender)
        }
    }

    @Test
    fun `on Postgres in a transaction a read that fails is rolled back to its savepoint, which is released, and the failure thrown`() {
        val savepoint = Mockito.mock(Savepoint::class.java)
        val connection = Mockito.mock(Connection::class.java)
        `when`(connection.autoCommit).thenReturn(false)
        `when`(connection.setSavepoint()).thenReturn(savepoint)
        `when`(connection.prepareStatement(anyString())).thenThrow(SQLException("the catalog can't be read"))
        assertEquals("the catalog can't be read", assertFailsWith<SQLException> { VectorIndexes.read(connection, DatabaseType.POSTGRES, "g") }.message)
        val order = Mockito.inOrder(connection)
        order.verify(connection).setSavepoint()
        order.verify(connection).rollback(savepoint)
        order.verify(connection).releaseSavepoint(savepoint)
        Mockito.verify(connection, Mockito.never()).rollback()
        Mockito.verify(connection, Mockito.never()).commit()
    }

    @Test
    fun `on Postgres outside a transaction the read takes no savepoint`() {
        val connection = Mockito.mock(Connection::class.java)
        `when`(connection.autoCommit).thenReturn(true)
        `when`(connection.prepareStatement(anyString())).thenThrow(SQLException("the catalog can't be read"))
        assertFailsWith<SQLException> { VectorIndexes.read(connection, DatabaseType.POSTGRES, "g") }
        Mockito.verify(connection, Mockito.never()).setSavepoint()
        Mockito.verify(connection, Mockito.never()).rollback()
    }
}
