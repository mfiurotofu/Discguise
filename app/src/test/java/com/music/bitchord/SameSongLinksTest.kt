package com.music.bitchord

import com.music.bitchord.data.model.Song
import com.music.bitchord.playback.SameSongLinks
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The listener's groups as a store: joining, merging, taking out, and reading
 * back what was kept. Adapted from Griffin's SameSongLinksTest — Griffin's
 * tests of its QueueBuilder link seam are not here, because Discguise's
 * QueueBuilder has no such seam; that the groups count in the queue is
 * QueueDuplicatesTest's `the listener's own groups count`.
 */
class SameSongLinksTest {
    private fun song(id: String, title: String, artist: String, length: String? = "3:00") =
        Song(videoId = id, title = title, artist = artist, thumbnailUrl = null, durationText = length)

    private val kana = song("a", "アイドル", "YOASOBI", "3:33")
    private val latin = song("b", "Idol", "Ayase, ikura", "3:34")

    @After
    fun clear() {
        SameSongLinks.sink = null
        SameSongLinks.load(null)
    }

    @Test
    fun `two groups joined by a shared song become one, and taking songs out breaks it`() {
        val third = song("e", "아이돌", "요아소비", "3:33")
        SameSongLinks.link(kana, listOf(latin))
        SameSongLinks.link(third, listOf(latin))
        assertEquals(1, SameSongLinks.groups.value.size)
        assertEquals(3, SameSongLinks.groups.value.single().size)
        SameSongLinks.remove("b")
        SameSongLinks.remove("e")
        assertTrue(SameSongLinks.groups.value.isEmpty())
    }

    @Test
    fun `groups read back from what was kept, and nonsense is no groups`() {
        var kept: String? = null
        SameSongLinks.sink = { kept = it }
        SameSongLinks.link(kana, listOf(latin))
        SameSongLinks.sink = null
        SameSongLinks.load(null)
        assertNull(SameSongLinks.groupOf("a"))
        SameSongLinks.load(kept)
        assertEquals(setOf("a", "b"), SameSongLinks.groupOf("a")?.map { it.id }?.toSet())
        SameSongLinks.load("not json")
        assertTrue(SameSongLinks.groups.value.isEmpty())
    }
}
