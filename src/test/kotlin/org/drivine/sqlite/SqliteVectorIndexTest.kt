package org.drivine.sqlite

import org.drivine.annotation.NodeFragment
import org.drivine.annotation.NodeId
import org.drivine.annotation.VectorIndex
import org.drivine.backend.sqlite.SqliteFunctions
import org.drivine.backend.sqlite.SqliteGraph
import org.drivine.backend.sqlite.SqliteIndexedSearch
import org.drivine.backend.sqlite.SqliteSelect
import org.drivine.backend.sqlite.SqliteSql
import org.drivine.connection.DataSourceMap
import org.drivine.connection.DatabaseRegistry
import org.drivine.connection.DatabaseType
import org.drivine.connection.JdbcConnectionProvider
import org.drivine.cypher.store.ValueLayout
import org.drivine.manager.NonTransactionalPersistenceManager
import org.drivine.manager.PersistenceManager
import org.drivine.manager.PersistenceManagerFactory
import org.drivine.manager.StatelessGraphObjectManager
import org.drivine.mapper.Neo4jObjectMapper
import org.drivine.mapper.SubtypeRegistry
import org.drivine.query.QuerySpecification
import org.drivine.query.sqlStatement
import org.drivine.schema.SimilarityFunction
import org.drivine.schema.VectorIndexSpec
import org.drivine.transaction.TransactionContextHolder
import org.drivine.transaction.Transactions
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.sqlite.SQLiteConfig
import org.sqlite.SQLiteDataSource
import java.nio.file.Path
import java.sql.DriverManager
import javax.sql.DataSource
import kotlin.math.abs
import kotlin.random.Random
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

@NodeFragment(labels = ["VecDoc"])
data class VecDoc(@NodeId val id: String, @VectorIndex val embedding: List<Float>?, val title: String? = null)

@NodeFragment(labels = ["VecPlace"])
data class VecPlace(@NodeId val id: String, @VectorIndex(similarity = SimilarityFunction.EUCLIDEAN) val embedding: List<Float>?)

@NodeFragment(labels = ["VecDollar"])
data class VecDollar(@NodeId val id: String, @VectorIndex val `$e`: List<Float>?)

/**
 * A nearest search on SQLite through its vector index's side table of packed embeddings (liberation-data/drivine-cypher-spec#834),
 * on a file in WAL mode, against the same nodes written to a graph with no index, whose search measures each node's JSON: the
 * table, once a search has caught it up, holds what packing every node of the label from scratch gives, after each kind of
 * write; and a search finds and scores, within 1e-6, what the JSON's does, caught up or not, with nodes queued since, in a
 * partition, by euclidean distance, under a property whose name begins with `$`, and with a vector of another size.
 */
class SqliteVectorIndexTest {

    @TempDir
    lateinit var directory: Path

    private lateinit var path: String
    private lateinit var provider: JdbcConnectionProvider
    private lateinit var pm: NonTransactionalPersistenceManager
    private lateinit var manager: StatelessGraphObjectManager

    /** The same nodes, written to a graph with no vector index: what a search through the side table must give. */
    private lateinit var plainPm: NonTransactionalPersistenceManager
    private lateinit var plain: StatelessGraphObjectManager

    private val graph = SqliteGraph("vec")
    private val random = Random(834)
    private val dimensions = 8

    @BeforeEach
    fun open() {
        path = directory.resolve("vec.db").toString()
        provider = JdbcConnectionProvider.sqlite("vec", path, graphName = "vec")
        pm = NonTransactionalPersistenceManager(provider, "vec", DatabaseType.SQLITE, SubtypeRegistry())
        manager = managerOf(pm)
        val unindexed = JdbcConnectionProvider("plain", DatabaseType.SQLITE, provider.nativeDriver, graphName = "plain")
        plainPm = NonTransactionalPersistenceManager(unindexed, "plain", DatabaseType.SQLITE, SubtypeRegistry())
        plain = managerOf(plainPm)
        pm.indexes.ensure(VectorIndexSpec("VecDoc", "embedding", dimensions))
    }

    @AfterEach
    fun close() {
        SqliteIndexedSearch.afterBehind.remove()
        provider.end()
    }

    private fun managerOf(pm: PersistenceManager) = StatelessGraphObjectManager(pm, Neo4jObjectMapper.instance, SubtypeRegistry())

    private fun embedding(size: Int = dimensions) = List(size) { random.nextDouble(-1.0, 1.0).toFloat() }

    /** Saves [docs] to the indexed graph and to the plain one. */
    private fun save(vararg docs: VecDoc) {
        manager.saveAll(docs.toList())
        plain.saveAll(docs.toList())
    }

    /** Runs the Cypher [cypher] on both graphs. */
    private fun both(cypher: String) {
        listOf(pm, plainPm).forEach { it.execute(QuerySpecification.withStatement(cypher)) }
    }

    private fun search(
        manager: StatelessGraphObjectManager, vector: List<Float>, topK: Int = 10, searchK: Int? = null, partition: String? = null, threshold: Double? = null,
    ) = manager.loadNearest(VecDoc::class.java, vector, topK, threshold, searchK, partition).map { it.value.id to it.score }

    /** A manager of the file's graph on a connection that may only read it, so a search through the table can't catch it up. */
    private fun readOnlyManager(): StatelessGraphObjectManager {
        val readOnly = SQLiteDataSource(SQLiteConfig().apply { setReadOnly(true) }).apply { url = "jdbc:sqlite:$path" }
        val registered = object : DataSource by readOnly {
            override fun getConnection(): java.sql.Connection = readOnly.connection.also(SqliteFunctions::register)
        }
        val reader = JdbcConnectionProvider("reader", DatabaseType.SQLITE, registered, graphName = "vec")
        return managerOf(NonTransactionalPersistenceManager(reader, "reader", DatabaseType.SQLITE, SubtypeRegistry()))
    }

    /** [expected] and [found] alike: the same hits, each score within 1e-6, and of hits that score alike within it, either order. */
    private fun assertAlike(expected: List<Pair<String, Double>>, found: List<Pair<String, Double>>, what: String) {
        assertEquals(expected.size, found.size, "$what: $expected against $found")
        expected.zip(found).forEach { (e, f) -> assertTrue(abs(e.second - f.second) <= 1e-6, "$what: $e against $f") }
        assertEquals(expected.map { it.first }.toSet(), found.map { it.first }.toSet(), what)
    }

    /** A connection to the file of SQLite's own, as a tool other than Drivine has: no Drivine function is registered on it. */
    private fun <T> onPlainConnection(block: (java.sql.Connection) -> T): T = DriverManager.getConnection("jdbc:sqlite:$path").use(block)

    private fun plainWrite(sql: String) = onPlainConnection { c -> c.createStatement().use { it.executeUpdate(sql) } }

    private fun rows(sql: String): List<List<Any?>> = onPlainConnection { c ->
        c.createStatement().use { s ->
            s.executeQuery(sql).use { r -> buildList { while (r.next()) add((1..r.metaData.columnCount).map { r.getObject(it) }) } }
        }
    }

    /** The side table of the vector index on [label], as the catalog records it. */
    private fun side(label: String = "VecDoc"): String =
        rows("SELECT object_name FROM ${graph.catalog} WHERE kind = 'VECTOR_INDEX' AND label = '$label'").single().single() as String

    /** How many nodes the index's queue holds, which its catch-up has yet to pack. */
    private fun queued(label: String = "VecDoc"): Long = (rows("SELECT COUNT(*) FROM ${side(label)}_q").single().single() as Number).toLong()

    /** The side table's rows, each node's nid and its packed embedding in hexadecimal. */
    private fun packed(label: String = "VecDoc"): List<List<Any?>> = rows("SELECT nid, hex(embedding) FROM ${side(label)} ORDER BY nid")

    /** What packing every node of [label] from scratch gives, by the module's `drivine_vector_pack`, as the side table holds it. */
    private fun fromScratch(label: String = "VecDoc", key: String = "embedding"): List<List<Any?>> {
        val value = "c.props -> ${SqliteSql.path(ValueLayout.escape(key))}"
        return DriverManager.getConnection("jdbc:sqlite:$path").use { c ->
            SqliteFunctions.register(c)
            c.createStatement().use { s ->
                s.executeQuery(
                    "SELECT c.nid, hex(drivine_vector_pack($value, $dimensions)) FROM ${graph.nodes} c " +
                        "WHERE ${SqliteSql.hasLabel("c", label)} AND drivine_vector_pack($value, $dimensions) IS NOT NULL ORDER BY c.nid",
                ).use { r -> buildList { while (r.next()) add(listOf(r.getObject(1), r.getObject(2))) } }
            }
        }
    }

    /** The side table's row of the node [id] set to [vector] packed, which no node's JSON then holds: what reads the table finds it. */
    private fun repack(id: String, vector: List<Float>, label: String = "VecDoc") = DriverManager.getConnection("jdbc:sqlite:$path").use { c ->
        SqliteFunctions.register(c)
        c.createStatement().use {
            it.executeUpdate(
                "UPDATE ${side(label)} SET embedding = drivine_vector_pack(json('[${vector.joinToString()}]'), $dimensions) " +
                    "WHERE nid = (SELECT nid FROM ${graph.nodes} WHERE props ->> '$.id' = '$id')",
            )
        }
    }

    /** A search, which catches the table up first, and the table against every node of the label packed from scratch. */
    private fun assertCaughtUp(after: String) {
        val vector = embedding()
        assertAlike(search(plain, vector), search(manager, vector), after)
        assertEquals(0, queued(), "the search caught the table up after $after")
        assertEquals(fromScratch(), packed(), "the side table after $after")
    }

    @Test
    fun `the side table, caught up by a search, is what packing every node of the label gives, after each kind of write`() {
        save(VecDoc("a", embedding()), VecDoc("b", embedding()), VecDoc("short", embedding(2)), VecDoc("none", null))
        both("CREATE (:VecOther {id: 'o', embedding: [${embedding().joinToString()}]})")
        assertTrue(queued() > 0, "the writes are queued for the index")
        assertCaughtUp("the first writes")
        listOf(
            "a node made" to { save(VecDoc("c", embedding())) },
            "an embedding set" to { save(VecDoc("a", embedding())) },
            "an embedding set to another size" to { save(VecDoc("b", embedding(3))) },
            "an embedding set where there was none" to { save(VecDoc("none", embedding())) },
            "an embedding removed" to { save(VecDoc("c", null)) },
            "another property set" to { save(VecDoc("a", embedding(), title = "kept")) },
            "a label added" to { both("MATCH (n:VecOther {id: 'o'}) SET n:VecDoc") },
            "a label removed" to { both("MATCH (n:VecDoc {id: 'a'}) REMOVE n:VecDoc") },
            "a node deleted" to { manager.delete("none", VecDoc::class.java); plain.delete("none", VecDoc::class.java) },
        ).forEach { (what, write) -> write(); assertCaughtUp(what) }

        // A plain sqlite3's writes, which run no host function: the triggers queue them all the same.
        val p = embedding().joinToString()
        plainWrite("INSERT INTO ${graph.nodes} (labels, props, stamp) VALUES ('[\"VecDoc\"]', '{\"id\": \"p\", \"embedding\": [$p]}', NULL)")
        plainWrite("UPDATE ${graph.nodes} SET props = json_set(props, '$.embedding', json('[${embedding().joinToString()}]')) WHERE props ->> '$.id' = 'p'")
        assertTrue(queued() > 0)
        search(manager, embedding())
        assertEquals(0, queued())
        assertEquals(fromScratch(), packed(), "the side table after a plain sqlite3's writes")
        // INSERT OR REPLACE deletes the row it replaces without its delete trigger: the insert's queues the node all the same.
        plainWrite(
            "INSERT OR REPLACE INTO ${graph.nodes} (nid, labels, props, stamp) SELECT nid, labels, " +
                "json_set(props, '$.embedding', json('[${embedding().joinToString()}]')), stamp FROM ${graph.nodes} WHERE props ->> '$.id' = 'p'",
        )
        assertTrue(queued() > 0)
        search(manager, embedding())
        assertEquals(fromScratch(), packed(), "the side table after a plain sqlite3's INSERT OR REPLACE")
    }

    @Test
    fun `a search through the table finds what the JSON's does, caught up and on a connection that can't catch it up, with nodes queued since`() {
        (1..60).forEach { save(VecDoc("d$it", embedding())) }
        save(VecDoc("zero", List(dimensions) { 0f }), VecDoc("short", embedding(2)))
        val vector = embedding()
        assertAlike(search(plain, vector), search(manager, vector), "caught up")
        assertAlike(search(plain, vector, topK = 5, searchK = 20), search(manager, vector, topK = 5, searchK = 20), "caught up, searchK")
        (61..80).forEach { save(VecDoc("d$it", embedding())) }
        save(VecDoc("d7", embedding()))
        val queuedBefore = queued()
        assertTrue(queuedBefore > 0)

        // A connection that can't write searches as the statement is, reading each node queued since by its JSON.
        val found = search(readOnlyManager(), vector, topK = 15)
        assertAlike(search(plain, vector, topK = 15), found, "with nodes queued since, not caught up")
        assertEquals(queuedBefore, queued(), "a connection that can't write caught nothing up")
        assertAlike(search(plain, vector, topK = 15), search(manager, vector, topK = 15), "caught up again")
        assertEquals(0, queued())
    }

    @Test
    fun `a write another connection commits after the search read behind leaves its snapshot behind, and it runs as it is`() {
        (1..20).forEach { save(VecDoc("d$it", embedding())) }
        search(manager, embedding())
        save(VecDoc("d21", embedding()))
        val vector = embedding()
        val before = search(plain, vector)
        assertTrue(queued() > 0)
        SqliteIndexedSearch.afterBehind.set {
            plainWrite("UPDATE ${graph.nodes} SET props = json_set(props, '$.title', 'changed') WHERE props ->> '$.id' = 'd1'")
        }
        val found = search(manager, vector)
        SqliteIndexedSearch.afterBehind.remove()
        assertAlike(before, found, "in the search's snapshot")
        assertTrue(queued() > 0, "nothing was caught up")
        search(manager, vector)
        assertEquals(0, queued())
    }

    @Test
    fun `while another connection holds the write lock the search runs as it is at once, not after the busy timeout`() {
        (1..20).forEach { save(VecDoc("d$it", embedding())) }
        search(manager, embedding())
        save(VecDoc("d21", embedding()))
        val vector = embedding()
        onPlainConnection { writer ->
            writer.createStatement().use { it.execute("BEGIN IMMEDIATE") }
            try {
                val started = System.nanoTime()
                val found = search(manager, vector)
                val took = (System.nanoTime() - started) / 1_000_000
                assertTrue(took < 5_000, "the search waited $took ms for the write lock")
                assertAlike(search(plain, vector), found, "while the write lock is held")
                assertTrue(queued() > 0, "nothing was caught up")
            } finally {
                writer.createStatement().use { it.execute("ROLLBACK") }
            }
        }
        search(manager, vector)
        assertEquals(0, queued())
    }

    @Test
    fun `two searches on two connections that both read the table behind find what the JSON's does, one catching it up`() {
        (1..40).forEach { save(VecDoc("d$it", embedding())) }
        search(manager, embedding())
        (41..50).forEach { save(VecDoc("d$it", embedding())) }
        save(VecDoc("d3", embedding()))
        assertTrue(queued() > 0)
        val vector = embedding()
        val expected = search(plain, vector, topK = 12)
        // Each reads behind in its own snapshot, then both go on to catch up at once: one takes the write lock, the other can't.
        val bothBehind = java.util.concurrent.CyclicBarrier(2)
        val pool = java.util.concurrent.Executors.newFixedThreadPool(2)
        try {
            val searches = (1..2).map {
                pool.submit<List<Pair<String, Double>>> {
                    SqliteIndexedSearch.afterBehind.set { bothBehind.await(10, java.util.concurrent.TimeUnit.SECONDS) }
                    try { search(manager, vector, topK = 12) } finally { SqliteIndexedSearch.afterBehind.remove() }
                }
            }
            searches.forEach { assertAlike(expected, it.get(30, java.util.concurrent.TimeUnit.SECONDS), "two searches at once") }
        } finally {
            pool.shutdownNow()
        }
        assertEquals(0, queued(), "one of them caught the table up")
        assertEquals(fromScratch(), packed())
    }

    @Test
    fun `inside a caller's transaction the search catches up in a savepoint, sees the transaction's writes, and leaves it to go on`() {
        save(VecDoc("a", embedding()))
        search(manager, embedding())
        val registry = DatabaseRegistry(DataSourceMap()).also { it.register(provider) }
        val holder = TransactionContextHolder(registry)
        val inTransaction = managerOf(PersistenceManagerFactory(registry, holder).get("vec"))
        val vector = embedding()
        Transactions(holder).transaction(rollback = true) {
            inTransaction.save(VecDoc("c", vector))
            assertEquals("c", search(inTransaction, vector).first().first)
            // The transaction goes on after the search, and its next search sees its next write.
            val next = embedding()
            inTransaction.save(VecDoc("d", next))
            assertEquals("d", search(inTransaction, next).first().first)
            assertEquals(setOf("a", "c", "d"), search(inTransaction, vector).map { it.first }.toSet())
        }
        assertEquals(listOf("a"), search(manager, vector).map { it.first })
        assertEquals(0, queued())
        assertEquals(fromScratch(), packed())
    }

    @Test
    fun `a partition's search reads the partition label's side table, and its catch-up packs that label's nodes`() {
        pm.indexes.ensure(VectorIndexSpec("VecTenant", "embedding", dimensions))
        (1..40).forEach { save(VecDoc("d$it", embedding())) }
        both("MATCH (n:VecDoc) WHERE toInteger(substring(n.id, 1)) % 2 = 0 SET n:VecTenant")
        val vector = embedding()
        val byJson = search(plain, vector, topK = 8, partition = "VecTenant")
        assertTrue(byJson.all { it.first.substring(1).toInt() % 2 == 0 }, "$byJson")
        assertAlike(byJson, search(manager, vector, topK = 8, partition = "VecTenant"), "a partition")
        assertEquals(0, queued("VecTenant"))
        assertEquals(20, packed("VecTenant").size)
        assertEquals(fromScratch("VecTenant"), packed("VecTenant"))
        // The search reads VecTenant's table, not VecDoc's: a node packed as the query vector in VecTenant's comes first, one
        // packed so in VecDoc's alone is measured as its JSON is.
        search(manager, embedding())
        repack("d2", vector, "VecTenant")
        repack("d4", vector)
        val found = search(manager, vector, topK = 20, partition = "VecTenant")
        assertEquals("d2" to 1.0, found.first().let { it.first to Math.round(it.second * 1e6) / 1e6 })
        assertTrue(found.none { it.first == "d4" && abs(it.second - 1.0) < 1e-6 }, "$found")
    }

    @Test
    fun `a threshold, a searchK and a partition together give through the table what they give through the JSON, queued nodes and all`() {
        pm.indexes.ensure(VectorIndexSpec("VecTenant", "embedding", dimensions))
        (1..60).forEach { save(VecDoc("d$it", embedding())) }
        both("MATCH (n:VecDoc) WHERE toInteger(substring(n.id, 1)) % 3 <> 0 SET n:VecTenant")
        val vector = embedding()
        // A threshold that cuts some of the searchK nearest, so the topK that come back are fewer than asked for.
        val all = search(plain, vector, topK = 40, partition = "VecTenant")
        val threshold = all[12].second
        fun asked(manager: StatelessGraphObjectManager) = search(manager, vector, topK = 20, searchK = 30, partition = "VecTenant", threshold = threshold)
        val byJson = asked(plain)
        assertEquals(13, byJson.size, "$byJson")
        assertTrue(byJson.all { it.second >= threshold && it.first.substring(1).toInt() % 3 != 0 }, "$byJson")
        // Nodes written since the last catch-up, and one taken out of the partition, are read from the queue by their JSON.
        assertAlike(byJson, asked(manager), "caught up")
        (61..70).forEach { save(VecDoc("d$it", embedding())) }
        both("MATCH (n:VecDoc) WHERE n.id IN ['d61', 'd62', 'd64', 'd65'] SET n:VecTenant")
        both("MATCH (n:VecDoc {id: '${byJson.first().first}'}) REMOVE n:VecTenant")
        assertTrue(queued("VecTenant") > 0)
        val queuedBefore = queued("VecTenant")
        assertAlike(asked(plain), asked(readOnlyManager()), "with nodes queued since, not caught up")
        assertEquals(queuedBefore, queued("VecTenant"))
        assertAlike(asked(plain), asked(manager), "caught up again")
        assertEquals(0, queued("VecTenant"))
        assertEquals(fromScratch("VecTenant"), packed("VecTenant"))
    }

    @Test
    fun `an index whose side table was dropped by hand, its record left, is searched through each node's JSON, by loadNearest and by queryNodes`() {
        (1..30).forEach { save(VecDoc("d$it", embedding())) }
        val vector = embedding()
        search(manager, vector)
        val table = side()
        // Drops as the index's own drop does, the triggers first, but leaves the record that names the table.
        listOf("DROP TRIGGER ${table}_i", "DROP TRIGGER ${table}_d", "DROP TRIGGER ${table}_u", "DROP TABLE $table", "DROP TABLE ${table}_q")
            .forEach(::plainWrite)
        save(VecDoc("d31", embedding()), VecDoc("d2", embedding()))
        assertAlike(search(plain, vector), search(manager, vector), "loadNearest")
        val name = VectorIndexSpec("VecDoc", "embedding", dimensions).effectiveName
        val query = QuerySpecification.withStatement("CALL db.index.vector.queryNodes('$name', 5, \$v) YIELD node, score RETURN {id: node.id, score: score}")
            .bind(mapOf("v" to vector)).transform(Map::class.java)
        assertAlike(search(plain, vector, topK = 5), pm.query(query).map { it["id"] as String to (it["score"] as Number).toDouble() }, "queryNodes")
    }

    @Test
    fun `by euclidean distance, and under a property whose name begins with a dollar, the table's search finds what the JSON's does`() {
        pm.indexes.ensure(VectorIndexSpec("VecPlace", "embedding", dimensions, SimilarityFunction.EUCLIDEAN))
        pm.indexes.ensure(VectorIndexSpec("VecDollar", "\$e", dimensions))
        (1..30).forEach {
            val place = VecPlace("p$it", embedding())
            manager.save(place); plain.save(place)
            val dollar = VecDollar("e$it", embedding())
            manager.save(dollar); plain.save(dollar)
        }
        val vector = embedding()
        fun places(manager: StatelessGraphObjectManager) = manager.loadNearest(VecPlace::class.java, vector, 6, null, null, null).map { it.value.id to it.score }
        fun dollars(manager: StatelessGraphObjectManager) = manager.loadNearest(VecDollar::class.java, vector, 6, null, null, null).map { it.value.id to it.score }
        assertAlike(places(plain), places(manager), "euclidean")
        assertAlike(dollars(plain), dollars(manager), "a dollar property")
        assertEquals(0, queued("VecPlace"))
        assertEquals(0, queued("VecDollar"))
        assertEquals(30, packed("VecDollar").size)
        assertEquals(fromScratch("VecDollar", "\$e"), packed("VecDollar"))
    }

    @Test
    fun `a vector of another size than the index's measures each node's JSON, and catches nothing up`() {
        (1..20).forEach { save(VecDoc("d$it", embedding())) }
        save(VecDoc("s1", embedding(2)), VecDoc("s2", embedding(2)))
        search(manager, embedding())
        save(VecDoc("d21", embedding()))
        val queuedBefore = queued()
        val two = embedding(2)
        val found = search(manager, two)
        assertEquals(setOf("s1", "s2"), found.map { it.first }.toSet())
        assertAlike(search(plain, two), found, "another size")
        assertEquals(queuedBefore, queued(), "a search that reads no part of the table caught nothing up")
    }

    @Test
    fun `an index an earlier version made, a record alone, is built in place at the next ensure, keeping its name, and searched through its table`() {
        val legacyProvider = JdbcConnectionProvider("legacy", DatabaseType.SQLITE, provider.nativeDriver, graphName = "legacy")
        val legacyPm = NonTransactionalPersistenceManager(legacyProvider, "legacy", DatabaseType.SQLITE, SubtypeRegistry())
        val legacy = managerOf(legacyPm)
        val catalog = SqliteGraph("legacy").catalog
        legacyPm.execute(QuerySpecification.withStatement("MATCH (n) DETACH DELETE n"))
        // As a version before drivine-cypher-spec#834 made it: the record alone, of form 2.
        plainWrite(
            "INSERT INTO $catalog (kind, label, properties, name, object_name, details) VALUES ('VECTOR_INDEX', 'VecDoc', '[\"embedding\"]', " +
                "'legacy_vec', NULL, '{\"form\": 2, \"dimensions\": $dimensions, \"similarity\": \"COSINE\"}')",
        )
        (1..30).forEach { VecDoc("d$it", embedding()).let { doc -> legacy.save(doc); plain.save(doc) } }
        val vector = embedding()
        assertAlike(search(plain, vector), search(legacy, vector), "a record alone, every node's JSON")

        legacyPm.indexes.ensure(VectorIndexSpec("VecDoc", "embedding", dimensions, name = "legacy_vec"))
        val record = rows("SELECT name, object_name, details ->> '$.form' FROM $catalog WHERE kind = 'VECTOR_INDEX'").single()
        assertEquals("legacy_vec", record[0])
        assertEquals(3L, (record[2] as Number).toLong())
        val table = record[1] as String
        assertAlike(search(plain, vector), search(legacy, vector), "built in place")
        assertEquals(30L, (rows("SELECT COUNT(*) FROM $table").single().single() as Number).toLong())
        assertEquals(0L, (rows("SELECT COUNT(*) FROM ${table}_q").single().single() as Number).toLong())
        // The search reads the table: a node packed as the query vector there, as no node's JSON holds it, comes first.
        DriverManager.getConnection("jdbc:sqlite:$path").use { c ->
            SqliteFunctions.register(c)
            c.createStatement().use {
                it.executeUpdate(
                    "UPDATE $table SET embedding = drivine_vector_pack(json('[${vector.joinToString()}]'), $dimensions) " +
                        "WHERE nid = (SELECT nid FROM ${SqliteGraph("legacy").nodes} WHERE props ->> '$.id' = 'd30')",
                )
            }
        }
        assertEquals("d30" to 1.0, search(legacy, vector).first().let { it.first to Math.round(it.second * 1e6) / 1e6 })
        legacyProvider.end()
    }

    @Test
    fun `db index vector queryNodes reads the index's side table where its record names one, and finds what it finds through the JSON`() {
        val name = VectorIndexSpec("VecDoc", "embedding", dimensions).effectiveName
        (1..40).forEach { save(VecDoc("d$it", embedding())) }
        // The plain graph's index a record alone, as an earlier version made it: searched through each node's JSON.
        plainWrite(
            "INSERT INTO ${SqliteGraph("plain").catalog} (kind, label, properties, name, object_name, details) VALUES ('VECTOR_INDEX', 'VecDoc', " +
                "'[\"embedding\"]', '$name', NULL, '{\"form\": 2, \"dimensions\": $dimensions, \"similarity\": \"COSINE\", \"aliases\": [\"other_vec\"]}')",
        )
        val vector = embedding()
        fun query(pm: PersistenceManager, index: String) = pm.query(
            QuerySpecification.withStatement("CALL db.index.vector.queryNodes('$index', 7, \$v) YIELD node, score RETURN {id: node.id, score: score}")
                .bind(mapOf("v" to vector)).transform(Map::class.java),
        ).map { it["id"] as String to (it["score"] as Number).toDouble() }
        val byJson = query(plainPm, name)
        assertEquals(7, byJson.size)
        assertAlike(byJson, query(plainPm, "other_vec"), "by an alias")
        // Compiled Cypher reads the table and each node queued since by its JSON, and catches nothing up.
        val queuedBefore = queued()
        assertTrue(queuedBefore > 0)
        assertAlike(byJson, query(pm, name), "through the side table, every node queued")
        assertEquals(queuedBefore, queued())
        search(manager, vector)
        assertEquals(0, queued())
        assertAlike(byJson, query(pm, name), "through the side table, caught up")
        plainWrite("UPDATE ${graph.catalog} SET details = json_set(details, '$.aliases', json('[\"other_vec\"]')) WHERE kind = 'VECTOR_INDEX' AND name = '$name'")
        // The search reads the packed embeddings: one packed as the query vector, as no node's JSON holds it, comes first.
        repack("d40", vector)
        assertEquals("d40" to 1.0, query(pm, name).first().let { it.first to Math.round(it.second * 1e6) / 1e6 })
        assertEquals("d40" to 1.0, query(pm, "other_vec").first().let { it.first to Math.round(it.second * 1e6) / 1e6 }, "by an alias, through the side table")
        assertEquals("d40", search(manager, vector).first().first)
        assertTrue(byJson.first().first != "d40" || byJson.first().second < 1.0)
        assertContains(
            assertFailsWith<Exception> { query(pm, "missing_vec") }.message.orEmpty(), "missing_vec",
        )
    }

    @Test
    fun `gives a name once, a record's own before another's alias, with that record's side table`() {
        val own = VectorIndexSpec("VecDoc", "embedding", dimensions).effectiveName
        val other = VectorIndexSpec("VecTenant", "embedding", dimensions).effectiveName
        pm.indexes.ensure(VectorIndexSpec("VecTenant", "embedding", dimensions))
        (1..20).forEach { save(VecDoc("d$it", embedding())) }
        both("MATCH (n:VecDoc) WHERE toInteger(substring(n.id, 1)) % 2 = 0 SET n:VecTenant")
        // Both tables caught up, then each record also answers to the other's own name: VecDoc's sorts first, VecTenant's after.
        search(manager, embedding())
        search(manager, embedding(), partition = "VecTenant")
        assertEquals(0, queued())
        assertEquals(0, queued("VecTenant"))
        listOf(other to own, own to other).forEach { (record, alias) ->
            plainWrite(
                "UPDATE ${graph.catalog} SET details = json_set(details, '$.aliases', json('[\"$alias\"]')) WHERE kind = 'VECTOR_INDEX' AND name = '$record'",
            )
        }
        val vector = embedding()
        repack("d6", vector, "VecTenant")
        repack("d8", vector)
        fun query(index: String) = pm.query(
            QuerySpecification.withStatement("CALL db.index.vector.queryNodes('$index', 20, \$v) YIELD node, score RETURN node.id")
                .bind(mapOf("v" to vector)).transform(String::class.java),
        )
        // The name is VecDoc's own: its index, every VecDoc node, through its own side table, where d8 is packed as the vector.
        val byOwn = query(own)
        assertEquals("d8", byOwn.first())
        assertEquals(20, byOwn.size)
        // VecTenant's own name, though the record sorting first also answers to it, still reads VecTenant's table, where d6 is.
        val byOther = query(other)
        assertEquals("d6", byOther.first())
        assertEquals(10, byOther.size)
    }

    @Test
    fun `an alias two records both carry is given once, for the record the catalog reads first, with that record's side table`() {
        val first = VectorIndexSpec("VecDoc", "embedding", dimensions).effectiveName
        val second = VectorIndexSpec("VecTenant", "embedding", dimensions).effectiveName
        // The catalog is read by name, so VecDoc's record comes first.
        assertTrue(first < second, "$first sorts before $second")
        pm.indexes.ensure(VectorIndexSpec("VecTenant", "embedding", dimensions))
        (1..20).forEach { save(VecDoc("d$it", embedding())) }
        both("MATCH (n:VecDoc) WHERE toInteger(substring(n.id, 1)) % 2 = 0 SET n:VecTenant")
        search(manager, embedding())
        search(manager, embedding(), partition = "VecTenant")
        assertEquals(0, queued())
        assertEquals(0, queued("VecTenant"))
        // Both records answer to a name neither owns.
        plainWrite(
            "UPDATE ${graph.catalog} SET details = json_set(details, '$.aliases', json('[\"shared_vec\"]')) " +
                "WHERE kind = 'VECTOR_INDEX' AND name IN ('$first', '$second')",
        )
        val vector = embedding()
        repack("d6", vector, "VecTenant")
        repack("d8", vector)
        val found = pm.query(
            QuerySpecification.withStatement("CALL db.index.vector.queryNodes('shared_vec', 20, \$v) YIELD node, score RETURN node.id")
                .bind(mapOf("v" to vector)).transform(String::class.java),
        )
        // VecDoc's index, every VecDoc node, through its own side table, where d8 is packed as the vector; not VecTenant's ten, nor d6.
        assertEquals("d8", found.first())
        assertEquals(20, found.size)
    }

    @Test
    fun `a record of a similarity Drivine doesn't know is left out, its index refused as not made, and the graph's others searched`() {
        val name = VectorIndexSpec("VecDoc", "embedding", dimensions).effectiveName
        (1..5).forEach { save(VecDoc("d$it", embedding())) }
        plainWrite(
            "INSERT INTO ${graph.catalog} (kind, label, properties, name, object_name, details) VALUES ('VECTOR_INDEX', 'VecBogus', " +
                "'[\"embedding\"]', 'bogus_vec', NULL, '{\"form\": 2, \"dimensions\": $dimensions, \"similarity\": \"bogus\", \"aliases\": [\"bogus_alias\"]}')",
        )
        val vector = embedding()
        fun query(index: String) = pm.query(
            QuerySpecification.withStatement("CALL db.index.vector.queryNodes('$index', 3, \$v) YIELD node, score RETURN node.id")
                .bind(mapOf("v" to vector)).transform(String::class.java),
        )
        assertEquals(3, query(name).size)
        listOf("bogus_vec", "bogus_alias").forEach { index ->
            assertContains(
                assertFailsWith<Exception> { query(index) }.message.orEmpty(),
                "The index '$index' does not exist, as Neo4j says of a vector index the graph has not made.",
            )
        }
    }

    @Test
    fun `an alias of no text or only whitespace is left out, and the record answers to its own name and its other aliases`() {
        val name = VectorIndexSpec("VecDoc", "embedding", dimensions).effectiveName
        (1..5).forEach { save(VecDoc("d$it", embedding())) }
        plainWrite(
            "UPDATE ${graph.catalog} SET details = json_set(details, '$.aliases', json('[\"  \", \"\", \"ok_alias\"]')) " +
                "WHERE kind = 'VECTOR_INDEX' AND name = '$name'",
        )
        val vector = embedding()
        fun query(index: String) = pm.query(
            QuerySpecification.withStatement("CALL db.index.vector.queryNodes('$index', 3, \$v) YIELD node, score RETURN node.id")
                .bind(mapOf("v" to vector)).transform(String::class.java),
        )
        val byOwn = query(name)
        assertEquals(3, byOwn.size)
        assertEquals(byOwn, query("ok_alias"))
    }

    @Test
    fun `a left-out record still holds its name, so another record's alias of it is refused, not searched in the other's index`() {
        val name = VectorIndexSpec("VecDoc", "embedding", dimensions).effectiveName
        (1..5).forEach { save(VecDoc("d$it", embedding())) }
        // Left out: a similarity Drivine doesn't know, no size, and two with no name, each owning its default name.
        val unnamed = VectorIndexSpec("VecLeft", "embedding", dimensions).effectiveName
        val unsized = VectorIndexSpec("VecUnsized", "embedding", dimensions).effectiveName
        listOf(
            Triple("VecDot", "'dot_vec'", "{\"form\": 2, \"dimensions\": $dimensions, \"similarity\": \"DOT\"}"),
            Triple("VecZero", "'zero_vec'", "{\"form\": 2, \"dimensions\": 0, \"similarity\": \"COSINE\"}"),
            Triple("VecLeft", "NULL", "{\"form\": 2, \"dimensions\": $dimensions, \"similarity\": \"DOT\"}"),
            Triple("VecUnsized", "NULL", "{\"form\": 2, \"similarity\": \"COSINE\"}"),
        ).forEach { (label, own, details) ->
            plainWrite(
                "INSERT INTO ${graph.catalog} (kind, label, properties, name, object_name, details) VALUES ('VECTOR_INDEX', '$label', " +
                    "'[\"embedding\"]', $own, NULL, '$details')",
            )
        }
        // The good record also answers to each left-out record's name, as an alias.
        plainWrite(
            "UPDATE ${graph.catalog} SET details = json_set(details, '$.aliases', json('[\"dot_vec\", \"zero_vec\", \"$unnamed\", \"$unsized\"]')) " +
                "WHERE kind = 'VECTOR_INDEX' AND name = '$name'",
        )
        val vector = embedding()
        fun query(index: String) = pm.query(
            QuerySpecification.withStatement("CALL db.index.vector.queryNodes('$index', 3, \$v) YIELD node, score RETURN node.id")
                .bind(mapOf("v" to vector)).transform(String::class.java),
        )
        assertEquals(3, query(name).size)
        listOf("dot_vec", "zero_vec", unnamed, unsized).forEach { index ->
            assertContains(
                assertFailsWith<Exception>(index) { query(index) }.message.orEmpty(),
                "The index '$index' does not exist, as Neo4j says of a vector index the graph has not made.",
            )
        }
    }

    @Test
    fun `a record with no name, or a blank one, is found by its default name, label, property and vector`() {
        listOf("VecUnnamed" to "NULL", "VecBlank" to "''").forEach { (label, name) ->
            plainWrite(
                "INSERT INTO ${graph.catalog} (kind, label, properties, name, object_name, details) VALUES ('VECTOR_INDEX', '$label', " +
                    "'[\"embedding\"]', $name, NULL, '{\"form\": 2, \"dimensions\": $dimensions, \"similarity\": \"COSINE\"}')",
            )
        }
        val vector = embedding()
        listOf("VecUnnamed", "VecBlank").forEach { label ->
            pm.execute(
                QuerySpecification.withStatement("UNWIND range(1, 4) AS i CREATE (:$label {id: '$label' + i, embedding: \$e})")
                    .bind(mapOf("e" to vector)),
            )
            val found = pm.query(
                QuerySpecification.withStatement(
                    "CALL db.index.vector.queryNodes('${label}_embedding_vector', 10, \$v) YIELD node, score RETURN {id: node.id, score: score}",
                ).bind(mapOf("v" to vector)).transform(Map::class.java),
            )
            assertEquals((1..4).map { "$label$it" }.toSet(), found.map { it["id"] }.toSet(), label)
            assertTrue(found.all { abs((it["score"] as Number).toDouble() - 1.0) < 1e-6 }, label)
        }
    }

    @Test
    fun `a side table that isn't a name Drivine makes is refused, and a blank one is none`() {
        fun plan(table: String?) = SqliteSelect(graph, VecDoc::class.java, emptyList(), emptyMap())
            .nearestTo("embedding", SimilarityFunction.COSINE, null, embedding(), 3, null, org.drivine.cypher.api.VectorIndex(dimensions = dimensions, table = table))
        val refused = assertFailsWith<IllegalArgumentException> { plan("vec_v2_x; DROP TABLE vec_node") }
        assertEquals("The vector index's side table 'vec_v2_x; DROP TABLE vec_node' isn't a name Drivine makes.", refused.message)
        assertNull(plan(" ").behind)
        assertTrue(plan(side()).behind != null)
    }
}
