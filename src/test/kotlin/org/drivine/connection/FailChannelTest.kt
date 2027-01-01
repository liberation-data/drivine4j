package org.drivine.connection

import org.drivine.DrivineException
import org.drivine.cypher.sql.FailCode
import org.neo4j.driver.exceptions.ClientException
import org.neo4j.driver.exceptions.Neo4jException
import org.postgresql.util.PSQLException
import org.postgresql.util.PSQLState
import org.postgresql.util.ServerErrorMessage
import org.sqlite.SQLiteErrorCode
import org.sqlite.SQLiteException
import org.drivine.query.CypherStatement
import org.drivine.query.QuerySpecification
import org.drivine.query.sqlStatement
import org.drivine.schema.UniquenessConstraintSpec
import org.drivine.sqlite.SqliteTestDatabase
import org.junit.jupiter.api.Test
import java.sql.SQLException
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * The fail channel's host side ([FailChannel]): what host.yaml's `failures.adopters` says a host owes, which the module can't
 * do for it, as walking a raised error is the host language's. It follows each error's cause alone, visits each once, reads a
 * message its driver hands apart from its context whole, and reads a field its driver leaves out as no code.
 */
class FailChannelTest {

    @Test
    fun `Neo4j's error for a code, its causes beneath it in order, and the store's error beneath the last`() {
        val store = SQLException("ERROR: invalid input syntax for type integer: \"52N37>22N38>22N01|db.index.vector.queryNodes() takes its vector as a list of numbers, not \"a\"\"")
        val raised = assertIs<ClientException>(FailChannel.raised(store, DatabaseType.POSTGRES))
        assertEquals("52N37", raised.gqlStatus())
        assertEquals("Neo.ClientError.Statement.TypeError", raised.code())
        assertEquals("db.index.vector.queryNodes() takes its vector as a list of numbers, not \"a\"", raised.message)
        val first = raised.gqlCause().orElseThrow()
        assertEquals("22N38", first.gqlStatus())
        val second = first.gqlCause().orElseThrow()
        assertEquals("22N01", second.gqlStatus())
        assertEquals(false, second.gqlCause().isPresent)
        assertSame(store, second.cause)
        assertEquals("CLIENT_ERROR", raised.rawClassification().orElseThrow())
    }

    @Test
    fun `a code with no cause has the store's error beneath it, and the error code a text carries after the chain is raised`() {
        val store = SQLException("ORA-20000: G1001|A node is deleted that still has relationships: delete them first, or DETACH DELETE it.\nORA-06512: at line 45")
        val raised = assertIs<ClientException>(FailChannel.raised(store, DatabaseType.ORACLE))
        assertEquals("G1001", raised.gqlStatus())
        assertEquals("Neo.ClientError.Schema.ConstraintValidationFailed", raised.code())
        assertEquals(false, raised.gqlCause().isPresent)
        assertSame(store, raised.cause)
        assertEquals("A node is deleted that still has relationships: delete them first, or DETACH DELETE it.", raised.message)
        val typed = SQLException("ORA-20419: 22003>22N03;Neo.ClientError.Statement.TypeError|integer, 99999999999999999999, is too large\nORA-06512: at \"DRIVINE.DRIVINE_FAIL\", line 6")
        assertEquals("Neo.ClientError.Statement.TypeError", assertIs<ClientException>(FailChannel.raised(typed, DatabaseType.ORACLE)).code())
    }

    @Test
    fun `Drivine's own code is a DrivineException, never one of Neo4j's errors`() {
        val store = SQLiteException("[SQLITE_ERROR] SQL error or missing database (DRIVINE_NOT_HELD|A year the store doesn't hold: 10000-01-01)", SQLiteErrorCode.SQLITE_ERROR)
        val raised = assertIs<DrivineException>(FailChannel.raised(store, DatabaseType.SQLITE))
        assertEquals(false, raised is Neo4jException)
        assertEquals("This store can't hold or work out what Neo4j gives here: A year the store doesn't hold: 10000-01-01", raised.message)
        assertSame(store, raised.cause)
    }

    @Test
    fun `the code is read from a cause, and each error is visited once where causes form a cycle`() {
        val coded = SQLException("x: \"25N13|A property of a deleted node is read\"")
        val wrapper = RuntimeException("while reading rows", coded)
        assertEquals("25N13", assertIs<ClientException>(FailChannel.raised(wrapper, DatabaseType.POSTGRES)).gqlStatus())
        // A cycle of two causes: Java's initCause refuses only the error itself.
        val first = SQLException("first")
        val second = SQLException("second", first)
        first.initCause(second)
        assertNull(FailChannel.raised(first, DatabaseType.POSTGRES))
    }

    @Test
    fun `an error raised while handling a coded one is not that failure`() {
        val coded = SQLException("x: \"25N13|A property of a deleted node is read\"")
        val handling = SQLException("rollback failed").apply { addSuppressed(coded) }
        assertNull(FailChannel.raised(handling, DatabaseType.POSTGRES))
    }

    @Test
    fun `Postgres's message apart from its context is read whole, so a value holding Detail is no context there`() {
        // The server's message alone, as PSQLException gives it apart: a value there holds a context word, and the code after it is read.
        val server = ServerErrorMessage("SERROR\u0000C22P02\u0000Minvalid input syntax for type integer: \"a Detail: b 25N13|A property of a deleted node is read\"\u0000Wcontext G1001|x\u0000")
        val raised = assertIs<ClientException>(FailChannel.raised(PSQLException(server), DatabaseType.POSTGRES))
        assertEquals("25N13", raised.gqlStatus())
        // The same words as one text, as another driver joins them, are cut at the context, and carry no code before it.
        assertNull(FailChannel.raised(SQLException("ERROR: invalid input syntax for type integer: \"a\n  Detail: b 25N13|x\""), DatabaseType.POSTGRES))
        // SQLite's error, which has no context, is read whole too.
        val sqlite = SQLiteException("[SQLITE_ERROR] SQL error or missing database (a\n  Detail: b 25N13|x)", SQLiteErrorCode.SQLITE_ERROR)
        assertEquals("x", assertIs<ClientException>(FailChannel.raised(sqlite, DatabaseType.SQLITE)).message)
    }

    @Test
    fun `a code a cause carries is raised before a store's own error above it, which is read in a cause too`() {
        val coded = SQLException("x: \"25N13|A property of a deleted node is read\"")
        assertEquals("25N13", assertIs<ClientException>(FailChannel.raised(SQLException("ERROR: division by zero", "22012", coded), DatabaseType.POSTGRES)).gqlStatus())
        val division = SQLException("ERROR: division by zero", "22012")
        val wrapper = RuntimeException("while reading rows", division)
        val raised = assertIs<ClientException>(FailChannel.raised(wrapper, DatabaseType.POSTGRES))
        assertEquals("22012", raised.gqlStatus())
        assertEquals("ERROR: division by zero", raised.message)
        assertSame(wrapper, raised.gqlCause().orElseThrow().cause)
    }

    @Test
    fun `a statement compiled from Cypher that fails as it runs raises Neo4j's error, and SQL that fails so is thrown as it is`() {
        val pm = SqliteTestDatabase.graphManager("failch")
        // The persistence manager raises it as the cause of its DrivineException, as it does a statement's failure on Neo4j.
        val failed = assertFails { pm.query(QuerySpecification.withStatement(CypherStatement("RETURN 1 / \$z")).bind(mapOf("z" to 0))) }
        val compiled = assertIs<ClientException>(failed.cause, "$failed")
        assertEquals("22012", compiled.gqlStatus())
        assertEquals(FailCode.DIVISION_BY_ZERO.neo4j, compiled.code())
        assertIs<SQLException>(generateSequence<Throwable>(compiled) { it.cause }.last())
        val sql = assertFails { pm.query(QuerySpecification.withStatement(sqlStatement("SELECT drivine_fail('22012>22N28|/ by zero')"))) }
        assertFalse(generateSequence(sql) { it.cause }.any { it is Neo4jException }, "$sql")
    }

    @Test
    fun `a compiled write on SQLite, which runs in a function of Drivine's, fails with the code and message inside, and a unique key broken there is mapped`() {
        val pm = SqliteTestDatabase.graphManager("failchw")
        SqliteTestDatabase.clear(pm)
        // SQLite raises the write's failure as the function's, in a second pair of brackets.
        val failed = assertFails { pm.query(QuerySpecification.withStatement(CypherStatement("CREATE (:X {v: 1 / \$z})")).bind(mapOf("z" to 0))) }
        val compiled = assertIs<ClientException>(failed.cause, "$failed")
        assertEquals("22012", compiled.gqlStatus())
        assertEquals("/ by zero", compiled.message)
        // A uniqueness constraint's SQLITE_CONSTRAINT_UNIQUE, which SQLite raises inside the function's SQLITE_ERROR.
        pm.constraints.ensure(UniquenessConstraintSpec("Uq", "k"))
        pm.query(QuerySpecification.withStatement(CypherStatement("CREATE (:Uq {k: 'a'})")))
        val broken = assertFails { pm.query(QuerySpecification.withStatement(CypherStatement("CREATE (:Uq {k: 'a'})"))) }
        val unique = assertIs<ClientException>(broken.cause, "$broken")
        assertEquals("22N79", unique.gqlStatus())
        assertEquals(FailCode.UNIQUE_CONSTRAINT.neo4j, unique.code())
        // The store's error is still beneath it, for the schema grammar's test of a constraint broken.
        assertTrue(pm.constraints.grammar.isConstraintViolation(broken))
        // A result code's name in a message's words, as a function's may quote a value of the user's, is no error of the store's.
        val quoted = SQLiteException("[SQLITE_ERROR] SQL error or missing database (drivine_x: not a number: 'a [SQLITE_CONSTRAINT_UNIQUE]')", SQLiteErrorCode.SQLITE_ERROR)
        assertNull(FailChannel.raised(quoted, DatabaseType.SQLITE))
        val nested = SQLiteException("[SQLITE_ERROR] SQL error or missing database (org.sqlite.SQLiteException: [SQLITE_ERROR] SQL error or missing database (drivine_x: 'a (org.sqlite.SQLiteException: [SQLITE_CONSTRAINT_UNIQUE]'))", SQLiteErrorCode.SQLITE_ERROR)
        assertNull(FailChannel.raised(nested, DatabaseType.SQLITE))
    }

    @Test
    fun `Drivine's own code followed by one of Neo4j's error codes is still Drivine's own`() {
        val raised = assertIs<DrivineException>(FailChannel.raised(SQLException("ORA-20419: DRIVINE_NOT_HELD;Neo.ClientError.Statement.TypeError|a year past 9999"), DatabaseType.ORACLE))
        assertEquals("This store can't hold or work out what Neo4j gives here: a year past 9999", raised.message)
    }

    @Test
    fun `a message that ends in a bracket of its own keeps it, on each store, wrapped once or twice`() {
        val held = "A year the store doesn't hold, past 9999 or before its first, isn't worked out yet (drivine-cypher-spec#263, #264)"
        val sqlite = SQLiteException("[SQLITE_ERROR] SQL error or missing database (DRIVINE_NOT_HELD|$held)", SQLiteErrorCode.SQLITE_ERROR)
        assertEquals(FailChannel.NOT_HELD + held, assertIs<DrivineException>(FailChannel.raised(sqlite, DatabaseType.SQLITE)).message)
        val twice = SQLiteException("[SQLITE_ERROR] SQL error or missing database (org.sqlite.SQLiteException: [SQLITE_ERROR] SQL error or missing database (22N38>22N03|f (x)))", SQLiteErrorCode.SQLITE_ERROR)
        assertEquals("f (x)", FailChannel.raised(twice, DatabaseType.SQLITE)?.message)
        assertEquals("f (x)", FailChannel.raised(SQLException("ERROR: invalid input syntax for type integer: \"22N38>22N03|f (x)\""), DatabaseType.POSTGRES)?.message)
        assertEquals("f (x)", FailChannel.raised(SQLException("ORA-20419: 22N38>22N03|f (x)\nORA-06512: at \"DRIVINE.DRIVINE_FAIL\", line 6"), DatabaseType.ORACLE)?.message)
    }

    @Test
    fun `an error missing a field its driver may leave out is no code, and fails nothing`() {
        assertNull(FailChannel.raised(SQLException(null as String?), DatabaseType.POSTGRES))
        assertNull(FailChannel.raised(SQLException(null, null, 0), DatabaseType.ORACLE))
        assertNull(FailChannel.raised(RuntimeException(), DatabaseType.SQLITE))
        assertNull(FailChannel.raised(PSQLException("no server message", PSQLState.UNKNOWN_STATE), DatabaseType.POSTGRES))
    }

    @Test
    fun `a store's own error that failures native names is raised with its code, and Neo4j's error code where the entry gives one`() {
        val division = assertIs<ClientException>(FailChannel.raised(SQLException("ERROR: division by zero", "22012"), DatabaseType.POSTGRES))
        assertEquals("22012", division.gqlStatus())
        assertEquals(FailCode.DIVISION_BY_ZERO.neo4j, division.code())
        val regex = assertIs<ClientException>(FailChannel.raised(SQLException("ORA-12726: unmatched bracket in regular expression", "42000", 12726), DatabaseType.ORACLE))
        assertEquals("22000", regex.gqlStatus())
        assertEquals(FailCode.REGEX_INVALID, regex.code())
        val unique = assertIs<ClientException>(FailChannel.raised(SQLiteException("[SQLITE_CONSTRAINT_UNIQUE] A UNIQUE constraint failed", SQLiteErrorCode.SQLITE_CONSTRAINT_UNIQUE), DatabaseType.SQLITE))
        assertEquals("22N79", unique.gqlStatus())
        // Postgres's 22008 is a date's text past its range only by its words: a timestamp past its range is none of these.
        val day = assertIs<ClientException>(FailChannel.raised(SQLException("ERROR: date/time field value out of range: \"2021-02-30\"", "22008"), DatabaseType.POSTGRES))
        assertEquals(FailCode.TEMPORAL_TEXT_INVALID, day.code())
        assertNull(FailChannel.raised(SQLException("ERROR: timestamp out of range", "22008"), DatabaseType.POSTGRES))
        // Postgres's own driver's error, its message apart from a Detail that quotes a value holding a code, as a key broken gives it.
        val server = ServerErrorMessage("SERROR\u0000C23505\u0000Mduplicate key value violates unique constraint \"k\"\u0000DKey (k)=(25N13|x) already exists.\u0000")
        val key = assertIs<ClientException>(FailChannel.raised(PSQLException(server), DatabaseType.POSTGRES))
        assertEquals("22N79", key.gqlStatus())
        assertEquals("duplicate key value violates unique constraint \"k\"", key.message)
        val date = ServerErrorMessage("SERROR\u0000C22008\u0000Mdate/time field value out of range: \"2021-02-30\"\u0000")
        assertEquals(FailCode.TEMPORAL_TEXT_INVALID, assertIs<ClientException>(FailChannel.raised(PSQLException(date), DatabaseType.POSTGRES)).code())
        // Another store's number is none of the store's.
        assertNull(FailChannel.raised(SQLException("ERROR: division by zero", "22012"), DatabaseType.ORACLE))
    }
}
