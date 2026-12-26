package org.drivine.backend.sqlite

import org.drivine.backend.oracle.OracleLowerCopies
import org.drivine.schema.LowerCopyStatements
import org.drivine.schema.RecordedCopy

/**
 * The lowercased copies on SQLite, as on Oracle and Postgres: a property of the node's JSON, filled in
 * by [SqliteLowerCopiesFunction], which lowercases it as the module's `drivine_lower` does, and recorded in
 * the graph's catalog under the same kind, [OracleLowerCopies.KIND], with the lowering they were filled in by in its
 * `details` ([OracleLowerCopies.stamp]).
 */
internal class SqliteLowerCopies(private val graph: SqliteGraph) : LowerCopyStatements {

    /** The record is a row of the graph's catalog, so that table is made first where it is not yet. */
    override val prepare: String = graph.ddl.single { "TABLE IF NOT EXISTS ${graph.catalog} " in it }

    override val stamped: Boolean = graph.store.copiesLoweredByModule

    override fun fill(label: String, property: String): String =
        "SELECT ${SqliteFunctions.LOWER_COPIES}(${SqliteSql.literal(graph.name)}, ${SqliteSql.literal(label)}, ${SqliteSql.literal(property)}, CAST(${'$'}batch AS INTEGER))"

    /** Written over a record there already, so a copy filled in again for a stale or missing lowering holds the current one. */
    override val record: String = """
        INSERT INTO ${graph.catalog} (kind, label, properties, name, object_name, details)
        VALUES ('${OracleLowerCopies.KIND}', CAST(${'$'}label AS TEXT), CAST(${'$'}properties AS TEXT), NULL, NULL, ${if (stamped) "json_object('${OracleLowerCopies.LOWERING_KEY}', ${SqliteSql.literal(OracleLowerCopies.LOWERING)})" else "'{}'"})
        ON CONFLICT (kind, label, properties) DO ${if (stamped) "UPDATE SET details = excluded.details" else "NOTHING"}
    """.trimIndent()

    /** Each record is a map, read back as the JSON it is: see [SqliteSql.JSON_ROWS]. A record written before the stamp, `{}`, reads a null lowering. */
    override val read: String = """
        ${SqliteSql.JSON_ROWS}
        SELECT json_object('label', label, 'properties', json(properties), '${OracleLowerCopies.LOWERING_KEY}', json_extract(details, '$.${OracleLowerCopies.LOWERING_KEY}')) FROM ${graph.catalog} WHERE kind = '${OracleLowerCopies.KIND}'
    """.trimIndent()

    override fun entries(rows: List<Any?>): Set<RecordedCopy> = OracleLowerCopies.catalogEntries(rows)
}
