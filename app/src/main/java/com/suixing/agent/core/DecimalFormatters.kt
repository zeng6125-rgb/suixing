package com.suixing.agent.core

import java.text.DecimalFormatSymbols
import java.util.Locale

private const val MAX_FAST_FIXED_VALUE = 1e13

private data class LocaleDecimalSeparator(val locale: Locale, val separator: Char)

@Volatile
private var cachedLocaleSeparator: LocaleDecimalSeparator? = null

private fun decimalSeparator(locale: Locale): Char {
    if (locale === Locale.US || locale === Locale.ROOT || locale.language == "en") return '.'
    cachedLocaleSeparator?.let { if (it.locale == locale) return it.separator }
    val separator = DecimalFormatSymbols.getInstance(locale).decimalSeparator
    cachedLocaleSeparator = LocaleDecimalSeparator(locale, separator)
    return separator
}

/**
 * Append `value` formatted to 1 decimal place without allocating a [java.util.Formatter].
 * Falls back to [String.format] for non-finite, negative, or oversized numbers.
 */
internal fun StringBuilder.appendFixed1(value: Double, locale: Locale = Locale.US): StringBuilder {
    if (!value.isFinite() || value < 0.0 || value > MAX_FAST_FIXED_VALUE) {
        return append("%.1f".format(locale, value))
    }
    val scaled = Math.round(value * 10.0)
    val whole = scaled / 10L
    val frac = (scaled % 10L).toInt()
    append(whole)
    append(decimalSeparator(locale))
    append(('0'.code + frac).toChar())
    return this
}

/**
 * Append `value` formatted to 2 decimal places without allocating a [java.util.Formatter].
 */
internal fun StringBuilder.appendFixed2(value: Double, locale: Locale = Locale.US): StringBuilder {
    if (!value.isFinite() || value < 0.0 || value > MAX_FAST_FIXED_VALUE) {
        return append("%.2f".format(locale, value))
    }
    val scaled = Math.round(value * 100.0)
    val whole = scaled / 100L
    val frac = (scaled % 100L).toInt()
    append(whole)
    append(decimalSeparator(locale))
    append(('0'.code + frac / 10).toChar())
    append(('0'.code + frac % 10).toChar())
    return this
}

internal fun formatFixed1(value: Double, locale: Locale = Locale.US, suffix: String = ""): String {
    if (!value.isFinite() || value < 0.0 || value > MAX_FAST_FIXED_VALUE) {
        return "%.1f".format(locale, value) + suffix
    }
    return buildString(14 + suffix.length) {
        appendFixed1(value, locale)
        append(suffix)
    }
}

internal fun formatFixed2(value: Double, locale: Locale = Locale.US, suffix: String = ""): String {
    if (!value.isFinite() || value < 0.0 || value > MAX_FAST_FIXED_VALUE) {
        return "%.2f".format(locale, value) + suffix
    }
    return buildString(14 + suffix.length) {
        appendFixed2(value, locale)
        append(suffix)
    }
}

/** Format `value` to at most 1 ASCII decimal (omitting `.0`) plus `suffix`. */
internal fun formatCompactTenthsUs(value: Double, suffix: String): String {
    if (!value.isFinite() || value < 0.0 || value > MAX_FAST_FIXED_VALUE) {
        val s = String.format(Locale.US, "%.1f", value)
        return (if (s.endsWith(".0")) s.dropLast(2) else s) + suffix
    }
    val scaled = Math.round(value * 10.0)
    val whole = scaled / 10L
    val frac = (scaled % 10L).toInt()
    return buildString(12) {
        append(whole)
        if (frac != 0) {
            append('.')
            append(('0'.code + frac).toChar())
        }
        append(suffix)
    }
}

private val HEX_LOWER_DIGITS = "0123456789abcdef".toCharArray()

/** Format [value] with US thousands commas without allocating a [java.util.Formatter]. */
internal fun formatGroupedUs(value: Long): String {
    if (value in 0L..999L) return value.toString()
    if (value == Long.MIN_VALUE) return "-9,223,372,036,854,775,808"
    val negative = value < 0L
    var rem = if (negative) -value else value
    val buf = CharArray(27)
    var pos = buf.size
    var group = 0
    while (rem > 0L) {
        if (group == 3) {
            buf[--pos] = ','
            group = 0
        }
        buf[--pos] = ('0'.code + (rem % 10L).toInt()).toChar()
        rem /= 10L
        group++
    }
    if (negative) buf[--pos] = '-'
    return String(buf, pos, buf.size - pos)
}

/** Encode [bytes] as lowercase hex without allocating per-byte formatters. */
internal fun formatHexLower(bytes: ByteArray): String {
    val chars = CharArray(bytes.size * 2)
    for (i in bytes.indices) {
        val v = bytes[i].toInt() and 0xff
        chars[i * 2] = HEX_LOWER_DIGITS[v ushr 4]
        chars[i * 2 + 1] = HEX_LOWER_DIGITS[v and 0xf]
    }
    return String(chars)
}

/**
 * Parse a dotted-quad IPv4 literal (`0..255` per octet) without Regex or string splitting.
 * Returns `(a shl 8) or b`, or `-1` when invalid.
 */
internal fun parseIpv4FirstTwoOctets(host: String, maxDigitsPerOctet: Int = 3): Int {
    var octet = 0
    var digits = 0
    var part = 0
    var a = 0
    var b = 0
    for (i in 0 until host.length) {
        val ch = host[i]
        if (ch in '0'..'9') {
            if (digits >= maxDigitsPerOctet) return -1
            octet = octet * 10 + (ch.code - '0'.code)
            if (octet > 255) return -1
            digits++
        } else if (ch == '.') {
            if (digits == 0 || part == 3) return -1
            if (part == 0) a = octet else if (part == 1) b = octet
            octet = 0
            digits = 0
            part++
        } else {
            return -1
        }
    }
    if (digits == 0 || part != 3) return -1
    return (a shl 8) or b
}

private fun isAsciiRegexWhitespace(c: Char): Boolean =
    c == ' ' || c == '\t' || c == '\n' || c == '\r' || c == '\u000b' || c == '\u000c'

/** Collapse runs of Java-regex `\s` ASCII whitespace into single `' '` across `[start, end)`. */
internal fun collapseAsciiWhitespace(text: CharSequence, start: Int = 0, end: Int = text.length): String {
    var i = start
    var copyFrom = start
    var sb: StringBuilder? = null
    while (i < end) {
        if (isAsciiRegexWhitespace(text[i])) {
            val runStart = i
            i++
            while (i < end && isAsciiRegexWhitespace(text[i])) i++
            if (i - runStart > 1 || text[runStart] != ' ') {
                val out = sb ?: StringBuilder(end - start).also { sb = it }
                out.append(text, copyFrom, runStart).append(' ')
                copyFrom = i
            }
        } else {
            i++
        }
    }
    val built = sb ?: return if (start == 0 && end == text.length && text is String) text else text.subSequence(start, end).toString()
    built.append(text, copyFrom, end)
    return built.toString()
}
