package org.drivine.postgres

import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import org.drivine.DrivineException
import org.drivine.backend.postgres.PostgresGraph
import org.drivine.connection.DatabaseType
import org.drivine.connection.JdbcConnectionProvider
import org.drivine.connection.TablesOnFirstConnectionContract
import org.drivine.manager.NonTransactionalPersistenceManager
import org.drivine.mapper.SubtypeRegistry
import org.drivine.query.CypherStatement
import org.drivine.query.QuerySpecification
import org.drivine.test.PostgresTestContainer
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.sql.DriverManager
import java.sql.SQLException
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** The graph's tables made on a Postgres provider's first connection, in a database made for each test. */
@PostgresTests
class PostgresTablesOnFirstConnectionTest : TablesOnFirstConnectionContract() {

    private val database = "fresh_${databases.incrementAndGet()}"
    private val reader = "${database}_reader"

    @BeforeEach
    fun makeDatabase() {
        dropDatabase()
        PostgresTestDatabase.run("CREATE DATABASE $database")
    }

    @AfterEach
    fun dropDatabase() {
        endAll()
        PostgresTestDatabase.run("DROP DATABASE IF EXISTS $database WITH (FORCE)", "DROP ROLE IF EXISTS $reader")
    }

    private fun url() = JdbcConnectionProvider.postgresUrl(PostgresTestContainer.getConnectionHost(), PostgresTestContainer.getConnectionPort(), database)

    /** A connection to the test's database as its owner, through no provider, so it makes nothing. */
    private fun owner() = DriverManager.getConnection(url(), PostgresTestContainer.getConnectionUsername(), PostgresTestContainer.getConnectionPassword())

    override fun provider(graph: String): JdbcConnectionProvider = JdbcConnectionProvider.pooled(
        "fresh", DatabaseType.POSTGRES, url(), PostgresTestContainer.getConnectionUsername(), PostgresTestContainer.getConnectionPassword(), graphName = graph,
    )

    override val type = DatabaseType.POSTGRES

    override fun notCommittingPool(): HikariDataSource = HikariDataSource(
        HikariConfig().apply {
            jdbcUrl = url()
            username = PostgresTestContainer.getConnectionUsername()
            password = PostgresTestContainer.getConnectionPassword()
            isAutoCommit = false
            addDataSourceProperty("stringtype", "unspecified")
        },
    )

    /** A role that may read the tables of [graph] and make nothing: no role but the owner may make a table in `public` here. */
    override fun readOnly(graph: String): JdbcConnectionProvider {
        PostgresTestDatabase.run("CREATE ROLE $reader LOGIN PASSWORD 'reader'")
        owner().use { c ->
            c.createStatement().use {
                it.execute("REVOKE CREATE ON SCHEMA public FROM PUBLIC")
                it.execute("GRANT SELECT ON ${graph}_node, ${graph}_edge, ${graph}_schema TO $reader")
            }
        }
        return JdbcConnectionProvider.pooled("fresh", DatabaseType.POSTGRES, url(), reader, "reader", graphName = graph)
    }

    /**
     * A store made before the store layout drivine:17, used by a user who may read it and not ensure it: ensuring it, as an
     * object manager's backend does, fails saying the graph needs ensuring by a user with DDL rights, and so does a
     * statement that calls a function a later layout brought, `<graph>_list_text` (drivine:17, drivine-cypher-spec#346,
     * #961) or `<graph>_to_float` (drivine:18, drivine-cypher-spec#633), each named with the layout it came with. Each
     * keeps the store's error as its cause.
     */
    @Test
    fun `a user who may not ensure a store of an earlier layout is told it needs ensuring by a user with DDL rights`() {
        val graph = "drivine"
        JdbcConnectionProvider.pooled("fresh", DatabaseType.POSTGRES, url(), PostgresTestContainer.getConnectionUsername(), PostgresTestContainer.getConnectionPassword(), graphName = graph).let { owner ->
            try {
                NonTransactionalPersistenceManager(owner, owner.name, owner.type, SubtypeRegistry())
                    .execute(QuerySpecification.withStatement(CypherStatement("CREATE (:Box {l: [1, 2]})")))
            } finally {
                owner.end()
            }
        }
        // As drivine:16 left it: no function for a list's text, nor a text's float, and the node table's mark the earlier
        // layout's.
        owner().use { c ->
            c.createStatement().use {
                it.execute("DROP FUNCTION ${graph}_list_text(jsonb)")
                it.execute("DROP FUNCTION ${graph}_to_float(text)")
                it.execute("COMMENT ON TABLE ${graph}_node IS 'drivine:16'")
            }
        }
        val provider = readOnly(graph)
        try {
            val reader = NonTransactionalPersistenceManager(provider, provider.name, provider.type, SubtypeRegistry())
            val page = "see https://drivine.org/store-layout/18/"
            val ensuring = assertFailsWith<DrivineException> { PostgresGraph.ensured(reader) }
            assertTrue(ensuring.message!!.startsWith("The graph 'drivine' needs ensuring by a user with DDL rights:"), ensuring.message)
            assertTrue("drivine_to_float" in ensuring.message!! && ensuring.message!!.endsWith(page), ensuring.message)
            assertEquals("42501", generateSequence<Throwable>(ensuring) { it.cause }.filterIsInstance<SQLException>().first().sqlState)

            val statement = assertFailsWith<DrivineException> {
                reader.query(QuerySpecification.withStatement(CypherStatement("MATCH (n:Box) RETURN toString(n.l)")))
            }
            assertEquals(
                "The graph 'drivine' needs ensuring by a user with DDL rights: its function drivine_list_text, which toString() of a " +
                    "list calls, is missing (it came with the store layout drivine:17) - $page",
                statement.message,
            )
            assertEquals("42883", generateSequence<Throwable>(statement) { it.cause }.filterIsInstance<SQLException>().first().sqlState)

            // Worded alike in the three libraries (liberation-data/drivine#946, liberation-data/drivine-python#636).
            val float = assertFailsWith<DrivineException> {
                reader.query(QuerySpecification.withStatement(CypherStatement("RETURN toFloat(\$s)")).bind(mapOf("s" to "1_000")))
            }
            assertEquals(
                "The graph 'drivine' needs ensuring by a user with DDL rights: its function drivine_to_float, which toFloat() of a " +
                    "text calls, is missing (it came with the store layout drivine:18) - $page",
                float.message,
            )
        } finally {
            provider.end()
        }
    }

    override fun tables(graph: String): List<String> = owner().use { c ->
        c.prepareStatement("SELECT table_name FROM information_schema.tables WHERE table_name LIKE ? ORDER BY 1").use { s ->
            s.setString(1, "${graph.lowercase()}\\_%")
            s.executeQuery().use { rows -> generateSequence { if (rows.next()) rows.getString(1) else null }.toList() }
        }
    }

    private companion object {
        /** Names each test's database apart from the others'. */
        val databases = AtomicInteger()
    }
}
