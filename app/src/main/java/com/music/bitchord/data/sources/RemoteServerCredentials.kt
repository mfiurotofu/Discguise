package com.music.bitchord.data.sources

import android.content.Context
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/** Credentials are kept out of exported settings and server URLs. */
data class RemoteServerCredentials(
    val username: String,
    val password: String,
)

/** The outcome of reading a server source's credentials: the pair itself, or why not. */
data class BoundServerCredentials(
    val credentials: RemoteServerCredentials?,
    /**
     * A password is stored, but it was saved against a different server
     * address than the one now configured — so it must not be sent.
     */
    val boundToOtherOrigin: Boolean = false,
)

/**
 * Where a music server's password lives, and the address it belongs to.
 *
 * A server source declares three settings (see [SourceUserSettings]):
 * the address and the user name are plain values in
 * [SourceConfig.settings], and the password is a password-typed field,
 * which the sources screen's editor routes here — into the secrets
 * store ([SourceSecrets]), never into the config that travels.
 *
 * The fork kept the same split in a store of its own, and bound each
 * password to the origin of the address it was saved against, so that
 * editing a source to point at a different server could not silently
 * send the old server's password to it. That binding is kept here,
 * carried in the secrets store beside the password: the first read
 * after a password appears binds it to the then-configured address,
 * a later read against a different address answers
 * [BoundServerCredentials.boundToOtherOrigin] instead of the password,
 * and clearing the password field clears the binding with it — so the
 * way back is to clear the field, save, and enter the password again
 * for the new address.
 */
internal object RemoteServerCredentialsStore {

    /** The schema key the password is declared under — written by the editor, read here. */
    private const val PASSWORD_KEY = "password"

    /** The origin the stored password was bound to, in the same store. */
    private const val ORIGIN_KEY = "bound_origin"

    fun read(context: Context?, config: SourceConfig): BoundServerCredentials {
        val username = config.settings["username"]?.trim().orEmpty()
        val password = context?.let { SourceSecrets.get(it, config.id, PASSWORD_KEY) }
            ?.takeIf { it.isNotBlank() }
        if (password == null) {
            // No password, no binding: one left behind by a cleared
            // password must not refuse the next password entered.
            if (context != null) SourceSecrets.put(context, config.id, ORIGIN_KEY, "")
            return BoundServerCredentials(null)
        }
        if (username.isBlank()) return BoundServerCredentials(null)
        val origin = originOf(config.settings["server_url"].orEmpty())
            ?: return BoundServerCredentials(null)
        if (context == null) {
            // No store to bind against (tests): the values as configured.
            return BoundServerCredentials(RemoteServerCredentials(username, password))
        }
        val credentials = RemoteServerCredentials(username, password)
        return when (val bound = SourceSecrets.get(context, config.id, ORIGIN_KEY)) {
            null -> {
                SourceSecrets.put(context, config.id, ORIGIN_KEY, origin)
                BoundServerCredentials(credentials)
            }
            origin -> BoundServerCredentials(credentials)
            else -> BoundServerCredentials(null, boundToOtherOrigin = true)
        }
    }

    private fun originOf(value: String): String? = value.trim().toHttpUrlOrNull()?.let { url ->
        if (url.scheme !in setOf("https", "http") || url.username.isNotEmpty() || url.password.isNotEmpty()) {
            null
        } else {
            "${url.scheme}://${url.host}:${url.port}"
        }
    }
}
