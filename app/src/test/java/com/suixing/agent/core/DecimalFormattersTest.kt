package com.suixing.agent.core

import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.Locale

class DecimalFormattersTest {
    @Test fun fixed1AndFixed2MatchCommonFormatting() {
        assertEquals("0.0", formatFixed1(0.0, Locale.US))
        assertEquals("1.5 KB", formatFixed1(1.5, Locale.US, " KB"))
        assertEquals("10.0%", formatFixed1(9.99, Locale.US, "%"))
        assertEquals("0.00", formatFixed2(0.0, Locale.US))
        assertEquals("1.00 GB", formatFixed2(1.0, Locale.US, " GB"))
        assertEquals("99.95%", formatFixed2(99.951, Locale.US, "%"))
        assertEquals("100.00%", formatFixed2(99.999, Locale.US, "%"))
    }

    @Test fun compactTenthsOmitsZeroFractionAndSupportsOverflowRounding() {
        assertEquals("6.9K", formatCompactTenthsUs(6.9, "K"))
        assertEquals("1M", formatCompactTenthsUs(1.0, "M"))
        assertEquals("100K", formatCompactTenthsUs(99.96, "K"))
    }

    @Test fun localizedSeparatorMatchesJavaFormatter() {
        val de = Locale.GERMANY
        assertEquals("1,5s", formatFixed1(1.5, de, "s"))
        assertEquals("12,34%", formatFixed2(12.34, de, "%"))
    }

    @Test fun groupedUsAndHexLowerMatchJavaFormatting() {
        assertEquals("0", formatGroupedUs(0))
        assertEquals("999", formatGroupedUs(999))
        assertEquals("1,000", formatGroupedUs(1_000))
        assertEquals("1,234,567", formatGroupedUs(1_234_567))
        assertEquals("-12,345", formatGroupedUs(-12_345))
        assertEquals("-9,223,372,036,854,775,808", formatGroupedUs(Long.MIN_VALUE))
        assertEquals("000f7f80ff", formatHexLower(byteArrayOf(0x00, 0x0f, 0x7f, 0x80.toByte(), 0xff.toByte())))
        assertEquals((192 shl 8) or 168, parseIpv4FirstTwoOctets("192.168.1.2"))
        assertEquals(-1, parseIpv4FirstTwoOctets("0127.0.0.1", maxDigitsPerOctet = 3))
        assertEquals(127 shl 8, parseIpv4FirstTwoOctets("0127.0.0.1", maxDigitsPerOctet = Int.MAX_VALUE))
        assertEquals(-1, parseIpv4FirstTwoOctets("10.999.0.1"))
        assertEquals("a b c", collapseAsciiWhitespace("a\n\t  b\r\nc"))
        assertEquals("plain", collapseAsciiWhitespace("plain"))
    }

    @Test fun localizedSeparatorUpdatesAcrossLocaleSwitchesAndFallbacks() {
        assertEquals("1,5s", formatFixed1(1.5, Locale.GERMANY, "s"))
        assertEquals("1,50s", formatFixed2(1.5, Locale.FRANCE, "s"))
        assertEquals("1.5s", formatFixed1(1.5, Locale.SIMPLIFIED_CHINESE, "s"))
        assertEquals("1,5s", formatFixed1(1.5, Locale.GERMANY, "s"))
        assertEquals("1.5s", formatFixed1(1.5, Locale.US, "s"))
        assertEquals("-1.5", formatFixed1(-1.5, Locale.US))
        assertEquals(String.format(Locale.US, "%.2f", Double.NaN), formatFixed2(Double.NaN, Locale.US))
    }
}
