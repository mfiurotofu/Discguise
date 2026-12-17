package com.music.bitchord.data.posting

import android.util.Base64
import com.music.bitchord.data.Http
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.net.URLEncoder
import java.security.SecureRandom
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * The smallest X client that can post a Now Playing card, speaking
 * OAuth 1.0a — the one credential set the developer console hands out
 * that never expires and covers both calls this needs: the v2 media
 * upload and POST /2/tweets. Signed by hand (HMAC-SHA1) so no new
 * library rides along for two requests.
 *
 * The text is kept free of URLs on purpose: a post carrying a link is
 * billed at a different rate than a plain one, and a Now Playing card
 * has nothing to link to. Credential values are never logged; failures
 * surface as bare HTTP facts.
 */
object XClient {

    data class Credentials(
        val apiKey: String,
        val apiSecret: String,
        val accessToken: String,
        val accessTokenSecret: String,
    )

    private const val TWEETS_URL = "https://api.x.com/2/tweets"
    private const val UPLOAD_URL = "https://api.x.com/2/media/upload"
    private const val MAX_RESPONSE_BYTES = 256 * 1024

    private val json = Json { ignoreUnknownKeys = true }

    suspend fun post(credentials: Credentials, text: String, jpeg: ByteArray?): Result<Unit> =
        withContext(Dispatchers.IO) {
            runCatching {
                val mediaId = jpeg?.let { uploadImage(credentials, it) }
                val body = buildJsonObject {
                    put("text", text)
                    if (mediaId != null) {
                        put(
                            "media",
                            buildJsonObject {
                                put(
                                    "media_ids",
                                    buildJsonArray { add(JsonPrimitive(mediaId)) },
                                )
                            },
                        )
                    }
                }
                callJson(credentials, TWEETS_URL, body.toString())
                Unit
            }
        }

    /** The simple one-request upload: the image as base64 in a JSON body. */
    private fun uploadImage(credentials: Credentials, jpeg: ByteArray): String {
        val body = buildJsonObject {
            put("media_data", Base64.encodeToString(jpeg, Base64.NO_WRAP))
            put("media_type", "image/jpeg")
            put("media_category", "tweet_image")
        }
        val response = callJson(credentials, UPLOAD_URL, body.toString())
        // The v2 answer wraps its payload in `data`; read either shape.
        val data = (response["data"] as? JsonObject) ?: response
        return data.text("id") ?: data.text("media_key")
            ?: throw IOException("X upload answer carried no media id")
    }

    private fun callJson(credentials: Credentials, url: String, body: String): JsonObject {
        val request = Request.Builder()
            .url(url)
            .header("Authorization", authorizationHeader(credentials, "POST", url))
            .post(body.toRequestBody("application/json".toMediaType()))
            .build()
        Http.client.newCall(request).execute().use { response ->
            val text = readBoundedUtf8(response.body, MAX_RESPONSE_BYTES).orEmpty()
            if (!response.isSuccessful) throw IOException("X answered HTTP ${response.code}")
            if (text.isBlank()) return JsonObject(emptyMap())
            return json.parseToJsonElement(text) as? JsonObject ?: JsonObject(emptyMap())
        }
    }

    // ── OAuth 1.0a (RFC 5849), HMAC-SHA1 ─────────────────────────────
    //
    // Both calls carry JSON bodies, and a JSON body is not a form body:
    // none of it enters the signature. The signed parameters are the
    // oauth_* set alone.

    private fun authorizationHeader(credentials: Credentials, method: String, url: String): String {
        val oauth = sortedMapOf(
            "oauth_consumer_key" to credentials.apiKey,
            "oauth_nonce" to nonce(),
            "oauth_signature_method" to "HMAC-SHA1",
            "oauth_timestamp" to (System.currentTimeMillis() / 1000).toString(),
            "oauth_token" to credentials.accessToken,
            "oauth_version" to "1.0",
        )
        val parameterString = oauth.entries.joinToString("&") {
            "${percentEncode(it.key)}=${percentEncode(it.value)}"
        }
        val baseString = method.uppercase() + "&" + percentEncode(url) + "&" +
            percentEncode(parameterString)
        val signingKey = percentEncode(credentials.apiSecret) + "&" +
            percentEncode(credentials.accessTokenSecret)
        val mac = Mac.getInstance("HmacSHA1")
        mac.init(SecretKeySpec(signingKey.toByteArray(Charsets.UTF_8), "HmacSHA1"))
        val signature = Base64.encodeToString(
            mac.doFinal(baseString.toByteArray(Charsets.UTF_8)),
            Base64.NO_WRAP,
        )
        val all = oauth + ("oauth_signature" to signature)
        return "OAuth " + all.entries.joinToString(", ") {
            "${percentEncode(it.key)}=\"${percentEncode(it.value)}\""
        }
    }

    private fun nonce(): String {
        val bytes = ByteArray(24)
        SecureRandom().nextBytes(bytes)
        return Base64.encodeToString(bytes, Base64.NO_WRAP or Base64.URL_SAFE)
            .filter { it.isLetterOrDigit() }
    }

    /** RFC 3986 percent-encoding: [URLEncoder] with its three form-encoding habits undone. */
    private fun percentEncode(value: String): String =
        URLEncoder.encode(value, "UTF-8")
            .replace("+", "%20")
            .replace("*", "%2A")
            .replace("%7E", "~")

    /** Bounded UTF-8 body read: null when the body is empty or over the cap. */
    private fun readBoundedUtf8(body: okhttp3.ResponseBody?, maxBytes: Int): String? {
        if (body == null) return null
        val source = body.source()
        source.request(maxBytes + 1L)
        if (source.buffer.size > maxBytes) return null
        return source.buffer.readUtf8().takeIf { it.isNotEmpty() }
    }

    private fun JsonObject.text(key: String): String? =
        (this[key] as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull
            ?.takeIf { it.isNotBlank() }
}
