package org.drivine.postgres

import org.drivine.connection.ConnectionProperties
import org.drivine.connection.ConnectionProviderBuilder
import org.drivine.connection.DataSourceMap
import org.drivine.connection.DatabaseRegistry
import org.drivine.connection.DatabaseType
import org.drivine.connection.JdbcConnectionProvider
import org.drivine.manager.NonTransactionalPersistenceManager
import org.drivine.mapper.SubtypeRegistry
import org.drivine.query.QuerySpecification
import org.drivine.query.sqlStatement
import org.drivine.test.PostgresTestContainer
import org.junit.jupiter.api.Test
import org.postgresql.ds.PGSimpleDataSource
import java.net.URLEncoder
import kotlin.test.assertEquals

/**
 * Postgres's JIT threshold on the connections Drivine opens and is given (drivine-cypher-spec#697), on a live store: a pool
 * Drivine makes opens each connection with it as a startup option, which holds after a reset and in a statement pgjdbc
 * has prepared on the server; the application's own options win; it can be turned off; and a session of the application's
 * own data source is set to it as Drivine first takes it.
 */
@PostgresTests
class PostgresJitThresholdTest {

    private fun pooled(name: String, url: String = PostgresTestContainer.getJdbcUrl(), setsJitThreshold: Boolean = true) =
        JdbcConnectionProvider.pooled(
            name, DatabaseType.POSTGRES, url,
            PostgresTestContainer.getConnectionUsername(), PostgresTestContainer.getConnectionPassword(),
            graphName = "jit697", setsJitThreshold = setsJitThreshold,
        )

    /** A setting's value on [session], by `SHOW`. */
    private fun show(session: java.sql.Connection, setting: String): String =
        session.createStatement().use { s -> s.executeQuery("SHOW $setting").use { it.next(); it.getString(1) } }

    @Test
    fun `each connection of a pool Drivine makes is opened with the threshold, which a reset keeps`() {
        val provider = pooled("jit697a")
        try {
            provider.nativeDriver.connection.use { session ->
                assertEquals("1e+07", show(session, "jit_above_cost"))
                session.createStatement().use { it.execute("RESET ALL") }
                assertEquals("1e+07", show(session, "jit_above_cost"), "a startup option is the session's default, which RESET ALL goes back to")
                session.createStatement().use { it.execute("DISCARD ALL") }
                assertEquals("1e+07", show(session, "jit_above_cost"))
                // pgjdbc prepares a statement on the server from its fifth run, and keeps its plan: the threshold is
                // already in place for it.
                session.prepareStatement("SELECT current_setting('jit_above_cost')").use { ps ->
                    repeat(8) { ps.executeQuery().use { rs -> rs.next(); assertEquals("1e+07", rs.getString(1), "run ${it + 1}") } }
                }
            }
            // And on the connections Drivine hands out, every one of the pool's.
            val sessions = (1..3).map { provider.nativeDriver.connection }
            try {
                sessions.forEach { assertEquals("1e+07", show(it, "jit_above_cost")) }
            } finally {
                sessions.forEach { it.close() }
            }
        } finally {
            provider.end()
        }
    }

    @Test
    fun `the application's own options go after Drivine's, and its threshold wins`() {
        val options = URLEncoder.encode("-c jit_above_cost=500 -c work_mem=7MB", Charsets.UTF_8).replace("+", "%20")
        val provider = pooled("jit697b", PostgresTestContainer.getJdbcUrl() + "?options=$options")
        try {
            provider.nativeDriver.connection.use { session ->
                assertEquals("500", show(session, "jit_above_cost"))
                assertEquals("7MB", show(session, "work_mem"))
            }
        } finally {
            provider.end()
        }
    }

    @Test
    fun `turned off, a pool's connections are opened with Postgres's own threshold`() {
        val provider = pooled("jit697c", setsJitThreshold = false)
        try {
            provider.nativeDriver.connection.use { session -> assertEquals("100000", show(session, "jit_above_cost")) }
        } finally {
            provider.end()
        }
    }

    @Test
    fun `a datasource's properties turn it off, and leave it on where they don't say`() {
        fun registered(name: String, setsJitThreshold: Boolean?) = ConnectionProviderBuilder(DatabaseRegistry(DataSourceMap())).withProperties(
            ConnectionProperties(
                type = DatabaseType.POSTGRES, host = PostgresTestContainer.getConnectionHost(), port = PostgresTestContainer.getConnectionPort(),
                userName = PostgresTestContainer.getConnectionUsername(), password = PostgresTestContainer.getConnectionPassword(),
                databaseName = PostgresTestContainer.DATABASE, defaultGraphPath = "jit697", setsJitThreshold = setsJitThreshold,
            ),
        ).register(name) as JdbcConnectionProvider
        for ((setsJitThreshold, expected) in listOf(null to "1e+07", false to "100000")) {
            val provider = registered("jit697-$setsJitThreshold", setsJitThreshold)
            try {
                provider.nativeDriver.connection.use { session -> assertEquals(expected, show(session, "jit_above_cost"), "setsJitThreshold = $setsJitThreshold") }
            } finally {
                provider.end()
            }
        }
    }

    @Test
    fun `a session of the application's own data source is set to the threshold as Drivine first takes it, unless turned off`() {
        val dataSource = PGSimpleDataSource().apply {
            setUrl(PostgresTestContainer.getJdbcUrl())
            user = PostgresTestContainer.getConnectionUsername()
            password = PostgresTestContainer.getConnectionPassword()
        }
        fun threshold(provider: JdbcConnectionProvider): Any? =
            NonTransactionalPersistenceManager(provider, provider.name, DatabaseType.POSTGRES, SubtypeRegistry())
                .query(QuerySpecification.withStatement(sqlStatement("SHOW jit_above_cost"))).single()
        assertEquals("1e+07", threshold(JdbcConnectionProvider("jit697d", DatabaseType.POSTGRES, dataSource, graphName = "jit697")))
        assertEquals("100000", threshold(JdbcConnectionProvider("jit697e", DatabaseType.POSTGRES, dataSource, graphName = "jit697", setsJitThreshold = false)))
    }
}
