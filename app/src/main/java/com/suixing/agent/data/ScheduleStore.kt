package com.suixing.agent.data

import com.suixing.agent.core.decodeCoreValue
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.time.Instant
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter

const val SCHEDULE_AT = "at"
const val SCHEDULE_EVERY = "every_seconds"
const val SCHEDULE_DAILY = "daily"

/**
 * One reminder.
 *
 * [nextAt] is stored rather than recomputed on every launch because it is the answer to
 * 「下一次什么时候响」, and it has to survive the app being killed: the alarm itself lives in
 * the system's AlarmManager, and this is the record of what was asked of it.
 */
@androidx.compose.runtime.Immutable
@Serializable
data class Schedule(
    val id: String,
    val title: String,
    val prompt: String,
    val kind: String,
    /** kind=at: the wall-clock moment it should fire, in epoch millis. */
    val atMillis: Long = 0L,
    /** kind=every_seconds: the interval. */
    val everySeconds: Long = 0L,
    /** kind=daily: local "HH:mm" or "HH:mm:ss". */
    val timeOfDay: String = "",
    val nextAt: Long = 0L,
    val enabled: Boolean = true,
    /**
     * When a one-shot was found to have missed its moment (0 = never missed).
     *
     * A phone that was off at the trigger time cannot fire it late without startling the user,
     * so [nextTriggerAfter] correctly refuses — but the board must not keep saying 「已启用」for
     * a reminder that will never ring again. See [ScheduleStore.expireMissed].
     */
    val missedAt: Long = 0L,
)

/**
 * When this schedule should fire next, given [now]; null when it never will again.
 *
 * Pure on purpose: the arithmetic is the part that is easy to get wrong and impossible to
 * watch on a phone, so it is a function of the clock and nothing else.
 *
 * `every_seconds` counts from [now] — the moment the alarm actually fired — rather than
 * from a fixed grid. An alarm that arrives late (which `setAndAllowWhileIdle` explicitly
 * allows) therefore resets the cadence instead of immediately firing again to catch up.
 */
fun Schedule.nextTriggerAfter(now: Long, zone: ZoneId = ZoneId.systemDefault()): Long? = when (kind) {
    SCHEDULE_AT -> atMillis.takeIf { it > now }

    SCHEDULE_EVERY -> if (everySeconds > 0L) now + everySeconds * 1000L else null

    SCHEDULE_DAILY -> runCatching {
        val time = parseTime(timeOfDay) ?: return@runCatching null
        val moment = LocalDateTime.ofInstant(Instant.ofEpochMilli(now), zone)
        val today = moment.toLocalDate().atTime(time)
        val next = if (today.isAfter(moment)) today else today.plusDays(1)
        next.atZone(zone).toInstant().toEpochMilli()
    }.getOrNull()

    else -> null
}

private fun parseDigits2(s: String, start: Int): Int {
    val d0 = s[start] - '0'
    val d1 = s[start + 1] - '0'
    return if (d0 in 0..9 && d1 in 0..9) d0 * 10 + d1 else -1
}

private fun parseDigits4(s: String, start: Int): Int {
    val hi = parseDigits2(s, start)
    val lo = parseDigits2(s, start + 2)
    return if (hi >= 0 && lo >= 0) hi * 100 + lo else -1
}

private fun parseHmsStrict(trimmed: String): LocalTime? {
    val len = trimmed.length
    if ((len != 5 && len != 8) || trimmed[2] != ':') return null
    val hour = parseDigits2(trimmed, 0)
    val minute = parseDigits2(trimmed, 3)
    val second = if (len == 8) {
        if (trimmed[5] != ':') return null
        parseDigits2(trimmed, 6)
    } else 0
    if (hour !in 0..23 || minute !in 0..59 || second !in 0..59) return null
    return LocalTime.of(hour, minute, second)
}

/** Parses a local time the user wrote, in `"HH:mm"` or `"HH:mm:ss"`, or against [formats]. */
internal fun parseTime(text: String, formats: List<DateTimeFormatter>? = null): LocalTime? {
    if (formats == null) {
        val packed = NativeDomainRules.parseScheduleHms(text)
        if (packed != NativeDomainRules.TIME_FALLBACK) {
            if (packed < 0) return null
            val hour = (packed ushr 16) and 0xFF
            val minute = (packed ushr 8) and 0xFF
            val second = packed and 0xFF
            return LocalTime.of(hour, minute, second)
        }
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return null
        return parseHmsStrict(trimmed)
    }
    val trimmed = text.trim()
    if (trimmed.isEmpty()) return null
    for (format in formats) {
        val parsed = runCatching { LocalTime.parse(trimmed, format) }.getOrNull()
        if (parsed != null) return parsed
    }
    return null
}

/** Parses "yyyy-MM-dd HH:mm[:ss]" as a local moment without exception-driven formatter misses. */
internal fun parseLocalMoment(text: String, zone: ZoneId): Long? {
    val packed = NativeDomainRules.parseLocalMoment(text)
    if (packed != NativeDomainRules.MOMENT_FALLBACK) {
        if (packed < 0L) return null
        val year = (packed ushr 26).toInt()
        val month = ((packed ushr 22) and 0xF).toInt()
        val day = ((packed ushr 17) and 0x1F).toInt()
        val hour = ((packed ushr 12) and 0x1F).toInt()
        val minute = ((packed ushr 6) and 0x3F).toInt()
        val second = (packed and 0x3F).toInt()
        return LocalDateTime.of(year, month, day, hour, minute, second)
            .atZone(zone).toInstant().toEpochMilli()
    }
    val trimmed = text.trim()
    val len = trimmed.length
    if ((len != 16 && len != 19) || trimmed[4] != '-' || trimmed[7] != '-' ||
        trimmed[10] != ' ' || trimmed[13] != ':'
    ) return null
    val year = parseDigits4(trimmed, 0)
    val month = parseDigits2(trimmed, 5)
    val day = parseDigits2(trimmed, 8)
    val hour = parseDigits2(trimmed, 11)
    val minute = parseDigits2(trimmed, 14)
    val second = if (len == 19) {
        if (trimmed[16] != ':') return null
        parseDigits2(trimmed, 17)
    } else 0
    if (year < 0 || month !in 1..12 || day !in 1..31 ||
        hour !in 0..23 || minute !in 0..59 || second !in 0..59
    ) return null
    val maxDay = when (month) {
        2 -> if ((year % 4 == 0 && year % 100 != 0) || year % 400 == 0) 29 else 28
        4, 6, 9, 11 -> 30
        else -> 31
    }
    if (day > maxDay) return null
    return LocalDateTime.of(year, month, day, hour, minute, second)
        .atZone(zone).toInstant().toEpochMilli()
}

/** `filesDir/schedules.json`: every reminder the user has set up. */
class ScheduleStore(private val file: File) {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true; prettyPrint = true }

    /**
     * The scheduler service and any conversation can touch the board at the same moment, and
     * every write is the whole list: without the lock the later read-modify-write silently
     * drops the other one's reminder. A plain monitor rather than a coroutine mutex keeps
     * `read`/`write` non-suspending for their existing callers.
     */
    private val lock = Any()
    @Volatile private var snapshot: List<Schedule>? = null

    /** Notification construction must never cold-read JSON on the main thread. */
    fun peek(id: String): Schedule? = snapshot?.firstOrNull { it.id == id }

    fun read(): List<Schedule> = synchronized(lock) {
        snapshot?.let { return@synchronized it }
        val loaded = when (val native = NativeAppStores.readSchedules(file)) {
            is NativeAppStores.ReadResult.Loaded -> native.value
            NativeAppStores.ReadResult.Missing -> emptyList()
            NativeAppStores.ReadResult.Fallback -> if (!file.exists()) {
                emptyList()
            } else {
                runCatching { json.decodeCoreValue<List<Schedule>>(file.readText()) }.getOrElse {
                    // A corrupt board must not read back as "no reminders at all": keep the bad file
                    // next to the original name, or the next write would bury it for good.
                    file.renameTo(File(file.parentFile, "schedules.corrupt.json"))
                    emptyList()
                }
            }
        }
        loaded.also { snapshot = it }
    }

    fun write(items: List<Schedule>): List<Schedule> = synchronized(lock) {
        file.parentFile?.mkdirs()
        // Temp file then rename, as in ChatRepository: a kill mid-write would otherwise leave
        // a truncated board, and a truncated board reads back as "no reminders at all".
        // 公共原子写（issue #69 P1-B）：写 .tmp → fsync → 原子替换；失败就抛，
        // 不再"rename 失败就原地覆盖"（那会在写失败时毁掉旧文件）。
        val encoded = NativeAppStores.encodeSchedules(items)
        if (encoded != null) {
            com.suixing.agent.core.AtomicFiles.writeBytes(file, encoded)
        } else {
            com.suixing.agent.core.AtomicFiles.writeText(file, json.encodeToString(items))
        }
        items.toList().also { snapshot = it }
    }

    fun find(id: String): Schedule? = read().firstOrNull { it.id == id }

    /**
     * Reads and rewrites under one lock. A reminder toggle or delete edits the memo the
     * screen loaded earlier; applying it to the latest board keeps a reminder the agent
     * added meanwhile from being erased.
     */
    fun mutate(block: (List<Schedule>) -> List<Schedule>): List<Schedule> = synchronized(lock) {
        write(block(read()))
    }

    /**
     * Switches off one-shots whose moment passed while nobody was looking, stamping [Schedule.missedAt].
     *
     * They are the one case where `enabled = true` is a lie: the alarm never fired (the phone was
     * off, or the app was force-stopped) and [nextTriggerAfter] will not fire it now, so without
     * this the list would show a reminder that is permanently "已启用" and never rings. Firing it
     * late is deliberately not an option — a reminder that pops up hours after its moment is worse
     * than one that admits it was missed. Repeating kinds are untouched: they always have a next
     * moment, so they simply roll forward.
     */
    fun expireMissed(now: Long): List<Schedule> = synchronized(lock) {
        val board = read()
        var changed = false
        val next = board.map { schedule ->
            if (schedule.enabled && schedule.kind == SCHEDULE_AT && schedule.atMillis <= now) {
                changed = true
                schedule.copy(enabled = false, missedAt = now)
            } else {
                schedule
            }
        }
        if (changed) write(next) else board
    }

    /** Adds or replaces [schedule] by id, and returns the whole board. */
    fun upsert(schedule: Schedule): List<Schedule> = synchronized(lock) {
        write(read().filterNot { it.id == schedule.id } + schedule)
    }

    fun delete(id: String): List<Schedule> = synchronized(lock) {
        write(read().filterNot { it.id == id })
    }

    /**
     * The soonest moment anything on the board is due, or 0 when nothing is.
     *
     * The scheduler needs exactly one alarm at a time — the nearest one — because a single
     * alarm that re-arms itself cannot drift out of step with the file the way several
     * alarms, each with its own idea of the list, can.
     *
     * 只有测试在用（ScheduleStoreTest）：调度服务自己走 `nextTriggerAfter` + `minByOrNull`
     * （SchedulerService.kt:211-215），因为它还要拿到 schedule 本体，好把 id 放进 PendingIntent。
     * 保留这个只返回时刻的入口，给将来只关心"下一次什么时候响"的调用方。
     */
    fun nextDueAt(now: Long, zone: ZoneId = ZoneId.systemDefault()): Long =
        read().filter { it.enabled }
            .mapNotNull { it.nextTriggerAfter(now, zone) }
            .minOrNull()
            ?: 0L
}
