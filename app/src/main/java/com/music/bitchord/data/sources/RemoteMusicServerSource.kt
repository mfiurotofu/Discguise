package com.music.bitchord.data.sources

import android.content.Context
import com.music.bitchord.data.Http
import com.music.bitchord.data.settings.AppSettings
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

internal val remoteServerJson = Json { ignoreUnknownKeys = true }

/**
 * A source that can fetch its own artwork bytes.
 *
 * Server sources' images sit behind the same authentication as their
 * streams, so a cover cannot be a plain URL the image loader fetches
 * on its own — and putting the credential in the URL would write it
 * into every place a track's artwork address is stored or shared.
 * Instead a server song's artwork address is an indirection
 * ([SourceRegistry.remoteServerArtworkUri]) and the loader asks the
 * owning source for the bytes, through here. See
 * [RemoteServerArtworkFetcher].
 */
internal interface RemoteServerArtworkProvider {
    suspend fun artwork(imageId: String): ByteArray?
}

/**
 * Base for the two server APIs ported from the MusicBeatSP fork's
 * music-server layer: a listener's own Jellyfin or Navidrome server,
 * configured per source.
 *
 * What differs from the fork is where the configuration lives. The
 * fork kept the address in [SourceConfig.baseUrl] and the credentials
 * in a store of its own; here the address and user name are user
 * settings (see [SourceUserSettings]) and the password is a secret in
 * [SourceSecrets], bound to the address it was saved for — see
 * [RemoteServerCredentialsStore]. The address must be https, the
 * fork's discipline: credentials and session tokens never travel
 * cleartext, and an address that is not https leaves the source
 * unconfigured rather than downgraded.
 */
abstract class RemoteMusicServerSource(
    final override val config: SourceConfig,
    private val appContext: Context?,
) : MusicSource, SourceRegistry.ConfigBacked, RemoteServerArtworkProvider {

    final override val configId: String get() = config.id
    final override val kind: SourceKind get() = config.kind
    final override val displayName: String
        get() = config.label.ifBlank { baseUrl?.host ?: config.kind.label }

    protected val baseUrl: HttpUrl? = config.settings["server_url"]?.trim()?.trimEnd('/')?.toHttpUrlOrNull()
        ?.takeIf { it.isHttps }
        ?.takeIf { it.username.isEmpty() && it.password.isEmpty() && it.query == null && it.fragment == null }

    protected val offline: Boolean get() = AppSettings.offlineForced.value

    /** The stored credentials and their binding state, read fresh — the config is the identity. */
    protected fun credentialState(): BoundServerCredentials =
        RemoteServerCredentialsStore.read(appContext, config)

    protected fun credentials(): RemoteServerCredentials? = credentialState().credentials

    /** Whether everything this source needs has been filled in — an unconfigured source stays silent. */
    protected val isConfigured: Boolean get() = baseUrl != null && credentials() != null

    // These API responses may contain or be sent alongside credentials. Do
    // not follow redirects: a server must not be able to forward a token to a
    // different origin through an HTTP redirect.
    private val apiClient by lazy(LazyThreadSafetyMode.PUBLICATION) {
        Http.transportClient.newBuilder().followRedirects(false).followSslRedirects(false).build()
    }

    protected val formatsByTrack = ConcurrentHashMap<String, StreamFormat>()
    private val mediaSourcesByTrack = ConcurrentHashMap<String, JellyfinMediaSource>()

    protected fun endpoint(vararg segments: String, query: Map<String, String> = emptyMap()): HttpUrl? {
        val base = baseUrl ?: return null
        val prefix = base.encodedPath.trimEnd('/')
        return base.newBuilder()
            .encodedPath("${prefix}/")
            .apply {
                segments.flatMap { it.split('/').filter(String::isNotEmpty) }
                    .forEach(::addPathSegment)
            }
            .apply { query.forEach { (key, value) -> addQueryParameter(key, value) } }
            .build()
    }

    protected suspend fun requestBytes(
        url: HttpUrl,
        headers: Map<String, String> = emptyMap(),
        jsonBody: String? = null,
        maxBytes: Int = MAX_RESPONSE_BYTES,
        operation: String = "server request",
    ): ByteArray {
        val request = Request.Builder().url(url)
            .header("Accept", "application/json, image/*, */*")
            .apply { headers.forEach { (name, value) -> header(name, value) } }
            .apply {
                if (jsonBody != null) {
                    post(jsonBody.toRequestBody(JSON_MEDIA_TYPE))
                } else {
                    get()
                }
            }
            .build()

        val call = apiClient.newCall(request)
        return suspendCancellableCoroutine { continuation ->
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, error: IOException) {
                    continuation.resumeWith(Result.failure(error))
                }

                override fun onResponse(call: Call, response: Response) {
                    try {
                        val bytes = response.use {
                            if (!it.isSuccessful) throw RemoteServerHttpException(it.code, operation)
                            val body = it.body
                            val contentLength = body.contentLength()
                            if (contentLength > maxBytes) throw IOException("Server response exceeded the size limit")
                            body.byteStream().use { input ->
                                val initialCapacity = minOf(
                                    maxBytes,
                                    contentLength.takeIf { length -> length > 0 }?.toInt() ?: 8_192,
                                )
                                val output = ByteArrayOutputStream(initialCapacity)
                                val buffer = ByteArray(8_192)
                                var total = 0
                                while (true) {
                                    val count = input.read(buffer)
                                    if (count < 0) break
                                    total += count
                                    if (total > maxBytes) throw IOException("Server response exceeded the size limit")
                                    output.write(buffer, 0, count)
                                }
                                output.toByteArray()
                            }
                        }
                        continuation.resumeWith(Result.success(bytes))
                    } catch (error: Exception) {
                        continuation.resumeWith(Result.failure(error))
                    }
                }
            })
        }
    }

    protected suspend fun requestJson(
        url: HttpUrl,
        headers: Map<String, String> = emptyMap(),
        jsonBody: String? = null,
        operation: String = "server request",
    ): JsonObject = remoteServerJson.parseToJsonElement(
        requestBytes(url, headers, jsonBody, operation = operation).decodeToString(),
    ).jsonObject

    protected fun sourceArtworkUri(imageId: String): String = SourceRegistry.remoteServerArtworkUri(configId, imageId)

    protected fun healthFrom(error: Throwable): SourceHealth = when (error) {
        is RemoteServerHttpException -> if (error.statusCode == 401 || error.statusCode == 403) {
            SourceHealth.Rejected("HTTP ${error.statusCode}: authentication was rejected during ${error.operation}")
        } else {
            SourceHealth.Unreachable("HTTP ${error.statusCode} during ${error.operation}")
        }
        is SecurityException -> SourceHealth.Rejected("Server authentication was rejected")
        else -> SourceHealth.Unreachable(error.message?.let(::safeServerMessage) ?: "Server is unreachable")
    }

    /**
     * Why this source cannot be used yet, or null when it can. Asked by
     * [health] before any request is made: an unconfigured source says
     * what is missing rather than failing against an address it does
     * not have.
     */
    protected fun notConfiguredReason(): String? = when {
        offline -> null // health reports offline separately, as Unreachable
        baseUrl == null ->
            "No server is configured — set an https server address in this source's settings"
        credentialState().boundToOtherOrigin ->
            "The server address changed since the password was saved — clear the password " +
                "field, save, and enter it again to bind the new address"
        credentials() == null ->
            "Set the user name and password in this source's settings"
        else -> null
    }

    protected fun requestLimit(limit: Int) = limit.coerceIn(1, MAX_SEARCH_RESULTS)

    protected fun rememberFormat(trackId: String, format: StreamFormat) {
        formatsByTrack[trackId] = format
        while (formatsByTrack.size > MAX_CACHED_TRACK_FORMATS) {
            val oldest = formatsByTrack.keys.firstOrNull() ?: break
            formatsByTrack.remove(oldest)
        }
    }

    protected fun rememberMediaSource(trackId: String, source: JellyfinMediaSource) {
        mediaSourcesByTrack[trackId] = source
        while (mediaSourcesByTrack.size > MAX_CACHED_TRACK_FORMATS) {
            val oldest = mediaSourcesByTrack.keys.firstOrNull() ?: break
            mediaSourcesByTrack.remove(oldest)
        }
    }

    protected fun mediaSource(trackId: String): JellyfinMediaSource? = mediaSourcesByTrack[trackId]

    protected fun durationText(seconds: Int?): String? {
        val value = seconds?.takeIf { it >= 0 } ?: return null
        val hours = value / 3_600
        val minutes = (value % 3_600) / 60
        val remaining = value % 60
        return if (hours > 0) "%d:%02d:%02d".format(Locale.ROOT, hours, minutes, remaining)
        else "%d:%02d".format(Locale.ROOT, minutes, remaining)
    }

    companion object {
        private const val MAX_RESPONSE_BYTES = 4 * 1024 * 1024
        private const val MAX_IMAGE_BYTES = 16 * 1024 * 1024
        private const val MAX_SEARCH_RESULTS = 100
        private const val MAX_CACHED_TRACK_FORMATS = 2_048
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        protected const val IMAGE_MAX_BYTES = MAX_IMAGE_BYTES
    }
}

data class JellyfinMediaSource(
    val id: String?,
    val container: String?,
)

internal class RemoteServerHttpException(val statusCode: Int, val operation: String) :
    IOException("HTTP $statusCode during $operation")

internal class OpenSubsonicApiException(val protocolCode: Int?) :
    IOException("OpenSubsonic error ${protocolCode ?: "unknown"}")

private fun safeServerMessage(message: String): String =
    message.filterNot(Char::isISOControl).trim().take(160).ifBlank { "Server is unreachable" }

internal fun JsonObject.subsonicResponse(): JsonObject =
    objectOrNull("subsonic-response") ?: objectOrNull("subsonicResponse") ?: this

internal fun JsonObject.string(key: String): String? = this[key]?.jsonPrimitive?.contentOrNull

internal fun JsonObject.int(key: String): Int? = this[key]?.jsonPrimitive?.intOrNull

internal fun JsonObject.long(key: String): Long? = this[key]?.jsonPrimitive?.contentOrNull?.toLongOrNull()

internal fun JsonObject.array(key: String): JsonArray? = this[key]?.let { element ->
    runCatching { element.jsonArray }.getOrNull()
}

internal fun JsonObject.arrayOrSingle(key: String): List<JsonElement> = this[key]?.let { element ->
    runCatching { element.jsonArray.toList() }.getOrElse {
        if (element.objectOrNull() != null) listOf(element) else emptyList()
    }
}.orEmpty()

internal fun JsonObject.stringArray(key: String): List<String> = array(key).orEmpty().mapNotNull { element ->
    element.jsonPrimitive.contentOrNull
}

internal fun JsonObject.objectOrNull(key: String): JsonObject? = this[key]?.objectOrNull()

internal fun JsonElement.objectOrNull(): JsonObject? = runCatching { jsonObject }.getOrNull()

internal fun JsonObject.audioStream(): JsonObject? =
    array("MediaStreams")?.firstOrNull { item -> item.objectOrNull()?.string("Type") == "Audio" }?.objectOrNull()
