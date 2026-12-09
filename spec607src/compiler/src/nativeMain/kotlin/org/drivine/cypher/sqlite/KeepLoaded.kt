@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package org.drivine.cypher.sqlite

import kotlinx.cinterop.COpaquePointer
import kotlin.concurrent.AtomicInt

/**
 * Keeps the library in the process once its runtime has started (drivine-cypher-spec#351). SQLite closes an
 * extension's library with the last connection that loaded it, but the Kotlin/Native runtime's own threads, the
 * collector's, run the library's code from its first load on: unmapped under them, the process faults. So on its first
 * init the library takes a handle on itself that it never gives back, and SQLite's loads and closes after that only move
 * a count. [entry] is an address in the library, by which the platform finds it. Where that fails, the library loads as
 * it did, so a host that holds it open itself (drivine-python's ctypes handle) still works.
 */
internal object KeepLoaded {
    private val kept = AtomicInt(0)

    fun once(entry: COpaquePointer?) {
        if (entry == null || !kept.compareAndSet(0, 1)) return
        pin(entry)
    }
}

/** Takes a handle on the library holding [entry] that is never closed: true where the platform gave one. */
internal expect fun pin(entry: COpaquePointer): Boolean
