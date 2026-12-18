package com.suixing.agent.ui

import androidx.compose.ui.geometry.Size
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull

internal const val WARM_SWITCH_BUDGET_MS = 72L
internal const val REVEAL_CROSSFADE_MS = 110

/** Only the newest drawer/navigation intent may publish a conversation switch. */
internal class ConversationSwitchIntents {
    private var generation by mutableIntStateOf(0)
    val busy = mutableStateOf(false)

    fun begin(): Int {
        generation++
        busy.value = true
        return generation
    }

    fun invalidate() {
        generation++
        busy.value = false
    }

    fun isCurrent(token: Int): Boolean = token == generation

    fun finish(token: Int) {
        // 只有仍是最新意图的那次关闭才能收尾；旧意图不能清掉新一次的 busy。
        if (isCurrent(token)) busy.value = false
    }
}

@PublishedApi
internal class ConversationDrawRequest(val capture: Boolean, val closeToken: Int?) {
    val completed = CompletableDeferred<Unit>()
    var queued = false
}

/** Target composition, restoration and drawing finish before the page starts moving. */
internal class ConversationSwitchHandoff {
    @PublishedApi
    internal var pendingDraw by mutableStateOf<ConversationDrawRequest?>(null)

    suspend fun awaitDraw(capture: Boolean = false, closeToken: Int? = null) {
        val request = ConversationDrawRequest(capture, closeToken)
        pendingDraw = request
        try {
            request.completed.await()
        } finally {
            if (pendingDraw === request) pendingDraw = null
        }
    }

    internal inline fun draw(
        content: () -> Unit,
        record: () -> Unit,
        post: (() -> Unit) -> Unit,
        drawForClose: (Int) -> Boolean = { false },
    ) {
        val request = pendingDraw
        val closeToken = request?.closeToken
        when {
            request?.capture == true && !request.queued -> record()
            closeToken != null && drawForClose(closeToken) -> Unit
            else -> content()
        }
        if (request != null && !request.queued) {
            request.queued = true
            post { request.completed.complete(Unit) }
        }
    }

    suspend fun close(prepare: suspend () -> Boolean, block: suspend () -> Unit) {
        if (prepare()) block()
    }

    /**
     * Parallel cold-switch path: start background loading and close the drawer immediately at
     * 120fps, then crossfade the target in once the drawer lands.
     */
    suspend fun closeParallel(
        startLoad: () -> Unit,
        closeDrawer: suspend () -> Unit,
        awaitReveal: suspend () -> Unit,
    ) {
        startLoad()
        closeDrawer()
        awaitReveal()
    }

    /**
     * Fast-budget switch path (warm chats & new conversation): try to prepare the target inside
     * [budgetMs] so the drawer glides shut already showing it; if preparation exceeds the budget,
     * close immediately without stalling and crossfade to the target on landing.
     */
    suspend fun closeWithBudget(
        budgetMs: Long = WARM_SWITCH_BUDGET_MS,
        start: suspend () -> Boolean,
        awaitReady: suspend () -> Boolean,
        closePrepared: suspend () -> Unit,
        closeDeferred: suspend () -> Unit,
        awaitReveal: suspend () -> Unit,
    ) {
        if (!start()) return
        when (withTimeoutOrNull(budgetMs) { awaitReady() }) {
            false -> Unit
            true -> closePrepared()
            null -> {
                closeDeferred()
                awaitReveal()
            }
        }
    }
}

/** A target prepared early may enter the frozen drawer only for the switch that recorded it. */
internal class DrawerFreezeCache {
    private var recorded = false
    private var stale = false
    private var size = Size.Zero
    private var closeToken: Int? = null

    fun hasFrame(): Boolean = recorded && !stale

    fun record(size: Size, closeToken: Int? = null) {
        recorded = true
        stale = false
        this.size = size
        this.closeToken = closeToken
    }

    fun isPreparedFor(size: Size, token: Int): Boolean =
        recorded && !stale && this.size == size && closeToken == token

    fun takeForFreeze(size: Size, intents: ConversationSwitchIntents): Boolean {
        val token = closeToken
        if (!recorded || stale || this.size != size || (token != null && !intents.isCurrent(token))) return false
        closeToken = null
        return true
    }

    fun markStale() {
        stale = true
        closeToken = null
    }

    fun clear(): Boolean {
        if (!recorded) return false
        recorded = false
        stale = false
        closeToken = null
        return true
    }
}
