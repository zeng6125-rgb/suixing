package com.suixing.agent.skills

import com.suixing.agent.core.NativeCore
import io.mockk.every
import io.mockk.mockkObject
import io.mockk.unmockkObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class NativeSkillCatalogR8ParityTest {

    @get:Rule
    val folder = TemporaryFolder()

    @Test
    fun `kotlin fallback and unlinked guard preserve skill header compose source and state rules`() {
        val realAvailable = NativeCore.available
        val bigMd = "\n  \n---\nname: test\ndescription: d\n---\n\nFirst body line\n" +
            "Second body line\n" + "z".repeat(8_000)
        val skillFile = File(folder.root, "SKILL.md").apply { writeText(bigMd) }

        mockkObject(NativeCore)
        try {
            every { NativeCore.available } returns false
            assertNull(NativeSkillCatalog.headerEndOffset("abc\n", true))
            assertNull(NativeSkillCatalog.composeSkill("id", "desc", "body"))
            assertNull(NativeSkillCatalog.skillSourceOf("downloaded"))
            assertNull(NativeSkillCatalog.admissionPolicy(true, SkillSource.DOWNLOADED))
            assertNull(NativeSkillCatalog.pruneState(setOf("a"), emptyMap(), setOf("a")))

            val header = skillHeaderText(skillFile)
            assertEquals("\n  \n---\nname: test\ndescription: d\n---\n\nFirst body line\n", header)
            val composed = composeSkill("my-id \nrest", " summary\r\nextra ", "\n line 1\nline 2 \n")
            assertEquals("---\nname: my-id\ndescription: summary\n---\n\nline 1\nline 2\n", composed)
            assertEquals(SkillSource.DOWNLOADED, skillSourceOf("  DOWNLOADED "))
            assertEquals(SkillSource.BUILTIN, skillSourceOf("builtin"))
            assertEquals(SkillSource.USER, skillSourceOf("custom"))
            assertEquals(SkillSource.USER, skillSourceOf(null))

            val admitted = SkillState().admitting("ext", SkillSource.DOWNLOADED, "https://x.com", 42L)
            assertTrue("ext" in admitted.disabled)
            val created = admitted.createdByModel("ext", 99L)
            assertFalse("ext" in created.disabled)
            assertEquals(SkillSource.USER.key, created.origins["ext"]?.source)

            val state = SkillState(
                disabled = setOf("gone", "keep"),
                origins = mapOf(
                    "gone" to SkillOrigin("downloaded", "https://a", 1L),
                    "keep" to SkillOrigin("user", "", 2L),
                ),
            )
            val pruned = state.pruning(setOf("keep", "extra"))
            assertEquals(setOf("keep"), pruned.disabled)
            assertEquals(setOf("keep"), pruned.origins.keys)

            if (!realAvailable) {
                every { NativeCore.available } returns true
                assertNull(NativeSkillCatalog.headerEndOffset("abc\n", true))
                assertNull(NativeSkillCatalog.composeSkill("id", "desc", "body"))
                assertNull(NativeSkillCatalog.skillSourceOf("downloaded"))
                assertNull(NativeSkillCatalog.admissionPolicy(true, SkillSource.DOWNLOADED))
                assertNull(NativeSkillCatalog.pruneState(setOf("a"), emptyMap(), setOf("a")))
                assertEquals(header, skillHeaderText(skillFile))
                assertEquals(composed, composeSkill("my-id \nrest", " summary\r\nextra ", "\n line 1\nline 2 \n"))
                assertEquals(pruned, state.pruning(setOf("keep", "extra")))
            }
        } finally {
            unmockkObject(NativeCore)
        }
    }

    @Test
    fun `native and kotlin skill catalog rules match across header compose source and state`() {
        assumeTrue("Native library is unavailable", NativeCore.available)
        val docs = listOf(
            "\n  \n---\nname: test\n---\n\nFirst body\nSecond line\n" + "x".repeat(6_000),
            "No frontmatter\nSecond line\n",
            "---\nname: unterminated\n",
        )
        val files = docs.mapIndexed { idx, content ->
            File(folder.root, "skill-$idx.md").apply { writeText(content) }
        }
        val state = SkillState(
            disabled = linkedSetOf("b", "a", "c"),
            origins = linkedMapOf(
                "c" to SkillOrigin("downloaded", "https://c", 10L),
                "a" to SkillOrigin("user", "", 20L),
                "d" to SkillOrigin("builtin", "", 30L),
            ),
        )
        val live = setOf("c", "a")

        val nativeHeaders = files.map(::skillHeaderText)
        val nativeComposed = composeSkill(" id\r\ntail ", " desc\nmore ", "  body\u00a0tail \n")
        val nativeSources = listOf("downloaded", " DOWNLOADED ", "builtin", "user", "unknown", "user\u00a0")
            .map(::skillSourceOf)
        val nativeAdmitted = state.admitting("x", SkillSource.DOWNLOADED, "https://x", 100L)
        val nativeCreated = state.createdByModel("b", 200L)
        val nativePruned = state.pruning(live)

        mockkObject(NativeCore)
        try {
            every { NativeCore.available } returns false
            assertEquals(files.map(::skillHeaderText), nativeHeaders)
            assertEquals(composeSkill(" id\r\ntail ", " desc\nmore ", "  body\u00a0tail \n"), nativeComposed)
            assertEquals(
                listOf("downloaded", " DOWNLOADED ", "builtin", "user", "unknown", "user\u00a0").map(::skillSourceOf),
                nativeSources,
            )
            assertEquals(state.admitting("x", SkillSource.DOWNLOADED, "https://x", 100L), nativeAdmitted)
            assertEquals(state.createdByModel("b", 200L), nativeCreated)
            assertEquals(state.pruning(live), nativePruned)
        } finally {
            unmockkObject(NativeCore)
        }
    }
}
