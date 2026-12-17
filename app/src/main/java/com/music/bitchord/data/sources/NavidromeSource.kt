package com.music.bitchord.data.sources

import android.content.Context
import com.music.bitchord.data.model.AlbumDetailsData
import com.music.bitchord.data.model.BrowseItem
import com.music.bitchord.data.model.BrowseType
import com.music.bitchord.data.model.Song
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonObject
import okhttp3.HttpUrl
import java.io.IOException
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.Base64
import java.util.Locale

/**
 * Navidrome and compatible servers use the OpenSubsonic token
 * authentication scheme.
 *
 * Ported from the MusicBeatSP fork for Discguise, on the same terms
 * as the Jellyfin port beside it: this build's search contract, album
 * rows and album details over search3 / getAlbum (the fork's
 * whole-library walk has no contract here), and the configuration in
 * this build's settings and secrets, read through
 * [RemoteMusicServerSource].
 */
class NavidromeMusicSource(
    config: SourceConfig,
    appContext: Context?,
) : RemoteMusicServerSource(config, appContext) {

    private enum class AuthMechanism { TOKEN, API_KEY, LEGACY_PASSWORD }

    private data class Auth(
        val username: String,
        val salt: String,
        val token: String,
        val credentials: RemoteServerCredentials,
        val mechanism: AuthMechanism = AuthMechanism.TOKEN,
        val verified: Boolean = false,
    )

    private val authMutex = Mutex()
    @Volatile private var cachedAuth: Auth? = null

    private suspend fun authenticate(): Auth = authMutex.withLock {
        val userCredentials = credentials() ?: throw SecurityException("Secure server credentials are unavailable")
        if (userCredentials.username.isBlank()) throw SecurityException("Username is required")
        cachedAuth?.takeIf { it.credentials == userCredentials }?.let { return@withLock it }
        val saltBytes = ByteArray(16).also(SecureRandom()::nextBytes)
        val salt = Base64.getEncoder().withoutPadding().encodeToString(saltBytes)
        val token = MessageDigest.getInstance("MD5")
            .digest((userCredentials.password + salt).toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(Locale.ROOT, it) }
        Auth(userCredentials.username, salt, token, userCredentials).also { cachedAuth = it }
    }

    private fun subsonicUrl(
        path: String,
        auth: Auth,
        parameters: Map<String, String> = emptyMap(),
        json: Boolean = true,
    ): HttpUrl? = endpoint(path, query = buildMap {
        put("v", SUBSONIC_VERSION)
        put("c", CLIENT_ID)
        if (json) put("f", "json")
        when (auth.mechanism) {
            AuthMechanism.TOKEN -> {
                put("u", auth.username)
                put("s", auth.salt)
                put("t", auth.token)
            }
            // OpenSubsonic requires apiKey authentication to omit u, p, t and s.
            AuthMechanism.API_KEY -> put("apiKey", auth.credentials.password)
            AuthMechanism.LEGACY_PASSWORD -> {
                put("u", auth.username)
                put("p", encodedPassword(auth.credentials.password))
            }
        }
        putAll(parameters)
    })

    /**
     * Every JSON endpoint uses the same conservative fallback sequence. Most
     * servers continue to use the salted token. Nextcloud Music rejects that
     * mechanism with code 41 and expects its generated API key instead. A
     * server that explicitly says API-key auth is unsupported can still use
     * the Subsonic-compatible encoded-password form.
     */
    private suspend fun requestSubsonic(
        path: String,
        parameters: Map<String, String> = emptyMap(),
        json: Boolean = true,
        operation: String,
    ): JsonObject {
        var auth = authenticate()
        repeat(MAX_AUTH_ATTEMPTS) {
            requireSecureFallback(auth)
            val url = subsonicUrl(path, auth, parameters, json)
                ?: throw IOException("Invalid server URL")
            val response = requestJson(url, operation = operation).subsonicResponse()
            try {
                ensureSubsonicOk(response)
                markVerified(auth)
                return response
            } catch (error: OpenSubsonicApiException) {
                val next = nextMechanism(auth.mechanism, error.protocolCode) ?: throw error
                auth = updateMechanism(auth, next)
            }
        }
        throw IOException("OpenSubsonic authentication fallback failed")
    }

    private fun requireSecureFallback(auth: Auth) {
        if (auth.mechanism != AuthMechanism.TOKEN && baseUrl?.scheme != "https") {
            throw SecurityException("OpenSubsonic API-key and password authentication require HTTPS")
        }
    }

    private suspend fun updateMechanism(previous: Auth, next: AuthMechanism): Auth = authMutex.withLock {
        val current = cachedAuth?.takeIf { it.credentials == previous.credentials } ?: previous
        if (current.mechanism != previous.mechanism) return@withLock current
        current.copy(mechanism = next, verified = false).also { cachedAuth = it }
    }

    private suspend fun markVerified(auth: Auth): Auth = authMutex.withLock {
        val current = cachedAuth?.takeIf { it.credentials == auth.credentials } ?: auth
        if (current.mechanism != auth.mechanism) return@withLock current
        current.copy(verified = true).also { cachedAuth = it }
    }

    /**
     * Queued Subsonic items can be restored after process death, when there is
     * no cached auth mode. Validate once before returning stream/art URLs so
     * code 41 can switch the cached mode before the player requests the bytes.
     */
    private suspend fun verifiedAuth(): Auth {
        val auth = authenticate()
        if (!auth.verified) {
            requestSubsonic("rest/ping.view", operation = "OpenSubsonic authentication check")
        }
        return authenticate()
    }

    private fun nextMechanism(current: AuthMechanism, code: Int?): AuthMechanism? = when {
        current == AuthMechanism.TOKEN && code == TOKEN_AUTH_UNSUPPORTED -> AuthMechanism.API_KEY
        current == AuthMechanism.API_KEY && code in API_KEY_AUTH_UNAVAILABLE_CODES -> AuthMechanism.LEGACY_PASSWORD
        else -> null
    }

    override suspend fun health(): SourceHealth {
        if (offline) return SourceHealth.Unreachable("Offline mode is enabled")
        notConfiguredReason()?.let { return SourceHealth.Rejected(it) }
        return try {
            val response = requestSubsonic("rest/ping.view", operation = "OpenSubsonic connection check")
            SourceHealth.Ok(response.string("version")?.let { "OpenSubsonic $it" } ?: "OpenSubsonic connected")
        } catch (error: CancellationException) {
            throw error
        } catch (error: OpenSubsonicApiException) {
            if (error.protocolCode in AUTH_REJECTION_CODES) {
                SourceHealth.Rejected("OpenSubsonic authentication was rejected")
            } else {
                SourceHealth.Unreachable("OpenSubsonic request failed")
            }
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
        val response = requestSubsonic("rest/search3.view", mapOf(
            "query" to term,
            "songCount" to requestLimit(limit).toString(),
            "albumCount" to "0",
            "artistCount" to "0",
        ), operation = "OpenSubsonic search")
        val songs = response.objectOrNull("searchResult3")?.arrayOrSingle("song") ?: return emptyList()
        return songs.mapNotNull { it.objectOrNull()?.let(::songFromSubsonic) }
    }

    override suspend fun searchAlbums(query: String, limit: Int): List<BrowseItem> {
        val term = query.trim()
        if (term.isEmpty() || offline || !isConfigured) return emptyList()
        val response = requestSubsonic("rest/search3.view", mapOf(
            "query" to term,
            "songCount" to "0",
            "albumCount" to requestLimit(limit).toString(),
            "artistCount" to "0",
        ), operation = "OpenSubsonic album search")
        val albums = response.objectOrNull("searchResult3")?.arrayOrSingle("album") ?: return emptyList()
        return albums.mapNotNull { element ->
            val album = element.objectOrNull() ?: return@mapNotNull null
            val id = album.string("id")?.takeIf(String::isNotBlank) ?: return@mapNotNull null
            val name = album.string("name")?.takeIf(String::isNotBlank)
                ?: album.string("title")?.takeIf(String::isNotBlank)
                ?: return@mapNotNull null
            BrowseItem(
                browseId = id,
                title = name,
                subtitle = album.string("artist").orEmpty(),
                thumbnailUrl = album.string("coverArt")?.takeIf(String::isNotBlank)
                    ?.let(::sourceArtworkUri),
                type = BrowseType.ALBUM,
            )
        }
    }

    override suspend fun albumTracks(albumId: String): List<Song> {
        if (offline || !isConfigured) return emptyList()
        return try {
            val album = albumObject(albumId) ?: return emptyList()
            val albumName = album.string("name")
            val albumArtist = album.string("artist")?.takeIf(String::isNotBlank)
            album.arrayOrSingle("song").mapNotNull { item ->
                item.objectOrNull()?.let { songFromSubsonic(it, albumName, albumArtist) }
            }
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            emptyList()
        }
    }

    override suspend fun albumDetails(albumId: String): AlbumDetailsData? {
        if (offline || !isConfigured) return null
        return try {
            val album = albumObject(albumId) ?: return null
            AlbumDetailsData(
                releaseDateEpochSeconds = album.int("year")?.let { year ->
                    runCatching {
                        LocalDate.of(year, 1, 1).atStartOfDay(ZoneOffset.UTC).toEpochSecond()
                    }.getOrNull()
                },
                tags = listOfNotNull(album.string("genre")?.takeIf(String::isNotBlank)),
            ).takeUnless { it.isEmpty }
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            null
        }
    }

    /** One album's own object from getAlbum — its fields and its song list in one answer. */
    private suspend fun albumObject(albumId: String): JsonObject? {
        val response = requestSubsonic(
            "rest/getAlbum.view",
            mapOf("id" to albumId),
            operation = "OpenSubsonic album",
        )
        return response.objectOrNull("album")
    }

    private fun songFromSubsonic(
        item: JsonObject,
        fallbackAlbumName: String? = null,
        fallbackAlbumArtist: String? = null,
    ): Song? {
        val id = item.string("id")?.takeIf(String::isNotBlank) ?: return null
        val title = item.string("title")?.takeIf(String::isNotBlank) ?: return null
        val seconds = item.int("duration")
        val format = StreamFormat(
            codec = item.string("suffix")?.lowercase(Locale.ROOT),
            kbps = item.int("bitRate"),
            sampleRateHz = item.int("samplingRate"),
            bitDepth = item.int("bitDepth"),
        )
        rememberFormat(id, format)
        val albumId = item.string("albumId")
        val coverId = item.string("coverArt")?.takeIf(String::isNotBlank) ?: albumId
        val disc = item.int("discNumber")?.takeIf { it > 0 } ?: 1
        val track = item.int("track") ?: item.int("trackNumber")
        return Song(
            videoId = SourceRegistry.trackKey(configId, id),
            title = title,
            artist = item.string("artist")?.takeIf(String::isNotBlank)
                ?: fallbackAlbumArtist
                ?: "Unknown Artist",
            thumbnailUrl = coverId?.let(::sourceArtworkUri),
            durationText = durationText(seconds),
            albumName = item.string("album")?.takeIf(String::isNotBlank) ?: fallbackAlbumName,
            albumId = albumId?.let { SourceRegistry.trackKey(configId, it) },
            artistId = item.string("artistId"),
            trackNumber = track?.takeIf { it > 0 },
            discNumber = disc.takeIf { it > 1 },
            sourceQuality = when (format.isLossless) {
                true -> "LOSSLESS"
                false -> "HIGH"
                null -> null
            },
        )
    }

    override suspend fun stream(trackId: String, request: StreamRequest): SourceStream? {
        if (offline || !isConfigured) return null
        val auth = verifiedAuth()
        val maxBitRate = (request as? StreamRequest.Capped)?.maxKbps
        val url = subsonicUrl(
            "rest/stream.view",
            auth,
            buildMap { if (maxBitRate != null) put("maxBitRate", maxBitRate.toString()); put("id", trackId) },
            json = false,
        ) ?: return null
        return SourceStream(
            url = url.toString(),
            format = formatsByTrack[trackId] ?: StreamFormat(),
            durationSec = null,
        )
    }

    override suspend fun artwork(imageId: String): ByteArray? = try {
        val auth = verifiedAuth()
        val url = subsonicUrl("rest/getCoverArt.view", auth, mapOf("id" to imageId, "size" to "1200"), json = false)
            ?: return null
        requireSecureFallback(auth)
        requestBytes(url, maxBytes = IMAGE_MAX_BYTES, operation = "OpenSubsonic artwork").takeIf { it.isNotEmpty() }
    } catch (error: CancellationException) {
        throw error
    } catch (_: Exception) {
        null
    }

    private fun ensureSubsonicOk(response: JsonObject) {
        if (response.string("status") == "ok") return
        val error = response.objectOrNull("error")
        throw OpenSubsonicApiException(error?.int("code"))
    }

    companion object {
        private const val SUBSONIC_VERSION = "1.16.1"
        private const val CLIENT_ID = "Discguise"
        private const val TOKEN_AUTH_UNSUPPORTED = 41
        private const val MAX_AUTH_ATTEMPTS = 3
        private val API_KEY_AUTH_UNAVAILABLE_CODES = setOf(10, 40, 42)
        private val AUTH_REJECTION_CODES = setOf(40, 41, 43)
    }
}

/** Subsonic's legacy `p=enc:` form is reversible, so only use it over HTTPS. */
private fun encodedPassword(password: String): String = buildString {
    append("enc:")
    password.toByteArray(Charsets.UTF_8).forEach { byte ->
        append((byte.toInt() and 0xff).toString(16).padStart(2, '0'))
    }
}
