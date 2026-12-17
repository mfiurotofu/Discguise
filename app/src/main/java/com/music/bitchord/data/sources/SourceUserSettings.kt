package com.music.bitchord.data.sources

import android.content.Context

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
 * A field declared with type "password" is a label in this table
 * only: its value never enters [SourceConfig.settings]. The sources
 * screen's editor routes password fields to the dedicated secrets
 * store ([SourceSecrets]) — the config travels with exports and
 * equality checks, and the Discguise review (musicbeatsp-fork
 * Issue #2) puts secrets in that store — and a reader that needs the
 * values asks for [effectiveSettings]: the stored map with each
 * secret-typed key's value overlaid from the store.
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
        // A listener's own music server (Jellyfin here, Navidrome
        // below). The address and user name are plain settings; the
        // password is declared password-typed, so the editor routes
        // it to SourceSecrets and the source reads the pair back
        // through RemoteServerCredentialsStore, which binds the
        // password to the address it was saved for. The address must
        // be https — the sources refuse anything else, the fork's
        // discipline: credentials and session tokens never travel
        // cleartext.
        "JELLYFIN" to listOf(
            AddonSetting(
                key = "server_url",
                label = "Server URL (https://…)",
                type = "text",
            ),
            AddonSetting(
                key = "username",
                label = "User name",
                type = "text",
            ),
            AddonSetting(
                key = "password",
                label = "Password",
                type = "password",
            ),
        ),
        // Navidrome and compatible OpenSubsonic servers take the
        // same three fields, under the same rules as Jellyfin's.
        "NAVIDROME" to listOf(
            AddonSetting(
                key = "server_url",
                label = "Server URL (https://…)",
                type = "text",
            ),
            AddonSetting(
                key = "username",
                label = "User name",
                type = "text",
            ),
            AddonSetting(
                key = "password",
                label = "Password",
                type = "password",
            ),
        ),
        // The metadata layer's keys. Declared here as password fields,
        // which is a label and a routing instruction, not a storage
        // place: the values live in SourceSecrets (see the note at the
        // head of this file), and MetadataEnricher reads them through
        // effectiveSettings. Deezer and MusicBrainz need no key at
        // all, and TheAudioDB works on its shared free key, so every
        // field here is optional — each one only arms its stage.
        "METADATA" to listOf(
            AddonSetting(
                key = "discogs_token",
                label = "Discogs personal access token",
                type = "password",
            ),
            AddonSetting(
                key = "theaudiodb_api_key",
                label = "TheAudioDB Premium key (optional \u2014 the free key is used otherwise)",
                type = "password",
            ),
            AddonSetting(
                key = "lastfm_api_key",
                label = "Last.fm API key",
                type = "password",
            ),
        ),
        // Now Playing posting. Two services share the row because one
        // feature spends both: Bluesky takes an identifier and an app
        // password (the password Bluesky's settings mint for apps,
        // never the account's own), and X takes the four OAuth 1.0a
        // values its developer console issues. The credential fields
        // are password-typed, so their values live in SourceSecrets;
        // the fields between the two accounts are not credentials but
        // the auto-post's own settings — declared here so they live
        // beside the account they govern. The editor renders a
        // `switch` field as a real switch, and an unset value reads as
        // its declared default, on; the two `select` fields state the
        // auto-post's timing and the minimum interval between posts,
        // read with the same discipline — unset is the declared
        // default. See NowPlayingPostService.
        "NOW_PLAYING_POST" to listOf(
            AddonSetting(
                key = "bluesky_identifier",
                label = "Bluesky identifier (handle or email)",
                type = "text",
            ),
            AddonSetting(
                key = "bluesky_app_password",
                label = "Bluesky app password",
                type = "password",
            ),
            AddonSetting(
                key = "bluesky_auto_post",
                label = "Auto-post to Bluesky",
                type = "switch",
                default = JsonPrimitive("on"),
            ),
            AddonSetting(
                key = "bluesky_auto_post_timing",
                label = "Auto-post timing",
                type = "select",
                options = listOf(
                    AddonSettingOption(value = JsonPrimitive("half")),
                    AddonSettingOption(value = JsonPrimitive("30s")),
                    AddonSettingOption(value = JsonPrimitive("start")),
                ),
                default = JsonPrimitive("half"),
            ),
            AddonSetting(
                key = "bluesky_auto_post_interval",
                label = "Auto-post minimum interval",
                type = "select",
                options = listOf(
                    AddonSettingOption(value = JsonPrimitive("none")),
                    AddonSettingOption(value = JsonPrimitive("15m")),
                    AddonSettingOption(value = JsonPrimitive("30m")),
                    AddonSettingOption(value = JsonPrimitive("1h")),
                ),
                default = JsonPrimitive("none"),
            ),
            AddonSetting(
                key = "x_api_key",
                label = "X API Key",
                type = "password",
            ),
            AddonSetting(
                key = "x_api_secret",
                label = "X API Secret",
                type = "password",
            ),
            AddonSetting(
                key = "x_access_token",
                label = "X Access Token",
                type = "password",
            ),
            AddonSetting(
                key = "x_access_token_secret",
                label = "X Access Token Secret",
                type = "password",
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

    /**
     * The settings a reader should act on for [config]: its stored map
     * with every secret-typed key's value taken from the secrets store
     * ([SourceSecrets]). A secret-typed key found in the stored map is
     * dropped, never read: the map travels with the config, and a value
     * that matters does not travel. [context] may be null only where no
     * store can be opened (tests); secret keys then read as unset.
     */
    fun effectiveSettings(context: Context?, config: SourceConfig): Map<String, String> {
        val schema = schemaFor(config.kind)
        if (schema.none { it.isSecret }) return config.settings
        val out = config.settings.toMutableMap()
        for (field in schema) {
            if (!field.isSecret) continue
            out.remove(field.key)
            if (context != null) {
                SourceSecrets.get(context, config.id, field.key)
                    ?.takeIf { it.isNotBlank() }
                    ?.let { out[field.key] = it }
            }
        }
        return out
    }
}
