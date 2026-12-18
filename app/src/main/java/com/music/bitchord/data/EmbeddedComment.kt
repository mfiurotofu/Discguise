package com.music.bitchord.data

import android.content.Context
import android.net.Uri
import com.music.bitchord.data.model.Song
import java.io.File
import java.io.InputStream
import java.io.RandomAccessFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * A local file's embedded comment tag, read for the track-details
 * display (MusicBeatSP shows the same tag in its local song details).
 *
 * The platform metadata retriever has no comment key, so the tag is
 * parsed directly, in the same style as [com.music.bitchord.data.lyrics.EmbeddedLyrics]
 * parses its lyric fields: FLAC's `COMMENT` Vorbis field and MP3's
 * ID3v2 `COMM` frame (with an ID3v1 tail comment as a last resort).
 * Upstream reads through TagLib, whose format net is wider; a
 * container not covered here simply shows no comment. Nothing is read
 * for a track with no file of its own.
 */
object EmbeddedComment {
    private const val HEAD_LIMIT = 512 * 1024

    suspend fun read(context: Context, song: Song): String? = withContext(Dispatchers.IO) {
        runCatching {
            val uriString = song.localUri?.takeIf { it.isNotBlank() }
                ?: song.localPath?.takeIf { it.isNotBlank() }?.let { "file://$it" }
                ?: return@runCatching null
            val uri = Uri.parse(uriString)
            val head = open(context, uri)?.use { it.readAtMost(HEAD_LIMIT) }
            val fromHead = head?.let { fromBytes(it) }
            if (fromHead != null) return@runCatching fromHead
            // ID3v1 lives in the last 128 bytes, which only a plain file path can reach cheaply.
            val path = song.localPath?.takeIf { it.isNotBlank() }
                ?: uriString.removePrefix("file://").takeIf { uriString.startsWith("file://") }
            path?.let { id3v1(File(it)) }
        }.getOrNull()?.trim()?.takeIf { it.isNotBlank() }
    }

    /** The comment in [head], whichever covered container it is. Split out so it can be tested on bytes alone. */
    internal fun fromBytes(head: ByteArray): String? = when {
        head.startsWith(FLAC_MAGIC) -> flacComment(head)
        head.startsWith(ID3_MAGIC) -> id3Comment(head)
        else -> null
    }

    private fun open(context: Context, uri: Uri): InputStream? =
        if (uri.scheme == "file") {
            uri.path?.let { runCatching { File(it).inputStream() }.getOrNull() }
        } else {
            runCatching { context.contentResolver.openInputStream(uri) }.getOrNull()
        }

    private fun InputStream.readAtMost(max: Int): ByteArray {
        val buffer = ByteArray(max)
        var read = 0
        while (read < max) {
            val n = read(buffer, read, max - read)
            if (n < 0) break
            read += n
        }
        return buffer.copyOf(read)
    }

    // ---- FLAC ---------------------------------------------------------------

    private fun flacComment(bytes: ByteArray): String? {
        var pos = FLAC_MAGIC.size
        while (pos + 4 <= bytes.size) {
            val flags = bytes[pos].toInt() and 0xFF
            val length = ((bytes[pos + 1].toInt() and 0xFF) shl 16) or
                ((bytes[pos + 2].toInt() and 0xFF) shl 8) or
                (bytes[pos + 3].toInt() and 0xFF)
            val start = pos + 4
            if (start + length > bytes.size) return null
            if (flags and 0x7F == 4) return vorbisComment(bytes, start, start + length)
            if (flags and 0x80 != 0) return null
            pos = start + length
        }
        return null
    }

    private fun vorbisComment(bytes: ByteArray, start: Int, end: Int): String? {
        var pos = start
        fun u32(): Int? {
            if (pos + 4 > end) return null
            val v = (bytes[pos].toInt() and 0xFF) or ((bytes[pos + 1].toInt() and 0xFF) shl 8) or
                ((bytes[pos + 2].toInt() and 0xFF) shl 16) or ((bytes[pos + 3].toInt() and 0xFF) shl 24)
            pos += 4
            return v
        }
        val vendor = u32() ?: return null
        pos += vendor
        val count = u32() ?: return null
        repeat(count.coerceAtMost(4_096)) {
            val length = u32() ?: return null
            if (length < 0 || pos + length > end) return null
            val entry = String(bytes, pos, length, Charsets.UTF_8)
            pos += length
            if (entry.substringBefore('=').uppercase() == "COMMENT") {
                return entry.substringAfter('=', "").takeIf { it.isNotBlank() }
            }
        }
        return null
    }

    // ---- MP3 (ID3v2 / ID3v1) --------------------------------------------------

    /** The first `COMM` frame's text (`COM` in ID3v2.2): encoding, language, a terminated descriptor, then the comment. */
    private fun id3Comment(head: ByteArray): String? {
        if (head.size < 10) return null
        val major = head[3].toInt()
        if (major !in 2..4) return null
        val flags = head[5].toInt()
        val tagEnd = minOf(head.size, 10 + syncsafe(head, 6))
        val bytes = if (flags and 0x80 != 0 && major < 4) deUnsync(head, 10, tagEnd) else head.copyOfRange(10, tagEnd)
        var at = 0
        if (flags and 0x40 != 0 && major >= 3 && bytes.size >= 4) {
            at += if (major == 4) syncsafe(bytes, 0) else readU32(bytes, 0).toInt() + 4
        }
        val idLength = if (major == 2) 3 else 4
        val headerLength = if (major == 2) 6 else 10
        val wanted = if (major == 2) "COM" else "COMM"
        while (at in 0..bytes.size - headerLength) {
            if (bytes[at] == 0.toByte()) break
            val id = String(bytes, at, idLength, Charsets.ISO_8859_1)
            val size = when (major) {
                2 -> ((bytes[at + 3].toInt() and 0xFF) shl 16) or ((bytes[at + 4].toInt() and 0xFF) shl 8) or
                    (bytes[at + 5].toInt() and 0xFF)
                4 -> syncsafe(bytes, at + 4)
                else -> readU32(bytes, at + 4).toInt()
            }
            val body = at + headerLength
            if (size <= 0 || body + size > bytes.size) break
            if (id == wanted) commText(bytes, body, body + size)?.let { return it }
            at = body + size
        }
        return null
    }

    private fun commText(bytes: ByteArray, from: Int, until: Int): String? {
        if (until - from < 5) return null
        val charset = when (bytes[from].toInt()) {
            0 -> Charsets.ISO_8859_1
            1 -> Charsets.UTF_16
            2 -> Charsets.UTF_16BE
            3 -> Charsets.UTF_8
            else -> return null
        }
        val wide = charset == Charsets.UTF_16 || charset == Charsets.UTF_16BE
        var at = from + 4
        while (at < until) {
            if (!wide && bytes[at] == 0.toByte()) { at += 1; break }
            if (wide && at + 1 < until && bytes[at] == 0.toByte() && bytes[at + 1] == 0.toByte()) { at += 2; break }
            at += if (wide) 2 else 1
        }
        if (at >= until) return null
        return String(bytes, at, until - at, charset).trimEnd('\u0000').takeIf { it.isNotBlank() }
    }

    /** The ID3v1 comment field: bytes 97..127 of the trailing `TAG` block. */
    private fun id3v1(file: File): String? = runCatching {
        if (!file.isFile || file.length() < 128) return null
        RandomAccessFile(file, "r").use { raf ->
            raf.seek(file.length() - 128)
            val tag = ByteArray(128)
            raf.readFully(tag)
            if (String(tag, 0, 3, Charsets.ISO_8859_1) != "TAG") return null
            String(tag, 97, 30, Charsets.ISO_8859_1).trim('\u0000', ' ').takeIf { it.isNotBlank() }
        }
    }.getOrNull()

    private fun syncsafe(b: ByteArray, off: Int): Int =
        ((b[off].toInt() and 0x7F) shl 21) or ((b[off + 1].toInt() and 0x7F) shl 14) or
            ((b[off + 2].toInt() and 0x7F) shl 7) or (b[off + 3].toInt() and 0x7F)

    private fun readU32(b: ByteArray, off: Int): Long =
        ((b[off].toLong() and 0xFF) shl 24) or ((b[off + 1].toLong() and 0xFF) shl 16) or
            ((b[off + 2].toLong() and 0xFF) shl 8) or (b[off + 3].toLong() and 0xFF)

    private fun deUnsync(b: ByteArray, from: Int, until: Int): ByteArray {
        val out = java.io.ByteArrayOutputStream(until - from)
        var i = from
        while (i < until) {
            out.write(b[i].toInt())
            i += if (b[i] == 0xFF.toByte() && i + 1 < until && b[i + 1] == 0.toByte()) 2 else 1
        }
        return out.toByteArray()
    }

    private fun ByteArray.startsWith(prefix: ByteArray): Boolean {
        if (size < prefix.size) return false
        return prefix.indices.all { this[it] == prefix[it] }
    }

    private val FLAC_MAGIC = "fLaC".toByteArray(Charsets.US_ASCII)
    private val ID3_MAGIC = "ID3".toByteArray(Charsets.US_ASCII)
}
