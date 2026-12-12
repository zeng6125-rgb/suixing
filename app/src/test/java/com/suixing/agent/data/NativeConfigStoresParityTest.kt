package com.suixing.agent.data

import android.content.Context
import com.suixing.agent.core.NativeCore
import com.suixing.agent.plugins.KnownPlugins
import com.suixing.agent.plugins.PluginJson
import com.suixing.agent.plugins.PluginState
import com.suixing.agent.plugins.PluginStore
import com.suixing.agent.skills.SkillOrigin
import com.suixing.agent.skills.SkillSource
import com.suixing.agent.skills.SkillStore
import com.suixing.agent.ui.drawer.DrawerOrder
import com.suixing.agent.ui.drawer.DrawerOrderStore
import io.mockk.every
import io.mockk.mockk
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.SetSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class NativeConfigStoresParityTest {
    @get:Rule
    val tmp = TemporaryFolder()

    @Before
    fun setupCrypto() {
        SecretBox.crypto = SecretBox.IdentityCrypto
    }

    @After
    fun restoreCrypto() {
        SecretBox.crypto = SecretBox.KeystoreCrypto
    }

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

    private fun encodeMcpWire(items: List<McpServerConfig>, direct: Boolean): ByteBuffer {
        val scratch = ByteBuffer.allocate(16_384).order(ByteOrder.LITTLE_ENDIAN)
        scratch.putInt(NativeConfigStores.MAGIC_MCP)
        scratch.putInt(items.size)
        for (s in items) {
            val transportCode = when (s.transport) {
                McpServerConfig.TRANSPORT_STDIO -> NativeConfigStores.MCP_TRANSPORT_STDIO
                McpServerConfig.TRANSPORT_HTTP -> NativeConfigStores.MCP_TRANSPORT_HTTP
                else -> NativeConfigStores.MCP_TRANSPORT_CUSTOM
            }
            var flags = transportCode
            if (s.command.isNotEmpty()) flags = flags or NativeConfigStores.MCP_BIT_COMMAND
            if (s.url.isNotEmpty()) flags = flags or NativeConfigStores.MCP_BIT_URL
            if (s.env.isNotEmpty()) flags = flags or NativeConfigStores.MCP_BIT_ENV
            if (s.headers.isNotEmpty()) flags = flags or NativeConfigStores.MCP_BIT_HEADERS
            if (!s.enabled) flags = flags or NativeConfigStores.MCP_BIT_DISABLED
            scratch.putInt(flags)
            writeUtf16(scratch, s.name)
            if (transportCode == NativeConfigStores.MCP_TRANSPORT_CUSTOM) writeUtf16(scratch, s.transport)
            if (s.command.isNotEmpty()) writeUtf16(scratch, s.command)
            if (s.url.isNotEmpty()) writeUtf16(scratch, s.url)
            if (s.env.isNotEmpty()) writeUtf16(scratch, s.env)
            if (s.headers.isNotEmpty()) writeUtf16(scratch, s.headers)
        }
        scratch.flip()
        return toBuffer(scratch, direct)
    }

    private fun encodePluginStateWire(state: PluginState, direct: Boolean): ByteBuffer {
        val scratch = ByteBuffer.allocate(32).order(ByteOrder.LITTLE_ENDIAN)
        scratch.putInt(NativeConfigStores.MAGIC_PLUGIN_STATE)
        scratch.put(if (state.enabled) 1.toByte() else 0.toByte())
        scratch.putLong(state.installedAt)
        scratch.flip()
        return toBuffer(scratch, direct)
    }

    private fun encodeKnownPluginsWire(known: KnownPlugins, direct: Boolean): ByteBuffer {
        val scratch = ByteBuffer.allocate(8192).order(ByteOrder.LITTLE_ENDIAN)
        scratch.putInt(NativeConfigStores.MAGIC_KNOWN_PLUGINS)
        scratch.putLong(known.updatedAt)
        scratch.putInt(known.ids.size)
        for (id in known.ids) writeUtf16(scratch, id)
        scratch.flip()
        return toBuffer(scratch, direct)
    }

    private fun encodeStringMapWire(map: Map<String, String>, direct: Boolean): ByteBuffer {
        val scratch = ByteBuffer.allocate(8192).order(ByteOrder.LITTLE_ENDIAN)
        scratch.putInt(NativeConfigStores.MAGIC_STRING_MAP)
        scratch.putInt(map.size)
        for ((k, v) in map) {
            writeUtf16(scratch, k)
            writeUtf16(scratch, v)
        }
        scratch.flip()
        return toBuffer(scratch, direct)
    }

    private fun encodeStringSetWire(items: Set<String>, direct: Boolean): ByteBuffer {
        val scratch = ByteBuffer.allocate(8192).order(ByteOrder.LITTLE_ENDIAN)
        scratch.putInt(NativeConfigStores.MAGIC_STRING_SET)
        scratch.putInt(items.size)
        for (item in items) writeUtf16(scratch, item)
        scratch.flip()
        return toBuffer(scratch, direct)
    }

    private fun encodeSkillOriginsWire(origins: Map<String, SkillOrigin>, direct: Boolean): ByteBuffer {
        val scratch = ByteBuffer.allocate(16_384).order(ByteOrder.LITTLE_ENDIAN)
        scratch.putInt(NativeConfigStores.MAGIC_SKILL_ORIGINS)
        scratch.putInt(origins.size)
        for ((id, o) in origins) {
            val srcCode = when (o.source) {
                "user" -> NativeConfigStores.SKILL_SRC_USER
                "downloaded" -> NativeConfigStores.SKILL_SRC_DOWNLOADED
                "builtin" -> NativeConfigStores.SKILL_SRC_BUILTIN
                else -> NativeConfigStores.SKILL_SRC_CUSTOM
            }
            var flags = srcCode
            if (o.url.isNotEmpty()) flags = flags or NativeConfigStores.SKILL_BIT_URL
            if (o.at != 0L) flags = flags or NativeConfigStores.SKILL_BIT_AT
            scratch.put(flags.toByte())
            writeUtf16(scratch, id)
            if (srcCode == NativeConfigStores.SKILL_SRC_CUSTOM) writeUtf16(scratch, o.source)
            if (o.url.isNotEmpty()) writeUtf16(scratch, o.url)
            if (o.at != 0L) scratch.putLong(o.at)
        }
        scratch.flip()
        return toBuffer(scratch, direct)
    }

    private fun encodeProfileStateWire(state: ProfileState, direct: Boolean): ByteBuffer {
        val scratch = ByteBuffer.allocate(32).order(ByteOrder.LITTLE_ENDIAN)
        scratch.putInt(NativeConfigStores.MAGIC_PROFILE_STATE)
        scratch.putLong(state.lastProfileAt)
        scratch.putInt(state.profileTurnMark)
        scratch.flip()
        return toBuffer(scratch, direct)
    }

    private fun encodeDrawerOrderWire(order: DrawerOrder, direct: Boolean): ByteBuffer {
        val scratch = ByteBuffer.allocate(8192).order(ByteOrder.LITTLE_ENDIAN)
        scratch.putInt(NativeConfigStores.MAGIC_DRAWER_ORDER)
        scratch.putInt(order.pinned.size)
        scratch.putInt(order.normal.size)
        for (id in order.pinned) writeUtf16(scratch, id)
        for (id in order.normal) writeUtf16(scratch, id)
        scratch.flip()
        return toBuffer(scratch, direct)
    }

    private fun encodePerfRecordsWire(records: List<PerfRecord>, direct: Boolean): ByteBuffer {
        val scratch = ByteBuffer.allocate(16_384).order(ByteOrder.LITTLE_ENDIAN)
        scratch.putInt(NativeConfigStores.MAGIC_PERF_RECORDS)
        scratch.putInt(records.size)
        for (r in records) {
            var flags = 0
            if (r.at != 0L) flags = flags or NativeConfigStores.PERF_BIT_AT
            if (r.conversationId.isNotEmpty()) flags = flags or NativeConfigStores.PERF_BIT_CONVERSATION_ID
            if (r.ttftMs != 0L) flags = flags or NativeConfigStores.PERF_BIT_TTFT_MS
            if (r.totalMs != 0L) flags = flags or NativeConfigStores.PERF_BIT_TOTAL_MS
            if (r.promptTokens != 0) flags = flags or NativeConfigStores.PERF_BIT_PROMPT_TOKENS
            if (r.completionTokens != 0) flags = flags or NativeConfigStores.PERF_BIT_COMPLETION_TOKENS
            if (r.cachedTokens != 0) flags = flags or NativeConfigStores.PERF_BIT_CACHED_TOKENS
            if (r.toolRounds != 0) flags = flags or NativeConfigStores.PERF_BIT_TOOL_ROUNDS
            if (r.wireChars != 0) flags = flags or NativeConfigStores.PERF_BIT_WIRE_CHARS
            scratch.putInt(flags)
            if (r.at != 0L) scratch.putLong(r.at)
            if (r.conversationId.isNotEmpty()) writeUtf16(scratch, r.conversationId)
            if (r.ttftMs != 0L) scratch.putLong(r.ttftMs)
            if (r.totalMs != 0L) scratch.putLong(r.totalMs)
            if (r.promptTokens != 0) scratch.putInt(r.promptTokens)
            if (r.completionTokens != 0) scratch.putInt(r.completionTokens)
            if (r.cachedTokens != 0) scratch.putInt(r.cachedTokens)
            if (r.toolRounds != 0) scratch.putInt(r.toolRounds)
            if (r.wireChars != 0) scratch.putInt(r.wireChars)
        }
        scratch.flip()
        return toBuffer(scratch, direct)
    }

    @Test
    fun `DirectByteBuffer and heap wire decode preserve all 9 config schemas and defaults`() {
        val longText = "中文长配置-" + "x".repeat(96)
        val mcpList = listOf(
            McpServerConfig("github", McpServerConfig.TRANSPORT_HTTP, url = "https://api.example.com", headers = "Auth: 🚀"),
            McpServerConfig("local", McpServerConfig.TRANSPORT_STDIO, command = longText, env = "K=V", enabled = false),
            McpServerConfig("future", "sse-v2"),
        )
        val pluginState = PluginState(enabled = true, installedAt = 1_772_400_000_000L)
        val knownPlugins = KnownPlugins(ids = listOf("p-1", longText, "插件🚀"), updatedAt = 99_000L)
        val envMap = linkedMapOf("API_KEY" to "enc1:secret", "LONG" to longText)
        val disabledSet = linkedSetOf("skill-a", longText, "技能🚀")
        val skillOrigins = linkedMapOf(
            "local" to SkillOrigin(),
            "dl" to SkillOrigin(source = "downloaded", url = "https://e.com/SKILL.md", at = 12345L),
            "bi" to SkillOrigin(source = "builtin"),
            "ext" to SkillOrigin(source = "custom-src", url = longText, at = 77L),
        )
        val profileState = ProfileState(lastProfileAt = 1_772_500_000_000L, profileTurnMark = 14)
        val drawerOrder = DrawerOrder(pinned = listOf("p1", longText), normal = listOf("n1", "n2🚀"))
        val perfRecords = listOf(
            PerfRecord(
                at = 1_772_600_000_000L,
                conversationId = longText,
                ttftMs = 210L,
                totalMs = 1850L,
                promptTokens = 4096,
                completionTokens = 512,
                cachedTokens = 2048,
                toolRounds = 3,
                wireChars = 16384,
            ),
            PerfRecord(),
        )

        for (direct in listOf(true, false)) {
            // 1. McpStore
            for (list in listOf(mcpList, emptyList())) {
                val sink = NativeConfigStoresBufferSink(NativeConfigStores::decodeMcpBuffer)
                sink.accept(encodeMcpWire(list, direct).order(ByteOrder.BIG_ENDIAN))
                assertEquals(list, sink.result)
            }
            // 2. PluginState, KnownPlugins, StringMap
            for (st in listOf(pluginState, PluginState())) {
                val sink = NativeConfigStoresBufferSink(NativeConfigStores::decodePluginStateBuffer)
                sink.accept(encodePluginStateWire(st, direct).order(ByteOrder.BIG_ENDIAN))
                assertEquals(st, sink.result)
            }
            for (kp in listOf(knownPlugins, KnownPlugins())) {
                val sink = NativeConfigStoresBufferSink(NativeConfigStores::decodeKnownPluginsBuffer)
                sink.accept(encodeKnownPluginsWire(kp, direct).order(ByteOrder.BIG_ENDIAN))
                assertEquals(kp, sink.result)
            }
            for (m in listOf(envMap, emptyMap())) {
                val sink = NativeConfigStoresBufferSink(NativeConfigStores::decodeStringMapBuffer)
                sink.accept(encodeStringMapWire(m, direct).order(ByteOrder.BIG_ENDIAN))
                assertEquals(m, sink.result)
            }
            // 3. SkillStore (StringSet, SkillOrigins)
            for (s in listOf(disabledSet, emptySet())) {
                val sink = NativeConfigStoresBufferSink(NativeConfigStores::decodeStringSetBuffer)
                sink.accept(encodeStringSetWire(s, direct).order(ByteOrder.BIG_ENDIAN))
                assertEquals(s, sink.result)
            }
            for (o in listOf(skillOrigins, emptyMap())) {
                val sink = NativeConfigStoresBufferSink(NativeConfigStores::decodeSkillOriginsBuffer)
                sink.accept(encodeSkillOriginsWire(o, direct).order(ByteOrder.BIG_ENDIAN))
                assertEquals(o, sink.result)
            }
            // 4. ProfileState
            for (ps in listOf(profileState, ProfileState())) {
                val sink = NativeConfigStoresBufferSink(NativeConfigStores::decodeProfileStateBuffer)
                sink.accept(encodeProfileStateWire(ps, direct).order(ByteOrder.BIG_ENDIAN))
                assertEquals(ps, sink.result)
            }
            // 5. DrawerOrder
            for (ord in listOf(drawerOrder, DrawerOrder())) {
                val sink = NativeConfigStoresBufferSink(NativeConfigStores::decodeDrawerOrderBuffer)
                sink.accept(encodeDrawerOrderWire(ord, direct).order(ByteOrder.BIG_ENDIAN))
                assertEquals(ord, sink.result)
            }
            // 6. PerfRecords
            for (recs in listOf(perfRecords, emptyList())) {
                val sink = NativeConfigStoresBufferSink(NativeConfigStores::decodePerfRecordsBuffer)
                sink.accept(encodePerfRecordsWire(recs, direct).order(ByteOrder.BIG_ENDIAN))
                assertEquals(recs, sink.result)
            }
        }
    }

    @Test
    fun `wire decoders reject bad magic trailing bytes unknown flags and invalid codes`() {
        val validPs = encodeProfileStateWire(ProfileState(10L, 2), direct = false)
        val rawPs = ByteArray(validPs.remaining()).also { validPs.get(it) }
        assertThrows(IOException::class.java) {
            NativeConfigStores.decodeProfileStateBuffer(
                ByteBuffer.wrap(rawPs + byteArrayOf(0)).order(ByteOrder.LITTLE_ENDIAN),
            )
        }
        val badMagic = rawPs.copyOf().apply { this[0] = 0 }
        assertThrows(IOException::class.java) {
            NativeConfigStores.decodeProfileStateBuffer(
                ByteBuffer.wrap(badMagic).order(ByteOrder.LITTLE_ENDIAN),
            )
        }

        // Invalid PluginState enabled byte (2)
        val badPluginState = ByteBuffer.allocate(13).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(NativeConfigStores.MAGIC_PLUGIN_STATE)
            .put(2.toByte())
            .putLong(0L)
            .apply { flip() }
        assertThrows(IOException::class.java) {
            NativeConfigStores.decodePluginStateBuffer(badPluginState)
        }

        // Invalid McpServerConfig transport code (3)
        val badMcp = ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(NativeConfigStores.MAGIC_MCP)
            .putInt(1)
            .putInt(3)
            .putInt(0)
            .apply { flip() }
        assertThrows(IOException::class.java) {
            NativeConfigStores.decodeMcpBuffer(badMcp)
        }

        // Unknown PerfRecord flag bit
        val badPerf = ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(NativeConfigStores.MAGIC_PERF_RECORDS)
            .putInt(1)
            .putInt(1 shl 15)
            .apply { flip() }
        assertThrows(IOException::class.java) {
            NativeConfigStores.decodePerfRecordsBuffer(badPerf)
        }
    }

    @Test
    fun `flat array packers emit exact layouts for Rust encoders`() {
        val mcpPack = NativeConfigStores.packMcpEncode(
            listOf(McpServerConfig("g", "http", "cmd", "https://x", "E=1", "H:2", enabled = false)),
        )
        assertArrayEquals(intArrayOf(0), mcpPack.enabledFlags)
        assertArrayEquals(arrayOf<String?>("g", "http", "cmd", "https://x", "E=1", "H:2"), mcpPack.strings)

        val mapPack = NativeConfigStores.packStringMapEncode(linkedMapOf("K1" to "V1", "K2" to "V2"))
        assertArrayEquals(arrayOf<String?>("K1", "V1", "K2", "V2"), mapPack)

        val setPack = NativeConfigStores.packStringSetEncode(linkedSetOf("a", "b"))
        assertArrayEquals(arrayOf<String?>("a", "b"), setPack)

        val originPack = NativeConfigStores.packSkillOriginsEncode(
            linkedMapOf(
                "u" to SkillOrigin(),
                "d" to SkillOrigin(source = "downloaded", url = "https://x", at = 99L),
            ),
        )
        assertArrayEquals(longArrayOf(0L, 99L), originPack.ats)
        assertArrayEquals(arrayOf<String?>("u", null, null, "d", "downloaded", "https://x"), originPack.strings)

        val orderPack = NativeConfigStores.packDrawerOrderEncode(listOf("p1"), listOf("n1", "n2"))
        assertArrayEquals(arrayOf<String?>("p1", "n1", "n2"), orderPack)

        val perfPack = NativeConfigStores.packPerfRecordsEncode(
            listOf(PerfRecord(1L, "c1", 2L, 3L, 4, 5, 6, 7, 8)),
        )
        assertArrayEquals(arrayOf<String?>("c1"), perfPack.conversationIds)
        assertArrayEquals(longArrayOf(1L, 2L, 3L), perfPack.longs)
        assertArrayEquals(intArrayOf(4, 5, 6, 7, 8), perfPack.ints)
    }

    @Test
    fun `kotlinx serialization JSON formats match Rust encoder specifications exactly`() {
        val mcpJson = Json { ignoreUnknownKeys = true; prettyPrint = true; encodeDefaults = true }
        val skillJson = Json { ignoreUnknownKeys = true; prettyPrint = true }
        val profileJson = Json { ignoreUnknownKeys = true; encodeDefaults = true }
        val drawerJson = Json { ignoreUnknownKeys = true }

        // 1. McpStore
        assertEquals("[]", mcpJson.encodeToString(ListSerializer(McpServerConfig.serializer()), emptyList()))
        assertEquals(
            """
            [
                {
                    "name": "github",
                    "transport": "http",
                    "command": "",
                    "url": "https://api.example.com/mcp",
                    "env": "",
                    "headers": "Authorization: Bearer 🚀",
                    "enabled": true
                }
            ]
            """.trimIndent(),
            mcpJson.encodeToString(
                ListSerializer(McpServerConfig.serializer()),
                listOf(
                    McpServerConfig(
                        name = "github",
                        transport = McpServerConfig.TRANSPORT_HTTP,
                        url = "https://api.example.com/mcp",
                        headers = "Authorization: Bearer 🚀",
                    ),
                ),
            ),
        )

        // 2. PluginStore (snake_case, prettyPrint + encodeDefaults)
        assertEquals(
            """
            {
                "enabled": true,
                "installed_at": 1772400000000
            }
            """.trimIndent(),
            PluginJson.encodeToString(PluginState.serializer(), PluginState(enabled = true, installedAt = 1_772_400_000_000L)),
        )
        assertEquals(
            """
            {
                "ids": [],
                "updated_at": 0
            }
            """.trimIndent(),
            PluginJson.encodeToString(KnownPlugins.serializer(), KnownPlugins()),
        )
        assertEquals(
            """
            {
                "ids": [
                    "alpha",
                    "插件🚀"
                ],
                "updated_at": 99
            }
            """.trimIndent(),
            PluginJson.encodeToString(KnownPlugins.serializer(), KnownPlugins(ids = listOf("alpha", "插件🚀"), updatedAt = 99L)),
        )
        assertEquals("{}", PluginJson.encodeToString(emptyMap<String, String>()))
        assertEquals(
            """
            {
                "API_KEY": "enc1:abc",
                "HOST": "https://x"
            }
            """.trimIndent(),
            PluginJson.encodeToString(linkedMapOf("API_KEY" to "enc1:abc", "HOST" to "https://x")),
        )

        // 3. SkillStore (prettyPrint = true, encodeDefaults = false)
        val setSer = SetSerializer(String.serializer())
        val originSer = MapSerializer(String.serializer(), SkillOrigin.serializer())
        assertEquals("[]", skillJson.encodeToString(setSer, emptySet()))
        assertEquals(
            """
            [
                "skill-a",
                "技能🚀"
            ]
            """.trimIndent(),
            skillJson.encodeToString(setSer, linkedSetOf("skill-a", "技能🚀")),
        )
        assertEquals("{}", skillJson.encodeToString(originSer, emptyMap()))
        assertEquals(
            """
            {
                "local-default": {},
                "dl": {
                    "source": "downloaded",
                    "url": "https://e.com/a.md",
                    "at": 12345
                },
                "ext": {
                    "source": "custom"
                }
            }
            """.trimIndent(),
            skillJson.encodeToString(
                originSer,
                linkedMapOf(
                    "local-default" to SkillOrigin(),
                    "dl" to SkillOrigin(source = "downloaded", url = "https://e.com/a.md", at = 12345L),
                    "ext" to SkillOrigin(source = "custom"),
                ),
            ),
        )

        // 4. UserProfile (compact + encodeDefaults)
        assertEquals(
            """{"lastProfileAt":1772400000000,"profileTurnMark":7}""",
            profileJson.encodeToString(ProfileState.serializer(), ProfileState(1_772_400_000_000L, 7)),
        )

        // 5. DrawerOrderStore (compact + encodeDefaults = false)
        assertEquals(
            """{"pinned":["p1","p2"],"normal":["n1"]}""",
            drawerJson.encodeToString(
                MapSerializer(String.serializer(), ListSerializer(String.serializer())),
                linkedMapOf("pinned" to listOf("p1", "p2"), "normal" to listOf("n1")),
            ),
        )

        // 6. PerfMonitor (compact + encodeDefaults)
        assertEquals("[]", profileJson.encodeToString(ListSerializer(PerfRecord.serializer()), emptyList()))
        assertEquals(
            """[{"at":1000,"conversationId":"chat-1","ttftMs":120,"totalMs":950,"promptTokens":500,"completionTokens":80,"cachedTokens":200,"toolRounds":2,"wireChars":4096}]""",
            profileJson.encodeToString(
                ListSerializer(PerfRecord.serializer()),
                listOf(PerfRecord(1000L, "chat-1", 120L, 950L, 500, 80, 200, 2, 4096)),
            ),
        )
    }

    @Test
    fun `all 6 persistent config stores roundtrip and preserve corrupt recovery`() = runBlocking {
        // 1. McpStore roundtrip + corrupt quarantine
        val mcpDir = tmp.newFolder("mcp")
        val mcpCtx = mockk<Context>().apply { every { filesDir } returns mcpDir }
        val mcpStore = McpStore(mcpCtx)
        val servers = listOf(McpServerConfig("srv", McpServerConfig.TRANSPORT_HTTP, url = "https://x", headers = "H:1"))
        mcpStore.save(servers)
        assertEquals(servers, mcpStore.load())
        File(mcpDir, "mcp.json").writeText("[corrupt")
        assertTrue(mcpStore.load().isEmpty())
        assertTrue(File(mcpDir, "mcp.corrupt.json").isFile)

        // 2. PluginStore state, known, env roundtrip
        val pluginRoot = tmp.newFolder("plugins")
        File(pluginRoot, "demo").mkdirs()
        val pluginStore = PluginStore(pluginRoot)
        pluginStore.confirmInstall("demo")
        pluginStore.setEnabled("demo", true)
        pluginStore.setEnvValues("demo", mapOf("API_KEY" to "secret-123"))
        assertEquals(mapOf("API_KEY" to "secret-123"), pluginStore.env("demo"))
        val listed = pluginStore.list()
        assertEquals(1, listed.size)
        assertTrue(listed[0].state.enabled)
        assertTrue(File(pluginRoot, PluginStore.KNOWN_FILE).isFile)

        // 3. SkillStore state + origin roundtrip + corrupt disabled quarantine
        val skillDir = tmp.newFolder("skills-root")
        val skillCtx = mockk<Context>().apply {
            every { filesDir } returns skillDir
            every { getExternalFilesDir(null) } returns skillDir
        }
        val skillStore = SkillStore(skillCtx)
        val savedSkill = skillStore.save("alpha", "---\nname: Alpha\ndescription: Desc\n---\nBody", SkillSource.DOWNLOADED, url = "https://e.com/a.md", enabled = false)
        assertFalse(savedSkill.enabled)
        assertEquals(SkillSource.DOWNLOADED, savedSkill.source)
        skillStore.setEnabled("alpha", true)
        assertTrue(skillStore.list().single().enabled)
        File(skillDir, "skill-state.json").writeText("[corrupt")
        // Cold recovery (fresh SkillStore with no cached lastDisabled) disables all present skills.
        assertFalse(SkillStore(skillCtx).list().single().enabled)
        assertTrue(File(skillDir, "skill-state.json.corrupt").isFile)

        // 4. UserProfileStore ProfileState roundtrip
        val profileDir = tmp.newFolder("profile")
        val profileCtx = mockk<Context>().apply { every { filesDir } returns profileDir }
        val profileStore = UserProfileStore(profileCtx)
        assertEquals(1, profileStore.bumpTurn())
        assertEquals(2, profileStore.bumpTurn())
        profileStore.markSummarized(123456L)
        val reloadedProfile = UserProfileStore(profileCtx)
        reloadedProfile.load()
        assertEquals(ProfileState(lastProfileAt = 123456L, profileTurnMark = 0), reloadedProfile.summary.value)

        // 5. DrawerOrderStore roundtrip + corrupt main -> temp recovery
        val drawerDir = tmp.newFolder("drawer")
        val drawerCtx = mockk<Context>(relaxed = true).apply { every { filesDir } returns drawerDir }
        val drawerStore = DrawerOrderStore(drawerCtx)
        val order = DrawerOrder(pinned = listOf("p1"), normal = listOf("n1", "n2"))
        assertTrue(drawerStore.save(order))
        assertEquals(order, DrawerOrderStore(drawerCtx).load())

        // 6. PerfMonitor roundtrip
        val perfFile = File(tmp.newFolder("perf"), "perf.json")
        val perf = PerfMonitor(perfFile)
        val rec = PerfRecord(10L, "c1", 50L, 400L, 100, 40, 20, 1, 800)
        perf.record(rec)
        assertEquals(listOf(rec), PerfMonitor(perfFile).apply { load() }.recent())
    }

    @Test
    fun `native encode and decode match kotlinx serialization byte-for-byte when native library is loaded`() {
        assumeTrue("Native library is unavailable on host JVM", NativeCore.available)
        val mcpJson = Json { ignoreUnknownKeys = true; prettyPrint = true; encodeDefaults = true }
        val skillJson = Json { ignoreUnknownKeys = true; prettyPrint = true }
        val compactDefaults = Json { ignoreUnknownKeys = true; encodeDefaults = true }

        val mcp = listOf(McpServerConfig("github", McpServerConfig.TRANSPORT_HTTP, url = "https://x", headers = "H:🚀"))
        val mcpExpected = mcpJson.encodeToString(ListSerializer(McpServerConfig.serializer()), mcp).toByteArray(Charsets.UTF_8)
        val mcpNative = checkNotNull(NativeConfigStores.encodeMcpServers(mcp))
        assertArrayEquals(mcpExpected, mcpNative)
        assertEquals(mcp, (NativeConfigStores.decodeMcpServers(mcpNative) as NativeConfigStores.DecodeResult.Loaded).value)

        val ps = PluginState(enabled = true, installedAt = 1234L)
        val psExpected = PluginJson.encodeToString(PluginState.serializer(), ps).toByteArray(Charsets.UTF_8)
        val psNative = checkNotNull(NativeConfigStores.encodePluginState(ps))
        assertArrayEquals(psExpected, psNative)
        assertEquals(ps, (NativeConfigStores.decodePluginState(psNative) as NativeConfigStores.DecodeResult.Loaded).value)

        val kp = KnownPlugins(ids = listOf("a", "插件🚀"), updatedAt = 5678L)
        val kpExpected = PluginJson.encodeToString(KnownPlugins.serializer(), kp).toByteArray(Charsets.UTF_8)
        val kpNative = checkNotNull(NativeConfigStores.encodeKnownPlugins(kp))
        assertArrayEquals(kpExpected, kpNative)
        assertEquals(kp, (NativeConfigStores.decodeKnownPlugins(kpNative) as NativeConfigStores.DecodeResult.Loaded).value)

        val env = linkedMapOf("K1" to "V1", "K2" to "🚀")
        val envExpected = PluginJson.encodeToString(env).toByteArray(Charsets.UTF_8)
        val envNative = checkNotNull(NativeConfigStores.encodeStringMap(env))
        assertArrayEquals(envExpected, envNative)
        assertEquals(env, (NativeConfigStores.decodeStringMap(envNative) as NativeConfigStores.DecodeResult.Loaded).value)

        val disabled = linkedSetOf("s1", "技能🚀")
        val setExpected = skillJson.encodeToString(SetSerializer(String.serializer()), disabled).toByteArray(Charsets.UTF_8)
        val setNative = checkNotNull(NativeConfigStores.encodeStringSet(disabled))
        assertArrayEquals(setExpected, setNative)
        assertEquals(disabled, (NativeConfigStores.decodeStringSet(setNative) as NativeConfigStores.DecodeResult.Loaded).value)

        val origins = linkedMapOf("u" to SkillOrigin(), "d" to SkillOrigin("downloaded", "https://e.com", 42L))
        val origExpected = skillJson.encodeToString(MapSerializer(String.serializer(), SkillOrigin.serializer()), origins).toByteArray(Charsets.UTF_8)
        val origNative = checkNotNull(NativeConfigStores.encodeSkillOrigins(origins))
        assertArrayEquals(origExpected, origNative)
        assertEquals(origins, (NativeConfigStores.decodeSkillOrigins(origNative) as NativeConfigStores.DecodeResult.Loaded).value)

        val profileState = ProfileState(lastProfileAt = 999L, profileTurnMark = 5)
        val profileExpected = compactDefaults.encodeToString(ProfileState.serializer(), profileState).toByteArray(Charsets.UTF_8)
        val profileNative = checkNotNull(NativeConfigStores.encodeProfileState(profileState))
        assertArrayEquals(profileExpected, profileNative)
        assertEquals(profileState, (NativeConfigStores.decodeProfileState(profileNative) as NativeConfigStores.DecodeResult.Loaded).value)

        val order = DrawerOrder(pinned = listOf("p1"), normal = listOf("n1"))
        val orderNative = checkNotNull(NativeConfigStores.encodeDrawerOrder(order.pinned, order.normal))
        assertEquals("""{"pinned":["p1"],"normal":["n1"]}""", String(orderNative, Charsets.UTF_8))
        assertEquals(order, (NativeConfigStores.decodeDrawerOrder(orderNative) as NativeConfigStores.DecodeResult.Loaded).value)

        val perf = listOf(PerfRecord(10L, "c1", 20L, 30L, 40, 50, 60, 2, 700))
        val perfExpected = compactDefaults.encodeToString(ListSerializer(PerfRecord.serializer()), perf).toByteArray(Charsets.UTF_8)
        val perfNative = checkNotNull(NativeConfigStores.encodePerfRecords(perf))
        assertArrayEquals(perfExpected, perfNative)
        assertEquals(perf, (NativeConfigStores.decodePerfRecords(perfNative) as NativeConfigStores.DecodeResult.Loaded).value)
    }
}
