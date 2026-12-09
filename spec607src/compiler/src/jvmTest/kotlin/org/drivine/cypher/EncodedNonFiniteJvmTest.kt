package org.drivine.cypher

import org.drivine.DrivineInternalApi
import org.drivine.cypher.json.CypherEncoder
import org.drivine.cypher.json.DoubleNode
import org.drivine.cypher.sql.OracleCypherCompiler
import org.drivine.cypher.sql.SqliteCypherCompiler
import org.drivine.cypher.store.StoreValues
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.atomic.DoubleAdder
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Which of the JVM's own values the host's encoder is asked of for NaN or an infinity (#334): those whose JSON it alone knows. */
@OptIn(DrivineInternalApi::class)
class EncodedNonFiniteJvmTest {

    private class Asked : CypherEncoder {
        var asked = 0
        override fun tree(value: Any?) = DoubleNode(Double.NaN).also { asked++ }
    }

    private enum class Level { HIGH }
    @JvmInline private value class Celsius(val degrees: Double)

    @Test
    fun theEncoderIsAskedOfAValueItAloneKnows() {
        val values = listOf<Any>(
            DoubleAdder(), AtomicReference(Double.NaN), java.util.Optional.of(Double.NaN), Double.NaN to 1, Level.HIGH, Celsius(Double.NaN), 1.0..2.0,
            object : ArrayList<Any?>() {}, object : HashMap<String, Any?>() {}, java.math.BigDecimal::class.java, java.util.AbstractMap.SimpleEntry("k", Double.NaN),
        )
        for (value in values + values.map { listOf(it) } + values.map { mapOf("k" to it) } + values.map { arrayOf(it) }) {
            assertTrue(StoreValues.holdsNonFinite(value, Asked()), "${value::class} $value")
        }
    }

    @Test
    fun theEncoderIsNotAskedOfThePlatformsOwn() {
        val values = listOf<Any>(
            java.math.BigDecimal.ONE, java.math.BigInteger.TEN, java.util.UUID.randomUUID(), java.util.Date(0), java.time.LocalDate.EPOCH, java.time.Duration.ZERO,
            java.util.EnumMap<Level, Any?>(mapOf(Level.HIGH to 1.5)), java.util.Collections.unmodifiableList(listOf(1)), emptyList<Int>(), emptyMap<String, Any?>(),
            buildList { add(1) }, java.util.TreeSet(setOf(1)), 1..3, arrayOf(1, "a"), ArrayDeque(listOf(1)),
        )
        val encoder = Asked()
        for (value in values) assertEquals(false, StoreValues.holdsNonFinite(value, encoder), "${value::class} $value")
        assertEquals(0, encoder.asked)
    }

    @Test
    fun aDateOfASubclassIsATemporalValueWhateverTheEncoderWrites() {
        val encoder = Asked()
        assertEquals(false, StoreValues.holdsNonFinite(java.sql.Timestamp(0), encoder))
        assertEquals(false, StoreValues.holdsNonFinite(listOf(java.sql.Timestamp(0)), encoder))
        assertEquals(0, encoder.asked)
        // Nor a number, so a statement that adds one compiles as it did.
        assertEquals(false, SqliteCypherCompiler("g", null).compile("MATCH (n:N) RETURN (n.a + \$x) - n.b", mapOf("x" to java.sql.Timestamp(0))).nonFinite)
    }

    /** A list of the application's own class that the encoder writes as a float: only the JVM's `platformOwn` tells its class. */
    private class Listed(val value: Double) : AbstractList<Any?>() {
        override val size = 1
        override fun get(index: Int) = value.toString()
    }

    @Test
    fun aMergeOnAListOfTheApplicationsThatIsWrittenAsNaNFailsAsItRunsOnOracle() {
        val encoder = CypherEncoder { (it as? Listed)?.let { l -> DoubleNode(l.value) } }
        for ((value, fails) in listOf(Listed(Double.NaN) to true, Listed(1.5) to false, listOf(Double.NaN) to false)) {
            val compiler = OracleCypherCompiler("g", nullsEqualStored = true, eraStored = true, indexedProperties = emptySet(), encoder = encoder, rowsAsText = false, reencodeJson = false, readsAsText = false, temporalArithmeticStored = true)
            assertEquals(fails, "because of NaN property value" in compiler.compile("MERGE (n:N {x: \$x})", mapOf("x" to value)).sql, "$value")
        }
    }
}
