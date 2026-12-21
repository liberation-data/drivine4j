package org.drivine.connection

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import org.junit.jupiter.api.Test
import org.mockito.Mockito
import org.mockito.Mockito.times
import org.mockito.Mockito.verify
import org.mockito.Mockito.`when`
import org.slf4j.LoggerFactory
import java.sql.SQLException
import javax.sql.DataSource
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.test.assertFailsWith

/**
 * The Postgres connections of a pool Drivine makes, opened with its JIT threshold as a startup option, and without it where
 * a pooler refuses startup options, as PgBouncer does by default (drivine-cypher-spec#697). With no database: the store's
 * own answers are in PostgresJitThresholdTest.
 */
class PostgresStartupDataSourceTest {

    private val plain = Mockito.mock(java.sql.Connection::class.java)
    private val optioned = Mockito.mock(java.sql.Connection::class.java)
    private val withOptions = Mockito.mock(DataSource::class.java)
    private val without = Mockito.mock(DataSource::class.java).also {
        `when`(it.connection).thenReturn(plain)
        `when`(it.getConnection("u", "p")).thenReturn(plain)
    }

    /** PgBouncer's refusal, as pgjdbc gives it. */
    private val pgBouncers = SQLException("FATAL: unsupported startup parameter: options", "08P01")

    @Test
    fun `each connection is opened with Drivine's options where they are taken`() {
        `when`(withOptions.getConnection("u", "p")).thenReturn(optioned)
        val source = PostgresStartupDataSource.over(withOptions, without, "drivine-test")

        assertSame(optioned, source.getConnection("u", "p"))
        assertSame(optioned, source.getConnection("u", "p"))
        verify(without, times(0)).getConnection("u", "p")
    }

    @Test
    fun `refused by a pooler, each connection is opened without them, and the refusal is logged once`() {
        `when`(withOptions.getConnection("u", "p")).thenThrow(pgBouncers)
        val logged = ListAppender<ILoggingEvent>().apply { start() }
        val logger = LoggerFactory.getLogger(PostgresStartupDataSource::class.java) as ch.qos.logback.classic.Logger
        logger.addAppender(logged)
        try {
            val source = PostgresStartupDataSource.over(withOptions, without, "drivine-test")

            assertSame(plain, source.getConnection("u", "p"))
            assertSame(plain, source.getConnection("u", "p"))
            assertSame(plain, source.getConnection("u", "p"))

            // Asked once: after the refusal, no connection is opened with them again, so none is refused again.
            verify(withOptions, times(1)).getConnection("u", "p")
            val warnings = logged.list.filter { it.level == Level.WARN }
            assertEquals(1, warnings.size)
            assertTrue("ALTER ROLE" in warnings.single().formattedMessage, warnings.single().formattedMessage)
            assertTrue("jit_above_cost = -1" in warnings.single().formattedMessage, warnings.single().formattedMessage)
            // Not PgBouncer's ignore_startup_parameters, which drops the option and leaves JIT on.
            assertFalse("ignore_startup_parameters" in warnings.single().formattedMessage, warnings.single().formattedMessage)
        } finally {
            logger.detachAppender(logged)
        }
    }

    @Test
    fun `another failure to connect is thrown, and the next connection is opened with the options again`() {
        val down = SQLException("Connection refused", "08001")
        `when`(withOptions.connection).thenThrow(down).thenReturn(optioned)
        val source = PostgresStartupDataSource.over(withOptions, without, "drivine-test")

        assertSame(down, assertFailsWith<SQLException> { source.connection })
        assertSame(optioned, source.connection)
        verify(without, times(0)).connection
    }

    @Test
    fun `only a protocol violation that names options is taken for a refusal of them`() {
        assertTrue(PostgresStartupDataSource.refusesOptions(pgBouncers))
        assertTrue(PostgresStartupDataSource.refusesOptions(SQLException("wrapped", "08001", pgBouncers)))
        assertFalse(PostgresStartupDataSource.refusesOptions(SQLException("FATAL: unsupported startup parameter: extra_float_digits", "08P01")))
        assertFalse(PostgresStartupDataSource.refusesOptions(SQLException("FATAL: invalid value for parameter options", "22023")))
    }

    @Test
    fun `Drivine's options go before the URL's own, which win`() {
        val url = "jdbc:postgresql://localhost:5432/db?options=-c%20jit_above_cost%3D500%20-c%20application_name%3Dmine"
        val source = PostgresStartupDataSource.of(url, "drivine-test") { it.stringType = "unspecified" }

        assertEquals(
            listOf("-c jit_above_cost=-1 -c jit_above_cost=500 -c application_name=mine", "-c jit_above_cost=500 -c application_name=mine"),
            source.optionsSent(),
        )
        assertEquals(listOf("-c jit_above_cost=-1", null), PostgresStartupDataSource.of("jdbc:postgresql://localhost/db", "t") {}.optionsSent())
    }
}
