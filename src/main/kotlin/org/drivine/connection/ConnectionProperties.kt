package org.drivine.connection

import org.drivine.query.QueryLanguage
import org.drivine.query.grammar.CypherDialect

/**
 * What a provider of one database is built from (see [ConnectionProviderBuilder]). Its [toString] prints the password as
 * `***`, so a properties object an application logs, or a [DataSourceMap] of them, doesn't show it.
 */
data class ConnectionProperties(
    val type: DatabaseType,
    /** Empty for engines with no wire — see [DatabaseType.buildableFromProperties]. */
    val host: String = "",
    val port: Int? = null,
    val userName: String? = null,
    val password: String? = null,
    val idleTimeout: Int? = null,
    val connectionTimeout: Int? = null,
    val poolMax: Int? = null,
    val databaseName: String? = null,
    val defaultGraphPath: String? = null,
    val protocol: String? = null,
    val cypherDialect: CypherDialect? = null,
    val falkorDbTransactionMode: FalkorDbTransactionMode? = null,
    val region: String? = null,
    val neptuneAuth: NeptuneAuthMode? = null,
    /**
     * The language of a statement that names none, `withStatement("…")`: Cypher where this is null, on every store. On a
     * store that speaks SQL, Oracle, Postgres or SQLite, Cypher is compiled to the store's SQL; [QueryLanguage.SQL] runs
     * such a statement as SQL instead. A store that speaks only Cypher ([DatabaseType.speaksCypher]) refuses SQL here as
     * its provider is built. A statement marked `sqlStatement(...)` or `cypherStatement(...)` runs as it says either way.
     */
    val defaultLanguage: QueryLanguage? = null,
    /**
     * On Postgres, whether each connection is opened with JIT turned off, `jit_above_cost` at -1, as a startup option
     * (drivine-cypher-spec#697, drivine-cypher-spec#841): true where this is null. Postgres JIT-compiles the compiler's statements over tens
     * of thousands of rows for no gain, a join four times slower. False opens them with no option of Drivine's: for a
     * database whose role or database setting of `jit_above_cost` is to hold, as a startup option is taken over one. Behind
     * a pooler that refuses startup options, as PgBouncer does by default, Drivine connects without it either way.
     */
    val setsJitThreshold: Boolean? = null,
) {
    override fun toString(): String =
        "ConnectionProperties(type=$type, host=$host, port=$port, userName=$userName, password=${password?.let { "***" }}, " +
            "idleTimeout=$idleTimeout, connectionTimeout=$connectionTimeout, poolMax=$poolMax, databaseName=$databaseName, " +
            "defaultGraphPath=$defaultGraphPath, protocol=$protocol, cypherDialect=$cypherDialect, " +
            "falkorDbTransactionMode=$falkorDbTransactionMode, region=$region, neptuneAuth=$neptuneAuth, defaultLanguage=$defaultLanguage, " +
            "setsJitThreshold=$setsJitThreshold)"
}
