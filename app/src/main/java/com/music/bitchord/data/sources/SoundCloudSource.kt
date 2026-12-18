package com.music.bitchord.data.sources

import com.music.bitchord.data.TrackLog
import com.music.bitchord.data.model.BrowseItem
import com.music.bitchord.data.model.BrowseType
import com.music.bitchord.data.model.Song
import com.music.bitchord.data.settings.AppSettings
import com.music.bitchord.playback.StreamContainer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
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
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Read-only adapter for SoundCloud's public catalogue, over the same
 * api-v2 endpoints its own web player uses.
 *
 * The api-v2 `client_id` is **extracted at runtime** from SoundCloud's own
 * pages — the NewPipe/yt-dlp approach — and is never bundled with the
 * app: the page the app is sent to (the Next.js mobile site) inlines its
 * runtime config, client id stated outright, in the page JSON; older
 * page shapes named JS bundles the id could be read out of, and that
 * walk remains as the fallback. Cached in memory; a 403 from api-v2
 * means the id rotated, so it is re-extracted once and the call retried.
 *
 * A listener's likes and own playlists are public data under the same
 * client_id, offered as library groups when they name their profile in
 * this source's settings. No OAuth: the /me endpoints and private
 * items are the web session's, and this source does not collect sessions.
 *
 * Streams come from the track's published transcodings: a progressive MP3
 * when one is offered, otherwise the HLS transcoding, whose final playlist
 * URL is declared to the player as HLS (it carries no telling extension
 * for every variant, and Media3 should not have to guess).
 *
 * Ported from the MusicBeatSP fork's source of the same name for
 * Discguise. Adaptations to this codebase, recorded here rather than
 * silently:
 *  - The HTTP plumbing is
 *    this source's own, in the Internet Archive source's shape (Auden
 *    has no shared `Http` helper); search takes Auden's five-argument
 *    signature (request/target ignored — one catalogue, no tiers).
 *  - [searchAlbums] is an addition the fork did not have: its
 *    SoundCloud answered album supply through [albumTracks] alone,
 *    but Discguise's per-source search shows album rows ahead of
 *    tracks, so the api-v2 playlist search fills them — the rows'
 *    browse ids are playlist permalinks, which [albumTracks] already
 *    opens.
 *  - NOT carried, because Auden's [MusicSource] contract has no hook
 *    for them: `searchArtists` / `artistPage` (no artist-page hook)
 *    and `homeShelves` (no home-feed hook; home stays with YouTube,
 *    as with Jamendo and Bandcamp).
 */
class SoundCloudSource(
    override val config: SourceConfig,
) : MusicSource, SourceRegistry.ConfigBacked {

    override val configId: String get() = config.id
    override val kind: SourceKind get() = SourceKind.SOUNDCLOUD
    override val displayName: String get() = config.label.ifBlank { SourceKind.SOUNDCLOUD.label }

    /**
     * The listener's own profile, from this source's user settings
     * (`SourceConfig.settings["profile"]`; schema in
     * [SourceUserSettings]) — a full profile URL, or a bare user name
     * the URL is built from. A public identifier, not a credential: it
     * only says whose public likes and playlists the groups show.
     * Null when unset or not a SoundCloud URL, in which case this
     * source offers no groups.
     */
    private val profileUrl: String? = run {
        val raw = config.settings["profile"]?.trim()?.takeIf { it.isNotBlank() }
            ?: return@run null
        if (!raw.startsWith("http", ignoreCase = true)) {
            val name = raw.removePrefix("@").substringBefore('/').substringBefore('?').trim()
            return@run "https://$SITE_HOST/$name".takeIf { name.isNotBlank() }
        }
        val url = raw.toHttpUrlOrNull() ?: return@run null
        when (url.host) {
            // A short link names no user itself; resolve gets the link
            // as pasted and follows it where it goes.
            "on.soundcloud.com" -> raw
            SITE_HOST, "m.$SITE_HOST", "www.$SITE_HOST" -> {
                // The permalink is the first path segment. Anything past
                // it — a trailing slash, a /likes tail, a share query
                // — is where the listener was standing, not part of
                // the name, and resolve 404s on several of those shapes
                // (measured live 2026-11-30: a trailing slash and the m.
                // host both 404; the bare permalink answers the user).
                val name = url.pathSegments.firstOrNull()?.takeIf { it.isNotBlank() }
                    ?: return@run null
                "https://$SITE_HOST/$name"
            }
            else -> null
        }
    }

    override suspend fun health(): SourceHealth = withContext(Dispatchers.IO) {
        if (ClientIdProvider.current() == null) {
            SourceHealth.Unreachable("Could not extract a SoundCloud client_id")
        } else {
            SourceHealth.Ok()
        }
    }

    override suspend fun search(
        query: String,
        limit: Int,
        waitForAll: Boolean,
        request: StreamRequest?,
        target: TrackMatcher.Target?,
    ): List<Song> =
        withContext(Dispatchers.IO) {
            if (query.isBlank()) return@withContext emptyList()
            val clientId = ClientIdProvider.current() ?: return@withContext emptyList()
            val url = API_BASE.newBuilder()
                .addPathSegments("search/tracks")
                .addQueryParameter("q", query.trim().take(MAX_QUERY_LENGTH))
                .addQueryParameter("client_id", clientId)
                .addQueryParameter("limit", limit.coerceIn(1, MAX_RESULTS).toString())
                .build()
            val json = fetchJson(url, clientId) ?: return@withContext emptyList()
            val collection = json["collection"]?.jsonArray ?: return@withContext emptyList()
            collection.mapNotNull { element -> trackSong(element.jsonObject) }
        }

    /**
     * The playlists a search names, as rows to open rather than tracks
     * to play — SoundCloud's album is a playlist (see the class doc
     * for why this exists here and not in the fork). A row's browse id
     * is the set's permalink, which [albumTracks] resolves.
     */
    override suspend fun searchAlbums(query: String, limit: Int): List<BrowseItem> =
        withContext(Dispatchers.IO) {
            if (query.isBlank()) return@withContext emptyList()
            val clientId = ClientIdProvider.current() ?: return@withContext emptyList()
            val url = API_BASE.newBuilder()
                .addPathSegments("search/playlists")
                .addQueryParameter("q", query.trim().take(MAX_QUERY_LENGTH))
                .addQueryParameter("client_id", clientId)
                .addQueryParameter("limit", limit.coerceIn(1, MAX_RESULTS).toString())
                .build()
            val json = fetchJson(url, clientId) ?: return@withContext emptyList()
            val collection = json["collection"]?.jsonArray ?: return@withContext emptyList()
            collection.mapNotNull { element ->
                val playlist = element.jsonObject
                val permalink = playlist["permalink_url"]?.jsonPrimitive?.contentOrNull
                    ?.takeIf { isSoundCloudUrl(it) } ?: return@mapNotNull null
                val title = playlist["title"]?.jsonPrimitive?.contentOrNull
                    ?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                val count = playlist["track_count"]?.jsonPrimitive?.contentOrNull
                BrowseItem(
                    browseId = permalink,
                    title = title,
                    subtitle = count?.let { "$it tracks" }.orEmpty(),
                    thumbnailUrl = playlist["artwork_url"]?.jsonPrimitive?.contentOrNull
                        ?: playlist["tracks"]?.jsonArray?.firstOrNull()?.jsonObject
                            ?.get("artwork_url")?.jsonPrimitive?.contentOrNull,
                    type = BrowseType.ALBUM,
                )
            }
        }

    /**
     * SoundCloud's recommendation rail is its chart: the top tracks
     * across all music, from the same api-v2 the search reads, with
     * the runtime-extracted client id. A chart entry wraps its track;
     * an entry without one is skipped.
     */
    override suspend fun recommendationTracks(): List<Song> =
        withContext(Dispatchers.IO) {
            val clientId = ClientIdProvider.current() ?: return@withContext emptyList()
            val url = API_BASE.newBuilder()
                .addPathSegments("charts")
                .addQueryParameter("kind", "top")
                .addQueryParameter("genre", "soundcloud:genres:all-music")
                .addQueryParameter("client_id", clientId)
                .addQueryParameter("limit", "24")
                .build()
            val json = fetchJson(url, clientId) ?: return@withContext emptyList()
            val collection = json["collection"]?.jsonArray ?: return@withContext emptyList()
            collection.mapNotNull { element ->
                val track = element.jsonObject["track"]?.jsonObject ?: element.jsonObject
                trackSong(track)
            }
        }

    /** One api-v2 track object as a [Song] keyed by its permalink, as in [search]. */
    private fun trackSong(track: JsonObject): Song? {
        val permalink = track["permalink_url"]?.jsonPrimitive?.contentOrNull
            ?.takeIf { isSoundCloudUrl(it) } ?: return null
        val title = track["title"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
            ?: return null
        return Song(
            videoId = SourceRegistry.trackKey(config.id, permalink),
            title = title,
            artist = track["user"]?.jsonObject?.get("username")?.jsonPrimitive?.contentOrNull.orEmpty(),
            thumbnailUrl = track["artwork_url"]?.jsonPrimitive?.contentOrNull,
            durationText = durationText(track["duration"]?.jsonPrimitive?.contentOrNull?.toLongOrNull()),
        )
    }

    /**
     * The profile's Likes, plus each of its own playlists as a group.
     * Cost is the resolve plus one playlist listing, per the contract's
     * "stay cheap" rule; a playlist listing that fails leaves Likes
     * standing rather than taking the whole source's groups down.
     */
    override suspend fun libraryGroups(): List<LibraryGroup> = withContext(Dispatchers.IO) {
        val clientId = ClientIdProvider.current()
        if (clientId == null) {
            TrackLog.d(TAG, "groups: no client_id available, returning 0")
            return@withContext emptyList()
        }
        val user = resolveUser(clientId)
        if (user == null) {
            TrackLog.d(
                TAG,
                if (profileUrl == null) {
                    "groups: no profile configured, returning 0"
                } else {
                    "groups: profile did not resolve, returning 0"
                },
            )
            return@withContext emptyList()
        }
        val groups = ArrayList<LibraryGroup>()
        groups += LibraryGroup(
            id = LIKES_GROUP_ID,
            title = "Likes",
            kind = LibraryGroup.Kind.FAVORITES,
        )
        try {
            val first = API_BASE.newBuilder()
                .addPathSegments("users/${user.id}/playlists")
                .addQueryParameter("client_id", clientId)
                .addQueryParameter("limit", PAGE_LIMIT.toString())
                .addQueryParameter("linked_partitioning", "1")
                .build()
            val playlists = fetchCollection(first, clientId, MAX_PLAYLIST_PAGES)
            playlists.forEach { playlist ->
                val id = playlist["id"]?.jsonPrimitive?.contentOrNull
                    ?: return@forEach
                val title = playlist["title"]?.jsonPrimitive?.contentOrNull
                    ?.takeIf { it.isNotBlank() } ?: return@forEach
                groups += LibraryGroup(
                    id = id,
                    title = title,
                    artworkUrl = playlist["artwork_url"]?.jsonPrimitive?.contentOrNull,
                    kind = LibraryGroup.Kind.PLAYLIST,
                )
            }
            TrackLog.d(TAG, "groups: ${playlists.size} playlists for ${user.username}, returning ${groups.size}")
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            TrackLog.w(TAG, "SoundCloud groups: playlists unavailable (${error.javaClass.simpleName})")
        }
        groups
    }

    /**
     * Likes in the order SoundCloud keeps them — playlist likes are
     * skipped, this group is tracks — or one playlist's tracks, via
     * [playlistSongs]: the single-playlist answer embeds full track
     * objects for its first few entries only and id-only stubs for the
     * rest, which [playlistSongs] hydrates rather than drops.
     */
    override suspend fun libraryGroupTracks(groupId: String): List<Song> =
        withContext(Dispatchers.IO) {
            val clientId = ClientIdProvider.current() ?: return@withContext emptyList()
            if (groupId == LIKES_GROUP_ID) {
                val user = resolveUser(clientId) ?: return@withContext emptyList()
                val first = API_BASE.newBuilder()
                    .addPathSegments("users/${user.id}/likes")
                    .addQueryParameter("client_id", clientId)
                    .addQueryParameter("limit", PAGE_LIMIT.toString())
                    .addQueryParameter("linked_partitioning", "1")
                    .build()
                val entries = fetchCollection(first, clientId, MAX_LIKES_PAGES)
                val songs = entries.mapNotNull { entry ->
                    entry["track"]?.jsonObject?.let { trackSong(it) }
                }
                TrackLog.d(TAG, "likes: ${entries.size} entries -> ${songs.size} tracks")
                songs
            } else {
                if (!groupId.all { it.isDigit() }) return@withContext emptyList()
                playlistSongs(clientId, groupId)
            }
        }

    /**
     * A set page's tracks — the [MusicSource.albumTracks] shape, where
     * SoundCloud's album is a playlist: the resolve endpoint names the
     * set behind the URL, and the single-playlist fetch (the one
     * [libraryGroupTracks] uses, stub hydration included) lists it. A
     * URL that resolves to anything but a playlist answers empty.
     */
    override suspend fun albumTracks(albumId: String): List<Song> =
        withContext(Dispatchers.IO) {
            if (!isSoundCloudUrl(albumId)) return@withContext emptyList()
            val clientId = ClientIdProvider.current() ?: return@withContext emptyList()
            val resolveUrl = API_BASE.newBuilder()
                .addPathSegment("resolve")
                .addQueryParameter("url", albumId)
                .addQueryParameter("client_id", clientId)
                .build()
            val resolved = fetchJson(resolveUrl, clientId) ?: return@withContext emptyList()
            if (resolved["kind"]?.jsonPrimitive?.contentOrNull != "playlist") {
                return@withContext emptyList()
            }
            val playlistId = resolved["id"]?.jsonPrimitive?.contentOrNull
                ?: return@withContext emptyList()
            playlistSongs(clientId, playlistId)
        }

    /**
     * One playlist's tracks, from the single-playlist endpoint. That
     * answer embeds full track objects for the first few entries only;
     * the rest are id-only stubs, which [hydrateStubs] fills in before
     * the mapping, so a set reads whole instead of stopping where the
     * embedded objects run out (measured: exactly five, 2026-11-30).
     */
    private suspend fun playlistSongs(clientId: String, playlistId: String): List<Song> {
        val url = API_BASE.newBuilder()
            .addPathSegments("playlists/$playlistId")
            .addQueryParameter("client_id", clientId)
            .build()
        val playlist = fetchJson(url, clientId) ?: return emptyList()
        val tracks = playlist["tracks"]?.jsonArray.orEmpty()
        val songs = hydrateStubs(clientId, tracks).mapNotNull { trackSong(it) }
        TrackLog.d(TAG, "playlist $playlistId: ${tracks.size} listed -> ${songs.size} tracks")
        return songs
    }

    /**
     * The stub entries of a playlist answer — those without the title
     * and permalink [trackSong] needs — replaced by the full objects
     * the batch tracks endpoint states for their ids, fetched
     * [HYDRATE_BATCH] at a time. That endpoint answers in its own
     * order, so the results are mapped back onto the playlist's own
     * order by id. Ids it does not answer (deleted or private tracks)
     * stay stubs and drop out at [trackSong], as they did before.
     */
    private suspend fun hydrateStubs(clientId: String, tracks: List<JsonElement>): List<JsonObject> {
        val listed = tracks.map { it.jsonObject }
        val stubIds = listed.mapNotNull { track ->
            if (isStub(track)) track["id"]?.jsonPrimitive?.contentOrNull else null
        }.distinct()
        if (stubIds.isEmpty()) return listed
        val hydrated = HashMap<String, JsonObject>()
        for (batch in stubIds.chunked(HYDRATE_BATCH)) {
            val url = API_BASE.newBuilder()
                .addPathSegments("tracks")
                .addQueryParameter("ids", batch.joinToString(","))
                .addQueryParameter("client_id", clientId)
                .build()
            val answer = fetchJsonArray(url, clientId) ?: continue
            answer.forEach { element ->
                val track = element.jsonObject
                track["id"]?.jsonPrimitive?.contentOrNull?.let { hydrated[it] = track }
            }
        }
        TrackLog.d(TAG, "hydrate: ${stubIds.size} stubs -> ${hydrated.size} full")
        return listed.map { track ->
            if (isStub(track)) {
                track["id"]?.jsonPrimitive?.contentOrNull?.let { hydrated[it] } ?: track
            } else {
                track
            }
        }
    }

    /** A playlist entry too thin for [trackSong]: an id and little else. */
    private fun isStub(track: JsonObject): Boolean =
        track["title"]?.jsonPrimitive?.contentOrNull.isNullOrBlank() ||
            track["permalink_url"]?.jsonPrimitive?.contentOrNull == null

    private data class ScUser(val id: String, val username: String)

    /** The profile [profileUrl] names, resolved to its numeric id. */
    private suspend fun resolveUser(clientId: String): ScUser? {
        val profile = profileUrl ?: return null
        val url = API_BASE.newBuilder()
            .addPathSegment("resolve")
            .addQueryParameter("url", profile)
            .addQueryParameter("client_id", clientId)
            .build()
        // Staged on purpose: a bare null here once hid a 404 behind
        // "did not resolve" for a whole evening. The status and the
        // answered kind are the diagnosis; the profile itself is not
        // logged. The 403 refresh mirrors [fetchElement]'s discipline.
        var result = runCatching { get(url) }.getOrNull()
        if (result?.status == 403) {
            val fresh = ClientIdProvider.refresh()
            if (fresh != null && fresh != clientId) {
                val retryUrl = url.newBuilder().setQueryParameter("client_id", fresh).build()
                result = runCatching { get(retryUrl) }.getOrNull()
            }
        }
        val answered = result ?: run {
            TrackLog.d(TAG, "groups: profile resolve failed (request error)")
            return null
        }
        val json = answered.body as? JsonObject ?: run {
            TrackLog.d(TAG, "groups: profile resolve answered HTTP ${answered.status}")
            return null
        }
        val kind = json["kind"]?.jsonPrimitive?.contentOrNull
        if (kind != "user") {
            TrackLog.d(TAG, "groups: profile resolved to kind=$kind, not a user")
            return null
        }
        val id = json["id"]?.jsonPrimitive?.contentOrNull ?: run {
            TrackLog.d(TAG, "groups: profile resolve answered a user with no id")
            return null
        }
        return ScUser(id, json["username"]?.jsonPrimitive?.contentOrNull.orEmpty())
    }

    /**
     * One linked-partitioning collection, followed through `next_href`
     * for at most [maxPages] pages. The hrefs arrive with a client_id
     * baked in; [fetchJson]'s 403 refresh rewrites it if it rotated.
     */
    private suspend fun fetchCollection(
        firstUrl: HttpUrl,
        clientId: String,
        maxPages: Int,
    ): List<JsonObject> {
        val out = ArrayList<JsonObject>()
        var url: HttpUrl? = firstUrl
        var pages = 0
        while (url != null && pages < maxPages) {
            val json = fetchJson(url, clientId) ?: break
            json["collection"]?.jsonArray?.forEach { element -> out += element.jsonObject }
            pages++
            url = json["next_href"]?.jsonPrimitive?.contentOrNull?.toHttpUrlOrNull()
        }
        return out
    }

    override suspend fun stream(trackId: String, request: StreamRequest): SourceStream? =
        withContext(Dispatchers.IO) {
            if (!isSoundCloudUrl(trackId)) return@withContext null
            val clientId = ClientIdProvider.current() ?: return@withContext null
            val resolveUrl = API_BASE.newBuilder()
                .addPathSegment("resolve")
                .addQueryParameter("url", trackId)
                .addQueryParameter("client_id", clientId)
                .build()
            val track = fetchJson(resolveUrl, clientId) ?: return@withContext null
            val transcodings = track["media"]?.jsonObject?.get("transcodings")?.jsonArray
                ?: return@withContext null
            val parsed = transcodings.mapNotNull { element ->
                val entry = element.jsonObject
                val url = entry["url"]?.jsonPrimitive?.content ?: return@mapNotNull null
                val protocol = entry["format"]?.jsonObject?.get("protocol")?.jsonPrimitive?.content
                Transcoding(url, protocol)
            }
            // Progressive first when the request is capped or indifferent to
            // transport; HLS otherwise. Both are published renditions.
            val chosen = when (request) {
                is StreamRequest.Capped -> parsed.firstOrNull { it.protocol == "progressive" }
                    ?: parsed.firstOrNull { it.protocol == "hls" }
                else -> parsed.firstOrNull { it.protocol == "hls" }
                    ?: parsed.firstOrNull { it.protocol == "progressive" }
            } ?: return@withContext null

            val streamUrl = chosen.url.toHttpUrlOrNull()?.newBuilder()
                ?.addQueryParameter("client_id", clientId)
                ?.build() ?: return@withContext null
            val answer = fetchJson(streamUrl, clientId) ?: return@withContext null
            val finalUrl = answer["url"]?.jsonPrimitive?.content ?: return@withContext null
            val isHls = chosen.protocol == "hls"
            if (isHls) StreamContainer.declare(finalUrl, "hls")
            SourceStream(
                url = finalUrl,
                format = StreamFormat(codec = if (isHls) null else "mp3"),
                belowRequest = request is StreamRequest.Lossless,
                durationSec = track["duration"]?.jsonPrimitive?.content?.toLongOrNull()
                    ?.let { (it / 1000).toInt() },
            )
        }

    // ── HTTP plumbing ────────────────────────────────────────────────────

    /** GET a JSON object; on 403 the cached client_id is stale, so refresh once and retry. */
    private suspend fun fetchJson(url: HttpUrl, clientId: String): JsonObject? =
        fetchElement(url, clientId) as? JsonObject

    /** GET a JSON array, under the same refresh discipline as [fetchJson]. */
    private suspend fun fetchJsonArray(url: HttpUrl, clientId: String): JsonArray? =
        fetchElement(url, clientId) as? JsonArray

    private suspend fun fetchElement(url: HttpUrl, clientId: String): JsonElement? {
        val first = runCatching { get(url) }.getOrNull() ?: return null
        if (first.status != 403) return first.body
        val fresh = ClientIdProvider.refresh() ?: return null
        if (fresh == clientId) return null
        val retryUrl = runCatching {
            url.newBuilder().setQueryParameter("client_id", fresh).build()
        }.getOrNull() ?: return null
        return runCatching { get(retryUrl) }.getOrNull()?.body
    }

    private data class Transcoding(val url: String, val protocol: String?)

    private class HttpResult(val status: Int, val body: JsonElement?)

    private suspend fun get(url: HttpUrl): HttpResult = suspendCancellableCoroutine { continuation ->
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
                val result = try {
                    response.use {
                        val text = if (it.isSuccessful) it.body.readBoundedUtf8(MAX_JSON_BYTES) else null
                        HttpResult(
                            it.code,
                            text?.let { t -> runCatching { Json.parseToJsonElement(t) }.getOrNull() },
                        )
                    }
                } catch (error: Exception) {
                    if (continuation.isActive) continuation.resumeWithException(error)
                    return
                }
                if (continuation.isActive) continuation.resume(result)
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

    private fun durationText(millis: Long?): String? {
        if (millis == null || millis <= 0) return null
        val total = (millis / 1000).toInt()
        return "%d:%02d".format(total / 60, total % 60)
    }

    private fun isSoundCloudUrl(raw: String): Boolean {
        val url = raw.toHttpUrlOrNull() ?: return false
        return url.scheme == "https" && (url.host == SITE_HOST || url.host == "m.$SITE_HOST")
    }

    /**
     * Runtime extraction of the api-v2 client_id from SoundCloud's own
     * pages. Nothing is bundled; if the page shape changes this returns
     * null and the source reports itself unreachable rather than guessing.
     */
    internal object ClientIdProvider {
        @Volatile private var cached: String? = null
        private val mutex = Mutex()

        suspend fun current(): String? {
            cached?.let { return it }
            return mutex.withLock {
                cached ?: extract().also { cached = it }
            }
        }

        suspend fun refresh(): String? = mutex.withLock {
            cached = null
            extract().also { cached = it }
        }

        private suspend fun extract(): String? {
            val top = fetchText(TOP_URL, range = null) ?: return null
            // The page the app lands on is the Next.js mobile site, which
            // inlines its runtime config in the page JSON — the client id
            // stated outright, beside the app id it belongs to (measured
            // live 2026-11-30). The anchored pattern reads that config
            // block specifically; the loose one is for the same block
            // with its fields in another order.
            PAGE_CONFIG_PATTERN.find(top)?.groupValues?.getOrNull(1)
                ?.takeIf { it.isNotBlank() }?.let { return it }
            PAGE_CLIENT_ID_PATTERN.find(top)?.groupValues?.getOrNull(1)
                ?.takeIf { it.isNotBlank() }?.let { return it }
            // The older shape: the id inside the JS bundles the page
            // names. The bundle pattern no longer insists on the retired
            // /assets/ path — the Next.js chunks live under
            // /_next/static/ — so the walk still covers both.
            val assets = ASSET_PATTERN.findAll(top)
                .map { it.value }
                .distinct()
                .toList()
            // NewPipe walks the bundles newest-first; the id lives in the
            // vendor bundle, which the page lists late.
            for (asset in assets.asReversed()) {
                val chunk = fetchText(asset, range = "bytes=0-50000") ?: continue
                val id = CLIENT_ID_PATTERN.find(chunk)?.groupValues?.getOrNull(1)
                if (!id.isNullOrBlank()) return id
            }
            return null
        }

        private suspend fun fetchText(url: String, range: String?): String? =
            suspendCancellableCoroutine { continuation ->
                val builder = Request.Builder()
                    .url(url)
                    .header("User-Agent", USER_AGENT)
                    .get()
                if (range != null) builder.header("Range", range)
                val call = SoundCloudSource.client.newCall(builder.build())
                continuation.invokeOnCancellation { call.cancel() }
                call.enqueue(object : Callback {
                    override fun onFailure(call: Call, e: IOException) {
                        if (continuation.isActive) continuation.resume(null)
                    }

                    override fun onResponse(call: Call, response: Response) {
                        val text = try {
                            response.use {
                                if (it.isSuccessful || it.code == 206) {
                                    it.body.readBoundedUtf8(MAX_ASSET_BYTES)
                                } else {
                                    null
                                }
                            }
                        } catch (error: Exception) {
                            null
                        }
                        if (continuation.isActive) continuation.resume(text)
                    }
                })
            }

        /** This body's text, or null when it runs past [maxBytes]. */
        private fun ResponseBody.readBoundedUtf8(maxBytes: Int): String? {
            val buffered = source()
            buffered.request(maxBytes + 1L)
            if (buffered.buffer.size > maxBytes) return null
            return buffered.buffer.readUtf8()
        }

        private const val TOP_URL = "https://soundcloud.com/"
        private const val MAX_ASSET_BYTES = 2 * 1024 * 1024
        private val PAGE_CONFIG_PATTERN = Regex("\"clientId\"\\s*:\\s*\"([A-Za-z0-9]+)\"\\s*,\\s*\"appId\"")
        private val PAGE_CLIENT_ID_PATTERN = Regex("\"clientId\"\\s*:\\s*\"([A-Za-z0-9]{16,})\"")
        private val ASSET_PATTERN = Regex("https://[a-z0-9.-]*sndcdn\\.com/[^\"]+\\.js")
        private val CLIENT_ID_PATTERN = Regex(",client_id:\"(.*?)\"")
    }

    private companion object {
        const val TAG = "SoundCloudSource"
        const val SITE_HOST = "soundcloud.com"
        /** [libraryGroups] id of the likes group; not a SoundCloud id. */
        const val LIKES_GROUP_ID = "likes"
        const val MAX_QUERY_LENGTH = 160
        const val MAX_RESULTS = 50
        const val PAGE_LIMIT = 50
        /** Track ids per stub-hydration request; the batch endpoint
         * answers 50 and refuses 100 with a 400 (measured 2026-11-30). */
        const val HYDRATE_BATCH = 50
        /** Likes pages per group open, at [PAGE_LIMIT] entries a page. */
        const val MAX_LIKES_PAGES = 4
        /** Playlist-listing pages per group listing. */
        const val MAX_PLAYLIST_PAGES = 3
        const val MAX_JSON_BYTES = 2 * 1024 * 1024
        const val USER_AGENT = "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36"
        val API_BASE = "https://api-v2.soundcloud.com/".toHttpUrlOrNull()!!

        /** Shared with every instance: connections are pooled per client, and a source is built per config. */
        val client: OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .build()
    }
}
