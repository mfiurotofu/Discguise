package com.music.bitchord.ui.components

import android.app.Activity
import android.provider.MediaStore
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.music.bitchord.R
import com.music.bitchord.data.LocalTagWriter
import com.music.bitchord.data.model.Song
import com.music.bitchord.data.settings.AppSettings
import dev.chrisbanes.haze.HazeState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * What the tag editor is asked to show, held outside the song menu that asks
 * for it — the same arrangement as [SongInfoRequest]: the menu lives in a
 * popover that clips what it draws, so the editor is hosted with the app's
 * other alerts. The write itself is [LocalTagWriter]'s: nothing touches the
 * file until Save is pressed, and a save goes to a temp file first, so a
 * failure leaves the original intact.
 */
object LocalTagEditorRequest {
    class Pending(val song: Song)

    var pending by mutableStateOf<Pending?>(null)
        private set

    fun show(song: Song) {
        pending = Pending(song)
    }

    fun close() {
        pending = null
    }
}

private class ExtractedTags(
    val albumArtist: String = "",
    val genre: String = "",
    val year: String = "",
    val trackNumber: String = "",
    val discNumber: String = "",
)

/** Reads the fields Discguise's Song does not carry (album artist, year) off the file itself. */
private fun extractTags(context: android.content.Context, song: Song): ExtractedTags {
    val retriever = android.media.MediaMetadataRetriever()
    return try {
        val uri = song.localUri
        val path = song.localPath
        when {
            uri != null && uri.startsWith("content://") ->
                retriever.setDataSource(context, android.net.Uri.parse(uri))
            path != null -> retriever.setDataSource(path)
            uri != null -> retriever.setDataSource(uri, emptyMap())
            else -> return ExtractedTags()
        }
        fun key(k: Int) = retriever.extractMetadata(k)?.trim().orEmpty()
        fun pair(k: Int) = key(k).substringBefore('/').trim()
        ExtractedTags(
            albumArtist = key(android.media.MediaMetadataRetriever.METADATA_KEY_ALBUMARTIST),
            genre = key(android.media.MediaMetadataRetriever.METADATA_KEY_GENRE),
            year = key(android.media.MediaMetadataRetriever.METADATA_KEY_YEAR),
            trackNumber = pair(android.media.MediaMetadataRetriever.METADATA_KEY_CD_TRACK_NUMBER),
            discNumber = pair(android.media.MediaMetadataRetriever.METADATA_KEY_DISC_NUMBER),
        )
    } catch (t: Throwable) {
        ExtractedTags()
    } finally {
        runCatching { retriever.release() }
    }
}

@Composable
fun LocalTagEditorAlert(hazeState: HazeState) {
    val request = LocalTagEditorRequest.pending ?: return
    val song = request.song
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    val override = remember(song.videoId) {
        val overrides = AppSettings.localMusicTagOverrides.value
        overrides[song.localUri ?: song.videoId] ?: overrides[song.videoId]
    }
    var title by remember(song.videoId) { mutableStateOf(override?.title?.ifBlank { null } ?: song.title) }
    var artist by remember(song.videoId) { mutableStateOf(override?.artist?.ifBlank { null } ?: song.artist) }
    var album by remember(song.videoId) { mutableStateOf(override?.album?.ifBlank { null } ?: (song.albumName ?: "")) }
    var albumArtist by remember(song.videoId) { mutableStateOf(override?.albumArtist ?: "") }
    var track by remember(song.videoId) {
        mutableStateOf((override?.trackNumber ?: song.trackNumber)?.toString() ?: "")
    }
    var disc by remember(song.videoId) {
        mutableStateOf((override?.discNumber ?: song.discNumber)?.toString() ?: "")
    }
    var genre by remember(song.videoId) { mutableStateOf(override?.genre?.ifBlank { null } ?: (song.localGenre ?: "")) }
    var year by remember(song.videoId) {
        mutableStateOf(override?.year?.ifBlank { null } ?: (song.releaseYear?.toString() ?: ""))
    }
    var saving by remember(song.videoId) { mutableStateOf(false) }

    val extracted by produceState(ExtractedTags(), song.videoId) {
        value = withContext(Dispatchers.IO) { extractTags(context, song) }
    }
    LaunchedEffect(extracted) {
        if (albumArtist.isBlank()) albumArtist = extracted.albumArtist
        if (genre.isBlank()) genre = extracted.genre
        if (year.isBlank()) year = extracted.year
        if (track.isBlank()) track = extracted.trackNumber
        if (disc.isBlank()) disc = extracted.discNumber
    }

    fun tags() = LocalTagWriter.EditableTags(
        title = title,
        artist = artist,
        album = album,
        albumArtist = albumArtist,
        trackNumber = track.trim().toIntOrNull(),
        discNumber = disc.trim().toIntOrNull(),
        genre = genre,
        year = year,
    )

    var pendingGrant by remember(song.videoId) { mutableStateOf<(() -> Unit)?>(null) }
    val grantLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartIntentSenderForResult(),
    ) { result ->
        val retry = pendingGrant
        pendingGrant = null
        if (result.resultCode == Activity.RESULT_OK && retry != null) {
            retry()
        } else {
            saving = false
        }
    }

    fun save(afterGrant: Boolean) {
        saving = true
        scope.launch {
            when (val result = LocalTagWriter.saveTags(context, song, tags(), afterSystemGrant = afterGrant)) {
                is LocalTagWriter.SaveResult.Saved -> {
                    saving = false
                    Toast.makeText(
                        context,
                        if (result.appOnly) R.string.local_edit_tags_saved_app_only else R.string.local_edit_tags_saved,
                        Toast.LENGTH_LONG,
                    ).show()
                    LocalTagEditorRequest.close()
                }
                is LocalTagWriter.SaveResult.NeedsWritePermission -> {
                    val pendingIntent = MediaStore.createWriteRequest(
                        context.contentResolver,
                        listOf(result.mediaUri),
                    )
                    pendingGrant = { save(afterGrant = true) }
                    grantLauncher.launch(IntentSenderRequest.Builder(pendingIntent.intentSender).build())
                }
                is LocalTagWriter.SaveResult.Error -> {
                    saving = false
                    Toast.makeText(context, result.message, Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    val direct = remember(song.videoId) { LocalTagWriter.supportsDirectFileWrite(song) }

    AlertScaffold(
        hazeState = hazeState,
        onDismiss = LocalTagEditorRequest::close,
        width = 420.dp,
        fitScreen = true,
    ) {
        Column(Modifier.verticalScroll(rememberScrollState())) {
            Text(
                text = stringResource(R.string.edit_tags),
                modifier = Modifier.padding(start = 20.dp, end = 20.dp, top = 20.dp, bottom = 4.dp),
                style = MaterialTheme.typography.titleLarge,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Text(
                text = stringResource(
                    if (direct) R.string.local_edit_tags_note_file else R.string.local_edit_tags_note_app_only,
                ),
                modifier = Modifier.padding(start = 20.dp, end = 20.dp, bottom = 10.dp),
                style = MaterialTheme.typography.bodyMedium.copy(fontSize = 13.sp, lineHeight = 17.sp),
                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.65f),
            )
            TagField(stringResource(R.string.song_title), title, { title = it }, KeyboardType.Text, ImeAction.Next)
            TagField(stringResource(R.string.artist), artist, { artist = it }, KeyboardType.Text, ImeAction.Next)
            TagField(stringResource(R.string.album), album, { album = it }, KeyboardType.Text, ImeAction.Next)
            TagField(stringResource(R.string.album_artist), albumArtist, { albumArtist = it }, KeyboardType.Text, ImeAction.Next)
            TagField(stringResource(R.string.track_number), track, { track = it }, KeyboardType.Number, ImeAction.Next)
            TagField(stringResource(R.string.disc_number), disc, { disc = it }, KeyboardType.Number, ImeAction.Next)
            TagField(stringResource(R.string.genre), genre, { genre = it }, KeyboardType.Text, ImeAction.Next)
            TagField(stringResource(R.string.year), year, { year = it }, KeyboardType.Number, ImeAction.Done)
            Spacer(Modifier.height(8.dp))
        }
        AlertRule()
        AlertAction(
            label = stringResource(R.string.cancel),
            emphasised = false,
            onClick = LocalTagEditorRequest::close,
            enabled = !saving,
        )
        AlertAction(
            label = stringResource(R.string.save),
            emphasised = true,
            onClick = { save(afterGrant = false) },
            enabled = !saving && title.isNotBlank(),
        )
    }
}

@Composable
private fun TagField(
    label: String,
    value: String,
    onValueChange: (String) -> Unit,
    keyboardType: KeyboardType,
    imeAction: ImeAction,
) {
    Column(Modifier.fillMaxWidth().padding(start = 20.dp, end = 20.dp, top = 8.dp)) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f),
        )
        Spacer(Modifier.height(4.dp))
        PillTextField(
            value = value,
            onValueChange = onValueChange,
            placeholder = "",
            keyboardOptions = KeyboardOptions(keyboardType = keyboardType, imeAction = imeAction),
        )
    }
}
