package org.drivine.cli

import org.jline.reader.EndOfFileException
import org.jline.reader.LineReader
import org.jline.terminal.Terminal
import org.jline.terminal.TerminalBuilder
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.io.StringWriter
import java.lang.reflect.Proxy
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import kotlin.io.path.createTempDirectory
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The REPL, as the contract's "The REPL" says, run in process on SQLite in memory, on a terminal of the test's making:
 * its keys are [typed] up front, and what the terminal showed, its prompts among it, is kept apart from stdout and stderr.
 * A case can't drive it, as a runner gives no terminal.
 */
class ReplTest {

    private val home = createTempDirectory("drivine-repl-").toFile()

    @AfterEach
    fun removeHome() {
        home.deleteRecursively()
    }

    private data class Session(val exit: Int, val stdout: String, val stderr: String, val shown: String)

    /** The REPL run with [args], given [keys] typed at its terminal, then the end of its input (Ctrl-D). */
    private fun repl(
        keys: String,
        vararg args: String,
        env: Map<String, String> = mapOf("HOME" to home.path),
        address: String = "sqlite::memory:",
    ): Session {
        val shown = ByteArrayOutputStream()
        // Typed a line, or a Ctrl-C, at a time, as a person types: the terminal reads a Ctrl-C as a signal, which would
        // race the keys after it were they all there at once.
        val typing = PipedOutputStream()
        val keyboard = PipedInputStream(typing, 64 * 1024)
        val typist = Thread {
            typing.use { pipe ->
                Regex("[^\r\u0003]*[\r\u0003]|[^\r\u0003]+$").findAll(keys).forEach { chunk ->
                    Thread.sleep(PAUSE_MILLIS)
                    pipe.write(chunk.value.toByteArray(Charsets.UTF_8))
                    pipe.flush()
                }
                Thread.sleep(PAUSE_MILLIS)
            }
        }.apply { isDaemon = true; start() }
        val terminal: () -> Terminal = {
            TerminalBuilder.builder().system(false).type("xterm").encoding(Charsets.UTF_8)
                .streams(keyboard, shown)
                .build()
        }
        val out = StringWriter()
        val err = StringWriter()
        val exit = Cli(env, out, err, stdinTerminal = true, dir = home, terminal = terminal)
            .run(listOf("-a", address, "--format", "plain") + args)
        typist.join(10_000)
        return Session(exit, out.toString(), err.toString(), shown.toString(Charsets.UTF_8))
    }

    private companion object {
        /** The pause before each line typed: long enough for the REPL to have read the one before. */
        const val PAUSE_MILLIS = 250L
    }

    @Test
    fun `a statement runs once its semicolon ends it, over several lines too, and the REPL leaves at exit with Bye`() {
        val session = repl("RETURN 1 AS n;\rRETURN\r2 AS m;\r:exit\r")
        assertEquals(0, session.exit)
        assertEquals("n\n1\nm\n2\n", session.stdout)
        assertEquals(
            "Connected to SQLite at sqlite::memory:.\nType :help for a list of available commands or :exit to leave.\n" +
                "Note that Cypher statements must end with a semicolon.\n\nBye!\n",
            session.stderr,
        )
        assertTrue("drivine@sqlite> " in session.shown, session.shown)
        assertTrue(TerminalLines.CONTINUATION in session.shown, session.shown)
    }

    @Test
    fun `inside a transaction the prompt is a hash, and a failure prints its message and the REPL goes on, leaving with 0`() {
        val session = repl(":begin\rCREATE (:R);\rRETURN 1/0;\rMATCH (n:R) RETURN count(n) AS c;\r:exit\r")
        // The failure rolled the transaction back and closed it, as --continue does, so the CREATE is gone.
        assertEquals("c\n0\n", session.stdout)
        assertEquals(0, session.exit)
        assertTrue("drivine@sqlite# " in session.shown, session.shown)
        assertTrue("Bye!" in session.stderr, session.stderr)
    }

    @Test
    fun `Ctrl-C drops the statement being typed and says so, and the REPL reads on`() {
        val session = repl("RETURN 1 AS n\r\u0003RETURN 3 AS k;\r:quit\r")
        assertEquals("k\n3\n", session.stdout)
        assertTrue(Repl.INTERRUPTED in session.stderr, session.stderr)
        assertEquals(0, session.exit)
    }

    @Test
    fun `Ctrl-C inside a transaction drops the statement being typed and leaves the transaction open, as nothing failed`() {
        val session = repl(":begin\rCREATE (:R);\rMATCH (n)\r\u0003:commit\rMATCH (n:R) RETURN count(n) AS c;\r:exit\r")
        assertEquals("c\n1\n", session.stdout)
        assertTrue(Repl.INTERRUPTED in session.stderr, session.stderr)
        assertEquals(0, session.exit)
    }

    @Test
    fun `Ctrl-D inside a transaction rolls it back`() {
        val db = File(home, "graph.db").path
        repl(":begin\rCREATE (:R);\r", address = "sqlite:$db")
        val out = StringWriter()
        Cli(mapOf("HOME" to home.path), out, StringWriter(), dir = home)
            .run(listOf("-a", "sqlite:$db", "--format", "plain", "MATCH (n:R) RETURN count(n) AS c"))
        assertEquals("c\n0\n", out.toString())
    }

    @Test
    fun `Ctrl-D leaves, dropping a statement half typed`() {
        val session = repl("RETURN 1 AS n;\rRETURN 2 AS m\r")
        assertEquals("n\n1\n", session.stdout)
        assertTrue(session.stderr.endsWith("\nBye!\n"), session.stderr)
        assertEquals(0, session.exit)
    }

    @Test
    fun `the history is the home's drivine history by default, each statement or command whole, readable by its owner alone`() {
        repl("RETURN\r1 AS n;\r:params\r:exit\r")
        val file = File(home, ".drivine/history")
        val entries = file.readLines().map { it.substringAfter(':') }
        assertEquals(listOf("RETURN\\n1 AS n;", ":params", ":exit"), entries)
        assertTrue(file.readLines().all { it.substringBefore(':').toLongOrNull() != null }, file.readText())
        if (File("/").toPath().fileSystem.supportedFileAttributeViews().contains("posix")) {
            assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(file.toPath())))
            assertEquals("rwx------", PosixFilePermissions.toString(Files.getPosixFilePermissions(file.parentFile.toPath())))
        }
    }

    @Test
    fun `history goes to the file given, and in-memory and disable write none`() {
        val given = File(home, "elsewhere/h.txt")
        repl("RETURN 1;\r:exit\r", "--history", given.path)
        assertEquals(listOf("RETURN 1;", ":exit"), given.readLines().map { it.substringAfter(':') })
        repl("RETURN 1;\r:exit\r", "--history", "in-memory")
        repl("RETURN 1;\r:exit\r", "--history", "disable")
        assertFalse(File(home, ".drivine").exists())
    }

    @Test
    fun `a relative history file is the working directory's, and one made readable by others is made the owner's alone`() {
        val file = File(home, "h.txt").apply { writeText("") }
        if (posix()) Files.setPosixFilePermissions(file.toPath(), PosixFilePermissions.fromString("rw-r--r--"))
        repl("RETURN 1;\r:exit\r", "--history", "h.txt")
        assertEquals(listOf("RETURN 1;", ":exit"), file.readLines().map { it.substringAfter(':') })
        if (posix()) assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(file.toPath())))
    }

    @Test
    fun `a history file that can't be made keeps the history for the session, says so, and the REPL runs`() {
        val locked = File(home, "locked").apply { mkdirs(); setWritable(false) }
        try {
            val session = repl("RETURN 1 AS n;\r:exit\r", "--history", File(locked, "sub/h").path)
            assertEquals(0, session.exit)
            assertEquals("n\n1\n", session.stdout)
            assertTrue("can't keep the history" in session.stderr, session.stderr)
        } finally {
            locked.setWritable(true)
        }
    }

    @Test
    fun `an end of input JLine reads at a Ctrl-C, its INT handler having interrupted the thread, is Ctrl-C's, not Ctrl-D's`() {
        // On a real terminal, JLine at times reads the wake a Ctrl-C gives as the input's end: what this reader does.
        val answers = ArrayDeque<() -> String>(
            listOf({ "RETURN 1" }, { Thread.currentThread().interrupt(); throw EndOfFileException() }, { "RETURN 2;" }),
        )
        val reader = Proxy.newProxyInstance(LineReader::class.java.classLoader, arrayOf(LineReader::class.java)) { _, method, _ ->
            check(method.name == "readLine") { method.name }
            if (answers.isEmpty()) throw EndOfFileException() else answers.removeFirst()()
        } as LineReader
        lateinit var statements: Statements
        statements = Statements(TerminalLines(reader, prompt = { "> " }, pending = { statements.pending }))
        val said = mutableListOf<String>()
        val inputs = Inputs(statements, { said += it }) {}
        assertEquals(listOf<Input>(Input.Statement("RETURN 2")), inputs.asSequence().toList())
        assertEquals(listOf(Repl.INTERRUPTED), said)
        assertFalse(Thread.interrupted())
    }

    private fun posix() = File("/").toPath().fileSystem.supportedFileAttributeViews().contains("posix")

    @Test
    fun `a statement typed earlier is reached with the up arrow`() {
        // Up recalls the last entry, RETURN 7 AS x;, which Enter runs again.
        val session = repl("RETURN 7 AS x;\r\u001bOA\r:exit\r")
        assertEquals("x\n7\nx\n7\n", session.stdout)
    }

    @Test
    fun `the banner names the store, the address with no user or password, and the user`() {
        val address = Address.parse("postgresql://who:secret@db.example:5432/app", null, fromCommandLine = false)
        assertEquals(
            "Connected to Postgres at postgresql://db.example:5432/app as user who.\n" +
                "Type :help for a list of available commands or :exit to leave.\nNote that Cypher statements must end with a semicolon.",
            Repl.banner(StoreType.POSTGRES, address, "who"),
        )
        assertFalse("secret" in Repl.banner(StoreType.POSTGRES, address, "who"))
    }
}
