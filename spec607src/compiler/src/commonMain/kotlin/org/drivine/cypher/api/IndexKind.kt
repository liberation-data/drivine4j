package org.drivine.cypher.api

/**
 * The kind of a store's index over a label's one property, as its catalog records it: a range index, or a uniqueness
 * constraint over that property alone. Given beside `GraphOptions.indexedProperties`, it tells Oracle which index's expressions
 * a lookup by the property compares, so it compares those alone (liberation-data/drivine-cypher-spec#306): each index's
 * expressions over `props` are evaluated as a filter on every row the other index's read gives.
 */
enum class IndexKind(val word: String) {
    RANGE("range"), UNIQUE("unique");

    companion object {
        /** The kind a request names by [word], `range` or `unique`; null for any other. */
        fun of(word: String): IndexKind? = entries.firstOrNull { it.word == word }
    }
}
