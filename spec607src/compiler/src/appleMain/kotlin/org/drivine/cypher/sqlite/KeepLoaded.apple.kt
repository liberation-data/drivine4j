@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package org.drivine.cypher.sqlite

import kotlinx.cinterop.COpaquePointer
import kotlinx.cinterop.alloc
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.toKString
import platform.posix.Dl_info
import platform.posix.RTLD_NOW
import platform.posix.dladdr
import platform.posix.dlopen

/**
 * The library's own path, found by [dladdr] of an address in it, opened once more with RTLD_NODELETE, so no dlclose
 * unmaps it; the handle is never closed.
 */
internal actual fun pin(entry: COpaquePointer): Boolean = memScoped {
    val info = alloc<Dl_info>()
    if (dladdr(entry, info.ptr) == 0) return false
    val path = info.dli_fname?.toKString() ?: return false
    dlopen(path, RTLD_NOW or RTLD_NODELETE) != null
}

/** dlfcn.h's RTLD_NODELETE on Apple's platforms. */
private const val RTLD_NODELETE = 0x80
