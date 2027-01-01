package org.drivine.backend.sqlite

/**
 * What SQLite reads of a vector index's record beside what every SQL store reads ([org.drivine.backend.sql.VectorIndexes]): the
 * side table of packed embeddings the record names, which a search reads (liberation-data/drivine-cypher-spec#834).
 */
internal object SqliteVectorIndexes {

    /**
     * The side table the catalog record [alias] names, its `object_name`, where the table and its queue are there; null for a
     * record of form 2, the record alone, and for one whose table was dropped by hand, as the full-text lookup reads its own.
     */
    fun table(alias: String): String =
        "CASE WHEN $alias.object_name IS NOT NULL AND (SELECT COUNT(*) FROM sqlite_master m WHERE m.type = 'table' " +
            "AND m.name IN ($alias.object_name, $alias.object_name || '_q')) = 2 THEN $alias.object_name END"
}
