package com.suixing.agent.data

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import com.suixing.agent.core.NativeCore
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class NativeAppStoresParityTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private fun writeUtf16(out: ByteBuffer, value: String) {
        out.putInt(value.length)
        for (ch in value) out.putChar(ch)
    }

    private fun toBuffer(raw: ByteBuffer, direct: Boolean): ByteBuffer {
        val len = raw.remaining()
        val out = if (direct) ByteBuffer.allocateDirect(len) else ByteBuffer.allocate(len)
        out.order(ByteOrder.LITTLE_ENDIAN)
        out.put(raw)
        out.flip()
        return out
    }

    private fun writeViewportRecord(out: ByteBuffer, vp: ViewportBookmark) {
        var flags = 0
        if (vp.rowKey != null) flags = flags or NativeAppStores.VP_BIT_ROW_KEY
        if (vp.messageId != null) flags = flags or NativeAppStores.VP_BIT_MESSAGE_ID
        if (vp.runId != null) flags = flags or NativeAppStores.VP_BIT_RUN_ID
        if (vp.nearbyMessageIds.isNotEmpty()) flags = flags or NativeAppStores.VP_BIT_NEARBY
        if (vp.offset != 0) flags = flags or NativeAppStores.VP_BIT_OFFSET
        if (!vp.followLatest) flags = flags or NativeAppStores.VP_BIT_FOLLOW_LATEST_FALSE
        if (vp.shownTurns != 12) flags = flags or NativeAppStores.VP_BIT_SHOWN_TURNS
        if (vp.totalTurns != 0) flags = flags or NativeAppStores.VP_BIT_TOTAL_TURNS
        if (vp.width != 0) flags = flags or NativeAppStores.VP_BIT_WIDTH
        if (vp.fontScale.toRawBits() != 1f.toRawBits()) flags = flags or NativeAppStores.VP_BIT_FONT_SCALE
        if (vp.topAnchored) flags = flags or NativeAppStores.VP_BIT_TOP_ANCHORED_TRUE

        out.putInt(flags)
        writeUtf16(out, vp.conversationId)
        vp.rowKey?.let { writeUtf16(out, it) }
        vp.messageId?.let { writeUtf16(out, it) }
        vp.runId?.let { writeUtf16(out, it) }
        if (vp.nearbyMessageIds.isNotEmpty()) {
            out.putInt(vp.nearbyMessageIds.size)
            for (id in vp.nearbyMessageIds) writeUtf16(out, id)
        }
        if (vp.offset != 0) out.putInt(vp.offset)
        if (vp.shownTurns != 12) out.putInt(vp.shownTurns)
        if (vp.totalTurns != 0) out.putInt(vp.totalTurns)
        if (vp.width != 0) out.putInt(vp.width)
        if (vp.fontScale.toRawBits() != 1f.toRawBits()) out.putInt(vp.fontScale.toRawBits())
    }

    private fun encodeViewportWire(vp: ViewportBookmark, direct: Boolean): ByteBuffer {
        val scratch = ByteBuffer.allocate(8192).order(ByteOrder.LITTLE_ENDIAN)
        scratch.putInt(NativeAppStores.MAGIC_VIEWPORT)
        writeViewportRecord(scratch, vp)
        scratch.flip()
        return toBuffer(scratch, direct)
    }

    private fun encodeViewportBatchWire(items: List<ViewportBookmark?>, direct: Boolean): ByteBuffer {
        val scratch = ByteBuffer.allocate(16_384).order(ByteOrder.LITTLE_ENDIAN)
        scratch.putInt(NativeAppStores.MAGIC_VIEWPORT_BATCH)
        scratch.putInt(items.size)
        for (item in items) {
            if (item == null) {
                scratch.put(NativeAppStores.BATCH_ENTRY_FALLBACK.toByte())
            } else {
                scratch.put(NativeAppStores.BATCH_ENTRY_OK.toByte())
                writeViewportRecord(scratch, item)
            }
        }
        scratch.flip()
        return toBuffer(scratch, direct)
    }

    private fun encodeTodosWire(items: List<TodoItem>, direct: Boolean): ByteBuffer {
        val scratch = ByteBuffer.allocate(16_384).order(ByteOrder.LITTLE_ENDIAN)
        scratch.putInt(NativeAppStores.MAGIC_TODOS)
        scratch.putInt(items.size)
        for (item in items) {
            val code = when (item.status) {
                TODO_PENDING -> NativeAppStores.TODO_STATUS_PENDING
                TODO_IN_PROGRESS -> NativeAppStores.TODO_STATUS_IN_PROGRESS
                TODO_COMPLETED -> NativeAppStores.TODO_STATUS_COMPLETED
                else -> NativeAppStores.TODO_STATUS_CUSTOM
            }
            scratch.put(code.toByte())
            writeUtf16(scratch, item.id)
            writeUtf16(scratch, item.subject)
            if (code == NativeAppStores.TODO_STATUS_CUSTOM) writeUtf16(scratch, item.status)
        }
        scratch.flip()
        return toBuffer(scratch, direct)
    }

    private fun encodeGoalWire(goal: Goal, direct: Boolean): ByteBuffer {
        val scratch = ByteBuffer.allocate(8192).order(ByteOrder.LITTLE_ENDIAN)
        scratch.putInt(NativeAppStores.MAGIC_GOAL)
        val statusCode = when (goal.status) {
            GoalStatus.ACTIVE -> 0
            GoalStatus.PAUSED -> 1
            GoalStatus.BLOCKED -> 2
            GoalStatus.COMPLETED -> 3
        }
        var flags = statusCode shl NativeAppStores.GOAL_STATUS_SHIFT
        if (goal.text.isNotEmpty()) flags = flags or NativeAppStores.GOAL_BIT_TEXT
        if (goal.updatedAt != 0L) flags = flags or NativeAppStores.GOAL_BIT_UPDATED_AT
        if (goal.id.isNotEmpty()) flags = flags or NativeAppStores.GOAL_BIT_ID
        if (goal.chatId.isNotEmpty()) flags = flags or NativeAppStores.GOAL_BIT_CHAT_ID
        if (goal.progress.isNotEmpty()) flags = flags or NativeAppStores.GOAL_BIT_PROGRESS
        if (goal.detail.isNotEmpty()) flags = flags or NativeAppStores.GOAL_BIT_DETAIL
        if (goal.revision != 0) flags = flags or NativeAppStores.GOAL_BIT_REVISION
        if (goal.wakeAt != 0L) flags = flags or NativeAppStores.GOAL_BIT_WAKE_AT
        scratch.putInt(flags)
        if (goal.text.isNotEmpty()) writeUtf16(scratch, goal.text)
        if (goal.updatedAt != 0L) scratch.putLong(goal.updatedAt)
        if (goal.id.isNotEmpty()) writeUtf16(scratch, goal.id)
        if (goal.chatId.isNotEmpty()) writeUtf16(scratch, goal.chatId)
        if (goal.progress.isNotEmpty()) writeUtf16(scratch, goal.progress)
        if (goal.detail.isNotEmpty()) writeUtf16(scratch, goal.detail)
        if (goal.revision != 0) scratch.putInt(goal.revision)
        if (goal.wakeAt != 0L) scratch.putLong(goal.wakeAt)
        scratch.flip()
        return toBuffer(scratch, direct)
    }

    private fun encodeSchedulesWire(items: List<Schedule>, direct: Boolean): ByteBuffer {
        val scratch = ByteBuffer.allocate(16_384).order(ByteOrder.LITTLE_ENDIAN)
        scratch.putInt(NativeAppStores.MAGIC_SCHEDULES)
        scratch.putInt(items.size)
        for (s in items) {
            val kindCode = when (s.kind) {
                SCHEDULE_AT -> NativeAppStores.SCH_KIND_AT
                SCHEDULE_EVERY -> NativeAppStores.SCH_KIND_EVERY
                SCHEDULE_DAILY -> NativeAppStores.SCH_KIND_DAILY
                else -> NativeAppStores.SCH_KIND_CUSTOM
            }
            var flags = kindCode shl NativeAppStores.SCH_KIND_SHIFT
            if (s.atMillis != 0L) flags = flags or NativeAppStores.SCH_BIT_AT_MILLIS
            if (s.everySeconds != 0L) flags = flags or NativeAppStores.SCH_BIT_EVERY_SECONDS
            if (s.timeOfDay.isNotEmpty()) flags = flags or NativeAppStores.SCH_BIT_TIME_OF_DAY
            if (s.nextAt != 0L) flags = flags or NativeAppStores.SCH_BIT_NEXT_AT
            if (!s.enabled) flags = flags or NativeAppStores.SCH_BIT_DISABLED
            if (s.missedAt != 0L) flags = flags or NativeAppStores.SCH_BIT_MISSED_AT
            scratch.putInt(flags)
            writeUtf16(scratch, s.id)
            writeUtf16(scratch, s.title)
            writeUtf16(scratch, s.prompt)
            if (kindCode == NativeAppStores.SCH_KIND_CUSTOM) writeUtf16(scratch, s.kind)
            if (s.atMillis != 0L) scratch.putLong(s.atMillis)
            if (s.everySeconds != 0L) scratch.putLong(s.everySeconds)
            if (s.timeOfDay.isNotEmpty()) writeUtf16(scratch, s.timeOfDay)
            if (s.nextAt != 0L) scratch.putLong(s.nextAt)
            if (s.missedAt != 0L) scratch.putLong(s.missedAt)
        }
        scratch.flip()
        return toBuffer(scratch, direct)
    }

    @Test
    fun `DirectByteBuffer and heap wire decode preserve all 4 schemas and defaults`() {
        val longText = "中文长文本-" + "a".repeat(96)
        val vpFull = ViewportBookmark(
            conversationId = "chat-中文🚀",
            rowKey = longText,
            messageId = "msg-1",
            runId = "run-2",
            nearbyMessageIds = listOf("m0", "m1-你好"),
            offset = -48,
            followLatest = false,
            shownTurns = 24,
            totalTurns = 100,
            width = 1080,
            fontScale = 1.25f,
            topAnchored = true,
        )
        val vpMin = ViewportBookmark(conversationId = "c-min")
        val vpNegZero = ViewportBookmark(conversationId = "c-neg0", fontScale = -0.0f)

        val todos = listOf(
            TodoItem("t1", longText, TODO_COMPLETED),
            TodoItem("t2", "写工具🚀", TODO_IN_PROGRESS),
            TodoItem("t3", "待办", TODO_PENDING),
            TodoItem("t4", "自定义状态", "blocked_waiting"),
        )

        val goalFull = Goal(
            text = longText,
            updatedAt = 1_772_400_000_000L,
            id = "goal-uuid-1",
            chatId = "chat-owner",
            status = GoalStatus.BLOCKED,
            progress = "阶段 1/2\t完成",
            detail = "上次执行已中断",
            revision = 7,
            wakeAt = 1_772_400_060_000L,
        )

        val schedules = listOf(
            Schedule("s1", "开会", longText, SCHEDULE_AT, atMillis = 1_772_500_000_000L, nextAt = 1_772_500_000_000L),
            Schedule("s2", "喝水", "喝一口水🚀", SCHEDULE_EVERY, everySeconds = 600L, nextAt = 1_772_500_600_000L, enabled = false, missedAt = 1_772_499_000_000L),
            Schedule("s3", "日报", "总结今日进度", SCHEDULE_DAILY, timeOfDay = "21:30:00", nextAt = 1_772_510_000_000L),
            Schedule("s4", "扩展", "future", "weekly", timeOfDay = "09:00"),
        )

        for (direct in listOf(true, false)) {
            // 1. Viewport single + batch
            for (vp in listOf(vpFull, vpMin, vpNegZero)) {
                val sink = NativeAppStoresBufferSink(NativeAppStores::decodeViewportBuffer)
                val buf = encodeViewportWire(vp, direct).order(ByteOrder.BIG_ENDIAN)
                sink.accept(buf)
                val decoded = checkNotNull(sink.result)
                assertEquals(vp, decoded)
                assertEquals(vp.fontScale.toRawBits(), decoded.fontScale.toRawBits())
            }
            val batchExpected = listOf(vpFull, null, vpMin, null)
            val batchSink = NativeAppStoresBufferSink { NativeAppStores.decodeViewportBatchBuffer(it, batchExpected.size) }
            batchSink.accept(encodeViewportBatchWire(batchExpected, direct).order(ByteOrder.BIG_ENDIAN))
            assertArrayEquals(batchExpected.toTypedArray(), batchSink.result)

            // 2. Todos (non-empty and empty)
            for (list in listOf(todos, emptyList())) {
                val sink = NativeAppStoresBufferSink(NativeAppStores::decodeTodosBuffer)
                sink.accept(encodeTodosWire(list, direct).order(ByteOrder.BIG_ENDIAN))
                assertEquals(list, sink.result)
            }

            // 3. Goal (full, default, and all statuses)
            for (status in GoalStatus.entries) {
                val g = goalFull.copy(status = status)
                val sink = NativeAppStoresBufferSink(NativeAppStores::decodeGoalBuffer)
                sink.accept(encodeGoalWire(g, direct).order(ByteOrder.BIG_ENDIAN))
                assertEquals(g, sink.result)
            }
            val defaultGoalSink = NativeAppStoresBufferSink(NativeAppStores::decodeGoalBuffer)
            defaultGoalSink.accept(encodeGoalWire(Goal(), direct))
            assertEquals(Goal(), defaultGoalSink.result)

            // 4. Schedules (non-empty and empty)
            for (list in listOf(schedules, emptyList())) {
                val sink = NativeAppStoresBufferSink(NativeAppStores::decodeSchedulesBuffer)
                sink.accept(encodeSchedulesWire(list, direct).order(ByteOrder.BIG_ENDIAN))
                assertEquals(list, sink.result)
            }
        }
    }

    @Test
    fun `wire decoders reject bad magic trailing bytes unknown flags and invalid codes`() {
        val validGoal = encodeGoalWire(Goal(text = "ok"), direct = false)
        val rawGoal = ByteArray(validGoal.remaining()).also { validGoal.get(it) }
        assertThrows(IOException::class.java) {
            NativeAppStores.decodeGoalBuffer(ByteBuffer.wrap(rawGoal + byteArrayOf(0)).order(ByteOrder.LITTLE_ENDIAN))
        }
        val badMagic = rawGoal.copyOf().apply { this[0] = 0 }
        assertThrows(IOException::class.java) {
            NativeAppStores.decodeGoalBuffer(ByteBuffer.wrap(badMagic).order(ByteOrder.LITTLE_ENDIAN))
        }

        // Unknown todo status code (4)
        val badTodo = ByteBuffer.allocate(24).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(NativeAppStores.MAGIC_TODOS)
            .putInt(1)
            .put(4.toByte())
            .putInt(0)
            .putInt(0)
            .apply { flip() }
        assertThrows(IOException::class.java) {
            NativeAppStores.decodeTodosBuffer(badTodo)
        }

        // Mismatched batch count
        val batchBuf = encodeViewportBatchWire(listOf(ViewportBookmark("c1")), direct = false)
        assertThrows(IOException::class.java) {
            NativeAppStores.decodeViewportBatchBuffer(batchBuf, expectedCount = 2)
        }
    }

    @Test
    fun `flat array packers emit exact layouts and reject non-finite fontScale`() {
        val vp = ViewportBookmark(
            conversationId = "c1",
            rowKey = "rk",
            messageId = null,
            runId = "r1",
            nearbyMessageIds = listOf("m1", "m2"),
            offset = -10,
            followLatest = false,
            shownTurns = 20,
            totalTurns = 50,
            width = 400,
            fontScale = 1.25f,
            topAnchored = true,
        )
        val vpPack = checkNotNull(NativeAppStores.packViewportEncode(vp))
        assertArrayEquals(
            intArrayOf(
                NativeAppStores.ENC_VP_TOP_ANCHORED or NativeAppStores.ENC_VP_HAS_FONT_SCALE,
                -10, 20, 50, 400, 2,
            ),
            vpPack.ints,
        )
        assertArrayEquals(
            arrayOf<String?>("c1", "rk", null, "r1", "1.25", "m1", "m2"),
            vpPack.strings,
        )
        assertNull(NativeAppStores.packViewportEncode(vp.copy(fontScale = Float.NaN)))
        assertNull(NativeAppStores.packViewportEncode(vp.copy(fontScale = Float.POSITIVE_INFINITY)))
        assertNull(NativeAppStores.packViewportEncode(vp.copy(fontScale = Float.NEGATIVE_INFINITY)))

        val todoPack = NativeAppStores.packTodosEncode(listOf(TodoItem("t1", "sub", TODO_IN_PROGRESS)))
        assertArrayEquals(arrayOf<String?>("t1", "sub", TODO_IN_PROGRESS), todoPack)

        val goalPack = NativeAppStores.packGoalEncode(
            Goal(text = "t", updatedAt = 10L, id = "g", chatId = "c", status = GoalStatus.COMPLETED, progress = "p", detail = "d", revision = 3, wakeAt = 20L),
        )
        assertArrayEquals(intArrayOf(3, 3), goalPack.ints)
        assertArrayEquals(longArrayOf(10L, 20L), goalPack.longs)
        assertArrayEquals(arrayOf<String?>("t", "g", "c", "p", "d"), goalPack.strings)

        val schPack = NativeAppStores.packSchedulesEncode(
            listOf(Schedule("s1", "ti", "pr", SCHEDULE_DAILY, atMillis = 1L, everySeconds = 2L, timeOfDay = "08:00", nextAt = 3L, enabled = false, missedAt = 4L)),
        )
        assertArrayEquals(intArrayOf(0), schPack.enabledFlags)
        assertArrayEquals(longArrayOf(1L, 2L, 3L, 4L), schPack.longs)
        assertArrayEquals(arrayOf<String?>("s1", "ti", "pr", SCHEDULE_DAILY, "08:00"), schPack.strings)
    }

    @Test
    fun `kotlinx serialization JSON formats match Rust encoder specifications exactly`() {
        val compactJson = Json { ignoreUnknownKeys = true }
        val prettyJson = Json { ignoreUnknownKeys = true; encodeDefaults = true; prettyPrint = true }

        // 1. ViewportBookmark: compact, encodeDefaults = false
        assertEquals(
            """{"conversationId":"c1"}""",
            compactJson.encodeToString(ViewportBookmark.serializer(), ViewportBookmark("c1")),
        )
        val fullVp = ViewportBookmark(
            conversationId = "chat-中文🚀",
            rowKey = "row\"\\\n\t\u0007",
            messageId = "msg-1",
            runId = "run-2",
            nearbyMessageIds = listOf("m0", "m1-你好"),
            offset = -48,
            followLatest = false,
            shownTurns = 24,
            totalTurns = 100,
            width = 1080,
            fontScale = 1.25f,
            topAnchored = true,
        )
        assertEquals(
            """{"conversationId":"chat-中文🚀","rowKey":"row\"\\\n\t\u0007","messageId":"msg-1","runId":"run-2","nearbyMessageIds":["m0","m1-你好"],"offset":-48,"followLatest":false,"shownTurns":24,"totalTurns":100,"width":1080,"fontScale":1.25,"topAnchored":true}""",
            compactJson.encodeToString(ViewportBookmark.serializer(), fullVp),
        )
        assertEquals(
            """{"conversationId":"c","fontScale":-0.0}""",
            compactJson.encodeToString(ViewportBookmark.serializer(), ViewportBookmark("c", fontScale = -0.0f)),
        )

        // 2. TodoStore: prettyPrint + encodeDefaults
        assertEquals("[]", prettyJson.encodeToString(ListSerializer(TodoItem.serializer()), emptyList()))
        assertEquals(
            """
            [
                {
                    "id": "t1",
                    "subject": "读契约",
                    "status": "pending"
                }
            ]
            """.trimIndent(),
            prettyJson.encodeToString(ListSerializer(TodoItem.serializer()), listOf(TodoItem("t1", "读契约"))),
        )

        // 3. GoalStore: prettyPrint + encodeDefaults
        assertEquals(
            """
            {
                "text": "完成 Rust 迁移🚀",
                "updatedAt": 1772400000000,
                "id": "goal-uuid-1",
                "chatId": "chat-owner",
                "status": "BLOCKED",
                "progress": "阶段 1/2\t完成",
                "detail": "上次执行已中断",
                "revision": 7,
                "wakeAt": 1772400060000
            }
            """.trimIndent(),
            prettyJson.encodeToString(
                Goal.serializer(),
                Goal(
                    text = "完成 Rust 迁移🚀",
                    updatedAt = 1_772_400_000_000L,
                    id = "goal-uuid-1",
                    chatId = "chat-owner",
                    status = GoalStatus.BLOCKED,
                    progress = "阶段 1/2\t完成",
                    detail = "上次执行已中断",
                    revision = 7,
                    wakeAt = 1_772_400_060_000L,
                ),
            ),
        )

        // 4. ScheduleStore: prettyPrint + encodeDefaults
        assertEquals("[]", prettyJson.encodeToString(ListSerializer(Schedule.serializer()), emptyList()))
        assertEquals(
            """
            [
                {
                    "id": "s1",
                    "title": "日报",
                    "prompt": "总结",
                    "kind": "daily",
                    "atMillis": 0,
                    "everySeconds": 0,
                    "timeOfDay": "21:30:00",
                    "nextAt": 100,
                    "enabled": true,
                    "missedAt": 0
                }
            ]
            """.trimIndent(),
            prettyJson.encodeToString(
                ListSerializer(Schedule.serializer()),
                listOf(Schedule("s1", "日报", "总结", SCHEDULE_DAILY, timeOfDay = "21:30:00", nextAt = 100L)),
            ),
        )
    }

    @Test
    fun `ConversationViewports roundtrip and corrupt store quarantine remain intact`() = runBlocking {
        withTimeout(10_000L) {
            // ConversationViewports DataStore roundtrip (copy persisted file to avoid DataStore activeFiles collision)
            val vpDir = tmp.newFolder("vp-ds")
            val dsFile1 = File(vpDir, "viewports_write.preferences_pb")
            val job1 = SupervisorJob()
            val scope1 = CoroutineScope(job1 + Dispatchers.IO)
            val ds1 = PreferenceDataStoreFactory.create(scope = scope1, produceFile = { dsFile1 })
            val vpStore1 = ConversationViewports(ds1, scope1)
            vpStore1.ready.first { it }
            val bm = ViewportBookmark(
                conversationId = "chat-1",
                rowKey = "row-7",
                messageId = "m-7",
                nearbyMessageIds = listOf("m-6", "m-7"),
                offset = -12,
                followLatest = false,
                shownTurns = 24,
                totalTurns = 40,
                width = 1080,
                fontScale = 1.15f,
                topAnchored = true,
            )
            vpStore1.save(bm)
            repeat(100) {
                if (ds1.data.first().asMap().isNotEmpty()) return@repeat
                delay(10)
            }
            job1.cancelAndJoin()

            val dsFile2 = File(vpDir, "viewports_read.preferences_pb")
            dsFile1.copyTo(dsFile2, overwrite = true)
            val job2 = SupervisorJob()
            val scope2 = CoroutineScope(job2 + Dispatchers.IO)
            val ds2 = PreferenceDataStoreFactory.create(scope = scope2, produceFile = { dsFile2 })
            val vpStore2 = ConversationViewports(ds2, scope2)
            vpStore2.ready.first { it }
            assertEquals(bm, vpStore2.get("chat-1"))
            job2.cancelAndJoin()
        }

        // TodoStore corrupt quarantine
        val todoDir = tmp.newFolder("todo-corrupt")
        val todoFile = File(todoDir, "todos.json").apply { writeText("{corrupt") }
        assertTrue(TodoStore(todoFile).read().isEmpty())
        assertFalse(todoFile.exists())
        assertTrue(File(todoDir, "todos.corrupt.json").exists())

        // ScheduleStore corrupt quarantine
        val schDir = tmp.newFolder("sch-corrupt")
        val schFile = File(schDir, "schedules.json").apply { writeText("[corrupt") }
        assertTrue(ScheduleStore(schFile).read().isEmpty())
        assertFalse(schFile.exists())
        assertTrue(File(schDir, "schedules.corrupt.json").exists())
    }

    @Test
    fun `native encode and decode match kotlinx serialization byte-for-byte when native library is loaded`() {
        assumeTrue("Native library is unavailable on host JVM", NativeCore.available)
        val compactJson = Json { ignoreUnknownKeys = true }
        val prettyJson = Json { ignoreUnknownKeys = true; encodeDefaults = true; prettyPrint = true }

        val vp = ViewportBookmark(
            conversationId = "chat-中文🚀",
            rowKey = "row-1",
            messageId = "m-1",
            runId = "r-1",
            nearbyMessageIds = listOf("m-0", "m-1"),
            offset = -24,
            followLatest = false,
            shownTurns = 18,
            totalTurns = 42,
            width = 1080,
            fontScale = 1.15f,
            topAnchored = true,
        )
        val vpExpected = compactJson.encodeToString(ViewportBookmark.serializer(), vp).toByteArray(Charsets.UTF_8)
        val vpNative = checkNotNull(NativeAppStores.encodeViewportBytes(vp))
        assertArrayEquals(vpExpected, vpNative)
        val vpDecoded = NativeAppStores.decodeViewport(vpNative)
        assertTrue(vpDecoded is NativeAppStores.DecodeResult.Loaded)
        assertEquals(vp, (vpDecoded as NativeAppStores.DecodeResult.Loaded).value)

        val todos = listOf(
            TodoItem("t1", "读契约", TODO_COMPLETED),
            TodoItem("t2", "写工具🚀", TODO_IN_PROGRESS),
        )
        val todosExpected = prettyJson.encodeToString(ListSerializer(TodoItem.serializer()), todos)
            .toByteArray(Charsets.UTF_8)
        val todosNative = checkNotNull(NativeAppStores.encodeTodos(todos))
        assertArrayEquals(todosExpected, todosNative)
        val todosDecoded = NativeAppStores.decodeTodos(todosNative)
        assertTrue(todosDecoded is NativeAppStores.DecodeResult.Loaded)
        assertEquals(todos, (todosDecoded as NativeAppStores.DecodeResult.Loaded).value)

        val goal = Goal(
            text = "目标🚀",
            updatedAt = 123456L,
            id = "g1",
            chatId = "c1",
            status = GoalStatus.ACTIVE,
            progress = "50%",
            detail = "running",
            revision = 2,
            wakeAt = 999999L,
        )
        val goalExpected = prettyJson.encodeToString(Goal.serializer(), goal).toByteArray(Charsets.UTF_8)
        val goalNative = checkNotNull(NativeAppStores.encodeGoal(goal))
        assertArrayEquals(goalExpected, goalNative)
        val goalDecoded = NativeAppStores.decodeGoal(goalNative)
        assertTrue(goalDecoded is NativeAppStores.DecodeResult.Loaded)
        assertEquals(goal, (goalDecoded as NativeAppStores.DecodeResult.Loaded).value)

        val schedules = listOf(
            Schedule("s1", "喝水", "喝一口🚀", SCHEDULE_EVERY, everySeconds = 600L, nextAt = 5000L, enabled = false, missedAt = 4000L),
            Schedule("s2", "日报", "写日报", SCHEDULE_DAILY, timeOfDay = "21:00", nextAt = 9000L),
        )
        val schExpected = prettyJson.encodeToString(ListSerializer(Schedule.serializer()), schedules)
            .toByteArray(Charsets.UTF_8)
        val schNative = checkNotNull(NativeAppStores.encodeSchedules(schedules))
        assertArrayEquals(schExpected, schNative)
        val schDecoded = NativeAppStores.decodeSchedules(schNative)
        assertTrue(schDecoded is NativeAppStores.DecodeResult.Loaded)
        assertEquals(schedules, (schDecoded as NativeAppStores.DecodeResult.Loaded).value)
    }
}
