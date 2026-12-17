package com.music.bitchord.data.sources

import android.net.Uri
import coil3.ImageLoader
import coil3.decode.DataSource
import coil3.decode.ImageSource
import coil3.fetch.FetchResult
import coil3.fetch.Fetcher
import coil3.fetch.SourceFetchResult
import coil3.request.Options
import okio.FileSystem
import okio.buffer
import okio.source

/**
 * Fetches private server artwork without putting auth tokens in image
 * URLs or media metadata.
 *
 * A server source's cover address is an indirection —
 * `bitchord://server-art?…`, minted by
 * [SourceRegistry.remoteServerArtworkUri] — that names the owning
 * source and the image, and nothing else. The bytes are fetched
 * through the source itself ([RemoteServerArtworkProvider]), with its
 * own authentication, and handed to Coil as bytes it decodes and
 * caches exactly like any network image.
 *
 * Registered in [BitChordApplication][com.music.bitchord.BitChordApplication]
 * alongside the other fetchers, in the shape of
 * [SmbCoverFetcher][com.music.bitchord.data.smb.SmbCoverFetcher]:
 * anything that isn't a server-art address falls straight through to
 * Coil's own fetchers.
 */
class RemoteServerArtworkFetcher private constructor(private val url: String) : Fetcher {

    override suspend fun fetch(): FetchResult? {
        val bytes = SourceRegistry.loadRemoteServerArtwork(Uri.parse(url)) ?: return null
        if (bytes.isEmpty() || bytes.size > MAX_IMAGE_BYTES) return null
        return SourceFetchResult(
            source = ImageSource(bytes.inputStream().source().buffer(), FileSystem.SYSTEM),
            mimeType = null,
            dataSource = DataSource.NETWORK,
        )
    }

    class Factory : Fetcher.Factory<String> {
        override fun create(data: String, options: Options, imageLoader: ImageLoader): Fetcher? =
            if (isServerArtworkUrl(data)) RemoteServerArtworkFetcher(data) else null
    }

    companion object {
        private const val MAX_IMAGE_BYTES = 16 * 1024 * 1024

        fun isServerArtworkUrl(value: String): Boolean =
            value.startsWith("bitchord://server-art")
    }
}
