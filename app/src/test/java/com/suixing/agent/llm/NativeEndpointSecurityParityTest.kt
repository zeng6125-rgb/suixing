package com.suixing.agent.llm

import com.suixing.agent.core.NativeCore
import com.suixing.agent.data.NativeDomainRules
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import io.mockk.verify
import okhttp3.Interceptor
import okhttp3.Request
import okhttp3.Response
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.IOException

class NativeEndpointSecurityParityTest {

    @Test
    fun `native and kotlin private host and sensitive header checks agree`() {
        assumeTrue("Native domain rules library is unavailable", NativeCore.available)
        val hosts = listOf(
            "localhost",
            "[LOCALHOST]",
            "proxy.local",
            ".local",
            "[ localhost ]",
            "000010.0.0.1",
            "172.16.0.1",
            "172.32.0.1",
            "192.168.1.255",
            "192.168.1.256",
            "169.254.1.1",
            "10.attacker.com",
            "::1",
            "[fd00::1]",
            "2001:db8::1",
        )
        val headers = listOf(
            "Authorization",
            "x-authorization",
            "Cookie",
            "set-cookie",
            "x-refresh-token",
            "X-Api-Key",
            "my_apikey",
            "Accept",
        )
        val nativeHosts = hosts.map { isPrivateEndpointHost(it) }
        val nativeHeaders = headers.map { isSensitiveHeaderName(it) }
        val ipv6Sentinel = NativeDomainRules.isPrivateHost("::1")
        assertEquals(NativeDomainRules.HOST_IPV6_CHECK, ipv6Sentinel)

        mockkObject(NativeCore)
        try {
            every { NativeCore.available } returns false
            hosts.forEachIndexed { idx, host ->
                assertEquals("host=$host", nativeHosts[idx], isPrivateEndpointHost(host))
            }
            headers.forEachIndexed { idx, name ->
                assertEquals("header=$name", nativeHeaders[idx], isSensitiveHeaderName(name))
            }
        } finally {
            unmockkObject(NativeCore)
        }
    }

    @Test
    fun `fallback guard still distinguishes authorization cookie token and api-key`() {
        mockkObject(NativeCore)
        try {
            every { NativeCore.available } returns false
            assertFalse(isPrivateEndpointHost(".local"))
            assertTrue(isPrivateEndpointHost("000010.0.0.1"))
            assertFalse(isSensitiveHeaderName("set-cookie"))
            assertFalse(isSensitiveHeaderName("x-authorization"))
            assertTrue(isSensitiveHeaderName("x-auth-token"))
            assertTrue(isSensitiveHeaderName("x-apikey"))

            val blockedChain = mockk<Interceptor.Chain>()
            every { blockedChain.request() } returns Request.Builder()
                .url("http://example.com/v1")
                .header("Cookie", "session=abc")
                .build()
            try {
                PublicCredentialGuard().intercept(blockedChain)
                fail("Must block cleartext public Cookie")
            } catch (expected: IOException) {
                assertTrue(expected is EndpointPolicyException)
            }
            verify(exactly = 0) { blockedChain.proceed(any()) }

            val allowedReq = Request.Builder()
                .url("http://example.com/v1")
                .header("Set-Cookie", "k=v")
                .header("Authorization", "   ")
                .build()
            val response = mockk<Response>()
            val allowedChain = mockk<Interceptor.Chain>()
            every { allowedChain.request() } returns allowedReq
            every { allowedChain.proceed(allowedReq) } returns response
            assertSame(response, PublicCredentialGuard().intercept(allowedChain))
        } finally {
            unmockkObject(NativeCore)
        }
    }
}
