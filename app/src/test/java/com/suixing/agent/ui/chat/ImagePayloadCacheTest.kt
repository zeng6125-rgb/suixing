package com.suixing.agent.ui.chat

import androidx.compose.runtime.Applier
import androidx.compose.runtime.Composition
import androidx.compose.runtime.Recomposer
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import java.lang.ref.WeakReference

import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

class ImagePayloadCacheTest {
    @After fun tearDown() {
        ImagePayloadCache.clearForTest()
    }

    @Test fun cachesByIdentityAndValueWithoutCollidingOnEqualLengthStrings() {
        val a = "AAAA".repeat(40) + "1111"
        val b = "AAAA".repeat(40) + "2222"
        val payloadA = DecodedImagePayload(byteArrayOf(1, 2, 3), "screenshot:aaa")
        val payloadB = DecodedImagePayload(byteArrayOf(4, 5, 6), "screenshot:bbb")

        assertNull(ImagePayloadCache.peek(a))
        ImagePayloadCache.put(a, payloadA)
        ImagePayloadCache.put(b, payloadB)

        assertSame(payloadA, ImagePayloadCache.peek(a))
        assertSame(payloadB, ImagePayloadCache.peek(b))

        // Distinct String instance with identical content also hits cache.
        val aCopy = String(a.toCharArray())
        val hit = ImagePayloadCache.peek(aCopy)
        assertNotNull(hit)
        assertArrayEquals(payloadA.bytes, hit!!.bytes)
        assertEquals(payloadA.cacheKey, hit.cacheKey)
    }

    @Test fun matchingSamplesCannotReplaceACollectedSource() {
        val a = "A".repeat(164)
        val b = a.replaceRange(50, 51, "B")
        ImagePayloadCache.put(a, DecodedImagePayload(byteArrayOf(1), "a"))
        val entries = ImagePayloadCache.javaClass.getDeclaredField("map").apply { isAccessible = true }
        val entry = (entries.get(ImagePayloadCache) as Map<*, *>).values.single()!!
        val source = entry.javaClass.getDeclaredField("sourceRef").apply { isAccessible = true }
        (source.get(entry) as WeakReference<*>).clear()
        assertNull(ImagePayloadCache.peek(b))
    }

    @Test fun replacingImageInTheSameSlotDisplaysTheNewCachedPayload() = runBlocking {
        val first = DecodedImagePayload(byteArrayOf(1), "a")
        val second = DecodedImagePayload(byteArrayOf(2), "b")
        ImagePayloadCache.put("AAAA", first)
        ImagePayloadCache.put("BBBB", second)
        val recomposer = Recomposer(coroutineContext)
        val composition = Composition(mockk<Applier<Unit>>(relaxed = true), recomposer)
        var displayed: DecodedImagePayload? = null
        fun show(source: String) = composition.setContent { displayed = rememberImagePayload(source) }
        try {
            show("AAAA")
            assertSame(first, displayed)
            show("BBBB")
            assertSame(second, displayed)
        } finally {
            composition.dispose()
            recomposer.close()
        }
    }

    @Test fun evictsLeastRecentlyUsedEntriesWhenByteBudgetIsExceeded() {
        val bigChunk = ByteArray(6 * 1024 * 1024) { 7 }
        val k1 = "1".repeat(80)
        val k2 = "2".repeat(80)
        val k3 = "3".repeat(80)

        ImagePayloadCache.put(k1, DecodedImagePayload(bigChunk, "k1"))
        ImagePayloadCache.put(k2, DecodedImagePayload(bigChunk, "k2"))
        // Touch k1 so k2 becomes least-recently-used.
        assertNotNull(ImagePayloadCache.peek(k1))
        // Inserting a third 6MB entry pushes total to 18MB > 16MB budget -> k2 must be evicted.
        ImagePayloadCache.put(k3, DecodedImagePayload(bigChunk, "k3"))

        assertNotNull(ImagePayloadCache.peek(k1))
        assertNull(ImagePayloadCache.peek(k2))
        assertNotNull(ImagePayloadCache.peek(k3))
    }
}
