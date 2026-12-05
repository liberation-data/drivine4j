package org.drivine.cli

import org.drivine.Drivine
import org.drivine.connection.DataSourceMap
import org.drivine.schema.FullTextIndexSpec
import org.drivine.schema.RangeIndexSpec
import org.drivine.schema.SchemaItemInfo
import org.drivine.schema.SchemaItemKind
import org.drivine.schema.TextIndexSpec
import org.drivine.schema.UniquenessConstraintSpec
import org.drivine.schema.VectorIndexSpec

/**
 * Drops a store's indexes and constraints through Drivine's schema API, as the contract's runner does when it empties the
 * graph before a case ("Cases"): the constraints first, as Neo4j drops a constraint's own index with it, then the indexes
 * left.
 */
internal object StoreSchema {

    fun drop(address: String, user: String?, password: String?) {
        val env = buildMap {
            user?.let { put(Invocation.ENV_USER, it) }
            password?.let { put(Invocation.ENV_PASSWORD, it) }
        }
        val plan = Invocation(address = address, inputs = listOf("RETURN 1")).check(env)
        Drivine(DataSourceMap(mapOf("schema" to Store.properties(plan)))).use { drivine ->
            val manager = drivine.persistenceManager("schema")
            manager.constraints.list().forEach { manager.constraints.drop(UniquenessConstraintSpec(it.label, it.properties, it.name)) }
            manager.indexes.list().forEach { info -> index(info)?.let { manager.indexes.drop(it) } }
        }
    }

    private fun index(info: SchemaItemInfo) = when (info.kind) {
        SchemaItemKind.RANGE_INDEX -> RangeIndexSpec(info.label, info.properties, info.name)
        SchemaItemKind.FULLTEXT_INDEX -> FullTextIndexSpec(info.label, info.properties, info.name)
        SchemaItemKind.VECTOR_INDEX -> VectorIndexSpec(info.label, info.properties.single(), info.dimensions ?: 1, name = info.name)
        SchemaItemKind.TEXT_INDEX -> TextIndexSpec(info.label, info.properties.single(), info.name)
        SchemaItemKind.UNIQUENESS_CONSTRAINT -> null
    }
}
