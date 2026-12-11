package com.suixing.agent.data

import com.suixing.agent.core.encodeCoreBytes
import com.suixing.agent.core.formatHexLower
import com.suixing.agent.core.AtomicFiles
import com.suixing.agent.core.NativeCore
import java.io.File
import java.io.IOException
import java.nio.file.Files
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** Durable token summaries only; deleting a conversation does not retain its text or files. */
internal class DeletedUsageStore(private val directory: File) {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    fun read(issues: MutableList<String>): MutableMap<String, ChatUsage> {
        when (val native = NativeUsageCache.scanDeletedDir(directory)) {
            is NativeUsageCache.DeletedScanOutcome.Loaded -> {
                repeat(native.corruptCount) {
                    issues += "部分已删除会话的用量记录无法读取，已保留原文件。"
                }
                return native.entries
            }
            NativeUsageCache.DeletedScanOutcome.Missing -> return linkedMapOf()
            NativeUsageCache.DeletedScanOutcome.Fallback -> Unit
        }
        val files = directory.listFiles { file -> file.extension == "json" }
            ?: if (!directory.exists()) emptyArray() else throw IOException("无法读取已删除会话的用量记录。")
        val entries = linkedMapOf<String, ChatUsage>()
        for (file in files) {
            try {
                val text = Files.readAllBytes(file.toPath()).decodeToString()
                val entry = json.decodeFromString(DeletedUsageEntry.serializer(), text)
                require(entry.id.isNotBlank() && entry.usage.deletedAt > 0L)
                entries[entry.id] = entry.usage
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                issues += "部分已删除会话的用量记录无法读取，已保留原文件。"
            }
        }
        return entries
    }

    fun save(id: String, usage: ChatUsage, zoneId: String): ChatUsage {
        if (!directory.isDirectory && !directory.mkdirs()) throw IOException("无法保存删除前的用量记录。")
        val saved = usage.copy(deletedAt = usage.deletedAt.takeIf { it > 0L }
            ?: System.currentTimeMillis().coerceAtLeast(1L))
        val native = NativeUsageCache.encodeDeletedUsage(id, saved, zoneId)
        if (native != null) {
            AtomicFiles.writeBytes(File(directory, native.fileName), native.jsonBytes)
            return saved
        }
        val name = formatHexLower(NativeCore.sha256Digest(id.toByteArray(Charsets.UTF_8)))
        AtomicFiles.writeBytes(File(directory, "$name.json"),
            json.encodeCoreBytes(DeletedUsageEntry.serializer(), DeletedUsageEntry(id, saved, zoneId)))
        return saved
    }
}

@Serializable
private data class DeletedUsageEntry(val id: String, val usage: ChatUsage, val zoneId: String)
