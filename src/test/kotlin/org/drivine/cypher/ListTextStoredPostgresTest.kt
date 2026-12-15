package org.drivine.cypher

import org.drivine.connection.DatabaseType
import org.drivine.connection.JdbcConnection
import org.drivine.connection.JdbcConnectionProvider
import org.drivine.manager.NonTransactionalPersistenceManager
import org.drivine.mapper.JdbcResultMapper
import org.drivine.mapper.SubtypeRegistry
import org.drivine.postgres.PostgresTestDatabase
import org.drivine.postgres.PostgresTests
import org.drivine.query.CypherStatement
import org.drivine.query.QuerySpecification
import org.drivine.test.PostgresTestContainer
import org.drivine.test.SqlCypherFixtures
import org.junit.jupiter.api.Test
import java.sql.DriverManager
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * On Postgres, `toString()` of a list calls the graph's `<graph>_list_text` where the module's probe finds the session should,
 * where the function is there and JIT won't compile it on every call (drivine-cypher-spec#566, #697), and writes the list's
 * text out where it isn't: the same text either way. A session opened with JIT off calls it, so a statement after the function
 * is dropped says the graph needs ensuring, and the next writes the text out. A probe that fails within a transaction leaves the
 * transaction as it was.
 */
@PostgresTests
class ListTextStoredPostgresTest {

    private val cypher = "MATCH (n:T) RETURN toString(n.v)"

    /** A graph of its own for each test: a session's answer is remembered for the process, and a function dropped stays dropped. */
    private fun graph() = "lts_${UUID.randomUUID().toString().replace("-", "").take(10)}"

    /** [url] with the session option that turns JIT off. */
    private fun jitOff(url: String) = url + (if ('?' in url) "&" else "?") + "options=-c%20jit%3Doff"

    private fun NonTransactionalPersistenceManager.run(cypher: String): List<Any?> =
        query(QuerySpecification.withStatement(CypherStatement(cypher)))

    @Test
    fun `a session with JIT off calls the graph's function of a list's text, and after it is dropped writes the text out`() {
        val g = graph()
        val owner = PostgresTestDatabase.graphManager(g)
        val provider = JdbcConnectionProvider.pooled(
            "jitoff", DatabaseType.POSTGRES, jitOff(PostgresTestContainer.getJdbcUrl()), PostgresTestContainer.USER, PostgresTestContainer.PASSWORD,
            graphName = g,
        )
        try {
            owner.run("CREATE (:T {v: [1, 2.5, 3]})")
            val pm = NonTransactionalPersistenceManager(provider, provider.name, provider.type, SubtypeRegistry())
            val text = pm.run(cypher)
            assertEquals(1, text.size)
            PostgresTestDatabase.run("DROP FUNCTION ${g}_list_text(jsonb)")
            // Called: the statement after the drop finds it missing.
            val missing = generateSequence(assertFailsWith<Exception> { pm.run(cypher) } as Throwable) { it.cause }.joinToString("\n") { it.message.orEmpty() }
            assertTrue("${g}_list_text" in missing, missing)
            // Asked again, and found missing: written out, the same text.
            assertEquals(text, pm.run(cypher))
        } finally {
            provider.end()
            SqlCypherFixtures.clear(owner)
        }
    }

    @Test
    fun `a statement in a transaction on a store without the function writes the text out, and the transaction goes on`() {
        val g = graph()
        val owner = PostgresTestDatabase.graphManager(g)
        try {
            owner.run("CREATE (:T {v: ['a', 'b']})")
            PostgresTestDatabase.run("DROP FUNCTION ${g}_list_text(jsonb)")
            DriverManager.getConnection(jitOff(PostgresTestContainer.getJdbcUrl()), PostgresTestContainer.USER, PostgresTestContainer.PASSWORD).use { jdbc ->
                jdbc.autoCommit = false
                val connection = JdbcConnection(jdbc, JdbcResultMapper(), DatabaseType.POSTGRES, g)
                val spec = QuerySpecification.withStatement(CypherStatement(cypher))
                val text = connection.query(spec)
                assertEquals(1, text.size)
                // The probe failed within a savepoint: the transaction is not aborted.
                assertEquals(text, connection.query(spec))
                jdbc.rollback()
            }
        } finally {
            SqlCypherFixtures.clear(owner)
        }
    }
}
