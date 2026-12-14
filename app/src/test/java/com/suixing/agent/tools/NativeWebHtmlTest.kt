package com.suixing.agent.tools

import org.junit.Assert.assertEquals
import org.junit.Test

class NativeWebHtmlTest {

    @Test
    fun `htmlToText handles unclosed tags comments entities and blank line collapsing`() {
        val sample = "<p>First</p><!-- hide --><script>x</script>\n\n\n\n<ul><li>Item &amp; 1</li></ul><>keep"
        assertEquals("First\n\n- Item & 1\n<>keep", htmlToText(sample))
    }

    @Test
    fun `decodeEntities leaves overflowing hex intact and drops overrange unicode`() {
        assertEquals("&#x80000000;", decodeEntities("&#x80000000;"))
        assertEquals("A", decodeEntities("&#x0041;&#x200000;"))
        assertEquals(" X", decodeEntities("&NbSp;X"))
        assertEquals("<>plain<\ntail", htmlToText("<>plain<<br>tail</p>"))
    }

    @Test
    fun `native byte wrappers guard invalid ranges cleanly`() {
        val sample = "<p>Hello</p>".toByteArray(Charsets.UTF_8)
        assertEquals(null, NativeWebHtml.fetchBytesToText(sample, -1, "text/html", null, false, 100))
        assertEquals(null, NativeWebHtml.fetchBytesToText(sample, sample.size + 1, "text/html", null, false, 100))
        assertEquals(null, NativeWebHtml.fetchBytesToText(sample, sample.size, "text/html", null, false, 0))
        assertEquals(null, NativeWebHtml.parseDuckDuckGoBytes(sample, -1, "text/html", null, 5))
        assertEquals(null, NativeWebHtml.formatTavilyBytes(sample, sample.size + 1, 5))
    }
}
