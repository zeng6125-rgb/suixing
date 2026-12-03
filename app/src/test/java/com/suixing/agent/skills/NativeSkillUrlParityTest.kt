package com.suixing.agent.skills

import com.suixing.agent.core.NativeCore
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Test

class NativeSkillUrlParityTest {
    @Test
    fun kotlinFallbacksHandleUrlIdDeduplicationAndSanitization() {
        assertEquals("daily-checkin", skillIdFromUrlKotlin("https://example.com/skills/daily-checkin.md", emptySet()))
        assertEquals("example.com", skillIdFromUrlKotlin("https://example.com/skills/SKILL.md", emptySet()))
        assertEquals("a-3", skillIdFromUrlKotlin("https://e.com/a.md", setOf("a", "a-2")))
        assertEquals("skill", sanitizeSkillIdKotlin("///"))
        assertEquals("中文-id", sanitizeSkillIdKotlin("  中文/id.. "))
    }

    @Test
    fun nativeSkillUrlAndSanitizeMatchKotlinAcrossAllEdgeCases() {
        assumeTrue(NativeCore.available)
        val ids = listOf(
            "",
            "   ",
            "///",
            "..name--",
            "daily-checkin",
            "a/b\\c",
            "中文_测试.v1",
            "a\uD83D\uDE00b",
            "lone\uD800x",
        )
        for (id in ids) {
            assertEquals(sanitizeSkillIdKotlin(id), NativeSkillCatalog.sanitizeSkillId(id))
        }

        val urlCases = listOf(
            "https://example.com/skills/daily-checkin.md" to emptySet(),
            "https://example.com/a/daily-checkin.md?v=2#top" to emptySet(),
            "https://example.com/skills/SKILL.md" to emptySet(),
            "https://example.com:8443/skills/skill.md" to emptySet(),
            "https://example.com/" to emptySet(),
            "https://example.com//" to emptySet(),
            "" to emptySet(),
            "https://example.com/daily-checkin.md" to setOf("daily-checkin"),
            "https://e.com/a.md" to setOf("a", "a-2"),
            "https://example.com/skills/中文技能.md" to setOf("中文技能"),
        )
        for ((url, taken) in urlCases) {
            assertEquals(skillIdFromUrlKotlin(url, taken), NativeSkillCatalog.skillIdFromUrl(url, taken))
        }
    }
}
