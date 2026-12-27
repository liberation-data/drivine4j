package org.drivine.query

import org.drivine.DrivineException
import org.drivine.annotation.CaseInsensitive
import org.drivine.annotation.GraphProperty
import org.drivine.annotation.NodeFragment
import org.drivine.annotation.NodeId
import org.drivine.annotation.RangeIndex
import org.drivine.annotation.Unique
import org.drivine.backend.GraphBackend
import org.drivine.backend.GraphBackends
import org.drivine.backend.LowerCopyLookups
import org.drivine.backend.oracle.LabelledIndex
import org.drivine.backend.oracle.LabelledIndexes
import org.drivine.backend.oracle.OracleGraph
import org.drivine.backend.oracle.OracleLowerCopies
import org.drivine.backend.oracle.OracleSelect
import org.drivine.backend.postgres.PostgresGraph
import org.drivine.backend.postgres.PostgresLowerCopies
import org.drivine.backend.postgres.PostgresSchemaGrammar
import org.drivine.backend.postgres.PostgresSelect
import org.drivine.backend.sqlite.SqliteGraph
import org.drivine.backend.sqlite.SqliteLowerCopies
import org.drivine.backend.sqlite.SqliteSchemaGrammar
import org.drivine.backend.sqlite.SqliteSelect
import org.drivine.backend.sql.SqlSelect
import org.drivine.connection.DatabaseType
import org.drivine.mapper.Neo4jObjectMapper
import org.drivine.model.FragmentModel
import org.drivine.model.LowerCopies
import org.drivine.query.dsl.ComparisonOperator
import org.drivine.query.dsl.CypherGenerator
import org.drivine.query.dsl.GraphQuerySpec
import org.drivine.query.dsl.GroupQuerySpec
import org.drivine.query.dsl.NodeReference
import org.drivine.query.dsl.StringPropertyReference
import org.drivine.query.dsl.anyOf
import org.drivine.query.dsl.containsIgnoreCase
import org.drivine.query.dsl.eqIgnoreCase
import org.drivine.query.dsl.not
import org.drivine.query.dsl.query
import org.drivine.query.dsl.WhereCondition.PropertyCondition
import org.drivine.query.grammar.Neo4j5Grammar
import org.drivine.query.sort.ApocSortMapsEmitter
import org.drivine.schema.CypherLowerCopies
import org.drivine.schema.CypherStoreStamp
import org.drivine.schema.FalkorDbSchemaGrammar
import org.drivine.schema.FragmentSchemaScanner
import org.drivine.schema.LowerCopyCatalog
import org.drivine.schema.LowerCopyStatements
import org.drivine.schema.RangeIndexSpec
import org.drivine.schema.RecordedCopy
import org.drivine.schema.SchemaCatalog
import org.drivine.schema.TextIndexSpec
import org.drivine.schema.UniquenessConstraintSpec
import org.drivine.schema.made
import org.drivine.store.StoreIdentityResolver
import org.drivine.test.RecordingStore
import org.junit.jupiter.api.Test
import sample.caseinsensitive.CiAccount
import sample.caseinsensitive.CiAccountQueryDsl
import sample.caseinsensitive.CiAccountView
import sample.caseinsensitive.CiAccountViewQueryDsl
import sample.caseinsensitive.CiDollar
import sample.caseinsensitive.CiDollarQueryDsl
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * The statements of `@CaseInsensitive`, as the other libraries of the Drivine family write them too:
 * the copy a save writes, the comparison with it, how a copy is filled in and recorded, and the item
 * an index or a constraint that ignores case is made as.
 */
class CaseInsensitiveStatementsTest {

    private val copy = "`__drivine.lower.email`"

    // ----- The copy -----

    @Test
    fun `the copy of a property is stored beside the stamp, under the property's stored name`() {
        assertEquals("__drivine.lower.email", LowerCopies.of("email"))
        assertEquals("a.$copy = toLower(a.email)", LowerCopies.setClause("a", "email"))
        assertEquals("a.`__drivine.lower.meta.context` = toLower(a.`meta.context`)", LowerCopies.setClause("a", "meta.context"))
        assertEquals(listOf("email"), FragmentModel.from(CiAccount::class.java).lowerCopied)
    }

    @Test
    fun `a save writes the copy from the property as written, in a SET of its own after the others`() {
        val statement = FragmentMergeBuilder(FragmentModel.from(CiAccount::class.java), Neo4jObjectMapper.instance)
            .buildMergeStatement(CiAccount("a1", "Ann@X.com"), null).statement

        assertEquals("SET n.$copy = toLower(n.email)", statement.lines().last())
        assertTrue(statement.lines().dropLast(1).none { copy in it }, statement)
    }

    @Test
    fun `a patch writes the copy of a node it changed`() {
        val statement = PatchStatementBuilder(Neo4j5Grammar(ApocSortMapsEmitter())).unwind(FragmentModel.from(CiAccount::class.java), listOf("name"), clears = false)

        assertContains(statement, "FOREACH (_ IN CASE WHEN _changed THEN [1] ELSE [] END | SET n.$copy = toLower(n.email))")
    }

    @Test
    fun `a fragment with no CaseInsensitive field writes no copy`() {
        val statement = FragmentMergeBuilder(FragmentModel.from(Plain::class.java), Neo4jObjectMapper.instance)
            .buildMergeStatement(Plain("p1", "Ann@X.com"), null).statement

        assertFalse(LowerCopies.PREFIX in statement, statement)
    }

    @Test
    fun `CaseInsensitive is for a String stored as a property of its own`() {
        val refused = assertFailsWith<IllegalArgumentException> { FragmentModel.from(Counted::class.java) }
        assertContains(refused.message!!, "@CaseInsensitive field 'count' on Counted")
    }

    // ----- The lookup -----

    @Test
    fun `a comparison with the copy lowercases the value in the engine, not in Kotlin`() {
        val conditions = listOf(
            PropertyCondition("n.${LowerCopies.of("email")}", ComparisonOperator.EQUALS_LOWERED, "Ann@X.com"),
            PropertyCondition("n.${LowerCopies.of("email")}", ComparisonOperator.CONTAINS_LOWERED, "NN@"),
        )
        val where = CypherGenerator.buildWhereClause(conditions).whereClause

        assertEquals(
            "n.$copy = toLower(\$param_n___drivine_lower_email_0) AND n.$copy CONTAINS toLower(\$param_n___drivine_lower_email_1)",
            where,
        )
        assertEquals(listOf("Ann@X.com", "NN@"), CypherGenerator.extractBindings(conditions).values.toList())
    }

    @Test
    fun `Oracle, Postgres and SQLite lowercase the value too, and Oracle reads the copy through its labelled index`() {
        val copy = LowerCopies.of("email")
        val equal = PropertyCondition("n.$copy", ComparisonOperator.EQUALS_LOWERED, "Ann@X.com")
        val contains = PropertyCondition("n.$copy", ComparisonOperator.CONTAINS_LOWERED, "NN@")
        val oracle = OracleGraph("g")
        // Each store compares the copy with the value as the module compiles `n.copy = toLower($value)`: the value is bound as
        // it was given, as JSON text, and lowercased by the statement, by the store's own function.
        fun compared(select: SqlSelect, condition: PropertyCondition, lower: String, indexed: Boolean = false): String {
            val sql = assertNotNull(select.predicate(listOf(condition), indexed = indexed))
            assertTrue("$lower(" in sql, sql)
            assertEquals(listOf<Any?>("\"${condition.value}\""), select.bindings().values.toList(), sql)
            return sql
        }
        val labelled = OracleSelect(oracle, CiAccount::class.java, labelled = LabelledIndexes(listOf(LabelledIndex("CiAccount", listOf(copy)))))
        // On Oracle by the graph's functions of casing (drivine-cypher-spec#919), which the statement notes nothing of: it
        // isn't refused where the session may not call them, but compiled to write the casing out.
        val throughIndex = compared(labelled, equal, "g_lower_short", indexed = true)
        assertFalse("/*drivine:calls" in labelled.hint(), labelled.hint())
        // An equality the labelled index answers reads the copy as the index does: null on a node without the label.
        assertTrue(throughIndex.contains("CASE WHEN JSON_EXISTS(n_.labels, '\$[*]?(@ == \"CiAccount\")') THEN"), throughIndex)
        assertTrue(throughIndex.contains("'\$.\"$copy\""), throughIndex)
        val contained = compared(OracleSelect(oracle, CiAccount::class.java), contains, "g_lower_short")
        assertTrue("INSTR(" in contained, contained)
        assertTrue(compared(PostgresSelect(PostgresGraph("g"), CiAccount::class.java), equal, "lower").contains("(n_.props -> '$copy')"))
        compared(SqliteSelect(SqliteGraph("g"), CiAccount::class.java), equal, "drivine_lower")
        compared(SqliteSelect(SqliteGraph("g"), CiAccount::class.java), contains, "drivine_lower")
    }

    @Test
    fun `where the session may not call the graph's functions of casing, Oracle's lookups write the casing out, asked once, and aren't refused`() {
        // drivine-cypher-spec#919: the module's fragments compiled with casingStored false, as it holds them to their terms
        // before the functions; the same statement but for the lowering.
        val copy = LowerCopies.of("email")
        val equal = PropertyCondition("n.$copy", ComparisonOperator.EQUALS_LOWERED, "Ann@X.com")
        val contains = PropertyCondition("n.$copy", ComparisonOperator.CONTAINS_LOWERED, "NN@")
        val oracle = OracleGraph("g")
        val names = org.drivine.cypher.sql.OracleCypherCompiler.casingNames("g").all
        for (condition in listOf(equal, contains)) {
            var asked = 0
            val select = OracleSelect(oracle, CiAccount::class.java, casingStored = { asked++; false })
            val written = assertNotNull(select.predicate(listOf(condition, condition)))
            assertEquals(1, asked, "asked once of the statement's fragments")
            assertTrue(names.none { "$it(" in written }, written)
            assertTrue("LOWER(" in written, written)
            assertFalse("/*drivine:calls" in select.hint(), select.hint())
            assertEquals(listOf<Any?>("\"${condition.value}\"", "\"${condition.value}\""), select.bindings().values.toList(), written)
            // Where it may, the functions, and the same text but for them.
            val stored = OracleSelect(oracle, CiAccount::class.java, casingStored = { true })
            assertTrue("g_lower_short(" in assertNotNull(stored.predicate(listOf(condition, condition))))
        }
        // A lookup that calls none doesn't ask.
        val plain = OracleSelect(oracle, CiAccount::class.java, casingStored = { fail("asked of a fragment that calls no function of casing") })
        assertNotNull(plain.predicate(listOf(PropertyCondition("n.name", ComparisonOperator.EQUALS, "Ann"))))
    }

    @Test
    fun `once a copy is recorded, a lookup on the root compares with it, within anyOf and not too, and one on a related node does not`() {
        val store = RecordingStore(DatabaseType.NEO4J)
        val cypher = assertIs<LowerCopyLookups>(GraphBackends.of(store, Neo4jObjectMapper.instance)).backend
        // The record read on the caller's thread, so the first lookup is written with it.
        fun recording(vararg labels: String): GraphBackend = LowerCopyLookups(cypher) {
            LowerCopyCatalog(store, { labels.map { LowerCopyStatements.entry(it, "email") } }, refresh = Runnable::run)
        }
        fun account(backend: GraphBackend): String = backend.loadAll(
            CiAccount::class.java,
            GraphQuerySpec(CiAccountQueryDsl.INSTANCE).apply {
                where {
                    anyOf { query.email eqIgnoreCase "Ann@X.com"; query.name eq "Ann" }
                    not { query.email containsIgnoreCase "BOB" }
                }
            },
        ).statement.statement
        fun view(backend: GraphBackend): String = backend.loadAll(
            CiAccountView::class.java,
            GraphQuerySpec(CiAccountViewQueryDsl.INSTANCE).apply {
                where {
                    query.account.email eqIgnoreCase "Ann@X.com"
                    query.friends.email eqIgnoreCase "Bob@X.com"
                }
            },
        ).statement.statement

        val recorded = account(recording("CiAccount"))
        assertContains(recorded, "n.$copy = toLower(")
        assertContains(recorded, "n.$copy CONTAINS toLower(")
        assertFalse("toLower(n.email)" in recorded, recorded)
        // A record of another label is not one of this fragment's.
        assertFalse(copy in account(recording("CiOther")))

        val viewed = view(recording("CiAccount"))
        assertContains(viewed, "account.$copy = toLower(")
        assertContains(viewed, "toLower(friends.email)")
        assertFalse("friends.$copy" in viewed, viewed)
    }

    @Test
    fun `once a copy is recorded, a count, a delete, a grouped read and a patch's predicate compare with it too`() {
        val store = RecordingStore(DatabaseType.NEO4J)
        val cypher = assertIs<LowerCopyLookups>(GraphBackends.of(store, Neo4jObjectMapper.instance)).backend
        val backend = LowerCopyLookups(cypher) {
            LowerCopyCatalog(store, { listOf(LowerCopyStatements.entry("CiAccount", "email")) }, refresh = Runnable::run)
        }
        fun named() = GraphQuerySpec(CiAccountQueryDsl.INSTANCE).apply { where { query.email eqIgnoreCase "Ann@X.com" } }

        val statements = mapOf(
            "count" to backend.count(CiAccount::class.java, named()).statement,
            "deleteAll" to backend.deleteAll(CiAccount::class.java, named()).statement,
            "groups" to backend.groups(
                CiAccount::class.java,
                GroupQuerySpec(CiAccountQueryDsl.INSTANCE).apply {
                    where { query.email eqIgnoreCase "Ann@X.com" }
                    keyOrNull(query.name)
                    count()
                },
            ).statement,
            "patch" to backend.patch(
                CiAccount::class.java, "a1", mapOf("name" to "Ann"),
                listOf(PropertyCondition("n.email", ComparisonOperator.EQUALS_IGNORE_CASE, "Ann@X.com")),
            ).statement,
        )
        statements.forEach { (name, statement) ->
            assertContains(statement, "n.$copy = toLower(", message = name)
            assertFalse("toLower(n.email) =" in statement, "$name: $statement")
        }
    }

    @Test
    fun `a field stored under a GraphProperty name is copied, recorded and looked up by that name`() {
        val store = RecordingStore(DatabaseType.NEO4J)
        val cypher = assertIs<LowerCopyLookups>(GraphBackends.of(store, Neo4jObjectMapper.instance)).backend
        val backend = LowerCopyLookups(cypher) {
            LowerCopyCatalog(store, { listOf(LowerCopyStatements.entry("Renamed", "e_mail")) }, refresh = Runnable::run)
        }
        val statement = backend.loadAll(
            Renamed::class.java,
            GraphQuerySpec(RenamedQueryDsl()).apply { where { query.email eqIgnoreCase "Ann@X.com" } },
        ).statement.statement

        assertEquals(listOf("e_mail"), FragmentModel.from(Renamed::class.java).lowerCopied)
        assertTrue(RangeIndexSpec("Renamed", "e_mail", ignoreCase = true) in FragmentSchemaScanner.scan(Renamed::class.java, null))
        assertContains(statement, "n.`__drivine.lower.e_mail` = toLower(")
    }

    @Test
    fun `a dollar-named property's copy is recorded and looked up under the user's name, on the graph engines and the SQL stores (#950)`() {
        assertEquals(listOf("\$mail"), FragmentModel.from(CiDollar::class.java).lowerCopied)
        // The record as each store reads it back: an entry on the graph engines, a row of the catalog on a SQL store.
        fun statement(store: RecordingStore, record: Any): String {
            val backend = LowerCopyLookups(assertIs<LowerCopyLookups>(GraphBackends.of(store, Neo4jObjectMapper.instance)).backend) {
                LowerCopyCatalog(store, { listOf(record) }, refresh = Runnable::run)
            }
            return backend.loadAll(CiDollar::class.java, GraphQuerySpec(CiDollarQueryDsl.INSTANCE).apply { where { query.mail eqIgnoreCase "Ann@X.com" } }).statement.statement
        }
        assertContains(statement(RecordingStore(DatabaseType.NEO4J), LowerCopyStatements.entry("CiDollar", "\$mail")), "n.`__drivine.lower.\$mail` = toLower(")
        val sqlite = statement(
            RecordingStore(DatabaseType.SQLITE, ddl = SqliteSchemaGrammar(SqliteGraph("g")), graphName = "g"),
            mapOf("label" to "CiDollar", "properties" to listOf("\$mail"), "lowering" to OracleLowerCopies.LOWERING),
        )
        assertContains(sqlite, "__drivine.lower.\$mail")
        assertFalse("__drivine.lower.\$\$mail" in sqlite, sqlite)
    }

    @Test
    fun `an item that ignores case is refused by a manager with no store to fill its copies in through`() {
        val store = RecordingStore(DatabaseType.NEO4J)

        val refused = assertFailsWith<DrivineException> { store.indexes.ensure(RangeIndexSpec("CiAccount", "email", ignoreCase = true)) }
        assertContains(refused.message!!, "no store to fill the lowercased copies in through")
        assertTrue(store.schema.isEmpty(), "${store.schema}")
    }

    // ----- Filling in and recording the copies -----

    @Test
    fun `the graph engines fill a copy in by batches, and record it on the store's node`() {
        val statements = CypherLowerCopies()

        assertEquals(
            """
            MATCH (n:CiAccount)
            WHERE NOT coalesce(n.$copy = toLower(n.email), n.$copy IS NULL AND n.email IS NULL)
            WITH n LIMIT ${'$'}batch
            SET n.$copy = toLower(n.email)
            RETURN count(n)
            """.trimIndent(),
            statements.fill("CiAccount", "email"),
        )
        assertEquals(
            """
            MATCH (s:DrivineStore {key: 'singleton'})
            SET s.`__drivine.lock` = true REMOVE s.`__drivine.lock`
            SET s.lowered = [e IN coalesce(s.lowered, []) WHERE e <> ${'$'}entry] + ${'$'}entry
            """.trimIndent(),
            statements.record,
        )
        assertEquals("MATCH (s:DrivineStore) UNWIND coalesce(s.lowered, []) AS e RETURN DISTINCT e", statements.read)
    }

    @Test
    fun `a copy is filled in batch after batch until one writes fewer, then recorded once, and known to this process at once`() {
        val statements = CypherLowerCopies()
        val fill = statements.fill("CiAccount", "email")
        val written = ArrayDeque(listOf(LowerCopyCatalog.BATCH, LowerCopyCatalog.BATCH, 3))
        val store = RecordingStore(DatabaseType.NEO4J, supportsSchemaManagement = false) { ran ->
            when (ran.statement) {
                fill -> listOf(written.removeFirst())
                CypherStoreStamp("DrivineStore", "key").readStamps -> listOf(StoreIdentityResolver.Stamp("s", "t"))
                else -> emptyList<Any?>()
            }
        }
        // The store's record is never read: what this process recorded is known without it.
        val catalog = LowerCopyCatalog(store, { emptyList() }, refresh = {})
        assertFalse(catalog.filledIn("CiAccount", "email"))

        catalog.fillIn("CiAccount", listOf("email"))
        assertEquals(3, store.queried.count { it.statement == fill })
        assertEquals(
            listOf<Any?>(LowerCopyStatements.entry("CiAccount", "email")),
            store.executed.filter { it.statement == statements.record }.map { it.parameters["entry"] },
        )
        assertTrue(catalog.filledIn("CiAccount", "email"))
    }

    @Test
    fun `a copy the store records is not filled in again, unless asked`() {
        val fill = CypherLowerCopies().fill("CiAccount", "email")
        val store = RecordingStore(DatabaseType.NEO4J, supportsSchemaManagement = false) { ran ->
            when (ran.statement) {
                fill -> listOf(0)
                CypherStoreStamp("DrivineStore", "key").readStamps -> listOf(StoreIdentityResolver.Stamp("s", "t"))
                else -> emptyList<Any?>()
            }
        }
        val catalog = LowerCopyCatalog(store, { listOf(LowerCopyStatements.entry("CiAccount", "email")) }, refresh = Runnable::run)

        catalog.fillIn("CiAccount", listOf("email"))
        assertTrue(store.queried.none { it.statement == fill })
        catalog.fillIn("CiAccount", listOf("email"), again = true)
        assertEquals(1, store.queried.count { it.statement == fill })
    }

    @Test
    fun `what another process recorded is read elsewhere, once at a time, kept when a read fails, and read again when old`() {
        val pending = ArrayDeque<Runnable>()
        var failing = false
        var reads = 0
        var now = 0L
        val catalog = LowerCopyCatalog(
            RecordingStore(DatabaseType.NEO4J),
            { reads++; if (failing) throw IllegalStateException("pool exhausted") else listOf(LowerCopyStatements.entry("CiAccount", "email")) },
            maxAge = 1000, clock = { now }, refresh = { pending.add(it) },
        )

        // Until the first read is done, none is known; and asking again begins no second read.
        assertFalse(catalog.filledIn("CiAccount", "email"))
        assertFalse(catalog.filledIn("CiAccount", "email"))
        assertEquals(1, pending.size)
        pending.removeFirst().run()
        assertTrue(catalog.filledIn("CiAccount", "email"))
        assertTrue(pending.isEmpty())

        // Once old, it is read again; a read that fails leaves what was read before.
        now = 1000
        failing = true
        assertTrue(catalog.filledIn("CiAccount", "email"))
        pending.removeFirst().run()
        assertEquals(2, reads)
        assertTrue(catalog.filledIn("CiAccount", "email"))
        assertTrue(pending.isEmpty())
    }

    @Test
    fun `a record names its label and property as a JSON array, as every library writes it`() {
        assertEquals("[\"CiAccount\",\"email\"]", LowerCopyStatements.entry("CiAccount", "email"))
        assertEquals("[\"A\\\"b\",\"c\\\\d\"]", LowerCopyStatements.entry("A\"b", "c\\d"))
        assertEquals(setOf(RecordedCopy("CiAccount", "email"), RecordedCopy("A\"b", "c\\d")), CypherLowerCopies().entries(listOf(LowerCopyStatements.entry("CiAccount", "email"), LowerCopyStatements.entry("A\"b", "c\\d"), "not one")))
    }

    @Test
    fun `Oracle, Postgres and SQLite fill a copy in with compiled toLower()'s lowering, and record it in the graph's catalog with its version`() {
        val stamp = "{\"lowering\":\"${OracleLowerCopies.LOWERING}\"}"
        assertEquals(org.drivine.cypher.store.LowerCopies.LOWERING, OracleLowerCopies.LOWERING)

        val oracle = OracleLowerCopies(OracleGraph("g"))
        assertTrue(oracle.stamped)
        // Lowered by the store's g_lower, never by Oracle's own LOWER (drivine-cypher-spec#953).
        assertContains(oracle.fill("CiAccount", "email"), "SET n.props = JSON_TRANSFORM(n.props, SET '\$.\"__drivine.lower.email\"' = g_lower(JSON_VALUE(n.props, '\$.email' RETURNING CLOB)) REMOVE ON NULL)")
        // Read as CLOBs, a text past 4,000 bytes has its copy too.
        assertContains(oracle.fill("CiAccount", "email"), "AND DBMS_LOB.COMPARE(JSON_VALUE(n.props, '\$.\"__drivine.lower.email\"' RETURNING CLOB) || ' ', g_lower(JSON_VALUE(n.props, '\$.email' RETURNING CLOB)) || ' ') <> 0")
        assertContains(oracle.fill("CiAccount", "email"), "AND ROWNUM <= \$batch")
        // Written twice (drivine-cypher-spec#919): casingStored's form calls g_lower, the module's OracleDdl.lowered, and the
        // form a session runs where it may not call the graph's functions of casing writes it out, as OracleDdl.lowered
        // writes it with the flag false; nothing else of the fill differs.
        val value = "JSON_VALUE(n.props, '\$.email' RETURNING CLOB)"
        val ddl = OracleGraph("g").store
        assertContains(oracle.fill("CiAccount", "email"), ddl.lowered(value, casingStored = true))
        val inline = assertNotNull(oracle.fillCasingInline("CiAccount", "email"))
        assertEquals(oracle.fill("CiAccount", "email").replace(ddl.lowered(value, casingStored = true), ddl.lowered(value, casingStored = false)), inline)
        assertFalse("g_lower" in inline, inline)
        assertContains(inline, "SET '\$.\"__drivine.lower.email\"' = ${ddl.lowered(value, casingStored = false)} REMOVE ON NULL)")
        assertContains(inline, "AND DBMS_LOB.COMPARE(JSON_VALUE(n.props, '\$.\"__drivine.lower.email\"' RETURNING CLOB) || ' ', ${ddl.lowered(value, casingStored = false)} || ' ') <> 0")
        assertFalse("/*drivine:" in oracle.fill("CiAccount", "email"))
        // Postgres's and SQLite's fills call no function of casing, and have one form.
        assertNull(PostgresLowerCopies(PostgresGraph("g")).fillCasingInline("CiAccount", "email"))
        assertNull(SqliteLowerCopies(SqliteGraph("g")).fillCasingInline("CiAccount", "email"))
        assertFalse("LOWER(" in oracle.fill("CiAccount", "email"))
        assertContains(oracle.record, "MERGE INTO g_schema c")
        assertContains(oracle.record, "WHEN MATCHED THEN UPDATE SET c.details = '$stamp'")
        assertContains(oracle.record, "VALUES (k.kind, k.label, k.properties, NULL, NULL, '$stamp')")
        assertEquals(
            "SELECT JSON_OBJECT('label' VALUE label, 'properties' VALUE JSON(properties), 'lowering' VALUE JSON_VALUE(details, '\$.lowering') RETURNING JSON) FROM g_schema WHERE kind = 'LOWER_COPY'",
            oracle.read,
        )

        val postgres = PostgresLowerCopies(PostgresGraph("g"))
        assertTrue(postgres.stamped)
        assertContains(postgres.fill("CiAccount", "email"), "ELSE n.props || jsonb_build_object('__drivine.lower.email', g_lower(n.props ->> 'email')) END")
        assertContains(postgres.fill("CiAccount", "email"), "IS DISTINCT FROM g_lower((m.props ->> 'email'))")
        assertFalse(Regex("[^_]lower\\(").containsMatchIn(postgres.fill("CiAccount", "email")))
        assertEquals(
            """
            INSERT INTO g_schema (kind, label, properties, name, object_name, details)
            VALUES ('LOWER_COPY', CAST(${'$'}label AS text), CAST(${'$'}properties AS text), NULL, NULL, '$stamp')
            ON CONFLICT (kind, label, properties) DO UPDATE SET details = excluded.details
            """.trimIndent(),
            postgres.record,
        )
        assertEquals(
            "SELECT jsonb_build_object('label', label, 'properties', properties::jsonb, 'lowering', details ->> 'lowering') FROM g_schema WHERE kind = 'LOWER_COPY'",
            postgres.read,
        )
        assertEquals(
            setOf(RecordedCopy("CiAccount", "email", OracleLowerCopies.LOWERING), RecordedCopy("Old", "email")),
            postgres.entries(
                listOf(
                    mapOf("label" to "CiAccount", "properties" to listOf("email"), "lowering" to OracleLowerCopies.LOWERING),
                    mapOf("label" to "Old", "properties" to listOf("email"), "lowering" to null),
                    mapOf("label" to "Other"),
                ),
            ),
        )

        val sqlite = SqliteLowerCopies(SqliteGraph("g"))
        assertTrue(sqlite.stamped)
        assertEquals("SELECT drivine_lower_copies('g', 'CiAccount', 'email', CAST(\$batch AS INTEGER))", sqlite.fill("CiAccount", "email"))
        assertEquals(
            """
            INSERT INTO g_schema (kind, label, properties, name, object_name, details)
            VALUES ('LOWER_COPY', CAST(${'$'}label AS TEXT), CAST(${'$'}properties AS TEXT), NULL, NULL, json_object('lowering', '${OracleLowerCopies.LOWERING}'))
            ON CONFLICT (kind, label, properties) DO UPDATE SET details = excluded.details
            """.trimIndent(),
            sqlite.record,
        )
        assertContains(sqlite.read, "SELECT json_object('label', label, 'properties', json(properties), 'lowering', json_extract(details, '\$.lowering')) FROM g_schema WHERE kind = 'LOWER_COPY'")

        // The graph engines' record holds no lowering, and every record counts.
        assertFalse(CypherLowerCopies().stamped)
        assertTrue(CypherLowerCopies().current(RecordedCopy("CiAccount", "email")))
    }

    @Test
    fun `Oracle's write block lowers each copy by the store's g_lower, never Oracle's own LOWER (drivine-cypher-spec#953)`() {
        val block = org.drivine.backend.oracle.OracleWriteBlock(OracleGraph("g"), emptyList(), org.drivine.backend.oracle.OracleWriteBlock.Returns.STAMPS).text()
        val ddl = OracleGraph("g").store
        // The module's OracleDdl.loweredInto, over the property read into a variable first (drivine-cypher-spec#919).
        assertContains(block, "v_text := p_props.get_clob(v_key);\n                v_lower := g_lower(v_text);")
        assertEquals("v_lower := g_lower(v_text);", ddl.loweredInto("v_lower", "v_text", casingStored = true))
        assertFalse("LOWER(p_props" in block)
        assertFalse("/*drivine:" in block)
        // Built a second time with casingStored false (drivine-cypher-spec#919), for a session that may not call the graph's
        // functions of casing: the lowering written out, as the module writes it, a query of it into the variable, and
        // nothing else of the block changed.
        val inline = org.drivine.backend.oracle.OracleWriteBlock(OracleGraph("g"), emptyList(), org.drivine.backend.oracle.OracleWriteBlock.Returns.STAMPS, casingStored = false).text()
        val lowering = ddl.loweredInto("v_lower", "v_text", casingStored = false)
        assertTrue(lowering.startsWith("SELECT ") && lowering.endsWith(" INTO v_lower FROM DUAL;"), lowering)
        assertEquals(block.replace("v_lower := g_lower(v_text);", lowering), inline)
        assertFalse("g_lower" in inline, inline)
    }

    @Test
    fun `Oracle's write plans carry both forms of the block, and Postgres's and SQLite's one`() {
        // drivine-cypher-spec#919: the session runs the form it may, as it finds when the statement runs (JdbcConnection).
        val shapes = listOf(org.drivine.backend.sql.NodeShape(listOf("CiAccount"), "id"))
        val oracle = org.drivine.backend.oracle.OracleWriteBlocks(OracleGraph("g"))
        for (returns in org.drivine.backend.sql.WriteReturns.entries) {
            val inline = assertNotNull(oracle.casingInline(shapes, returns, null)).value
            assertEquals(org.drivine.backend.oracle.OracleWriteBlock(OracleGraph("g"), shapes, org.drivine.backend.oracle.OracleWriteBlock.Returns.valueOf(returns.name), casingStored = false).text(), inline)
            assertEquals(oracle.statement(shapes, returns, null).replace("v_lower := g_lower(v_text);", OracleGraph("g").store.loweredInto("v_lower", "v_text", casingStored = false)), inline)
        }
        val plan = org.drivine.backend.sql.WritePlan(oracle)
        plan.shape(listOf("CiAccount"), "id")
        val statement = assertIs<CasingStatement>(plan.statement(org.drivine.backend.sql.WriteReturns.STAMPS))
        assertEquals(plan.text(org.drivine.backend.sql.WriteReturns.STAMPS), statement.text)
        assertEquals(QueryLanguage.SQL, statement.language)
        assertFalse("g_lower(" in statement.casingInline.value)
        val postgres = org.drivine.backend.sql.WritePlan(org.drivine.backend.postgres.PostgresWriteBlocks(org.drivine.backend.postgres.PostgresGraph("g").writes))
        assertNull(postgres.casingInline(org.drivine.backend.sql.WriteReturns.STAMPS))
        assertIs<SqlStatement>(postgres.statement(org.drivine.backend.sql.WriteReturns.STAMPS))
        assertNull(org.drivine.backend.sql.WritePlan(org.drivine.backend.sqlite.SqliteWriteBlocks(SqliteGraph("g"))).casingInline(org.drivine.backend.sql.WriteReturns.STAMPS))
    }

    @Test
    fun `Oracle and Postgres fill in the copy of a dollar-named property from where the node holds it, under the user's name (#950)`() {
        val oracle = OracleLowerCopies(OracleGraph("g")).fill("CiAccount", "\$mail")
        assertContains(oracle, "SET n.props = JSON_TRANSFORM(n.props, SET '\$.\"__drivine.lower.\$mail\"' = g_lower(JSON_VALUE(n.props, '\$.\"\$\$mail\"' RETURNING CLOB)) REMOVE ON NULL)")
        assertContains(oracle, "DBMS_LOB.COMPARE(JSON_VALUE(n.props, '\$.\"__drivine.lower.\$mail\"' RETURNING CLOB) || ' ', g_lower(JSON_VALUE(n.props, '\$.\"\$\$mail\"' RETURNING CLOB)) || ' ') <> 0")

        val postgres = PostgresLowerCopies(PostgresGraph("g")).fill("CiAccount", "\$mail")
        assertContains(postgres, "SET props = CASE WHEN n.props ->> '\$\$mail' IS NULL THEN n.props - '__drivine.lower.\$mail'")
        assertContains(postgres, "ELSE n.props || jsonb_build_object('__drivine.lower.\$mail', g_lower(n.props ->> '\$\$mail')) END")
        assertContains(postgres, "(m.props ->> '__drivine.lower.\$mail') IS DISTINCT FROM g_lower((m.props ->> '\$\$mail'))")
        // SQLite's fill names the property as the user does; its function reads it where it is held: see SqliteLowerCopiesTest.
        assertContains(SqliteLowerCopies(SqliteGraph("g")).fill("CiAccount", "\$mail"), "'CiAccount', '\$mail', CAST(")
    }

    @Test
    fun `on Oracle, Postgres and SQLite a dollar-named copy is filled in again though recorded, which a lookup still reads as recorded, and not on the graph engines (#950)`() {
        val lowering = OracleLowerCopies.LOWERING
        val rows = listOf(
            mapOf("label" to "CiAccount", "properties" to listOf("\$mail"), "lowering" to lowering),
            mapOf("label" to "CiAccount", "properties" to listOf("email"), "lowering" to lowering),
        )
        val fills = listOf("\$mail", "email").associateBy { PostgresLowerCopies(PostgresGraph("g")).fill("CiAccount", it) }
        val store = RecordingStore(DatabaseType.POSTGRES, ddl = PostgresSchemaGrammar(PostgresGraph("g")), graphName = "g") { ran ->
            if (ran.statement in fills) listOf(0) else emptyList<Any?>()
        }
        val catalog = LowerCopyCatalog(store, { rows }, refresh = Runnable::run)

        // What the schema planner reads leaves it out, so every ensure fills it in; the whole record is what a lookup reads.
        assertEquals(setOf(RecordedCopy("CiAccount", "email", lowering)), catalog.stored())
        assertTrue(catalog.filledIn("CiAccount", "\$mail"))
        assertTrue(catalog.filledIn("CiAccount", "email"))
        catalog.fillIn("CiAccount", listOf("\$mail", "email"))
        assertEquals(listOf("\$mail"), store.queried.mapNotNull { fills[it.statement] })

        // The graph engines always named the copy for the user's name: nothing to fill in again.
        val cypher = LowerCopyCatalog(RecordingStore(DatabaseType.NEO4J), { listOf(LowerCopyStatements.entry("CiAccount", "\$mail")) }, refresh = Runnable::run)
        assertEquals(setOf(RecordedCopy("CiAccount", "\$mail")), cypher.stored())
    }

    /**
     * A record written before the stamp, `{}`, or by another lowering, was lowered otherwise: the JVM's, an older table's or
     * the database's own `lower` (liberation-data/drivine-cypher-spec#960, #953). It counts as not filled in, for a lookup,
     * for the planner and for a fill, and the fill stamps it again.
     */
    @Test
    fun `on a SQL store a record with no lowering or another is not filled in, is left out of what the planner reads, and is filled in and stamped again`() {
        listOf<Pair<DatabaseType, () -> LowerCopyStatements>>(
            DatabaseType.POSTGRES to { PostgresLowerCopies(PostgresGraph("g")) },
            DatabaseType.SQLITE to { SqliteLowerCopies(SqliteGraph("g")) },
        ).forEach { (type, made) ->
            val statements = made()
            val rows = listOf(
                mapOf("label" to "Stale", "properties" to listOf("email"), "lowering" to "0123456789abcdef"),
                mapOf("label" to "Unstamped", "properties" to listOf("email")),
                mapOf("label" to "Current", "properties" to listOf("email"), "lowering" to OracleLowerCopies.LOWERING),
            )
            val fills = listOf("Stale", "Unstamped", "Current").associateBy { statements.fill(it, "email") }
            val grammar = if (type == DatabaseType.POSTGRES) PostgresSchemaGrammar(PostgresGraph("g")) else SqliteSchemaGrammar(SqliteGraph("g"))
            val store = RecordingStore(type, ddl = grammar, graphName = "g") { ran -> if (ran.statement in fills) listOf(0) else emptyList<Any?>() }
            val catalog = LowerCopyCatalog(store, { rows }, refresh = Runnable::run)

            assertFalse(catalog.filledIn("Stale", "email"), "$type")
            assertFalse(catalog.filledIn("Unstamped", "email"), "$type")
            assertTrue(catalog.filledIn("Current", "email"), "$type")
            assertEquals(setOf(RecordedCopy("Current", "email", OracleLowerCopies.LOWERING)), catalog.stored(), "$type")

            listOf("Stale", "Unstamped", "Current").forEach { catalog.fillIn(it, listOf("email")) }
            assertEquals(listOf("Stale", "Unstamped"), store.queried.mapNotNull { fills[it.statement] }, "$type")
            assertEquals(listOf("Stale", "Unstamped"), store.executed.filter { it.statement == statements.record }.map { it.parameters["label"] }, "$type")
            // Recorded by this process with the current lowering, each is filled in now.
            assertTrue(catalog.filledIn("Stale", "email"), "$type")
        }
    }

    // ----- The items that ignore case -----

    @Test
    fun `an item that ignores case is made over the copies, named apart from one that does not`() {
        val range = RangeIndexSpec("CiAccount", "email", ignoreCase = true)
        assertEquals("CiAccount_email_ci_range", range.effectiveName)
        assertEquals(RangeIndexSpec("CiAccount", listOf(LowerCopies.of("email")), "CiAccount_email_ci_range"), range.made())
        assertEquals("RANGE_INDEX:CiAccount:__drivine.lower.email:CiAccount_email_ci_range", range.inventoryKey)
        assertEquals(RangeIndexSpec("CiAccount", "email"), RangeIndexSpec("CiAccount", "email").made())

        val unique = UniquenessConstraintSpec("CiAccount", "email", nodeIdProperty = "id", ignoreCase = true)
        assertEquals(UniquenessConstraintSpec("CiAccount", listOf(LowerCopies.of("email")), "CiAccount_email_ci_unique", "id"), unique.made())
        assertEquals(TextIndexSpec("CiAccount", LowerCopies.of("email"), "CiAccount_email_ci_text"), TextIndexSpec("CiAccount", "email", ignoreCase = true).made())

        // The marker's inventory keys, which the other libraries write alike.
        assertEquals("UNIQUENESS_CONSTRAINT:CiAccount:__drivine.lower.email:CiAccount_email_ci_unique", unique.inventoryKey)
        assertEquals("TEXT_INDEX:CiAccount:__drivine.lower.email:CiAccount_email_ci_text", TextIndexSpec("CiAccount", "email", ignoreCase = true).inventoryKey)
        assertEquals(
            "RANGE_INDEX:CiAccount:__drivine.lower.email,__drivine.lower.name:CiAccount_email_name_ci_range",
            RangeIndexSpec("CiAccount", listOf("email", "name"), ignoreCase = true).inventoryKey,
        )
    }

    @Test
    fun `a catalog keeps an item that ignores case apart from one over the property itself`() {
        val plain = RangeIndexSpec("CiAccount", "email")
        val lowered = RangeIndexSpec("CiAccount", "email", ignoreCase = true)
        assertEquals(listOf(plain, lowered), SchemaCatalog.of(plain, lowered, lowered).indexes)
    }

    @Test
    fun `a Kotlin caller compiled before ignoreCase, which left a default out, still links`() {
        // The synthetic constructors such a caller links to: bit i of the mask is set where it left parameter i out.
        val text = String::class.java
        val list = List::class.java
        val mask = Int::class.javaPrimitiveType
        val marker = kotlin.jvm.internal.DefaultConstructorMarker::class.java

        assertEquals(RangeIndexSpec("L", "p"), RangeIndexSpec::class.java.getConstructor(text, list, text, mask, marker).newInstance("L", listOf("p"), null, 4, null))
        assertEquals(RangeIndexSpec("L", "p", "n"), RangeIndexSpec::class.java.getConstructor(text, text, text, mask, marker).newInstance("L", "p", "n", 0, null))
        assertEquals(
            UniquenessConstraintSpec("L", "p"),
            UniquenessConstraintSpec::class.java.getConstructor(text, list, text, text, mask, marker).newInstance("L", listOf("p"), null, null, 12, null),
        )
        assertEquals(
            UniquenessConstraintSpec("L", "p", nodeIdProperty = "id"),
            UniquenessConstraintSpec::class.java.getConstructor(text, text, text, text, mask, marker).newInstance("L", "p", null, "id", 4, null),
        )
        assertEquals(TextIndexSpec("L", "p"), TextIndexSpec::class.java.getConstructor(text, text, text, mask, marker).newInstance("L", "p", null, 4, null))
    }

    @Test
    fun `a Kotlin caller compiled before ignoreCase that copies a spec still links, and keeps ignoreCase`() {
        // The copy and copy$default such a caller links to: bit i of the mask is set where it left parameter i out.
        val text = String::class.java
        val list = List::class.java
        val mask = Int::class.javaPrimitiveType
        val marker = Any::class.java
        val range = RangeIndexSpec("L", "p", ignoreCase = true)
        val textIndex = TextIndexSpec("L", "p", ignoreCase = true)
        val unique = UniquenessConstraintSpec("L", "p", nodeIdProperty = "id", ignoreCase = true)

        assertEquals(range.copy(name = "n"), RangeIndexSpec::class.java.getMethod("copy", text, list, text).invoke(range, "L", listOf("p"), "n"))
        assertEquals(
            range.copy(label = "M"),
            RangeIndexSpec::class.java.getMethod("copy\$default", RangeIndexSpec::class.java, text, list, text, mask, marker).invoke(null, range, "M", null, null, 6, null),
        )
        assertEquals(textIndex.copy(name = "n"), TextIndexSpec::class.java.getMethod("copy", text, text, text).invoke(textIndex, "L", "p", "n"))
        assertEquals(
            textIndex.copy(property = "q"),
            TextIndexSpec::class.java.getMethod("copy\$default", TextIndexSpec::class.java, text, text, text, mask, marker).invoke(null, textIndex, null, "q", null, 5, null),
        )
        assertEquals(
            unique.copy(name = "n"),
            UniquenessConstraintSpec::class.java.getMethod("copy", text, list, text, text).invoke(unique, "L", listOf("p"), "n", "id"),
        )
        assertEquals(
            unique.copy(nodeIdProperty = "key"),
            UniquenessConstraintSpec::class.java.getMethod("copy\$default", UniquenessConstraintSpec::class.java, text, list, text, text, mask, marker)
                .invoke(null, unique, null, null, null, "key", 7, null),
        )
    }

    @Test
    fun `an annotation that ignores case gives a spec that does, on a CaseInsensitive field and no other`() {
        val specs = FragmentSchemaScanner.scan(Member::class.java, null)
        assertTrue(UniquenessConstraintSpec("Member", "email", nodeIdProperty = "id", ignoreCase = true) in specs, "$specs")
        assertTrue(RangeIndexSpec("Member", "email", ignoreCase = true) in specs, "$specs")

        val refused = assertFailsWith<DrivineException> { FragmentSchemaScanner.scan(Uncopied::class.java, null) }
        assertContains(refused.message!!, "'email' is not the property of a @CaseInsensitive field")
    }

    @Test
    fun `FalkorDB is refused a constraint over a copy, which GRAPH CONSTRAINT cannot name`() {
        val refused = assertFailsWith<DrivineException> {
            FalkorDbSchemaGrammar().requireConstrainable(UniquenessConstraintSpec("CiAccount", "email", ignoreCase = true).made())
        }
        assertContains(refused.message!!, "FalkorDB/FalkorDB/issues/551")
        FalkorDbSchemaGrammar().requireConstrainable(UniquenessConstraintSpec("CiAccount", "email"))
    }

    @NodeFragment(labels = ["Plain"])
    data class Plain(@NodeId val id: String, val email: String? = null)

    @NodeFragment(labels = ["Counted"])
    data class Counted(@NodeId val id: String, @CaseInsensitive val count: Int = 0)

    @NodeFragment(labels = ["Member"])
    data class Member(@NodeId val id: String, @CaseInsensitive @Unique(ignoreCase = true) @RangeIndex(ignoreCase = true) val email: String? = null)

    @NodeFragment(labels = ["Uncopied"])
    data class Uncopied(@NodeId val id: String, @Unique(ignoreCase = true) val email: String? = null)

    @NodeFragment(labels = ["Renamed"])
    data class Renamed(@NodeId val id: String, @CaseInsensitive @GraphProperty("e_mail") @RangeIndex(ignoreCase = true) val email: String? = null)

    class RenamedQueryDsl(override val nodeAlias: String = "n") : NodeReference {
        val email = StringPropertyReference(nodeAlias, "e_mail")
    }
}
