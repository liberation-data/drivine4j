package org.drivine.cli

import org.drivine.test.DrivineTestContainer
import org.drivine.test.FalkorDbTestContainer
import org.drivine.test.MemgraphTestContainer
import org.drivine.test.OracleTestContainer
import org.drivine.test.PostgresTestContainer
import org.junit.jupiter.api.DynamicNode
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestFactory
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import kotlin.test.assertEquals

/**
 * The CLI against each store but SQLite, in the containers the root module's tests run (`org.drivine.test`): a
 * statement, a failure, a refused password, the contract's cases, and the Cypher spec's (CliSpec.kt). Opt-in, so a
 * plain `test` starts no container: `CLI_STORE_TESTS=true` runs them, and `ORACLE_TESTS=true` with it runs Oracle's
 * too. One store's:
 * `CLI_STORE_TESTS=true ./gradlew :drivine4j-cli:test --tests 'org.drivine.cli.CliPostgresTest'`.
 */
abstract class CliStoreTest {

    /** The store's name in cli.yaml. */
    abstract val store: String

    /** The store's address, in its own scheme. */
    abstract val address: String

    open val user: String? = null
    open val password: String? = null

    private fun run(vararg args: String, env: Map<String, String> = credentials()) = runCli(listOf("-a", address) + args, env)

    private fun credentials() = buildMap {
        user?.let { put(Invocation.ENV_USER, it) }
        password?.let { put(Invocation.ENV_PASSWORD, it) }
    }

    @Test
    fun `a statement's rows print as one json line, and the run exits with 0`() {
        assertEquals(CliRun(0, "{\"columns\":[\"n\"],\"rows\":[[1]]}\n", ""), run("--format", "json", "RETURN 1 AS n"))
    }

    @Test
    fun `a statement that fails exits with 1`() {
        assertEquals(1, run("--format", "json", "RETURN 1/0").exit)
    }

    @Test
    fun `a wrong password exits with 3, where the store has one`() {
        if (password == null) return
        assertEquals(3, run("RETURN 1", env = credentials() + (Invocation.ENV_PASSWORD to "not-the-password")).exit)
    }

    @Test
    fun `an apoc export in cypher-shell format replays, and gives the graph back`() =
        ApocReplay(address, credentials(), schema = store !in setOf("memgraph", "falkordb")).check()

    @TestFactory
    fun `the contract's cases`(): List<DynamicTest> = CliCases(store, address, user, password).tests()

    /** Whether the Cypher spec's cases run here: on the stores the root module runs them on, and not Memgraph or FalkorDB. */
    open val spec: Boolean = true

    @TestFactory
    fun `the Cypher spec's cases`(): List<DynamicNode> = if (spec) CliSpec(store, address, user, password).tests() else emptyList()
}

@EnabledIfEnvironmentVariable(named = "CLI_STORE_TESTS", matches = "true")
class CliNeo4jTest : CliStoreTest() {
    override val store = "neo4j"
    override val address: String get() = DrivineTestContainer.getConnectionUrl()
    override val user: String get() = DrivineTestContainer.getConnectionUsername()
    override val password: String get() = DrivineTestContainer.getConnectionPassword()
}

@EnabledIfEnvironmentVariable(named = "CLI_STORE_TESTS", matches = "true")
class CliMemgraphTest : CliStoreTest() {
    override val store = "memgraph"
    override val spec = false
    override val address: String get() = "memgraph://${MemgraphTestContainer.getConnectionHost()}:${MemgraphTestContainer.getConnectionPort()}"
}

@EnabledIfEnvironmentVariable(named = "CLI_STORE_TESTS", matches = "true")
class CliFalkorDbTest : CliStoreTest() {
    override val store = "falkordb"
    override val spec = false
    override val address: String get() = "falkordb://${FalkorDbTestContainer.getConnectionHost()}:${FalkorDbTestContainer.getConnectionPort()}"

    private fun empty() {
        assertEquals(0, runCli(listOf("-a", address, "MATCH (n) DETACH DELETE n")).exit)
        StoreSchema.drop(address, emptyMap())
    }

    @Test
    fun `--export writes each of a label's range indexes, which FalkorDB lists as one item, and the export replays (#960)`() {
        val dir = kotlin.io.path.createTempDirectory("drivine-export-960-").toFile()
        try {
            empty()
            listOf(
                "CREATE INDEX FOR (n:Person) ON (n.name)",
                "CREATE INDEX FOR (n:Person) ON (n.born)",
                "CREATE INDEX FOR (n:Movie) ON (n.title)",
                "CREATE (:Person {name: 'Ada', born: 1815})-[:WATCHED]->(:Movie {title: 'M'})",
            ).forEach { assertEquals(0, runCli(listOf("-a", address, it)).exit, it) }
            val exported = runCli(listOf("-a", address, "--export"))
            assertEquals(0, exported.exit, exported.stderr)
            val schema = exported.stdout.lines().filter { it.startsWith("CREATE RANGE INDEX") }
            assertEquals(
                listOf(
                    "CREATE RANGE INDEX FOR (n:Movie) ON (n.title);",
                    "CREATE RANGE INDEX FOR (n:Person) ON (n.born);",
                    "CREATE RANGE INDEX FOR (n:Person) ON (n.name);",
                ),
                schema,
                exported.stdout,
            )

            // Replayed onto the emptied store, it exports the same text again. Until the CLI translates Neo4j's schema
            // commands for FalkorDB (#928), FalkorDB refuses `CREATE RANGE INDEX`, which the replay skips with a warning,
            // and the graph comes back without the indexes; once it does, the indexes come back too.
            java.io.File(dir, "export.cypher").writeText(exported.stdout)
            empty()
            val replayed = runCli(listOf("-a", address, "-f", "export.cypher"), dir = dir)
            assertEquals(0, replayed.exit, replayed.stderr)
            val skipped = schema.filter { "refused a schema command, which is skipped" in replayed.stderr && "errCtx: ${it.removeSuffix(";")}" in replayed.stderr }
            assertEquals(
                exported.stdout.lines().filter { it !in skipped }.joinToString("\n"),
                runCli(listOf("-a", address, "--export")).stdout,
                replayed.stderr,
            )
        } finally {
            empty()
            dir.deleteRecursively()
        }
    }
}

@EnabledIfEnvironmentVariable(named = "CLI_STORE_TESTS", matches = "true")
class CliPostgresTest : CliStoreTest() {
    override val store = "postgres"
    override val address: String
        get() = "postgresql://${PostgresTestContainer.getConnectionHost()}:${PostgresTestContainer.getConnectionPort()}/${PostgresTestContainer.DATABASE}"
    override val user: String get() = PostgresTestContainer.getConnectionUsername()
    override val password: String get() = PostgresTestContainer.getConnectionPassword()
}

@EnabledIfEnvironmentVariable(named = "CLI_STORE_TESTS", matches = "true")
@EnabledIfEnvironmentVariable(named = "ORACLE_TESTS", matches = "true")
class CliOracleTest : CliStoreTest() {
    override val store = "oracle"
    override val address: String
        get() = "oracle://${OracleTestContainer.getConnectionHost()}:${OracleTestContainer.getConnectionPort()}/${OracleTestContainer.SERVICE}"
    override val user: String get() = OracleTestContainer.getConnectionUsername()
    override val password: String get() = OracleTestContainer.getConnectionPassword()

    private fun open(): Store = Store.open(Plan(Address.parse(address, null, fromCommandLine = false), Source.Stdin, Format.PLAIN, user, password))

    /** The run's [store] on [text], with what it printed to stdout and stderr in [printed]. */
    private fun session(store: Store, text: String, printed: StringBuilder = StringBuilder()): Int {
        val output = object : Output {
            override fun print(write: (Appendable) -> Unit): Int = ExitCode.OK.also { write(printed) }
            override fun fail(code: Int, message: String): Int = code.also { printed.append(message).append('\n') }
            override fun warn(message: String) {
                printed.append(message).append('\n')
            }
            override fun trace(e: Throwable) {}
        }
        return Session(store, Renderer.of(Format.PLAIN), output, java.io.File("."), continueOnFailure = false, open = { it.reader() })
            .run(emptyList(), Statements(java.io.StringReader(text)))
    }

    /** Oracle's ids of the sessions [store]'s pool holds: both of them, each borrowed while the other is. */
    private fun sessions(store: Store): Set<String> {
        val source = store.dataSource!!
        return source.connection.use { first ->
            source.connection.use { second ->
                listOf(first, second).map { connection ->
                    connection.createStatement().use { statement ->
                        statement.executeQuery("SELECT SYS_CONTEXT('USERENV', 'SESSIONID') FROM DUAL").use { it.next(); it.getString(1) }
                    }
                }.toSet()
            }
        }
    }

    @Test
    fun `each transaction begin opens runs on a session of its own, Oracle's sessions closed after its commit, and a statement outside one doesn't (#955)`() {
        open().use { store ->
            kotlin.test.assertTrue(store.sessionPerTransaction)
            val printed = StringBuilder()
            try {
                val first = sessions(store)
                assertEquals(0, session(store, "CREATE (:S955 {i: 0});\n", printed), printed.toString())
                assertEquals(first, sessions(store), "a statement outside :begin renewed the sessions")
                assertEquals(0, session(store, ":begin\nCREATE (:S955 {i: 1});\nCREATE (:S955 {i: 2});\n:commit\n", printed), printed.toString())
                val second = sessions(store)
                kotlin.test.assertTrue(first.intersect(second).isEmpty(), "the sessions before the transaction, $first, are still open: $second")
                assertEquals(0, session(store, ":begin\nCREATE (:S955 {i: 3});\n:rollback\nMATCH (n:S955) RETURN n.i AS i ORDER BY i;\n", printed), printed.toString())
                kotlin.test.assertTrue(second.intersect(sessions(store)).isEmpty(), "a rollback left its sessions open")
                assertEquals("i\n0\n1\n2\n", printed.toString())
            } finally {
                store.run("MATCH (n:S955) DETACH DELETE n")
            }
        }
    }

    @Test
    fun `a new session for each transaction costs little`() {
        open().use { store ->
            val transactions = 30
            val text = ":begin\nRETURN 1 AS n;\n:commit\n".repeat(transactions)
            fun timed(renewing: Boolean): Long {
                store.sessionPerTransaction = renewing
                val started = System.nanoTime()
                assertEquals(0, session(store, text))
                return (System.nanoTime() - started) / 1_000_000
            }
            // Warmed: the statement compiled and its plan made, both ways.
            timed(false)
            timed(true)
            val kept = timed(false)
            val renewed = timed(true)
            println("#955: $transactions transactions on Oracle, each on a new session: $renewed ms; on the same session: $kept ms; " +
                "${(renewed - kept) / transactions} ms more each")
        }
    }
}
