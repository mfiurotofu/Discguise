package com.music.bitchord.data.sources

import android.content.Context
import com.music.bitchord.data.TrackLog
import com.music.bitchord.data.model.AlbumDetailsData
import com.music.bitchord.data.model.BrowseItem
import com.music.bitchord.data.model.BrowseType
import com.music.bitchord.data.model.Song
import com.music.bitchord.data.settings.AppSettings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.ResponseBody
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.parser.Parser
import java.io.IOException
import java.security.SecureRandom
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Read-only adapter for Bandcamp's public pages.
 *
 * Search results are server-rendered HTML; track and album pages embed a
 * `data-tralbum` JSON whose `trackinfo[].file["mp3-128"]` is the public
 * preview stream the pages themselves publish. No login and no purchased
 * library access are involved — a track whose `file` is null (paid or
 * unreleased) simply has no stream here.
 *
 * Two cookies, both measured on a real device (Phone (1), 2026-11-30)
 * against this app's own OkHttp stack:
 *  - Search is served a "Client Challenge" bot page unless the request
 *    carries `Cookie: identity` — the header upstream NewPipeExtractor
 *    uses, with its own comment admitting nobody knows why it works.
 *    Without it: a 3,036-byte challenge page and zero results. With it:
 *    the real results page and 19 `.searchresult` rows.
 *  - Page fetches carry a random `cart_client_id`, the insurance cookie
 *    NewPipeExtractor sends to look like a valid storefront client.
 *    Measured harmless: byte-identical pages with and without it.
 *
 * The listener's own lists ride the site's internal fan API, measured
 * live (2026-11-30) rather than taken on trust: a fan profile page's
 * `pagedata` blob names the fan's numeric `fan_id`, and
 * `POST /api/fancollection/1/wishlist_items` (likewise
 * `collection_items`) answers for that id with the same `identity`
 * header search already sends — a public collection reads that way,
 * and so does a wishlist the fan leaves visible. A wishlist the fan
 * has hidden is another matter (measured 2026-12-01): the API
 * answers 200 with {"error":true} and no items, the profile's
 * `wishlist_data.hidden` says why, and the only reader Bandcamp
 * answers then is the owner — hence the optional `identity_cookie`
 * secret, her own session lent to the fan-list path alone.
 *
 * Ported from the MusicBeatSP fork's source of the same name for
 * Discguise. Adaptations to this codebase, recorded here rather than
 * silently:
 *  - The fork kept `identity_cookie` in the settings map (its store
 *    was encrypted); Discguise's review puts secrets in the dedicated
 *    store instead, so the value is read from [SourceSecrets] under
 *    the same key and never enters [SourceConfig.settings]. No editor
 *    writes it yet — the secrets editor is a later stage — so an unset
 *    secret simply means every request is the anonymous one, which
 *    reads any public list. The `username` setting, a public string,
 *    rides the schema plumbing as in the fork ([SourceUserSettings]).
 *  - Offline follows [AppSettings.offlineForced]; the HTTP plumbing is
 *    this source's own, in the Internet Archive source's shape (Auden
 *    has no shared `Http` helper); search takes Auden's five-argument
 *    signature (request/target ignored — one catalogue, no tiers).
 *  - Album rows carry the plain album page URL as their browse id,
 *    the Internet Archive source's convention here, where the fork's
 *    Discover rows carried a track key; [albumTracks] reads the URL
 *    either way it arrives.
 *  - NOT carried, because Auden's [MusicSource] contract has no hook
 *    for them: `searchArtists` / `artistPage` (no artist-page hook —
 *    songs still carry the band's home as their artist id, so the
 *    identity is in place when a hook lands), `songForTrackPage` (no
 *    shared-link intake), and `homeShelves` (no home-feed hook; home
 *    stays with YouTube, as with Jamendo). The tag walk IS carried:
 *    the contract gained [MusicSource.tagAlbums] with this port, so
 *    the catalogue exists for the album page's tags to open when the
 *    screen learns to make them tappable — today they render as text.
 */
class BandcampSource(
    override val config: SourceConfig,
    private val appContext: Context?,
) : MusicSource, SourceRegistry.ConfigBacked {

    override val configId: String get() = config.id
    override val kind: SourceKind get() = SourceKind.BANDCAMP
    override val displayName: String get() = config.label.ifBlank { SourceKind.BANDCAMP.label }

    /**
     * The listener's Bandcamp user name, from this source's user settings
     * (`SourceConfig.settings["username"]`; schema in
     * [SourceUserSettings]). A public string, not a credential — a fan's
     * page is public under it. A pasted profile URL is reduced to the
     * name. Null when unset or misshapen, in which case this source
     * offers no groups.
     */
    private val username: String? = config.settings["username"]
        ?.trim()
        ?.substringAfter("bandcamp.com/")
        ?.substringBefore('/')
        ?.substringBefore('?')
        ?.takeIf { USERNAME_PATTERN.matches(it) }

    /**
     * Her own Bandcamp session — the `identity` cookie's value — read
     * from the secrets store ([SourceSecrets], key `identity_cookie`),
     * never from the settings map: the config travels, the secret does
     * not. A credential, unlike [username]: it is needed only because a
     * wishlist the fan has hidden from the public refuses anonymous
     * reads, while its owner is answered. It is sent only to
     * bandcamp.com and only on the fan-list path ([fanCookie]). A
     * pasted `identity=` prefix or a trailing `;…` (a whole Cookie
     * header copied out of a browser) is stripped. Read per fan-list
     * walk rather than held, so a value entered later is picked up
     * without an instance rebuild. Null when unset or when the secure
     * store cannot be read, in which case every request is what it was
     * before this secret existed.
     */
    private fun identityCookie(): String? =
        appContext?.let { SourceSecrets.get(it, config.id, IDENTITY_COOKIE_KEY) }
            ?.trim()
            ?.removePrefix("identity=")
            ?.substringBefore(';')
            ?.trim()
            ?.takeIf { it.isNotEmpty() }

    override suspend fun health(): SourceHealth = withContext(Dispatchers.IO) {
        if (AppSettings.offlineForced.value) return@withContext SourceHealth.Unreachable("Offline mode is enabled")
        val html = fetchHtml(SEARCH_BASE, cookie = IDENTITY_COOKIE)
            ?: return@withContext SourceHealth.Unreachable("Bandcamp did not answer")
        if (isChallengePage(html)) {
            SourceHealth.Rejected("Bandcamp served a client challenge")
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
            if (query.isBlank() || AppSettings.offlineForced.value) return@withContext emptyList()
            val boundedLimit = limit.coerceIn(1, MAX_RESULTS)
            fetchSearchRows(query).tracks
                .filter { it.title.isNotBlank() }
                .distinctBy { it.videoId }
                .take(boundedLimit)
        }

    /**
     * The albums the same results walk names, as rows to open rather
     * than tracks to play — see [MusicSource.searchAlbums]. Bandcamp's
     * catalogue is album-first: most of what a search finds is a record,
     * and the old shape — expanding every record into the flat result
     * list — buried the direct tracks under album contents and paid an
     * album-page fetch per record whether or not anyone opened it. A
     * row's id is the album page URL itself; its tracks are fetched
     * only when the row is opened, through [albumTracks].
     */
    override suspend fun searchAlbums(query: String, limit: Int): List<BrowseItem> =
        withContext(Dispatchers.IO) {
            if (query.isBlank() || AppSettings.offlineForced.value) return@withContext emptyList()
            val boundedLimit = limit.coerceIn(1, MAX_RESULTS)
            fetchSearchRows(query).albums
                .distinctBy { it.browseId }
                .take(boundedLimit)
        }

    /** One search album's tracks, fetched when its row is opened. */
    override suspend fun albumTracks(albumId: String): List<Song> =
        withContext(Dispatchers.IO) {
            if (AppSettings.offlineForced.value) return@withContext emptyList()
            val albumUrl = safeBandcampUrl(albumId) ?: return@withContext emptyList()
            fetchAlbumTracks(albumUrl)
        }

    /**
     * Albums filed under one tag an album page names, from the Discover
     * endpoint — the tag is the only filter, and the order is the
     * endpoint's own best-selling order, the one bandcamp.com/tag/<tag>
     * lands on. The tag arrives as the release displays it ("hip hop",
     * "r&b") and is read in the catalogue's normalized form ("hip-hop",
     * "r-b"): lowercased, with every run of non-alphanumerics folded to
     * a single dash — the shape the site's own tag URLs take, measured
     * live 2026-12-08 (an unnormalized name answers an empty page, not
     * an error). A tag that normalizes to nothing, or one the catalogue
     * does not hold, answers empty.
     */
    override suspend fun tagAlbums(tag: String): List<BrowseItem> =
        withContext(Dispatchers.IO) {
            if (AppSettings.offlineForced.value) return@withContext emptyList()
            val norm = normalizeTagName(tag)
            if (norm.isEmpty()) return@withContext emptyList()
            val albums = discoverAlbums(tagNormNames = listOf(norm), size = TAG_PAGE_SIZE)
            TrackLog.d(TAG, "discover tag '$norm': ${albums.size} albums")
            albums
        }

    /** The shapes one results-page walk yields: playable tracks and openable albums. */
    private data class SearchRows(
        val tracks: List<Song>,
        val albums: List<BrowseItem>,
    )

    /**
     * Walks the first [MAX_SEARCH_PAGES] result pages in parallel (~20
     * rows a page, so the walk names ~60 — the order of [MAX_RESULTS] —
     * and past the third page Bandcamp's own ranking is mostly long-tail
     * variants of what the first pages named) and splits their rows by
     * kind: TRACK rows become [Song]s and ALBUM rows become [BrowseItem]s
     * that open the record. ARTIST rows are dropped: this build has no
     * artist page for them to open (see the class doc).
     *
     * Page one failing or answering a challenge means search itself is
     * unavailable; a later page failing on its own just narrows the walk.
     */
    private suspend fun fetchSearchRows(query: String): SearchRows {
        val trimmedQuery = query.trim().take(MAX_QUERY_LENGTH)
        val documents = coroutineScope {
            (1..MAX_SEARCH_PAGES).map { page ->
                async {
                    val searchUrl = SEARCH_BASE.newBuilder()
                        .addQueryParameter("q", trimmedQuery)
                        .addQueryParameter("page", page.toString())
                        .build()
                    val html = fetchHtml(searchUrl, cookie = IDENTITY_COOKIE)
                        ?: return@async null
                    if (isChallengePage(html)) null
                    else Jsoup.parse(html, searchUrl.toString())
                }
            }.awaitAll()
        }
        if (documents.first() == null) return SearchRows(emptyList(), emptyList())

        val directTracks = mutableListOf<Song>()
        val albumRows = mutableListOf<BrowseItem>()
        documents.filterNotNull()
            .flatMap { it.select(".searchresult") }
            .forEach { row ->
                val heading = row.selectFirst(".heading a") ?: return@forEach
                val target = safeBandcampUrl(heading.absUrl("href")) ?: return@forEach
                // Browse rows open pages, so they key on the page's own
                // address: a search result URL carries tracking parameters
                // (from=search, search_sig, a per-page search id) that
                // differ from results page to results page for the same
                // record, which would defeat the callers' distinctBy and
                // mint a fresh row identity per page.
                val pageTarget = target.newBuilder().encodedQuery(null).build()
                when (row.selectFirst(".itemtype")?.text()?.trim()?.uppercase()) {
                    "TRACK" -> directTracks += Song(
                        videoId = SourceRegistry.trackKey(config.id, target.toString()),
                        title = heading.text().trim(),
                        artist = subheadArtist(row) ?: "",
                        albumName = subheadAlbum(row),
                        thumbnailUrl = row.selectFirst("img")?.absUrl("src")?.takeIf { it.isNotBlank() },
                        // The row states no album address (the subhead
                        // names the record in text only), so albumId
                        // stays unset rather than being constructed.
                        artistId = bandKey(target),
                    )
                    "ALBUM" -> albumRows += BrowseItem(
                        browseId = pageTarget.toString(),
                        title = heading.text().trim(),
                        subtitle = subheadArtist(row) ?: "",
                        thumbnailUrl = row.selectFirst("img")?.absUrl("src")?.takeIf { it.isNotBlank() },
                        type = BrowseType.ALBUM,
                    )
                    else -> Unit
                }
            }

        TrackLog.d(
            TAG,
            "search walk: pages=${documents.count { it != null }}/${documents.size} " +
                "tracks=${directTracks.size} albums=${albumRows.size} " +
                "blankArtist=${directTracks.count { it.artist.isBlank() }}",
        )
        return SearchRows(directTracks, albumRows)
    }

    private suspend fun fetchAlbumTracks(albumUrl: HttpUrl): List<Song> {
        val html = fetchHtml(albumUrl, cookie = cartClientIdCookie()) ?: return emptyList()
        val tralbum = extractTralbum(html) ?: return emptyList()
        val albumName = tralbum["album_title"]?.jsonPrimitive?.content
            ?: tralbum["current"]?.jsonObject?.get("title")?.jsonPrimitive?.content
        // The blob is the first word on the artist, but some pages give
        // it no word at all — see [pageArtist]. The page itself is the
        // fallback, never a guess.
        val artist = tralbumArtist(tralbum)
            .ifBlank { pageArtist(html, albumName) ?: "" }
        val trackinfo = tralbum["trackinfo"]?.jsonArray ?: return emptyList()
        val albumKey = SourceRegistry.trackKey(config.id, albumUrl.toString())
        val artistKey = bandKey(albumUrl)
        // The release's own stated year and label ride every track, so
        // they are already in place wherever a track lands — and the
        // enrichment layer, which only ever fills blanks, leaves the
        // service's own word standing over a catalogue's guess.
        val releaseYear = releaseYearOf(tralbum)
        val recordLabel = pageJsonLd(html)?.let { jsonLdLabel(it, artist) }
        val songs = trackinfo.mapIndexedNotNull { index, entry ->
            val track = entry.jsonObject
            val title = track["title"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }
                ?: return@mapIndexedNotNull null
            Song(
                videoId = SourceRegistry.trackKey(config.id, "$albumUrl#t$index"),
                title = title,
                // A compilation's rows name their own artists; the
                // release's artist is the fallback for a row that names
                // none (the common single-artist shape).
                artist = track["artist"]?.jsonPrimitive?.contentOrNull
                    ?.takeIf { it.isNotBlank() } ?: artist,
                albumName = albumName,
                thumbnailUrl = artworkUrl(tralbum, albumUrl),
                durationText = durationText(track["duration"]?.jsonPrimitive?.content?.toDoubleOrNull()),
                artistId = artistKey,
                albumId = albumKey,
                releaseYear = releaseYear,
                recordLabel = recordLabel,
            )
        }
        TrackLog.d(
            TAG,
            "album tracks: artist='${artist.take(40)}' album='${albumName?.take(40)}' " +
                "-> ${songs.size} songs",
        )
        return songs
    }

    /**
     * What Bandcamp itself publishes about one release, for the album
     * page's header. The mobile API's `tralbum_details` is the fullest
     * statement — it separates the description (`about`) from the
     * `credits`, names a linked `label` outright, dates the release to
     * the second and flags which of its tags are places — so it is
     * asked first, with the ids the album page's own blob states. The
     * page is the fallback, never a guess: its blob dates the release
     * and its JSON-LD carries the same description, the publisher and
     * the keywords, so an API that will not answer still leaves the
     * release described by its own page. A field neither states stays
     * absent. Measured live 2026-12-08 against a label account's
     * release (ant-zen) and a self-release (C418): both shapes answer
     * both routes, and the API's `label` is null in each — the label
     * a label account's release carries is its publisher, which the
     * JSON-LD names.
     */
    override suspend fun albumDetails(albumId: String): AlbumDetailsData? =
        withContext(Dispatchers.IO) {
            if (AppSettings.offlineForced.value) return@withContext null
            val albumUrl = safeBandcampUrl(albumId) ?: return@withContext null
            val html = fetchHtml(albumUrl, cookie = cartClientIdCookie())
                ?: return@withContext null
            val tralbum = extractTralbum(html) ?: return@withContext null
            val albumName = tralbum["album_title"]?.jsonPrimitive?.content
                ?: tralbum["current"]?.jsonObject?.get("title")?.jsonPrimitive?.content
            val artist = tralbumArtist(tralbum)
                .ifBlank { pageArtist(html, albumName) ?: "" }
            val jsonLd = pageJsonLd(html)
            val current = tralbum["current"]?.jsonObject
            val bandId = current?.get("band_id")?.jsonPrimitive?.contentOrNull?.toLongOrNull()
            val tralbumId = current?.get("id")?.jsonPrimitive?.contentOrNull?.toLongOrNull()
                ?: tralbum["id"]?.jsonPrimitive?.contentOrNull?.toLongOrNull()
            val type = current?.get("type")?.jsonPrimitive?.contentOrNull
                ?: tralbum["item_type"]?.jsonPrimitive?.contentOrNull
            val api = if (bandId != null && tralbumId != null) {
                fetchTralbumDetails(bandId, tralbumId, type)
                    ?.takeIf { it["error"]?.jsonPrimitive?.booleanOrNull != true }
            } else {
                null
            }
            val apiTags = api?.get("tags")?.jsonArray?.mapNotNull { element ->
                val tag = element.jsonObject
                // A place is where the band is, not what the release
                // is filed under — the API flags it, so it is left
                // out of the tag line.
                if (tag["isloc"]?.jsonPrimitive?.booleanOrNull == true) null
                else tag["name"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
            }
            val details = AlbumDetailsData(
                releaseDateEpochSeconds =
                    api?.get("release_date")?.jsonPrimitive?.longOrNull?.takeIf { it > 0 }
                        ?: releaseEpochOf(tralbum),
                label = api?.get("label")?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
                    ?: jsonLd?.let { jsonLdLabel(it, artist) },
                about = api?.get("about")?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
                    ?: jsonLd?.get("description")?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() },
                credits = api?.get("credits")?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() },
                tags = apiTags?.takeIf { it.isNotEmpty() }
                    ?: jsonLd?.get("keywords")?.jsonArray?.mapNotNull {
                        it.jsonPrimitive.contentOrNull?.takeIf { keyword -> keyword.isNotBlank() }
                    }.orEmpty(),
            )
            TrackLog.d(
                TAG,
                "album details: api=${api != null} date=${details.releaseDateEpochSeconds != null} " +
                    "label=${details.label != null} about=${details.about != null} " +
                    "credits=${details.credits != null} tags=${details.tags.size}",
            )
            details.takeUnless { it.isEmpty }
        }

    /**
     * The mobile API's own statement about one release — description,
     * credits, label, tags, release date — for the ids an album page's
     * blob states. An answer that will not come yields null and the
     * caller falls back to the page.
     */
    private suspend fun fetchTralbumDetails(bandId: Long, tralbumId: Long, type: String?): JsonObject? {
        val detailsUrl = MOBILE_API_BASE.newBuilder()
            .addPathSegment("tralbum_details")
            .addQueryParameter("band_id", bandId.toString())
            .addQueryParameter("tralbum_id", tralbumId.toString())
            .addQueryParameter("tralbum_type", if (type == "track") "t" else "a")
            .build()
        val request = Request.Builder()
            .url(detailsUrl)
            .header("Accept", "application/json")
            .header("User-Agent", USER_AGENT)
            .header("Cookie", IDENTITY_COOKIE)
            .get()
            .build()
        return jsonRequest(request)
    }

    /** One JSON call in the site's API shape, parsed or null. */
    private suspend fun jsonRequest(request: Request): JsonObject? =
        suspendCancellableCoroutine { continuation ->
            if (AppSettings.offlineForced.value) {
                continuation.resume(null)
                return@suspendCancellableCoroutine
            }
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

    /**
     * One page of the Discover catalogue, as album rows whose browse
     * id is the record's page URL — the address [albumTracks] opens,
     * with the page's tracking parameters stripped, as search rows
     * strip them. Asked the way the site's discover app asks it (the
     * request body is the app's own parameter shape, measured live
     * 2026-11-30: the endpoint is POST-only and answers album units).
     * A page that will not load answers empty rather than failing the
     * caller.
     */
    private suspend fun discoverAlbums(tagNormNames: List<String>, size: Int): List<BrowseItem> {
        val body = buildJsonObject {
            put("category_id", 0)
            put("tag_norm_names", buildJsonArray { tagNormNames.forEach { add(it) } })
            put("geoname_id", 0)
            put("slice", DISCOVER_SLICE_BEST_SELLING)
            put("time_facet_id", JsonNull)
            put("cursor", JsonNull)
            put("size", size)
            put("include_result_types", buildJsonArray { add("a") })
            put("followed_bands", false)
        }
        val request = Request.Builder()
            .url(DISCOVER_URL)
            .header("Accept", "application/json")
            .header("User-Agent", USER_AGENT)
            .header("Cookie", IDENTITY_COOKIE)
            .post(body.toString().toRequestBody("application/json".toMediaType()))
            .build()
        val json = try {
            jsonRequest(request)
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            TrackLog.w(TAG, "discover: request failed (${error.javaClass.simpleName})")
            null
        } ?: return emptyList()
        val results = json["results"]?.jsonArray ?: return emptyList()
        return results.mapNotNull { element ->
            val item = element.jsonObject
            if (item["itemType"]?.jsonPrimitive?.contentOrNull != "a") return@mapNotNull null
            val title = item["title"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
                ?: return@mapNotNull null
            val pageUrl = item["itemUrl"]?.jsonPrimitive?.contentOrNull
                ?.let { safeBandcampUrl(it) } ?: return@mapNotNull null
            val cleanUrl = pageUrl.newBuilder().encodedQuery(null).build()
            val imageId = item["primaryImage"]?.jsonObject
                ?.get("imageId")?.jsonPrimitive?.contentOrNull
            BrowseItem(
                browseId = cleanUrl.toString(),
                title = title,
                subtitle = item["bandName"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                thumbnailUrl = imageId?.let { "https://f4.bcbits.com/img/a${it}_16.jpg" },
                type = BrowseType.ALBUM,
            )
        }
    }

    /** A tag as the Discover catalogue names it — see [tagAlbums]. */
    private fun normalizeTagName(tag: String): String =
        tag.trim().lowercase(Locale.ROOT)
            .replace(Regex("[^a-z0-9]+"), "-")
            .trim('-')

    /**
     * The fan's wishlist, and their collection when it holds anything —
     * the one profile fetch [resolveFan] makes is the whole cost, per
     * the contract's "stay cheap" rule. A fan whose page names no
     * `fan_id` (an artist page, a wrong name) offers nothing.
     */
    override suspend fun libraryGroups(): List<LibraryGroup> = withContext(Dispatchers.IO) {
        if (username == null) {
            TrackLog.d(TAG, "groups: no username configured, returning 0")
            return@withContext emptyList()
        }
        val fan = resolveFan(identityCookie())
        if (fan == null) {
            TrackLog.d(TAG, "groups: fan page did not resolve a fan_id, returning 0")
            return@withContext emptyList()
        }
        val groups = ArrayList<LibraryGroup>()
        groups += LibraryGroup(
            id = WISHLIST_GROUP_ID,
            title = "Wishlist",
            kind = LibraryGroup.Kind.FAVORITES,
        )
        if (fan.collectionCount > 0) {
            groups += LibraryGroup(
                id = COLLECTION_GROUP_ID,
                title = "Collection",
                kind = LibraryGroup.Kind.COLLECTION,
            )
        }
        TrackLog.d(
            TAG,
            "groups: fan ${fan.fanId} collection ${fan.collectionCount} " +
                "wishlist ${fan.wishlistCount}${if (fan.wishlistHidden) " (hidden)" else ""}, " +
                "returning ${groups.size}",
        )
        groups
    }

    /**
     * One fan list, in the order Bandcamp keeps it. Items are tralbum
     * units: a track item is its own page and becomes one [Song]
     * directly; an album item expands through the same album-page
     * machinery search uses, bounded per open — an album past the bound
     * (or whose page would not load) still contributes its featured
     * track, keyed exactly as [stream] expects, rather than vanishing.
     * Merch and anything else without a tralbum is skipped.
     */
    override suspend fun libraryGroupTracks(groupId: String): List<Song> =
        withContext(Dispatchers.IO) {
            val endpoint = when (groupId) {
                WISHLIST_GROUP_ID -> "wishlist_items"
                COLLECTION_GROUP_ID -> "collection_items"
                else -> return@withContext emptyList()
            }
            if (AppSettings.offlineForced.value) return@withContext emptyList()
            val cookie = identityCookie()
            val fan = resolveFan(cookie) ?: return@withContext emptyList()

            val items = ArrayList<JsonObject>()
            var token: String? = INITIAL_TOKEN
            var pages = 0
            while (token != null && pages < MAX_GROUP_PAGES) {
                val page = fetchFanItems(endpoint, fan.fanId, token, cookie) ?: break
                page["items"]?.jsonArray?.forEach { element -> items += element.jsonObject }
                pages++
                val more = page["more_available"]?.jsonPrimitive?.booleanOrNull == true
                token = if (more) page["last_token"]?.jsonPrimitive?.contentOrNull else null
            }

            val albumItems = items.filter { it["item_type"]?.jsonPrimitive?.content == "album" }
            val expandedByUrl = coroutineScope {
                albumItems.take(MAX_GROUP_ALBUM_EXPANSIONS)
                    .mapNotNull { item ->
                        val url = item["item_url"]?.jsonPrimitive?.contentOrNull
                            ?.let { safeBandcampUrl(it) } ?: return@mapNotNull null
                        async { url.toString() to fetchAlbumTracks(url) }
                    }
                    .awaitAll()
                    .toMap()
            }

            val songs = ArrayList<Song>()
            for (item in items) {
                when (item["item_type"]?.jsonPrimitive?.content) {
                    "track" -> fanTrackSong(item)?.let { songs += it }
                    "album" -> {
                        val url = item["item_url"]?.jsonPrimitive?.contentOrNull
                        val expanded = url?.let { expandedByUrl[it] }
                        if (!expanded.isNullOrEmpty()) {
                            songs += expanded
                        } else {
                            fanFeaturedSong(item)?.let { songs += it }
                        }
                    }
                    else -> Unit
                }
                if (songs.size >= MAX_GROUP_TRACKS) break
            }
            TrackLog.d(
                TAG,
                "group $groupId: ${items.size} items ($pages pages) -> ${songs.size} tracks " +
                    "blankArtist=${songs.count { it.artist.isBlank() }}",
            )
            if (groupId == WISHLIST_GROUP_ID && items.isEmpty() &&
                fan.wishlistHidden && cookie == null
            ) {
                TrackLog.w(
                    TAG,
                    "group wishlist: this fan's wishlist is hidden from the public " +
                        "and no identity cookie is configured — Bandcamp refuses " +
                        "anonymous reads of it",
                )
            }
            songs.take(MAX_GROUP_TRACKS)
        }

    /** A wishlist/collection track item: its page is the track's own page. */
    private fun fanTrackSong(item: JsonObject): Song? {
        val url = item["item_url"]?.jsonPrimitive?.contentOrNull
            ?.takeIf { safeBandcampUrl(it) != null } ?: return null
        val title = item["item_title"]?.jsonPrimitive?.contentOrNull
            ?.takeIf { it.isNotBlank() } ?: return null
        return Song(
            videoId = SourceRegistry.trackKey(config.id, url),
            title = title,
            artist = item["band_name"]?.jsonPrimitive?.contentOrNull.orEmpty(),
            albumName = item["album_title"]?.jsonPrimitive?.contentOrNull,
            thumbnailUrl = item["item_art_url"]?.jsonPrimitive?.contentOrNull,
            durationText = durationText(
                item["featured_track_duration"]?.jsonPrimitive?.contentOrNull?.toDoubleOrNull(),
            ),
            // The item states its album only as a numeric id, which no
            // consumer here can open as an address, so albumId stays
            // unset; the band behind the item's own page is stated.
            artistId = safeBandcampUrl(url)?.let { bandKey(it) },
        )
    }

    /**
     * The featured track of an album item that was not expanded — keyed
     * `"<album page>#t<index>"`, the shape [stream] already resolves.
     */
    private fun fanFeaturedSong(item: JsonObject): Song? {
        val url = item["item_url"]?.jsonPrimitive?.contentOrNull
            ?.takeIf { safeBandcampUrl(it) != null } ?: return null
        val number = item["featured_track_number"]?.jsonPrimitive?.contentOrNull
            ?.toIntOrNull() ?: return null
        if (number < 1) return null
        val title = item["featured_track_title"]?.jsonPrimitive?.contentOrNull
            ?.takeIf { it.isNotBlank() } ?: return null
        return Song(
            videoId = SourceRegistry.trackKey(config.id, "$url#t${number - 1}"),
            title = title,
            artist = item["band_name"]?.jsonPrimitive?.contentOrNull.orEmpty(),
            albumName = item["item_title"]?.jsonPrimitive?.contentOrNull,
            thumbnailUrl = item["item_art_url"]?.jsonPrimitive?.contentOrNull,
            durationText = durationText(
                item["featured_track_duration"]?.jsonPrimitive?.contentOrNull?.toDoubleOrNull(),
            ),
            artistId = safeBandcampUrl(url)?.let { bandKey(it) },
            albumId = SourceRegistry.trackKey(config.id, url),
        )
    }

    private data class FanProfile(
        val fanId: Long,
        val collectionCount: Int,
        /** What the profile states about the wishlist: its item count
         * (masked to 0 for anonymous readers when hidden) and whether
         * the fan hides it from the public. A hidden wishlist refuses
         * anonymous reads outright — see [fetchFanItems]. */
        val wishlistCount: Int,
        val wishlistHidden: Boolean,
    )

    /**
     * The fan behind [username]: the profile page's `pagedata` blob
     * carries `fan_data.fan_id`, the collection's item count, and the
     * wishlist's count and hidden flag.
     * Resolved per call — instances are rebuilt whenever the config
     * changes, and one page fetch per library refresh is the price
     * Spotify's precedent already pays for its listing calls.
     */
    private suspend fun resolveFan(cookie: String?): FanProfile? {
        val name = username ?: return null
        if (AppSettings.offlineForced.value) return null
        val profileUrl = "https://bandcamp.com/$name".toHttpUrlOrNull() ?: return null
        val html = fetchProfileHtml(profileUrl, cookie) ?: return null
        if (isChallengePage(html)) return null
        val raw = PAGEDATA_PATTERN.find(html)?.groupValues?.getOrNull(1) ?: return null
        val blob = runCatching {
            Json.parseToJsonElement(Parser.unescapeEntities(raw, true)).jsonObject
        }.getOrNull() ?: return null
        val fanId = blob["fan_data"]?.jsonObject?.get("fan_id")?.jsonPrimitive?.contentOrNull
            ?.toLongOrNull() ?: return null
        val count = blob["collection_data"]?.jsonObject?.get("item_count")?.jsonPrimitive
            ?.contentOrNull?.toIntOrNull() ?: 0
        val wishlist = blob["wishlist_data"]?.jsonObject
        val wishlistCount = wishlist?.get("item_count")?.jsonPrimitive
            ?.contentOrNull?.toIntOrNull() ?: 0
        val wishlistHidden = wishlist?.get("hidden")?.jsonPrimitive?.booleanOrNull ?: false
        return FanProfile(fanId, count, wishlistCount, wishlistHidden)
    }

    /**
     * The Cookie header for the fan-list path: her own session, when
     * she has lent it via the `identity_cookie` secret, else the bare
     * marker the public paths send.
     */
    private fun fanCookie(cookie: String?): String =
        cookie?.let { "identity=$it" } ?: IDENTITY_COOKIE

    /** One page of a fan list from the site's internal fan API. */
    private suspend fun fetchFanItems(
        endpoint: String,
        fanId: Long,
        token: String,
        cookie: String?,
    ): JsonObject? =
        suspendCancellableCoroutine { continuation ->
            if (AppSettings.offlineForced.value) {
                continuation.resume(null)
                return@suspendCancellableCoroutine
            }
            val body = buildJsonObject {
                put("fan_id", fanId)
                put("older_than_token", token)
            }
            val request = Request.Builder()
                .url(FAN_API_BASE.newBuilder().addPathSegment(endpoint).build())
                .header("Accept", "application/json")
                .header("User-Agent", USER_AGENT)
                .header("Cookie", fanCookie(cookie))
                .post(body.toString().toRequestBody("application/json".toMediaType()))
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
                    // A list Bandcamp will not show this reader — a
                    // wishlist the fan keeps hidden, read anonymously —
                    // is answered 200 with {"error":true} rather than an
                    // HTTP failure. Name it in the log instead of
                    // letting it pass as an empty page.
                    val refused = parsed?.get("error")?.jsonPrimitive?.booleanOrNull == true
                    if (refused) {
                        TrackLog.w(TAG, "groups: fan API $endpoint refused the read (error=true)")
                    }
                    if (continuation.isActive) continuation.resume(if (refused) null else parsed)
                }
            })
        }

    override suspend fun stream(trackId: String, request: StreamRequest): SourceStream? =
        withContext(Dispatchers.IO) {
            if (AppSettings.offlineForced.value) return@withContext null
            // A queued album track is "<album page>#t<trackinfo index>"; a
            // plain track is its own page and always index 0.
            val pagePart = trackId.substringBefore('#')
            val index = trackId.substringAfter("#t", "").toIntOrNull() ?: 0
            val pageUrl = safeBandcampUrl(pagePart) ?: return@withContext null
            val html = fetchHtml(pageUrl, cookie = cartClientIdCookie()) ?: return@withContext null
            val tralbum = extractTralbum(html) ?: return@withContext null
            val trackinfo = tralbum["trackinfo"]?.jsonArray ?: return@withContext null
            val track = trackinfo.getOrNull(index)?.jsonObject ?: return@withContext null
            // No published preview file: a paid or unreleased track. A miss,
            // not an error — the resolver moves on to the next source.
            val file = track["file"]?.jsonObject ?: return@withContext null
            val mp3 = file["mp3-128"]?.jsonPrimitive?.content ?: return@withContext null
            if (!isStreamHost(mp3)) return@withContext null
            SourceStream(
                url = mp3,
                format = StreamFormat(codec = "mp3", kbps = 128),
                headers = mapOf("Referer" to pageUrl.toString()),
                // The public pages publish only the 128k preview; saying so
                // when lossless was asked for is the interface's whole point.
                belowRequest = request is StreamRequest.Lossless,
                durationSec = track["duration"]?.jsonPrimitive?.content?.toDoubleOrNull()?.toInt(),
            )
        }

    // ── Page plumbing ────────────────────────────────────────────────────

    private suspend fun fetchHtml(url: HttpUrl, cookie: String): String? =
        suspendCancellableCoroutine { continuation ->
            if (AppSettings.offlineForced.value) {
                continuation.resume(null)
                return@suspendCancellableCoroutine
            }
            val request = Request.Builder()
                .url(url)
                .header("Accept", "text/html,application/xhtml+xml;q=0.9,*/*;q=0.5")
                .header("User-Agent", USER_AGENT)
                .header("Cookie", cookie)
                .get()
                .build()
            val call = pageClient.newCall(request)
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (continuation.isActive) continuation.resumeWithException(e)
                }

                override fun onResponse(call: Call, response: Response) {
                    val body = try {
                        response.use {
                            if (!it.isSuccessful) return@use null
                            val contentType = it.header("Content-Type").orEmpty()
                            if (contentType.isNotBlank() && !contentType.contains("html", ignoreCase = true)) {
                                return@use null
                            }
                            it.body.readBoundedUtf8(MAX_PAGE_BYTES)
                        }
                    } catch (error: Exception) {
                        if (continuation.isActive) continuation.resumeWithException(error)
                        return
                    }
                    if (continuation.isActive) continuation.resume(body)
                }
            })
        }

    /**
     * The profile-page fetch: [fetchHtml]'s client refuses redirects,
     * which album pages never need, but a fan page may legitimately
     * canonicalise — so this rides the shared client, which follows.
     */
    private suspend fun fetchProfileHtml(url: HttpUrl, cookie: String?): String? =
        suspendCancellableCoroutine { continuation ->
            if (AppSettings.offlineForced.value) {
                continuation.resume(null)
                return@suspendCancellableCoroutine
            }
            val request = Request.Builder()
                .url(url)
                .header("Accept", "text/html,application/xhtml+xml;q=0.9,*/*;q=0.5")
                .header("User-Agent", USER_AGENT)
                .header("Cookie", fanCookie(cookie))
                .get()
                .build()
            val call = client.newCall(request)
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (continuation.isActive) continuation.resumeWithException(e)
                }

                override fun onResponse(call: Call, response: Response) {
                    val body = try {
                        response.use {
                            if (!it.isSuccessful) return@use null
                            it.body.readBoundedUtf8(MAX_PAGE_BYTES)
                        }
                    } catch (error: Exception) {
                        if (continuation.isActive) continuation.resumeWithException(error)
                        return
                    }
                    if (continuation.isActive) continuation.resume(body)
                }
            })
        }

    /** This body's text, or null when it runs past [maxBytes] — a page is sized or it is not one. */
    private fun ResponseBody.readBoundedUtf8(maxBytes: Int): String? {
        val buffered = source()
        buffered.request(maxBytes + 1L)
        if (buffered.buffer.size > maxBytes) return null
        return buffered.buffer.readUtf8()
    }

    private fun extractTralbum(html: String): JsonObject? {
        val raw = TRALBUM_PATTERN.find(html)?.groupValues?.getOrNull(1) ?: return null
        val json = Parser.unescapeEntities(raw, true)
        return runCatching { Json.parseToJsonElement(json).jsonObject }.getOrNull()
    }

    /**
     * When the release came out, as the blob states it: the top-level
     * `album_release_date` ("13 Nov 2026 00:00:00 GMT"), carried by
     * album and track pages alike (measured live 2026-12-08). A date
     * the blob does not state, or states in a shape this does not
     * read, yields null rather than a parsed guess.
     */
    private fun releaseEpochOf(tralbum: JsonObject): Long? {
        val raw = tralbum["album_release_date"]?.jsonPrimitive?.contentOrNull
            ?.takeIf { it.isNotBlank() } ?: return null
        val format = SimpleDateFormat("dd MMM yyyy HH:mm:ss z", Locale.ENGLISH)
        return runCatching { format.parse(raw)?.time?.div(1000) }.getOrNull()
    }

    /** The release year [releaseEpochOf] states, for the per-track stamp. */
    private fun releaseYearOf(tralbum: JsonObject): Int? {
        val epoch = releaseEpochOf(tralbum) ?: return null
        val calendar = Calendar.getInstance(TimeZone.getTimeZone("UTC"))
        calendar.timeInMillis = epoch * 1000
        return calendar.get(Calendar.YEAR).takeIf { it > 0 }
    }

    /**
     * The page's JSON-LD block (schema.org MusicAlbum), which Bandcamp
     * renders into every album page beside the blob: it carries the
     * description, the keywords and — the pair [jsonLdLabel] reads —
     * the credited artist and the publishing account as separate
     * names. Absent or unparseable yields null; the blob alone still
     * describes the release's tracks.
     */
    private fun pageJsonLd(html: String): JsonObject? {
        val raw = JSONLD_PATTERN.find(html)?.groupValues?.getOrNull(1) ?: return null
        val json = Parser.unescapeEntities(raw, true)
        return runCatching { Json.parseToJsonElement(json).jsonObject }.getOrNull()
    }

    /**
     * The label a release states, from its JSON-LD: the publishing
     * account, when it is not the credited artist. A label account's
     * release names the label as publisher and the artist as artist
     * (measured live 2026-12-08: publisher "ant-zen", byArtist
     * "control"); a self-release names the same account twice, which
     * is no label at all, so it yields null rather than dressing the
     * artist up as their own label.
     */
    private fun jsonLdLabel(jsonLd: JsonObject, artist: String): String? {
        val publisher = jsonLd["publisher"]?.jsonObject
            ?.get("name")?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
            ?: return null
        val credited = jsonLd["byArtist"]?.jsonObject
            ?.get("name")?.jsonPrimitive?.contentOrNull
            ?: artist
        return publisher.takeUnless { it.equals(credited, ignoreCase = true) }
    }

    /**
     * The release's artist as the page's own blob states it. The
     * top-level `artist` is the measured home — album and track pages
     * alike carry it — with the `current` block's `artist` and the
     * first track's as the same response's own fallbacks, so a page
     * variant that states it in only one of those places still names
     * the artist instead of sending the song out blank.
     */
    private fun tralbumArtist(tralbum: JsonObject): String {
        val top = tralbum["artist"]?.jsonPrimitive?.contentOrNull
        if (!top.isNullOrBlank()) return top
        val current = tralbum["current"]?.jsonObject?.get("artist")
            ?.jsonPrimitive?.contentOrNull
        if (!current.isNullOrBlank()) return current
        val firstTrack = tralbum["trackinfo"]?.jsonArray?.firstOrNull()?.jsonObject
            ?.get("artist")?.jsonPrimitive?.contentOrNull
        return firstTrack?.takeIf { it.isNotBlank() }.orEmpty()
    }

    /**
     * The artist a page names outside its `data-tralbum` blob: the
     * `og:title` meta, which Bandcamp renders "<release>, by <artist>"
     * on album and track pages alike. Measured live 2026-12-01 on a
     * label account's pages (ant-zen): the blob there carries no artist
     * in any of the places [tralbumArtist] looks — no top-level key, no
     * `current.artist`, no per-track artist — while og:title names the
     * artist on the very same HTML ("enemy, by control"). Pages that
     * state the artist in the blob keep it as the first source; this is
     * only the fallback for a blob that names nobody. [knownTitle] is
     * the title the caller already trusts (the release's, or the
     * track's), and an og:title that does not open with exactly it is
     * not believed: the suffix is only read off a title that matches,
     * so a page shape this does not understand yields nothing rather
     * than a wrong name.
     */
    private fun pageArtist(html: String, knownTitle: String?): String? {
        val tag = OG_TITLE_PATTERN.find(html)?.value ?: return null
        val raw = CONTENT_ATTR_PATTERN.find(tag)?.groupValues?.getOrNull(1)
            ?: return null
        val ogTitle = Parser.unescapeEntities(raw, true).trim()
        val marker = ", by "
        val split = ogTitle.lastIndexOf(marker)
        if (split < 0) return null
        val artist = ogTitle.substring(split + marker.length).trim()
        if (artist.isBlank()) return null
        if (knownTitle != null &&
            ogTitle.substring(0, split).trim() != knownTitle.trim()
        ) return null
        return artist
    }

    /**
     * The home page of the band behind any of its pages — the address
     * this source's songs name as their artist identity. A band's pages
     * live on its own subdomain, whose root is the home; on the shared
     * host the first path segment names the band the same way. This is
     * the identity the responses actually state for an artist: the
     * tralbum blob names the band only as a numeric `current.band_id`
     * (measured 2026-12-08: no `band_url` anywhere in the blob, and fan
     * items state a subdomain hint rather than a URL), and the page's
     * address is where that band is reached. A label page's band is the
     * label — the credited artist's name rides in [Song.artist] as
     * before; the id names the page's band.
     */
    private fun bandHomeUrl(pageUrl: HttpUrl): String? {
        val home = if (pageUrl.host == SITE_HOST) {
            val slug = pageUrl.pathSegments.firstOrNull()
                ?.takeIf { it.isNotBlank() } ?: return null
            pageUrl.newBuilder().encodedPath("/$slug").encodedQuery(null).build()
        } else {
            pageUrl.newBuilder().encodedPath("/").encodedQuery(null).build()
        }
        return home.toString()
    }

    /** A song's artist identity in this source: the [bandHomeUrl] as a track key. */
    private fun bandKey(pageUrl: HttpUrl): String? =
        bandHomeUrl(pageUrl)?.let { SourceRegistry.trackKey(config.id, it) }

    private fun artworkUrl(tralbum: JsonObject, page: HttpUrl): String? {
        val artId = tralbum["art_id"]?.jsonPrimitive?.content?.takeIf { it != "null" } ?: return null
        // The album art CDN shape Bandcamp's own pages build from art_id.
        return "https://f4.bcbits.com/img/a${artId}_16.jpg"
            .takeIf { page.scheme == "https" }
    }

    private fun subheadArtist(row: org.jsoup.nodes.Element): String? =
        SUBHEAD_BY.find(row.selectFirst(".subhead")?.text().orEmpty())
            ?.groupValues?.getOrNull(1)?.trim()?.takeIf { it.isNotBlank() }

    private fun subheadAlbum(row: org.jsoup.nodes.Element): String? =
        SUBHEAD_FROM.find(row.selectFirst(".subhead")?.text().orEmpty())
            ?.groupValues?.getOrNull(1)?.trim()?.takeIf { it.isNotBlank() }

    private fun durationText(seconds: Double?): String? {
        if (seconds == null || seconds <= 0) return null
        val total = seconds.toInt()
        return "%d:%02d".format(total / 60, total % 60)
    }

    private fun isChallengePage(html: String): Boolean = html.contains("Client Challenge")

    private fun safeBandcampUrl(raw: String): HttpUrl? {
        val url = raw.toHttpUrlOrNull() ?: return null
        if (url.scheme != "https" || url.encodedUsername.isNotEmpty() || url.encodedPassword.isNotEmpty()) {
            return null
        }
        if (url.host != SITE_HOST && !url.host.endsWith(".bandcamp.com")) return null
        return url.newBuilder().fragment(null).build()
    }

    private fun isStreamHost(raw: String): Boolean {
        val url = raw.toHttpUrlOrNull() ?: return false
        return url.scheme == "https" && url.host.endsWith("bcbits.com")
    }

    private fun cartClientIdCookie(): String {
        val bytes = ByteArray(32)
        SecureRandom().nextBytes(bytes)
        val hex = bytes.joinToString("") { "%02x".format(it) }
        return "cart_client_id:\"$hex\""
    }

    private companion object {
        const val TAG = "BandcampSource"
        const val SITE_HOST = "bandcamp.com"
        const val IDENTITY_COOKIE = "identity"
        /** The secrets-store key for the fan-list session — see [identityCookie]. */
        const val IDENTITY_COOKIE_KEY = "identity_cookie"
        /** [libraryGroups] ids of the fan lists; not Bandcamp ids. */
        const val WISHLIST_GROUP_ID = "wishlist"
        const val COLLECTION_GROUP_ID = "collection"
        const val MAX_QUERY_LENGTH = 160
        const val MAX_RESULTS = 60
        /** Search result pages walked per query, fetched in parallel (~20 rows a page). */
        const val MAX_SEARCH_PAGES = 3
        /** Fan-list pages per group open (the API serves 20 items a page). */
        const val MAX_GROUP_PAGES = 5
        /** Album pages one group open will fetch to expand album items. */
        const val MAX_GROUP_ALBUM_EXPANSIONS = 25
        const val MAX_GROUP_TRACKS = 1000
        const val MAX_PAGE_BYTES = 2 * 1024 * 1024
        const val MAX_JSON_BYTES = 8 * 1024 * 1024
        /**
         * Where a fan-list walk starts: a token dated past every real
         * item, so the first page is the newest page. Measured live —
         * the API answers it with the first 20 items and a real
         * `last_token` to continue from.
         */
        const val INITIAL_TOKEN = "9999999999:9999999999:a::"
        const val USER_AGENT = "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36"
        val SEARCH_BASE = "https://bandcamp.com/search".toHttpUrlOrNull()!!
        val DISCOVER_URL = "https://bandcamp.com/api/discover/1/discover_web".toHttpUrlOrNull()!!
        /** The discover app's own name for its best-selling slice. */
        const val DISCOVER_SLICE_BEST_SELLING = "top"
        /** What one tag page asks for: a screenful and then some, in one batch. */
        const val TAG_PAGE_SIZE = 48
        val FAN_API_BASE = "https://bandcamp.com/api/fancollection/1/".toHttpUrlOrNull()!!
        val MOBILE_API_BASE = "https://bandcamp.com/api/mobile/22/".toHttpUrlOrNull()!!
        val USERNAME_PATTERN = Regex("[A-Za-z0-9][A-Za-z0-9_-]*")
        val PAGEDATA_PATTERN = Regex("id=\"pagedata\"[^>]*data-blob=\"([^\"]*)\"")
        val TRALBUM_PATTERN = Regex("data-tralbum=\"([^\"]*)\"")
        val JSONLD_PATTERN = Regex(
            "<script[^>]*id=\"tralbum-jsonld\"[^>]*>(.*?)</script>",
            RegexOption.DOT_MATCHES_ALL,
        )
        val OG_TITLE_PATTERN = Regex("<meta[^>]*property=\"og:title\"[^>]*>")
        val CONTENT_ATTR_PATTERN = Regex("content=\"([^\"]*)\"")
        val SUBHEAD_BY = Regex("by\\s+(.+)$")
        val SUBHEAD_FROM = Regex("from\\s+(.+?)\\s+by\\s+")

        /** Shared with every instance: connections are pooled per client, and a source is built per config. */
        val client: OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .build()

        /** Page fetches refuse redirects, as the fork's did: an album page never needs one. */
        val pageClient: OkHttpClient = client.newBuilder()
            .followRedirects(false)
            .followSslRedirects(false)
            .build()
    }
}
