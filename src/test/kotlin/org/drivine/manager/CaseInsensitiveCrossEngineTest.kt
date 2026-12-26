package org.drivine.manager

import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import com.fasterxml.jackson.databind.ObjectMapper
import org.drivine.DrivineException
import org.drivine.backend.GraphBackend
import org.drivine.backend.GraphBackends
import org.drivine.backend.LowerCopyLookups
import org.drivine.backend.oracle.OracleBackend
import org.drivine.backend.GraphStatement
import org.drivine.backend.oracle.OracleGraph
import org.drivine.backend.oracle.OracleSql
import org.drivine.connection.DatabaseType
import org.drivine.connection.FalkorDbConnectionProvider
import org.drivine.connection.Neo4jConnectionProvider
import org.drivine.mapper.Neo4jObjectMapper
import org.drivine.mapper.SubtypeRegistry
import org.drivine.model.LowerCopies
import org.drivine.oracle.OracleTestDatabase
import org.drivine.oracle.OracleTests
import org.drivine.postgres.PostgresTestDatabase
import org.drivine.postgres.PostgresTests
import org.drivine.backend.sqlite.SqliteFunctions
import org.drivine.backend.sqlite.SqliteGraph
import org.drivine.backend.sqlite.SqliteLowerCopies
import org.drivine.backend.sqlite.SqliteSql
import org.drivine.backend.postgres.PostgresSql
import org.drivine.query.sqlStatement
import org.drivine.sqlite.SqliteTestDatabase
import org.drivine.query.QuerySpecification
import org.drivine.query.dsl.GraphQuerySpec
import org.drivine.query.dsl.containsIgnoreCase
import org.drivine.query.dsl.eqIgnoreCase
import org.drivine.query.dsl.query
import org.drivine.query.grammar.CypherDialect
import org.drivine.schema.EnsureResult
import org.drivine.schema.LowerCopyCatalog
import org.drivine.schema.StoreYaml
import org.drivine.backend.oracle.OracleLowerCopies
import org.drivine.backend.postgres.PostgresGraph
import org.drivine.backend.postgres.PostgresLowerCopies
import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import org.slf4j.LoggerFactory
import org.drivine.schema.RangeIndexSpec
import org.drivine.schema.TextIndexSpec
import org.drivine.schema.UniquenessConstraintSpec
import org.drivine.test.SharedFalkorDb
import org.drivine.test.SharedMemgraph
import org.drivine.test.SharedNeo4j
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assumptions.assumeFalse
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.neo4j.driver.AuthTokens
import org.neo4j.driver.GraphDatabase
import org.neo4j.driver.summary.Plan
import org.testcontainers.containers.GenericContainer
import org.testcontainers.containers.Neo4jContainer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import sample.caseinsensitive.CiAccount
import sample.caseinsensitive.CiAccountQueryDsl
import sample.caseinsensitive.CiAccountView
import sample.caseinsensitive.CiAccountViewQueryDsl
import sample.caseinsensitive.CiDollar
import sample.caseinsensitive.CiDollarMember
import sample.caseinsensitive.CiDollarQueryDsl
import sample.caseinsensitive.CiEmailQueryDsl
import sample.caseinsensitive.CiHealed
import sample.caseinsensitive.CiNameQueryDsl
import sample.caseinsensitive.CiPlace
import sample.caseinsensitive.CiLate
import sample.caseinsensitive.CiUnicode
import sample.caseinsensitive.CiLong
import sample.caseinsensitive.CiLongLate
import sample.caseinsensitive.CiMember
import sample.caseinsensitive.CiPlanned
import sample.caseinsensitive.CiRedone
import sample.caseinsensitive.CiReturning
import sample.caseinsensitive.CiReturningPlain

/**
 * `@CaseInsensitive`: a save keeps a lowercased copy of the property, which loads do not see; an
 * index that ignores case is made over the copy, and ensuring it fills the copy in on the nodes saved
 * before; once it has, `eqIgnoreCase` and `containsIgnoreCase` compare with the copy, which the index
 * serves. Verified on Neo4j, FalkorDB, Memgraph, Oracle, Postgres and SQLite.
 */
abstract class CaseInsensitiveContract {

    abstract val pm: PersistenceManager

    private val stateless: StatelessGraphObjectManager
        get() = StatelessGraphObjectManager(pm, Neo4jObjectMapper.instance, SubtypeRegistry())

    private fun run(cypher: String) = pm.execute(QuerySpecification.withStatement(cypher))

    /** The copy of the email the node of [label] with [id] keeps; null when it keeps none. */
    private fun copy(label: String, id: String): String? =
        pm.query(QuerySpecification.withStatement("MATCH (n:$label {id: '$id'}) RETURN n.`${LowerCopies.of("email")}`").transform(String::class.java)).singleOrNull()

    private fun account(id: String): CiAccount = assertNotNull(stateless.load(id, CiAccount::class.java))

    /** The ids of the [CiAccount]s whose email equals [email], whatever its case. */
    private fun accountsNamed(email: String): Set<String> =
        stateless.loadAll(CiAccount::class.java, CiAccountQueryDsl.INSTANCE) { where { query.email eqIgnoreCase email } }.map { it.id }.toSet()

    /** The statement a load of [graphClass] whose email equals [email], whatever its case, is written as. */
    internal fun lookup(graphClass: Class<*>, email: String, contains: Boolean = false): GraphStatement {
        val spec = GraphQuerySpec(CiEmailQueryDsl.INSTANCE).apply {
            where { if (contains) query.email containsIgnoreCase email else query.email eqIgnoreCase email }
        }
        return backend().loadAll(graphClass, spec).statement
    }

    /** The backend the object managers write statements with. */
    internal open fun backend(): GraphBackend = GraphBackends.of(pm, Neo4jObjectMapper.instance)

    /** Whether [statement] reads the lowercased copy of the email. */
    private fun readsCopy(statement: GraphStatement): Boolean = LowerCopies.of("email") in statement.statement

    /** What the store records of the copies filled in. */
    private fun recorded(): Set<Pair<String, String>> = assertNotNull(pm.indexes.lowerCopies).stored().map { it.label to it.property }.toSet()

    /** Forgets what the store records of copies filled in, as on a store where none has been. */
    open fun forgetCopies() = Unit

    @BeforeEach
    fun clean() {
        run("MATCH (n) DETACH DELETE n")
        forgetCopies()
    }

    // ----- The copy -----

    @Test
    fun `a save writes the lowercased copy, a load and a flat bag do not see it, and it follows the property`() {
        stateless.save(CiAccount("a1", "Ann@Example.COM", "Ann", extra = mapOf("tier" to "gold")))
        assertEquals("ann@example.com", copy("CiAccount", "a1"))

        val loaded = account("a1")
        assertEquals("Ann@Example.COM", loaded.email)
        assertEquals(mapOf<String, Any?>("tier" to "gold"), loaded.extra)

        stateless.save(loaded.copy(email = "ANNE@Example.com"))
        assertEquals("anne@example.com", copy("CiAccount", "a1"))

        // A save of another field leaves the copy as the property is.
        stateless.save(account("a1").copy(name = "Anne"))
        assertEquals("anne@example.com", copy("CiAccount", "a1"))

        stateless.save(account("a1").copy(email = null), nullPolicy = NullPolicy.CLEAR)
        assertNull(copy("CiAccount", "a1"))
        assertEquals(mapOf<String, Any?>("tier" to "gold"), account("a1").extra)

        assertNotNull(stateless.create(CiAccount("a2", "Bea@X.com")))
        assertEquals("bea@x.com", copy("CiAccount", "a2"))
    }

    @Test
    fun `saveAll, its named fields, patch and patchAll each keep the copy in step`() {
        stateless.saveAll(listOf(CiAccount("a1", "One@X.com"), CiAccount("a2", "Two@X.com")))
        assertEquals("one@x.com", copy("CiAccount", "a1"))
        assertEquals("two@x.com", copy("CiAccount", "a2"))

        stateless.saveAll(listOf(CiAccount("a1", "Uno@X.com", "not written")), only = setOf(CiAccount::email))
        assertEquals("uno@x.com", copy("CiAccount", "a1"))
        assertNull(account("a1").name)

        stateless.saveAll(listOf(CiAccount("a2", "Dos@X.com", "Two")), except = setOf(CiAccount::name))
        assertEquals("dos@x.com", copy("CiAccount", "a2"))

        stateless.patch("a1", CiAccount::class.java, CiAccountQueryDsl.INSTANCE) { fields { query.email setTo "Eins@X.com" } }
        assertEquals("eins@x.com", copy("CiAccount", "a1"))

        stateless.patchAll(listOf(CiAccount("a1", "Un@X.com"), CiAccount("a2", "Deux@X.com")), only = setOf(CiAccount::email))
        assertEquals("un@x.com", copy("CiAccount", "a1"))
        assertEquals("deux@x.com", copy("CiAccount", "a2"))

        stateless.patchAll(listOf(CiAccount("a2", null)), nullPolicy = NullPolicy.CLEAR, only = setOf(CiAccount::email))
        assertNull(copy("CiAccount", "a2"))
    }

    @Test
    fun `the copy is no part of whether a save changed the node`() {
        stateless.save(CiAccount("a1", "Ann@X.com", "Ann"))
        val loaded = account("a1")
        // Written by Cypher of the test's own, which keeps no copy.
        run("MATCH (n:CiAccount {id: 'a1'}) REMOVE n.`${LowerCopies.of("email")}`")

        val saved = stateless.save(loaded)
        assertEquals(loaded.stamp, saved.stamp)
        assertEquals("ann@x.com", copy("CiAccount", "a1"))
        // Saved again as it is, beside the copy it now has.
        assertEquals(saved.stamp, stateless.save(saved).stamp)
    }

    @Test
    fun `a patch writes the copy only on a node it changes`() {
        stateless.save(CiAccount("a1", "Ann@X.com"))
        run("MATCH (n:CiAccount {id: 'a1'}) REMOVE n.`${LowerCopies.of("email")}`")
        val stamp = account("a1").stamp

        stateless.patch("a1", CiAccount::class.java, CiAccountQueryDsl.INSTANCE) { fields { query.email setTo "Ann@X.com" } }
        assertNull(copy("CiAccount", "a1"))
        assertEquals(stamp, account("a1").stamp)

        stateless.patch("a1", CiAccount::class.java, CiAccountQueryDsl.INSTANCE) { fields { query.email setTo "Anne@X.com" } }
        assertEquals("anne@x.com", copy("CiAccount", "a1"))
    }

    @Test
    fun `update reads past the copy, on Neo4j where it compares each field as loaded`() {
        stateless.save(CiAccount("a1", "Ann@X.com", "Ann", extra = mapOf("tier" to "gold")))

        val updated = assertNotNull(stateless.update("a1", CiAccount::class.java) { it.copy(name = "Anne") })
        assertEquals("Anne", updated.name)
        assertEquals("Anne", account("a1").name)
        assertEquals("ann@x.com", copy("CiAccount", "a1"))
    }

    // ----- The lookup -----

    @Test
    fun `before the copies are filled in a lookup lowercases the property, and after it compares with the copy`() {
        // Nodes saved before there were copies.
        run("CREATE (:CiLate {id: 'l1', email: 'Ann@X.com'}), (:CiLate {id: 'l2', email: 'bob@x.com'})")
        assertNull(copy("CiLate", "l1"))
        fun found(email: String, contains: Boolean = false): Set<String> = stateless.loadAll(CiLate::class.java, CiEmailQueryDsl.INSTANCE) {
            where { if (contains) query.email containsIgnoreCase email else query.email eqIgnoreCase email }
        }.map { it.id }.toSet()

        assertFalse(readsCopy(lookup(CiLate::class.java, "ANN@x.com")))
        assertEquals(setOf("l1"), found("ANN@x.com"))
        assertEquals(setOf("l1"), found("NN@X", contains = true))

        assertTrue(pm.indexes.ensure(RangeIndexSpec("CiLate", "email", ignoreCase = true)) is EnsureResult.Created)
        assertEquals("ann@x.com", copy("CiLate", "l1"))
        assertEquals("bob@x.com", copy("CiLate", "l2"))
        assertContains(recorded(), "CiLate" to "email")

        assertTrue(readsCopy(lookup(CiLate::class.java, "ANN@x.com")))
        assertTrue(readsCopy(lookup(CiLate::class.java, "NN@X", contains = true)))
        assertEquals(setOf("l1"), found("ANN@x.com"))
        assertEquals(setOf("l1"), found("NN@X", contains = true))
        assertEquals(setOf("l1", "l2"), found("@x.COM", contains = true))
        // An empty value is looked up on the property itself: Oracle keeps no copy of an empty text.
        assertFalse(readsCopy(lookup(CiLate::class.java, "")))
        // Ensured again, the index is there and the copies are recorded: nothing is filled in.
        assertTrue(pm.indexes.ensure(RangeIndexSpec("CiLate", "email", ignoreCase = true)) is EnsureResult.AlreadyMatching)
    }

    @Test
    fun `a text of 40,001 characters is saved with its copy, and found by eqIgnoreCase once the index is there`() {
        assumeFalse(this is CaseInsensitiveFalkorDbTest, "FalkorDB finds no node by eqIgnoreCase on a text this long")
        val spec = RangeIndexSpec("CiLong", "email", ignoreCase = true)
        pm.indexes.drop(spec)
        val long = "Ab".repeat(20_000) + "C"
        stateless.saveAll(listOf(CiLong("g1", long), CiLong("g2", "Ann@X.com"), CiLong("g3", long + "d"), CiLong("g4", "Ab")))
        assertEquals(long.lowercase(), copy("CiLong", "g1"))
        // Saved again as an empty text, the copy goes on Oracle, which keeps an empty text as null; elsewhere it is empty.
        stateless.save(CiLong("g4", ""))
        if (this is CaseInsensitiveOracleTest) assertNull(copy("CiLong", "g4")) else assertTrue(copy("CiLong", "g4").isNullOrEmpty())

        try {
            if (this is CaseInsensitiveNeo4jTest) {
                // Neo4j cannot hold a text this long in a range index: the index's build fails, which ensure throws,
                // naming the index, and the lookup reads the label's nodes.
                val failed = assertFailsWith<DrivineException> { pm.indexes.ensure(spec) }
                assertContains(failed.message!!, "'CiLong_email_ci_range'")
                assertContains(failed.message!!, "too large for the index")
            } else {
                pm.indexes.ensure(spec)
            }
            assertLongFound(long)
        } finally {
            // Dropped, so that a failed index on Neo4j is not waited for by a test after this one.
            pm.indexes.drop(spec)
        }
    }

    private fun assertLongFound(long: String) {
        fun found(email: String): Set<String> = stateless.loadAll(CiLong::class.java, CiEmailQueryDsl.INSTANCE) {
            where { query.email eqIgnoreCase email }
        }.map { it.id }.toSet()
        assertTrue(readsCopy(lookup(CiLong::class.java, long.uppercase())))
        assertEquals(setOf("g1"), found(long.uppercase()))
        assertEquals(setOf("g2"), found("ann@x.COM"))
        assertEquals(emptySet(), found(long.dropLast(1)))
        assertEquals(long, assertNotNull(stateless.load("g1", CiLong::class.java)).email)
    }

    /**
     * A lookup by a text whose copy has no index key, past 4,000 bytes, keeps the nodes of its own label: another label's
     * node with an equal copy isn't one of them. On Oracle the statement leaves out its own test of the label only where
     * the module's answer says every row the condition keeps carries it (#844, drivine-cypher-spec#373).
     */
    @Test
    fun `a long text found by eqIgnoreCase through the index is found among its own label's nodes alone`() {
        assumeFalse(this is CaseInsensitiveFalkorDbTest, "FalkorDB finds no node by eqIgnoreCase on a text this long")
        val spec = RangeIndexSpec("CiLong", "email", ignoreCase = true)
        val long = "Xy".repeat(2_500) + "Z"
        stateless.saveAll(listOf(CiLong("own", long)))
        stateless.saveAll(listOf(CiLongLate("other", long)))
        try {
            // 5,001 characters, which Neo4j's range index holds too, where the 40,001 above are too long for it.
            pm.indexes.ensure(spec)
            assertTrue(readsCopy(lookup(CiLong::class.java, long.uppercase())))
            val found = stateless.loadAll(CiLong::class.java, CiEmailQueryDsl.INSTANCE) { where { query.email eqIgnoreCase long.uppercase() } }
            assertEquals(setOf("own"), found.map { it.id }.toSet())
        } finally {
            pm.indexes.drop(spec)
        }
    }

    @Test
    fun `ensuring the index fills in the copy of a node saved before with a text of 5,000 bytes, and a lookup finds it`() {
        assumeFalse(this is CaseInsensitiveFalkorDbTest, "FalkorDB finds no node by eqIgnoreCase on a text this long")
        val spec = RangeIndexSpec("CiLongLate", "email", ignoreCase = true)
        pm.indexes.drop(spec)
        val long = "Ab".repeat(2_500)
        // 2,800 characters of 4,200 bytes: past what Oracle reads a text as, though fewer than 4,000 characters.
        // Only its ASCII is lowercased, as Memgraph's toLower lowercases nothing else.
        val wide = "éA".repeat(1_400)
        pm.execute(
            QuerySpecification.withStatement(
                "CREATE (:CiLongLate {id: 'l1', email: \$long}), (:CiLongLate {id: 'l2', email: 'Bob@X.com'}), " +
                    "(:CiLongLate {id: 'l3', email: ''}), (:CiLongLate {id: 'l4', email: '', `${LowerCopies.of("email")}`: 'stale'}), " +
                    "(:CiLongLate {id: 'l5', email: \$wide})",
            ).bind(mapOf("long" to long, "wide" to wide)),
        )
        assertNull(copy("CiLongLate", "l1"))

        pm.indexes.ensure(spec)
        assertEquals(long.lowercase(), copy("CiLongLate", "l1"))
        assertEquals("bob@x.com", copy("CiLongLate", "l2"))
        // The copy of an empty text is empty, or on Oracle, which keeps an empty text as null, there is none.
        assertTrue(copy("CiLongLate", "l3").isNullOrEmpty())
        assertTrue(copy("CiLongLate", "l4").isNullOrEmpty())
        if (this is CaseInsensitiveOracleTest) assertNull(copy("CiLongLate", "l4"))
        assertEquals(wide.lowercase(), copy("CiLongLate", "l5"))
        assertContains(recorded(), "CiLongLate" to "email")
        fun found(email: String): Set<String> = stateless.loadAll(CiLongLate::class.java, CiEmailQueryDsl.INSTANCE) {
            where { query.email eqIgnoreCase email }
        }.map { it.id }.toSet()
        assertTrue(readsCopy(lookup(CiLongLate::class.java, long.uppercase())))
        assertEquals(setOf("l1"), found(long.uppercase()))
        assertEquals(setOf("l2"), found("BOB@x.com"))
        assertEquals(setOf("l5"), found(wide))
        // Filled in again, the copies stay as the properties are.
        assertNotNull(pm.indexes.lowerCopies).fillIn("CiLongLate", listOf("email"), again = true)
        assertEquals(long.lowercase(), copy("CiLongLate", "l1"))
        assertTrue(copy("CiLongLate", "l4").isNullOrEmpty())
        assertEquals(wide.lowercase(), copy("CiLongLate", "l5"))
    }

    @Test
    fun `managers recording copies at once each keep theirs, and record each once`() {
        val copies = assertNotNull(pm.indexes.lowerCopies)
        val properties = (1..4).map { "p$it" }
        val start = CountDownLatch(1)
        // Each property twice: two record the same copy at once, and others different ones beside them.
        val pool = Executors.newFixedThreadPool(properties.size * 2)
        try {
            val recording = (properties + properties).map { property ->
                pool.submit { start.await(); copies.fillIn("CiLate", listOf(property), again = true) }
            }
            start.countDown()
            recording.forEach { it.get(1, TimeUnit.MINUTES) }
        } finally {
            pool.shutdownNow()
        }
        assertEquals(properties.map { "CiLate" to it }.toSet(), recorded().filter { it.first == "CiLate" }.toSet())
    }

    @Test
    fun `recreate fills the copies in again, where a write that bypassed Drivine left one out of step`() {
        val spec = RangeIndexSpec("CiRedone", "email", ignoreCase = true)
        stateless.save(CiRedone("l1", "Ann@X.com"))
        pm.indexes.ensure(spec)
        // Written by Cypher of the test's own, which keeps no copy.
        run("MATCH (n:CiRedone {id: 'l1'}) SET n.email = 'Anne@X.com'")
        run("CREATE (:CiRedone {id: 'l2', email: 'Bob@X.com'})")

        // The copies are recorded as filled in, so ensure leaves them as they are.
        assertTrue(pm.indexes.ensure(spec) is EnsureResult.AlreadyMatching)
        assertEquals("ann@x.com", copy("CiRedone", "l1"))
        assertNull(copy("CiRedone", "l2"))

        pm.indexes.recreate(spec)
        assertEquals("anne@x.com", copy("CiRedone", "l1"))
        assertEquals("bob@x.com", copy("CiRedone", "l2"))
    }

    @Test
    fun `Cypher of your own keeps no copy, and one that sets the copy too, or a recreate after it, is found by a lookup`() {
        val spec = RangeIndexSpec("CiRedone", "email", ignoreCase = true)
        stateless.save(CiRedone("c1", "Ann@X.com"))
        pm.indexes.ensure(spec)
        fun found(email: String): Set<String> = stateless.loadAll(CiRedone::class.java, CiEmailQueryDsl.INSTANCE) {
            where { query.email eqIgnoreCase email }
        }.map { it.id }.toSet()
        assertTrue(readsCopy(lookup(CiRedone::class.java, "ann@x.com")))

        // Run as written, or translated to SQL, a write adds nothing: the copy is stale, or missing.
        run("MATCH (n:CiRedone {id: 'c1'}) SET n.email = 'Anne@X.com'")
        run("CREATE (:CiRedone {id: 'c2', email: 'Bob@X.com'})")
        assertEquals(emptySet(), found("ANNE@x.com"))
        assertEquals(setOf("c1"), found("ann@x.com"))
        assertEquals(emptySet(), found("bob@x.com"))

        // The documented workaround: the copy set in the same statement, in a SET of its own.
        run("MATCH (n:CiRedone {id: 'c1'}) SET n.email = 'Cat@X.com' SET ${LowerCopies.setClause("n", "email")}")
        run("CREATE (n:CiRedone {id: 'c3', email: 'Dan@X.com'}) SET ${LowerCopies.setClause("n", "email")}")
        assertEquals(setOf("c1"), found("CAT@x.com"))
        assertEquals(setOf("c3"), found("dan@X.COM"))

        // A REMOVE of the property leaves the copy, so the node is found by its old value; the same SET after it removes the copy.
        run("MATCH (n:CiRedone {id: 'c1'}) REMOVE n.email")
        assertEquals("cat@x.com", copy("CiRedone", "c1"))
        assertEquals(setOf("c1"), found("cat@x.com"))
        run("MATCH (n:CiRedone {id: 'c3'}) REMOVE n.email SET ${LowerCopies.setClause("n", "email")}")
        assertNull(copy("CiRedone", "c3"))
        assertEquals(emptySet(), found("dan@x.com"))

        // Or a recreate after the writes, which fills every copy of the label in again.
        pm.indexes.recreate(spec)
        assertEquals(setOf("c2"), found("BOB@x.com"))
        assertNull(copy("CiRedone", "c1"))
        assertEquals(emptySet(), found("cat@x.com"))
    }

    @Test
    fun `an index made anew fills the copies in again, which went out of step while the field was not CaseInsensitive`() {
        val spec = RangeIndexSpec("CiReturning", "email", ignoreCase = true)
        pm.indexes.drop(spec)
        stateless.save(CiReturning("r1", "Ann@X.com"))
        pm.indexes.ensure(spec)
        // The annotation is taken away: the index goes, and a save leaves the copy as it was.
        pm.indexes.drop(spec)
        stateless.save(CiReturningPlain("r1", "Bob@X.com"))
        assertEquals("ann@x.com", copy("CiReturning", "r1"))

        // Given back, the copies are still recorded; the index made anew fills them in again all the same.
        assertTrue(pm.indexes.ensure(spec) is EnsureResult.Created)
        assertEquals("bob@x.com", copy("CiReturning", "r1"))
        fun found(email: String): Set<String> = stateless.loadAll(CiReturning::class.java, CiEmailQueryDsl.INSTANCE) {
            where { query.email eqIgnoreCase email }
        }.map { it.id }.toSet()
        assertTrue(readsCopy(lookup(CiReturning::class.java, "BOB@x.com")))
        assertEquals(setOf("r1"), found("BOB@x.com"))
        assertEquals(emptySet(), found("ann@x.com"))
    }

    @Test
    fun `a constraint made anew fills the copies in again, and is held to the copies as they are now`() {
        assumeFalse(this is CaseInsensitiveFalkorDbTest, "FalkorDB makes no constraint over the copy")
        val spec = UniquenessConstraintSpec("CiReturning", "email", ignoreCase = true)
        // The index of the test beside this one would stand in the way of the constraint on Neo4j.
        pm.indexes.drop(RangeIndexSpec("CiReturning", "email", ignoreCase = true))
        pm.constraints.drop(spec)
        stateless.saveAll(listOf(CiReturning("r1", "Ann@X.com"), CiReturning("r2", "Bob@X.com")))
        pm.constraints.ensure(spec)
        pm.constraints.drop(spec)
        // Saved while the field was not @CaseInsensitive: its copy says Ann, though its email is now Bob's.
        stateless.save(CiReturningPlain("r1", "BOB@x.com"))

        val result = pm.constraints.ensure(spec)
        assertTrue(result is EnsureResult.Violation, "$result")
        assertEquals("bob@x.com", copy("CiReturning", "r1"))
    }

    @Test
    fun `a view's save keeps the copies of its root and its targets, and a lookup on its root compares with the copy`() {
        pm.indexes.ensure(RangeIndexSpec("CiAccount", "email", ignoreCase = true))
        stateless.save(CiAccountView(CiAccount("a1", "Ann@X.com"), friends = listOf(CiAccount("f1", "Bob@X.com"))))
        assertEquals("ann@x.com", copy("CiAccount", "a1"))
        assertEquals("bob@x.com", copy("CiAccount", "f1"))

        val spec = GraphQuerySpec(CiAccountViewQueryDsl.INSTANCE).apply {
            where {
                query.account.email eqIgnoreCase "ANN@x.com"
                query.friends.email eqIgnoreCase "bob@X.COM"
            }
        }
        assertTrue(readsCopy(backend().loadAll(CiAccountView::class.java, spec).statement))
        val found = stateless.loadAll(CiAccountView::class.java, CiAccountViewQueryDsl.INSTANCE) {
            where {
                query.account.email eqIgnoreCase "ANN@x.com"
                query.friends.email eqIgnoreCase "bob@X.COM"
            }
        }
        assertEquals(listOf("a1"), found.map { it.account.id })
    }

    @Test
    fun `count, deleteAll and a patch's predicate compare with the copy too`() {
        pm.indexes.ensure(RangeIndexSpec("CiAccount", "email", ignoreCase = true))
        stateless.saveAll(listOf(CiAccount("a1", "Ann@X.com"), CiAccount("a2", "Bob@X.com")))

        assertEquals(setOf("a1"), accountsNamed("aNN@x.COM"))
        assertEquals(1L, stateless.count(CiAccount::class.java, CiAccountQueryDsl.INSTANCE) { where { query.email eqIgnoreCase "BOB@x.com" } })
        val grouped = stateless.groups.load(CiAccount::class.java, CiAccountQueryDsl.INSTANCE) {
            where { query.email eqIgnoreCase "ann@X.COM" }
            val email = keyOrNull(query.email)
            rows { it[email] }
        }
        assertEquals(listOf<String?>("Ann@X.com"), grouped)

        val patched = stateless.patch("a1", CiAccount::class.java, CiAccountQueryDsl.INSTANCE) {
            fields { query.name setTo "Ann" }
            where { query.email eqIgnoreCase "ANN@X.COM" }
        }
        assertTrue(patched.applied)
        assertEquals("Ann", account("a1").name)

        assertEquals(1, stateless.deleteAll(CiAccount::class.java, CiAccountQueryDsl.INSTANCE) { where { query.email eqIgnoreCase "bob@X.COM" } })
        assertEquals(setOf("a1"), stateless.loadAll(CiAccount::class.java).map { it.id }.toSet())
    }

    @Test
    fun `a value is found ignoring case by itself, the database lowering both sides, whatever Unicode the JVM is of`() {
        // U+A7CB, of Unicode 16: the JVM's own lowercase() may not know it where the database does, or the other way round.
        // Saved before there were copies: a lookup lowercases the property and the value.
        run("CREATE (:CiUnicode {id: 'l1', email: '\uA7CBX@X.COM'})")
        fun found(email: String, contains: Boolean = false): Set<String> = stateless.loadAll(CiUnicode::class.java, CiEmailQueryDsl.INSTANCE) {
            where { if (contains) query.email containsIgnoreCase email else query.email eqIgnoreCase email }
        }.map { it.id }.toSet()
        assertFalse(readsCopy(lookup(CiUnicode::class.java, "\uA7CBX@X.COM")))
        assertEquals(setOf("l1"), found("\uA7CBX@X.COM"))
        assertEquals(setOf("l1"), found("\uA7CBX", contains = true))

        // Then on the copy, filled in and saved, the value lowercased by the database as the copy is.
        pm.indexes.ensure(RangeIndexSpec("CiUnicode", "email", ignoreCase = true))
        stateless.save(CiUnicode("l2", "Y\uA7CB@X.COM"))
        assertTrue(readsCopy(lookup(CiUnicode::class.java, "\uA7CBX@X.COM")))
        assertEquals(setOf("l1"), found("\uA7CBX@X.COM"))
        assertEquals(setOf("l2"), found("y\uA7CB@x.com"))
    }

    @Test
    fun `an index over the copy serves the lookup`() {
        seedPlanned(PLANNED)
        assertTrue(pm.indexes.ensure(RangeIndexSpec("CiPlanned", "email", ignoreCase = true)) is EnsureResult.Created)
        prepareForPlan()

        val statement = lookup(CiPlanned::class.java, "Planned-7@X.com")
        assertTrue(readsCopy(statement), statement.statement)
        assertIndexServes(statement)
        assertEquals(listOf("p7"), stateless.loadAll(CiPlanned::class.java, CiEmailQueryDsl.INSTANCE) { where { query.email eqIgnoreCase "PLANNED-7@x.com" } }.map { it.id })
    }

    /** Saves [count] [CiPlanned]s. */
    open fun seedPlanned(count: Int) {
        stateless.saveAll((0 until count).map { CiPlanned("p$it", "Planned-$it@X.com") })
    }

    /** Makes ready what the store plans a statement with, once the nodes and the index are there. */
    open fun prepareForPlan() = Unit

    /** Asserts the store reads [statement] through the index over the copy. */
    internal abstract fun assertIndexServes(statement: GraphStatement)

    // ----- Uniqueness -----

    @Test
    open fun `a uniqueness constraint that ignores case refuses an email beside another that differs only in case`() {
        val spec = UniquenessConstraintSpec("CiMember", "email", ignoreCase = true)
        stateless.saveAll(listOf(CiMember("m1", "a@x.com"), CiMember("m2", "A@x.com")))
        val violation = pm.constraints.ensure(spec)
        assertTrue(violation is EnsureResult.Violation, "$violation")

        stateless.delete("m2", CiMember::class.java)
        assertTrue(pm.constraints.ensure(spec) is EnsureResult.Created)
        assertNotNull(pm.constraints.find(spec))

        assertFailsWith<Exception> { stateless.save(CiMember("m3", "A@X.COM")) }
        assertEquals(setOf("m1"), stateless.loadAll(CiMember::class.java).map { it.id }.toSet())
        // One that differs in more than case is another email.
        stateless.save(CiMember("m4", "b@x.com"))

        // Written by Cypher of the test's own, which keeps no copy: recreate fills it in.
        run("CREATE (:CiMember {id: 'm5', email: 'C@x.com'})")
        pm.constraints.recreate(spec)
        assertEquals("c@x.com", copy("CiMember", "m5"))
    }

    // ----- A property named with a dollar (#950) -----

    /** The copy of the `$mail` the [CiDollar] of [id] keeps under [name]; null when it keeps none. */
    private fun dollarCopy(id: String, name: String = LowerCopies.of("\$mail")): String? =
        pm.query(QuerySpecification.withStatement("MATCH (n:CiDollar {id: '$id'}) RETURN n.`$name`").transform(String::class.java)).singleOrNull()

    /** The ids of the [CiDollar]s whose `$mail` equals [mail], whatever its case. */
    private fun dollarsNamed(mail: String): Set<String> =
        stateless.loadAll(CiDollar::class.java, CiDollarQueryDsl.INSTANCE) { where { query.mail eqIgnoreCase mail } }.map { it.id }.toSet()

    /**
     * Writes a [CiDollar] of [id] as a version before #950 saved one where its index was ensured, on a store that holds
     * `$mail` as `$$mail`: the property held so, and its copy under the held name, `__drivine.lower.$$mail`, which no
     * lookup reads. False, writing nothing, on a store that holds the property as it is named.
     */
    open fun seededAsBefore950(id: String, mail: String): Boolean = false

    @Test
    fun `a dollar-named property's copy is named for the user's name, and a node saved before its index and one after are found ignoring case (#950)`() {
        assumeFalse(this is CaseInsensitiveFalkorDbTest, "FalkorDB takes no property name that begins with \$")
        val spec = RangeIndexSpec("CiDollar", "\$mail", ignoreCase = true)
        pm.indexes.drop(spec)
        stateless.save(CiDollar("d1", "Ann@X.com"))
        assertEquals("ann@x.com", dollarCopy("d1"))
        assertEquals(setOf("d1"), dollarsNamed("ANN@x.com"))

        assertTrue(pm.indexes.ensure(spec) is EnsureResult.Created)
        stateless.save(CiDollar("d2", "Bob@X.com"))
        assertEquals("ann@x.com", dollarCopy("d1"))
        assertEquals("bob@x.com", dollarCopy("d2"))
        // No copy under the name a SQL store holds the property by, which no lookup reads.
        assertNull(dollarCopy("d2", LowerCopies.of("\$\$mail")))
        assertEquals("Bob@X.com", assertNotNull(stateless.load("d2", CiDollar::class.java)).mail)

        // Recorded under the user's name. What the schema planner reads of a SQL store leaves it out, to fill it in again.
        assertTrue(assertNotNull(pm.indexes.lowerCopies).filledIn("CiDollar", "\$mail"))
        assertContains(
            backend().loadAll(CiDollar::class.java, GraphQuerySpec(CiDollarQueryDsl.INSTANCE).apply { where { query.mail eqIgnoreCase "ann@x.com" } }).statement.statement,
            LowerCopies.of("\$mail"),
        )
        assertEquals(setOf("d1"), dollarsNamed("ANN@x.com"))
        assertEquals(setOf("d2"), dollarsNamed("bob@X.COM"))
        stateless.save(CiDollar("d2", "Cat@X.com"))
        assertEquals(setOf("d2"), dollarsNamed("cat@x.com"))
        assertEquals(emptySet(), dollarsNamed("bob@x.com"))
    }

    @Test
    fun `a node a version before the fix saved with its dollar-named copy misnamed is missed, and found once the index is ensured again (#950)`() {
        assumeFalse(this is CaseInsensitiveFalkorDbTest, "FalkorDB takes no property name that begins with \$")
        val spec = RangeIndexSpec("CiDollar", "\$mail", ignoreCase = true)
        pm.indexes.drop(spec)
        stateless.save(CiDollar("d1", "Ann@X.com"))
        pm.indexes.ensure(spec)
        assumeTrue(seededAsBefore950("h1", "Cat@X.com"), "the graph engines hold \$mail as it is named, and always named its copy so")
        assertNull(dollarCopy("h1"))
        assertEquals(emptySet(), dollarsNamed("cat@x.com"))

        // Recorded already, the copy of a dollar-named property is filled in again on every ensure of a SQL store.
        assertTrue(pm.indexes.ensure(spec) is EnsureResult.AlreadyMatching)
        assertEquals("cat@x.com", dollarCopy("h1"))
        assertEquals(setOf("h1"), dollarsNamed("CAT@x.com"))
        assertEquals(setOf("d1"), dollarsNamed("ann@X.com"))
    }

    @Test
    fun `a uniqueness constraint that ignores case over a dollar-named property refuses one that differs only in case (#950)`() {
        assumeFalse(this is CaseInsensitiveFalkorDbTest, "FalkorDB takes no property name that begins with \$")
        val spec = UniquenessConstraintSpec("CiDollarMember", "\$mail", ignoreCase = true)
        pm.constraints.drop(spec)
        assertTrue(pm.constraints.ensure(spec) is EnsureResult.Created)
        stateless.save(CiDollarMember("m1", "a@x.com"))

        assertFailsWith<Exception> { stateless.save(CiDollarMember("m2", "A@X.COM")) }
        assertEquals(setOf("m1"), stateless.loadAll(CiDollarMember::class.java).map { it.id }.toSet())
        stateless.save(CiDollarMember("m3", "b@x.com"))
        assertEquals(setOf("m1", "m3"), stateless.loadAll(CiDollarMember::class.java).map { it.id }.toSet())
    }

    // ----- The lowering of the copies on the SQL stores (liberation-data/drivine-cypher-spec#953, #960) -----

    /**
     * What the walk of `store.yaml`'s `lowerCopies` and the heal of a stale record need of a SQL store; null on the graph
     * engines, whose copies their own `toLower` writes and whose record holds no lowering.
     */
    internal interface SqlCopies {
        /** The store's name in `store.yaml`'s `stores`. */
        val store: String

        /** The graph's catalog, which holds the record of the copies. */
        val catalog: String

        /** Runs [sql], committed as it runs. */
        fun run(sql: String)

        /** The store's `<graph>_lower` of [text] (Postgres, Oracle); null where it keeps none (SQLite, whose lowering is `drivine_lower`). */
        fun lower(text: String): String?

        /** The fill of the copies of [property] on [label]'s nodes, binding `$batch`. */
        fun fill(label: String, property: String): String

        /** Whether the store's own `lower()` wrote the copies before #953: Postgres and Oracle, not SQLite. */
        val loweredNatively: Boolean

        /** Writes the copy of [property] on each node of [label] as the store's own `lower()` gives it, as before #953. */
        fun lowerNatively(label: String, property: String)

        /** A manager of its own on the same graph, which has recorded nothing in this process. */
        fun manager(): PersistenceManager
    }

    internal open val sqlCopies: SqlCopies? = null

    private fun placeCopy(label: String, id: String): String? =
        pm.query(QuerySpecification.withStatement("MATCH (n:$label {id: \$id}) RETURN n.`${LowerCopies.of("name")}`").bind(mapOf("id" to id)).transform(String::class.java)).singleOrNull()

    private fun <T : Any> namedIgnoringCase(graphClass: Class<T>, name: String, id: (T) -> String): Set<String> =
        stateless.loadAll(graphClass, CiNameQueryDsl.INSTANCE) { where { query.name eqIgnoreCase name } }.map(id).toSet()

    private fun readsNameCopy(graphClass: Class<*>, name: String): Boolean =
        LowerCopies.of("name") in backend().loadAll(graphClass, GraphQuerySpec(CiNameQueryDsl.INSTANCE).apply { where { query.name eqIgnoreCase name } }).statement.statement

    /** Compiled `toLower($p)` of [text], as a lookup lowers what it is given. */
    private fun compiledLower(text: String): String =
        pm.getOne(QuerySpecification.withStatement("RETURN toLower(\$p) AS lowered").bind(mapOf("p" to text)).transform(String::class.java))

    /** The nodes the fill of the copies of [label]'s name writes in one statement. */
    private fun filled(copies: SqlCopies, label: String): Long =
        pm.getOne(QuerySpecification.withStatement(sqlStatement(copies.fill(label, "name"))).bind(mapOf("batch" to LowerCopyCatalog.BATCH)).transform(Number::class.java)).toLong()

    /** What [LowerCopyCatalog] says it filled in while [block] runs: the number of nodes each fill wrote, by label. */
    private fun fillsDuring(block: () -> Unit): List<Pair<String, Long>> {
        val logger = LoggerFactory.getLogger(LowerCopyCatalog::class.java) as Logger
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        val level = logger.level
        logger.level = Level.DEBUG
        logger.addAppender(appender)
        try {
            block()
        } finally {
            logger.detachAppender(appender)
            logger.level = level
        }
        return appender.list.filter { it.message.startsWith("Filled in the lowercased copy") }
            .map { it.argumentArray[0] as String to (it.argumentArray[2] as Number).toLong() }
    }

    private class LoweredValue(val value: String, val lowered: String, val finds: List<String>, val misses: List<String>)

    private val loweredValues: List<LoweredValue> by lazy {
        StoreYaml.root["lowerCopies"]["values"].map { v ->
            LoweredValue(v["value"].textValue(), v["lowered"].textValue(), v["finds"].map { it.textValue() }, v["misses"].map { it.textValue() })
        }
    }

    private fun codePoints(text: String) = text.codePoints().toArray().joinToString(" ") { "U+%04X".format(it) }

    /**
     * `store.yaml`'s `lowerCopies`, on each SQL store it names: for each value, a save writes `lowered` as the copy; a node
     * written with none is filled in to `lowered` by an `ensure`, and a second fill writes none; the store's `<graph>_lower`
     * and compiled `toLower($p)` give `lowered`; and `eqIgnoreCase` finds the node by each of `finds` and misses it by each
     * of `misses`, before the copies are filled in (the DSL lowers the property) and after (the copy).
     */
    @Test
    fun `each value of store yaml's lowerCopies is lowered alike by a save, the fill, the store's lower and compiled toLower, and found and missed as it says`() {
        val copies = sqlCopies
        assumeTrue(copies != null, "store.yaml's lowerCopies is for the SQL stores")
        copies!!
        val section = StoreYaml.root["lowerCopies"]
        assertContains(section["stores"].map { it.textValue() }, copies.store)
        assertEquals("Place", section["label"].textValue())
        assertEquals("name", section["property"].textValue())
        assertTrue(loweredValues.size >= 5)
        val spec = RangeIndexSpec("Place", "name", ignoreCase = true)
        pm.indexes.drop(spec)
        try {
            loweredValues.forEachIndexed { i, v ->
                stateless.save(CiPlace("s$i", v.value))
                pm.execute(QuerySpecification.withStatement("CREATE (:Place {id: \$id, name: \$name})").bind(mapOf("id" to "f$i", "name" to v.value)))
                assertNull(placeCopy("Place", "f$i"))
            }
            fun lookups(stage: String) = loweredValues.forEachIndexed { i, v ->
                val node = setOf("s$i", "f$i")
                v.finds.forEach { f ->
                    assertTrue(node.all { it in namedIgnoringCase(CiPlace::class.java, f) { p -> p.id } }, "${copies.store} $stage: ${v.value} is found by $f (${codePoints(f)})")
                }
                v.misses.forEach { m ->
                    assertTrue(node.none { it in namedIgnoringCase(CiPlace::class.java, m) { p -> p.id } }, "${copies.store} $stage: ${v.value} is missed by $m (${codePoints(m)})")
                }
            }
            assertFalse(readsNameCopy(CiPlace::class.java, "x"))
            lookups("before the fill")

            val fills = fillsDuring { pm.indexes.ensure(spec) }
            assertEquals(listOf("Place" to loweredValues.size.toLong()), fills, "the ensure fills in the nodes written with no copy, and only those")
            assertEquals(0L, filled(copies, "Place"))
            assertTrue(fillsDuring { assertTrue(pm.indexes.ensure(spec) is EnsureResult.AlreadyMatching) }.isEmpty(), "a second ensure fills in nothing")
            assertTrue(readsNameCopy(CiPlace::class.java, "x"))
            lookups("after the fill")

            loweredValues.forEachIndexed { i, v ->
                val saved = placeCopy("Place", "s$i")
                val fill = placeCopy("Place", "f$i")
                val store = copies.lower(v.value)
                val compiled = compiledLower(v.value)
                println(
                    "lowerCopies ${copies.store} ${v.value} (${codePoints(v.value)}) -> ${v.lowered}: save=${saved == v.lowered} fill=${fill == v.lowered} " +
                        "graph_lower=${store?.let { it == v.lowered } ?: "none"} toLower=${compiled == v.lowered} finds=${v.finds.size} misses=${v.misses.size}",
                )
                assertEquals(v.lowered, saved, "${copies.store}: the copy a save writes of ${v.value}")
                assertEquals(v.lowered, fill, "${copies.store}: the copy the fill writes of ${v.value}")
                if (store != null) assertEquals(v.lowered, store, "${copies.store}: <graph>_lower of ${v.value}")
                assertEquals(v.lowered, compiled, "${copies.store}: compiled toLower of ${v.value}")
            }
            // The record holds the lowering the copies were filled in by.
            assertContains(assertNotNull(pm.indexes.lowerCopies).stored(), org.drivine.schema.RecordedCopy("Place", "name", OracleLowerCopies.LOWERING))
        } finally {
            pm.indexes.drop(spec)
        }
    }

    /**
     * A store whose copies an earlier lowering wrote, the store's own `lower()` before #953 or the JVM's on SQLite before
     * #916 (JDK 21 leaves U+A7CB as it is), with its record written before the stamp, `{}`: a lookup reads the record as
     * not filled in and lowers the property itself, so it finds every node; the next `ensure` fills in exactly the nodes
     * whose copy is stale, and stamps the record; a lookup then reads the copy and finds every node; and a second `ensure`
     * fills in none (liberation-data/drivine-cypher-spec#960).
     */
    @Test
    fun `copies an earlier lowering wrote, recorded without the lowering, are found before the next ensure and after it, which fills in exactly the stale ones`() {
        val copies = sqlCopies
        assumeTrue(copies != null, "the graph engines' record holds no lowering")
        copies!!
        val spec = RangeIndexSpec("CiHealed", "name", ignoreCase = true)
        pm.indexes.drop(spec)
        try {
            // Made, filled in and recorded by another process: this one has recorded nothing.
            assertTrue(copies.manager().indexes.ensure(spec) is EnsureResult.Created)
            val values = loweredValues + LoweredValue("Ann", "ann", listOf("ANN", "ann"), listOf("anne"))
            values.forEachIndexed { i, v ->
                pm.execute(QuerySpecification.withStatement("CREATE (:CiHealed {id: \$id, name: \$name})").bind(mapOf("id" to "h$i", "name" to v.value)))
                // On SQLite the copy is written as JDK 21's String.lowercase() wrote it before #916: U+A7CB it left as it is.
                if (!copies.loweredNatively) {
                    val old = if (v.value.startsWith("\uA7CB")) v.value else v.lowered
                    pm.execute(QuerySpecification.withStatement("MATCH (n:CiHealed {id: \$id}) SET n.`${LowerCopies.of("name")}` = \$old").bind(mapOf("id" to "h$i", "old" to old)))
                }
            }
            if (copies.loweredNatively) copies.lowerNatively("CiHealed", "name")
            copies.run("UPDATE ${copies.catalog} SET details = '{}' WHERE kind = 'LOWER_COPY' AND label = 'CiHealed'")
            val stale = values.indices.filter { placeCopy("CiHealed", "h$it") != values[it].lowered }
            println("lowerCopies heal ${copies.store}: stale before the ensure ${stale.map { "${values[it].value} as ${placeCopy("CiHealed", "h$it")}" }}")
            assertTrue(stale.isNotEmpty(), "${copies.store}: an earlier lowering left some copy unlike the module's")
            assertTrue(stale.size < values.size, "${copies.store}: and some as the module's")
            assertTrue(assertNotNull(pm.indexes.lowerCopies).stored().none { it.label == "CiHealed" })

            fun lookups(stage: String) = values.forEachIndexed { i, v ->
                v.finds.forEach { f -> assertContains(namedIgnoringCase(CiHealed::class.java, f) { it.id }, "h$i", "${copies.store} $stage: ${v.value} found by $f") }
                v.misses.forEach { m -> assertFalse("h$i" in namedIgnoringCase(CiHealed::class.java, m) { it.id }, "${copies.store} $stage: ${v.value} missed by $m") }
            }
            assertFalse(readsNameCopy(CiHealed::class.java, "x"), "a record without the lowering is not filled in")
            lookups("before the ensure")

            val fills = fillsDuring { assertTrue(pm.indexes.ensure(spec) is EnsureResult.AlreadyMatching) }
            assertEquals(listOf("CiHealed" to stale.size.toLong()), fills, "${copies.store}: the ensure fills in exactly the stale copies")
            values.forEachIndexed { i, v -> assertEquals(v.lowered, placeCopy("CiHealed", "h$i")) }
            assertContains(assertNotNull(pm.indexes.lowerCopies).stored(), org.drivine.schema.RecordedCopy("CiHealed", "name", OracleLowerCopies.LOWERING))
            assertTrue(readsNameCopy(CiHealed::class.java, "x"))
            lookups("after the ensure")

            assertTrue(fillsDuring { assertTrue(pm.indexes.ensure(spec) is EnsureResult.AlreadyMatching) }.isEmpty(), "a second ensure fills in nothing")
            assertEquals(0L, filled(copies, "CiHealed"))
            println("lowerCopies heal ${copies.store}: ensure wrote ${fills.single().second} of ${values.size} nodes, the second ensure none")
        } finally {
            pm.indexes.drop(spec)
        }
    }

    companion object {
        const val PLANNED = 2000

        /** The ids of the operators of [plan] and every plan beneath it. */
        fun operators(plan: Plan): List<String> = listOf(plan.operatorType()) + plan.children().flatMap(::operators)
    }
}

class CaseInsensitiveNeo4jTest : CaseInsensitiveContract() {
    companion object {
        private const val PASSWORD = SharedNeo4j.PASSWORD

        @JvmField
        val container: Neo4jContainer<*> = SharedNeo4j.forClass()

        private lateinit var provider: Neo4jConnectionProvider
        lateinit var manager: NonTransactionalPersistenceManager

        @JvmStatic @BeforeAll
        fun setup() {
            val registry = SubtypeRegistry()
            provider = Neo4jConnectionProvider(
                name = "neo-ci", type = DatabaseType.NEO4J,
                host = container.host, port = container.getMappedPort(7687),
                user = "neo4j", password = PASSWORD, database = "neo4j",
                config = emptyMap(), subtypeRegistry = registry, cypherDialect = CypherDialect.NEO4J_5,
            )
            manager = NonTransactionalPersistenceManager(provider, "neo4j", DatabaseType.NEO4J, registry)
        }

        @JvmStatic @AfterAll
        fun teardown() = provider.end()
    }

    override val pm: NonTransactionalPersistenceManager get() = manager

    /** The plan Neo4j makes for [statement], as the operators it is made of. */
    private fun plan(statement: GraphStatement): List<String> =
        GraphDatabase.driver(container.boltUrl, AuthTokens.basic("neo4j", PASSWORD)).use { driver ->
            driver.session().use { session -> operators(session.run("EXPLAIN ${statement.statement}", statement.bindings).consume().plan()) }
        }

    /** An index is planned with once it is online: Neo4j makes it in the background. */
    override fun prepareForPlan() = pm.execute(QuerySpecification.withStatement("CALL db.awaitIndexes(60)"))

    override fun assertIndexServes(statement: GraphStatement) {
        val plan = plan(statement)
        assertTrue(plan.any { it.startsWith("NodeIndexSeek") }, "$plan")
    }

    @Test
    fun `a TEXT index over the copy serves containsIgnoreCase`() {
        seedPlanned(PLANNED)
        // The range index alone, which a test before may have made, is read whole for a CONTAINS.
        pm.indexes.drop(RangeIndexSpec("CiPlanned", "email", ignoreCase = true))
        assertTrue(pm.indexes.ensure(TextIndexSpec("CiPlanned", "email", ignoreCase = true)) is EnsureResult.Created)
        prepareForPlan()

        val plan = plan(lookup(CiPlanned::class.java, "NED-7@", contains = true))
        assertTrue(plan.any { it.startsWith("NodeIndexContainsScan") }, "$plan")
    }

    /** The reference for a text too long for a range index: once there is the index over the copy, Neo4j refuses the save. */
    @Test
    fun `under the index over the copy, Neo4j refuses to save a text of 40,001 characters`() {
        val spec = RangeIndexSpec("CiLong", "email", ignoreCase = true)
        pm.indexes.drop(spec)
        pm.indexes.ensure(spec)
        prepareForPlan()
        try {
            val refused = assertFailsWith<DrivineException> {
                StatelessGraphObjectManager(pm, Neo4jObjectMapper.instance, SubtypeRegistry()).save(CiLong("g1", "Ab".repeat(20_000) + "C"))
            }
            assertContains(refused.message!!, "is too large for the index")
        } finally {
            pm.indexes.drop(spec)
        }
    }
}

class CaseInsensitiveFalkorDbTest : CaseInsensitiveContract() {
    companion object {
        private const val GRAPH = "caseinsensitive"

        @JvmField
        val container: GenericContainer<*> = SharedFalkorDb.forClass()

        private lateinit var provider: FalkorDbConnectionProvider
        lateinit var manager: NonTransactionalPersistenceManager

        @JvmStatic @BeforeAll
        fun setup() {
            val registry = SubtypeRegistry()
            provider = FalkorDbConnectionProvider(
                name = "falkor-ci", host = container.host, port = container.getMappedPort(6379),
                password = null, graphName = GRAPH, subtypeRegistry = registry,
            )
            manager = NonTransactionalPersistenceManager(provider, GRAPH, DatabaseType.FALKORDB, registry)
        }

        @JvmStatic @AfterAll
        fun teardown() = provider.end()
    }

    override val pm: NonTransactionalPersistenceManager get() = manager

    /** `GRAPH.CONSTRAINT` takes no property whose name holds a dot, as the copy's does (FalkorDB/FalkorDB#551). */
    @Test
    override fun `a uniqueness constraint that ignores case refuses an email beside another that differs only in case`() {
        val spec = UniquenessConstraintSpec("CiMember", "email", ignoreCase = true)
        val refused = assertFailsWith<DrivineException> { pm.constraints.ensure(spec) }
        assertContains(refused.message!!, "FalkorDB/FalkorDB/issues/551")
        // recreate is refused too, before anything is dropped, filled in or made.
        val again = assertFailsWith<DrivineException> { pm.constraints.recreate(spec) }
        assertContains(again.message!!, "FalkorDB/FalkorDB/issues/551")
        assertTrue(pm.indexes.list().none { it.label == "CiMember" })
        assertTrue(assertNotNull(pm.indexes.lowerCopies).stored().isEmpty())
    }

    /** FalkorDB's plan for [statement], its values given in the `CYPHER` prefix that binds them. */
    override fun assertIndexServes(statement: GraphStatement) {
        val values = statement.bindings.entries.joinToString(" ") { (name, value) -> "$name='${value.toString().replace("'", "\\'")}'" }
        val plan = container.execInContainer("redis-cli", "GRAPH.EXPLAIN", GRAPH, "CYPHER $values ${statement.statement}").stdout
        assertContains(plan, "Node By Index Scan")
    }
}

class CaseInsensitiveMemgraphTest : CaseInsensitiveContract() {
    companion object {
        @JvmField
        val container: GenericContainer<*> = SharedMemgraph.forClass()

        private lateinit var provider: Neo4jConnectionProvider
        lateinit var manager: NonTransactionalPersistenceManager

        @JvmStatic @BeforeAll
        fun setup() {
            val registry = SubtypeRegistry()
            provider = Neo4jConnectionProvider(
                name = "memgraph-ci", type = DatabaseType.MEMGRAPH,
                host = container.host, port = container.getMappedPort(7687),
                user = "", password = "", database = null, config = emptyMap(),
                cypherDialect = CypherDialect.MEMGRAPH, subtypeRegistry = registry,
            )
            manager = NonTransactionalPersistenceManager(provider, "memgraph", DatabaseType.MEMGRAPH, registry)
        }

        @JvmStatic @AfterAll
        fun teardown() = provider.end()
    }

    override val pm: NonTransactionalPersistenceManager get() = manager

    override fun assertIndexServes(statement: GraphStatement) {
        val plan = pm.query(QuerySpecification.withStatement(sqlStatement("EXPLAIN ${statement.statement}")).bind(statement.bindings).transform(String::class.java))
            .joinToString("\n")
        assertContains(plan, "ScanAllByLabelPropert")
    }
}

@OracleTests
class CaseInsensitiveOracleTest : CaseInsensitiveContract() {
    private val graph = OracleGraph("contracts")
    private val inner = OracleTestDatabase.graphManager("contracts")
    override val pm: PersistenceManager = OracleTestDatabase.fixtures(inner)

    override fun forgetCopies() {
        OracleTestDatabase.run("DELETE FROM ${graph.catalog} WHERE kind = 'LOWER_COPY'")
        listOf("CiLate", "CiAccount", "CiPlanned", "CiRedone", "CiLong", "CiLongLate", "CiUnicode").forEach { pm.indexes.drop(RangeIndexSpec(it, "email", ignoreCase = true)) }
        pm.constraints.drop(UniquenessConstraintSpec("CiMember", "email", ignoreCase = true))
        pm.indexes.drop(RangeIndexSpec("CiDollar", "\$mail", ignoreCase = true))
        pm.constraints.drop(UniquenessConstraintSpec("CiDollarMember", "\$mail", ignoreCase = true))
    }

    override val sqlCopies = object : SqlCopies {
        override val store = "oracle"
        override val catalog = graph.catalog
        override fun run(sql: String) = OracleTestDatabase.run(sql)
        override fun lower(text: String): String? =
            pm.getOne(QuerySpecification.withStatement(sqlStatement("SELECT TO_CHAR(${graph.lower}(TO_CLOB(${OracleSql.literal(text)}))) FROM dual")).transform(String::class.java))
        override fun fill(label: String, property: String) = OracleLowerCopies(graph).fill(label, property)
        override val loweredNatively = true
        override fun lowerNatively(label: String, property: String) {
            OracleTestDatabase.run(
                """
                UPDATE ${graph.nodes} n
                SET n.props = JSON_TRANSFORM(n.props, SET ${OracleSql.path(LowerCopies.of(property))} = LOWER(JSON_VALUE(n.props, ${OracleSql.path(property)} RETURNING CLOB)) REMOVE ON NULL)
                WHERE ${OracleSql.hasLabel("n", label)}
                """,
            )
        }
        override fun manager(): PersistenceManager = OracleTestDatabase.fixtures(OracleTestDatabase.graphManager("contracts"))
    }

    override fun seededAsBefore950(id: String, mail: String): Boolean {
        OracleTestDatabase.run(
            """
            INSERT INTO ${graph.nodes} (labels, props)
            VALUES (JSON('["CiDollar"]'), JSON_OBJECT('id' VALUE ${OracleSql.literal(id)}, '${'$'}${'$'}mail' VALUE ${OracleSql.literal(mail)}, '${LowerCopies.of("${'$'}${'$'}mail")}' VALUE ${OracleSql.literal(mail.lowercase())} RETURNING JSON))
            """,
        )
        return true
    }

    /** Written by Oracle itself: a few thousand nodes are slow to save one block at a time. */
    override fun seedPlanned(count: Int) {
        OracleTestDatabase.run(
            """
            INSERT INTO ${graph.nodes} (labels, props)
            SELECT JSON('["CiPlanned"]'), JSON_OBJECT('id' VALUE 'p' || (level - 1), 'email' VALUE 'Planned-' || (level - 1) || '@X.com' RETURNING JSON)
            FROM dual CONNECT BY level <= $count
            """,
        )
    }

    override fun prepareForPlan() = OracleTestDatabase.run("BEGIN DBMS_STATS.GATHER_TABLE_STATS(USER, '${graph.nodes.uppercase()}'); END;")

    /** The labelled indexes read on the caller's thread, so a statement is written with the index the test has just made. */
    override fun backend(): GraphBackend =
        LowerCopyLookups(OracleBackend(inner, Neo4jObjectMapper.instance, catalogReads = Runnable::run)) { inner.indexes.lowerCopies }

    /** The plan Oracle makes for [statement], its values written in as literals, explained and read on one session. */
    override fun assertIndexServes(statement: GraphStatement) {
        val sql = statement.bindings.entries.sortedByDescending { it.key.length }
            .fold(statement.statement) { text, (name, value) -> text.replace("\$$name", OracleSql.literal(value.toString())) }
        val block = """
            DECLARE
                v_plan SYS_REFCURSOR;
            BEGIN
                EXECUTE IMMEDIATE ${OracleSql.text("EXPLAIN PLAN FOR $sql")};
                OPEN v_plan FOR SELECT plan_table_output FROM TABLE(DBMS_XPLAN.DISPLAY(format => 'BASIC'));
                DBMS_SQL.RETURN_RESULT(v_plan);
            END;
        """.trimIndent()
        val plan = inner.query(QuerySpecification.withStatement(sqlStatement(block)).transform(String::class.java)).joinToString("\n")
        assertContains(plan, graph.objectName("lx", listOf("CiPlanned", LowerCopies.of("email"))).uppercase())
    }
}

@PostgresTests
class CaseInsensitivePostgresTest : CaseInsensitiveContract() {
    override val pm: PersistenceManager = PostgresTestDatabase.fixtures(PostgresTestDatabase.graphManager("contracts"))
    private val graph = PostgresGraph("contracts")

    override val sqlCopies = object : SqlCopies {
        override val store = "postgres"
        override val catalog = graph.catalog
        override fun run(sql: String) = PostgresTestDatabase.run(sql)
        override fun lower(text: String): String? =
            pm.getOne(QuerySpecification.withStatement(sqlStatement("SELECT ${graph.writes.lower}(${PostgresSql.literal(text)})")).transform(String::class.java))
        override fun fill(label: String, property: String) = PostgresLowerCopies(graph).fill(label, property)
        override val loweredNatively = true
        override fun lowerNatively(label: String, property: String) {
            PostgresTestDatabase.run(
                "UPDATE ${graph.nodes} n SET props = n.props || jsonb_build_object(${PostgresSql.literal(LowerCopies.of(property))}, lower(n.props ->> ${PostgresSql.literal(property)})) " +
                    "WHERE ${PostgresSql.hasLabel("n", label)}",
            )
        }
        override fun manager(): PersistenceManager = PostgresTestDatabase.fixtures(PostgresTestDatabase.graphManager("contracts"))
    }

    override fun seededAsBefore950(id: String, mail: String): Boolean {
        val props = mapOf("id" to id, "${'$'}${'$'}mail" to mail, LowerCopies.of("${'$'}${'$'}mail") to mail.lowercase())
        PostgresTestDatabase.run("INSERT INTO contracts_node (labels, props) VALUES ('[\"CiDollar\"]'::jsonb, ${PostgresSql.literal(ObjectMapper().writeValueAsString(props))}::jsonb)")
        return true
    }

    override fun forgetCopies() {
        PostgresTestDatabase.run("DELETE FROM contracts_schema WHERE kind = 'LOWER_COPY'")
        listOf("CiLate", "CiAccount", "CiPlanned", "CiRedone", "CiLong", "CiLongLate", "CiUnicode").forEach { pm.indexes.drop(RangeIndexSpec(it, "email", ignoreCase = true)) }
        pm.constraints.drop(UniquenessConstraintSpec("CiMember", "email", ignoreCase = true))
        pm.indexes.drop(RangeIndexSpec("CiDollar", "\$mail", ignoreCase = true))
        pm.constraints.drop(UniquenessConstraintSpec("CiDollarMember", "\$mail", ignoreCase = true))
    }

    /** The plan Postgres makes for [statement], with a scan of the whole table ruled out: it names an index only where one answers. */
    override fun assertIndexServes(statement: GraphStatement) {
        val connection = PostgresTestDatabase.provider.connect()
        val plan = try {
            connection.startTransaction()
            connection.query(QuerySpecification.withStatement(sqlStatement("SET LOCAL enable_seqscan = off")))
            connection.query(QuerySpecification.withStatement(sqlStatement("EXPLAIN ${statement.statement}")).bind(statement.bindings)).joinToString("\n")
        } finally {
            connection.release()
        }
        assertFalse("Seq Scan" in plan, plan)
        assertContains(plan, "Index")
    }
}

class CaseInsensitiveSqliteTest : CaseInsensitiveContract() {
    private val graph = SqliteGraph("contracts")
    override val pm: PersistenceManager = SqliteTestDatabase.fixtures(SqliteTestDatabase.graphManager("contracts"))

    override val sqlCopies = object : SqlCopies {
        override val store = "sqlite"
        override val catalog = graph.catalog
        override fun run(sql: String) = SqliteTestDatabase.run(sql)
        override fun lower(text: String): String? = null
        override fun fill(label: String, property: String) = SqliteLowerCopies(graph).fill(label, property)
        override val loweredNatively = false
        override fun lowerNatively(label: String, property: String) = Unit
        override fun manager(): PersistenceManager = SqliteTestDatabase.fixtures(SqliteTestDatabase.graphManager("contracts"))
    }

    override fun seededAsBefore950(id: String, mail: String): Boolean {
        val props = mapOf("id" to id, "${'$'}${'$'}mail" to mail, LowerCopies.of("${'$'}${'$'}mail") to mail.lowercase())
        SqliteTestDatabase.run("INSERT INTO ${graph.nodes} (labels, props) VALUES ('[\"CiDollar\"]', ${SqliteSql.literal(ObjectMapper().writeValueAsString(props))})")
        return true
    }

    override fun forgetCopies() {
        SqliteTestDatabase.run("DELETE FROM ${graph.catalog} WHERE kind = 'LOWER_COPY'")
        listOf("CiLate", "CiAccount", "CiPlanned", "CiRedone", "CiLong", "CiLongLate", "CiUnicode").forEach { pm.indexes.drop(RangeIndexSpec(it, "email", ignoreCase = true)) }
        pm.constraints.drop(UniquenessConstraintSpec("CiMember", "email", ignoreCase = true))
        pm.indexes.drop(RangeIndexSpec("CiDollar", "\$mail", ignoreCase = true))
        pm.constraints.drop(UniquenessConstraintSpec("CiDollarMember", "\$mail", ignoreCase = true))
    }

    /** The plan SQLite makes for [statement]: it names the partial index over the copy where that answers. */
    override fun assertIndexServes(statement: GraphStatement) {
        val plan = pm.query(QuerySpecification.withStatement(sqlStatement("EXPLAIN QUERY PLAN ${statement.statement}")).bind(statement.bindings)).joinToString("\n")
        assertContains(plan, "USING INDEX ${graph.objectName("ix", listOf("CiPlanned", LowerCopies.of("email")))}")
    }

    private fun copyOf(label: String, id: String): String? =
        pm.query(QuerySpecification.withStatement("MATCH (n:$label {id: '$id'}) RETURN n.`${LowerCopies.of("email")}`").transform(String::class.java)).singleOrNull()

    @Test
    fun `drivine_lower_copies writes a batch at a time, removes the copy of a property with no value, and writes nothing once done`() {
        pm.execute(QuerySpecification.withStatement(
            "CREATE (:CiLate {id: 'l1', email: 'Ann@X.com'}), (:CiLate {id: 'l2', email: 'BOB@x.com'}), (:CiLate {id: 'l3', `${LowerCopies.of("email")}`: 'stale'})"
        ))
        val fill = SqliteLowerCopies(graph).fill("CiLate", "email")
        fun filled(): Long = pm.getOne(QuerySpecification.withStatement(sqlStatement(fill)).bind(mapOf("batch" to 2)).transform(Number::class.java)).toLong()

        assertEquals(listOf(2L, 1L, 0L), listOf(filled(), filled(), filled()))
        assertEquals("ann@x.com", copyOf("CiLate", "l1"))
        assertEquals("bob@x.com", copyOf("CiLate", "l2"))
        assertNull(copyOf("CiLate", "l3"))
    }

    @Test
    fun `a save, setClause in Cypher of your own, and a lookup lowercase beyond ASCII alike, as SQLite's own lower does not`() {
        val stateless = StatelessGraphObjectManager(pm, Neo4jObjectMapper.instance, SubtypeRegistry())
        stateless.save(CiAccount("a1", "ÉCOLE@X.COM"))
        pm.execute(QuerySpecification.withStatement("CREATE (:CiAccount {id: 'a2'})"))
        pm.execute(QuerySpecification.withStatement("MATCH (n:CiAccount {id: 'a2'}) SET n.email = 'ÅSA@X.com' SET ${LowerCopies.setClause("n", "email")}"))
        assertEquals("école@x.com", copyOf("CiAccount", "a1"))
        assertEquals("åsa@x.com", copyOf("CiAccount", "a2"))

        pm.indexes.ensure(RangeIndexSpec("CiAccount", "email", ignoreCase = true))
        fun found(email: String, contains: Boolean = false): Set<String> = stateless.loadAll(CiAccount::class.java, CiAccountQueryDsl.INSTANCE) {
            where { if (contains) query.email containsIgnoreCase email else query.email eqIgnoreCase email }
        }.map { it.id }.toSet()
        assertContains(lookup(CiAccount::class.java, "École@x.com").statement, LowerCopies.of("email"))
        assertEquals(setOf("a1"), found("École@x.com"))
        assertEquals(setOf("a2"), found("åSA@x.COM"))
        assertEquals(setOf("a1"), found("ÉCOLE", contains = true))
    }

    @Test
    fun `a value is found by the other case of each letter the lowering treats specially, as the module lowers both sides, before and after the fill`() {
        val stateless = StatelessGraphObjectManager(pm, Neo4jObjectMapper.instance, SubtypeRegistry())
        val garayUpper = String(Character.toChars(0x10D50))
        val garayLower = String(Character.toChars(0x10D70))
        // (stored, searched): each pair in both directions below. What each answers is the module's lowering of both sides.
        val pairs = listOf(
            "\uA7CB" to "\u0264", "\u1C89" to "\u1C8A", garayUpper to garayLower,
            "\u039F\u0394\u039F\u03A3" to "\u03BF\u03B4\u03BF\u03C2", "\u0130" to "i\u0307", "stra\u00DFe" to "STRASSE",
            "\u212A" to "k", "\u017F" to "s", "\uFB01" to "FI", "\uFB01" to "\uFB01", "\u01C5" to "\u01C6", "\u2126" to "\u03C9",
        )
        val cases = pairs.flatMap { (a, b) -> listOf(a to b, b to a) }.distinct()
        fun lowered(text: String): String = pm.getOne(
            QuerySpecification.withStatement(sqlStatement("SELECT ${SqliteFunctions.LOWER}(\$text)")).bind(mapOf("text" to text)).transform(String::class.java)
        )
        cases.forEachIndexed { i, (stored, _) -> pm.execute(QuerySpecification.withStatement("CREATE (:CiAccount {id: 'c$i', email: '$stored'})")) }
        fun found(search: String, contains: Boolean): Set<String> = stateless.loadAll(CiAccount::class.java, CiAccountQueryDsl.INSTANCE) {
            where { if (contains) query.email containsIgnoreCase search else query.email eqIgnoreCase search }
        }.map { it.id }.toSet()
        fun check(stage: String) {
            cases.forEachIndexed { i, (stored, search) ->
                val eq = lowered(stored) == lowered(search)
                val has = lowered(stored).contains(lowered(search))
                // Every node lowering to the same text matches, so a case matches when its own node does; others may too.
                assertEquals(eq, "c$i" in found(search, contains = false), "$stage eq stored=${stored.codePoints().toArray().toList()} search=${search.codePoints().toArray().toList()}")
                assertEquals(has, "c$i" in found(search, contains = true), "$stage contains stored=${stored.codePoints().toArray().toList()} search=${search.codePoints().toArray().toList()}")
            }
        }
        // What Neo4j's toLower, which lowers both sides, answers.
        assertEquals("stra\u00DFe", lowered("stra\u00DFe"))
        assertEquals("strasse", lowered("STRASSE"))
        assertEquals("\u017F", lowered("\u017F"))
        assertEquals("k", lowered("\u212A"))
        assertEquals("\u03C9", lowered("\u2126"))
        assertEquals("\u01C6", lowered("\u01C5"))
        assertEquals("\uFB01", lowered("\uFB01"))
        assertEquals("i\u0307", lowered("\u0130"))
        assertEquals(garayLower, lowered(garayUpper))

        check("before the fill")
        assertFalse("c${cases.indexOf("stra\u00DFe" to "STRASSE")}" in found("STRASSE", contains = false))
        assertFalse("c${cases.indexOf("\u017F" to "s")}" in found("s", contains = false))
        pm.indexes.ensure(RangeIndexSpec("CiAccount", "email", ignoreCase = true))
        assertContains(lookup(CiAccount::class.java, "\uA7CB").statement, LowerCopies.of("email"))
        check("after the fill")
    }

    @Test
    fun `a letter of Unicode 16 is lowered as the module's drivine_lower lowers it, by a lookup, the fill, a save and a patch alike`() {
        // U+A7CB lowers to U+0264 in the module's tables; the JVM drivine4j runs on may leave it as it is.
        val upper = "\uA7CBX@X.COM"
        val stateless = StatelessGraphObjectManager(pm, Neo4jObjectMapper.instance, SubtypeRegistry())
        fun found(email: String, contains: Boolean = false): Set<String> = stateless.loadAll(CiAccount::class.java, CiAccountQueryDsl.INSTANCE) {
            where { if (contains) query.email containsIgnoreCase email else query.email eqIgnoreCase email }
        }.map { it.id }.toSet()
        // Saved before there are copies, by Cypher of your own: a lookup lowers the property and the value it is given alike.
        pm.execute(QuerySpecification.withStatement("CREATE (:CiAccount {id: 'a1', email: '$upper'})"))
        assertEquals(setOf("a1"), found(upper))
        assertEquals(setOf("a1"), found("\uA7CBX", contains = true))

        pm.indexes.ensure(RangeIndexSpec("CiAccount", "email", ignoreCase = true))
        assertEquals("\u0264x@x.com", copyOf("CiAccount", "a1"))
        assertContains(lookup(CiAccount::class.java, upper).statement, LowerCopies.of("email"))
        assertEquals(setOf("a1"), found(upper))
        assertEquals(setOf("a1"), found("\uA7CBX", contains = true))

        stateless.save(CiAccount("a2", "\uA7CBY@X.COM"))
        assertEquals("\u0264y@x.com", copyOf("CiAccount", "a2"))
        stateless.patch("a2", CiAccount::class.java, CiAccountQueryDsl.INSTANCE) { fields { query.email setTo "\uA7CBZ@X.COM" } }
        assertEquals("\u0264z@x.com", copyOf("CiAccount", "a2"))
        stateless.patchAll(listOf(CiAccount("a2", "W\uA7CB@X.COM")), only = setOf(CiAccount::email))
        assertEquals("w\u0264@x.com", copyOf("CiAccount", "a2"))
        assertEquals(setOf("a2"), found("w\uA7CB@x.com"))
        // The fill finds every copy as it would write it.
        val fill = SqliteLowerCopies(graph).fill("CiAccount", "email")
        assertEquals(0L, pm.getOne(QuerySpecification.withStatement(sqlStatement(fill)).bind(mapOf("batch" to 100)).transform(Number::class.java)).toLong())
    }
}
