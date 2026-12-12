package com.suixing.agent.data

import androidx.annotation.Keep
import com.suixing.agent.core.NativeCore
import com.suixing.agent.core.NativeJsonTree
import com.suixing.agent.plugins.KnownPlugins
import com.suixing.agent.plugins.PluginState
import com.suixing.agent.skills.SkillOrigin
import com.suixing.agent.ui.drawer.DrawerOrder
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

internal object NativeConfigStoresJni {
    // 1. McpStore
    external fun nativeReadMcpFile(
        pathUtf8: ByteArray, sink: NativeConfigStoresBufferSink<*>,
    ): Int

    external fun nativeDecodeMcp(
        bytes: ByteArray, sink: NativeConfigStoresBufferSink<*>,
    ): Int

    external fun nativeEncodeMcp(
        strings: Array<String?>, enabledFlags: IntArray, pretty: Boolean,
    ): ByteArray?

    // 2. PluginStore
    external fun nativeReadPluginStateFile(
        pathUtf8: ByteArray, sink: NativeConfigStoresBufferSink<*>,
    ): Int

    external fun nativeDecodePluginState(
        bytes: ByteArray, sink: NativeConfigStoresBufferSink<*>,
    ): Int

    external fun nativeEncodePluginState(
        enabled: Boolean, installedAt: Long, pretty: Boolean,
    ): ByteArray?

    external fun nativeReadKnownPluginsFile(
        pathUtf8: ByteArray, sink: NativeConfigStoresBufferSink<*>,
    ): Int

    external fun nativeDecodeKnownPlugins(
        bytes: ByteArray, sink: NativeConfigStoresBufferSink<*>,
    ): Int

    external fun nativeEncodeKnownPlugins(
        ids: Array<String?>, updatedAt: Long, pretty: Boolean,
    ): ByteArray?

    external fun nativeReadStringMapFile(
        pathUtf8: ByteArray, sink: NativeConfigStoresBufferSink<*>,
    ): Int

    external fun nativeDecodeStringMap(
        bytes: ByteArray, sink: NativeConfigStoresBufferSink<*>,
    ): Int

    external fun nativeEncodeStringMap(
        entries: Array<String?>, pairCount: Int, pretty: Boolean,
    ): ByteArray?

    // 3. SkillStore
    external fun nativeReadStringSetFile(
        pathUtf8: ByteArray, sink: NativeConfigStoresBufferSink<*>,
    ): Int

    external fun nativeDecodeStringSet(
        bytes: ByteArray, sink: NativeConfigStoresBufferSink<*>,
    ): Int

    external fun nativeEncodeStringSet(
        items: Array<String?>, pretty: Boolean,
    ): ByteArray?

    external fun nativeReadSkillOriginsFile(
        pathUtf8: ByteArray, sink: NativeConfigStoresBufferSink<*>,
    ): Int

    external fun nativeDecodeSkillOrigins(
        bytes: ByteArray, sink: NativeConfigStoresBufferSink<*>,
    ): Int

    external fun nativeEncodeSkillOrigins(
        strings: Array<String?>, ats: LongArray, pretty: Boolean,
    ): ByteArray?

    // 4. UserProfile
    external fun nativeReadProfileStateFile(
        pathUtf8: ByteArray, sink: NativeConfigStoresBufferSink<*>,
    ): Int

    external fun nativeDecodeProfileState(
        bytes: ByteArray, sink: NativeConfigStoresBufferSink<*>,
    ): Int

    external fun nativeEncodeProfileState(
        lastProfileAt: Long, profileTurnMark: Int,
    ): ByteArray?

    // 5. DrawerOrderStore
    external fun nativeReadDrawerOrderFile(
        pathUtf8: ByteArray, sink: NativeConfigStoresBufferSink<*>,
    ): Int

    external fun nativeDecodeDrawerOrder(
        bytes: ByteArray, sink: NativeConfigStoresBufferSink<*>,
    ): Int

    external fun nativeEncodeDrawerOrder(
        strings: Array<String?>, pinnedCount: Int, normalCount: Int,
    ): ByteArray?

    // 6. PerfMonitor
    external fun nativeReadPerfRecordsFile(
        pathUtf8: ByteArray, sink: NativeConfigStoresBufferSink<*>,
    ): Int

    external fun nativeDecodePerfRecords(
        bytes: ByteArray, sink: NativeConfigStoresBufferSink<*>,
    ): Int

    external fun nativeEncodePerfRecords(
        conversationIds: Array<String?>, longs: LongArray, ints: IntArray,
    ): ByteArray?
}

@Keep
internal class NativeConfigStoresBufferSink<T>(private val decode: (ByteBuffer) -> T) {
    var result: T? = null
        private set

    /** The native DirectByteBuffer is borrowed until this synchronous callback returns. */
    @Keep
    fun accept(input: ByteBuffer) {
        input.order(ByteOrder.LITTLE_ENDIAN)
        result = decode(input)
    }
}

/**
 * Zero-DOM Safe Rust wire bridge for persistent JSON config stores:
 * - [McpStore] (`mcp.json`)
 * - [com.suixing.agent.plugins.PluginStore] (`state.json`, `.known_plugins.json`, `env.json`)
 * - [com.suixing.agent.skills.SkillStore] (`skill-state.json`, `skill-origin.json`)
 * - [UserProfileStore] (`profile.state.json`)
 * - [com.suixing.agent.ui.drawer.DrawerOrderStore] (`drawer-order`)
 * - [PerfMonitor] (`perf.json`)
 *
 * Falls back cleanly to Kotlin `kotlinx.serialization` whenever the native library is unavailable
 * or any compatibility/parse/quarantine edge case arises.
 */
internal object NativeConfigStores {
    internal const val STATUS_OK = 0
    internal const val STATUS_FALLBACK = 4
    internal const val STATUS_MISSING = 5

    internal const val MAGIC_MCP = 0x3150434D // "MCP1"
    internal const val MAGIC_PLUGIN_STATE = 0x31535053 // "SPS1"
    internal const val MAGIC_KNOWN_PLUGINS = 0x314B5053 // "SPK1"
    internal const val MAGIC_STRING_MAP = 0x314D5353 // "SSM1"
    internal const val MAGIC_STRING_SET = 0x31535353 // "SSS1"
    internal const val MAGIC_SKILL_ORIGINS = 0x314F4B53 // "SKO1"
    internal const val MAGIC_PROFILE_STATE = 0x31535055 // "UPS1"
    internal const val MAGIC_DRAWER_ORDER = 0x314F4453 // "SDO1"
    internal const val MAGIC_PERF_RECORDS = 0x31465053 // "SPF1"

    // McpServerConfig wire flags
    internal const val MCP_TRANSPORT_STDIO = 0
    internal const val MCP_TRANSPORT_HTTP = 1
    internal const val MCP_TRANSPORT_CUSTOM = 2
    internal const val MCP_BIT_COMMAND = 1 shl 2
    internal const val MCP_BIT_URL = 1 shl 3
    internal const val MCP_BIT_ENV = 1 shl 4
    internal const val MCP_BIT_HEADERS = 1 shl 5
    internal const val MCP_BIT_DISABLED = 1 shl 6
    private const val MCP_ALL_BITS = (1 shl 7) - 1

    // SkillOrigin wire flags
    internal const val SKILL_SRC_USER = 0
    internal const val SKILL_SRC_DOWNLOADED = 1
    internal const val SKILL_SRC_BUILTIN = 2
    internal const val SKILL_SRC_CUSTOM = 3
    internal const val SKILL_BIT_URL = 1 shl 2
    internal const val SKILL_BIT_AT = 1 shl 3
    private const val SKILL_ALL_BITS = (1 shl 4) - 1

    // PerfRecord wire flags
    internal const val PERF_BIT_AT = 1 shl 0
    internal const val PERF_BIT_CONVERSATION_ID = 1 shl 1
    internal const val PERF_BIT_TTFT_MS = 1 shl 2
    internal const val PERF_BIT_TOTAL_MS = 1 shl 3
    internal const val PERF_BIT_PROMPT_TOKENS = 1 shl 4
    internal const val PERF_BIT_COMPLETION_TOKENS = 1 shl 5
    internal const val PERF_BIT_CACHED_TOKENS = 1 shl 6
    internal const val PERF_BIT_TOOL_ROUNDS = 1 shl 7
    internal const val PERF_BIT_WIRE_CHARS = 1 shl 8
    private const val PERF_ALL_BITS = (1 shl 9) - 1

    private const val MAX_PATH_BYTES = 4096
    private const val MAX_COLLECTION_ITEMS = 65_536
    private const val MAX_DIRECT_STRING_UNITS = 8 * 1_048_576

    internal sealed interface ReadResult<out T> {
        class Loaded<T>(val value: T) : ReadResult<T>
        object Missing : ReadResult<Nothing>
        object Fallback : ReadResult<Nothing>
    }

    internal sealed interface DecodeResult<out T> {
        class Loaded<T>(val value: T) : DecodeResult<T>
        object Fallback : DecodeResult<Nothing>
    }

    internal class PackedMcpEncode(
        val strings: Array<String?>,
        val enabledFlags: IntArray,
    )

    internal class PackedSkillOriginsEncode(
        val strings: Array<String?>,
        val ats: LongArray,
    )

    internal class PackedPerfRecordsEncode(
        val conversationIds: Array<String?>,
        val longs: LongArray,
        val ints: IntArray,
    )

    // ─── 1. McpStore ────────────────────────────────────────────────────────

    fun readMcpServers(file: File): ReadResult<List<McpServerConfig>> =
        readStoreFile(file, ::decodeMcpBuffer, NativeConfigStoresJni::nativeReadMcpFile)

    fun decodeMcpServers(bytes: ByteArray): DecodeResult<List<McpServerConfig>> =
        decodeStoreBytes(bytes, ::decodeMcpBuffer, NativeConfigStoresJni::nativeDecodeMcp)

    fun encodeMcpServers(configs: List<McpServerConfig>, pretty: Boolean = true): ByteArray? {
        if (!NativeCore.available || configs.size > MAX_COLLECTION_ITEMS) return null
        val packed = packMcpEncode(configs)
        return try {
            NativeConfigStoresJni.nativeEncodeMcp(packed.strings, packed.enabledFlags, pretty)
        } catch (_: UnsatisfiedLinkError) {
            null
        }
    }

    // ─── 2. PluginStore ─────────────────────────────────────────────────────

    fun readPluginState(file: File): ReadResult<PluginState> =
        readStoreFile(file, ::decodePluginStateBuffer, NativeConfigStoresJni::nativeReadPluginStateFile)

    fun decodePluginState(bytes: ByteArray): DecodeResult<PluginState> =
        decodeStoreBytes(bytes, ::decodePluginStateBuffer, NativeConfigStoresJni::nativeDecodePluginState)

    fun encodePluginState(state: PluginState, pretty: Boolean = true): ByteArray? {
        if (!NativeCore.available) return null
        return try {
            NativeConfigStoresJni.nativeEncodePluginState(state.enabled, state.installedAt, pretty)
        } catch (_: UnsatisfiedLinkError) {
            null
        }
    }

    fun readKnownPlugins(file: File): ReadResult<KnownPlugins> =
        readStoreFile(file, ::decodeKnownPluginsBuffer, NativeConfigStoresJni::nativeReadKnownPluginsFile)

    fun decodeKnownPlugins(bytes: ByteArray): DecodeResult<KnownPlugins> =
        decodeStoreBytes(bytes, ::decodeKnownPluginsBuffer, NativeConfigStoresJni::nativeDecodeKnownPlugins)

    fun encodeKnownPlugins(known: KnownPlugins, pretty: Boolean = true): ByteArray? {
        if (!NativeCore.available || known.ids.size > MAX_COLLECTION_ITEMS) return null
        val ids = Array<String?>(known.ids.size) { known.ids[it] }
        return try {
            NativeConfigStoresJni.nativeEncodeKnownPlugins(ids, known.updatedAt, pretty)
        } catch (_: UnsatisfiedLinkError) {
            null
        }
    }

    fun readStringMap(file: File): ReadResult<Map<String, String>> =
        readStoreFile(file, ::decodeStringMapBuffer, NativeConfigStoresJni::nativeReadStringMapFile)

    fun decodeStringMap(bytes: ByteArray): DecodeResult<Map<String, String>> =
        decodeStoreBytes(bytes, ::decodeStringMapBuffer, NativeConfigStoresJni::nativeDecodeStringMap)

    fun encodeStringMap(map: Map<String, String>, pretty: Boolean = true): ByteArray? {
        if (!NativeCore.available || map.size > MAX_COLLECTION_ITEMS) return null
        val entries = packStringMapEncode(map)
        return try {
            NativeConfigStoresJni.nativeEncodeStringMap(entries, map.size, pretty)
        } catch (_: UnsatisfiedLinkError) {
            null
        }
    }

    // ─── 3. SkillStore ──────────────────────────────────────────────────────

    fun readStringSet(file: File): ReadResult<Set<String>> =
        readStoreFile(file, ::decodeStringSetBuffer, NativeConfigStoresJni::nativeReadStringSetFile)

    fun decodeStringSet(bytes: ByteArray): DecodeResult<Set<String>> =
        decodeStoreBytes(bytes, ::decodeStringSetBuffer, NativeConfigStoresJni::nativeDecodeStringSet)

    fun encodeStringSet(items: Set<String>, pretty: Boolean = true): ByteArray? {
        if (!NativeCore.available || items.size > MAX_COLLECTION_ITEMS) return null
        val array = packStringSetEncode(items)
        return try {
            NativeConfigStoresJni.nativeEncodeStringSet(array, pretty)
        } catch (_: UnsatisfiedLinkError) {
            null
        }
    }

    fun readSkillOrigins(file: File): ReadResult<Map<String, SkillOrigin>> =
        readStoreFile(file, ::decodeSkillOriginsBuffer, NativeConfigStoresJni::nativeReadSkillOriginsFile)

    fun decodeSkillOrigins(bytes: ByteArray): DecodeResult<Map<String, SkillOrigin>> =
        decodeStoreBytes(bytes, ::decodeSkillOriginsBuffer, NativeConfigStoresJni::nativeDecodeSkillOrigins)

    fun encodeSkillOrigins(origins: Map<String, SkillOrigin>, pretty: Boolean = true): ByteArray? {
        if (!NativeCore.available || origins.size > MAX_COLLECTION_ITEMS) return null
        val packed = packSkillOriginsEncode(origins)
        return try {
            NativeConfigStoresJni.nativeEncodeSkillOrigins(packed.strings, packed.ats, pretty)
        } catch (_: UnsatisfiedLinkError) {
            null
        }
    }

    // ─── 4. UserProfile ─────────────────────────────────────────────────────

    fun readProfileState(file: File): ReadResult<ProfileState> =
        readStoreFile(file, ::decodeProfileStateBuffer, NativeConfigStoresJni::nativeReadProfileStateFile)

    fun decodeProfileState(bytes: ByteArray): DecodeResult<ProfileState> =
        decodeStoreBytes(bytes, ::decodeProfileStateBuffer, NativeConfigStoresJni::nativeDecodeProfileState)

    fun encodeProfileState(state: ProfileState): ByteArray? {
        if (!NativeCore.available) return null
        return try {
            NativeConfigStoresJni.nativeEncodeProfileState(state.lastProfileAt, state.profileTurnMark)
        } catch (_: UnsatisfiedLinkError) {
            null
        }
    }

    // ─── 5. DrawerOrderStore ────────────────────────────────────────────────

    fun readDrawerOrder(file: File): ReadResult<DrawerOrder> =
        readStoreFile(file, ::decodeDrawerOrderBuffer, NativeConfigStoresJni::nativeReadDrawerOrderFile)

    fun decodeDrawerOrder(bytes: ByteArray): DecodeResult<DrawerOrder> =
        decodeStoreBytes(bytes, ::decodeDrawerOrderBuffer, NativeConfigStoresJni::nativeDecodeDrawerOrder)

    fun encodeDrawerOrder(pinned: List<String>, normal: List<String>): ByteArray? {
        if (!NativeCore.available || pinned.size > MAX_COLLECTION_ITEMS || normal.size > MAX_COLLECTION_ITEMS) {
            return null
        }
        val strings = packDrawerOrderEncode(pinned, normal)
        return try {
            NativeConfigStoresJni.nativeEncodeDrawerOrder(strings, pinned.size, normal.size)
        } catch (_: UnsatisfiedLinkError) {
            null
        }
    }

    // ─── 6. PerfMonitor ─────────────────────────────────────────────────────

    fun readPerfRecords(file: File): ReadResult<List<PerfRecord>> =
        readStoreFile(file, ::decodePerfRecordsBuffer, NativeConfigStoresJni::nativeReadPerfRecordsFile)

    fun decodePerfRecords(bytes: ByteArray): DecodeResult<List<PerfRecord>> =
        decodeStoreBytes(bytes, ::decodePerfRecordsBuffer, NativeConfigStoresJni::nativeDecodePerfRecords)

    fun encodePerfRecords(records: List<PerfRecord>): ByteArray? {
        if (!NativeCore.available || records.size > MAX_COLLECTION_ITEMS) return null
        val packed = packPerfRecordsEncode(records)
        return try {
            NativeConfigStoresJni.nativeEncodePerfRecords(
                packed.conversationIds, packed.longs, packed.ints,
            )
        } catch (_: UnsatisfiedLinkError) {
            null
        }
    }

    // ─── Shared Native Dispatch Helpers ─────────────────────────────────────

    private inline fun <T> readStoreFile(
        file: File,
        noinline decode: (ByteBuffer) -> T,
        jniCall: (ByteArray, NativeConfigStoresBufferSink<T>) -> Int,
    ): ReadResult<T> {
        if (!NativeCore.available) return ReadResult.Fallback
        val pathUtf8 = file.path.toByteArray(Charsets.UTF_8)
        if (pathUtf8.isEmpty() || pathUtf8.size > MAX_PATH_BYTES) return ReadResult.Fallback
        val sink = NativeConfigStoresBufferSink(decode)
        val status = try {
            jniCall(pathUtf8, sink)
        } catch (_: UnsatisfiedLinkError) {
            return ReadResult.Fallback
        } catch (_: Exception) {
            return ReadResult.Fallback
        }
        return when (status) {
            STATUS_OK -> sink.result?.let { ReadResult.Loaded(it) } ?: ReadResult.Fallback
            STATUS_MISSING -> ReadResult.Missing
            else -> ReadResult.Fallback
        }
    }

    private inline fun <T> decodeStoreBytes(
        bytes: ByteArray,
        noinline decode: (ByteBuffer) -> T,
        jniCall: (ByteArray, NativeConfigStoresBufferSink<T>) -> Int,
    ): DecodeResult<T> {
        if (!NativeCore.available) return DecodeResult.Fallback
        val sink = NativeConfigStoresBufferSink(decode)
        val status = try {
            jniCall(bytes, sink)
        } catch (_: UnsatisfiedLinkError) {
            return DecodeResult.Fallback
        } catch (_: Exception) {
            return DecodeResult.Fallback
        }
        return if (status == STATUS_OK && sink.result != null) {
            DecodeResult.Loaded(sink.result!!)
        } else {
            DecodeResult.Fallback
        }
    }

    // ─── Binary Wire Decoders (DirectByteBuffer / heap ByteBuffer) ──────────

    private fun readByte(input: ByteBuffer): Int {
        NativeJsonTree.valid(input.hasRemaining())
        return input.get().toInt() and 0xFF
    }

    private fun readLong(input: ByteBuffer): Long {
        NativeJsonTree.valid(input.remaining() >= 8)
        return input.long
    }

    private fun readString(input: ByteBuffer): String {
        val length = NativeJsonTree.integer(input)
        NativeJsonTree.valid(length in 0..MAX_DIRECT_STRING_UNITS && length.toLong() * 2L <= input.remaining())
        if (length == 0) return ""
        if (length >= 64 && !input.hasArray()) {
            val chars = CharArray(length)
            input.asCharBuffer().get(chars)
            input.position(input.position() + length * 2)
            return String(chars)
        }
        return NativeJsonTree.readUtf16String(input, length)
    }

    internal fun decodeMcpBuffer(input: ByteBuffer): List<McpServerConfig> {
        NativeJsonTree.valid(NativeJsonTree.integer(input) == MAGIC_MCP)
        val count = NativeJsonTree.integer(input)
        NativeJsonTree.valid(count in 0..MAX_COLLECTION_ITEMS && count.toLong() * 8L <= input.remaining())
        if (count == 0) {
            NativeJsonTree.valid(!input.hasRemaining())
            return emptyList()
        }
        val list = ArrayList<McpServerConfig>(count)
        repeat(count) {
            val flags = NativeJsonTree.integer(input)
            NativeJsonTree.valid((flags and MCP_ALL_BITS.inv()) == 0)
            val transportCode = flags and 0x3
            NativeJsonTree.valid(transportCode <= MCP_TRANSPORT_CUSTOM)
            val name = readString(input)
            val transport = when (transportCode) {
                MCP_TRANSPORT_STDIO -> McpServerConfig.TRANSPORT_STDIO
                MCP_TRANSPORT_HTTP -> McpServerConfig.TRANSPORT_HTTP
                else -> readString(input)
            }
            val command = if ((flags and MCP_BIT_COMMAND) != 0) readString(input) else ""
            val url = if ((flags and MCP_BIT_URL) != 0) readString(input) else ""
            val env = if ((flags and MCP_BIT_ENV) != 0) readString(input) else ""
            val headers = if ((flags and MCP_BIT_HEADERS) != 0) readString(input) else ""
            val enabled = (flags and MCP_BIT_DISABLED) == 0
            list.add(
                McpServerConfig(
                    name = name,
                    transport = transport,
                    command = command,
                    url = url,
                    env = env,
                    headers = headers,
                    enabled = enabled,
                ),
            )
        }
        NativeJsonTree.valid(!input.hasRemaining())
        return list
    }

    internal fun decodePluginStateBuffer(input: ByteBuffer): PluginState {
        NativeJsonTree.valid(NativeJsonTree.integer(input) == MAGIC_PLUGIN_STATE)
        val enabledByte = readByte(input)
        NativeJsonTree.valid(enabledByte == 0 || enabledByte == 1)
        val installedAt = readLong(input)
        NativeJsonTree.valid(!input.hasRemaining())
        return PluginState(enabled = enabledByte != 0, installedAt = installedAt)
    }

    internal fun decodeKnownPluginsBuffer(input: ByteBuffer): KnownPlugins {
        NativeJsonTree.valid(NativeJsonTree.integer(input) == MAGIC_KNOWN_PLUGINS)
        val updatedAt = readLong(input)
        val count = NativeJsonTree.integer(input)
        NativeJsonTree.valid(count in 0..MAX_COLLECTION_ITEMS && count.toLong() * 4L <= input.remaining())
        val ids = if (count == 0) emptyList() else List(count) { readString(input) }
        NativeJsonTree.valid(!input.hasRemaining())
        return KnownPlugins(ids = ids, updatedAt = updatedAt)
    }

    internal fun decodeStringMapBuffer(input: ByteBuffer): Map<String, String> {
        NativeJsonTree.valid(NativeJsonTree.integer(input) == MAGIC_STRING_MAP)
        val count = NativeJsonTree.integer(input)
        NativeJsonTree.valid(count in 0..MAX_COLLECTION_ITEMS && count.toLong() * 8L <= input.remaining())
        if (count == 0) {
            NativeJsonTree.valid(!input.hasRemaining())
            return emptyMap()
        }
        val map = LinkedHashMap<String, String>(count)
        repeat(count) {
            val key = readString(input)
            val value = readString(input)
            map[key] = value
        }
        NativeJsonTree.valid(!input.hasRemaining())
        return map
    }

    internal fun decodeStringSetBuffer(input: ByteBuffer): Set<String> {
        NativeJsonTree.valid(NativeJsonTree.integer(input) == MAGIC_STRING_SET)
        val count = NativeJsonTree.integer(input)
        NativeJsonTree.valid(count in 0..MAX_COLLECTION_ITEMS && count.toLong() * 4L <= input.remaining())
        if (count == 0) {
            NativeJsonTree.valid(!input.hasRemaining())
            return emptySet()
        }
        val set = LinkedHashSet<String>(count)
        repeat(count) {
            set.add(readString(input))
        }
        NativeJsonTree.valid(!input.hasRemaining())
        return set
    }

    internal fun decodeSkillOriginsBuffer(input: ByteBuffer): Map<String, SkillOrigin> {
        NativeJsonTree.valid(NativeJsonTree.integer(input) == MAGIC_SKILL_ORIGINS)
        val count = NativeJsonTree.integer(input)
        NativeJsonTree.valid(count in 0..MAX_COLLECTION_ITEMS && count.toLong() * 5L <= input.remaining())
        if (count == 0) {
            NativeJsonTree.valid(!input.hasRemaining())
            return emptyMap()
        }
        val map = LinkedHashMap<String, SkillOrigin>(count)
        repeat(count) {
            val flags = readByte(input)
            NativeJsonTree.valid((flags and SKILL_ALL_BITS.inv()) == 0)
            val id = readString(input)
            val source = when (flags and 0x3) {
                SKILL_SRC_USER -> "user"
                SKILL_SRC_DOWNLOADED -> "downloaded"
                SKILL_SRC_BUILTIN -> "builtin"
                else -> readString(input)
            }
            val url = if ((flags and SKILL_BIT_URL) != 0) readString(input) else ""
            val at = if ((flags and SKILL_BIT_AT) != 0) readLong(input) else 0L
            map[id] = SkillOrigin(source = source, url = url, at = at)
        }
        NativeJsonTree.valid(!input.hasRemaining())
        return map
    }

    internal fun decodeProfileStateBuffer(input: ByteBuffer): ProfileState {
        NativeJsonTree.valid(NativeJsonTree.integer(input) == MAGIC_PROFILE_STATE)
        val lastProfileAt = readLong(input)
        val profileTurnMark = NativeJsonTree.integer(input)
        NativeJsonTree.valid(!input.hasRemaining())
        return ProfileState(lastProfileAt = lastProfileAt, profileTurnMark = profileTurnMark)
    }

    internal fun decodeDrawerOrderBuffer(input: ByteBuffer): DrawerOrder {
        NativeJsonTree.valid(NativeJsonTree.integer(input) == MAGIC_DRAWER_ORDER)
        val pinnedCount = NativeJsonTree.integer(input)
        val normalCount = NativeJsonTree.integer(input)
        NativeJsonTree.valid(
            pinnedCount in 0..MAX_COLLECTION_ITEMS &&
                normalCount in 0..MAX_COLLECTION_ITEMS &&
                (pinnedCount.toLong() + normalCount.toLong()) * 4L <= input.remaining(),
        )
        val pinned = if (pinnedCount == 0) emptyList() else List(pinnedCount) { readString(input) }
        val normal = if (normalCount == 0) emptyList() else List(normalCount) { readString(input) }
        NativeJsonTree.valid(!input.hasRemaining())
        return DrawerOrder(pinned = pinned, normal = normal)
    }

    internal fun decodePerfRecordsBuffer(input: ByteBuffer): List<PerfRecord> {
        NativeJsonTree.valid(NativeJsonTree.integer(input) == MAGIC_PERF_RECORDS)
        val count = NativeJsonTree.integer(input)
        NativeJsonTree.valid(count in 0..MAX_COLLECTION_ITEMS && count.toLong() * 4L <= input.remaining())
        if (count == 0) {
            NativeJsonTree.valid(!input.hasRemaining())
            return emptyList()
        }
        val list = ArrayList<PerfRecord>(count)
        repeat(count) {
            val flags = NativeJsonTree.integer(input)
            NativeJsonTree.valid((flags and PERF_ALL_BITS.inv()) == 0)
            val at = if ((flags and PERF_BIT_AT) != 0) readLong(input) else 0L
            val conversationId = if ((flags and PERF_BIT_CONVERSATION_ID) != 0) readString(input) else ""
            val ttftMs = if ((flags and PERF_BIT_TTFT_MS) != 0) readLong(input) else 0L
            val totalMs = if ((flags and PERF_BIT_TOTAL_MS) != 0) readLong(input) else 0L
            val promptTokens = if ((flags and PERF_BIT_PROMPT_TOKENS) != 0) NativeJsonTree.integer(input) else 0
            val completionTokens = if ((flags and PERF_BIT_COMPLETION_TOKENS) != 0) NativeJsonTree.integer(input) else 0
            val cachedTokens = if ((flags and PERF_BIT_CACHED_TOKENS) != 0) NativeJsonTree.integer(input) else 0
            val toolRounds = if ((flags and PERF_BIT_TOOL_ROUNDS) != 0) NativeJsonTree.integer(input) else 0
            val wireChars = if ((flags and PERF_BIT_WIRE_CHARS) != 0) NativeJsonTree.integer(input) else 0
            list.add(
                PerfRecord(
                    at = at,
                    conversationId = conversationId,
                    ttftMs = ttftMs,
                    totalMs = totalMs,
                    promptTokens = promptTokens,
                    completionTokens = completionTokens,
                    cachedTokens = cachedTokens,
                    toolRounds = toolRounds,
                    wireChars = wireChars,
                ),
            )
        }
        NativeJsonTree.valid(!input.hasRemaining())
        return list
    }

    // ─── Flat Primitive + String Array Packers ──────────────────────────────

    internal fun packMcpEncode(configs: List<McpServerConfig>): PackedMcpEncode {
        val count = configs.size
        val strings = arrayOfNulls<String>(count * 6)
        val enabledFlags = IntArray(count)
        var s = 0
        for (i in 0 until count) {
            val cfg = configs[i]
            enabledFlags[i] = if (cfg.enabled) 1 else 0
            strings[s++] = cfg.name
            strings[s++] = cfg.transport
            strings[s++] = cfg.command
            strings[s++] = cfg.url
            strings[s++] = cfg.env
            strings[s++] = cfg.headers
        }
        return PackedMcpEncode(strings = strings, enabledFlags = enabledFlags)
    }

    internal fun packStringMapEncode(map: Map<String, String>): Array<String?> {
        val entries = arrayOfNulls<String>(map.size * 2)
        var idx = 0
        for ((k, v) in map) {
            entries[idx++] = k
            entries[idx++] = v
        }
        return entries
    }

    internal fun packStringSetEncode(items: Set<String>): Array<String?> {
        val array = arrayOfNulls<String>(items.size)
        var idx = 0
        for (item in items) {
            array[idx++] = item
        }
        return array
    }

    internal fun packSkillOriginsEncode(origins: Map<String, SkillOrigin>): PackedSkillOriginsEncode {
        val count = origins.size
        val strings = arrayOfNulls<String>(count * 3)
        val ats = LongArray(count)
        var i = 0
        var s = 0
        for ((id, origin) in origins) {
            strings[s++] = id
            strings[s++] = if (origin.source == "user") null else origin.source
            strings[s++] = origin.url.ifEmpty { null }
            ats[i++] = origin.at
        }
        return PackedSkillOriginsEncode(strings = strings, ats = ats)
    }

    internal fun packDrawerOrderEncode(pinned: List<String>, normal: List<String>): Array<String?> {
        val strings = arrayOfNulls<String>(pinned.size + normal.size)
        var idx = 0
        for (id in pinned) strings[idx++] = id
        for (id in normal) strings[idx++] = id
        return strings
    }

    internal fun packPerfRecordsEncode(records: List<PerfRecord>): PackedPerfRecordsEncode {
        val count = records.size
        val cids = arrayOfNulls<String>(count)
        val longs = LongArray(count * 3)
        val ints = IntArray(count * 5)
        var l = 0
        var p = 0
        for (i in 0 until count) {
            val r = records[i]
            cids[i] = r.conversationId
            longs[l++] = r.at
            longs[l++] = r.ttftMs
            longs[l++] = r.totalMs
            ints[p++] = r.promptTokens
            ints[p++] = r.completionTokens
            ints[p++] = r.cachedTokens
            ints[p++] = r.toolRounds
            ints[p++] = r.wireChars
        }
        return PackedPerfRecordsEncode(conversationIds = cids, longs = longs, ints = ints)
    }
}
