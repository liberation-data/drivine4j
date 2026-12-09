package org.drivine.cypher.host.regex

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/**
 * On Kotlin/Wasm a match that overflows the JavaScript stack, which no Kotlin code catches, fails by name as on Kotlin/Native,
 * at the stack the host gives, and the module answers on after it (drivine-cypher-spec#320).
 */
class WasmStackTest {

    @Test
    fun `a group repeated past the stack is refused by name, and the module answers after it`() {
        // Past the 4 MB the tests give Node (build.gradle.kts), as past any stack a host gives.
        val failure = assertFailsWith<StackRoomException> { JavaPatterns.of("(a|b)*").find("ab".repeat(500_000)) }
        assertEquals(true, failure.message!!.startsWith("the regular expression takes more of this thread's stack"))
        assertFailsWith<StackRoomException> { JavaPatterns.of("(a|b)*").count("ab".repeat(500_000)) }
        assertFailsWith<StackRoomException> { JavaPatterns.of("(a|b)*").replaceAll("ab".repeat(500_000), "x") }
        assertEquals("ab", JavaPatterns.of("(a|b)*").find("ab")!![0])
        assertEquals(listOf("aBaB", "B"), JavaPatterns.of("^(aB)+\\z").find("aBaB")!!.let { listOf(it[0], it[1]?.takeLast(1)) })
    }

    @Test
    fun `a group repeated 2,500 times is matched where the stack holds it`() {
        assertEquals(10_000, JavaPatterns.of("^(aB)+\\z").find("aB".repeat(5_000))!![0]!!.length)
    }

    @Test
    fun `groups nested past the stack are refused by name as they compile, and nothing is kept of them`() {
        val nested = "(".repeat(100_000) + "a" + ")".repeat(100_000)
        val kept = JavaPatterns.size
        assertFailsWith<StackRoomException> { JavaPatterns.of(nested) }
        assertEquals(kept, JavaPatterns.size)
        assertEquals("a", JavaPatterns.of("(a)").find("a")!![1])
    }

    @Test
    fun `a path past the stack, repeating no group, is refused by name as it matches`() {
        // Compiled within the 4 MB (from some 70,000 it isn't), and matched past it.
        val long = JavaPatterns.compile("a?".repeat(40_000))
        assertFailsWith<StackRoomException> { long.find("a") }
        assertEquals(listOf<String?>(""), JavaPatterns.of("a?".repeat(400)).find("b"))
    }

    @Test
    fun `a Kotlin failure within the match is thrown as itself`() {
        assertFailsWith<IndexOutOfBoundsException> { JavaPatterns.of("(a)").replaceAll("a", "$2") }
    }
}
