package com.suixing.agent.data

import androidx.annotation.Keep
import com.suixing.agent.core.NativeCore
import com.suixing.agent.core.NativeJsonTree
import java.nio.ByteBuffer
import java.nio.ByteOrder

internal object NativeSettingsWireJni {
    external fun nativeHasPlainSecret(rawJson: String): Int
    external fun nativeDecodeSettings(rawJson: String, sink: NativeSettingsBufferSink): Int
    external fun nativeEncodeSettings(
        ints: IntArray,
        longs: LongArray,
        strings: Array<String?>,
    ): ByteArray?
}

@Keep
internal class NativeSettingsBufferSink(private val decode: (ByteBuffer) -> AppSettings) {
    var result: AppSettings? = null
        private set

    /** The native DirectByteBuffer is borrowed until this synchronous callback returns. */
    @Keep
    fun accept(input: ByteBuffer) {
        input.order(ByteOrder.LITTLE_ENDIAN)
        result = decode(input)
    }
}

/**
 * Zero-DOM Safe Rust wire bridge for [AppSettings] (`Settings.kt`):
 * - [hasPlainSecret]: single-pass startup credential scanner (`enc1:` prefix check).
 * - [decode]: single-pass binary wire decoder into a borrowed DirectByteBuffer.
 * - [encode]: direct UTF-16 -> UTF-8 compact JSON encoder matching `SettingsRepository.json`.
 *
 * Falls back cleanly to Kotlin `kotlinx.serialization` whenever the native library is unavailable
 * or any compatibility/coercion/dynamic-default edge case arises.
 */
internal object NativeSettingsWire {
    internal const val STATUS_OK = 0
    internal const val STATUS_FALLBACK = 4

    internal const val SECRET_SCAN_NONE = 0
    internal const val SECRET_SCAN_FOUND = 1

    internal const val MAGIC_SETTINGS = 0x31415353 // "SSA1"

    internal const val APPROVAL_AUTO = 0
    internal const val APPROVAL_ASK = 1
    internal const val APPROVAL_DENY = 2

    private const val PRESENT_HI_VALID_MASK = (1L shl 18) - 1L

    // ProviderConfig wire flags (u16)
    internal const val PROV_BIT_NAME = 1 shl 0
    internal const val PROV_BIT_BASE_URL = 1 shl 1
    internal const val PROV_BIT_API_KEY = 1 shl 2
    internal const val PROV_BIT_MODELS = 1 shl 3
    internal const val PROV_BIT_ENABLED = 1 shl 4
    internal const val PROV_BIT_TEMPERATURE = 1 shl 5
    internal const val PROV_BIT_TOP_P = 1 shl 6
    internal const val PROV_BIT_MAX_TOKENS = 1 shl 7
    internal const val PROV_BIT_REASONING_EFFORT = 1 shl 8
    internal const val PROV_BIT_OWN_SAMPLING = 1 shl 9
    internal const val PROV_BIT_ALIASES = 1 shl 10
    internal const val PROV_BIT_PROTOCOL = 1 shl 11
    private const val PROV_ALL_BITS = (1 shl 12) - 1

    // Assistant wire flags (u16)
    internal const val ASST_BIT_NAME = 1 shl 0
    internal const val ASST_BIT_AVATAR = 1 shl 1
    internal const val ASST_BIT_AVATAR_PATH = 1 shl 2
    internal const val ASST_BIT_DESCRIPTION = 1 shl 3
    internal const val ASST_BIT_SYSTEM_PROMPT = 1 shl 4
    internal const val ASST_BIT_PROVIDER_ID = 1 shl 5
    internal const val ASST_BIT_MODEL = 1 shl 6
    internal const val ASST_BIT_TEMPERATURE = 1 shl 7
    internal const val ASST_BIT_DISABLED_TOOLS = 1 shl 8
    private const val ASST_ALL_BITS = (1 shl 9) - 1

    // SubagentProfile wire flags (u16)
    internal const val PROF_BIT_NAME = 1 shl 0
    internal const val PROF_BIT_ASSISTANT_ID = 1 shl 1
    internal const val PROF_BIT_MODEL = 1 shl 2
    internal const val PROF_BIT_APPROVAL_MODE = 1 shl 3
    internal const val PROF_BIT_ALLOWED_TOOLS = 1 shl 4
    internal const val PROF_BIT_ALLOWED_ACTIONS = 1 shl 5
    internal const val PROF_BIT_MAX_TOOL_ROUNDS = 1 shl 6
    internal const val PROF_BIT_TIMEOUT_SECONDS = 1 shl 7
    internal const val PROF_BIT_EXTRA_INSTRUCTIONS = 1 shl 8
    private const val PROF_ALL_BITS = (1 shl 9) - 1

    // Encode input flags
    private const val ENC_HEADER_INTS = 32
    internal const val ENC_PROF_HAS_MODEL = 1 shl 0
    internal const val ENC_PROF_HAS_APPROVAL = 1 shl 1
    internal const val ENC_PROF_APPROVAL_SHIFT = 2
    internal const val ENC_PROF_HAS_ALLOWED_TOOLS = 1 shl 4
    internal const val ENC_PROF_HAS_MAX_TOOL_ROUNDS = 1 shl 5

    internal const val ENC_PROV_OWN_SAMPLING = 1 shl 0
    internal const val ENC_PROV_HAS_MAX_TOKENS = 1 shl 1
    internal const val ENC_PROV_HAS_TEMPERATURE = 1 shl 2
    internal const val ENC_PROV_HAS_TOP_P = 1 shl 3
    internal const val ENC_PROV_HAS_REASONING_EFFORT = 1 shl 4

    internal const val ENC_ASST_HAS_TEMPERATURE = 1 shl 0

    private const val MAX_INPUT_UNITS = 8 * 1024 * 1024
    private const val MAX_COLLECTION_ITEMS = 65_536
    private const val MAX_DIRECT_STRING_UNITS = 8 * 1_048_576

    private const val DEFAULT_BASE_URL = "https://api.deepseek.com/v1"
    private const val DEFAULT_ASR_PATH = "/audio/transcriptions"
    private const val DEFAULT_ASSISTANT_NAME = "新助手"
    private const val DEFAULT_PROFILE_NAME = "子任务模板"

    private val DEFAULT_TEMP_BITS = 0.6.toRawBits()
    private val DEFAULT_TOP_P_BITS = 1.0f.toRawBits()

    internal sealed interface DecodeResult {
        class Loaded(val value: AppSettings) : DecodeResult
        object Fallback : DecodeResult
    }

    internal class PackedSettingsEncode(
        val ints: IntArray,
        val longs: LongArray,
        val strings: Array<String?>,
    )

    // ─── Public Dispatch API ────────────────────────────────────────────────

    /** Returns `true`/`false` on fast-path hit, or `null` to fall back to Kotlin. */
    fun hasPlainSecret(rawJson: String): Boolean? {
        if (!NativeCore.available || rawJson.isEmpty() || rawJson.length > MAX_INPUT_UNITS) {
            return null
        }
        return try {
            when (NativeSettingsWireJni.nativeHasPlainSecret(rawJson)) {
                SECRET_SCAN_NONE -> false
                SECRET_SCAN_FOUND -> true
                else -> null
            }
        } catch (_: UnsatisfiedLinkError) {
            null
        } catch (_: Exception) {
            null
        }
    }

    fun decode(rawJson: String): DecodeResult {
        if (!NativeCore.available || rawJson.isEmpty() || rawJson.length > MAX_INPUT_UNITS) {
            return DecodeResult.Fallback
        }
        val sink = NativeSettingsBufferSink(::decodeSettingsBuffer)
        val status = try {
            NativeSettingsWireJni.nativeDecodeSettings(rawJson, sink)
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

    fun encode(settings: AppSettings): String? {
        if (!NativeCore.available) return null
        val packed = packSettingsEncode(settings) ?: return null
        val bytes = try {
            NativeSettingsWireJni.nativeEncodeSettings(packed.ints, packed.longs, packed.strings)
        } catch (_: UnsatisfiedLinkError) {
            return null
        } catch (_: Exception) {
            return null
        } ?: return null
        return String(bytes, Charsets.UTF_8)
    }

    // ─── Binary Wire Decoder ────────────────────────────────────────────────

    private fun readByte(input: ByteBuffer): Int {
        NativeJsonTree.valid(input.hasRemaining())
        return input.get().toInt() and 0xFF
    }

    private fun readShort(input: ByteBuffer): Int {
        NativeJsonTree.valid(input.remaining() >= 2)
        return input.short.toInt() and 0xFFFF
    }

    private fun readLong(input: ByteBuffer): Long {
        NativeJsonTree.valid(input.remaining() >= 8)
        return input.long
    }

    private fun readFloat(input: ByteBuffer): Float {
        NativeJsonTree.valid(input.remaining() >= 4)
        val v = input.float
        NativeJsonTree.valid(v.isFinite())
        return v
    }

    private fun readDouble(input: ByteBuffer): Double {
        NativeJsonTree.valid(input.remaining() >= 8)
        val v = input.double
        NativeJsonTree.valid(v.isFinite())
        return v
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

    private fun readApprovalMode(input: ByteBuffer): ApprovalMode = when (readByte(input)) {
        APPROVAL_AUTO -> ApprovalMode.AUTO
        APPROVAL_ASK -> ApprovalMode.ASK
        APPROVAL_DENY -> ApprovalMode.DENY
        else -> {
            NativeJsonTree.valid(false)
            ApprovalMode.ASK
        }
    }

    private fun readStringList(input: ByteBuffer): List<String> {
        val count = NativeJsonTree.integer(input)
        NativeJsonTree.valid(count in 0..MAX_COLLECTION_ITEMS && count.toLong() * 4L <= input.remaining())
        if (count == 0) return emptyList()
        return List(count) { readString(input) }
    }

    private fun readStringMap(input: ByteBuffer): Map<String, String> {
        val count = NativeJsonTree.integer(input)
        NativeJsonTree.valid(count in 0..MAX_COLLECTION_ITEMS && count.toLong() * 8L <= input.remaining())
        if (count == 0) return emptyMap()
        val map = LinkedHashMap<String, String>(count)
        repeat(count) {
            val k = readString(input)
            val v = readString(input)
            map[k] = v
        }
        return map
    }

    private fun readStringIntMap(input: ByteBuffer): Map<String, Int> {
        val count = NativeJsonTree.integer(input)
        NativeJsonTree.valid(count in 0..MAX_COLLECTION_ITEMS && count.toLong() * 8L <= input.remaining())
        if (count == 0) return emptyMap()
        val map = LinkedHashMap<String, Int>(count)
        repeat(count) {
            val k = readString(input)
            val v = NativeJsonTree.integer(input)
            map[k] = v
        }
        return map
    }

    private fun readProviders(input: ByteBuffer): List<ProviderConfig> {
        val count = NativeJsonTree.integer(input)
        NativeJsonTree.valid(count in 0..MAX_COLLECTION_ITEMS && count.toLong() * 6L <= input.remaining())
        if (count == 0) return emptyList()
        return List(count) {
            val flags = readShort(input)
            NativeJsonTree.valid((flags and PROV_ALL_BITS.inv()) == 0)
            val id = readString(input)
            val name = if ((flags and PROV_BIT_NAME) != 0) readString(input) else ""
            val baseUrl = if ((flags and PROV_BIT_BASE_URL) != 0) readString(input) else ""
            val apiKey = if ((flags and PROV_BIT_API_KEY) != 0) readString(input) else ""
            val models = if ((flags and PROV_BIT_MODELS) != 0) readStringList(input) else emptyList()
            val enabled = if ((flags and PROV_BIT_ENABLED) != 0) readStringList(input) else emptyList()
            val temperature = if ((flags and PROV_BIT_TEMPERATURE) != 0) readDouble(input) else null
            val topP = if ((flags and PROV_BIT_TOP_P) != 0) readFloat(input) else null
            val maxTokens = if ((flags and PROV_BIT_MAX_TOKENS) != 0) NativeJsonTree.integer(input) else null
            val reasoningEffort = if ((flags and PROV_BIT_REASONING_EFFORT) != 0) readString(input) else null
            val ownSampling = (flags and PROV_BIT_OWN_SAMPLING) != 0
            val aliases = if ((flags and PROV_BIT_ALIASES) != 0) readStringMap(input) else emptyMap()
            val protocol = if ((flags and PROV_BIT_PROTOCOL) != 0) readString(input) else ""
            ProviderConfig(
                id = id,
                name = name,
                baseUrl = baseUrl,
                apiKey = apiKey,
                models = models,
                enabled = enabled,
                temperature = temperature,
                topP = topP,
                maxTokens = maxTokens,
                reasoningEffort = reasoningEffort,
                ownSampling = ownSampling,
                aliases = aliases,
                protocol = protocol,
            )
        }
    }

    private fun readAssistants(input: ByteBuffer): List<Assistant> {
        val count = NativeJsonTree.integer(input)
        NativeJsonTree.valid(count in 0..MAX_COLLECTION_ITEMS && count.toLong() * 14L <= input.remaining())
        if (count == 0) return emptyList()
        return List(count) {
            val flags = readShort(input)
            NativeJsonTree.valid((flags and ASST_ALL_BITS.inv()) == 0)
            val id = readString(input)
            val createdAt = readLong(input)
            val name = if ((flags and ASST_BIT_NAME) != 0) readString(input) else DEFAULT_ASSISTANT_NAME
            val avatar = if ((flags and ASST_BIT_AVATAR) != 0) readString(input) else ""
            val avatarPath = if ((flags and ASST_BIT_AVATAR_PATH) != 0) readString(input) else ""
            val description = if ((flags and ASST_BIT_DESCRIPTION) != 0) readString(input) else ""
            val systemPrompt = if ((flags and ASST_BIT_SYSTEM_PROMPT) != 0) readString(input) else ""
            val providerId = if ((flags and ASST_BIT_PROVIDER_ID) != 0) readString(input) else ""
            val model = if ((flags and ASST_BIT_MODEL) != 0) readString(input) else ""
            val temperature = if ((flags and ASST_BIT_TEMPERATURE) != 0) readDouble(input) else null
            val disabledTools = if ((flags and ASST_BIT_DISABLED_TOOLS) != 0) readStringList(input) else emptyList()
            Assistant(
                id = id,
                name = name,
                avatar = avatar,
                avatarPath = avatarPath,
                description = description,
                systemPrompt = systemPrompt,
                providerId = providerId,
                model = model,
                temperature = temperature,
                disabledTools = disabledTools,
                createdAt = createdAt,
            )
        }
    }

    private fun readSubagentProfiles(input: ByteBuffer): List<SubagentProfile> {
        val count = NativeJsonTree.integer(input)
        NativeJsonTree.valid(count in 0..MAX_COLLECTION_ITEMS && count.toLong() * 6L <= input.remaining())
        if (count == 0) return emptyList()
        return List(count) {
            val flags = readShort(input)
            NativeJsonTree.valid((flags and PROF_ALL_BITS.inv()) == 0)
            val id = readString(input)
            val name = if ((flags and PROF_BIT_NAME) != 0) readString(input) else DEFAULT_PROFILE_NAME
            val assistantId = if ((flags and PROF_BIT_ASSISTANT_ID) != 0) readString(input) else ""
            val model = if ((flags and PROF_BIT_MODEL) != 0) {
                val p = readString(input)
                val m = readString(input)
                SubagentModelSelection(providerId = p, model = m)
            } else {
                null
            }
            val approvalMode = if ((flags and PROF_BIT_APPROVAL_MODE) != 0) readApprovalMode(input) else null
            val allowedTools = if ((flags and PROF_BIT_ALLOWED_TOOLS) != 0) readStringList(input) else null
            val allowedActions = if ((flags and PROF_BIT_ALLOWED_ACTIONS) != 0) {
                val mapCount = NativeJsonTree.integer(input)
                NativeJsonTree.valid(mapCount in 0..MAX_COLLECTION_ITEMS && mapCount.toLong() * 8L <= input.remaining())
                if (mapCount == 0) {
                    emptyMap()
                } else {
                    val map = LinkedHashMap<String, List<String>>(mapCount)
                    repeat(mapCount) {
                        val k = readString(input)
                        val v = readStringList(input)
                        map[k] = v
                    }
                    map
                }
            } else {
                emptyMap()
            }
            val maxToolRounds = if ((flags and PROF_BIT_MAX_TOOL_ROUNDS) != 0) NativeJsonTree.integer(input) else null
            val timeoutSeconds = if ((flags and PROF_BIT_TIMEOUT_SECONDS) != 0) NativeJsonTree.integer(input) else 0
            val extraInstructions = if ((flags and PROF_BIT_EXTRA_INSTRUCTIONS) != 0) readString(input) else ""
            SubagentProfile(
                id = id,
                name = name,
                assistantId = assistantId,
                model = model,
                approvalMode = approvalMode,
                allowedTools = allowedTools,
                allowedActions = allowedActions,
                maxToolRounds = maxToolRounds,
                timeoutSeconds = timeoutSeconds,
                extraInstructions = extraInstructions,
            )
        }
    }

    internal fun decodeSettingsBuffer(input: ByteBuffer): AppSettings {
        NativeJsonTree.valid(NativeJsonTree.integer(input) == MAGIC_SETTINGS)
        val lo = readLong(input)
        val hi = readLong(input)
        NativeJsonTree.valid((hi and PRESENT_HI_VALID_MASK.inv()) == 0L)
        if (lo == 0L && hi == 0L) {
            NativeJsonTree.valid(!input.hasRemaining())
            return AppSettings()
        }

        val baseUrl = if ((lo and (1L shl 0)) != 0L) readString(input) else DEFAULT_BASE_URL
        val apiKey = if ((lo and (1L shl 1)) != 0L) readString(input) else ""
        val model = if ((lo and (1L shl 2)) != 0L) readString(input) else ""
        val temperature = if ((lo and (1L shl 3)) != 0L) readDouble(input) else 0.6
        val sendTemperature = (lo and (1L shl 4)) != 0L
        val sendTopP = (lo and (1L shl 5)) != 0L
        val maxTokens = if ((lo and (1L shl 6)) != 0L) NativeJsonTree.integer(input) else 0
        val topP = if ((lo and (1L shl 7)) != 0L) readFloat(input) else 1f
        val reasoningEffort = if ((lo and (1L shl 8)) != 0L) readString(input) else ""
        val protocol = if ((lo and (1L shl 9)) != 0L) readString(input) else ""
        val modelContexts = if ((lo and (1L shl 10)) != 0L) readStringIntMap(input) else emptyMap()
        val modelMaxTokens = if ((lo and (1L shl 11)) != 0L) readStringIntMap(input) else emptyMap()
        val requestHeaders = if ((lo and (1L shl 12)) != 0L) readStringMap(input) else emptyMap()
        val maxToolRounds = if ((lo and (1L shl 13)) != 0L) NativeJsonTree.integer(input) else 0
        val toolParallel = if ((lo and (1L shl 14)) != 0L) NativeJsonTree.integer(input) else 1
        val subagentsEnabled = (lo and (1L shl 15)) == 0L
        val subagentParallelism = if ((lo and (1L shl 16)) != 0L) NativeJsonTree.integer(input) else 2
        val subagentModel = if ((lo and (1L shl 17)) != 0L) {
            val pid = readString(input)
            val m = readString(input)
            SubagentModelSelection(providerId = pid, model = m)
        } else {
            null
        }
        val subagentProfiles = if ((lo and (1L shl 18)) != 0L) readSubagentProfiles(input) else emptyList()
        val defaultSubagentProfileId = if ((lo and (1L shl 19)) != 0L) readString(input) else ""
        val steerMode = if ((lo and (1L shl 20)) != 0L) NativeJsonTree.integer(input) else 0
        val autoCompress = (lo and (1L shl 21)) == 0L
        val injectMemory = (lo and (1L shl 22)) == 0L
        val injectProfile = (lo and (1L shl 23)) == 0L
        val retryOnFailure = (lo and (1L shl 24)) == 0L
        val retryMaxAttempts = if ((lo and (1L shl 25)) != 0L) NativeJsonTree.integer(input) else 2
        val retryDelaySeconds = if ((lo and (1L shl 26)) != 0L) NativeJsonTree.integer(input) else 5
        val approvalMode = if ((lo and (1L shl 27)) != 0L) readApprovalMode(input) else ApprovalMode.ASK
        val systemPrompt = if ((lo and (1L shl 28)) != 0L) readString(input) else DEFAULT_SYSTEM_PROMPT
        val uiTheme = if ((lo and (1L shl 29)) != 0L) NativeJsonTree.integer(input) else 0
        val miuixGlass = (lo and (1L shl 30)) != 0L
        val paletteMode = if ((lo and (1L shl 31)) != 0L) NativeJsonTree.integer(input) else 2
        val themeMode = if ((lo and (1L shl 32)) != 0L) NativeJsonTree.integer(input) else 0
        val keepScreenOn = (lo and (1L shl 33)) != 0L
        val imageInput = (lo and (1L shl 34)) != 0L
        val allowInsecureTls = (lo and (1L shl 35)) != 0L
        val searchEndpoint = if ((lo and (1L shl 36)) != 0L) readString(input) else ""
        val searchApiKey = if ((lo and (1L shl 37)) != 0L) readString(input) else ""
        val speakReplies = (lo and (1L shl 38)) != 0L
        val voiceInput = (lo and (1L shl 39)) != 0L
        val asrModel = if ((lo and (1L shl 40)) != 0L) readString(input) else ""
        val asrBaseUrl = if ((lo and (1L shl 41)) != 0L) readString(input) else ""
        val asrApiKey = if ((lo and (1L shl 42)) != 0L) readString(input) else ""
        val asrPath = if ((lo and (1L shl 43)) != 0L) readString(input) else DEFAULT_ASR_PATH
        val showReasoning = (lo and (1L shl 44)) == 0L
        val bannerSeconds = if ((lo and (1L shl 45)) != 0L) NativeJsonTree.integer(input) else 10
        val providers = if ((lo and (1L shl 46)) != 0L) readProviders(input) else emptyList()
        val providersInitialized = (lo and (1L shl 47)) != 0L
        val assistants = if ((lo and (1L shl 48)) != 0L) readAssistants(input) else emptyList()
        val activeAssistantId = if ((lo and (1L shl 49)) != 0L) readString(input) else ""
        val rootAvailable = (lo and (1L shl 50)) != 0L
        val rootCheckedAt = if ((lo and (1L shl 51)) != 0L) readLong(input) else 0L
        val alwaysAllowedTools = if ((lo and (1L shl 52)) != 0L) readStringList(input) else emptyList()
        val alwaysDeniedTools = if ((lo and (1L shl 53)) != 0L) readStringList(input) else emptyList()
        val autoFollow = (lo and (1L shl 54)) == 0L
        val floatingConsole = (lo and (1L shl 55)) != 0L
        val consoleWhileRunning = (lo and (1L shl 56)) == 0L
        val consoleWidthDp = if ((lo and (1L shl 57)) != 0L) NativeJsonTree.integer(input) else 0
        val consoleHeightDp = if ((lo and (1L shl 58)) != 0L) NativeJsonTree.integer(input) else 0
        val fontPreset = if ((lo and (1L shl 59)) != 0L) NativeJsonTree.integer(input) else FONT_PRESET_JAGENT
        val fontScale = if ((lo and (1L shl 60)) != 0L) NativeJsonTree.integer(input) else 1
        val bubbleWidth = if ((lo and (1L shl 61)) != 0L) NativeJsonTree.integer(input) else 1
        val assistantCard = (lo and (1L shl 62)) != 0L
        val flatPadding = if ((lo and (1L shl 63)) != 0L) NativeJsonTree.integer(input) else 0

        val cornerScale = if ((hi and (1L shl 0)) != 0L) NativeJsonTree.integer(input) else 1
        val showTimestamps = (hi and (1L shl 1)) == 0L
        val edgeLight = (hi and (1L shl 2)) == 0L
        val edgeLightInForeground = (hi and (1L shl 3)) == 0L
        val uiAutomationPrompt = (hi and (1L shl 4)) == 0L
        val uiAutomationPromptInForeground = (hi and (1L shl 5)) == 0L
        val typewriter = (hi and (1L shl 6)) == 0L
        val onboardingSeen = (hi and (1L shl 7)) != 0L
        val expandTools = (hi and (1L shl 8)) != 0L
        val expandReasoning = (hi and (1L shl 9)) != 0L
        val reasoningHeight = if ((hi and (1L shl 10)) != 0L) NativeJsonTree.integer(input) else 180
        val preferredCapability = if ((hi and (1L shl 11)) != 0L) readString(input) else ""
        val compressAtPercent = if ((hi and (1L shl 12)) != 0L) NativeJsonTree.integer(input) else DEFAULT_COMPRESS_AT_PERCENT
        val autoProfile = (hi and (1L shl 13)) == 0L
        val profileEveryTurns = if ((hi and (1L shl 14)) != 0L) NativeJsonTree.integer(input) else DEFAULT_PROFILE_EVERY_TURNS
        val followReasoning = (hi and (1L shl 15)) == 0L
        val enterKeySends = (hi and (1L shl 16)) == 0L
        val workStepDetail = if ((hi and (1L shl 17)) != 0L) NativeJsonTree.integer(input) else 1

        NativeJsonTree.valid(!input.hasRemaining())
        return AppSettings(
            baseUrl = baseUrl,
            apiKey = apiKey,
            model = model,
            temperature = temperature,
            sendTemperature = sendTemperature,
            sendTopP = sendTopP,
            maxTokens = maxTokens,
            topP = topP,
            reasoningEffort = reasoningEffort,
            protocol = protocol,
            modelContexts = modelContexts,
            modelMaxTokens = modelMaxTokens,
            requestHeaders = requestHeaders,
            maxToolRounds = maxToolRounds,
            toolParallel = toolParallel,
            subagentsEnabled = subagentsEnabled,
            subagentParallelism = subagentParallelism,
            subagentModel = subagentModel,
            subagentProfiles = subagentProfiles,
            defaultSubagentProfileId = defaultSubagentProfileId,
            steerMode = steerMode,
            autoCompress = autoCompress,
            injectMemory = injectMemory,
            injectProfile = injectProfile,
            retryOnFailure = retryOnFailure,
            retryMaxAttempts = retryMaxAttempts,
            retryDelaySeconds = retryDelaySeconds,
            approvalMode = approvalMode,
            systemPrompt = systemPrompt,
            uiTheme = uiTheme,
            miuixGlass = miuixGlass,
            paletteMode = paletteMode,
            themeMode = themeMode,
            keepScreenOn = keepScreenOn,
            imageInput = imageInput,
            allowInsecureTls = allowInsecureTls,
            searchEndpoint = searchEndpoint,
            searchApiKey = searchApiKey,
            speakReplies = speakReplies,
            voiceInput = voiceInput,
            asrModel = asrModel,
            asrBaseUrl = asrBaseUrl,
            asrApiKey = asrApiKey,
            asrPath = asrPath,
            showReasoning = showReasoning,
            bannerSeconds = bannerSeconds,
            providers = providers,
            providersInitialized = providersInitialized,
            assistants = assistants,
            activeAssistantId = activeAssistantId,
            rootAvailable = rootAvailable,
            rootCheckedAt = rootCheckedAt,
            alwaysAllowedTools = alwaysAllowedTools,
            alwaysDeniedTools = alwaysDeniedTools,
            autoFollow = autoFollow,
            floatingConsole = floatingConsole,
            consoleWhileRunning = consoleWhileRunning,
            consoleWidthDp = consoleWidthDp,
            consoleHeightDp = consoleHeightDp,
            fontPreset = fontPreset,
            fontScale = fontScale,
            bubbleWidth = bubbleWidth,
            assistantCard = assistantCard,
            flatPadding = flatPadding,
            cornerScale = cornerScale,
            showTimestamps = showTimestamps,
            edgeLight = edgeLight,
            edgeLightInForeground = edgeLightInForeground,
            uiAutomationPrompt = uiAutomationPrompt,
            uiAutomationPromptInForeground = uiAutomationPromptInForeground,
            typewriter = typewriter,
            onboardingSeen = onboardingSeen,
            expandTools = expandTools,
            expandReasoning = expandReasoning,
            reasoningHeight = reasoningHeight,
            preferredCapability = preferredCapability,
            compressAtPercent = compressAtPercent,
            autoProfile = autoProfile,
            profileEveryTurns = profileEveryTurns,
            followReasoning = followReasoning,
            enterKeySends = enterKeySends,
            workStepDetail = workStepDetail,
        )
    }

    // ─── Flat Primitive + String Array Packer for Rust Encoder ──────────────

    private fun approvalCode(mode: ApprovalMode): Int = when (mode) {
        ApprovalMode.AUTO -> APPROVAL_AUTO
        ApprovalMode.ASK -> APPROVAL_ASK
        ApprovalMode.DENY -> APPROVAL_DENY
    }

    private fun formatDouble(v: Double): String =
        if (v.toRawBits() == DEFAULT_TEMP_BITS) "0.6" else v.toString()

    private fun formatFloat(v: Float): String =
        if (v.toRawBits() == DEFAULT_TOP_P_BITS) "1.0" else v.toString()

    internal fun packSettingsEncode(settings: AppSettings): PackedSettingsEncode? {
        if (!settings.temperature.isFinite() || !settings.topP.isFinite()) return null
        if (settings.modelContexts.size > MAX_COLLECTION_ITEMS ||
            settings.modelMaxTokens.size > MAX_COLLECTION_ITEMS ||
            settings.requestHeaders.size > MAX_COLLECTION_ITEMS ||
            settings.subagentProfiles.size > MAX_COLLECTION_ITEMS ||
            settings.providers.size > MAX_COLLECTION_ITEMS ||
            settings.assistants.size > MAX_COLLECTION_ITEMS ||
            settings.alwaysAllowedTools.size > MAX_COLLECTION_ITEMS ||
            settings.alwaysDeniedTools.size > MAX_COLLECTION_ITEMS
        ) {
            return null
        }

        var intTotal = ENC_HEADER_INTS + settings.modelContexts.size + settings.modelMaxTokens.size
        var strTotal = 17 +
            settings.modelContexts.size +
            settings.modelMaxTokens.size +
            settings.requestHeaders.size * 2 +
            (if (settings.subagentModel != null) 2 else 0) +
            settings.alwaysAllowedTools.size +
            settings.alwaysDeniedTools.size

        for (p in settings.subagentProfiles) {
            val tools = p.allowedTools
            if (tools != null && tools.size > MAX_COLLECTION_ITEMS) return null
            if (p.allowedActions.size > MAX_COLLECTION_ITEMS) return null
            intTotal += 5 + p.allowedActions.size
            strTotal += 4 + (if (p.model != null) 2 else 0) + (tools?.size ?: 0)
            for ((_, actions) in p.allowedActions) {
                if (actions.size > MAX_COLLECTION_ITEMS) return null
                strTotal += 1 + actions.size
            }
        }
        for (p in settings.providers) {
            if (p.temperature != null && !p.temperature.isFinite()) return null
            if (p.topP != null && !p.topP.isFinite()) return null
            if (p.models.size > MAX_COLLECTION_ITEMS ||
                p.enabled.size > MAX_COLLECTION_ITEMS ||
                p.aliases.size > MAX_COLLECTION_ITEMS
            ) {
                return null
            }
            intTotal += 5
            strTotal += 5 +
                p.models.size +
                p.enabled.size +
                (if (p.temperature != null) 1 else 0) +
                (if (p.topP != null) 1 else 0) +
                (if (p.reasoningEffort != null) 1 else 0) +
                p.aliases.size * 2
        }
        for (a in settings.assistants) {
            if (a.temperature != null && !a.temperature.isFinite()) return null
            if (a.disabledTools.size > MAX_COLLECTION_ITEMS) return null
            intTotal += 2
            strTotal += 8 + (if (a.temperature != null) 1 else 0) + a.disabledTools.size
        }

        val ints = IntArray(intTotal)
        val longs = LongArray(1 + settings.assistants.size)
        val strings = arrayOfNulls<String>(strTotal)

        var bools = 0
        if (settings.sendTemperature) bools = bools or (1 shl 0)
        if (settings.sendTopP) bools = bools or (1 shl 1)
        if (settings.subagentsEnabled) bools = bools or (1 shl 2)
        if (settings.autoCompress) bools = bools or (1 shl 3)
        if (settings.injectMemory) bools = bools or (1 shl 4)
        if (settings.injectProfile) bools = bools or (1 shl 5)
        if (settings.retryOnFailure) bools = bools or (1 shl 6)
        if (settings.miuixGlass) bools = bools or (1 shl 7)
        if (settings.keepScreenOn) bools = bools or (1 shl 8)
        if (settings.imageInput) bools = bools or (1 shl 9)
        if (settings.allowInsecureTls) bools = bools or (1 shl 10)
        if (settings.speakReplies) bools = bools or (1 shl 11)
        if (settings.voiceInput) bools = bools or (1 shl 12)
        if (settings.showReasoning) bools = bools or (1 shl 13)
        if (settings.providersInitialized) bools = bools or (1 shl 14)
        if (settings.rootAvailable) bools = bools or (1 shl 15)
        if (settings.autoFollow) bools = bools or (1 shl 16)
        if (settings.floatingConsole) bools = bools or (1 shl 17)
        if (settings.consoleWhileRunning) bools = bools or (1 shl 18)
        if (settings.assistantCard) bools = bools or (1 shl 19)
        if (settings.showTimestamps) bools = bools or (1 shl 20)
        if (settings.edgeLight) bools = bools or (1 shl 21)
        if (settings.edgeLightInForeground) bools = bools or (1 shl 22)
        if (settings.uiAutomationPrompt) bools = bools or (1 shl 23)
        if (settings.uiAutomationPromptInForeground) bools = bools or (1 shl 24)
        if (settings.typewriter) bools = bools or (1 shl 25)
        if (settings.onboardingSeen) bools = bools or (1 shl 26)
        if (settings.expandTools) bools = bools or (1 shl 27)
        if (settings.expandReasoning) bools = bools or (1 shl 28)
        if (settings.autoProfile) bools = bools or (1 shl 29)
        if (settings.followReasoning) bools = bools or (1 shl 30)
        if (settings.enterKeySends) bools = bools or (1 shl 31)

        ints[0] = bools
        ints[1] = approvalCode(settings.approvalMode) or (if (settings.subagentModel != null) (1 shl 2) else 0)
        ints[2] = settings.maxTokens
        ints[3] = settings.maxToolRounds
        ints[4] = settings.toolParallel
        ints[5] = settings.subagentParallelism
        ints[6] = settings.steerMode
        ints[7] = settings.retryMaxAttempts
        ints[8] = settings.retryDelaySeconds
        ints[9] = settings.uiTheme
        ints[10] = settings.paletteMode
        ints[11] = settings.themeMode
        ints[12] = settings.bannerSeconds
        ints[13] = settings.consoleWidthDp
        ints[14] = settings.consoleHeightDp
        ints[15] = settings.fontPreset
        ints[16] = settings.fontScale
        ints[17] = settings.bubbleWidth
        ints[18] = settings.flatPadding
        ints[19] = settings.cornerScale
        ints[20] = settings.reasoningHeight
        ints[21] = settings.compressAtPercent
        ints[22] = settings.profileEveryTurns
        ints[23] = settings.modelContexts.size
        ints[24] = settings.modelMaxTokens.size
        ints[25] = settings.requestHeaders.size
        ints[26] = settings.subagentProfiles.size
        ints[27] = settings.providers.size
        ints[28] = settings.assistants.size
        ints[29] = settings.alwaysAllowedTools.size
        ints[30] = settings.alwaysDeniedTools.size
        ints[31] = settings.workStepDetail

        longs[0] = settings.rootCheckedAt
        for (i in settings.assistants.indices) {
            longs[1 + i] = settings.assistants[i].createdAt
        }

        strings[0] = settings.baseUrl
        strings[1] = settings.apiKey
        strings[2] = settings.model
        strings[3] = formatDouble(settings.temperature)
        strings[4] = formatFloat(settings.topP)
        strings[5] = settings.reasoningEffort
        strings[6] = settings.protocol
        strings[7] = settings.defaultSubagentProfileId
        strings[8] = settings.systemPrompt
        strings[9] = settings.searchEndpoint
        strings[10] = settings.searchApiKey
        strings[11] = settings.asrModel
        strings[12] = settings.asrBaseUrl
        strings[13] = settings.asrApiKey
        strings[14] = settings.asrPath
        strings[15] = settings.activeAssistantId
        strings[16] = settings.preferredCapability

        var ic = ENC_HEADER_INTS
        var sc = 17

        for ((k, v) in settings.modelContexts) {
            strings[sc++] = k
            ints[ic++] = v
        }
        for ((k, v) in settings.modelMaxTokens) {
            strings[sc++] = k
            ints[ic++] = v
        }
        for ((k, v) in settings.requestHeaders) {
            strings[sc++] = k
            strings[sc++] = v
        }
        settings.subagentModel?.let { sel ->
            strings[sc++] = sel.providerId
            strings[sc++] = sel.model
        }
        for (p in settings.subagentProfiles) {
            var pf = 0
            if (p.model != null) pf = pf or ENC_PROF_HAS_MODEL
            if (p.approvalMode != null) {
                pf = pf or ENC_PROF_HAS_APPROVAL or (approvalCode(p.approvalMode) shl ENC_PROF_APPROVAL_SHIFT)
            }
            if (p.allowedTools != null) pf = pf or ENC_PROF_HAS_ALLOWED_TOOLS
            if (p.maxToolRounds != null) pf = pf or ENC_PROF_HAS_MAX_TOOL_ROUNDS
            ints[ic++] = pf
            ints[ic++] = p.allowedTools?.size ?: 0
            ints[ic++] = p.allowedActions.size
            ints[ic++] = p.maxToolRounds ?: 0
            ints[ic++] = p.timeoutSeconds

            strings[sc++] = p.id
            strings[sc++] = p.name
            strings[sc++] = p.assistantId
            p.model?.let { m ->
                strings[sc++] = m.providerId
                strings[sc++] = m.model
            }
            p.allowedTools?.let { tools ->
                for (t in tools) strings[sc++] = t
            }
            for ((k, actions) in p.allowedActions) {
                ints[ic++] = actions.size
                strings[sc++] = k
                for (a in actions) strings[sc++] = a
            }
            strings[sc++] = p.extraInstructions
        }
        for (p in settings.providers) {
            var pf = 0
            if (p.ownSampling) pf = pf or ENC_PROV_OWN_SAMPLING
            if (p.maxTokens != null) pf = pf or ENC_PROV_HAS_MAX_TOKENS
            if (p.temperature != null) pf = pf or ENC_PROV_HAS_TEMPERATURE
            if (p.topP != null) pf = pf or ENC_PROV_HAS_TOP_P
            if (p.reasoningEffort != null) pf = pf or ENC_PROV_HAS_REASONING_EFFORT
            ints[ic++] = pf
            ints[ic++] = p.maxTokens ?: 0
            ints[ic++] = p.models.size
            ints[ic++] = p.enabled.size
            ints[ic++] = p.aliases.size

            strings[sc++] = p.id
            strings[sc++] = p.name
            strings[sc++] = p.baseUrl
            strings[sc++] = p.apiKey
            for (m in p.models) strings[sc++] = m
            for (e in p.enabled) strings[sc++] = e
            p.temperature?.let { strings[sc++] = formatDouble(it) }
            p.topP?.let { strings[sc++] = formatFloat(it) }
            p.reasoningEffort?.let { strings[sc++] = it }
            for ((k, v) in p.aliases) {
                strings[sc++] = k
                strings[sc++] = v
            }
            strings[sc++] = p.protocol
        }
        for (a in settings.assistants) {
            ints[ic++] = if (a.temperature != null) ENC_ASST_HAS_TEMPERATURE else 0
            ints[ic++] = a.disabledTools.size

            strings[sc++] = a.id
            strings[sc++] = a.name
            strings[sc++] = a.avatar
            strings[sc++] = a.avatarPath
            strings[sc++] = a.description
            strings[sc++] = a.systemPrompt
            strings[sc++] = a.providerId
            strings[sc++] = a.model
            a.temperature?.let { strings[sc++] = formatDouble(it) }
            for (t in a.disabledTools) strings[sc++] = t
        }
        for (t in settings.alwaysAllowedTools) strings[sc++] = t
        for (t in settings.alwaysDeniedTools) strings[sc++] = t

        return PackedSettingsEncode(ints = ints, longs = longs, strings = strings)
    }
}
