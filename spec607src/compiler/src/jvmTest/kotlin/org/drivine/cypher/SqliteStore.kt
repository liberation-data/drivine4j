package org.drivine.cypher

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import org.drivine.cypher.sql.SqliteCypherCompiler
import org.drivine.cypher.store.ddl.SqliteDdl
import org.sqlite.Function
import java.sql.Connection
import java.sql.SQLException

/**
 * A SQLite store in memory, its tables made as the store's DDL makes them, with the module's host functions and
 * `drivine_cypher`, which carries out the procedure a statement that writes compiles to, as drivine4j's
 * `SqliteCypherFunction` does: for tests that run a statement that writes, and read back what it left.
 */
internal class SqliteStore(vectorIndexes: List<org.drivine.schema.VectorIndexSpec> = emptyList()) : AutoCloseable {
    private val connection: Connection = SqliteHost.connection().also { c ->
        c.createStatement().use { s -> SqliteDdl(GRAPH).ddl.forEach { s.execute(it.trimIndent()) } }
        Function.create(c, "drivine_cypher", Procedure(c))
        // drivine_similarity, which each library registers itself, for a vector search to compile against: no test reads a score yet.
        if (vectorIndexes.isNotEmpty()) Function.create(c, org.drivine.cypher.store.SqliteFunctions.SIMILARITY, object : Function() {
            override fun xFunc() = error("drivine_similarity isn't registered in the test store")
        }, 3, 0)
    }

    private val compiler = SqliteCypherCompiler(GRAPH).also { it.vectorIndexes = vectorIndexes }

    /**
     * What [cypher] gives, given [parameters]: its rows' first values as JSON text, or `fails` and the message; [typed] as a
     * library compiles it for its typed results, nodes and relationships tagged.
     */
    fun run(cypher: String, parameters: Map<String, Any?> = emptyMap(), typed: Boolean = false): String =
        runCatching { rows(cypher, parameters, typed).toString() }.getOrElse { e -> "fails: ${e.message}" }

    /** The rows [cypher] gives, given [parameters], each its first value as JSON text; it throws where the statement fails. */
    fun rows(cypher: String, parameters: Map<String, Any?> = emptyMap(), typed: Boolean = false): List<String> {
        val compiled = compiler.compile(cypher, parameters, typed)
        return connection.prepareStatement(compiled.sql).use { statement ->
            names(compiled.sql).forEachIndexed { i, name -> statement.setObject(i + 1, compiled.parameters[name]) }
            statement.executeQuery().use { r -> generateSequence { if (r.next()) r.getString(1) ?: "null" else null }.toList() }
        }
    }

    override fun close() = connection.close()

    /** The names of the parameters `$name` the SQL reads, in the order SQLite numbers them: each at its first, outside a quoted text. */
    private fun names(sql: String): List<String> {
        val names = linkedSetOf<String>()
        var i = 0
        while (i < sql.length) {
            val c = sql[i]
            if (c == '\'' || c == '"') {
                var end = i + 1
                while (end < sql.length) if (sql[end] != c) end++ else if (end + 1 < sql.length && sql[end + 1] == c) end += 2 else break
                i = end + 1
            } else if (c == '$') {
                var end = i + 1
                while (end < sql.length && (sql[end].isLetterOrDigit() || sql[end] == '_')) end++
                names += sql.substring(i + 1, end)
                i = end
            } else i++
        }
        return names.toList()
    }

    /** `drivine_cypher(steps, parameters)`, as drivine4j's `SqliteCypherFunction` carries it out, within a savepoint. */
    private class Procedure(private val connection: Connection) : Function() {
        override fun xFunc() {
            val steps = json.readTree(value_text(0))
            val variables = hashMapOf<String, Any?>("cy_params" to value_text(1))
            val rows = mutableListOf<Any?>()
            connection.createStatement().use { it.execute("SAVEPOINT drivine_cypher") }
            try {
                run(steps["steps"], variables, rows)
                connection.createStatement().use { it.execute("RELEASE drivine_cypher") }
            } catch (failure: Throwable) {
                connection.createStatement().use { it.execute("ROLLBACK TO drivine_cypher") }
                connection.createStatement().use { it.execute("RELEASE drivine_cypher") }
                throw failure
            }
            result(rows.joinToString(",", "[", "]") { it?.toString() ?: "null" })
        }

        private fun run(steps: JsonNode, variables: MutableMap<String, Any?>, rows: MutableList<Any?>) {
            for (step in steps) {
                when (val op = step["op"].asText()) {
                    "select" -> variables[step["variable"].asText()] = query(step, variables).firstOrNull()
                    "loop" -> query(step, variables).forEach { item ->
                        variables[step["record"].asText()] = item
                        run(step["body"], variables, rows)
                    }
                    "if" -> if ((query(step, variables).firstOrNull() as? Number)?.toInt() == 1) run(step["body"], variables, rows)
                    "raise" -> throw SQLException(step["message"].asText())
                    "execute" -> {
                        val into = step["variable"]?.takeUnless { it.isNull }?.asText()
                        if (into != null) variables[into] = query(step, variables).firstOrNull()
                        else connection.prepareStatement(step["sql"].asText()).use { s -> bind(s, step, variables); s.executeUpdate() }
                    }
                    "kept" -> variables[step["variable"].asText()] = Kept()
                    "keep" -> (variables[step["variable"].asText()] as Kept) += query(step, variables).firstOrNull()
                    "return" -> rows.addAll(query(step, variables))
                    else -> throw SQLException("drivine_cypher has no step $op.")
                }
            }
        }

        private fun bind(statement: java.sql.PreparedStatement, step: JsonNode, variables: Map<String, Any?>) =
            step["variables"].forEachIndexed { i, name -> statement.setObject(i + 1, variables[name.asText()].let { if (it is Kept) it.json() else it }) }

        private fun query(step: JsonNode, variables: Map<String, Any?>): List<Any?> = connection.prepareStatement(step["sql"].asText()).use { s ->
            bind(s, step, variables)
            s.executeQuery().use { r -> generateSequence { if (r.next()) r.getObject(1).let { if (it is Int) it.toLong() else it } else null }.toList() }
        }

        private class Kept : ArrayList<Any?>() {
            fun json() = joinToString(",", "[", "]") { it?.toString() ?: "null" }
        }
    }

    private companion object {
        const val GRAPH = "g"
        val json = ObjectMapper()
    }
}
