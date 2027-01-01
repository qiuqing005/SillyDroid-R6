package com.jm.sillydroid.core.common

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Environment
import java.io.Closeable
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.util.UUID

/** Only the server's --dataRoot is movable. Never run the shell or server plugins from shared storage. */
class UserDataStorage(
    val privateRoot: File,
    private val primary: File,
    private val canUseSharedFiles: () -> Boolean = { true }
) {
    val original = File(privateRoot, "server/data")
    private val selection = File(privateRoot, "user-storage-v1")
    private val previous = File(privateRoot, "user-storage-before-reset-v1")

    data class Location(val directory: File, val id: String?, val shared: Boolean)

    fun selected(): Location {
        if (Files.notExists(selection.toPath(), NOFOLLOW_LINKS)) return Location(original, null, false)
        return readLocation(selection)
    }

    fun beforeReset(): Location? {
        if (!Files.notExists(selection.toPath(), NOFOLLOW_LINKS)) return null
        return runCatching { readLocation(previous) }.getOrNull()
    }

    private fun readLocation(file: File): Location {
        check(Files.isRegularFile(file.toPath(), NOFOLLOW_LINKS) && file.length() in 1..8192) {
            "数据位置记录损坏，请切回原始私有目录。"
        }
        val state = file.readLines()
        check(state.size == 2 && UUID.fromString(state[0]).toString() == state[0]) { "数据位置记录损坏，请切回原始私有目录。" }
        return if (state[1] == "private") privateCopy(state[0])
        else Location(sharedDirectory(state[1]), state[0], true)
    }

    fun sharedDirectory(documentId: String): File {
        val parts = documentId.removePrefix("primary:").split('/')
        require(documentId.startsWith("primary:") && !parts.first().equals("Android", ignoreCase = true) &&
            parts.none { it.isBlank() || it == "." || it == ".." || it.any { ch -> ch.isISOControl() || ch in "\\:" } }
        ) { "请选择手机内部共享存储中的普通文件夹，不能选择根目录、Android、云盘或其他应用目录。" }
        return File(File(primary, parts.joinToString("/")), "SillyDroid/data")
    }

    fun destination(path: String?): Location {
        val id = UUID.randomUUID().toString()
        if (path == null) return privateCopy(id)
        val directory = File(path)
        checkSharedPath(directory)
        return Location(directory, id, true)
    }

    fun checkSharedPath(directory: File) {
        check(canUseSharedFiles()) { "系统未允许直接读写共享文件，请检查文件权限或继续使用私有目录。" }
        require(directory == sharedDirectory(documentId(directory)) && isDirect(directory, primary)) {
            "所选共享目录不是可用的本机路径。"
        }
    }

    fun isInSharedData(documentId: String, active: File): Boolean {
        if (!active.toPath().startsWith(primary.toPath()) || !documentId.startsWith("primary:")) return false
        val file = File(primary, documentId.removePrefix("primary:")).canonicalFile
        val root = active.canonicalPath + File.separator
        return (file.path + File.separator).startsWith(root, ignoreCase = true)
    }

    fun activeDirectory(): File {
        val location = selected()
        if (location.id != null || !Files.notExists(location.directory.toPath(), NOFOLLOW_LINKS)) verify(location)
        return location.directory
    }

    fun verify(location: Location) {
        val dir = location.directory
        if (location.shared) checkSharedPath(dir)
        val marker = File(dir, MARKER)
        check((location.shared || isDirect(dir, privateRoot)) && dir.isDirectory && dir.canRead() && dir.canWrite() &&
            (location.id == null || (Files.isRegularFile(marker.toPath(), NOFOLLOW_LINKS) &&
                marker.length() == 36L && marker.readText() == location.id))
        ) { "当前数据目录不可用。请恢复存储权限和原文件夹，或在「数据与维护」中切回原始私有目录。" }
    }

    private fun isDirect(dir: File, base: File): Boolean =
        dir.canonicalFile == File(base.canonicalFile, dir.relativeTo(base).path)

    /** Publish one small private pointer only after the new tree has been read back successfully. */
    fun activate(location: Location) {
        verify(location)
        if (location.id == null) {
            require(location.directory == original)
            // Keep the exact last pointer, including an inaccessible shared path, for an explicit undo.
            if (!Files.notExists(selection.toPath(), NOFOLLOW_LINKS)) {
                Files.move(selection.toPath(), previous.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
            }
            return
        }
        val target = if (location.shared) documentId(location.directory) else "private"
        val tmp = File.createTempFile(".location-", ".tmp", privateRoot)
        try {
            FileOutputStream(tmp).use {
                it.write("${location.id}\n$target".toByteArray())
                it.fd.sync()
            }
            Files.move(tmp.toPath(), selection.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
        } finally {
            tmp.delete()
        }
    }

    private fun documentId(directory: File): String {
        val parent = requireNotNull(directory.parentFile?.parentFile)
        require(parent.toPath().startsWith(primary.toPath())) { "只能选择内部共享存储。" }
        return "primary:${parent.relativeTo(primary).invariantSeparatorsPath}"
    }

    private fun privateCopy(id: String) = Location(File(privateRoot, "local-$id/data"), id, false)

    companion object {
        const val MARKER = ".sillydroid-location"

        @Suppress("DEPRECATION")
        fun from(context: Context): UserDataStorage {
            val app = context.applicationContext
            return UserDataStorage(File(app.filesDir, "android-tavern/data"), Environment.getExternalStorageDirectory()) {
                // A tree URI alone cannot grant the embedded Node process direct access to arbitrary files.
                Environment.isExternalStorageLegacy() &&
                    app.checkSelfPermission(Manifest.permission.READ_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED &&
                    app.checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED
            }
        }
    }
}

/** A switch spans suspending shutdown and blocking file IO, so never hold a thread-bound lock across it. */
object UserDataAccess {
    @Volatile
    var switching = false
        private set
    private var users = 0

    fun acquire(): Closeable {
        synchronized(this) {
            check(!switching) { "正在迁移数据，请稍后重试。" }
            users++
        }
        return object : Closeable {
            private var closed = false
            override fun close() = synchronized(this@UserDataAccess) {
                if (!closed) {
                    closed = true
                    users--
                }
            }
        }
    }

    fun <T> whileStable(block: () -> T): T = acquire().use { block() }

    suspend fun switch(block: suspend () -> Unit) {
        synchronized(this) {
            check(!switching && users == 0) { "另一个数据操作正在进行，请稍后重试。" }
            switching = true
        }
        try {
            block()
        } finally {
            switching = false
        }
    }
}
