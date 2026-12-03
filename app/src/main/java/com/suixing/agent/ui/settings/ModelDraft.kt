package com.suixing.agent.ui.settings

import com.suixing.agent.data.AppSettings
import com.suixing.agent.data.DEFAULT_NEW_MODEL_CONTEXT_WINDOW
import com.suixing.agent.data.DEFAULT_NEW_MODEL_MAX_TOKENS
import com.suixing.agent.data.ProviderConfig
import com.suixing.agent.data.withoutEmptyProviders

/** Reuse decoded credentials when their stored values have not changed. */
internal fun AppSettings.reuseDecodedSecrets(previousStored: AppSettings, previousDecoded: AppSettings): AppSettings? {
    if (apiKey != previousStored.apiKey ||
        providers.size != previousStored.providers.size ||
        providers.size != previousDecoded.providers.size ||
        providers.indices.any { providers[it].apiKey != previousStored.providers[it].apiKey } ||
        searchApiKey != previousStored.searchApiKey ||
        asrApiKey != previousStored.asrApiKey ||
        requestHeaders != previousStored.requestHeaders) return null
    return copy(
        apiKey = previousDecoded.apiKey,
        providers = providers.mapIndexed { index, provider -> provider.copy(apiKey = previousDecoded.providers[index].apiKey) },
        searchApiKey = previousDecoded.searchApiKey,
        asrApiKey = previousDecoded.asrApiKey,
        requestHeaders = previousDecoded.requestHeaders,
    )
}

/**
 * The pure half of 模型与生成: which provider a draft edit addresses, and whether the draft
 * holds an edit at all. It sits apart from the screen so the rules can be tested without a
 * device — the two that regressed in the field were "tapping a chip is not an edit" and "a
 * name typed for one provider must never land on another".
 */

/** Rewrites one saved endpoint in place; a null or unknown id is a no-op. */
internal fun AppSettings.mapProvider(id: String?, block: (ProviderConfig) -> ProviderConfig): AppSettings {
    if (id == null || providers.none { it.id == id }) return this
    return copy(providers = providers.map { if (it.id == id) block(it) else it })
}

/** Only the endpoint triple is excluded: selection rewrites it without editing a provider.
 * Names, protocols, model choices and all other fields share the explicit save boundary.
 */
internal fun AppSettings.differsOutsideEndpoint(other: AppSettings): Boolean =
    copy(baseUrl = other.baseUrl, apiKey = other.apiKey, model = other.model) != other

/**
 * True when the draft holds a hand edit to the endpoint triple (address, key, model).
 *
 * Both halves are needed. The draft must differ from disk, or a freshly seeded draft would
 * count as an edit the moment its model is not the provider's first enabled one; and it must
 * differ from what a switch to [provider] would write, or tapping a chip — which rewrites
 * those three fields in the draft without saving — would look like one. The model half of the
 * switch target falls back to the draft's own model, because a provider with nothing enabled
 * leaves that field alone.
 */
internal fun endpointHandEdited(form: AppSettings, stored: AppSettings, provider: ProviderConfig?): Boolean {
    val switchModel = provider?.enabled?.firstOrNull() ?: form.model
    val differsFromDisk = form.baseUrl != stored.baseUrl ||
        form.apiKey != stored.apiKey || form.model != stored.model
    val differsFromSwitch = provider != null &&
        (form.baseUrl != provider.baseUrl ||
            form.apiKey != provider.apiKey ||
            form.model != switchModel)
    return differsFromDisk && differsFromSwitch
}

/**
 * What the save button writes: the draft, except that a blank address must not blank the live
 * endpoint. A draft is blank right after 新建, and writing it through would leave the running
 * conversation with no address and no model — it would fail on its next turn instead of
 * keeping the endpoint the user is still on. The rest of the draft saves as usual.
 */
internal fun AppSettings.forSaving(current: AppSettings): AppSettings {
    val clean = withoutEmptyProviders()
    return if (clean.baseUrl.isBlank() || clean.model.isBlank()) {
        clean.copy(baseUrl = current.baseUrl, apiKey = current.apiKey, model = current.model, protocol = current.protocol)
    } else {
        clean
    }
}

/** A supplier added on this page exists only until explicitly saved; switching/leaving discards it. */
internal fun AppSettings.discardUncommittedProviders(saved: AppSettings, selectedId: String?): AppSettings {
    val committed = saved.providers.mapTo(HashSet()) { it.id }
    val kept = providers.filter { it.id in committed }
    if (kept.size == providers.size) return this
    val selectedWasDraft = selectedId != null && selectedId !in committed && providers.any { it.id == selectedId }
    val sharedModels = kept.flatMap { it.models + it.enabled }.toSet()
    val discardedModels = providers.filter { it.id !in committed }
        .flatMap { it.models + it.enabled }.toSet() - sharedModels
    fun restoreDiscarded(values: Map<String, Int>, original: Map<String, Int>): Map<String, Int> {
        if (discardedModels.isEmpty()) return values
        return values.toMutableMap().apply {
            for (id in discardedModels) {
                val previous = original[id]
                if (previous == null) remove(id) else put(id, previous)
            }
        }
    }
    return copy(
        providers = kept,
        baseUrl = if (selectedWasDraft) saved.baseUrl else baseUrl,
        apiKey = if (selectedWasDraft) saved.apiKey else apiKey,
        model = if (selectedWasDraft) saved.model else model,
        protocol = if (selectedWasDraft) saved.protocol else protocol,
        modelContexts = restoreDiscarded(modelContexts, saved.modelContexts),
        modelMaxTokens = restoreDiscarded(modelMaxTokens, saved.modelMaxTokens),
    )
}

/**
 * [model]'s window in the settings map — the one place the key is decided, shared by every
 * writer (this page's presets, the model picker's chip, the chat's ring dialog).
 *
 * The key is the raw model id, which is exactly what [AppSettings.contextWindowFor] reads and
 * what the engine, the view model and the ring all pass in. A window filed under an alias or a
 * display name would be stored and then never read: the ring would keep saying 窗口未设置.
 * A count of zero or less removes the entry, which is what 不限 means.
 */
internal fun Map<String, Int>.withContextWindow(model: String, tokens: Int): Map<String, Int> =
    if (tokens <= 0 || model.isBlank()) this - model else this + (model to tokens)

/**
 * 同 [withContextWindow] 的键规则（裸模型 id、≤0 删键＝「不说/默认」），用于按模型的最大输出表
 * [AppSettings.modelMaxTokens]。别名只为读的人知道这张表存的是什么。
 */
internal fun Map<String, Int>.withMaxTokens(model: String, tokens: Int): Map<String, Int> =
    withContextWindow(model, tokens)

/**
 * Fills in the windows the endpoint advertised for its models, leaving every window the user
 * set untouched: a key that is already here is never overwritten, so 自定义 wins over 上游 and
 * re-fetching the list cannot undo a choice. Blank ids and non-positive counts are ignored —
 * an endpoint that advertises nothing contributes nothing, and nothing is invented in its place.
 *
 * A window set here is indistinguishable from one set by hand, which is the point: 「设过」 is
 * the key existing at all, and that is what makes 自定义 win on every later fetch.
 */
internal fun Map<String, Int>.withUpstreamDefaults(upstream: Map<String, Int>): Map<String, Int> {
    val missing = upstream.filter { (model, tokens) -> model.isNotBlank() && tokens > 0 && model !in this }
    if (missing.isEmpty()) return this
    return this + missing
}

/**
 * 为添加/启用的 [model] 补齐上下文窗口与最大输出 token：
 *  1. 显式传入的 [contextWindow]/[maxTokens] 优先（正数写入，<=0 删除即「不限/默认」）；
 *  2. 已在配置表中存在的正数条目绝不被覆盖（自定义优先于上游与默认）；
 *  3. 上游 `/models` 声明的上限次之；
 *  4. 仍未指定且 [isNewModel] 为真时，写入默认 `1M` / `128K`。
 */
internal fun AppSettings.withAddedModelLimits(
    model: String,
    contextWindow: Int? = null,
    maxTokens: Int? = null,
    isNewModel: Boolean = true,
    upstreamContextWindow: Int? = null,
    upstreamMaxTokens: Int? = null,
): AppSettings {
    val cleanId = model.trim()
    if (cleanId.isBlank()) return this
    val nextContexts = resolveAddedLimit(
        existing = modelContexts,
        model = cleanId,
        explicit = contextWindow,
        upstream = upstreamContextWindow,
        defaultValue = if (isNewModel) DEFAULT_NEW_MODEL_CONTEXT_WINDOW else 0,
    )
    val nextMaxTokens = resolveAddedLimit(
        existing = modelMaxTokens,
        model = cleanId,
        explicit = maxTokens,
        upstream = upstreamMaxTokens,
        defaultValue = if (isNewModel) DEFAULT_NEW_MODEL_MAX_TOKENS else 0,
    )
    if (nextContexts === modelContexts && nextMaxTokens === modelMaxTokens) return this
    return copy(modelContexts = nextContexts, modelMaxTokens = nextMaxTokens)
}

private fun resolveAddedLimit(
    existing: Map<String, Int>,
    model: String,
    explicit: Int?,
    upstream: Int?,
    defaultValue: Int,
): Map<String, Int> = when {
    explicit != null -> existing.withContextWindow(model, explicit)
    (existing[model] ?: 0) > 0 -> existing
    upstream != null && upstream > 0 -> existing + (model to upstream)
    defaultValue > 0 -> existing + (model to defaultValue)
    else -> existing
}

/**
 * A starting point for [model]'s window, or null when the name says nothing recognisable.
 *
 * These are the ceilings the vendors publish for the families that are identifiable by name.
 * It is only ever shown as a suggestion the user taps to accept — never written on its own —
 * and it errs low on purpose: too small reddens the ring a little early, too large lets a
 * request overflow the real window and fail at the endpoint.
 */
internal fun suggestedContextWindow(model: String): Int? {
    val native = com.suixing.agent.data.NativeDomainRules.suggestedContextWindow(model)
    if (native != com.suixing.agent.data.NativeDomainRules.WINDOW_FALLBACK) {
        return if (native > 0) native else null
    }
    val id = model.lowercase()
    if (id.isBlank()) return null
    return when {
        "claude" in id -> 200_000
        "gemini" in id -> 1_000_000
        "deepseek" in id -> 64_000
        "gpt-4" in id || "gpt-5" in id || "o1" in id || "o3" in id || "o4" in id -> 128_000
        "qwen" in id -> 32_000
        "glm" in id || "kimi" in id || "moonshot" in id || "llama" in id -> 128_000
        "mistral" in id -> 32_000
        else -> null
    }
}
