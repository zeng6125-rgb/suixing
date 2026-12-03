package com.suixing.agent.data

import android.content.Context
import com.suixing.agent.core.NativeCore
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

class NativeProfileOpsParityTest {

    @Test
    fun `native and kotlin profile ops agree across sections, duplicates, blanks, and limits`() {
        assumeTrue("Native profile ops library is unavailable", NativeCore.available)
        val rawSamples = listOf(
            "",
            "没有变更",
            "+ [兴趣爱好] 骑行\r\n+   [  ] 未分类条\n~ 旧条 => 新条\n- 要删条\n+ 紧跟文本",
            "+ [] 空括号保留\n~ 无效 =>\n~ => 空左\n- \n+ ",
        )
        val oldProfiles = listOf(
            "",
            "### 沟通风格\n- 旧条\n- 要删条\n\n### 兴趣爱好\n- 玩键盘\n- 重复项",
            "散行无头\n- 首条\n### \n- 回到其它\n### 兴趣爱好\n- 重复项",
        )
        val nativeParsed = rawSamples.map { parseProfileOps(it) }
        val combos = mutableListOf<Triple<String, List<ProfileOp>, Int>>()
        for (old in oldProfiles) {
            for (ops in nativeParsed) {
                for (limit in listOf(0, 20, 8000)) {
                    combos += Triple(old, ops, limit)
                }
            }
            combos += Triple(old, listOf(ProfileOp.Remove("重复项")), 8000)
        }
        val nativeApplied = combos.map { (old, ops, limit) -> applyProfileOps(old, ops, limit) }

        mockkObject(NativeCore)
        try {
            every { NativeCore.available } returns false
            rawSamples.forEachIndexed { index, raw ->
                assertEquals("parse mismatch for sample #$index", nativeParsed[index], parseProfileOps(raw))
            }
            combos.forEachIndexed { index, (old, ops, limit) ->
                assertEquals(
                    "apply mismatch for combo #$index",
                    nativeApplied[index],
                    applyProfileOps(old, ops, limit),
                )
            }
        } finally {
            unmockkObject(NativeCore)
        }
    }

    @Test
    fun `native and kotlin profile bullet loss agree across whitespace, CRLF, and unicode cases`() {
        assumeTrue("Native profile ops library is unavailable", NativeCore.available)
        val context = mockk<Context>()
        every { context.filesDir } returns File(".")
        val store = UserProfileStore(context)

        val pairs = listOf(
            "" to "- 新增",
            "没有成条内容\n只有段落" to "",
            "### 沟通风格\r\n  -  喜欢\u3000先看 结论\t\n- 说话 简短\n- 说话 简短\n- \u3000 \n- 保留\t制表符\n- 保留\u00A0空格\n- 带表情😀" to
                "### 沟通风格\n- 喜欢先看结论\n- 说话　简短\n- 保留制表符\n- 保留空格\n- 带表情 😀",
            "- A\n- B\n- C\n- D" to "- A",
            "- 单行无换行" to "",
        )
        val nativeResults = pairs.map { (old, next) -> store.bulletLossPacked(old, next) }

        mockkObject(NativeCore)
        try {
            every { NativeCore.available } returns false
            pairs.forEachIndexed { index, (old, next) ->
                assertEquals(
                    "bullet loss mismatch for case #$index",
                    nativeResults[index],
                    store.bulletLossPacked(old, next),
                )
            }
        } finally {
            unmockkObject(NativeCore)
        }
    }
}
