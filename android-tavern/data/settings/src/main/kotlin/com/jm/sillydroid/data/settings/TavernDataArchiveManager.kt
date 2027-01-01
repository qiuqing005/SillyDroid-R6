package com.jm.sillydroid.data.settings

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import com.jm.sillydroid.core.common.UserDataAccess
import com.jm.sillydroid.core.common.UserDataStorage
import com.jm.sillydroid.core.model.bootstrap.BootstrapLifecycle
import com.jm.sillydroid.core.model.settings.TavernDataArchiveKind
import com.jm.sillydroid.core.model.settings.TavernDataArchivePreview
import com.jm.sillydroid.core.model.settings.TavernDataImportResult
import com.jm.sillydroid.domain.bootstrap.BootstrapController
import com.jm.sillydroid.domain.settings.DataArchiveRepository
import com.jm.sillydroid.domain.settings.TavernDataLocation
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

class TavernDataArchiveManager(
    context: Context,
    private val bootstrap: BootstrapController,
    private val checkStopped: () -> Unit
) : DataArchiveRepository {
    private enum class ArchiveLayout {
        MANAGED_ROOT,
        PUBLIC_EXTENSIONS_DATA_ROOT,
        UPSTREAM_USER_ROOT
    }

    private data class UserContentRoot(val root: File)

    private data class UserSettingsSnapshot(
        val connectionProfileCount: Int
    )

    private data class ArchiveImportPlan(
        val layout: ArchiveLayout,
        val sourceRoot: File
    ) {
        fun managedDirectory(directoryName: String): File = when (layout) {
            ArchiveLayout.MANAGED_ROOT -> File(sourceRoot, directoryName)
            ArchiveLayout.PUBLIC_EXTENSIONS_DATA_ROOT -> when (directoryName) {
                "extensions" -> File(sourceRoot, "public/scripts/extensions")
                else -> File(sourceRoot, directoryName)
            }

            ArchiveLayout.UPSTREAM_USER_ROOT -> File(sourceRoot, directoryName)
        }

        fun rootConfigSource(): File? {
            return findImportedRootConfigFile(sourceRoot, managedDirectory("config"))
        }
    }

    companion object {
        private const val defaultUserHandle = "default-user"
        private const val rootConfigFileName = "config.yaml"
        private const val layoutLabelManaged = "Docker 四目录（根目录为 config,data,plugins,extensions；Android 宿主导出同构）"
        private const val layoutLabelPublic = "Linux/Termux public 结构（根目录为 config,data,plugins,public；第三方扩展位于 public/scripts/extensions/third-party）"
        private val apiPresetDirectoryNames: Set<String> = setOf(
            "KoboldAI Settings",
            "NovelAI Settings",
            "TextGen Settings"
        )

        private val presetDirectoryNames: Set<String> = setOf(
            "OpenAI Settings",
            *apiPresetDirectoryNames.toTypedArray(),
            "context",
            "instruct",
            "QuickReplies",
            "sysprompt",
            "reasoning"
        )

        private val userContentMarkerDirectories: Set<String> = presetDirectoryNames + setOf(
            "characters",
            "chats",
            "group chats",
            "worlds"
        )

        private val upstreamUserBackupDirectories: Set<String> = setOf(
            "assets",
            "backgrounds",
            "backups",
            "characters",
            "chats",
            "context",
            "extensions",
            "group chats",
            "groups",
            "instruct",
            "KoboldAI Settings",
            "movingUI",
            "NovelAI Settings",
            "OpenAI Settings",
            "QuickReplies",
            "reasoning",
            "sysprompt",
            "TextGen Settings",
            "themes",
            "thumbnails",
            "user",
            "User Avatars",
            "vectors",
            "worlds"
        )
    }

    private val appContext = context.applicationContext
    private val storage = UserDataStorage.from(appContext)

    override fun dataLocation(): TavernDataLocation {
        val selected = runCatching { storage.selected() }.getOrElse {
            return TavernDataLocation("数据位置记录无法读取", shared = false, original = false, available = false)
        }
        val original = selected.id == null
        val available = runCatching { storage.activeDirectory() == selected.directory }.getOrDefault(false)
        val previous = if (original) storage.beforeReset() else null
        return TavernDataLocation(
            selected.directory.absolutePath, selected.shared, original, available,
            previous?.directory?.absolutePath, previous?.shared == true
        )
    }

    override fun sharedDestination(uri: Uri): String {
        require(uri.scheme == "content" && uri.authority == "com.android.externalstorage.documents" &&
            DocumentsContract.isTreeUri(uri)
        ) { "请选择系统文件管理器中手机内部共享存储的普通文件夹。" }
        return storage.sharedDirectory(DocumentsContract.getTreeDocumentId(uri)).absolutePath
    }

    override suspend fun migrateUserData(destination: String?, onProgress: (String) -> Unit) =
        changeLocation { stop ->
            val source = storage.selected()
            val target = storage.destination(destination)
            require(target.shared || source.shared) { "当前已使用私有目录。" }
            if (source.id == null && !source.directory.exists()) source.directory.mkdirs()
            val migration = UserDataMigration(storage)
            migration.checkTarget(source, target)
            migration.checkFileOperations(target)
            onProgress("正在停止酒馆服务")
            stop()
            val job = currentCoroutineContext()
            migration.copyAndSwitch(source, target, onProgress, job::ensureActive, checkStopped)
        }

    override suspend fun restoreOriginalData() = changeLocation { stop ->
        val original = UserDataStorage.Location(storage.original, null, false)
        storage.verify(original)
        stop()
        currentCoroutineContext().ensureActive()
        storage.activate(original)
    }

    override suspend fun undoDataReset(expectedPath: String) = changeLocation { stop ->
        val previous = storage.beforeReset()
        check(previous != null && previous.directory.absolutePath == expectedPath) { "上一次使用的目录已改变，请重新确认。" }
        storage.verify(previous)
        stop()
        currentCoroutineContext().ensureActive()
        storage.activate(previous)
    }

    private suspend fun changeLocation(action: suspend (suspend () -> Unit) -> Unit) = withContext(Dispatchers.IO) {
        var resumeOnFailure = false
        try {
            UserDataAccess.switch {
                action {
                    val running = bootstrap.currentSnapshot().lifecycle == BootstrapLifecycle.READY_MONITORING
                    bootstrap.stopForSettingsAndAwait("停止酒馆超时，未切换数据目录。")
                    checkStopped()
                    resumeOnFailure = running
                }
            }
        } catch (error: Exception) {
            // Success is restarted by the foreground ActivityResult route. Failed copies keep the old selection.
            if (resumeOnFailure) runCatching { bootstrap.restart() }
            throw error
        }
    }

    override fun exportDataArchive(targetUri: Uri, kind: TavernDataArchiveKind) = UserDataAccess.whileStable {
        val paths = TavernStoragePaths.from(appContext)
        val active = paths.userDataDir
        paths.ensureWorkingDirectories()
        val documentId = runCatching { DocumentsContract.getDocumentId(targetUri) }.getOrNull()
        val primary = targetUri.authority == "com.android.externalstorage.documents" &&
            documentId?.startsWith("primary:") == true
        if (targetUri.authority == "${appContext.packageName}.tavern-data.documents" ||
            (primary && storage.isInSharedData(requireNotNull(documentId), active))
        ) throw SettingsDataException("请把备份保存到酒馆数据目录之外，避免备份被一并清空。")

        fun openTarget() = appContext.contentResolver.openOutputStream(targetUri)
            ?: throw SettingsDataException("无法写入导出目标。")
        if (primary) {
            openTarget().use { writeManagedDataArchive(paths, it) }
        } else {
            // A third-party provider may map even an opaque URI back into data/. Never stream a ZIP into itself.
            val temp = File.createTempFile("tavern-export-", ".zip", appContext.cacheDir)
            try {
                temp.outputStream().use { writeManagedDataArchive(paths, it) }
                openTarget().use { output -> temp.inputStream().use { it.copyTo(output) } }
                Unit
            } finally {
                temp.delete()
            }
        }
    }

    override fun inspectDataArchive(sourceUri: Uri): TavernDataArchivePreview {
        return withExtractedArchive(sourceUri, "inspect") { extractRoot ->
            val importPlan = resolveImportPlan(extractRoot)
            when (importPlan.layout) {
                ArchiveLayout.MANAGED_ROOT,
                ArchiveLayout.PUBLIC_EXTENSIONS_DATA_ROOT -> TavernDataArchivePreview(
                    archiveKind = TavernDataArchiveKind.HOST_FULL_SNAPSHOT,
                    sourceLayoutLabel = when (importPlan.layout) {
                        ArchiveLayout.MANAGED_ROOT -> layoutLabelManaged
                        ArchiveLayout.PUBLIC_EXTENSIONS_DATA_ROOT -> layoutLabelPublic
                        ArchiveLayout.UPSTREAM_USER_ROOT -> null
                    },
                    writeTargets = when (importPlan.layout) {
                        ArchiveLayout.MANAGED_ROOT -> listOf(
                            "serverDir/config.yaml",
                            storage.activeDirectory().absolutePath,
                            "serverDataDir/plugins",
                            "serverDataDir/extensions（第三方扩展）",
                            "serverDir/public/scripts/extensions（仅内置扩展覆盖文件，排除 third-party）"
                        )

                        ArchiveLayout.PUBLIC_EXTENSIONS_DATA_ROOT -> listOf(
                            "serverDir/config.yaml",
                            storage.activeDirectory().absolutePath,
                            "serverDataDir/plugins",
                            "serverDataDir/extensions（第三方扩展）",
                            "serverDir/public/scripts/extensions（仅内置扩展覆盖文件，排除 third-party）"
                        )

                        ArchiveLayout.UPSTREAM_USER_ROOT -> emptyList()
                    },
                    contentStats = buildContentStats(importPlan)
                )

                ArchiveLayout.UPSTREAM_USER_ROOT -> TavernDataArchivePreview(
                    archiveKind = TavernDataArchiveKind.USER_BACKUP,
                    sourceUserId = inferSourceUserId(sourceUri),
                    targetUserId = defaultUserHandle,
                    writeTargets = listOf(File(storage.activeDirectory(), defaultUserHandle).absolutePath),
                    contentStats = buildContentStats(importPlan)
                )
            }
        }
    }

    private fun buildContentStats(importPlan: ArchiveImportPlan): List<String> {
        val userContentRoots = resolveUserContentRoots(importPlan)

        val roleCardCount = countManagedContentFiles(
            userContentRoots,
            setOf("characters"),
            setOf("png"),
            recursive = false
        )
        val chatCompletionPresetCount = countChatCompletionPresetFiles(userContentRoots)
        val apiPresetCount = countApiPresetFiles(userContentRoots)
        val apiConnectionConfigCount = countApiConnectionProfiles(userContentRoots)
        val dialogueCount = countManagedContentFiles(
            userContentRoots,
            setOf("chats", "group chats"),
            setOf("jsonl"),
            recursive = true
        )
        val worldsCount = countManagedContentFiles(
            userContentRoots,
            setOf("worlds"),
            setOf("json"),
            recursive = false
        )
        val thirdPartyExtensionsCount = countThirdPartyExtensions(importPlan)

        return listOf(
            "角色卡：$roleCardCount",
            "聊天补全预设：$chatCompletionPresetCount",
            "API预设：$apiPresetCount",
            "API连接配置：$apiConnectionConfigCount",
            "第三方扩展：$thirdPartyExtensionsCount",
            "对话：$dialogueCount",
            "世界书：$worldsCount"
        )
    }

    private fun countThirdPartyExtensions(importPlan: ArchiveImportPlan): Int {
        val thirdPartyRoot = when (importPlan.layout) {
            ArchiveLayout.MANAGED_ROOT -> {
                val extensionsRoot = importPlan.managedDirectory("extensions")
                val structuredThirdParty = File(extensionsRoot, "third-party")
                if (structuredThirdParty.isDirectory) structuredThirdParty else extensionsRoot
            }

            ArchiveLayout.PUBLIC_EXTENSIONS_DATA_ROOT -> File(importPlan.sourceRoot, "public/scripts/extensions/third-party")
            ArchiveLayout.UPSTREAM_USER_ROOT -> File(importPlan.sourceRoot, "extensions")
        }

        return thirdPartyRoot.listFiles()
            .orEmpty()
            .count { it.isDirectory }
    }

    private fun countChatCompletionPresetFiles(contentRoots: List<UserContentRoot>): Int {
        // 这里单独统计“聊天补全预设”。
        // 按 1.18.0 上游实现，聊天补全预设下拉固定来自 OpenAI Settings，
        // 它和 context / instruct / sysprompt / reasoning 这些独立模板不是同一类数据。
        return contentRoots.sumOf { contentRoot ->
            countManagedContentFiles(
                contentRoots = listOf(contentRoot),
                directoryNames = setOf("OpenAI Settings"),
                allowedExtensions = setOf("json"),
                recursive = false
            )
        }
    }

    private fun countApiPresetFiles(contentRoots: List<UserContentRoot>): Int {
        // 这里单独统计“API 预设”。
        // 按 1.18.0 上游 settings 接口，常规 API 预设分别从
        // KoboldAI Settings / NovelAI Settings / TextGen Settings 三个目录独立读取；
        // OpenAI Settings 已经在“聊天补全预设”中单列，这里不再重复计入。
        return countManagedContentFiles(
            contentRoots = contentRoots,
            directoryNames = apiPresetDirectoryNames,
            allowedExtensions = setOf("json"),
            recursive = false
        )
    }

    private fun countApiConnectionProfiles(contentRoots: List<UserContentRoot>): Int {
        // API 连接配置来自 connection-manager 扩展写入的 settings.json：
        // extension_settings.connectionManager.profiles
        // 导入预览里单独显示这个数组长度，避免和聊天补全预设文件数混淆。
        return contentRoots.sumOf { contentRoot ->
            loadUserSettingsSnapshot(contentRoot.root)?.connectionProfileCount ?: 0
        }
    }

    private fun loadUserSettingsSnapshot(userRoot: File): UserSettingsSnapshot? {
        val settingsFile = File(userRoot, "settings.json")
        if (!settingsFile.isFile) {
            return null
        }

        val settingsJson = runCatching {
            JSONObject(settingsFile.readText())
        }.getOrNull() ?: return null

        val connectionProfiles = settingsJson
            .optJSONObject("extension_settings")
            ?.optJSONObject("connectionManager")
            ?.optJSONArray("profiles")
            ?.length()
            ?: 0

        return UserSettingsSnapshot(
            connectionProfileCount = connectionProfiles
        )
    }

    private fun countManagedContentFiles(
        contentRoots: List<UserContentRoot>,
        directoryNames: Set<String>,
        allowedExtensions: Set<String>,
        recursive: Boolean
    ): Int {
        // 统计规则需要和酒馆当前用户目录模型对齐：
        // - characters 目录里真正被酒馆识别为角色卡的是根层 .png 文件；
        //   角色目录下的 sprites/backgrounds 等附属资源不能再被算成“角色卡数量”。
        // - worlds、各类 presets 目录由酒馆按目录根层文件读取；
        //   这里只统计酒馆实际会读取的文件类型，避免把旁路文件或旧格式误算进去。
        // - chats 仍保留递归统计，因为角色聊天会落在 chats/<character>/*.jsonl。
        return contentRoots.sumOf { contentRoot ->
            directoryNames.sumOf { directoryName ->
                val directory = File(contentRoot.root, directoryName)
                if (!directory.isDirectory) {
                    return@sumOf 0
                }

                val candidateFiles = if (recursive) {
                    directory.walkTopDown().asSequence().filter { it.isFile }
                } else {
                    directory.listFiles()
                        .orEmpty()
                        .asSequence()
                        .filter { it.isFile }
                }

                candidateFiles.count { file ->
                    file.extension.lowercase() in allowedExtensions
                }
            }
        }
    }

    private fun resolveUserContentRoots(importPlan: ArchiveImportPlan): List<UserContentRoot> {
        if (importPlan.layout == ArchiveLayout.UPSTREAM_USER_ROOT) {
            return listOf(createUserContentRoot(importPlan.sourceRoot))
        }

        val dataRoot = importPlan.managedDirectory("data")
        if (!dataRoot.isDirectory) {
            return emptyList()
        }

        val directChildren = dataRoot.listFiles()
            .orEmpty()
            .filter { it.isDirectory }
        val nestedUserRoots = directChildren.filter(::looksLikeNestedUserContentRoot)
        val resolvedRoots = if (nestedUserRoots.isNotEmpty()) {
            nestedUserRoots
        } else if (looksLikeUserContentRoot(dataRoot)) {
            listOf(dataRoot)
        } else {
            emptyList()
        }

        return resolvedRoots.map(::createUserContentRoot)
    }

    private fun looksLikeUserContentRoot(directory: File): Boolean {
        return userContentMarkerDirectories.any { File(directory, it).exists() }
    }

    private fun looksLikeNestedUserContentRoot(directory: File): Boolean {
        // data/ 下除了真正用户目录，还会出现 _cache、_storage 之类宿主/上游内部目录。
        // 这些目录可能碰巧含有 characters 等子目录，但并不代表一个完整用户。
        // 这里要求嵌套用户根必须带 settings.json，避免把内部缓存算进导入预览。
        if (directory.name.startsWith("_") || directory.name.startsWith(".")) {
            return false
        }

        return File(directory, "settings.json").isFile && looksLikeUserContentRoot(directory)
    }

    private fun createUserContentRoot(root: File): UserContentRoot {
        return UserContentRoot(root = root)
    }

    private fun countImportedFiles(importPlan: ArchiveImportPlan): Int {
        return when (importPlan.layout) {
            ArchiveLayout.MANAGED_ROOT,
            ArchiveLayout.PUBLIC_EXTENSIONS_DATA_ROOT -> TavernConfigRepository.managedTopLevelDirectories.sumOf { directoryName ->
                importPlan.managedDirectory(directoryName)
                    .takeIf { it.exists() }
                    ?.walkTopDown()
                    ?.count { it.isFile }
                    ?: 0
            }

            ArchiveLayout.UPSTREAM_USER_ROOT -> importPlan.sourceRoot.walkTopDown().count { it.isFile }
        }
    }

    override fun importDataArchive(sourceUri: Uri): TavernDataImportResult = UserDataAccess.whileStable {
        val paths = TavernStoragePaths.from(appContext)
        paths.userDataDir
        paths.ensureWorkingDirectories()
        withExtractedArchive(sourceUri, "import") { extractRoot ->
            val importPlan = resolveImportPlan(extractRoot)
            val importedFileCount = countImportedFiles(importPlan)
            when (importPlan.layout) {
                ArchiveLayout.MANAGED_ROOT,
                ArchiveLayout.PUBLIC_EXTENSIONS_DATA_ROOT -> {
                    replaceWithImportedRootConfig(paths, importPlan) {
                        replaceManagedData(paths, importPlan)
                    }
                    TavernConfigRepository(appContext).syncStoredPortFromFile()
                    TavernDataImportResult(
                        importedFileCount = importedFileCount,
                        archiveKind = TavernDataArchiveKind.HOST_FULL_SNAPSHOT
                    )
                }

                ArchiveLayout.UPSTREAM_USER_ROOT -> {
                    replaceWithImportedRootConfig(paths, importPlan) {
                        replaceUpstreamUserBackup(paths, importPlan.sourceRoot)
                    }
                    TavernDataImportResult(
                        importedFileCount = importedFileCount,
                        archiveKind = TavernDataArchiveKind.USER_BACKUP
                    )
                }
            }
        }
    }

    override fun clearManagedBootstrapState() = UserDataAccess.whileStable {
        val paths = TavernStoragePaths.from(appContext)
        val data = paths.userDataDir
        paths.ensureWorkingDirectories()
        // Keep the selected root and its identity; never follow the server's plugin symlinks.
        if (data.exists()) {
            val children = data.listFiles() ?: throw IOException("无法读取当前数据目录。")
            children.filterNot { it.name == UserDataStorage.MARKER }.forEach(::deleteTree)
        }
        deleteTree(File(paths.serverDataDir, ".sillydroid-maintenance"))
        deleteTree(paths.serverDir)
        for (directoryName in TavernConfigRepository.managedTopLevelDirectories) {
            if (directoryName != "data") deleteTree(paths.managedDirectory(directoryName))
        }
    }

    private fun <T> withExtractedArchive(sourceUri: Uri, operationName: String, block: (File) -> T): T {
        val tempRoot = File(appContext.cacheDir, "bootstrap-settings/${operationName}-${System.currentTimeMillis()}")
        val extractRoot = File(tempRoot, "payload")
        extractRoot.mkdirs()

        try {
            val inputStream = appContext.contentResolver.openInputStream(sourceUri)
                ?: throw SettingsDataException("无法读取导入压缩包。")
            inputStream.use { rawInput ->
                unzipInto(BufferedInputStream(rawInput), extractRoot)
            }
            return block(extractRoot)
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    private fun unzipInto(inputStream: BufferedInputStream, extractRoot: File) {
        val canonicalExtractRoot = extractRoot.canonicalFile
        val canonicalExtractPrefix = canonicalExtractRoot.path + File.separator

        ZipInputStream(inputStream).use { zipInput ->
            while (true) {
                val entry = zipInput.nextEntry ?: break
                val normalizedPath = entry.name.removePrefix("./").trimStart('/').replace('\\', '/')
                if (normalizedPath.isBlank()) {
                    zipInput.closeEntry()
                    continue
                }

                val pathSegments = normalizedPath.split('/').filter { it.isNotBlank() }
                if (pathSegments.isEmpty() || pathSegments.first() == "__MACOSX" || pathSegments.last() == ".DS_Store") {
                    zipInput.closeEntry()
                    continue
                }

                val outputFile = File(extractRoot, normalizedPath).canonicalFile
                val outputPath = outputFile.path
                if (outputPath != canonicalExtractRoot.path && !outputPath.startsWith(canonicalExtractPrefix)) {
                    throw SettingsDataException("导入包包含非法路径：${entry.name}")
                }

                if (entry.isDirectory) {
                    outputFile.mkdirs()
                } else {
                    outputFile.parentFile?.mkdirs()
                    outputFile.outputStream().use { output ->
                        zipInput.copyTo(output)
                    }
                }
                zipInput.closeEntry()
            }
        }
    }

    private fun resolveImportPlan(extractRoot: File): ArchiveImportPlan {
        detectImportPlan(extractRoot)?.let { return it }

        val candidateChildren = extractRoot.listFiles()
            ?.filterNot { isMetadataEntry(it.name) }
            .orEmpty()

        if (candidateChildren.size == 1) {
            val wrappedRoot = candidateChildren.single()
            if (wrappedRoot.isDirectory) {
                detectImportPlan(wrappedRoot)?.let { return it }
            }
        }

        throw SettingsDataException("导入包里没有可恢复的 Tavern 用户数据。")
    }

    private fun detectImportPlan(root: File): ArchiveImportPlan? {
        val topLevelEntries = root.listFiles()
            ?.filterNot { isMetadataEntry(it.name) }
            .orEmpty()
        val layoutEntries = topLevelEntries.filterNot { it.isFile && it.name == rootConfigFileName }
        if (layoutEntries.isEmpty()) {
            return null
        }

        val managedDirectorySet = TavernConfigRepository.managedTopLevelDirectories.toSet()
        if (layoutEntries.all { it.isDirectory && it.name in managedDirectorySet }) {
            return ArchiveImportPlan(ArchiveLayout.MANAGED_ROOT, root)
        }

        if (isPublicExtensionsDataRoot(root, layoutEntries)) {
            return ArchiveImportPlan(ArchiveLayout.PUBLIC_EXTENSIONS_DATA_ROOT, root)
        }

        if (layoutEntries.all(::isUpstreamUserBackupEntry)) {
            return ArchiveImportPlan(ArchiveLayout.UPSTREAM_USER_ROOT, root)
        }

        return null
    }

    private fun isMetadataEntry(name: String): Boolean {
        return name == "__MACOSX" || name == ".DS_Store"
    }

    private fun isUpstreamUserBackupEntry(entry: File): Boolean {
        return if (entry.isDirectory) {
            entry.name in upstreamUserBackupDirectories
        } else {
            isUpstreamUserBackupFile(entry.name)
        }
    }

    private fun isUpstreamUserBackupFile(name: String): Boolean {
        if (name.startsWith('.')) {
            return false
        }

        return name.endsWith(".json", ignoreCase = true) ||
            name.endsWith(".log", ignoreCase = true) ||
            name.endsWith(".txt", ignoreCase = true)
    }

    private fun inferSourceUserId(sourceUri: Uri): String? {
        val displayName = appContext.contentResolver.query(
            sourceUri,
            arrayOf(OpenableColumns.DISPLAY_NAME),
            null,
            null,
            null
        )?.use { cursor ->
            val nameIndex = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            if (nameIndex >= 0 && cursor.moveToFirst()) {
                cursor.getString(nameIndex)
            } else {
                null
            }
        } ?: sourceUri.lastPathSegment?.substringAfterLast('/')

        val baseName = displayName?.substringBeforeLast('.', displayName)?.trim().orEmpty()
        if (baseName.isBlank()) {
            return null
        }

        val normalized = baseName.replace(Regex("-\\d{8}-\\d{6}$"), "").trim()
        return normalized.ifBlank { null }
    }

    private fun isPublicExtensionsDataRoot(root: File, topLevelEntries: List<File>): Boolean {
        val allowedTopLevelNames = setOf("config", "data", "plugins", "public")
        if (!topLevelEntries.all { it.isDirectory && it.name in allowedTopLevelNames }) {
            return false
        }

        if (!File(root, "config").isDirectory || !File(root, "data").isDirectory) {
            return false
        }

        val publicRoot = File(root, "public")
        if (!publicRoot.isDirectory) {
            return false
        }

        val fullExtensionsRoot = File(publicRoot, "scripts/extensions")
        val thirdPartyRoot = File(fullExtensionsRoot, "third-party")
        if (!fullExtensionsRoot.isDirectory) {
            return false
        }

        val normalizedExpectedPaths = setOf(
            publicRoot.invariantSeparatorsPath,
            File(publicRoot, "scripts").invariantSeparatorsPath,
            fullExtensionsRoot.invariantSeparatorsPath,
            thirdPartyRoot.invariantSeparatorsPath
        )

        return publicRoot.walkTopDown()
            .filter { it != publicRoot }
            .all { child ->
                child.invariantSeparatorsPath in normalizedExpectedPaths ||
                    child.toPath().startsWith(fullExtensionsRoot.toPath())
            }
    }

    private fun replaceWithImportedRootConfig(
        paths: TavernStoragePaths,
        importPlan: ArchiveImportPlan,
        replaceContent: () -> Unit
    ) {
        replaceContentWithImportedRootConfig(
            paths = paths,
            importedRootConfig = importPlan.rootConfigSource(),
            replaceContent = replaceContent
        )
    }

    private fun replaceManagedData(paths: TavernStoragePaths, importPlan: ArchiveImportPlan) {
        val builtinTargetRoot = File(paths.serverDir, "public/scripts/extensions")
        val builtinBackupRoot = File(paths.dataRoot, "server-import-builtin-extensions-backup-${System.currentTimeMillis()}")

        backupBuiltinExtensionsOverlay(builtinTargetRoot, builtinBackupRoot)
        try {
            val targets = TavernConfigRepository.managedTopLevelDirectories.filterNot { it == "config" }
                .map(paths::managedDirectory)
            replaceDirectories(targets) { target, staged ->
                val imported = importPlan.managedDirectory(target.name)
                if (target.name == "extensions") {
                    restoreExtensionsWithLayout(staged, builtinTargetRoot, imported, importPlan.layout)
                } else if (imported.isDirectory) {
                    copyDirectoryChildren(imported, staged)
                }
                if (target == paths.userDataDir) {
                    val identity = File(target, UserDataStorage.MARKER)
                    if (identity.exists()) identity.copyTo(File(staged, identity.name), overwrite = false)
                }
            }
        } catch (exception: Exception) {
            restoreBuiltinExtensionsOverlayFromBackup(builtinBackupRoot, builtinTargetRoot)
            builtinBackupRoot.deleteRecursively()
            throw exception
        }
        builtinBackupRoot.deleteRecursively()
    }

    private fun restoreExtensionsWithLayout(
        thirdPartyTargetRoot: File, builtinTargetRoot: File, importedDirectory: File, layout: ArchiveLayout
    ) {
        when (layout) {
            ArchiveLayout.MANAGED_ROOT -> restoreManagedRootExtensions(importedDirectory, thirdPartyTargetRoot, builtinTargetRoot)
            ArchiveLayout.PUBLIC_EXTENSIONS_DATA_ROOT -> restorePublicRootExtensions(importedDirectory, thirdPartyTargetRoot, builtinTargetRoot)
            ArchiveLayout.UPSTREAM_USER_ROOT -> Unit
        }
    }

    private fun restoreManagedRootExtensions(importedDirectory: File, thirdPartyTargetRoot: File, builtinTargetRoot: File) {
        if (!importedDirectory.exists()) {
            return
        }

        val thirdPartySource = File(importedDirectory, "third-party")
        val hasStructuredLayout = thirdPartySource.isDirectory || File(importedDirectory, "builtin").isDirectory

        if (!hasStructuredLayout) {
            // 旧式平铺结构：整个 importedDirectory 就是 third-party 扩展
            importedDirectory.copyRecursively(thirdPartyTargetRoot, overwrite = true)
            return
        }

        if (thirdPartySource.isDirectory) {
            copyDirectoryChildren(thirdPartySource, thirdPartyTargetRoot)
        }

        // 仅覆盖内置扩展目录中的文件，不触碰 third-party（它是 symlink）。
        val builtinSource = File(importedDirectory, "builtin")
        if (builtinSource.isDirectory) {
            restoreBuiltinExtensionsOverlay(builtinSource, builtinTargetRoot)
        }
    }

    private fun restorePublicRootExtensions(importedPublicExtensionsRoot: File, thirdPartyTargetRoot: File, builtinTargetRoot: File) {
        if (!importedPublicExtensionsRoot.isDirectory) {
            return
        }

        val thirdPartySource = File(importedPublicExtensionsRoot, "third-party")
        if (thirdPartySource.isDirectory) {
            copyDirectoryChildren(thirdPartySource, thirdPartyTargetRoot)
        }

        // public/scripts/extensions 下除 third-party 外的目录，按覆盖方式恢复到程序层。
        restoreBuiltinExtensionsOverlay(importedPublicExtensionsRoot, builtinTargetRoot)
    }

    private fun restoreBuiltinExtensionsOverlay(sourceRoot: File, builtinTargetRoot: File) {
        if (!sourceRoot.isDirectory || !builtinTargetRoot.isDirectory) {
            return
        }

        for (child in sourceRoot.listFiles().orEmpty()) {
            if (child.name == "third-party") {
                continue
            }

            val targetChild = File(builtinTargetRoot, child.name)
            if (targetChild.exists()) {
                targetChild.deleteRecursively()
            }

            if (child.isDirectory) {
                child.copyRecursively(targetChild, overwrite = true)
            } else {
                targetChild.parentFile?.mkdirs()
                child.copyTo(targetChild, overwrite = true)
            }
        }
    }

    private fun copyDirectoryChildren(sourceRoot: File, targetRoot: File, shouldSkipName: (String) -> Boolean = { false }) {
        if (!sourceRoot.isDirectory) {
            return
        }

        targetRoot.mkdirs()
        for (child in sourceRoot.listFiles() ?: throw IOException("无法读取导入目录。")) {
            if (shouldSkipName(child.name)) {
                continue
            }

            val targetChild = File(targetRoot, child.name)
            if (child.isDirectory) {
                child.copyRecursively(targetChild, overwrite = false)
            } else {
                targetChild.parentFile?.mkdirs()
                child.copyTo(targetChild, overwrite = false)
            }
        }
    }

    private fun backupBuiltinExtensionsOverlay(sourceRoot: File, backupRoot: File) {
        backupRoot.deleteRecursively()
        backupRoot.mkdirs()
        copyDirectoryChildren(sourceRoot, backupRoot) { it == "third-party" }
    }

    private fun restoreBuiltinExtensionsOverlayFromBackup(backupRoot: File, targetRoot: File) {
        if (!backupRoot.exists()) {
            return
        }

        targetRoot.mkdirs()
        for (child in targetRoot.listFiles().orEmpty()) {
            if (child.name == "third-party") {
                continue
            }
            child.deleteRecursively()
        }
        copyDirectoryChildren(backupRoot, targetRoot)
    }

    private fun replaceUpstreamUserBackup(paths: TavernStoragePaths, extractRoot: File) {
        replaceDirectories(listOf(File(paths.userDataDir, defaultUserHandle))) { _, staged ->
            copyDirectoryChildren(extractRoot, staged)
        }
    }
}

internal fun deleteTree(root: File) {
    if (Files.isDirectory(root.toPath(), NOFOLLOW_LINKS)) {
        (root.listFiles() ?: throw IOException("无法读取目录：$root")).forEach(::deleteTree)
    }
    Files.deleteIfExists(root.toPath())
}

/** Stage beside each target, so rollback never needs a cross-volume move or a second copy. */
internal fun replaceDirectories(targets: List<File>, populate: (File, File) -> Unit) {
    class Change(val target: File, val work: File) {
        val staged = File(work, "new")
        val backup = File(work, "old")
        var saved = false
        var installed = false
        var keep = false
    }
    val changes = mutableListOf<Change>()
    try {
        for (target in targets) {
            val parent = requireNotNull(target.parentFile)
            parent.mkdirs()
            val change = Change(target, Files.createTempDirectory(parent.toPath(), ".import-").toFile())
            changes.add(change)
            check(change.staged.mkdir()) { "无法创建导入临时目录。" }
            populate(target, change.staged)
        }
        for (change in changes) {
            if (Files.exists(change.target.toPath(), NOFOLLOW_LINKS)) {
                Files.move(change.target.toPath(), change.backup.toPath())
                change.saved = true
            }
            Files.move(change.staged.toPath(), change.target.toPath())
            change.installed = true
        }
    } catch (failure: Throwable) {
        for (change in changes.asReversed()) {
            try {
                if (change.installed) Files.move(change.target.toPath(), change.staged.toPath())
                if (change.saved) Files.move(change.backup.toPath(), change.target.toPath())
            } catch (rollback: Exception) {
                change.keep = true
                failure.addSuppressed(rollback)
            }
        }
        throw failure
    } finally {
        changes.filterNot { it.keep }.forEach { runCatching { deleteTree(it.work) } }
    }
}

internal fun writeManagedDataArchive(paths: TavernStoragePaths, rawOutput: OutputStream) {
    ZipOutputStream(BufferedOutputStream(rawOutput)).use { zipOutput ->
        for (directoryName in TavernConfigRepository.managedTopLevelDirectories) {
            if (directoryName == "config") {
                writeRootConfigEntry(paths, zipOutput)
            } else {
                writeManagedDirectoryEntries(paths, directoryName, zipOutput)
            }
        }
    }
}

internal fun findImportedRootConfigFile(sourceRoot: File, managedConfigDirectory: File = File(sourceRoot, "config")): File? {
    val topLevelConfig = File(sourceRoot, "config.yaml")
    if (topLevelConfig.isFile) {
        return topLevelConfig
    }
    return File(managedConfigDirectory, "config.yaml").takeIf { it.isFile }
}

internal fun replaceContentWithImportedRootConfig(
    paths: TavernStoragePaths,
    importedRootConfig: File?,
    replaceContent: () -> Unit
) {
    val backupFile = backupRootConfig(paths)
    try {
        importedRootConfig?.let { TavernRootConfigFiles.replaceRootConfigFrom(paths, it) }
        replaceContent()
    } catch (exception: Exception) {
        restoreRootConfig(paths, backupFile)
        throw exception
    } finally {
        backupFile?.delete()
    }
}

private fun backupRootConfig(paths: TavernStoragePaths): File? {
    val rootConfig = TavernRootConfigFiles.rootConfigFile(paths)
    if (!rootConfig.isFile) {
        return null
    }
    val backupFile = File(paths.dataRoot, "root-config-import-backup-${System.currentTimeMillis()}.yaml")
    backupFile.parentFile?.mkdirs()
    rootConfig.copyTo(backupFile, overwrite = true)
    return backupFile
}

private fun restoreRootConfig(paths: TavernStoragePaths, backupFile: File?) {
    if (backupFile?.isFile == true) {
        TavernRootConfigFiles.replaceRootConfigFrom(paths, backupFile)
    } else {
        TavernRootConfigFiles.rootConfigFile(paths).delete()
    }
}

private fun writeRootConfigEntry(paths: TavernStoragePaths, zipOutput: ZipOutputStream) {
    val rootConfigFile = TavernRootConfigFiles.ensureRootConfigFile(paths)
    zipOutput.putNextEntry(ZipEntry("config/"))
    zipOutput.closeEntry()
    zipOutput.putNextEntry(ZipEntry("config/config.yaml"))
    rootConfigFile.inputStream().use { input ->
        input.copyTo(zipOutput)
    }
    zipOutput.closeEntry()
}

private fun writeManagedDirectoryEntries(
    paths: TavernStoragePaths,
    directoryName: String,
    zipOutput: ZipOutputStream
) {
    val sourceDirectory = paths.managedDirectory(directoryName)
    if (!sourceDirectory.exists()) {
        zipOutput.putNextEntry(ZipEntry("$directoryName/"))
        zipOutput.closeEntry()
        return
    }

    val children = sourceDirectory.walkTopDown()
        .onFail { _, error -> throw error }
        .filterNot { directoryName == "data" && it == File(sourceDirectory, UserDataStorage.MARKER) }
        .sortedBy { it.absolutePath }.toList()
    if (children.size == 1) {
        zipOutput.putNextEntry(ZipEntry("$directoryName/"))
        zipOutput.closeEntry()
    }

    for (file in children) {
        if (file == sourceDirectory) {
            continue
        }

        val relativePath = "$directoryName/${file.relativeTo(sourceDirectory).invariantSeparatorsPath}"
        if (file.isDirectory) {
            if (file.listFiles().isNullOrEmpty()) {
                zipOutput.putNextEntry(ZipEntry("$relativePath/"))
                zipOutput.closeEntry()
            }
            continue
        }

        zipOutput.putNextEntry(ZipEntry(relativePath))
        file.inputStream().use { input ->
            input.copyTo(zipOutput)
        }
        zipOutput.closeEntry()
    }
}
