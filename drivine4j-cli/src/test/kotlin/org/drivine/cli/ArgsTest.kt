package org.drivine.cli

import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class ArgsTest {

    private fun run(vararg args: String): Invocation = (Args.parse(args.toList()) as Parsed.Run).invocation

    private fun refused(vararg args: String): String = assertFailsWith<BadInvocation> { Args.parse(args.toList()) }.message!!

    @Test
    fun `reads the address, the statement, the user, the type and the format`() {
        assertEquals(
            Invocation(address = "bolt://h:1", inputs = listOf("RETURN 1"), user = "neo", type = StoreType.MEMGRAPH, format = Format.JSON, formatGiven = true),
            run("-a", "bolt://h:1", "--user", "neo", "--type", "memgraph", "--format", "json", "RETURN 1"),
        )
        assertEquals(Invocation(address = "x", inputs = listOf("RETURN 2"), user = "u"), run("--address", "x", "-c", "RETURN 2", "--username", "u"))
        assertEquals(Invocation(user = "u", format = Format.PLAIN, formatGiven = true), run("-u", "u", "--format=plain"))
    }

    @Test
    fun `reads --export, --export-where and -o, and refuses an empty predicate or file`() {
        assertEquals(
            Invocation(export = true, exportWhere = "n.x = 1", output = "out.cypher"),
            run("--export", "--export-where", "n.x = 1", "-o", "out.cypher"),
        )
        assertEquals(Invocation(export = true, output = "o.cypher"), run("--export", "--output=o.cypher"))
        assertTrue("--export-where" in refused("--export", "--export-where", " "))
        assertTrue("-o" in refused("--export", "-o", ""))
        assertTrue("--export" in refused("--export=yes"))
    }

    @Test
    fun `--export runs no statement, so refuses one and the flags of a run of statements, before it connects`() {
        fun refusedAt(vararg args: String) = assertFailsWith<BadInvocation> { run(*args).check(mapOf(Invocation.ENV_ADDRESS to "bolt://localhost:1")) }.message!!
        assertTrue("--export" in refusedAt("--export", "RETURN 1"))
        assertTrue("--export" in refusedAt("--export", "-c", "RETURN 1"))
        val dir = kotlin.io.path.createTempDirectory("drivine-args-").toFile()
        try {
            java.io.File(dir, "f.cypher").writeText("RETURN 1;\n")
            fun refusedIn(vararg args: String) = assertFailsWith<BadInvocation> { run(*args).check(mapOf(Invocation.ENV_ADDRESS to "bolt://localhost:1"), dir) }.message!!
            assertTrue("--export" in refusedIn("--export", "-f", "f.cypher"))
            // An -o that names a directory can't be made or replaced as a file.
            assertTrue("-o ." in refusedIn("--export", "-o", "."))
        } finally {
            dir.deleteRecursively()
        }
        assertTrue("--explain" in refusedAt("--export", "--explain"))
        assertTrue("-o" in refusedAt("-o", "out.cypher"))
        assertEquals(Export(null, null), run("--export", "-P", "x => 1").check(mapOf(Invocation.ENV_ADDRESS to "bolt://localhost:1")).export)
        assertEquals("drivine: --format can't be given with --export, which always writes Cypher text.", refusedAt("--export", "--format", "auto"))
        assertEquals("drivine: --continue can't be given with --export, which runs no statements.", refusedAt("--export", "--continue"))
        assertTrue("--explain" in refusedAt("--export", "--explain=plan"))
        assertTrue("--export-where" in refusedAt("--export-where", "n.x = 1"))
        assertTrue("-o" in refusedAt("-o", "out.cypher", "RETURN 1"))
        assertTrue("missing/out.cypher" in refusedAt("--export", "-o", "missing/out.cypher"))
        val plan = run("--export", "--export-where", "n.x = 1").check(mapOf(Invocation.ENV_ADDRESS to "bolt://localhost:1"), stdinTerminal = true)
        assertEquals(Source.None, plan.source)
        assertEquals(Export("n.x = 1", null), plan.export)
    }

    @Test
    fun `a later -a or -u replaces an earlier one, and each statement is an input`() {
        assertEquals(Invocation(address = "b", user = "y", inputs = listOf("RETURN 1", "RETURN 2")), run("-a", "a", "-u", "x", "-a", "b", "-u", "y", "RETURN 1", "-c", "RETURN 2"))
    }

    @Test
    fun `help and version end the run, before anything after them is read`() {
        assertEquals(Parsed.Help, Args.parse(listOf("-h", "--nope")))
        assertEquals(Parsed.Help, Args.parse(listOf("RETURN 1", "--help")))
        assertEquals(Parsed.Version, Args.parse(listOf("-v")))
        assertEquals(Parsed.Version, Args.parse(listOf("--version", "-p")))
    }

    @Test
    fun `the first flag that ends the run ends it`() {
        assertTrue("--nope" in refused("--nope", "-p", "x"))
        assertEquals(Args.PASSWORD_REFUSED, refused("-p", "x", "--nope"))
        assertTrue("--nope" in refused("--format", "json", "--nope", "--help"))
    }

    @Test
    fun `a password on the command line is refused with the contract's line`() {
        assertEquals(Args.PASSWORD_REFUSED, refused("-u", "x", "-p", "y", "RETURN 1"))
        assertEquals(Args.PASSWORD_REFUSED, refused("--password", "y"))
        assertEquals(Args.PASSWORD_REFUSED, refused("--password=y"))
        // Attached, as getopt and cypher-shell read -psecret, it is refused as -p, and the password isn't printed back.
        assertEquals(Args.PASSWORD_REFUSED, refused("-psecret", "RETURN 1"))
        assertEquals(Args.PASSWORD_REFUSED, refused("--passwordsecret", "RETURN 1"))
        // An unknown flag is named, never what follows it, and a value that isn't a word isn't printed back.
        assertTrue("secret" !in refused("-xpostgresql://u:secret@h/db", "RETURN 1"))
        assertTrue("secret" !in refused("--addresses=postgresql://u:secret@h/db", "RETURN 1"))
        assertTrue("secret" !in refused("--type", "postgresql://u:secret@h/db", "RETURN 1"))
        assertTrue("secret" !in refused("--format", "postgresql://u:secret@h/db", "RETURN 1"))
        assertEquals("drivine: unknown flag -x; see --help", refused("-xpostgresql://u:secret@h/db", "RETURN 1"))
        // -a with its value attached isn't read, and its address, password and all, isn't printed back.
        for (attached in listOf("-apostgresql://u:secret@h/db", "-a=postgresql://u:secret@h/db")) {
            assertEquals("drivine: give -a's value as the next argument, as in -a VALUE; see --help", refused(attached, "RETURN 1"))
        }
        assertEquals(
            "drivine: a password on the command line shows in ps and in your shell history; use DRIVINE_PASSWORD, a profile or the prompt.",
            Args.PASSWORD_REFUSED,
        )
    }

    @Test
    fun `an unknown flag, or one of the contract's that comes later, is named`() {
        assertTrue("--change-password" in refused("--change-password"))
        assertTrue("--log" in refused("--log", "debug"))
        assertTrue("comes later" in refused("--idle-timeout", "1m"))
        // The export's flags, liberation-data/drivine4j#710, in each form a value can take: named as themselves.
        listOf(
            listOf("--export") to "--export",
            listOf("--export-where", "n.x = 1") to "--export-where",
            listOf("--export-where=n.x = 1") to "--export-where",
            listOf("-o", "export.cypher") to "-o",
            listOf("-oexport.cypher") to "-o",
            listOf("--output", "export.cypher") to "--output",
            listOf("--output=export.cypher") to "--output",
        ).forEach { (args, flag) ->
            assertEquals("drivine: $flag comes later, and this build doesn't take it; see --help", refused(*args.toTypedArray()))
        }
    }

    @Test
    fun `table's sample and wrap are taken, by the next argument or after an equals sign, and default to 1000 and true`() {
        assertEquals(Table(), run("RETURN 1").table)
        assertEquals(Table(sampleRows = 10, wrap = false), run("--sample-rows", "10", "--wrap", "false", "RETURN 1").table)
        assertEquals(Table(sampleRows = 1, wrap = true), run("--sample-rows=1", "--wrap=true", "RETURN 1").table)
        // A whole number past an Int's range is one too: it samples every row there can be.
        assertEquals(Table(sampleRows = Int.MAX_VALUE), run("--sample-rows", "99999999999", "RETURN 1").table)
    }

    @Test
    fun `a flag's missing or bad value is refused`() {
        assertTrue("-a needs a value" in refused("-a"))
        assertTrue("-c needs a value" in refused("RETURN 1", "-c"))
        assertTrue("xml" in refused("--format", "xml"))
        assertTrue("verbose" in refused("--format", "verbose"))
        assertTrue("give auto, table, plain, json or csv" in refused("--format", "xml"))
        // table's own flags: a whole number of rows, 1 or more, and true or false; a value that isn't a plain word isn't echoed.
        for (bad in listOf("0", "-1", "x", "1.5", "00", "١٢", "")) {
            assertEquals("drivine: --sample-rows ${Args.shownValue(bad)} isn't a number of rows: give a whole number, 1 or more", refused("--sample-rows", bad))
        }
        assertEquals("drivine: --sample-rows that value isn't a number of rows: give a whole number, 1 or more", refused("--sample-rows", "s3cr3t!"))
        assertEquals("drivine: --sample-rows that value isn't a number of rows: give a whole number, 1 or more", refused("--sample-rows=s3cr3t!"))
        assertEquals("drivine: --wrap that value isn't one: give true or false", refused("--wrap", "s3cr3t!"))
        assertEquals("drivine: --wrap that value isn't one: give true or false", refused("--wrap=s3cr3t!"))
        assertEquals("drivine: --wrap maybe isn't one: give true or false", refused("--wrap", "maybe"))
        assertEquals("drivine: --wrap TRUE isn't one: give true or false", refused("--wrap", "TRUE"))
        assertEquals("drivine: --sample-rows needs a value; see --help", refused("--sample-rows"))
        assertTrue("isn't a store" in refused("--type", "neptune"))
        assertTrue("takes no value" in refused("--help=yes"))
        // A short flag with something attached is named as itself, not as an unknown flag.
        assertEquals("drivine: -v takes no value; see --help", refused("-vx"))
        assertEquals("drivine: -h takes no value; see --help", refused("-h=x"))
        assertEquals("drivine: --continue takes no value; see --help", refused("--continue=yes"))
        assertEquals("drivine: -f needs a value; see --help", refused("-f"))
    }

    @Test
    fun `history is a file, in-memory or disable, after a space or an equals sign, and the default where it isn't given`() {
        assertEquals(null, run().history)
        assertEquals(History.File("/tmp/h"), run("--history", "/tmp/h").history)
        assertEquals(History.InMemory, run("--history=in-memory").history)
        assertEquals(History.Disabled, run("--history", "disable").history)
        assertTrue("--history needs" in refused("--history", ""))
        assertTrue("--history needs a value" in refused("--history"))
        val env = mapOf("DRIVINE_ADDRESS" to "sqlite::memory:")
        assertEquals(History.InMemory, run("--history", "in-memory").check(env, stdinTerminal = true).history)
    }

    @Test
    fun `after the flags, two inputs, a file that can't be read and no address are refused in that order`() {
        fun refusedAfter(vararg args: String, terminal: Boolean = false) =
            assertFailsWith<BadInvocation> { run(*args).check(emptyMap(), stdinTerminal = terminal) }.message!!
        assertTrue("not two" in refusedAfter("RETURN 1", "RETURN 2"))
        assertTrue("not two" in refusedAfter("-c", "RETURN 1", "-f", "x.cypher"))
        assertTrue("not two" in refusedAfter("-f", "x.cypher", "-f", "y.cypher"))
        // A file that can't be read is checked before the address: nothing could run.
        assertEquals("drivine: can't read -f nope.cypher: no such file, or not one this user can read", refusedAfter("-f", "nope.cypher"))
        assertTrue("DRIVINE_ADDRESS" in refusedAfter("RETURN 1"))
    }

    @Test
    fun `the statements are the text's, a file's, or stdin's where none is given, or the REPL's where it's a terminal`() {
        val env = mapOf("DRIVINE_ADDRESS" to "sqlite::memory:")
        assertEquals(Source.Text("RETURN 1"), run("RETURN 1").check(env).source)
        assertEquals(Source.Text("RETURN 2"), run("-c", "RETURN 2").check(env).source)
        val dir = kotlin.io.path.createTempDirectory("drivine-args-").toFile()
        try {
            java.io.File(dir, "a.cypher").writeText("RETURN 1;")
            assertEquals(Source.File(java.io.File(dir, "a.cypher")), run("-f", "a.cypher").check(env, dir).source)
            assertEquals(Source.File(java.io.File(dir, "a.cypher")), run("--file=a.cypher").check(env, dir).source)
            // A directory is no file to read.
            assertFailsWith<BadInvocation> { run("-f", ".").check(env, dir) }
        } finally {
            dir.deleteRecursively()
        }
        assertEquals(Source.Stdin, run().check(env).source)
        assertEquals(Source.Stdin, run("--non-interactive").check(env, stdinTerminal = true).source)
        // No input on a terminal is the REPL's.
        assertEquals(Source.Repl, run().check(env, stdinTerminal = true).source)
        assertEquals(Source.Text("RETURN 1"), run("RETURN 1").check(env, stdinTerminal = true).source)
        assertEquals(true, run("--continue", "RETURN 1").check(env).continueOnFailure)
    }

    @Test
    fun `the address is -a's, then DRIVINE_ADDRESS's`() {
        val env = mapOf("DRIVINE_ADDRESS" to "sqlite:env.db")
        assertEquals("env.db", run("RETURN 1").check(env).address.database)
        assertEquals("flag.db", run("-a", "sqlite:flag.db", "RETURN 1").check(env).address.database)
    }

    @Test
    fun `the user is -u's, then the address's, then DRIVINE_USER's, and the password DRIVINE_PASSWORD's, then the address's`() {
        val env = mapOf("DRIVINE_USER" to "env", "DRIVINE_PASSWORD" to "secret")
        assertEquals("flag", run("-u", "flag", "-a", "postgresql://addr@h/db", "RETURN 1").check(env).user)
        assertEquals("addr", run("-a", "postgresql://addr@h/db", "RETURN 1").check(env).user)
        assertEquals("env", run("-a", "postgresql://h/db", "RETURN 1").check(env).user)
        assertEquals("secret", run("-a", "postgresql://h/db", "RETURN 1").check(env).password)

        val kept = mapOf("DRIVINE_ADDRESS" to "postgresql://addr:kept@h/db")
        assertEquals("kept", run("RETURN 1").check(kept).password)
        assertEquals("secret", run("RETURN 1").check(kept + ("DRIVINE_PASSWORD" to "secret")).password)
    }

    @Test
    fun `each -P is kept in order, attached or after a long flag's equals sign, and neither a bad one's refusal nor the plan prints its expression`() {
        val parameters = run("-P", "a => 1", "-Pb=2", "--param={c: 3}", "RETURN 1").parameters
        assertEquals(listOf(Assignment.Named("a", "1"), Assignment.Named("b", "2"), Assignment.Map("{c: 3}")), parameters)
        assertEquals("drivine: -P takes NAME => EXPRESSION, NAME=EXPRESSION or a map, {NAME: EXPRESSION}; see --help", refused("-P", "secret"))
        val plan = run("-a", "sqlite::memory:", "-P", "pw => 'secret'", "-P", "{key: 'secret'}", "RETURN 1").check(emptyMap())
        assertTrue("secret" !in plan.toString(), plan.toString())
    }

    @Test
    fun `an address on the command line that holds a password is refused as -p is`() {
        assertEquals(Args.PASSWORD_REFUSED, assertFailsWith<BadInvocation> { run("-a", "postgresql://u:secret@localhost:1/db", "RETURN 1").check(emptyMap()) }.message)
    }

    @Test
    fun `every format of the contract is taken`() {
        val env = mapOf("DRIVINE_ADDRESS" to "sqlite::memory:")
        Format.entries.forEach { format -> assertEquals(format, run("--format", format.flag, "RETURN 1").check(env).format, format.flag) }
    }

    @Test
    fun `--explain takes sql or plan after =, and is taken on every store`() {
        val env = mapOf("DRIVINE_ADDRESS" to "sqlite::memory:")
        assertEquals(Explain.SQL, run("--explain", "RETURN 1").check(env).explain)
        assertEquals(Explain.SQL, run("--explain=sql", "RETURN 1").check(env).explain)
        assertEquals(Explain.PLAN, run("--explain=plan", "RETURN 1").check(env).explain)
        listOf("neo4j://h:7687", "memgraph://h:7687", "falkordb://h:6379").forEach { address ->
            assertEquals(Explain.SQL, run("--explain", "-a", address, "RETURN 1").check(emptyMap()).explain, address)
        }
        assertEquals("drivine: --explain=yes isn't one: give --explain, --explain=sql or --explain=plan", refused("--explain=yes"))
        // A value that isn't a word isn't printed back.
        assertTrue("secret" !in refused("--explain=postgresql://u:secret@h/db"))
        // `--explain plan` reads plan as the statement, not as --explain's value.
        assertEquals(listOf("plan"), run("--explain", "plan").inputs)
    }
}
