package com.music.bitchord.ui.components

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.music.bitchord.data.settings.AudioFx

/**
 * One visit to Audio Effects: what was set when it opened ([before], with its
 * two switches), what it is set to now ([draft], heard at once through
 * [preview]), and the one place it ends: [save] keeps the draft and both
 * switches, [dismiss] puts back what was there (switches included). [reset]
 * is all of it to normal, still a draft until saved, the switches as they are.
 *
 * - [lock]: always apply to this song (its own effects, kept per song).
 * - [chain]: keep between songs (the effects carry on to the next ones).
 */
class AudioFxSession(
    private val before: AudioFx,
    chainBefore: Boolean,
    lockBefore: Boolean,
    private val preview: (AudioFx) -> Unit,
    /** Keeps the draft with the chain and the lock: see [com.music.bitchord.data.settings.AppSettings.saveAudioFx]. */
    private val keep: (fx: AudioFx, chain: Boolean, lock: Boolean) -> Unit,
) {
    var draft by mutableStateOf(before)
        private set
    var lock by mutableStateOf(lockBefore)
        private set
    var chain by mutableStateOf(chainBefore)
        private set

    fun change(fx: AudioFx) {
        if (fx == draft) return
        draft = fx
        preview(fx)
    }

    fun toggleLock() {
        lock = !lock
    }

    fun toggleChain() {
        chain = !chain
    }

    fun reset() = change(AudioFx.NORMAL)

    fun save() = keep(draft, chain, lock)

    fun dismiss() = preview(before)
}
