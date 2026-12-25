package org.drivine.backend.sqlite

import com.fasterxml.jackson.databind.ObjectMapper
import org.drivine.backend.sql.NodeWrites
import org.drivine.backend.sql.WritePlan
import org.drivine.backend.sql.WriteReturns
import org.drivine.connection.DatabaseType
import org.drivine.connection.JdbcConnection
import org.drivine.mapper.JdbcResultMapper
import org.drivine.query.QuerySpecification
import org.drivine.query.sqlStatement
import org.junit.jupiter.api.Test
import java.sql.DriverManager
import kotlin.test.assertEquals
import kotlin.test.assertFalse

/**
 * The lowercased copy of a property named with a `$`, which SQLite holds as `$$mail`, on an in-memory store: a save and
 * `drivine_lower_copies` each read the property where it is held, and name its copy for the user's name,
 * `__drivine.lower.$mail`, as every lookup and the index over the copy read it (#950).
 */
class SqliteLowerCopiesTest {

    private val graph = SqliteGraph("g")

    @Test
    fun `a save and the fill name a dollar-named property's copy for the user's name`() {
        val raw = DriverManager.getConnection("jdbc:sqlite::memory:")
        SqliteFunctions.register(raw)
        val connection = JdbcConnection(raw, JdbcResultMapper(), DatabaseType.SQLITE, "g")
        fun run(sql: String, bindings: Map<String, Any?> = emptyMap()): List<Any?> =
            connection.query(QuerySpecification.withStatement(sqlStatement(sql)).bind(bindings))
        fun props(id: String): Map<*, *> = ObjectMapper().readValue(
            run("SELECT props FROM ${graph.nodes} WHERE json_extract(props, '\$.id') = '$id'").single() as String, Map::class.java,
        )
        try {
            graph.ddl.forEach { run(it) }
            val plan = WritePlan(SqliteWriteBlocks(graph))
            val shape = plan.shape(listOf("P"), "id")
            plan.node(shape, "id", "p1", "p1", listOf("P"), NodeWrites(set = mapOf("id" to "p1", "\$mail" to "ÀDA@X"), lower = listOf("\$mail")))
            // Saved with no copy, as by Cypher of your own: the fill writes it.
            plan.node(shape, "id", "p2", "p2", listOf("P"), NodeWrites(set = mapOf("id" to "p2", "\$mail" to "BOB@X")))
            // A letter of Unicode 16 (U+A7CB), which JDK 21's own lowercase() leaves as it is: the save's copy is the module's
            // drivine_lower, as the fill's and a lookup's are, so the fill finds nothing to write again.
            plan.node(shape, "id", "p3", "p3", listOf("P"), NodeWrites(set = mapOf("id" to "p3", "\$mail" to "\uA7CBΟΣ@X"), lower = listOf("\$mail")))
            run(plan.text(WriteReturns.EACH_STAMP), plan.bindings())
            assertEquals("\u0264ος@x", props("p3")["__drivine.lower.\$mail"])

            assertEquals("ÀDA@X", props("p1")["\$\$mail"])
            assertEquals("àda@x", props("p1")["__drivine.lower.\$mail"])
            assertFalse("__drivine.lower.\$mail" in props("p2"))

            val fill = SqliteLowerCopies(graph).fill("P", "\$mail")
            assertEquals(listOf<Any?>(1L), run(fill, mapOf("batch" to 100)).map { (it as Number).toLong() })
            assertEquals("bob@x", props("p2")["__drivine.lower.\$mail"])
            for (id in listOf("p1", "p2", "p3")) {
                assertEquals(listOf("__drivine.lower.\$mail"), props(id).keys.map { it as String }.filter { it.startsWith("__drivine.lower.") }, id)
            }

            // A patch writes the copy under the user's name too, and removes it with the property.
            val patch = WritePlan(SqliteWriteBlocks(graph))
            val patched = patch.shape(listOf("P"), "id")
            patch.patch(patched, "p1", "p1", "0", mapOf("\$mail" to "CÉCILE@X"), emptyList(), lower = listOf("\$mail"))
            patch.patch(patched, "p2", "p2", "1", emptyMap(), listOf("\$mail"), lower = listOf("\$mail"))
            run(patch.text(WriteReturns.EACH_STAMP), patch.bindings())
            assertEquals("cécile@x", props("p1")["__drivine.lower.\$mail"])
            assertEquals(listOf("__drivine.lower.\$mail"), props("p1").keys.map { it as String }.filter { it.startsWith("__drivine.lower.") })
            assertFalse(props("p2").keys.any { (it as String).startsWith("__drivine.lower.") || it == "\$\$mail" }, props("p2").toString())
        } finally {
            connection.release()
        }
    }
}
