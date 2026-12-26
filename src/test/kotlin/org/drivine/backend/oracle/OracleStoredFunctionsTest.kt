package org.drivine.backend.oracle

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import org.drivine.cypher.store.ddl.OracleFunctionProbes
import org.junit.jupiter.api.Test
import org.slf4j.LoggerFactory
import java.lang.reflect.Proxy
import java.sql.Connection
import java.sql.DatabaseMetaData
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.sql.SQLException
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Whether a session may call the functions of an Oracle graph is asked by the shared module's statement for each compiler
 * flag, and taken as missing on the module's errors (#961). No database is needed: a connection records what it is asked.
 */
class OracleStoredFunctionsTest {

    /** A graph of its own for each test: what a session found is remembered for the process. */
    private val graph = "osf_${UUID.randomUUID().toString().replace("-", "").take(12)}"

    /** A connection that records each statement it prepares, and finds a row, or throws an error numbered [code]. */
    private class Session(val code: Int? = null) {
        val statements = mutableListOf<String>()
        private val metaData = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(DatabaseMetaData::class.java)) { _, method, _ ->
            when (method.name) {
                "getURL" -> "jdbc:oracle:thin:@db"
                "getUserName" -> "SCOTT"
                else -> throw UnsupportedOperationException(method.name)
            }
        } as DatabaseMetaData
        private val rows = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(ResultSet::class.java)) { _, method, _ ->
            when (method.name) {
                "next" -> true
                "close" -> Unit
                else -> throw UnsupportedOperationException(method.name)
            }
        } as ResultSet
        private val statement = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(PreparedStatement::class.java)) { _, method, _ ->
            when (method.name) {
                "executeQuery" -> code?.let { throw SQLException("ORA-$it", "42000", it) } ?: rows
                "close" -> Unit
                else -> throw UnsupportedOperationException(method.name)
            }
        } as PreparedStatement
        val connection = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(Connection::class.java)) { _, method, args ->
            when (method.name) {
                "getMetaData" -> metaData
                "prepareStatement" -> statement.also { statements += args[0] as String }
                else -> throw UnsupportedOperationException(method.name)
            }
        } as Connection
    }

    @Test
    fun `each flag's functions are asked of by the module's statement for that flag`() {
        val probes = OracleFunctionProbes.probes(graph)
        val asks = mapOf<String, (Connection) -> Boolean>(
            "nullsEqualStored" to { OracleStoredFunctions.nullsEqual(it, graph) },
            "eraStored" to { OracleStoredFunctions.era(it, graph) },
            "temporalArithmeticStored" to { OracleStoredFunctions.temporalArithmetic(it, graph) },
            "failStored" to { OracleStoredFunctions.fail(it, graph) },
            "casingStored" to { OracleStoredFunctions.casing(it, graph) },
        )
        for ((flag, ask) in asks) {
            val session = Session()
            assertTrue(ask(session.connection), flag)
            assertEquals(listOf(probes.getValue(flag)), session.statements, flag)
        }
    }

    @Test
    fun `a statement noting a stored function the session may not call is refused by the function's name, and one noting none asks nothing`() {
        // #973: the object manager's SQL calls what its fragments call, and can't be compiled again without it.
        val noted = "SELECT ${OracleStoredFunctions.noted(setOf(OracleStoredFunctions.NULLS_EQUAL))} 1 FROM DUAL"
        val refusal = assertNotNull(OracleStoredFunctions.refusal(Session(904).connection, graph, noted))
        assertTrue("calls ${graph}_nulls_equal or ${graph}_text_float, a function the Oracle graph '$graph' keeps, which this session may not call" in refusal, refusal)
        assertNull(OracleStoredFunctions.refusal(Session().connection, "${graph}_kept", noted))
        val plain = Session(904)
        assertNull(OracleStoredFunctions.refusal(plain.connection, graph, "SELECT 1 FROM DUAL"))
        assertTrue(plain.statements.isEmpty())
        val both = OracleStoredFunctions.refusal(Session(904).connection, "${graph}_both", "SELECT ${OracleStoredFunctions.noted(setOf(OracleStoredFunctions.NULLS_EQUAL, OracleStoredFunctions.ERA))} 1 FROM DUAL")
        assertTrue("${graph}_both_era_date and ${graph}_both_temporal_key, functions" in assertNotNull(both), both)
        val arithmetic = OracleStoredFunctions.refusal(Session(904).connection, "${graph}_arith", "SELECT ${OracleStoredFunctions.noted(setOf(OracleStoredFunctions.TEMPORAL_ARITHMETIC))} 1 FROM DUAL")
        assertTrue("calls ${graph}_arith_temporal_arith, a function" in assertNotNull(arithmetic), arithmetic)
        // A fragment's toLower() or toUpper() calls the graph's functions of casing (drivine-cypher-spec#919).
        val casing = OracleStoredFunctions.refusal(Session(904).connection, "${graph}_case", "SELECT ${OracleStoredFunctions.noted(setOf(OracleStoredFunctions.CASING))} 1 FROM DUAL")
        assertTrue("calls ${graph}_case_lower, ${graph}_case_lower_short, ${graph}_case_upper or ${graph}_case_upper_short, a function" in assertNotNull(casing), casing)
        assertNull(OracleStoredFunctions.refusal(Session().connection, "${graph}_case_kept", "SELECT ${OracleStoredFunctions.noted(setOf(OracleStoredFunctions.CASING))} 1 FROM DUAL"))
    }

    @Test
    fun `a statement that lowers a copy is run as it is where the session may call the functions of casing, and written out where it may not`() {
        // drivine-cypher-spec#919: the fill of the copies and the write block lower by <graph>_lower, casingStored's form.
        val lowers = "BEGIN ${OracleStoredFunctions.LOWERS} v := ${graph}_lower(t); END;"
        val kept = Session()
        assertEquals(lowers, OracleStoredFunctions.lowering(kept.connection, graph, lowers))
        assertEquals(listOf(OracleFunctionProbes.probes(graph).getValue("casingStored")), kept.statements)
        val missing = "${graph}_none"
        val none = "BEGIN ${OracleStoredFunctions.LOWERS} v := ${missing}_lower(t); END;"
        assertEquals(OracleStoredFunctions.writtenOut(missing, none), OracleStoredFunctions.lowering(Session(904).connection, missing, none))
        assertFalse("${missing}_lower(" in OracleStoredFunctions.writtenOut(missing, none))
        // A statement not noted is run as it is, asking nothing.
        val plain = Session(904)
        assertEquals("SELECT ${graph}_lower(x) FROM DUAL", OracleStoredFunctions.lowering(plain.connection, graph, "SELECT ${graph}_lower(x) FROM DUAL"))
        assertTrue(plain.statements.isEmpty())
    }

    @Test
    fun `a store without the functions of casing is warned of once by their names`() {
        val logger = LoggerFactory.getLogger(OracleStoredFunctions::class.java) as ch.qos.logback.classic.Logger
        val appender = ListAppender<ILoggingEvent>().also { it.start() }
        logger.addAppender(appender)
        try {
            assertFalse(OracleStoredFunctions.casing(Session(904).connection, graph))
            assertFalse(OracleStoredFunctions.casing(Session(904).connection, graph))
        } finally {
            logger.detachAppender(appender)
        }
        val warning = appender.list.single { it.level == Level.WARN }.formattedMessage
        assertTrue("has no function ${graph}_lower, ${graph}_lower_short, ${graph}_upper or ${graph}_upper_short," in warning, warning)
        assertTrue("toLower() and toUpper()" in warning, warning)
    }

    @Test
    fun `each of the module's errors for a missing function is taken as missing, any other is the statement's`() {
        for (code in OracleFunctionProbes.NO_FUNCTION) {
            assertFalse(OracleStoredFunctions.temporalArithmetic(Session(code).connection, "${graph}_$code"), "ORA-$code")
        }
        val failure = assertFailsWith<SQLException> { OracleStoredFunctions.temporalArithmetic(Session(3113).connection, graph) }
        assertEquals(3113, failure.errorCode)
        // Nothing is remembered of it: the next session is asked again.
        assertTrue(OracleStoredFunctions.temporalArithmetic(Session().connection, graph))
    }

    @Test
    fun `a store without the list's text function is warned of by its name, as the temporal arithmetic function's probe calls it too`() {
        val logger = LoggerFactory.getLogger(OracleStoredFunctions::class.java) as ch.qos.logback.classic.Logger
        val appender = ListAppender<ILoggingEvent>().also { it.start() }
        logger.addAppender(appender)
        try {
            assertFalse(OracleStoredFunctions.temporalArithmetic(Session(904).connection, graph))
        } finally {
            logger.detachAppender(appender)
        }
        val warning = appender.list.single { it.level == Level.WARN }.formattedMessage
        assertTrue("${graph}_temporal_arith or ${graph}_list_text" in warning, warning)
        assertTrue("toString() of a list" in warning, warning)
    }

    @Test
    fun `a store without the text's float function is warned of by both names, as nulls_equal's probe calls it too`() {
        // #977: the one flag gates both, and the probe that calls both can't say which is missing.
        val logger = LoggerFactory.getLogger(OracleStoredFunctions::class.java) as ch.qos.logback.classic.Logger
        val appender = ListAppender<ILoggingEvent>().also { it.start() }
        logger.addAppender(appender)
        try {
            assertFalse(OracleStoredFunctions.nullsEqual(Session(904).connection, graph))
        } finally {
            logger.detachAppender(appender)
        }
        val warning = appender.list.single { it.level == Level.WARN }.formattedMessage
        assertTrue("has no function ${graph}_nulls_equal or ${graph}_text_float," in warning, warning)
        assertTrue("toFloat()" in warning, warning)
    }
}
