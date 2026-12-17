package com.music.bitchord.playback.smart

import android.content.Context
import android.net.Uri
import android.os.Process
import android.util.Log
import com.music.bitchord.data.settings.AppSettings
import com.music.bitchord.data.settings.TrackWaveform
import com.music.bitchord.data.settings.WaveformMath
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

/**
 * Keeps [AppSettings.activeTrackWaveform] pointing at the playing track's
 * waveform: memory and disk first (see [WaveformStore]), and at most one
 * background measurement per track per session behind that (see
 * [TrackAnalyzer.waveformPeaks]). Everything runs on one low-priority
 * thread; the player only ever reads the published flow, so a slow or
 * failed measurement costs the seek bar nothing — it stays plain.
 */
class WaveformExtractor(context: Context, private val analyzer: TrackAnalyzer) {

    private val store = WaveformStore(context)

    private val executor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "discguise-waveform").apply {
            isDaemon = true
            priority = Thread.NORM_PRIORITY - 1
        }
    }

    /** Tracks a measurement was already attempted for this session; a failure is not retried until the app restarts. */
    private val attempted: MutableSet<String> = Collections.newSetFromMap(ConcurrentHashMap())

    /** Tracks with a job queued or running, so a repeated call for the same track queues nothing twice. */
    private val queued: MutableSet<String> = Collections.newSetFromMap(ConcurrentHashMap())

    @Volatile
    private var activeTrackId: String? = null

    fun setActiveTrack(trackId: String?, uri: Uri?, durationMs: Long) {
        activeTrackId = trackId
        if (trackId.isNullOrBlank() || !AppSettings.waveformSeekBar.value) {
            AppSettings.activeTrackWaveform.value = null
            return
        }
        store.peek(trackId)?.let {
            AppSettings.activeTrackWaveform.value = it
            return
        }
        if (AppSettings.activeTrackWaveform.value?.trackId != trackId) {
            AppSettings.activeTrackWaveform.value = null
        }
        if (uri == null || !queued.add(trackId)) return
        executor.execute {
            Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)
            try {
                store.load(trackId, durationMs)?.let { wave ->
                    if (activeTrackId == trackId) AppSettings.activeTrackWaveform.value = wave
                    return@execute
                }
                if (!attempted.add(trackId)) return@execute
                if (activeTrackId != trackId) return@execute
                val measured = runCatching {
                    analyzer.waveformPeaks(trackId, uri, durationMs / 1000.0, WaveformMath.BAR_COUNT)
                }.onFailure { Log.w(TAG, "Waveform failed for $trackId", it) }.getOrNull() ?: return@execute
                val wave = TrackWaveform(trackId, measured.first)
                store.save(wave, (measured.second * 1000).toLong())
                if (activeTrackId == trackId) AppSettings.activeTrackWaveform.value = wave
            } finally {
                queued.remove(trackId)
            }
        }
    }

    fun release() {
        executor.shutdownNow()
    }

    private companion object {
        const val TAG = "DiscguiseWaveform"
    }
}
