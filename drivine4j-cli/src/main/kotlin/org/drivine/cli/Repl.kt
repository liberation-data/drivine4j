package org.drivine.cli

import org.jline.reader.EndOfFileException
import org.jline.reader.impl.history.DefaultHistory
import org.jline.reader.LineReader
import org.jline.reader.LineReaderBuilder
import org.jline.reader.UserInterruptException
import org.jline.terminal.Terminal
import java.io.File
import java.io.IOError
import java.io.IOException
import java.io.InterruptedIOException
import java.io.Reader
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import java.time.Instant

/**
 * The REPL, as the contract's "The REPL" says: the run's statements and commands typed at a terminal, line by line, a
 * statement running once its `;` ends it, through the same [Session] that runs a file. A failure prints its message and
 * the REPL goes on, as `--continue` does. It leaves at `:exit`, `:quit` or Ctrl-D, with exit code 0 whatever failed, but
 * 3 where the store can no longer be reached.
 */
internal class Repl(
    private val terminal: Terminal,
    /** Where the statements and commands typed are kept: see [History]. */
    private val history: History,
    /** The profile's name, else the store's type: the prompt's NAME. */
    private val name: String,
    /** What the REPL says to the user, on stderr: the banner, Ctrl-C's line, `Bye!`. */
    private val say: (String) -> Unit,
) {
    /** Runs [session]'s inputs as typed: the exit code. */
    fun run(session: Session): Int {
        val kept = WholeStatements()
        val reader = LineReaderBuilder.builder()
            .terminal(terminal)
            .appName("drivine")
            // The REPL adds a whole statement, as cypher-shell does, not each line of one: see Statements.
            .history(kept)
            // A `!` in Cypher is no history expansion.
            .option(LineReader.Option.DISABLE_EVENT_EXPANSION, true)
            .apply { configure(this) }
            .build()
        lateinit var statements: Statements
        // The terminal's INT handler, the one that ends a running statement with 130: read by setting it back at once.
        val interrupt = terminal.handle(Terminal.Signal.INT, Terminal.SignalHandler.SIG_IGN)
        terminal.handle(Terminal.Signal.INT, interrupt)
        val lines = TerminalLines(
            reader, prompt = { prompt(session) }, pending = { statements.pending },
            restoreInterrupt = { terminal.handle(Terminal.Signal.INT, interrupt) },
        )
        statements = Statements(lines)
        val inputs = Inputs(statements, say) { input -> keep(kept, input) }
        val code = try {
            session.run(emptyList(), inputs)
        } finally {
            try {
                kept.save()
            } catch (e: Exception) {
                // A history that can't be written loses the session's history, not its work.
            }
        }
        say("\nBye!")
        return if (code == ExitCode.UNREACHABLE) code else ExitCode.OK
    }

    /** The prompt: `drivine@NAME> `, or `drivine@NAME# ` inside a transaction. */
    private fun prompt(session: Session) = "drivine@$name${if (session.inTransaction) "# " else "> "}"

    /**
     * [builder]'s history as [history] says: its file made first, readable by its owner alone. A file that can't be made
     * or secured, as one in a folder the user can't write, or read as UTF-8 lines of `MILLIS:TEXT`, keeps the history for
     * the session alone, and says so, its text left as it was.
     */
    private fun configure(builder: LineReaderBuilder) {
        when (val history = history) {
            is History.File -> {
                val file = File(history.path)
                try {
                    secure(file)
                    // JLine reads it as UTF-8 at the first prompt, and throws out of it where it can't: so it's read here.
                    // A line that isn't MILLIS:TEXT, as in a file that's no history, makes JLine drop the whole file and
                    // write the session's over it.
                    Files.newBufferedReader(file.toPath()).use { reader ->
                        while (true) {
                            val line = reader.readLine() ?: break
                            if (line.substringBefore(':', "").toLongOrNull() == null) throw IOException("a line of it isn't MILLIS:TEXT")
                        }
                    }
                    builder.variable(LineReader.HISTORY_FILE, file.toPath())
                } catch (e: IOException) {
                    say("drivine: can't keep the history in ${history.path}, so it's kept for this session alone: ${e.message ?: e.javaClass.name}")
                }
            }
            History.InMemory -> Unit
            History.Disabled -> builder.variable(LineReader.HISTORY_SIZE, 0).variable(LineReader.HISTORY_FILE_SIZE, 0)
        }
    }

    /** Adds [input] to [history], as cypher-shell keeps it: a statement with its `;`, a command as its line. */
    private fun keep(history: WholeStatements, input: Input) {
        if (this.history == History.Disabled) return
        val text = when (input) {
            is Input.Statement -> input.cypher + ";"
            is Input.Command -> input.line.trim()
        }
        history.keep(text)
    }

    companion object {
        /** Where the history is kept with no `--history`: `~/.drivine/history`, or the session alone with no home. */
        fun defaultHistory(home: File?): History = home?.let { History.File(File(it, ".drivine/history").path) } ?: History.InMemory

        /**
         * The banner's lines, as the contract's "The REPL" words them: the store, its address with no user or password,
         * and the user, where there is one.
         */
        fun banner(store: StoreType, address: Address, user: String?): String {
            val at = when (store) {
                StoreType.SQLITE -> "sqlite:${address.database}"
                else -> {
                    val scheme = address.protocol ?: when (store) {
                        StoreType.POSTGRES -> "postgresql"
                        StoreType.ORACLE -> "oracle"
                        StoreType.FALKORDB -> "falkordb"
                        StoreType.MEMGRAPH -> "memgraph"
                        else -> "neo4j"
                    }
                    "$scheme://${address.host}${address.port?.let { ":$it" }.orEmpty()}${address.database?.let { "/$it" }.orEmpty()}"
                }
            }
            val who = user?.ifEmpty { null }?.let { " as user $it" }.orEmpty()
            return "Connected to ${displayName(store)} at $at$who.\n" +
                "Type :help for a list of available commands or :exit to leave.\n" +
                "Note that Cypher statements must end with a semicolon."
        }

        /** The store's name, as the banner names it. */
        fun displayName(store: StoreType) = when (store) {
            StoreType.NEO4J -> "Neo4j"
            StoreType.MEMGRAPH -> "Memgraph"
            StoreType.FALKORDB -> "FalkorDB"
            StoreType.POSTGRES -> "Postgres"
            StoreType.ORACLE -> "Oracle"
            StoreType.SQLITE -> "SQLite"
        }

        /** Ctrl-C's line, as the contract words it. */
        const val INTERRUPTED = "Interrupted (Note that Cypher statements must end with a semicolon. Type :exit to leave.)"

        /**
         * Makes [file] and its folder where they aren't there, readable by their owner alone where the file system has
         * POSIX permissions: a statement in the history may hold what others shouldn't read.
         */
        internal fun secure(file: File) {
            val folder = file.absoluteFile.parentFile
            if (folder != null && !folder.exists()) {
                folder.mkdirs()
                posix(folder, "rwx------")
            }
            if (!file.exists()) file.createNewFile()
            // A folder, as `--history .` names, is no history file: made the owner's alone, it couldn't be entered.
            if (!file.isFile) throw IOException("it's not a file")
            posix(file, "rw-------")
        }

        private fun posix(file: File, permissions: String) {
            try {
                Files.setPosixFilePermissions(file.toPath(), PosixFilePermissions.fromString(permissions))
            } catch (e: UnsupportedOperationException) {
                // Windows: the user's profile folder is the user's own.
            }
        }
    }
}

/**
 * The REPL's history: the statements and commands it [keep]s, whole, as cypher-shell keeps them, and not each line the
 * line reader reads, which it would add itself.
 */
internal class WholeStatements : DefaultHistory() {
    private var keeping = false

    /** Adds [text], entered now. */
    fun keep(text: String) {
        keeping = true
        try {
            add(Instant.now(), text)
        } finally {
            keeping = false
        }
    }

    override fun add(time: Instant, line: String) {
        if (keeping) super.add(time, line)
    }
}

/** Thrown out of [TerminalLines.read] where Ctrl-C drops the statement being typed. */
internal class Dropped : RuntimeException(null, null, false, false)

/** Thrown out of [TerminalLines.read] where Ctrl-D comes with a statement half typed: it's dropped, and the REPL leaves. */
internal class Leave : RuntimeException(null, null, false, false)

/**
 * The terminal's lines as one text, each with its `\n`, read as [Statements] asks for them: a line is asked for with the
 * prompt, or with `  > ` where a statement is [pending]. Ctrl-C throws [Dropped], and Ctrl-D ends the text, or throws
 * [Leave] where a statement is half typed.
 */
internal class TerminalLines(
    private val reader: LineReader,
    private val prompt: () -> String,
    private val pending: () -> Boolean,
    /** Sets the terminal's INT handler back to the REPL's, which a Ctrl-C that fails JLine's stty leaves as JLine's. */
    private val restoreInterrupt: () -> Unit = {},
) : Reader() {
    private var line = ""
    private var at = 0

    override fun read(buffer: CharArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        while (at >= line.length) {
            val next = readOrInterrupted({ reader.readLine(if (pending()) CONTINUATION else prompt()) }) {
                // A failed stty leaves JLine's INT handler set: the REPL's is set back.
                restoreInterrupt()
                line = ""
                at = 0
                throw Dropped()
            } ?: if (pending()) throw Leave() else return -1
            line = next + "\n"
            at = 0
        }
        val count = minOf(length, line.length - at)
        line.toCharArray(buffer, offset, at, at + count)
        at += count
        return count
    }

    override fun close() = Unit

    companion object {
        /** The prompt of each line of a statement after its first. */
        const val CONTINUATION = "  > "
    }
}

/**
 * [read]'s line, read by JLine: null at the input's end (Ctrl-D), and [interrupted] at Ctrl-C, the thread's interrupt
 * cleared. JLine gives a Ctrl-C as a [UserInterruptException], and at times as the input's end, reading the terminal's
 * wake at it (AbstractPty's 50 ms rule), the thread interrupted by its INT handler, an interrupt that left set would fail
 * terminal.close(); or as an [IOError] of an [InterruptedIOException], where the interrupt comes again as it puts the
 * terminal back with stty, which fails that and leaves its INT handler set.
 */
internal fun readOrInterrupted(read: () -> String, interrupted: () -> Nothing): String? = try {
    read()
} catch (e: UserInterruptException) {
    interrupted()
} catch (e: EndOfFileException) {
    if (Thread.interrupted()) interrupted() else null
} catch (e: IOError) {
    if (e.cause !is InterruptedIOException) throw e
    Thread.interrupted()
    interrupted()
}

/**
 * [statements] as the REPL runs them: Ctrl-C drops the statement being typed, says so, and reads on; Ctrl-D with a
 * statement half typed drops it and ends the inputs. Each input is [kept] as it's given, for the history.
 */
internal class Inputs(
    private val statements: Statements,
    private val say: (String) -> Unit,
    private val kept: (Input) -> Unit,
) : Iterator<Input> {
    private var ended = false

    override fun hasNext(): Boolean {
        while (!ended) {
            try {
                return statements.hasNext().also { if (!it) ended = true }
            } catch (e: Dropped) {
                statements.drop()
                say(Repl.INTERRUPTED)
            } catch (e: Leave) {
                statements.drop()
                ended = true
            }
        }
        return false
    }

    override fun next(): Input {
        if (!hasNext()) throw NoSuchElementException()
        return statements.next().also(kept)
    }
}
