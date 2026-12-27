package org.drivine.cypher.spec

import org.drivine.cypher.spec.CypherSpec.Case
import org.drivine.cypher.spec.CypherSpec.Hold
import org.drivine.cypher.spec.CypherSpec.Step
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertDoesNotThrow
import org.junit.jupiter.api.assertThrows
import kotlin.test.assertContains
import kotlin.test.assertEquals

/**
 * The spec runner, with no store: a held step must still fail, by an assertion or as the store fails, and a hold must
 * name a case and steps the file has; `{$float: …}` is NaN or an infinity, told apart from null.
 */
class CypherSpecTest {

    private val nan = mapOf("\$float" to "NaN")
    private val infinities = listOf(mapOf("\$float" to "Infinity"), mapOf("\$float" to "-Infinity"))

    private fun spec(vararg steps: Step) = CypherSpec(file = "test.yaml", cases = listOf(Case("a case", steps = steps.toList())))

    private fun run(spec: CypherSpec, store: String, held: Map<String, List<Hold>> = emptyMap(), rows: (Step) -> List<Any?>) =
        spec.tests(store, before = {}, held = held, run = rows).single().executable.execute()

    private val step = Step(cypher = "RETURN 1", rows = listOf(1L))
    private val heldOnSql = mapOf("a case" to listOf(Hold("#1", listOf("sql"), listOf(1))))

    @Test
    fun `a held step that passes fails the case, naming the step and its issue`() {
        val failure = assertThrows<AssertionError> { run(spec(step), "postgres", heldOnSql) { listOf(1L) } }
        assertContains(failure.message!!, "test.yaml, a case: step 1 (#1) held on postgres, and passing")
    }

    @Test
    fun `a held step that gives other rows, or that the store fails, is held`() {
        run(spec(step), "postgres", heldOnSql) { listOf(2L) }
        run(spec(step), "oracle", heldOnSql) { throw IllegalStateException("ORA-00900") }
    }

    @Test
    fun `a held error step that fails otherwise is held`() {
        run(spec(Step(cypher = "RETURN 1", error = "Refused")), "postgres", heldOnSql) { throw IllegalStateException("Other") }
        run(spec(Step(cypher = "RETURN 1", error = "Refused")), "postgres", heldOnSql) { listOf(1L) }
    }

    @Test
    fun `a held step the runner crashes on is no hold`() {
        val unreadable = Step(cypher = "RETURN \$p", parameters = mapOf("p" to mapOf("\$float" to "nan?")), rows = listOf(1L))
        assertThrows<NumberFormatException> { run(spec(unreadable), "postgres", heldOnSql) { listOf(1L) } }
    }

    private val mayPass = mapOf("a case" to listOf(Hold("#1", listOf("sql"), listOf(1), mayPass = "the order depends on the store's ids")))

    @Test
    fun `a step that may pass where it is held is run, and neither its passing nor its failing fails the case`() {
        val ran = mutableListOf<String>()
        run(spec(step, Step(cypher = "RETURN 2", rows = listOf(2L))), "postgres", mayPass) { ran += it.cypher; listOf(ran.size.toLong()) }
        assertEquals(listOf("RETURN 1", "RETURN 2"), ran)
        run(spec(step), "postgres", mayPass) { listOf(2L) }
        run(spec(step), "oracle", mayPass) { throw IllegalStateException("ORA-00900") }
    }

    @Test
    fun `a step that may pass still fails its case where the runner crashes, or on a store it isn't held on`() {
        val unreadable = Step(cypher = "RETURN \$p", parameters = mapOf("p" to mapOf("\$float" to "nan?")), rows = listOf(1L))
        assertThrows<NumberFormatException> { run(spec(unreadable), "postgres", mayPass) { listOf(1L) } }
        assertThrows<AssertionError> { run(spec(step), "neo4j", mayPass) { listOf(2L) } }
    }

    @Test
    fun `a skipped step is not run, nor any step after it on that store`() {
        val skipped = mapOf("a case" to listOf(Hold("#1", listOf("sql"), listOf(2), skip = true)))
        val ran = mutableListOf<String>()
        run(spec(step, Step(cypher = "RETURN 2"), Step(cypher = "RETURN 3")), "postgres", skipped) { ran += it.cypher; listOf(1L) }
        assertEquals(listOf("RETURN 1"), ran)
        ran.clear()
        run(spec(step, Step(cypher = "RETURN 2"), Step(cypher = "RETURN 3")), "neo4j", skipped) { ran += it.cypher; listOf(1L) }
        assertEquals(listOf("RETURN 1", "RETURN 2", "RETURN 3"), ran)
    }

    @Test
    fun `a skip wins over another hold of the step, and a passing hold before it is still reported`() {
        val held = mapOf("a case" to listOf(Hold("#1", listOf("sql")), Hold("#2", listOf("postgres"), listOf(2), skip = true)))
        val ran = mutableListOf<String>()
        val failure = assertThrows<AssertionError> {
            run(spec(step, Step(cypher = "RETURN 2"), Step(cypher = "RETURN 3")), "postgres", held) { ran += it.cypher; listOf(1L) }
        }
        assertEquals(listOf("RETURN 1"), ran)
        assertContains(failure.message!!, "step 1 (#1) held on postgres, and passing")
    }

    @Test
    fun `unordered rows, and unordered lists, of a text and a number written alike compare equal in either order`() {
        // queries.yaml's two :Code nodes hold the text '7' and the integer 7, both written 7: the order the store gives them
        // in depends on its history, and each must pass (#1024).
        val rows = Step(cypher = "MATCH (c:Code) RETURN c.code", unordered = true, rows = listOf(listOf("7", true), listOf(7L, true)))
        run(spec(rows), "neo4j") { listOf(listOf("7", true), listOf(7L, true)) }
        run(spec(rows), "neo4j") { listOf(listOf(7L, true), listOf("7", true)) }
        assertThrows<AssertionError> { run(spec(rows), "neo4j") { listOf(listOf(7L, true), listOf(7L, true)) } }

        val lists = Step(cypher = "RETURN [7, '7', null, 'null', true, 'true']", unorderedLists = true, rows = listOf(listOf(7L, "7", null, "null", true, "true")))
        run(spec(lists), "neo4j") { listOf(listOf("true", true, "null", null, "7", 7L)) }
        assertThrows<AssertionError> { run(spec(lists), "neo4j") { listOf(listOf("true", "true", "null", null, "7", 7L)) } }

        val maps = Step(cypher = "MATCH (c:Code) RETURN {code: c.code}", unordered = true, keyOrder = true, rows = listOf(mapOf("code" to "7"), mapOf("code" to 7L)))
        run(spec(maps), "neo4j") { listOf(mapOf("code" to 7L), mapOf("code" to "7")) }
    }

    @Test
    fun `a step is held only on the stores its hold names`() {
        assertThrows<AssertionError> { run(spec(step), "neo4j", heldOnSql) { listOf(2L) } }
    }

    @Test
    fun `a hold naming a step or a case the file has not fails at once`() {
        val past = assertThrows<IllegalArgumentException> {
            spec(step).tests("postgres", before = {}, held = mapOf("a case" to listOf(Hold("#1", listOf("sql"), listOf(1, 2))))) { listOf(1L) }
        }
        assertContains(past.message!!, "test.yaml, a case has no step [2] to hold: it has 1")
        val missing = assertThrows<IllegalArgumentException> {
            spec(step).tests("postgres", before = {}, held = mapOf("another case" to listOf(Hold("#1", listOf("sql"))))) { listOf(1L) }
        }
        assertContains(missing.message!!, "test.yaml has no case \"another case\" to hold")
    }

    @Test
    fun `a hold on a step that runs on none of the hold's stores fails at once`() {
        val sqlOnly = Step(cypher = "RETURN 1", only = listOf("sql"), rows = listOf(1L))
        val failure = assertThrows<IllegalArgumentException> {
            spec(sqlOnly).tests("postgres", before = {}, held = mapOf("a case" to listOf(Hold("#1", listOf("neo4j"), listOf(1))))) { listOf(1L) }
        }
        assertContains(failure.message!!, "test.yaml, a case holds step [1] on [neo4j], where it doesn't run")
        val graphOnly = Step(cypher = "RETURN 1", except = listOf("sql"), rows = listOf(1L))
        assertThrows<IllegalArgumentException> {
            spec(graphOnly).tests("neo4j", before = {}, held = mapOf("a case" to listOf(Hold("#1", listOf("sql"))))) { listOf(1L) }
        }
        assertDoesNotThrow { spec(sqlOnly).tests("neo4j", before = {}, held = heldOnSql) { listOf(1L) } }
    }

    @Test
    fun `the holds here name cases and steps the spec has`() {
        listOf("queries.yaml", "writes.yaml", "temporal.yaml", "refusals.yaml", "results.yaml").forEach { file ->
            assertDoesNotThrow { CypherSpec.load(file).tests("postgres", before = {}) { emptyList() } }
        }
    }

    @Test
    fun `{$float} is NaN or an infinity, in parameters and rows, and is not null`() {
        val floats = Step(cypher = "RETURN \$p", parameters = mapOf("p" to listOf(nan) + infinities), rows = listOf(listOf(nan) + infinities))
        var bound: Any? = null
        run(spec(floats), "neo4j") { bound = it.parameters["p"]; listOf(bound) }
        assertContains(listOf(listOf(Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY)), bound)
        assertThrows<AssertionError> { run(spec(floats), "neo4j") { listOf(listOf(null, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY)) } }
        assertThrows<AssertionError> { run(spec(floats), "neo4j") { listOf(listOf(Double.NaN, Double.NEGATIVE_INFINITY, Double.POSITIVE_INFINITY)) } }
        assertThrows<AssertionError> { run(spec(floats), "neo4j") { listOf(listOf("NaN", Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY)) } }
    }
}
