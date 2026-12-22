package org.drivine.cli

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.DynamicTest
import java.io.File
import java.io.StringReader
import java.io.StringWriter
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/** What a run of the CLI gave. */
data class CliRun(val exit: Int, val stdout: String, val stderr: String)

/**
 * Runs the CLI with [env] for its environment and nothing of the test's own, given [stdin], which isn't a terminal, and
 * run in [dir]: in process, as the binary runs, or, where `DRIVINE_CLI_BINARY` names a built `drivine`, that binary, as a
 * process.
 */
fun runCli(args: List<String>, env: Map<String, String> = emptyMap(), stdin: String? = null, dir: File? = null): CliRun {
    CLI_BINARY?.let { return runBinary(it, args, env, stdin, dir) }
    val out = StringWriter()
    val err = StringWriter()
    val exit = Cli(env, out, err, stdin = { StringReader(stdin.orEmpty()) }, dir = dir ?: File(".")).run(args)
    return CliRun(exit, out.toString(), err.toString())
}

/**
 * How long one run of the binary may take: a case of the spec is one run, all its steps. 15 minutes, not 5: on Oracle,
 * temporal.yaml's "Values worked out beside values stored, compared whole" takes about 250 s on the test box with
 * compiler 0.67.2, nearly all of it Oracle's first parse of its statements (liberation-data/drivine-cypher-spec#874), and
 * a CI runner past five minutes. It completes; a run that hangs still fails here.
 */
private const val RUN_MINUTES = 15L

/** The binary the tests run, where `DRIVINE_CLI_BINARY` names one: see README.md. */
private val CLI_BINARY: String? = System.getenv("DRIVINE_CLI_BINARY")?.ifBlank { null }

private fun runBinary(binary: String, args: List<String>, env: Map<String, String>, stdin: String?, dir: File?): CliRun {
    val out = File.createTempFile("drivine-out-", ".txt")
    val err = File.createTempFile("drivine-err-", ".txt")
    try {
        val builder = ProcessBuilder(listOf(binary) + args).directory(dir).redirectOutput(out).redirectError(err)
        builder.environment().apply { clear(); putAll(env) }
        val process = builder.start()
        // Closed, so a run given no stdin reads an empty one, as from a pipe with nothing in it.
        process.outputStream.use { it.write(stdin.orEmpty().toByteArray(Charsets.UTF_8)) }
        if (!process.waitFor(RUN_MINUTES, TimeUnit.MINUTES)) {
            process.destroyForcibly()
            fail("$binary ${args.joinToString(" ")} ran past $RUN_MINUTES minutes")
        }
        return CliRun(process.exitValue(), out.readText(Charsets.UTF_8), err.readText(Charsets.UTF_8))
    } finally {
        out.delete()
        err.delete()
    }
}

/**
 * The contract's cases, `cli.yaml` (the spec's `cli/cli.yaml`, copied with the spec by scripts/sync-cypher-spec.sh), run
 * against one [store] at [address], in process, as the contract's README says a runner runs them ("Cases"). The store's
 * credentials go in `DRIVINE_USER` and `DRIVINE_PASSWORD` unless a case gives those itself.
 *
 * A case that needs what this build doesn't have yet is skipped, with why: [skipped] says which.
 */
class CliCases(
    private val store: String,
    private val address: String,
    private val user: String? = null,
    private val password: String? = null,
    /**
     * Whether the graph is emptied before each case, and its indexes and constraints dropped. Where it isn't, each case
     * runs on a store of its own, a SQLite file that [fresh] gives, so that a case's `before` runs and its own share it.
     */
    private val clears: Boolean = true,
    /** A new store's address, for each case where the graph isn't emptied: see [clears]. */
    private val fresh: (() -> String)? = null,
) {

    fun tests(): List<DynamicTest> = cases().map { case ->
        DynamicTest.dynamicTest(case["name"] as String) {
            skipped(case)?.let { assumeTrue(false, it) }
            check(case)
        }
    }

    /**
     * Why [case] isn't run here, or null where it is. A case is run where it needs only what this build has: statements
     * given as the argument, with `-c`, in a `-f` file or on stdin, the commands `:exit` and `:quit`, a command the
     * contract doesn't have, `--continue`, the address, the user, `--type`, `--database`, `--graph`, profiles and the formats.
     */
    fun skipped(case: Map<String, Any?>): String? {
        val args = args(case)
        val env = (case["env"] as Map<*, *>?).orEmpty()
        // A flag of the contract's that this build doesn't take yet, in the case's run or a before run.
        val later = (args + before(case).flatten()).firstOrNull { it in Args.LATER }
        return when {
            case["mode"] == "cypher-shell" -> "the cypher-shell mode is liberation-data/drivine4j#720's"
            case["store"] != false && !runsOn(case) -> "not a case for $store"
            (case["os"] as List<*>?)?.contains(os()) == false -> "not a case for ${os()}"
            commands(case, args).isNotEmpty() -> "${commands(case, args).first()} comes later"
            later != null -> "$later comes later"
            else -> null
        }
    }

    private fun check(case: Map<String, Any?>) {
        val address = if (clears) address else fresh?.invoke() ?: address
        if (clears && case["store"] != false) {
            val cleared = runCli(listOf("-a", address, "MATCH (n) DETACH DELETE n"), credentials())
            assertEquals(0, cleared.exit, "emptying the graph: ${cleared.stderr}")
            StoreSchema.drop(address, credentials())
        }
        val args = (if (case["store"] == false) emptyList() else listOf("-a", address)) + args(case)
        val env = if (case["store"] == false) mutableMapOf() else credentials()
        // HOME another empty directory, as the contract's runner gives it, so no .drivine.yml of the user's is read. Set
        // before the case's variables, so a case that gives HOME as null runs with it unset.
        val home = Files.createTempDirectory("drivine-home-").toFile()
        env["HOME"] = home.path
        (case["env"] as Map<*, *>?)?.forEach { (name, value) ->
            if (value == null) env.remove(name as String) else env[name as String] = substituted(value as String)
        }
        // Each case in an empty working directory of its own, with its files written there.
        val dir = Files.createTempDirectory("drivine-case-").toFile()
        files(case).forEach { (name, file) ->
            // `$user` and `$password` stand for the store's in a file's text too, as the contract says.
            val written = File(dir, name).also { it.writeText(substituted(file.first), Charsets.UTF_8) }
            Files.setPosixFilePermissions(written.toPath(), PosixFilePermissions.fromString(permissions(file.second ?: "644")))
        }
        val name = case["name"]
        val written = HashMap<String, String?>()
        val run = try {
            // The case's before runs, which seed the store it reads, each with what the case's own run has but stdin.
            before(case).forEachIndexed { i, before ->
                val seeded = runCli((if (case["store"] == false) emptyList() else listOf("-a", address)) + before, env, null, dir)
                assertEquals(0, seeded.exit, "$name: before run ${i + 1}, $before (stdout: ${seeded.stdout}, stderr: ${seeded.stderr})")
            }
            runCli(args, env, case["stdin"] as String?, dir).also {
                writtenFiles(case).keys.forEach { file -> written[file] = File(dir, file).takeIf { it.isFile }?.readText(Charsets.UTF_8) }
            }
        } finally {
            dir.deleteRecursively()
            home.deleteRecursively()
        }
        // table's timing line varies from run to run, so it's taken out before stdout is compared, as the contract says.
        // Taken out of the text as it is, so a value's own \r, as csv writes it, isn't read as a line's end.
        val stdout = TIMING.replace(run.stdout, "")
        (case["stdout"] as String?)?.let { assertEquals(it, stdout, "$name: stdout (stderr: ${run.stderr})") }
        (case["stdoutLines"] as List<*>?)?.let { patterns -> matchLines(patterns.map { Regex(it as String) }, run.stdout, name) }
        (case["stderr"] as String?)?.let { assertTrue(it in run.stderr, "$name: stderr is ${run.stderr}, not holding $it") }
        assertEquals(case["exit"], run.exit, "$name: the exit code (stdout: ${run.stdout}, stderr: ${run.stderr})")
        writtenFiles(case).forEach { (file, text) -> assertEquals(text, written[file], "$name: the file $file the run left (stderr: ${run.stderr})") }
    }

    /** [case]'s `before` runs, each its arguments, `$user` and `$password` substituted. */
    private fun before(case: Map<String, Any?>): List<List<String>> =
        (case["before"] as List<*>?).orEmpty().map { run -> (run as List<*>).map { substituted(it as String) } }

    /** [case]'s `written` files, by name: the text each must be once the run has ended. */
    private fun writtenFiles(case: Map<String, Any?>): Map<String, String> =
        (case["written"] as Map<*, *>?).orEmpty().entries.associate { (file, text) -> file as String to text as String }

    /** Each pattern found in a line after the one the pattern before it was found in. */
    private fun matchLines(patterns: List<Regex>, stdout: String, name: Any?) {
        val lines = stdout.split('\n')
        var at = 0
        patterns.forEach { pattern ->
            while (at < lines.size && !pattern.containsMatchIn(lines[at])) at++
            if (at == lines.size) fail("$name: no line of stdout after the last matched matches $pattern: $stdout")
            at++
        }
    }

    private fun credentials(): MutableMap<String, String> = buildMap {
        user?.let { put(Invocation.ENV_USER, it) }
        password?.let { put(Invocation.ENV_PASSWORD, it) }
    }.toMutableMap()

    private fun args(case: Map<String, Any?>): List<String> = (case["args"] as List<*>).map { substituted(it as String) }

    private fun substituted(text: String) = text.replace("\$user", user.orEmpty()).replace("\$password", password.orEmpty())

    private fun runsOn(case: Map<String, Any?>): Boolean {
        fun stores(key: String) = (case[key] as List<*>?)?.flatMap { GROUPS[it] ?: listOf(it) }
        return stores("only")?.contains(store) != false && stores("except")?.contains(store) != true
    }

    /** [case]'s files, by name: each its text and its mode, in octal, where it gives one. */
    private fun files(case: Map<String, Any?>): Map<String, Pair<String, String?>> =
        (case["files"] as Map<*, *>?).orEmpty().entries.associate { (name, file) ->
            name as String to when (file) {
                is Map<*, *> -> file["text"] as String to file["mode"] as String?
                else -> file as String to null
            }
        }

    /** The commands, by their names, that [case]'s statements hold, of the contract's that this build doesn't run yet. */
    private fun commands(case: Map<String, Any?>, args: List<String>): List<String> {
        val texts = buildList {
            (listOf(args) + before(case)).forEach { run ->
                try {
                    (Args.parse(run) as? Parsed.Run)?.invocation?.inputs?.let(::addAll)
                } catch (e: BadInvocation) {
                    // Refused before anything runs: no command of it would.
                }
            }
            (case["stdin"] as String?)?.let(::add)
            files(case).values.forEach { add(it.first) }
        }
        return texts.flatMap { text -> Statements(StringReader(text)).asSequence().filterIsInstance<Input.Command>().toList() }
            .map { it.name }
            .filter { it in Session.LATER }
    }

    /** An octal mode, as `644`, as the POSIX permissions it gives, as `rw-r--r--`. */
    private fun permissions(octal: String): String = octal.takeLast(3).map { digit ->
        val n = digit.digitToInt(8)
        "${if (n and 4 != 0) 'r' else '-'}${if (n and 2 != 0) 'w' else '-'}${if (n and 1 != 0) 'x' else '-'}"
    }.joinToString("")

    companion object {
        /** `table`'s timing line, as the contract's "Output" gives it. */
        private val TIMING = Regex("(?m)^ready to start consuming query after \\d+ ms, results consumed after another \\d+ ms\n")

        private val GROUPS = mapOf("graph" to listOf("neo4j", "memgraph", "falkordb"), "sql" to listOf("postgres", "oracle", "sqlite"))

        @Suppress("UNCHECKED_CAST")
        fun cases(): List<Map<String, Any?>> {
            val text = CliCases::class.java.getResource("/cli/cli.yaml")!!.readText()
            return (ObjectMapper(YAMLFactory()).readValue(text, Map::class.java)["cases"] as List<Map<String, Any?>>)
        }

        private fun os(): String = System.getProperty("os.name").lowercase().let {
            when {
                "mac" in it -> "macos"
                "win" in it -> "windows"
                else -> "linux"
            }
        }
    }
}
