package org.drivine.oracle

import org.drivine.connection.Connection
import org.drivine.query.CypherStatement
import org.drivine.query.JdbcParameterCoercer
import org.drivine.query.QuerySpecification
import org.drivine.query.sqlStatement
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * A statement that reads a long JSON text bound as a parameter, as the shared compiler will bind a large list or map
 * literal (`_cyl_<n>`, read as `JSON(:p)`, or `JSON(:p EXTENDED)` where it holds doubles): the text binds and is read
 * whole on a statement that only reads, at each size around a `VARCHAR2`'s limits, in SQL (4,000 bytes) and PL/SQL
 * (32,767), and well past them. The compiler is to bind such literals, not write them into the SQL, so that batches of
 * one shape share one cursor (#955); a text past 32,767 bytes binds only as a CLOB, which `JdbcConnection.bind` switches
 * to. Ported from Drivine for TypeScript's `OracleLongJsonParameter.spec.ts` (liberation-data/drivine#925).
 */
@OracleTests
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class OracleLongJsonParameterTest {

    /** A JSON text, and how many numbers it holds and their sum. */
    private data class Sample(val text: String, val count: Long, val sum: java.math.BigDecimal)

    private lateinit var connection: Connection

    @BeforeAll
    fun connect() {
        connection = OracleTestDatabase.provider.connect()
    }

    @AfterAll
    fun release() = connection.release()

    /** The one text value [sql] answers with, [parameters] bound. */
    private fun text(sql: String, parameters: Map<String, Any?>): String =
        connection.query(QuerySpecification.withStatement(sqlStatement(sql.trimIndent())).bind(parameters).transform(String::class.java)).single()

    @ParameterizedTest(name = "{displayName}, {0} bytes")
    @ValueSource(ints = [4_000, 4_001, 32_767, 32_768, 100 * 1024, 1024 * 1024])
    fun `reads a list of numbers given as JSON text with JSON(p)`(bytes: Int) {
        val sample = numbersText(bytes)
        assertEquals(bytes, sample.text.toByteArray(Charsets.UTF_8).size)
        assertEquals("${sample.count} ${sample.sum}", text(NUMBERS_SQL, mapOf("p" to sample.text)))
    }

    @ParameterizedTest(name = "{displayName}, {0} bytes")
    @ValueSource(ints = [4_000, 4_001, 32_767, 32_768, 100 * 1024, 1024 * 1024])
    fun `reads a map of doubles given as extended JSON text with JSON(p EXTENDED)`(bytes: Int) {
        val sample = doublesText(bytes)
        assertEquals(bytes, sample.text.toByteArray(Charsets.UTF_8).size)
        val read = text(
            """
            SELECT TO_CHAR(COUNT(*)) || ' ' || TO_CHAR(CAST(SUM(v) AS NUMBER)) || ' ' || TO_CHAR(COUNT(CASE WHEN t = 'double' THEN 1 END))
            FROM JSON_TABLE(JSON(${'$'}p EXTENDED), '${'$'}.xs[*]' COLUMNS (v BINARY_DOUBLE PATH '${'$'}', t VARCHAR2(20) PATH '${'$'}.type()'))
            """,
            mapOf("p" to sample.text),
        )
        assertEquals("${sample.count} ${sample.sum.toPlainString()} ${sample.count}", read)
    }

    @ParameterizedTest(name = "{displayName}, {0} bytes")
    @ValueSource(ints = [4_000, 4_001, 32_767, 32_768, 100 * 1024, 1024 * 1024])
    fun `reads back a multibyte text whole from JSON(p)`(bytes: Int) {
        // A text of multibyte characters: its length in bytes, not characters, is what a VARCHAR2 is short of.
        val chars = (bytes - 2) / 3
        val value = "é".repeat(chars / 2) + "x".repeat(bytes - 2 - (chars / 2) * 2)
        val json = "\"$value\""
        assertEquals(bytes, json.toByteArray(Charsets.UTF_8).size)
        val read = text("SELECT JSON_VALUE(JSON(${'$'}p), '${'$'}' RETURNING CLOB) FROM dual", mapOf("p" to json))
        // Compared so, as a failure would print a megabyte.
        assertEquals(value.length, read.length)
        assertTrue(read == value, "The text read back differs from the one bound.")
    }

    @ParameterizedTest(name = "{displayName}, {0} bytes")
    @ValueSource(ints = [4_000, 4_001, 32_767, 32_768, 100 * 1024, 1024 * 1024])
    fun `reads a list parameter given as a list`(bytes: Int) {
        // A list the caller gives, not its text: the host writes its JSON text, the same numbers without the padding.
        val list = numbers(bytes)
        assertEquals("${list.size} ${list.sum()}", text(NUMBERS_SQL, mapOf("p" to list)))
    }

    @ParameterizedTest(name = "{displayName}, {0} bytes")
    @ValueSource(ints = [4_000, 4_001, 32_767, 32_768, 100 * 1024, 1024 * 1024])
    fun `reads a list parameter in Cypher`(bytes: Int) {
        val list = numbers(bytes)
        val row = connection.query(
            QuerySpecification.withStatement(CypherStatement("UNWIND ${'$'}xs AS x RETURN {n: count(x), s: sum(x)}")).bind(mapOf("xs" to list)),
        ).single() as Map<*, *>
        assertEquals(list.size.toLong(), (row["n"] as Number).toLong())
        assertEquals(java.math.BigDecimal.valueOf(list.sum()), java.math.BigDecimal(row["s"].toString()))
    }

    private companion object {
        const val NUMBERS_SQL =
            "SELECT TO_CHAR(COUNT(*)) || ' ' || TO_CHAR(SUM(v)) FROM JSON_TABLE(JSON(\$p), '\$[*]' COLUMNS (v NUMBER PATH '\$'))"

        /** The JSON text of a list of numbers, 0, 1, …, padded with spaces to exactly [bytes] bytes. */
        fun numbersText(bytes: Int): Sample {
            val items = StringBuilder()
            var count = 0L
            while (2 + items.length + (if (count > 0) 1 else 0) + count.toString().length <= bytes) {
                if (count > 0) items.append(',')
                items.append(count)
                count++
            }
            val text = "[$items"
            return Sample(text + " ".repeat(bytes - text.length - 1) + "]", count, java.math.BigDecimal.valueOf(count * (count - 1) / 2))
        }

        /**
         * The numbers 0, 1, … of [numbersText], whose JSON text as the host writes it, without the padding, is on the same
         * side of 32,767 bytes, where the host binds a CLOB, as [bytes]: one number more past it, as the text unpadded
         * is a few bytes short.
         */
        fun numbers(bytes: Int): List<Long> {
            val count = numbersText(bytes).count
            val list = (0 until if (bytes > MAX_STRING) count + 1 else count).toList()
            val written = (JdbcParameterCoercer.coerce(mapOf("p" to list))["p"] as String).toByteArray(Charsets.UTF_8).size
            assertEquals(bytes > MAX_STRING, written > MAX_STRING, "The list's text, $written bytes, is on the wrong side of $MAX_STRING.")
            return list
        }

        /** The most bytes Oracle binds as a string: a longer text binds as a CLOB. */
        const val MAX_STRING = 32_767

        /**
         * The extended JSON text of a map holding a list of doubles, 0.5, 1.5, …, padded with spaces to exactly [bytes]
         * bytes, as a literal holding doubles is written for `JSON(:p EXTENDED)`.
         */
        fun doublesText(bytes: Int): Sample {
            val items = StringBuilder()
            var count = 0L
            fun item(i: Long) = "{\"\$numberDouble\":$i.5}"
            while ("{\"xs\":[]}".length + items.length + (if (count > 0) 1 else 0) + item(count).length <= bytes) {
                if (count > 0) items.append(',')
                items.append(item(count))
                count++
            }
            val text = "{\"xs\":[$items]"
            val sum = java.math.BigDecimal.valueOf(count * (count - 1) / 2).add(java.math.BigDecimal.valueOf(count).multiply(java.math.BigDecimal("0.5")))
            return Sample(text + " ".repeat(bytes - text.length - 1) + "}", count, sum.stripTrailingZeros())
        }
    }
}
