package org.drivine.cli

import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

/**
 * Which statements the session reads as schema commands, on each store, as the contract's "Files" says, short of a
 * store: the graph engines connect at the first statement, so a [Store] of theirs is opened here with nothing to reach.
 */
class SchemaCommandsTest {

    private fun <T> store(address: String, block: (Store) -> T): T =
        Store.open(Plan(Address.parse(address, null, false), Source.Text("RETURN 1"), Format.JSON, null, null)).use(block)

    private val commands = listOf(
        "CREATE RANGE INDEX FOR (n:L) ON (n.p)",
        "CREATE CONSTRAINT c FOR (n:L) REQUIRE (n.p) IS UNIQUE",
        "DROP CONSTRAINT c",
        // Memgraph's own form, Neo4j's older one.
        "CREATE INDEX ON :L(p)",
    )

    @Test
    fun `on Memgraph a schema command in Neo4j's form, CALL db awaitIndexes among them, runs on its own, and is skipped where refused`() {
        store("memgraph://127.0.0.1:1") { memgraph ->
            (commands + "CALL db.awaitIndexes(300)").forEach {
                assertEquals(true, memgraph.schemaCommandAlone(it), it)
                assertEquals(true, memgraph.skipsRefusedSchemaCommand(it), it)
            }
            assertEquals(false, memgraph.schemaCommandAlone("CREATE (:L {p: 1})"))
            assertEquals(false, memgraph.skipsRefusedSchemaCommand("CREATE (:L {p: 1})"))
        }
    }

    @Test
    fun `on FalkorDB a schema command is skipped where refused, and none runs on its own, as no transaction is open`() {
        store("falkordb://127.0.0.1:1") { falkordb ->
            commands.forEach {
                assertEquals(false, falkordb.schemaCommandAlone(it), it)
                assertEquals(true, falkordb.skipsRefusedSchemaCommand(it), it)
            }
            assertEquals(false, falkordb.skipsRefusedSchemaCommand("CREATE (:L {p: 1})"))
        }
    }

    @Test
    fun `on Neo4j a schema command runs in the transaction, and a refusal isn't skipped`() {
        store("neo4j://127.0.0.1:1") { neo4j ->
            commands.forEach {
                assertEquals(false, neo4j.schemaCommandAlone(it), it)
                assertEquals(false, neo4j.skipsRefusedSchemaCommand(it), it)
            }
        }
    }

    @Test
    fun `on SQLite a schema command runs on its own, but CALL db awaitIndexes, which does nothing there, and none is skipped`() {
        store("sqlite::memory:") { sqlite ->
            commands.forEach {
                assertEquals(true, sqlite.schemaCommandAlone(it), it)
                assertEquals(false, sqlite.skipsRefusedSchemaCommand(it), it)
            }
            assertEquals(false, sqlite.schemaCommandAlone("CALL db.awaitIndexes(300)"))
            assertEquals(false, sqlite.schemaCommandAlone("CREATE (:L {p: 1})"))
        }
    }
}
