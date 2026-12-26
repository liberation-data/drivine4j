package org.drivine.query

/**
 * A statement's text and the language it is in. One that names no language ([QueryLanguage.PLATFORM_DEFAULT]) is in its
 * connection's default language: Cypher on every store, unless the datasource is registered to default to SQL.
 */
open class Statement(val text: String, val language: QueryLanguage = QueryLanguage.PLATFORM_DEFAULT)

/** A statement in Cypher, whatever the connection's default: compiled to the store's SQL on Postgres, Oracle and SQLite. */
class CypherStatement(text: String) : Statement(text, QueryLanguage.CYPHER)

/** A statement in the store's SQL, run as it is, whatever the connection's default. */
class SqlStatement(text: String) : Statement(text, QueryLanguage.SQL)

/**
 * One of Drivine's own statements in the store's SQL, written twice: [text] calls the graph's functions of casing, and
 * [casingInline] writes the casing out, for a session that may not call them. The session runs the one it may, as it finds
 * when the statement runs (`OracleStoredFunctions.casing`): on Oracle, the write block and the fill of the lowercased copies,
 * which lower each copy by `<graph>_lower` (drivine-cypher-spec#919).
 */
internal class CasingStatement(text: String, val casingInline: Lazy<String>) : Statement(text, QueryLanguage.SQL)

/** A statement in the store's SQL, a [CasingStatement] where it has a [casingInline] form. */
internal fun sqlStatement(text: String, casingInline: Lazy<String>?): Statement =
    if (casingInline == null) SqlStatement(text) else CasingStatement(text, casingInline)

fun cypherStatement(text: String): CypherStatement {
    return CypherStatement(text)
}

fun sqlStatement(text: String): SqlStatement {
    return SqlStatement(text)
}

fun toPlatformDefault(language: QueryLanguage, statement: Statement): Statement {
    return if (statement.language == QueryLanguage.PLATFORM_DEFAULT) {
        Statement(statement.text, language) // Change language to the specified one
    } else {
        statement // Return the statement unchanged if the language is not PLATFORM_DEFAULT
    }
}
