package com.jm.sillydroid.data.settings

import android.content.Context
import com.jm.sillydroid.core.common.UserDataStorage
import java.io.File

class SettingsDataException(message: String) : IllegalStateException(message)

internal data class TavernStoragePaths(
    val dataRoot: File,
    val serverDir: File,
    val serverDataDir: File,
    private val storage: UserDataStorage? = null
) {
    // Reading config must work even if the selected volume is currently unavailable.
    val userDataDir by lazy { storage?.activeDirectory() ?: File(serverDataDir, "data") }

    fun managedDirectory(name: String): File =
        if (name == "data") userDataDir else File(serverDataDir, name)

    companion object {
        fun from(context: Context): TavernStoragePaths {
            val filesDir = context.applicationContext.filesDir
            val dataRoot = File(filesDir, "android-tavern/data")
            return TavernStoragePaths(
                dataRoot = dataRoot,
                serverDir = File(filesDir, "android-tavern/bootstrap/server"),
                serverDataDir = File(dataRoot, "server"),
                storage = UserDataStorage.from(context)
            )
        }
    }

    fun ensureWorkingDirectories() {
        listOf(dataRoot, serverDir, serverDataDir).forEach { directory ->
            if (!directory.exists()) {
                directory.mkdirs()
            }
        }
    }
}
