package org.drivine.sqlite

import org.drivine.annotation.FullTextIndex
import org.drivine.annotation.NodeFragment
import org.drivine.annotation.NodeId
import org.drivine.backend.sqlite.SqliteFunctions
import org.drivine.backend.sqlite.SqliteGraph
import org.drivine.backend.sqlite.SqliteIndexedSearch
import org.drivine.connection.DataSourceMap
import org.drivine.connection.DatabaseRegistry
import org.drivine.connection.DatabaseType
import org.drivine.connection.JdbcConnection
import org.drivine.connection.JdbcConnectionProvider
import org.drivine.connection.PinnedConnections
import org.drivine.manager.NonTransactionalPersistenceManager
import org.drivine.manager.PersistenceManager
import org.drivine.manager.PersistenceManagerFactory
import org.drivine.manager.StatelessGraphObjectManager
import org.drivine.mapper.Neo4jObjectMapper
import org.drivine.mapper.SubtypeRegistry
import org.drivine.query.QuerySpecification
import org.drivine.query.sqlStatement
import org.drivine.schema.FullTextIndexSpec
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
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.sql.DataSource
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@NodeFragment(labels = ["Memo"])
data class Memo(@NodeId val id: String, @FullTextIndex val body: String?, val title: String? = null)

/**
 * A full-text search on SQLite through its index's FTS5 table (liberation-data/drivine-cypher-spec#834), on a file in WAL
 * mode: the table is caught up and read in one snapshot of the store, in the search's own transaction or a savepoint of a
 * caller's; where it can't be caught up, as on a connection that can't write or while another holds the write lock, the
 * search runs without it at once, and finds and scores what it would have found through it.
 */
class SqliteFullTextIndexTest {

    @TempDir
    lateinit var directory: Path

    private lateinit var path: String
    private lateinit var provider: JdbcConnectionProvider
    private lateinit var pm: NonTransactionalPersistenceManager
    private lateinit var manager: StatelessGraphObjectManager

    /** The same nodes, written to a graph with no full-text index: what a search through the index must give, to the last bit. */
    private lateinit var plain: StatelessGraphObjectManager

    private val graph = SqliteGraph("fts")

    @BeforeEach
    fun open() {
        path = directory.resolve("fts.db").toString()
        provider = JdbcConnectionProvider.sqlite("fts", path, graphName = "fts")
        pm = NonTransactionalPersistenceManager(provider, "fts", DatabaseType.SQLITE, SubtypeRegistry())
        manager = managerOf(pm)
        val unindexed = JdbcConnectionProvider("plain", DatabaseType.SQLITE, provider.nativeDriver, graphName = "plain")
        plain = managerOf(NonTransactionalPersistenceManager(unindexed, "plain", DatabaseType.SQLITE, SubtypeRegistry()))
        pm.indexes.ensure(FullTextIndexSpec("Memo", listOf("body")))
    }

    @AfterEach
    fun close() {
        SqliteIndexedSearch.afterBehind.remove()
        provider.end()
    }

    private fun managerOf(pm: PersistenceManager) = StatelessGraphObjectManager(pm, Neo4jObjectMapper.instance, SubtypeRegistry())

    /** Saves [memos] to the indexed graph and to the plain one. */
    private fun save(vararg memos: Memo) {
        manager.saveAll(memos.toList())
        plain.saveAll(memos.toList())
    }

    private fun search(manager: StatelessGraphObjectManager, query: String): Map<String, Double> =
        manager.loadMatching(Memo::class.java, query, 50, 0.0).associate { it.value.id to it.score }

    /** Each hit's score's bits, so that two searches are compared to the last bit. */
    private fun bits(hits: Map<String, Double>) = hits.mapValues { it.value.toRawBits() }

    /** A connection to the file of SQLite's own, as a tool other than Drivine has: no Drivine function is registered on it. */
    private fun <T> onPlainConnection(block: (java.sql.Connection) -> T): T = DriverManager.getConnection("jdbc:sqlite:$path").use(block)

    /** The FTS5 table of the index, as the catalog records it. */
    private val side: String by lazy {
        onPlainConnection { c ->
            c.createStatement().use { s -> s.executeQuery("SELECT object_name FROM ${graph.catalog} WHERE kind = 'FULLTEXT_INDEX'").use { it.next(); it.getString(1) } }
        }
    }

    /** How many nodes the index's queue holds, which its catch-up has yet to write. */
    private fun queued(): Long = onPlainConnection { c ->
        c.createStatement().use { s -> s.executeQuery("SELECT COUNT(*) FROM ${side}_q").use { it.next(); it.getLong(1) } }
    }

    @Test
    fun `a search catches the table up with the nodes written since, and scores as a search without the index does`() {
        save(Memo("a", "alpha beta"), Memo("b", "gamma alpha alpha"), Memo("c", "delta"))
        assertTrue(queued() > 0, "the writes are queued for the index")
        val alpha = search(manager, "alpha")
        assertEquals(0, queued(), "the search caught the index up")
        assertEquals(setOf("a", "b"), alpha.keys)
        assertEquals(bits(search(plain, "alpha")), bits(alpha))

        // Changed, made and deleted, then searched again: each search as the plain graph's, bit for bit.
        save(Memo("a", "epsilon beta"), Memo("d", "alpha epsilon"))
        manager.delete("b", Memo::class.java)
        plain.delete("b", Memo::class.java)
        listOf("alpha", "epsilon", "beta", "\"alpha epsilon\"", "eps*", "+epsilon -beta", "gamma").forEach { query ->
            assertEquals(bits(search(plain, query)), bits(search(manager, query)), query)
        }
        assertEquals(setOf("a", "d"), search(manager, "epsilon").keys)
        assertEquals(emptySet(), search(manager, "gamma").keys)
    }

    @Test
    fun `a write another connection makes between the search's behind and its statement is not half read`() {
        save(Memo("a", "alpha beta"), Memo("b", "alpha"))
        search(manager, "alpha")
        assertEquals(0, queued())
        // A change to a property the index doesn't cover, of a node it holds: the node table's trigger takes the node out of
        // the side table and queues it. Read as statements apart, the search's would see the node gone and miss it.
        SqliteIndexedSearch.afterBehind.set {
            onPlainConnection { c ->
                c.createStatement().use { it.executeUpdate("UPDATE ${graph.nodes} SET props = json_set(props, '$.title', 'changed') WHERE props ->> '$.id' = 'a'") }
            }
        }
        val found = search(manager, "alpha")
        SqliteIndexedSearch.afterBehind.remove()
        assertEquals(setOf("a", "b"), found.keys)
        assertEquals(1, queued(), "the write was made, and queued for the next search")
        assertEquals(setOf("a", "b"), search(manager, "alpha").keys)
        assertEquals(0, queued())
    }

    @Test
    fun `a write another connection commits before the catch-up leaves the search's snapshot behind, and it runs without the index in it`() {
        save(Memo("a", "alpha beta"), Memo("b", "alpha"))
        search(manager, "alpha")
        save(Memo("c", "gamma"))
        val before = search(plain, "alpha")
        assertTrue(queued() > 0)
        // Committed after the search read behind: the catch-up's write is refused (SQLITE_BUSY_SNAPSHOT), and the search
        // reads the store as its snapshot holds it, without the index, so finds b as it was.
        SqliteIndexedSearch.afterBehind.set {
            onPlainConnection { c ->
                c.createStatement().use { it.executeUpdate("UPDATE ${graph.nodes} SET props = json_set(props, '$.body', 'zeta') WHERE props ->> '$.id' = 'b'") }
            }
        }
        val found = search(manager, "alpha")
        SqliteIndexedSearch.afterBehind.remove()
        assertEquals(bits(before), bits(found))
        assertTrue(queued() > 0, "nothing was caught up")
        assertEquals(setOf("a"), search(manager, "alpha").keys)
        assertEquals(0, queued())
    }

    @Test
    fun `on a connection that can't write the search runs without the index, and finds and scores what it would through it`() {
        save(Memo("a", "alpha beta"), Memo("b", "alpha alpha"))
        search(manager, "alpha")
        save(Memo("c", "alpha gamma"))
        val queuedBefore = queued()
        assertTrue(queuedBefore > 0)
        val readOnly = SQLiteDataSource(SQLiteConfig().apply { setReadOnly(true) }).apply { url = "jdbc:sqlite:$path" }
        val registered = object : DataSource by readOnly {
            override fun getConnection(): java.sql.Connection = readOnly.connection.also(SqliteFunctions::register)
        }
        val reader = JdbcConnectionProvider("reader", DatabaseType.SQLITE, registered, graphName = "fts")
        val found = search(managerOf(NonTransactionalPersistenceManager(reader, "reader", DatabaseType.SQLITE, SubtypeRegistry())), "alpha")
        assertEquals(setOf("a", "b", "c"), found.keys)
        assertEquals(bits(search(plain, "alpha")), bits(found))
        assertEquals(queuedBefore, queued(), "a connection that can't write caught nothing up")
        assertEquals(bits(found), bits(search(manager, "alpha")))
        assertEquals(0, queued())
    }

    @Test
    fun `while another connection holds the write lock the search runs without the index at once, not after the busy timeout`() {
        save(Memo("a", "alpha beta"), Memo("b", "alpha"))
        search(manager, "alpha")
        save(Memo("c", "alpha alpha gamma"))
        assertTrue(queued() > 0)
        onPlainConnection { writer ->
            writer.createStatement().use { it.execute("BEGIN IMMEDIATE") }
            try {
                val (found, timeout) = PinnedConnections.pinned(provider) {
                    val started = System.nanoTime()
                    val found = search(manager, "alpha")
                    val took = (System.nanoTime() - started) / 1_000_000
                    assertTrue(took < 5_000, "the search waited $took ms for the write lock")
                    // The search's connection, held for the block, has its busy timeout back.
                    found to PinnedConnections.on(provider) { c ->
                        (c as JdbcConnection).onDriver { d -> d.createStatement().use { s -> s.executeQuery("PRAGMA busy_timeout").use { it.next(); it.getLong(1) } } }
                    }
                }
                assertEquals(setOf("a", "b", "c"), found.keys)
                assertEquals(bits(search(plain, "alpha")), bits(found))
                assertEquals(30_000L, timeout)
                assertTrue(queued() > 0, "nothing was caught up")
            } finally {
                writer.createStatement().use { it.execute("ROLLBACK") }
            }
        }
        assertEquals(setOf("a", "b", "c"), search(manager, "alpha").keys)
        assertEquals(0, queued())
    }

    @Test
    fun `inside a caller's transaction the search catches up in a savepoint, sees the transaction's writes, and leaves it to go on`() {
        save(Memo("a", "alpha beta"))
        search(manager, "alpha")
        val registry = DatabaseRegistry(DataSourceMap()).also { it.register(provider) }
        val holder = TransactionContextHolder(registry)
        val inTransaction = managerOf(PersistenceManagerFactory(registry, holder).get("fts"))
        val transactions = Transactions(holder)

        // Rolled back: had the search committed, as its own transaction would, the caller's write would be kept.
        transactions.transaction(rollback = true) {
            inTransaction.save(Memo("c", "alpha delta"))
            assertEquals(setOf("a", "c"), search(inTransaction, "alpha").keys)
            inTransaction.save(Memo("d", "alpha"))
            assertEquals(setOf("a", "c", "d"), search(inTransaction, "alpha").keys)
        }
        assertEquals(setOf("a"), search(manager, "alpha").keys)
        assertEquals(bits(search(plain, "alpha")), bits(search(manager, "alpha")))

        transactions.transaction {
            inTransaction.save(Memo("e", "alpha epsilon"))
            assertEquals(setOf("a", "e"), search(inTransaction, "alpha").keys)
        }
        plain.save(Memo("e", "alpha epsilon"))
        assertEquals(setOf("a", "e"), search(manager, "alpha").keys)
        assertEquals(bits(search(plain, "alpha")), bits(search(manager, "alpha")))
        assertEquals(0, queued())
    }

    @Test
    fun `a query the table can't answer reads the nodes without it, and catches nothing up`() {
        save(Memo("a", "alpha beta alpha"), Memo("b", "alpha"))
        search(manager, "alpha")
        save(Memo("c", "alpha beta alpha gamma"))
        val queuedBefore = queued()
        assertTrue(queuedBefore > 0)
        // A phrase that holds a word twice is scored without the table, so reads no part of it, and needs no catch-up.
        val phrase = "\"alpha beta alpha\""
        val found = search(manager, phrase)
        assertEquals(setOf("a", "c"), found.keys)
        assertEquals(bits(search(plain, phrase)), bits(found))
        assertEquals(queuedBefore, queued(), "a search that reads no part of the table caught nothing up")
    }

    @Test
    fun `two searches at once that each read the table is behind both find what a search without it finds, and one catches it up`() {
        save(Memo("a", "alpha beta"), Memo("b", "alpha"))
        search(manager, "alpha")
        save(Memo("c", "alpha alpha gamma"), Memo("d", "delta alpha"))
        assertTrue(queued() > 0)
        val expected = bits(search(plain, "alpha"))
        // Each waits for the other after reading behind, so both ask for the write lock with the table still behind.
        val barrier = CyclicBarrier(2)
        val pool = Executors.newFixedThreadPool(2)
        try {
            val searches = (1..2).map {
                pool.submit<Map<String, Double>> {
                    SqliteIndexedSearch.afterBehind.set { barrier.await(10, TimeUnit.SECONDS) }
                    try {
                        search(manager, "alpha")
                    } finally {
                        SqliteIndexedSearch.afterBehind.remove()
                    }
                }
            }
            searches.forEach { assertEquals(expected, bits(it.get(30, TimeUnit.SECONDS))) }
        } finally {
            pool.shutdownNow()
        }
        assertEquals(0, queued(), "one of the two caught the table up")
        assertEquals(expected, bits(search(manager, "alpha")))
    }

    @Test
    fun `through the delegating manager the search has a connection of its own outside a transaction and the caller's inside one, and gives it back`() {
        // One connection in the pool: a search that kept its connection, or borrowed a second, would wait for it in vain.
        val single = JdbcConnectionProvider.sqlite("single", path, poolMax = 1, graphName = "fts")
        try {
            val registry = DatabaseRegistry(DataSourceMap()).also { it.register(single) }
            val holder = TransactionContextHolder(registry)
            val delegating = managerOf(PersistenceManagerFactory(registry, holder).get("single"))
            save(Memo("a", "alpha beta"))
            repeat(3) { n ->
                delegating.save(Memo("o$n", "alpha omicron"))
                plain.save(Memo("o$n", "alpha omicron"))
                assertEquals(bits(search(plain, "alpha")), bits(search(delegating, "alpha")))
                assertEquals(0, queued())
            }
            Transactions(holder).transaction(rollback = true) {
                delegating.save(Memo("t", "alpha tau"))
                assertEquals(setOf("a", "o0", "o1", "o2", "t"), search(delegating, "alpha").keys)
            }
            assertEquals(bits(search(plain, "alpha")), bits(search(delegating, "alpha")))
        } finally {
            single.end()
        }
    }

    @Test
    fun `through a manager of the application's own, which gives no connection, the search runs without the index`() {
        save(Memo("a", "alpha beta"), Memo("b", "alpha"))
        search(manager, "alpha")
        save(Memo("c", "alpha gamma"))
        val queuedBefore = queued()
        assertTrue(queuedBefore > 0)
        val wrapped = managerOf(object : PersistenceManager by pm {})
        val found = search(wrapped, "alpha")
        assertEquals(setOf("a", "b", "c"), found.keys)
        assertEquals(bits(search(plain, "alpha")), bits(found))
        assertEquals(queuedBefore, queued(), "a search with no connection of its own caught nothing up")
    }
}
