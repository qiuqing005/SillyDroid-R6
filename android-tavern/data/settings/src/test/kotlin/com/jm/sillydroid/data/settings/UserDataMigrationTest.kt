package com.jm.sillydroid.data.settings

import com.jm.sillydroid.core.common.UserDataAccess
import com.jm.sillydroid.core.common.UserDataStorage
import com.jm.sillydroid.core.common.UserDataStorage.Location
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.zip.ZipInputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeNoException
import org.junit.Test

class UserDataMigrationTest {
    private val root = Files.createTempDirectory("sillydroid-storage").toFile()
    private val primary = File(root, "shared").apply { mkdir() }
    private val storage = UserDataStorage(File(root, "private"), primary)
    private val original = storage.selected()
    private val chat = "default-user/chats/测试/a b.jsonl"
    private val migration = UserDataMigration(storage)

    init {
        File(original.directory, chat).apply { parentFile!!.mkdirs(); writeText("original") }
        File(original.directory, "user2/empty").mkdirs()
        File(original.directory, "user2/settings.json").writeText("{}")
        File(original.directory, "user2/image.png").writeBytes(ByteArray(270003) { it.toByte() })
    }

    @After
    fun cleanup() = deleteTree(root)

    private fun target(name: String = "我的 酒馆"): Location {
        File(primary, name).mkdirs()
        return storage.destination(storage.sharedDirectory("primary:$name").absolutePath)
    }

    private fun migrate(to: Location, progress: (String) -> Unit = {}) {
        migration.copyAndSwitch(storage.selected(), to, progress, checkActive = {})
    }

    private fun assertOriginal() {
        assertEquals(original.directory, storage.activeDirectory())
        assertEquals("original", File(original.directory, chat).readText())
    }

    @Test
    fun `default and selected paths survive restart and both return modes preserve previous copies`() {
        assertOriginal()
        val shared = target()
        migrate(shared)
        val restarted = UserDataStorage(storage.privateRoot, primary)
        assertEquals(shared.directory, restarted.activeDirectory())
        assertTrue(File(shared.directory, "user2/empty").isDirectory)
        assertTrue(File(shared.directory.parentFile, ".nomedia").isFile)
        assertArrayEquals(File(original.directory, "user2/image.png").readBytes(), File(shared.directory, "user2/image.png").readBytes())
        File(shared.directory, chat).appendText("+shared")
        val second = target("new")
        migrate(second)
        File(second.directory, chat).appendText("+new")
        val local = storage.destination(null)
        migrate(local)
        assertEquals(local.directory, restarted.activeDirectory())
        assertEquals("original+shared+new", File(local.directory, chat).readText())
        assertEquals("original+shared", File(shared.directory, chat).readText())
        File(local.directory, chat).appendText("+private")
        storage.activate(original)
        assertOriginal()
        assertEquals("original+shared+new", File(second.directory, chat).readText())
        assertEquals("original+shared+new+private", File(local.directory, chat).readText())
        assertEquals(local, restarted.beforeReset())
        restarted.activate(requireNotNull(restarted.beforeReset()))
        assertEquals("original+shared+new+private", File(storage.activeDirectory(), chat).readText())
        assertEquals("original", File(original.directory, chat).readText())
        assertEquals(null, storage.beforeReset())
    }

    @Test
    fun `unavailable location or replacement by an empty directory never falls back silently`() {
        val shared = target()
        migrate(shared)
        val disconnected = File(primary, "disconnected")
        Files.move(shared.directory.toPath(), disconnected.toPath())
        assertThrows(IllegalStateException::class.java) { storage.activeDirectory() }
        assertFalse(shared.directory.exists())
        shared.directory.mkdir()
        assertThrows(IllegalStateException::class.java) { storage.activeDirectory() }
        File(shared.directory, UserDataStorage.MARKER).writeText(java.util.UUID.randomUUID().toString())
        assertThrows(IllegalStateException::class.java) { storage.activeDirectory() }
        storage.activate(original)
        assertOriginal()
        assertEquals("original", File(disconnected, chat).readText())
    }

    @Test
    fun `damaged record can only be cleared with a verified original`() {
        val state = File(storage.privateRoot, "user-storage-v1")
        state.writeText("unknown")
        assertThrows(IllegalStateException::class.java) { storage.activeDirectory() }
        val moved = File(root, "saved")
        Files.move(original.directory.toPath(), moved.toPath())
        assertThrows(IllegalStateException::class.java) { storage.activate(original) }
        assertEquals("unknown", state.readText())
        Files.move(moved.toPath(), original.directory.toPath())
        storage.activate(original)
        assertOriginal()
    }

    @Test
    fun `invalid picker paths are rejected`() {
        for (id in listOf("primary:", "primary:Android/data", "primary:aNdRoId", "primary:/a", "primary:a/../b",
            "primary:a/.", "primary:a\\b", "primary:a\nb", "usb:abc", "primary:abc//def", "cloud:files")) {
            assertThrows(id, IllegalArgumentException::class.java) { storage.sharedDirectory(id) }
        }
        assertThrows(IllegalArgumentException::class.java) { storage.destination(File(root, "elsewhere/data").path) }
        assertOriginal()
    }

    @Test
    fun `existing target and nested destination cannot be overwritten`() {
        val conflict = target("conflict")
        conflict.directory.mkdirs()
        val untouched = File(conflict.directory, "keep").apply { writeText("keep") }
        assertThrows(IllegalStateException::class.java) { migrate(conflict) }
        assertEquals("keep", untouched.readText())
        assertOriginal()
        val shared = target()
        migrate(shared)
        val nested = storage.destination(File(shared.directory, "default-user/SillyDroid/data").absolutePath)
        assertThrows(IllegalStateException::class.java) { migrate(nested) }
        assertEquals(shared.directory, storage.activeDirectory())
    }

    @Test
    fun `shared permission is checked again on startup and not needed for emergency recovery`() {
        val withPermission = target()
        migration.checkFileOperations(withPermission)
        assertTrue(withPermission.directory.parentFile!!.parentFile!!.listFiles()!!.isEmpty())
        migrate(withPermission)
        val revoked = UserDataStorage(storage.privateRoot, primary) { false }
        assertEquals(withPermission, revoked.selected())
        assertThrows(IllegalStateException::class.java) { revoked.activeDirectory() }
        revoked.activate(original)
        assertEquals(original.directory, revoked.activeDirectory())
        assertTrue(File(withPermission.directory, chat).isFile)
    }

    @Test
    fun `server returning before publication prevents switching`() {
        val shared = target()
        assertThrows(IllegalStateException::class.java) {
            migration.copyAndSwitch(original, shared, {}, {}) { error("port occupied") }
        }
        assertOriginal()
        assertTrue(shared.directory.parentFile!!.parentFile!!.listFiles()!!.isEmpty())
    }

    @Test
    fun `low disk space fails before writing`() {
        val shared = target()
        assertThrows(IllegalStateException::class.java) {
            UserDataMigration(storage) { 1 }.copyAndSwitch(original, shared, {}, {})
        }
        assertOriginal()
        assertTrue(shared.directory.parentFile!!.parentFile!!.listFiles()!!.isEmpty())
    }

    @Test
    fun `cancel during copy cleans only this attempt`() {
        val shared = target()
        val sibling = File(shared.directory.parentFile!!.parentFile, "keep").apply { writeText("safe") }
        var copying = false
        assertThrows(CancellationException::class.java) {
            migration.copyAndSwitch(original, shared, { if (it.startsWith("正在复制")) copying = true }, checkActive = {
                if (copying) throw CancellationException()
            })
        }
        assertEquals(listOf(sibling), sibling.parentFile!!.listFiles()!!.toList())
        assertOriginal()
    }

    @Test
    fun `same size corruption in staging fails byte comparison`() {
        val shared = target()
        assertThrows(IllegalStateException::class.java) {
            migrate(shared) { status ->
                if (status.startsWith("正在校验") && status.contains("个文件")) {
                    val file = File(shared.directory.parentFile!!.parentFile, ".sillydroid-${shared.id}/data/$chat")
                    assertEquals("original", file.readText())
                    file.writeText("modified")
                }
            }
        }
        assertOriginal()
        assertFalse(shared.directory.parentFile!!.exists())
    }

    @Test
    fun `another writer adding a source file or claiming destination aborts publication`() {
        val shared = target()
        assertThrows(IllegalStateException::class.java) {
            migrate(shared) { if (it.startsWith("正在校验")) File(original.directory, "late").writeText("new") }
        }
        assertTrue(File(original.directory, "late").isFile)
        assertFalse(shared.directory.exists())
        assertThrows(IllegalStateException::class.java) {
            migrate(shared) { if (it.startsWith("正在校验")) shared.directory.parentFile!!.mkdirs() }
        }
        assertTrue(shared.directory.parentFile!!.listFiles()!!.isEmpty())
        assertOriginal()
    }

    @Test
    fun `symlinks cannot move files from outside source`() {
        val other = File(root, "other").apply { writeText("private") }
        try {
            Files.createSymbolicLink(File(original.directory, "link").toPath(), other.toPath())
        } catch (unavailable: IOException) {
            assumeNoException(unavailable)
        }
        assertThrows(IllegalStateException::class.java) { migrate(target()) }
        assertEquals("private", other.readText())
        assertOriginal()
    }

    @Test
    fun `open writers and parallel switches exclude each other and always release`() {
        val writer = UserDataAccess.acquire()
        try {
            assertThrows(IllegalStateException::class.java) { runBlocking { UserDataAccess.switch {} } }
        } finally {
            writer.close()
        }
        assertThrows(IOException::class.java) {
            runBlocking {
                UserDataAccess.switch {
                    assertThrows(IllegalStateException::class.java) { UserDataAccess.whileStable {} }
                    assertThrows(IllegalStateException::class.java) { runBlocking { UserDataAccess.switch {} } }
                    throw IOException("stopped")
                }
            }
        }
        assertFalse(UserDataAccess.switching)
        UserDataAccess.whileStable { assertOriginal() }
    }

    @Test
    fun `shared archive target cannot be the input tree even through case or relative aliases`() {
        val shared = target("Folder")
        migrate(shared)
        assertTrue(storage.isInSharedData("primary:Folder/SillyDroid/data/backup.zip", shared.directory))
        assertTrue(storage.isInSharedData("primary:folder/sillydroid/DATA/user2/backup.zip", shared.directory))
        assertTrue(storage.isInSharedData("primary:Folder/SillyDroid/data/user2/../backup.zip", shared.directory))
        assertFalse(storage.isInSharedData("primary:Folder/SillyDroid/data-copy/backup.zip", shared.directory))
        assertFalse(storage.isInSharedData("primary:Folder/backup.zip", shared.directory))
        assertFalse(storage.isInSharedData("primary:Folder/SillyDroid/data/backup.zip", original.directory))
    }

    @Test
    fun `backup exports only the active data under the portable archive name`() {
        val shared = target()
        migrate(shared)
        File(shared.directory, chat).writeText("latest")
        val paths = TavernStoragePaths(storage.privateRoot, File(root, "server"), original.directory.parentFile!!, storage)
        paths.ensureWorkingDirectories()
        File(paths.serverDir, "config.yaml").writeText("port: 8000")
        val output = ByteArrayOutputStream()
        writeManagedDataArchive(paths, output)
        val files = mutableMapOf<String, String>()
        ZipInputStream(output.toByteArray().inputStream()).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                files[entry.name] = zip.readBytes().decodeToString()
            }
        }
        assertEquals("latest", files["data/$chat"])
        assertEquals("port: 8000", files["config/config.yaml"])
        assertFalse(files.keys.any { it.contains(UserDataStorage.MARKER) })
        assertTrue(files.containsKey("data/user2/empty/"))
        assertEquals("original", File(original.directory, chat).readText())
    }

    @Test
    fun `failed archive preparation never removes untouched targets`() {
        val shared = target()
        migrate(shared)
        val plugins = File(root, "plugins").apply { mkdir() }
        File(plugins, "keep").writeText("old")
        assertThrows(IOException::class.java) {
            replaceDirectories(listOf(shared.directory, plugins)) { target, staged ->
                if (target == plugins) throw IOException("out of space")
                File(staged, "new").writeText("partial")
            }
        }
        assertEquals("old", File(plugins, "keep").readText())
        assertEquals("original", File(storage.activeDirectory(), chat).readText())
    }
}
