package org.drivine.tck

import org.drivine.DrivineException
import org.junit.jupiter.api.Test
import org.neo4j.driver.exceptions.ClientException
import java.sql.SQLException
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Where the strict score takes an expected error to come from: a compiled statement's failure that Drivine raises as Neo4j's,
 * by the fail channel's code (drivine-cypher-spec#1019), is Drivine's, as the compiled SQL was written to fail so; the store's
 * own error left as it is, and Neo4j's own on Neo4j, are the database's.
 */
class ErrorSourceTest {

    private val store = SQLException("ERROR: 22012>22N28|/ by zero")

    @Test
    fun `Neo4j's error the fail channel raised over the store's is Drivine's, and the store's own alone the database's`() {
        val typed = DrivineException.withRootCause(ClientException("22012", "error: 22012", "Neo.ClientError.Statement.ArithmeticError", "/ by zero", emptyMap(), store))
        assertTrue(isDatabaseError(typed))
        assertTrue(isFailChannelError(typed))
        val plain = DrivineException.withRootCause(store)
        assertFalse(isFailChannelError(plain))
        assertTrue(isDatabaseError(plain))
    }

    @Test
    fun `where rows are expected, Neo4j's error the fail channel raised is a wrong error, and the store's own alone a crash`() {
        val typed = DrivineException.withRootCause(ClientException("22012", "error: 22012", "Neo.ClientError.Statement.ArithmeticError", "/ by zero", emptyMap(), store))
        assertEquals(Outcome.WRONG_ERROR, errorVerdict(typed, "query").outcome)
        assertEquals(Outcome.CRASH, errorVerdict(DrivineException.withRootCause(store), "query").outcome)
        assertEquals(Outcome.CRASH, errorVerdict(ClientException("Neo.ClientError.Statement.ArithmeticError", "/ by zero"), "query").outcome)
    }

    @Test
    fun `Neo4j's own error on Neo4j, with no store error beneath it, is no fail channel's`() {
        assertFalse(isFailChannelError(ClientException("Neo.ClientError.Statement.ArithmeticError", "/ by zero")))
    }
}
