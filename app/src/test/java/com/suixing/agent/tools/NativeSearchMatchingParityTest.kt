package com.suixing.agent.tools

import com.suixing.agent.core.NativeCore
import io.mockk.every
import io.mockk.mockkObject
import io.mockk.unmockkObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

class NativeSearchMatchingParityTest {

    private fun sampleQueries() = listOf(
        Triple("Hello WORLD", "world", false),
        Triple("WORLD", "world", true),
        Triple("中文配置Key", "配置key", false),
        Triple("a.c", "a.c", false),
        Triple("abc", "a.c", false),
        Triple("Äudit", "äudit", false),
        Triple("Kelvin \u212A", "k", false),
        Triple("Äudit", "Äudit", true),
        Triple("short", "longer_query", false),
        Triple("any", "", true),
    )

    @Test
    fun `kotlin fallback and unlinked guard preserve search line matching`() {
        val realAvailable = NativeCore.available
        val cases = sampleQueries()
        mockkObject(NativeCore)
        try {
            every { NativeCore.available } returns false
            assertNull(NativeFileSearch.lineMatches("Hello WORLD", "world", false))
            val fallback = cases.map { (line, query, cs) -> searchLineMatches(line, query, cs, null) }
            assertEquals(listOf(true, false, true, true, false, true, true, true, false, true), fallback)
            assertTrue(searchLineMatches("WORLD", "w.*d", false, searchPattern("w.*d", false)))
            assertFalse(searchLineMatches("WORLD", "w.*d", true, searchPattern("w.*d", true)))

            if (!realAvailable) {
                every { NativeCore.available } returns true
                assertNull(NativeFileSearch.lineMatches("Hello WORLD", "world", false))
                cases.forEachIndexed { idx, (line, query, cs) ->
                    assertEquals(fallback[idx], searchLineMatches(line, query, cs, null))
                }
            }
        } finally {
            unmockkObject(NativeCore)
        }
    }

    @Test
    fun `native and kotlin line matching agree across literal ascii cjk and fallback cases`() {
        assumeTrue("Native library is unavailable", NativeCore.available)
        val cases = sampleQueries()
        val nativeResults = cases.map { (line, query, cs) -> searchLineMatches(line, query, cs, null) }
        mockkObject(NativeCore)
        try {
            every { NativeCore.available } returns false
            cases.forEachIndexed { idx, (line, query, cs) ->
                assertEquals("case[$idx]", searchLineMatches(line, query, cs, null), nativeResults[idx])
            }
        } finally {
            unmockkObject(NativeCore)
        }
    }
}
