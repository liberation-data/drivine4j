package org.drivine.cli

import org.jline.reader.LineReader
import org.jline.reader.LineReaderBuilder
import org.jline.reader.impl.LineReaderImpl
import org.jline.terminal.Terminal
import org.jline.terminal.TerminalBuilder
import org.jline.terminal.spi.SystemStream
import org.jline.terminal.spi.TerminalProvider

import java.io.BufferedReader
import java.io.File
import java.io.FileDescriptor
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.io.PushbackReader
import java.io.Reader
import java.io.StringReader
import java.io.Writer
import java.util.Properties
import kotlin.system.exitProcess

/**
 * The `drivine` command: Cypher statements against one store, each result printed as it comes, and an exit code that says
 * how it went.
 *
 * The CLI is thin: it reads the arguments, makes connection properties of the address, runs the statement through
 * Drivine as an application would ([Store]), and prints what it gives. Its contract, flags, output and exit codes, is
 * drivine-cypher-spec's `cli/README.md`, which every build of the CLI meets.
 */
fun main(args: Array<String>) {
    // The CLI logs nothing until --log is here, so SLF4J, finding no logger, isn't to say so on stderr.
    System.setProperty("slf4j.internal.verbosity", "ERROR")
    // Netty's pooled allocator, where nothing else chose one, for the Neo4j driver on Neo4j and Memgraph. The driver
    // turns Netty's use of Unsafe off in a native image (-Dio.netty.noUnsafe=true), and Netty 4.2's default, adaptive
    // allocator then fails each buffer with a NullPointerException in PlatformDependent0.safeConstructPutInt, so the Bolt
    // handshake is never written. The pooled one needs no Unsafe. Set before anything reaches Netty.
    if (System.getProperty("io.netty.allocator.type") == null) System.setProperty("io.netty.allocator.type", "pooled")
    val out = OutputStreamWriter(FileOutputStream(FileDescriptor.out), Charsets.UTF_8)
    val err = OutputStreamWriter(FileOutputStream(FileDescriptor.err), Charsets.UTF_8)
    // Cli.run flushes both streams.
    val terminal = terminal()
    exitProcess(
        Cli(
            System.getenv(), out, err, stdin = { InputStreamReader(System.`in`, Charsets.UTF_8) },
            stdinTerminal = terminal || (replWanted(args.toList()) && stdinTerminal()), stdoutTerminal = terminal,
            // The console's prompt is written to stdout, so where stdin alone is a terminal, as for the REPL with stdout
            // piped, it's asked on JLine's terminal, whose prompt is on stderr.
            askPassword = { user -> if (terminal) askPassword(user) else askPasswordOnStderr(user) },
        ).run(args.toList()),
    )
}

/** Whether [args] start the REPL where stdin is a terminal: no statement, `-c`, `-f` or `--non-interactive`. */
private fun replWanted(args: List<String>): Boolean = try {
    (Args.parse(args) as? Parsed.Run)?.invocation?.let { it.inputs.isEmpty() && it.files.isEmpty() && !it.nonInteractive } ?: false
} catch (e: BadInvocation) {
    false
}

/**
 * Whether stdin alone is a terminal, as where stdout is piped or a file: the REPL's still, as the contract's "The REPL"
 * says, its prompts on stderr. Asked of JLine's exec provider, which runs `test -t 0`, so only where the REPL would run.
 */
private fun stdinTerminal(): Boolean = try {
    TerminalProvider.load("exec").isSystemStream(SystemStream.Input)
} catch (e: Exception) {
    false
}

/**
 * Asks the terminal for the password of [user], with no echo, as cypher-shell and psql do: on the console, not stdout,
 * which a script may read. Null where there's no console, or the terminal's input ends (Ctrl-D).
 */
private fun askPassword(user: String?): String? {
    val console = System.console() ?: return null
    return console.readPassword(if (user.isNullOrEmpty()) "Password: " else "Password for %s: ", user)?.let(::String)
}

/**
 * Asks for the password of [user] as [askPassword] does, on JLine's terminal, where stdin alone is a terminal: its prompt
 * on stderr, as stdout may be a file. Null where the terminal's input ends (Ctrl-D); Ctrl-C ends the CLI with 130, as it
 * does at the console's prompt.
 */
private fun askPasswordOnStderr(user: String?): String? = try {
    TerminalBuilder.builder().system(true).build().use { terminal ->
        val prompt = if (user.isNullOrEmpty()) "Password: " else "Password for $user: "
        readPassword(LineReaderBuilder.builder().terminal(terminal).build(), prompt) { exitProcess(ExitCode.INTERRUPTED) }
    }
} catch (e: IOException) {
    null
}

/**
 * [reader]'s line at [prompt], echoing nothing: null at the input's end (Ctrl-D), and [interrupted] at Ctrl-C, read as
 * the REPL's [TerminalLines] reads it ([readOrInterrupted]).
 */
internal fun readPassword(reader: LineReader, prompt: String, interrupted: () -> Nothing): String? =
    // A mask of NULL_MASK echoes nothing.
    readOrInterrupted({ reader.readLine(prompt, LineReaderImpl.NULL_MASK) }, interrupted)

/**
 * Whether stdin and stdout are terminals: where with no input given the REPL would run, and where `auto` prints `table`.
 * Java can't ask of one stream alone, so a run typed at a terminal with its stdout piped is taken as not one, and prints
 * `plain`, as `auto` is to where stdout isn't a terminal; whether the REPL runs is asked of stdin alone ([stdinTerminal]). On JDK 21, which the CLI compiles against,
 * the console is there only where stdin and stdout both are terminals. From JDK 22, as the native image's GraalVM 25 is,
 * it's there where they aren't too, and `Console.isTerminal` says: called by reflection, as JDK 21 has no such method,
 * which the native image's metadata registers (`java.io.Console`). A pipe or a file on stdin is never a terminal here.
 */
private fun terminal(): Boolean = System.console()?.let { console ->
    try {
        java.io.Console::class.java.getMethod("isTerminal").invoke(console) as Boolean
    } catch (e: NoSuchMethodException) {
        // JDK 21: the console is there only where both are terminals.
        true
    }
} ?: false

/**
 * One run of the CLI, given its environment, its streams and its working directory rather than the process's, so a test
 * runs it in process as the binary runs. Its output streams are UTF-8, and each line ends in `\n`. [stdin] is opened only
 * where the statements are stdin's, and [stdinTerminal] says whether it's a terminal, where the REPL would run.
 */
class Cli(
    private val env: Map<String, String>,
    private val out: Writer,
    private val err: Writer,
    private val stdin: () -> Reader = { StringReader("") },
    private val stdinTerminal: Boolean = false,
    /** Whether stdout is a terminal, where `auto` prints `table`. */
    private val stdoutTerminal: Boolean = false,
    private val dir: File = File("."),
    /**
     * Asks for the password of a user, where stdin is a terminal and nothing gives one: see [password]. Null where the
     * answer can't be had. In process, as in the tests, nothing is asked.
     */
    private val askPassword: (String?) -> String? = { null },
    /** Makes the REPL's terminal: null for the process's own. A test gives one of its own making. */
    private val terminal: (() -> Terminal)? = null,
) {

    /**
     * The home directory, whose `.drivine.yml` holds profiles: `HOME`, as the contract's runner sets it, else Windows'
     * `USERPROFILE`. The process's own `user.home` isn't read, so a run given an environment reads only the home it names.
     */
    private val home: File? = (env["HOME"] ?: env["USERPROFILE"])?.ifEmpty { null }?.let(::File)

    /** Runs [args] and gives the exit code: see [ExitCode]. */
    fun run(args: List<String>): Int {
        val code = try {
            when (val parsed = Args.parse(args)) {
                Parsed.Help -> exit(print { it.write(Args.USAGE) })
                Parsed.Version -> exit(print { it.write("drivine $VERSION\n") })
                is Parsed.Run -> run(password(parsed.invocation.check(env, dir, stdinTerminal, home)))
            }
        } catch (e: BadInvocation) {
            fail(ExitCode.BAD_INVOCATION, e.message.orEmpty())
        }
        try {
            err.flush()
        } catch (e: IOException) {
            // stderr closed by its reader: there's nothing left to tell it.
        }
        return code
    }

    /**
     * [plan], with the password asked for where none was given, stdin is a terminal and the store takes one: SQLite
     * takes none. Asked only once the invocation is checked, so a bad one asks nothing.
     */
    private fun password(plan: Plan): Plan =
        if (plan.password != null || !stdinTerminal || plan.address.store == StoreType.SQLITE) plan
        else plan.copy(password = askPassword(plan.user))

    /**
     * Runs [plan]'s statements in order, given its `-P` parameters, each in its own transaction but between `:begin` and
     * `:commit`, on one connection to its store, and prints each result as it comes: see [Session]. A statement that fails prints its message on stderr, and the run stops there with
     * [ExitCode.STATEMENT_FAILED], or goes on with `--continue` and ends with it. A store that can't be reached ends the run
     * with [ExitCode.UNREACHABLE] at once, as nothing after could run.
     */
    private fun run(plan: Plan): Int {
        // SQLite's library from the cache, so it isn't written out anew on each run: see SqliteLibrary.
        if (plan.address.store == StoreType.SQLITE) SqliteLibrary.use(env, home)
        val store = try {
            Store.open(plan)
        } catch (e: Unreachable) {
            return unreachable(plan, e)
        }
        plan.export?.let { export ->
            return try {
                export(plan, store, export)
            } finally {
                store.close()
            }
        }
        if (plan.source == Source.Repl) {
            var session: Session? = null
            return try {
                repl(plan, store) { session = it }
            } finally {
                // As below: the store the REPL ended on, which a :use may have moved it to.
                (session?.store ?: store).close()
            }
        }
        var session: Session? = null
        return try {
            reader(plan.source).use { reader ->
                Session(
                    store, Renderer.of(plan.format, stdoutTerminal, plan.table), output, dir, plan.continueOnFailure, plan.explain,
                    open = { withoutMark(it.bufferedReader(Charsets.UTF_8)) },
                    reopen = { database -> Store.open(plan.on(database)) },
                ).also { session = it }
                    .run(plan.parameters, Statements(reader), (plan.source as? Source.File)?.file)
            }
        } catch (e: IOException) {
            // The input couldn't be read to its end, as a file removed under the run or stdin's pipe broken.
            trace(e)
            fail(ExitCode.STATEMENT_FAILED, "drivine: can't read the statements: ${e.message ?: e.javaClass.name}")
        } finally {
            // The store the run ended on: the one it opened, or the one a :use moved it to, which closed the one before.
            (session?.store ?: store).close()
        }
    }

    /**
     * `--export` on [store], as the contract's "Exporting" says: the `-P` parameters evaluated, as for a run of
     * statements, then the graph read in full, then written to stdout, or to `-o`'s file, which is made or replaced only
     * once it has all been written, so a failure leaves the file there as it was. A failure to read is a statement's,
     * exit code 1, and a store that can't be reached is 3.
     */
    private fun export(plan: Plan, store: Store, export: Export): Int {
        val session = Session(store, Renderer.of(Format.PLAIN), output, dir, continueOnFailure = false, open = { it.reader() })
        val assigned = session.run(plan.parameters, emptyList<Input>().iterator())
        if (assigned != ExitCode.OK) return assigned
        return Exporter(store, session.assigned, export.where).use { exporter ->
            try {
                exporter.read()
            } catch (e: Unreachable) {
                return@use unreachable(plan, e)
            } catch (e: Exception) {
                trace(e)
                return@use fail(ExitCode.STATEMENT_FAILED, e.message ?: e.javaClass.name)
            }
            val file = export.output ?: return@use exit(print { exporter.write(it) })
            written(file) { exporter.write(it) }
        }
    }

    /**
     * Writes [file] with [write], in UTF-8: to a file of its own beside it first, which then replaces it, so that [file]
     * is made or replaced only once all of it is written, and is left as it was where writing fails. The file of its own
     * is deleted however the run ends but `kill -9`: a signal, as Ctrl-C, by a shutdown hook, as [Store.Scratch]'s.
     */
    private fun written(file: File, write: (Writer) -> Unit): Int {
        val target = file.absoluteFile
        val partial = File(target.parentFile, ".${target.name}.${ProcessHandle.current().pid()}.drivine-partial")
        val hook = Thread { partial.delete() }
        Runtime.getRuntime().addShutdownHook(hook)
        return try {
            partial.bufferedWriter(Charsets.UTF_8).use(write)
            try {
                java.nio.file.Files.move(partial.toPath(), target.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING, java.nio.file.StandardCopyOption.ATOMIC_MOVE)
            } catch (e: java.nio.file.AtomicMoveNotSupportedException) {
                java.nio.file.Files.move(partial.toPath(), target.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING)
            }
            ExitCode.OK
        } catch (e: IOException) {
            trace(e)
            fail(ExitCode.STATEMENT_FAILED, "drivine: can't write -o ${file.path}: ${e.message ?: e.javaClass.name}")
        } finally {
            partial.delete()
            try {
                Runtime.getRuntime().removeShutdownHook(hook)
            } catch (e: IllegalStateException) {
                // Already shutting down: the hook deletes it too.
            }
        }
    }

    /**
     * The REPL on [store], on the terminal [terminal] makes, or the process's: see [Repl]. It goes on past a failure, as
     * `--continue` does, and says its banner, Ctrl-C's line and `Bye!` on stderr.
     */
    private fun repl(plan: Plan, store: Store, started: (Session) -> Unit): Int {
        val terminal = terminal?.invoke() ?: TerminalBuilder.builder().system(true)
            .signalHandler(Terminal.SignalHandler.SIG_DFL)
            .build()
            .apply {
                // Ctrl-C while a statement runs ends the run with 130, as outside the REPL: JLine's own reading of it is
                // at the prompt. Ended as the JVM ends it, with the shutdown hooks run, so sqlite::memory:'s scratch is
                // deleted: SIG_DFL, the OS's, would kill the process with none run.
                handle(Terminal.Signal.INT) { Runtime.getRuntime().exit(ExitCode.INTERRUPTED) }
            }
        return terminal.use {
            val say = { line: String -> fail(ExitCode.OK, line); Unit }
            val session = Session(
                store, Renderer.of(plan.format, stdoutTerminal, plan.table), output, dir, continueOnFailure = true, plan.explain,
                open = { withoutMark(it.bufferedReader(Charsets.UTF_8)) },
                reopen = { database -> Store.open(plan.on(database)) },
            ).also(started)
            // The -P parameters, before the REPL starts: one that fails ends the run with 1, as the contract's Parameters says.
            val assigned = session.run(plan.parameters, emptyList<Input>().iterator())
            if (assigned != ExitCode.OK) return@use assigned
            // Connected before the banner says so, as cypher-shell is: a store that can't be reached ends the run with 3
            // here. Any other failure of the statement, as Neo4j's system database refusing plain Cypher, is no reason not to start.
            try {
                store.run("RETURN 1")
            } catch (e: Unreachable) {
                return@use unreachable(plan, e)
            } catch (e: Exception) {
                trace(e)
            }
            say(Repl.banner(plan.address.store, plan.address, plan.user))
            // A relative --history is the working directory's, as a relative -f is.
            val history = when (val given = plan.history) {
                null -> Repl.defaultHistory(home)
                is History.File -> History.File(File(given.path).let { if (it.isAbsolute) it else File(dir, given.path) }.path)
                else -> given
            }
            Repl(terminal, history, plan.profile ?: plan.address.store.flag, say)
                .run(session)
        }
    }

    /** [code] as the run's exit code: [DONE], stdout closed by its reader, is [ExitCode.OK]. */
    private fun exit(code: Int): Int = if (code == DONE) ExitCode.OK else code

    /** The run's stdout and stderr, as its [Session] writes to them. */
    private val output = object : Output {
        override fun print(write: (Appendable) -> Unit): Int = this@Cli.print { write(it) }
        override fun fail(code: Int, message: String): Int = this@Cli.fail(code, message)
        override fun warn(message: String) {
            this@Cli.fail(ExitCode.OK, message)
        }
        override fun trace(e: Throwable) = this@Cli.trace(e)
    }

    private fun unreachable(plan: Plan, e: Unreachable): Int {
        trace(e)
        return fail(ExitCode.UNREACHABLE, "drivine: can't connect to the ${plan.address.store.flag} store: ${e.message}")
    }

    /**
     * The statements' text, read as it comes: the command line's, the file's in UTF-8, or stdin's. A file's or stdin's
     * one byte-order mark at its very start isn't part of its text, as the contract's "Files" says: an editor on Windows
     * may write one, and a command on the first line is still a command.
     */
    private fun reader(source: Source): Reader = when (source) {
        is Source.Text -> StringReader(source.cypher)
        is Source.File -> withoutMark(source.file.bufferedReader(Charsets.UTF_8))
        Source.Stdin -> withoutMark(BufferedReader(stdin()))
        // The REPL reads its terminal: see repl.
        Source.Repl -> throw IllegalStateException("the REPL reads no stream")
        Source.None -> throw IllegalStateException("--export reads no statements")
    }

    /**
     * Writes to stdout with [write] and flushes it. stdout closed by its reader, as `drivine … | head` closes it, ends
     * the run with 0: the rows nobody reads aren't printed, with no stack trace. Any other failure to write, as a full
     * disk under `> file` gives, cuts the output short, so it fails the run with 1.
     */
    private fun print(write: (Writer) -> Unit): Int =
        try {
            write(out)
            out.flush()
            ExitCode.OK
        } catch (e: IOException) {
            if (closedPipe(e)) DONE
            else fail(ExitCode.STATEMENT_FAILED, "drivine: can't write the result: ${e.message ?: e.javaClass.name}")
        }

    /**
     * [e]'s stack trace, its causes' too, on stderr, where `DRIVINE_TRACE_ERRORS=true`: to see why a store or a native
     * build fails, where the message alone doesn't say. It isn't part of the contract, and `--log` takes its place.
     */
    private fun trace(e: Throwable) {
        if (env["DRIVINE_TRACE_ERRORS"] == "true") err.write(e.stackTraceToString())
    }

    /**
     * Prints [message] on stderr and gives [code]. stderr is flushed at once, so that under `--continue` each failure is
     * reported as it comes, before the results after it, and not when the run ends.
     */
    private fun fail(code: Int, message: String): Int {
        try {
            err.write(message.trimEnd())
            err.write("\n")
            err.flush()
        } catch (e: IOException) {
            // stderr closed by its reader: there's nothing left to tell it, and the code still says how the run went.
        }
        return code
    }

    companion object {
        /**
         * Not an exit code: stdout's reader closed it, so no more is to be run or printed, and the run ends with
         * [ExitCode.OK], or with [ExitCode.STATEMENT_FAILED] where a statement failed before it under `--continue`. Only
         * [print] and the [Session] see it.
         */
        internal const val DONE = -1

        /**
         * Whether [e] is a write to a pipe its reader closed. The JDK's FileOutputStream, and so the native image, which
         * links the same code, gives EPIPE's text, "Broken pipe" on Linux and macOS alike, and "Stream closed" (or
         * "Stream Closed") for a stream already closed.
         */
        internal fun closedPipe(e: IOException): Boolean =
            e.message.orEmpty().let { it.equals("Broken pipe", ignoreCase = true) || it.equals("Stream closed", ignoreCase = true) }

        /** [reader] past one byte-order mark (U+FEFF) at its very start, where it has one; any other is its text's. */
        internal fun withoutMark(reader: Reader): Reader {
            val pushback = PushbackReader(reader, 1)
            val first = pushback.read()
            if (first != -1 && first != BYTE_ORDER_MARK) pushback.unread(first)
            return pushback
        }

        private const val BYTE_ORDER_MARK = 0xFEFF

        /** This build's version, which the build writes into the CLI's resources. */
        val VERSION: String by lazy {
            Cli::class.java.getResourceAsStream("drivine-cli.properties")?.use { stream ->
                Properties().apply { load(stream) }.getProperty("version")
            } ?: "unknown"
        }
    }
}
