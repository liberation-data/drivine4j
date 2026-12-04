package org.drivine.cli

import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.Properties

/**
 * SQLite's native library, kept in a cache directory of the CLI's version and sqlite-jdbc's, so that a run loads the same
 * file each time (#946).
 *
 * sqlite-jdbc otherwise writes its library out of its jar, or out of the native image, which holds it as a resource,
 * into a file of a new name in the temp directory on each run, and loads that. On macOS a library file the system hasn't
 * seen before is checked before it loads, which cost about 200 ms of each run, and its writing and checksum some more.
 * sqlite-jdbc loads from `org.sqlite.lib.path` first where that names a directory holding the library, so the CLI sets
 * it, and `org.sqlite.lib.name`, to the cache, having written the library there once.
 *
 * Nothing here fails a run: a cache that can't be written leaves the properties unset, and sqlite-jdbc writes its library
 * out as before. A library in the cache that doesn't load is passed over by sqlite-jdbc, which then does the same.
 */
internal object SqliteLibrary {

    const val PATH = "org.sqlite.lib.path"
    const val NAME = "org.sqlite.lib.name"

    /** The library as sqlite-jdbc holds it for this platform: its file name, its size, and its bytes. */
    class Resource(val name: String, val size: Long, val open: () -> InputStream)

    /**
     * Points sqlite-jdbc at the cached library, given the process's [env] and [home], before the first SQLite store opens.
     * Does nothing where a library path is set already, as a user may set one (`-Dorg.sqlite.lib.path=…`).
     */
    fun use(env: Map<String, String>, home: File?) {
        if (System.getProperty(PATH) != null) return
        try {
            val cache = cacheDir(System.getProperty("os.name").orEmpty(), env, home, Cli.VERSION)
            prepare(cache?.let { libraryDir(it, org.sqlite.SQLiteJDBCLoader.getVersion()) }, resource(), System.getProperties())
        } catch (e: Exception) {
            // sqlite-jdbc writes its library out itself, as without the cache.
        } catch (e: LinkageError) {
            // No sqlite-jdbc on the classpath: the store refuses to open, and says why, as without the cache.
        }
    }

    /**
     * The cache's directory for [version]: `~/Library/Caches/drivine/<version>` on macOS, `%LOCALAPPDATA%\drivine\<version>`
     * on Windows, and elsewhere `$XDG_CACHE_HOME/drivine/<version>`, or `~/.cache/drivine/<version>` where that isn't set
     * or isn't absolute, as the XDG spec says. Null where there's no home to put it in.
     */
    fun cacheDir(osName: String, env: Map<String, String>, home: File?, version: String): File? {
        val os = osName.lowercase()
        val base = when {
            os.startsWith("mac") || os.startsWith("darwin") -> home?.let { File(it, "Library/Caches") }
            os.startsWith("windows") ->
                env["LOCALAPPDATA"]?.ifEmpty { null }?.let(::File)?.takeIf { it.isAbsolute } ?: home?.let { File(it, "AppData/Local") }
            else -> env["XDG_CACHE_HOME"]?.ifEmpty { null }?.let(::File)?.takeIf { it.isAbsolute } ?: home?.let { File(it, ".cache") }
        }
        return base?.let { File(File(it, "drivine"), version) }
    }

    /**
     * The directory in [cache] that holds the library of sqlite-jdbc's [version], so a build of the CLI's version on another
     * sqlite-jdbc, whose library may be of the same size but not the same, as a build from source between releases, loads
     * its own: a library of another sqlite-jdbc fails at its first call, not as it loads, where sqlite-jdbc would pass it over.
     */
    fun libraryDir(cache: File, version: String): File = File(cache, "sqlite-jdbc-$version")

    /**
     * Writes [resource] into [dir] where it isn't there or its size differs, and sets [properties]' library path and name
     * to it. Whether it did: nothing is set where [dir] or [resource] is null, a library path is set already, or the file
     * can't be written. The file is written to a temp file in [dir] and renamed, so a run that reads it meanwhile, or
     * writes it too, sees either the whole of one or none.
     */
    fun prepare(dir: File?, resource: Resource?, properties: Properties): Boolean {
        if (dir == null || resource == null || properties.getProperty(PATH) != null) return false
        val file = File(dir, resource.name)
        try {
            if (!file.isFile || file.length() != resource.size) write(dir, file, resource)
        } catch (e: IOException) {
            return false
        } catch (e: SecurityException) {
            return false
        }
        properties.setProperty(PATH, dir.absolutePath)
        properties.setProperty(NAME, resource.name)
        return true
    }

    private fun write(dir: File, file: File, resource: Resource) {
        Files.createDirectories(dir.toPath())
        val temp = Files.createTempFile(dir.toPath(), ".${resource.name}.", ".tmp")
        try {
            resource.open().use { Files.copy(it, temp, StandardCopyOption.REPLACE_EXISTING) }
            if (Files.size(temp) != resource.size) throw IOException("The library's resource gave ${Files.size(temp)} bytes, not ${resource.size}")
            Files.move(temp, file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally {
            Files.deleteIfExists(temp)
        }
    }

    /**
     * The library sqlite-jdbc holds for this platform, at the path it gives (`/org/sqlite/native/<OS>/<arch>/`), with the
     * name it gives (`libsqlitejdbc.dylib`, `libsqlitejdbc.so`, `sqlitejdbc.dll`): in its jar on the JVM, and in the
     * native image as the resource its own feature adds there for the platform the binary is built on. Null where there
     * is none, as on a platform sqlite-jdbc has no library for.
     */
    private fun resource(): Resource? {
        val name = org.sqlite.util.LibraryLoaderUtil.getNativeLibName()
        val path = "${org.sqlite.util.LibraryLoaderUtil.getNativeLibResourcePath()}/$name"
        val loader = org.sqlite.SQLiteJDBCLoader::class.java
        val url = loader.getResource(path) ?: return null
        val size = url.openConnection().contentLengthLong.takeIf { it >= 0 }
            ?: url.openStream().use { stream -> stream.transferTo(java.io.OutputStream.nullOutputStream()) }
        return Resource(name, size) { loader.getResourceAsStream(path) ?: throw IOException("No resource $path") }
    }
}
