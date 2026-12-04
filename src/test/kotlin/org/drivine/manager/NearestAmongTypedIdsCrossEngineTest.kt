package org.drivine.manager

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory
import org.drivine.annotation.NodeFragment
import org.drivine.annotation.NodeId
import org.drivine.annotation.VectorIndex
import org.drivine.connection.DatabaseType
import org.drivine.connection.FalkorDbConnectionProvider
import org.drivine.connection.Neo4jConnectionProvider
import org.drivine.mapper.Neo4jObjectMapper
import org.drivine.mapper.SubtypeRegistry
import org.drivine.oracle.OracleTestDatabase
import org.drivine.oracle.OracleTests
import org.drivine.postgres.PostgresTestDatabase
import org.drivine.postgres.PostgresTests
import org.drivine.query.QuerySpecification
import org.drivine.query.grammar.CypherDialect
import org.drivine.schema.SimilarityFunction
import org.drivine.schema.VectorIndexSpec
import org.drivine.sqlite.SqliteTestDatabase
import org.drivine.test.SharedFalkorDb
import org.drivine.test.SharedMemgraph
import org.drivine.test.SharedNeo4j
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestFactory
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZonedDateTime
import java.util.UUID
import kotlin.math.abs
import kotlin.test.assertEquals

/**
 * [GraphObjectOperations.loadNearestAmong] by an id of each type a `@NodeId` takes: each root is found as a load by its id
 * finds it, and each id comes back as the text it was given (liberation-data/drivine-cypher-spec#422). And the spec's
 * `among.yaml`, every step, on each store.
 */
abstract class NearestAmongTypedIdsContract {

    enum class Colour { RED, GREEN, BLUE }

    @NodeFragment(labels = ["AmongLong"]) data class LongDoc(@NodeId val id: Long, @VectorIndex val embedding: List<Float>?)
    @NodeFragment(labels = ["AmongInt"]) data class IntDoc(@NodeId val id: Int, @VectorIndex val embedding: List<Float>?)
    @NodeFragment(labels = ["AmongDouble"]) data class DoubleDoc(@NodeId val id: Double, @VectorIndex val embedding: List<Float>?)
    @NodeFragment(labels = ["AmongDate"]) data class DateDoc(@NodeId val id: LocalDate, @VectorIndex val embedding: List<Float>?)
    @NodeFragment(labels = ["AmongLocal"]) data class LocalDoc(@NodeId val id: LocalDateTime, @VectorIndex val embedding: List<Float>?)
    @NodeFragment(labels = ["AmongInstant"]) data class InstantDoc(@NodeId val id: Instant, @VectorIndex val embedding: List<Float>?)
    @NodeFragment(labels = ["AmongOffset"]) data class OffsetDoc(@NodeId val id: OffsetDateTime, @VectorIndex val embedding: List<Float>?)
    @NodeFragment(labels = ["AmongZoned"]) data class ZonedDoc(@NodeId val id: ZonedDateTime, @VectorIndex val embedding: List<Float>?)
    @NodeFragment(labels = ["AmongUuid"]) data class UuidDoc(@NodeId val id: UUID, @VectorIndex val embedding: List<Float>?)
    @NodeFragment(labels = ["AmongEnum"]) data class EnumDoc(@NodeId val id: Colour, @VectorIndex val embedding: List<Float>?)
    @NodeFragment(labels = ["AmongFlag"]) data class FlagDoc(@NodeId val id: Boolean, @VectorIndex val embedding: List<Float>?)
    @NodeFragment(labels = ["AmongMoment"]) data class MomentDoc(@NodeId val id: java.util.Date, @VectorIndex val embedding: List<Float>?)
    @NodeFragment(labels = ["AmongSpan"]) data class SpanDoc(@NodeId val id: Duration, @VectorIndex val embedding: List<Float>?)
    @NodeFragment(labels = ["AmongNano"]) data class NanoDoc(@NodeId val id: Instant, @VectorIndex val embedding: List<Float>?)
    @NodeFragment(labels = ["AmongLongDouble"]) data class LongDoubleDoc(@NodeId val id: Double, @VectorIndex val embedding: List<Float>?)
    @NodeFragment(labels = ["AmongOldNano"]) data class OldNanoDoc(@NodeId val id: Instant, @VectorIndex val embedding: List<Float>?)
    @NodeFragment(labels = ["AmongNanoSpan"]) data class NanoSpanDoc(@NodeId val id: Duration, @VectorIndex val embedding: List<Float>?)
    @NodeFragment(labels = ["AmongFloat"]) data class FloatDoc(@NodeId val id: Float, @VectorIndex val embedding: List<Float>?)

    @NodeFragment(labels = ["AmongClose"]) data class CloseDoc(@NodeId val id: Double, @VectorIndex val embedding: List<Float>?)
    @NodeFragment(labels = ["AmongMicros"]) data class MicrosDoc(@NodeId val id: Instant, @VectorIndex val embedding: List<Float>?)
    @NodeFragment(labels = ["AmongBoth", "AmongSecond"]) data class BothDoc(@NodeId val id: Long, @VectorIndex val embedding: List<Float>?)
    @NodeFragment(labels = ["AmongBoth"]) data class FirstDoc(@NodeId val id: Long, @VectorIndex val embedding: List<Float>?)

    @NodeFragment(labels = ["Doc"]) data class Doc(@NodeId val id: String, @VectorIndex val embedding: List<Float>?)
    @NodeFragment(labels = ["Place"]) data class Place(@NodeId val id: String, @VectorIndex(similarity = SimilarityFunction.EUCLIDEAN) val embedding: List<Float>?)
    @NodeFragment(labels = ["Tie"]) data class Tie(@NodeId val id: String, @VectorIndex val embedding: List<Float>?)
    @NodeFragment(labels = ["Named"]) data class Named(@NodeId val id: String, @VectorIndex val embedding: List<Float>?)
    @NodeFragment(labels = ["Counted"]) data class Counted(@NodeId val id: Long, @VectorIndex val embedding: List<Float>?)

    @NodeFragment(labels = ["Measured"]) data class Measured(@NodeId val id: Double, @VectorIndex val embedding: List<Float>?)

    protected abstract val store: String
    protected abstract val pm: PersistenceManager
    protected abstract val gom: StatelessGraphObjectManager
    protected abstract fun write(cypher: String)
    protected open fun vec(literal: String): String = literal

    private val near = listOf(1f, 0f, 0f) to listOf(0.8f, 0.6f, 0f)
    private val far = listOf(0f, 1f, 0f)

    /** Saves three nodes of [make]'s class, by [ids], and searches among their texts in each way: the first is nearest the second, and the second the third. */
    private fun <T : Any> check(type: Class<T>, ids: List<T>, texts: List<String>) {
        val label = type.getAnnotation(NodeFragment::class.java).labels.single()
        pm.indexes.ensure(VectorIndexSpec(label, "embedding", 3))
        ids.forEach { gom.save(it) }
        if (store == "neo4j") pm.execute(QuerySpecification.withStatement("CALL db.awaitIndexes(300)"))
        val expected = if (texts.size == 2) mapOf(texts[0] to listOf(texts[1]), texts[1] to listOf(texts[0]))
        else mapOf(texts[0] to listOf(texts[1], texts[2]), texts[1] to listOf(texts[0], texts[2]), texts[2] to listOf(texts[1], texts[0]))
        for (searchK in listOf(null, 10)) {
            val found = gom.loadNearestAmong(type, texts.reversed(), 5, null, null, searchK).mapValues { (_, n) -> n.map { it.value } }
            assertEquals(expected, found, "$label searchK $searchK")
        }
    }

    private fun <T : Any> three(type: Class<T>, texts: List<String>, make: (List<Float>, Int) -> T) =
        check(type, listOf(near.first, near.second, far).take(texts.size).mapIndexed { i, e -> make(e, i) }, texts)

    @Test fun `a Long id`() = three(LongDoc::class.java, listOf("1", "2", "9007199254740993")) { e, i -> LongDoc(listOf(1L, 2L, 9007199254740993L)[i], e) }
    @Test fun `an Int id`() = three(IntDoc::class.java, listOf("1", "2", "-10")) { e, i -> IntDoc(listOf(1, 2, -10)[i], e) }
    @Test fun `a Double id`() = three(DoubleDoc::class.java, listOf("1.5", "2.0", "1.0E20")) { e, i -> DoubleDoc(listOf(1.5, 2.0, 1e20)[i], e) }
    @Test fun `a LocalDate id`() = three(DateDoc::class.java, listOf("2030-01-01", "2030-01-02", "1969-12-31")) { e, i -> DateDoc(LocalDate.parse(listOf("2030-01-01", "2030-01-02", "1969-12-31")[i]), e) }
    @Test fun `a LocalDateTime id`() = three(LocalDoc::class.java, listOf("2030-01-01T10:00", "2030-01-01T10:00:01", "2030-01-01T10:00:00.5")) { e, i -> LocalDoc(LocalDateTime.parse(listOf("2030-01-01T10:00", "2030-01-01T10:00:01", "2030-01-01T10:00:00.5")[i]), e) }
    @Test fun `an Instant id`() = three(InstantDoc::class.java, listOf("2030-01-01T10:00:00Z", "2030-01-01T10:00:01Z", "1969-01-01T00:00:00Z")) { e, i -> InstantDoc(Instant.parse(listOf("2030-01-01T10:00:00Z", "2030-01-01T10:00:01Z", "1969-01-01T00:00:00Z")[i]), e) }
    @Test fun `an OffsetDateTime id`() = three(OffsetDoc::class.java, listOf("2030-01-01T10:00:00Z", "2030-01-01T10:00:01Z", "2030-01-01T10:00:02Z")) { e, i -> OffsetDoc(OffsetDateTime.parse("2030-01-01T10:00:0${i}Z"), e) }
    @Test fun `a ZonedDateTime id`() = three(ZonedDoc::class.java, listOf("2030-01-01T10:00:00Z", "2030-01-01T10:00:01Z", "2030-01-01T10:00:02Z")) { e, i -> ZonedDoc(ZonedDateTime.parse("2030-01-01T10:00:0${i}Z"), e) }
    @Test fun `a UUID id`() { val ids = (1..3).map { UUID(0, it.toLong()) }; three(UuidDoc::class.java, ids.map { it.toString() }) { e, i -> UuidDoc(ids[i], e) } }
    @Test fun `an enum id`() = three(EnumDoc::class.java, listOf("RED", "GREEN", "BLUE")) { e, i -> EnumDoc(Colour.entries[i], e) }
    @Test fun `a Boolean id`() = three(FlagDoc::class.java, listOf("true", "false")) { e, i -> FlagDoc(i == 0, e) }
    @Test fun `a Date id`() { val ids = listOf("2030-01-01T10:00:00Z", "2030-01-01T10:00:01Z", "2030-01-01T10:00:02.500Z"); three(MomentDoc::class.java, ids) { e, i -> MomentDoc(java.util.Date.from(Instant.parse(ids[i])), e) } }
    @Test fun `a Duration id`() { val ids = listOf("PT1H", "PT26H", "PT48H0.5S"); three(SpanDoc::class.java, ids) { e, i -> SpanDoc(Duration.parse(ids[i]), e) } }
    @Test fun `a Float id`() { val ids = listOf("0.1", "0.25", "3.5"); three(FloatDoc::class.java, ids) { e, i -> FloatDoc(ids[i].toFloat(), e) } }
    @Test fun `a Double id of 17 digits, which FalkorDB gives in 15`() { val ids = listOf("0.12345678901234568", "0.30000000000000004", "1234567.8901234567"); three(LongDoubleDoc::class.java, ids) { e, i -> LongDoubleDoc(ids[i].toDouble(), e) } }
    @Test fun `an Instant id of nanoseconds before 1970, which Memgraph holds in microseconds`() { val ids = listOf("1969-12-31T23:59:58.123456789Z", "1969-12-31T23:59:59.123456789Z", "1960-01-01T10:00:02.987654321Z"); three(OldNanoDoc::class.java, ids) { e, i -> OldNanoDoc(Instant.parse(ids[i]), e) } }
    @Test fun `a negative Duration id of nanoseconds, which Memgraph holds in microseconds`() { val ids = listOf("PT-1.123456789S", "PT-26H-0.123456789S", "PT1.123456789S"); three(NanoSpanDoc::class.java, ids) { e, i -> NanoSpanDoc(Duration.parse(ids[i]), e) } }
    @Test fun `an Instant id of nanoseconds, which Memgraph holds in microseconds`() { val ids = listOf("2031-01-01T10:00:00.123456789Z", "2031-01-01T10:00:01.123456789Z", "2031-01-01T10:00:02.123456789Z"); three(NanoDoc::class.java, ids) { e, i -> NanoDoc(Instant.parse(ids[i]), e) } }

    @Test
    fun `text that is no value of the id's type names no root, and two texts of one id are one`() {
        three(LongDoc::class.java, listOf("1", "2", "9007199254740993")) { e, i -> LongDoc(listOf(1L, 2L, 9007199254740993L)[i], e) }
        for (searchK in listOf(null, 10)) {
            val found = gom.loadNearestAmong(LongDoc::class.java, listOf("abc", "1", "01", "2"), 5, null, null, searchK)
            assertEquals(setOf("1", "01", "2"), found.keys, "searchK $searchK")
            assertEquals(listOf("1"), found.getValue("2").map { it.value }, "searchK $searchK")
            assertEquals(emptyMap(), gom.loadNearestAmong(LongDoc::class.java, listOf("abc"), 5, null, null, searchK))
        }
    }

    /** FalkorDB gives both ids back as 0.3 (its floats come in 15 digits). */
    @Test
    fun `two Double ids alike in 15 digits are told apart`() {
        pm.indexes.ensure(VectorIndexSpec("AmongClose", "embedding", 3))
        gom.save(CloseDoc(0.3, near.first)); gom.save(CloseDoc(0.30000000000000004, near.second)); gom.save(CloseDoc(7.5, far))
        if (store == "neo4j") pm.execute(QuerySpecification.withStatement("CALL db.awaitIndexes(300)"))
        val expected = mapOf("0.3" to listOf("0.30000000000000004", "7.5"), "0.30000000000000004" to listOf("0.3", "7.5"), "7.5" to listOf("0.30000000000000004", "0.3"))
        for (searchK in listOf(null, 10)) {
            assertEquals(expected, gom.loadNearestAmong(CloseDoc::class.java, expected.keys, 5, null, null, searchK).mapValues { (_, n) -> n.map { it.value } }, "searchK $searchK")
        }
    }

    /** Memgraph holds a time in microseconds, so it takes both texts for its one node's id: a node is no neighbour of its own. */
    @Test
    fun `two ids an engine takes for one are no neighbours of each other`() {
        pm.indexes.ensure(VectorIndexSpec("AmongMicros", "embedding", 3))
        gom.save(MicrosDoc(Instant.parse("2032-01-01T10:00:00.123456Z"), near.first))
        if (store == "neo4j") pm.execute(QuerySpecification.withStatement("CALL db.awaitIndexes(300)"))
        val ids = listOf("2032-01-01T10:00:00.123456001Z", "2032-01-01T10:00:00.123456002Z")
        for (searchK in listOf(null, 10)) for (neighbours in AmongNeighbours.entries) {
            val found = gom.loadNearestAmong(MicrosDoc::class.java, ids, 5, neighbours, null, null, searchK)
            assertEquals(if (store == "memgraph") ids.toSet() else emptySet(), found.keys, "$neighbours searchK $searchK")
            assert(found.values.all { it.isEmpty() }) { "$neighbours searchK $searchK: $found" }
        }
        // Each of the two is another root's neighbour, though, in either direction and through the index or not.
        if (store != "memgraph") return
        val (first, second) = ids
        val before = "2031-12-31T00:00:00Z"
        gom.save(MicrosDoc(Instant.parse(before), near.second))
        for (searchK in listOf(null, 10)) {
            fun found(neighbours: AmongNeighbours) = gom.loadNearestAmong(MicrosDoc::class.java, ids + before, 5, neighbours, null, null, searchK).mapValues { (_, n) -> n.map { it.value } }
            assertEquals(mapOf(first to listOf(before), second to listOf(before), before to listOf(first, second)), found(AmongNeighbours.ALL), "searchK $searchK")
            assertEquals(mapOf(first to emptyList(), second to emptyList(), before to listOf(first, second)), found(AmongNeighbours.AFTER), "searchK $searchK")
        }
    }

    /** Nodes of the index's label alone, each embedded as root 1 is, are nearer it than any root, so with a small searchK they are all it finds. */
    @Test
    fun `a root of two labels keeps its row where the index gives it none of both, and no neighbour lacks one`() {
        pm.indexes.ensure(VectorIndexSpec("AmongBoth", "embedding", 3))
        (101L..120L).forEach { gom.save(FirstDoc(it, near.first)) }
        gom.save(BothDoc(1, near.first)); gom.save(BothDoc(2, near.second))
        if (store == "neo4j") pm.execute(QuerySpecification.withStatement("CALL db.awaitIndexes(300)"))
        val ids = listOf("1", "2", "101")
        fun found(searchK: Int?) = gom.loadNearestAmong(BothDoc::class.java, ids, 1, null, null, searchK).mapValues { (_, n) -> n.map { it.value } }
        for (searchK in listOf(null, 50)) assertEquals(mapOf("1" to listOf("2"), "2" to listOf("1")), found(searchK), "searchK $searchK")
        val few = found(1)
        assertEquals(setOf("1", "2"), few.keys, "every root has its row: $few")
        assert(few.values.flatten().none { it == "101" }) { "$few" }
    }

    @TestFactory
    fun `among yaml`(): List<DynamicTest> {
        val spec = ObjectMapper(YAMLFactory()).readTree(requireNotNull(javaClass.getResource("/cypher/among.yaml")) { "No spec file cypher/among.yaml" })
        pm.execute(QuerySpecification.withStatement("MATCH (n) WHERE n:Doc OR n:Place OR n:Tie OR n:Named OR n:Counted OR n:Measured DETACH DELETE n"))
        for (index in spec["indexes"]) pm.indexes.ensure(
            VectorIndexSpec(index["label"].textValue(), "embedding", 3, similarity = SimilarityFunction.valueOf(index["options"]["similarity"].textValue()))
        )
        write(Regex("embedding: (\\[[^]]*])").replace(spec["graph"].textValue()) { "embedding: ${vec(it.groupValues[1])}" })
        if (store == "neo4j") pm.execute(QuerySpecification.withStatement("CALL db.awaitIndexes(300)"))
        return spec["cases"].flatMap { case -> case["steps"].mapIndexed { i, step -> DynamicTest.dynamicTest("${case["name"].textValue()} ${i + 1}") { run(step) } } }
    }

    private fun run(step: JsonNode) {
        val among = step["among"]
        val type = mapOf("Doc" to Doc::class.java, "Place" to Place::class.java, "Tie" to Tie::class.java, "Named" to Named::class.java, "Counted" to Counted::class.java, "Measured" to Measured::class.java).getValue(among["label"].textValue())
        val today = step["today"]?.firstOrNull { t -> t["stores"].any { it.textValue() == store } }
        val expected = (today ?: step)["rows"].associate { row -> row["seed"].textValue() to row["near"].map { it["id"].textValue() to it["score"].doubleValue() } }
        val found = gom.loadNearestAmong(
            type, among["ids"].map { it.textValue() }, among["topK"].intValue(), AmongNeighbours.valueOf((among["neighbours"]?.textValue() ?: "all").uppercase()),
            among["threshold"]?.doubleValue(), null, among["searchK"]?.intValue(),
        ).mapValues { (_, near) -> near.map { it.value to it.score } }
        assertEquals(expected.mapValues { (_, n) -> n.map { it.first } }, found.mapValues { (_, n) -> n.map { it.first } }, "$among")
        for ((seed, near) in expected) for ((want, got) in near.zip(found.getValue(seed))) assert(abs(want.second - got.second) < 1e-6) { "$among $seed: $want, $got" }
    }
}

private fun manager(pm: PersistenceManager, registry: SubtypeRegistry) = StatelessGraphObjectManager(pm, Neo4jObjectMapper.instance, registry)

class NearestAmongTypedIdsNeo4jTest : NearestAmongTypedIdsContract() {
    companion object {
        @JvmField val container = SharedNeo4j.forClass()
        private val registry = SubtypeRegistry()
        private lateinit var provider: Neo4jConnectionProvider
        private lateinit var shared: NonTransactionalPersistenceManager

        @JvmStatic @BeforeAll
        fun setup() {
            provider = Neo4jConnectionProvider(
                name = "neo-among-typed", type = DatabaseType.NEO4J, host = container.host, port = container.getMappedPort(7687), user = "neo4j",
                password = SharedNeo4j.PASSWORD, database = "neo4j", config = emptyMap(), subtypeRegistry = registry, cypherDialect = CypherDialect.NEO4J_5,
            )
            shared = NonTransactionalPersistenceManager(provider, "neo4j", DatabaseType.NEO4J, registry)
        }

        @JvmStatic @AfterAll fun teardown() = provider.end()
    }

    override val store = "neo4j"
    override val pm get() = shared
    override val gom get() = manager(shared, registry)
    override fun write(cypher: String) = shared.execute(QuerySpecification.withStatement(cypher))
}

class NearestAmongTypedIdsMemgraphTest : NearestAmongTypedIdsContract() {
    companion object {
        @JvmField val container = SharedMemgraph.forClass()
        private val registry = SubtypeRegistry()
        private lateinit var provider: Neo4jConnectionProvider
        private lateinit var shared: NonTransactionalPersistenceManager

        @JvmStatic @BeforeAll
        fun setup() {
            provider = Neo4jConnectionProvider(
                name = "memgraph-among-typed", type = DatabaseType.MEMGRAPH, host = container.host, port = container.getMappedPort(7687), user = "",
                password = "", database = null, config = emptyMap(), subtypeRegistry = registry, cypherDialect = CypherDialect.MEMGRAPH,
            )
            shared = NonTransactionalPersistenceManager(provider, "memgraph", DatabaseType.MEMGRAPH, registry)
        }

        @JvmStatic @AfterAll fun teardown() = provider.end()
    }

    override val store = "memgraph"
    override val pm get() = shared
    override val gom get() = manager(shared, registry)
    override fun write(cypher: String) = shared.execute(QuerySpecification.withStatement(cypher))
}

class NearestAmongTypedIdsFalkorDbTest : NearestAmongTypedIdsContract() {
    companion object {
        private const val GRAPH = "amongtyped"
        @JvmField val container = SharedFalkorDb.forClass()
        private val registry = SubtypeRegistry()
        private lateinit var provider: FalkorDbConnectionProvider
        private lateinit var shared: NonTransactionalPersistenceManager

        @JvmStatic @BeforeAll
        fun setup() {
            provider = FalkorDbConnectionProvider(
                name = "falkor-among-typed", host = container.host, port = container.getMappedPort(6379), password = null, graphName = GRAPH, subtypeRegistry = registry,
            )
            shared = NonTransactionalPersistenceManager(provider, GRAPH, DatabaseType.FALKORDB, registry)
        }

        @JvmStatic @AfterAll fun teardown() = provider.end()
    }

    override val store = "falkordb"
    override val pm get() = shared
    override val gom get() = manager(shared, registry)
    override fun vec(literal: String) = "vecf32($literal)"
    override fun write(cypher: String) = shared.execute(QuerySpecification.withStatement(cypher))
}

@OracleTests
class NearestAmongTypedIdsOracleTest : NearestAmongTypedIdsContract() {
    private val registry = SubtypeRegistry()
    override val store = "oracle"
    override val pm = OracleTestDatabase.graphManager("amongtyped", registry)
    override val gom get() = manager(pm, registry)
    override fun write(cypher: String) = OracleTestDatabase.seed(pm, cypher)
}

@PostgresTests
class NearestAmongTypedIdsPostgresTest : NearestAmongTypedIdsContract() {
    private val registry = SubtypeRegistry()
    override val store = "postgres"
    override val pm = PostgresTestDatabase.graphManager("amongtyped", registry)
    override val gom get() = manager(pm, registry)
    override fun write(cypher: String) = PostgresTestDatabase.seed(pm, cypher)
}

class NearestAmongTypedIdsSqliteTest : NearestAmongTypedIdsContract() {
    private val registry = SubtypeRegistry()
    override val store = "sqlite"
    override val pm = SqliteTestDatabase.graphManager("amongtyped", registry)
    override val gom get() = manager(pm, registry)
    override fun write(cypher: String) = SqliteTestDatabase.seed(pm, cypher)
}
