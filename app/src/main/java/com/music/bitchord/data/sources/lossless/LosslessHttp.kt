package com.music.bitchord.data.sources.lossless

import okhttp3.OkHttpClient
import okhttp3.ResponseBody
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.util.concurrent.TimeUnit

/**
 * The lossless providers' own transport.
 *
 * The fork's Zarz code asked the shared `Http` object for its lyrics client —
 * a fresh client with no app credentials, cookies or server-auth
 * interceptors, because provider and broker URLs are untrusted input and a
 * signed Zarz request must never pick up a WebDAV credential or be
 * redirected with its headers attached. This build's shared `Http` has no
 * such client, so the two members the providers used live here instead,
 * with the same shape: [client] is a plain HTTPS client that carries
 * nothing of the app's, and [readBoundedUtf8] is the fork's bounded body
 * read, unchanged.
 */
internal object LosslessHttp {

    val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .cookieJar(okhttp3.CookieJar.NO_COOKIES)
        .authenticator(okhttp3.Authenticator.NONE)
        .build()

    /** Reads an untrusted response body under a hard byte ceiling. */
    fun readBoundedUtf8(body: ResponseBody?, maxBytes: Int): String? {
        body ?: return null
        if (maxBytes <= 0 || body.contentLength() > maxBytes) {
            throw IOException("Response body exceeds the size limit")
        }
        val output = ByteArrayOutputStream(minOf(maxBytes, 8 * 1024))
        body.byteStream().use { input ->
            val buffer = ByteArray(8 * 1024)
            var total = 0
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                total += count
                if (total > maxBytes) throw IOException("Response body exceeds the size limit")
                output.write(buffer, 0, count)
            }
        }
        return output.toString(StandardCharsets.UTF_8.name())
    }
}
