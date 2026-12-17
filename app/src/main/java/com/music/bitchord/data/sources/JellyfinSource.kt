package com.music.bitchord.data.sources

import android.content.Context
import com.music.bitchord.data.model.AlbumDetailsData
import com.music.bitchord.data.model.BrowseItem
import com.music.bitchord.data.model.BrowseType
import com.music.bitchord.data.model.Song
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.JsonArray
import java.io.IOException
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.Locale

/**
 * Jellyfin client using its supported MediaBrowser auth header and
 * direct-play stream route.
 *
 * Ported from the MusicBeatSP fork for Discguise: the search contract
 * gained this build's request/target parameters, the fork's
 * whole-library listing has no counterpart here (the library screen
 * here is built from other material) and album rows take its place —
 * [searchAlbums], [albumTracks] and [albumDetails] over the same
 * Items endpoints — and the configuration moved from the fork's
 * address field and credentials store into this build's settings and
 * secrets, where [RemoteMusicServerSource] reads them.
 */
class JellyfinMusicSource(
    config: SourceConfig,
    appContext: Context?,
) : RemoteMusicServerSource(config, appContext) {

    private data class Auth(val userId: String, val accessToken: String, val credentials: RemoteServerCredentials)
    private val authMutex = Mutex()
    @Volatile private var cachedAuth: Auth? = null

    private suspend fun authenticate(): Auth = authMutex.withLock {
        val userCredentials = credentials() ?: throw SecurityException("Secure server credentials are unavailable")
        if (userCredentials.username.isBlank() || userCredentials.password.isBlank()) {
            throw SecurityException("Username and password are required")
        }
        cachedAuth?.takeIf { it.credentials == userCredentials }?.let { return@withLock it }
        val url = endpoint("Users", "AuthenticateByName") ?: throw IOException("Invalid server URL")
        val body = """{"Username":${remoteServerJson.encodeToString(String.serializer(), userCredentials.username)},"Pw":${remoteServerJson.encodeToString(String.serializer(), userCredentials.password)}}"""
        val response = requestJson(
            url,
            headers = mapOf("X-Emby-Authorization" to mediaBrowserHeader()),
            jsonBody = body,
            operation = "Jellyfin sign-in",
        )
        val token = response.string("AccessToken")?.takeIf(String::isNotBlank)
            ?: throw SecurityException("Jellyfin did not return an access token")
        val userId = response["User"]?.objectOrNull()?.string("Id")?.takeIf(String::isNotBlank)
            ?: throw SecurityException("Jellyfin did not return a user id")
        Auth(userId, token, userCredentials).also { cachedAuth = it }
    }

    private fun mediaBrowserHeader(): String =
        "MediaBrowser Client=\"Discguise\", Device=\"Android\", " +
            "DeviceId=\"${config.id}\", Version=\"1\""

    private fun authHeaders(auth: Auth) = mapOf(
        "X-Emby-Authorization" to mediaBrowserHeader(),
        "X-Emby-Token" to auth.accessToken,
    )

    override suspend fun health(): SourceHealth {
        if (offline) return SourceHealth.Unreachable("Offline mode is enabled")
        notConfiguredReason()?.let { return SourceHealth.Rejected(it) }
        return try {
            val auth = authenticate()
            val url = endpoint("System", "Info") ?: throw IOException("Invalid server URL")
            requestJson(url, authHeaders(auth), operation = "Jellyfin connection check")
            SourceHealth.Ok("Jellyfin connected")
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            healthFrom(error)
        }
    }

    override suspend fun search(
        query: String,
        limit: Int,
        waitForAll: Boolean,
        request: StreamRequest?,
        target: TrackMatcher.Target?,
    ): List<Song> {
        val term = query.trim()
        if (term.isEmpty() || offline || !isConfigured) return emptyList()
        val auth = authenticate()
        val url = endpoint("Users", auth.userId, "Items", query = mapOf(
            "UserId" to auth.userId,
            "IncludeItemTypes" to "Audio",
            "Recursive" to "true",
            "SearchTerm" to term,
            "StartIndex" to "0",
            "Limit" to requestLimit(limit).toString(),
            "Fields" to "MediaStreams,MediaSources,ProviderIds",
        )) ?: throw IOException("Invalid server URL")
        val root = requestJson(url, authHeaders(auth), operation = "Jellyfin search")
        val items = root.array("Items") ?: return emptyList()
        return mapItems(items)
    }

    override suspend fun searchAlbums(query: String, limit: Int): List<BrowseItem> {
        val term = query.trim()
        if (term.isEmpty() || offline || !isConfigured) return emptyList()
        val auth = authenticate()
        val url = endpoint("Users", auth.userId, "Items", query = mapOf(
            "UserId" to auth.userId,
            "IncludeItemTypes" to "MusicAlbum",
            "Recursive" to "true",
            "SearchTerm" to term,
            "StartIndex" to "0",
            "Limit" to requestLimit(limit).toString(),
        )) ?: throw IOException("Invalid server URL")
        val root = requestJson(url, authHeaders(auth), operation = "Jellyfin album search")
        val items = root.array("Items") ?: return emptyList()
        return items.mapNotNull { element ->
            val item = element.objectOrNull() ?: return@mapNotNull null
            val id = item.string("Id")?.takeIf(String::isNotBlank) ?: return@mapNotNull null
            val name = item.string("Name")?.takeIf(String::isNotBlank) ?: return@mapNotNull null
            val artist = item.string("AlbumArtist")
                ?: item.stringArray("Artists").firstOrNull()
            BrowseItem(
                browseId = id,
                title = name,
                subtitle = artist.orEmpty(),
                thumbnailUrl = id.takeIf { item.objectOrNull("ImageTags")?.string("Primary") != null }
                    ?.let(::sourceArtworkUri),
                type = BrowseType.ALBUM,
            )
        }
    }

    override suspend fun albumTracks(albumId: String): List<Song> {
        if (offline || !isConfigured) return emptyList()
        return try {
            val auth = authenticate()
            val url = endpoint("Users", auth.userId, "Items", query = mapOf(
                "UserId" to auth.userId,
                "ParentId" to albumId,
                "IncludeItemTypes" to "Audio",
                "Recursive" to "false",
                "SortBy" to "ParentIndexNumber,IndexNumber,SortName",
                "Fields" to "MediaStreams,MediaSources,ProviderIds",
            )) ?: throw IOException("Invalid server URL")
            val root = requestJson(url, authHeaders(auth), operation = "Jellyfin album tracks")
            val items = root.array("Items") ?: return emptyList()
            mapItems(items)
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            // An album the server will not hand out right now answers
            // empty rather than failing the page that opened it.
            emptyList()
        }
    }

    override suspend fun albumDetails(albumId: String): AlbumDetailsData? {
        if (offline || !isConfigured) return null
        return try {
            val auth = authenticate()
            val url = endpoint("Users", auth.userId, "Items", albumId)
                ?: return null
            val item = requestJson(url, authHeaders(auth), operation = "Jellyfin album details")
            val epoch = item.string("PremiereDate")?.let(::isoEpochSeconds)
                ?: item.int("ProductionYear")?.let { year ->
                    runCatching {
                        LocalDate.of(year, 1, 1).atStartOfDay(ZoneOffset.UTC).toEpochSecond()
                    }.getOrNull()
                }
            AlbumDetailsData(
                releaseDateEpochSeconds = epoch,
                about = item.string("Overview")?.takeIf(String::isNotBlank),
                tags = (item.stringArray("Genres") + item.stringArray("Tags")).distinct(),
            ).takeUnless { it.isEmpty }
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            null
        }
    }

    private fun isoEpochSeconds(value: String): Long? = runCatching {
        Instant.parse(value).epochSecond
    }.recoverCatching {
        java.time.OffsetDateTime.parse(value).toEpochSecond()
    }.getOrNull()

    private fun mapItems(items: JsonArray): List<Song> = items.mapNotNull { element ->
            val item = element.objectOrNull() ?: return@mapNotNull null
            val id = item.string("Id")?.takeIf(String::isNotBlank) ?: return@mapNotNull null
            val title = item.string("Name")?.takeIf(String::isNotBlank) ?: return@mapNotNull null
            val audioStream = item.audioStream()
            val codec = audioStream?.string("Codec") ?: item.string("Container")
            val format = StreamFormat(
                codec = codec?.lowercase(Locale.ROOT),
                kbps = audioStream?.int("BitRate")?.div(1_000),
                sampleRateHz = audioStream?.int("SampleRate"),
                bitDepth = audioStream?.int("BitDepth"),
            )
            rememberFormat(id, format)
            val mediaSource = item.array("MediaSources")
                ?.firstOrNull()
                ?.objectOrNull()
            rememberMediaSource(
                id,
                JellyfinMediaSource(
                    id = mediaSource?.string("Id")?.takeIf(String::isNotBlank),
                    container = (mediaSource?.string("Container") ?: item.string("Container"))
                        ?.takeIf { it.matches(Regex("[A-Za-z0-9]+")) },
                ),
            )
            val artists = item.stringArray("Artists")
            val artist = artists.firstOrNull()
                ?: item.string("AlbumArtist")
                ?: item.array("ArtistItems")?.firstOrNull()?.objectOrNull()?.string("Name")
                ?: "Unknown Artist"
            val album = item.string("Album")
            val seconds = item.long("RunTimeTicks")?.let { (it / TICKS_PER_SECOND).toInt().coerceAtLeast(0) }
            val imageId = item.string("AlbumId")?.takeIf(String::isNotBlank)
                ?: id.takeIf { item.objectOrNull("ImageTags")?.string("Primary") != null }
            Song(
                videoId = SourceRegistry.trackKey(configId, id),
                title = title,
                artist = artist,
                thumbnailUrl = imageId?.let(::sourceArtworkUri),
                durationText = durationText(seconds),
                albumName = album,
                albumId = item.string("AlbumId")?.takeIf(String::isNotBlank)
                    ?.let { SourceRegistry.trackKey(configId, it) },
                artistId = item.array("ArtistItems")?.firstOrNull()?.objectOrNull()?.string("Id"),
                trackNumber = item.int("IndexNumber"),
                sourceQuality = qualityLabel(format),
            )
        }

    override suspend fun stream(trackId: String, request: StreamRequest): SourceStream? {
        if (offline || !isConfigured) return null
        val auth = authenticate()
        val mediaSource = mediaSource(trackId)
        val query = buildMap {
            put("UserId", auth.userId)
            // Jellyfin's audio stream endpoint expects the selected media source
            // when it is known. The item id is also the media-source id for
            // ordinary single-source library items.
            put("MediaSourceId", mediaSource?.id ?: trackId)
            put("static", "true")
            mediaSource?.container?.let { put("Container", it) }
        }
        val url = endpoint("Audio", trackId, "stream", query = query)
            ?: return null
        val format = formatsByTrack[trackId] ?: StreamFormat()
        return SourceStream(
            url = url.toString(),
            format = format,
            headers = authHeaders(auth),
            durationSec = null,
        )
    }

    override suspend fun artwork(imageId: String): ByteArray? = try {
        val auth = authenticate()
        val url = endpoint("Items", imageId, "Images", "Primary") ?: return null
        requestBytes(
            url,
            authHeaders(auth),
            maxBytes = IMAGE_MAX_BYTES,
            operation = "Jellyfin artwork",
        ).takeIf { it.isNotEmpty() }
    } catch (error: CancellationException) {
        throw error
    } catch (_: Exception) {
        null
    }

    private fun qualityLabel(format: StreamFormat): String? = when (format.isLossless) {
        true -> "LOSSLESS"
        false -> "HIGH"
        null -> null
    }

    companion object {
        private const val TICKS_PER_SECOND = 10_000_000L
    }
}
