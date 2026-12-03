package com.suixing.agent.skills

import com.suixing.agent.core.NativeCore
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import okio.Buffer

internal object NativeSkillCatalogJni {
    external fun nativeDocument(text: String): ByteArray?
    external fun nativeOneLine(text: String, limit: Int): String?
    external fun nativeCatalog(metadata: ByteArray): String?
    external fun nativeHeaderEndOffset(text: String, eof: Boolean): Long
    external fun nativeComposeSkill(id: String, description: String, body: String): String?
    external fun nativeSkillSourceOf(raw: String): Int
    external fun nativeSkillAdmissionPolicy(external: Boolean, sourceCode: Int): Int
    external fun nativePruneSkillState(request: ByteArray): IntArray?
    external fun nativeSanitizeSkillId(id: String): String?
    external fun nativeSkillIdFromUrl(request: ByteArray): String?
}

internal data class NativeSkillDocument(
    val metadata: Map<String, String>,
    val body: String,
    val name: String?,
    val description: String,
)

/** Pure document ranges and catalogue metadata; filesystem/state/installation stay in SkillStore. */
internal object NativeSkillCatalog {
    private const val MAGIC = 0x314B5853
    private const val MAGIC_PRUNE = 0x324B5853
    private const val MAGIC_URL_ID = 0x334B5853
    private const val MAX_UNITS = 2 * 1024 * 1024
    private const val MAX_METADATA_BYTES = 8 * 1024 * 1024
    private const val MAX_ENTRIES = 4096
    private const val MAX_SKILLS = 16_384
    private const val MAX_KEYS = 65_536

    fun document(text: String): NativeSkillDocument? {
        if (!NativeCore.available || text.length > MAX_UNITS) return null
        val bytes = try { NativeSkillCatalogJni.nativeDocument(text) }
            catch (_: UnsatisfiedLinkError) { return null } ?: return null
        fun valid(condition: Boolean) {
            if (!condition) throw IOException("原生技能文档响应无效")
        }
        valid(bytes.size in 32..(32 + MAX_ENTRIES * 16))
        val input = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        fun integer(): Int { valid(input.remaining() >= 4); return input.int }
        fun range(start: Int, length: Int): String {
            valid(start >= 0 && length >= 0 && start.toLong() + length <= text.length)
            return text.substring(start, start + length)
        }
        valid(integer() == MAGIC)
        val body = range(integer(), integer())
        val nameStart = integer()
        val nameLength = integer()
        val name = if (nameStart == -1) {
            valid(nameLength == 0)
            null
        } else range(nameStart, nameLength)
        val description = range(integer(), integer())
        val count = integer()
        valid(count in 0..MAX_ENTRIES && input.remaining().toLong() == count * 16L)
        val metadata = LinkedHashMap<String, String>()
        repeat(count) {
            val key = range(integer(), integer())
            val value = range(integer(), integer())
            valid(!metadata.containsKey(key))
            metadata[key] = value
        }
        valid(!input.hasRemaining())
        return NativeSkillDocument(metadata, body, name, description)
    }

    /** Only the unchanged default Java regex contract is eligible for the native fixed scanner. */
    fun oneLine(raw: String, limit: Int, regexCompatible: Boolean): String? {
        if (!regexCompatible || limit < 0 || raw.length > MAX_UNITS || !NativeCore.available) return null
        return try { NativeSkillCatalogJni.nativeOneLine(raw, limit) }
            catch (_: UnsatisfiedLinkError) { null }
    }

    fun catalog(skills: List<Skill>, preamble: String, regexCompatible: Boolean): String? {
        if (!regexCompatible || skills.size > MAX_SKILLS || !NativeCore.available) return null
        val keys = ArrayList<String>()
        val indices = LinkedHashMap<String, Int>()
        var poolBytes = 0L
        fun key(value: String): Int {
            indices[value]?.let { return it }
            val added = 4L + value.length * 2L
            if (keys.size >= MAX_KEYS || poolBytes + added > MAX_METADATA_BYTES) throw MetadataLimit()
            poolBytes += added
            val index = keys.size
            keys += value
            indices[value] = index
            return index
        }
        val metadata = try {
            val preambleIndex = key(preamble)
            val rows = IntArray(skills.size * 3)
            skills.forEachIndexed { index, skill ->
                rows[index * 3] = key(skill.id)
                rows[index * 3 + 1] = key(skill.name)
                rows[index * 3 + 2] = key(skill.description)
            }
            if (20L + poolBytes + rows.size * 4L > MAX_METADATA_BYTES) throw MetadataLimit()
            val output = Buffer().writeIntLe(MAGIC).writeIntLe(SKILL_LINE_CHARS)
                .writeIntLe(keys.size).writeIntLe(skills.size).writeIntLe(preambleIndex)
            for (value in keys) {
                output.writeIntLe(value.length)
                for (unit in value) output.writeShortLe(unit.code)
            }
            rows.forEach { output.writeIntLe(it) }
            output.readByteArray()
        } catch (_: MetadataLimit) {
            return null
        }
        return try { NativeSkillCatalogJni.nativeCatalog(metadata) }
            catch (_: UnsatisfiedLinkError) { null }
    }

    fun headerEndOffset(text: String, eof: Boolean): Long? {
        if (!NativeCore.available || text.length > MAX_UNITS) return null
        val packed = try {
            NativeSkillCatalogJni.nativeHeaderEndOffset(text, eof)
        } catch (_: UnsatisfiedLinkError) {
            return null
        }
        return if (packed >= 0L) packed else null
    }

    fun composeSkill(id: String, description: String, body: String): String? {
        if (!NativeCore.available ||
            id.length > MAX_UNITS ||
            description.length > MAX_UNITS ||
            body.length > MAX_UNITS
        ) return null
        return try {
            NativeSkillCatalogJni.nativeComposeSkill(id, description, body)
        } catch (_: UnsatisfiedLinkError) {
            null
        }
    }

    fun skillSourceOf(raw: String): SkillSource? {
        if (!NativeCore.available || raw.length > MAX_UNITS) return null
        val code = try {
            NativeSkillCatalogJni.nativeSkillSourceOf(raw)
        } catch (_: UnsatisfiedLinkError) {
            return null
        }
        return when (code) {
            0 -> SkillSource.USER
            1 -> SkillSource.DOWNLOADED
            2 -> SkillSource.BUILTIN
            else -> null
        }
    }

    fun admissionPolicy(external: Boolean, source: SkillSource): Pair<Boolean, SkillSource>? {
        if (!NativeCore.available) return null
        val sourceCode = when (source) {
            SkillSource.USER -> 0
            SkillSource.DOWNLOADED -> 1
            SkillSource.BUILTIN -> 2
        }
        val bits = try {
            NativeSkillCatalogJni.nativeSkillAdmissionPolicy(external, sourceCode)
        } catch (_: UnsatisfiedLinkError) {
            return null
        }
        if (bits < 0) return null
        val disabled = (bits and 1) != 0
        val effective = when ((bits ushr 1) and 3) {
            1 -> SkillSource.DOWNLOADED
            2 -> SkillSource.BUILTIN
            else -> SkillSource.USER
        }
        return disabled to effective
    }

    fun pruneState(
        disabled: Set<String>,
        origins: Map<String, SkillOrigin>,
        live: Set<String>,
    ): SkillState? {
        if (!NativeCore.available) return null
        if (disabled.size > MAX_KEYS || origins.size > MAX_KEYS || live.size > MAX_KEYS) return null
        val disabledList = disabled.toList()
        val originEntries = origins.entries.toList()
        var totalBytes = 16L
        fun addBytes(value: String): Boolean {
            totalBytes += 4L + value.length * 2L
            return totalBytes <= MAX_METADATA_BYTES
        }
        for (item in disabledList) if (!addBytes(item)) return null
        for (entry in originEntries) if (!addBytes(entry.key)) return null
        for (item in live) if (!addBytes(item)) return null

        val out = Buffer().writeIntLe(MAGIC_PRUNE)
            .writeIntLe(disabledList.size)
            .writeIntLe(originEntries.size)
            .writeIntLe(live.size)
        fun writeUtf16(s: String) {
            out.writeIntLe(s.length)
            for (unit in s) out.writeShortLe(unit.code)
        }
        for (item in disabledList) writeUtf16(item)
        for (entry in originEntries) writeUtf16(entry.key)
        for (item in live) writeUtf16(item)

        val words = try {
            NativeSkillCatalogJni.nativePruneSkillState(out.readByteArray())
        } catch (_: UnsatisfiedLinkError) {
            return null
        } ?: return null
        if (words.size < 2) return null
        val keptDisabledCount = words[0]
        val keptOriginCount = words[1]
        if (keptDisabledCount !in 0..disabledList.size ||
            keptOriginCount !in 0..originEntries.size ||
            words.size != 2 + keptDisabledCount + keptOriginCount
        ) {
            return null
        }
        val nextDisabled = LinkedHashSet<String>(keptDisabledCount)
        for (i in 0 until keptDisabledCount) {
            val idx = words[2 + i]
            if (idx !in disabledList.indices) return null
            nextDisabled.add(disabledList[idx])
        }
        val nextOrigins = LinkedHashMap<String, SkillOrigin>(keptOriginCount)
        val originOffset = 2 + keptDisabledCount
        for (i in 0 until keptOriginCount) {
            val idx = words[originOffset + i]
            if (idx !in originEntries.indices) return null
            val entry = originEntries[idx]
            nextOrigins[entry.key] = entry.value
        }
        return SkillState(disabled = nextDisabled, origins = nextOrigins)
    }

    fun sanitizeSkillId(id: String): String? {
        if (!NativeCore.available || id.length > MAX_UNITS) return null
        return try {
            NativeSkillCatalogJni.nativeSanitizeSkillId(id)
        } catch (_: UnsatisfiedLinkError) {
            null
        }
    }

    fun skillIdFromUrl(url: String, taken: Set<String>): String? {
        if (!NativeCore.available || url.length > MAX_UNITS || taken.size > MAX_KEYS) return null
        var totalBytes = 12L + url.length * 2L
        if (totalBytes > MAX_METADATA_BYTES) return null
        for (item in taken) {
            totalBytes += 4L + item.length * 2L
            if (totalBytes > MAX_METADATA_BYTES) return null
        }
        val out = Buffer().writeIntLe(MAGIC_URL_ID)
        out.writeIntLe(url.length)
        for (unit in url) out.writeShortLe(unit.code)
        out.writeIntLe(taken.size)
        for (item in taken) {
            out.writeIntLe(item.length)
            for (unit in item) out.writeShortLe(unit.code)
        }
        return try {
            NativeSkillCatalogJni.nativeSkillIdFromUrl(out.readByteArray())
        } catch (_: UnsatisfiedLinkError) {
            null
        }
    }

    private class MetadataLimit : RuntimeException()
}
