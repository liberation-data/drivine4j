package org.drivine.cypher.store.ddl

import org.drivine.cypher.CompilerException
import org.drivine.cypher.api.Compiled
import org.drivine.cypher.api.CypherCompiler
import org.drivine.cypher.api.GraphOptions
import org.drivine.cypher.api.Refusal
import org.drivine.cypher.api.Store
import org.drivine.cypher.json.CypherJson
import org.drivine.cypher.json.JsonNode
import org.drivine.cypher.json.ObjectNode
import org.drivine.cypher.json.Sha256
import org.drivine.cypher.number.oracleFile
import org.drivine.cypher.number.target
import org.drivine.schema.ConstraintSpec
import org.drivine.schema.FalkorDbVectorOptions
import org.drivine.schema.FullTextIndexSpec
import org.drivine.schema.Neo4jVectorOptions
import org.drivine.schema.RangeIndexSpec
import org.drivine.schema.SchemaItemKind
import org.drivine.schema.SchemaItemSpec
import org.drivine.schema.SimilarityFunction
import org.drivine.schema.TextIndexSpec
import org.drivine.schema.UniquenessConstraintSpec
import org.drivine.schema.VectorIndexSpec
import org.drivine.schema.made
import org.drivine.cypher.store.IdSql
import org.drivine.cypher.store.LowerCopies
import org.drivine.cypher.store.PostgresSql
import org.drivine.cypher.store.ValueLayout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * The spec's `store.yaml`, the store layout's DDL, against the module's generators (`store.ddl`) and the compiler, on each
 * target: the JVM writes it as JSON with its answers (`./gradlew jvmOracle`, `store.json`), as the other targets read no YAML.
 *
 * - each generator gives the statements `store.yaml` holds, as drivine4j gave them: the tables and the probe, each case's
 *   index or constraint made and dropped, the catalog's statements, and the graph-name refusals;
 * - [SqlStoreDdl.objectName] gives each name `store.yaml` holds: Java's `String.hashCode`, written out, on every target;
 * - each case's read, compiled on each SQL store, tests the expressions the case's index is made over where a planner
 *   reads an index by them: a conjunct of its `WHERE`, or the left side of a conjunct's `=`.
 */
class StoreDdlTest {

    private val store: JsonNode = CypherJson.readTree(oracleFile("store.json"))

    private val graph = store["graph"]!!.textValue()!!

    private val postgres = PostgresDdl(graph)
    private val oracle = OracleDdl(graph)
    private val sqlite = SqliteDdl(graph)

    private val stores: Map<String, StoreDdl> = linkedMapOf(
        "postgres" to postgres,
        "oracle" to oracle,
        "sqlite" to sqlite,
        "neo4j" to Neo4jDdl,
        "memgraph" to MemgraphDdl(),
        "falkordb" to FalkorDbDdl,
    )

    /** What a SQL store's create begins with, which `store.yaml` leaves out of each case: the statements that make the store. */
    private val tables: Map<String, List<String>> = mapOf(
        "postgres" to listOf(postgres.ensuring),
        "oracle" to listOf(oracle.ensuring),
        "sqlite" to sqlite.ddl,
    )

    /**
     * The generated functions' pins (`store.yaml`'s `generated`): what each marker stands for, by its digest; the Postgres DDL's
     * digest at its [PostgresDdl.VERSION], which must change with it; and each Oracle function's version comment. A store made
     * before runs the DDL again on Postgres only when [PostgresDdl.VERSION] changes, and on Oracle makes a function again only
     * when its version does, so a body changed without them reaches no store made before (#251, drivine4j#418).
     */
    @Test
    fun theGeneratedFunctionsAreTheFormsTheirDigestsPinAndChangeOnlyWithTheirStoresVersions() {
        val generated = store["generated"]!!
        val bump = "On Postgres, bump PostgresDdl.VERSION (now ${PostgresDdl.VERSION}) so a store made before runs the DDL again, " +
            "and pin its digest in store.yaml's generated.postgresVersions; on Oracle a function's version comment (-- drivine:<hash>) " +
            "is its version and changes with its body: pin each in generated.oracleVersions. Then pin the new digests in generated.digests."
        GeneratedFunctions.FORMS.forEach { form ->
            assertEquals(generated["digests"]!![form]?.textValue(), GeneratedFunctions.digest(form, graph), "The generated function's $form form changed. $bump")
        }
        val postgresDigest = GeneratedFunctions.hex(postgres.ddl.joinToString("\u0000"))
        val pinned = generated["postgresVersions"]!![PostgresDdl.VERSION]?.textValue()
            ?: fail("store.yaml's generated.postgresVersions pins no digest for ${PostgresDdl.VERSION}: pin $postgresDigest.")
        assertEquals(pinned, postgresDigest, "The Postgres DDL changed, and PostgresDdl.VERSION didn't: a store made at ${PostgresDdl.VERSION} would keep the old. Bump the token. $bump")
        val versions = generated["oracleVersions"]!!
        oracle.versions.forEach { (function, version) ->
            assertEquals(versions[function]?.textValue(), version, "The Oracle function $function changed: its version is now $version. $bump")
        }
        assertEquals(versions.size(), oracle.versions.size, "store.yaml's generated.oracleVersions pins a function the store no longer keeps. $bump")
        // A marker stands for what the store's block sends, byte for byte.
        assertTrue(GeneratedFunctions.text("postgresEnsuring", graph) in postgres.ensuring)
        assertTrue(GeneratedFunctions.text("oracleClob", graph) in oracle.ensuring)
        assertTrue(GeneratedFunctions.text("postgres", graph) in postgres.ddl && GeneratedFunctions.text("oracle", graph) in oracle.functions)
        // The block's form is the function's, its lines indented within it.
        assertEquals(
            GeneratedFunctions.text("postgres", graph).lines().map(String::trim), GeneratedFunctions.text("postgresEnsuring", graph).lines().map(String::trim),
        )
    }

    /** [GeneratedFunctions.marked] writes each statement the module makes as `store.yaml` holds it: the clob form before the text it quotes. */
    @Test
    fun eachGeneratedFunctionIsMarkedAsStoreYamlHoldsIt() {
        val tables = store["tables"]!!
        val held = listOf(tables["postgres"]!!["ensuring"]!!, tables["oracle"]!!["ensuring"]!!) + tables["postgres"]!!["ddl"]!!.toList() +
            tables["oracle"]!!["functions"]!!.toList()
        val made = listOf(postgres.ensuring, oracle.ensuring) + postgres.ddl + oracle.functions
        assertEquals(held.map { it.textValue()!! }, made.map { GeneratedFunctions.marked(it, graph) })
    }

    /**
     * The Postgres function a sort of a list of a kind left open calls is the compiler's own query of it, so the two can't drift,
     * declared cheap and parallel safe; and a compiled sort calls it, with no subquery of the list's items written out, which the
     * planner costs on every row (#284).
     */
    @Test
    fun theListKeyFunctionIsTheCompilersQueryAndASortCallsIt() {
        val name = PostgresDdl.listKeyName(graph)
        val made = postgres.ddl.single { it.startsWith("CREATE OR REPLACE FUNCTION $name(") }
        val head = "CREATE OR REPLACE FUNCTION $name(cy_list jsonb) RETURNS text LANGUAGE sql IMMUTABLE PARALLEL SAFE COST 5 AS '"
        assertTrue(made.startsWith(head) && made.endsWith("'"), made.take(200))
        val compiler = org.drivine.cypher.sql.PostgresCypherCompiler(graph)
        assertEquals(compiler.flatListKeyBody("cy_list"), made.substring(head.length, made.length - 1).replace("''", "'"))
        assertEquals(postgres.listKey, name)

        val sql = compiler.compile("MATCH (n:Person) RETURN n.name ORDER BY n.name DESC LIMIT 100").sql
        assertTrue("$name(" in sql, sql)
        assertTrue("jsonb_array_elements(" !in sql, sql)
    }

    /**
     * Oracle keeps a function's text from `FUNCTION` on, so the version comment ends its first line in `user_source`, outside
     * any literal, and [OracleDdl.ensuring] makes again each function whose line 1 lacks it (#251).
     */
    @Test
    fun eachOracleFunctionsFirstLineEndsWithTheVersionEnsuringLooksFor() {
        oracle.versions.entries.zip(oracle.functions).forEach { (entry, function) ->
            val (name, version) = entry
            val first = function.lines().first()
            assertTrue(first.startsWith("CREATE OR REPLACE FUNCTION $name(") && first.endsWith(" ${OracleDdl.VERSION_MARK}$version"), first)
            assertEquals(0, first.count { it == '\'' } % 2, "$name's version comment is in a literal: $first")
            assertEquals(1, Regex("--").findAll(first).count(), first)
            assertEquals(OracleDdl.version(function.replace(" ${OracleDdl.VERSION_MARK}$version\n", "\n").removePrefix("CREATE OR REPLACE ")), version, name)
            assertTrue(
                "o.object_name = '${name.uppercase()}' AND o.status = 'VALID' AND EXISTS (SELECT 1 FROM user_source s WHERE s.name = o.object_name " +
                    "AND s.type = 'FUNCTION' AND s.line = 1 AND INSTR(s.text, '${OracleDdl.VERSION_MARK}$version') > 0);" in oracle.ensuring,
                name,
            )
        }
    }

    /** [org.drivine.cypher.store.OracleSql.clob]: a text that fits one literal is one, a longer one pieces each well within a PL/SQL literal's 32,767 bytes. */
    @Test
    fun aClobLiteralIsInPiecesAPlSqlLiteralHolds() {
        val clob = org.drivine.cypher.store.OracleSql::clob
        assertEquals("'${"a".repeat(8_000)}'", clob("a".repeat(8_000)))
        assertEquals("TO_CLOB('${"a".repeat(8_000)}') || TO_CLOB('a')", clob("a".repeat(8_001)))
        // Quotes doubled within each piece, and a character of three bytes, still within the limit; the pieces put together are the text.
        for (text in listOf("'".repeat(16_001), "€'".repeat(8_001))) {
            val pieces = clob(text).removePrefix("TO_CLOB('").removeSuffix("')").split("') || TO_CLOB('")
            assertEquals(3, pieces.size)
            assertTrue(pieces.all { it.encodeToByteArray().size + 2 <= 32_767 })
            assertEquals(text, pieces.joinToString("") { it.replace("''", "'") })
        }
    }

    @Test
    fun tablesAndProbeAreDrivine4js() {
        val tables = store["tables"]!!
        // A generated function is held by its marker, which the module expands (GeneratedFunctions).
        fun expanded(node: JsonNode) = GeneratedFunctions.expand(node.textValue()!!)
        assertEquals(tables["postgres"]!!["ddl"]!!.map(::expanded), postgres.ddl, "postgres ddl")
        assertEquals(expanded(tables["postgres"]!!["ensuring"]!!), postgres.ensuring, "postgres ensuring")
        assertEquals(tables["oracle"]!!["ddl"]!!.map(::expanded), oracle.ddl, "oracle ddl")
        assertEquals(tables["oracle"]!!["functions"]!!.map(::expanded), oracle.functions, "oracle functions")
        assertEquals(expanded(tables["oracle"]!!["ensuring"]!!), oracle.ensuring, "oracle ensuring")
        assertEquals(texts(tables["sqlite"]!!["ddl"]!!), sqlite.ddl, "sqlite ddl")
        assertEquals(tables["sqlite"]!!["made"]!!.textValue(), sqlite.made, "sqlite made")
        assertEquals(tables["sqlite"]!!["file"]!!.textValue(), SqliteDdl.FILE, "sqlite file")
    }

    @Test
    fun eachIndexAndConstraintIsMadeAndDroppedAsDrivine4jDid() {
        var checked = 0
        for (case in store["cases"]!!) {
            val name = case["name"]!!.textValue()!!
            val made = spec(case["spec"]!!).made()
            val existing = case["existing"]?.let { CatalogItem(made.kind, made.label, texts(it)) }
            val named = CatalogItem(made.kind, made.label, made.properties, made.effectiveName)
            val unnamed = CatalogItem(made.kind, made.label, made.properties)
            for ((id, ddl) in stores) {
                val expected = case["stores"]!![id] ?: fail("$name: no statements for $id")
                val prefix = tables[id].orEmpty().map { mapOf("text" to it) }
                val create = expected["create"]!!
                assertEquals(
                    if (create.isArray) prefix + statements(create) else refusal(create),
                    attempt { ddl.create(made, existing) },
                    "$name: create on $id",
                )
                assertEquals(expectedOf(expected["drop"]!!), attempt { ddl.drop(named) }, "$name: drop on $id")
                assertEquals(expectedOf(expected["dropUnnamed"] ?: expected["drop"]!!), attempt { ddl.drop(unnamed) }, "$name: drop unnamed on $id")
                // The turn an ensure takes to build it, where the store builds in turns (Postgres, #382; Oracle, drivine4j#777).
                val claim = ddl.buildClaim(made).takeIf { create.isArray }
                assertEquals(expected["claim"]?.textValue(), claim?.take, "$name: claim on $id")
                assertEquals(expected["release"]?.textValue(), claim?.release, "$name: release on $id")
                assertEquals(expected["held"]?.textValue(), claim?.held, "$name: held on $id")
                checked++
            }
            // FalkorDB's refusal of a constraint GRAPH.CONSTRAINT can't make, which a library asks before its create.
            if (made is ConstraintSpec) {
                val refused = case["stores"]!!["falkordb"]!!["constrainable"]?.let(::refusal) ?: emptyList<Any>()
                assertEquals(refused, attempt { FalkorDbDdl.requireConstrainable(made); emptyList() }, "$name: constrainable on falkordb")
            }
        }
        assertTrue(checked > 0, "store.yaml has no cases")
    }

    /**
     * Each SQL store's create is pinned to the form its record says ([SqlStoreDdl.CURRENT_FORM]), with a digest of its
     * statements: SHA-256 of their UTF-8, each after the first behind U+0000. A change to what a create makes changes its
     * digest, and is a new form: [SqlStoreDdl.CURRENT_FORM] goes up, and each case's `form` with it, so a store made in
     * the form before is told apart from one made now (`store.schema`'s `ItemForm`). Each statement is digested as it
     * blocks writes ([StoreDdl.blocking]): how an index is built, online or not, is no part of what it makes, so the same
     * index built online is of the same form.
     */
    @Test
    fun eachSqlStoresCreateIsPinnedToItsFormByItsDigest() {
        var checked = 0
        for (case in store["cases"]!!) {
            val name = case["name"]!!.textValue()!!
            val made = spec(case["spec"]!!).made()
            val existing = case["existing"]?.let { CatalogItem(made.kind, made.label, texts(it)) }
            for (id in listOf("postgres", "oracle", "sqlite")) {
                val expected = case["stores"]!![id]!!
                if (!expected["create"]!!.isArray) {
                    assertTrue(expected["form"] == null && expected["digest"] == null, "$name on $id: a refusal makes no form")
                    continue
                }
                assertEquals(SqlStoreDdl.CURRENT_FORM.toLong(), expected["form"]?.longValue(), "$name on $id: the form it is pinned to")
                val ddl = stores.getValue(id)
                val statements = ddl.create(made, existing).drop(tables.getValue(id).size).map { ((ddl.blocking(it) ?: it) as DdlStatement.Text).statement }
                assertEquals(
                    expected["digest"]?.textValue(), digest(statements),
                    "$name on $id: its create is not the form ${SqlStoreDdl.CURRENT_FORM} it is pinned to. A change to what a create makes is a new form",
                )
                checked++
            }
        }
        assertTrue(checked > 0, "store.yaml pins no form")
    }

    /**
     * drivine-cypher-spec#135 §4: each SQL store's safe recreate of a uniqueness constraint is pinned, with the form its
     * record then says and a digest of its statements (`leftover`, `build`, `swap`, `finish`, then `remade`), as a create is. The
     * index it leaves is the one the create makes, built under another name first and put in its place: the build is the
     * create's unique index under [SqlStoreDdl.temporaryName], without its `IF NOT EXISTS`, and SQLite's swap makes the
     * create's index under its own name, so the form stays the create's.
     */
    @Test
    fun eachSqlStoresUniqueRecreateIsPinnedAndLeavesTheIndexItsCreateMakes() {
        var checked = 0
        for (case in store["cases"]!!) {
            val name = case["name"]!!.textValue()!!
            val made = spec(case["spec"]!!).made()
            for ((id, ddl) in stores) {
                val expected = case["stores"]!![id]!!["recreate"]
                if (made !is ConstraintSpec || ddl !is SqlStoreDdl) {
                    assertEquals(null, expected, "$name on $id: no recreate of its own")
                    continue
                }
                expected ?: fail("$name on $id: its recreate isn't pinned")
                val recreation = ddl.recreation(made)
                fun texts(statements: List<DdlStatement>) = statements.map { (it as DdlStatement.Text).statement }
                // As a create's: how an index is built, online or not, is no part of what it makes (#382).
                fun blocking(statements: List<DdlStatement>) = texts(statements.map { ddl.blocking(it) ?: it })
                assertEquals(texts(expected["leftover"]!!), texts(recreation.leftover), "$name on $id: leftover")
                assertEquals(texts(expected["build"]!!), texts(recreation.build), "$name on $id: build")
                assertEquals(texts(expected["swap"]!!), texts(recreation.swap), "$name on $id: swap")
                assertEquals(texts(expected["finish"]!!), texts(recreation.finish), "$name on $id: finish")
                assertEquals(expected["remade"]!!.textValue(), recreation.remade, "$name on $id: remade")
                assertEquals(SqlStoreDdl.CURRENT_FORM.toLong(), expected["form"]?.longValue(), "$name on $id: the form its record says")
                val statements = blocking(recreation.leftover + recreation.build + recreation.swap + recreation.finish) + recreation.remade
                assertEquals(expected["digest"]?.textValue(), digest(statements), "$name on $id: its recreate is not the form ${SqlStoreDdl.CURRENT_FORM} it is pinned to")

                // What it leaves is what the create makes.
                val create = blocking(ddl.createConstraint(made))
                val unique = create.single { "CREATE UNIQUE INDEX IF NOT EXISTS ${recreation.name} " in it }
                assertEquals(unique.replace("IF NOT EXISTS ${recreation.name} ", "${recreation.temporary} "), blocking(recreation.build).single(), "$name on $id: the build is the create's index")
                assertEquals(recreation.name + SqlStoreDdl.TEMPORARY, recreation.temporary, "$name on $id: the name built under first")
                if (ddl is SqliteDdl) {
                    assertEquals(unique.replace("IF NOT EXISTS ", ""), texts(recreation.swap)[1], "$name on $id: the index made again under its name")
                    assertEquals(texts(recreation.swap).drop(1), texts(recreation.finish), "$name on $id: the swap's end, which finishes one cut off")
                } else {
                    // Oracle's swap ends with it; Postgres's block does.
                    val rename = texts(recreation.finish).single()
                    assertTrue(texts(recreation.swap).last().let { it == rename || "    $rename;\nEND" in it }, "$name on $id: the rename, which finishes one cut off")
                }
                // The record is left as one made anew: under the item's name, as the index under its own.
                assertTrue("name = ${ddl.recreation(made).name.let { "'${made.effectiveName.replace("'", "''")}'" }}" in recreation.remade, "$name on $id: remade names the record as the item")
                checked++
            }
        }
        assertEquals(18, checked, "six constraints on three SQL stores")
    }

    /**
     * A recreate builds its index over the keys the create indexes, so over a property whose name begins with `$`, held as
     * `$$` ([SqlStoreDdl.storedKeys]), it builds over `$$x`, as the create does, not over `$x`, which no node holds: an
     * index over that, swapped in, would hold nothing unique (drivine-cypher-spec#161).
     */
    @Test
    fun aUniqueRecreateBuildsOverTheStoredKeysOfAPropertyThatBeginsWithADollar() {
        val made = UniquenessConstraintSpec("Person", listOf("${'$'}x", "y")).made()
        for (ddl in listOf(postgres, oracle, sqlite)) {
            val recreation = ddl.recreation(made)
            fun blocking(statement: DdlStatement) = ((ddl.blocking(statement) ?: statement) as DdlStatement.Text).statement
            val create = ddl.createConstraint(made).map(::blocking)
            val unique = create.single { "CREATE UNIQUE INDEX IF NOT EXISTS ${recreation.name} " in it }
            assertEquals(unique.replace("IF NOT EXISTS ${recreation.name} ", "${recreation.temporary} "), blocking(recreation.build.single()), ddl.engine)
        }
    }

    /**
     * The name a unique index is built under first fits within the store's longest name, and is never a name Drivine
     * gives: [SqlStoreDdl.objectName] leaves two characters for it, and a graph's name is at most the store's longest less
     * 16 ([SqlStoreDdl.refusal]), so even its `uq2` names leave them.
     */
    @Test
    fun theNameAUniqueIndexIsBuiltUnderFirstFitsTheStoresNames() {
        val makers: List<Triple<String, Int, (String) -> SqlStoreDdl>> = listOf(
            Triple("Postgres", PostgresDdl.MAX_OBJECT_NAME) { g -> PostgresDdl(g) },
            Triple("Oracle", OracleDdl.MAX_OBJECT_NAME) { g -> OracleDdl(g) },
            Triple("SQLite", SqliteDdl.MAX_OBJECT_NAME) { g -> SqliteDdl(g) },
        )
        for ((engine, max, make) in makers) {
            // The longest name a graph may have, and one shorter.
            val longest = max - ("_uq2__".length + 8 + "_t".length)
            for (graph in listOf("g" + "x".repeat(longest - 1), "g" + "x".repeat(longest - 2), "drivine")) {
                val ddl = make(graph)
                for (parts in listOf(listOf("Person", "email"), listOf("Membership", "tenantId", "userId"), listOf("P".repeat(80), "q"))) {
                    val name = ddl.objectName("uq", parts)
                    val temporary = ddl.temporaryName(name)
                    assertTrue(temporary.length <= max, "$engine, $graph, $parts: $temporary is at most $max long")
                    assertTrue(temporary.endsWith("_r") && !temporary.equals(name, ignoreCase = true), "$engine, $graph, $parts: $temporary is a name of its own")
                    val expected = if (name.length + 2 <= max) name + "_r" else name.dropLast(1) + "_r"
                    assertEquals(expected, temporary, "$engine, $graph, $parts")
                }
            }
            assertEquals("drivine_uq2_Personemail_5482a751_r", make("drivine").temporaryName("drivine_uq2_Personemail_5482a751"), engine)
        }
        // At the longest a graph's name may be, a `uq2` name with a hash of eight digits is two short of the store's longest,
        // so `_r` fits whole.
        val longest = PostgresDdl("g" + "x".repeat(PostgresDdl.MAX_OBJECT_NAME - 17))
        val full = longest.objectName("uq", listOf("Person", "email"))
        assertEquals(PostgresDdl.MAX_OBJECT_NAME - 2, full.length, full)
        assertEquals(full + "_r", longest.temporaryName(full))
    }

    /**
     * Each function the store keeps is named within the store's longest name for the longest graph name it takes: Oracle
     * refuses a longer one (`ORA-00972`), failing the block that makes the store, and Postgres cuts it short.
     */
    @Test
    fun eachFunctionTheStoreKeepsIsNamedWithinTheStoresNamesForTheLongestGraph() {
        val longest = { max: Int -> "g" + "x".repeat(max - ("_uq2__".length + 8 + "_t".length) - 1) }
        val function = Regex("""CREATE OR REPLACE FUNCTION (\w+)""")
        val made = mapOf(
            "Postgres" to (PostgresDdl.MAX_OBJECT_NAME to PostgresDdl(longest(PostgresDdl.MAX_OBJECT_NAME)).ddl),
            "Oracle" to (OracleDdl.MAX_OBJECT_NAME to OracleDdl(longest(OracleDdl.MAX_OBJECT_NAME)).functions),
        )
        for ((engine, statements) in made) {
            val (max, texts) = statements
            val functions = texts.flatMap { text -> function.findAll(text).map { it.groupValues[1] } }
            assertTrue(functions.any { it.endsWith(org.drivine.cypher.sql.TemporalArithmeticFunction.name("")) }, "$engine: $functions")
            functions.forEach { assertTrue(it.length <= max, "$engine: $it is ${it.length} long, past $max") }
        }
    }

    private fun digest(statements: List<String>): String =
        Sha256.digest(statements.joinToString("\u0000").encodeToByteArray()).joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') }

    /**
     * liberation-data/drivine4j#517: Oracle's DDL doesn't wait for a lock, so a manager making the store's key constraint
     * while another builds it, or writes its stamp, was turned away at once (`ORA-00054`), and could go on without the
     * constraint. Each index over the node table, the shared, the labelled and the unique, is run again a tenth of a second
     * later, up to [OracleDdl.BUSY_ATTEMPTS] tries, and nothing else waits. One that another session made after this one's
     * `IF NOT EXISTS` found none (`ORA-00955`) is taken as made, as `ensuring` takes it.
     */
    @Test
    fun oracleRunsEachIndexOverTheNodeTableAgainWhileAnotherSessionsLockTurnsItAwayUpToABound() {
        // Each statement after the one that makes the store.
        fun made(statements: List<DdlStatement>) = statements.drop(1).map { (it as DdlStatement.Text).statement }
        val key = made(oracle.createConstraint(UniquenessConstraintSpec("DrivineStore", listOf("key"))))
        val pair = made(oracle.createConstraint(UniquenessConstraintSpec("Person", listOf("first", "last"))))
        val range = made(oracle.createIndex(RangeIndexSpec("Person", listOf("name")), null))
        val labelled = "CREATE INDEX IF NOT EXISTS ${oracle.objectName("lx", listOf("Person", "name"))} "
        val blocks = listOf(
            "the key's unique index" to key.single { "CREATE UNIQUE INDEX" in it },
            "the key's shared index" to key.single { "CREATE INDEX" in it },
            "a composite constraint's unique index" to pair.single { "CREATE UNIQUE INDEX" in it },
            "a composite constraint's labelled index" to pair.single { "CREATE INDEX IF NOT EXISTS ${oracle.objectName("lx", listOf("Person", "first", "last"))} " in it },
            "a range index's shared index" to range.single { "CREATE INDEX IF NOT EXISTS ${oracle.objectName("ix", listOf("name"))} " in it },
            "a range index's labelled index" to range.single { labelled in it },
        )
        val attempts = OracleDdl.BUSY_ATTEMPTS
        for ((what, block) in blocks) {
            assertTrue(block.startsWith("DECLARE\n") && block.endsWith("\nEND;"), "$what is a block of its own:\n$block")
            assertTrue("e_busy EXCEPTION; PRAGMA EXCEPTION_INIT(e_busy, -54);" in block, "$what catches ORA-00054:\n$block")
            assertTrue("e_exists EXCEPTION; PRAGMA EXCEPTION_INIT(e_exists, -955);" in block, "$what catches ORA-00955:\n$block")
            assertTrue(
                Regex("""EXCEPTION\s+WHEN e_exists THEN EXIT;\s+WHEN e_busy THEN""").containsMatchIn(block),
                "$what takes an index another session made in the meantime as made, before waiting out a lock:\n$block",
            )
            assertTrue("FOR attempt IN 1 .. $attempts LOOP" in block, "$what is tried a bounded number of times:\n$block")
            assertTrue(
                Regex("""WHEN e_busy THEN\s+IF attempt = $attempts THEN RAISE; END IF;\s+DBMS_SESSION\.SLEEP\(0\.1\);""").containsMatchIn(block),
                "$what is run again a tenth of a second later, and raised on its last try:\n$block",
            )
            assertTrue(Regex("""EXECUTE IMMEDIATE 'CREATE[^;]*;\s+EXIT;""").containsMatchIn(block), "$what stops trying once it runs:\n$block")
            assertEquals(1, Regex("EXECUTE IMMEDIATE").findAll(block).count(), "$what runs only the index:\n$block")
            assertTrue(block.lines().none { it.isNotEmpty() && it.isBlank() }, "$what has no line of spaces alone:\n$block")
        }
        // The labelled index is still made only where no uniqueness constraint's index stands for it.
        val ranged = range.single { labelled in it }
        assertTrue(ranged.indexOf("IF v_unique = 0 THEN") < ranged.indexOf("FOR attempt") && ranged.indexOf("END LOOP;") < ranged.lastIndexOf("END IF;"), ranged)
        // Nothing else waits: a record of what was made, or the drop of a labelled index the unique one serves.
        (key + pair + range).filter { "CREATE" !in it }.forEach { assertTrue("e_busy" !in it && "e_exists" !in it, it) }
    }

    /**
     * drivine-cypher-spec#324: sessions making one Oracle store at once each ran the lock table's seed, a `MERGE`, and the
     * second was refused on the lock table's key (`ORA-00001`). `ensuring`'s `make` takes that as the row put. It takes it
     * so for whatever it runs, so each other statement it runs is one that can't raise `ORA-00001`: no row written, and no
     * unique index, whose build over duplicate rows Oracle refuses with `ORA-01452`, never to be hidden.
     */
    @Test
    fun oracleEnsuringTakesTheLockRowAnotherSessionInsertedAsPutAndNothingElse() {
        val ensuring = oracle.ensuring
        assertTrue(
            Regex("""WHEN e_exists THEN RETURN;\s+(--[^\n]*\n\s+)?WHEN DUP_VAL_ON_INDEX THEN RETURN;\s+WHEN e_busy THEN""").containsMatchIn(ensuring),
            "make takes a row another session inserted as put:\n$ensuring",
        )
        val made = Regex("""make\('((?:[^']|'')*)'\);""").findAll(ensuring).map { it.groupValues[1].replace("''", "'") }.toList()
        // Made with the store, and again where an earlier version made it without the count store.
        assertEquals(2, made.count { it == oracle.lockSeed }, "the lock table's row is put through make:\n$ensuring")
        val ddl = listOf("CREATE TABLE IF NOT EXISTS ", "CREATE INDEX IF NOT EXISTS ", "CREATE MULTIVALUE INDEX IF NOT EXISTS ", "CREATE OR REPLACE PROPERTY GRAPH ", "ALTER TABLE ")
        made.filter { it != oracle.lockSeed }.forEach { statement ->
            assertTrue(ddl.any { statement.startsWith(it) }, "make runs no other statement that could raise ORA-00001:\n$statement")
        }
    }

    /**
     * liberation-data/drivine#818: a function's compile that fails (`ORA-24344`, `ORA-04021`, `ORA-04031`) is tried again
     * after 0.5 s, then 1 s, up to [OracleDdl.COMPILE_ATTEMPTS] tries, and then fails `ensuring` with
     * [OracleDdl.COMPILE_FAILED], naming the function and, on `ORA-24344`, its `user_errors`. A user who may not make a
     * function (`ORA-01031`) still has the store made. The reason is cut by bytes, not characters, so a server's message in
     * a language of several bytes a character still fits its `VARCHAR2(2000)` and `RAISE_APPLICATION_ERROR`'s 2,048 bytes,
     * where a cut by characters would raise `ORA-06502` and hide the compile's error.
     */
    @Test
    fun oracleEnsuringCompilesEachFunctionAgainAfterAFailedCompileAndThenNamesIt() {
        val ensuring = oracle.ensuring
        val attempts = OracleDdl.COMPILE_ATTEMPTS
        val compile = ensuring.substring(ensuring.indexOf("PROCEDURE compile(p_name VARCHAR2, p_ddl CLOB) IS"), ensuring.indexOf("\nBEGIN\n"))
        listOf("-24344", "-4021", "-4031", "-1031").forEach { assertTrue(Regex("""PRAGMA EXCEPTION_INIT\(e_\w+, $it\);""").containsMatchIn(ensuring), it) }
        assertTrue("FOR attempt IN 1 .. $attempts LOOP" in compile, compile)
        assertTrue(Regex("""EXECUTE IMMEDIATE p_ddl;\s+RETURN;\s+EXCEPTION\s+WHEN e_denied THEN RETURN;\s+WHEN e_compiled OR e_pinned OR e_memory THEN""").containsMatchIn(compile), compile)
        assertTrue(Regex("""IF attempt = $attempts THEN\s+IF SQLCODE = -24344 THEN\s+FOR e IN \(SELECT line, position, text FROM user_errors WHERE name = p_name AND type = 'FUNCTION' ORDER BY sequence\) LOOP""").containsMatchIn(compile), compile)
        assertTrue("v_why := SUBSTRB(" in compile && "1, 1500);" in compile, "the reason is cut within bytes:\n$compile")
        assertTrue("RAISE_APPLICATION_ERROR(${OracleDdl.COMPILE_FAILED}, 'Drivine could not compile ' || p_name || ' in $attempts tries: ' || NVL(v_why, SQLERRM), TRUE);" in compile, compile)
        assertTrue(Regex("""END IF;\s+DBMS_SESSION\.SLEEP\(0\.5 \* POWER\(2, attempt - 1\)\);""").containsMatchIn(compile), "paused after each try but the last:\n$compile")
        // Each function goes through compile under the name user_errors keeps it by, and nothing else runs one.
        oracle.versions.keys.zip(oracle.functions).forEach { (name, function) ->
            assertTrue("compile('${name.uppercase()}', ${org.drivine.cypher.store.OracleSql.clob(function)});" in ensuring, name)
        }
        assertEquals(oracle.functions.size, Regex("""\bcompile\('""").findAll(ensuring).count(), ensuring)
        assertEquals(2, Regex("EXECUTE IMMEDIATE").findAll(ensuring).count(), "only make and compile run a statement:\n$ensuring")
    }

    @Test
    fun catalogIsListedAndAliasedAsDrivine4jDid() {
        val catalog = store["catalog"]!!
        val item = catalog["item"]!!.let { CatalogItem(SchemaItemKind.valueOf(it["kind"]!!.textValue()!!), it["label"]!!.textValue()!!, texts(it["properties"]!!), it["name"]?.textValue()) }
        val aliases = texts(catalog["aliases"]!!)
        for ((id, ddl) in stores) {
            val expected = catalog["stores"]!![id]!!
            for (kind in SchemaItemKind.entries) {
                assertEquals(expected["indexes"]!![kind.name]!!.textValue(), ddl.listIndexesQuery(kind), "$id: list of $kind")
            }
            assertEquals(expected["constraints"]!!.textValue(), ddl.listConstraintsQuery(), "$id: list of constraints")
            if (ddl is SqlStoreDdl) {
                assertEquals(expected["aliased"]!!.textValue(), ddl.aliased(item, aliases), "$id: aliased")
                assertEquals(expected["unaliased"]!!.textValue(), ddl.aliased(item, emptyList()), "$id: unaliased")
            }
        }
        assertEquals(catalog["stores"]!!["oracle"]!!["labelled"]!!.textValue(), oracle.labelledIndexesQuery(), "oracle: labelled indexes")
    }

    @Test
    fun objectsAreNamedByJavasHashOnEveryTarget() {
        val names = store["names"]!!
        for (entry in names) {
            val graph = entry["graph"]!!.textValue()!!
            val ddl = when (val id = entry["store"]!!.textValue()) {
                "postgres" -> PostgresDdl(graph)
                "oracle" -> OracleDdl(graph)
                "sqlite" -> SqliteDdl(graph)
                else -> fail("No SQL store $id")
            }
            val parts = texts(entry["parts"]!!)
            val name = ddl.objectName(entry["kind"]!!.textValue()!!, parts)
            assertEquals(entry["name"]!!.textValue(), name, "on $target: ${entry["store"]!!.textValue()} $graph $parts")
            // What is made beside it, a trigger's `_t`, an index's `_i`, a unique index built anew's `_r`, fits too.
            val longest = when (ddl) { is OracleDdl -> OracleDdl.MAX_OBJECT_NAME; is PostgresDdl -> PostgresDdl.MAX_OBJECT_NAME; else -> SqliteDdl.MAX_OBJECT_NAME }
            assertTrue(name.length + 2 <= longest, "${entry["store"]!!.textValue()} $graph $parts: $name and a suffix fit in $longest")
        }
        assertTrue(names.size() > 0)
    }

    @Test
    fun graphNamesAreRefusedAsDrivine4jRefusedThem() {
        for (entry in store["refusals"]!!) {
            val name = entry["graph"]!!.textValue()!!
            val refusal = when (val id = entry["store"]!!.textValue()) {
                "postgres" -> PostgresDdl.refusal(name)
                "oracle" -> OracleDdl.refusal(name)
                "sqlite" -> SqliteDdl.refusal(name)
                else -> fail("No SQL store $id")
            }
            assertEquals(entry["refusal"]?.takeUnless { it.isNull }?.textValue(), refusal, "${entry["store"]!!.textValue()}: $name")
        }
    }

    /**
     * Postgres's write function finds a node by its id where a range index or a uniqueness constraint's index finds it: its
     * lookup and its check of which nodes are there compare the property as the index is made over it, its JSON
     * ([PostgresSql.indexed]), with the id as the store layout writes it, the plan step's `id`. Compared as text, `->>`, no
     * index answered it, and a temporal id's tag never equalled its text (#245).
     */
    @Test
    fun postgresWriteFunctionFindsANodeByItsIdAsTheIndexIsMadeOverIt() {
        val ddl = PostgresDdl(graph).writes.ddl.joinToString("\n")
        val compared = Regex("""WHERE (\(n\.props -> %L\)) = (\$1|s\.op -> 'id')""").findAll(ddl).toList()
        assertEquals(2, compared.size, "the find's lookup and the check of which nodes are there:\n$ddl")
        for (match in compared) assertEquals(PostgresSql.indexed("n", "k"), match.groupValues[1].replace("%L", "'k'"), match.value)
        // Nor is the plan step's `k`, the id's text, read at all: the nodes a plan made together are told apart, and handed
        // to their steps, by the id's JSON too, so a temporal id's step takes the node made for it, as made.
        assertTrue("(n.props ->> %L)" !in ddl && "->> 'k'" !in ddl, "no id is compared as text:\n$ddl")
        assertTrue("RETURNING nid, (props -> %L)::text AS k" in ddl && "->> ((v_op -> 'id')::text)" in ddl, "the nodes made are keyed by the id's JSON:\n$ddl")
        assertTrue("p_id jsonb" in ddl && "DROP FUNCTION IF EXISTS ${graph}_find(jsonb, text, text)" in ddl, ddl)
        // A session's lookup prepared by an earlier find took the id as text: the version in its name keeps it from being run.
        assertTrue("'drivine_find_' || md5('${PostgresDdl.VERSION} $graph'" in ddl, "the find's prepared lookup is named for the version:\n$ddl")
        // A ref or patch step of a library that sends no id is refused, rather than finding no node and reading as absent.
        assertTrue("IF p_id IS NULL THEN\n        RAISE EXCEPTION" in ddl, "a step without an id is refused:\n$ddl")
        // An unlink names its targets by their ids' keys, as IdSql.planKey reads them: a temporal target's id as its tag's
        // text, `v`, and a text id marked `t:`, so it keys apart from a date or a number that reads alike (#391), both ways.
        val unlinkRead = "COALESCE(t.props -> (v_shape ->> 'key') ->> 'v', t.props ->> (v_shape ->> 'key'))"
        assertEquals(3, ddl.split(unlinkRead).size, "an unlink reads a temporal target's id as its v:\n$ddl")
        val marked = "CASE WHEN jsonb_typeof(t.props -> (v_shape ->> 'key')) = 'string' THEN '${IdSql.TEXT_MARK}' || (t.props ->> (v_shape ->> 'key')) ELSE $unlinkRead END"
        assertEquals(3, ddl.split(marked).size, "an unlink marks a text target's id:\n$ddl")
    }

    /**
     * `<graph>_lowered` reads each key as the properties hold it and names the copy for the user's name,
     * `LowerCopies.of(ValueLayout.unescape(held))`, as each lookup and the ignore-case index read it (drivine-cypher-spec#355).
     */
    @Test
    fun postgresLoweredNamesTheCopyForTheUsersName() {
        val ddl = PostgresDdl(graph).writes.ddl.joinToString("\n")
        val copy = "v_copy := '${LowerCopies.PREFIX}' || CASE WHEN left(v_key, 2) = '\$\$' THEN substr(v_key, 2) ELSE v_key END;"
        assertTrue(copy in ddl, "the copy is named for the user's name:\n$ddl")
        assertTrue("jsonb_build_object(v_copy, lower(v_props ->> v_key))" in ddl && "v_props - v_copy;" in ddl, ddl)
        // The CASE, as Kotlin: ValueLayout.unescape. A key of one `$` alone, drivine4j's until its port, is named as it is.
        fun sqlCopy(key: String) = LowerCopies.PREFIX + if (key.take(2) == "\$\$") key.drop(1) else key
        for (user in listOf("mail", "\$mail", "\$\$x", "\$", "")) {
            val held = ValueLayout.escape(user)
            assertEquals(LowerCopies.of(user), sqlCopy(held), held)
            assertEquals(LowerCopies.of(ValueLayout.unescape(held)), sqlCopy(held), held)
        }
        assertEquals(LowerCopies.of("\$mail"), sqlCopy("\$mail"), "a key of one \$ alone")
    }

    @Test
    fun eachReadCompilesToSqlThatHoldsItsIndexsExpressions() {
        var checked = 0
        for (case in store["cases"]!!) for (read in listOfNotNull(case["read"]) + (case["reads"]?.toList() ?: emptyList())) {
            val name = case["name"]!!.textValue()!!
            val cypher = read["cypher"]!!.textValue()!!
            val parameters = (read["parameters"] as? ObjectNode)?.properties()?.associate { (k, v) -> k to v.textValue() }.orEmpty()
            val indexed = read["indexedProperties"]!!.map { it[0]!!.textValue()!! to it[1]!!.textValue()!! }.toSet()
            for (id in listOf("postgres", "oracle", "sqlite")) {
                val options = GraphOptions(graph, indexedProperties = if (id == "oracle") indexed else emptySet())
                val sql = when (val compiled = CypherCompiler.compile(Store.of(id)!!, options, cypher, parameters)) {
                    is Compiled -> compiled.sql
                    is Refusal -> fail("$name: $cypher is refused on $id: ${compiled.message}")
                }
                val alias = Regex("FROM ${graph}_node (\\w+)").find(sql)?.groupValues?.get(1) ?: fail("$name: no node table read on $id in\n$sql")
                val made = statements(case["stores"]!![id]!!["create"]!!).joinToString("\n") { it.values.single().toString() }
                for (expression in texts(read["holds"]!![id]!!)) {
                    assertTrue(expression in made || expression.replace("'", "''") in made, "$name: the index on $id is not made over\n$expression")
                    val qualified = qualified(expression, alias)
                    assertTrue(sargable(sql, qualified), "$name: $cypher on $id does not test its index's\n$qualified\nin\n$sql")
                    checked++
                }
            }
        }
        assertTrue(checked > 0, "store.yaml has no reads")
    }

    /**
     * Whether [sql] tests [expression] where a planner reads an index by it: as a conjunct of a `WHERE`, the test of a
     * label, or as the left side of a conjunct's `=`; and not only within a `CASE`, beside an `OR` or among the columns.
     */
    private fun sargable(sql: String, expression: String): Boolean {
        var at = sql.indexOf(expression)
        while (at >= 0) {
            val before = sql.substring(0, at).trimEnd(' ', '(')
            val after = sql.substring(at + expression.length)
            val conjunct = before.endsWith("WHERE") || before.endsWith(" AND")
            if (conjunct && listOf(" = ", "\n", " AND ", ")").any { after.startsWith(it) }) return true
            at = sql.indexOf(expression, at + 1)
        }
        return false
    }

    /**
     * [expression], over a table's own columns as a Postgres or SQLite index names them, or over Oracle's `n`, as a
     * statement reads them over [alias]: the columns `props`, `labels` and `stamp`, outside a literal, are [alias]'s.
     */
    private fun qualified(expression: String, alias: String): String = expression.split('\'').mapIndexed { i, part ->
        if (i % 2 == 1) part
        else Regex("\\b(n\\.)?(props|labels|stamp)\\b").replace(part) { m ->
            val before = part.getOrNull(m.range.first - 1)
            if (before != null && (before == '.' || before == '_' || before.isLetterOrDigit())) m.value else "$alias.${m.groupValues[2]}"
        }
    }.joinToString("'")

    /** The spec `store.yaml` writes, as `schema.yaml` writes one, with `ignoreCase` and each engine's vector options beside. */
    private fun spec(node: JsonNode): SchemaItemSpec {
        val label = node["label"]!!.textValue()!!
        val properties = texts(node["properties"]!!)
        val name = node["name"]?.textValue()
        val ignoreCase = node["ignoreCase"]?.booleanValue() ?: false
        val options = node["options"]
        fun option(key: String) = options?.get(key)?.takeUnless { it.isNull }
        return when (SchemaItemKind.valueOf(node["kind"]!!.textValue()!!)) {
            SchemaItemKind.RANGE_INDEX -> RangeIndexSpec(label, properties, name, ignoreCase)
            SchemaItemKind.UNIQUENESS_CONSTRAINT -> UniquenessConstraintSpec(label, properties, name, ignoreCase = ignoreCase)
            SchemaItemKind.FULLTEXT_INDEX -> FullTextIndexSpec(label, properties, name, option("analyzer")?.textValue())
            SchemaItemKind.TEXT_INDEX -> TextIndexSpec(label, properties.single(), name, ignoreCase)
            SchemaItemKind.VECTOR_INDEX -> VectorIndexSpec(
                label, properties.single(), option("dimensions")!!.longValue().toInt(),
                SimilarityFunction.valueOf(option("similarity")!!.textValue()!!), name,
                option("hnswM")?.longValue()?.toInt(), option("hnswEfConstruction")?.longValue()?.toInt(),
                listOfNotNull(
                    option("quantizationEnabled")?.let { Neo4jVectorOptions(quantizationEnabled = it.booleanValue()) },
                    option("efRuntime")?.let { FalkorDbVectorOptions(efRuntime = it.longValue().toInt()) },
                ),
            )
        }
    }

    private fun texts(node: JsonNode): List<String> = node.map { it.textValue()!! }

    /** Each statement as `{text}` or `{native}`, as [attempt] gives a generator's. */
    private fun statements(node: JsonNode): List<Map<String, Any>> = node.map {
        if (it.isTextual) mapOf("text" to it.textValue()!!) else mapOf("native" to texts(it["native"]!!))
    }

    private fun refusal(node: JsonNode): Map<String, Any> = mapOf("error" to node["error"]!!.textValue()!!)

    private fun expectedOf(node: JsonNode): Any = if (node.isArray) statements(node) else refusal(node)

    private fun attempt(block: () -> List<DdlStatement>): Any = try {
        block().map {
            when (it) {
                is DdlStatement.Text -> mapOf("text" to it.statement)
                is DdlStatement.Native -> mapOf("native" to it.args)
            }
        }
    } catch (e: CompilerException) {
        mapOf("error" to (e.message ?: ""))
    }
}
