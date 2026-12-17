package com.music.bitchord.data.sources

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
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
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
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Read-only adapter for the Internet Archive's audio collections.
 *
 * Wholly official, keyless plumbing: `advancedsearch.php` finds audio
 * items anywhere in the Archive (scoped by media type alone, never by
 * collection), each item's metadata names the files it publishes,
 * and a file plays from the item's own download URL. Nothing is scraped
 * that the Archive does not offer as an API, and only audio files the
 * item itself lists are ever handed to the player.
 *
 * One item often publishes the same song in several formats at once —
 * the uploader's lossless files with the Archive's own lightweight
 * derivatives riding beside them, say — so the files are grouped by
 * song before anything is handed out: one song, one file, taken from
 * the version the listener prefers (see [preferredVersion]). When an
 * item carries both versions, the other is offered beside it as an
 * album row of its own — "<title>（ロスレス版）" / "<title>（軽量版）" —
 * so the choice survives as a folder rather than being made silently
 * here, and no song is ever listed once per format it happens to
 * exist in.
 *
 * Ported from the MusicBeatSP fork's source of the same name for
 * Discguise. Two contract differences from the fork are absorbed here:
 * the search signature carries Auden's [StreamRequest] and
 * [TrackMatcher.Target] (both ignored — one catalogue, no tiers to ask
 * at), and the fork's caller-side search timeout has no counterpart in
 * Auden's contract, so the budget is kept inside the source instead:
 * a search that has not landed within [SEARCH_TIMEOUT_MS] answers
 * empty rather than holding its caller up. The fork's album details
 * are ported with the contract type they needed (see [albumDetails]),
 * and its favourites group with the library-group display that has
 * since landed (see [libraryGroups]).
 *
 * The one library this source has is the listener's favourites,
 * offered as a group when they name their Archive screen name in the
 * source's settings: the Archive publishes them as the `fav-<screen
 * name>` collection, so the same search reads them with no sign-in
 * at all.
 */
class InternetArchiveSource(
    override val config: SourceConfig,
) : MusicSource, SourceRegistry.ConfigBacked {

    override val configId: String get() = config.id
    override val kind: SourceKind get() = SourceKind.INTERNET_ARCHIVE
    override val displayName: String get() = config.label.ifBlank { SourceKind.INTERNET_ARCHIVE.label }

    /**
     * Which version of a song this source hands out as the plain one,
     * from this source's user settings (`version_preference`; schema in
     * [SourceUserSettings]): the lossless files an item was uploaded
     * with, or the lightweight derivatives the Archive makes of them.
     * An unset or unrecognised value reads as the declared default,
     * lossless — the side this source's LOSSLESS badge has always
     * described. The other version is not discarded: an item carrying
     * both offers it as a folder of its own (see [searchAlbums]).
     */
    private val preferredVersion: Version
        get() = if (config.settings[VERSION_PREFERENCE_KEY]
                ?.trim()?.equals(Version.LIGHTWEIGHT.suffix, ignoreCase = true) == true
        ) {
            Version.LIGHTWEIGHT
        } else {
            Version.LOSSLESS
        }

    /** The version that is not [preferredVersion]. */
    private val otherVersion: Version
        get() = if (preferredVersion == Version.LOSSLESS) Version.LIGHTWEIGHT else Version.LOSSLESS

    /**
     * The listener's Archive screen name, from this source's user
     * settings (`SourceConfig.settings["screen_name"]`; schema in
     * [SourceUserSettings]). A public string, not a credential: the
     * Archive publishes a listener's favourites as the collection
     * `fav-<screen name>`, readable by anyone, and the name is all
     * that reading them takes. A pasted profile URL (`…/details/@name`)
     * is reduced to the name. Null when unset or not shaped like a
     * screen name, in which case this source offers no group.
     */
    private val screenName: String? = config.settings[SCREEN_NAME_KEY]
        ?.trim()
        ?.substringAfterLast('/')
        ?.removePrefix("@")
        ?.takeIf { IDENTIFIER_PATTERN.matches(it) }

    // No request is needed just to render a built-in source row.
    override suspend fun health(): SourceHealth = SourceHealth.Ok()

    /** [waitForAll], [request] and [target] are moot: one catalogue, no tiers, no backend fan-out to wait on. */
    override suspend fun search(
        query: String,
        limit: Int,
        waitForAll: Boolean,
        request: StreamRequest?,
        target: TrackMatcher.Target?,
    ): List<Song> = withTimeoutOrNull(SEARCH_TIMEOUT_MS) { searchWithin(query, limit) } ?: emptyList()

    private suspend fun searchWithin(query: String, limit: Int): List<Song> =
        withContext(Dispatchers.IO) {
            if (query.isBlank() || AppSettings.offlineForced.value) return@withContext emptyList()
            val boundedLimit = limit.coerceIn(1, MAX_RESULTS)
            val items = searchItems(query, MAX_ITEMS)
            coroutineScope {
                // Track rows carry the preferred version only; the
                // other version is reached through its album row.
                items.map { item -> async { fetchItemTracks(item, boundedLimit, preferredVersion) } }
                    .awaitAll()
                    .flatten()
                    .distinctBy { it.videoId }
                    .take(boundedLimit)
            }
        }

    /**
     * The items a search names, as rows to open rather than tracks to
     * play — the same items [search] expands, left unexpanded: an
     * Archive item *is* the album here, so its row opens the item's
     * page through [albumTracks], the way a Bandcamp search's album
     * rows open theirs. A row's id is the item's identifier itself,
     * which is all that read needs.
     *
     * An item carrying both versions of its songs names two rows: the
     * plain one, whose tracks are the preferred version's, and one for
     * the other version, titled as its own folder ("<title>（軽量版）"
     * when lossless is preferred) and carrying the version in its id,
     * which is how [albumTracks] knows which pressing was asked for.
     * Telling the two apart takes each item's metadata, so the items
     * are expanded here after all — in parallel, and an item whose
     * metadata will not land keeps its plain row alone rather than
     * failing the search over a folder it may not even have.
     */
    override suspend fun searchAlbums(query: String, limit: Int): List<BrowseItem> =
        withTimeoutOrNull(SEARCH_TIMEOUT_MS) { searchAlbumsWithin(query, limit) } ?: emptyList()

    private suspend fun searchAlbumsWithin(query: String, limit: Int): List<BrowseItem> =
        withContext(Dispatchers.IO) {
            if (query.isBlank() || AppSettings.offlineForced.value) return@withContext emptyList()
            val boundedLimit = limit.coerceIn(1, MAX_RESULTS)
            val items = searchItems(query, boundedLimit).distinctBy { it.identifier }
            coroutineScope {
                items.map { item -> async { albumRowsFor(item) } }
                    .awaitAll()
                    .flatten()
            }
        }

    /** One item's album rows: its plain row, plus its other version's folder when it has one. */
    private suspend fun albumRowsFor(item: ArchiveItem): List<BrowseItem> {
        val plain = BrowseItem(
            browseId = item.identifier,
            title = item.title,
            subtitle = item.creator,
            thumbnailUrl = artworkUrl(item.identifier),
            type = BrowseType.ALBUM,
        )
        val metadata = fetchJson(metadataUrl(item.identifier)) ?: return listOf(plain)
        if (!hasBothVersions(metadata)) return listOf(plain)
        val other = otherVersion
        return listOf(
            plain,
            BrowseItem(
                browseId = "${item.identifier}@${other.suffix}",
                title = "${item.title}（${other.folderLabel}）",
                subtitle = item.creator,
                thumbnailUrl = artworkUrl(item.identifier),
                type = BrowseType.ALBUM,
            ),
        )
    }

    /**
     * Items the Archive files under one subject, as album rows — the
     * subject is the catalogue's own tag field, the same one
     * [albumDetails] reads back off an item. The tag arrives as a
     * release or a genre list displays it and is read in the form
     * subjects take: lowercased, with dashes turned back to the spaces
     * the subject keeps ("hip-hop" names the subject "hip hop"). The
     * rows are the search rows' own shape, version folders included,
     * so an opened row is answered by [albumTracks] exactly as a
     * search row is. A subject the Archive does not hold answers
     * empty.
     */
    override suspend fun tagAlbums(tag: String): List<BrowseItem> =
        withTimeoutOrNull(SEARCH_TIMEOUT_MS) { tagAlbumsWithin(tag) } ?: emptyList()

    private suspend fun tagAlbumsWithin(tag: String): List<BrowseItem> =
        withContext(Dispatchers.IO) {
            if (AppSettings.offlineForced.value) return@withContext emptyList()
            val subject = tag.trim().lowercase(Locale.ROOT)
                .replace('-', ' ')
                .replace(Regex("[\"\\]"), "")
                .replace(Regex("\\s+"), " ")
                .trim()
            if (subject.isEmpty()) return@withContext emptyList()
            val items = searchItems("subject:\"$subject\"", TAG_ITEM_ROWS).distinctBy { it.identifier }
            coroutineScope {
                items.map { item -> async { albumRowsFor(item) } }
                    .awaitAll()
                    .flatten()
            }
        }

    /**
     * One item's tracks, fetched when its search row is opened. The
     * item is named by its own metadata page here — a row opened from
     * search arrives carrying nothing but the identifier — and
     * expanded through the same file walk [search] uses. A row for
     * the item's other version carries that version in its id (see
     * [searchAlbums]) and is answered with that pressing's tracks; the
     * plain row is answered with the preferred version's.
     */
    override suspend fun albumTracks(albumId: String): List<Song> =
        withContext(Dispatchers.IO) {
            if (AppSettings.offlineForced.value) return@withContext emptyList()
            val (identifier, version) = parseAlbumRef(albumId) ?: return@withContext emptyList()
            val metadata = fetchJson(metadataUrl(identifier)) ?: return@withContext emptyList()
            val item = itemFromMetadata(identifier, metadata) ?: return@withContext emptyList()
            tracksFromMetadata(item, metadata, MAX_TRACKS_PER_ITEM, version ?: preferredVersion)
        }

    /**
     * What the Archive itself states about one item, for its album
     * page: the date its metadata names, the publisher when it names
     * one other than the creator, the item's own description with its
     * markup taken out, and its subject tags. A field the metadata
     * does not state stays unstated; an item that states nothing
     * answers null, and its page shows its tracks alone. A versioned
     * folder id (see [searchAlbums]) names the same item — the
     * details are the item's, not the pressing's.
     */
    override suspend fun albumDetails(albumId: String): AlbumDetailsData? =
        withContext(Dispatchers.IO) {
            if (AppSettings.offlineForced.value) return@withContext null
            val (identifier, _) = parseAlbumRef(albumId) ?: return@withContext null
            val metadata = fetchJson(metadataUrl(identifier)) ?: return@withContext null
            val block = metadata["metadata"]?.jsonObject ?: return@withContext null
            val creator = (block.textOrArray("creator") ?: "").trim()
            val details = AlbumDetailsData(
                releaseDateEpochSeconds = releaseEpochOf(block),
                label = block.textOrArray("publisher")?.trim()
                    ?.takeIf { it.isNotBlank() && !it.equals(creator, ignoreCase = true) },
                about = block.textOrArray("description")
                    ?.let { plainText(it) }
                    ?.takeIf { it.isNotBlank() },
                tags = subjectsOf(block),
            )
            details.takeUnless { it.isEmpty }
        }

    /**
     * The listener's favourites, when a screen name is configured. The
     * group is offered on the strength of the setting alone — no
     * request is made here, per the contract's "stay cheap" rule;
     * whether the collection holds anything is answered when it is
     * opened.
     */
    override suspend fun libraryGroups(): List<LibraryGroup> {
        if (screenName == null) {
            TrackLog.d(TAG, "groups: no screen name configured, returning 0")
            return emptyList()
        }
        return listOf(
            LibraryGroup(
                id = FAVORITES_GROUP_ID,
                title = "Favorites",
                kind = LibraryGroup.Kind.FAVORITES,
            ),
        )
    }

    /**
     * The audio items in the `fav-<screen name>` collection, most
     * recently favourited first, each expanded through the same
     * metadata/file machinery [search] uses, in the preferred version
     * (see [preferredVersion]). Favourites mix media types, so the
     * `mediatype:audio` filter stays. Neither favourites nor search
     * are scoped by collection — a favourite is a favourite wherever
     * it lives.
     */
    override suspend fun libraryGroupTracks(groupId: String): List<Song> =
        withContext(Dispatchers.IO) {
            val name = screenName ?: return@withContext emptyList()
            if (groupId != FAVORITES_GROUP_ID || AppSettings.offlineForced.value) {
                return@withContext emptyList()
            }
            val lucene = "collection:fav-$name AND mediatype:audio"
            val url = SEARCH_URL.newBuilder()
                .addQueryParameter("q", lucene)
                .addQueryParameter("fl[]", "identifier")
                .addQueryParameter("fl[]", "title")
                .addQueryParameter("fl[]", "creator")
                .addQueryParameter("rows", MAX_FAVORITE_ITEMS.toString())
                .addQueryParameter("sort[]", "addeddate desc")
                .addQueryParameter("output", "json")
                .build()
            val json = fetchJson(url) ?: return@withContext emptyList()
            val docs = json["response"]?.jsonObject?.get("docs")?.jsonArray
                ?: return@withContext emptyList()
            val items = docs.mapNotNull { element ->
                val doc = element.jsonObject
                val identifier = doc["identifier"]?.jsonPrimitive?.content
                    ?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                ArchiveItem(
                    identifier = identifier,
                    title = doc.textOrArray("title") ?: identifier,
                    creator = doc.textOrArray("creator").orEmpty(),
                )
            }
            val songs = coroutineScope {
                items.map { item -> async { fetchItemTracks(item, MAX_TRACKS_PER_ITEM, preferredVersion) } }
                    .awaitAll()
                    .flatten()
                    .distinctBy { it.videoId }
                    .take(MAX_GROUP_TRACKS)
            }
            TrackLog.d(TAG, "favorites of $name: ${items.size} items -> ${songs.size} tracks")
            songs
        }

    /**
     * An album id as [searchAlbums] states it — an item identifier,
     * with "@<version>" riding on it when the row names one specific
     * version's folder — taken apart into the identifier and the
     * version it names, or null when what remains is not shaped like
     * an identifier. An Archive identifier never contains "@", so the
     * suffix is unambiguous.
     */
    private fun parseAlbumRef(albumId: String): Pair<String, Version?>? {
        val trimmed = albumId.trim()
        val version = Version.entries.firstOrNull { trimmed.endsWith("@${it.suffix}") }
        val identifier = if (version != null) {
            trimmed.removeSuffix("@${version.suffix}")
        } else {
            trimmed
        }
        if (!IDENTIFIER_PATTERN.matches(identifier)) return null
        return identifier to version
    }

    /**
     * The items one Archive search names, before any of them is
     * expanded into tracks. Every audio item in the Archive is in
     * scope: media type is the only scoping, with no collection
     * clause — a collection whitelist silently hid items living
     * outside the famous music collections (an item in `hifidelity`,
     * say, could have any number of hits and still return nothing
     * here). The query is matched against every field, the way the
     * Archive's own search box treats a bare phrase.
     */
    private suspend fun searchItems(query: String, rows: Int): List<ArchiveItem> {
        val lucene = "(${query.trim().take(MAX_QUERY_LENGTH)}) AND mediatype:audio"
        val url = SEARCH_URL.newBuilder()
            .addQueryParameter("q", lucene)
            .addQueryParameter("fl[]", "identifier")
            .addQueryParameter("fl[]", "title")
            .addQueryParameter("fl[]", "creator")
            .addQueryParameter("rows", rows.toString())
            .addQueryParameter("output", "json")
            .build()
        val json = fetchJson(url) ?: return emptyList()
        val docs = json["response"]?.jsonObject?.get("docs")?.jsonArray
            ?: return emptyList()
        return docs.mapNotNull { element ->
            val doc = element.jsonObject
            val identifier = doc["identifier"]?.jsonPrimitive?.content
                ?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            ArchiveItem(
                identifier = identifier,
                // advancedsearch returns creator (and rarely title) as an
                // array when there are several; take the first, as text.
                title = doc.textOrArray("title") ?: identifier,
                creator = doc.textOrArray("creator").orEmpty(),
            )
        }
    }

    private fun metadataUrl(identifier: String): HttpUrl =
        METADATA_URL.newBuilder().addPathSegment(identifier).build()

    /** An item's own cover, as the Archive serves it. */
    private fun artworkUrl(identifier: String): String =
        "https://archive.org/services/img/$identifier"

    /** The item as its own metadata page names it, for [albumTracks]. */
    private fun itemFromMetadata(identifier: String, metadata: JsonObject): ArchiveItem? {
        val block = metadata["metadata"]?.jsonObject ?: return null
        return ArchiveItem(
            identifier = identifier,
            title = block.textOrArray("title") ?: identifier,
            creator = block.textOrArray("creator").orEmpty(),
        )
    }

    /**
     * The release moment an item's metadata states, as epoch seconds:
     * its `date` when that parses as one (ISO day, or the bare year
     * Archive items so often carry), else the year its `year` names.
     * Null when the metadata states neither — never guessed from the
     * upload date, which is when the file arrived, not when the music
     * came out.
     */
    private fun releaseEpochOf(block: JsonObject): Long? {
        block.textOrArray("date")?.trim()?.takeIf { it.isNotEmpty() }?.let { raw ->
            runCatching { LocalDate.parse(raw.take(10)) }.getOrNull()
                ?.let { return it.atStartOfDay(ZoneOffset.UTC).toEpochSecond() }
            raw.take(4).toIntOrNull()?.let { year ->
                return LocalDate.of(year, 1, 1).atStartOfDay(ZoneOffset.UTC).toEpochSecond()
            }
        }
        return block.textOrArray("year")?.trim()?.take(4)?.toIntOrNull()?.let { year ->
            LocalDate.of(year, 1, 1).atStartOfDay(ZoneOffset.UTC).toEpochSecond()
        }
    }

    /**
     * [raw] as readable prose: the markup Archive descriptions carry
     * (links, emphasis, the occasional table) comes out, the text
     * stays. A tag never survives into what the reader sees; line
     * breaks do, as the spacing the writer put there.
     */
    private fun plainText(raw: String): String = raw
        .replace(Regex("(?i)<br\\s*/?>"), "\n")
        .replace(Regex("(?i)</p>\\s*<p>"), "\n\n")
        .replace(Regex("<[^>]+>"), "")
        .replace("&nbsp;", " ")
        .replace("&amp;", "&")
        .replace("&lt;", "<")
        .replace("&gt;", ">")
        .replace("&quot;", "\"")
        .replace("&#39;", "'")
        .replace(Regex("[ \\t]+"), " ")
        .replace(Regex("\\n{3,}"), "\n\n")
        .trim()

    /**
     * An item's subjects as its tags: split on the Archive's own
     * separators, location filings dropped (the page's own place tags
     * are not the music's), de-duplicated and capped at [MAX_TAGS].
     */
    private fun subjectsOf(block: JsonObject): List<String> {
        val raw: List<String> = when (val element = block["subject"]) {
            is kotlinx.serialization.json.JsonArray ->
                element.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
            is JsonPrimitive -> listOfNotNull(element.contentOrNull)
            else -> emptyList()
        }
        return raw.asSequence()
            .flatMap { it.split(';', '\n') }
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .filterNot { it.contains("http", ignoreCase = true) }
            .distinctBy { it.lowercase(Locale.ROOT) }
            .take(MAX_TAGS)
            .toList()
    }

    private suspend fun fetchItemTracks(item: ArchiveItem, limit: Int, version: Version): List<Song> {
        val metadata = fetchJson(metadataUrl(item.identifier)) ?: return emptyList()
        return tracksFromMetadata(item, metadata, limit, version)
    }

    /**
     * One item's songs in one version: one song, one file. The songs
     * of the preferred version wear the item's own title and album id,
     * the way this source has always stated them; the other version's
     * wear its folder title and a versioned album id, so each pressing
     * opens as the folder it was listed as. The quality badge follows
     * the file actually chosen, not the version's name: a song the
     * item carries only as an MP3 wears no LOSSLESS badge even in the
     * lossless folder it fell back into.
     */
    private fun tracksFromMetadata(
        item: ArchiveItem,
        metadata: JsonObject,
        limit: Int,
        version: Version,
    ): List<Song> {
        val artwork = artworkUrl(item.identifier)
        val isPreferred = version == preferredVersion
        val albumName = if (isPreferred) item.title else "${item.title}（${version.folderLabel}）"
        val albumRef = if (isPreferred) item.identifier else "${item.identifier}@${version.suffix}"
        return stemGroups(metadata).mapNotNull { group ->
            val chosen = pickInVersion(group, version) ?: return@mapNotNull null
            Song(
                videoId = SourceRegistry.trackKey(config.id, "${item.identifier}/${chosen.name}"),
                title = chosen.title,
                artist = item.creator,
                albumName = albumName,
                thumbnailUrl = artwork,
                durationText = durationText(chosen.length),
                sourceQuality = if (chosen.lossless) "LOSSLESS" else null,
                albumId = SourceRegistry.trackKey(config.id, albumRef),
            )
        }.take(limit)
    }

    /**
     * The item's playable files grouped by song — a song is the
     * filename with its extension taken off, so the FLAC an uploader
     * sent and the MP3 the Archive derived from it land in one group.
     * Grouping by the filename rather than the stated title is
     * deliberate: the two can disagree (files named in one language,
     * titled in another), and the name is the one thing every
     * pressing of a song shares. Groups keep the order the files were
     * listed in, which is the order the songs were listed in.
     */
    private fun stemGroups(metadata: JsonObject): List<List<FileCandidate>> {
        val files = metadata["files"]?.jsonArray ?: return emptyList()
        val groups = LinkedHashMap<String, MutableList<FileCandidate>>()
        for (element in files) {
            val file = element.jsonObject
            val name = file["name"]?.jsonPrimitive?.content ?: continue
            val codec = codecOf(file, name) ?: continue
            val candidate = FileCandidate(
                name = name,
                codec = codec,
                lossless = isLossless(file, codec),
                title = file["title"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }
                    ?: name.substringBeforeLast('.').replace('_', ' '),
                length = file["length"]?.jsonPrimitive?.content,
                sizeBytes = file["size"]?.jsonPrimitive?.content?.toLongOrNull() ?: 0L,
            )
            groups.getOrPut(name.substringBeforeLast('.')) { mutableListOf() }.add(candidate)
        }
        return groups.values.map { it.toList() }
    }

    /** Whether any song in the item exists in both versions — an item's folder splits only then. */
    private fun hasBothVersions(metadata: JsonObject): Boolean =
        stemGroups(metadata).any { group ->
            group.any { it.lossless } && group.any { !it.lossless }
        }

    /**
     * The one file of [group] that speaks for its song in [version]:
     * the best file of the version's own class, or — for a song the
     * item carries in only one pressing — the best file of the other
     * class, so neither version's folder drops a song the item has.
     * Best within a class is by codec, then by size: FLAC over the
     * WAVE it was derived from (the same audio at half the weight),
     * the VBR MP3 over its Ogg sibling; between two files of one
     * codec, size stands in for bitrate.
     */
    private fun pickInVersion(group: List<FileCandidate>, version: Version): FileCandidate? {
        val own = group.filter { it.lossless == (version == Version.LOSSLESS) }
        val pool = own.ifEmpty { group }
        return pool.minWithOrNull(
            compareBy({ codecRank(it) }, { -it.sizeBytes }, { it.name }),
        )
    }

    /** A file's standing inside its own class; the lower rank is handed out. */
    private fun codecRank(candidate: FileCandidate): Int =
        if (candidate.lossless) {
            when (candidate.codec) {
                "flac" -> 0
                "wav" -> 1
                else -> 2 // ALAC in an m4a wrapper
            }
        } else {
            when (candidate.codec) {
                "mp3" -> 0
                "ogg" -> 1
                "opus" -> 2
                else -> 3 // AAC in an m4a wrapper
            }
        }

    /**
     * Whether a file is one of its song's lossless pressings. FLAC
     * and WAVE state it in their codec; an m4a states it only in its
     * format line, where the Archive names ALAC — the same wrapper
     * carries AAC too, so the extension alone cannot say.
     */
    private fun isLossless(file: JsonObject, codec: String): Boolean = when (codec) {
        "flac", "wav" -> true
        "m4a" -> {
            val format = file["format"]?.jsonPrimitive?.content.orEmpty().lowercase(Locale.ROOT)
            "alac" in format || "lossless" in format
        }
        else -> false
    }

    override suspend fun stream(trackId: String, request: StreamRequest): SourceStream? =
        withContext(Dispatchers.IO) {
            if (AppSettings.offlineForced.value) return@withContext null
            val identifier = trackId.substringBefore('/', "").takeIf { it.isNotBlank() }
                ?: return@withContext null
            val fileName = trackId.substringAfter('/', "").takeIf { it.isNotBlank() }
                ?: return@withContext null
            if (!IDENTIFIER_PATTERN.matches(identifier)) return@withContext null
            val codec = fileName.substringAfterLast('.', "").lowercase(Locale.ROOT)
                .takeIf { it in STREAMABLE } ?: return@withContext null
            // The item's own download URL — the Archive serves the file
            // directly, no resolution round trip needed.
            val url = DOWNLOAD_URL.newBuilder()
                .addPathSegment(identifier)
                .addPathSegment(fileName)
                .build()
            SourceStream(
                url = url.toString(),
                format = StreamFormat(codec = codec),
                belowRequest = request is StreamRequest.Lossless && codec != "flac",
            )
        }

    // ── HTTP plumbing ────────────────────────────────────────────────────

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
                                ?.takeUnless { json -> json.isErrorBody() }
                        }
                    } catch (error: Exception) {
                        if (continuation.isActive) continuation.resumeWithException(error)
                        return
                    }
                    if (continuation.isActive) continuation.resume(parsed)
                }
            })
        }

    /** This body's text, or null when it runs past [maxBytes] — an Archive answer is small or it is not one. */
    private fun ResponseBody.readBoundedUtf8(maxBytes: Int): String? {
        val buffered = source()
        buffered.request(maxBytes + 1L)
        if (buffered.buffer.size > maxBytes) return null
        return buffered.buffer.readUtf8()
    }

    /**
     * True when this body is one of the Archive's HTTP-200 error
     * answers: its search backend rejects some queries (one
     * containing "/", say) with `{"error": …}` in place of results.
     * Without the check that reads as a successful empty answer;
     * logged here, and the fetch fails, so a failure and a genuine
     * no-hit stay tellable apart.
     */
    private fun JsonObject.isErrorBody(): Boolean {
        val error = (this["error"] as? JsonPrimitive)?.content?.takeIf { it.isNotBlank() }
            ?: return false
        TrackLog.w(TAG, "archive.org answered an error body: $error")
        return true
    }

    private fun codecOf(file: JsonObject, name: String): String? {
        val format = file["format"]?.jsonPrimitive?.content.orEmpty().lowercase(Locale.ROOT)
        val extension = name.substringAfterLast('.', "").lowercase(Locale.ROOT)
        return when {
            "flac" in format || extension == "flac" -> "flac"
            "ogg vorbis" in format || extension == "ogg" || extension == "oga" -> "ogg"
            "mp3" in format || extension == "mp3" -> "mp3"
            extension == "opus" -> "opus"
            extension == "m4a" -> "m4a"
            extension == "wav" -> "wav"
            else -> null
        }
    }

    /** The metadata `length` field is seconds ("123.4") or already "m:ss". */
    private fun durationText(raw: String?): String? {
        if (raw.isNullOrBlank()) return null
        if (raw.contains(':')) return raw
        val seconds = raw.toDoubleOrNull()?.toInt() ?: return null
        if (seconds <= 0) return null
        return "%d:%02d".format(seconds / 60, seconds % 60)
    }

    private fun JsonObject.textOrArray(key: String): String? = when (val element = this[key]) {
        is kotlinx.serialization.json.JsonPrimitive -> element.content.takeIf { it != "null" }
        is kotlinx.serialization.json.JsonArray -> element.firstOrNull()
            ?.let { (it as? kotlinx.serialization.json.JsonPrimitive)?.content }
        else -> null
    }

    private data class ArchiveItem(val identifier: String, val title: String, val creator: String)

    /**
     * Which pressing of a song a file — or a whole album row —
     * belongs to. [suffix] is both the settings value that prefers
     * the version and the marker a versioned album id carries;
     * [folderLabel] is what its folder is titled with.
     */
    private enum class Version(val suffix: String, val folderLabel: String) {
        LOSSLESS("lossless", "ロスレス版"),
        LIGHTWEIGHT("lightweight", "軽量版"),
    }

    /** One playable file of an item, carrying what choosing between pressings needs to know. */
    private data class FileCandidate(
        val name: String,
        val codec: String,
        val lossless: Boolean,
        val title: String,
        val length: String?,
        val sizeBytes: Long,
    )

    private companion object {
        const val TAG = "InternetArchiveSource"
        /** The settings key naming which version is the plain one; schema in [SourceUserSettings]. */
        const val VERSION_PREFERENCE_KEY = "version_preference"
        /** The settings key naming the listener's Archive screen name; schema in [SourceUserSettings]. */
        const val SCREEN_NAME_KEY = "screen_name"
        /** [libraryGroups] id of the favourites group; not an Archive id. */
        const val FAVORITES_GROUP_ID = "favorites"
        /** Favourite items asked for when the favourites group is opened. */
        const val MAX_FAVORITE_ITEMS = 50
        /** Tracks the favourites group hands out at most, across all its items. */
        const val MAX_GROUP_TRACKS = 500
        const val MAX_QUERY_LENGTH = 160
        const val MAX_RESULTS = 60
        /**
         * The budget this source keeps for its own searches. The
         * Archive's per-item servers answer unevenly (measured: one
         * metadata leg taking over seven seconds inside an otherwise
         * three-second search), and every item is waited for, so a
         * four-second house budget would cut whole searches off into
         * silent empty results. Thirty is a ceiling, not an
         * expectation — a healthy search lands in a few seconds. The
         * fork asked its callers for this budget through a
         * `searchTimeoutMs` contract Auden does not have, so it is
         * applied here instead.
         */
        const val SEARCH_TIMEOUT_MS = 30_000L
        const val MAX_ITEMS = 5
        /** Items asked for under one subject tag. */
        const val TAG_ITEM_ROWS = 16
        const val MAX_TRACKS_PER_ITEM = 100

        /** Subject tags kept for an album page. */
        const val MAX_TAGS = 12
        const val MAX_JSON_BYTES = 4 * 1024 * 1024
        const val USER_AGENT = "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36"
        val SEARCH_URL = "https://archive.org/advancedsearch.php".toHttpUrlOrNull()!!
        val METADATA_URL = "https://archive.org/metadata/".toHttpUrlOrNull()!!
        val DOWNLOAD_URL = "https://archive.org/download/".toHttpUrlOrNull()!!
        val IDENTIFIER_PATTERN = Regex("[A-Za-z0-9][A-Za-z0-9._-]*")
        val STREAMABLE = setOf("mp3", "ogg", "oga", "flac", "opus", "m4a", "wav")

        /** Shared with every instance: connections are pooled per client, and a source is built per config. */
        val client: OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .build()
    }
}
