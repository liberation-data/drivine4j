package org.drivine.cypher

import org.drivine.cypher.store.schema.Neo4jSchema
import org.junit.jupiter.api.Test
import java.math.BigInteger
import kotlin.test.assertNull

/**
 * A listing row a JVM host reads itself, as Jackson reads a whole number past a long's range, gives it as a
 * `java.math.BigInteger`: a vector index's dimensions 2^64 + 384 are none, not their low 64 bits, 384 (#462).
 */
class ListedBigIntegerTest {

    @Test
    fun `a listed BigInteger past a long's range is no dimensions, not its low 64 bits`() {
        val dimensions = BigInteger.TWO.pow(64) + BigInteger.valueOf(384)
        val row = mapOf(
            "name" to "chunk_embedding", "type" to "VECTOR", "entityType" to "NODE", "labelsOrTypes" to listOf("Chunk"),
            "properties" to listOf("embedding"), "options" to mapOf("indexConfig" to mapOf("vector.dimensions" to dimensions)),
        )
        assertNull(Neo4jSchema().parseIndexRows(listOf(row)).single().dimensions)
    }
}
