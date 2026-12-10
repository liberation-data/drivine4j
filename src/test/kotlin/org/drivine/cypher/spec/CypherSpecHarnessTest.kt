package org.drivine.cypher.spec

import org.drivine.cypher.spec.CypherSpec.Hold
import org.drivine.sqlite.SqliteTestDatabase
import org.junit.jupiter.api.DynamicContainer
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestFactory
import org.junit.jupiter.api.assertThrows
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The harness a store of any kind is held to the spec by (#975), run as one would run it, on SQLite, which needs no
 * container: each file a container of its cases, the steps chosen for the store it is told, and a store's own holds named.
 */
class CypherSpecHarnessTest {

    private val manager = SqliteTestDatabase.graphManager("spec_harness")

    private fun harness(store: String = "sqlite", holds: Map<String, Map<String, List<Hold>>> = emptyMap()) = CypherSpecHarness(
        manager, store, holds, clear = { SqliteTestDatabase.clear(manager) }, seed = { SqliteTestDatabase.seed(manager, it) },
    )

    /** Every case of every file a store of any kind is held to passes on SQLite through the harness, as through drivine4j's own runners. */
    @TestFactory
    fun `each file any store can be held to, on SQLite`() = harness().tests()

    @Test
    fun `each file is a container of its cases`() {
        val containers = harness().tests().map { it as DynamicContainer }
        assertEquals(CypherSpecHarness.FILES, containers.map { it.displayName })
        val queries = CypherSpec.load("queries.yaml")
        assertEquals(queries.cases.map { it.name }, containers.first().children.map { (it as DynamicTest).displayName }.toList())
    }

    @Test
    fun `a store's own hold that names a case or a file the run hasn't fails at once`() {
        val missingCase = assertThrows<IllegalArgumentException> {
            harness(holds = mapOf("writes.yaml" to mapOf("no such case" to listOf(Hold("a capability the store lacks", on = listOf("sqlite")))))).tests()
        }
        assertContains(missingCase.message!!, "writes.yaml has no case \"no such case\" to hold")
        val missingFile = assertThrows<IllegalArgumentException> {
            harness(holds = mapOf("refusals.yaml" to emptyMap())).tests()
        }
        assertContains(missingFile.message!!, "refusals.yaml")
        assertThrows<IllegalArgumentException> { harness().tests(listOf("store.yaml")) }
        val case = CypherSpec.load("writes.yaml").cases.first()
        val missingStep = assertThrows<IllegalArgumentException> {
            harness(holds = mapOf("writes.yaml" to mapOf(case.name to listOf(Hold("x", on = listOf("sqlite"), steps = listOf(case.steps.size + 1)))))).tests()
        }
        assertContains(missingStep.message!!, "has no step [${case.steps.size + 1}] to hold")
    }

    @Test
    fun `a store's own hold on a case drivine4j holds too adds to drivine4j's, not replaces it`() {
        // drivine4j skips this case on Oracle; a hold of the store's own on its first step leaves that skip in place, so nothing
        // runs, where the step, run, would pass on SQLite and fail the case as held and passing.
        val name = "collect skips nulls"
        val tests = harness(store = "oracle", holds = mapOf("queries.yaml" to mapOf(name to listOf(Hold("x", on = listOf("oracle"), steps = listOf(1))))))
            .tests(listOf("queries.yaml"))
        (tests.single() as DynamicContainer).children.toList().map { it as DynamicTest }.first { it.displayName == name }.executable.execute()
    }

    @Test
    fun `a skipped case is not run, and a held step that passes says so`() {
        val queries = CypherSpec.load("queries.yaml")
        val first = queries.cases.first { case -> case.steps.first().runsOn("sqlite") && case.steps.first().rows != null }
        val skipped = harness(holds = mapOf("queries.yaml" to mapOf(first.name to listOf(Hold("not yet", on = listOf("sqlite"), steps = listOf(1), skip = true))))).tests(listOf("queries.yaml"))
        (skipped.single() as DynamicContainer).children.toList().map { it as DynamicTest }.first { it.displayName == first.name }.executable.execute()
        val held = harness(holds = mapOf("queries.yaml" to mapOf(first.name to listOf(Hold("not yet", on = listOf("sqlite"), steps = listOf(1)))))).tests(listOf("queries.yaml"))
        val failure = assertThrows<AssertionError> {
            (held.single() as DynamicContainer).children.toList().map { it as DynamicTest }.first { it.displayName == first.name }.executable.execute()
        }
        assertTrue(failure.message!!.contains("step 1 (not yet) held on sqlite, and passing"), failure.message)
    }

    @Test
    fun `a harness made for a provider clears and seeds as statements, by default`() {
        val provider = SqliteTestDatabase.connections(manager)
        val tests = CypherSpecHarness(provider, "sqlite").tests(listOf("queries.yaml", "results.yaml"))
        // The first case of each file, which starts from the file's graph: written by the default seed after the default clear.
        tests.forEach { file ->
            val case = (file as DynamicContainer).children.toList().map { it as DynamicTest }.first { test ->
                CypherSpec.load(file.displayName).cases.first { it.name == test.displayName }.steps.first().runsOn("sqlite")
            }
            case.executable.execute()
        }
    }
}
