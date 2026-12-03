package com.suixing.agent.llm

import com.suixing.agent.core.NativeCore
import com.suixing.agent.data.NativeDomainRules
import io.mockk.every
import io.mockk.mockkObject
import io.mockk.unmockkObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

class NativeRetryAndDiagnosticParityTest {

    private fun retryHeaders() = listOf(
        null,
        "",
        "   ",
        "0",
        "-0",
        "+7",
        "7",
        " 30 ",
        "3600",
        "-5",
        "soon",
        "Wed, 21 Oct 2026 07:28:00 GMT",
        "2147483648",
        "\u300015\u3000",
    )

    private fun timePairs() = listOf(
        0L to 1_000L,
        -1L to 1_000L,
        1_000L to 999L,
        1_000L to 1_000L,
        1_000L to 1_000L + DIAGNOSTIC_FILE_TTL_MS,
        1_000L to 1_001L + DIAGNOSTIC_FILE_TTL_MS,
    )

    @Test
    fun `kotlin fallback and unlinked guard match retry clamping and diagnostic ttl bounds`() {
        val realAvailable = NativeCore.available
        mockkObject(NativeCore)
        try {
            every { NativeCore.available } returns false
            assertEquals(NativeDomainRules.RETRY_FALLBACK, NativeDomainRules.parseRetryAfter("7", 1, 60))
            assertNull(NativeDomainRules.fullDiagnosticAllowed(1_000L, 2_000L))
            assertNull(NativeDomainRules.staleDiagnosticFile(1_000L, 2_000L + DIAGNOSTIC_FILE_TTL_MS))

            if (!realAvailable) {
                every { NativeCore.available } returns true
                assertEquals(NativeDomainRules.RETRY_FALLBACK, NativeDomainRules.parseRetryAfter("7", 1, 60))
                assertNull(NativeDomainRules.fullDiagnosticAllowed(1_000L, 2_000L))
                assertNull(NativeDomainRules.staleDiagnosticFile(1_000L, 2_000L + DIAGNOSTIC_FILE_TTL_MS))
            }

            assertEquals(MIN_RETRY_DELAY_SECONDS, parseRetryAfter("0"))
            assertEquals(MAX_RETRY_DELAY_SECONDS, parseRetryAfter("3600"))
            assertNull(parseRetryAfter("-5"))
            assertNull(parseRetryAfter(null))
            assertTrue(fullDiagnosticAllowed(1_000L, 1_000L + DIAGNOSTIC_FILE_TTL_MS))
            assertFalse(fullDiagnosticAllowed(1_000L, 1_001L + DIAGNOSTIC_FILE_TTL_MS))
            assertFalse(staleDiagnosticFile(1_000L, 1_000L + DIAGNOSTIC_FILE_TTL_MS))
            assertTrue(staleDiagnosticFile(1_000L, 1_001L + DIAGNOSTIC_FILE_TTL_MS))
        } finally {
            unmockkObject(NativeCore)
        }
    }

    @Test
    fun `native and kotlin retry after and diagnostic rules match identically`() {
        assumeTrue("Native library is unavailable", NativeCore.available)
        val headers = retryHeaders()
        val pairs = timePairs()
        val nativeRetries = headers.map(::parseRetryAfter)
        val nativeAllowed = pairs.map { (m, n) -> fullDiagnosticAllowed(m, n) }
        val nativeStale = pairs.map { (m, n) -> staleDiagnosticFile(m, n) }

        mockkObject(NativeCore)
        try {
            every { NativeCore.available } returns false
            headers.forEachIndexed { idx, h ->
                assertEquals("parseRetryAfter($h)", parseRetryAfter(h), nativeRetries[idx])
            }
            pairs.forEachIndexed { idx, (m, n) ->
                assertEquals("fullDiagnosticAllowed($m, $n)", fullDiagnosticAllowed(m, n), nativeAllowed[idx])
                assertEquals("staleDiagnosticFile($m, $n)", staleDiagnosticFile(m, n), nativeStale[idx])
            }
        } finally {
            unmockkObject(NativeCore)
        }
    }
}
