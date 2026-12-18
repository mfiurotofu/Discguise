package com.music.bitchord.ui

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.music.bitchord.data.flow.FlowMood
import com.music.bitchord.data.flow.FlowStore
import com.music.bitchord.data.flow.FlowStatus
import com.music.bitchord.data.flow.FlowTuner
import com.music.bitchord.data.model.PlaybackSourceType
import com.music.bitchord.data.model.Song
import com.music.bitchord.data.model.UiState
import com.music.bitchord.playback.PlaybackPosition
import com.music.bitchord.playback.QueueSource
import com.music.bitchord.ui.screens.FlowSaveDialog
import com.music.bitchord.ui.screens.FlowScreen
import androidx.compose.runtime.getValue

/**
 * The Flow page's host, kept out of BitChordApp on purpose: that
 * composable sits at the JVM method-size limit, and the Flow screen's
 * wiring is exactly the kind of block that tips it over (the
 * search-scope options were extracted for the same reason).
 *
 * Everything stateful stays with the caller — the view model's Flow
 * section owns the mix, and playback goes back through the activity's
 * playFrom — this function only marries them to the screen.
 */
@Composable
internal fun FlowPage(
    viewModel: MainViewModel,
    tracksState: UiState<List<Song>>,
    mood: FlowMood,
    tuner: FlowTuner,
    status: FlowStatus,
    bannedIds: Set<String>,
    isSaved: Boolean,
    loading: Boolean,
    listState: LazyListState,
    currentSong: Song?,
    isPlaying: Boolean,
    position: PlaybackPosition,
    durationMs: Long,
    currentLiked: Boolean,
    onPlay: () -> Unit,
    onShuffle: () -> Unit,
    onSaveRequest: (String) -> Unit,
    onPlayFrom: (List<Song>, Int, QueueSource) -> Unit,
    onSongLongPress: (Song) -> Unit,
    contentPadding: PaddingValues,
) {
    FlowScreen(
        tracksState = tracksState,
        mood = mood,
        tuner = tuner,
        status = status,
        bannedIds = bannedIds,
        isSaved = isSaved,
        isGrowing = !isSaved,
        rebuilding = loading,
        listState = listState,
        onPlay = onPlay,
        onShuffle = onShuffle,
        onNewMix = { viewModel.newFlowMix() },
        onToggleLike = { currentSong?.let { viewModel.toggleLike(it) } },
        currentLiked = currentLiked,
        onSave = {
            onSaveRequest(
                if (mood == FlowMood.FLOW) "My Flow" else "Flow · ${mood.label}",
            )
        },
        onApply = { m, discovery, memory, excluded ->
            viewModel.applyFlowConfig(m, discovery, memory, excluded)
        },
        onUnban = { viewModel.unbanFromFlow(it) },
        onBan = { song ->
            viewModel.banFromFlow(song.videoId)
            viewModel.refreshFlow()
        },
        onSongClick = { songs, index ->
            // Skipped-over Flow tracks train the mix.
            val cur = currentSong
            if (cur != null && songs.any { it.videoId == cur.videoId }) {
                val curIdx = songs.indexOfFirst { it.videoId == cur.videoId }
                if (curIdx in 0 until index) {
                    viewModel.recordFlowSkip(
                        cur.videoId,
                        position.positionMs,
                        durationMs,
                    )
                }
            }
            onPlayFrom(songs, index, QueueSource("Flow", PlaybackSourceType.EXPLORE))
            if (index >= songs.size - 5) viewModel.growFlow()
        },
        onSongLongPress = onSongLongPress,
        onRetry = { viewModel.refreshFlow() },
        contentPadding = contentPadding,
        currentSong = currentSong,
        isPlaying = isPlaying,
    )
}

/**
 * Everything the Flow page and its Home card read, in one holder, so the
 * activity collects it with a single call: BitChordApp sits at the JVM
 * method-size limit, and a dozen collectAsStateWithLifecycle calls are
 * exactly the kind of weight that tips it over.
 */
internal class FlowUiState(
    val queue: UiState<List<Song>>,
    val status: FlowStatus,
    val mood: FlowMood,
    val tuner: FlowTuner,
    val bannedIds: Set<String>,
    val saved: Boolean,
    val loading: Boolean,
    val saveNotice: String?,
) {
    /** The mix's own first cover — what the Home card wears. */
    val art: String? get() = (queue as? UiState.Success)?.data?.firstOrNull()?.thumbnailUrl
}

@Composable
internal fun collectFlowUiState(viewModel: MainViewModel): FlowUiState {
    val queue by viewModel.flowQueue.collectAsStateWithLifecycle()
    val status by viewModel.flowStatus.collectAsStateWithLifecycle()
    val mood by FlowStore.mood.collectAsStateWithLifecycle()
    val tuner by FlowStore.tuner.collectAsStateWithLifecycle()
    val bannedIds by FlowStore.bannedIds.collectAsStateWithLifecycle()
    val saved by viewModel.flowSaved.collectAsStateWithLifecycle()
    val loading by viewModel.flowLoading.collectAsStateWithLifecycle()
    val saveNotice by viewModel.flowSaveNotice.collectAsStateWithLifecycle()
    return FlowUiState(queue, status, mood, tuner, bannedIds, saved, loading, saveNotice)
}

/** The Flow save-name prompt, hosted from here for the same size reason. */
@Composable
internal fun FlowSaveDialogHost(
    show: Boolean,
    initial: String,
    onDismiss: () -> Unit,
    onConfirm: (String) -> Unit,
) {
    if (show) {
        FlowSaveDialog(initial = initial, onDismiss = onDismiss, onConfirm = onConfirm)
    }
}
