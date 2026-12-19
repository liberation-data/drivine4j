package org.drivine.connection

import org.drivine.DrivineInternalApi
import org.drivine.cypher.store.ddl.PostgresSession
import org.postgresql.ds.PGSimpleDataSource
import org.slf4j.LoggerFactory
import java.io.PrintWriter
import java.sql.Connection
import java.sql.SQLException
import java.sql.SQLFeatureNotSupportedException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.logging.Logger
import javax.sql.DataSource

/**
 * The Postgres connections of a pool Drivine makes ([JdbcConnectionProvider.pooled]), each opened with the startup options
 * the compiler's statements want ([PostgresSession.OPTIONS]): JIT turned off, `jit_above_cost` at -1, as Postgres would
 * JIT-compile them for no gain (drivine-cypher-spec#697, drivine-cypher-spec#841). A startup option holds for the connection's whole life, a `RESET ALL`
 * or `DISCARD ALL` included, and is in place before the driver prepares anything, which a `SET` after connecting isn't:
 * Postgres decides JIT as it plans, and a prepared statement keeps its plan.
 *
 * The options of the application's own, in its URL's `options`, are put after Drivine's, so a `-c jit_above_cost=…` of its
 * own wins: Postgres takes the last of a setting's options.
 *
 * PgBouncer refuses a connection whose startup carries `options` unless its `ignore_startup_parameters` names it
 * ("unsupported startup parameter: options", SQLSTATE `08P01`). The first refusal is logged, once, and from then on each
 * connection is opened without Drivine's options and with no `SET` in their place: behind a pooler in transaction mode a
 * session's `SET` would reach another client's statements. There the threshold is the database's to hold, `ALTER ROLE … SET
 * jit_above_cost = -1`. Naming `options` in `ignore_startup_parameters` is no fix: PgBouncer then takes the connection and
 * drops the option, so JIT stays on and nothing is logged. The application's own options are sent either way, as it gave
 * them.
 */
@OptIn(DrivineInternalApi::class)
internal class PostgresStartupDataSource private constructor(
    private val withOptions: DataSource,
    private val without: DataSource,
    private val poolName: String,
) : DataSource {

    /** Set by the first refusal of Drivine's options: each connection after is opened without them. */
    private val refused = AtomicBoolean(false)

    override fun getConnection(): Connection = connect { it.connection }

    override fun getConnection(username: String?, password: String?): Connection = connect { it.getConnection(username, password) }

    private fun connect(open: (DataSource) -> Connection): Connection {
        if (refused.get()) return open(without)
        return try {
            open(withOptions)
        } catch (e: SQLException) {
            if (!refusesOptions(e)) throw e
            if (refused.compareAndSet(false, true)) {
                logger.warn(
                    "Postgres pool '{}': the server, or a pooler before it, refuses startup options ({}). Connecting without " +
                        "Drivine's, '{}'. Set the threshold on the database instead: ALTER ROLE <user> SET " +
                        "jit_above_cost = {}.",
                    poolName, e.message, PostgresSession.OPTIONS, PostgresSession.JIT_ABOVE_COST,
                )
            }
            open(without)
        }
    }

    /** For a test: the startup options each of the two data sources opens a connection with, as [of] made them. */
    internal fun optionsSent(): List<String?> = listOf(withOptions, without).map { (it as? PGSimpleDataSource)?.options }

    /** For a test: the `stringtype` each of the two data sources sends strings with, as [of]'s `configure` set it. */
    internal fun stringTypes(): List<String?> = listOf(withOptions, without).map { (it as? PGSimpleDataSource)?.stringType }

    override fun getLogWriter(): PrintWriter? = without.logWriter
    override fun setLogWriter(out: PrintWriter?) { withOptions.logWriter = out; without.logWriter = out }
    override fun setLoginTimeout(seconds: Int) { withOptions.loginTimeout = seconds; without.loginTimeout = seconds }
    override fun getLoginTimeout(): Int = without.loginTimeout
    override fun getParentLogger(): Logger = throw SQLFeatureNotSupportedException()
    override fun <T : Any?> unwrap(iface: Class<T>): T =
        if (iface.isInstance(this)) iface.cast(this) else throw SQLException("Not a wrapper of ${iface.name}")
    override fun isWrapperFor(iface: Class<*>): Boolean = iface.isInstance(this)

    companion object {
        private val logger = LoggerFactory.getLogger(PostgresStartupDataSource::class.java)

        /** PgBouncer's refusal of a startup parameter it doesn't know: a protocol violation that names `options`. */
        internal fun refusesOptions(e: SQLException): Boolean =
            generateSequence<Throwable>(e) { it.cause }.take(5).any { cause ->
                (cause as? SQLException)?.sqlState == "08P01" && cause.message?.contains("options") == true
            }

        /**
         * The data source of [jdbcUrl], each of its connections opened with Drivine's options before the URL's own, or,
         * where they are refused, the URL's alone. [configure] sets each of the two data sources alike (the driver's own
         * properties: `stringtype`).
         */
        fun of(jdbcUrl: String, poolName: String, configure: (PGSimpleDataSource) -> Unit): PostgresStartupDataSource {
            fun source() = PGSimpleDataSource().apply { setUrl(jdbcUrl); configure(this) }
            val without = source()
            val withOptions = source().apply { options = listOfNotNull(PostgresSession.OPTIONS, options?.takeIf { it.isNotBlank() }).joinToString(" ") }
            return PostgresStartupDataSource(withOptions, without, poolName)
        }

        /** For a test: the data source over [withOptions] and [without], as [of] makes it over two of the driver's. */
        internal fun over(withOptions: DataSource, without: DataSource, poolName: String) = PostgresStartupDataSource(withOptions, without, poolName)
    }
}
