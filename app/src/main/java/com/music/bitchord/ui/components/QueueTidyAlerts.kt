package com.music.bitchord.ui.components

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.music.bitchord.R
import com.music.bitchord.data.model.QueueEntryIdentity
import com.music.bitchord.data.model.Song
import com.music.bitchord.playback.QueueDuplicates
import com.music.bitchord.playback.QueueTidy
import com.music.bitchord.playback.SameSongLinks
import dev.chrisbanes.haze.HazeState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/** The queue as the tidy button saw it, and the panel's ways to read it again and to take a song out. */
class QueueTidyAsk(
    val queue: List<Song>,
    val currentIndex: Int,
    val latest: () -> List<Song>,
    val removeEntries: suspend (List<QueueEntryIdentity>) -> Unit,
)

/** Outlives the window: the removal is still running when the window has closed. */
private val tidyScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

/**
 * Hosts the queue's tidy window and hands the shared queue panel its button.
 * From Griffin's QueueTidyAlerts, in this house's alert idiom: Griffin's
 * KoWindow/KoAlerts kit has no counterpart here, so the window is an
 * [AlertScaffold] card over the player (the sheet is a window of its own, like
 * Audio Effects), and the count of what was taken out is spoken by the queue's
 * own Undo notice rather than a toast.
 */
@Composable
fun QueueTidyHost(hazeState: HazeState) {
    var ask by remember { mutableStateOf<QueueTidyAsk?>(null) }
    DisposableEffect(Unit) {
        QueueTidy.open = { queue, current, latest, removeEntries ->
            ask = QueueTidyAsk(queue, current, latest, removeEntries)
        }
        onDispose { QueueTidy.open = null }
    }
    ask?.let { shown ->
        AlertScaffold(
            hazeState = hazeState,
            onDismiss = { ask = null },
            width = 420.dp,
            fitScreen = true,
        ) {
            QueueTidyWindow(shown) { ask = null }
        }
    }
}

private fun Song.where(): String = listOfNotNull(
    artist.takeIf { it.isNotBlank() },
    durationText?.takeIf { it.isNotBlank() },
).joinToString(" · ")

/**
 * The same recording queued more than once, from the one playing on: each
 * group with the copy kept and the others ticked to go. Nothing leaves the
 * queue until the listener says so.
 */
@Composable
private fun QueueTidyWindow(ask: QueueTidyAsk, onDismiss: () -> Unit) {
    val ink = MaterialTheme.colorScheme.onSurface
    // The one playing first, then what is still to come: positions here are [ask.currentIndex] on.
    val songs = remember(ask) { ask.queue.drop(ask.currentIndex.coerceAtLeast(0)).take(QueueDuplicates.MAX_SONGS) }
    var groups by remember(ask) { mutableStateOf<List<QueueDuplicates.Group>?>(null) }
    LaunchedEffect(ask) {
        groups = try {
            QueueDuplicates.find(songs, protectedCount = 1, useClaude = false)
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            emptyList()
        }
    }
    var marked by remember(groups) { mutableStateOf(groups.orEmpty().flatMap { it.remove }.toSet()) }
    var keepTogether by remember { mutableStateOf(true) }
    Column(Modifier.padding(top = 20.dp, bottom = 16.dp)) {
        Text(
            stringResource(R.string.queue_tidy_title),
            color = ink,
            fontSize = 22.sp,
            fontWeight = FontWeight.SemiBold,
            modifier = Modifier.padding(horizontal = 24.dp),
        )
        Spacer(Modifier.height(8.dp))
        val found = groups
        if (found == null) {
            Text(
                stringResource(R.string.queue_tidy_looking_rules),
                color = ink.copy(alpha = 0.7f),
                fontSize = 13.sp,
                modifier = Modifier.padding(horizontal = 24.dp, vertical = 4.dp),
            )
            return@Column
        }
        if (found.isEmpty()) {
            Text(
                stringResource(R.string.queue_tidy_none_rules),
                color = ink.copy(alpha = 0.7f),
                fontSize = 13.sp,
                modifier = Modifier.padding(horizontal = 24.dp, vertical = 4.dp),
            )
            return@Column
        }
        Text(
            stringResource(R.string.queue_tidy_summary, found.size),
            color = ink.copy(alpha = 0.7f),
            fontSize = 13.sp,
            modifier = Modifier.padding(horizontal = 24.dp, vertical = 4.dp),
        )
        found.forEachIndexed { index, group ->
            Spacer(Modifier.height(10.dp))
            Text(
                "${index + 1}. ${songs[group.keep].title}",
                color = ink,
                fontSize = 15.sp,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.padding(horizontal = 24.dp),
            )
            (listOf(group.keep) + group.remove).forEach { position ->
                val song = songs[position]
                val playing = position == 0
                val isKeep = position == group.keep
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable(enabled = !isKeep) {
                            marked = if (position in marked) marked - position else marked + position
                        }
                        .padding(horizontal = 16.dp, vertical = 2.dp),
                ) {
                    Checkbox(
                        checked = position in marked,
                        onCheckedChange = if (isKeep) null else {
                            { marked = if (position in marked) marked - position else marked + position }
                        },
                        enabled = !isKeep,
                    )
                    Column(Modifier.weight(1f)) {
                        Text(
                            (if (isKeep) {
                                if (playing) stringResource(R.string.queue_tidy_playing) else stringResource(R.string.queue_tidy_keep)
                            } else if (position in marked) {
                                stringResource(R.string.queue_tidy_remove)
                            } else {
                                stringResource(R.string.queue_tidy_keep)
                            }) + " · " + song.title,
                            color = ink,
                            fontSize = 14.sp,
                            maxLines = 1,
                        )
                        val detail = song.where()
                        if (detail.isNotBlank()) {
                            Text(detail, color = ink.copy(alpha = 0.55f), fontSize = 12.sp, maxLines = 1)
                        }
                    }
                }
            }
        }
        Spacer(Modifier.height(10.dp))
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier
                .fillMaxWidth()
                .clickable { keepTogether = !keepTogether }
                .padding(horizontal = 24.dp, vertical = 4.dp),
        ) {
            Column(Modifier.weight(1f)) {
                Text(stringResource(R.string.queue_tidy_remember), color = ink, fontSize = 14.sp)
                Text(
                    stringResource(R.string.queue_tidy_remember_footer),
                    color = ink.copy(alpha = 0.55f),
                    fontSize = 12.sp,
                )
            }
            IosSwitch(checked = keepTogether, onCheckedChange = { keepTogether = it })
        }
        Spacer(Modifier.height(12.dp))
        Button(
            onClick = {
                removeFromQueue(ask, songs, marked)
                if (keepTogether) {
                    found.forEach { group ->
                        val gone = group.remove.filter { it in marked }.map { songs[it] }
                        if (gone.isNotEmpty()) SameSongLinks.link(songs[group.keep], gone)
                    }
                }
                onDismiss()
            },
            enabled = marked.isNotEmpty(),
            modifier = Modifier.padding(horizontal = 24.dp),
        ) {
            Text(stringResource(R.string.queue_tidy_remove_button, marked.size))
        }
    }
}

/**
 * Takes the marked songs out of the queue as it is now: each found again by
 * its entry where the queue has moved since the window opened, then all
 * removed together by identity — one edit, so the queue's own undo brings
 * them all back. A song no longer in the queue is skipped.
 */
private fun removeFromQueue(ask: QueueTidyAsk, songs: List<Song>, marked: Set<Int>) {
    val now = ask.latest()
    fun same(a: Song, b: Song) = a.videoId == b.videoId && (a.queueEntryId == null || a.queueEntryId == b.queueEntryId)
    val positions = marked.mapNotNull { position ->
        val song = songs.getOrNull(position) ?: return@mapNotNull null
        val expected = ask.currentIndex + position
        if (now.getOrNull(expected)?.let { same(song, it) } == true) {
            expected
        } else {
            now.indices.firstOrNull { it > ask.currentIndex && same(song, now[it]) }
        }
    }.distinct().sorted()
    val identities = positions.map { index ->
        val song = now[index]
        val occurrence = (0 until index).count { now[it].videoId == song.videoId && now[it].queueEntryId == song.queueEntryId }
        QueueEntryIdentity(song.videoId, song.queueEntryId, occurrence)
    }
    if (identities.isNotEmpty()) tidyScope.launch { ask.removeEntries(identities) }
}
