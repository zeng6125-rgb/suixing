package com.suixing.agent.data

import com.suixing.agent.core.NativeCore
import io.mockk.every
import io.mockk.mockkObject
import io.mockk.unmockkObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assume.assumeTrue
import org.junit.Test

class NativeProviderCleanupParityTest {

    private fun sampleProviders(): List<ProviderConfig> = listOf(
        ProviderConfig(id = "p1", name = "本地服务", baseUrl = "http://lan:8000/v1"),
        ProviderConfig(id = "", name = "本地服务", baseUrl = "http://lan:8000/v1"),
        ProviderConfig(id = "p2", name = " \u3000 ", baseUrl = "http://lan:8000/v1"),
        ProviderConfig(id = "p3", name = "  未命名  ", baseUrl = "http://lan:8000/v1"),
        ProviderConfig(id = "p4", name = "未命名供应商", baseUrl = "http://lan:8000/v1"),
        ProviderConfig(id = "p5", name = "\u00a0", baseUrl = "http://lan:8000/v1"),
        ProviderConfig(id = "p6", name = "OpenAI", baseUrl = "\t\n "),
    )

    @Test
    fun `kotlin fallback and unlinked guard preserve provider cleanup rules`() {
        val realAvailable = NativeCore.available
        val providers = sampleProviders()
        mockkObject(NativeCore)
        try {
            every { NativeCore.available } returns false
            assertNull(NativeDomainRules.hasProviderDetails("p1", "本地服务", "http://lan:8000/v1"))
            val fallback = providers.map { it.hasProviderDetails() }
            assertEquals(listOf(true, false, false, false, false, false, false), fallback)

            if (!realAvailable) {
                every { NativeCore.available } returns true
                assertNull(NativeDomainRules.hasProviderDetails("p1", "本地服务", "http://lan:8000/v1"))
                assertEquals(fallback, providers.map { it.hasProviderDetails() })
            }
        } finally {
            unmockkObject(NativeCore)
        }
    }

    @Test
    fun `native and kotlin provider details checks produce identical results`() {
        assumeTrue("Native library is unavailable", NativeCore.available)
        val providers = sampleProviders()
        val nativeResults = providers.map { it.hasProviderDetails() }
        mockkObject(NativeCore)
        try {
            every { NativeCore.available } returns false
            assertEquals(providers.map { it.hasProviderDetails() }, nativeResults)
        } finally {
            unmockkObject(NativeCore)
        }
    }
}
