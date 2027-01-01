package org.drivine.manager

import org.drivine.backend.oracle.OracleGraph
import org.drivine.backend.postgres.PostgresGraph
import org.drivine.backend.sqlite.SqliteGraph
import org.drivine.connection.ConnectionProvider
import org.drivine.connection.DataSourceMap
import org.drivine.connection.DatabaseRegistry
import org.drivine.connection.DatabaseType
import org.drivine.connection.JdbcConnectionProvider
import org.drivine.mapper.SubtypeRegistry
import org.drivine.oracle.OracleTestDatabase
import org.drivine.oracle.OracleTests
import org.drivine.postgres.PostgresTestDatabase
import org.drivine.postgres.PostgresTests
import org.drivine.query.CypherStatement
import org.drivine.query.QuerySpecification
import org.drivine.query.sqlStatement
import org.drivine.schema.SchemaItemKind
import org.drivine.schema.SimilarityFunction
import org.drivine.schema.VectorIndexSpec
import org.drivine.sqlite.SqliteTestDatabase
import org.drivine.transaction.TransactionContextHolder
import org.drivine.transaction.Transactions
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import javax.sql.DataSource
import kotlin.math.abs
import kotlin.random.Random
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * Neo4j's `CALL db.index.vector.queryNodes(name, k, vector)` on each SQL store, through a [PersistenceManager]: compiled by
 * the shared module given the graph's vector indexes as its catalog records them (liberation-data/drivine-cypher-spec#160,
 * liberation-data/drivine4j#1013), so a search finds an index made through the schema API by its name, and one Neo4j's DDL
 * made by the DDL's name, and scores its nodes as Neo4j does: (1 + cos) / 2 by cosine, 1 / (1 + d²) by euclidean. An index
 * the graph has not made is refused as Neo4j refuses one that doesn't exist, and so is a `k` or a vector Neo4j fails. Each
 * test has a graph of its own, so the indexes are its alone. Ported from drivine-python's `test_vector_query_nodes.py`.
 */
abstract class VectorQueryNodesContract {

    /** The store's data source. */
    abstract val dataSource: DataSource

    /** The store. */
    abstract val type: DatabaseType

    /** Makes the tables of the graph [graph], through [pm]. */
    abstract fun ensure(graph: String, pm: PersistenceManager)

    /** Drops the graph [graph], and what was made beside it. */
    abstract fun drop(graph: String)

    /** The SQL that drops the catalog table of [graph]. */
    abstract fun dropCatalog(graph: String): String

    /** The catalog table of [graph]. */
    abstract fun catalog(graph: String): String

    /** The SQL that records [aliases], a JSON list, as the aliases of the vector index of [label] in the catalog of [graph]. */
    abstract fun aliased(graph: String, label: String, aliases: String): String

    /** The SQL that records [value], JSON, as the [key] of the details of the vector index of [label] in the catalog of [graph]. */
    abstract fun detailed(graph: String, label: String, key: String, value: String): String

    /** The SQL that removes the [key] of the details of the vector index of [label] in the catalog of [graph]. */
    abstract fun undetailed(graph: String, label: String, key: String): String

    protected lateinit var graph: String
    protected lateinit var holder: TransactionContextHolder
    protected lateinit var pm: PersistenceManager
    protected lateinit var transactional: PersistenceManager

    @BeforeEach
    fun start() {
        graph = "vqn" + Random.nextInt(0, Int.MAX_VALUE).toString(36)
        val provider: ConnectionProvider = JdbcConnectionProvider(graph, type, dataSource, SubtypeRegistry(), graphName = graph)
        val registry = DatabaseRegistry(DataSourceMap()).also { it.register(provider) }
        holder = TransactionContextHolder(registry)
        val factory = PersistenceManagerFactory(registry, holder)
        pm = factory.get(graph, PersistenceManagerType.NON_TRANSACTIONAL)
        transactional = factory.get(graph, PersistenceManagerType.TRANSACTIONAL)
        ensure(graph, pm)
    }

    @AfterEach
    fun end() = drop(graph)

    protected fun cypher(statement: String, on: PersistenceManager = pm) = on.execute(QuerySpecification.withStatement(CypherStatement(statement)))

    protected fun sql(statement: String) = pm.execute(QuerySpecification.withStatement(sqlStatement(statement)))

    private fun count(on: PersistenceManager): Long =
        on.query(QuerySpecification.withStatement(CypherStatement("MATCH (n:Chunk) RETURN count(n)")).transform(Long::class.java)).single()

    protected fun search(
        name: String, k: Any = 2, vector: String = "[1.0, 0.0, 0.0]", parameters: Map<String, Any?> = emptyMap(), on: PersistenceManager = pm,
    ): List<Pair<String, Double>> = on.query(
        QuerySpecification.withStatement(CypherStatement("CALL db.index.vector.queryNodes($name, $k, $vector) YIELD node, score RETURN {id: node.id, score: score}"))
            .bind(parameters).transform(Map::class.java),
    ).map { it["id"] as String to (it["score"] as Number).toDouble() }

    protected fun assertScored(expected: List<Pair<String, Double>>, found: List<Pair<String, Double>>) {
        assertEquals(expected.map { it.first }, found.map { it.first }, "scored $found")
        expected.zip(found).forEach { (e, f) -> assertTrue(abs(e.second - f.second) <= TOLERANCE, "${e.first} in $found") }
    }

    protected fun refusal(block: () -> Unit): String = generateSequence(assertFailsWith<Exception> { block() } as Throwable) { it.cause }
        .mapNotNull { it.message }.joinToString(" | ")

    @Test
    fun `finds an index the schema API made by its name, and scores by cosine as Neo4j`() {
        pm.indexes.ensure(VectorIndexSpec("Chunk", "embedding", 3))
        cypher(CHUNKS)
        assertScored(listOf("a" to 1.0, "c" to 0.8), search("'Chunk_embedding_vector'"))
        assertScored(listOf("a" to 1.0, "c" to 0.8, "b" to 0.5, "g" to 0.0), search("'Chunk_embedding_vector'", k = 10))
    }

    @Test
    fun `finds an index Neo4j's DDL made by the DDL's name, and by the schema API's`() {
        cypher(
            "CREATE VECTOR INDEX chunk_cos FOR (c:Chunk) ON c.embedding OPTIONS {indexConfig: " +
                "{`vector.dimensions`: 3, `vector.similarity_function`: 'cosine'}}",
        )
        cypher(CHUNKS)
        assertScored(listOf("a" to 1.0, "c" to 0.8), search("'chunk_cos'"))
        assertScored(listOf("a" to 1.0, "c" to 0.8), search("'Chunk_embedding_vector'"))
    }

    @Test
    fun `scores by euclidean as Neo4j, with k and the vector given as parameters`() {
        pm.indexes.ensure(VectorIndexSpec("Place", "embedding", 3, SimilarityFunction.EUCLIDEAN))
        cypher(CHUNKS)
        assertScored(
            listOf("q" to 1.0, "r" to 0.25),
            search("'Place_embedding_vector'", "\$k", "\$vector", mapOf("k" to 2, "vector" to listOf(0.0, 0.0, 0.0))),
        )
        // The index is found as the statement is compiled, so its name is written, not given.
        assertContains(refusal { search("\$name", parameters = mapOf("name" to "Place_embedding_vector")) }, "with its index named by a string")
    }

    @Test
    fun `refuses an index the graph has not made, as Neo4j refuses one that doesn't exist`() {
        pm.indexes.ensure(VectorIndexSpec("Chunk", "embedding", 3))
        cypher(CHUNKS)
        assertContains(refusal { search("'missing'") }, "The index 'missing' does not exist")
    }

    @Test
    fun `refuses a k or a vector Neo4j fails`() {
        pm.indexes.ensure(VectorIndexSpec("Chunk", "embedding", 3))
        assertContains(refusal { search("'Chunk_embedding_vector'", k = "2.0") }, "takes a whole number of neighbours, not 2.0")
        assertContains(refusal { search("'Chunk_embedding_vector'", k = 0) }, "takes a number of neighbours from 1 to 2147483647, not 0")
        assertContains(refusal { search("'Chunk_embedding_vector'", vector = "[1.0, 0.0]") }, "is of vectors of 3 dimensions, and the query vector has 2")
    }

    @Test
    fun `refuses a search on a graph whose catalog is not there as one of an index not made`() {
        cypher(CHUNKS)
        sql(dropCatalog(graph))
        assertContains(refusal { search("'Chunk_embedding_vector'") }, "The index 'Chunk_embedding_vector' does not exist")
    }

    @Test
    fun `searches inside a transaction on its connection, and leaves the transaction to go on`() {
        pm.indexes.ensure(VectorIndexSpec("Chunk", "embedding", 3))
        Transactions(holder).transaction(rollback = true) {
            cypher(CHUNKS, transactional)
            // The catalog is read on the transaction's connection, so the search finds the nodes written in it; and the
            // transaction goes on after.
            assertScored(listOf("a" to 1.0, "c" to 0.8), search("'Chunk_embedding_vector'", on = transactional))
            assertScored(listOf("a" to 1.0, "c" to 0.8), search("'Chunk_embedding_vector'", on = transactional))
        }
        assertEquals(emptyList(), search("'Chunk_embedding_vector'"))
    }

    @Test
    fun `a search refused for want of a catalog leaves the caller's transaction to go on and commit`() {
        sql(dropCatalog(graph))
        Transactions(holder).transaction {
            cypher("CREATE (:Chunk {id: 't1', embedding: [1.0, 0.0, 0.0]})", transactional)
            assertContains(refusal { search("'Chunk_embedding_vector'", on = transactional) }, "The index 'Chunk_embedding_vector' does not exist")
            cypher("CREATE (:Chunk {id: 't2', embedding: [0.0, 1.0, 0.0]})", transactional)
            assertEquals(2L, count(transactional))
        }
        assertEquals(2L, count(pm))
    }

    @Test
    fun `a catalog read that fails fails only the search, and the caller's transaction goes on and commits`() {
        // A table of the catalog's name that isn't one: the catalog is there, and its read fails. On Postgres a statement that
        // fails ends the transaction it is in, unless it ran in a savepoint.
        sql(dropCatalog(graph))
        sql("CREATE TABLE ${catalog(graph)} (x INT)")
        Transactions(holder).transaction {
            cypher("CREATE (:Chunk {id: 't1', embedding: [1.0, 0.0, 0.0]})", transactional)
            refusal { search("'Chunk_embedding_vector'", on = transactional) }
            cypher("CREATE (:Chunk {id: 't2', embedding: [0.0, 1.0, 0.0]})", transactional)
            assertEquals(2L, count(transactional))
        }
        assertEquals(2L, count(pm))
    }

    @Test
    fun `an index made or dropped since the last search is found as it now is`() {
        cypher(CHUNKS)
        val spec = VectorIndexSpec("Chunk", "embedding", 3)
        assertContains(refusal { search("'Chunk_embedding_vector'") }, "does not exist")
        pm.indexes.ensure(spec)
        assertScored(listOf("a" to 1.0, "c" to 0.8), search("'Chunk_embedding_vector'"))
        pm.indexes.drop(spec)
        assertContains(refusal { search("'Chunk_embedding_vector'") }, "does not exist")
    }

    @Test
    fun `an alias two records carry is found on the record read first, an unnamed one first, then by name byte by byte`() {
        // Byte by byte "B_vec" comes before "a_vec", which a collation of a language puts first.
        pm.indexes.ensure(VectorIndexSpec("Alpha", "embedding", 3, name = "a_vec"))
        pm.indexes.ensure(VectorIndexSpec("Beta", "embedding", 3, name = "B_vec"))
        pm.indexes.ensure(VectorIndexSpec("Gamma", "embedding", 3))
        sql(aliased(graph, "Alpha", "[\"shared\"]"))
        sql(aliased(graph, "Beta", "[\"shared\", \"shared2\"]"))
        sql(aliased(graph, "Gamma", "[\"shared2\"]"))
        // A record of no name, which an earlier version wrote, answers to its default name.
        sql("UPDATE ${catalog(graph)} SET name = NULL WHERE kind = 'VECTOR_INDEX' AND label = 'Gamma'")
        cypher(
            "CREATE (:Alpha {id: 'alpha', embedding: [1.0, 0.0, 0.0]}), (:Beta {id: 'beta', embedding: [1.0, 0.0, 0.0]}), " +
                "(:Gamma {id: 'gamma', embedding: [1.0, 0.0, 0.0]})",
        )
        assertEquals(listOf("beta"), search("'shared'").map { it.first })
        assertEquals(listOf("gamma"), search("'shared2'").map { it.first })
        assertEquals(listOf("alpha"), search("'a_vec'").map { it.first })
        assertEquals(listOf("gamma"), search("'Gamma_embedding_vector'").map { it.first })
    }

    @Test
    fun `refuses an index whose record's similarity is a list or a map, not a name, as one not made`() {
        pm.indexes.ensure(VectorIndexSpec("Chunk", "embedding", 3))
        pm.indexes.ensure(VectorIndexSpec("Place", "embedding", 3))
        cypher(CHUNKS)
        sql(detailed(graph, "Chunk", "similarity", "[\"COSINE\"]"))
        sql(detailed(graph, "Place", "similarity", "{\"name\": \"COSINE\"}"))
        assertContains(refusal { search("'Chunk_embedding_vector'") }, "The index 'Chunk_embedding_vector' does not exist")
        assertContains(refusal { search("'Place_embedding_vector'") }, "The index 'Place_embedding_vector' does not exist")
    }

    @Test
    fun `searches an index whose record names no similarity by cosine, not refuses it`() {
        // A record an earlier version wrote, or one written by hand, may leave the similarity out.
        pm.indexes.ensure(VectorIndexSpec("Chunk", "embedding", 3))
        cypher(CHUNKS)
        sql(undetailed(graph, "Chunk", "similarity"))
        assertScored(listOf("a" to 1.0, "c" to 0.8), search("'Chunk_embedding_vector'"))
    }

    @Test
    fun `refuses an index whose record's similarity is empty text, as one not made, not measured by cosine`() {
        // Oracle reads JSON's "" as null, which is a record of no similarity, measured by cosine.
        pm.indexes.ensure(VectorIndexSpec("Chunk", "embedding", 3))
        pm.indexes.ensure(VectorIndexSpec("Alpha", "embedding", 3))
        cypher(CHUNKS)
        cypher("CREATE (:Alpha {id: 'alpha', embedding: [1.0, 0.0, 0.0]})")
        sql(detailed(graph, "Chunk", "similarity", "\"\""))
        assertContains(refusal { search("'Chunk_embedding_vector'") }, "The index 'Chunk_embedding_vector' does not exist")
        assertEquals(listOf("alpha"), search("'Alpha_embedding_vector'").map { it.first })
    }

    @Test
    fun `refuses an index whose record's size is true, or a number only a double rounds to a whole one, as one not made`() {
        // SQLite reads JSON's true as 1, and a number as a double.
        pm.indexes.ensure(VectorIndexSpec("Chunk", "embedding", 3))
        pm.indexes.ensure(VectorIndexSpec("Place", "embedding", 3))
        pm.indexes.ensure(VectorIndexSpec("Alpha", "embedding", 3))
        cypher(CHUNKS)
        sql(detailed(graph, "Chunk", "dimensions", "true"))
        sql(detailed(graph, "Place", "dimensions", "3.0000000000000000001"))
        sql(detailed(graph, "Alpha", "dimensions", "3.0"))
        assertContains(refusal { search("'Chunk_embedding_vector'", vector = "[1.0]") }, "The index 'Chunk_embedding_vector' does not exist")
        assertContains(refusal { search("'Place_embedding_vector'") }, "The index 'Place_embedding_vector' does not exist")
        assertEquals(emptyList(), search("'Alpha_embedding_vector'"))
    }

    companion object {
        const val TOLERANCE = 1e-6

        /**
         * The nodes searched. From [1, 0, 0] by cosine, `a` scores 1.0, `c` 0.8, `b` 0.5 and `g` 0.0; `f` has no embedding, and
         * `o` isn't a Chunk. From [0, 0, 0] by euclidean, `q` scores 1.0, `r` 1 / (1 + 3) and `p` 1 / (1 + 25).
         */
        const val CHUNKS =
            "CREATE (:Chunk {id: 'a', embedding: [1.0, 0.0, 0.0]}), (:Chunk {id: 'b', embedding: [0.0, 1.0, 0.0]}), " +
                "(:Chunk {id: 'c', embedding: [0.6, 0.8, 0.0]}), (:Chunk {id: 'g', embedding: [-1.0, 0.0, 0.0]}), " +
                "(:Chunk {id: 'f'}), (:Other {id: 'o', embedding: [1.0, 0.0, 0.0]}), " +
                "(:Place {id: 'p', embedding: [3.0, 4.0, 0.0]}), (:Place {id: 'q', embedding: [0.0, 0.0, 0.0]}), " +
                "(:Place {id: 'r', embedding: [1.0, 1.0, 1.0]})"
    }
}

@PostgresTests
class VectorQueryNodesPostgresTest : VectorQueryNodesContract() {
    override val dataSource: DataSource get() = PostgresTestDatabase.provider.nativeDriver
    override val type = DatabaseType.POSTGRES

    override fun ensure(graph: String, pm: PersistenceManager) = PostgresGraph(graph).ensure(pm)

    override fun drop(graph: String) {
        PostgresTestDatabase.drop(graph)
        // The graph's functions, by their signatures.
        dataSource.connection.use { c ->
            val functions = c.createStatement().use { s ->
                s.executeQuery(
                    "SELECT p.oid::regprocedure::text FROM pg_proc p WHERE p.pronamespace = current_schema()::regnamespace AND p.proname LIKE '${graph}\\_%'",
                ).use { r -> buildList { while (r.next()) add(r.getString(1)) } }
            }
            functions.forEach { f -> c.createStatement().use { it.execute("DROP FUNCTION IF EXISTS $f CASCADE") } }
        }
    }

    override fun dropCatalog(graph: String) = "DROP TABLE ${catalog(graph)}"

    override fun catalog(graph: String) = PostgresGraph(graph).catalog

    override fun aliased(graph: String, label: String, aliases: String) =
        "UPDATE ${catalog(graph)} SET details = jsonb_set(details, '{aliases}', '$aliases'::jsonb) WHERE kind = 'VECTOR_INDEX' AND label = '$label'"

    override fun detailed(graph: String, label: String, key: String, value: String) =
        "UPDATE ${catalog(graph)} SET details = jsonb_set(details, '{$key}', '$value'::jsonb) WHERE kind = 'VECTOR_INDEX' AND label = '$label'"

    override fun undetailed(graph: String, label: String, key: String) =
        "UPDATE ${catalog(graph)} SET details = details - '$key' WHERE kind = 'VECTOR_INDEX' AND label = '$label'"

    @Test
    fun `finds an index whose HNSW index was dropped through its record, and measures every node of the label`() {
        pm.indexes.ensure(VectorIndexSpec("Chunk", "embedding", 3))
        cypher(CHUNKS)
        val made = pm.query(
            QuerySpecification.withStatement(sqlStatement("SELECT object_name FROM ${catalog(graph)} WHERE kind = 'VECTOR_INDEX'")).transform(String::class.java),
        ).single()
        sql("DROP INDEX $made")
        // The schema listing leaves out a record whose object is gone; a search reads the record as it is.
        assertEquals(emptyList(), pm.indexes.list().filter { it.kind == SchemaItemKind.VECTOR_INDEX })
        assertScored(listOf("a" to 1.0, "c" to 0.8), search("'Chunk_embedding_vector'"))
    }
}

@OracleTests
class VectorQueryNodesOracleTest : VectorQueryNodesContract() {
    override val dataSource: DataSource get() = OracleTestDatabase.provider.nativeDriver
    override val type = DatabaseType.ORACLE

    override fun ensure(graph: String, pm: PersistenceManager) = OracleGraph(graph).ensure(pm)

    override fun drop(graph: String) {
        val oracle = OracleGraph(graph)
        OracleTestDatabase.drop(
            "PROPERTY GRAPH $graph", *listOf("Chunk", "Place", "Alpha", "Beta", "Gamma").map { "TABLE ${oracle.vectors(it, "embedding")}" }.toTypedArray(),
            "TABLE ${graph}_edge", "TABLE ${graph}_node", "TABLE ${graph}_schema",
        )
        // The graph's functions.
        dataSource.connection.use { c ->
            val functions = c.createStatement().use { s ->
                s.executeQuery("SELECT object_name FROM user_objects WHERE object_type = 'FUNCTION' AND object_name LIKE UPPER('${graph}\\_%') ESCAPE '\\'")
                    .use { r -> buildList { while (r.next()) add(r.getString(1)) } }
            }
            functions.forEach { f -> c.createStatement().use { it.execute("DROP FUNCTION \"$f\"") } }
        }
    }

    override fun dropCatalog(graph: String) = "DROP TABLE ${catalog(graph)} PURGE"

    override fun catalog(graph: String) = OracleGraph(graph).catalog

    override fun aliased(graph: String, label: String, aliases: String) =
        "UPDATE ${catalog(graph)} SET details = JSON_MERGEPATCH(details, '{\"aliases\": $aliases}') WHERE kind = 'VECTOR_INDEX' AND label = '$label'"

    override fun detailed(graph: String, label: String, key: String, value: String) =
        "UPDATE ${catalog(graph)} SET details = JSON_MERGEPATCH(details, '{\"$key\": $value}') WHERE kind = 'VECTOR_INDEX' AND label = '$label'"

    override fun undetailed(graph: String, label: String, key: String) =
        "UPDATE ${catalog(graph)} SET details = JSON_TRANSFORM(details, REMOVE '$.$key') WHERE kind = 'VECTOR_INDEX' AND label = '$label'"

    /** The details are read as a CLOB, whole: a record's past the 32,767 bytes a VARCHAR2 holds is read to its last alias. */
    @Test
    fun `finds an index by the last alias of a record whose details are past a VARCHAR2's size`() {
        pm.indexes.ensure(VectorIndexSpec("Chunk", "embedding", 3))
        cypher(CHUNKS)
        // A thousand aliases of 46 characters each, about 50,000 bytes of JSON.
        sql(
            "UPDATE ${catalog(graph)} SET details = JSON_MERGEPATCH(details, (SELECT '{\"aliases\": ' || " +
                "JSON_ARRAYAGG('alias_' || LPAD(LEVEL, 40, '0') ORDER BY LEVEL RETURNING CLOB) || '}' FROM dual CONNECT BY LEVEL <= 1000)) " +
                "WHERE kind = 'VECTOR_INDEX' AND label = 'Chunk'",
        )
        assertScored(listOf("a" to 1.0, "c" to 0.8), search("'alias_${"1000".padStart(40, '0')}'"))
    }

    /**
     * The thin driver sets a session's sort by the JVM's locale, a language's for one of Germany, which puts "a_vec" before
     * "B_vec": the records are still read byte by byte, so a search finds the same index on any JVM.
     */
    @Test
    fun `an alias two records carry is found on the record read first byte by byte, whatever the session's sort`() {
        pm.indexes.ensure(VectorIndexSpec("Alpha", "embedding", 3, name = "a_vec"))
        pm.indexes.ensure(VectorIndexSpec("Beta", "embedding", 3, name = "B_vec"))
        sql(aliased(graph, "Alpha", "[\"shared\"]"))
        sql(aliased(graph, "Beta", "[\"shared\"]"))
        cypher("CREATE (:Alpha {id: 'alpha', embedding: [1.0, 0.0, 0.0]}), (:Beta {id: 'beta', embedding: [1.0, 0.0, 0.0]})")
        fun session(statement: String) = transactional.execute(QuerySpecification.withStatement(sqlStatement(statement)))
        Transactions(holder).transaction {
            val sort = transactional.query(
                QuerySpecification.withStatement(sqlStatement("SELECT value FROM nls_session_parameters WHERE parameter = 'NLS_SORT'"))
                    .transform(String::class.java),
            ).single()
            session("ALTER SESSION SET NLS_SORT = GERMAN")
            try {
                assertEquals(listOf("beta"), search("'shared'", on = transactional).map { it.first })
            } finally {
                session("ALTER SESSION SET NLS_SORT = $sort")
            }
        }
    }
}

class VectorQueryNodesSqliteTest : VectorQueryNodesContract() {
    override val dataSource: DataSource get() = SqliteTestDatabase.provider.nativeDriver
    override val type = DatabaseType.SQLITE

    override fun ensure(graph: String, pm: PersistenceManager) = SqliteGraph(graph).ensure(pm)

    override fun drop(graph: String) {
        SqliteTestDatabase.drop(graph)
        // The side tables of the indexes and their queues, with their triggers.
        dataSource.connection.use { c ->
            val tables = c.createStatement().use { s ->
                s.executeQuery("SELECT name FROM sqlite_master WHERE type = 'table' AND name LIKE '${graph}\\_%' ESCAPE '\\'")
                    .use { r -> buildList { while (r.next()) add(r.getString(1)) } }
            }
            tables.forEach { t -> c.createStatement().use { it.execute("DROP TABLE IF EXISTS \"$t\"") } }
        }
    }

    override fun dropCatalog(graph: String) = "DROP TABLE ${catalog(graph)}"

    override fun catalog(graph: String) = SqliteGraph(graph).catalog

    override fun aliased(graph: String, label: String, aliases: String) =
        "UPDATE ${catalog(graph)} SET details = json_set(details, '$.aliases', json('$aliases')) WHERE kind = 'VECTOR_INDEX' AND label = '$label'"

    override fun detailed(graph: String, label: String, key: String, value: String) =
        "UPDATE ${catalog(graph)} SET details = json_set(details, '$.$key', json('$value')) WHERE kind = 'VECTOR_INDEX' AND label = '$label'"

    override fun undetailed(graph: String, label: String, key: String) =
        "UPDATE ${catalog(graph)} SET details = json_remove(details, '$.$key') WHERE kind = 'VECTOR_INDEX' AND label = '$label'"

    /** Only SQLite keeps details that aren't JSON: the record is left out, and every other search of the graph goes on. */
    @Test
    fun `refuses an index whose record's details aren't JSON as one not made, and searches the others`() {
        pm.indexes.ensure(VectorIndexSpec("Chunk", "embedding", 3))
        pm.indexes.ensure(VectorIndexSpec("Alpha", "embedding", 3))
        cypher(CHUNKS)
        cypher("CREATE (:Alpha {id: 'alpha', embedding: [1.0, 0.0, 0.0]})")
        sql("UPDATE ${catalog(graph)} SET details = 'not json' WHERE kind = 'VECTOR_INDEX' AND label = 'Chunk'")
        assertContains(refusal { search("'Chunk_embedding_vector'") }, "The index 'Chunk_embedding_vector' does not exist")
        assertEquals(listOf("alpha"), search("'Alpha_embedding_vector'").map { it.first })
    }

    /**
     * Only SQLite keeps a value of another type than its column's: a record whose details or properties are a blob, even of
     * JSON's bytes, isn't read as their text, as Drivine for TypeScript reads it, so it is left out.
     */
    @Test
    fun `refuses an index whose record's details or properties are a blob, not text, as one not made`() {
        pm.indexes.ensure(VectorIndexSpec("Chunk", "embedding", 3))
        pm.indexes.ensure(VectorIndexSpec("Place", "embedding", 3, name = "place_vec"))
        pm.indexes.ensure(VectorIndexSpec("Alpha", "embedding", 3))
        cypher(CHUNKS)
        cypher("CREATE (:Alpha {id: 'alpha', embedding: [1.0, 0.0, 0.0]})")
        sql("UPDATE ${catalog(graph)} SET details = CAST(details AS BLOB) WHERE kind = 'VECTOR_INDEX' AND label = 'Chunk'")
        sql("UPDATE ${catalog(graph)} SET properties = CAST(properties AS BLOB) WHERE kind = 'VECTOR_INDEX' AND label = 'Place'")
        assertContains(refusal { search("'Chunk_embedding_vector'") }, "The index 'Chunk_embedding_vector' does not exist")
        assertContains(refusal { search("'place_vec'") }, "The index 'place_vec' does not exist")
        assertEquals(listOf("alpha"), search("'Alpha_embedding_vector'").map { it.first })
    }
}
