package org.drivine.sqlite

import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import org.drivine.backend.sqlite.SqliteDataSource
import org.drivine.cypher.store.ddl.SqliteDdl
import org.drivine.manager.NonTransactionalPersistenceManager
import org.drivine.manager.StatelessGraphObjectManager
import org.drivine.mapper.Neo4jObjectMapper
import org.drivine.mapper.SubtypeRegistry
import org.drivine.query.CypherStatement
import org.drivine.query.QuerySpecification
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.drivine.connection.DatabaseType
import org.drivine.connection.JdbcConnectionProvider
import org.drivine.connection.TablesOnFirstConnectionContract
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.sql.DriverManager
import javax.sql.DataSource
import kotlin.test.assertEquals

/** The graph's tables made on a SQLite provider's first connection, in a file of its own for each test. */
class SqliteTablesOnFirstConnectionTest : TablesOnFirstConnectionContract() {

    @TempDir
    lateinit var directory: Path

    private val path: String
        get() = directory.resolve("fresh.db").toString()

    override val writesAtOnce = false

    override fun provider(graph: String): JdbcConnectionProvider = JdbcConnectionProvider.sqlite("fresh", path, graphName = graph)

    override val type = DatabaseType.SQLITE

    /**
     * One connection: each of the pool's connections, committing nothing of itself, holds a transaction open as it
     * idles, and Drivine's SQLite transactions take the file's write lock as they begin (`BEGIN IMMEDIATE`), so a
     * second would wait for the first's, whichever the pool handed out.
     */
    override fun notCommittingPool(): HikariDataSource =
        HikariDataSource(HikariConfig().apply { dataSource = SqliteDataSource(path); isAutoCommit = false; maximumPoolSize = 1 })

    /** Connections that refuse to write (`query_only`): SQLite has no users, and a file's own permissions are the platform's. */
    override fun readOnly(graph: String): JdbcConnectionProvider {
        val file = SqliteDataSource(path)
        val reading = object : DataSource by file {
            override fun getConnection() = file.connection.also { c -> c.createStatement().use { it.execute("PRAGMA query_only = ON") } }
        }
        return JdbcConnectionProvider("fresh", DatabaseType.SQLITE, reading, graphName = graph)
    }

    /** The indexes of Drivine's own two labels, by which the store is opened without reading every node (liberation-data/drivine-cypher-spec#936). */
    private val openIndexNames = SqliteDdl(JdbcConnectionProvider.DEFAULT_GRAPH).openIndexes
        .map { Regex("""IF NOT EXISTS (\S+)""").find(it)!!.groupValues[1] }.sorted()

    /** Those of [openIndexNames] the file has. */
    private fun openIndexes(): List<String> = DriverManager.getConnection("jdbc:sqlite:$path").use { c ->
        c.createStatement().use { s ->
            s.executeQuery("SELECT name FROM sqlite_master WHERE type = 'index' ORDER BY 1").use { rows ->
                generateSequence { if (rows.next()) rows.getString(1) else null }.filter { it in openIndexNames }.toList()
            }
        }
    }

    /** The providers a test here made itself, each ended after it, or before the next is made. */
    private val own = mutableListOf<JdbcConnectionProvider>()

    private fun manager(provider: JdbcConnectionProvider) =
        NonTransactionalPersistenceManager(provider.also { own += it }, provider.name, provider.type, SubtypeRegistry())

    private fun names(pm: NonTransactionalPersistenceManager): List<String> =
        pm.query(QuerySpecification.withStatement(CypherStatement("MATCH (p:Person) RETURN p.name")).transform(String::class.java))

    private fun endOwn() {
        own.forEach { runCatching { it.end() } }
        own.clear()
    }

    @AfterEach
    fun endOwnProviders() = endOwn()

    @Test
    fun `a store made before the indexes that open it is opened by a reader that may not write, and a writer makes them`() {
        assertEquals(2, openIndexNames.size)
        manager(provider()).execute(QuerySpecification.withStatement(CypherStatement("CREATE (:Person {name: 'Ada'})")))
        assertEquals(openIndexNames, openIndexes())
        // The store as an earlier Drivine left it, without them.
        endOwn()
        DriverManager.getConnection("jdbc:sqlite:$path").use { c -> c.createStatement().use { s -> openIndexNames.forEach { s.execute("DROP INDEX $it") } } }

        // A reader opens it as before, and its object manager's backend too, without making them.
        val reader = manager(readOnly())
        StatelessGraphObjectManager(reader, Neo4jObjectMapper.instance, SubtypeRegistry())
        assertEquals(listOf("Ada"), names(reader))
        assertEquals(emptyList(), openIndexes())
        endOwn()

        // A connection that may write makes them as it opens the store.
        assertEquals(listOf("Ada"), names(manager(provider())))
        assertEquals(openIndexNames, openIndexes())
    }

    override fun tables(graph: String): List<String> = DriverManager.getConnection("jdbc:sqlite:$path").use { c ->
        c.prepareStatement("SELECT lower(name) FROM sqlite_master WHERE type = 'table' AND lower(name) LIKE ? ESCAPE '\\' ORDER BY 1").use { s ->
            s.setString(1, "${graph.lowercase()}\\_%")
            s.executeQuery().use { rows -> generateSequence { if (rows.next()) rows.getString(1) else null }.toList() }
        }
    }
}
