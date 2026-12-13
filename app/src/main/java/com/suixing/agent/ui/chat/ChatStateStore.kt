package com.suixing.agent.ui.chat

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn

/** Owns publication boundaries; streaming text never becomes a screen-wide subscription. */
internal class ChatStateStore(scope: CoroutineScope) {
    val mutable = MutableStateFlow(ChatUiState())
    // Exactly one upstream collector stamps list identity, regardless of downstream readers.
    private val revision = MessageRevisionStamp()
    val state = mutable.map(revision::stamp).stateIn(scope, SharingStarted.Eagerly, mutable.value)
    private val screenMemo = ScreenSnapshotMemo()
    val screen = state.projectState(screenMemo::project)
    val session = state.projectState { it.session }
    val transcript = state.projectState { it.transcript }
    val run = state.projectState { it.run }
    val input = state.projectState { it.input }
    val live = mutable.map { it.liveContent() }.distinctUntilChanged()
    // Project active from the same stamped state as screen so liveActive and screenState
    // transition atomically on endSession instead of skewing across stateIn's dispatch hop.
    val active = state.projectState { it.liveParts.isNotEmpty() || it.reasoningRevision > 0 }
    fun currentLive() = mutable.value.liveContent()
}

/**
 * Memoizes [ChatUiState.screenSnapshot] so 60Hz streaming ticks that only mutate `liveParts` /
 * `reasoningRevision` return the exact same snapshot instance without allocating `ChatRunState`
 * and `ChatUiState` on every frame.
 */
private class ScreenSnapshotMemo {
    @Volatile
    private var cached: ChatUiState? = null

    fun project(source: ChatUiState): ChatUiState {
        val prev = cached
        if (prev != null &&
            source.session === prev.session &&
            source.transcript === prev.transcript &&
            source.input === prev.input &&
            source.run.runningHere == prev.run.runningHere &&
            source.run.compressingSince == prev.run.compressingSince &&
            source.run.status == prev.run.status &&
            source.run.runningTool == prev.run.runningTool &&
            source.run.liveRunId == prev.run.liveRunId &&
            source.run.error == prev.run.error
        ) {
            return prev
        }
        return source.screenSnapshot().also { cached = it }
    }
}
