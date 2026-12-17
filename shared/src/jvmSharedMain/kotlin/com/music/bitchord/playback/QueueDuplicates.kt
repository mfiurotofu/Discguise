package com.music.bitchord.playback

import com.music.bitchord.data.model.Song
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * The same recording queued twice under different uploads — its audio, its
 * music video, its lyric video, the voice's channel — found in the queue and
 * offered for removal. The queue's own rules ([QueueBuilder.isSameRecording])
 * and the listener's groups ([SameSongLinks]) find what they can.
 *
 * "The same" is narrow on purpose: another language's version, a cover by
 * someone else, a live take, a remix, an acoustic or sped-up cut are all other
 * songs here, and are never grouped.
 *
 * From Griffin, with one adaptation: Griffin also asks Claude about the rest
 * (by name, artist and length only) when the listener has given it a key.
 * Discguise has no Claude client — its LyricsTranslation is the older,
 * Google-only one — so there is nothing here to ask with, and [find] runs on
 * the rules and the listener's groups alone, which is exactly how Griffin
 * itself behaves with no key. The [useClaude] argument is kept so callers
 * read the same as Griffin's; it changes nothing until a client lands.
 */
object QueueDuplicates {
    /** One song queued more than once: the positions in the list asked about, the one kept first. */
    data class Group(val keep: Int, val remove: List<Int>)

    /** Asked about at most this many songs at once. */
    const val MAX_SONGS = 200

    /**
     * The groups in [songs], positions in that list. [protectedCount] songs at
     * its head — the one playing, and any already played — are never offered
     * for removal: a group holding one keeps it.
     */
    suspend fun find(songs: List<Song>, protectedCount: Int, useClaude: Boolean): List<Group> {
        val list = songs.take(MAX_SONGS)
        if (list.size < 2) return emptyList()
        val parent = IntArray(list.size) { it }
        fun root(i: Int): Int {
            var r = i
            while (parent[r] != r) r = parent[r]
            return r
        }
        fun join(a: Int, b: Int) {
            val ra = root(a)
            val rb = root(b)
            if (ra != rb) parent[maxOf(ra, rb)] = minOf(ra, rb)
        }
        // The rules first: free, and what the listener already holds to be one.
        // Two hundred songs are twenty thousand comparisons: off the main thread.
        val linked = SameSongLinks.groups.value.map { group -> group.map { it.toSong() } }
        withContext(Dispatchers.Default) {
            for (i in list.indices) for (j in i + 1 until list.size) {
                if (QueueBuilder.isSameRecording(list[i], list[j]) || linkedTogether(list[i], list[j], linked)) join(i, j)
            }
        }
        val members = list.indices.groupBy(::root).values.filter { it.size >= 2 }
        return members.map { group ->
            val sorted = group.sorted()
            // The one playing or already played stays; otherwise the first in line.
            val keep = sorted.firstOrNull { it < protectedCount } ?: sorted.first()
            val remove = sorted.filter { it != keep && it >= protectedCount }
            Group(keep, remove)
        }.filter { it.remove.isNotEmpty() }
    }

    /**
     * Two songs the listener has grouped as one: both uploads in a group, or
     * each the same recording as a member of the one group — another upload of
     * a grouped song is in the group as well.
     */
    private fun linkedTogether(a: Song, b: Song, linked: List<List<Song>>): Boolean {
        if (linked.isEmpty()) return false
        return linked.any { group ->
            val aIn = group.any { it.videoId == a.videoId || QueueBuilder.isSameRecording(a, it) }
            val bIn = group.any { it.videoId == b.videoId || QueueBuilder.isSameRecording(b, it) }
            aIn && bIn
        }
    }
}
