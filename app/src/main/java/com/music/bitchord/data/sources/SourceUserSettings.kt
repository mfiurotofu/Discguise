package com.music.bitchord.data.sources

import com.music.bitchord.data.sources.addon.AddonSetting
import com.music.bitchord.data.sources.addon.AddonSettingOption
import kotlinx.serialization.json.JsonPrimitive

/**
 * The user-fillable settings a built-in source declares, by kind.
 *
 * An addon declares its settings in its manifest; a built-in source has no
 * manifest to declare with, so its schema lives here instead — in the same
 * [AddonSetting] shape, stored in the same [SourceConfig.settings] map,
 * under the same key discipline: the key is the source's own name for the
 * value. One shape for both is what lets a source editor render either
 * without knowing which it is looking at.
 *
 * Brought over from the MusicBeatSP fork for Discguise, with the table
 * cut down to the kinds this build has ported so far. The schema carries
 * the fork's full shape — key, default, options, and the label and type
 * the form draws — and the sources screen's editor renders one field
 * per entry from it, the same form an addon's manifest settings get.
 *
 * Only public values belong in this table at this stage. Anything
 * secret — a token, a cookie, a key — is not a [SourceConfig.settings]
 * entry: the config travels with exports and equality checks, and the
 * Discguise review (musicbeatsp-fork Issue #2) puts secrets in a
 * dedicated secure store instead. A kind that gains one declares it
 * there, not here.
 *
 * Keyed by kind *name* rather than by kind, as in the fork: the kinds
 * that need this first are added by the same change that teaches their
 * sources to read [SourceConfig.settings], and name-keying lets this
 * table exist ahead of them.
 */
object SourceUserSettings {

    private val SCHEMAS: Map<String, List<AddonSetting>> = mapOf(
        // An Archive item often carries each song twice over, the
        // uploader's lossless files and the Archive's own lightweight
        // derivatives, and which of the two the source hands out as
        // the plain version is the listener's call, not the source's.
        // The `default` states it the way an addon's select does — an
        // unset value reads as the declared default, lossless; the
        // version not preferred is still offered, as a folder of its
        // own on the item's album rows. See InternetArchiveSource.
        "INTERNET_ARCHIVE" to listOf(
            AddonSetting(
                key = "version_preference",
                label = "Preferred version",
                type = "select",
                options = listOf(
                    AddonSettingOption(value = JsonPrimitive("lossless")),
                    AddonSettingOption(value = JsonPrimitive("lightweight")),
                ),
                default = JsonPrimitive("lossless"),
            ),
            // The listener's Archive screen name, for the favourites
            // group: the Archive publishes a listener's favourites as
            // the public collection `fav-<screen name>`, so the name —
            // a public string, not a credential — is all the group
            // needs. Unset, the source offers no group. See
            // InternetArchiveSource.libraryGroups.
            AddonSetting(
                key = "screen_name",
                label = "Archive screen name",
                type = "text",
            ),
        ),
        // Jamendo's API refuses every call without a registered
        // client_id, and none is bundled with the app: the id is the
        // listener's own, typed here and read by JamendoSource out of
        // SourceConfig.settings, the way the fork carried it. It is an
        // identifier the listener registers for the asking, not a
        // credential for an account — a setting that is a real secret
        // goes to the secrets store (SourceSecrets), never here.
        "JAMENDO" to listOf(
            AddonSetting(
                key = "client_id",
                label = "Jamendo client_id",
                type = "text",
            ),
        ),
        // Bandcamp asks for one public value: the listener's user
        // name, under which their wishlist and collection are public
        // pages. The fan-list session cookie is NOT declared here —
        // it is a credential, and this table's own rule (and the
        // Discguise review) puts those in SourceSecrets; BandcampSource
        // reads it from there under the key `identity_cookie`. Until a
        // secrets editor exists, the cookie simply stays unset, which
        // the source reads as "anonymous" — enough for any public list.
        "BANDCAMP" to listOf(
            AddonSetting(
                key = "username",
                label = "Bandcamp user name",
                type = "text",
            ),
        ),
        // SoundCloud's groups are a listener's public likes and own
        // playlists; the profile that names them — a URL or a bare
        // user name — is a public identifier, not a credential. The
        // api-v2 client_id is not a setting at all: the source
        // extracts it from SoundCloud's own pages at runtime and
        // bundles nothing. See SoundCloudSource.
        "SOUNDCLOUD" to listOf(
            AddonSetting(
                key = "profile",
                label = "SoundCloud profile URL or username",
                type = "text",
            ),
        ),
    )

    /** The settings [kind] asks the user for, or none. */
    fun schemaFor(kind: SourceKind): List<AddonSetting> = SCHEMAS[kind.name].orEmpty()

    /**
     * Whether the sources screen should offer this kind an editor: servers
     * for their address, built-ins for their declared settings.
     */
    fun isEditable(kind: SourceKind): Boolean =
        kind.needsServer || schemaFor(kind).isNotEmpty()
}
