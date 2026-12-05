package org.drivine.cli

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.io.File
import java.io.StringReader
import java.nio.file.Files
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotSame
import kotlin.test.assertSame

/**
 * A session for each transaction `:begin` opens, as a run does on Oracle (#955), short of Oracle: a `sqlite::memory:`
 * store told to renew its sessions as Oracle's does. `CliOracleTest` checks that Oracle's sessions are new ones.
 */
class SessionPerTransactionTest {

    private val dir: File = Files.createTempDirectory("drivine-sessions-").toFile()
    private val store = Store.open(Plan(Address.parse("sqlite::memory:", null, fromCommandLine = false), Source.Stdin, Format.PLAIN, null, null))
    private val stdout = StringBuilder()
    private val stderr = StringBuilder()

    @AfterEach
    fun cleanUp() {
        store.close()
        dir.deleteRecursively()
    }

    private val output = object : Output {
        override fun print(write: (Appendable) -> Unit): Int = ExitCode.OK.also { write(stdout) }
        override fun fail(code: Int, message: String): Int = code.also { stderr.append(message).append('\n') }
        override fun warn(message: String) {
            stderr.append(message).append('\n')
        }
        override fun trace(e: Throwable) {}
    }

    private fun run(text: String, continueOnFailure: Boolean = false, assignments: List<Assignment> = emptyList()): Int =
        Session(store, Renderer.of(Format.PLAIN), output, dir, continueOnFailure, open = { it.reader() })
            .run(assignments, Statements(StringReader(text)))

    /** The driver's connection a statement runs on now, behind the pool's handle. */
    private fun session(): java.sql.Connection = store.dataSource!!.connection.use { it.unwrap(java.sql.Connection::class.java) }

    @Test
    fun `only Oracle renews its sessions after each transaction`() {
        assertFalse(store.sessionPerTransaction)
        assertEquals(0, run(":begin\nCREATE (:T);\n:commit\n"), stderr.toString())
        assertEquals(0, store.renewals)
    }

    @Test
    fun `renewing closes the sessions the pool holds, so the next statement runs on a new one`() {
        val before = session()
        assertSame(before, session())
        store.renewSessions()
        assertNotSame(before, session())
        assertClosed(before)
    }

    @Test
    fun `a session in use as the sessions are renewed is closed as it is given back, and never handed out again`() {
        val borrowed = store.dataSource!!.connection
        val inUse = borrowed.unwrap(java.sql.Connection::class.java)
        store.renewSessions()
        // The statement running on it goes on.
        borrowed.createStatement().use { it.executeQuery("SELECT 1").use { rows -> kotlin.test.assertTrue(rows.next()) } }
        borrowed.close()
        assertNotSame(inUse, session())
        assertClosed(inUse)
    }

    /** HikariCP closes an evicted session on a thread of its own, so [session] is closed soon after, not at once. */
    private fun assertClosed(session: java.sql.Connection) {
        val deadline = System.nanoTime() + 5_000_000_000L
        while (!session.isClosed && System.nanoTime() < deadline) Thread.sleep(10)
        assertEquals(true, session.isClosed, "the pool hadn't closed the evicted session $session within 5 s")
    }

    @Test
    fun `the sessions are renewed once at each commit, and not for a statement outside begin, which commits as before`() {
        store.sessionPerTransaction = true
        val text = """
            |CREATE (:T {i: 0});
            |:begin
            |CREATE (:T {i: 1});
            |CREATE (:T {i: 2});
            |:commit
            |CREATE (:T {i: 3});
            |:begin
            |CREATE (:T {i: 4});
            |:commit
            |MATCH (n:T) RETURN n.i AS i ORDER BY i;
            |""".trimMargin()
        assertEquals(0, run(text), stderr.toString())
        assertEquals("i\n0\n1\n2\n3\n4\n", stdout.toString())
        assertEquals(2, store.renewals)
    }

    @Test
    fun `a transaction's statements still commit or roll back together on the sessions it ran on`() {
        store.sessionPerTransaction = true
        assertEquals(0, run(":begin\nCREATE (:T {i: 1});\nCREATE (:T {i: 2});\n:rollback\n:begin\nCREATE (:T {i: 3});\n:commit\n"), stderr.toString())
        assertEquals(2, store.renewals)
        // Under --continue, a statement that fails rolls its transaction back: the statement before it with it.
        assertEquals(ExitCode.STATEMENT_FAILED, run(":begin\nCREATE (:T {i: 4});\nRETURN 1/0;\n:commit\n", continueOnFailure = true))
        assertEquals(3, store.renewals)
        // An input that ends inside one rolls it back, and doesn't fail for it.
        assertEquals(0, run(":begin\nCREATE (:T {i: 5});\n"), stderr.toString())
        assertEquals(4, store.renewals)
        stdout.clear()
        assertEquals(0, run("MATCH (n:T) RETURN n.i AS i ORDER BY i;\n"), stderr.toString())
        assertEquals("i\n3\n", stdout.toString())
    }

    @Test
    fun `the parameters are the run's, and carry on from one transaction's session to the next`() {
        store.sessionPerTransaction = true
        val text = """
            |:param a => 1
            |:begin
            |:param b => ${'$'}a + 1
            |CREATE (:T {i: ${'$'}a});
            |:commit
            |:begin
            |CREATE (:T {i: ${'$'}b + ${'$'}c});
            |:commit
            |MATCH (n:T) RETURN n.i AS i ORDER BY i;
            |""".trimMargin()
        assertEquals(0, run(text, assignments = listOf(Assignment.parse("c => 10")!!)), stderr.toString())
        assertEquals("i\n1\n12\n", stdout.toString())
        assertEquals(2, store.renewals)
    }

    @Test
    fun `a begin and a commit in a source file renew at its commit, as though its text stood there`() {
        store.sessionPerTransaction = true
        File(dir, "tx.cypher").writeText(":begin\nCREATE (:T {i: 1});\n")
        assertEquals(0, run(":source tx.cypher\nCREATE (:T {i: 2});\n:commit\nMATCH (n:T) RETURN count(n) AS c;\n"), stderr.toString())
        assertEquals("c\n2\n", stdout.toString())
        assertEquals(1, store.renewals)
    }
}
