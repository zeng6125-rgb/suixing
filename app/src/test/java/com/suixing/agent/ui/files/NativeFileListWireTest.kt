package com.suixing.agent.ui.files

import com.suixing.agent.ui.chat.FileReferenceSuggestion
import com.suixing.agent.ui.chat.fileReferenceSuggestions
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class NativeFileListWireTest {
    @get:Rule val temp = TemporaryFolder()

    private fun encodeList(
        sorted: Boolean,
        items: List<Triple<String, Boolean, Pair<Long, Long>>>,
    ): ByteArray {
        val encodedNames = items.map { it.first.toByteArray(Charsets.UTF_8) }
        val total = 12 + items.indices.sumOf { 21 + encodedNames[it].size }
        val buf = ByteBuffer.allocate(total).order(ByteOrder.LITTLE_ENDIAN)
        buf.putInt(NativeFileList.MAGIC_LIST)
        buf.putInt(if (sorted) 1 else 0)
        buf.putInt(items.size)
        for (i in items.indices) {
            val (_, isDir, meta) = items[i]
            val nameBytes = encodedNames[i]
            buf.put(if (isDir) 1.toByte() else 0.toByte())
            buf.putLong(meta.first)
            buf.putLong(meta.second)
            buf.putInt(nameBytes.size)
            buf.put(nameBytes)
        }
        return buf.array()
    }

    private fun encodeSuggestions(items: List<Pair<String, Boolean>>): ByteArray {
        val encodedNames = items.map { it.first.toByteArray(Charsets.UTF_8) }
        val total = 8 + items.indices.sumOf { 5 + encodedNames[it].size }
        val buf = ByteBuffer.allocate(total).order(ByteOrder.LITTLE_ENDIAN)
        buf.putInt(NativeFileList.MAGIC_SUGGEST)
        buf.putInt(items.size)
        for (i in items.indices) {
            val nameBytes = encodedNames[i]
            buf.put(if (items[i].second) 1.toByte() else 0.toByte())
            buf.putInt(nameBytes.size)
            buf.put(nameBytes)
        }
        return buf.array()
    }

    @Test fun `decodeList decodes sorted and unsorted frames including CJK and emoji`() {
        val dir = temp.newFolder("list-root")
        val items = listOf(
            Triple("文档📁", true, 4096L to 1_700_000_000_000L),
            Triple("Alpha.txt", false, 512L to 1_700_000_123_456L),
            Triple("😀note.md", false, 0L to 0L),
        )
        val sortedResult = checkNotNull(NativeFileList.decodeList(dir, encodeList(true, items)))
        assertTrue(sortedResult.sorted)
        assertEquals(listOf("文档📁", "Alpha.txt", "😀note.md"), sortedResult.entries.map { it.name })
        assertEquals(listOf(true, false, false), sortedResult.entries.map { it.isDirectory })
        assertEquals("文件夹", sortedResult.entries[0].sizeLabel())
        assertEquals("512 B", sortedResult.entries[1].sizeLabel())
        assertEquals(File(dir, "Alpha.txt"), sortedResult.entries[1].file)
        val cachedFirst = sortedResult.entries[1].sortName
        assertEquals("alpha.txt", cachedFirst)
        assertSame(cachedFirst, sortedResult.entries[1].sortName)

        val unsorted = checkNotNull(NativeFileList.decodeList(dir, encodeList(false, items)))
        assertFalse(unsorted.sorted)
        assertEquals(3, unsorted.entries.size)

        val empty = checkNotNull(NativeFileList.decodeList(dir, encodeList(true, emptyList())))
        assertTrue(empty.sorted)
        assertTrue(empty.entries.isEmpty())
    }

    @Test fun `decodeList rejects malformed magic lengths truncation and trailing bytes`() {
        val dir = temp.root
        assertNull(NativeFileList.decodeList(dir, ByteArray(11)))
        val valid = encodeList(true, listOf(Triple("a.txt", false, 1L to 2L)))
        assertNull(NativeFileList.decodeList(dir, valid.copyOf(valid.size - 1)))
        assertNull(NativeFileList.decodeList(dir, valid + byteArrayOf(0)))

        val badMagic = valid.copyOf().also { it[0] = 0 }
        assertNull(NativeFileList.decodeList(dir, badMagic))

        val negativeCount = ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(NativeFileList.MAGIC_LIST)
            .putInt(1)
            .putInt(-1)
            .array()
        assertNull(NativeFileList.decodeList(dir, negativeCount))

        val negativeNameLen = ByteBuffer.allocate(12 + 21).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(NativeFileList.MAGIC_LIST)
            .putInt(1)
            .putInt(1)
            .put(0)
            .putLong(0L)
            .putLong(0L)
            .putInt(-5)
            .array()
        assertNull(NativeFileList.decodeList(dir, negativeNameLen))
    }

    @Test fun `decodeSuggestions decodes valid frames and rejects malformed payloads`() {
        val dir = temp.newFolder("suggest-root")
        val payload = encodeSuggestions(
            listOf(
                "Reports" to true,
                "中文报告.md" to false,
                "😀.txt" to false,
            ),
        )
        val decoded = checkNotNull(NativeFileList.decodeSuggestions(dir, payload))
        assertEquals(
            listOf(
                FileReferenceSuggestion(File(dir, "Reports").absolutePath, "Reports", true),
                FileReferenceSuggestion(File(dir, "中文报告.md").absolutePath, "中文报告.md", false),
                FileReferenceSuggestion(File(dir, "😀.txt").absolutePath, "😀.txt", false),
            ),
            decoded,
        )

        assertNull(NativeFileList.decodeSuggestions(dir, ByteArray(7)))
        assertNull(NativeFileList.decodeSuggestions(dir, payload.copyOf(payload.size - 1)))
        assertNull(NativeFileList.decodeSuggestions(dir, payload + byteArrayOf(1)))
        assertNull(NativeFileList.decodeSuggestions(dir, payload.copyOf().also { it[0] = 0 }))

        val tooMany = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(NativeFileList.MAGIC_SUGGEST)
            .putInt(257)
            .array()
        assertNull(NativeFileList.decodeSuggestions(dir, tooMany))
    }

    @Test fun `supportsAsciiLowercaseLocale excludes locales with non-ASCII ASCII-letter folding`() {
        assertTrue(NativeFileList.supportsAsciiLowercaseLocale(Locale.US))
        assertTrue(NativeFileList.supportsAsciiLowercaseLocale(Locale.SIMPLIFIED_CHINESE))
        assertTrue(NativeFileList.supportsAsciiLowercaseLocale(Locale.ROOT))
        assertFalse(NativeFileList.supportsAsciiLowercaseLocale(Locale("tr", "TR")))
        assertFalse(NativeFileList.supportsAsciiLowercaseLocale(Locale("az", "AZ")))
        assertFalse(NativeFileList.supportsAsciiLowercaseLocale(Locale("lt", "LT")))
    }

    @Test fun `host JVM fallback lists directories and suggests matches consistently`() = runBlocking {
        val dir = temp.newFolder("fallback-root")
        File(dir, "SubDir").mkdir()
        File(dir, "alpha.txt").writeText("hello")
        File(dir, "Beta.txt").writeText("world")
        File(dir, "中文文档.md").writeText("cn")

        val listing = checkNotNull(readFileListing(dir))
        assertEquals(listOf("SubDir", "alpha.txt", "Beta.txt", "中文文档.md"), listing.entries.map { it.name })
        assertTrue(listing.entries.first().isDirectory)

        val suggestions = fileReferenceSuggestions(dir, "txt")
        assertNotNull(suggestions)
        assertEquals(listOf("alpha.txt", "Beta.txt"), suggestions.map { it.name })
    }
}
