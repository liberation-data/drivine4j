package org.drivine.cypher

import org.drivine.backend.oracle.OracleGraph
import org.drivine.backend.postgres.PostgresGraph
import org.drivine.connection.DatabaseType
import org.drivine.connection.JdbcConnectionProvider
import org.drivine.cypher.sql.FailFunction
import org.drivine.manager.NonTransactionalPersistenceManager
import org.drivine.mapper.SubtypeRegistry
import org.drivine.oracle.OracleTestDatabase
import org.drivine.oracle.OracleTests
import org.drivine.postgres.PostgresTestDatabase
import org.drivine.postgres.PostgresTests
import org.drivine.query.CypherStatement
import org.drivine.query.QuerySpecification
import org.drivine.sqlite.SqliteTestDatabase
import org.drivine.test.PostgresTestContainer
import org.drivine.test.SqlCypherFixtures
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * A statement refused only as a row reaches the refusal (drivine-cypher-spec#400, #706) fails with the compiler's own
 * message: on Postgres and Oracle through the graph's `<graph>_fail`, which ensuring makes, and on SQLite through its host
 * function. Over rows that never reach it, the same statement runs and gives its rows: the refusal is the row's, not the
 * plan's. A store without the function (made before it, or by a user who may not make one) fails as before, by casting the
 * message to a number, and runs everything else alike.
 */
abstract class RunTimeRefusalContract {

    /** A manager for the graph [graph], ensured, so its store has the function where the store keeps one. */
    abstract fun manager(graph: String): NonTransactionalPersistenceManager

    /** The graph the tests that find the function run over. */
    abstract val graph: String

    /** Asserts that [error], the text of a failure and its causes, gives the refusal's [message] as the store says it with its function. */
    abstract fun assertOwnMessage(error: String, message: String)

    protected val pm: NonTransactionalPersistenceManager by lazy { manager(graph) }

    /** Whether the store runs #706's `keys(collect(n.vn)[0])` at all: see [RunTimeRefusalSqliteTest]. */
    open val readsAggregateInKeys: Boolean = true

    @BeforeEach
    fun cleared() = SqlCypherFixtures.clear(pm)

    protected fun NonTransactionalPersistenceManager.run(cypher: String): List<Any?> =
        query(QuerySpecification.withStatement(CypherStatement(cypher)))

    /** The text of [e] and each of its causes, one line each. */
    protected fun text(e: Throwable): String = generateSequence(e) { it.cause }.joinToString("\n") { it.message.orEmpty() }

    /** The failure of [cypher] on [pm], as [text]. */
    protected fun NonTransactionalPersistenceManager.refused(cypher: String): String = "$cypher\n" + text(assertFailsWith<Exception> { run(cypher) })

    @Test
    fun `arithmetic of a truth value in a MERGE is refused before anything is written, and over rows that never reach it runs (#400)`() {
        // #400's own: a statement that writes tests first each value whose kind only the row tells, and fails with one message
        // for them all before it writes (drivine-cypher-spec#458, #493), alike with the function and without it.
        pm.run("CREATE (:DivP {i: 3, flag: true})")
        val refused = pm.refused(MERGE_ARITHMETIC.format(3))
        assertTrue(GUARDED in refused, refused)
        assertEquals(emptyList(), pm.run(MERGE_ARITHMETIC.format(4)))
        assertEquals(listOf<Any?>(0L), pm.run("MATCH ()-[r:DB]->() RETURN count(r)"))
    }

    @Test
    fun `keys() of a list read as the statement runs fails with the refusal's message, and over no such row runs (#706)`() {
        assumeTrue(readsAggregateInKeys)
        pm.run("CREATE (:T {vn: 3})")
        assertOwnMessage(pm.refused(KEYS_OF_LIST.format("T")), KEYS)
        assertEquals(listOf<Any?>(null), pm.run(KEYS_OF_LIST.format("TNone")))
    }

    @Test
    fun `a read of a node the statement deleted fails with the refusal's message, and the node stays, and over no such row runs`() {
        pm.run("CREATE (:DN {k: 1, v: 'a'})")
        assertOwnMessage(pm.refused(DELETED_READ.format(1)), DELETED)
        assertEquals(listOf<Any?>(1L), pm.run("MATCH (n:DN) RETURN count(n)"))
        assertEquals(emptyList(), pm.run(DELETED_READ.format(2)))
        assertEquals(listOf<Any?>(1L), pm.run("MATCH (n:DN) RETURN count(n)"))
    }

    companion object {
        /** #400's: `n.flag + 1` of a truth value, in a MERGE over the node whose `i` is the one given. */
        const val MERGE_ARITHMETIC = "MATCH (n:DivP) WHERE n.i = %d MERGE (n)-[r:DB {w: n.flag + 1}]->(n) RETURN r.w"
        /** What a statement that writes says of a value whose kind only the row tells, before it writes anything. */
        const val GUARDED = "A value is of a kind Neo4j fails the statement for, which only the row tells, so the statement writes nothing"

        /** #706's: `keys()` of a list, the label given. */
        const val KEYS_OF_LIST = "MATCH (n:%s) RETURN keys(collect(n.vn)[0])"
        const val KEYS = "keys() takes a map, a node or a relationship, as in Neo4j, not a"

        /** A read of a node the statement deleted, the node's `k` given. */
        const val DELETED_READ = "MATCH (n:DN) WHERE n.k = %d DELETE n RETURN n.v"
        const val DELETED = "A node the statement deleted has no properties or labels to read, as in Neo4j"
    }
}

/**
 * On Postgres and Oracle, which keep the function in the store: a store without it fails as before, with the message cast
 * to a number, and gains it, and the refusal's message, when it is ensured again.
 */
abstract class StoredRunTimeRefusalContract : RunTimeRefusalContract() {

    /** Drops the graph [graph]'s function of failure. */
    abstract fun dropFail(graph: String)

    /** Ensures the graph [graph] again, as [pm] speaks to it. */
    abstract fun ensure(graph: String, pm: NonTransactionalPersistenceManager)

    /** Asserts that [error] is the store's failure to read the refusal's [message] as a number: the function's fallback. */
    abstract fun assertCastMessage(error: String, message: String)

    @Test
    fun `a store without the function fails each refusal as before, runs what never reaches one, and gains it when ensured`() {
        // A graph of its own, ensured and then without the function before any statement asks: what a session found is
        // remembered for the JVM, as a store an earlier version made, or whose user may not make a function, is.
        val bare = "${graph}_nf"
        val nf = manager(bare)
        dropFail(bare)
        try {
            nf.run("CREATE (:DivP {i: 3, flag: true}), (:T {vn: 3}), (:DN {k: 1, v: 'a'})")
            nf.refused(RunTimeRefusalContract.MERGE_ARITHMETIC.format(3)).let { assertTrue(GUARDED in it, it) }
            assertCastMessage(nf.refused(RunTimeRefusalContract.KEYS_OF_LIST.format("T")), KEYS)
            assertCastMessage(nf.refused(RunTimeRefusalContract.DELETED_READ.format(1)), DELETED)
            // Rows that never reach a refusal, and statements with none, run alike.
            assertEquals(emptyList(), nf.run(RunTimeRefusalContract.MERGE_ARITHMETIC.format(4)))
            assertEquals(listOf<Any?>(null), nf.run(RunTimeRefusalContract.KEYS_OF_LIST.format("TNone")))
            assertEquals(emptyList(), nf.run(RunTimeRefusalContract.DELETED_READ.format(2)))
            assertEquals(listOf<Any?>(listOf(3L, true)), nf.run("MATCH (n:DivP) MERGE (n)-[r:DB {w: n.i}]->(n) RETURN [r.w, n.flag]"))
            assertEquals(listOf<Any?>(3L), nf.run("MATCH (n:DN) RETURN count(n) + 2"))
            // Ensured again, the store has the function, and the refusal gives its own message.
            ensure(bare, nf)
            assertOwnMessage(nf.refused(RunTimeRefusalContract.KEYS_OF_LIST.format("T")), KEYS)
            assertOwnMessage(nf.refused(RunTimeRefusalContract.DELETED_READ.format(1)), DELETED)
        } finally {
            ensure(bare, nf)
            SqlCypherFixtures.clear(nf)
        }
    }
}

@PostgresTests
class RunTimeRefusalPostgresTest : StoredRunTimeRefusalContract() {

    override val graph = "rtr_pg"

    override fun manager(graph: String) = PostgresTestDatabase.graphManager(graph)

    override fun dropFail(graph: String) = PostgresTestDatabase.run("DROP FUNCTION IF EXISTS ${FailFunction.name(graph)}(text)")

    override fun ensure(graph: String, pm: NonTransactionalPersistenceManager) = PostgresGraph(graph).ensure(pm)

    override fun assertOwnMessage(error: String, message: String) {
        // The store's text, with the fail channel's code before the message (drivine-cypher-spec#1019).
        assertTrue(Regex("ERROR: [0-9A-Z>_;.a-zA-Z]+\\|" + Regex.escape(message)).containsMatchIn(error), error)
        assertFalse("invalid input syntax" in error, error)
    }

    override fun assertCastMessage(error: String, message: String) {
        // The cast's quoted text, the fail channel's code before the message (drivine-cypher-spec#1019).
        assertTrue(Regex("invalid input syntax for type integer: \"[0-9A-Z>_;.a-zA-Z]+\\|" + Regex.escape(message)).containsMatchIn(error), error)
    }

    @Test
    fun `a function dropped after a session found it fails the next statement that calls it, and the one after casts`() {
        // Found once, it is remembered: the statement that finds it gone says so, and has the next asked again.
        val gone = "${graph}_gone"
        val pm = manager(gone)
        try {
            pm.run("CREATE (:T {vn: 3})")
            assertOwnMessage(pm.refused(KEYS_OF_LIST.format("T")), KEYS)
            dropFail(gone)
            val missing = pm.refused(KEYS_OF_LIST.format("T"))
            assertTrue("function ${FailFunction.name(gone)}(text) does not exist" in missing, missing)
            assertCastMessage(pm.refused(KEYS_OF_LIST.format("T")), KEYS)
            assertEquals(listOf<Any?>(null), pm.run(KEYS_OF_LIST.format("TNone")))
        } finally {
            ensure(gone, pm)
            SqlCypherFixtures.clear(pm)
        }
    }

    @Test
    fun `a function whose EXECUTE is revoked after a session found it fails the next statement that calls it, and the one after casts`() {
        // Found once, it is remembered: Postgres checks EXECUTE as a statement starts, so the statement that finds it
        // revoked fails, and has the next asked again, which runs over rows that never reach the refusal.
        val g = "${graph}_rv"
        val role = "${g}_r${UUID.randomUUID().toString().take(8)}"
        val owner = manager(g)
        PostgresTestDatabase.run(
            "CREATE ROLE $role LOGIN PASSWORD 'reader'",
            "GRANT SELECT ON ${g}_node, ${g}_edge, ${g}_schema TO $role",
        )
        val provider = JdbcConnectionProvider.pooled(
            "revoked", DatabaseType.POSTGRES, PostgresTestContainer.getJdbcUrl(), role, "reader", graphName = g,
        )
        try {
            owner.run("CREATE (:T {vn: 3})")
            val reader = NonTransactionalPersistenceManager(provider, provider.name, provider.type, SubtypeRegistry())
            assertOwnMessage(reader.refused(KEYS_OF_LIST.format("T")), KEYS)
            PostgresTestDatabase.run("REVOKE EXECUTE ON FUNCTION ${FailFunction.name(g)}(text) FROM PUBLIC")
            val denied = reader.refused(KEYS_OF_LIST.format("TNone"))
            assertTrue("permission denied for function ${FailFunction.name(g)}" in denied, denied)
            assertEquals(listOf<Any?>(null), reader.run(KEYS_OF_LIST.format("TNone")))
            assertCastMessage(reader.refused(KEYS_OF_LIST.format("T")), KEYS)
        } finally {
            provider.end()
            PostgresTestDatabase.run(
                "GRANT EXECUTE ON FUNCTION ${FailFunction.name(g)}(text) TO PUBLIC",
                "DROP OWNED BY $role",
                "DROP ROLE $role",
            )
            SqlCypherFixtures.clear(owner)
        }
    }

    @Test
    fun `a session that may not execute the function is compiled to cast, and runs what never reaches a refusal`() {
        // The function is there, its EXECUTE revoked from PUBLIC: called, it would fail every statement as it starts, over
        // rows that never reach the refusal too. The owner, who may, still has the refusal's own message.
        val g = "${graph}_nx"
        val role = "${g}_r${UUID.randomUUID().toString().take(8)}"
        val owner = manager(g)
        PostgresTestDatabase.run(
            "CREATE ROLE $role LOGIN PASSWORD 'reader'",
            "GRANT SELECT ON ${g}_node, ${g}_edge, ${g}_schema TO $role",
            "REVOKE EXECUTE ON FUNCTION ${FailFunction.name(g)}(text) FROM PUBLIC",
        )
        val provider = JdbcConnectionProvider.pooled(
            "noexec", DatabaseType.POSTGRES, PostgresTestContainer.getJdbcUrl(), role, "reader", graphName = g,
        )
        try {
            owner.run("CREATE (:T {vn: 3})")
            val reader = NonTransactionalPersistenceManager(provider, provider.name, provider.type, SubtypeRegistry())
            assertEquals(listOf<Any?>(null), reader.run(KEYS_OF_LIST.format("TNone")))
            assertCastMessage(reader.refused(KEYS_OF_LIST.format("T")), KEYS)
            assertOwnMessage(owner.refused(KEYS_OF_LIST.format("T")), KEYS)
        } finally {
            provider.end()
            PostgresTestDatabase.run(
                "GRANT EXECUTE ON FUNCTION ${FailFunction.name(g)}(text) TO PUBLIC",
                "DROP OWNED BY $role",
                "DROP ROLE $role",
            )
            SqlCypherFixtures.clear(owner)
        }
    }
}

@OracleTests
class RunTimeRefusalOracleTest : StoredRunTimeRefusalContract() {

    override val graph = "rtr_ora"

    override fun manager(graph: String) = OracleTestDatabase.graphManager(graph)

    override fun dropFail(graph: String) = OracleTestDatabase.drop("FUNCTION ${FailFunction.name(graph)}")

    override fun ensure(graph: String, pm: NonTransactionalPersistenceManager) = OracleGraph(graph).ensure(pm)

    override fun assertOwnMessage(error: String, message: String) {
        // The store's text, with the fail channel's code before the message (drivine-cypher-spec#1019).
        assertTrue(Regex("ORA-20419: [0-9A-Z>_;.a-zA-Z]+\\|" + Regex.escape(message)).containsMatchIn(error), error)
        assertFalse("ORA-01722" in error, error)
    }

    override fun assertCastMessage(error: String, message: String) {
        assertTrue("ORA-01722" in error, error)
        assertFalse("ORA-20419" in error, error)
    }
}

/**
 * SQLite raises a refusal through its host function, the message alone, with no function in the store. #706's `keys(collect(n.vn)[0])` doesn't run on SQLite at all yet: an aggregate
 * inside the expression's subquery is drivine-cypher-spec#686.
 */
class RunTimeRefusalSqliteTest : RunTimeRefusalContract() {

    override val graph = "rtr_sl"

    override val readsAggregateInKeys = false

    override fun manager(graph: String) = SqliteTestDatabase.graphManager(graph)

    override fun assertOwnMessage(error: String, message: String) {
        assertTrue(message in error, error)
    }
}
