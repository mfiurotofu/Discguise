package com.music.bitchord.data

import android.content.Context
import android.net.Uri
import com.music.bitchord.data.model.Song
import com.music.bitchord.data.model.durationMillis
import dev.auden.library.LocalPlaylists
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.BufferedOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

data class M3uArchiveExportSummary(
    val playlists: Int,
    val exportedTracks: Int,
    val skippedTracks: Int,
)

/**
 * Writes every saved playlist as a local-reference M3U file in one ZIP.
 *
 * The format is the fork's: one `Playlists/<name>-<id>.m3u` per list,
 * `#EXTM3U` over `#EXTINF` lines, each entry pointing at the track's
 * local path or file/content URI. A track with no local file has no
 * honest M3U entry, so it is counted as skipped rather than written as
 * a dead reference.
 *
 * Two differences from the fork's exporter, both forced by this build:
 * playlists come from [LocalPlaylists] already carrying their songs
 * (no id-resolution pass, and only `PLAYLIST`-kind lists are exported
 * -- saved albums stay out), and there is no separate Favorites file,
 * because this build's likes live in the account library page rather
 * than in a local store an exporter can read.
 */
object M3uPlaylistArchiveExporter {
    suspend fun write(context: Context, target: Uri): M3uArchiveExportSummary = withContext(Dispatchers.IO) {
        LocalPlaylists.awaitLoaded()
        val playlists = LocalPlaylists.playlists.value.filter { it.kind == "PLAYLIST" }
        val output = context.contentResolver.openOutputStream(target, "wt")
            ?: error("Could not open the selected ZIP destination")

        var exportedTracks = 0
        var skippedTracks = 0
        ZipOutputStream(BufferedOutputStream(output)).use { zip ->
            playlists.forEach { playlist ->
                val (text, exported, skipped) = render(playlist.songs)
                val entryName = "Playlists/${safeEntryName(playlist.title)}-${safeEntryName(playlist.id).take(12)}.m3u"
                zip.putNextEntry(ZipEntry(entryName))
                zip.write(text.toByteArray(Charsets.UTF_8))
                zip.closeEntry()
                exportedTracks += exported
                skippedTracks += skipped
            }
        }
        M3uArchiveExportSummary(
            playlists = playlists.size,
            exportedTracks = exportedTracks,
            skippedTracks = skippedTracks,
        )
    }

    private fun render(songs: List<Song>): Triple<String, Int, Int> {
        val lines = mutableListOf("#EXTM3U")
        var exported = 0
        var skipped = 0
        songs.forEach { song ->
            val uri = localReference(song.localPath, song.localUri)
            if (uri == null) {
                skipped++
                return@forEach
            }
            val duration = song.durationMillis() / 1_000L
            val display = if (song.artist.isBlank()) song.title else "${song.artist} - ${song.title}"
            lines += "#EXTINF:${if (duration > 0L) duration else -1L},${display.replace('\n', ' ').replace('\r', ' ')}"
            lines += uri
            exported++
        }
        return Triple(lines.joinToString("\n", postfix = "\n"), exported, skipped)
    }

    private fun localReference(path: String?, rawUri: String?): String? {
        path?.takeIf(String::isNotBlank)?.let { return it }
        val parsed = rawUri?.let { runCatching { Uri.parse(it) }.getOrNull() } ?: return null
        return parsed.toString().takeIf { parsed.scheme == "file" || parsed.scheme == "content" }
    }

    private fun safeEntryName(name: String): String = name
        .replace(Regex("[\\\\/:*?\"<>|\\p{Cntrl}]"), "_")
        .trim()
        .trim('.')
        .take(96)
        .ifBlank { "Playlist" }
}
