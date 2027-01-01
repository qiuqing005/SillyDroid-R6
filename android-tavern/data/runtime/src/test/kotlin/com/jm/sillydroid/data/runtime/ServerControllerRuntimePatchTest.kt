package com.jm.sillydroid.data.runtime

import com.jm.sillydroid.core.common.UserDataStorage
import com.jm.sillydroid.core.model.settings.TavernServerLaunchMode
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.TimeUnit
import kotlin.io.path.createTempDirectory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class ServerControllerRuntimePatchTest {
    @Test
    fun `start omits runtime patch preset when disabled`() {
        val rootDirectory = createServerControllerTempDirectory(prefix = "runtime-patch-disabled")
        try {
            val paths = createServerControllerHostPaths(rootDirectory)
            val launcher = RuntimePatchRecordingLinuxRuntimeLauncher(paths)

            ServerController(
                launcher = launcher,
                paths = paths,
                servicePort = 8000,
                nodeMaxOldSpaceMb = 3072,
                nodeMaxSemiSpaceMb = 64,
                tavernServerLaunchMode = TavernServerLaunchMode.AUTO,
                tavernRuntimePatchEnabled = false,
                tavernRuntimePatchDisabledModuleIds = setOf("character-all-limited-concurrency"),
                tavernRuntimePatchSettingOverrides = mapOf(
                    "character-all-limited-concurrency" to mapOf("concurrency" to "4")
                ),
                logFileName = "server.log",
                launchId = "ab".repeat(32)
            ).start()

            val environment = launcher.requests.single().environment
            assertEquals(File(paths.serverDataDir, "data").absolutePath, environment["SILLYDROID_USER_DATA"])
            assertEquals("ab".repeat(32), environment["SILLYDROID_LAUNCH_ID"])
            assertEquals("3072", environment["TAVERN_NODE_MAX_OLD_SPACE_MB"])
            assertEquals("64", environment["TAVERN_NODE_MAX_SEMI_SPACE_MB"])
            assertEquals("server-fast", environment["SILLYDROID_HOST_COMMAND_PROFILE"])
            assertFalse(environment.containsKey("SILLYDROID_TAVERN_PATCH_PRESET"))
            assertFalse(environment.containsKey("SILLYDROID_TAVERN_PATCH_DISABLED_MODULES"))
            assertFalse(environment.containsKey("SILLYDROID_TAVERN_PATCH_SETTINGS"))
        } finally {
            rootDirectory.deleteRecursively()
        }
    }

    @Test
    fun `selected user root reaches server and user extension installer while plugins stay private`() {
        val root = createServerControllerTempDirectory("shared-server")
        try {
            val defaults = createServerControllerHostPaths(root)
            val storage = UserDataStorage(defaults.dataRoot, File(root, "primary"))
            val selected = storage.destination(storage.sharedDirectory("primary:手机 共享").path)
            selected.directory.mkdirs()
            File(selected.directory, UserDataStorage.MARKER).writeText(selected.id!!)
            storage.activate(selected)
            val paths = defaults.copy(userStorage = storage)
            val launcher = RuntimePatchRecordingLinuxRuntimeLauncher(paths)
            val controller = ServerController(
                launcher, paths, 8000, 0, 0, TavernServerLaunchMode.AUTO, false, emptySet(), emptyMap(), "server.log"
            )
            controller.start()
            val environment = launcher.requests.single().environment
            assertEquals(paths.serverDataDir.absolutePath, environment["APP_DATA_ROOT"])
            assertEquals(selected.directory.absolutePath, environment["SILLYDROID_USER_DATA"])
            val installer = buildExtensionCommandEnvironment(
                paths,
                mapOf(
                    "SILLYDROID_EXTENSION_TARGET_DIR" to "/tavern/data/data/default-user/extensions/Custom",
                    "SILLYDROID_EXTENSION_TEMP_DIR" to "/tavern/data/.sillydroid-maintenance/Custom"
                ),
                File(root, "install.mjs"), File(root, "progress")
            )
            assertEquals(File(selected.directory, "default-user/extensions/Custom").path, installer["SILLYDROID_EXTENSION_TARGET_DIR"])
            assertEquals(selected.directory.parentFile, File(installer.getValue("SILLYDROID_EXTENSION_TEMP_DIR")).parentFile)
            assertEquals(File(paths.serverDataDir, "plugins/Foo").path,
                resolveTermuxHostExtensionPath(paths, "/tavern/data/plugins/Foo"))
            storage.original.mkdirs()
            storage.activate(UserDataStorage.Location(storage.original, null, false))
            org.junit.Assert.assertThrows(IllegalStateException::class.java) { controller.start() }
            assertEquals(1, launcher.requests.size)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `start adds performance runtime patch preset when enabled`() {
        val rootDirectory = createServerControllerTempDirectory(prefix = "runtime-patch-enabled")
        try {
            val paths = createServerControllerHostPaths(rootDirectory)
            val launcher = RuntimePatchRecordingLinuxRuntimeLauncher(paths)

            ServerController(
                launcher = launcher,
                paths = paths,
                servicePort = 8000,
                nodeMaxOldSpaceMb = 4096,
                nodeMaxSemiSpaceMb = 128,
                tavernServerLaunchMode = TavernServerLaunchMode.FAST,
                tavernRuntimePatchEnabled = true,
                tavernRuntimePatchDisabledModuleIds = setOf("character-all-limited-concurrency"),
                tavernRuntimePatchSettingOverrides = mapOf(
                    "character-all-limited-concurrency" to mapOf("concurrency" to "4")
                ),
                logFileName = "server.log"
            ).start()

            val environment = launcher.requests.single().environment
            assertEquals("4096", environment["TAVERN_NODE_MAX_OLD_SPACE_MB"])
            assertEquals("128", environment["TAVERN_NODE_MAX_SEMI_SPACE_MB"])
            assertEquals("server-fast", environment["SILLYDROID_HOST_COMMAND_PROFILE"])
            assertEquals("performance", environment["SILLYDROID_TAVERN_PATCH_PRESET"])
            assertEquals("character-all-limited-concurrency", environment["SILLYDROID_TAVERN_PATCH_DISABLED_MODULES"])
            assertEquals(
                """{"character-all-limited-concurrency":{"concurrency":"4"}}""",
                environment["SILLYDROID_TAVERN_PATCH_SETTINGS"]
            )
        } finally {
            rootDirectory.deleteRecursively()
        }
    }

    @Test
    fun `start can opt into full host command profile for server git integration`() {
        val rootDirectory = createServerControllerTempDirectory(prefix = "full-host-commands")
        try {
            val paths = createServerControllerHostPaths(rootDirectory)
            val launcher = RuntimePatchRecordingLinuxRuntimeLauncher(paths)

            ServerController(
                launcher = launcher,
                paths = paths,
                servicePort = 8000,
                nodeMaxOldSpaceMb = 0,
                nodeMaxSemiSpaceMb = 0,
                tavernServerLaunchMode = TavernServerLaunchMode.FULL,
                tavernRuntimePatchEnabled = false,
                tavernRuntimePatchDisabledModuleIds = emptySet(),
                tavernRuntimePatchSettingOverrides = emptyMap(),
                logFileName = "server.log"
            ).start()

            assertEquals("full", launcher.requests.single().environment["SILLYDROID_HOST_COMMAND_PROFILE"])
        } finally {
            rootDirectory.deleteRecursively()
        }
    }
}

private class RuntimePatchRecordingLinuxRuntimeLauncher(paths: HostPaths) : LinuxRuntimeLauncher(paths) {
    val requests = mutableListOf<LaunchRequest>()

    override fun start(request: LaunchRequest): ManagedProcess {
        requests += request
        return ManagedProcess(request.name, RuntimePatchFakeProcess())
    }
}

private class RuntimePatchFakeProcess : Process() {
    override fun getOutputStream(): OutputStream = OutputStream.nullOutputStream()

    override fun getInputStream(): InputStream = InputStream.nullInputStream()

    override fun getErrorStream(): InputStream = InputStream.nullInputStream()

    override fun waitFor(): Int = 0

    override fun waitFor(timeout: Long, unit: TimeUnit): Boolean = true

    override fun exitValue(): Int = 0

    override fun destroy() = Unit

    override fun isAlive(): Boolean = false
}

private fun createServerControllerTempDirectory(prefix: String): File {
    return createTempDirectory(prefix).toFile()
}

private fun createServerControllerHostPaths(rootDirectory: File): HostPaths {
    val bootstrapRoot = File(rootDirectory, "bootstrap").apply { mkdirs() }
    val scriptsDir = File(bootstrapRoot, "scripts").apply { mkdirs() }
    val rootfsDir = File(bootstrapRoot, "rootfs").apply { mkdirs() }
    val serverDir = File(bootstrapRoot, "server").apply { mkdirs() }
    val hostPrefixDir = File(rootDirectory, "usr").apply { mkdirs() }
    val hostLibDir = File(rootDirectory, "lib").apply { mkdirs() }
    val hostTmpDir = File(hostPrefixDir, "tmp").apply { mkdirs() }
    val dataRoot = File(rootDirectory, "data").apply { mkdirs() }
    val serverDataDir = File(dataRoot, "server").apply { mkdirs() }
    val logsDir = File(rootDirectory, "logs").apply { mkdirs() }

    return HostPaths(
        bootstrapRoot = bootstrapRoot,
        scriptsDir = scriptsDir,
        rootfsDir = rootfsDir,
        serverDir = serverDir,
        hostPrefixDir = hostPrefixDir,
        hostLibDir = hostLibDir,
        hostTmpDir = hostTmpDir,
        hostTermuxNodeBinary = File(hostLibDir, "libtermux-node.so").apply { writeText("node") },
        hostTermuxGitBinary = File(hostLibDir, "libtermux-git.so").apply { writeText("git") },
        hostTermuxGitRemoteHttpBinary = File(hostLibDir, "libtermux-git-remote-http.so").apply {
            writeText("git-remote-http")
        },
        hostTermuxCurlBinary = File(hostLibDir, "libtermux-curl.so").apply { writeText("curl") },
        hostTermuxShellBinary = File(hostLibDir, "libtermux-sh.so").apply { writeText("shell") },
        hostTermuxBashBinary = File(hostLibDir, "libtermux-bash.so").apply { writeText("bash") },
        dataRoot = dataRoot,
        serverDataDir = serverDataDir,
        logsDir = logsDir
    )
}
