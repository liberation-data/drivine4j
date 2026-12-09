package org.drivine.cypher

import org.drivine.cypher.json.CypherJson
import org.drivine.cypher.store.ddl.SqliteDdl
import org.drivine.cypher.store.marker.SqliteStoreStampStatements
import org.drivine.cypher.store.marker.StoreLayout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * SQLite's `readStamps` gives a stamp's `layout` as the store holds it, on a real SQLite (liberation-data/drivine-cypher-spec#479):
 * a text that is no number, a fraction and a whole number past an Int's range reach the verdict, which refuses each by name,
 * where a read of numbers alone gave null, layout 1's, and an empty graph was dropped and restamped on the guess.
 */
class SqliteStampLayoutTest {

    private val statements = SqliteStoreStampStatements(SqliteDdl("drivine"))

    /** The verdict on an empty graph whose one stamp holds [layout], a JSON value as the stamp's props hold it. */
    private fun verdictOn(layout: String?): StoreLayout.Verdict = SqliteHost.connection().use { c ->
        c.createStatement().use { it.execute(statements.prepare) }
        val props = """{"key": "singleton", "storeId": "s", "assignedAt": "2026-12-01T00:00:00Z", "engine": "SQLITE"${layout?.let { ", \"layout\": $it" }.orEmpty()}}"""
        c.prepareStatement("INSERT INTO drivine_node (labels, props) VALUES ('[\"DrivineStore\"]', ?)").use { it.setString(1, props); it.executeUpdate() }
        val rows = c.createStatement().use { s ->
            s.executeQuery(statements.readStamps).use { r ->
                generateSequence { if (r.next()) r.getString(1) else null }.map { text ->
                    val node = CypherJson.readTree(text)["layout"]
                    mapOf("layout" to when {
                        node == null || node.isNull -> null
                        node.isTextual -> node.textValue()
                        node.isIntegralNumber -> node.longValue()
                        else -> node.doubleValue()
                    })
                }.toList()
            }
        }
        assertEquals(1, rows.size, "one stamp read back")
        StoreLayout.verdict("SQLITE", "drivine", rows, foreignNodes = false)
    }

    @Test
    fun aStampOfNoLayoutIsReadAsStoredAndRefused() {
        for ((layout, shown) in listOf("\"two\"" to "'two'", "2.5" to "2.5", "4294967298" to "4294967298", "0" to "0", "\"4294967298\"" to "'4294967298'")) {
            val verdict = verdictOn(layout)
            assertTrue(verdict is StoreLayout.Verdict.Refuse && verdict.message.contains("whose layout is $shown, which is no layout Drivine writes"), "$layout: $verdict")
        }
    }

    @Test
    fun aStampOfThisLayoutAsANumberOrItsTextIsCurrentAndOneWithNoneIsLayoutOnes() {
        assertEquals(StoreLayout.Verdict.Current, verdictOn("2"))
        assertEquals(StoreLayout.Verdict.Current, verdictOn("\"2\""))
        // No layout, an earlier one's: an empty graph is restamped, as before.
        assertTrue(verdictOn(null) is StoreLayout.Verdict.Stamp)
        assertTrue(verdictOn("null") is StoreLayout.Verdict.Stamp)
    }
}
