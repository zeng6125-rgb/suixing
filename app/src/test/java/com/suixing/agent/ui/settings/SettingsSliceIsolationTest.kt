package com.suixing.agent.ui.settings

import com.suixing.agent.data.AppSettings
import com.suixing.agent.data.ApprovalMode
import com.suixing.agent.data.ProviderConfig
import com.suixing.agent.data.SubagentModelSelection
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

class SettingsSliceIsolationTest {

    @Test
    fun `appearance slice ignores unrelated settings updates`() {
        val base = AppSettings()
        val unrelated = base.copy(
            maxToolRounds = 25,
            searchEndpoint = "https://search.example/v1",
            autoProfile = true,
            subagentsEnabled = false,
        )
        assertEquals(base.toAppearanceSettingsSlice(), unrelated.toAppearanceSettingsSlice())
        assertNotEquals(base.toAppearanceSettingsSlice(), base.copy(fontScale = 3).toAppearanceSettingsSlice())
    }

    @Test
    fun `conversation slice ignores unrelated settings updates`() {
        val base = AppSettings()
        val unrelated = base.copy(
            themeMode = 2,
            fontScale = 3,
            searchApiKey = "secret",
            asrModel = "whisper-large",
        )
        assertEquals(base.toConversationSettingsSlice(), unrelated.toConversationSettingsSlice())
        assertNotEquals(
            base.toConversationSettingsSlice(),
            base.copy(approvalMode = ApprovalMode.DENY).toConversationSettingsSlice(),
        )
    }

    @Test
    fun `network voice slice ignores unrelated settings updates`() {
        val base = AppSettings()
        val unrelated = base.copy(
            themeMode = 1,
            autoCompress = false,
            subagentParallelism = 3,
        )
        assertEquals(base.toNetworkVoiceSettingsSlice(), unrelated.toNetworkVoiceSettingsSlice())
        assertNotEquals(
            base.toNetworkVoiceSettingsSlice(),
            base.copy(speakReplies = true).toNetworkVoiceSettingsSlice(),
        )
    }

    @Test
    fun `profile slice ignores unrelated settings updates`() {
        val base = AppSettings()
        val unrelated = base.copy(
            themeMode = 2,
            searchEndpoint = "https://example.com",
            maxToolRounds = 12,
        )
        assertEquals(base.toProfileSettingsSlice(), unrelated.toProfileSettingsSlice())
        assertNotEquals(
            base.toProfileSettingsSlice(),
            base.copy(autoProfile = !base.autoProfile).toProfileSettingsSlice(),
        )
        assertNotEquals(
            base.toProfileSettingsSlice(),
            base.copy(profileEveryTurns = base.profileTurnThreshold + 2).toProfileSettingsSlice(),
        )
    }

    @Test
    fun `subagent slice ignores unrelated settings updates`() {
        val base = AppSettings()
        val unrelated = base.copy(
            themeMode = 2,
            fontScale = 2,
            speakReplies = true,
            autoCompress = false,
        )
        assertEquals(base.toSubagentSettingsSlice(), unrelated.toSubagentSettingsSlice())
        assertNotEquals(
            base.toSubagentSettingsSlice(),
            base.copy(subagentModel = SubagentModelSelection("p1", "m1")).toSubagentSettingsSlice(),
        )
    }

    @Test
    fun `settings status model label tracks active provider and ignores unrelated settings`() {
        val unconfigured = AppSettings()
        assertEquals("模型：还没配置接口与密钥", formatSettingsStatusModelLabel(unconfigured))
        assertEquals(
            formatSettingsStatusModelLabel(unconfigured),
            formatSettingsStatusModelLabel(unconfigured.copy(themeMode = 2, fontScale = 3)),
        )

        val provider = ProviderConfig(
            id = "p1",
            name = "DeepSeek",
            baseUrl = "https://api.deepseek.com/v1",
            apiKey = "sk-test",
            enabled = listOf("deepseek-chat"),
        )
        val configured = AppSettings(
            baseUrl = provider.baseUrl,
            apiKey = provider.apiKey,
            model = "deepseek-chat",
            providers = listOf(provider),
        )
        assertEquals("模型：deepseek-chat（DeepSeek）", formatSettingsStatusModelLabel(configured))
        assertEquals(
            formatSettingsStatusModelLabel(configured),
            formatSettingsStatusModelLabel(configured.copy(autoFollow = false, typewriter = false)),
        )
    }

    @Test
    fun `parseRequestHeaders and formatRequestHeaders handle edge cases cleanly`() {
        assertEquals(emptyMap<String, String>(), parseRequestHeaders(""))
        assertEquals(emptyMap<String, String>(), parseRequestHeaders("   \n  "))

        val parsed = parseRequestHeaders(
            "X-Trace: abc:123\r\n" +
                "  Authorization :  Bearer tok \n" +
                ":missing-name\n" +
                "no-colon-line\n" +
                "   :   \n" +
                "X-Empty-Val:\n",
        )
        assertEquals(
            mapOf(
                "X-Trace" to "abc:123",
                "Authorization" to "Bearer tok",
                "X-Empty-Val" to "",
            ),
            parsed,
        )
        assertEquals(
            "X-Trace: abc:123\nAuthorization: Bearer tok\nX-Empty-Val: ",
            formatRequestHeaders(parsed),
        )
    }
}
