package com.music.bitchord.data.sources

/**
 * The kinds of source this build knows how to talk to.
 *
 * Fixed and small on purpose. **[rank] is the order sources are tried** — see
 * `SourceRegistry.active()`, which sorts on it — so the sources a user added
 * come first, then the legacy built-in module kind, then JioSaavn, then
 * YouTube Music. Adding a source means adding a [MusicSource]
 * implementation and an entry here, which is the point — every protocol the
 * app speaks is one someone can read in this repo, and a source can't teach
 * the app a new way to behave after it ships.
 *
 * What varies per *instance* — which index, whose module — is [SourceConfig].
 */
enum class SourceKind(
    val label: String,
    val detail: String,
    /** The chips under the name on the sources screen. */
    val labels: List<String>,
    /** Whether an instance needs a URL before it can do anything — and so needs an editor. */
    val needsServer: Boolean,
    /** Whether this kind can serve bit-exact audio when asked. */
    val canServeLossless: Boolean,
    /**
     * Whether this kind answers quickly enough to be worth asking *before* a
     * track is played, so its copy can be pinned and cached ahead of time.
     *
     * Measured on this device, the gap is not close: JioSaavn answers a search
     * and hands back a stream URL in about 0.4s, while a module index takes
     * 7-13s to walk its backends — and read-ahead runs on the track *after* the
     * one playing, so a lookup that slow is usually still going when the
     * listener arrives. A wasted JioSaavn resolve costs one HTTP round trip; a
     * wasted module resolve costs a QuickJS engine, an index fetch and several
     * backend searches. The first is worth spending speculatively and the
     * second is not.
     *
     * False for [YOUTUBE] as well, though it *is* warmed ahead of time — that
     * happens through its own read-ahead in
     * [AudioCache][com.music.bitchord.playback.AudioCache], which speaks video
     * ids directly and needs no cross-source match to find the track.
     */
    val worthPrefetching: Boolean = false,
    /**
     * Where this kind sits in the walk, low first.
     *
     * Separate from [ordinal] because two kinds share a position: an addon and
     * a module index are both sources the user added on purpose, and which of
     * *those* is asked first is theirs to set by dragging — see
     * [SourceRegistry.reorderAddons][com.music.bitchord.data.sources.SourceRegistry.reorderAddons].
     * Sorting on `ordinal` made that impossible to express: a stable sort would
     * always put every addon ahead of every module index whatever order the
     * list was in, so the drag would have moved a row on screen and changed
     * nothing about what was actually asked first.
     */
    val rank: Int,
    /**
     * Whether this kind is still asked on the High rung although it [canServeLossless].
     *
     * High skips the sources that can serve a lossless file, since walking them costs seconds
     * to land on a transcode JioSaavn already has. A source that answers in a single lookup and
     * simply says what it has opts back in: the answer is then filtered by what High allows
     * (see [SourceResolver.fitsHighRung]) instead of being left out wholesale.
     */
    val askedAtHigh: Boolean = false,
    /**
     * Whether this kind has a catalogue of its own that a search can ask.
     *
     * Most kinds do. A kind that exists to carry a feature's configuration
     * rather than a catalogue — [METADATA] fills in facts about other
     * sources' tracks, [NOW_PLAYING_POST] posts them -- answers every search
     * with nothing. A search surface that asks kinds one by one leaves it
     * out: a scope that can never return a row is a dead end wearing a
     * label. (Since the v2.4.1 rebase the mixed search asks addons and the
     * device only, so nothing consults this yet; the fact stands.)
     */
    val searchable: Boolean = true,
) {
    /**
     * An addon server the user pointed at themselves.
     *
     * The one kind that can be added on the sources screen, and the answer to
     * "who supplies the catalogue" now that it is nobody this app ships with.
     * An addon is a plain HTTP server — `/manifest.json`, `/search`, `/stream`,
     * JSON both ways — so unlike [MODULE] there is no code to download and
     * nothing to sandbox: the app asks questions and reads answers.
     *
     * Any number may be configured, tried in the order they were added, which
     * is why this carries no single-instance rule of the sort [CUSTOM_MODULE]
     * had. Declared first so a source the user chose on purpose is asked before
     * anything the app fell back to.
     */
    ADDON(
        label = "Addon",
        detail = "An addon server you host or were given a link to. Searched and streamed over " +
            "plain HTTP — no code is downloaded or run.",
        labels = listOf("FLAC", "Lossless", "Hi-Res"),
        needsServer = true,
        canServeLossless = true,
        // Literal, not [USER_ADDED]: an enum entry is constructed before
        // its own companion exists.
        rank = 0,
    ),

    /**
     * A module index the user pointed at themselves.
     *
     * Legacy, and no longer offered: the sources screen has no way to add one
     * and [ADDON] is what that entry point creates now. Kept as a kind so an
     * index configured by an earlier build keeps working for whoever still has
     * one — same protocol as [MODULE], served by the same [ModuleSource].
     */
    CUSTOM_MODULE(
        label = "Custom module",
        detail = "Your own compatible module index. Tried before the built-in one.",
        labels = listOf("FLAC", "Lossless", "Hi-Res", "Plugins"),
        needsServer = true,
        canServeLossless = true,
        // Literal, not [USER_ADDED]: an enum entry is constructed before
        // its own companion exists.
        rank = 0,
    ),

    /**
     * A URL to a compatible module-index JSON.
     *
     * The index lists JS plugin descriptors; each plugin ships a JS file
     * that exports `searchTracks()` and `getTrackStreamUrl()`. The app
     * fetches the index, loads each plugin's JS into a QuickJS sandbox,
     * and calls those functions.
     *
     * The JS runs in a sandboxed QuickJS VM with no access to the Android
     * runtime, only to a wired-in `fetch()` implementation.
     *
     * Legacy, and no longer created by anything: this kind was only ever
     * seeded from a build-time index URL, which this build no longer carries.
     * [SourceRegistry.init] drops any left over from an install that did. Kept
     * so the enum a stored config names still exists — see the decode there,
     * which loses an entry whose kind it cannot resolve.
     */
    MODULE(
        label = "Module source",
        detail = "A URL to a compatible module index. Modules are JS plugins that " +
            "can search and stream from services like Tidal, Qobuz, Apple Music and more.",
        labels = listOf("FLAC", "Lossless", "Hi-Res", "Plugins"),
        needsServer = true,
        canServeLossless = true,
        rank = 1,
    ),

    /**
     * The release build's own Monochrome server: lossless where it has it, a high-bitrate AAC
     * where it does not.
     *
     * Not configurable and not addable. Its URL is [MonochromeServer], which the official
     * release packages in and every other build lacks — a build without it has no such source,
     * and [SourceRegistry] drops it rather than leave a row that can never answer.
     */
    MONOCHROME(
        label = "Monochrome",
        detail = "Lossless and high-bitrate streams for most of the catalogue, whichever the " +
            "server holds. Whatever it cannot serve goes to the next source.",
        labels = listOf("Lossless", "Hi-Res", "High bitrate"),
        needsServer = false,
        canServeLossless = true,
        rank = 1,
        askedAtHigh = true,
    ),

    /**
     * The music on this device: its own files, the songs downloaded
     * whole and the ones the cache holds complete, answered for by
     * [LocalMusicSource] out of the on-device pool.
     *
     * First of the built-in catalogues on purpose — the app is
     * local-first, and this is the one source that is always here.
     * Nothing is configured: the only gate is the system's own audio
     * permission, which [LocalMusicSource.health] reports.
     *
     * Brought in for Discguise when the local files stopped living
     * outside the registry.
     */
    LOCAL(
        label = "Local files",
        detail = "The music on this device \u2014 its own files, downloads and the " +
            "songs held whole in the cache \u2014 searched and played from the device itself.",
        labels = listOf("On device"),
        needsServer = false,
        canServeLossless = true,
        rank = 1,
        askedAtHigh = true,
    ),

    /**
     * The Internet Archive's audio collections, the Live Music Archive
     * among them. Keyless and read-only: a search names items, each
     * item's own metadata names the files it publishes, and a file
     * plays from the item's own download URL. Nothing is configured —
     * the one choice it offers, which pressing of a song is the plain
     * one, is a user setting (see [SourceUserSettings]).
     *
     * Ported from the MusicBeatSP fork for Discguise.
     */
    INTERNET_ARCHIVE(
        label = "Internet Archive",
        detail = "Search the Internet Archive's audio collections, including the Live Music Archive, " +
            "and play the files each item publishes.",
        labels = listOf("Archive", "Live recordings"),
        needsServer = false,
        canServeLossless = true,
        rank = 2,
    ),

    /**
     * Jamendo's Creative Commons catalogue, over its official API. The
     * API refuses every call without a registered client_id and none
     * is bundled with the app, so the one thing this kind asks for is
     * the listener's own, as a user setting (see [SourceUserSettings]).
     *
     * Ported from the MusicBeatSP fork for Discguise.
     */
    JAMENDO(
        label = "Jamendo",
        detail = "Search Jamendo's Creative Commons catalogue through its official API. " +
            "Requires your own Jamendo client_id; none is bundled.",
        labels = listOf("Creative Commons", "API key required"),
        needsServer = false,
        canServeLossless = false,
        rank = 2,
    ),

    /**
     * Bandcamp's public pages: server-rendered search, the
     * `data-tralbum` blob each album page publishes, and the fan API
     * behind a listener's wishlist and collection. Keyless — the one
     * thing it asks for is the listener's Bandcamp user name, a public
     * string, as a user setting (see [SourceUserSettings]); a hidden
     * wishlist's session cookie is a secret and lives in the secrets
     * store, never in a setting.
     *
     * Ported from the MusicBeatSP fork for Discguise.
     */
    BANDCAMP(
        label = "Bandcamp",
        detail = "Search Bandcamp's public pages and play the preview streams each " +
            "release publishes. Your wishlist and collection appear in the library " +
            "when you name your Bandcamp user name.",
        labels = listOf("MP3 128k previews", "Wishlist"),
        needsServer = false,
        canServeLossless = false,
        rank = 2,
    ),

    /**
     * SoundCloud's public catalogue over the api-v2 endpoints its own
     * web player uses. The client_id those endpoints demand is
     * extracted at runtime from SoundCloud's own pages — never
     * bundled. The one thing it asks for is the listener's profile, a
     * public identifier, as a user setting (see [SourceUserSettings]):
     * their likes and own playlists then appear in the library.
     *
     * Ported from the MusicBeatSP fork for Discguise.
     */
    SOUNDCLOUD(
        label = "SoundCloud",
        detail = "Search SoundCloud's public catalogue through the endpoints its web " +
            "player uses. Your likes and playlists appear in the library when you " +
            "name your SoundCloud profile.",
        labels = listOf("MP3 / HLS", "Likes"),
        needsServer = false,
        canServeLossless = false,
        rank = 2,
    ),

    /**
     * A Jellyfin server the listener runs or holds an account on. The
     * address and user name are user settings (see
     * [SourceUserSettings]) rather than this kind's server URL — which
     * is why [needsServer] stays false: an unconfigured instance is
     * inert, not incomplete. The password is a secret and lives in
     * the secrets store, bound to the address it was saved for (see
     * [RemoteServerCredentialsStore]).
     *
     * Ported from the MusicBeatSP fork for Discguise.
     */
    JELLYFIN(
        label = "Jellyfin",
        detail = "Search and play music from a Jellyfin server you configure.",
        labels = listOf("Server library", "Direct play"),
        needsServer = false,
        canServeLossless = true,
        rank = 2,
    ),

    /**
     * A Navidrome server, or any server speaking the same
     * OpenSubsonic API. Configured exactly as [JELLYFIN] is — address
     * and user name as user settings, the password a secret in the
     * secrets store — and read through the same base
     * ([RemoteMusicServerSource]).
     *
     * Ported from the MusicBeatSP fork for Discguise.
     */
    NAVIDROME(
        label = "Navidrome / OpenSubsonic",
        detail = "Search and play from Navidrome and compatible OpenSubsonic servers.",
        labels = listOf("Navidrome", "OpenSubsonic", "Direct stream"),
        needsServer = false,
        canServeLossless = true,
        rank = 2,
    ),

    /**
     * Khinsider's public soundtrack pages, read as the site publishes
     * them: search names album pages, and each track page publishes
     * its own MP3 or FLAC link. Nothing is configured and nothing is
     * logged into. Seeded off — it reads a third-party site's pages,
     * so the listener turns it on, the way the fork seeded it.
     *
     * Ported from the MusicBeatSP fork for Discguise.
     */
    KHINSIDER(
        label = "Khinsider",
        detail = "Search public soundtrack listings and play the MP3 or FLAC links published on each track page.",
        labels = listOf("Soundtracks", "MP3", "FLAC"),
        needsServer = false,
        canServeLossless = true,
        rank = 2,
    ),

    /** Tidal's catalogue, with lossless streams negotiated through Zarz after one-time verification. */
    TIDAL(
        label = "Tidal",
        detail = "Search Tidal tracks and play lossless audio after one-time Zarz verification.",
        labels = listOf("Lossless", "FLAC", "Hi-Res"),
        needsServer = false,
        canServeLossless = true,
        rank = 2,
    ),

    /** Qobuz's public catalogue with lossless streams returned by Zarz. */
    QOBUZ(
        label = "Qobuz",
        detail = "Search Qobuz tracks and play lossless audio after one-time Zarz verification.",
        labels = listOf("Lossless", "FLAC", "Hi-Res"),
        needsServer = false,
        canServeLossless = true,
        rank = 2,
    ),

    METADATA(
        label = "Metadata",
        detail = "Fills in the facts other sources leave blank \u2014 durations, years, " +
            "labels, artist biographies \u2014 by asking public catalogues. Deezer and " +
            "MusicBrainz need no key; TheAudioDB works unconfigured and takes a " +
            "Premium key if you have one; Discogs and Last.fm join when you add " +
            "their keys. Keys are kept in the encrypted secrets store, apart from " +
            "this source's settings. Nothing is searched from here; this row is " +
            "the layer's on/off switch and its keys.",
        labels = listOf("Enrichment"),
        needsServer = false,
        canServeLossless = false,
        searchable = false,
        rank = 2,
    ),

    NOW_PLAYING_POST(
        label = "Now Playing",
        detail = "Posts what you're listening to with its poster card: to Bluesky " +
            "automatically once a track has played, and to Bluesky and X together " +
            "when you tap Post in the player's actions. Your Bluesky app password " +
            "and X developer keys live only in the app's encrypted secrets store.",
        labels = listOf("Posting"),
        needsServer = false,
        canServeLossless = false,
        searchable = false,
        rank = 2,
    ),

    JIOSAAVN(
        label = "JioSaavn",
        detail = "Optional JioSaavn streams up to 320kbps AAC/MP4. Catalogue matching can select the wrong song.",
        labels = listOf("High Quality", "320kbps"),
        needsServer = false,
        canServeLossless = false,
        worthPrefetching = true,
        rank = 2,
    ),

    /**
     * The source the app was built on, listed here so it always has a fixed
     * place: second, behind the module source. It cannot be removed — see
     * [SourceRegistry]. Nothing else in the app can supply a home feed, a
     * radio station or a related-tracks queue.
     */
    YOUTUBE(
        label = "YouTube Music",
        detail = "The full catalogue, at Opus up to about 171 kbps. Lossy — there is no " +
            "lossless rendition to ask for.",
        labels = listOf("Lossy", "Full catalogue", "Radio"),
        needsServer = false,
        canServeLossless = false,
        rank = 3,
    ),
    ;

    /** Whether this kind's streams are brokered by Zarz and need its one-time verification. */
    val isZarzProvider: Boolean get() = this == TIDAL || this == QOBUZ

    /** Whether this is a source the user configured, rather than one that ships. */
    val isUserAdded: Boolean get() = rank == USER_ADDED

    companion object {
        /**
         * The shared rank of every source the user added. Their order among
         * themselves is the stored list order, which is what a drag rewrites.
         */
        const val USER_ADDED = 0
    }
}
