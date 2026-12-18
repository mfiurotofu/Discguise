package com.music.bitchord.data.sources

import android.content.Context
import com.music.bitchord.data.LocalGroups
import com.music.bitchord.data.LocalMediaRepository
import com.music.bitchord.data.model.BrowseItem
import com.music.bitchord.data.model.SearchFilter
import com.music.bitchord.data.model.SearchResult
import com.music.bitchord.data.model.Song
import com.music.bitchord.data.sortedForAlbum
import dev.auden.offline.OfflineSearch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * The music on this device, as a source among the sources.
 *
 * Local files used to live outside the registry altogether — indexed
 * into the library by [com.music.bitchord.data.LocalMediaRepository]
 * and answered for by the on-device pool behind
 * [OfflineSearch] — so the Sources screen had no row for them and the
 * search window no scope. This wraps that same pool as a
 * [MusicSource]: the pool is downloads, the device's own files and the
 * wholly cached songs, in that order of completeness, deduped by the
 * pool itself.
 *
 * The songs are handed out **as the pool holds them** — a device file
 * keeps its `content://` id and its `localUri`, a downloaded song its
 * YouTube id — never re-tagged with this source's track key. Their
 * identity is the library's identity: the same recording found here
 * and in the Library is one song, with one like state and one history,
 * and it plays by the local path it already had. [stream] exists for
 * the resolver's cross-source walk, which asks a source for the stream
 * behind a row its search returned: it answers with the file's own
 * URI, or nothing — a miss, not an error — for a row that has none.
 */
class LocalMusicSource(
    override val config: SourceConfig,
    private val appContext: Context?,
) : MusicSource, SourceRegistry.ConfigBacked {

    override val configId: String get() = config.id
    override val kind: SourceKind get() = SourceKind.LOCAL
    override val displayName: String get() = config.label.ifBlank { SourceKind.LOCAL.label }

    private fun context(): Context? = appContext?.applicationContext ?: appContext

    /**
     * The one thing that can be wrong with this source is the system's
     * own gate: without the audio permission the device's files cannot
     * be read at all. Downloads and the cache still answer then — the
     * pool reads what it may — but the source says what is missing
     * rather than quietly searching half of itself.
     */
    override suspend fun health(): SourceHealth {
        val context = context() ?: return SourceHealth.Unreachable("No application context")
        return if (LocalMediaRepository.hasStoragePermission(context)) {
            SourceHealth.Ok()
        } else {
            SourceHealth.Rejected(
                "Android has not granted access to this device's audio. " +
                    "Allow it in the system settings so the files here can be searched.",
            )
        }
    }

    override suspend fun search(
        query: String,
        limit: Int,
        waitForAll: Boolean,
        request: StreamRequest?,
        target: TrackMatcher.Target?,
    ): List<Song> = withContext(Dispatchers.IO) {
        val context = context() ?: return@withContext emptyList()
        if (query.isBlank()) return@withContext emptyList()
        // The pool's own ranking — title first, then artist, then
        // album — which is the order the Library's search has always
        // answered in.
        runCatching { OfflineSearch.search(context, query, SearchFilter.SONGS) }
            .getOrDefault(emptyList())
            .mapNotNull { (it as? SearchResult.Track)?.song }
            .take(limit)
    }

    /** Albums of the pool, as the folder pages the library opens: a row's id is a [LocalGroups] page id. */
    override suspend fun searchAlbums(query: String, limit: Int): List<BrowseItem> =
        withContext(Dispatchers.IO) {
            val context = context() ?: return@withContext emptyList()
            if (query.isBlank()) return@withContext emptyList()
            runCatching { OfflineSearch.search(context, query, SearchFilter.ALBUMS) }
                .getOrDefault(emptyList())
                .mapNotNull { (it as? SearchResult.Browse)?.item }
                .take(limit)
        }

    /**
     * One album row's tracks. A [LocalGroups] page id resolves through
     * the groupings themselves, so the page opened from here lists
     * exactly what the same album's page in the Library lists; any
     * other id is read as the album's name.
     */
    override suspend fun albumTracks(albumId: String): List<Song> =
        withContext(Dispatchers.IO) {
            val context = context() ?: return@withContext emptyList()
            val pool = runCatching { OfflineSearch.songs(context) }.getOrDefault(emptyList())
            if (albumId.startsWith(LocalGroups.PREFIX)) {
                LocalGroups.songsOf(albumId, pool)
            } else {
                pool.filter { LocalGroups.albumKey(it.albumName) == LocalGroups.albumKey(albumId) }
                    .sortedForAlbum()
            }
        }

    override suspend fun stream(trackId: String, request: StreamRequest): SourceStream? =
        withContext(Dispatchers.IO) {
            val context = context() ?: return@withContext null
            val song = runCatching { OfflineSearch.songs(context) }.getOrDefault(emptyList())
                .firstOrNull { it.videoId == trackId } ?: return@withContext null
            val uri = song.localUri ?: return@withContext null
            SourceStream(url = uri)
        }
}
