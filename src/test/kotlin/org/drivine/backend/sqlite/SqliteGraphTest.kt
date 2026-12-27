package org.drivine.backend.sqlite

import org.drivine.backend.postgres.PostgresGraph
import org.drivine.DrivineException
import org.drivine.connection.DatabaseType
import org.drivine.connection.JdbcConnection
import org.drivine.mapper.JdbcResultMapper
import org.drivine.query.QuerySpecification
import org.drivine.query.sqlStatement
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import org.sqlite.SQLiteErrorCode
import org.sqlite.SQLiteException
import java.nio.file.Path
import java.sql.DriverManager
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class SqliteGraphTest {

    @Test
    fun `the graph names its tables after itself, as Oracle's and Postgres's do`() {
        val graph = SqliteGraph("drivine")
        val postgres = PostgresGraph("drivine")
        assertEquals(listOf(postgres.nodes, postgres.edges, postgres.catalog), listOf(graph.nodes, graph.edges, graph.catalog))
        assertEquals(postgres.objectName("ix", listOf("Person", "email")), graph.objectName("ix", listOf("Person", "email")))
    }

    @Test
    fun `a graph's name is one a table can be named after`() {
        assertThrows<IllegalArgumentException> { SqliteGraph("1graph") }
        assertThrows<IllegalArgumentException> { SqliteGraph("my-graph") }
        assertThrows<IllegalArgumentException> { SqliteGraph("x'; DROP TABLE y; --") }
    }

    @Test
    fun `the store is the tables Postgres keeps, with JSON as text, each statement safe to run again`() {
        val ddl = SqliteGraph("g").ddl
        // Each makes only what is not there, and the lock's row is put in only where it is not.
        assertTrue(ddl.all { "IF NOT EXISTS" in it || it.startsWith("INSERT OR IGNORE INTO") }, ddl.joinToString("\n"))
        assertTrue(ddl[0].startsWith("CREATE TABLE IF NOT EXISTS g_node") && "labels TEXT NOT NULL" in ddl[0] && "props  TEXT NOT NULL" in ddl[0], ddl[0])
        assertTrue("REFERENCES g_node (nid) ON DELETE CASCADE" in ddl[1] && "DEFAULT '{}'" in ddl[1], ddl[1])
        // Keys that never give a deleted row's id again (#713).
        assertTrue("nid    INTEGER PRIMARY KEY AUTOINCREMENT," in ddl[0], ddl[0])
        assertTrue("eid   INTEGER PRIMARY KEY AUTOINCREMENT," in ddl[1], ddl[1])
        assertTrue("PRIMARY KEY (kind, label, properties)" in ddl[2], ddl[2])
        assertEquals(listOf("CREATE INDEX IF NOT EXISTS g_edge_src ON g_edge (src, type)", "CREATE INDEX IF NOT EXISTS g_edge_dst ON g_edge (dst, type)"), ddl.subList(3, 5))
        // Then the count store and the lock table, whose names carry the store layout, the lock's one row put in it.
        assertTrue(ddl[5].startsWith("CREATE TABLE IF NOT EXISTS g_count2 ("), ddl[5])
        assertTrue(ddl[6].startsWith("CREATE TABLE IF NOT EXISTS g_count2_delta ("), ddl[6])
        assertEquals("CREATE INDEX IF NOT EXISTS g_count2_dk ON g_count2_delta (kind, name)", ddl[7])
        assertEquals("CREATE TABLE IF NOT EXISTS g_lock2 (name TEXT PRIMARY KEY)", ddl[8])
        assertEquals("INSERT OR IGNORE INTO g_lock2 (name) VALUES ('schema')", ddl[9])
        assertEquals(10, ddl.size)
    }

    @Test
    fun `a store opens without the indexes that open it where SQLite won't write now, and fails on any other failure to make them`() {
        val graph = SqliteGraph("g")
        val store = graph.store
        // A store all there, but for the indexes that open it, each failing as [failure] gives, wrapped as a run wraps it.
        fun ensure(failure: SQLiteException) = graph.ensure { statement ->
            when (statement) {
                graph.made -> listOf(graph.ddl.size)
                store.indexesMade -> listOf(0)
                in store.openIndexes -> throw DrivineException("failed: ${failure.message}", failure)
                else -> error("ran $statement")
            }
        }
        for (code in listOf(SQLiteErrorCode.SQLITE_READONLY, SQLiteErrorCode.SQLITE_READONLY_DIRECTORY, SQLiteErrorCode.SQLITE_BUSY, SQLiteErrorCode.SQLITE_LOCKED)) {
            ensure(SQLiteException("[${code.name}] ${code.message}", code))
        }
        // A real failure is not taken for one: a full disk, a corrupt file, an I/O error.
        for (code in listOf(SQLiteErrorCode.SQLITE_FULL, SQLiteErrorCode.SQLITE_CORRUPT, SQLiteErrorCode.SQLITE_IOERR_WRITE)) {
            val thrown = assertThrows<DrivineException> { ensure(SQLiteException("[${code.name}] ${code.message}", code)) }
            assertEquals(code, (thrown.cause as SQLiteException).resultCode)
        }
    }

    @Test
    fun `the store is made where it is not all there, and nothing is run but the looks where it is`(@TempDir directory: Path) {
        val graph = SqliteGraph("g")
        val store = graph.store
        val connection = JdbcConnection(DriverManager.getConnection("jdbc:sqlite:${directory.resolve("g.db")}"), JdbcResultMapper(), DatabaseType.SQLITE, "g")
        val sent = mutableListOf<String>()
        val run = { statement: String -> sent += statement; connection.query(QuerySpecification.withStatement(sqlStatement(statement))) }
        fun counted(statement: String) = connection.query(QuerySpecification.withStatement(sqlStatement(statement))).map { (it as Number).toInt() }
        try {
            graph.ensure(run)
            // The store, then the indexes that open it, which aren't in the ddl (liberation-data/drivine-cypher-spec#936).
            assertEquals(listOf(graph.made) + graph.ddl + store.indexesMade + store.openIndexes, sent)
            assertEquals(listOf(store.openIndexes.size), counted(store.indexesMade))

            // A store all there: only looked for.
            sent.clear()
            graph.ensure(run)
            assertEquals(listOf(graph.made, store.indexesMade), sent)

            // A store with an index missing, as one an earlier version made: made again, and the index is back.
            connection.query(QuerySpecification.withStatement(sqlStatement("DROP INDEX g_edge_dst")))
            sent.clear()
            graph.ensure(run)
            assertEquals(listOf(graph.made) + graph.ddl + store.indexesMade, sent)
            assertEquals(listOf(graph.ddl.size), counted(graph.made))

            // A store made before the indexes that open it: still all there, and they are made.
            connection.query(QuerySpecification.withStatement(sqlStatement("DROP INDEX g_node_marker")))
            sent.clear()
            graph.ensure(run)
            assertEquals(listOf(graph.made, store.indexesMade) + store.openIndexes, sent)
            assertEquals(listOf(store.openIndexes.size), counted(store.indexesMade))
        } finally {
            connection.release()
        }
    }
}
