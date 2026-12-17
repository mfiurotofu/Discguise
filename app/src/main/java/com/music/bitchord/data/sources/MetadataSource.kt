package com.music.bitchord.data.sources

import android.content.Context
import com.music.bitchord.data.model.Song

/**
 * The metadata layer's row in Sources: a switch and its keys, nothing
 * else. The layer serves no catalogue of its own — it completes the
 * facts the other sources leave blank (durations, album names, years,
 * labels, artist biographies) by asking public catalogues, under the
 * discipline that a stated value is never overwritten and a candidate
 * is accepted only on an exact title-and-artist match. The work itself
 * lives in [MetadataEnricher], which the registry and the view model
 * call; this class exists so the layer has the row every source gets —
 * its on/off switch, its editor, its health line — and so its keys
 * have a declared home.
 *
 * The keys are secret-typed in [SourceUserSettings]: their values live
 * in [SourceSecrets], never in the config's settings map, and this
 * class reads them only through
 * [SourceUserSettings.effectiveSettings], for the health line's stage
 * summary — which names the armed stages from a key's presence, never
 * its value.
 */
class MetadataSource(
    override val config: SourceConfig,
    private val appContext: Context? = null,
) : MusicSource, SourceRegistry.ConfigBacked {

    override val configId: String get() = config.id
    override val kind: SourceKind get() = SourceKind.METADATA
    override val displayName: String
        get() = config.label.ifBlank { SourceKind.METADATA.label }

    /** The stored config as it is now, not the one this instance was built from. */
    private val live: SourceConfig get() = SourceRegistry.config(config.id) ?: config

    override suspend fun health(): SourceHealth {
        val current = live
        return if (current.enabled) {
            SourceHealth.Ok(
                MetadataEnricher.stageSummary(
                    SourceUserSettings.effectiveSettings(appContext, current),
                ),
            )
        } else {
            SourceHealth.Rejected("Metadata enrichment is off")
        }
    }

    /** Nothing is searched from here: the layer completes other sources' rows. */
    override suspend fun search(
        query: String,
        limit: Int,
        waitForAll: Boolean,
        request: StreamRequest?,
        target: TrackMatcher.Target?,
    ): List<Song> = emptyList()

    override suspend fun stream(trackId: String, request: StreamRequest): SourceStream? = null
}
