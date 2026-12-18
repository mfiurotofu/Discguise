package com.music.bitchord

import com.music.bitchord.data.LocalTagWriter
import com.music.bitchord.data.model.Song
import com.music.bitchord.data.settings.LocalTagOverride
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * ReChord's LocalTagWriterTest, re-based: Discguise has no FastAudioTagReader,
 * so the written bytes are verified with the small FLAC/ID3 readers below —
 * they read exactly what the writer wrote, nothing more.
 */
class LocalTagWriterTest {

    // ── Minimal FLAC block reader ────────────────────────────────────────

    private class FlacRead(
        val blockTypes: List<Int>,
        val streamInfo: ByteArray,
        val comments: Map<String, String>,
        val picture: ByteArray?,
        val audioTail: ByteArray,
    )

    private fun readFlac(bytes: ByteArray): FlacRead {
        assertEquals("fLaC", String(bytes, 0, 4, Charsets.ISO_8859_1))
        var pos = 4
        val types = mutableListOf<Int>()
        var streamInfo = ByteArray(0)
        var comments = emptyMap<String, String>()
        var picture: ByteArray? = null
        while (true) {
            val header = bytes[pos].toInt()
            val last = header and 0x80 != 0
            val type = header and 0x7F
            val len = ((bytes[pos + 1].toInt() and 0xFF) shl 16) or
                ((bytes[pos + 2].toInt() and 0xFF) shl 8) or (bytes[pos + 3].toInt() and 0xFF)
            val body = bytes.copyOfRange(pos + 4, pos + 4 + len)
            types += type
            when (type) {
                0 -> streamInfo = body
                4 -> comments = parseVorbis(body)
                6 -> picture = body
            }
            pos += 4 + len
            if (last) break
        }
        return FlacRead(types, streamInfo, comments, picture, bytes.copyOfRange(pos, bytes.size))
    }

    private fun le32(b: ByteArray, off: Int): Int =
        (b[off].toInt() and 0xFF) or ((b[off + 1].toInt() and 0xFF) shl 8) or
            ((b[off + 2].toInt() and 0xFF) shl 16) or ((b[off + 3].toInt() and 0xFF) shl 24)

    private fun parseVorbis(body: ByteArray): Map<String, String> {
        var pos = 0
        val vendorLen = le32(body, pos); pos += 4 + vendorLen
        val count = le32(body, pos); pos += 4
        val out = LinkedHashMap<String, String>()
        repeat(count) {
            val len = le32(body, pos); pos += 4
            val entry = String(body, pos, len, Charsets.UTF_8); pos += len
            out[entry.substringBefore('=').uppercase()] = entry.substringAfter('=', "")
        }
        return out
    }

    // ── Minimal ID3v2 reader ─────────────────────────────────────────────

    private fun readId3TextFrames(bytes: ByteArray): Map<String, String> {
        assertEquals("ID3", String(bytes, 0, 3, Charsets.ISO_8859_1))
        val size = ((bytes[6].toInt() and 0x7F) shl 21) or ((bytes[7].toInt() and 0x7F) shl 14) or
            ((bytes[8].toInt() and 0x7F) shl 7) or (bytes[9].toInt() and 0x7F)
        val end = 10 + size
        val out = LinkedHashMap<String, String>()
        var pos = 10
        while (pos + 10 <= end) {
            val id = String(bytes, pos, 4, Charsets.ISO_8859_1)
            if (id.any { it.code < 32 || it.code > 126 }) break
            val frameSize = ((bytes[pos + 4].toInt() and 0xFF) shl 24) or
                ((bytes[pos + 5].toInt() and 0xFF) shl 16) or
                ((bytes[pos + 6].toInt() and 0xFF) shl 8) or (bytes[pos + 7].toInt() and 0xFF)
            if (frameSize <= 0) break
            val payload = bytes.copyOfRange(pos + 10, pos + 10 + frameSize)
            if (id.startsWith("T") && payload.isNotEmpty()) {
                out[id] = decodeId3Text(payload)
            }
            pos += 10 + frameSize
        }
        return out
    }

    private fun decodeId3Text(payload: ByteArray): String = when (payload[0].toInt()) {
        0 -> String(payload, 1, payload.size - 1, Charsets.ISO_8859_1)
        1 -> String(payload, 1, payload.size - 1, Charsets.UTF_16)
        2 -> String(payload, 1, payload.size - 1, Charsets.UTF_16BE)
        else -> String(payload, 1, payload.size - 1, Charsets.UTF_8)
    }.trimEnd('\u0000')

    // ── Tests ────────────────────────────────────────────────────────────

    @Test
    fun flacWriteReadRoundTripPreservesStreamInfoArtworkAndAudioFrames() {
        val original = ByteArrayOutputStream()
        original.write("fLaC".toByteArray(Charsets.ISO_8859_1))

        // Block 0: STREAMINFO (34 bytes: 96kHz, 2ch, 24-bit, 96000 samples = 1s)
        val streamInfo = ByteArray(34)
        val sr = 96_000
        streamInfo[10] = ((sr ushr 12) and 0xFF).toByte()
        streamInfo[11] = ((sr ushr 4) and 0xFF).toByte()
        streamInfo[12] = (((sr and 0xF) shl 4) or (1 shl 1) or 1).toByte()
        streamInfo[13] = ((7 shl 4) or 0).toByte()
        streamInfo[15] = ((96_000 ushr 16) and 0xFF).toByte()
        streamInfo[16] = ((96_000 ushr 8) and 0xFF).toByte()
        streamInfo[17] = (96_000 and 0xFF).toByte()
        original.write(byteArrayOf(0x00, 0x00, 0x00, 34))
        original.write(streamInfo)

        // Block 6: PICTURE (last=1)
        val fakeArt = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xD9.toByte())
        val pic = ByteArrayOutputStream()
        fun be32(v: Int) {
            pic.write((v ushr 24) and 0xFF); pic.write((v ushr 16) and 0xFF)
            pic.write((v ushr 8) and 0xFF); pic.write(v and 0xFF)
        }
        be32(3); be32(10); pic.write("image/jpeg".toByteArray(Charsets.ISO_8859_1))
        be32(0); be32(100); be32(100); be32(24); be32(0); be32(fakeArt.size); pic.write(fakeArt)
        val picBytes = pic.toByteArray()
        original.write(
            byteArrayOf(
                0x86.toByte(),
                ((picBytes.size ushr 16) and 0xFF).toByte(),
                ((picBytes.size ushr 8) and 0xFF).toByte(),
                (picBytes.size and 0xFF).toByte(),
            ),
        )
        original.write(picBytes)
        val audioTail = byteArrayOf(0x11, 0x22, 0x33, 0x44)
        original.write(audioTail)

        val edited = ByteArrayOutputStream()
        val ok = LocalTagWriter.rewriteFlacStream(
            ByteArrayInputStream(original.toByteArray()),
            edited,
            LocalTagWriter.EditableTags(
                title = "New Title",
                artist = "New Artist",
                album = "New Album",
                albumArtist = "Album Artist",
                trackNumber = 5,
                discNumber = 2,
                genre = "Jazz",
                year = "2024",
            ),
        )
        assertTrue(ok)
        val read = readFlac(edited.toByteArray())
        assertEquals("New Title", read.comments["TITLE"])
        assertEquals("New Artist", read.comments["ARTIST"])
        assertEquals("New Album", read.comments["ALBUM"])
        assertEquals("Album Artist", read.comments["ALBUMARTIST"])
        assertEquals("5", read.comments["TRACKNUMBER"])
        assertEquals("2", read.comments["DISCNUMBER"])
        assertEquals("Jazz", read.comments["GENRE"])
        assertEquals("2024", read.comments["DATE"])
        // STREAMINFO verbatim, PICTURE still present carrying the same art, audio untouched.
        assertEquals(streamInfo.toList(), read.streamInfo.toList())
        assertNotNull(read.picture)
        assertTrue(read.picture!!.takeLast(fakeArt.size) == fakeArt.toList())
        assertEquals(audioTail.toList(), read.audioTail.toList())
        assertEquals(setOf(0, 4, 6), read.blockTypes.toSet())
    }

    @Test
    fun mp3WriteReadRoundTripUpdatesTagsAndPreservesAudioTail() {
        val rawAudio = byteArrayOf(0xFF.toByte(), 0xFB.toByte(), 0x90.toByte(), 0x00, 0x12, 0x34)
        val out = ByteArrayOutputStream()
        val ok = LocalTagWriter.rewriteMp3Stream(
            ByteArrayInputStream(rawAudio),
            out,
            LocalTagWriter.EditableTags(
                title = "MP3 Track",
                artist = "MP3 Artist",
                album = "MP3 Album",
                albumArtist = "VA",
                trackNumber = 3,
                discNumber = 1,
                genre = "Rock",
                year = "2025",
            ),
        )
        assertTrue(ok)
        val bytes = out.toByteArray()
        val frames = readId3TextFrames(bytes)
        assertEquals("MP3 Track", frames["TIT2"])
        assertEquals("MP3 Artist", frames["TPE1"])
        assertEquals("MP3 Album", frames["TALB"])
        assertEquals("VA", frames["TPE2"])
        assertEquals("3", frames["TRCK"])
        assertEquals("1", frames["TPOS"])
        assertEquals("Rock", frames["TCON"])
        assertEquals("2025", frames["TYER"])
        assertEquals(rawAudio.toList(), bytes.takeLast(rawAudio.size))
    }

    @Test
    fun appOnlyOverrideAppliesToWavSong() {
        val wav = Song(
            videoId = "file:///Music/track.wav",
            title = "track",
            artist = "Unknown Artist",
            thumbnailUrl = null,
            localUri = "file:///Music/track.wav",
            localPath = "/Music/track.wav",
        )
        assertTrue(!LocalTagWriter.supportsDirectFileWrite(wav))
        val overrides = mapOf(
            "file:///Music/track.wav" to LocalTagOverride(
                title = "Mastered Track",
                artist = "Studio Artist",
                album = "Sessions",
                trackNumber = 1,
            ),
        )
        val updated = LocalTagWriter.applyTagOverrides(listOf(wav), overrides).single()
        assertEquals("Mastered Track", updated.title)
        assertEquals("Studio Artist", updated.artist)
        assertEquals("Sessions", updated.albumName)
        assertEquals(1, updated.trackNumber)
    }
}
