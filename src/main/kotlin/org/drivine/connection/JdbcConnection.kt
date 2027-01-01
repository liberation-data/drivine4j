package org.drivine.connection

import org.drivine.DrivineException
import org.drivine.backend.oracle.OracleGraph
import org.drivine.backend.oracle.OracleIndexedProperties
import org.drivine.backend.oracle.OracleStoredFunctions
import org.drivine.backend.postgres.PostgresGraph
import org.drivine.backend.postgres.PostgresStoredFunctions
import org.drivine.backend.sql.NeedsEnsuring
import org.drivine.backend.sql.WritePlan
import org.drivine.backend.sqlite.SqliteGraph
import org.drivine.backend.sqlite.SqliteSql
import org.drivine.backend.sqlite.SqliteVectorIndexes
import org.drivine.backend.sqlite.SqliteVersion
import org.drivine.backend.sqlite.SqliteWriteFloor
import org.drivine.cypher.sql.CompiledCypher
import org.drivine.cypher.sql.FailFunction
import org.drivine.cypher.store.ddl.PostgresDdl
import org.drivine.logger.StatementLogger
import org.drivine.mapper.JdbcResultMapper
import org.drivine.mapper.JdbcRow
import org.drivine.mapper.JdbcTypedValues
import org.drivine.mapper.ResultMapper
import org.drivine.query.CasingStatement
import org.drivine.query.JdbcParameterCoercer
import org.drivine.query.ParameterCoercer
import org.drivine.query.QueryLanguage
import org.drivine.query.QueryResult
import org.drivine.query.QuerySpecification
import org.drivine.query.SpecCompiler
import org.drivine.query.SqlParameters
import org.drivine.query.TemporalCoercer
import org.drivine.query.sqlStatement
import org.slf4j.LoggerFactory
import java.io.StringReader
import java.math.BigDecimal
import java.sql.PreparedStatement
import java.sql.Types
import java.time.Duration
import java.time.Instant
import java.time.temporal.Temporal

/**
 * A connection to a database that speaks SQL, over JDBC.
 *
 * A statement names its parameters `$name`, as a Cypher statement does; they are bound by position,
 * once for each place a name occurs. A value is bound as the driver takes it: a string (on Oracle as
 * a CLOB past what a `VARCHAR2` holds), a character as a string, a null as a character null the database
 * converts to the type the statement wants, and anything else through `setObject`, so a number, a
 * boolean, a `java.time` value or a byte array; on Oracle a NaN or an infinity, which a `NUMBER` can't hold, goes
 * as a `BINARY_DOUBLE`. A collection or a map is bound as JSON text, and a
 * `ZonedDateTime` as its offset form, by [JdbcParameterCoercer] before it gets here. An array of
 * objects, or an enum, is not a bound value: the driver refuses it.
 *
 * What it returns is its result set, or for a PL/SQL block the first result set the block hands back
 * with `DBMS_SQL.RETURN_RESULT`. A block is how a statement that writes returns rows on Oracle: it is
 * one statement to the database, applied whole or not at all. On Postgres a statement that writes
 * returns rows itself, with `RETURNING`, or as a function's result.
 *
 * SQLite has no type for a moment, a date or a decimal: one is bound as its ISO text, which SQLite's
 * date functions read, and a decimal as the number it is. Nor has it a JSON type, so a column cannot say
 * it holds a document: a statement that opens with `/* drivine:json */`, as Drivine's own statements
 * over a SQLite graph do, has each of its text values read as the JSON it is, and any other statement's
 * text is text, as JSON in a character column is on the other stores (see [JdbcResultMapper.sqliteRows]).
 */
class JdbcConnection(
    private val connection: java.sql.Connection,
    private val resultMapper: ResultMapper,
    /** The database spoken to: Oracle binds a long string as a CLOB, which Postgres would take for a large object. */
    private val type: DatabaseType = DatabaseType.ORACLE,
    /** The graph a Cypher statement is compiled against: its tables are `<graph>_node` and `<graph>_edge`. */
    private val graphName: String = JdbcConnectionProvider.DEFAULT_GRAPH,
    /**
     * On SQLite, how long a transaction may hold the file's write lock before its end is logged as a warning: the
     * lock is taken as the transaction begins, and every other writer to the file waits for it.
     */
    private val lockWarning: Duration = Duration.ofSeconds(5),
    /** Why the store runs no Cypher, an Oracle older than 23.9, as its provider found it; null where it runs Cypher. */
    private val cypherRefusal: String? = null,
    /**
     * The language of a statement that names none ([QueryLanguage.PLATFORM_DEFAULT]): Cypher, compiled to the store's SQL,
     * unless the connection's registration says SQL (see [ConnectionProperties.defaultLanguage]).
     */
    private val defaultLanguage: QueryLanguage = QueryLanguage.CYPHER,
) : Connection {

    init {
        require(defaultLanguage != QueryLanguage.PLATFORM_DEFAULT) { "A connection's default language is CYPHER or SQL." }
    }

    private val logger = LoggerFactory.getLogger(JdbcConnection::class.java)
    private var inTransaction = false

    /**
     * Whether this connection is the connection of a transaction Drivine did not begin, which commits or rolls back what
     * runs on it: a Spring transaction's, handed out by Spring's `TransactionAwareDataSourceProxy`, or a distributed (JTA)
     * one's. Set by [JdbcConnectionProvider], where the connection still commits nothing of itself after it asked it to.
     *
     * A Drivine transaction on it joins that transaction, as a Spring `@Transactional` method joins one it is called in
     * (#724): it begins nothing, commits nothing, and leaves the connection committing nothing of itself, so the work the
     * application ran before it and after it stays the application's transaction's, to commit or roll back. Where it
     * rolls back, it marks that transaction to roll back at its end instead (see [markRollbackOnly]): the application's
     * transaction then rolls back, and Spring throws `UnexpectedRollbackException` where it was to commit.
     */
    internal var joined = false

    /**
     * Whether [release] turns the connection back to committing nothing of itself before it closes it: its pool gave it
     * so (`autoCommit = false`), and [JdbcConnectionProvider] turned it to commit each statement as it ran, as Drivine
     * runs a statement outside a transaction (#395).
     */
    internal var restoresAutoCommit = false

    /**
     * Why the graph's tables may not be there yet, as its provider left them unmade on a Spring transaction's connection
     * (#395); null where they were made, or tried for. A Cypher statement that finds them missing fails with this.
     */
    internal var tablesPending: String? = null

    /**
     * On SQLite, the version the connection runs, read the first time a Cypher statement is compiled: one older than 3.53.2
     * refuses compiled Cypher (see [SqliteVersion]). Its provider gives each of its connections the one it keeps, so it is
     * read once for the provider.
     */
    internal var sqliteVersion = SqliteVersion()

    /**
     * Closes the session for good, out of its pool, where its pool can (HikariCP's `evictConnection`); null where it cannot.
     * On Postgres after an index build (see [buildingIndex]); on SQLite where the connection can't be left in no
     * transaction (see [discard]).
     */
    internal var evictor: ((java.sql.Connection) -> Unit)? = null

    /** On Postgres, why an index build on this connection cannot have its session closed after it; null where it can. */
    internal var noEviction: String? = "it is not a Postgres connection"

    /** Called with [noEviction]'s reason where an index build runs with no parallel workers instead: its provider logs it once. */
    internal var evictionRefused: (String) -> Unit = {}

    /** Whether [release] closes the session for good rather than giving it back to its pool: an index build ran on it. */
    private var evicting = false

    /** When the open transaction began, by [System.nanoTime]. */
    private var startedAt = 0L

    /**
     * On SQLite, the failure for which SQLite rolled the open transaction back itself, as it does on a full disk, an I/O
     * error, running out of memory, an interrupt or a trigger's `RAISE(ROLLBACK, …)`; null where it has not. Each later
     * statement of the transaction, and its commit, is refused with it until the transaction is rolled back (see
     * [refuseEnded]): run on, each would be committed by itself, as SQLite then commits each statement, while the caller
     * takes the transaction to be still open.
     */
    private var endedBy: Throwable? = null

    /**
     * On SQLite, whether anything ran on the connection that may have left SQLite in a transaction: a begin, a statement
     * that failed, one that began or ended a transaction itself, or a search's own statements ([onDriver]). Only then
     * does [release] ask SQLite: a connection is handed out in no transaction, and no other statement opens one.
     */
    private var sqliteUnsure = false

    /**
     * Whether this connection keeps its account of a SQLite transaction in step with SQLite's own: on SQLite, where the
     * transaction is Drivine's. One it joined is the application's transaction manager's to begin and end.
     */
    private val sqliteOwn: Boolean get() = type == DatabaseType.SQLITE && !joined

    /** Why [graphName] cannot name the tables a Cypher statement is compiled over on this store; null where it can. */
    private val refusedGraph: String? by lazy(LazyThreadSafetyMode.NONE) { graphRefusal(type, graphName) }

    override fun sessionId(): String = "jdbc-${System.identityHashCode(connection)}"

    override fun parameterCoercers(): List<ParameterCoercer> = listOf(JdbcParameterCoercer)

    /**
     * Whether this session may call the Oracle graph [graph]'s functions of casing ([OracleStoredFunctions.casing]): asked as
     * the object manager compiles a fragment that calls them, which is compiled to write the casing out where it may not
     * (drivine-cypher-spec#919).
     */
    internal fun casingStored(graph: String): Boolean = OracleStoredFunctions.casing(connection, graph)

    override fun <T : Any> query(spec: QuerySpecification<T>): List<T> {
        val ran = run(spec, typed = false)
        @Suppress("UNCHECKED_CAST")
        return resultMapper.mapQueryResults(ran.rows, ran.spec as QuerySpecification<T>)
    }

    /**
     * [spec]'s columns and rows: a Cypher statement's as the compiler names them, compiled typed and read by [JdbcTypedValues];
     * a SQL statement's as the driver names them, a value each as [query] reads it.
     */
    override fun queryResult(spec: QuerySpecification<*>): QueryResult {
        val ran = run(spec, typed = true)
        val compiled = ran.cypher ?: return QueryResult(ran.columns, ran.rows.map { it.values })
        return JdbcTypedValues.result(compiled.columns, ran.rows.map { it.values.single() })
    }

    /**
     * The SQL the Cypher statement [spec] compiles to, as [query] would run it, with nothing run: on Oracle the graph's
     * labelled indexes are read first where they aren't kept (see OracleIndexedProperties). SQL as it is is refused.
     */
    override fun explain(spec: QuerySpecification<*>): String {
        val given = spec.finalizedCopy(defaultLanguage)
        return cypherCompiled(given, typed = false)?.sql
            ?: throw DrivineException("explain gives the SQL a Cypher statement compiles to, and this is SQL already.", spec = spec)
    }

    /**
     * The database's plan of the SQL the Cypher statement [spec] compiles to, its parameters bound as [query] binds them
     * (on Oracle, the compiler's own long literals written in, as `EXPLAIN PLAN` refuses them bound: see
     * [org.drivine.backend.oracle.OracleSql.literalsWritten]), with nothing run: Postgres's `EXPLAIN`, SQLite's
     * `EXPLAIN QUERY PLAN`, each row's detail indented by its depth, and Oracle's `EXPLAIN PLAN`, as `DBMS_XPLAN.DISPLAY`
     * gives it. A plan the database refuses, as Oracle and Postgres refuse to plan what a write compiles to, is none, with
     * the database's message; a connection lost fails. SQL as it is is refused, as [explain] refuses it.
     */
    override fun plan(spec: QuerySpecification<*>): org.drivine.query.QueryPlan {
        val given = spec.finalizedCopy(defaultLanguage)
        val cypher = cypherCompiled(given, typed = false)
            ?: throw DrivineException("plan gives the plan of the SQL a Cypher statement compiles to, and this is SQL already.", spec = spec)
        val finalizedSpec = given.withSql(cypher.sql, cypher.parameters)
        val compiled = SpecCompiler(finalizedSpec).compile()
        val parameters = applyParameterCoercers(finalizedSpec, compiled.parameters)
        val sql = if (type == DatabaseType.ORACLE) {
            org.drivine.backend.oracle.OracleSql.literalsWritten(compiled.statement, parameters)
        } else {
            compiled.statement
        }
        val positional = SqlParameters.positional(sql)
        val statementId = "drivine-${System.nanoTime()}"
        val explained = when (type) {
            DatabaseType.POSTGRES -> "EXPLAIN ${positional.statement}"
            DatabaseType.SQLITE -> "EXPLAIN QUERY PLAN ${positional.statement}"
            DatabaseType.ORACLE -> "EXPLAIN PLAN SET STATEMENT_ID = '$statementId' FOR ${positional.statement}"
            else -> throw DrivineException("$type isn't a SQL store this connection plans for.", spec = spec)
        }
        // On Postgres a statement that fails ends the transaction it's in: a plan refused inside one is rolled back to here.
        val savepoint = if (type == DatabaseType.POSTGRES && !connection.autoCommit) connection.setSavepoint() else null
        return try {
            connection.prepareStatement(explained).use { statement ->
                if (type == DatabaseType.ORACLE) statement.isPoolable = false
                positional.names.forEachIndexed { index, name -> bind(statement, index + 1, parameters[name]) }
                if (type == DatabaseType.ORACLE) {
                    statement.execute()
                    oraclePlan(statementId)
                } else {
                    statement.executeQuery().use { rows ->
                        val read = mutableListOf<List<String?>>()
                        while (rows.next()) read += (1..rows.metaData.columnCount).map { rows.getString(it) }
                        org.drivine.query.QueryPlan(if (type == DatabaseType.SQLITE) sqlitePlan(read) else read.map { it.first().orEmpty() })
                    }
                }
            }
        } catch (e: java.sql.SQLException) {
            // A connection lost isn't a plan refused: it fails as a statement's would.
            if (e.sqlState.orEmpty().startsWith("08") || e is java.sql.SQLRecoverableException) throw e
            savepoint?.let(connection::rollback)
            org.drivine.query.QueryPlan.none("the database doesn't plan what it compiles to: ${e.message?.lineSequence()?.firstOrNull { it.isNotBlank() }?.trim() ?: e.javaClass.simpleName}")
        } finally {
            savepoint?.let { runCatching { connection.releaseSavepoint(it) } }
        }
    }

    /** Oracle's plan of [statementId], as `DBMS_XPLAN.DISPLAY` gives it; its rows of `PLAN_TABLE` are deleted after. */
    private fun oraclePlan(statementId: String): org.drivine.query.QueryPlan = try {
        connection.prepareStatement("SELECT plan_table_output FROM TABLE(DBMS_XPLAN.DISPLAY(NULL, ?, 'TYPICAL'))").use { statement ->
            statement.setString(1, statementId)
            statement.executeQuery().use { rows ->
                val lines = mutableListOf<String>()
                while (rows.next()) lines += rows.getString(1).orEmpty()
                org.drivine.query.QueryPlan(lines)
            }
        }
    } finally {
        // A plan read is still the plan: rows left behind, in the session's own PLAN_TABLE, cost nothing more.
        try {
            connection.prepareStatement("DELETE FROM plan_table WHERE statement_id = ?").use { it.setString(1, statementId); it.executeUpdate() }
        } catch (e: java.sql.SQLException) {
            logger.debug("Couldn't delete the rows of plan {} from PLAN_TABLE: {}", statementId, e.message)
        }
    }

    /** SQLite's `EXPLAIN QUERY PLAN` rows, `id`, `parent`, `notused`, `detail`: each detail indented two spaces for each parent above it. */
    private fun sqlitePlan(rows: List<List<String?>>): List<String> {
        val parents = rows.associate { it[0] to it[1] }
        fun depth(id: String?): Int = generateSequence(id) { parents[it] }.drop(1).takeWhile { it in parents }.count()
        return rows.map { "  ".repeat(depth(it[0])) + it[3].orEmpty() }
    }

    /** A statement [run] ran: the spec it ran as SQL, the Cypher it was compiled from, if any, its columns as the driver names them, and its rows. */
    private class Ran(val spec: QuerySpecification<*>, val cypher: CompiledCypher?, val columns: List<String>, val rows: List<JdbcRow>)

    /** Runs [spec], a Cypher statement compiled to the store's SQL, [typed] for [queryResult], or SQL as it is. */
    private fun run(spec: QuerySpecification<*>, typed: Boolean): Ran {
        refuseEnded(spec)
        val given = spec.finalizedCopy(defaultLanguage)
        val compiledFromCypher = given.statement!!.language == QueryLanguage.CYPHER
        val cypher = cypherCompiled(given, typed)
        var finalizedSpec = cypher?.let { given.withSql(it.sql, it.parameters) } ?: given
        if (finalizedSpec.statement!!.language != QueryLanguage.SQL) {
            throw DrivineException("This database speaks SQL, and was given a ${finalizedSpec.statement!!.language} statement.", spec = spec)
        }
        // The object manager's SQL notes the graph's stored functions its fragments call, as it can't be compiled again without
        // them where the session may not call one: it is refused, saying why, before it runs (#973).
        if (!compiledFromCypher && type == DatabaseType.ORACLE) {
            OracleStoredFunctions.refusal(connection, graphName, finalizedSpec.statement!!.text)?.let { throw DrivineException(it, spec = spec) }
            // Its fill of the lowercased copies and its write block lower each copy by the graph's <graph>_lower, and are
            // written a second time with the lowering written out: run so where the session may not call it
            // (drivine-cypher-spec#919).
            (finalizedSpec.statement as? CasingStatement)?.takeUnless { OracleStoredFunctions.casing(connection, graphName) }?.let {
                finalizedSpec = finalizedSpec.withSql(it.casingInline.value, finalizedSpec.parameters)
            }
        }
        val compiled = SpecCompiler(finalizedSpec).compile()
        val parameters = applyParameterCoercers(finalizedSpec, compiled.parameters)
        val positional = SqlParameters.positional(compiled.statement)
        val startTime = Instant.now()
        val statementLogger = StatementLogger(sessionId())

        try {
            // A statement that may write a moment in a time zone by name raises SQLite's write floor first, in its transaction
            // (drivine-cypher-spec#255): a compiled one says so, and a save by the zone a value its plan binds holds. Never a read
            // by such a value, a load by a zoned id among them: raising it writes, which a connection that can't write refuses.
            if (type == DatabaseType.SQLITE && (cypher?.raisesFloor != null || (!compiledFromCypher && SqliteWriteFloor.holdsZone(listOf(parameters[WritePlan.PLAN]))))) {
                SqliteWriteFloor.raise(connection, graphName)
            }
            var columns = emptyList<String>()
            val rows = connection.prepareStatement(positional.statement).use { statement ->
                // Oracle keeps a cursor's memory while the driver keeps its statement, and a compiled Cypher statement holds
                // megabytes of it: about 4 MB, and over 20 MB where it reads a text past 32 KB. Kept in the driver's cache, up
                // to 64 statements a session, a few dozen ran the instance out of PGA (ORA-04036, liberation-data/drivine4j#313).
                // Closed, its memory goes back. Drivine's own statements, a few the same each time, are still kept.
                if (compiledFromCypher && type == DatabaseType.ORACLE) statement.isPoolable = false
                positional.names.forEachIndexed { index, name ->
                    if (!parameters.containsKey(name)) throw DrivineException("The statement has a parameter \$$name, and no value is bound to it.", spec = spec)
                    bind(statement, index + 1, parameters[name])
                }
                // A query answers with a result set; a block that returns one is asked for it.
                if (statement.execute() || statement.moreResults) {
                    statement.resultSet.use { results ->
                        // Named before the rows are read, so a result with no rows has them too.
                        columns = (1..results.metaData.columnCount).map { results.metaData.getColumnLabel(it) }
                        // A statement compiled typed is read raw, its values' tags kept, for JdbcTypedValues to read typed.
                        val raw = typed && cypher != null
                        if (type == DatabaseType.SQLITE) {
                            val json = positional.statement.trimStart().startsWith(SqliteSql.JSON_ROWS)
                            JdbcResultMapper.sqliteRows(results, json, cypher?.nonFinite == true, raw)
                        } else {
                            JdbcResultMapper.rows(results, cypher?.nonFinite == true, raw)
                        }
                    }
                } else {
                    emptyList()
                }
            }
            statementLogger.log(spec, startTime)
            if (sqliteOwn && transactionControl(positional.statement)) {
                sqliteUnsure = true
                syncedAfterOwnControl()
            }
            return Ran(finalizedSpec, cypher, columns, rows)
        } catch (e: Exception) {
            statementLogger.log(spec, startTime, e)
            // A failure as the rows are read, as SQLite steps the statement for each, is caught here too.
            syncedAfterFailure(e)
            // First, so a function the store says it needs ensuring for is asked of again by the next statement too.
            if (compiledFromCypher) failFunctionGone(e)
            tablesPending?.takeIf { compiledFromCypher && missingTable(e) }?.let { throw DrivineException("$it ${e.message}", e, spec) }
            if (compiledFromCypher || given.ownStatement) missingStoreFunction(e)?.let { throw DrivineException(it, e, spec) }
            // A compiled statement's failure as Neo4j raises it, by the code the fail channel carries (drivine-cypher-spec#1019).
            if (compiledFromCypher) FailChannel.raised(e, type, spec)?.let { throw it }
            throw e
        }
    }

    /** Whether [e] is the store's error for a table that is not there. */
    private fun missingTable(e: Exception): Boolean =
        e is java.sql.SQLException && when (type) {
            DatabaseType.POSTGRES -> e.sqlState == "42P01"
            // A compiled write is a PL/SQL block, which reports the table among its own errors.
            DatabaseType.ORACLE -> e.errorCode == 942 || e.message.orEmpty().contains("ORA-00942")
            DatabaseType.SQLITE -> e.message.orEmpty().contains("no such table")
            else -> false
        }

    /**
     * Why a compiled statement, or the object manager's own ([QuerySpecification.ownStatement]: a query DSL order by
     * `div()` calls the text's float), failed where it called one of the graph's functions a store made in an earlier
     * layout lacks, by a user who may not ensure the graph ([NeedsEnsuring.missing]): `<graph>_list_text`, on Postgres
     * `<graph>_to_float`, or one that came with drivine:23, `<graph>_key_text` and the casing's. Postgres says so as an undefined function (`42883`), and Oracle as `ORA-00904`, which a
     * session's probe ([OracleStoredFunctions]) leaves only where the function went after the probe found it. Null for
     * any other failure.
     */
    private fun missingStoreFunction(e: Exception): String? {
        if (e !is java.sql.SQLException) return null
        val noSuchFunction = when (type) {
            DatabaseType.POSTGRES -> e.sqlState == "42883"
            // ORA-06575, a function in an invalid state, as TypeScript and Python read it; either within an ORA-06550's text too.
            DatabaseType.ORACLE -> e.errorCode == 904 || e.errorCode == 6575 || ORA_NO_FUNCTION.containsMatchIn(e.message.orEmpty())
            else -> false
        }
        if (!noSuchFunction) return null
        return NeedsEnsuring.named(graphName, e.message.orEmpty())?.let { NeedsEnsuring.missing(graphName, it) }
    }

    /**
     * Where [e] is Postgres's error for a function there is none of (`42883`), or none the session may execute (`42501`,
     * its `EXECUTE` revoked), naming the graph's `<graph>_fail` or `<graph>_list_text`, which a session found it should
     * call and which was dropped or revoked since: the next statement asks again, and is compiled without it, to cast a
     * refusal's message to a number, or write a list's text out, as before (see [PostgresStoredFunctions]). Postgres checks
     * `EXECUTE` as a statement starts, so without this a revoke would fail every statement that calls it, over rows that
     * never reach the refusal too, until the JVM restarts.
     */
    private fun failFunctionGone(e: Exception) {
        if (type != DatabaseType.POSTGRES || e !is java.sql.SQLException) return
        val gone = listOf(FailFunction.name(graphName), PostgresDdl.listTextName(graphName)).any { name ->
            when (e.sqlState) {
                "42883" -> e.message.orEmpty().contains("$name(", ignoreCase = true)
                // Postgres names it without its arguments: "permission denied for function <graph>_fail".
                "42501" -> Regex("""function ${Regex.escape(name)}\b""", RegexOption.IGNORE_CASE).containsMatchIn(e.message.orEmpty())
                else -> false
            }
        }
        if (gone) PostgresStoredFunctions.dropped(graphName)
    }

    /**
     * A Cypher statement compiled to the store's SQL over the graph's tables, so a statement written for a
     * graph engine runs here and gives the same rows; null for anything else, which runs as it is.
     */
    private fun cypherCompiled(spec: QuerySpecification<*>, typed: Boolean): CompiledCypher? {
        if (spec.statement!!.language != QueryLanguage.CYPHER) return null
        // A graph name that cannot name tables is refused here, when Cypher is first run, and not as the connection is had:
        // plain SQL works whatever the name, as it did before the provider made the graph's tables (#364).
        refusedGraph?.let { throw DrivineException(it, spec = spec) }
        // So is an Oracle older than 23.9, which has no UUID() for randomUUID().
        cypherRefusal?.let { throw DrivineException(it, spec = spec) }
        return when (type) {
            DatabaseType.POSTGRES -> CypherCompile.postgres(
                graphName, spec.statement!!.text, spec.parameters, typed,
                failStored = { PostgresStoredFunctions.fail(connection, graphName) },
                listTextStored = { PostgresStoredFunctions.listText(connection, graphName) },
            )
            DatabaseType.ORACLE -> CypherCompile.oracle(
                graphName, spec.statement!!.text, spec.parameters,
                nullsEqualStored = { OracleStoredFunctions.nullsEqual(connection, graphName) },
                eraStored = { OracleStoredFunctions.era(connection, graphName) },
                temporalArithmeticStored = { OracleStoredFunctions.temporalArithmetic(connection, graphName) },
                failStored = { OracleStoredFunctions.fail(connection, graphName) },
                casingStored = { OracleStoredFunctions.casing(connection, graphName) },
                typed = typed,
                indexedProperties = OracleIndexedProperties.leading(connection, graphName) { sql -> query(QuerySpecification.withStatement(sqlStatement(sql))) },
            )
            DatabaseType.SQLITE -> {
                // So is a SQLite older than 3.53.2, which the application's sqlite-jdbc may be: plain SQL runs on it.
                sqliteVersion.refusal(connection)?.let { throw DrivineException(it, spec = spec) }
                val text = spec.statement!!.text
                // The graph's vector indexes, and their side tables, only for a statement that may search one by name.
                val vectors = if (SqliteVectorIndexes.searched(text)) SqliteVectorIndexes.of(connection, graphName) else null
                CypherCompile.sqlite(graphName, text, spec.parameters, typed, vectors?.indexes.orEmpty(), vectors?.tables.orEmpty())
            }
            else -> throw DrivineException("A Cypher statement does not run on $type yet.", spec = spec)
        }
    }

    /** Binds [value] to the marker at [index], counted from one. */
    private fun bind(statement: PreparedStatement, index: Int, value: Any?) = when (value) {
        // Oracle's driver binds a double as a NUMBER, which holds no NaN or infinity, and refuses one: a BINARY_DOUBLE holds
        // them (#906). A finite double is still a NUMBER, as the stores' writes take it.
        is Double, is Float -> if (type == DatabaseType.ORACLE && !(value as Number).toDouble().isFinite()) {
            statement.setObject(index, value.toDouble(), ORACLE_BINARY_DOUBLE)
        } else {
            statement.setObject(index, value)
        }
        // SQLite keeps a moment, a date or a time as its ISO text, and has no decimal.
        is Temporal, is java.util.Date -> if (type == DatabaseType.SQLITE) statement.setString(index, iso(value)) else statement.setObject(index, value)
        is BigDecimal -> if (type == DatabaseType.SQLITE) bindNumber(statement, index, value) else statement.setObject(index, value)
        // A null of no declared type: Oracle converts a character null to the type the statement wants, and
        // Postgres, its strings sent untyped, takes it for whatever type the statement wants there.
        null -> statement.setNull(index, Types.VARCHAR)
        // Oracle measures a bound string in bytes, so a long one goes as a CLOB when its bytes, not its characters, are too many.
        is String -> if (type == DatabaseType.ORACLE && value.length * 3 > MAX_STRING && value.toByteArray(Charsets.UTF_8).size > MAX_STRING) {
            statement.setClob(index, StringReader(value))
        } else {
            statement.setString(index, value)
        }
        is Char -> statement.setString(index, value.toString())
        else -> statement.setObject(index, value)
    }

    /** [value], a moment, a date or a time, as the ISO text SQLite's date functions read. */
    private fun iso(value: Any): String = when (value) {
        is java.sql.Date -> value.toLocalDate().toString()
        is java.util.Date -> value.toInstant().toString()
        else -> TemporalCoercer.coerce(mapOf("v" to value))["v"].toString()
    }

    /** [value] as SQLite's integer where it is whole and fits, and as its real number otherwise. */
    private fun bindNumber(statement: PreparedStatement, index: Int, value: BigDecimal) {
        val whole = runCatching { value.longValueExact() }.getOrNull()
        if (whole != null) statement.setLong(index, whole) else statement.setDouble(index, value.toDouble())
    }

    override fun startTransaction() {
        refuseEnded(null)
        if (inTransaction) throw DrivineException("A transaction is already open on this connection.")
        if (!joined) {
            sqliteUnsure = true
            try {
                connection.autoCommit = false
            } catch (e: Exception) {
                if (type == DatabaseType.SQLITE) sqliteBeginFailed(e)
                throw e
            }
        }
        inTransaction = true
        startedAt = System.nanoTime()
    }

    /**
     * Sets the driver right after a `BEGIN IMMEDIATE` that failed, as one turned away by another writer's lock does
     * (`SQLITE_BUSY` once the busy timeout has passed). xerial's `setAutoCommit(false)` sets its own flag before it runs
     * the `BEGIN`, so the flag says a transaction is open where SQLite has none: a later `startTransaction` would run no
     * `BEGIN` at all, each of its statements would be committed by itself, and its rollback would undo nothing. Asking
     * SQLite ([sqliteInTransaction]) turns the driver back to committing each statement where it is in none. Where it
     * is in one, which a statement run on the connection began, the driver's flag says so already, and that transaction is
     * left to its statements' own `COMMIT` or to [release]'s rollback.
     */
    private fun sqliteBeginFailed(e: Exception) {
        runCatching { sqliteInTransaction() }.exceptionOrNull()?.let(e::addSuppressed)
    }

    override fun commitTransaction() {
        if (!inTransaction) throw DrivineException("There is no transaction to commit.")
        // A joined transaction is committed by the transaction it joined, with the application's own work.
        if (!joined) {
            if (type == DatabaseType.SQLITE) commitSqlite() else connection.commit()
        }
        endTransaction()
    }

    override fun rollbackTransaction() {
        if (!inTransaction) throw DrivineException("There is no transaction to rollback.")
        if (sqliteOwn) return rollbackSqlite()
        rollback()
        endTransaction()
    }

    /** Rolls the open transaction back; one this joined is marked to roll back at its end instead (see [joined]). */
    private fun rollback() {
        if (joined) return markRollbackOnly()
        connection.rollback()
    }

    /**
     * Marks the transaction this connection joined to roll back at its end: a Spring transaction through its
     * `ConnectionHolder`, and a JTA one through the registry Jakarta EE binds. Both are tried, as Spring's
     * `JtaTransactionManager` binds a `ConnectionHolder` too but reads only the JTA transaction's mark. Where neither can
     * be marked, that is logged: the application's transaction may still commit what Drivine's rolled back.
     */
    private fun markRollbackOnly() {
        val spring = SpringTransactions.markRollbackOnly(connection)
        if (JtaTransactions.markRollbackOnly() || spring) return
        logger.warn(
            "A Drivine transaction rolled back on the connection of a transaction it joined, which could not be marked to roll back: " +
                "neither a Spring transaction nor a JTA TransactionSynchronizationRegistry (${JtaTransactions.REGISTRY}) was found. " +
                "What it ran is left to that transaction to commit or roll back.",
        )
    }

    /**
     * Commits SQLite's open transaction with a `COMMIT` of its own, not the driver's commit or a turn back to committing
     * each statement.
     *
     * The driver's own commit opens the next transaction as it ends one, and so waits for the file's write lock again:
     * with another writer holding it, a commit that was made would be reported as failed. Nor is the transaction
     * committed by turning the driver back to committing each statement: it counts itself back in that mode before its
     * `COMMIT` runs, so a commit SQLite refuses, as it does one breaking a deferred foreign key, would leave the
     * transaction open on a connection the driver, and its pool, take to have none.
     *
     * A commit refused where SQLite rolled the transaction back itself is refused before it runs (see [refuseEnded]). A
     * `COMMIT` that fails with SQLite still in the transaction leaves it open, for the rollback to end; one that fails as
     * SQLite rolls the transaction back, as a full disk or an I/O error at the commit can, is taken as SQLite having
     * ended it, and only a rollback ends it here too.
     */
    private fun commitSqlite() {
        refuseEnded(null)
        try {
            sqliteExecute("COMMIT")
        } catch (e: Exception) {
            syncedAfterFailure(e)
            throw e
        }
    }

    /**
     * Rolls SQLite's open transaction back with a `ROLLBACK` of its own, not the driver's rollback, which opens the next
     * transaction as it ends one and so waits for the file's write lock again.
     *
     * One SQLite rolled back itself is over already: the failure that ended it was given by the statement that failed,
     * and the rollback ends it here too, running nothing. A `ROLLBACK` that fails with SQLite still in the transaction
     * leaves it open, for [release] to roll back or close, and is thrown. One that fails with SQLite in none is thrown
     * too, once the transaction is ended here: something ended it that no statement of this connection's told it of,
     * and what ran after that was committed statement by statement.
     */
    private fun rollbackSqlite() {
        if (endedBy != null) {
            endedBy = null
            return endTransaction()
        }
        try {
            sqliteExecute("ROLLBACK")
        } catch (e: Exception) {
            if (runCatching { sqliteInTransaction() }.getOrDefault(true)) throw e
            endTransaction()
            throw DrivineException(
                "The SQLite transaction had ended before it was rolled back, and no statement of it said so: " +
                    "what ran in it after it ended was committed as it ran. (${e.message})",
                e,
            )
        }
        endTransaction()
    }

    /**
     * Whether SQLite is in a transaction on this connection, as SQLite itself says; where it is in none, the driver is
     * also turned back to committing each statement, as SQLite then does.
     *
     * xerial's sqlite-jdbc can't say: its `getAutoCommit` is a flag of its own, which a transaction SQLite ends itself
     * leaves as it was, and it has no `sqlite3_get_autocommit`. So SQLite is asked with a `BEGIN DEFERRED`, which it
     * refuses inside a transaction and takes outside one, locking nothing; where it fails for any other reason, the
     * transaction is taken to be open, as the safe side: [release] then rolls it back or closes the connection. A `BEGIN`
     * taken is ended at once: where the driver's flag says it commits nothing of itself, by turning it back, which runs
     * its own `commit;` of the transaction the `BEGIN` opened, and nothing else; where it commits each statement, by a
     * `ROLLBACK`. It costs two statements, the like of which the driver itself runs after each statement it commits by
     * itself, and is asked only where a statement failed, or one began or ended a transaction, and as the connection is
     * given back where anything ran that may have left a transaction open (see [sqliteUnsure]).
     */
    private fun sqliteInTransaction(): Boolean {
        try {
            sqliteExecute("BEGIN DEFERRED")
        } catch (e: java.sql.SQLException) {
            return true
        }
        if (connection.autoCommit) sqliteExecute("ROLLBACK") else connection.autoCommit = true
        return false
    }

    /**
     * Brings the connection's account of its SQLite transaction into step with SQLite's after [failure], a statement or
     * a commit that failed: where SQLite is in no transaction now, it rolled the open one back for [failure], which is
     * kept, and the rest of the transaction is refused until it is rolled back (see [refuseEnded]). SQLite is asked
     * rather than [failure]'s code read: `SQLITE_FULL`, `SQLITE_IOERR` and `SQLITE_NOMEM` may or may not end the
     * transaction, SQLite says, and a trigger's `RAISE(ROLLBACK, …)` gives a plain `SQLITE_CONSTRAINT`.
     */
    private fun syncedAfterFailure(failure: Throwable) {
        if (!sqliteOwn) return
        sqliteUnsure = true
        if (!inTransaction || endedBy != null) return
        val open = runCatching { sqliteInTransaction() }.onFailure(failure::addSuppressed).getOrDefault(true)
        if (!open) endedBy = failure
    }

    /**
     * Takes a statement that began or ended a transaction itself, run through [query] (`BEGIN`, `SAVEPOINT`, `COMMIT`,
     * `END`, `ROLLBACK` or `RELEASE`), as SQLite's state: one that ended the open transaction ends it here too, its work committed or rolled
     * back as the statement said, and the driver is turned back to committing each statement (see [sqliteInTransaction]).
     * The connection then commits each statement as it runs, as SQLite does, and its commit or rollback finds no
     * transaction to end. A `BEGIN` or `SAVEPOINT` run outside a transaction is left open for its own statements to end, or for
     * [release] to roll back.
     */
    private fun syncedAfterOwnControl() {
        if (!runCatching { sqliteInTransaction() }.getOrDefault(true) && inTransaction) endTransaction()
    }

    /**
     * Refuses a statement, the commit, or a new begin, of a SQLite transaction SQLite rolled back itself, naming the
     * failure it rolled back for, which is the refusal's root cause: see [endedBy].
     */
    private fun refuseEnded(spec: QuerySpecification<*>?) {
        val ended = endedBy ?: return
        throw DrivineException(
            "The SQLite transaction was rolled back by SQLite when a statement of it failed (${ended.message}), so nothing " +
                "it wrote is kept. Roll it back to end it, and run the unit of work again.",
            ended,
            spec,
        )
    }

    /** Runs [sql] on SQLite as a statement of its own. */
    private fun sqliteExecute(sql: String) {
        connection.createStatement().use { it.execute(sql) }
    }

    /**
     * Leaves the connection as a pool expects it back: committing each statement as it runs. A SQLite transaction
     * that held the write lock past [lockWarning] is logged first, so it is logged though the driver fails to go back.
     *
     * On SQLite the transaction is over already, as SQLite says (see [sqliteCommittingEach]).
     */
    private fun endTransaction() {
        inTransaction = false
        endedBy = null
        warnLockHeld()
        // A joined connection is left committing nothing of itself, as the transaction it joined has it.
        if (joined) return
        if (type == DatabaseType.SQLITE) sqliteCommittingEach() else connection.autoCommit = true
    }

    /** Logs a SQLite transaction that held the file's write lock past [lockWarning], from [startedAt]. */
    private fun warnLockHeld() {
        val held = Duration.ofNanos(System.nanoTime() - startedAt)
        if (type == DatabaseType.SQLITE && held > lockWarning) {
            logger.warn("A SQLite transaction held the file's write lock for ${held.toMillis()} ms: no other writer can write while one is held.")
        }
    }

    /**
     * Turns the driver back to committing each statement, with SQLite in no transaction. Turning it back runs its own
     * `commit;`, so it is given a `BEGIN DEFERRED`, which locks nothing, to commit, and commits nothing of anyone's.
     * Where the driver's flag says so already, as after [sqliteInTransaction], nothing is run.
     */
    private fun sqliteCommittingEach() {
        if (connection.autoCommit) return
        sqliteExecute("BEGIN DEFERRED")
        connection.autoCommit = true
    }

    /**
     * Runs [block], an index build on Postgres, so that its session keeps no shared memory in its pool after it
     * (liberation-data/drivine4j#626). A backend that has run anything in parallel, as a `CREATE INDEX` over a table past
     * `min_parallel_table_scan_size` is, keeps a dynamic shared memory segment for as long as it lives, and a pool keeps
     * it alive: two of them were enough that an HNSW build, which asks for nearly all of `maintenance_work_mem` as one
     * segment, failed in a 64 MB `/dev/shm`.
     *
     * Where this connection's session is the build's own, out of a HikariCP pool, the build runs as it is, in parallel,
     * and [release] closes the session for good, with whatever ended the build, and the segment goes with it. Where it
     * cannot be ([noEviction]): another pool, which has no way to close one of its sessions for good, or a caller's
     * transaction's session, which closing would end partway through, the build runs with no parallel workers
     * (`max_parallel_maintenance_workers` 0), set back after to what it was: to the session's own value where the
     * session had set one, and otherwise reset, so that a value from `postgresql.conf`, the role or the database, or the
     * default, is followed again as it was, rather than kept as the session's own. In a transaction both are set for the
     * transaction alone (`SET LOCAL`), which its end undoes, so that a value it set for itself alone is not kept after it;
     * and the build runs within a savepoint of its own, rolled back to where the build fails, so that the transaction
     * outlives a build Postgres refuses, as it refuses one `CONCURRENTLY` in a transaction, which the schema planner then
     * runs again without it (#845).
     */
    internal fun <T> buildingIndex(block: () -> T): T {
        val refusal = noEviction ?: "it is in a transaction".takeIf { inTransaction } ?: "its pool cannot close a session for good".takeIf { evictor == null }
        if (refusal == null) {
            evicting = true
            return block()
        }
        evictionRefused(refusal)
        val local = !connection.autoCommit
        // The value to set back: the session's own, or, in a transaction, whatever it is; null where it follows one it did not set.
        val previous = connection.createStatement().use { st ->
            st.executeQuery("SELECT setting, source = 'session' FROM pg_settings WHERE name = '$PARALLEL_WORKERS'").use {
                it.next()
                it.getString(1).takeIf { _ -> local || it.getBoolean(2) }
            }
        }
        setParallelWorkers("0", local)
        try {
            return withinSavepoint(block)
        } finally {
            runCatching {
                if (previous != null) setParallelWorkers(previous, local) else connection.createStatement().use { it.execute("RESET $PARALLEL_WORKERS") }
            }
        }
    }

    /**
     * Runs [block], schema DDL on Postgres, within a savepoint of its own where the connection commits nothing of itself, rolled
     * back to and released where it fails: in a transaction, a statement Postgres refuses ends the transaction, as any error
     * does, and the savepoint keeps it going, so a build or drop refused online (`CONCURRENTLY`, `25001`) can be run again
     * plain (#845). Outside one, [block] runs as it is. The savepoint is taken after anything set before it, which its
     * rollback then leaves as it was.
     */
    internal fun <T> withinSavepoint(block: () -> T): T {
        val savepoint = if (!connection.autoCommit) connection.setSavepoint() else null
        try {
            return block().also { savepoint?.let { runCatching { connection.releaseSavepoint(it) } } }
        } catch (e: Exception) {
            savepoint?.let { runCatching { connection.rollback(it); connection.releaseSavepoint(it) }.exceptionOrNull()?.let(e::addSuppressed) }
            throw e
        }
    }

    /**
     * Runs [block] on the driver's own connection, which [query] runs statements on: for SQLite's search through a full-text
     * index, which begins and ends the transaction or savepoint its statements read one snapshot in itself
     * (`org.drivine.backend.sqlite.SqliteIndexedSearch`). It must leave the connection as it found it. Like a statement, it
     * is refused in a SQLite transaction SQLite rolled back itself, and a failure of it is checked for having ended one.
     */
    internal fun <T> onDriver(block: (java.sql.Connection) -> T): T {
        refuseEnded(null)
        sqliteUnsure = true
        try {
            return block(connection)
        } catch (e: Exception) {
            syncedAfterFailure(e)
            throw e
        }
    }

    /**
     * Copies [rows], each a line of CSV with its own line end, into the table the Postgres statement [copy] (`COPY … FROM
     * STDIN`) names, through the driver's own copy, in this connection's transaction: a bulk import's staging tables
     * (`org.drivine.bulk.BulkImport`). The lines are read as the copy asks for them, so none is held. Gives the rows copied.
     */
    internal fun copyIn(copy: String, rows: Sequence<String>): Long =
        connection.unwrap(org.postgresql.PGConnection::class.java).copyAPI.copyIn(copy, LinesReader(rows.iterator()))

    /**
     * The text of [lines], one after another, read as a [java.io.Reader] asks for it. A read never ends between the two
     * halves of a surrogate pair where it can end before them: the driver's copy encodes each read on its own, and would
     * write each half of a split pair as `?`.
     */
    internal class LinesReader(private val lines: Iterator<String>) : java.io.Reader() {
        private var line = ""
        private var at = 0

        override fun read(buffer: CharArray, offset: Int, length: Int): Int {
            while (at == line.length) {
                if (!lines.hasNext()) return -1
                line = lines.next()
                at = 0
            }
            var n = minOf(length, line.length - at)
            if (n > 1 && n < line.length - at && Character.isHighSurrogate(line[at + n - 1])) n--
            line.toCharArray(buffer, offset, at, at + n)
            at += n
            return n
        }

        override fun close() {}
    }

    private fun setParallelWorkers(value: String, local: Boolean) {
        connection.prepareStatement("SELECT set_config('$PARALLEL_WORKERS', ?, $local)").use { st ->
            st.setString(1, value)
            st.executeQuery().close()
        }
    }

    /**
     * Returns the connection to its pool. A transaction left open is rolled back: nothing is committed by closing. A
     * connection the pool gave committing nothing of itself is given back so ([restoresAutoCommit]); where it cannot be,
     * that is logged, and it is closed all the same. One an index build ran on is closed for good instead, out of its pool
     * (see [buildingIndex]), whether the build failed or not.
     *
     * On SQLite, whether a transaction is open is SQLite's to say, not the connection's account of it nor the driver's
     * flag (see [releaseSqlite]).
     */
    override fun release(err: Throwable?) {
        err?.let { logger.warn("Closing connection with error: $it") }
        if (sqliteOwn) {
            if (!releaseSqlite()) return discard()
        } else if (inTransaction) {
            runCatching { rollback() }
            runCatching { endTransaction() }
        }
        if (evicting) {
            evictor?.let { evict ->
                runCatching { evict(connection) }.onFailure { logger.warn("Could not close the session an index build ran on out of its pool: $it") }
            }
            runCatching { connection.close() }
            return
        }
        if (restoresAutoCommit) {
            runCatching { connection.autoCommit = false }.onFailure {
                logger.warn("Could not give the connection back to its pool committing nothing of itself, as the pool gave it: $it")
            }
        }
        connection.close()
    }

    /**
     * Ends whatever transaction SQLite has open on the connection, as SQLite says (see [sqliteInTransaction]), where
     * anything ran that may have left one ([sqliteUnsure]): Drivine's,
     * one a statement run on it began with its own `BEGIN`, or one whose commit or rollback failed. It is rolled back,
     * never committed, and the driver turned back to committing each statement. Whether the connection is fit to go back
     * to its pool: false where SQLite may still be in a transaction, or the driver could not be turned back, as where the
     * rollback failed. Pooled then, it would hand the next user the transaction, and the driver's turn back to committing
     * each statement, its own or its pool's, would commit it.
     */
    private fun releaseSqlite(): Boolean {
        val wasOpen = inTransaction
        endedBy = null
        val healthy = !(wasOpen || sqliteUnsure) || runCatching {
            sqliteUnsure = false
            if (sqliteInTransaction()) {
                sqliteExecute("ROLLBACK")
                sqliteCommittingEach()
            }
        }.onFailure { logger.warn("Could not roll back the SQLite transaction open on a connection given back, which is closed instead: $it") }
            .isSuccess
        if (wasOpen) {
            inTransaction = false
            warnLockHeld()
        }
        return healthy
    }

    /**
     * Closes the connection for good, out of its pool: one [releaseSqlite] could not leave in no transaction. The driver's
     * own connection is closed first, which SQLite takes as rolling back what it held open, so nothing a pool runs as it
     * takes the connection back (a rollback, or a turn back to committing each statement, which commits) reaches it; then
     * it is taken out of its pool where [evictor] can, and the connection handed out is closed.
     */
    private fun discard() {
        runCatching { connection.unwrap(java.sql.Connection::class.java).close() }
            .onFailure { logger.warn("Could not close a SQLite connection left in a transaction: $it") }
        evictor?.let { evict -> runCatching { evict(connection) } }
        runCatching { connection.close() }
    }

    private companion object {
        /**
         * Whether [sql], past the whitespace and comments it opens with, is a statement that may end a SQLite transaction,
         * or begin one, itself: after it, SQLite is asked whether it is in one (see [syncedAfterOwnControl]). A `SAVEPOINT`
         * outside a transaction begins one, as `BEGIN` does. `ROLLBACK TO` a savepoint keeps the transaction, and is asked
         * of all the same. Read by a loop, not a pattern, which would recurse once for each comment or run of whitespace.
         */
        fun transactionControl(sql: String): Boolean {
            var at = 0
            while (at < sql.length) {
                at = when {
                    sql[at].isWhitespace() -> at + 1
                    sql.startsWith("--", at) -> sql.indexOf('\n', at).let { if (it < 0) sql.length else it + 1 }
                    sql.startsWith("/*", at) -> sql.indexOf("*/", at + 2).let { if (it < 0) return false else it + 2 }
                    else -> return TRANSACTION_CONTROL.matchesAt(sql, at)
                }
            }
            return false
        }

        /** The words that open a statement [transactionControl] finds. */
        val TRANSACTION_CONTROL = Regex("""(BEGIN|COMMIT|END|ROLLBACK|RELEASE|SAVEPOINT)\b""", RegexOption.IGNORE_CASE)

        /** Oracle's errors of a function there is none of, or none valid: ORA-00904, and ORA-06575 (as TypeScript and Python read them). */
        val ORA_NO_FUNCTION = Regex("ORA-(00904|06575)")

        /** Past this a string is bound as a CLOB: the longest a PL/SQL `VARCHAR2` holds. */
        const val MAX_STRING = 32_767

        /** Oracle's type code for a BINARY_DOUBLE, `oracle.jdbc.OracleTypes.BINARY_DOUBLE`: the driver isn't Drivine's to compile against. */
        const val ORACLE_BINARY_DOUBLE = 101

        /** The setting [buildingIndex] turns to 0 where a build's session cannot be closed after it. */
        const val PARALLEL_WORKERS = "max_parallel_maintenance_workers"
    }
}

/** Why [graphName] cannot name a graph's tables on [type]; null where it can, or where the store keeps no graph in tables. */
internal fun graphRefusal(type: DatabaseType, graphName: String): String? = when (type) {
    DatabaseType.ORACLE -> OracleGraph.refusal(graphName)
    DatabaseType.POSTGRES -> PostgresGraph.refusal(graphName)
    DatabaseType.SQLITE -> SqliteGraph.refusal(graphName)
    else -> null
}
