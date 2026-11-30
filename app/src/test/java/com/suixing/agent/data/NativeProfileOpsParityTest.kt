package com.suixing.agent.data

import com.suixing.agent.core.NativeCore
import io.mockk.every
import io.mockk.mockkObject
import io.mockk.unmockkObject
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Test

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
}
