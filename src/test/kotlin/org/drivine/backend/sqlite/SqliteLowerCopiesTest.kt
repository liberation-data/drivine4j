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

    @Test
    fun `a save and the fill lower each letter whose lower case the module's tables and the JVM's own differ on alike`() {
        val raw = DriverManager.getConnection("jdbc:sqlite::memory:")
        SqliteFunctions.register(raw)
        val connection = JdbcConnection(raw, JdbcResultMapper(), DatabaseType.SQLITE, "g")
        fun run(sql: String, bindings: Map<String, Any?> = emptyMap()): List<Any?> =
            connection.query(QuerySpecification.withStatement(sqlStatement(sql)).bind(bindings))
        try {
            graph.ddl.forEach { run(it) }
            // Each code point the module's drivine_lower changes, and what to.
            val module = run(
                """
                WITH RECURSIVE c(i) AS (SELECT 1 UNION ALL SELECT i + 1 FROM c WHERE i < 1114111)
                SELECT json_array(i, ${SqliteFunctions.LOWER}(char(i))) FROM c
                WHERE (i < 55296 OR i > 57343) AND ${SqliteFunctions.LOWER}(char(i)) <> char(i)
                """.trimIndent(),
            ).associate { row -> ObjectMapper().readValue(row as String, List::class.java).let { (it[0] as Number).toInt() to it[1] as String } }
            fun jvm(cp: Int) = Character.toString(cp).lowercase()
            // The code points the module's tables and the JVM's own differ on, whichever lowers it.
            val jvmLowered = (1..0x10FFFF).filter { it !in 0xD800..0xDFFF && jvm(it) != Character.toString(it) }
            val differing = (module.keys - jvmLowered.toSet()) + jvmLowered.filter { module[it] != jvm(it) }
            assertEquals("\u0264", module[0xA7CB])
            // Those, with a sample of those they agree on, each saved with its copy.
            val sample = (differing + module.keys.filterIndexed { i, _ -> i % 50 == 0 } + 0xA7CB).toSortedSet()
            val plan = WritePlan(SqliteWriteBlocks(graph))
            val shape = plan.shape(listOf("U"), "id")
            for (cp in sample) {
                plan.node(shape, "id", "u$cp", "u$cp", listOf("U"), NodeWrites(set = mapOf("id" to "u$cp", "t" to "A${Character.toString(cp)}Z"), lower = listOf("t")))
            }
            run(plan.text(WriteReturns.EACH_STAMP), plan.bindings())
            // The fill finds every copy the save wrote as it would write it, byte for byte.
            assertEquals(listOf<Any?>(0L), run(SqliteLowerCopies(graph).fill("U", "t"), mapOf("batch" to 1_000_000)).map { (it as Number).toLong() })
            assertEquals(
                emptyList(),
                run(
                    "SELECT json_extract(props, '\$.id') FROM ${graph.nodes} " +
                        "WHERE json_extract(props, '\$.\"__drivine.lower.t\"') IS NOT ${SqliteFunctions.LOWER}(json_extract(props, '\$.t'))",
                ),
            )
            assertEquals(sample.size.toLong(), (run("SELECT count(*) FROM ${graph.nodes}").single() as Number).toLong())
        } finally {
            connection.release()
        }
    }
}
