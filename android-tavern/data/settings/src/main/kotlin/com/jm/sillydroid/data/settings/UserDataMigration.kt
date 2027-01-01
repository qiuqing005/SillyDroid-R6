package com.jm.sillydroid.data.settings

import com.jm.sillydroid.core.common.UserDataStorage
import com.jm.sillydroid.core.common.UserDataStorage.Location
import java.io.DataInputStream
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.nio.file.attribute.BasicFileAttributes

/** The old tree is never moved, merged or deleted, even when returning to private storage. */
internal class UserDataMigration(
    private val storage: UserDataStorage,
    private val availableBytes: (File) -> Long = { it.usableSpace }
) {
    fun checkTarget(source: Location, target: Location) {
        storage.verify(source)
        if (target.shared) storage.checkSharedPath(target.directory)
        val root = requireNotNull(target.directory.parentFile)
        val parent = requireNotNull(root.parentFile)
        check(parent.isDirectory && parent.canWrite()) { "目标目录无法直接写入，请检查文件权限或选择其他本机文件夹。" }
        check(Files.notExists(root.toPath(), NOFOLLOW_LINKS)) { "目标已有 SillyDroid 目录，不会覆盖。请选择其他文件夹。" }
        check(!parent.canonicalFile.toPath().startsWith(source.directory.canonicalFile.toPath()) &&
            generateSequence(parent) { it.parentFile }.none {
                File(it, UserDataStorage.MARKER).exists() || File(it, "data/${UserDataStorage.MARKER}").exists()
            }
        ) { "不能在现有酒馆数据内创建另一份数据。" }
    }

    fun checkFileOperations(target: Location) {
        val parent = requireNotNull(target.directory.parentFile?.parentFile)
        val probe = Files.createTempDirectory(parent.toPath(), ".sillydroid-check-")
        val source = probe.resolve("new.json")
        val dest = probe.resolve("saved.json")
        try {
            Files.write(dest, byteArrayOf(0), CREATE_NEW)
            Files.write(source, byteArrayOf(1), CREATE_NEW)
            Files.move(source, dest, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
            check(Files.readAllBytes(dest).contentEquals(byteArrayOf(1))) { "目标不支持酒馆文件读写。" }
        } finally {
            Files.deleteIfExists(source)
            Files.deleteIfExists(dest)
            Files.deleteIfExists(probe)
        }
    }

    fun copyAndSwitch(
        source: Location,
        target: Location,
        progress: (String) -> Unit,
        checkActive: () -> Unit,
        beforePublish: () -> Unit = {}
    ) {
        checkTarget(source, target)
        val root = requireNotNull(target.directory.parentFile)
        val work = File(root.parentFile, ".sillydroid-${target.id}")
        val data = File(work, "data")
        progress("正在检查文件和剩余空间")
        val index = scan(source.directory, checkActive)
        check(source.id != null || UserDataStorage.MARKER !in index) { "原目录包含保留的文件名，未切换数据。" }
        val bytes = index.values.sumOf { it.size }
        check(bytes + 1024 * 1024 <= availableBytes(requireNotNull(root.parentFile))) { "目标空间不足，请腾出空间后重试。" }
        check(work.mkdir()) { "无法创建临时目录，请检查读写权限。" }
        val created = mutableListOf(work)
        try {
            fun newFile(file: File, text: String) {
                Files.write(file.toPath(), text.toByteArray(), CREATE_NEW)
                created.add(file)
            }
            newFile(File(work, ".nomedia"), "")
            val buffer = ByteArray(128 * 1024)
            val total = index.size
            index.entries.forEachIndexed { i, (relative, entry) ->
                checkActive()
                if (i % 100 == 0) progress("正在复制 ${i + 1} / $total")
                val dest = if (relative.isEmpty()) data else File(data, relative)
                if (entry.directory) {
                    check(dest.mkdir()) { "无法创建目录，文件名可能存在冲突。" }
                    created.add(dest)
                } else {
                    val sourceFile = File(source.directory, relative)
                    Files.newOutputStream(dest.toPath(), CREATE_NEW).use { output ->
                        created.add(dest)
                        readChunks(sourceFile, buffer, checkActive) { count -> output.write(buffer, 0, count) }
                    }
                    dest.setLastModified(entry.modified)
                }
            }
            progress("正在校验 $total 个文件和目录")
            val copied = scan(data, checkActive)
            check(index.keys == copied.keys) { "目标文件列表不完整，已取消切换。" }
            val readBack = ByteArray(buffer.size)
            index.entries.forEachIndexed { i, (relative, entry) ->
                if (i % 100 == 0) progress("正在校验 ${i + 1} / $total")
                val dest = copied.getValue(relative)
                check(entry.directory == dest.directory && entry.size == dest.size) { "复制后文件大小不一致。" }
                if (!entry.directory) {
                    DataInputStream(Files.newInputStream(File(data, relative).toPath(), NOFOLLOW_LINKS)).use { written ->
                        readChunks(File(source.directory, relative), buffer, checkActive) { count ->
                            written.readFully(readBack, 0, count)
                            check(ByteBuffer.wrap(buffer, 0, count) == ByteBuffer.wrap(readBack, 0, count)) {
                                "复制内容不一致，已取消切换。"
                            }
                        }
                        check(written.read() == -1) { "目标文件已改变，已取消切换。" }
                    }
                }
            }
            check(index == scan(source.directory, checkActive) && copied == scan(data, checkActive)) {
                "复制期间数据发生变化，请关闭其他文件操作后重试。"
            }
            beforePublish()
            checkActive()
            check(storage.selected() == source) { "迁移期间数据位置发生变化，已取消切换。" }
            checkTarget(source, target)
            val marker = File(data, UserDataStorage.MARKER)
            if (source.id != null) {
                check(marker.delete()) { "无法更新新目录标识。" }
            }
            newFile(marker, requireNotNull(target.id))
            Files.move(work.toPath(), root.toPath())
            // If recording the pointer fails, keep the complete, verified copy for manual recovery.
            created.clear()
            storage.activate(target)
        } catch (error: IOException) {
            throw SettingsDataException("迁移未完成，仍使用原目录。请检查空间、文件名和存储权限。${error.message.orEmpty()}")
        } finally {
            // Remove only entries created by this attempt. Never follow links or clear the selected parent.
            created.asReversed().forEach { it.delete() }
        }
    }

    private data class Entry(val directory: Boolean, val size: Long, val modified: Long)

    private fun scan(root: File, checkActive: () -> Unit): Map<String, Entry> {
        val entries = linkedMapOf<String, Entry>()
        fun visit(file: File) {
            checkActive()
            val attributes = Files.readAttributes(file.toPath(), BasicFileAttributes::class.java, NOFOLLOW_LINKS)
            check(attributes.isDirectory || attributes.isRegularFile) { "数据包含链接或特殊文件，为保护原数据已停止迁移。" }
            val key = file.relativeTo(root).path
            entries[key] = Entry(attributes.isDirectory, if (attributes.isDirectory) 0 else attributes.size(), file.lastModified())
            if (attributes.isDirectory) {
                val children = file.listFiles() ?: throw IOException("无法读取目录：${file.name}")
                children.forEach(::visit)
            }
        }
        visit(root)
        return entries
    }

    private inline fun readChunks(file: File, buffer: ByteArray, checkActive: () -> Unit, consume: (Int) -> Unit) {
        Files.newInputStream(file.toPath(), NOFOLLOW_LINKS).use { input ->
            while (true) {
                checkActive()
                val count = input.read(buffer)
                if (count < 0) break
                consume(count)
            }
        }
    }
}
