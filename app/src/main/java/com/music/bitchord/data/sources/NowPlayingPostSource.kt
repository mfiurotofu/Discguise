package com.music.bitchord.data.sources

import android.content.Context
import com.music.bitchord.data.model.Song
import com.music.bitchord.data.posting.NowPlayingPostService

/**
 * The Now Playing posting feature's seat in the source list.
 *
 * Like [MetadataSource], this class exists because the feature's
 * credentials — a Bluesky app password, a set of X developer keys —
 * are user-supplied, and the app has exactly one home for those: a
 * source row with a declared schema, edited through the generic
 * source editor. The row's own switch is the feature's master switch;
 * one of its declared fields is the Bluesky auto-post switch.
 *
 * As a source it is deliberately inert: it searches nothing and
 * streams nothing, and the per-source search only ever asks a kind
 * the listener picked — this row is never picked, because it has
 * nothing to hand back. The posting itself lives in
 * [NowPlayingPostService]; this class only carries the configuration.
 * Its health line names the services currently armed — from the
 * *presence* of keys, never their values.
 *
 * The schema ([SourceUserSettings]) declares the credential fields
 * as password fields: their values live in [SourceSecrets], never in
 * the config's settings map, and the health line reads them only
 * through [SourceUserSettings.effectiveSettings]. The feature's own
 * fields — the Bluesky identifier, the auto-post switch, timing and
 * interval — are ordinary settings and live in the map.
 */
class NowPlayingPostSource(
    override val config: SourceConfig,
    private val appContext: Context? = null,
) : MusicSource, SourceRegistry.ConfigBacked {

    override val configId: String get() = config.id
    override val kind: SourceKind get() = SourceKind.NOW_PLAYING_POST
    override val displayName: String
        get() = config.label.ifBlank { SourceKind.NOW_PLAYING_POST.label }

    /** The stored config as it is now, not the one this instance was built from. */
    private val live: SourceConfig get() = SourceRegistry.config(config.id) ?: config

    override suspend fun health(): SourceHealth =
        SourceHealth.Ok(
            NowPlayingPostService.configuredSummary(
                SourceUserSettings.effectiveSettings(appContext, live),
            ),
        )

    /** Nothing is searched from here: the row carries a feature's configuration. */
    override suspend fun search(
        query: String,
        limit: Int,
        waitForAll: Boolean,
        request: StreamRequest?,
        target: TrackMatcher.Target?,
    ): List<Song> = emptyList()

    override suspend fun stream(trackId: String, request: StreamRequest): SourceStream? = null
}
