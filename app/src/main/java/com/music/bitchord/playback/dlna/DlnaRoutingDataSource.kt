package com.music.bitchord.playback.dlna

import android.net.Uri
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import androidx.media3.datasource.okhttp.OkHttpDataSource
import com.music.bitchord.data.net.PublicInternetDns
import okhttp3.Dispatcher
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit

/**
 * Routes the streams the DLNA renderer marked, following the shape of
 * [com.music.bitchord.playback.SmbDataSource.RoutingFactory]: the LAN
 * scheme goes to [DlnaHttpDataSource] (cleartext, LAN hosts only), the
 * public scheme is rewritten back to https and read by a restricted
 * OkHttp stack (public DNS, no redirects), and everything else flows
 * to the downstream source untouched. In the fork both routes lived
 * in its PolicyRoutingDataSource; this build's chain has no such
 * router, so the DLNA routes ride in their own wrapper.
 */
@UnstableApi
class DlnaRoutingDataSource private constructor() {
    class Factory(private val downstream: DataSource.Factory) : DataSource.Factory {
        override fun createDataSource(): DataSource = RoutingDataSource(downstream.createDataSource())
    }

    private class RoutingDataSource(private val inner: DataSource) : DataSource {
        private val lan = DlnaHttpDataSource()
        private val https by lazy { httpsFactory.createDataSource() }
        private var active: DataSource = inner

        override fun addTransferListener(transferListener: TransferListener) {
            inner.addTransferListener(transferListener)
            lan.addTransferListener(transferListener)
        }

        override fun open(dataSpec: DataSpec): Long {
            val scheme = dataSpec.uri.scheme
            active = when {
                scheme.equals(DLNA_HTTP_SCHEME, ignoreCase = true) -> lan
                scheme.equals(DLNA_HTTPS_SCHEME, ignoreCase = true) -> https
                else -> inner
            }
            val spec = if (active === https) {
                dataSpec.buildUpon().setUri(dataSpec.uri.buildUpon().scheme("https").build()).build()
            } else {
                dataSpec
            }
            return active.open(spec)
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int =
            active.read(buffer, offset, length)

        override fun getUri(): Uri? = active.uri

        override fun getResponseHeaders(): Map<String, List<String>> = active.responseHeaders

        override fun close() = active.close()
    }

    private companion object {
        val httpsFactory: DataSource.Factory = OkHttpDataSource.Factory(
            OkHttpClient.Builder()
                .connectTimeout(10, TimeUnit.SECONDS)
                .readTimeout(30, TimeUnit.SECONDS)
                .callTimeout(45, TimeUnit.SECONDS)
                .retryOnConnectionFailure(false)
                .followRedirects(false)
                .followSslRedirects(false)
                .dns(PublicInternetDns)
                .dispatcher(Dispatcher().apply { maxRequests = 8; maxRequestsPerHost = 4 })
                .build(),
        )
    }
}
