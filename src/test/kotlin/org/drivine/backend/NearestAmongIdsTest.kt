package org.drivine.backend

import org.drivine.annotation.NodeFragment
import org.drivine.annotation.NodeId
import org.drivine.annotation.VectorIndex
import org.drivine.connection.DatabaseType
import org.drivine.mapper.Neo4jObjectMapper
import org.drivine.mapper.SubtypeRegistry
import org.drivine.manager.StatelessGraphObjectManager
import org.drivine.query.grammar.CypherDialect
import org.drivine.test.RecordingStore
import org.junit.jupiter.api.Test
import org.neo4j.driver.Values
import sample.idkind.KeyedAny
import sample.idkind.KeyedBoolean
import sample.idkind.KeyedDate
import sample.idkind.KeyedDecimal
import sample.idkind.KeyedDuration
import sample.idkind.KeyedEnum
import sample.idkind.KeyedInstant
import sample.idkind.KeyedInt
import sample.idkind.KeyedLocalDateTime
import sample.idkind.KeyedLocalTime
import sample.idkind.KeyedLong
import sample.idkind.KeyedOffsetDateTime
import sample.idkind.KeyedOffsetTime
import sample.idkind.KeyedPeriod
import sample.idkind.KeyedUtilDate
import sample.idkind.KeyedUuid
import sample.idkind.KeyedView
import sample.idkind.KeyedZonedDateTime
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.OffsetTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.ZonedDateTime
import java.util.Date
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * A graph engine tells the ids of a search among ids apart by value ([GraphBackend.nearestAmongIds]): an id's text and the
 * id as the engine's driver gives it are the same id (liberation-data/drivine-cypher-spec#422).
 */
class NearestAmongIdsTest {

    @NodeFragment(labels = ["KeyedFloat"]) data class KeyedFloat(@NodeId val id: Float)
    @NodeFragment(labels = ["KeyedShort"]) data class KeyedShort(@NodeId val id: Short)
    @NodeFragment(labels = ["KeyedNumber"]) data class KeyedNumber(@NodeId val id: Number)
    @NodeFragment(labels = ["KeyedDoc"]) data class KeyedDoc(@NodeId val id: Date, @VectorIndex val embedding: List<Float>?)

    @NodeFragment(labels = ["KeyedMoment"]) data class KeyedMoment(@NodeId val id: Instant, @VectorIndex val embedding: List<Float>?)

    @NodeFragment(labels = ["KeyedWeight"]) data class KeyedWeight(@NodeId val id: Double, @VectorIndex val embedding: List<Float>?)

    @NodeFragment(labels = ["KeyedPrice"]) data class KeyedPrice(@NodeId val id: java.math.BigDecimal, @VectorIndex val embedding: List<Float>?)

    private fun ids(type: Class<*>, dialect: CypherDialect = CypherDialect.NEO4J_5) =
        backend(dialect).nearestAmongIds(type)

    private fun backend(dialect: CypherDialect) =
        CypherBackend(RecordingStore(DatabaseType.NEO4J), dialect.grammar(), Neo4jObjectMapper.instance)

    private fun check(type: Class<*>, text: String, vararg found: Any) {
        val idOf = ids(type)
        for (f in found) assertEquals(idOf(text), idOf(f), "${type.simpleName} $text, found as ${f.javaClass.simpleName} $f")
    }

    private fun duration(months: Long, days: Long, seconds: Long, nanos: Int) = Values.isoDuration(months, days, seconds, nanos).asObject()

    private val moment = ZonedDateTime.of(2030, 1, 1, 10, 0, 0, 0, ZoneOffset.UTC)
    private val fixedText = "2030-01-01T10:00:00.000000000Z"

    @Test
    fun `an id is the same as its text, as each driver gives it`() {
        check(KeyedLong::class.java, "01", 1L)
        check(KeyedInt::class.java, "-10", -10L)
        check(KeyedShort::class.java, "7", 7L)
        check(KeyedNumber::class.java, "2", 2L)
        check(KeyedNumber::class.java, "2.0", 2.0, 2L)
        check(KeyedBoolean::class.java, "true", true)
        check(KeyedUuid::class.java, "F0000000-0000-0000-0000-00000000000A", "f0000000-0000-0000-0000-00000000000a")
        check(KeyedEnum::class.java, "A", "A")
        check(KeyedAny::class.java, "1", "1")
        check(KeyedDate::class.java, "2030-01-01", LocalDate.of(2030, 1, 1), "2030-01-01")
        check(KeyedLocalDateTime::class.java, "2030-01-01T10:00:00", LocalDateTime.of(2030, 1, 1, 10, 0), "2030-01-01T10:00")
        check(KeyedLocalTime::class.java, "10:00:00", LocalTime.of(10, 0), "10:00")
        check(KeyedOffsetTime::class.java, "10:00Z", OffsetTime.of(10, 0, 0, 0, ZoneOffset.UTC), "10:00:00.000000000Z")
        for (type in listOf(KeyedInstant::class.java, KeyedOffsetDateTime::class.java, KeyedZonedDateTime::class.java)) {
            check(type, "2030-01-01T10:00:00Z", moment, moment.withZoneSameInstant(ZoneId.of("UTC")), moment.toOffsetDateTime(), fixedText)
        }
    }

    @Test
    fun `a Date id is the moment a driver gives`() =
        check(KeyedUtilDate::class.java, "2030-01-01T10:00:00Z", moment, moment.withZoneSameInstant(ZoneId.of("UTC")), moment.toOffsetDateTime(), fixedText)

    @Test
    fun `a Duration and a Period id are the duration a driver gives`() {
        check(KeyedDuration::class.java, "PT26H", duration(0, 0, 93600, 0), duration(0, 1, 7200, 0), "PT26H")
        check(KeyedDuration::class.java, "PT-1.5S", duration(0, 0, -2, 500_000_000))
        check(KeyedPeriod::class.java, "P1Y2M3D", duration(14, 3, 0, 0), "P1Y2M3D")
        check(KeyedPeriod::class.java, "P14M", duration(14, 0, 0, 0), "P1Y2M")
        for (dialect in listOf(CypherDialect.MEMGRAPH, CypherDialect.FALKORDB)) {
            assertNotEquals(ids(KeyedPeriod::class.java, dialect)("P14M"), ids(KeyedPeriod::class.java, dialect)("P1Y2M"), "held as text on $dialect")
        }
        check(KeyedPeriod::class.java, "P0D", duration(0, 0, 0, 0))
    }

    /** FalkorDB's client writes a float by its digits, 0.1, which is no float; Bolt writes the float's own value. */
    @Test
    fun `a Float id is the double either wire gives`() {
        val written = com.falkordb.impl.Utils.prepareQuery("RETURN \$id", mapOf("id" to 0.1f))
        assertTrue("`id`=0.1 " in written, written)
        check(KeyedFloat::class.java, "0.1", 0.1, 0.1f.toDouble())
    }

    @Test
    fun `a BigDecimal id is the number by its value, and a whole one is told apart from the next`() {
        check(KeyedDecimal::class.java, "2.50", 2.5)
        check(KeyedDecimal::class.java, "1E+2", 100L)
        val idOf = ids(KeyedDecimal::class.java)
        assertNotEquals(idOf("9007199254740993"), idOf("9007199254740992"))
    }

    @Test
    fun `a moment past Memgraph's microseconds is the one it holds, and Neo4j's nanoseconds are kept`() {
        val memgraph = CypherDialect.MEMGRAPH
        val nanos = moment.withNano(123_456_789)
        val micros = moment.withNano(123_456_000)
        for (type in listOf(KeyedInstant::class.java, KeyedOffsetDateTime::class.java, KeyedZonedDateTime::class.java)) {
            assertEquals(ids(type, memgraph)(nanos.toInstant().toString()), ids(type, memgraph)(micros), type.simpleName)
            assertNotEquals(ids(type)(nanos.toInstant().toString()), ids(type)(micros), type.simpleName)
        }
        assertEquals(ids(KeyedLocalDateTime::class.java, memgraph)("2030-01-01T10:00:00.123456789"), ids(KeyedLocalDateTime::class.java, memgraph)(micros.toLocalDateTime()))
        assertEquals(ids(KeyedLocalTime::class.java, memgraph)("10:00:00.123456789"), ids(KeyedLocalTime::class.java, memgraph)(micros.toLocalTime()))
        assertEquals(ids(KeyedDuration::class.java, memgraph)("PT1.123456789S"), ids(KeyedDuration::class.java, memgraph)(duration(0, 0, 1, 123_456_000)))
    }

    @Test
    fun `text that is no value of the type is no id, a view's id is its root's, and NaN is no number's`() {
        for (text in listOf("abc", "1.5x")) assertNull(ids(KeyedLong::class.java)(text))
        assertNull(ids(KeyedDate::class.java)("2030-13-01"))
        assertEquals("a", ids(KeyedView::class.java)("a"))
        assertEquals(Double.NaN, ids(sample.idkind.KeyedDouble::class.java)("NaN"))
    }

    @Test
    fun `the ids are bound as a save writes them, and text that is no value is left out`() {
        val statement = backend(CypherDialect.NEO4J_5).nearestAmong(KeyedDoc::class.java, null, listOf("2030-01-01T10:00:00Z", "abc"), 2, null, 3)
        assertTrue(listOf(Date.from(Instant.parse("2030-01-01T10:00:00Z"))) in statement.bindings.values, "${statement.bindings}")
        assertTrue(listOf(moment.toOffsetDateTime()) in statement.spec().parameters.values, "${statement.spec().parameters}")
    }

    @Test
    fun `two texts of one id as the engine holds it are bound once`() {
        val ids = listOf("2030-01-01T10:00:00.123456001Z", "2030-01-01T10:00:00.123456002Z")
        val moments = { dialect: CypherDialect -> backend(dialect).nearestAmong(KeyedMoment::class.java, null, ids, 2, null, 3).spec().parameters.values }
        val (a, b) = ids.map { Instant.parse(it).atOffset(ZoneOffset.UTC) }
        assertTrue(listOf(a.withNano(123_456_000)) in moments(CypherDialect.MEMGRAPH), "${moments(CypherDialect.MEMGRAPH)}")
        assertTrue(listOf(a, b) in moments(CypherDialect.NEO4J_5), "${moments(CypherDialect.NEO4J_5)}")
    }

    /** An id is given back as the caller's first text of it, under each text, and one the caller gave no text of as it is found. */
    @Test
    fun `a found id is given back as the caller's text`() {
        val store = RecordingStore(DatabaseType.NEO4J) { _ ->
            listOf(
                mapOf("seed" to moment, "near" to listOf(mapOf("id" to moment.plusDays(1), "score" to 0.9), mapOf("id" to "unread", "score" to 0.5))),
                mapOf("seed" to moment.plusDays(1), "near" to listOf(mapOf("id" to moment, "score" to 0.9))),
            )
        }
        val manager = StatelessGraphObjectManager(store, Neo4jObjectMapper.instance, SubtypeRegistry())
        val (a, again, b) = listOf("2030-01-01T10:00:00Z", "2030-01-01T10:00:00.000Z", "2030-01-02T10:00:00Z")

        val found = manager.loadNearestAmong(KeyedDoc::class.java, listOf(b, a, "abc", again), 5)

        assertEquals(listOf(b, a, again), found.keys.toList())
        assertEquals(listOf(b, "unread"), found.getValue(a).map { it.value })
        assertEquals(found.getValue(a), found.getValue(again))
        assertEquals(listOf(a), found.getValue(b).map { it.value })
    }

    /** FalkorDB gives a float in 15 significant digits (`%.15g`), and holds a decimal as a float. */
    @Test
    fun `a float of more than 15 digits is the one FalkorDB gives back, and is bound whole`() {
        val falkor = CypherDialect.FALKORDB
        for (type in listOf(sample.idkind.KeyedDouble::class.java, KeyedNumber::class.java, KeyedDecimal::class.java)) {
            val idOf = ids(type, falkor)
            for ((text, found) in listOf("0.12345678901234568" to 0.123456789012346, "-1234567.8901234567" to -1234567.89012346, "1.2345678901234567E20" to 1.23456789012346E20)) {
                assertEquals(idOf(text), idOf(found), "${type.simpleName} $text")
            }
        }
        assertNotEquals(ids(KeyedLong::class.java, falkor)("9007199254740993"), ids(KeyedLong::class.java, falkor)(9007199254740992L))
        assertNotEquals(ids(KeyedDecimal::class.java, falkor)("9007199254740993"), ids(KeyedDecimal::class.java, falkor)(9007199254740992L))
        assertEquals(Double.NaN, ids(sample.idkind.KeyedDouble::class.java, falkor)("NaN"))
        val bound = backend(falkor).nearestAmong(KeyedWeight::class.java, null, listOf("0.12345678901234568"), 2, null, 3).bindings
        assertTrue(listOf(0.12345678901234568) in bound.values, "$bound")
    }

    @Test
    fun `two texts of one decimal are bound once on FalkorDB, as the float it holds`() {
        val bound = backend(CypherDialect.FALKORDB).nearestAmong(KeyedPrice::class.java, null, listOf("2.5", "2.50", "9007199254740993"), 2, null, 3).bindings
        assertTrue(bound.values.any { it is List<*> && it.size == 2 && it.any { id -> id.toString() == "9007199254740993" } && 2.5 in it }, "$bound")
    }

    @Test
    fun `a Period whose years and months pass an Int is bound as it is on Neo4j`() =
        assertEquals(java.time.Period.parse("P2147483647Y12M"), ids(KeyedPeriod::class.java)("P2147483647Y12M"))
}
