package com.music.bitchord.data.posting

import com.music.bitchord.data.Http
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.time.Instant

/**
 * The smallest Bluesky (AT Protocol) client that can post a Now Playing
 * card: open a session with an app password, upload the poster as a blob,
 * then create the post record with the blob embedded and the #NowPlaying
 * tag carried as a real richtext facet, so it links like a hashtag typed
 * in the app rather than sitting in the text as decoration.
 *
 * The session is kept in memory and reused. A server refusal of
 * ExpiredToken buys exactly one re-login and one retry of the refused
 * call — a refused call created nothing, so the retry cannot
 * double-post. A call whose answer never arrived is not retried at all,
 * for the same reason. Credential values are never logged; failures
 * surface as bare HTTP facts.
 */
object BlueskyClient {

    private const val ENTRYWAY = "https://bsky.social"
    private const val MAX_RESPONSE_BYTES = 256 * 1024

    private val json = Json { ignoreUnknownKeys = true }

    private class ExpiredSessionException : IOException("Bluesky session expired")

    private data class Session(
        val accessJwt: String,
        val did: String,
        /** The account's own PDS, from its DID document; the entryway when it states none. */
        val base: String,
    )

    @Volatile
    private var session: Session? = null

    /** Which credentials [session] belongs to, as a hash — the values themselves are not kept. */
    @Volatile
    private var sessionOwner: Int = 0

    suspend fun post(
        identifier: String,
        appPassword: String,
        text: String,
        jpeg: ByteArray?,
        jpegWidth: Int,
        jpegHeight: Int,
    ): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val owner = 31 * identifier.hashCode() + appPassword.hashCode()
            var active = session?.takeIf { sessionOwner == owner }
                ?: createSession(identifier, appPassword).also {
                    session = it
                    sessionOwner = owner
                }
            try {
                createPost(active, text, jpeg, jpegWidth, jpegHeight)
            } catch (error: ExpiredSessionException) {
                session = null
                active = createSession(identifier, appPassword).also {
                    session = it
                    sessionOwner = owner
                }
                createPost(active, text, jpeg, jpegWidth, jpegHeight)
            }
        }
    }

    private fun createSession(identifier: String, appPassword: String): Session {
        val body = buildJsonObject {
            put("identifier", identifier)
            put("password", appPassword)
        }
        val response = callJson(ENTRYWAY, "com.atproto.server.createSession", body.toString(), token = null)
        val accessJwt = response.text("accessJwt")
            ?: throw IOException("Bluesky sign-in answer carried no session")
        val did = response.text("did")
            ?: throw IOException("Bluesky sign-in answer carried no account id")
        val base = (response["didDoc"] as? JsonObject)?.let(::pdsEndpoint) ?: ENTRYWAY
        return Session(accessJwt, did, base)
    }

    /** The personal data server a DID document names for itself, if it names one. */
    private fun pdsEndpoint(didDoc: JsonObject): String? {
        val services = (didDoc["service"] as? kotlinx.serialization.json.JsonArray) ?: return null
        for (entry in services) {
            val service = entry as? JsonObject ?: continue
            if (service.text("type") == "AtprotoPersonalDataServer") {
                return service.text("serviceEndpoint")?.trimEnd('/')
            }
        }
        return null
    }

    private fun createPost(
        session: Session,
        text: String,
        jpeg: ByteArray?,
        jpegWidth: Int,
        jpegHeight: Int,
    ) {
        val record = buildJsonObject {
            put("\$type", "app.bsky.feed.post")
            put("text", text)
            put("createdAt", Instant.now().toString())
            tagFacet(text)?.let { put("facets", it) }
            if (jpeg != null) {
                val blob = uploadBlob(session, jpeg)
                put(
                    "embed",
                    buildJsonObject {
                        put("\$type", "app.bsky.embed.images")
                        put(
                            "images",
                            buildJsonArray {
                                add(
                                    buildJsonObject {
                                        put("alt", "")
                                        put("image", blob)
                                        if (jpegWidth > 0 && jpegHeight > 0) {
                                            put(
                                                "aspectRatio",
                                                buildJsonObject {
                                                    put("width", jpegWidth)
                                                    put("height", jpegHeight)
                                                },
                                            )
                                        }
                                    },
                                )
                            },
                        )
                    },
                )
            }
        }
        val body = buildJsonObject {
            put("repo", session.did)
            put("collection", "app.bsky.feed.post")
            put("record", record)
        }
        callJson(session.base, "com.atproto.repo.createRecord", body.toString(), session.accessJwt)
    }

    private fun uploadBlob(session: Session, jpeg: ByteArray): JsonObject {
        val request = Request.Builder()
            .url(session.base + "/xrpc/com.atproto.repo.uploadBlob")
            .header("Authorization", "Bearer ${session.accessJwt}")
            .post(jpeg.toRequestBody("image/jpeg".toMediaType()))
            .build()
        val response = executeJson(request, authed = true)
        return (response["blob"] as? JsonObject)
            ?: throw IOException("Bluesky upload answer carried no blob")
    }

    /** The #NowPlaying tag as a facet over its UTF-8 byte range, so it posts as a live tag. */
    private fun tagFacet(text: String): kotlinx.serialization.json.JsonArray? {
        val tag = "#NowPlaying"
        val start = text.indexOf(tag)
        if (start < 0) return null
        val byteStart = text.substring(0, start).toByteArray(Charsets.UTF_8).size
        val byteEnd = byteStart + tag.toByteArray(Charsets.UTF_8).size
        return buildJsonArray {
            add(
                buildJsonObject {
                    put(
                        "index",
                        buildJsonObject {
                            put("byteStart", byteStart)
                            put("byteEnd", byteEnd)
                        },
                    )
                    put(
                        "features",
                        buildJsonArray {
                            add(
                                buildJsonObject {
                                    put("\$type", "app.bsky.richtext.facet#tag")
                                    put("tag", "NowPlaying")
                                },
                            )
                        },
                    )
                },
            )
        }
    }

    private fun callJson(base: String, method: String, body: String, token: String?): JsonObject {
        val builder = Request.Builder()
            .url(base + "/xrpc/" + method)
            .post(body.toRequestBody("application/json".toMediaType()))
        if (token != null) builder.header("Authorization", "Bearer $token")
        return executeJson(builder.build(), authed = token != null)
    }

    private fun executeJson(request: Request, authed: Boolean): JsonObject {
        Http.client.newCall(request).execute().use { response ->
            val text = readBoundedUtf8(response.body, MAX_RESPONSE_BYTES).orEmpty()
            if (response.code == 401 && authed) throw ExpiredSessionException()
            if (!response.isSuccessful) throw IOException("Bluesky answered HTTP ${response.code}")
            if (text.isBlank()) return JsonObject(emptyMap())
            return json.parseToJsonElement(text) as? JsonObject ?: JsonObject(emptyMap())
        }
    }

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
