package org.drivine.backend.oracle

import org.drivine.cypher.store.ddl.OracleFunctionProbes
import org.junit.jupiter.api.Test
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
        )
        for ((flag, ask) in asks) {
            val session = Session()
            assertTrue(ask(session.connection), flag)
            assertEquals(listOf(probes.getValue(flag)), session.statements, flag)
        }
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
}
