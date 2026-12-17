package com.music.bitchord.data.sources

import com.music.bitchord.data.model.BrowseItem
import com.music.bitchord.data.model.BrowseType
import com.music.bitchord.data.model.Song
import com.music.bitchord.data.settings.AppSettings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody
import java.io.IOException
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Adapter for Jamendo's Creative Commons catalogue, over its official API.
 *
 * The API refuses every call without a registered `client_id` (measured:
 * `Jamendo Api Invalid Client Id Error`), and **no key is bundled with
 * this app** — not Jamendo's website key, not anyone's. The id used here
 * is the listener's own, read from this source's user settings
 * (`SourceConfig.settings["client_id"]`, entered in the source editor;
 * schema declared in [SourceUserSettings]). With none configured the
 * source says so in
 * [health] and searches nothing, rather than failing silently.
 *
 * Ported from the MusicBeatSP fork's source of the same name for
 * Discguise. Two contract differences from the fork are absorbed here:
 * Auden has no shared `Http` helper, so the plumbing below is this
 * source's own, in the Internet Archive source's shape; and the fork's
 * `homeShelves` is not carried — Auden's [MusicSource] contract asks
 * for no home feed (home stays with YouTube, the only source that has
 * one), so the popular shelf waits for a contract that can hold it.
 */
class JamendoSource(
    override val config: SourceConfig,
) : MusicSource, SourceRegistry.ConfigBacked {

    override val configId: String get() = config.id
    override val kind: SourceKind get() = SourceKind.JAMENDO
    override val displayName: String get() = config.label.ifBlank { SourceKind.JAMENDO.label }

    private val clientId: String? =
        config.settings["client_id"]?.trim()?.takeIf { it.isNotBlank() }

    override suspend fun health(): SourceHealth = withContext(Dispatchers.IO) {
        if (AppSettings.offlineForced.value) return@withContext SourceHealth.Unreachable("Offline mode is enabled")
        val id = clientId ?: return@withContext SourceHealth.Rejected(
            "Jamendo's API needs your own client_id — none is configured for this source",
        )
        val probe = fetchJson(apiUrl(id, "artists", mapOf("limit" to "1")))
        if (probe != null && apiStatusOk(probe)) SourceHealth.Ok()
        else SourceHealth.Rejected("Jamendo did not accept the configured client_id")
    }

    override suspend fun search(
        query: String,
        limit: Int,
        waitForAll: Boolean,
        request: StreamRequest?,
        target: TrackMatcher.Target?,
    ): List<Song> =
        withContext(Dispatchers.IO) {
            if (query.isBlank() || AppSettings.offlineForced.value) return@withContext emptyList()
            val id = clientId ?: return@withContext emptyList()
            val url = apiUrl(
                id, "tracks",
                mapOf(
                    "search" to query.trim().take(MAX_QUERY_LENGTH),
                    "limit" to limit.coerceIn(1, MAX_RESULTS).toString(),
                    "include" to "musicinfo",
                ),
            )
            val json = fetchJson(url) ?: return@withContext emptyList()
            if (!apiStatusOk(json)) return@withContext emptyList()
            val results = json["results"]?.jsonArray ?: return@withContext emptyList()
            results.mapNotNull { element -> trackSong(element.jsonObject) }
        }

    /**
     * Albums the catalogue files under one tag, as rows to open — the
     * API's own `tags` filter on its albums listing, read in the
     * catalogue's tag form: lowercased with every run of
     * non-alphanumerics folded away, the shape its published tags take
     * ("hip-hop" and "hip hop" both name the tag it keeps as "hiphop").
     * A tag the catalogue does not hold answers empty, as does every
     * call made without the listener's own client_id (see the class
     * doc) — a missing shelf, never a failure aimed at the screen.
     */
    override suspend fun tagAlbums(tag: String): List<BrowseItem> =
        withContext(Dispatchers.IO) {
            if (AppSettings.offlineForced.value) return@withContext emptyList()
            val id = clientId ?: return@withContext emptyList()
            val norm = normalizeTagName(tag)
            if (norm.isEmpty()) return@withContext emptyList()
            val url = apiUrl(
                id, "albums",
                mapOf(
                    "tags" to norm,
                    "limit" to TAG_ALBUM_LIMIT.toString(),
                ),
            )
            val json = fetchJson(url) ?: return@withContext emptyList()
            if (!apiStatusOk(json)) return@withContext emptyList()
            val results = json["results"]?.jsonArray ?: return@withContext emptyList()
            results.mapNotNull { element ->
                val album = element.jsonObject
                val albumId = album["id"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }
                    ?: return@mapNotNull null
                val title = album["name"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }
                    ?: return@mapNotNull null
                BrowseItem(
                    browseId = albumId,
                    title = title,
                    subtitle = album["artist_name"]?.jsonPrimitive?.content.orEmpty(),
                    thumbnailUrl = album["image"]?.jsonPrimitive?.content
                        ?.takeIf { it != "null" && it.isNotBlank() },
                    type = BrowseType.ALBUM,
                )
            }
        }

    /** One tag album's tracks, fetched when its row is opened. */
    override suspend fun albumTracks(albumId: String): List<Song> =
        withContext(Dispatchers.IO) {
            if (AppSettings.offlineForced.value) return@withContext emptyList()
            val id = clientId ?: return@withContext emptyList()
            if (!albumId.all { it.isDigit() }) return@withContext emptyList()
            val url = apiUrl(
                id, "tracks",
                mapOf(
                    "album_id" to albumId,
                    "limit" to MAX_RESULTS.toString(),
                    "include" to "musicinfo",
                ),
            )
            val json = fetchJson(url) ?: return@withContext emptyList()
            if (!apiStatusOk(json)) return@withContext emptyList()
            val results = json["results"]?.jsonArray ?: return@withContext emptyList()
            results.mapNotNull { element -> trackSong(element.jsonObject) }
        }

    /** A tag as Jamendo's catalogue names it — see [tagAlbums]. */
    private fun normalizeTagName(tag: String): String =
        tag.trim().lowercase(Locale.ROOT).replace(Regex("[^a-z0-9]+"), "")

    /** One API track object as a song in this source's key space. */
    private fun trackSong(track: JsonObject): Song? {
        val trackId = track["id"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }
            ?: return null
        val title = track["name"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }
            ?: return null
        return Song(
            videoId = SourceRegistry.trackKey(config.id, trackId),
            title = title,
            artist = track["artist_name"]?.jsonPrimitive?.content.orEmpty(),
            albumName = track["album_name"]?.jsonPrimitive?.content,
            thumbnailUrl = track["image"]?.jsonPrimitive?.content?.takeIf { it != "null" && it.isNotBlank() }
                ?: track["album_image"]?.jsonPrimitive?.content?.takeIf { it != "null" && it.isNotBlank() },
            durationText = durationText(track["duration"]?.jsonPrimitive?.content?.toIntOrNull()),
        )
    }

    override suspend fun stream(trackId: String, request: StreamRequest): SourceStream? =
        withContext(Dispatchers.IO) {
            if (AppSettings.offlineForced.value) return@withContext null
            val id = clientId ?: return@withContext null
            if (!trackId.all { it.isDigit() }) return@withContext null
            val url = apiUrl(id, "tracks", mapOf("id" to trackId))
            val json = fetchJson(url) ?: return@withContext null
            if (!apiStatusOk(json)) return@withContext null
            val track = json["results"]?.jsonArray?.firstOrNull()?.jsonObject
                ?: return@withContext null
            // The API's own streaming rendition for the track.
            val audio = track["audio"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }
                ?: return@withContext null
            if (audio.toHttpUrlOrNull()?.scheme != "https") return@withContext null
            SourceStream(
                url = audio,
                format = StreamFormat(codec = "mp3"),
                belowRequest = request is StreamRequest.Lossless,
                durationSec = track["duration"]?.jsonPrimitive?.content?.toIntOrNull(),
            )
        }

    // ── HTTP plumbing ────────────────────────────────────────────────────

    private fun apiUrl(clientId: String, endpoint: String, params: Map<String, String>): HttpUrl {
        val builder = API_BASE.newBuilder()
            .addPathSegment(endpoint)
            .addQueryParameter("client_id", clientId)
            .addQueryParameter("format", "json")
        params.forEach { (key, value) -> builder.addQueryParameter(key, value) }
        return builder.build()
    }

    private fun apiStatusOk(json: JsonObject): Boolean =
        json["headers"]?.jsonObject?.get("status")?.jsonPrimitive?.content == "success"

    private suspend fun fetchJson(url: HttpUrl): JsonObject? =
        suspendCancellableCoroutine { continuation ->
            if (AppSettings.offlineForced.value) {
                continuation.resume(null)
                return@suspendCancellableCoroutine
            }
            val request = Request.Builder()
                .url(url)
                .header("Accept", "application/json")
                .header("User-Agent", USER_AGENT)
                .get()
                .build()
            val call = client.newCall(request)
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (continuation.isActive) continuation.resumeWithException(e)
                }

                override fun onResponse(call: Call, response: Response) {
                    val parsed = try {
                        response.use {
                            if (!it.isSuccessful) return@use null
                            it.body.readBoundedUtf8(MAX_JSON_BYTES)
                                ?.let { text -> runCatching { Json.parseToJsonElement(text).jsonObject }.getOrNull() }
                        }
                    } catch (error: Exception) {
                        if (continuation.isActive) continuation.resumeWithException(error)
                        return
                    }
                    if (continuation.isActive) continuation.resume(parsed)
                }
            })
        }

    /** This body's text, or null when it runs past [maxBytes] — an API answer is small or it is not one. */
    private fun ResponseBody.readBoundedUtf8(maxBytes: Int): String? {
        val buffered = source()
        buffered.request(maxBytes + 1L)
        if (buffered.buffer.size > maxBytes) return null
        return buffered.buffer.readUtf8()
    }

    private fun durationText(seconds: Int?): String? {
        if (seconds == null || seconds <= 0) return null
        return "%d:%02d".format(seconds / 60, seconds % 60)
    }

    private companion object {
        const val MAX_QUERY_LENGTH = 160
        const val MAX_RESULTS = 50
        /** Albums asked for under one tag. */
        const val TAG_ALBUM_LIMIT = 24
        const val MAX_JSON_BYTES = 2 * 1024 * 1024
        const val USER_AGENT = "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36"
        val API_BASE = "https://api.jamendo.com/v3.0/".toHttpUrlOrNull()!!

        /** Shared with every instance: connections are pooled per client, and a source is built per config. */
        val client: OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .build()
    }
}
