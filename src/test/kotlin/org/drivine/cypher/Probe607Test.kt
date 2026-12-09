package org.drivine.cypher

import org.drivine.connection.DatabaseType
import org.drivine.connection.Neo4jConnectionProvider
import org.drivine.manager.NonTransactionalPersistenceManager
import org.drivine.manager.PersistenceManager
import org.drivine.mapper.SubtypeRegistry
import org.drivine.oracle.OracleTestDatabase
import org.drivine.oracle.OracleTests
import org.drivine.postgres.PostgresTestDatabase
import org.drivine.postgres.PostgresTests
import org.drivine.query.CypherStatement
import org.drivine.query.QuerySpecification
import org.drivine.query.grammar.CypherDialect
import org.drivine.sqlite.SqliteTestDatabase
import org.drivine.test.SharedNeo4j
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestFactory
import org.drivine.cypher.spec.CypherSpec
import org.testcontainers.containers.Neo4jContainer
import java.io.File

/** Probe for drivine-cypher-spec#607: numeric functions of a kind only the row tells, in statements that write. Not for merging. */
abstract class Probe607Contract {
    abstract val pm: PersistenceManager
    abstract fun clear()
    abstract val store: String

    private fun query(cypher: String, parameters: Map<String, Any?> = emptyMap()): List<Any?> =
        pm.query(QuerySpecification.withStatement(CypherStatement(cypher)).bind(parameters))

    private fun render(v: Any?): String = when (v) {
        null -> "null"
        is Double -> if (v.isNaN()) "NaN" else "D" + v.toString()
        is Float -> "D" + v.toString()
        is Number -> "I" + v.toString()
        is String -> "'" + v + "'"
        is List<*> -> v.joinToString(",", "[", "]") { render(it) }
        is Map<*, *> -> v.entries.sortedBy { it.key.toString() }.joinToString(",", "{", "}") { "${it.key}:${render(it.value)}" }
        else -> v.toString()
    }

    @TestFactory
    fun spec() = CypherSpec.load("probe607.yaml").tests(CypherSpec.storeOf(pm.type), before = ::clear) { step -> query(step.cypher, step.parameters) }

    @Test
    fun probe() {
        val params = mapOf("m" to mapOf("a" to 1L), "s" to "a", "sn" to "1", "pn" to 1L)
        val kinds = linkedMapOf(
            "text" to "n.vs", "numtext" to "n.vn", "list" to "n.ls", "numlist" to "n.li", "map" to "\$m", "bool" to "n.vb",
            "date" to "n.d", "duration" to "n.du", "null" to "n.none", "int" to "n.vi", "float" to "n.vf",
            "littext" to "'a'", "paramtext" to "\$s", "paramnumtext" to "\$sn", "paramint" to "\$pn",
            "unwoundtext" to "u", "propsmap" to "properties(n)",
        )
        val functions = linkedMapOf(
            "abs" to "abs(X)", "sign" to "sign(X)", "round1" to "round(X)", "round2" to "round(X, 1)", "round3" to "round(X, 1, 'UP')",
            "roundp" to "round(2.5, X)", "roundp3" to "round(2.5, X, 'UP')", "ceil" to "ceil(X)", "floor" to "floor(X)", "sqrt" to "sqrt(X)",
            "exp" to "exp(X)", "log" to "log(X)", "log10" to "log10(X)", "sin" to "sin(X)", "cos" to "cos(X)", "tan" to "tan(X)", "cot" to "cot(X)",
            "asin" to "asin(X)", "acos" to "acos(X)", "atan" to "atan(X)", "atan2a" to "atan2(X, 1)", "atan2b" to "atan2(1, X)",
            "degrees" to "degrees(X)", "radians" to "radians(X)", "haversin" to "haversin(X)", "isnan" to "isNaN(X)",
        )
        val fewFunctions = listOf("abs", "sign", "round1", "round3", "roundp", "sqrt", "ceil", "atan2b", "isnan")
        val fewKinds = listOf("text", "numtext", "list", "map", "bool", "date", "null", "int", "unwoundtext")
        val forms = linkedMapOf(
            "SET" to "MATCH (n:CyProbe) {PRE} SET n.x = {F}",
            "CREATE" to "MATCH (n:CyProbe) {PRE} CREATE (:CyProbeU {x: {F}})",
            "MERGE" to "MATCH (n:CyProbe) {PRE} MERGE (w:CyProbeU {k: 1}) ON CREATE SET w.x = {F}",
            "CASE" to "MATCH (n:CyProbe) {PRE} SET n.x = CASE WHEN n.vi = 1 THEN {F} ELSE 0 END",
            "DELETE" to "MATCH (n:CyProbe) {PRE} WITH * WHERE {F} IS NULL DETACH DELETE n",
            "FOREACH" to "MATCH (n:CyProbe) {PRE} FOREACH (i IN [1] | SET n.x = {F})",
            "READ" to "MATCH (n:CyProbe) {PRE} RETURN {F} AS r",
        )
        val out = StringBuilder()
        fun run(form: String, fn: String, kind: String) {
            val arg = kinds.getValue(kind)
            val pre = if (kind == "unwoundtext") "UNWIND [n.vs] AS u" else ""
            val cypher = forms.getValue(form).replace("{PRE}", pre).replace("{F}", functions.getValue(fn).replace("X", arg)).replace("  ", " ")
            clear()
            query("CREATE (:CyProbe {vs: 'a', vn: '1', ls: ['a', 'b'], li: [1, 2], vb: true, d: date('2020-01-02'), du: duration('P1D'), vi: 1, vf: 0.5})")
            val outcome = try {
                val r = query(cypher, params)
                "OK " + render(r)
            } catch (e: Throwable) {
                var c: Throwable = e
                while (c.cause != null && c.cause !== c) c = c.cause!!
                "FAIL " + (c.message ?: c.toString()).lineSequence().first().take(160)
            }
            val back = try {
                render(query("MATCH (n) WHERE n:CyProbe OR n:CyProbeU RETURN [labels(n)[0], n.x] ORDER BY labels(n)[0]"))
            } catch (e: Throwable) { "READBACK-FAIL" }
            out.append(listOf(store, form, fn, kind, outcome.replace("\t", " "), back, cypher).joinToString("\t")).append('\n')
        }
        for (fn in functions.keys) for (kind in kinds.keys) run("SET", fn, kind)
        for (form in forms.keys - "SET") for (fn in fewFunctions) for (kind in fewKinds) run(form, fn, kind)
        File("build/probe607").mkdirs()
        File("build/probe607/$store.tsv").writeText(out.toString())
    }
}

class Probe607Neo4jTest : Probe607Contract() {
    companion object {
        @JvmField
        val container: Neo4jContainer<*> = SharedNeo4j.forClass()
        private lateinit var provider: Neo4jConnectionProvider
        lateinit var manager: NonTransactionalPersistenceManager

        @JvmStatic @BeforeAll
        fun setup() {
            val registry = SubtypeRegistry()
            provider = Neo4jConnectionProvider(
                name = "neo-probe", type = DatabaseType.NEO4J,
                host = container.host, port = container.getMappedPort(7687),
                user = "neo4j", password = SharedNeo4j.PASSWORD, database = "neo4j",
                config = emptyMap(), subtypeRegistry = registry, cypherDialect = CypherDialect.NEO4J_5,
            )
            manager = NonTransactionalPersistenceManager(provider, "neo4j", DatabaseType.NEO4J, registry)
        }

        @JvmStatic @AfterAll
        fun teardown() = provider.end()
    }

    override val pm: PersistenceManager get() = manager
    override val store = "neo4j"
    override fun clear() = manager.execute(QuerySpecification.withStatement("MATCH (n) DETACH DELETE n"))
}

@PostgresTests
class Probe607PostgresTest : Probe607Contract() {
    private val manager = PostgresTestDatabase.graphManager("probe")
    override val pm: PersistenceManager get() = manager
    override val store = "postgres"
    override fun clear() = PostgresTestDatabase.clear(manager)
}

@OracleTests
class Probe607OracleTest : Probe607Contract() {
    private val manager = OracleTestDatabase.graphManager("probe")
    override val pm: PersistenceManager get() = manager
    override val store = "oracle"
    override fun clear() = OracleTestDatabase.clear(manager)
}

class Probe607SqliteTest : Probe607Contract() {
    private val manager = SqliteTestDatabase.graphManager("probe")
    override val pm: PersistenceManager get() = manager
    override val store = "sqlite"
    override fun clear() = SqliteTestDatabase.clear(manager)
}
