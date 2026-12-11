package com.suixing.agent.mcp

import com.suixing.agent.core.NativeCore

internal object NativeMcpToolWireJni {
    external fun nativeClassifyRpcLine(line: String, outAction: IntArray, outId: LongArray): String?
    external fun nativeMatchHttpResponse(payload: String, expectedId: Long): Int
    external fun nativeRedactPreviewText(
        text: String,
        requireNonLenientJson: Boolean,
        outStatus: IntArray,
    ): String?

    external fun nativeProcessPcmChunk(
        samples: ShortArray,
        count: Int,
        outLe: ByteArray,
        outRms: DoubleArray,
    ): Float

    external fun nativeWavHeader(
        sampleRate: Int,
        channels: Int,
        bitsPerSample: Int,
        dataBytes: Int,
    ): ByteArray?

    external fun nativeExtractDictationText(jsonText: String, outStatus: IntArray): String?
    external fun nativeBase64EncodeNoWrap(bytes: ByteArray): String?
    external fun nativeEncodeVirtualScreenStatus(
        running: Boolean,
        displayId: Int,
        width: Int,
        height: Int,
        previewVisible: Boolean,
        hasFrame: Boolean,
        rootAvailable: Boolean,
        warning: String?,
    ): String?
}

internal object NativeMcpToolWire {
    private const val MAX_RPC_UNITS = 1024 * 1024
    private const val MAX_PREVIEW_UNITS = 4 * 1024 * 1024
    private const val MAX_PCM_SAMPLES = 1024 * 1024
    private const val MAX_BASE64_INPUT_BYTES = 16 * 1024 * 1024
    private const val MAX_WARNING_UNITS = 64 * 1024

    private const val STATUS_OK = 0
    private const val STATUS_EMPTY = 1

    private const val RPC_ACTION_IGNORE = 0
    private const val RPC_ACTION_BROKEN_JSON = 1
    private const val RPC_ACTION_SERVER_REQUEST = 2
    private const val RPC_ACTION_RESPONSE = 3

    private const val HTTP_ACTION_SKIP = 0
    private const val HTTP_ACTION_INVALID_JSON = 1
    private const val HTTP_ACTION_MATCH = 2

    sealed interface RpcLineDecision {
        data object Ignore : RpcLineDecision
        data object BrokenJson : RpcLineDecision
        data class ServerRequest(val replyJson: String) : RpcLineDecision
        data class Response(val id: Long) : RpcLineDecision
    }

    enum class HttpSseDecision {
        Skip,
        InvalidJson,
        Match,
    }

    sealed interface TextOutcome {
        data class Ready(val text: String) : TextOutcome
        data object Empty : TextOutcome
    }

    fun classifyRpcLine(
        line: String,
        actionSlot: IntArray = IntArray(1),
        idSlot: LongArray = LongArray(1),
    ): RpcLineDecision? {
        if (!NativeCore.available || line.length > MAX_RPC_UNITS) return null
        actionSlot[0] = -1
        val reply = try {
            NativeMcpToolWireJni.nativeClassifyRpcLine(line, actionSlot, idSlot)
        } catch (_: UnsatisfiedLinkError) {
            return null
        }
        return when (actionSlot[0]) {
            RPC_ACTION_IGNORE -> RpcLineDecision.Ignore
            RPC_ACTION_BROKEN_JSON -> RpcLineDecision.BrokenJson
            RPC_ACTION_SERVER_REQUEST -> reply?.let(RpcLineDecision::ServerRequest)
            RPC_ACTION_RESPONSE -> RpcLineDecision.Response(idSlot[0])
            else -> null
        }
    }

    fun matchHttpResponse(payload: String, expectedId: Long): HttpSseDecision? {
        if (!NativeCore.available || payload.length > MAX_RPC_UNITS) return null
        val code = try {
            NativeMcpToolWireJni.nativeMatchHttpResponse(payload, expectedId)
        } catch (_: UnsatisfiedLinkError) {
            return null
        }
        return when (code) {
            HTTP_ACTION_SKIP -> HttpSseDecision.Skip
            HTTP_ACTION_INVALID_JSON -> HttpSseDecision.InvalidJson
            HTTP_ACTION_MATCH -> HttpSseDecision.Match
            else -> null
        }
    }

    fun previewPlainText(stored: String): TextOutcome? =
        redactPreviewText(stored, requireNonLenientJson = true)

    fun redactPreviewLine(structured: String): TextOutcome? =
        redactPreviewText(structured, requireNonLenientJson = false)

    private fun redactPreviewText(text: String, requireNonLenientJson: Boolean): TextOutcome? {
        if (!NativeCore.available || text.length > MAX_PREVIEW_UNITS) return null
        val status = IntArray(1) { 4 }
        val result = try {
            NativeMcpToolWireJni.nativeRedactPreviewText(text, requireNonLenientJson, status)
        } catch (_: UnsatisfiedLinkError) {
            return null
        }
        return when (status[0]) {
            STATUS_OK -> result?.let(TextOutcome::Ready)
            STATUS_EMPTY -> TextOutcome.Empty
            else -> null
        }
    }

    /**
     * Encodes `count` PCM-16 samples into little-endian bytes in `outLe`, stores RMS in `outRms[0]`,
     * and returns the clamped `0f..1f` UI level, or `-1f` when falling back to Kotlin.
     */
    fun processPcmChunk(
        samples: ShortArray,
        count: Int,
        outLe: ByteArray,
        outRms: DoubleArray,
    ): Float {
        if (!NativeCore.available || count <= 0 || count > MAX_PCM_SAMPLES ||
            count > samples.size || outLe.size < count * 2 || outRms.isEmpty()
        ) {
            return -1f
        }
        return try {
            NativeMcpToolWireJni.nativeProcessPcmChunk(samples, count, outLe, outRms)
        } catch (_: UnsatisfiedLinkError) {
            -1f
        }
    }

    fun wavHeader(sampleRate: Int, channels: Int, bitsPerSample: Int, dataBytes: Int): ByteArray? {
        if (!NativeCore.available || sampleRate <= 0 || channels <= 0 ||
            bitsPerSample <= 0 || dataBytes < 0
        ) {
            return null
        }
        return try {
            NativeMcpToolWireJni.nativeWavHeader(sampleRate, channels, bitsPerSample, dataBytes)
        } catch (_: UnsatisfiedLinkError) {
            null
        }
    }

    fun extractDictationText(jsonText: String): TextOutcome? {
        if (!NativeCore.available || jsonText.length > MAX_PREVIEW_UNITS) return null
        val status = IntArray(1) { 4 }
        val result = try {
            NativeMcpToolWireJni.nativeExtractDictationText(jsonText, status)
        } catch (_: UnsatisfiedLinkError) {
            return null
        }
        return when (status[0]) {
            STATUS_OK -> result?.let(TextOutcome::Ready)
            STATUS_EMPTY -> TextOutcome.Empty
            else -> null
        }
    }

    fun encodeBase64NoWrap(bytes: ByteArray): String? {
        if (!NativeCore.available || bytes.size > MAX_BASE64_INPUT_BYTES) return null
        return try {
            NativeMcpToolWireJni.nativeBase64EncodeNoWrap(bytes)
        } catch (_: UnsatisfiedLinkError) {
            null
        }
    }

    fun encodeVirtualScreenStatus(
        running: Boolean,
        displayId: Int,
        width: Int,
        height: Int,
        previewVisible: Boolean,
        hasFrame: Boolean,
        rootAvailable: Boolean,
        warning: String?,
    ): String? {
        if (!NativeCore.available || (warning != null && warning.length > MAX_WARNING_UNITS)) {
            return null
        }
        return try {
            NativeMcpToolWireJni.nativeEncodeVirtualScreenStatus(
                running,
                displayId,
                width,
                height,
                previewVisible,
                hasFrame,
                rootAvailable,
                warning,
            )
        } catch (_: UnsatisfiedLinkError) {
            null
        }
    }
}
