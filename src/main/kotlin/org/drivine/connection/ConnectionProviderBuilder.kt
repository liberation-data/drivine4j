package org.drivine.connection

import org.drivine.DrivineException
import org.drivine.mapper.SubtypeRegistry
import org.drivine.query.QueryLanguage
import org.drivine.query.grammar.CypherDialect
import org.slf4j.LoggerFactory

/**
 * Builds the [ConnectionProvider] of one datasource from its connection properties and registers it:
 * a Bolt driver for Neo4j, Neptune and Memgraph, a FalkorDB client, or for Oracle and Postgres a JDBC
 * connection pool. What a property means is the engine's: on Oracle the database name is the service
 * to connect to, on Postgres the database, on SQLite the path of the file, and on each of them the
 * default graph path is the name of the graph. SQLite has no host.
 *
 * An engine with no wire to describe ([DatabaseType.buildableFromProperties] false) is not built
 * here; the application registers a provider for it.
 */
class ConnectionProviderBuilder(
    private val registry: DatabaseRegistry,
    private val subtypeRegistry: SubtypeRegistry? = null
) {
    private val logger = LoggerFactory.getLogger(ConnectionProviderBuilder::class.java)

    private var type: DatabaseType? = null
    private var host: String? = null
    private var port: Int? = null
    private var userName: String? = null
    private var password: String? = null
    private var protocol: String? = null
    private var poolMax: Int? = 40
    private var idleTimeout: Int? = null
    private var connectionTimeout: Int? = 5000
    private var name: String? = null
    private var defaultGraphPath: String? = null
    private var cypherDialect: CypherDialect? = null
    private var falkorDbTransactionMode: FalkorDbTransactionMode? = null
    private var region: String? = null
    private var neptuneAuth: NeptuneAuthMode? = null
    private var defaultLanguage: QueryLanguage? = null
    private var setsJitThreshold: Boolean = true

    fun withType(type: DatabaseType): ConnectionProviderBuilder = apply { this.type = type }
    fun host(host: String): ConnectionProviderBuilder = apply { this.host = host }
    fun port(port: Int): ConnectionProviderBuilder = apply { this.port = port }
    fun userName(userName: String): ConnectionProviderBuilder = apply { this.userName = userName }
    fun password(password: String): ConnectionProviderBuilder = apply { this.password = password }
    fun protocol(protocol: String): ConnectionProviderBuilder = apply { this.protocol = protocol }
    fun idleTimeout(idleTimeout: Int): ConnectionProviderBuilder = apply { this.idleTimeout = idleTimeout }
    fun databaseName(name: String): ConnectionProviderBuilder = apply { this.name = name }
    fun defaultGraphPath(path: String): ConnectionProviderBuilder = apply { this.defaultGraphPath = path }
    fun cypherDialect(dialect: CypherDialect): ConnectionProviderBuilder = apply { this.cypherDialect = dialect }

    /** The language of a statement that names none: see [ConnectionProperties.defaultLanguage]. */
    fun defaultLanguage(language: QueryLanguage): ConnectionProviderBuilder = apply { this.defaultLanguage = language }

    /** On Postgres, whether each connection is opened with a high JIT threshold: see [ConnectionProperties.setsJitThreshold]. */
    fun setsJitThreshold(sets: Boolean): ConnectionProviderBuilder = apply { this.setsJitThreshold = sets }

    /** Takes everything [properties] sets. What it leaves null keeps this builder's own default: a pool of 40 and five seconds to connect. */
    fun withProperties(properties: ConnectionProperties): ConnectionProviderBuilder {
        properties.type.let { withType(it) }
        properties.userName?.let { userName(it) }
        properties.password?.let { password(it) }
        properties.host.let { host(it) }
        properties.port?.let { port(it) }
        properties.poolMax?.let { poolMax = it }
        properties.connectionTimeout?.let { connectionTimeout = it }
        properties.idleTimeout?.let { idleTimeout(it) }
        properties.databaseName?.let { databaseName(it) }
        properties.protocol?.let { protocol(it) }
        properties.defaultGraphPath?.let { defaultGraphPath(it) }
        properties.cypherDialect?.let { cypherDialect(it) }
        properties.falkorDbTransactionMode?.let { falkorDbTransactionMode = it }
        properties.region?.let { region = it }
        properties.neptuneAuth?.let { neptuneAuth = it }
        properties.defaultLanguage?.let { defaultLanguage(it) }
        properties.setsJitThreshold?.let { setsJitThreshold(it) }
        return this
    }

    /**
     * The provider registered as [name]: the one that is there already, or one built from what this
     * builder was given and registered. A host is required but for SQLite, a file, and what else is
     * depends on the engine.
     */
    fun register(name: String = "default"): ConnectionProvider {
        registry.connectionProvider(name)?.let { return it }
        type?.let { languageRefusal(name, it, defaultLanguage) }?.let { throw DrivineException(it) }

        /* Checked ahead of the host requirement: an engine with no wire has no
         * host to be missing, so the caller needs directions, not a puzzle. */
        type?.takeIf { !it.buildableFromProperties }?.let {
            throw DrivineException(
                "${it.value} engines supply their own ConnectionProvider — register it as a bean " +
                    "(or via DatabaseRegistry.register); connection properties cannot build one"
            )
        }
        // A file has no host: SQLite is built from its path alone.
        if (type != DatabaseType.SQLITE) require(!host.isNullOrBlank()) { "Host config is required" }

        val provider = when (type) {
            DatabaseType.NEO4J -> buildNeo4jProvider(name)
            DatabaseType.NEPTUNE -> buildNeptuneProvider(name)
            DatabaseType.FALKORDB -> buildFalkorDbProvider(name)
            DatabaseType.MEMGRAPH -> buildMemgraphProvider(name)
            DatabaseType.ORACLE -> buildOracleProvider(name)
            DatabaseType.POSTGRES -> buildPostgresProvider(name)
            DatabaseType.SQLITE -> buildSqliteProvider(name)
            else -> throw DrivineException("Type $type is not supported by ConnectionProviderBuilder")
        }

        registry.register(provider)
        return registry.connectionProvider(name)!!
    }

    /** [defaultLanguage] as a JDBC provider takes it: Cypher where it is unset. */
    private val jdbcLanguage: QueryLanguage
        get() = defaultLanguage?.takeIf { it != QueryLanguage.PLATFORM_DEFAULT } ?: QueryLanguage.CYPHER

    private fun buildNeo4jProvider(name: String): ConnectionProvider {
        if (protocol == null) protocol = "bolt"
        requireNotNull(userName) { "Neo4j requires a username (use type: NEPTUNE for Amazon Neptune)" }
        if (idleTimeout != null) logger.warn("idleTimeout is not supported by Neo4j")

        val resolvedPort = port ?: 7687
        if (resolvedPort != 7687) logger.warn("$resolvedPort is a non-standard port for Neo4j")

        return Neo4jConnectionProvider(
            name = name,
            type = type!!,
            host = host!!,
            port = resolvedPort,
            user = userName!!,
            password = password,
            database = this.name,
            protocol = protocol!!,
            config = mapOf(
                "connectionTimeout" to connectionTimeout,
                "maxConnectionPoolSize" to poolMax
            ).filterValues { it != null }.mapValues { it.value as Any },
            subtypeRegistry = subtypeRegistry,
            cypherDialect = cypherDialect ?: CypherDialect.NEO4J_5,
        )
    }

    private fun buildNeptuneProvider(name: String): ConnectionProvider {
        if (protocol == null) protocol = "bolt"
        if (idleTimeout != null) logger.warn("idleTimeout is not supported by Neptune")

        val resolvedPort = port ?: 8182
        if (resolvedPort != 8182) logger.warn("$resolvedPort is a non-standard port for Neptune")

        // Neptune uses Bolt via the Neo4j driver — no username/password (IAM auth handled separately)
        return Neo4jConnectionProvider(
            name = name,
            type = type!!,
            host = host!!,
            port = resolvedPort,
            user = userName,  // null for tunnel, SigV4 token for public endpoint
            password = password,
            database = null,  // Neptune doesn't use named databases
            protocol = protocol!!,
            config = mapOf(
                "connectionTimeout" to connectionTimeout,
                "maxConnectionPoolSize" to poolMax,
                "region" to (region ?: System.getenv("AWS_REGION") ?: "us-east-1"),
                "neptuneAuth" to (neptuneAuth ?: NeptuneAuthMode.IAM),
            ).filterValues { it != null }.mapValues { it.value as Any },
            subtypeRegistry = subtypeRegistry,
            cypherDialect = cypherDialect ?: CypherDialect.NEPTUNE,
        )
    }

    private fun buildMemgraphProvider(name: String): ConnectionProvider {
        if (protocol == null) protocol = "bolt"
        if (idleTimeout != null) logger.warn("idleTimeout is not supported by Memgraph")

        val resolvedPort = port ?: 7687
        if (resolvedPort != 7687) logger.warn("$resolvedPort is a non-standard port for Memgraph")

        // Memgraph accepts empty credentials by default (auth disabled out of the box).
        // Users running an auth-enabled Memgraph can still supply username/password.
        return Neo4jConnectionProvider(
            name = name,
            type = type!!,
            host = host!!,
            port = resolvedPort,
            user = userName ?: "",
            password = password ?: "",
            database = this.name,
            protocol = protocol!!,
            config = mapOf(
                "connectionTimeout" to connectionTimeout,
                "maxConnectionPoolSize" to poolMax
            ).filterValues { it != null }.mapValues { it.value as Any },
            subtypeRegistry = subtypeRegistry,
            cypherDialect = cypherDialect ?: CypherDialect.MEMGRAPH,
        )
    }

    /**
     * Oracle: the database name is the service to connect to, and the default graph path names the
     * property graph and its tables (see [JdbcConnectionProvider.graphName]). A Cypher dialect or a
     * protocol has no meaning here, and is warned about rather than silently taken. The pool is made
     * here, and asks the database for a connection as it is: a service that cannot be reached, or a
     * user it turns away, fails the registration.
     */
    private fun buildOracleProvider(name: String): ConnectionProvider {
        requireNotNull(userName) { "Oracle requires a username" }
        // The database name is the service to connect to: the pluggable database, not the container.
        val service = requireNotNull(this.name) { "Oracle requires a databaseName: the service to connect to, such as FREEPDB1" }
        cypherDialect?.let { logger.warn("Oracle does not speak Cypher; the dialect $it set for datasource '$name' is ignored") }
        protocol?.let { logger.warn("Oracle is reached over JDBC; the protocol '$it' set for datasource '$name' is ignored") }
        val resolvedPort = port ?: 1521
        val url = JdbcConnectionProvider.oracleUrl(host!!, resolvedPort, service)
        return JdbcConnectionProvider.pooled(
            name = name,
            type = type!!,
            jdbcUrl = url,
            user = userName,
            password = password,
            poolMax = poolMax,
            connectionTimeoutMillis = connectionTimeout,
            idleTimeoutMillis = idleTimeout,
            subtypeRegistry = subtypeRegistry,
            graphName = defaultGraphPath ?: JdbcConnectionProvider.DEFAULT_GRAPH,
            defaultLanguage = jdbcLanguage,
        )
    }

    /**
     * Postgres: the database name is the database to connect to, and the default graph path names the
     * graph's tables (see [JdbcConnectionProvider.graphName]). As on Oracle, a Cypher dialect or a
     * protocol has no meaning here and is warned about, and a database that cannot be reached fails
     * the registration.
     */
    private fun buildPostgresProvider(name: String): ConnectionProvider {
        requireNotNull(userName) { "Postgres requires a username" }
        val database = requireNotNull(this.name) { "Postgres requires a databaseName: the database to connect to" }
        cypherDialect?.let { logger.warn("Postgres does not speak Cypher; the dialect $it set for datasource '$name' is ignored") }
        protocol?.let { logger.warn("Postgres is reached over JDBC; the protocol '$it' set for datasource '$name' is ignored") }
        val resolvedPort = port ?: 5432
        return JdbcConnectionProvider.pooled(
            name = name,
            type = type!!,
            jdbcUrl = JdbcConnectionProvider.postgresUrl(host!!, resolvedPort, database),
            user = userName,
            password = password,
            poolMax = poolMax,
            connectionTimeoutMillis = connectionTimeout,
            idleTimeoutMillis = idleTimeout,
            subtypeRegistry = subtypeRegistry,
            graphName = defaultGraphPath ?: JdbcConnectionProvider.DEFAULT_GRAPH,
            defaultLanguage = jdbcLanguage,
            setsJitThreshold = setsJitThreshold,
        )
    }

    /**
     * SQLite: the database name is the path of the file, made if it is not there, and the default graph
     * path names the graph's tables (see [JdbcConnectionProvider.graphName]). A file has no host or
     * protocol, and SQLite no Cypher dialect: each is warned about where it is set. A port, a user and a
     * password are not read, nor are the connection and idle timeouts.
     */
    private fun buildSqliteProvider(name: String): ConnectionProvider {
        val path = requireNotNull(this.name) { "SQLite requires a databaseName: the path of the database file" }
        cypherDialect?.let { logger.warn("SQLite does not speak Cypher; the dialect $it set for datasource '$name' is ignored") }
        protocol?.let { logger.warn("SQLite is a file; the protocol '$it' set for datasource '$name' is ignored") }
        host?.takeIf { it.isNotBlank() }?.let { logger.warn("SQLite is a file; the host '$it' set for datasource '$name' is ignored") }
        return JdbcConnectionProvider.sqlite(
            name = name,
            path = path,
            poolMax = poolMax,
            subtypeRegistry = subtypeRegistry,
            graphName = defaultGraphPath ?: JdbcConnectionProvider.DEFAULT_GRAPH,
            defaultLanguage = jdbcLanguage,
        )
    }

    private fun buildFalkorDbProvider(name: String): ConnectionProvider {
        val resolvedPort = port ?: 6379
        if (resolvedPort != 6379) logger.warn("$resolvedPort is a non-standard port for FalkorDB")

        val resolvedDialect = cypherDialect ?: CypherDialect.FALKORDB
        if (resolvedDialect == CypherDialect.NEO4J_4 || resolvedDialect == CypherDialect.NEO4J_5) {
            throw DrivineException("FalkorDB does not support $resolvedDialect. Use FALKORDB instead.")
        }

        return FalkorDbConnectionProvider(
            name = name,
            host = host!!,
            port = resolvedPort,
            password = password,
            graphName = this.name ?: "graph",
            transactionMode = falkorDbTransactionMode ?: FalkorDbTransactionMode.WARN,
            subtypeRegistry = subtypeRegistry,
            cypherDialect = resolvedDialect,
        )
    }

    internal companion object {
        /**
         * Why [language] cannot be the default language of datasource [name], of [type]: SQL on a store that runs only
         * Cypher ([DatabaseType.speaksCypher]). Null where it can be.
         */
        fun languageRefusal(name: String, type: DatabaseType, language: QueryLanguage?): String? {
            if (language != QueryLanguage.SQL || !type.speaksCypher) return null
            return "Datasource '$name' is ${type.value}, which runs Cypher and no SQL, so its defaultLanguage cannot be SQL. " +
                "Leave defaultLanguage unset, or set it to CYPHER, and mark a statement that is SQL with sqlStatement(...) " +
                "on a store that speaks SQL."
        }
    }
}
