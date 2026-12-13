package com.suixing.agent.ui.chat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 全屏预览解图的降采样（审计 D-3）。
 *
 * 守两件事：
 *  - 本 App 自己写进去的附件（[ATTACHMENT_MAX_WIDTH] = 1280）**不采样** —— 预览与改动前逐
 *    像素相同，观感不变；
 *  - 更大的图（更早版本/别的来源写下的 base64）按 2 的幂降采样，最长边不超过上限。
 */
class ImagePreviewSampleTest {

    @Test
    fun `app's own attachments decode at full size`() {
        // 1280×（任意高度）是 [bitmapAttachment] 的输出上限。
        assertEquals(1, previewSampleSize(1280, 960))
        assertEquals(1, previewSampleSize(960, 1280))
        assertEquals(1, previewSampleSize(320, 240))
    }

    @Test
    fun `right at the cap still decodes at full size`() {
        assertEquals(1, previewSampleSize(2048, 1536))
    }

    @Test
    fun `larger images are halved until they fit`() {
        assertEquals(2, previewSampleSize(2049, 1024))
        assertEquals(2, previewSampleSize(4096, 4096))
        assertEquals(4, previewSampleSize(8192, 100))
    }

    @Test
    fun `unknown bounds are never sampled`() {
        // inJustDecodeBounds 失败时是 0（不是图片/读不出尺寸）—— 按原样解，交给调用方判空。
        assertEquals(1, previewSampleSize(0, 0))
        assertEquals(1, previewSampleSize(-1, 100))
    }

    @Test
    fun `decoded longest side never exceeds the cap`() {
        for (side in listOf(2049, 3000, 4096, 5000, 12_000)) {
            val decoded = side / previewSampleSize(side, side)
            assertTrue("side=$side decoded=$decoded", decoded <= 2048)
        }
    }

    @Test
    fun `attachmentSampleSize keeps high-res photos at or above target before smooth scaling`() {
        assertEquals(2048, ATTACHMENT_MAX_WIDTH)
        assertEquals(1, attachmentSampleSize(1920, 1080))
        assertEquals(1, attachmentSampleSize(4032, 3024))
        assertEquals(2, attachmentSampleSize(4096, 3072))
        assertEquals(2, attachmentSampleSize(6000, 4500))
        assertEquals(4, attachmentSampleSize(8192, 6144))
    }

    @Test
    fun `imageGridColumns packs multi-photo bubbles cleanly`() {
        assertEquals(1, imageGridColumns(0))
        assertEquals(1, imageGridColumns(1))
        assertEquals(2, imageGridColumns(2))
        assertEquals(3, imageGridColumns(3))
        assertEquals(2, imageGridColumns(4))
        assertEquals(3, imageGridColumns(5))
        assertEquals(3, imageGridColumns(9))
    }

    @Test
    fun `horizontalEdgeFadeStrengths ramps symmetrically at start, middle, end, and RTL`() {
        assertEquals(0f to 0f, horizontalEdgeFadeStrengths(0, maxValue = 0, fadePx = 60f))
        assertEquals(0f to 1f, horizontalEdgeFadeStrengths(0, maxValue = 200, fadePx = 60f))
        assertEquals(0.5f to 1f, horizontalEdgeFadeStrengths(30, maxValue = 200, fadePx = 60f))
        assertEquals(1f to 1f, horizontalEdgeFadeStrengths(100, maxValue = 200, fadePx = 60f))
        assertEquals(1f to 0.5f, horizontalEdgeFadeStrengths(170, maxValue = 200, fadePx = 60f))
        assertEquals(1f to 0f, horizontalEdgeFadeStrengths(200, maxValue = 200, fadePx = 60f))
        assertEquals(1f to 0f, horizontalEdgeFadeStrengths(0, maxValue = 200, fadePx = 60f, isRtl = true))
        assertEquals(0f to 1f, horizontalEdgeFadeStrengths(200, maxValue = 200, fadePx = 60f, isRtl = true))
    }

    @Test
    fun `reconcileMountedAttachments keeps removed chips mounted for exit animation and preserves keys`() {
        var seq = 0
        val nextKey = { ++seq }
        val a = Attachment(base64 = "a", label = "photo.jpg")
        val b = Attachment(base64 = "b", label = "photo.jpg")
        val c = Attachment(base64 = "c", label = "doc.txt", filePath = "/tmp/doc.txt")

        val initial = reconcileMountedAttachments(emptyList(), listOf(a, b, c), nextKey)
        assertEquals(listOf(1, 2, 3), initial.map { it.key })
        assertTrue(initial.all { it.visible })

        // Removing the first duplicate keeps b's key (2) and c's key (3) intact while marking a invisible.
        val afterRemoveA = reconcileMountedAttachments(initial, listOf(b, c), nextKey)
        assertEquals(listOf(1, 2, 3), afterRemoveA.map { it.key })
        assertEquals(listOf(false, true, true), afterRemoveA.map { it.visible })

        // Adding a new item while a is still exiting assigns a new key without dropping the exiting entry.
        val d = Attachment(base64 = "d", label = "new.jpg")
        val afterAddD = reconcileMountedAttachments(afterRemoveA, listOf(b, c, d), nextKey)
        assertEquals(listOf(1, 2, 3, 4), afterAddD.map { it.key })
        assertEquals(listOf(false, true, true, true), afterAddD.map { it.visible })
    }
}
