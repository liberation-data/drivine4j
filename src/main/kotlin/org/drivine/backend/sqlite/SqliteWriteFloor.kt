package org.drivine.backend.sqlite

import org.drivine.cypher.json.ArrayNode
import org.drivine.cypher.json.CypherJson
import org.drivine.cypher.json.JsonNode
import org.drivine.cypher.json.ObjectNode
import org.drivine.cypher.store.ValueLayout
import org.drivine.cypher.store.ddl.SqliteDdl
import java.sql.Connection

/**
 * A SQLite store's write floor (liberation-data/drivine-cypher-spec#255): before a statement that may write a moment in a time
 * zone by name, which a client of an earlier layout would write back at its offset with its zone lost, the store's floor is
 * raised ([SqliteDdl.raiseFloor]), so such a client's updates are refused as SQLite prepares them, and its reads, inserts and
 * deletes go on. A statement compiled from Cypher says so itself (`CompiledCypher.raisesFloor`); a save's plan does by the
 * values it binds, a temporal tag that holds a zone ([holdsZone]). Other SQL that binds such a tag, a load by a zoned id, only
 * reads, and raises none: a read-only connection would be refused the floor's writes.
 *
 * Raised before each such statement, in its transaction where the connection is in one, so a rollback leaves no floor. The statements are each safe to run
 * again, so running them each time is as correct as the module's once for each store in each process, which is its saving
 * of the few statements once the floor is committed.
 */
internal object SqliteWriteFloor {

    /** Raises the write floor of the graph [graph] on [connection], in the transaction it is in. */
    fun raise(connection: Connection, graph: String) {
        connection.createStatement().use { statement -> SqliteDdl(graph).raiseFloor.forEach(statement::execute) }
    }

    /**
     * Whether a value of [parameters], as a save binds them (its plan as JSON text, the store layout's temporal tags in it),
     * holds a moment in a time zone by name: a tag with a zone ([ValueLayout.ZONE]), at any depth. A text that can't hold
     * one is passed over unread.
     */
    fun holdsZone(parameters: Collection<Any?>): Boolean = parameters.any { value ->
        value is String && "\"${ValueLayout.ZONE}\"" in value &&
            runCatching { zoned(CypherJson.readTree(value)) }.getOrDefault(false)
    }

    private fun zoned(tree: JsonNode): Boolean = when {
        ValueLayout.isTag(tree) -> tree[ValueLayout.ZONE]?.isTextual == true
        tree is ObjectNode -> tree.properties().any { zoned(it.value) }
        tree is ArrayNode -> tree.any(::zoned)
        else -> false
    }
}
