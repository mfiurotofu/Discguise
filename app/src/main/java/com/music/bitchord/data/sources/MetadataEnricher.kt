package com.music.bitchord.data.sources

import android.content.Context
import android.os.SystemClock
import android.util.AtomicFile
import com.music.bitchord.BuildConfig
import com.music.bitchord.data.Http
import com.music.bitchord.data.TrackLog
import com.music.bitchord.data.model.DetailPage
import com.music.bitchord.data.model.Song
import com.music.bitchord.data.settings.AppSettings
import com.music.bitchord.feature.tageditor.data.musicbrainz.MusicBrainzApi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import okhttp3.Response
import java.io.File
import java.io.IOException
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.resume

/**
 * The metadata enrichment layer: completes what a source never stated.
 *
 * A source's own word is never overwritten — this layer only fills a
 * field the song arrived without (a Bandcamp search row's missing
 * duration, a shared track page's missing album name, an artist page
 * with no bio). Anything it cannot fill with confidence stays blank:
 * a wrong duration is worse than none, so every stage accepts a
 * candidate only on an exact normalised title *and* artist match
 * ([matchKey] equality — the same conservatism the library's seamless
 * artist page applies, one notch looser in punctuation only).
 *
 * Stages, in the order agreed with the listener, each with its own
 * fields rather than every stage hunting every field:
 *  - **Deezer** (public API, no key): duration, album name, album art.
 *  - **MusicBrainz** (no key, via the tag editor's rate-limited
 *    client): the duration (the recording's own), and the release
 *    year when the song already names the album the candidate was
 *    chosen by. Its album is *not* taken: a recording's first
 *    listed release is as often a compilation as the record the song
 *    came from (measured 2026-12-08: Can's "Vitamin C" heads a 2002
 *    chillout compilation, not Ege Bamyasi). What MusicBrainz also
 *    hands over is the recording's MBID, which the next stage reads.
 *    (The band was agreed as "ListenBrainz/MusicBrainz"; ListenBrainz's
 *    lookup endpoint now answers 401 without a user token — measured
 *    2026-12-08 — so the band is served by MusicBrainz alone, and
 *    ListenBrainz stays a documented connection point, not a stage.)
 *  - **TheAudioDB** (shared free key `123` unless a Premium key is
 *    configured): album name and artwork for a recording whose MBID
 *    the MusicBrainz stage found, and — its real strength — an
 *    artist's bio and image for artist pages. Its durations are
 *    deliberately not read; the stages above own that field. The free
 *    tier allows 30 requests a minute, so its calls are spaced past
 *    two seconds and a 429 closes the stage quietly for a minute.
 *  - **Discogs** (the listener's own personal token, or the stage does
 *    not exist): record label and release year, and only for a release
 *    the song already names — a label read off the wrong pressing is
 *    worse than none, so an unknown album means this stage sits out.
 *  - **Last.fm** (the listener's own API key, or the stage does not
 *    exist): whatever duration, album or artwork is still missing.
 *    Last by agreement, and for her currently behind Last.fm's Pro
 *    wall besides — the stage is here for any key a listener supplies.
 *
 * Keys live in the METADATA config's settings (see [MetadataSource]);
 * they are sent only to their own service, and never logged — log
 * lines name stages and fields, never URLs or values.
 *
 * Results are cached on disk by normalised artist/title: a song once
 * asked about is not asked about again. A complete answer is kept
 * without expiry (catalogue facts are stable), a total miss for
 * thirty days (catalogues grow), and a pass some stage failed out of
 * for one day. Enrichment runs off the caller's critical path,
 * isolates every failure, and changes nothing when the layer's
 * switch is off.
 */
object MetadataEnricher {

    private const val TAG = "BitChord"
    private const val USER_AGENT =
        "Discguise/${BuildConfig.VERSION_NAME} (https://github.com/mfiurotofu/Discguise)"
    private const val MAX_RESPONSE_BYTES = 2 * 1024 * 1024
    private const val MAX_CACHE_ENTRIES = 1000
    private const val MAX_LIST_PASS_SONGS = 10
    private const val MISS_TTL_MS = 30L * 24 * 60 * 60 * 1000
    private const val PARTIAL_TTL_MS = 24L * 60 * 60 * 1000
    private const val TDB_MIN_INTERVAL_MS = 2_100L
    private const val TDB_COOLDOWN_MS = 60_000L
    private const val LIGHT_MIN_INTERVAL_MS = 300L
    private const val CACHE_FILE = "metadata_enrichment_cache.json"

    /** The cache format whose song facts were gathered under the current matching rules. */
    private const val CACHE_VERSION = 2

    private val json = Json { ignoreUnknownKeys = true }

    // ── Configuration ────────────────────────────────────────────────

    /** The layer's own config, when it exists and its switch is on. */
    private fun layerConfig(): SourceConfig? =
        SourceRegistry.configs.value.firstOrNull {
            it.kind == SourceKind.METADATA && it.enabled
        }

    /**
     * The settings the stages read: the layer config's stored map with
     * every secret-typed value taken from the secrets store — the map
     * itself never carries one. See [SourceUserSettings.effectiveSettings].
     */
    private fun layerSettings(config: SourceConfig): Map<String, String> =
        SourceUserSettings.effectiveSettings(appContextRef, config)

    private fun discogsToken(settings: Map<String, String>): String? =
        settings["discogs_token"]?.trim()?.takeIf { it.isNotBlank() }

    private fun lastFmKey(settings: Map<String, String>): String? =
        settings["lastfm_api_key"]?.trim()?.takeIf { it.isNotBlank() }

    /** TheAudioDB's key: the listener's Premium key when set, else the shared free key. */
    private fun theAudioDbKey(settings: Map<String, String>): String =
        settings["theaudiodb_api_key"]?.trim()?.takeIf { it.isNotBlank() } ?: "123"

    /**
     * The stages a settings map arms, for [MetadataSource.health] —
     * names presence only; a key's value is never part of the answer.
     */
    internal fun stageSummary(settings: Map<String, String>): String {
        val stages = mutableListOf("Deezer", "MusicBrainz")
        stages += if (settings["theaudiodb_api_key"].isNullOrBlank()) {
            "TheAudioDB (free key)"
        } else {
            "TheAudioDB (Premium key)"
        }
        if (discogsToken(settings) != null) stages += "Discogs"
        if (lastFmKey(settings) != null) stages += "Last.fm"
        return "Enrichment stages: " + stages.joinToString(" · ")
    }

    // ── Facts and matching ───────────────────────────────────────────

    /** What the stages between them established about one recording. */
    private data class Facts(
        val artist: String? = null,
        val albumName: String? = null,
        val durationSec: Int? = null,
        val artworkUrl: String? = null,
        val releaseYear: Int? = null,
        val recordLabel: String? = null,
        val recordingMbid: String? = null,
        val artistMbid: String? = null,
    ) {
        /** [other]'s values into this one's gaps — never over a stated value. */
        fun absorb(other: Facts): Facts = Facts(
            artist = artist ?: other.artist,
            albumName = albumName ?: other.albumName,
            durationSec = durationSec ?: other.durationSec,
            artworkUrl = artworkUrl ?: other.artworkUrl,
            releaseYear = releaseYear ?: other.releaseYear,
            recordLabel = recordLabel ?: other.recordLabel,
            recordingMbid = recordingMbid ?: other.recordingMbid,
            artistMbid = artistMbid ?: other.artistMbid,
        )

        fun isEmpty(): Boolean = artist == null && albumName == null && durationSec == null &&
            artworkUrl == null && releaseYear == null && recordLabel == null
    }

    /**
     * The key two spellings of one name share, for candidate acceptance
     * and cache identity: case folded, every run of non-letters/digits
     * collapsed to one space. Looser than [TrackMatcher.nameKey] only
     * in punctuation — "Vitamin-C" and "Vitamin C" are one title —
     * and no looser: a candidate that differs in a word is a different
     * recording's facts, and they are not taken.
     */
    internal fun matchKey(value: String): String =
        value.lowercase(Locale.ROOT).replace(NON_WORD_RUNS, " ").trim()

    /** Whether [song] arrived missing anything this layer can supply. */
    fun hasGaps(song: Song): Boolean =
        song.artist.isBlank() || song.albumName.isNullOrBlank() ||
            song.durationText.isNullOrBlank() || song.thumbnailUrl.isNullOrBlank() ||
            song.releaseYear == null || song.recordLabel.isNullOrBlank()

    private fun durationText(totalSeconds: Int): String =
        if (totalSeconds >= 3600) {
            "%d:%02d:%02d".format(Locale.ROOT, totalSeconds / 3600, totalSeconds % 3600 / 60, totalSeconds % 60)
        } else {
            "%d:%02d".format(Locale.ROOT, totalSeconds / 60, totalSeconds % 60)
        }

    /** [song] with [facts] laid into its blank fields only. */
    private fun applyFacts(song: Song, facts: Facts): Song {
        var out = song
        if (out.artist.isBlank() && !facts.artist.isNullOrBlank()) {
            out = out.copy(artist = facts.artist)
        }
        if (out.albumName.isNullOrBlank() && !facts.albumName.isNullOrBlank()) {
            out = out.copy(albumName = facts.albumName)
        }
        if (out.durationText.isNullOrBlank() && facts.durationSec != null && facts.durationSec > 0) {
            out = out.copy(durationText = durationText(facts.durationSec))
        }
        if (out.thumbnailUrl.isNullOrBlank() && !facts.artworkUrl.isNullOrBlank()) {
            out = out.copy(thumbnailUrl = facts.artworkUrl)
        }
        if (out.releaseYear == null && facts.releaseYear != null && facts.releaseYear > 0) {
            out = out.copy(releaseYear = facts.releaseYear)
        }
        if (out.recordLabel.isNullOrBlank() && !facts.recordLabel.isNullOrBlank()) {
            out = out.copy(recordLabel = facts.recordLabel)
        }
        return out
    }

    // ── Entry points ─────────────────────────────────────────────────

    /** One song, completed as far as the stages can — the intake path. */
    suspend fun enrich(song: Song): Song = enrichOne(song, deep = true)

    /**
     * A list of songs, completed in the background — the search path.
     * Bounded ([MAX_LIST_PASS_SONGS]) and shallower than [enrich]:
     * list rows show artist, album, duration and artwork, so the
     * year-hunting a single intake can afford is not spent here.
     */
    suspend fun enrichAll(songs: List<Song>): List<Song> {
        if (layerConfig() == null) return songs
        var budget = MAX_LIST_PASS_SONGS
        return songs.map { song ->
            if (budget <= 0 || !hasGaps(song)) {
                song
            } else {
                budget--
                enrichOne(song, deep = false)
            }
        }
    }

    private suspend fun enrichOne(song: Song, deep: Boolean): Song {
        val config = layerConfig() ?: return song
        if (!hasGaps(song)) return song
        val key = cacheKey(song)
        val cached = cacheRead(key)
        if (cached != null && cached.usable()) {
            return applyFacts(song, cached.facts)
        }
        val (facts, partial) = gatherFacts(song, deep, layerSettings(config))
        cacheWrite(key, facts, partial)
        val enriched = applyFacts(song, facts)
        if (enriched != song) {
            val filled = buildList {
                if (song.artist.isBlank() && enriched.artist.isNotBlank()) add("artist")
                if (song.albumName.isNullOrBlank() && !enriched.albumName.isNullOrBlank()) add("album")
                if (song.durationText.isNullOrBlank() && !enriched.durationText.isNullOrBlank()) add("duration")
                if (song.thumbnailUrl.isNullOrBlank() && !enriched.thumbnailUrl.isNullOrBlank()) add("artwork")
                if (song.releaseYear == null && enriched.releaseYear != null) add("year")
                if (song.recordLabel.isNullOrBlank() && !enriched.recordLabel.isNullOrBlank()) add("label")
            }
            TrackLog.d(TAG, "enrich: '${song.title.take(48)}' filled ${filled.joinToString()}")
        }
        return enriched
    }

    /**
     * An artist page, completed from the artist-shaped stages: bio and
     * image are TheAudioDB's strength (Last.fm's artist page behind a
     * key), asked by name and accepted on a name match only. The page
     * here is the mother's [DetailPage]: its editorial description is
     * the bio's seat and its header thumbnail the image's — blanks
     * only, as everywhere in this layer.
     */
    suspend fun enrichArtistPage(page: DetailPage): DetailPage {
        val config = layerConfig() ?: return page
        if (page.title.isBlank()) return page
        if (!page.description.isNullOrBlank() && !page.thumbnailUrl.isNullOrBlank()) return page
        val settings = layerSettings(config)
        val key = "artist|" + matchKey(page.title)
        val cached = artistCacheRead(key)
        if (cached != null && cached.usable()) {
            return page.copy(
                description = page.description?.takeIf { it.isNotBlank() } ?: cached.bio,
                thumbnailUrl = page.thumbnailUrl?.takeIf { it.isNotBlank() } ?: cached.imageUrl,
            )
        }
        var bio: String? = null
        var image: String? = null
        var partial = false
        val tdb = try {
            theAudioDbArtist(page.title, settings)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            partial = true
            null
        }
        if (tdb != null) {
            bio = tdb.first
            image = tdb.second
        }
        val lastFm = lastFmKey(settings)
        if ((bio == null || image == null) && lastFm != null) {
            val lfm = try {
                lastFmArtist(page.title, lastFm)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                partial = true
                null
            }
            if (lfm != null) {
                bio = bio ?: lfm.first
                image = image ?: lfm.second
            }
        }
        artistCacheWrite(key, bio, image, partial)
        return page.copy(
            description = page.description?.takeIf { it.isNotBlank() } ?: bio,
            thumbnailUrl = page.thumbnailUrl?.takeIf { it.isNotBlank() } ?: image,
        )
    }

    // ── The stage walk ───────────────────────────────────────────────

    /**
     * Asks the stages in order, each only while it can still
     * contribute, and returns what they established between them plus
     * whether any stage failed out (which shortens the cache's trust
     * in the answer — see the cache section).
     */
    private suspend fun gatherFacts(
        song: Song,
        deep: Boolean,
        settings: Map<String, String>,
    ): Pair<Facts, Boolean> {
        var facts = Facts()
        var partial = false

        fun needArtist() = song.artist.isBlank() && facts.artist == null
        fun needAlbum() = song.albumName.isNullOrBlank() && facts.albumName == null
        fun needDuration() = song.durationText.isNullOrBlank() && facts.durationSec == null
        fun needArtwork() = song.thumbnailUrl.isNullOrBlank() && facts.artworkUrl == null
        fun needYear() = song.releaseYear == null && facts.releaseYear == null
        fun needLabel() = song.recordLabel.isNullOrBlank() && facts.recordLabel == null

        suspend fun stage(name: String, block: suspend () -> Facts?): Facts? =
            try {
                block()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                partial = true
                TrackLog.w(TAG, "enrich: $name failed (${error.javaClass.simpleName})")
                null
            }

        if (needArtist() || needAlbum() || needDuration() || needArtwork()) {
            stage("Deezer") { deezerFacts(song) }?.let { facts = facts.absorb(it) }
        }
        // MusicBrainz is the polite stage (its client spaces calls a
        // second apart), so it is asked only for what it alone — or
        // its MBIDs, through TheAudioDB — can still supply.
        if (needDuration() || needAlbum() || needArtwork() || (deep && needYear())) {
            stage("MusicBrainz") { musicBrainzFacts(song) }?.let { facts = facts.absorb(it) }
        }
        if (facts.recordingMbid != null && (needAlbum() || needArtwork())) {
            stage("TheAudioDB") { theAudioDbTrackFacts(facts.recordingMbid!!, settings) }
                ?.let { facts = facts.absorb(it) }
        }
        val token = discogsToken(settings)
        if (token != null && (needLabel() || needYear())) {
            // Discogs reads pressings of a named release; with no album
            // known — the song's own or an earlier stage's — it sits out.
            val album = song.albumName?.takeIf { it.isNotBlank() } ?: facts.albumName
            if (album != null) {
                stage("Discogs") { discogsFacts(song, album, token) }
                    ?.let { facts = facts.absorb(it) }
            }
        }
        val key = lastFmKey(settings)
        if (key != null && (needDuration() || needAlbum() || needArtwork())) {
            stage("Last.fm") { lastFmFacts(song, key) }?.let { facts = facts.absorb(it) }
        }
        return facts to partial
    }

    // ── Stages ───────────────────────────────────────────────────────

    /** Deezer: one catalogue search; duration, album and cover off an exact match. */
    private suspend fun deezerFacts(song: Song): Facts? {
        val query = listOf(song.artist, song.title)
            .filter { it.isNotBlank() }.joinToString(" ")
        if (query.isBlank()) return null
        val url = "https://api.deezer.com/search".toHttpUrl().newBuilder()
            .addQueryParameter("q", query)
            .addQueryParameter("limit", "10")
            .build()
        val (_, answer) = getJson("deezer", url, LIGHT_MIN_INTERVAL_MS) ?: return null
        val rows = answer?.get("data")?.jsonArray ?: return null
        for (row in rows) {
            val item = row.jsonObject
            val title = item["title"]?.jsonPrimitive?.contentOrNull ?: continue
            if (matchKey(title) != matchKey(song.title)) continue
            val artist = item["artist"]?.jsonObject
                ?.get("name")?.jsonPrimitive?.contentOrNull.orEmpty()
            if (song.artist.isNotBlank() && matchKey(artist) != matchKey(song.artist)) continue
            val album = item["album"]?.jsonObject
            TrackLog.d(TAG, "enrich: Deezer matched '${song.title.take(48)}'")
            return Facts(
                artist = artist.takeIf { song.artist.isBlank() && it.isNotBlank() },
                albumName = album?.get("title")?.jsonPrimitive?.contentOrNull
                    ?.takeIf { it.isNotBlank() },
                durationSec = item["duration"]?.jsonPrimitive?.intOrNull
                    ?.takeIf { it > 0 },
                artworkUrl = album?.get("cover_big")?.jsonPrimitive?.contentOrNull
                    ?: album?.get("cover_medium")?.jsonPrimitive?.contentOrNull,
            )
        }
        return null
    }

    /**
     * MusicBrainz, through the tag editor's client — its rate limit
     * (one request a second, shared with the editor) and its candidate
     * scoring come with it. Duration and year only, plus the MBIDs the
     * TheAudioDB stage reads; the album is not taken (see the class
     * doc).
     */
    private suspend fun musicBrainzFacts(song: Song): Facts? {
        val candidates = MusicBrainzApi.search(
            song = song,
            title = song.title,
            artist = song.artist,
            album = song.albumName.orEmpty(),
        )
        val match = candidates.firstOrNull { candidate ->
            matchKey(candidate.title) == matchKey(song.title) &&
                (song.artist.isBlank() || matchKey(candidate.artist) == matchKey(song.artist))
        } ?: return null
        TrackLog.d(TAG, "enrich: MusicBrainz matched '${song.title.take(48)}'")
        // The year is taken only when the song names the album the
        // candidate was chosen by: the candidate's year falls back to
        // its chosen release's date, and for an album-less song that
        // release can be a compilation the recording once appeared
        // on (measured 2026-12-08 — see the class doc). The duration
        // needs no such guard: it is the recording's own, whichever
        // release carries it — though with neither album nor duration
        // known, a same-titled alternate recording (a live cut) can
        // still be the match; that ambiguity is the stage's known
        // limit, bounded by the exact title+artist rule.
        val yearTrusted = !song.albumName.isNullOrBlank() &&
            matchKey(match.album) == matchKey(song.albumName!!)
        return Facts(
            durationSec = match.durationMs?.let { (it / 1000).toInt() }?.takeIf { it > 0 },
            releaseYear = if (yearTrusted) match.year.takeIf { it > 0 } else null,
            recordingMbid = match.recordingId,
            artistMbid = match.artistId,
        )
    }

    /**
     * TheAudioDB by recording MBID: the album name and track art of a
     * recording the MusicBrainz stage identified. Durations are not
     * read here — that field belongs to the stages above.
     */
    private suspend fun theAudioDbTrackFacts(recordingMbid: String, settings: Map<String, String>): Facts? {
        val url = "https://www.theaudiodb.com/api/v1/json/${theAudioDbKey(settings)}/track-mb.php"
            .toHttpUrl().newBuilder()
            .addQueryParameter("i", recordingMbid)
            .build()
        val answer = theAudioDbGet(url) ?: return null
        val track = answer["track"]?.jsonArray?.firstOrNull()?.jsonObject ?: return null
        TrackLog.d(TAG, "enrich: TheAudioDB matched a recording")
        return Facts(
            albumName = track["strAlbum"]?.jsonPrimitive?.contentOrNull
                ?.takeIf { it.isNotBlank() },
            artworkUrl = track["strTrackThumb"]?.jsonPrimitive?.contentOrNull
                ?.takeIf { it.isNotBlank() },
        )
    }

    /** TheAudioDB by artist name: (bio, image) — Japanese biography first when it has one. */
    private suspend fun theAudioDbArtist(name: String, settings: Map<String, String>): Pair<String?, String?>? {
        val url = "https://www.theaudiodb.com/api/v1/json/${theAudioDbKey(settings)}/search.php"
            .toHttpUrl().newBuilder()
            .addQueryParameter("s", name)
            .build()
        val answer = theAudioDbGet(url) ?: return null
        val artists = answer["artists"]?.jsonArray ?: return null
        for (row in artists) {
            val artist = row.jsonObject
            val found = artist["strArtist"]?.jsonPrimitive?.contentOrNull ?: continue
            if (matchKey(found) != matchKey(name)) continue
            val bio = artist["strBiographyJP"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
                ?: artist["strBiographyEN"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
            val image = artist["strArtistThumb"]?.jsonPrimitive?.contentOrNull
                ?.takeIf { it.isNotBlank() }
            TrackLog.d(TAG, "enrich: TheAudioDB matched artist '${name.take(48)}'")
            return bio to image
        }
        return null
    }

    /**
     * Discogs: the label and year of the release the song names. The
     * token rides in a header, never a URL, and is never logged.
     */
    private suspend fun discogsFacts(song: Song, album: String, token: String): Facts? {
        val query = listOf(song.artist, album).filter { it.isNotBlank() }.joinToString(" ")
        val url = "https://api.discogs.com/database/search".toHttpUrl().newBuilder()
            .addQueryParameter("q", query)
            .addQueryParameter("type", "release")
            .addQueryParameter("per_page", "5")
            .build()
        val (_, answer) = getJson(
            "discogs",
            url,
            LIGHT_MIN_INTERVAL_MS,
            headers = mapOf("Authorization" to "Discogs token=$token"),
        ) ?: return null
        val rows = answer?.get("results")?.jsonArray ?: return null
        for (row in rows) {
            val item = row.jsonObject
            // A search result's title is "Artist - Release"; both
            // halves must be the song's own before its label is taken.
            val title = item["title"]?.jsonPrimitive?.contentOrNull ?: continue
            val artistPart = title.substringBefore(" - ", missingDelimiterValue = "")
            val albumPart = title.substringAfter(" - ", missingDelimiterValue = "")
            if (artistPart.isBlank() || albumPart.isBlank()) continue
            if (song.artist.isNotBlank() && matchKey(artistPart) != matchKey(song.artist)) continue
            if (matchKey(albumPart) != matchKey(album)) continue
            TrackLog.d(TAG, "enrich: Discogs matched '${album.take(48)}'")
            return Facts(
                recordLabel = item["label"]?.jsonArray?.firstOrNull()
                    ?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() },
                releaseYear = item["year"]?.jsonPrimitive?.contentOrNull?.toIntOrNull()
                    ?.takeIf { it > 0 },
            )
        }
        return null
    }

    /** Last.fm track facts: duration, album and album art still missing when this stage runs. */
    private suspend fun lastFmFacts(song: Song, apiKey: String): Facts? {
        if (song.artist.isBlank()) return null
        val url = "https://ws.audioscrobbler.com/2.0/".toHttpUrl().newBuilder()
            .addQueryParameter("method", "track.getinfo")
            .addQueryParameter("api_key", apiKey)
            .addQueryParameter("artist", song.artist)
            .addQueryParameter("track", song.title)
            .addQueryParameter("autocorrect", "0")
            .addQueryParameter("format", "json")
            .build()
        // The URL carries the key: it is never logged, here or anywhere.
        val (_, answer) = getJson("lastfm", url, LIGHT_MIN_INTERVAL_MS) ?: return null
        val track = answer?.get("track")?.jsonObject ?: return null
        val name = track["name"]?.jsonPrimitive?.contentOrNull ?: return null
        if (matchKey(name) != matchKey(song.title)) return null
        val artist = track["artist"]?.jsonObject
            ?.get("name")?.jsonPrimitive?.contentOrNull.orEmpty()
        if (matchKey(artist) != matchKey(song.artist)) return null
        val album = track["album"]?.jsonObject
        val artwork = album?.get("image")?.jsonArray
            ?.mapNotNull { it.jsonObject["#text"]?.jsonPrimitive?.contentOrNull }
            ?.lastOrNull { it.isNotBlank() }
        TrackLog.d(TAG, "enrich: Last.fm matched '${song.title.take(48)}'")
        return Facts(
            albumName = album?.get("title")?.jsonPrimitive?.contentOrNull
                ?.takeIf { it.isNotBlank() },
            durationSec = track["duration"]?.jsonPrimitive?.contentOrNull
                ?.toLongOrNull()?.let { (it / 1000).toInt() }?.takeIf { it > 0 },
            artworkUrl = artwork,
        )
    }

    /** Last.fm artist facts: (bio summary with its links stripped, largest image). */
    private suspend fun lastFmArtist(name: String, apiKey: String): Pair<String?, String?>? {
        val url = "https://ws.audioscrobbler.com/2.0/".toHttpUrl().newBuilder()
            .addQueryParameter("method", "artist.getinfo")
            .addQueryParameter("api_key", apiKey)
            .addQueryParameter("artist", name)
            .addQueryParameter("autocorrect", "0")
            .addQueryParameter("format", "json")
            .build()
        val (_, answer) = getJson("lastfm", url, LIGHT_MIN_INTERVAL_MS) ?: return null
        val artist = answer?.get("artist")?.jsonObject ?: return null
        val found = artist["name"]?.jsonPrimitive?.contentOrNull ?: return null
        if (matchKey(found) != matchKey(name)) return null
        val bio = artist["bio"]?.jsonObject
            ?.get("summary")?.jsonPrimitive?.contentOrNull
            ?.replace(HTML_TAG_RUNS, "")?.trim()?.takeIf { it.isNotBlank() }
        val image = artist["image"]?.jsonArray
            ?.mapNotNull { it.jsonObject["#text"]?.jsonPrimitive?.contentOrNull }
            ?.lastOrNull { it.isNotBlank() }
        TrackLog.d(TAG, "enrich: Last.fm matched artist '${name.take(48)}'")
        return bio to image
    }

    // ── HTTP ─────────────────────────────────────────────────────────

    private val gate = Mutex()
    private val lastCallAt = ConcurrentHashMap<String, Long>()
    @Volatile private var theAudioDbCooldownUntil = 0L

    /**
     * One spaced, bounded JSON GET on the lyrics client — the client
     * that carries no server credentials, which is the right one for
     * public catalogues. Answers (status, body); a transport failure
     * is (0, null). [stage] keys the spacing and is all a log line
     * ever names: some stages' URLs carry a key, and no URL is logged.
     */
    private suspend fun getJson(
        stage: String,
        url: HttpUrl,
        minIntervalMs: Long,
        headers: Map<String, String> = emptyMap(),
    ): Pair<Int, JsonObject?>? {
        if (minIntervalMs > 0) {
            gate.withLock {
                val last = lastCallAt[stage] ?: 0L
                val wait = last + minIntervalMs - SystemClock.elapsedRealtime()
                if (wait > 0) delay(wait)
                lastCallAt[stage] = SystemClock.elapsedRealtime()
            }
        }
        val request = Request.Builder()
            .url(url)
            .header("Accept", "application/json")
            .header("User-Agent", USER_AGENT)
            .apply { headers.forEach { (name, value) -> header(name, value) } }
            .get()
            .build()
        return suspendCancellableCoroutine { continuation ->
            val call = Http.client.newCall(request)
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (continuation.isActive) continuation.resume(0 to null)
                }

                override fun onResponse(call: Call, response: Response) {
                    val parsed = response.use {
                        if (!it.isSuccessful) {
                            null
                        } else {
                            runCatching {
                                val bytes = readBounded(
                                    it.body.byteStream(),
                                    MAX_RESPONSE_BYTES.toLong(),
                                )
                                json.parseToJsonElement(String(bytes, Charsets.UTF_8)).jsonObject
                            }.getOrNull()
                        }
                    }
                    if (continuation.isActive) continuation.resume(response.code to parsed)
                }
            })
        }
    }

    /**
     * TheAudioDB's GET, with its free-tier manners: calls spaced past
     * two seconds, and a 429 closes the stage for a minute rather
     * than being argued with.
     */
    private suspend fun theAudioDbGet(url: HttpUrl): JsonObject? {
        if (SystemClock.elapsedRealtime() < theAudioDbCooldownUntil) return null
        val (status, answer) = getJson("theaudiodb", url, TDB_MIN_INTERVAL_MS) ?: return null
        if (status == 429) {
            theAudioDbCooldownUntil = SystemClock.elapsedRealtime() + TDB_COOLDOWN_MS
            TrackLog.d(TAG, "enrich: TheAudioDB asked for a pause; stage resting")
            return null
        }
        return answer
    }

    // ── Cache ────────────────────────────────────────────────────────

    @Serializable
    private data class SongEntry(
        val artist: String? = null,
        val albumName: String? = null,
        val durationSec: Int? = null,
        val artworkUrl: String? = null,
        val releaseYear: Int? = null,
        val recordLabel: String? = null,
        val storedAtEpochMs: Long = 0,
        val miss: Boolean = false,
        val partial: Boolean = false,
    ) {
        val facts: Facts
            get() = Facts(artist, albumName, durationSec, artworkUrl, releaseYear, recordLabel)

        /** Whether this entry may still answer without asking again. */
        fun usable(now: Long = System.currentTimeMillis()): Boolean = when {
            partial -> now - storedAtEpochMs < PARTIAL_TTL_MS
            miss -> now - storedAtEpochMs < MISS_TTL_MS
            else -> true
        }
    }

    @Serializable
    private data class ArtistEntry(
        val bio: String? = null,
        val imageUrl: String? = null,
        val storedAtEpochMs: Long = 0,
        val miss: Boolean = false,
        val partial: Boolean = false,
    ) {
        fun usable(now: Long = System.currentTimeMillis()): Boolean = when {
            partial -> now - storedAtEpochMs < PARTIAL_TTL_MS
            miss -> now - storedAtEpochMs < MISS_TTL_MS
            else -> true
        }
    }

    @Serializable
    private data class CacheFile(
        val version: Int = 1,
        val songs: Map<String, SongEntry> = emptyMap(),
        val artists: Map<String, ArtistEntry> = emptyMap(),
    )

    private var cacheFileRef: AtomicFile? = null
    @Volatile private var appContextRef: Context? = null
    private var songCache: MutableMap<String, SongEntry> = mutableMapOf()
    private var artistCache: MutableMap<String, ArtistEntry> = mutableMapOf()
    private val cacheLock = Any()

    /** Loads the on-disk cache; called from [SourceRegistry.init]. */
    fun init(context: Context) {
        appContextRef = context.applicationContext
        val file = AtomicFile(File(context.applicationContext.filesDir, CACHE_FILE))
        cacheFileRef = file
        synchronized(cacheLock) {
            val loaded = runCatching {
                val text = file.openRead().use { it.readBytes().toString(Charsets.UTF_8) }
                json.decodeFromString(CacheFile.serializer(), text)
            }.getOrNull() ?: return
            // Song facts gathered before the matching rules were
            // tightened (cache version 1) are not re-trusted: a fact
            // absorbed from a wrong match would otherwise be served
            // forever under the new rules. They are dropped here and
            // gathered again on demand. Artist entries stand - the
            // artist stages accept on an exact name match only, which
            // the tightening did not change.
            songCache = if (loaded.version >= CACHE_VERSION) loaded.songs.toMutableMap() else mutableMapOf()
            artistCache = loaded.artists.toMutableMap()
        }
    }

    private fun cacheKey(song: Song): String {
        val artistPart = matchKey(song.artist)
        val albumPart = if (artistPart.isEmpty()) matchKey(song.albumName.orEmpty()) else ""
        return "$artistPart|${matchKey(song.title)}|$albumPart"
    }

    private fun cacheRead(key: String): SongEntry? =
        synchronized(cacheLock) { songCache[key] }

    private fun artistCacheRead(key: String): ArtistEntry? =
        synchronized(cacheLock) { artistCache[key] }

    private suspend fun cacheWrite(key: String, facts: Facts, partial: Boolean) {
        val entry = SongEntry(
            artist = facts.artist,
            albumName = facts.albumName,
            durationSec = facts.durationSec,
            artworkUrl = facts.artworkUrl,
            releaseYear = facts.releaseYear,
            recordLabel = facts.recordLabel,
            storedAtEpochMs = System.currentTimeMillis(),
            miss = facts.isEmpty(),
            partial = partial,
        )
        synchronized(cacheLock) { songCache[key] = entry }
        persistCache()
    }

    private suspend fun artistCacheWrite(key: String, bio: String?, image: String?, partial: Boolean) {
        val entry = ArtistEntry(
            bio = bio,
            imageUrl = image,
            storedAtEpochMs = System.currentTimeMillis(),
            miss = bio == null && image == null,
            partial = partial,
        )
        synchronized(cacheLock) { artistCache[key] = entry }
        persistCache()
    }

    /**
     * Writes the cache out, oldest-first-trimmed to the cap. A failed
     * write costs the cache, never the caller: the facts were already
     * applied to the song in hand.
     */
    private suspend fun persistCache() = withContext(Dispatchers.IO) {
        val file = cacheFileRef ?: return@withContext
        runCatching {
            val snapshot = synchronized(cacheLock) {
                fun <T> Map<String, T>.trimmed(): Map<String, T> =
                    if (size <= MAX_CACHE_ENTRIES) this
                    else entries.sortedBy { (it.value as Any).let { v ->
                        when (v) {
                            is SongEntry -> v.storedAtEpochMs
                            is ArtistEntry -> v.storedAtEpochMs
                            else -> 0L
                        }
                    } }.takeLast(MAX_CACHE_ENTRIES).associate { it.key to it.value }
                CacheFile(version = CACHE_VERSION, songs = songCache.trimmed(), artists = artistCache.trimmed())
            }
            val text = json.encodeToString(CacheFile.serializer(), snapshot)
            val stream = file.startWrite()
            try {
                stream.write(text.toByteArray(Charsets.UTF_8))
                file.finishWrite(stream)
            } catch (error: Exception) {
                file.failWrite(stream)
                throw error
            }
        }
    }

    private val NON_WORD_RUNS = Regex("[^\\p{L}\\p{N}]+")
    private val HTML_TAG_RUNS = Regex("<[^>]+>")
}
