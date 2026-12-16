package com.music.bitchord.data.sources

import android.content.Context
import com.music.bitchord.auth.EncryptedPrefs

/**
 * Where a source's secrets live: tokens, cookies, API keys — the values
 * that must never ride in [SourceConfig.settings].
 *
 * The settings map travels: it is part of the config the registry
 * serialises, compares for equality when it decides whether a warm
 * instance still matches, and hands to an addon on every request. A
 * secret kept there would be copied everywhere the config goes. This
 * store is the separate place the Discguise review (musicbeatsp-fork
 * Issue #2) asks for instead: an encrypted-only preferences file behind
 * [EncryptedPrefs.openSecure], which has no plaintext fallback — when
 * the device Keystore cannot serve it, reads answer null and writes
 * answer false, and the caller fails closed rather than keeping a
 * plaintext copy somewhere else.
 *
 * Keyed by source config id and the setting's own key — the same key
 * discipline as the settings map, so a source names its public values
 * and its secrets in one scheme and reads them from two stores.
 *
 * Nothing reads or writes through here yet: this is the store and its
 * access points, placed ahead of the ports that need it (the addon
 * settings merge, the metadata layer's keys), the way the settings
 * table was placed ahead of the kinds that fill it.
 */
object SourceSecrets {

    private const val PREFS_NAME = "discguise_source_secrets"

    /** The secret stored for [configId] under [key], or null when none is — or when the store cannot be read. */
    fun get(context: Context, configId: String, key: String): String? =
        EncryptedPrefs.openSecure(context, PREFS_NAME)?.getString(entry(configId, key), null)

    /**
     * Stores [value] as [configId]'s secret under [key]; a blank value
     * removes the entry instead. False when the secure store is
     * unavailable, in which case nothing was written anywhere.
     */
    fun put(context: Context, configId: String, key: String, value: String): Boolean {
        val prefs = EncryptedPrefs.openSecure(context, PREFS_NAME) ?: return false
        val edit = prefs.edit()
        if (value.isBlank()) {
            edit.remove(entry(configId, key))
        } else {
            edit.putString(entry(configId, key), value)
        }
        return edit.commit()
    }

    /** Removes every secret stored for [configId] — what deleting a source should take with it. */
    fun removeAll(context: Context, configId: String): Boolean {
        val prefs = EncryptedPrefs.openSecure(context, PREFS_NAME) ?: return false
        val prefix = "$configId|"
        val edit = prefs.edit()
        var touched = false
        for (stored in prefs.all.keys) {
            if (stored.startsWith(prefix)) {
                edit.remove(stored)
                touched = true
            }
        }
        return !touched || edit.commit()
    }

    private fun entry(configId: String, key: String) = "$configId|$key"
}
