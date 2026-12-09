@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package org.drivine.cypher.sqlite

import kotlinx.cinterop.COpaquePointer
import kotlinx.cinterop.alloc
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.convert
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.sizeOf
import kotlinx.cinterop.toKString
import platform.windows.GET_MODULE_HANDLE_EX_FLAG_PIN
import platform.windows.GetModuleFileNameW
import platform.windows.GetModuleHandleExW
import platform.windows.HMODULEVar
import platform.windows.MEMORY_BASIC_INFORMATION
import platform.windows.VirtualQuery
import platform.windows.WCHARVar

/**
 * The DLL holding [entry], pinned: GET_MODULE_HANDLE_EX_FLAG_PIN keeps it loaded until the process ends, whatever
 * FreeLibrary is called after. The DLL is found by its path, as Kotlin/Native gives GetModuleHandleExW's module a
 * string, not an address (GET_MODULE_HANDLE_EX_FLAG_FROM_ADDRESS's): [entry]'s allocation base is the DLL's handle, and
 * GetModuleFileNameW names it.
 */
internal actual fun pin(entry: COpaquePointer): Boolean = memScoped {
    val region = alloc<MEMORY_BASIC_INFORMATION>()
    if (VirtualQuery(entry, region.ptr, sizeOf<MEMORY_BASIC_INFORMATION>().convert()) == 0uL) return false
    val base = region.AllocationBase ?: return false
    val path = allocArray<WCHARVar>(PATH_CHARS)
    val length = GetModuleFileNameW(base.reinterpret(), path, PATH_CHARS.convert())
    if (length == 0u || length >= PATH_CHARS.toUInt()) return false
    GetModuleHandleExW(GET_MODULE_HANDLE_EX_FLAG_PIN.toUInt(), path.toKString(), alloc<HMODULEVar>().ptr) != 0
}

/** The longest path Windows gives, in UTF-16 code units, with its terminator. */
private const val PATH_CHARS = 32_768
