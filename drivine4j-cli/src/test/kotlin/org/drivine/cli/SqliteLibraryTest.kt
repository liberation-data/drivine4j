package org.drivine.cli

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.DisabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayInputStream
import java.io.File
import java.nio.file.Files
import java.util.Properties
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** SQLite's native library, cached by the CLI's version and sqlite-jdbc's, so a run loads the same file each time (#946). */
class SqliteLibraryTest {

    private val home = File("/home/someone")

    @Test
    fun `macOS caches in the home's Library Caches`() {
        assertEquals(File("/home/someone/Library/Caches/drivine/9.1.0"), SqliteLibrary.cacheDir("Mac OS X", emptyMap(), home, "9.1.0"))
        // XDG_CACHE_HOME is Linux's, not macOS's.
        assertEquals(
            File("/home/someone/Library/Caches/drivine/9.1.0"),
            SqliteLibrary.cacheDir("Mac OS X", mapOf("XDG_CACHE_HOME" to "/xdg"), home, "9.1.0"),
        )
    }

    @Test
    fun `Linux caches in XDG_CACHE_HOME, or the home's cache where that isn't set or isn't absolute`() {
        assertEquals(File("/xdg/drivine/9.1.0"), SqliteLibrary.cacheDir("Linux", mapOf("XDG_CACHE_HOME" to "/xdg"), home, "9.1.0"))
        assertEquals(File("/home/someone/.cache/drivine/9.1.0"), SqliteLibrary.cacheDir("Linux", emptyMap(), home, "9.1.0"))
        assertEquals(File("/home/someone/.cache/drivine/9.1.0"), SqliteLibrary.cacheDir("Linux", mapOf("XDG_CACHE_HOME" to ""), home, "9.1.0"))
        assertEquals(File("/home/someone/.cache/drivine/9.1.0"), SqliteLibrary.cacheDir("Linux", mapOf("XDG_CACHE_HOME" to "relative"), home, "9.1.0"))
    }

    @Test
    fun `Windows caches in LOCALAPPDATA, or the home's AppData Local`() {
        val local = File("/appdata/local").absoluteFile
        assertEquals(File(local, "drivine/9.1.0"), SqliteLibrary.cacheDir("Windows 11", mapOf("LOCALAPPDATA" to local.path), home, "9.1.0"))
        assertEquals(File("/home/someone/AppData/Local/drivine/9.1.0"), SqliteLibrary.cacheDir("Windows 11", emptyMap(), home, "9.1.0"))
    }

    @Test
    fun `with no home and nothing in the environment there is no cache`() {
        assertNull(SqliteLibrary.cacheDir("Mac OS X", emptyMap(), null, "9.1.0"))
        assertNull(SqliteLibrary.cacheDir("Linux", emptyMap(), null, "9.1.0"))
        assertNull(SqliteLibrary.cacheDir("Windows 11", emptyMap(), null, "9.1.0"))
    }

    @Test
    fun `the library is kept under sqlite-jdbc's version, so another sqlite-jdbc's isn't loaded`() {
        val cache = File("/home/someone/.cache/drivine/9.1.0")
        assertEquals(File(cache, "sqlite-jdbc-3.53.2.1"), SqliteLibrary.libraryDir(cache, "3.53.2.1"))
        assertNotEquals(SqliteLibrary.libraryDir(cache, "3.53.2.1"), SqliteLibrary.libraryDir(cache, "3.53.2.2"))
        // The version sqlite-jdbc gives is its own, read from its jar, or from the image, where it's read as it's built.
        assertNotEquals("unknown", org.sqlite.SQLiteJDBCLoader.getVersion())
    }

    @Test
    @DisabledOnOs(OS.WINDOWS)
    fun `a home whose cache is a symlink to a directory is cached through it`(@TempDir tmp: File) {
        val real = File(tmp, "real").also { it.mkdirs() }
        val home = File(tmp, "home").also { it.mkdirs() }
        Files.createSymbolicLink(File(home, ".cache").toPath(), real.toPath())
        val dir = SqliteLibrary.cacheDir("Linux", emptyMap(), home, "9.1.0")!!
        assertTrue(SqliteLibrary.prepare(dir, resource(LIBRARY), Properties()))
        assertContentEquals(LIBRARY, File(real, "drivine/9.1.0/$NAME").readBytes())
    }

    @Test
    fun `the first run writes the library, and points sqlite-jdbc at it`(@TempDir tmp: File) {
        val dir = File(tmp, "cache/drivine/9.1.0")
        val properties = Properties()
        assertTrue(SqliteLibrary.prepare(dir, resource(LIBRARY), properties))
        assertContentEquals(LIBRARY, File(dir, NAME).readBytes())
        assertEquals(dir.absolutePath, properties.getProperty(SqliteLibrary.PATH))
        assertEquals(NAME, properties.getProperty(SqliteLibrary.NAME))
        // Only the library: the temp file it was written to is renamed, not left behind.
        assertEquals(listOf(NAME), dir.list()!!.toList())
    }

    @Test
    fun `a later run reuses the library it finds, without writing it again`(@TempDir tmp: File) {
        val dir = File(tmp, "drivine/9.1.0")
        assertTrue(SqliteLibrary.prepare(dir, resource(LIBRARY), Properties()))
        val file = File(dir, NAME)
        file.setLastModified(1_000_000_000_000)
        var opened = 0
        val properties = Properties()
        assertTrue(SqliteLibrary.prepare(dir, SqliteLibrary.Resource(NAME, LIBRARY.size.toLong()) { opened++; ByteArrayInputStream(LIBRARY) }, properties))
        assertEquals(0, opened)
        assertEquals(1_000_000_000_000, file.lastModified())
        assertEquals(dir.absolutePath, properties.getProperty(SqliteLibrary.PATH))
    }

    @Test
    fun `a library of another size, as another build's, is written again`(@TempDir tmp: File) {
        val dir = File(tmp, "drivine/9.1.0").also { it.mkdirs() }
        File(dir, NAME).writeBytes(byteArrayOf(1, 2, 3))
        assertTrue(SqliteLibrary.prepare(dir, resource(LIBRARY), Properties()))
        assertContentEquals(LIBRARY, File(dir, NAME).readBytes())
    }

    @Test
    fun `a cache that can't be written leaves sqlite-jdbc to write its library out itself`(@TempDir tmp: File) {
        // A file where the cache's directory would be: nothing can be made under it, whoever runs the test.
        val blocked = File(tmp, "drivine").also { it.writeText("not a directory") }
        val properties = Properties()
        assertFalse(SqliteLibrary.prepare(File(blocked, "9.1.0"), resource(LIBRARY), properties))
        assertNull(properties.getProperty(SqliteLibrary.PATH))
        assertNull(properties.getProperty(SqliteLibrary.NAME))
    }

    @Test
    fun `a resource that ends short leaves nothing in the cache, and nothing set`(@TempDir tmp: File) {
        val dir = File(tmp, "drivine/9.1.0")
        val properties = Properties()
        assertFalse(SqliteLibrary.prepare(dir, SqliteLibrary.Resource(NAME, LIBRARY.size + 1L) { ByteArrayInputStream(LIBRARY) }, properties))
        assertEquals(emptyList(), dir.list()!!.toList())
        assertNull(properties.getProperty(SqliteLibrary.PATH))
    }

    @Test
    fun `a library path the user set is kept`(@TempDir tmp: File) {
        val dir = File(tmp, "drivine/9.1.0")
        val properties = Properties().apply { setProperty(SqliteLibrary.PATH, "/opt/sqlite") }
        assertFalse(SqliteLibrary.prepare(dir, resource(LIBRARY), properties))
        assertEquals("/opt/sqlite", properties.getProperty(SqliteLibrary.PATH))
        assertNull(properties.getProperty(SqliteLibrary.NAME))
        assertFalse(dir.exists())
    }

    @Test
    fun `this platform's library is found where sqlite-jdbc keeps it`() {
        // As the CLI asks for it: the name and path are sqlite-jdbc's own, so a library it has is one the cache can hold.
        val name = org.sqlite.util.LibraryLoaderUtil.getNativeLibName()
        val path = "${org.sqlite.util.LibraryLoaderUtil.getNativeLibResourcePath()}/$name"
        assertTrue(org.sqlite.SQLiteJDBCLoader::class.java.getResource(path) != null, "no $path")
    }

    private fun resource(bytes: ByteArray) = SqliteLibrary.Resource(NAME, bytes.size.toLong()) { ByteArrayInputStream(bytes) }

    private companion object {
        const val NAME = "libsqlitejdbc.dylib"
        val LIBRARY = ByteArray(4096) { (it % 251).toByte() }
    }
}
