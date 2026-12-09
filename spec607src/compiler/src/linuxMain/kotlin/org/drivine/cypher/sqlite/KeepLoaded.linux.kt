@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package org.drivine.cypher.sqlite

import kotlinx.cinterop.COpaquePointer

/**
 * Nothing to take: on Linux the library is linked with `-z nodelete` (build.gradle.kts), so no dlclose unmaps it.
 * Kotlin/Native's posix doesn't name dladdr, the GNU extension the macOS way finds the library's path by.
 */
internal actual fun pin(entry: COpaquePointer): Boolean = true
