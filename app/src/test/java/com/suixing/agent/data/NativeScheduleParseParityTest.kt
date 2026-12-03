package com.suixing.agent.data

import com.suixing.agent.core.NativeCore
import io.mockk.every
import io.mockk.mockkObject
import io.mockk.unmockkObject
import java.time.Instant
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assume.assumeTrue
import org.junit.Test

class NativeScheduleParseParityTest {

    private val zone = ZoneId.of("Asia/Shanghai")

    private fun timeSamples() = listOf(
        "",
        "   ",
        "00:00",
        "07:30",
        " 23:59:59 ",
        "24:00",
        "07:60",
        "7:30",
        "07-30",
        "07:30:60",
        "\u300007:30\u3000",
        "晚上七点",
    )

    private fun momentSamples() = listOf(
        "",
        "   ",
        "2026-10-09 07:30",
        " 2026-10-09 07:30:05 ",
        "2024-02-29 12:00",
        "2000-02-29 23:59:59",
        "2025-02-29 12:00",
        "1900-02-29 12:00",
        "2026-02-30 12:00",
        "2026-04-31 12:00",
        "2026-10-09T07:30",
        "\u30002026-10-09 07:30\u3000",
        "明天早上",
    )

    @Test
    fun `kotlin fallback and native bridge guard schedule time and moment parsing`() {
        val realAvailable = NativeCore.available
        mockkObject(NativeCore)
        try {
            every { NativeCore.available } returns false
            assertEquals(NativeDomainRules.TIME_FALLBACK, NativeDomainRules.parseScheduleHms("07:30"))
            assertEquals(NativeDomainRules.MOMENT_FALLBACK, NativeDomainRules.parseLocalMoment("2026-10-09 07:30"))

            if (!realAvailable) {
                every { NativeCore.available } returns true
                assertEquals(NativeDomainRules.TIME_FALLBACK, NativeDomainRules.parseScheduleHms("07:30"))
                assertEquals(NativeDomainRules.MOMENT_FALLBACK, NativeDomainRules.parseLocalMoment("2026-10-09 07:30"))
            }

            assertEquals(LocalTime.of(23, 59, 59), parseTime(" 23:59:59 "))
            assertNull(parseTime("24:00"))
            assertEquals(
                LocalTime.of(7, 5),
                parseTime("7:5", listOf(DateTimeFormatter.ofPattern("H:m"))),
            )
            assertEquals(
                LocalDateTime.of(2024, 2, 29, 12, 0).atZone(zone).toInstant().toEpochMilli(),
                parseLocalMoment("2024-02-29 12:00", zone),
            )
            assertNull(parseLocalMoment("1900-02-29 12:00", zone))
            assertEquals(Instant.ofEpochMilli(1000L).toEpochMilli(), 1000L)
        } finally {
            unmockkObject(NativeCore)
        }
    }

    @Test
    fun `native and kotlin schedule parsers agree across strict leap year and fallback inputs`() {
        assumeTrue("Native library is unavailable", NativeCore.available)
        val times = timeSamples()
        val moments = momentSamples()
        val nativeTimes = times.map { parseTime(it) }
        val nativeMoments = moments.map { parseLocalMoment(it, zone) }

        mockkObject(NativeCore)
        try {
            every { NativeCore.available } returns false
            times.forEachIndexed { idx, raw ->
                assertEquals("parseTime($raw)", parseTime(raw), nativeTimes[idx])
            }
            moments.forEachIndexed { idx, raw ->
                assertEquals("parseLocalMoment($raw)", parseLocalMoment(raw, zone), nativeMoments[idx])
            }
        } finally {
            unmockkObject(NativeCore)
        }
    }
}
