package com.suixing.agent.data

import com.suixing.agent.core.NativeCore

internal object NativeDomainRulesJni {
    external fun nativeReleaseRelation(current: String, published: String): IntArray?
    external fun nativeRedactionKind(toolName: String): Int
    external fun nativeCommandPlan(text: String, toolName: String): IntArray?
    external fun nativePrivateHost(host: String): Int
    external fun nativeSensitiveHeaderName(name: String): Int
    external fun nativeLocalHostSpan(url: String): Long
    external fun nativeIsLocalHost(host: String): Int
    external fun nativeIsLocalTarget(url: String): Int
    external fun nativeParseScheduleHms(text: String): Int
    external fun nativeParseLocalMoment(text: String): Long
    external fun nativeParseWindowTokens(text: String): Int
    external fun nativeSuggestedContextWindow(model: String): Int
    external fun nativeParseRetryAfter(header: String, minSeconds: Int, maxSeconds: Int): Int
    external fun nativeFullDiagnosticAllowed(markerModifiedAt: Long, now: Long): Int
    external fun nativeStaleDiagnosticFile(modifiedAt: Long, now: Long): Int
    external fun nativeHasProviderDetails(id: String, name: String, baseUrl: String): Int
}

internal data class NativeCommandRedaction(val kind: Int, val prefixEnd: Int)

internal object NativeDomainRules {
    const val REDACT_NONE = 0
    const val REDACT_ARGUMENTS = 1
    const val REDACT_OUTPUT = 2

    const val HOST_PUBLIC = 0
    const val HOST_PRIVATE = 1
    const val HOST_IPV6_CHECK = 2

    const val TIME_FALLBACK = -2
    const val MOMENT_FALLBACK = -2L
    const val WINDOW_FALLBACK = Int.MIN_VALUE

    private const val ERR_CURRENT_PARSE = 10
    private const val ERR_CURRENT_COUNT = 11
    private const val ERR_PUBLISHED_PARSE = 12
    private const val ERR_PUBLISHED_COUNT = 13

    fun releaseRelation(current: String, published: String): ReleaseRelation? {
        if (!NativeCore.available) return null
        val words = try {
            NativeDomainRulesJni.nativeReleaseRelation(current, published)
        } catch (_: UnsatisfiedLinkError) {
            return null
        } ?: return null
        if (words.size != 2) return null
        return when (words[0]) {
            0 -> when (words[1]) {
                0 -> ReleaseRelation.UPDATE_AVAILABLE
                1 -> ReleaseRelation.CURRENT
                2 -> ReleaseRelation.LOCAL_AHEAD
                else -> null
            }
            ERR_CURRENT_PARSE -> error("无法识别版本号：$current")
            ERR_CURRENT_COUNT -> throw IllegalArgumentException("无法识别版本号：$current")
            ERR_PUBLISHED_PARSE -> error("无法识别版本号：$published")
            ERR_PUBLISHED_COUNT -> throw IllegalArgumentException("无法识别版本号：$published")
            else -> null
        }
    }

    fun redactionKind(toolName: String): Int? {
        if (!NativeCore.available) return null
        val kind = try {
            NativeDomainRulesJni.nativeRedactionKind(toolName)
        } catch (_: UnsatisfiedLinkError) {
            return null
        }
        return if (kind in REDACT_NONE..REDACT_OUTPUT) kind else null
    }

    fun commandPlan(text: String, toolName: String): NativeCommandRedaction? {
        if (!NativeCore.available) return null
        val words = try {
            NativeDomainRulesJni.nativeCommandPlan(text, toolName)
        } catch (_: UnsatisfiedLinkError) {
            return null
        } ?: return null
        if (words.size != 2) return null
        val kind = words[0]
        val prefixEnd = words[1]
        if (kind !in REDACT_NONE..REDACT_OUTPUT || prefixEnd !in 0..text.length) return null
        return NativeCommandRedaction(kind, prefixEnd)
    }

    fun isPrivateHost(host: String): Int {
        if (!NativeCore.available) return -1
        val status = try {
            NativeDomainRulesJni.nativePrivateHost(host)
        } catch (_: UnsatisfiedLinkError) {
            return -1
        }
        return if (status in HOST_PUBLIC..HOST_IPV6_CHECK) status else -1
    }

    fun isSensitiveHeaderName(name: String): Boolean? {
        if (!NativeCore.available) return null
        val status = try {
            NativeDomainRulesJni.nativeSensitiveHeaderName(name)
        } catch (_: UnsatisfiedLinkError) {
            return null
        }
        return when (status) {
            0 -> false
            1 -> true
            else -> null
        }
    }

    fun localHostSpan(url: String): String? {
        if (!NativeCore.available) return null
        val packed = try {
            NativeDomainRulesJni.nativeLocalHostSpan(url)
        } catch (_: UnsatisfiedLinkError) {
            return null
        }
        if (packed < 0L) return null
        val start = (packed ushr 32).toInt()
        val end = packed.toInt()
        if (start !in 0..end || end > url.length) return null
        return when {
            start == end -> ""
            start == 0 && end == url.length -> url
            else -> url.substring(start, end)
        }
    }

    fun isLocalHost(host: String): Boolean? {
        if (!NativeCore.available) return null
        val status = try {
            NativeDomainRulesJni.nativeIsLocalHost(host)
        } catch (_: UnsatisfiedLinkError) {
            return null
        }
        return when (status) {
            0 -> false
            1 -> true
            else -> null
        }
    }

    fun isLocalTarget(url: String): Boolean? {
        if (!NativeCore.available) return null
        val status = try {
            NativeDomainRulesJni.nativeIsLocalTarget(url)
        } catch (_: UnsatisfiedLinkError) {
            return null
        }
        return when (status) {
            0 -> false
            1 -> true
            else -> null
        }
    }

    fun parseScheduleHms(text: String): Int {
        if (!NativeCore.available) return TIME_FALLBACK
        val status = try {
            NativeDomainRulesJni.nativeParseScheduleHms(text)
        } catch (_: UnsatisfiedLinkError) {
            return TIME_FALLBACK
        }
        return if (status == -1 || status >= 0) status else TIME_FALLBACK
    }

    fun parseLocalMoment(text: String): Long {
        if (!NativeCore.available) return MOMENT_FALLBACK
        val packed = try {
            NativeDomainRulesJni.nativeParseLocalMoment(text)
        } catch (_: UnsatisfiedLinkError) {
            return MOMENT_FALLBACK
        }
        return if (packed == -1L || packed >= 0L) packed else MOMENT_FALLBACK
    }

    fun parseWindowTokens(text: String): Int {
        if (!NativeCore.available) return WINDOW_FALLBACK
        val value = try {
            NativeDomainRulesJni.nativeParseWindowTokens(text)
        } catch (_: UnsatisfiedLinkError) {
            return WINDOW_FALLBACK
        }
        return if (value == -1 || value >= 0) value else WINDOW_FALLBACK
    }

    fun suggestedContextWindow(model: String): Int {
        if (!NativeCore.available) return WINDOW_FALLBACK
        val value = try {
            NativeDomainRulesJni.nativeSuggestedContextWindow(model)
        } catch (_: UnsatisfiedLinkError) {
            return WINDOW_FALLBACK
        }
        return if (value == -1 || value > 0) value else WINDOW_FALLBACK
    }

    const val RETRY_FALLBACK = -2

    fun parseRetryAfter(header: String, minSeconds: Int, maxSeconds: Int): Int {
        if (!NativeCore.available) return RETRY_FALLBACK
        val value = try {
            NativeDomainRulesJni.nativeParseRetryAfter(header, minSeconds, maxSeconds)
        } catch (_: UnsatisfiedLinkError) {
            return RETRY_FALLBACK
        }
        return if (value == -1 || value >= 0) value else RETRY_FALLBACK
    }

    fun fullDiagnosticAllowed(markerModifiedAt: Long, now: Long): Boolean? {
        if (!NativeCore.available) return null
        val status = try {
            NativeDomainRulesJni.nativeFullDiagnosticAllowed(markerModifiedAt, now)
        } catch (_: UnsatisfiedLinkError) {
            return null
        }
        return when (status) {
            0 -> false
            1 -> true
            else -> null
        }
    }

    fun staleDiagnosticFile(modifiedAt: Long, now: Long): Boolean? {
        if (!NativeCore.available) return null
        val status = try {
            NativeDomainRulesJni.nativeStaleDiagnosticFile(modifiedAt, now)
        } catch (_: UnsatisfiedLinkError) {
            return null
        }
        return when (status) {
            0 -> false
            1 -> true
            else -> null
        }
    }

    fun hasProviderDetails(id: String, name: String, baseUrl: String): Boolean? {
        if (!NativeCore.available) return null
        val status = try {
            NativeDomainRulesJni.nativeHasProviderDetails(id, name, baseUrl)
        } catch (_: UnsatisfiedLinkError) {
            return null
        }
        return when (status) {
            0 -> false
            1 -> true
            else -> null
        }
    }
}
