package org.drivine.cli

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.io.File
import java.io.StringReader
import java.nio.file.Files
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * `:use`, short of a store: a run on `bolt://localhost:1`, which the graph engines reach only at the first statement, so
 * it opens, and which refuses each statement; and a `reopen` that gives `sqlite::memory:`, where a statement runs, or
 * another store on port 1, where the probe fails. The cases of `cli.yaml` drive `:use` on each store.
 */
class SessionUseTest {

    private val dir: File = Files.createTempDirectory("drivine-use-").toFile()
    private val opened = mutableListOf<Store>()
    private val names = mutableListOf<String?>()
    private val stdout = StringBuilder()
    private val stderr = StringBuilder()

    @AfterEach
    fun cleanUp() {
        opened.forEach { if (!it.closed) it.close() }
        dir.deleteRecursively()
    }

    private fun open(address: String): Store =
        Store.open(Plan(Address.parse(address, null, fromCommandLine = false), Source.Stdin, Format.PLAIN, "u", "p")).also { opened += it }

    private val output = object : Output {
        override fun print(write: (Appendable) -> Unit): Int = ExitCode.OK.also { write(stdout) }
        override fun fail(code: Int, message: String): Int = code.also { stderr.append(message).append('\n') }
        override fun warn(message: String) {
            stderr.append(message).append('\n')
        }
        override fun trace(e: Throwable) {}
    }

    private fun session(start: Store, explain: Explain? = null, reopen: (String?) -> Store): Session =
        Session(start, Renderer.of(Format.PLAIN), output, dir, continueOnFailure = false, explain = explain, open = { it.reader() }) { name ->
            names += name
            reopen(name)
        }

    private fun Session.run(text: String): Int = run(emptyList(), Statements(StringReader(text)))

    @Test
    fun `use moves the run to the store opened there, and closes the one it was on`() {
        val start = open("bolt://localhost:1")
        lateinit var moved: Store
        val session = session(start) { open("sqlite::memory:").also { moved = it } }
        assertEquals(0, session.run(":use other\nRETURN 1 AS n;\n"), stderr.toString())
        assertEquals("n\n1\n", stdout.toString())
        assertEquals(listOf<String?>("other"), names)
        assertSame(moved, session.store)
        assertTrue(start.closed)
        assertFalse(moved.closed)
    }

    @Test
    fun `use's name may be in backticks, a doubled one inside being one, with one trailing semicolon left out, and use alone names none`() {
        // A session for each, as a run moved to SQLite names no database to :use from.
        listOf(":use `a``b`;", ":use other;", ":use", ":use `my db`").forEach { use ->
            assertEquals(0, session(open("bolt://localhost:1")) { open("sqlite::memory:") }.run("$use\n"), stderr.toString())
        }
        assertEquals(listOf("a`b", "other", null, "my db"), names)
    }

    @Test
    fun `a database the probe can't reach fails use with 1, closes the store opened there, and the run stays where it was`() {
        val start = open("bolt://localhost:1")
        lateinit var moved: Store
        val session = session(start) { open("bolt://localhost:1").also { moved = it } }
        assertEquals(ExitCode.STATEMENT_FAILED, session.run(":use other\n"))
        assertTrue(stderr.isNotEmpty())
        assertTrue(moved.closed)
        assertSame(start, session.store)
        assertFalse(start.closed)
    }

    @Test
    fun `a store that can't be opened there fails use with 1, not 3, and the run stays where it was`() {
        val start = open("bolt://localhost:1")
        val session = session(start) { throw Unreachable(java.net.ConnectException("Connection refused")) }
        assertEquals(ExitCode.STATEMENT_FAILED, session.run(":use other\n"))
        assertEquals("Connection refused\n", stderr.toString())
        assertSame(start, session.store)
        assertFalse(start.closed)
    }

    @Test
    fun `under --explain use moves too, and the statements after it are explained there`() {
        val start = open("bolt://localhost:1")
        val session = session(start, explain = Explain.SQL) { open("sqlite::memory:") }
        assertEquals(0, session.run(":use other\nRETURN 1 AS n;\n"), stderr.toString())
        assertTrue("-- parameters: {}" in stdout, stdout.toString())
        assertTrue(start.closed)
    }

    @Test
    fun `use inside a transaction fails as a command does, with cypher-shell's line, opens nothing, and the transaction stays open`() {
        val start = open("sqlite::memory:")
        val session = Session(start, Renderer.of(Format.PLAIN), output, dir, continueOnFailure = true, open = { it.reader() }) { name ->
            names += name
            open("sqlite::memory:")
        }
        assertEquals(ExitCode.STATEMENT_FAILED, session.run(":begin\nCREATE (:U);\n:use other\n:commit\nMATCH (n:U) RETURN count(n) AS c;\n"))
        assertEquals(Session.USE_IN_TRANSACTION + "\n", stderr.toString())
        assertEquals("c\n1\n", stdout.toString())
        assertEquals(emptyList(), names)
        assertSame(start, session.store)
    }

    @Test
    fun `a session that can't reopen its store fails use as a command does`() {
        val start = open("bolt://localhost:1")
        val session = Session(start, Renderer.of(Format.PLAIN), output, dir, continueOnFailure = false, open = { it.reader() })
        assertEquals(ExitCode.STATEMENT_FAILED, session.run(":use other\n"))
        assertEquals("drivine: this run can't :use another database\n", stderr.toString())
        assertSame(start, session.store)
        assertFalse(start.closed)
    }

    @Test
    fun `a use in a source file moves the run, as though its text stood there`() {
        File(dir, "use.cypher").writeText(":use other\n")
        val start = open("bolt://localhost:1")
        val session = session(start) { open("sqlite::memory:") }
        assertEquals(0, session.run(":source use.cypher\nRETURN 1 AS n;\n"), stderr.toString())
        assertEquals("n\n1\n", stdout.toString())
        assertTrue(start.closed)
    }

    @Test
    fun `a use that fails reaching the store prints neither the password nor the address's, and exits with 1`() {
        val run = runCli(listOf("-a", "bolt://localhost:1"), mapOf("DRIVINE_USER" to "u", "DRIVINE_PASSWORD" to "s3cret-pw"), stdin = ":use other\n")
        assertEquals(1, run.exit, run.stderr)
        assertFalse("s3cret-pw" in run.stderr + run.stdout, run.stderr)
        val inAddress = runCli(emptyList(), mapOf("DRIVINE_ADDRESS" to "bolt://u:s3cret-pw@localhost:1"), stdin = ":use other\n")
        assertEquals(1, inAddress.exit, inAddress.stderr)
        assertFalse("s3cret-pw" in inAddress.stderr + inAddress.stdout, inAddress.stderr)
    }

    @Test
    fun `Plan on keeps the user, the password, the graph and the store, and drops the address's database for the one named`() {
        val plan = Plan(
            Address.parse("postgresql://localhost:5432/named", null, fromCommandLine = false), Source.Stdin, Format.JSON,
            "alice", "pw", database = "named", graph = "g",
        )
        val other = plan.on("other")
        assertEquals(plan.copy(address = plan.address.copy(database = null), database = "other"), other)
        assertEquals("other", Store.properties(other).databaseName)
        // :use alone goes to the user's database, as connecting with none named does, not to the one the address named.
        assertEquals("alice", Store.properties(plan.on(null)).databaseName)
        assertEquals("g", Store.properties(plan.on(null)).defaultGraphPath)
        assertEquals("FREEPDB2", Store.properties(plan.copy(address = Address.parse("oracle://localhost/FREEPDB1", null, false)).on("FREEPDB2")).databaseName)
    }
}
