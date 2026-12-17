package com.music.bitchord.playback.smart

import android.content.Context
import android.util.Log
import com.music.bitchord.data.settings.TrackWaveform
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import kotlin.math.abs

/**
 * The on-disk half of the waveform seek bar's cache: one small file per
 * track under filesDir/waveforms, one byte per bar plus the duration the
 * bars were measured against. A waveform measured off a different cut of
 * the song is worse than none, so a stored duration that disagrees with
 * the playing track's (beyond a second's tolerance) is not served.
 */
class WaveformStore(context: Context) {

    private val dir = File(context.applicationContext.filesDir, "waveforms").apply { mkdirs() }

    private val memory = object : LinkedHashMap<String, TrackWaveform>(32, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, TrackWaveform>?): Boolean =
            size > MEMORY_MAX
    }

    /** What is already in memory; never touches the disk. */
    @Synchronized
    fun peek(trackId: String): TrackWaveform? = memory[trackId]

    /** Memory, then disk. Reads a file, so call it off the main thread. */
    @Synchronized
    fun load(trackId: String, durationMs: Long): TrackWaveform? {
        memory[trackId]?.let { return it }
        val file = fileFor(trackId)
        val bytes = runCatching { if (file.isFile) file.readBytes() else null }.getOrNull() ?: return null
        val decoded = WaveformFileFormat.decode(bytes) ?: return null
        if (durationMs > 0 && abs(decoded.first - durationMs) > DURATION_TOLERANCE_MS) return null
        val wave = TrackWaveform(trackId, decoded.second)
        memory[trackId] = wave
        return wave
    }

    @Synchronized
    fun save(wave: TrackWaveform, durationMs: Long) {
        memory[wave.trackId] = wave
        runCatching {
            val target = fileFor(wave.trackId)
            val tmp = File(dir, target.name + ".tmp")
            tmp.writeBytes(WaveformFileFormat.encode(wave.bars, durationMs))
            if (!tmp.renameTo(target)) {
                tmp.copyTo(target, overwrite = true)
                tmp.delete()
            }
            prune()
        }.onFailure { Log.w(TAG, "Could not keep the waveform for ${wave.trackId}", it) }
    }

    private fun prune() {
        val files = dir.listFiles()?.filter { it.isFile && it.extension == "wv" } ?: return
        if (files.size <= FILE_MAX) return
        files.sortedBy { it.lastModified() }
            .take(files.size - FILE_MAX)
            .forEach { it.delete() }
    }

    private fun fileFor(trackId: String): File =
        File(dir, "${trackId.hashCode().toUInt()}_${trackId.length}.wv")

    private companion object {
        const val TAG = "DiscguiseWaveform"
        const val MEMORY_MAX = 24
        const val FILE_MAX = 384
        const val DURATION_TOLERANCE_MS = 1_000L
    }
}

/** The [WaveformStore] file shape, kept free of Android so it is testable. */
object WaveformFileFormat {

    private const val MAGIC = 0x44575631 // "DWV1"

    fun encode(bars: FloatArray, durationMs: Long): ByteArray {
        val out = ByteArrayOutputStream()
        DataOutputStream(out).use { data ->
            data.writeInt(MAGIC)
            data.writeInt(bars.size)
            data.writeLong(durationMs)
            for (bar in bars) {
                data.writeByte((bar.coerceIn(0f, 1f) * 255f).toInt())
            }
        }
        return out.toByteArray()
    }

    /** The stored duration in ms paired with its bars, or null for anything malformed. */
    fun decode(bytes: ByteArray): Pair<Long, FloatArray>? = runCatching {
        DataInputStream(ByteArrayInputStream(bytes)).use { data ->
            if (data.readInt() != MAGIC) return@runCatching null
            val count = data.readInt()
            if (count <= 0 || count > 4096) return@runCatching null
            val durationMs = data.readLong()
            val bars = FloatArray(count) { data.readUnsignedByte() / 255f }
            durationMs to bars
        }
    }.getOrNull()
}
