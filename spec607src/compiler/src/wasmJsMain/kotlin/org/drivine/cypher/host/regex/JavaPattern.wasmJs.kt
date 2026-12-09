package org.drivine.cypher.host.regex

/** kotlin.text.Regex, the stdlib's own engine and not JavaScript's RegExp, the pattern rewritten to match as Java's does: see [HarmonyRewrite]. */
internal actual fun compileJavaPattern(expression: String): JavaPattern = HarmonyPattern(expression)

/** None: wasm runs one thread. */
internal actual class PatternLock actual constructor() {
    actual fun <T> locked(block: () -> T): T = block()
}

/**
 * [run] called, and 1 where it overflowed the JavaScript stack (a `RangeError` on V8 and JavaScriptCore, an `InternalError` on
 * SpiderMonkey, Firefox's), 0 where it returned: wasm's overflow unwinds its frames as a JavaScript exception, which no
 * Kotlin code catches, so it is caught here.
 */
@JsFun("(run) => { try { run(); return 0; } catch (e) { if (e instanceof RangeError || e?.name === 'InternalError') return 1; throw e; } }")
private external fun overflowed(run: () -> Unit): Int

internal actual fun <T> withinStack(block: () -> T): T {
    var result: Result<T>? = null
    // A Kotlin throwable is kept and thrown again past the JavaScript, not thrown through it.
    if (overflowed { result = runCatching(block) } == 1) throw StackRoomException()
    return result!!.getOrThrow()
}

/** None checked: [withinStack] catches wasm's overflow. */
internal actual fun stackLow(): Long = 0

internal actual fun stackHere(): Long = 0

internal actual fun stackBytesPerNode(): Long = 0
