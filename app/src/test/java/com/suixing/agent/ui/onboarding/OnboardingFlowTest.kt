package com.suixing.agent.ui.onboarding

import com.suixing.agent.data.AppSettings
import com.suixing.agent.data.FONT_PRESET_JAGENT
import com.suixing.agent.data.FONT_PRESET_SYSTEM
import com.suixing.agent.data.PROTOCOL_ANTHROPIC
import com.suixing.agent.data.PROTOCOL_OPENAI
import com.suixing.agent.data.ProviderConfig
import com.suixing.agent.ui.components.providerMonogram
import com.suixing.agent.ui.components.resolveCustomProviderAccent
import com.suixing.agent.ui.components.resolveProviderBrand
import com.suixing.agent.ui.components.resolveProviderBrandOrNull
import com.suixing.agent.ui.theme.AppearancePalette
import com.suixing.agent.ui.theme.UI_THEME_DEFAULT
import com.suixing.agent.ui.theme.UI_THEME_MIUIX
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OnboardingFlowTest {

    @Test
    fun `onboarding steps follow expected six-step order and clamp at boundaries`() {
        assertEquals(
            listOf(
                OnboardingStep.WELCOME,
                OnboardingStep.APPEARANCE,
                OnboardingStep.PROVIDER,
                OnboardingStep.MODEL,
                OnboardingStep.PERMISSION,
                OnboardingStep.READY,
            ),
            OnboardingStep.entries,
        )

        var step = OnboardingStep.WELCOME
        assertEquals(OnboardingStep.WELCOME, step.previous())
        val visited = mutableListOf(step)
        while (step != OnboardingStep.READY) {
            step = step.next()
            visited += step
        }
        assertEquals(OnboardingStep.entries, visited)
        assertEquals(OnboardingStep.READY, step.next())
    }

    @Test
    fun `formatAppearanceSummary and formatTypographySummary reflect theme, glass, mode, and typography`() {
        val defaultSettings = AppSettings(
            uiTheme = UI_THEME_DEFAULT,
            miuixGlass = false,
            themeMode = 0,
            paletteMode = AppearancePalette.CLAUDE.id,
            fontPreset = FONT_PRESET_JAGENT,
            fontScale = 1,
            cornerScale = 1,
            assistantCard = true,
        )
        assertEquals("Material 3 · JAgent 配色 · 跟随系统", formatAppearanceSummary(defaultSettings, glassSupported = true))
        assertEquals("JAgent 字体 · 标准字号 · 标准圆角 · 卡片回复", formatTypographySummary(defaultSettings))

        val miuixGlassSettings = defaultSettings.copy(
            uiTheme = UI_THEME_MIUIX,
            miuixGlass = true,
            themeMode = 2,
            paletteMode = AppearancePalette.MIUIX.id,
            fontPreset = FONT_PRESET_SYSTEM,
            fontScale = 2,
            cornerScale = 2,
            assistantCard = false,
        )
        assertEquals("MIUIX（玻璃） · MIUIX 默认 · 深色", formatAppearanceSummary(miuixGlassSettings, glassSupported = true))
        assertEquals("MIUIX · MIUIX 默认 · 深色", formatAppearanceSummary(miuixGlassSettings, glassSupported = false))
        assertEquals("系统字体 · 大字号 · 圆润圆角 · 扁平回复", formatTypographySummary(miuixGlassSettings))

        val wallpaperCompact = defaultSettings.copy(
            paletteMode = AppearancePalette.WALLPAPER.id,
            themeMode = 1,
            fontScale = 0,
            cornerScale = 0,
        )
        assertEquals("Material 3 · 跟随壁纸 · 浅色", formatAppearanceSummary(wallpaperCompact, glassSupported = false))
        assertEquals("JAgent 字体 · 小字号 · 方正圆角 · 卡片回复", formatTypographySummary(wallpaperCompact))
    }

    @Test
    fun `applyPreset clears apiKey on endpoint switch and preserves custom url or model when expected`() {
        val deepseek = PROVIDER_PRESETS.first { it.id == "deepseek" }
        val anthropic = PROVIDER_PRESETS.first { it.id == "anthropic" }
        val custom = PROVIDER_PRESETS.first { it.id == "openai-compatible" }

        val seeded = OnboardingDraft(
            presetId = "deepseek",
            presetName = "DeepSeek",
            baseUrl = "https://api.deepseek.com/v1",
            apiKey = "sk-ds-secret",
            model = "custom-ds-model",
            protocol = PROTOCOL_OPENAI,
            touched = false,
        )

        // Same endpoint + non-blank apiKey preserves custom model & existing apiKey
        val reselectedSame = seeded.applyPreset(deepseek)
        assertEquals("sk-ds-secret", reselectedSame.apiKey)
        assertEquals("custom-ds-model", reselectedSame.model)
        assertTrue(reselectedSame.touched)

        // Switching to a different endpoint clears apiKey and applies target protocol + model
        val switched = reselectedSame.applyPreset(anthropic)
        assertEquals("anthropic", switched.presetId)
        assertEquals(anthropic.baseUrl, switched.baseUrl)
        assertEquals("", switched.apiKey)
        assertEquals(anthropic.model, switched.model)
        assertEquals(PROTOCOL_ANTHROPIC, switched.protocol)
        assertTrue(switched.touched)

        // Picking custom (blank baseUrl) preserves typed baseUrl and protocol
        val withCustomUrl = switched.copy(baseUrl = "https://relay.example.com/v1", protocol = PROTOCOL_ANTHROPIC)
        val pickedCustom = withCustomUrl.applyPreset(custom)
        assertEquals("https://relay.example.com/v1", pickedCustom.baseUrl)
        assertEquals(PROTOCOL_ANTHROPIC, pickedCustom.protocol)
        assertEquals("", pickedCustom.apiKey)
    }

    @Test
    fun `mergeOnboarding preserves endpoint on blank url, deduplicates matching endpoint, and retains prior providers`() {
        val dsProvider = ProviderConfig(
            id = "onb-deepseek",
            name = "DeepSeek",
            baseUrl = "https://api.deepseek.com/v1",
            apiKey = "sk-ds",
            models = listOf("deepseek-chat", "deepseek-reasoner"),
            enabled = listOf("deepseek-chat", "deepseek-reasoner"),
        )
        val stored = AppSettings(
            baseUrl = dsProvider.baseUrl,
            apiKey = dsProvider.apiKey,
            model = "deepseek-chat",
            providers = listOf(dsProvider),
        )

        // Blank baseUrl leaves live endpoint & key untouched and only updates reasoningEffort
        val blankMerged = stored.mergeOnboarding(
            OnboardingDraft(baseUrl = "", apiKey = "", model = "", reasoningEffort = "high", touched = true),
        )
        assertEquals("https://api.deepseek.com/v1", blankMerged.baseUrl)
        assertEquals("sk-ds", blankMerged.apiKey)
        assertEquals("deepseek-chat", blankMerged.model)
        assertEquals("high", blankMerged.reasoningEffort)

        // Matching endpoint updates in place without removing previously enabled models
        val updatedSame = stored.mergeOnboarding(
            OnboardingDraft(
                presetId = "deepseek",
                presetName = "DeepSeek",
                baseUrl = "https://api.deepseek.com/v1/",
                apiKey = "sk-ds-new",
                model = "deepseek-v3",
                touched = true,
            ),
        )
        assertEquals(1, updatedSame.providers.size)
        assertEquals("onb-deepseek", updatedSame.providers.single().id)
        assertEquals(
            listOf("deepseek-chat", "deepseek-reasoner", "deepseek-v3"),
            updatedSame.providers.single().enabled,
        )

        // Different endpoint keeps old provider and adds new provider
        val addedNew = stored.mergeOnboarding(
            OnboardingDraft(
                presetId = "moonshot",
                presetName = "月之暗面 Kimi",
                baseUrl = "https://api.moonshot.cn/v1",
                apiKey = "sk-kimi",
                model = "kimi-k3",
                touched = true,
            ),
        )
        assertEquals(2, addedNew.providers.size)
        assertTrue(addedNew.providers.any { it.id == "onb-deepseek" && it.apiKey == "sk-ds" })
        assertTrue(addedNew.providers.any { it.id == "onb-moonshot" && it.apiKey == "sk-kimi" })
    }

    @Test
    fun `onboardingStaggerDelayMs clamps negatives and caps at 220ms`() {
        assertEquals(0L, onboardingStaggerDelayMs(-3))
        assertEquals(0L, onboardingStaggerDelayMs(0))
        assertEquals(45L, onboardingStaggerDelayMs(1))
        assertEquals(90L, onboardingStaggerDelayMs(2))
        assertEquals(220L, onboardingStaggerDelayMs(5))
        assertEquals(220L, onboardingStaggerDelayMs(10))
    }

    @Test
    fun `resolveProviderBrand assigns distinct icons to all presets and matches endpoints`() {
        val resolvedFromPresets = PROVIDER_PRESETS.map { resolveProviderBrand(it.id, it.baseUrl) }
        assertEquals(PROVIDER_PRESETS.size, resolvedFromPresets.map { it.iconRes }.toSet().size)
        assertTrue(resolvedFromPresets.all { it.subtitleTag.isNotBlank() })

        assertEquals("deepseek", resolveProviderBrand("", "https://api.deepseek.com/v1").id)
        assertEquals("zhipu", resolveProviderBrand("", "https://open.bigmodel.cn/api/paas/v4").id)
        assertEquals("moonshot", resolveProviderBrand("", "https://api.moonshot.cn/v1").id)
        assertEquals("dashscope", resolveProviderBrand("", "https://dashscope.aliyuncs.com/compatible-mode/v1").id)
        assertEquals("siliconflow", resolveProviderBrand("", "https://api.siliconflow.cn/v1").id)
        assertEquals("anthropic", resolveProviderBrand("", "https://api.anthropic.com/v1").id)
        assertEquals("ollama", resolveProviderBrand("", "http://192.168.1.10:11434/v1").id)
        assertEquals("openai-compatible", resolveProviderBrand("", "https://my-relay.example.com/v1").id)
    }

    @Test
    fun `resolveProviderBrandOrNull recognizes vendor names while returning null for unbadged endpoints`() {
        assertEquals("deepseek", resolveProviderBrandOrNull("深度求索 DeepSeek", "")?.id)
        assertEquals("zhipu", resolveProviderBrandOrNull("智谱 GLM", "")?.id)
        assertEquals("moonshot", resolveProviderBrandOrNull("月之暗面 Kimi", "")?.id)
        assertEquals("dashscope", resolveProviderBrandOrNull("通义千问", "")?.id)
        assertEquals("siliconflow", resolveProviderBrandOrNull("硅基流动", "")?.id)
        assertEquals("anthropic", resolveProviderBrandOrNull("Anthropic", "")?.id)
        assertEquals("openai-compatible", resolveProviderBrandOrNull("openai-responses", "")?.id)
        assertEquals("ollama", resolveProviderBrandOrNull("本地 Ollama", "")?.id)

        assertNull(resolveProviderBrandOrNull("OpenRouter", "https://openrouter.ai/api/v1"))
        assertNull(resolveProviderBrandOrNull("自定义网关", "https://my-relay.example.com/v1"))
        assertNull(resolveProviderBrandOrNull("", ""))
    }

    @Test
    fun `providerMonogram formats known unbadged vendors and custom initials cleanly`() {
        assertEquals("OR", providerMonogram("OpenRouter"))
        assertEquals("AI", providerMonogram("openai-responses"))
        assertEquals("自", providerMonogram("自定义网关"))
        assertEquals("M", providerMonogram("myProxy"))
        assertEquals("+", providerMonogram("   "))
    }

    @Test
    fun `resolveCustomProviderAccent assigns harmonious deterministic tones for unbadged endpoints`() {
        assertNull(resolveCustomProviderAccent("", ""))
        assertNull(resolveCustomProviderAccent("   ", "   "))

        val orLight = resolveCustomProviderAccent("OpenRouter", "https://openrouter.ai/api/v1", dark = false)
        val orDark = resolveCustomProviderAccent("OpenRouter", "https://openrouter.ai/api/v1", dark = true)
        assertNotNull(orLight)
        assertNotNull(orDark)
        assertNotEquals(orLight, orDark)
        assertEquals(orLight, resolveCustomProviderAccent("", "https://openrouter.ai/api/v1", dark = false))

        val proxyA = resolveCustomProviderAccent("自定义网关", "https://relay.example.com/v1", dark = false)
        val proxyASame = resolveCustomProviderAccent("自定义网关", "https://other.example.com/v1", dark = false)
        val proxyADark = resolveCustomProviderAccent("自定义网关", "https://relay.example.com/v1", dark = true)
        assertNotNull(proxyA)
        assertEquals(proxyA, proxyASame)
        assertNotEquals(proxyA, proxyADark)
    }

    @Test
    fun `onboardingStepIndexAt maps LTR and RTL progress bar taps cleanly`() {
        assertEquals(0, onboardingStepIndexAt(tapX = -10f, totalWidth = 600f, totalSteps = 6))
        assertEquals(0, onboardingStepIndexAt(tapX = 50f, totalWidth = 600f, totalSteps = 6))
        assertEquals(2, onboardingStepIndexAt(tapX = 250f, totalWidth = 600f, totalSteps = 6))
        assertEquals(5, onboardingStepIndexAt(tapX = 600f, totalWidth = 600f, totalSteps = 6))
        assertEquals(5, onboardingStepIndexAt(tapX = 900f, totalWidth = 600f, totalSteps = 6))

        assertEquals(5, onboardingStepIndexAt(tapX = 20f, totalWidth = 600f, totalSteps = 6, rtl = true))
        assertEquals(0, onboardingStepIndexAt(tapX = 590f, totalWidth = 600f, totalSteps = 6, rtl = true))
        assertEquals(0, onboardingStepIndexAt(tapX = 100f, totalWidth = 0f, totalSteps = 6))
        assertEquals(0, onboardingStepIndexAt(tapX = Float.NaN, totalWidth = 600f, totalSteps = 6))

        val ltrSweep = (0..600 step 10).map { x ->
            onboardingStepIndexAt(tapX = x.toFloat(), totalWidth = 600f, totalSteps = 6, rtl = false)
        }
        assertEquals(listOf(0, 1, 2, 3, 4, 5), ltrSweep.distinct())
        assertEquals(ltrSweep, ltrSweep.sorted())

        val rtlSweep = (0..600 step 10).map { x ->
            onboardingStepIndexAt(tapX = x.toFloat(), totalWidth = 600f, totalSteps = 6, rtl = true)
        }
        assertEquals(listOf(5, 4, 3, 2, 1, 0), rtlSweep.distinct())
        assertEquals(rtlSweep, rtlSweep.sortedDescending())
    }

    @Test
    fun `portal can stop drawing the onboarding tree on the first open frame`() {
        for (hz in listOf(60, 90, 120, 144)) {
            val step = 1000f / (hz * LAUNCH_CEREMONY_MS)
            val firstOpen = (0..hz).asSequence()
                .map { evaluateLaunchCeremony(it * step) }
                .first { it.irisProgress > 0f }
            assertEquals(0f, firstOpen.contentAlpha, 0f)
            assertEquals(0f, firstOpen.orbAlpha, 0f)
            assertEquals(0f, firstOpen.captionAlpha, 0f)
            assertEquals(1f, firstOpen.ring1Progress, 0f)
            assertEquals(1f, firstOpen.ring2Progress, 0f)
            assertEquals(1f, firstOpen.rayProgress, 0f)
        }
    }

    @Test
    fun `portal opens continuously without a large radius jump at 60 Hz`() {
        val frameStep = 1000f / (60f * LAUNCH_CEREMONY_MS)
        var previous = 0f
        var progress = 0f
        while (progress < 1f) {
            progress = (progress + frameStep).coerceAtMost(1f)
            val frame = evaluateLaunchCeremony(progress)
            if (frame.irisProgress > 0f) assertEquals(0f, frame.contentAlpha, 0f)
            val delta = frame.irisProgress - previous
            assertTrue("Radius changed by $delta at $progress", delta in 0f..0.10f)
            previous = frame.irisProgress
        }
        assertEquals(1f, previous, 0.001f)
    }

    @Test
    fun `evaluateLaunchCeremony progresses cleanly through recede, bloom, and portal iris beats`() {
        val start = evaluateLaunchCeremony(0f)
        assertEquals(1f, start.contentAlpha, 0.001f)
        assertEquals(0f, start.orbAlpha, 0.001f)
        assertEquals(0f, start.irisProgress, 0.001f)

        val midBloom = evaluateLaunchCeremony(0.32f)
        assertEquals(0f, midBloom.contentAlpha, 0.001f)
        assertTrue(midBloom.orbAlpha > 0.95f)
        assertTrue(midBloom.ring1Progress > 0f)
        assertEquals(0f, midBloom.irisProgress, 0.001f)

        val f60 = evaluateLaunchCeremony(0.60f).irisProgress
        val f75 = evaluateLaunchCeremony(0.75f).irisProgress
        val f90 = evaluateLaunchCeremony(0.90f).irisProgress
        assertTrue(f60 in 0.01f..0.99f)
        assertTrue(f60 < f75 && f75 < f90 && f90 < 1f)

        val end = evaluateLaunchCeremony(1f)
        assertEquals(0f, end.contentAlpha, 0.001f)
        assertEquals(0f, end.orbAlpha, 0.001f)
        assertEquals(1f, end.irisProgress, 0.001f)
    }
}
