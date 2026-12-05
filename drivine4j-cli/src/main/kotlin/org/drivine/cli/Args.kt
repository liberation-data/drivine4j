package org.drivine.cli

import java.io.File

/**
 * The exit codes of the CLI's contract (drivine-cypher-spec's cli/README.md, "Failures and exit codes"). A script tells
 * a statement that failed from a bad invocation and from a store it couldn't reach, which cypher-shell's single 1 doesn't let it do.
 */
object ExitCode {
    const val OK = 0

    /** A statement failed. */
    const val STATEMENT_FAILED = 1

    /** The invocation is wrong. Nothing ran, and the CLI didn't connect. */
    const val BAD_INVOCATION = 2

    /** The store can't be reached, or it refused the user and password. Nothing ran. */
    const val UNREACHABLE = 3

    /** Ctrl-C (SIGINT) while a statement runs: 128 and the signal's 2, as the contract's "The REPL" says. */
    const val INTERRUPTED = 130
}

/** An invocation the CLI refuses, with the one line it prints to stderr: exit code [ExitCode.BAD_INVOCATION]. */
class BadInvocation(message: String) : Exception(message)

/**
 * The output formats of the contract's "Output". [AUTO] is [TABLE] where stdout is a terminal, and [PLAIN] where it isn't.
 */
enum class Format(val flag: String) {
    AUTO("auto"),
    TABLE("table"),
    PLAIN("plain"),
    JSON("json"),
    CSV("csv"),
}

/**
 * The stores, by the names `--type` takes. A store is named by its address's scheme, but for a `bolt://` address,
 * which Neo4j and Memgraph both speak.
 */
enum class StoreType(val flag: String) {
    NEO4J("neo4j"),
    MEMGRAPH("memgraph"),
    FALKORDB("falkordb"),
    POSTGRES("postgres"),
    ORACLE("oracle"),
    SQLITE("sqlite"),
    ;

    companion object {
        fun named(flag: String): StoreType? = entries.find { it.flag == flag }
    }
}

/**
 * What `--explain` prints, as the contract's "Explaining" says: [SQL], the SQL a statement compiles to on a SQL store and
 * the store's plan on a graph engine, and [PLAN], the SQL and the store's plan of it.
 */
enum class Explain(val flag: String) {
    SQL("sql"),
    PLAN("plan"),
}

/** What the flags asked for, read before anything else is checked: see [Args.parse]. */
sealed interface Parsed {
    data object Help : Parsed
    data object Version : Parsed

    /** The flags of a run, which [Invocation.check] checks next. */
    data class Run(val invocation: Invocation) : Parsed
}

/** The flags of a run, as given. Nothing is checked against another flag or the environment yet: see [check]. */
data class Invocation(
    val address: String? = null,
    /** Each text given, by `-c` or as the argument. More than one is two inputs, which [check] refuses. */
    val inputs: List<String> = emptyList(),
    /** Each file `-f` names. More than one, or one with a text, is two inputs. */
    val files: List<String> = emptyList(),
    val user: String? = null,
    val type: StoreType? = null,
    val format: Format = Format.AUTO,
    /** `--sample-rows` and `--wrap`: how `table` sizes its columns and shows a value wider than its column. */
    val table: Table = Table(),
    /** `--continue`: run every statement, and report each failure as it comes, rather than stop at the first. */
    val continueOnFailure: Boolean = false,
    /** `--non-interactive`: read stdin, even where it's a terminal. */
    val nonInteractive: Boolean = false,
    /** `--history`: null for the default, `~/.drivine/history`. */
    val history: History? = null,
    /** Each `-P`, in the order given: a later one of the same name replaces an earlier. */
    val parameters: List<Assignment> = emptyList(),
    /** `--explain`: print what each statement would run, and run none. */
    val explain: Explain? = null,
    /** `-d`: the database, or Oracle's service. */
    val database: String? = null,
    /** `-g`: the graph. */
    val graph: String? = null,
    /** `--profile`: the profile of `.drivine.yml` to connect with. */
    val profile: String? = null,
    /** Whether `--format` was given, which `--export` refuses, whatever its value. */
    val formatGiven: Boolean = false,
    /** `--export`: write the graph as Cypher, as `apoc.export.cypher` does, and run no statement. */
    val export: Boolean = false,
    /** `--export-where`: the Cypher predicate on `n` that the nodes `--export` writes hold. */
    val exportWhere: String? = null,
    /** `-o`: the file `--export` writes to, in place of stdout. */
    val output: String? = null,
) {
    /**
     * This invocation, checked in the contract's order once the flags have been read: the inputs, then the profile, then
     * the address, the database and the graph, then the user and the password. Each comes from its flag, then [env], then
     * the profile, as the contract's "Connecting" says. Throws [BadInvocation] for the first that is wrong. A `-f` file is
     * looked for in [dir], and must be one the CLI can read, as nothing runs where it can't. With no input given, the
     * statements are stdin's, unless stdin is a terminal ([stdinTerminal]) and `--non-interactive` isn't given: that is
     * the REPL's. The profiles are `.drivine.yml` in [home], then in [dir].
     */
    fun check(env: Map<String, String>, dir: File = File("."), stdinTerminal: Boolean = false, home: File? = null): Plan {
        val export = export(dir)
        if (inputs.size + files.size > 1) {
            throw BadInvocation("drivine: give one input, a statement as the argument or with -c, or -f FILE, not two; see --help")
        }
        val source = when {
            export != null -> Source.None
            inputs.isNotEmpty() -> Source.Text(inputs.single())
            files.isNotEmpty() -> Source.File(readable(dir, files.single()))
            stdinTerminal && !nonInteractive -> Source.Repl
            else -> Source.Stdin
        }
        val chosen = Profiles.pick(profile, home, dir)
        val (text, fromCommandLine) = address?.let { it to true }
            ?: env[ENV_ADDRESS]?.let { it to false }
            ?: chosen?.address?.let { it to false }
            ?: throw BadInvocation("drivine: no address: give -a ADDRESS, $ENV_ADDRESS or a profile; see --help")
        // The type: --type, then the profile's. DRIVINE_TYPE, which drivine-cypher-spec#128 proposes, isn't the
        // contract's yet, which names the variables the CLI reads.
        val storeType = type ?: chosen?.type?.let { named ->
            StoreType.named(named) ?: throw BadInvocation("drivine: the profile ${chosen.name}'s type ${Args.shownValue(named)} isn't a store: give one of ${StoreType.entries.joinToString { it.flag }}")
        }
        val parsed = Address.parse(text, storeType, fromCommandLine)
        // The database: one the address names wins, then -d, DRIVINE_DATABASE and the profile's. The graph: -g, then
        // DRIVINE_GRAPH and the profile's. Each is refused where the store has none, however it's given.
        val givenDatabase = database ?: env[ENV_DATABASE] ?: chosen?.database
        val givenGraph = graph ?: env[ENV_GRAPH] ?: chosen?.graph
        if (givenDatabase != null && parsed.store !in DATABASES) {
            throw BadInvocation(
                "drivine: ${parsed.store.flag} takes no --database (-d, $ENV_DATABASE or a profile's database): " +
                    if (parsed.store == StoreType.SQLITE) "-a sqlite:path names the file" else "--graph names the graph",
            )
        }
        if (givenGraph != null && parsed.store !in GRAPHS) {
            throw BadInvocation("drivine: ${parsed.store.flag} takes no --graph (-g, $ENV_GRAPH or a profile's graph): --database names the database")
        }
        val database = parsed.database?.takeIf { parsed.store != StoreType.SQLITE } ?: givenDatabase
        if (database == null && parsed.store == StoreType.ORACLE) {
            throw BadInvocation("drivine: give Oracle's service, in the address as oracle://host:port/FREEPDB1, or with -d")
        }
        // The user: -u, then the address's, then DRIVINE_USER, then the profile's. The password: DRIVINE_PASSWORD, then
        // the profile's, then the address's, which only an address kept off the command line may hold, then the prompt,
        // as drivine-cypher-spec#128 proposes.
        return Plan(
            address = parsed,
            source = source,
            format = format,
            table = table,
            continueOnFailure = continueOnFailure,
            parameters = parameters,
            explain = explain,
            user = user ?: parsed.user ?: env[ENV_USER] ?: chosen?.user,
            password = env[ENV_PASSWORD] ?: chosen?.password ?: parsed.password,
            database = database,
            graph = givenGraph,
            profile = chosen?.name,
            history = history,
            export = export,
        )
    }

    /**
     * `--export`'s flags, checked as the contract's "Exporting" says, before the CLI connects: null where `--export`
     * isn't given, and then `--export-where` and `-o` are refused. `--export` runs no statement, so it refuses a
     * statement, `-c`, `-f`, `--explain`, `--format` and `--continue`; an `-o` file it couldn't write is refused too.
     */
    private fun export(dir: File): Export? {
        if (!export) {
            if (exportWhere != null) throw BadInvocation("drivine: --export-where is for --export, which it gives the nodes of; see --help")
            if (output != null) throw BadInvocation("drivine: -o is for --export, which it writes to; see --help")
            return null
        }
        if (inputs.isNotEmpty() || files.isNotEmpty()) {
            throw BadInvocation("drivine: --export runs no statement, so it takes no statement, -c or -f; see --help")
        }
        if (explain != null) throw BadInvocation("drivine: --explain can't be given with --export, which runs no statements.")
        if (formatGiven) throw BadInvocation("drivine: --format can't be given with --export, which always writes Cypher text.")
        if (continueOnFailure) throw BadInvocation("drivine: --continue can't be given with --export, which runs no statements.")
        return Export(exportWhere, output?.let { writable(dir, it) })
    }

    companion object {

        /** The stores `--database` names a database or a service of: the contract's table, "The database and the graph". */
        private val DATABASES = setOf(StoreType.NEO4J, StoreType.MEMGRAPH, StoreType.POSTGRES, StoreType.ORACLE)

        /** The stores `--graph` names a graph of. */
        private val GRAPHS = setOf(StoreType.FALKORDB, StoreType.POSTGRES, StoreType.ORACLE, StoreType.SQLITE)

        /**
         * [path], from [dir] where it's relative, as a file `-o` can make or replace: a bad invocation where its directory
         * isn't there or this user can't write to it, or where it's there and isn't a file this user can write.
         */
        private fun writable(dir: File, path: String): File {
            val file = File(path).let { if (it.isAbsolute) it else File(dir, path) }
            val parent = file.absoluteFile.parentFile
            val ok = parent != null && parent.isDirectory && parent.canWrite() && (!file.exists() || (file.isFile && file.canWrite()))
            if (!ok) throw BadInvocation("drivine: can't write -o $path: its directory isn't there, it isn't a file, or this user can't write it")
            return file
        }

        /**
         * [path], from [dir] where it's relative, as a file the CLI can read: a bad invocation where it isn't, which names
         * the path as given, as a `-f` value holds no secret.
         */
        private fun readable(dir: File, path: String): File {
            val file = File(path).let { if (it.isAbsolute) it else File(dir, path) }
            if (!file.isFile || !file.canRead()) throw BadInvocation("drivine: can't read -f $path: no such file, or not one this user can read")
            return file
        }

        const val ENV_ADDRESS = "DRIVINE_ADDRESS"
        const val ENV_USER = "DRIVINE_USER"
        const val ENV_PASSWORD = "DRIVINE_PASSWORD"
        const val ENV_DATABASE = "DRIVINE_DATABASE"
        const val ENV_GRAPH = "DRIVINE_GRAPH"
    }
}

/** Where a run's statements come from: a text given on the command line, a `-f` file, or stdin. */
sealed interface Source {
    data class Text(val cypher: String) : Source
    data class File(val file: java.io.File) : Source
    data object Stdin : Source

    /** The REPL's: stdin is a terminal, no input was given, and `--non-interactive` wasn't. */
    data object Repl : Source

    /** `--export`'s: it reads no statements, and stdin isn't read. */
    data object None : Source
}

/**
 * What `--export` writes, as the contract's "Exporting" says: the nodes for which [where], a Cypher predicate on `n`, is
 * true, or every node where it's null, and the relationships between them; to [output], or to stdout where it's null.
 */
data class Export(val where: String?, val output: File?)

/** `--history`: where the REPL keeps the statements and commands typed into it. */
sealed interface History {
    /** In a file, made readable by its owner alone. */
    data class File(val path: String) : History

    /** For the session alone. */
    data object InMemory : History

    /** None. */
    data object Disabled : History

    companion object {
        /** `--history`'s value: `in-memory`, `disable`, or a file. */
        fun of(value: String): History = when (value) {
            "in-memory" -> InMemory
            "disable" -> Disabled
            else -> File(value)
        }
    }
}

/** A checked invocation: its statements, the store they run on, and how to print what they give. */
data class Plan(
    val address: Address,
    val source: Source,
    val format: Format,
    val user: String?,
    val password: String?,
    val continueOnFailure: Boolean = false,
    /** The `-P` parameters, evaluated on the store before any statement runs. */
    val parameters: List<Assignment> = emptyList(),
    /** `--explain`: what each statement would run printed, and none run. */
    val explain: Explain? = null,
    /** The database, or Oracle's service: the address's, or else the one given. Null where neither names one. */
    val database: String? = null,
    /** The Drivine graph, or FalkorDB's: null for the store's default. */
    val graph: String? = null,
    /** The profile's name, where one was used. */
    val profile: String? = null,
    /** `--sample-rows` and `--wrap`, for `table`. */
    val table: Table = Table(),
    /** `--history`, for the REPL: null for the default. */
    val history: History? = null,
    /** `--export`: the graph written as Cypher, and no statement run. Null for a run of statements. */
    val export: Export? = null,
) {
    /**
     * This plan on the database or Oracle's service [database], over one the address names, or on the store's default
     * where null, as `:use` moves a run: see [Store.open].
     */
    fun on(database: String?): Plan = copy(address = address.copy(database = null), database = database)

    override fun toString(): String =
        "Plan(address=$address, source=$source, format=$format, table=$table, user=$user, password=${password?.let { "***" }}, " +
            "continueOnFailure=$continueOnFailure, parameters=$parameters, explain=$explain, database=$database, graph=$graph, profile=$profile, export=$export)"
}

/**
 * Reads the command line by hand: the CLI is to be one native binary that starts in milliseconds, so it takes no
 * argument library, and its flags are few.
 *
 * The flags are read in the order given, and the first that ends the run ends it with nothing else checked, as the
 * contract says: an unknown or refused flag, or a flag's missing or bad value, is a [BadInvocation], and `-h` or `-v`
 * ends it with 0. So `drivine --nope` names `--nope`, not the missing address.
 */
object Args {

    /**
     * The flag [flag] as a refusal names it: a short flag's two characters, and a long flag's name up to anything that
     * isn't a letter, a digit or a `-`. What follows may be a value attached to it, `-aADDRESS` or a mistyped
     * `--addresspostgresql://u:secret@h`, which may hold a password, and isn't printed back.
     */
    internal fun named(flag: String): String =
        if (!flag.startsWith("--")) flag.take(2) else "--" + flag.drop(2).takeWhile { it.isLetterOrDigit() || it == '-' }

    /**
     * A flag's value, [value], as a refusal names it, where it reads as a word, as `xml` does: any other is "that value",
     * as it may be an address or a password given in the wrong place.
     */
    internal fun shownValue(value: String): String = if (Regex("[A-Za-z0-9_-]{1,32}").matches(value)) value else "that value"

    /** The contract's password refusal, word for word: a password on the command line shows in `ps` and in shell history. */
    const val PASSWORD_REFUSED =
        "drivine: a password on the command line shows in ps and in your shell history; use DRIVINE_PASSWORD, a profile or the prompt."

    /** The contract's flags that this build doesn't take yet: still a bad invocation, but said so, not called unknown. */
    internal val LATER = setOf(
        "--idle-timeout", "--transaction-timeout", "--log",
        "--driver-version",
        // The export, liberation-data/drivine4j#710: the contract has it from the spec's v0.56.0.
        "--export", "--export-where", "-o", "--output",
    )

    fun parse(args: List<String>): Parsed {
        var invocation = Invocation()
        var i = 0
        while (i < args.size) {
            val arg = args[i++]
            if (!arg.startsWith("-") || arg == "-") {
                invocation = invocation.copy(inputs = invocation.inputs + arg)
                continue
            }
            // A long flag may give its value after a `=`, as in --format=json. A short flag is its two characters, and what
            // is attached to it, as in -vx or -fFILE, its value: so -vx is -v that takes no value, and -fFILE is -f.
            val (flag, inline) = when {
                arg.startsWith("--") -> if ('=' in arg) arg.substringBefore('=') to arg.substringAfter('=') else arg to null
                arg.length > 2 -> arg.take(2) to arg.drop(2)
                else -> arg to null
            }
            fun value(): String = inline ?: args.getOrNull(i++) ?: throw BadInvocation("drivine: ${named(flag)} needs a value; see --help")
            fun noValue() {
                if (inline != null) throw BadInvocation("drivine: ${named(flag)} takes no value; see --help")
            }
            // -pSECRET and --passwordSECRET are a password with its flag, the value attached: refused as -p, not named back.
            if (flag.startsWith("-p") || flag.startsWith("--password")) throw BadInvocation(PASSWORD_REFUSED)
            // -aVALUE and -a=VALUE aren't read, and aren't named back either: the value may be an address with a password.
            if (inline != null && flag in setOf("-a", "-c", "-u")) {
                throw BadInvocation("drivine: give $flag's value as the next argument, as in $flag VALUE; see --help")
            }
            when (flag) {
                "-h", "--help" -> { noValue(); return Parsed.Help }
                "-v", "--version" -> { noValue(); return Parsed.Version }
                "--password" -> throw BadInvocation(PASSWORD_REFUSED)
                "-a", "--address" -> invocation = invocation.copy(address = value())
                "-c" -> invocation = invocation.copy(inputs = invocation.inputs + value())
                "-f", "--file" -> invocation = invocation.copy(files = invocation.files + value())
                "--continue" -> { noValue(); invocation = invocation.copy(continueOnFailure = true) }
                "--export" -> { noValue(); invocation = invocation.copy(export = true) }
                "--export-where" -> {
                    val given = value()
                    if (given.isBlank()) throw BadInvocation("drivine: --export-where needs a predicate on n, as n.name = 'Ada'; see --help")
                    invocation = invocation.copy(exportWhere = given)
                }
                "-o", "--output" -> {
                    val given = value()
                    if (given.isEmpty()) throw BadInvocation("drivine: -o needs a file; see --help")
                    invocation = invocation.copy(output = given)
                }
                "--non-interactive" -> { noValue(); invocation = invocation.copy(nonInteractive = true) }
                "--history" -> {
                    val given = value()
                    if (given.isEmpty()) throw BadInvocation("drivine: --history needs a file, in-memory or disable; see --help")
                    invocation = invocation.copy(history = History.of(given))
                }
                "--explain" -> {
                    // Its value only after `=`: `--explain plan` would read `plan` as the statement.
                    val mode = if (inline == null) Explain.SQL else Explain.entries.find { it.flag == inline }
                        ?: throw BadInvocation("drivine: --explain=${shownValue(inline)} isn't one: give --explain, --explain=sql or --explain=plan")
                    invocation = invocation.copy(explain = mode)
                }
                "-P", "--param" -> {
                    // The value isn't named back: a parameter may hold what a script would rather not print.
                    val assignment = Assignment.parse(value())
                        ?: throw BadInvocation("drivine: $flag takes NAME => EXPRESSION, NAME=EXPRESSION or a map, {NAME: EXPRESSION}; see --help")
                    invocation = invocation.copy(parameters = invocation.parameters + assignment)
                }
                "-u", "--user", "--username" -> invocation = invocation.copy(user = value())
                "-d", "--database" -> invocation = invocation.copy(database = value())
                "-g", "--graph" -> invocation = invocation.copy(graph = value())
                "--profile" -> invocation = invocation.copy(profile = value())
                "--type" -> {
                    val named = value()
                    val type = StoreType.named(named)
                        ?: throw BadInvocation("drivine: --type ${shownValue(named)} isn't a store: give one of ${StoreType.entries.joinToString { it.flag }}")
                    invocation = invocation.copy(type = type)
                }
                "--format" -> {
                    val named = value()
                    val format = Format.entries.find { it.flag == named }
                        ?: throw BadInvocation("drivine: --format ${shownValue(named)} isn't a format: give auto, table, plain, json or csv")
                    invocation = invocation.copy(format = format, formatGiven = true)
                }
                "--sample-rows" -> {
                    val given = value()
                    // A whole number past an Int's range samples every row there can be, as Int.MAX_VALUE does.
                    val rows = given.takeIf { it.isNotEmpty() && it.all { c -> c in '0'..'9' } }?.toBigInteger()
                        ?.takeIf { it.signum() > 0 }?.min(Int.MAX_VALUE.toBigInteger())?.toInt()
                        ?: throw BadInvocation("drivine: --sample-rows ${shownValue(given)} isn't a number of rows: give a whole number, 1 or more")
                    invocation = invocation.copy(table = invocation.table.copy(sampleRows = rows))
                }
                "--wrap" -> {
                    val given = value()
                    val wrap = given.toBooleanStrictOrNull()
                        ?: throw BadInvocation("drivine: --wrap ${shownValue(given)} isn't one: give true or false")
                    invocation = invocation.copy(table = invocation.table.copy(wrap = wrap))
                }
                in LATER -> throw BadInvocation("drivine: $flag comes later, and this build doesn't take it; see --help")
                else -> throw BadInvocation("drivine: unknown flag ${named(flag)}; see --help")
            }
        }
        return Parsed.Run(invocation)
    }

    /** What `--help` prints: the flags this build takes. */
    val USAGE: String = """
        |Usage: drivine [flags] [cypher]
        |
        |Runs Cypher statements against a store and exits, or, on a terminal with none given, reads them as they're typed
        |(the REPL: :exit leaves). On Postgres, Oracle and SQLite, Drivine compiles them to SQL.
        |Statements are split on ;, each runs in its own transaction, unless it falls between :begin and :commit, and
        |each result is printed as it comes. A line that starts with : is a command: :help lists them.
        |
        |  cypher, -c CYPHER            The statements to run.
        |  -f, --file FILE              The file's statements. With no cypher, -c or -f, stdin's.
        |  --non-interactive            Read stdin even where it's a terminal.
        |  --history FILE               The REPL's history: a file (~/.drivine/history by default), in-memory or
        |                               disable.
        |  --continue                   Run every statement, reporting each failure, rather than stop at the first.
        |  --explain[=sql|plan]         Print what each statement would run, and run none. -P and :param still run.
        |                               On Postgres, Oracle or SQLite, the SQL it compiles to, and with =plan the
        |                               store's plan of it; on Neo4j, Memgraph or FalkorDB, the store's plan. Then
        |                               -- parameters: and the parameters it uses as JSON. A statement that starts
        |                               with EXPLAIN is explained so, with =plan, whatever the flags.
        |  -P, --param PARAM            A parameter, NAME => EXPRESSION, NAME=EXPRESSION or {NAME: EXPRESSION, …}:
        |                               the expression is Cypher, which the store evaluates. Given more than once,
        |                               a later one replaces an earlier one of the same name.
        |  -a, --address ADDRESS        The store, else DRIVINE_ADDRESS:
        |                                 neo4j://host:port, bolt://host:port (and their +s and +ssc forms),
        |                                 memgraph://host:port, falkordb://host:port,
        |                                 postgresql://host:port/database, oracle://host:port/service,
        |                                 sqlite:path or sqlite::memory:
        |                               else a profile's address.
        |  --type TYPE                  The store of a bolt:// address: neo4j (the default) or memgraph, else
        |                               the profile's.
        |  -d, --database DATABASE      The database (Neo4j, Memgraph, Postgres) or the service (Oracle), else
        |                               DRIVINE_DATABASE, else the profile's: one the address names wins.
        |  -g, --graph GRAPH            The graph (FalkorDB, Postgres, Oracle, SQLite), else DRIVINE_GRAPH, else
        |                               the profile's.
        |  -u, --user, --username USER  The user, else the address's, else DRIVINE_USER, else the profile's.
        |                               The password is DRIVINE_PASSWORD's, else the profile's, else that of an
        |                               address not given with -a, else asked for where stdin is a terminal:
        |                               never a flag's.
        |  --profile NAME               The profile of ~/.drivine.yml or ./.drivine.yml to connect with, else its
        |                               default:. Flags and DRIVINE_ variables override its keys.
        |  --export                     Writes the graph as Cypher, as apoc.export.cypher does in cypher-shell
        |                               format, and runs no statement: drivine -f replays it on any store.
        |  --export-where PREDICATE     With --export, the nodes n the Cypher predicate holds, as
        |                               n.managedBy = 'embabel', and the relationships between them.
        |  -o, --output FILE            With --export, the file to write it to, in place of stdout: written
        |                               only once the export has been read in full.
        |  --format FORMAT              auto (the default: table where stdout is a terminal, plain where it isn't),
        |                               table, plain, json or csv.
        |  --sample-rows N              For table, the rows sampled to size its columns: 1000 by default.
        |  --wrap {true,false}          For table, whether a value wider than its column wraps onto lines of its
        |                               own (true, the default) or is cut, ending in …
        |  -v, --version                Prints drivine's version.
        |  -h, --help                   Prints this.
        |
        |Exit codes: 0 everything ran, 1 a statement or a command failed, 2 a bad invocation, 3 the store can't be reached or refused the user.
        |""".trimMargin()
}
