package com.suixing.agent.data

import androidx.datastore.core.okio.OkioStorage
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.PreferencesSerializer
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import com.suixing.agent.core.NativeCore
import java.io.File
import java.io.IOException
import java.lang.reflect.Modifier
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import okio.Path.Companion.toPath
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class NativeSettingsWireParityTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val scopes = mutableListOf<CoroutineScope>()

    private val settingsJson = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        coerceInputValues = true
    }

    @Before
    fun setupCrypto() {
        SecretBox.crypto = SecretBox.IdentityCrypto
    }

    @After
    fun teardown() = runBlocking {
        SecretBox.crypto = SecretBox.KeystoreCrypto
        scopes.forEach { it.coroutineContext[Job]!!.cancelAndJoin() }
    }

    private fun newDataStore(name: String) = PreferenceDataStoreFactory.create(
        storage = OkioStorage(
            fileSystem = WindowsSafeFileSystem,
            serializer = PreferencesSerializer,
            producePath = { File(tmp.root, name).absolutePath.toPath() },
        ),
        scope = CoroutineScope(SupervisorJob() + Dispatchers.IO).also { scopes += it },
    )

    private fun buildFullNonDefaultSettings(): AppSettings {
        val longPrompt = "自定义系统提示词🚀-" + "中".repeat(96)
        return AppSettings(
            baseUrl = "https://proxy.example.com/v1",
            apiKey = "enc1:top-secret-key",
            model = "openai/gpt-5",
            temperature = 0.85,
            sendTemperature = true,
            sendTopP = true,
            maxTokens = 4096,
            topP = 0.92f,
            reasoningEffort = "high",
            protocol = PROTOCOL_RESPONSES,
            modelContexts = linkedMapOf("openai/gpt-5" to 512_000, "deepseek/chat" to 128_000),
            modelMaxTokens = linkedMapOf("openai/gpt-5" to 64_000),
            requestHeaders = linkedMapOf("X-Trace" to "enc1:hdr1", "X-Org" to "enc1:hdr2"),
            maxToolRounds = 25,
            toolParallel = 4,
            subagentsEnabled = false,
            subagentParallelism = 6,
            subagentModel = SubagentModelSelection("p-ant", "claude-sonnet"),
            subagentProfiles = listOf(
                SubagentProfile(
                    id = "prof-1",
                    name = "代码审查",
                    assistantId = "asst-1",
                    model = SubagentModelSelection("p-oai", "openai/gpt-5"),
                    approvalMode = ApprovalMode.DENY,
                    allowedTools = listOf("read_file", "grep"),
                    allowedActions = linkedMapOf("shell" to listOf("git", "rg"), "fs" to listOf("read")),
                    maxToolRounds = 8,
                    timeoutSeconds = 120,
                    extraInstructions = "只读分析🚀",
                ),
                SubagentProfile(
                    id = "prof-empty-tools",
                    allowedTools = emptyList(),
                ),
                SubagentProfile(
                    id = "prof-null-tools",
                    approvalMode = ApprovalMode.AUTO,
                    allowedTools = null,
                ),
            ),
            defaultSubagentProfileId = "prof-1",
            steerMode = STEER_IMMEDIATE,
            autoCompress = false,
            injectMemory = false,
            injectProfile = false,
            retryOnFailure = false,
            retryMaxAttempts = 5,
            retryDelaySeconds = 15,
            approvalMode = ApprovalMode.AUTO,
            systemPrompt = longPrompt,
            uiTheme = 1,
            miuixGlass = true,
            paletteMode = 4,
            themeMode = 2,
            keepScreenOn = true,
            imageInput = true,
            allowInsecureTls = true,
            searchEndpoint = "https://search.example.com",
            searchApiKey = "enc1:search-key",
            speakReplies = true,
            voiceInput = true,
            asrModel = "whisper-large-v3",
            asrBaseUrl = "https://asr.example.com/v1",
            asrApiKey = "enc1:asr-key",
            asrPath = "/v2/transcribe",
            showReasoning = false,
            bannerSeconds = 0,
            providers = listOf(
                ProviderConfig(
                    id = "p-oai",
                    name = "主代理",
                    baseUrl = "https://proxy.example.com/v1",
                    apiKey = "enc1:prov-key-1",
                    models = listOf("openai/gpt-5", "deepseek/chat"),
                    enabled = listOf("openai/gpt-5"),
                    temperature = 0.3,
                    topP = 0.8f,
                    maxTokens = 8192,
                    reasoningEffort = "medium",
                    ownSampling = true,
                    aliases = linkedMapOf("openai/gpt-5" to "GPT-5 🚀"),
                    protocol = PROTOCOL_RESPONSES,
                ),
                ProviderConfig(
                    id = "p-ant",
                    name = "Anthropic",
                    baseUrl = "https://api.anthropic.com",
                    apiKey = "enc1:prov-key-2",
                    models = listOf("claude-sonnet"),
                    enabled = listOf("claude-sonnet"),
                    temperature = null,
                    topP = null,
                    maxTokens = null,
                    reasoningEffort = "",
                    ownSampling = false,
                    aliases = emptyMap(),
                    protocol = PROTOCOL_ANTHROPIC,
                ),
            ),
            providersInitialized = true,
            assistants = listOf(
                Assistant(
                    id = "asst-1",
                    name = "架构师",
                    avatar = "🧠",
                    avatarPath = "assistants/asst-1-100.png",
                    description = "系统设计助手",
                    systemPrompt = longPrompt,
                    providerId = "p-oai",
                    model = "openai/gpt-5",
                    temperature = 0.25,
                    disabledTools = listOf("shell_exec", "ui_click"),
                    createdAt = 1_772_400_000_000L,
                ),
                Assistant(
                    id = "asst-default-fields",
                    createdAt = 1_772_400_000_001L,
                ),
            ),
            activeAssistantId = "asst-1",
            rootAvailable = true,
            rootCheckedAt = 1_772_500_000_000L,
            alwaysAllowedTools = listOf("read_file", "list_dir"),
            alwaysDeniedTools = listOf("reboot"),
            autoFollow = false,
            floatingConsole = true,
            consoleWhileRunning = false,
            consoleWidthDp = 360,
            consoleHeightDp = 280,
            fontPreset = FONT_PRESET_SYSTEM,
            fontScale = 3,
            bubbleWidth = 2,
            assistantCard = true,
            flatPadding = 2,
            cornerScale = 2,
            showTimestamps = false,
            edgeLight = false,
            edgeLightInForeground = false,
            uiAutomationPrompt = false,
            uiAutomationPromptInForeground = false,
            typewriter = false,
            onboardingSeen = true,
            expandTools = true,
            expandReasoning = true,
            reasoningHeight = 320,
            preferredCapability = "root",
            compressAtPercent = 65,
            autoProfile = false,
            profileEveryTurns = 12,
            followReasoning = false,
            enterKeySends = false,
            workStepDetail = 2,
        )
    }

    // ─── 1. Schema Reflection / Descriptor Guard ────────────────────────────

    @Test
    fun `schema descriptor guard prevents silent drift across AppSettings and nested types`() {
        val expectedAppSettingsFields = listOf(
            "baseUrl", "apiKey", "model", "temperature", "sendTemperature", "sendTopP",
            "maxTokens", "topP", "reasoningEffort", "protocol", "modelContexts",
            "modelMaxTokens", "requestHeaders", "maxToolRounds", "toolParallel",
            "subagentsEnabled", "subagentParallelism", "subagentModel", "subagentProfiles",
            "defaultSubagentProfileId", "steerMode", "autoCompress", "injectMemory",
            "injectProfile", "retryOnFailure", "retryMaxAttempts", "retryDelaySeconds",
            "approvalMode", "systemPrompt", "uiTheme", "miuixGlass", "paletteMode",
            "themeMode", "keepScreenOn", "imageInput", "allowInsecureTls", "searchEndpoint",
            "searchApiKey", "speakReplies", "voiceInput", "asrModel", "asrBaseUrl",
            "asrApiKey", "asrPath", "showReasoning", "bannerSeconds", "providers",
            "providersInitialized", "assistants", "activeAssistantId", "rootAvailable",
            "rootCheckedAt", "alwaysAllowedTools", "alwaysDeniedTools", "autoFollow",
            "floatingConsole", "consoleWhileRunning", "consoleWidthDp", "consoleHeightDp",
            "fontPreset", "fontScale", "bubbleWidth", "assistantCard", "flatPadding",
            "cornerScale", "showTimestamps", "edgeLight", "edgeLightInForeground",
            "uiAutomationPrompt", "uiAutomationPromptInForeground", "typewriter",
            "onboardingSeen", "expandTools", "expandReasoning", "reasoningHeight",
            "preferredCapability", "compressAtPercent", "autoProfile", "profileEveryTurns",
            "followReasoning", "enterKeySends", "workStepDetail",
        )
        val appDesc = AppSettings.serializer().descriptor
        val actualAppFields = (0 until appDesc.elementsCount).map { appDesc.getElementName(it) }
        assertEquals(
            "AppSettings serialized schema changed — update settings_wire.rs and NativeSettingsWire.kt!",
            expectedAppSettingsFields,
            actualAppFields,
        )
        val instanceFieldCount = AppSettings::class.java.declaredFields.count {
            !Modifier.isStatic(it.modifiers) && !it.isSynthetic
        }
        assertEquals(expectedAppSettingsFields.size, instanceFieldCount)

        val expectedProviderFields = listOf(
            "id", "name", "baseUrl", "apiKey", "models", "enabled", "temperature",
            "topP", "maxTokens", "reasoningEffort", "ownSampling", "aliases", "protocol",
        )
        val provDesc = ProviderConfig.serializer().descriptor
        assertEquals(
            expectedProviderFields,
            (0 until provDesc.elementsCount).map { provDesc.getElementName(it) },
        )

        val expectedAssistantFields = listOf(
            "id", "name", "avatar", "avatarPath", "description", "systemPrompt",
            "providerId", "model", "temperature", "disabledTools", "createdAt",
        )
        val asstDesc = Assistant.serializer().descriptor
        assertEquals(
            expectedAssistantFields,
            (0 until asstDesc.elementsCount).map { asstDesc.getElementName(it) },
        )

        val expectedProfileFields = listOf(
            "id", "name", "assistantId", "model", "approvalMode", "allowedTools",
            "allowedActions", "maxToolRounds", "timeoutSeconds", "extraInstructions",
        )
        val profDesc = SubagentProfile.serializer().descriptor
        assertEquals(
            expectedProfileFields,
            (0 until profDesc.elementsCount).map { profDesc.getElementName(it) },
        )

        val modelSelDesc = SubagentModelSelection.serializer().descriptor
        assertEquals(
            listOf("providerId", "model"),
            (0 until modelSelDesc.elementsCount).map { modelSelDesc.getElementName(it) },
        )

        assertEquals(listOf("AUTO", "ASK", "DENY"), ApprovalMode.entries.map { it.name })
    }

    // ─── 2. DirectByteBuffer / Heap Wire Decode Parity ──────────────────────

    private fun writeUtf16(out: ByteBuffer, value: String) {
        out.putInt(value.length)
        for (ch in value) out.putChar(ch)
    }

    private fun writeStringList(out: ByteBuffer, list: List<String>) {
        out.putInt(list.size)
        for (s in list) writeUtf16(out, s)
    }

    private fun writeStringMap(out: ByteBuffer, map: Map<String, String>) {
        out.putInt(map.size)
        for ((k, v) in map) {
            writeUtf16(out, k)
            writeUtf16(out, v)
        }
    }

    private fun writeStringIntMap(out: ByteBuffer, map: Map<String, Int>) {
        out.putInt(map.size)
        for ((k, v) in map) {
            writeUtf16(out, k)
            out.putInt(v)
        }
    }

    private fun approvalByte(mode: ApprovalMode): Byte = when (mode) {
        ApprovalMode.AUTO -> NativeSettingsWire.APPROVAL_AUTO.toByte()
        ApprovalMode.ASK -> NativeSettingsWire.APPROVAL_ASK.toByte()
        ApprovalMode.DENY -> NativeSettingsWire.APPROVAL_DENY.toByte()
    }

    private fun encodeSettingsWireForTest(s: AppSettings, direct: Boolean): ByteBuffer {
        val defaults = AppSettings()
        var lo = 0L
        var hi = 0L
        if (s.baseUrl != defaults.baseUrl) lo = lo or (1L shl 0)
        if (s.apiKey.isNotEmpty()) lo = lo or (1L shl 1)
        if (s.model.isNotEmpty()) lo = lo or (1L shl 2)
        if (s.temperature.toRawBits() != defaults.temperature.toRawBits()) lo = lo or (1L shl 3)
        if (s.sendTemperature) lo = lo or (1L shl 4)
        if (s.sendTopP) lo = lo or (1L shl 5)
        if (s.maxTokens != 0) lo = lo or (1L shl 6)
        if (s.topP.toRawBits() != defaults.topP.toRawBits()) lo = lo or (1L shl 7)
        if (s.reasoningEffort.isNotEmpty()) lo = lo or (1L shl 8)
        if (s.protocol.isNotEmpty()) lo = lo or (1L shl 9)
        if (s.modelContexts.isNotEmpty()) lo = lo or (1L shl 10)
        if (s.modelMaxTokens.isNotEmpty()) lo = lo or (1L shl 11)
        if (s.requestHeaders.isNotEmpty()) lo = lo or (1L shl 12)
        if (s.maxToolRounds != 0) lo = lo or (1L shl 13)
        if (s.toolParallel != 1) lo = lo or (1L shl 14)
        if (!s.subagentsEnabled) lo = lo or (1L shl 15)
        if (s.subagentParallelism != 2) lo = lo or (1L shl 16)
        if (s.subagentModel != null) lo = lo or (1L shl 17)
        if (s.subagentProfiles.isNotEmpty()) lo = lo or (1L shl 18)
        if (s.defaultSubagentProfileId.isNotEmpty()) lo = lo or (1L shl 19)
        if (s.steerMode != 0) lo = lo or (1L shl 20)
        if (!s.autoCompress) lo = lo or (1L shl 21)
        if (!s.injectMemory) lo = lo or (1L shl 22)
        if (!s.injectProfile) lo = lo or (1L shl 23)
        if (!s.retryOnFailure) lo = lo or (1L shl 24)
        if (s.retryMaxAttempts != 2) lo = lo or (1L shl 25)
        if (s.retryDelaySeconds != 5) lo = lo or (1L shl 26)
        if (s.approvalMode != ApprovalMode.ASK) lo = lo or (1L shl 27)
        if (s.systemPrompt != defaults.systemPrompt) lo = lo or (1L shl 28)
        if (s.uiTheme != 0) lo = lo or (1L shl 29)
        if (s.miuixGlass) lo = lo or (1L shl 30)
        if (s.paletteMode != 2) lo = lo or (1L shl 31)
        if (s.themeMode != 0) lo = lo or (1L shl 32)
        if (s.keepScreenOn) lo = lo or (1L shl 33)
        if (s.imageInput) lo = lo or (1L shl 34)
        if (s.allowInsecureTls) lo = lo or (1L shl 35)
        if (s.searchEndpoint.isNotEmpty()) lo = lo or (1L shl 36)
        if (s.searchApiKey.isNotEmpty()) lo = lo or (1L shl 37)
        if (s.speakReplies) lo = lo or (1L shl 38)
        if (s.voiceInput) lo = lo or (1L shl 39)
        if (s.asrModel.isNotEmpty()) lo = lo or (1L shl 40)
        if (s.asrBaseUrl.isNotEmpty()) lo = lo or (1L shl 41)
        if (s.asrApiKey.isNotEmpty()) lo = lo or (1L shl 42)
        if (s.asrPath != defaults.asrPath) lo = lo or (1L shl 43)
        if (!s.showReasoning) lo = lo or (1L shl 44)
        if (s.bannerSeconds != 10) lo = lo or (1L shl 45)
        if (s.providers.isNotEmpty()) lo = lo or (1L shl 46)
        if (s.providersInitialized) lo = lo or (1L shl 47)
        if (s.assistants.isNotEmpty()) lo = lo or (1L shl 48)
        if (s.activeAssistantId.isNotEmpty()) lo = lo or (1L shl 49)
        if (s.rootAvailable) lo = lo or (1L shl 50)
        if (s.rootCheckedAt != 0L) lo = lo or (1L shl 51)
        if (s.alwaysAllowedTools.isNotEmpty()) lo = lo or (1L shl 52)
        if (s.alwaysDeniedTools.isNotEmpty()) lo = lo or (1L shl 53)
        if (!s.autoFollow) lo = lo or (1L shl 54)
        if (s.floatingConsole) lo = lo or (1L shl 55)
        if (!s.consoleWhileRunning) lo = lo or (1L shl 56)
        if (s.consoleWidthDp != 0) lo = lo or (1L shl 57)
        if (s.consoleHeightDp != 0) lo = lo or (1L shl 58)
        if (s.fontPreset != FONT_PRESET_JAGENT) lo = lo or (1L shl 59)
        if (s.fontScale != 1) lo = lo or (1L shl 60)
        if (s.bubbleWidth != 1) lo = lo or (1L shl 61)
        if (s.assistantCard) lo = lo or (1L shl 62)
        if (s.flatPadding != 0) lo = lo or (1L shl 63)

        if (s.cornerScale != 1) hi = hi or (1L shl 0)
        if (!s.showTimestamps) hi = hi or (1L shl 1)
        if (!s.edgeLight) hi = hi or (1L shl 2)
        if (!s.edgeLightInForeground) hi = hi or (1L shl 3)
        if (!s.uiAutomationPrompt) hi = hi or (1L shl 4)
        if (!s.uiAutomationPromptInForeground) hi = hi or (1L shl 5)
        if (!s.typewriter) hi = hi or (1L shl 6)
        if (s.onboardingSeen) hi = hi or (1L shl 7)
        if (s.expandTools) hi = hi or (1L shl 8)
        if (s.expandReasoning) hi = hi or (1L shl 9)
        if (s.reasoningHeight != 180) hi = hi or (1L shl 10)
        if (s.preferredCapability.isNotEmpty()) hi = hi or (1L shl 11)
        if (s.compressAtPercent != DEFAULT_COMPRESS_AT_PERCENT) hi = hi or (1L shl 12)
        if (!s.autoProfile) hi = hi or (1L shl 13)
        if (s.profileEveryTurns != DEFAULT_PROFILE_EVERY_TURNS) hi = hi or (1L shl 14)
        if (!s.followReasoning) hi = hi or (1L shl 15)
        if (!s.enterKeySends) hi = hi or (1L shl 16)
        if (s.workStepDetail != 1) hi = hi or (1L shl 17)

        val scratch = ByteBuffer.allocate(65_536).order(ByteOrder.LITTLE_ENDIAN)
        scratch.putInt(NativeSettingsWire.MAGIC_SETTINGS)
        scratch.putLong(lo)
        scratch.putLong(hi)
        if ((lo and (1L shl 0)) != 0L) writeUtf16(scratch, s.baseUrl)
        if ((lo and (1L shl 1)) != 0L) writeUtf16(scratch, s.apiKey)
        if ((lo and (1L shl 2)) != 0L) writeUtf16(scratch, s.model)
        if ((lo and (1L shl 3)) != 0L) scratch.putDouble(s.temperature)
        if ((lo and (1L shl 6)) != 0L) scratch.putInt(s.maxTokens)
        if ((lo and (1L shl 7)) != 0L) scratch.putFloat(s.topP)
        if ((lo and (1L shl 8)) != 0L) writeUtf16(scratch, s.reasoningEffort)
        if ((lo and (1L shl 9)) != 0L) writeUtf16(scratch, s.protocol)
        if ((lo and (1L shl 10)) != 0L) writeStringIntMap(scratch, s.modelContexts)
        if ((lo and (1L shl 11)) != 0L) writeStringIntMap(scratch, s.modelMaxTokens)
        if ((lo and (1L shl 12)) != 0L) writeStringMap(scratch, s.requestHeaders)
        if ((lo and (1L shl 13)) != 0L) scratch.putInt(s.maxToolRounds)
        if ((lo and (1L shl 14)) != 0L) scratch.putInt(s.toolParallel)
        if ((lo and (1L shl 16)) != 0L) scratch.putInt(s.subagentParallelism)
        s.subagentModel?.let { sel ->
            writeUtf16(scratch, sel.providerId)
            writeUtf16(scratch, sel.model)
        }
        if ((lo and (1L shl 18)) != 0L) {
            scratch.putInt(s.subagentProfiles.size)
            for (p in s.subagentProfiles) {
                var pf = 0
                if (p.name != "子任务模板") pf = pf or NativeSettingsWire.PROF_BIT_NAME
                if (p.assistantId.isNotEmpty()) pf = pf or NativeSettingsWire.PROF_BIT_ASSISTANT_ID
                if (p.model != null) pf = pf or NativeSettingsWire.PROF_BIT_MODEL
                if (p.approvalMode != null) pf = pf or NativeSettingsWire.PROF_BIT_APPROVAL_MODE
                if (p.allowedTools != null) pf = pf or NativeSettingsWire.PROF_BIT_ALLOWED_TOOLS
                if (p.allowedActions.isNotEmpty()) pf = pf or NativeSettingsWire.PROF_BIT_ALLOWED_ACTIONS
                if (p.maxToolRounds != null) pf = pf or NativeSettingsWire.PROF_BIT_MAX_TOOL_ROUNDS
                if (p.timeoutSeconds != 0) pf = pf or NativeSettingsWire.PROF_BIT_TIMEOUT_SECONDS
                if (p.extraInstructions.isNotEmpty()) pf = pf or NativeSettingsWire.PROF_BIT_EXTRA_INSTRUCTIONS
                scratch.putShort(pf.toShort())
                writeUtf16(scratch, p.id)
                if ((pf and NativeSettingsWire.PROF_BIT_NAME) != 0) writeUtf16(scratch, p.name)
                if ((pf and NativeSettingsWire.PROF_BIT_ASSISTANT_ID) != 0) writeUtf16(scratch, p.assistantId)
                p.model?.let { m ->
                    writeUtf16(scratch, m.providerId)
                    writeUtf16(scratch, m.model)
                }
                p.approvalMode?.let { scratch.put(approvalByte(it)) }
                p.allowedTools?.let { writeStringList(scratch, it) }
                if ((pf and NativeSettingsWire.PROF_BIT_ALLOWED_ACTIONS) != 0) {
                    scratch.putInt(p.allowedActions.size)
                    for ((k, v) in p.allowedActions) {
                        writeUtf16(scratch, k)
                        writeStringList(scratch, v)
                    }
                }
                p.maxToolRounds?.let { scratch.putInt(it) }
                if ((pf and NativeSettingsWire.PROF_BIT_TIMEOUT_SECONDS) != 0) scratch.putInt(p.timeoutSeconds)
                if ((pf and NativeSettingsWire.PROF_BIT_EXTRA_INSTRUCTIONS) != 0) writeUtf16(scratch, p.extraInstructions)
            }
        }
        if ((lo and (1L shl 19)) != 0L) writeUtf16(scratch, s.defaultSubagentProfileId)
        if ((lo and (1L shl 20)) != 0L) scratch.putInt(s.steerMode)
        if ((lo and (1L shl 25)) != 0L) scratch.putInt(s.retryMaxAttempts)
        if ((lo and (1L shl 26)) != 0L) scratch.putInt(s.retryDelaySeconds)
        if ((lo and (1L shl 27)) != 0L) scratch.put(approvalByte(s.approvalMode))
        if ((lo and (1L shl 28)) != 0L) writeUtf16(scratch, s.systemPrompt)
        if ((lo and (1L shl 29)) != 0L) scratch.putInt(s.uiTheme)
        if ((lo and (1L shl 31)) != 0L) scratch.putInt(s.paletteMode)
        if ((lo and (1L shl 32)) != 0L) scratch.putInt(s.themeMode)
        if ((lo and (1L shl 36)) != 0L) writeUtf16(scratch, s.searchEndpoint)
        if ((lo and (1L shl 37)) != 0L) writeUtf16(scratch, s.searchApiKey)
        if ((lo and (1L shl 40)) != 0L) writeUtf16(scratch, s.asrModel)
        if ((lo and (1L shl 41)) != 0L) writeUtf16(scratch, s.asrBaseUrl)
        if ((lo and (1L shl 42)) != 0L) writeUtf16(scratch, s.asrApiKey)
        if ((lo and (1L shl 43)) != 0L) writeUtf16(scratch, s.asrPath)
        if ((lo and (1L shl 45)) != 0L) scratch.putInt(s.bannerSeconds)
        if ((lo and (1L shl 46)) != 0L) {
            scratch.putInt(s.providers.size)
            for (p in s.providers) {
                var pf = 0
                if (p.name.isNotEmpty()) pf = pf or NativeSettingsWire.PROV_BIT_NAME
                if (p.baseUrl.isNotEmpty()) pf = pf or NativeSettingsWire.PROV_BIT_BASE_URL
                if (p.apiKey.isNotEmpty()) pf = pf or NativeSettingsWire.PROV_BIT_API_KEY
                if (p.models.isNotEmpty()) pf = pf or NativeSettingsWire.PROV_BIT_MODELS
                if (p.enabled.isNotEmpty()) pf = pf or NativeSettingsWire.PROV_BIT_ENABLED
                if (p.temperature != null) pf = pf or NativeSettingsWire.PROV_BIT_TEMPERATURE
                if (p.topP != null) pf = pf or NativeSettingsWire.PROV_BIT_TOP_P
                if (p.maxTokens != null) pf = pf or NativeSettingsWire.PROV_BIT_MAX_TOKENS
                if (p.reasoningEffort != null) pf = pf or NativeSettingsWire.PROV_BIT_REASONING_EFFORT
                if (p.ownSampling) pf = pf or NativeSettingsWire.PROV_BIT_OWN_SAMPLING
                if (p.aliases.isNotEmpty()) pf = pf or NativeSettingsWire.PROV_BIT_ALIASES
                if (p.protocol.isNotEmpty()) pf = pf or NativeSettingsWire.PROV_BIT_PROTOCOL
                scratch.putShort(pf.toShort())
                writeUtf16(scratch, p.id)
                if ((pf and NativeSettingsWire.PROV_BIT_NAME) != 0) writeUtf16(scratch, p.name)
                if ((pf and NativeSettingsWire.PROV_BIT_BASE_URL) != 0) writeUtf16(scratch, p.baseUrl)
                if ((pf and NativeSettingsWire.PROV_BIT_API_KEY) != 0) writeUtf16(scratch, p.apiKey)
                if ((pf and NativeSettingsWire.PROV_BIT_MODELS) != 0) writeStringList(scratch, p.models)
                if ((pf and NativeSettingsWire.PROV_BIT_ENABLED) != 0) writeStringList(scratch, p.enabled)
                p.temperature?.let { scratch.putDouble(it) }
                p.topP?.let { scratch.putFloat(it) }
                p.maxTokens?.let { scratch.putInt(it) }
                p.reasoningEffort?.let { writeUtf16(scratch, it) }
                if ((pf and NativeSettingsWire.PROV_BIT_ALIASES) != 0) writeStringMap(scratch, p.aliases)
                if ((pf and NativeSettingsWire.PROV_BIT_PROTOCOL) != 0) writeUtf16(scratch, p.protocol)
            }
        }
        if ((lo and (1L shl 48)) != 0L) {
            scratch.putInt(s.assistants.size)
            for (a in s.assistants) {
                var af = 0
                if (a.name != "新助手") af = af or NativeSettingsWire.ASST_BIT_NAME
                if (a.avatar.isNotEmpty()) af = af or NativeSettingsWire.ASST_BIT_AVATAR
                if (a.avatarPath.isNotEmpty()) af = af or NativeSettingsWire.ASST_BIT_AVATAR_PATH
                if (a.description.isNotEmpty()) af = af or NativeSettingsWire.ASST_BIT_DESCRIPTION
                if (a.systemPrompt.isNotEmpty()) af = af or NativeSettingsWire.ASST_BIT_SYSTEM_PROMPT
                if (a.providerId.isNotEmpty()) af = af or NativeSettingsWire.ASST_BIT_PROVIDER_ID
                if (a.model.isNotEmpty()) af = af or NativeSettingsWire.ASST_BIT_MODEL
                if (a.temperature != null) af = af or NativeSettingsWire.ASST_BIT_TEMPERATURE
                if (a.disabledTools.isNotEmpty()) af = af or NativeSettingsWire.ASST_BIT_DISABLED_TOOLS
                scratch.putShort(af.toShort())
                writeUtf16(scratch, a.id)
                scratch.putLong(a.createdAt)
                if ((af and NativeSettingsWire.ASST_BIT_NAME) != 0) writeUtf16(scratch, a.name)
                if ((af and NativeSettingsWire.ASST_BIT_AVATAR) != 0) writeUtf16(scratch, a.avatar)
                if ((af and NativeSettingsWire.ASST_BIT_AVATAR_PATH) != 0) writeUtf16(scratch, a.avatarPath)
                if ((af and NativeSettingsWire.ASST_BIT_DESCRIPTION) != 0) writeUtf16(scratch, a.description)
                if ((af and NativeSettingsWire.ASST_BIT_SYSTEM_PROMPT) != 0) writeUtf16(scratch, a.systemPrompt)
                if ((af and NativeSettingsWire.ASST_BIT_PROVIDER_ID) != 0) writeUtf16(scratch, a.providerId)
                if ((af and NativeSettingsWire.ASST_BIT_MODEL) != 0) writeUtf16(scratch, a.model)
                a.temperature?.let { scratch.putDouble(it) }
                if ((af and NativeSettingsWire.ASST_BIT_DISABLED_TOOLS) != 0) writeStringList(scratch, a.disabledTools)
            }
        }
        if ((lo and (1L shl 49)) != 0L) writeUtf16(scratch, s.activeAssistantId)
        if ((lo and (1L shl 51)) != 0L) scratch.putLong(s.rootCheckedAt)
        if ((lo and (1L shl 52)) != 0L) writeStringList(scratch, s.alwaysAllowedTools)
        if ((lo and (1L shl 53)) != 0L) writeStringList(scratch, s.alwaysDeniedTools)
        if ((lo and (1L shl 57)) != 0L) scratch.putInt(s.consoleWidthDp)
        if ((lo and (1L shl 58)) != 0L) scratch.putInt(s.consoleHeightDp)
        if ((lo and (1L shl 59)) != 0L) scratch.putInt(s.fontPreset)
        if ((lo and (1L shl 60)) != 0L) scratch.putInt(s.fontScale)
        if ((lo and (1L shl 61)) != 0L) scratch.putInt(s.bubbleWidth)
        if ((lo and (1L shl 63)) != 0L) scratch.putInt(s.flatPadding)

        if ((hi and (1L shl 0)) != 0L) scratch.putInt(s.cornerScale)
        if ((hi and (1L shl 10)) != 0L) scratch.putInt(s.reasoningHeight)
        if ((hi and (1L shl 11)) != 0L) writeUtf16(scratch, s.preferredCapability)
        if ((hi and (1L shl 12)) != 0L) scratch.putInt(s.compressAtPercent)
        if ((hi and (1L shl 14)) != 0L) scratch.putInt(s.profileEveryTurns)
        if ((hi and (1L shl 17)) != 0L) scratch.putInt(s.workStepDetail)

        scratch.flip()
        val len = scratch.remaining()
        val out = if (direct) ByteBuffer.allocateDirect(len) else ByteBuffer.allocate(len)
        out.order(ByteOrder.LITTLE_ENDIAN)
        out.put(scratch)
        out.flip()
        return out
    }

    @Test
    fun `DirectByteBuffer and heap wire decode preserve all 82 fields defaults and nested types`() {
        val cases = listOf(
            AppSettings(),
            AppSettings(workStepDetail = 0),
            buildFullNonDefaultSettings(),
            AppSettings(temperature = -0.0, topP = -0.0f, approvalMode = ApprovalMode.DENY),
        )
        for (direct in listOf(true, false)) {
            for (expected in cases) {
                val sink = NativeSettingsBufferSink(NativeSettingsWire::decodeSettingsBuffer)
                sink.accept(encodeSettingsWireForTest(expected, direct).order(ByteOrder.BIG_ENDIAN))
                assertEquals(expected, sink.result)
                assertEquals(expected.temperature.toRawBits(), sink.result!!.temperature.toRawBits())
                assertEquals(expected.topP.toRawBits(), sink.result!!.topP.toRawBits())
            }
        }
    }

    @Test
    fun `wire decoder rejects bad magic trailing bytes unknown bits and non-finite floats`() {
        val validDefault = encodeSettingsWireForTest(AppSettings(), direct = false)
        assertEquals(20, validDefault.remaining())
        val raw = ByteArray(20).also { validDefault.get(it) }

        assertThrows(IOException::class.java) {
            NativeSettingsWire.decodeSettingsBuffer(
                ByteBuffer.wrap(raw + byteArrayOf(0)).order(ByteOrder.LITTLE_ENDIAN),
            )
        }
        val badMagic = raw.copyOf().apply { this[0] = 0 }
        assertThrows(IOException::class.java) {
            NativeSettingsWire.decodeSettingsBuffer(
                ByteBuffer.wrap(badMagic).order(ByteOrder.LITTLE_ENDIAN),
            )
        }
        // Unknown present_hi bit (bit 20)
        val badHi = ByteBuffer.allocate(20).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(NativeSettingsWire.MAGIC_SETTINGS)
            .putLong(0L)
            .putLong(1L shl 20)
            .apply { flip() }
        assertThrows(IOException::class.java) {
            NativeSettingsWire.decodeSettingsBuffer(badHi)
        }
        // Invalid ApprovalMode code (3)
        val badMode = ByteBuffer.allocate(21).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(NativeSettingsWire.MAGIC_SETTINGS)
            .putLong(1L shl 27)
            .putLong(0L)
            .put(3.toByte())
            .apply { flip() }
        assertThrows(IOException::class.java) {
            NativeSettingsWire.decodeSettingsBuffer(badMode)
        }
        // NaN temperature
        val nanTemp = ByteBuffer.allocate(28).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(NativeSettingsWire.MAGIC_SETTINGS)
            .putLong(1L shl 3)
            .putLong(0L)
            .putDouble(Double.NaN)
            .apply { flip() }
        assertThrows(IOException::class.java) {
            NativeSettingsWire.decodeSettingsBuffer(nanTemp)
        }
    }

    // ─── 3. Flat Encode Packer Parity & Non-Finite Rejection ────────────────

    @Test
    fun `flat encoder packer produces exact layouts and rejects non-finite floats`() {
        val defaultPacked = checkNotNull(NativeSettingsWire.packSettingsEncode(AppSettings()))
        assertEquals(32, defaultPacked.ints.size)
        assertEquals(1, defaultPacked.ints[31])
        assertEquals(1, defaultPacked.longs.size)
        assertEquals(17, defaultPacked.strings.size)
        assertEquals("0.6", defaultPacked.strings[3])
        assertEquals("1.0", defaultPacked.strings[4])

        val full = buildFullNonDefaultSettings()
        val fullPacked = checkNotNull(NativeSettingsWire.packSettingsEncode(full))
        assertEquals(2, fullPacked.ints[31])
        assertEquals(1 + full.assistants.size, fullPacked.longs.size)
        assertEquals(full.rootCheckedAt, fullPacked.longs[0])
        assertEquals(full.assistants[0].createdAt, fullPacked.longs[1])

        assertNull(NativeSettingsWire.packSettingsEncode(AppSettings(temperature = Double.NaN)))
        assertNull(NativeSettingsWire.packSettingsEncode(AppSettings(temperature = Double.POSITIVE_INFINITY)))
        assertNull(NativeSettingsWire.packSettingsEncode(AppSettings(topP = Float.NaN)))
        assertNull(NativeSettingsWire.packSettingsEncode(AppSettings(topP = Float.NEGATIVE_INFINITY)))
        assertNull(
            NativeSettingsWire.packSettingsEncode(
                AppSettings(providers = listOf(ProviderConfig(id = "p", temperature = Double.NaN))),
            ),
        )
        assertNull(
            NativeSettingsWire.packSettingsEncode(
                AppSettings(providers = listOf(ProviderConfig(id = "p", topP = Float.POSITIVE_INFINITY))),
            ),
        )
        assertNull(
            NativeSettingsWire.packSettingsEncode(
                AppSettings(assistants = listOf(Assistant(id = "a", temperature = Double.NEGATIVE_INFINITY))),
            ),
        )
    }

    // ─── 4. SettingsRepository, Coercion & Secret Migration Parity ──────────

    @Test
    fun `SettingsRepository preserves coerceInputValues dynamic defaults and full non-default roundtrip`() = runBlocking {
        val ds = newDataStore("settings_full.preferences_pb")
        val repo = SettingsRepository(ds)
        val full = buildFullNonDefaultSettings()
        assertTrue(repo.save(full))
        val reloaded = SettingsRepository(ds).current()
        assertEquals(full, reloaded)

        // Coerce unknown enum & null non-nullable, and populate missing Assistant.createdAt
        val key = stringPreferencesKey("settings_json")
        val beforeMs = System.currentTimeMillis()
        ds.edit { prefs ->
            prefs[key] = """
                {
                  "approvalMode": "FUTURE_MODE",
                  "baseUrl": null,
                  "themeMode": 2,
                  "assistants": [{"id": "a-no-ts", "name": "LegacyBot"}]
                }
            """.trimIndent()
        }
        val coerced = SettingsRepository(ds).current()
        assertEquals(ApprovalMode.ASK, coerced.approvalMode)
        assertEquals("https://api.deepseek.com/v1", coerced.baseUrl)
        assertEquals(2, coerced.themeMode)
        assertEquals(1, coerced.assistants.size)
        assertEquals("LegacyBot", coerced.assistants[0].name)
        assertTrue(coerced.assistants[0].createdAt >= beforeMs)
    }

    @Test
    fun `hasPlainSecret matches Kotlin semantics across all secret slots and edge cases`() {
        assertFalse(hasPlainSecret("{}"))
        assertFalse(hasPlainSecret("{broken"))
        assertFalse(hasPlainSecret("""{"apiKey":"   \t\n\u3000","searchApiKey":"","asrApiKey":"enc1:"}"""))
        assertFalse(
            hasPlainSecret(
                """{"apiKey":"enc1:a","searchApiKey":"enc1:b","asrApiKey":"enc1:c","requestHeaders":{"X":"enc1:d"},"providers":[{"id":"p1","apiKey":"enc1:e"}]}""",
            ),
        )
        assertTrue(hasPlainSecret("""{"apiKey":"plain"}"""))
        assertTrue(hasPlainSecret("""{"searchApiKey":"plain"}"""))
        assertTrue(hasPlainSecret("""{"asrApiKey":"plain"}"""))
        assertTrue(hasPlainSecret("""{"requestHeaders":{"Authorization":"Bearer tok"}}"""))
        assertTrue(hasPlainSecret("""{"providers":[{"id":"p1","apiKey":"plain"}]}"""))
        assertTrue(hasPlainSecret("""{"apiKey":" enc1:leading-space"}"""))
        // Malformed sibling field fails decodeCoreObject -> false
        assertFalse(hasPlainSecret("""{"apiKey":"plain","themeMode":"not-an-int"}"""))
        // Unknown enum coerced by coerceInputValues -> true
        assertTrue(hasPlainSecret("""{"apiKey":"plain","approvalMode":"FUTURE"}"""))
    }

    // ─── 5. Native Library Byte-for-Byte Parity (when .so is loaded) ────────

    @Test
    fun `native encode decode and hasPlainSecret match kotlinx serialization byte-for-byte when loaded`() {
        assumeTrue("Native library is unavailable on host JVM", NativeCore.available)

        val cases = listOf(
            AppSettings(),
            buildFullNonDefaultSettings(),
            AppSettings(
                temperature = -0.0,
                topP = 1.0e-5f,
                providers = listOf(ProviderConfig(id = "sci", temperature = 1.0e8, topP = 0.33333334f)),
            ),
        )
        for (expected in cases) {
            val kotlinEncoded = settingsJson.encodeToString(AppSettings.serializer(), expected)
            val nativeEncoded = NativeSettingsWire.encode(expected)
            assertNotNull(nativeEncoded)
            assertEquals(kotlinEncoded, nativeEncoded)

            val decoded = NativeSettingsWire.decode(nativeEncoded!!)
            assertTrue(decoded is NativeSettingsWire.DecodeResult.Loaded)
            assertEquals(expected, (decoded as NativeSettingsWire.DecodeResult.Loaded).value)
        }

        assertEquals(false, NativeSettingsWire.hasPlainSecret("{}"))
        assertEquals(true, NativeSettingsWire.hasPlainSecret("""{"apiKey":"plain"}"""))
        assertEquals(true, NativeSettingsWire.hasPlainSecret("""{"asrApiKey":"plain"}"""))
        assertEquals(null, NativeSettingsWire.hasPlainSecret("""{"apiKey":"plain","themeMode":"bad"}"""))
        assertTrue(NativeSettingsWire.decode("""{"approvalMode":"FUTURE"}""") is NativeSettingsWire.DecodeResult.Fallback)
        assertTrue(
            NativeSettingsWire.decode("""{"assistants":[{"id":"a1"}]}""") is NativeSettingsWire.DecodeResult.Fallback,
        )
    }
}
