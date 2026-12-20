package com.music.bitchord.data.settings

import com.music.bitchord.ui.theme.BuiltInFont
import com.music.bitchord.data.webdav.update
import com.music.bitchord.ui.components.GlassStyle
import com.music.bitchord.ui.components.VideoThumbnails
import com.music.bitchord.ui.haptics.HapticsSettings
import com.music.bitchord.ui.player.PlayerControlVis
import com.music.bitchord.ui.player.PlayerDetailsActionVis
import android.content.Context
import android.content.SharedPreferences
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import androidx.media3.common.Player
import com.music.bitchord.BuildConfig
import com.music.bitchord.auth.AuthStore
import com.music.bitchord.data.Http
import com.music.bitchord.data.proxy.ProxyConfig
import com.music.bitchord.data.proxy.ProxyProtocol
import com.music.bitchord.data.proxy.ProxyRouter
import com.music.bitchord.data.canvas.SpotifyToken
import com.music.bitchord.data.scrobbling.ScrobbleRetry
import com.music.bitchord.data.lyrics.LyricsSource
import com.music.bitchord.data.sources.SourceKind
import com.music.bitchord.playback.EqLayout
import com.music.bitchord.playback.EqualizerPreset
import dev.auden.library.lyrics.LyricsFavorites
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.StateFlow


/**
 * Whether a stream started under this ceiling may be served by [kind].
 *
 * Asked per stream rather than written into
 * [SourceConfig.enabled][com.music.bitchord.data.sources.SourceConfig.enabled],
 * which is what this used to do — an `applyQualityPreset` call flipped the
 * module and JioSaavn switches the moment a rung was picked. Two things
 * were wrong with that and both were reported together: picking a rung for
 * *mobile data* turned the sources off while sitting on Wi-Fi, and nothing
 * turned them back on when the connection changed, so a Wi-Fi ceiling of
 * Lossless still had no lossless source to reach. A ceiling is a property
 * of the connection in force; the switches on the Sources screen are the
 * user's standing choice. Storing the first in the second lost the second.
 *
 * [SourceKind.YOUTUBE] is permitted on every rung: it is what [maxKbps]
 * caps, and it is the only source that can answer at all when the ones
 * above it are skipped.
 */
fun AudioQuality.permits(kind: SourceKind): Boolean = when (this) {
    AudioQuality.LOSSLESS -> true
    // No lossless answer is wanted here, and a source that can serve one is
    // the slow half of the list: an addon fronting several catalogues walks
    // all of them before it answers, which is seconds spent to land on a
    // transcode JioSaavn already has at 320.
    AudioQuality.HIGH -> !kind.canServeLossless || kind.askedAtHigh
    // Local files ride along on the capped rungs too: playing one spends no
    // data at all, so a ceiling on the connection is no reason to skip them.
    AudioQuality.MEDIUM, AudioQuality.LOW -> kind == SourceKind.YOUTUBE || kind == SourceKind.LOCAL
}

/**
 * PCM format requested from Media3's AudioTrack sink.
 *
 * FLOAT_32 is not a cosmetic "hi-res" switch: it makes Media3 convert
 * high-resolution integer PCM to IEEE-754 float and configure AudioTrack for
 * PCM_FLOAT. Android may still route/resample it according to the selected
 * output device, which is why the player exposes the negotiated format.
 */
enum class OutputPcmMode(val label: String) {
    PCM_16("16-bit PCM"),
    FLOAT_32("32-bit float"),
}

/**
 * Which exclusive output, if any, a track is sent to unchanged. Declared in
 * the order the settings picker lists them; persisted by name, so the order
 * can change freely.
 *
 * Bit-perfect output bypasses the equalizer, loudness normalization,
 * crossfade, Automix, playback speed and software volume: any of them would
 * change the samples. Volume belongs to the DAC.
 *
 * See [com.music.bitchord.playback.audio.bitperfect.BitPerfectOutput].
 */
enum class BitPerfectMode {
    OFF,

    /**
     * BitChord's own USB Audio Class driver on libusb: any Android version,
     * volume set on the DAC itself. Requires USB permission.
     */
    USB_DIRECT,

    /** An AAudio exclusive stream to a built-in DAC, for digital audio players. */
    DAP_EXCLUSIVE,

    /** Android 14's bit-perfect mixer for a USB DAC. */
    USB_ANDROID,
}

/**
 * What to keep when a track is saved to the device.
 *
 * Deliberately not [AudioQuality]. That enum budgets a *stream*, and is priced
 * per hour because the same bytes are spent again on every replay. A download is
 * the opposite trade — paid for once, kept, played from disk forever after — so
 * the figure that decides it is what one track costs, and the rung worth
 * defaulting to is the top one rather than the cheap one.
 *
 * The rungs themselves differ too. On the YouTube fallback path a download is
 * Opus-in-WebM (see
 * [StreamResolver.resolveForDownload][com.music.bitchord.data.innertube.StreamResolver.resolveForDownload]),
 * while configured sources can supply their own AAC or lossless copy. And
 * [LOSSLESS] has no streaming counterpart at all: it is the only rung that lets
 * a configured source's bit-exact file end up as a file on disk.
 */
enum class DownloadQuality(
    /** Ceiling for the YouTube Opus ladder. [Int.MAX_VALUE] means "whichever rung is best". */
    val maxKbps: Int,
    val label: String,
    val detail: String,
    /** Roughly what one four-minute track costs at this rung, sans unit context. */
    val perTrack: String,
    /** Whether a source's bit-exact file is worth keeping, or a transcode will do. */
    val keepsLossless: Boolean,
) {
    STANDARD(128, "Standard", "~128 kbps Opus · fits more on the device", "~4 MB", false),
    HIGH(Int.MAX_VALUE, "High", "Best audio on offer; source quality first", "~8 MB", false),
    LOSSLESS(
        Int.MAX_VALUE,
        "Lossless",
        "Bit-exact if a source has it, best Opus if not",
        "~35 MB",
        true,
    ),
}

enum class ThemeMode(val label: String) {
    SYSTEM("System"), LIGHT("Light"), DARK("Dark")
}

/**
 * Which of the equaliser's two tabs is driving the sound.
 *
 * One at a time rather than both at once: they are two ways of describing the
 * same curve, and summing them would mean a tone pad sitting at dead centre
 * still quietly altering whatever the sliders said.
 */
enum class EqualizerMode {
    /** The tone pad: tilt, contour, and how wide each is. */
    DYNAMIC,

    /** Seven sliders and a preset list. */
    MANUAL,
}

/** Stable persisted ordering for each on-device music library. */
enum class LocalMusicSort {
    TITLE_ASC,
    TITLE_DESC,
    DATE_ADDED,
    DATE_MODIFIED,
    DATE_ADDED_OLDEST,
    DATE_MODIFIED_OLDEST,
}

/**
 * Ordering for the track list on an album or playlist page — the same idea as
 * the Downloads folder's sort, with a date option for the one thing a
 * catalogue row can still be dated by: the position it sits at. A playlist's
 * running order is the order songs were added in — YouTube Music appends each
 * addition at the foot — so read backwards it *is* a date order, newest first.
 * DetailScreen.kt holds the sort itself. Persisted app-wide rather than per
 * page: one choice, kept until the user makes another.
 */
enum class SongSort {
    DEFAULT,

    /**
     * By the file's own track-number tag — only offered on a page whose rows
     * carry one, which in practice means an album off the device's files.
     */
    TRACK_NUMBER,
    TITLE_ASC,
    TITLE_DESC,
    DATE_ADDED_ASC,
    DATE_ADDED_DESC,
}

/**
 * Ordering for a folder's album groupings — the local library's and the
 * Downloads folder's, which keep separate choices. [DEFAULT] is the order the
 * groupings have always stood in (for albums, the releases downloaded whole
 * first and then by title). The upstream sorts that count plays have no seat
 * here — nothing counts a local track's plays where a grouping could read
 * it — and a manual order would need a drag UI the folder page doesn't have.
 */
enum class CollectionSort {
    DEFAULT,
    TITLE_ASC,
    TITLE_DESC,
    DATE_ADDED,
    DATE_MODIFIED,
}

/** Ordering for a folder's artist groupings; [CollectionSort]'s sibling. */
enum class ArtistSort {
    DEFAULT,
    MOST_SONGS,
    TITLE_ASC,
    TITLE_DESC,
    DATE_ADDED,
    DATE_MODIFIED,
}

/**
 * Ordering for the Liked page's tracks, standing in where the page's own
 * per-page sort has been left at its default — a choice of its own, as the
 * upstream library keeps one for its favourites.
 */
enum class FavoriteSongSort {
    DEFAULT,
    TITLE_ASC,
    TITLE_DESC,
    ARTIST_ASC,
    ARTIST_DESC,
    ALBUM_ASC,
    ALBUM_DESC,
}

/**
 * App settings, backed by SharedPreferences and exposed as flows.
 *
 * PlaybackService runs in the same process as the UI, so it observes these
 * same flows and applies changes to the live ExoPlayer instance immediately —
 * no restart, no rebinding.
 */

/** The order the three movable main tabs stand in. Search is not among them: the glass bar's fold geometry is built on Search closing the bar, so it always stands last. */
enum class MainNavigationTabOrder {
    HOME_EXPLORE_LIBRARY,
    HOME_LIBRARY_EXPLORE,
    EXPLORE_HOME_LIBRARY,
    EXPLORE_LIBRARY_HOME,
    LIBRARY_HOME_EXPLORE,
    LIBRARY_EXPLORE_HOME,
}

/** Which of the main tabs a cold start opens on. */
enum class StartupTab { HOME, EXPLORE, LIBRARY, SEARCH }

/** The orientation the app asks its window for. SYSTEM leaves the choice to the device. */
enum class ScreenOrientationMode { SYSTEM, PORTRAIT, LANDSCAPE }

/** How far a playlist page's artwork palette is pushed in saturation. NONE is the shipped look: the palette stands exactly as the sleeve gave it. */
enum class PlaylistArtworkVibrancy { NONE, SUBTLE, MEDIUM, VIVID, MORE_VIVID }

object AppSettings {

    private lateinit var prefs: SharedPreferences

    /** Only for the Discord, WebDAV and SMB secrets — everything else on here is plain prefs. */
    private lateinit var authStore: AuthStore

    /**
     * Quality ceilings, one per kind of connection — the point of the split is
     * that Wi-Fi can stay on Lossless while mobile data is capped. Both
     * default to Lossless; the mobile plan is the user's to budget, not ours
     * to assume.
     */
    val audioQualityWifi = MutableStateFlow(AudioQuality.LOSSLESS)
    val audioQualityCellular = MutableStateFlow(AudioQuality.LOSSLESS)

    private val mutableProxyConfig = MutableStateFlow(ProxyConfig())
    val proxyConfigFlow: StateFlow<ProxyConfig> = mutableProxyConfig
    val proxyConfig: ProxyConfig get() = mutableProxyConfig.value

    /** Allowed duration difference when replacing a playing stream with one from a source. */
    val upgradeLengthSlackSeconds = MutableStateFlow(DEFAULT_UPGRADE_LENGTH_SLACK_SECONDS)

    /**
     * What a saved file should be, answered on its own terms.
     *
     * Kept apart from the two ceilings above on purpose. Those are about what
     * this minute's connection costs, and a download outlives the minute it was
     * started in — capping a permanent file at whichever network happened to be
     * in hand bakes a temporary decision into a lasting artefact, and the
     * reverse (a High ceiling on Wi-Fi implying 35MB FLACs of everything) is
     * just as wrong in the other direction.
     *
     * Data spend on a download is [wifiOnlyDownloads]' problem, not this
     * setting's, which is what lets this one be purely about the file.
     *
     * Defaults to [DownloadQuality.LOSSLESS] because that is what the download
     * path already did on an uncapped connection, and [migrateDownloadQuality]
     * keeps it that way for the people it didn't.
     */
    val downloadQuality = MutableStateFlow(DownloadQuality.LOSSLESS)

    /**
     * Refuse to start a download while the connection charges for data.
     *
     * Metered rather than literally-Wi-Fi, the same test [effectiveAudioQuality]
     * makes, because the thing worth protecting is the bill and not the radio: a
     * tethered hotspot is Wi-Fi that costs money, and an unmetered home
     * connection is worth using whether or not it arrives over Wi-Fi.
     *
     * On by default, and that is a deliberate change of behaviour for anyone
     * updating. [downloadQuality] defaulting to Lossless means a tap that used
     * to spend four megabytes of mobile data can now spend thirty-five, and of
     * the two ways to get that wrong — silently overspending a data plan, or
     * refusing with a sentence naming the switch that would allow it — only the
     * second is recoverable by the person it happens to.
     */
    val wifiOnlyDownloads = MutableStateFlow(true)

    /**
     * Keep ordinary downloads in Music/BitChord where other music apps can see
     * them. Off (the default) keeps downloads in this app's private storage.
     * HLS downloads always stay private because they are a playlist package,
     * not one portable audio file.
     */
    val exportDownloads = MutableStateFlow(false)

    /** How many tracks may download at once, 1 to 4. */
    val downloadConcurrency = MutableStateFlow(4)

    /** Where a downloaded track goes below the download folder; see [com.music.bitchord.download.DownloadLayout]. */
    val downloadTemplate = MutableStateFlow(com.music.bitchord.download.DownloadLayout.DEFAULT_TEMPLATE)
    /**
     * Download the songs a playlist downloaded whole gains in the library — added
     * by hand, or by a refresh from its source the listener asked for — in the
     * background. Only the library is looked at: nothing is read from YouTube
     * Music or Spotify for it. On by default, so a downloaded playlist stays
     * downloaded; Wi-Fi only downloads still apply.
     * See [com.music.bitchord.download.PlaylistSync].
     */
    val syncDownloadedPlaylists = MutableStateFlow(true)

    /**
     * Keep each downloaded song's Spotify Canvas, and its animated cover, on the phone with it: two switches, off until
     * asked for, as a clip weighs about as much as the song. See [com.music.bitchord.data.canvas.CanvasDownloads].
     */
    val downloadCanvas = MutableStateFlow(false)

    /** What is listened to here told to the YouTube Music account (see dev.auden.ytmusic.YtMusicListens). */
    val ytMusicListens = MutableStateFlow(false)
    val downloadAnimatedCovers = MutableStateFlow(false)

    /** Whether the active network charges for data. `null` while offline. */
    val meteredConnection = MutableStateFlow<Boolean?>(null)

    // `losslessAudio` used to live here, behind a "Prefer lossless" switch on
    // the Sources screen. It is gone: sources are asked for their best and each
    // degrades on its own terms, so the switch's only real effect was to ask a
    // module for a worse file than it was holding. See
    // [SourceResolver.requestForNow][com.music.bitchord.data.sources.SourceResolver.requestForNow],
    // which now reads [effectiveAudioQuality] and nothing else.

    val crossfadeSeconds = MutableStateFlow(0)

    /**
     * Lets Automix's analyzer decide the transition's timing and length
     * from each track's tempo, energy and structure, replacing the fixed
     * [crossfadeSeconds] window rather than needing it set to anything first
     * — [crossfadeSeconds] only matters here as a fallback while a pair is
     * still being analysed. Off by default: analysis costs a background
     * decode per track.
     *
     * See [com.music.bitchord.playback.smart.TransitionPlanner].
     */
    val smartFadeEnabled = MutableStateFlow(false)

    /**
     * Auden's own haptic switch. On by default, like the controls that were
     * already buzzing; the system touch-feedback switch still has to be on too.
     */
    val hapticFeedbackEnabled = MutableStateFlow(true)

    /** The CPU budget used by Beat This! and vocal analysis for Automix. */
    val automixPerformanceMode = MutableStateFlow(AutomixPerformanceMode.BALANCED)

    /** The transition Automix makes between songs: its own choice, or always the same one where the pair can take it. */
    val automixTransition = MutableStateFlow(MixChoice.AUTO)

    /** One chosen for the next transition alone, from the mix view. Not kept: it goes with the pair. */
    val pairMix = MutableStateFlow<PairMix?>(null)

    /** What was asked for between these two queue items. */
    fun mixChoiceFor(outgoing: String, incoming: String): MixChoice =
        pairMix.value?.takeIf { it.outgoing == outgoing && it.incoming == incoming }?.choice ?: automixTransition.value
    val skipSilence = MutableStateFlow(false)

    /** Requested PCM representation at the Android AudioTrack boundary. */
    val outputPcmMode = MutableStateFlow(OutputPcmMode.PCM_16)

    /** Prefer an attached USB audio output over the system's normal route. */
    val preferUsbDac = MutableStateFlow(false)

    /** Unprocessed output to a DAC; see [BitPerfectMode]. */
    val bitPerfectMode = MutableStateFlow(BitPerfectMode.OFF)

    /**
     * Lets direct USB play to a DAC with no volume control BitChord can set:
     * full scale, with the DAC's own knob (if any) the only volume. Off unless
     * the listener accepts a second warning.
     */
    val usbAllowFixedVolume = MutableStateFlow(false)

    /**
     * Lets the exclusive output convert a track its DAC can't take as it is, to
     * the DAC's highest format. Off, such a track goes to normal output and no
     * sample on the exclusive path is ever changed.
     */
    val convertForLimitedDac = MutableStateFlow(false)

    /**
     * Level every track to the same loudness, using YouTube's own
     * normalization figure for it — see
     * [com.music.bitchord.playback.PlaybackService.setupLoudnessEnhancer].
     *
     * On by default, which is the one genuinely contentious thing about it.
     * The case for it: a queue drawn from several sources is a queue of
     * several mastering eras, and the gap between a 1980s CD transfer and a
     * modern master is routinely fifteen decibels — loud enough that the
     * listener's own volume control is the wrong tool, because the setting
     * that suits one track hurts at the next. Every streaming service
     * normalizes by default for the same reason.
     *
     * The case against it is that a constant gain is still a multiplication,
     * so this is the first thing in BitChord that is *on* out of the box and
     * alters samples. Rather than hide that, the Audio Pipeline readout names
     * it: its Bit-exact row reports the first stage in the chain that is
     * altering samples, and switching this off is the first thing a listener
     * chasing an untouched signal would do.
     */
    val loudnessNormalization = MutableStateFlow(true)

    /** Skip loudness normalization while the active output is the phone's own speaker. */
    val loudnessOffOnSpeaker = MutableStateFlow(true)

    /**
     * Whether a source offering a Dolby Atmos rendition is allowed to serve it.
     *
     * On by default: where the device can decode it, Atmos is the premium
     * rendition the catalogue holds and the one most people are paying a
     * subscription for.
     *
     * Off is a real preference and not just a safety valve. Atmos is E-AC-3,
     * which is *lossy* — a track with an Atmos master is frequently also held
     * as a FLAC, and someone listening on wired headphones may well prefer the
     * bit-exact stereo copy to a spatial mix their output can't render. Turning
     * this off is how they say so; see
     * [ModuleSource.unplayable][com.music.bitchord.data.sources.ModuleSource],
     * which is where the refusal is applied.
     *
     * Independent of whether the device *can* decode it — that question is
     * [DeviceCodecs.playsDolbyAtmos][com.music.bitchord.data.sources.DeviceCodecs],
     * and the two are deliberately not folded together: this one is the
     * listener's answer, is persisted, and must survive being read on a phone
     * that cannot honour it (a restored backup, a swapped device) without
     * quietly rewriting itself.
     */
    val dolbyAtmos = MutableStateFlow(true)

    /**
     * Play a YouTube-queued track straight from an addon ranked above YouTube,
     * rather than starting it on YouTube and swapping up mid-song.
     *
     * Also narrows read-ahead to the next track only, and only once the
     * playing one is within [DirectSourceGate.WINDOW_MS][com.music.bitchord.playback.DirectSourceGate.WINDOW_MS]
     * of its transition — see [DirectSourceGate][com.music.bitchord.playback.DirectSourceGate].
     * Automix analysis is untouched: it keeps reading its own YouTube Opus copy.
     */
    val directSourceStream = MutableStateFlow(false)

    /**
     * The listener's word that their YouTube account has Premium, and that
     * YouTube playback should take the signed-in route that reaches Premium's
     * ~256kbps Opus (itag 774) instead of the anonymous 251 — the route
     * age-restricted tracks already take. See
     * [InnerTubeXResolver.extract][com.music.bitchord.data.innertube.InnerTubeXResolver.extract].
     *
     * Off by default and asked rather than detected: nothing InnerTubeX
     * exposes confirms the entitlement, and claiming it for an account
     * without Premium only costs that account the faster anonymous route.
     */
    val youtubePremiumAudio = MutableStateFlow(false)

    /** When the last automatic #NowPlaying post was launched, epoch millis; 0 is never. */
    val lastNowPlayingAutoPostMs = MutableStateFlow(0L)

    /**
     * Widens stereo output via [com.music.bitchord.playback.SpatialAudioProcessor],
     * a stereo widening + cross-feed effect running inside ExoPlayer's own
     * pipeline. Not true object-based spatial audio — YouTube only ever hands
     * us a stereo stream, so there's no Atmos-style source to render.
     */
    val spatialAudio = MutableStateFlow(false)

    /**
     * The app's own equaliser, master switch.
     *
     * Separate from the system equaliser row beside it, which is still there and
     * still opens the device's panel. The two stack rather than compete — this
     * one runs inside ExoPlayer before the sink, that one hangs off the audio
     * session after it — so someone who prefers their OEM's can leave this off
     * and lose nothing.
     */
    val equalizerEnabled = MutableStateFlow(false)

    /** Which tab is driving it. */
    val equalizerMode = MutableStateFlow(EqualizerMode.DYNAMIC)

    /** Tone pad, horizontal: warm at -5, bright at +5. */
    val equalizerToneX = MutableStateFlow(0)

    /** Tone pad, vertical: scooped at -5, mid-forward at +5. */
    val equalizerToneY = MutableStateFlow(0)

    /** Tone pad bandwidth: Broad when false, Focused when true. */
    val equalizerFocused = MutableStateFlow(false)

    /** Left/right trim, -1 hard left to +1 hard right. Applies to both tabs. */
    val equalizerBalance = MutableStateFlow(0f)

    /** The manual tab's seven gains, in decibels, low to high. */
    val equalizerBands = MutableStateFlow(EqualizerPreset.FLAT.bands)

    /**
     * Which preset the bands currently are, or [EqualizerPreset.CUSTOM].
     *
     * Derived from [equalizerBands] rather than independent of it — see
     * [setEqualizerBands] — so a slider dragged back to where a preset left it
     * makes the row say that preset's name again instead of "Custom" forever.
     */
    val equalizerPreset = MutableStateFlow(EqualizerPreset.FLAT)

    val playbackSpeed = MutableStateFlow(1.0f)

    /** Audio Effects: whether the pitch moves with the speed. */
    val playbackPitchShift = MutableStateFlow(false)

    /** Audio Effects: the reverb under the song, 0 to 100 (%). */
    val playbackReverb = MutableStateFlow(0)

    /** Audio Effects: Muffle, a low-pass, 0 (off) to 100. */
    val playbackMuffle = MutableStateFlow(0)

    /** Audio Effects: 8D, the song circling the head, 0 (off) to 100 (fastest). */
    val playbackCircle = MutableStateFlow(0)

    /**
     * Audio Effects' chain: connected, the effects carry on from song to song;
     * broken (the default), the next song starts back at normal. Stored under
     * the key the old lock used, which meant just this: a device that had the
     * lock on has the chain connected. (The lock is now per song: see [SongAudioFx].)
     */
    val playbackFxChain = MutableStateFlow(false)

    /** The effects the chain carries on to the next songs: the last saved with it connected. */
    @Volatile
    private var carriedFx = AudioFx.NORMAL

    fun carriedAudioFx(): AudioFx = carriedFx
    val themeMode = MutableStateFlow(ThemeMode.SYSTEM)
    /** The face the app is set in: a [com.music.bitchord.ui.theme.BuiltInFont] id, or an imported one's. */
    val appFont = MutableStateFlow(BuiltInFont.INTER.id)
    /** Draws the original heavy weights. */
    val appFontBold = MutableStateFlow(false)

    /** Keep playing similar music once the queue runs out. */
    val autoplay = MutableStateFlow(true)

    /** Whether the queue is held in shuffled order (Mix button). */
    val shuffleEnabled = MutableStateFlow(false)

    /** Repeat mode for the player — Off, All, or One. */
    val repeatMode = MutableStateFlow(Player.REPEAT_MODE_OFF)

    /** Put the playing track's codec, bitrate and sample rate on the player. */
    val showNerdStats = MutableStateFlow(false)

    /** Auden Connect as a whole: on a phone, talking to its linked computers; on a TV, joining the account's devices. */
    val connectEnabled = MutableStateFlow(true)

    /** Phone only, under [connectEnabled]: let playback move to, and be controlled from, the linked computers. */
    val connectPlayback = MutableStateFlow(true)

    /** Freezes the main player's mesh gradient instead of letting it drift/crossfade. */
    val reduceAnimation = MutableStateFlow(false)

    /** How much the Continuation backdrop moves: not at all, drifting, or drifting with the music. */
    val backdropMotion = MutableStateFlow(BackdropMotion.REACTIVE)

    /**
     * Whether the welcome pages (party name, then YouTube sign-in) have been
     * through. Absent rather than true for anyone updating from a build that
     * had no onboarding, so they get it once too — they have no party name yet.
     */
    val onboardingComplete = MutableStateFlow(false)

    /** Whether the one-time Diwali 2026 greeting has been seen and dismissed. */
    val diwaliGreetingShown = MutableStateFlow(false)

    /** Requests a sustained high-refresh UI. Off keeps Android's automatic policy. */
    val highPerformanceMode = MutableStateFlow(false)

    /** Preferred UI refresh rate while [highPerformanceMode] is enabled. */
    val performanceRefreshRate = MutableStateFlow(DEFAULT_PERFORMANCE_REFRESH_RATE)

    /** Stop playback when the app is swiped away from the recent apps screen. */
    val stopOnTaskRemoved = MutableStateFlow(true)

    /** Hides the volume slider on the main player, leaving the rest of the layout to reflow. */
    val hideVolumeBar = MutableStateFlow(false)

    /** Resumes playback when a Bluetooth audio device connects, unless the listener paused it on purpose. */
    val autoPlayOnBluetoothConnection = MutableStateFlow(false)

    /** Hides the drag handle at the top of the main player; dragging down still closes it. */
    val hidePlayerHandle = MutableStateFlow(false)

    /** Keeps the screen awake while the Now Playing sheet is open; the device's own timeout is left alone. */
    val keepScreenOn = MutableStateFlow(false)

    /**
     * Hides the one-line synced lyric above the scrubber on the main player. The room it
     * took is shared out among the controls, so the player is as tall as before and the
     * title stays where it was.
     */
    val hideMiniLyrics = MutableStateFlow(true)

    /** Hides the device status bar (clock, battery, notifications) while the main player is open. */
    val hideStatusBarInPlayer = MutableStateFlow(false)

    /** Hides the "Playing from" / "Played by" caption at the top of the main player. */
    val hideSongStatus = MutableStateFlow(false)

    /** Draws the Auden mark at the top of a shared lyrics card. */
    val lyricsCardLogo = MutableStateFlow(true)

    val showQueueHistory = MutableStateFlow(false)

    /** Swiping a song row plays it next instead of adding it to the end of the queue. */
    val swipeToPlayNext = MutableStateFlow(false)

    /** Swiping the cover in the main player skips to the next or previous song. */
    val swipeCoverToSkip = MutableStateFlow(true)

    /** Once a song has been suggested or played this session, AutoPlay won't offer it again. */
    val dontRepeatSuggestions = MutableStateFlow(false)

    /** Music videos play as their audio version — see [com.music.bitchord.playback.MusicOnlyPlayback]. */
    /** Replace music videos with matching addon audio when available, then YouTube Music audio. */
    val preferMusicOnly = MutableStateFlow(false)

    /** Home's Recents shelf. */
    val hideRecents = MutableStateFlow(false)

    /** Music videos come off the Home feed, along with any shelf left with nothing else on it. */
    val hideHomeVideos = MutableStateFlow(false)

    /** Home's Top Picks for You shelf. */
    val hideTopPicks = MutableStateFlow(false)

    /** Home's Find Your Mood shelf. Explore's moods are a page the listener opened, so they stay. */
    val hideHomeMoods = MutableStateFlow(false)

    /** Music videos are square wherever they show — see [com.music.bitchord.ui.components.VideoThumbnails]. */
    val squareVideoThumbnails = MutableStateFlow(false)

    /** Analyzes audio waveform/envelope to align matching playback moment between versions. */
    val smartVersionAlignment = MutableStateFlow(true)

    /** Drops haze blur (status bar, mini player, bottom fade, lyrics focus) for a solid-fill look. */
    val reduceDynamicBlur = MutableStateFlow(false)

    /** Whether the material is Solid rather than glass. Without its blur that is [reduceDynamicBlur]; with it, it is not. */
    val solidMaterial = MutableStateFlow(false)

    /** Whether what is behind the solid material shows through it, blurred. */
    val solidTransparency = MutableStateFlow(false)

    /**
     * Draws the player's glyphs and text, and the dark menus' rows, in plain white
     * over what is behind them instead of blending the artwork's colour into them.
     */
    val disableBlendEffects = MutableStateFlow(false)

    /** Whether the updater offers GitHub's pre-releases too; on by default in a beta build, which follows them. */
    val betaUpdates = MutableStateFlow('-' in com.music.bitchord.BuildConfig.VERSION_NAME)

    /**
     * How opaque the glass's film is, against the default (1 = the opacity it was designed at; the slider shows it out of 1.5, and starts at 0.6 of that, 0.9): a lower value lets more of the page
     * show through, a higher one makes the glass milkier.
     */
    val glassOpacity = MutableStateFlow(0.9f)

    /** Which of the two glasses the app is made of. */
    val glassStyle = MutableStateFlow(GlassStyle.LIQUID)

    /** Whether that glass is worked out the short way: see `leanGlass`. */
    val lightGlass = MutableStateFlow(false)

    /** Whether the material, glass or solid, takes the accent's colour. */
    val glassAccentTint = MutableStateFlow(false)

    /** Blurs unfocused lyric lines, keeping the active line sharp. */
    val lyricsBlur = MutableStateFlow(true)

    /** A DJ button in the middle of the navigation bar. */
    val showDjTab = MutableStateFlow(true)

    /**
     * The addon-server feature as a whole. Off, no addon takes part in search,
     * playback or downloads — see [com.music.bitchord.data.sources.SourceRegistry.enabledConfigs].
     * The addons' configs are kept, so switching back on restores them as they were.
     */
    val addonsEnabled = MutableStateFlow(true)

    /**
     * The DJ feature as a whole, apart from [showDjTab] (which only ever
     * governed the navigation-bar button). Off, no DJ session can start and
     * no DJ button, menu or screen is drawn — see DjSession.start's guard.
     */
    val djEnabled = MutableStateFlow(true)

    /**
     * The Flow feature as a whole, apart from [showFlowCard] (which only
     * ever hides its card): off, no mix is generated, no entry is drawn
     * and the Flow page is folded away — the DJ feature switch's shape,
     * which this mirrors on purpose.
     */
    val flowEnabled = MutableStateFlow(true)

    /** Flow's card on Home. Hiding it leaves the feature itself running. */
    val showFlowCard = MutableStateFlow(true)

    /**
     * The player's seek bar drawn as the playing track's waveform,
     * measured in the background and cached (see WaveformExtractor).
     * Off, the plain bar is drawn and no measuring happens.
     */
    val waveformSeekBar = MutableStateFlow(true)

    /**
     * Which of the settings pages' folded sections stand open, by fold key:
     * the fine settings a page keeps shut until they are asked for (see the
     * fold in SettingsSheet). Empty, every fold is shut — a fold costs one
     * row until it is opened, and is left as it was between visits.
     */
    val settingsFoldOpenKeys = MutableStateFlow<Set<String>>(emptySet())

    /**
     * Play Along's neural chord stage (from ChordPlay): the listener's opt-in
     * to the downloaded BTC chord model. Off, Play Along analyses nothing —
     * Discguise carries no built-in fallback analyzer.
     */
    val playAlongNeuralModelEnabled = MutableStateFlow(false)

    /** The playing track's measured waveform, or null while there is none. Not persisted. */
    val activeTrackWaveform = MutableStateFlow<TrackWaveform?>(null)

    /** Settings' "tidy radio songs automatically"; see [com.music.bitchord.playback.QueueAutoTidy]. */
    val queueTidyAuto = MutableStateFlow(false)

    /** The MilkDrop visualizer behind the player; off until enabled by the listener. */
    val milkDropVisualizerEnabled = MutableStateFlow(false)

    /** Offline vocal/accompaniment WAV export for device-local tracks; off until enabled. */
    val vocalSeparationEnabled = MutableStateFlow(false)

    /** Applies ReplayGain metadata to decoded local PCM when enabled. */
    val replayGainEnabled = MutableStateFlow(false)
    val replayGainAlbumMode = MutableStateFlow(false)
    val replayGainLevelingMode = MutableStateFlow(ReplayGainLevelingMode.STANDARD)
    val replayGainPreampDb = MutableStateFlow(0f)

    /** MusicBeatSP's EBU R128 normalization: LUFS figures against a chosen target. Off by default. */
    val ebuR128Enabled = MutableStateFlow(false)

    /** The EBU R128 target loudness, -23..-9 LUFS. Upstream's default is -14. */
    val ebuR128TargetLufs = MutableStateFlow(-14f)

    /** MusicBeatSP's independent volume boost, added over whatever gain a track already gets. Off by default. */
    val volumeBoostEnabled = MutableStateFlow(false)

    /** The boost's size, 0..12 dB. Upstream's default is 6. */
    val volumeBoostDb = MutableStateFlow(6f)

    /** MusicBeatSP's A-B repeat: a player control to mark A, mark B and loop between them. Off by default. */
    val abRepeatEnabled = MutableStateFlow(false)

    /** MusicBeatSP's SponsorBlock: skip community-marked segments on YouTube tracks. Off by default. */
    val sponsorBlockEnabled = MutableStateFlow(false)

    /** The SponsorBlock categories to skip; upstream's default is sponsor + self-promotion. */
    val sponsorBlockCategories = MutableStateFlow(SponsorBlockCategory.defaultSelection)

    /** MusicBeatSP's 360 surround and panorama modes. Both off by default, as upstream. */
    val surround360Enabled = MutableStateFlow(false)
    val panorama360Enabled = MutableStateFlow(false)

    /** Show a local file's embedded comment tag in its track details. Upstream's default is on. */
    val showEmbeddedComment = MutableStateFlow(true)

    /**
     * Whether the Home AI mood analysis may run over the local library.
     * The model itself is a separate, explicit download (see
     * feature/homeai/LocalHomeAi); this only gates the analysis.
     */
    val homeAnalysisEnabled = MutableStateFlow(true)

    val replayGainPreventClipping = MutableStateFlow(true)

    /** User selected, app-private FIR impulse response for the optional convolution stage. */
    val convolutionEqEnabled = MutableStateFlow(false)
    val convolutionEqImpulseName = MutableStateFlow("")

    /** Tinque's parametric EQ (independent L/R biquads): the live config and its saved presets. */
    val parametricEqConfig = MutableStateFlow(ParametricEqConfig())
    val parametricEqPresets = MutableStateFlow<List<ParametricEqPreset>>(emptyList())

    /** MusicBeatSP's mid/side stereo width stage in the sink chain: its switch and width (100 = as framed). */
    val stereoWidthEnabled = MutableStateFlow(false)

    /** MusicBeatSP's DAR PCM upsampling (UCRT FIR). Off by default; excludes DSEE HX. */
    val darPcmUpsamplingEnabled = MutableStateFlow(false)

    /** MusicBeatSP's DSEE HX (native HEQ/DSX kernel). Off by default; excludes DAR. */
    val dseeHxEnabled = MutableStateFlow(false)
    val stereoWidthPercent = MutableStateFlow(100)

    /** Advertises the phone as a local UPnP/DLNA MediaRenderer while enabled. */
    val dlnaRendererEnabled = MutableStateFlow(false)

    /** The Statistics banner at the top of the Library: off until asked for. */
    val showLibraryStats = MutableStateFlow(false)

    /** What was played lately, by where it was played from — a playlist, an album, an artist — newest first. */
    val recentSources = MutableStateFlow<List<RecentSource>>(emptyList())

    /** The Library's folder rows in the order they were left in, by id; ones not named stand after them. */
    val libraryLinkOrder = MutableStateFlow<List<String>>(emptyList())

    /** The Library's folder rows that are ticked off, by id. */
    val libraryHiddenLinks = MutableStateFlow<Set<String>>(emptySet())

    /** What the Library's grid under the sections shows; chosen from its title while the sections are edited. */
    val libraryRecentsMode = MutableStateFlow(com.music.bitchord.ui.screens.LibraryRecentsMode.RECENTS)

    /** How strong the blur on unfocused lyrics is, in percent: 75 is the strength the table in PlayerLyrics was tuned at; the default is a little under it. */
    val lyricsBlurAmount = MutableStateFlow(DEFAULT_LYRICS_BLUR_AMOUNT)

    /** The colour the app wears as its accent; see [com.music.bitchord.ui.components.AppAccent]. */
    val accentColor = MutableStateFlow(com.music.bitchord.ui.components.AccentChoice.BLUE)

    /** Positive values delay synced lyrics; negative values bring them forward. */
    val lyricsOffsetMs = MutableStateFlow(0)

    /** A small bar of the current lyric line over other apps while playing. See FloatingLyrics. */
    val floatingLyrics = MutableStateFlow(false)

    /** The floating bar lets touches through and cannot be moved. */
    val floatingLyricsLocked = MutableStateFlow(false)

    /** The floating bar's text size: [FLOATING_SMALL], [FLOATING_MEDIUM] or [FLOATING_LARGE]. */
    val floatingLyricsSize = MutableStateFlow(FLOATING_MEDIUM)

    /** How solid the floating bar's background is, in percent. */
    val floatingLyricsOpacity = MutableStateFlow(85)

    /** The floating bar cannot be dragged; tapping and holding it work as before. Unlike [floatingLyricsLocked], touches still land on it. */
    val floatingLyricsPinned = MutableStateFlow(false)

    /** The floating bar shows the next line too, smaller, under the one being sung. */
    val floatingLyricsNextLine = MutableStateFlow(false)

    /** What is drawn around the floating bar's letters: [FLOATING_EDGE_NONE], [FLOATING_EDGE_SHADOW] or [FLOATING_EDGE_OUTLINE]. */
    val floatingLyricsEdge = MutableStateFlow(FLOATING_EDGE_NONE)

    /** Moves the floating bar's lyrics on top of the player's own offset, in milliseconds; positive shows them later. */
    val floatingLyricsOffsetMs = MutableStateFlow(0)

    const val FLOATING_EDGE_NONE = "none"
    const val FLOATING_EDGE_SHADOW = "shadow"
    const val FLOATING_EDGE_OUTLINE = "outline"
    const val FLOATING_OFFSET_LIMIT_MS = 1_000

    const val FLOATING_SMALL = "small"
    const val FLOATING_MEDIUM = "medium"
    const val FLOATING_LARGE = "large"

    /**
     * Which language the lyrics translate button translates *into*.
     *
     * Blank — the default — means "whatever the app is set to", and is stored
     * as blank rather than resolved once: someone who has never touched this
     * has expressed no preference, and switching the app to Spanish should
     * carry their lyrics with it rather than leaving them on the English they
     * happened to be reading the day the setting was written.
     */
    val translationLanguage = MutableStateFlow("")

    /**
     * Plays a looping video behind the cover art on the player when one is
     * published for the track — Spotify's Canvas, Apple's motion artwork.
     *
     * Costs a video stream on top of the audio one and reaches three
     * services that have nothing to do with playback, so it stays a switch —
     * but it is the better default, and most tracks resolve to no canvas at
     * all. See [CanvasRepository][com.music.bitchord.data.canvas.CanvasRepository].
     */
    val animatedCanvas = MutableStateFlow(true)

    /**
     * Spotify's Canvas: the short vertical video that plays behind the player.
     * Split from [animatedCover][animatedCanvas], which covers the square motion
     * artwork of Apple, Tidal and the community index. Starts from whatever the
     * single switch was set to before the two were separated.
     */
    val backgroundVideo = MutableStateFlow(true)

    /** Either kind of clip allowed: what the player asks before looking one up. */
    val anyCanvas = MutableStateFlow(true)

    /**
     * Whether [animatedCanvas] is allowed to actually stream on a metered
     * connection, as distinct from the switch that turns the feature off
     * altogether.
     *
     * Off by default. A canvas clip loops for as long as its track plays,
     * and every loop past the first re-fetches the same few seconds of video
     * — see [CanvasCache][com.music.bitchord.data.canvas.CanvasCache] for why
     * that costs network at all rather than being answered from a buffer —
     * so a few-second clip behind a four-minute track on cellular is not a
     * flat video cost, it is that cost repeated dozens of times per song.
     * That is the shape of the reported 8GB day: still art costs nothing
     * here and stays up regardless of this setting.
     */
    val canvasOverCellular = MutableStateFlow(false)

    /** Automatically collapses the lower controls after Spotify Canvas settles. */
    val spotifyCanvasAutoHide = MutableStateFlow(true)

    /** Tries Spotify before Apple Music and the other animated-art providers. */
    val prioritizeSpotifyCanvas = MutableStateFlow(false)

    /**
     * Secondary artist art: a user-hosted artist-signature API used only when
     * Apple Music has no title logo. Blank URL means unconfigured and the
     * lookup is skipped entirely — there is no hosted default.
     */
    val signatureApiEnabled = MutableStateFlow(false)
    val signatureApiUrl = MutableStateFlow("")

    /**
     * Whether the player's cover is a square card or a full-bleed banner running off the top of the screen, or
     * whichever the song's cover calls for. Phones only — see the hero notes in
     * [NowPlayingScreen][com.music.bitchord.ui.player.NowPlayingScreen].
     */
    val coverMode = MutableStateFlow(CoverMode.FULL)

    /** Which of Home's local shelves are on, by [dev.auden.home.LocalShelfKind] name. All, until chosen. */
    val homeLocalShelves = MutableStateFlow(dev.auden.home.LocalShelfKind.entries.map { it.name }.toSet())

    /** How much of Home is the listener's own, 0 (all YouTube Music) to 100 (all local); see [dev.auden.home.HomeComposer]. */
    /** Whether the DJ talks between blocks; off, it still chooses and queues. */
    val djVoice = MutableStateFlow(true)

    /** What the DJ speaks and writes: "es" or "en". The device's language when it is Spanish, English otherwise, until chosen. */
    val djLanguage = MutableStateFlow(if (java.util.Locale.getDefault().language == "es") "es" else "en")

    /** Whether the DJ also says a word about a song partway through a block. */
    val djChatty = MutableStateFlow(false)

    /** Songs per DJ set, 5 to 12. */
    val djBlockSize = MutableStateFlow(8)

    val homeLocalWeight = MutableStateFlow(dev.auden.home.HomeSettings.DEFAULT_WEIGHT)
    /**
     * The album and playlist page's answer to [coverMode]: the sleeve
     * runs edge to edge off the top of the screen and dissolves into the page
     * colour, instead of sitting framed in the middle. Everything under it —
     * the page colour, title, credit and buttons — stays as it is. Off by
     * default, the framed sleeve being the page's own look.
     */
    val fullBleedDetailArtwork = MutableStateFlow(false)

    /**
     * How far the full-screen artwork is zoomed: 1 shows the artwork as
     * framed, from 0.5 (shrunk back into its ground) up to 1.5. One number for the detail page's full-bleed sleeve
     * and the player's full-screen cover; on the player it multiplies the
     * cover's own play/pause zoom rather than replacing it. The framed
     * sleeve is not full-screen and does not answer to this.
     */
    val artworkZoomScale = MutableStateFlow(1f)

    /**
     * How far the melt reaches outside a shrunk cover's edges, as a
     * fraction of the cover's short side: 0 keeps the jacket's hard
     * rectangle against the backdrop, up to a quarter of the side of
     * bleed beyond it. The jacket itself stays whole under the melt —
     * the width is spent outside it. The player's cover and a release
     * page's framed sleeve share the one number.
     */
    val artworkMeltWidth = MutableStateFlow(0.04f)

    /**
     * How hard the melt's bleed blurs as it leaves the jacket, in dp:
     * the band of the picture outside the cover is drawn blurred, so its
     * colours diffuse into the backdrop rather than stretching out. The
     * jacket itself is never blurred. 0 is an unblurred bleed.
     */
    val artworkMeltBlurDp = MutableStateFlow(0f)

    // ---- Player fine measurements and switches (screen-settings port) ----
    // Defaults are this app's shipped values, not the reference app's: where
    // the two disagreed, the shipped look wins, so adding the setting changes
    // nothing until it is touched.

    /** The player title's text size, in sp. */
    val playerTitleFontSizeSp = MutableStateFlow(20f)

    /** The player artist line's text size, in sp. */
    val playerArtistFontSizeSp = MutableStateFlow(20f)

    /** The play/pause glyph's size on the main player, in dp. 74 is the size the transport ships with. */
    val playerPlayPauseIconSizeDp = MutableStateFlow(74f)

    /** The seek bar's resting thickness, in dp (the pressed thickness follows it). */
    val playerSeekBarThicknessDp = MutableStateFlow(7)

    /** The volume bar's resting thickness, in dp (the pressed thickness follows it). */
    val playerVolumeBarThicknessDp = MutableStateFlow(6)

    /** Extra spacing worked into the bottom action row, in dp; 0 is the shipped layout. */
    val playerActionButtonSpacingDp = MutableStateFlow(0f)

    /** Extra spacing between the transport buttons, in dp; 0 keeps the shipped spread. */
    val playerTransportButtonSpacingDp = MutableStateFlow(0f)

    /** Vertical shift of the bottom action row, in dp. */
    val playerBottomActionsVerticalOffsetDp = MutableStateFlow(0)

    /** Vertical shift of the transport row, in dp. */
    val playerTransportVerticalOffsetDp = MutableStateFlow(0)

    /** Vertical shift of the seek bar, in dp. */
    val playerSeekBarVerticalOffsetDp = MutableStateFlow(0)

    /** Vertical shift of the volume bar, in dp. */
    val playerVolumeBarVerticalOffsetDp = MutableStateFlow(0)

    /** Vertical shift of the one-line lyrics strip above the seek bar, in dp. */
    val playerLyricsStripVerticalOffsetDp = MutableStateFlow(0)

    /** Scale of the bottom row's two outer glyphs (lyrics and queue). */
    val playerOuterActionControlScale = MutableStateFlow(1f)

    /** Scale of an album page's play row. 1 is this app's shipped size. */
    val albumDetailPlayButtonScale = MutableStateFlow(1f)

    /** Scale of a playlist page's play row. 1 is this app's shipped size. */
    val playlistDetailPlayButtonScale = MutableStateFlow(1f)

    /** How hard the player's full-cover backdrop is blurred, in dp; 32 matches the shipped bake. */
    val artworkBackdropBlurDp = MutableStateFlow(32f)

    /** Extra blur laid over the foot of a detail page's full-bleed sleeve, in dp; 0 is off. */
    val fullBleedArtworkBottomBlurStrengthDp = MutableStateFlow(0)

    /** Hides the artist line on the main player. */
    val hidePlayerArtist = MutableStateFlow(false)

    /** Hides the player's top strip (handle and caption) while the lyrics are up. */
    val hidePlayerHeaderDuringLyrics = MutableStateFlow(false)

    /** Hides the artist line when the artist is unknown. */
    val hideUnknownPlayerArtist = MutableStateFlow(false)

    /** Hides the lossless / hi-res badges under the seek bar. */
    val hideLosslessLabel = MutableStateFlow(false)

    /** The status bar's master switch: off hides it across the whole app. */
    val showStatusBar = MutableStateFlow(true)

    /**
     * Brings the status bar back the moment the player starts closing rather
     * than when it has gone. Off is the shipped behaviour.
     */
    val instantStatusBarOnPlayerClose = MutableStateFlow(false)

    /** Centres the player's title and artist lines when they fit. */
    val centerPlayerTrackInfo = MutableStateFlow(false)

    /** Keeps the cover at its playing size while paused, instead of letting it back 5%. */
    val keepArtworkFullSizeWhenPaused = MutableStateFlow(false)

    /** Runs the cover full-bleed while the volume bar is hidden, as though full-bleed were on. */
    val expandFullScreenArtworkWhenVolumeBarHidden = MutableStateFlow(false)

    /** A tap on the player's sleeve opens the lyrics. */
    val artworkTapOpensLyrics = MutableStateFlow(false)

    /** Opens the lyrics by itself when a track starts. */
    val autoShowLyricsOnPlayback = MutableStateFlow(false)

    /** The player's own gestures (cover swipe to skip, pulling the queue in) as one switch. */
    val playerGesturesEnabled = MutableStateFlow(true)

    /** The play/pause glyph's morph animation. */
    val playerPlayPauseAnimation = MutableStateFlow(true)

    /** The previous/next glyphs' skip animation. Off is the shipped behaviour. */
    val playerSkipAnimations = MutableStateFlow(false)

    /** The cover carousel's glide on a track change; off lands the new cover at once. */
    val playerArtworkTransition = MutableStateFlow(true)

    /** The repeat glyph drawn as the reference (Tabler) loop instead of this app's own. Off is the shipped glyph. */
    val repeatButtonUsesReferenceIcon = MutableStateFlow(false)

    /** The song-information sheet drawn frosted. */
    val frostedPlayerDetails = MutableStateFlow(true)

    /** A detail page's full-bleed sleeve drawn taller than square. */
    val largerFullBleedArtwork = MutableStateFlow(false)

    /** The song's artwork laid behind the song-information sheet. Off is the shipped plain sheet. */
    val detailsSheetArtworkBackdrop = MutableStateFlow(false)

    /** Which of the main player's controls stand. All of them is the shipped player. */
    val visiblePlayerControls = MutableStateFlow<Set<PlayerControlVis>>(PlayerControlVis.entries.toSet())

    /** Which of the song menu's principal rows are hidden. None is the shipped menu. */
    val hiddenPlayerDetailsActions = MutableStateFlow<Set<PlayerDetailsActionVis>>(emptySet())

    /**
     * What the main player stands on below the artwork.
     *
     * [PlayerTheme.DEFAULT] because that is the look people asked to have back,
     * and because the alternatives each give something up: see
     * [ArtworkMesh][com.music.bitchord.ui.player.ArtworkMesh] for what
     * [PlayerTheme.LEGACY]'s quantiser does to a cover that is nine-tenths black
     * with a red stripe (a red screen), and
     * [ArtworkMeshBackdrop][com.music.bitchord.ui.player.ArtworkMeshBackdrop] for
     * its cost (blobs that drift are a full-screen blur redrawn while they move,
     * where a mesh is drawn once per track and then composited).
     */
    val playerTheme = MutableStateFlow(PlayerTheme.DEFAULT)

    /** Restores the expanded player to the surface the listener left open. */
    val lastPlayerScreen = MutableStateFlow(LastPlayerScreen.MAIN)

    /**
     * Time-synced lyrics on the player, lit up as they are sung.
     *
     * On by default — it is most of the point of the player screen — but it
     * reaches third-party lyric databases for every track played, so it stays
     * a switch, and [lyricsSources] narrows which of them get asked.
     */
    val syncedLyrics = MutableStateFlow(true)

    /** The databases [syncedLyrics] may ask. Empty is the same as off. */
    val lyricsSources = MutableStateFlow(LyricsSource.offered.toSet())

    /** Providers whose lyrics are also kept, as extra choices, whenever a song is downloaded. */
    val lyricsDownloadExtras = MutableStateFlow<Set<LyricsSource>>(emptySet())

    /**
     * The order [lyricsSources] are asked in — see [LyricsRepository][com.music.bitchord.data.lyrics.LyricsRepository]:
     * every enabled source is asked at once, but a higher-priority one still
     * pending is never preempted by a lower one that happened to answer first.
     * Reordered from Settings, so this is a full permutation of
     * [LyricsSource.offered] rather than a subset — enabling and ordering are
     * independent choices.
     */
    val lyricsSourceOrder = MutableStateFlow<List<LyricsSource>>(LyricsSource.offered)

    /**
     * Off, the highest-priority source to answer at all is taken as the
     * lyrics, word-synced or not. On, a merely line-synced answer is held as
     * a fallback while the rest of [lyricsSourceOrder] is still checked for a
     * word-synced one — worth the extra network calls to some, not to others,
     * which is why it defaults off rather than being how [LyricsRepository]
     * always behaved.
     */
    val prioritizeSyllableSync = MutableStateFlow(false)

    /** Song key (videoId) to the provider marked as that song's favourite. See [LyricsFavorites]. */
    val lyricsFavorites = MutableStateFlow<Map<String, LyricsSource>>(emptyMap())

    /**
     * Disk budget for cached audio. [AudioCache][com.music.bitchord.playback.AudioCache] evicts past it.
     * [UNLIMITED_CACHE_LIMIT_BYTES] means no ceiling of the app's own.
     */
    val audioCacheLimitBytes = MutableStateFlow(DEFAULT_CACHE_LIMIT_BYTES)

    /**
     * Whether Library's "On device" shelf carries the Cached songs folder —
     * the YouTube and JioSaavn tracks the song cache is holding. Off by
     * default: the cache is an implementation detail most people never need
     * to look inside.
     */
    val showCacheFolder = MutableStateFlow(false)

    // ── Replay ──────────────────────────────────────────────────────────────

    /**
     * Whether Replay may work out a genre chart.
     *
     * Its own switch because it is the one part of Replay that isn't purely
     * local: everything else on that page is counted on this device and never
     * leaves it, while a genre has to be looked up by artist name — see
     * [ArtistFacts][com.music.bitchord.data.stats.ArtistFacts]. On by default,
     * since it sends a name and nothing else and the answer is what makes a
     * quarter of the page exist; off, the genre chart simply isn't drawn.
     */
    val replayGenres = MutableStateFlow(true)

    // ── Library ─────────────────────────────────────────────────────────────

    /** Hides short clips, recorder output and non-music formats from Local Music. */
    val filterNonMusicAudio = MutableStateFlow(true)

    val localMusicSort = MutableStateFlow(LocalMusicSort.TITLE_ASC)
    val downloadedMusicSort = MutableStateFlow(LocalMusicSort.TITLE_ASC)
    val localMusicViewType = MutableStateFlow(LibraryViewType.LIST)
    val downloadedMusicViewType = MutableStateFlow(LibraryViewType.LIST)

    /**
     * Which of the three kinds of song the Downloads list holds are shown: downloaded, in the cache, or on the device.
     * All of them to begin with; the list is never left with none.
     */
    /** The Downloads list's technical line (format, bitrate) and the mark of where each song came from: off until asked. */
    val downloadsTechnical = MutableStateFlow(false)
    /** Library: Local music and Cached songs are folders of their own again, and Downloads holds only what was downloaded. */
    val separateLocalFolders = MutableStateFlow(false)
    /** Library: the Songs / Artists / Albums selector (and the grid) is back on Downloads, as on the other folders. */
    val filterLocalMusic = MutableStateFlow(false)
    /** What the Downloads list shows until the listener chooses: what was downloaded and the device's own music, not the cache. */
    val DEFAULT_DOWNLOADS_SOURCES: Set<DownloadsSource> = setOf(DownloadsSource.DOWNLOADED, DownloadsSource.LOCAL)
    val downloadsSources = MutableStateFlow(DEFAULT_DOWNLOADS_SOURCES)

    /**
     * List or grid for every Library section (Playlists, Artists, Albums, Podcasts), one choice for all of them so
     * the sections look alike; a list until the listener picks the grid.
     */
    val librarySectionViewType = MutableStateFlow(LibraryViewType.LIST)
    /** Layout used by the Recents shelf on Play; compact tracks are the default. */
    val librarySort = MutableStateFlow(LibrarySort.DEFAULT)

    /**
     * Each album/playlist page's track-list order, keyed by browse id —
     * Spotify-style, every page keeps its own. A page never touched reads as
     * [SongSort.DEFAULT].
     */
    val detailSongSorts = MutableStateFlow<Map<String, SongSort>>(emptyMap())

    /**
     * Grid column counts the listener set for a surface, keyed by the
     * surface's name ("library", "detail"); a surface with no entry keeps the
     * count its width derives. Set from Settings — this app's grids have no
     * pinch to set them with.
     */
    val gridColumns = MutableStateFlow<Map<String, Int>>(emptyMap())

    /** The local library's album order. [CollectionSort.DEFAULT] is the order the Albums tab has always used. */
    val localAlbumSort = MutableStateFlow(CollectionSort.DEFAULT)

    /** The local library's artist order. [ArtistSort.DEFAULT] is by name, as the Artists tab has always stood. */
    val localArtistSort = MutableStateFlow(ArtistSort.DEFAULT)

    /** The Downloads folder's album order, kept apart from the library's. */
    val downloadedAlbumSort = MutableStateFlow(CollectionSort.DEFAULT)

    /** The Downloads folder's artist order, kept apart from the library's. */
    val downloadedArtistSort = MutableStateFlow(ArtistSort.DEFAULT)

    /** The Liked page's own order, standing in under its per-page sort's default. */
    val libraryFavoriteSongSort = MutableStateFlow(FavoriteSongSort.DEFAULT)

    /** Hides the words beside the folder page's new-playlist entry, leaving the plus. The label stands today, so this starts off. */
    val hideLibraryNewPlaylistTapLabel = MutableStateFlow(false)

    /** The new-playlist flow's card frosted, as it is today; off draws it on the plain surface. */
    val frostedLibraryNewPlaylistMenu = MutableStateFlow(true)

    /** The Library's overflow menu frosted, as it is today; off draws it on the plain slab. */
    val frostedLibraryOverflowMenu = MutableStateFlow(true)

    /** Paints a playlist card's long-press menu in the playlist's own artwork colour instead of the neutral glass. */
    val libraryGridPlaylistMenuUsesArtworkColor = MutableStateFlow(false)

    /** Stops the Library's lists at their ends instead of letting them bounce past them, as the rest of the app does. */
    val stopLibraryAtScrollBounds = MutableStateFlow(false)

    /**
     * With the Library's title unpinned, keeps it hidden from the first scroll
     * until the list is back at its very top; off, it returns as soon as the
     * list moves back up. Read only when [pinMusicLibraryTopBar] is off.
     */
    val keepMusicLibraryTopBarHiddenUntilTop = MutableStateFlow(true)

    /** Pins the Library's title over its list, as it stands today; off lets it hide on scroll. */
    val pinMusicLibraryTopBar = MutableStateFlow(true)

    /** Hides the device status bar while a playlist page is open. The master [showStatusBar] still wins. */
    val hideStatusBarInLibraryPlaylists = MutableStateFlow(false)

    /** Centres the artist page's name, as it stands today; off sets it to the left. */
    val centerArtistDetailName = MutableStateFlow(true)

    /** The artist page's round actions wear their glass rim, as they do today; off draws them plain. */
    val artistDetailActionsLiquidGlass = MutableStateFlow(true)

    /** A playlist page's buttons wear the glass rim, as every detail page's do today; off draws them plain. */
    val playlistDetailLiquidGlassButtons = MutableStateFlow(true)

    /** Heads the artist page's top section "Songs" rather than "Top songs". */
    val artistDetailMostPlayedLabelAsTracks = MutableStateFlow(false)

    /** The artist page's shuffle builds its queue album by album — albums in a shuffled order, each album's tracks in their own. */
    val shuffleArtistAlbums = MutableStateFlow(false)

    /** Hides the app's top bar while an album or playlist page is open. */
    val hideCollectionTopBar = MutableStateFlow(false)

    /** Draws a detail page's round action buttons white with black content — Play's own colours. */
    val whiteCollectionActionButtons = MutableStateFlow(false)

    /** Draws a detail page's sleeve at the artwork's own shape (fit) rather than filling its frame (crop). */
    val keepCollectionArtworkAspectRatio = MutableStateFlow(false)

    /** Draws the player's cover and the track rows' thumbnails at the artwork's own shape rather than filling their frames. */
    val keepOriginalArtworkAspectRatio = MutableStateFlow(false)

    /** Keeps a playlist page's title to one line; every other title still wraps to two, as all titles do today. */
    val playlistDetailTitleNoWrap = MutableStateFlow(false)

    /** Hides the word on a playlist page's Play pill, leaving the triangle. */
    val hidePlaylistPlayButtonLabel = MutableStateFlow(false)

    /** Paints the track menu opened from a playlist page in the page's artwork colour instead of the neutral glass. */
    val playlistTrackMenuUsesArtworkColor = MutableStateFlow(false)

    /** Paints the add-to-playlist sheet in the track's artwork colour instead of the plain background. */
    val addToPlaylistMenuUsesArtworkColor = MutableStateFlow(false)

    /** Shows each album row's own artwork instead of its track number. */
    val showCollectionSongArtwork = MutableStateFlow(false)

    /** Shows each playlist row's artwork, as today; off numbers the rows by their place instead. */
    val showPlaylistSongArtwork = MutableStateFlow(true)

    // The third flight of screen settings (mini player, navigation, lyrics,
    // queue and the rest). Every default below is the shipped behaviour, so
    // the settings arriving changes nothing until one is touched.

    /** The mini player's bar wears the playing sleeve's own colours. Off, it keeps the theme's glass. */
    val miniPlayerArtworkColor = MutableStateFlow(false)
    /** The mini player's bar wears the player's backdrop colours — the sleeve's palette read as a dark ground, as the full player's is. */
    val miniPlayerPlayerBackgroundColor = MutableStateFlow(false)
    /** A hairline stands around the mini player's sleeve. */
    val miniPlayerArtworkOutline = MutableStateFlow(false)
    /** A previous-track button stands in the mini player beside the next one. Shipped without one, so this starts off. */
    val miniPlayerPreviousButton = MutableStateFlow(false)
    /** The mini player's skip buttons are the double-arrow fast-forward/rewind pair. Shipped with the single skip glyph, so this starts off. */
    val miniPlayerUseDoubleArrowSkipButtons = MutableStateFlow(false)
    /** An upward pull on the mini player opens the full player. Shipped doing so. */
    val miniPlayerSwipeUpExpands = MutableStateFlow(true)
    /** A mini player whose artist is unknown says nothing where the artist would stand. Shipped always naming the line's artist, so this starts off. */
    val hideUnknownMiniPlayerArtist = MutableStateFlow(false)
    /** The navigation bar's glass takes the mini player's colour while a song plays. Only says anything while one of the mini player's own colour settings is on. */
    val navigationBarMatchesMiniPlayerColor = MutableStateFlow(false)
    /** The navigation bar's glass takes the player's backdrop colour while a song plays. */
    val navigationBarPlayerBackgroundColor = MutableStateFlow(false)
    /** Whether the Home tab stands in the main bar. Search cannot be hidden: the bar's fold is built on it. */
    val showHomeTab = MutableStateFlow(true)
    /** Whether the Explore tab stands in the main bar. */
    val showExploreTab = MutableStateFlow(true)
    /** Whether the Library tab stands in the main bar. */
    val showLibraryTab = MutableStateFlow(true)
    /** The main bar never folds away on scroll, the classic way. Shipped folding. */
    val classicNavBar = MutableStateFlow(false)
    /** The system navigation bar stands at the foot of the screen. Shipped standing. */
    val showNavigationBar = MutableStateFlow(true)
    /** The main bar's tabs carry no words under their glyphs. */
    val hideNavigationBarLabels = MutableStateFlow(false)
    /** The system navigation bar's glyphs are white whatever the page under them. */
    val forceWhiteNavigationBar = MutableStateFlow(false)
    /** The bottom bar is locked open: scrolling never folds it into its circle. */
    val lockBottomBarExpanded = MutableStateFlow(false)
    /** The screen stays awake while the lyrics are open. Shipped awake. */
    val keepScreenOnDuringLyrics = MutableStateFlow(true)
    /** The lyrics' type is scaled by this much. 1 is the shipped size. */
    val lyricsFontScale = MutableStateFlow(1f)
    /** How lyric lines align. LANE is the shipped behaviour: each line follows its own direction and the duet lanes. */
    val lyricsTextAlignment = MutableStateFlow(com.music.bitchord.ui.player.LyricsTextAlignment.LANE)
    /** The line saying the lyrics were saved with the download is not shown over the lyrics. */
    val hideLyricsSavedMessage = MutableStateFlow(false)
    /** The lyrics' source/status line is not shown. */
    val hideLyricsStatusText = MutableStateFlow(false)
    /** No spinner stands in the translation button while a translation is fetched. */
    val hideLyricsTranslationProgress = MutableStateFlow(false)
    /** Nothing stands in the lyric strip, or the status line, to say no lyrics were found. */
    val hideLyricsUnavailableLabel = MutableStateFlow(false)
    /** A close button stands at the head of the open lyrics, beside the status line. Shipped without one — the lyrics close the way they opened. */
    val showLyricsCloseButton = MutableStateFlow(false)
    /** Surfaces wear the liquid glass material. Shipped wearing it; off, they stand in the plain surface colour with the same rim. */
    val liquidGlass = MutableStateFlow(true)
    /** The queue panel's heading word is not shown; its count and its clear button stay. Shipped with the word standing. */
    val hideQueueLabel = MutableStateFlow(false)
    /** A music note stands where the queue's heading word would. */
    val queueHeadingMusicNoteIcon = MutableStateFlow(false)
    /** The queue's heading word is set in italic. */
    val queueHeadingItalicPlayQueue = MutableStateFlow(false)
    /** The queue's clear button is a trash glyph rather than the word. */
    val queueClearTrashIcon = MutableStateFlow(false)
    /** The Autoplay stretch of the queue — its heading, chips and tracks — is not shown. */
    val hideAutoPlayQueueSection = MutableStateFlow(false)
    /** The line under the Autoplay heading saying what it does is not shown. */
    val hideAutoPlayQueueDescription = MutableStateFlow(false)
    /** Rows in the play history carry their sleeves. Shipped carrying them. */
    val showPlayHistorySongArtwork = MutableStateFlow(true)
    /** The scrubber's right-hand time is the track's whole length rather than what is left of it. */
    val showTrackDurationInsteadOfRemaining = MutableStateFlow(false)
    /** A playlist row whose artist is unknown says nothing where the artist would stand. */
    val hideUnknownPlaylistArtist = MutableStateFlow(false)
    /** Local songs among the search results carry their sleeves. Shipped carrying them. */
    val localSearchCollectionSongArtwork = MutableStateFlow(true)
    /** A detail page's filled action buttons take the sleeve's accent rather than standing white. */
    val matchButtonAccentToArtwork = MutableStateFlow(false)
    /** How far a playlist page's palette is saturated past what its sleeve gave. */
    val playlistArtworkVibrancy = MutableStateFlow(PlaylistArtworkVibrancy.NONE)
    /** The orientation the app asks its window for. */
    val screenOrientationMode = MutableStateFlow(ScreenOrientationMode.SYSTEM)
    /** The order the three movable main tabs stand in. */
    val mainNavigationTabOrder = MutableStateFlow(MainNavigationTabOrder.HOME_EXPLORE_LIBRARY)
    /** Which of the main tabs a cold start opens on. */
    val startupTab = MutableStateFlow(StartupTab.HOME)

    /**
     * App-only tag edits for local files whose bytes could not be rewritten
     * (unsupported format, or no write access), keyed by local URI, else the
     * song's video id. Written by LocalTagWriter, applied by
     * LocalMediaRepository over the scanned rows.
     */
    val localMusicTagOverrides = MutableStateFlow<Map<String, LocalTagOverride>>(emptyMap())

    /** Empty means every MediaStore folder; otherwise this is a persisted SAF tree URI. */
    val localMusicFolderUri = MutableStateFlow("")

    // ── WebDAV ────────────────────────────────────────────────────────────

    /**
     * Remote music library over WebDAV (e.g. Nextcloud's Music folder).
     *
     * The URL and username live in plain prefs like every other setting; the
     * password is mirrored out of [AuthStore] so it stays encrypted at rest
     * and out of backup exports — see [exportPrefs]. Empty URL means
     * unconfigured, and the library simply reads as empty.
     */
    val webdavUrl = MutableStateFlow("")
    val webdavUsername = MutableStateFlow("")
    val webdavPassword = MutableStateFlow("")

    // ── SMB ───────────────────────────────────────────────────────────────

    /**
     * Remote music library on an SMB file share (a NAS, a Windows box).
     *
     * Stored like the WebDAV settings: host, share, base folder and username
     * in plain prefs, the password mirrored out of [AuthStore] so it stays
     * encrypted at rest and out of backup exports. Empty host or share means
     * unconfigured, and the library simply reads as empty.
     */
    val smbHost = MutableStateFlow("")
    val smbShare = MutableStateFlow("")
    val smbBasePath = MutableStateFlow("")
    val smbUsername = MutableStateFlow("")
    val smbPassword = MutableStateFlow("")

    /**
     * Browse ids of the playlists pinned to the top of the Library tab, in the
     * order they were pinned.
     *
     * A [List] rather than a [Set]: pin order is part of what a pin means here —
     * the whole point is a small, hand-picked front row, and a set would leave
     * that order to hash iteration. Capped at [MAX_PINNED_PLAYLISTS] by
     * [togglePinnedPlaylist], the only way this is ever written.
     */
    val pinnedPlaylists = MutableStateFlow<List<String>>(emptyList())

    /**
     * Ids of the library playlists kept up to date from their source on their own: each time the app is opened they are
     * read again and what changed there is merged in, as "Update from its source" does by hand. See
     * [dev.auden.transfer.PlaylistAutoRefresh].
     */
    val autoRefreshPlaylists = MutableStateFlow<Set<String>>(emptySet())

    /** How many playlists [pinnedPlaylists] can hold at once. */
    const val MAX_PINNED_PLAYLISTS = 6

    // ── Scrobbling ──────────────────────────────────────────────────────

    /** One release gate shared by the settings UI and the playback service. */
    val scrobblingAvailable = true

    val lastfmEnabled = MutableStateFlow(false)
    val lastfmUsername = MutableStateFlow("")
    val lastfmSessionKey = MutableStateFlow("")
    val lastfmApiKey = MutableStateFlow("")
    val lastfmSecret = MutableStateFlow("")
    val lastfmEndpoint = MutableStateFlow("")
    val lastfmScrobbleEnabled = MutableStateFlow(false)
    val lastfmNowPlaying = MutableStateFlow(false)
    val lastfmPrimaryArtistOnly = MutableStateFlow(false)
    val scrobbleMinDuration = MutableStateFlow(30)
    val scrobbleDelayPercent = MutableStateFlow(0.5f)
    val scrobbleDelaySeconds = MutableStateFlow(180)
    val listenBrainzEnabled = MutableStateFlow(false)
    val listenBrainzToken = MutableStateFlow("")
    val listenBrainzPrimaryArtistOnly = MutableStateFlow(false)
    val resonanceEnabled = MutableStateFlow(false)
    val resonanceServer = MutableStateFlow("")
    val resonanceUsername = MutableStateFlow("")
    val resonanceApiKey = MutableStateFlow("")
    val resonancePrimaryArtistOnly = MutableStateFlow(false)
    val resonanceThresholdPercent = MutableStateFlow(DEFAULT_RESONANCE_THRESHOLD_PERCENT)
    val spotifySpdcToken = MutableStateFlow("")

    /** The signed-in Spotify account's stable username, read once for Auden Connect's room; blank until then. */
    val spotifyAccountId = MutableStateFlow("")

    // ── Discord Rich Presence ───────────────────────────────────────────

    /**
     * The connected Discord account's token, mirrored out of [AuthStore] so
     * [PlaybackService][com.music.bitchord.playback.PlaybackService] can pick
     * up a login without polling for one. Empty means not connected.
     *
     * Only the mirror is here — the persisted copy is encrypted, because unlike
     * a scrobbler key this one is the account itself.
     */
    val discordToken = MutableStateFlow("")

    /**
     * Who the token belongs to, cached at login. Kept so the settings screen
     * can show the account without a round trip every time it opens, and can
     * still show it offline.
     */
    val discordUsername = MutableStateFlow("")
    val discordName = MutableStateFlow("")
    val discordAvatar = MutableStateFlow("")

    val discordRpcEnabled = MutableStateFlow(true)

    /** Put the track title on the bold profile line, in place of the artist. */
    val discordUseDetails = MutableStateFlow(false)

    /** Show measured Hi-Res, Lossless, or Dolby specs on the presence card. */
    val discordShowAudioQuality = MutableStateFlow(true)

    /** Reveals the presence-shape controls: status, activity type/name, buttons. */
    val discordAdvancedMode = MutableStateFlow(false)

    val discordStatus = MutableStateFlow("online")
    val discordActivityType = MutableStateFlow("listening")

    /** Overrides the "Listening to ___" line; empty means the app's own name. */
    val discordActivityName = MutableStateFlow("")

    val discordButton1Text = MutableStateFlow("")
    val discordButton1Visible = MutableStateFlow(true)
    val discordButton2Text = MutableStateFlow("")
    val discordButton2Visible = MutableStateFlow(true)

    /** The notice about what connecting an account actually does has been read. */
    val discordInfoDismissed = MutableStateFlow(false)

    /** Published by PlaybackService so the UI can open the system equalizer. */
    val audioSessionId = MutableStateFlow(0)

    /**
     * True only while a Automix transition that is actually *mixing* is
     * audible — one that beat-matched, cued the incoming track into its
     * arrangement, or rode a filter.
     *
     * Deliberately not "a crossfade is running". The fallback case, where
     * neither track was analysed in time and the incoming one starts from 0:00
     * under a plain equal-power fade, is exactly what this must stay dark for:
     * the whole point is that seeing it means the analysis landed and did
     * something a plain crossfade could not.
     */
    val smartMixInProgress = MutableStateFlow(false)

    /**
     * The Automix blend in flight — its progress and the beat it runs on — or
     * null between blends. Published by the crossfade controller every fade
     * tick; read it in draw, not in composition.
     */
    val smartMixBlend = MutableStateFlow<MixBlend?>(null)

    /** The Automix blend in flight laid out for the mix popup, or null between blends. */
    val smartMixView = MutableStateFlow<MixTransitionView?>(null)

    /** How far through [smartMixView]'s blend playback is, 0..1. Read it in draw. */
    val smartMixProgress = MutableStateFlow(0f)

    /**
     * The *next* Automix transition laid out for the mix popup, as the plan
     * stands right now — for a popup opened by hand from the player's menu
     * between blends. Only published while [mixViewOpen], and null whenever
     * [smartMixView] has a blend to show instead.
     */
    val smartMixPreview = MutableStateFlow<MixTransitionView?>(null)

    /** The mix popup is up. Written by the player; tells the crossfade controller someone is looking. */
    val mixViewOpen = MutableStateFlow(false)

    /**
     * True while a version switch is fetching and analysing the other cut
     * before playback actually moves. Drains into the loading bar drawn along
     * the scrubber itself — `ThinSlider.loading` — so the wait reads as work
     * in progress rather than as a player frozen on a version that is about to
     * change, and lights the toggle button's spinner through the half of the
     * switch that has nothing else showing.
     */
    val versionAlignmentInProgress = MutableStateFlow(false)

    /**
     * How much of the *upcoming* transition has been analysed, for stats for
     * nerds. Published by the crossfade controller, which is the only thing
     * that knows which two tracks the next transition is between.
     */
    val smartAnalysis = MutableStateFlow(SmartAnalysis())

    /**
     * Automix's detailed line for stats for nerds: each song's analysis while
     * it waits, then the planned mix (a loop mix's loops and tempo ramp, a
     * blend's length and stretch, or why the pair isn't beatmatched). Published
     * by the crossfade controller; null while Automix is off.
     */
    val automixDetail = MutableStateFlow<String?>(null)

    /**
     * Where on the *playing* track the next transition is planned to happen, as
     * fractions of its duration, or null when there is nothing worth drawing.
     *
     * Only published once both tracks are measured. Before that the planner is
     * still working from a fallback window that moves as evidence arrives, and
     * a marker that slides around the bar would be worse than no marker.
     */
    val smartTransitionWindow = MutableStateFlow<TransitionWindow?>(null)

    /**
     * A temporary cap on [effectiveAudioQuality], for as long as something other
     * than this phone's own speaker is playing — the BitChord watch app, whose
     * audio goes over a Bluetooth link that cannot keep up with lossless. Never
     * persisted, never shown: the listener's own settings are untouched, and
     * apply again the moment the phone takes the music back.
     */
    val streamCeilingOverride = MutableStateFlow<AudioQuality?>(null)

    /** The ceiling that applies to a stream started right now. */
    val effectiveAudioQuality: AudioQuality
        get() = ceilingFor(
            wifi = audioQualityWifi.value,
            cellular = audioQualityCellular.value,
            metered = meteredConnection.value,
            override = streamCeilingOverride.value,
        )

    /**
     * [effectiveAudioQuality] from values a caller already holds — a screen
     * that collected the four flows so it recomposes when any of them moves.
     */
    fun ceilingFor(
        wifi: AudioQuality,
        cellular: AudioQuality,
        metered: Boolean?,
        override: AudioQuality?,
    ): AudioQuality {
        val chosen = if (metered == true) cellular else wifi
        val cap = override ?: return chosen
        return if (chosen.ordinal > cap.ordinal) cap else chosen
    }

    /**
     * Whether a download may start on the connection in hand.
     *
     * A null [meteredConnection] means there is no active network, and that is
     * deliberately allowed through: a download with nothing to download over
     * fails on the network and says so, which is true, where refusing it here
     * would blame a Wi-Fi setting for an outage.
     */
    val downloadsAllowedNow: Boolean
        get() = !wifiOnlyDownloads.value || meteredConnection.value != true

    /**
     * [authStore] is the application's own, passed in rather than opened again:
     * each open of the encrypted store is a keystore round trip, and a second
     * one here was a measurable slice of cold start.
     */
    fun init(context: Context, authStore: AuthStore) {
        prefs = context.getSharedPreferences("bitchord_settings", Context.MODE_PRIVATE)
        this.authStore = authStore
        seedNewInstall(context)
        moveSecretsOutOfSettings()
        com.music.bitchord.data.spotify.LocalPlaylistStore.init(context)
        com.music.bitchord.data.YtPlaylistSync.init(context)
        com.music.bitchord.data.OfflinePlaylists.init(
            context,
            likedTitle = context.getString(com.music.bitchord.R.string.my_favorites),
        )
        com.music.bitchord.data.PlaylistLocalFiles.init(context)
        dev.auden.library.PlaylistNotes.init(context)
        readAll()
        watchConnection(context)
    }

    /**
     * Writes down the defaults that are only for someone new. A file with nothing in it is a new install: any earlier run
     * left its version and more in it, and so does a backup restored by the system. Written rather than read as a default,
     * so that nobody updating is moved to them, and so that a backup imported later brings its own look back.
     */
    private fun seedNewInstall(context: Context) {
        if (prefs.all.isNotEmpty()) return
        val editor = prefs.edit().putString(KEY_COVER_MODE, CoverMode.FOR_NEW_INSTALLS.name)
        if (DevicePreset.isFor(context)) editor.putLook(DevicePreset.recommended(context).applied(DeviceLook()))
        editor.apply()
    }

    /**
     * Re-reads every setting off disk.
     *
     * The one caller is an import ([Backup][com.music.bitchord.data.stats.Backup]),
     * which writes the whole preference file underneath these flows. Nothing
     * else in the app changes a preference without going through the setter
     * beside it, so nothing else has a reason to ask.
     *
     * Deliberately not re-registering the network callback: that watches the
     * device, not the preferences, and a second one would have both firing.
     */
    fun reload() {
        if (!this::prefs.isInitialized) return
        readAll()
    }

    fun setProxyConfig(config: ProxyConfig) {
        if (!this::prefs.isInitialized) return
        val normalized = config.normalized()
        val previous = proxyConfig
        putSecret(KEY_PROXY_PASSWORD, normalized.password)
        prefs.edit()
            .putBoolean(KEY_PROXY_ENABLED, normalized.enabled)
            .putString(KEY_PROXY_PROTOCOL, normalized.protocol.name)
            .putString(KEY_PROXY_HOST, normalized.host)
            .putInt(KEY_PROXY_PORT, normalized.port)
            .putString(KEY_PROXY_USERNAME, normalized.username)
            .apply()
        ProxyRouter.setGlobal(normalized)
        if (previous != normalized) Http.evictConnections()
        mutableProxyConfig.value = normalized
    }

    fun clearProxy() = setProxyConfig(ProxyConfig())

    /**
     * Credentials ([SECRETS]) live in [authStore]'s encrypted file, not this one: this file is in Android's
     * Auto Backup, so a scrobbler session key or the Spotify cookie kept here was copied to the cloud in plain
     * text and came back on any phone restored from it.
     *
     * Older versions kept them here, so they are moved once — and also after an Auto Backup restore from such
     * a version, which writes them back. A value already in the encrypted store wins: it is the one written since.
     */
    private fun moveSecretsOutOfSettings() {
        val stale = SECRETS.filter { prefs.contains(it) }
        if (stale.isEmpty()) return
        stale.forEach { key ->
            val value = prefs.getString(key, null)
            if (!value.isNullOrEmpty() && !authStore.hasSettingSecret(key)) {
                authStore.setSettingSecret(key, value)
            }
        }
        prefs.edit().apply { stale.forEach { remove(it) } }.apply()
    }

    private fun secret(key: String): String = authStore.settingSecret(key).orEmpty()

    private fun putSecret(key: String, value: String) = authStore.setSettingSecret(key, value)

    private fun readAll() {
        val config = ProxyConfig(
            enabled = prefs.getBoolean(KEY_PROXY_ENABLED, false),
            protocol = runCatching {
                ProxyProtocol.valueOf(prefs.getString(KEY_PROXY_PROTOCOL, null).orEmpty())
            }.getOrDefault(ProxyProtocol.HTTP),
            host = prefs.getString(KEY_PROXY_HOST, "").orEmpty(),
            port = prefs.getInt(KEY_PROXY_PORT, 0),
            username = prefs.getString(KEY_PROXY_USERNAME, "").orEmpty(),
            password = secret(KEY_PROXY_PASSWORD),
        )
        ProxyRouter.setGlobal(config)
        mutableProxyConfig.value = config
        migrateSingleQuality()
        audioQualityWifi.value = readQuality(KEY_QUALITY_WIFI)
        audioQualityCellular.value = readQuality(KEY_QUALITY_CELLULAR)
        upgradeLengthSlackSeconds.value = prefs.getInt(
            KEY_UPGRADE_LENGTH_SLACK_SECONDS,
            DEFAULT_UPGRADE_LENGTH_SLACK_SECONDS,
        ).coerceIn(MIN_UPGRADE_LENGTH_SLACK_SECONDS, MAX_UPGRADE_LENGTH_SLACK_SECONDS)
        migrateDownloadQuality()
        downloadQuality.value = readDownloadQuality()
        wifiOnlyDownloads.value = prefs.getBoolean(KEY_WIFI_ONLY_DOWNLOADS, true)
        exportDownloads.value = prefs.getBoolean(KEY_EXPORT_DOWNLOADS, false)
        downloadConcurrency.value = prefs.getInt(KEY_DOWNLOAD_CONCURRENCY, 4).coerceIn(1, 4)
        downloadTemplate.value = prefs.getString(KEY_DOWNLOAD_TEMPLATE, null)
            ?.takeIf(com.music.bitchord.download.DownloadLayout::valid)
            ?: com.music.bitchord.download.DownloadLayout.DEFAULT_TEMPLATE
        syncDownloadedPlaylists.value = prefs.getBoolean(KEY_SYNC_DOWNLOADED_PLAYLISTS, true)
        downloadCanvas.value = prefs.getBoolean(KEY_DOWNLOAD_CANVAS, false)
        ytMusicListens.value = prefs.getBoolean(KEY_YTMUSIC_LISTENS, false)
        downloadAnimatedCovers.value = prefs.getBoolean(KEY_DOWNLOAD_ANIMATED_COVERS, false)
        crossfadeSeconds.value = prefs.getInt(KEY_CROSSFADE, 0)
        smartFadeEnabled.value = prefs.getBoolean(KEY_SMART_FADE, false)
        hapticFeedbackEnabled.value = prefs.getBoolean(KEY_HAPTIC_FEEDBACK, true)
        HapticsSettings.enabled = hapticFeedbackEnabled.value
        automixTransition.value = MixChoice.entries.firstOrNull { it.name == prefs.getString(KEY_AUTOMIX_TRANSITION, null) }
            ?: MixChoice.AUTO
        automixPerformanceMode.value = runCatching {
            AutomixPerformanceMode.valueOf(
                prefs.getString(KEY_AUTOMIX_PERFORMANCE_MODE, null) ?: AutomixPerformanceMode.BALANCED.name,
            )
        }.getOrDefault(AutomixPerformanceMode.BALANCED)
        skipSilence.value = prefs.getBoolean(KEY_SKIP_SILENCE, false)
        outputPcmMode.value = runCatching {
            OutputPcmMode.valueOf(
                prefs.getString(KEY_OUTPUT_PCM_MODE, OutputPcmMode.PCM_16.name)
                    ?: OutputPcmMode.PCM_16.name,
            )
        }.getOrDefault(OutputPcmMode.PCM_16)
        preferUsbDac.value = prefs.getBoolean(KEY_PREFER_USB_DAC, false)
        bitPerfectMode.value = runCatching {
            BitPerfectMode.valueOf(prefs.getString(KEY_BIT_PERFECT_MODE, null) ?: BitPerfectMode.OFF.name)
        }.getOrDefault(BitPerfectMode.OFF)
        usbAllowFixedVolume.value = prefs.getBoolean(KEY_USB_ALLOW_FIXED_VOLUME, false)
        convertForLimitedDac.value = prefs.getBoolean(KEY_CONVERT_FOR_LIMITED_DAC, false)
        loudnessNormalization.value = prefs.getBoolean(KEY_LOUDNESS_NORMALIZATION, true)
        loudnessOffOnSpeaker.value = prefs.getBoolean(KEY_LOUDNESS_OFF_ON_SPEAKER, true)
        dolbyAtmos.value = prefs.getBoolean(KEY_DOLBY_ATMOS, true)
        directSourceStream.value = prefs.getBoolean(KEY_DIRECT_SOURCE_STREAM, false)
        youtubePremiumAudio.value = prefs.getBoolean(KEY_YOUTUBE_PREMIUM_AUDIO, false)
        lastNowPlayingAutoPostMs.value = prefs.getLong(KEY_LAST_NOW_PLAYING_AUTO_POST, 0L)
        lyricsCardLogo.value = prefs.getBoolean(KEY_LYRICS_CARD_LOGO, true)
        spatialAudio.value = prefs.getBoolean(KEY_SPATIAL_AUDIO, false)
        equalizerEnabled.value = prefs.getBoolean(KEY_EQ_ENABLED, false)
        equalizerMode.value = runCatching {
            EqualizerMode.valueOf(prefs.getString(KEY_EQ_MODE, null) ?: EqualizerMode.DYNAMIC.name)
        }.getOrDefault(EqualizerMode.DYNAMIC)
        equalizerToneX.value = prefs.getInt(KEY_EQ_TONE_X, 0).coerceIn(-EqLayout.TONE_STEPS, EqLayout.TONE_STEPS)
        equalizerToneY.value = prefs.getInt(KEY_EQ_TONE_Y, 0).coerceIn(-EqLayout.TONE_STEPS, EqLayout.TONE_STEPS)
        equalizerFocused.value = prefs.getBoolean(KEY_EQ_FOCUSED, false)
        equalizerBalance.value = prefs.getFloat(KEY_EQ_BALANCE, 0f).coerceIn(-1f, 1f)
        equalizerBands.value = readEqualizerBands()
        equalizerPreset.value = EqualizerPreset.matching(equalizerBands.value)
        playbackSpeed.value = prefs.getFloat(KEY_SPEED, 1.0f)
        playbackPitchShift.value = prefs.getBoolean(KEY_PITCH_SHIFT, false)
        playbackReverb.value = prefs.getInt(KEY_REVERB, 0).coerceIn(0, 100)
        playbackMuffle.value = prefs.getInt(KEY_MUFFLE, 0).coerceIn(0, 100)
        playbackCircle.value = prefs.getInt(KEY_CIRCLE, 0).coerceIn(0, 100)
        playbackFxChain.value = prefs.getBoolean(KEY_FX_LOCK, false)
        carriedFx = AudioFx(
            speed = playbackSpeed.value,
            pitchShift = playbackPitchShift.value,
            reverb = playbackReverb.value,
            muffle = playbackMuffle.value,
            circle = playbackCircle.value,
        )
        themeMode.value = runCatching {
            ThemeMode.valueOf(prefs.getString(KEY_THEME, null) ?: "SYSTEM")
        }.getOrDefault(ThemeMode.SYSTEM)
        // Before there were faces to choose, the setting held DEFAULT or LEGACY, the latter being the heavy weights.
        val savedFont = prefs.getString(KEY_APP_FONT, null)
        appFont.value = savedFont?.takeUnless { it == "DEFAULT" || it == "LEGACY" } ?: BuiltInFont.INTER.id
        appFontBold.value = prefs.getBoolean(KEY_APP_FONT_BOLD, savedFont == "LEGACY")
        autoplay.value = prefs.getBoolean(KEY_AUTOPLAY, true)
        shuffleEnabled.value = prefs.getBoolean(KEY_SHUFFLE_ENABLED, false)
        repeatMode.value = prefs.getInt(KEY_REPEAT_MODE, Player.REPEAT_MODE_OFF)
        showNerdStats.value = prefs.getBoolean(KEY_NERD_STATS, false)
        connectEnabled.value = prefs.getBoolean(KEY_CONNECT_ENABLED, true)
        connectPlayback.value = prefs.getBoolean(KEY_CONNECT_PLAYBACK, true)
        reduceAnimation.value = prefs.getBoolean(KEY_REDUCE_ANIMATION, false)
        // The old reactive switch answers until a motion has been picked: off was drifting, on was following.
        backdropMotion.value = runCatching {
            BackdropMotion.valueOf(prefs.getString(KEY_BACKDROP_MOTION, null).orEmpty())
        }.getOrElse {
            if (prefs.getBoolean(KEY_REACTIVE_BACKDROP, true)) BackdropMotion.REACTIVE else BackdropMotion.ANIMATED
        }
        onboardingComplete.value = prefs.getBoolean(KEY_ONBOARDING_COMPLETE, false)
        diwaliGreetingShown.value = prefs.getBoolean(KEY_DIWALI_GREETING_SHOWN, false)
        highPerformanceMode.value = prefs.getBoolean(KEY_HIGH_PERFORMANCE_MODE, false)
        performanceRefreshRate.value = normalizePerformanceRefreshRate(
            prefs.getInt(KEY_PERFORMANCE_REFRESH_RATE, DEFAULT_PERFORMANCE_REFRESH_RATE),
        )
        stopOnTaskRemoved.value = prefs.getBoolean(KEY_STOP_ON_TASK_REMOVED, true)
        hideVolumeBar.value = prefs.getBoolean(KEY_HIDE_VOLUME_BAR, false)
        autoPlayOnBluetoothConnection.value = prefs.getBoolean(KEY_AUTO_PLAY_ON_BLUETOOTH_CONNECTION, false)
        hidePlayerHandle.value = prefs.getBoolean(KEY_HIDE_PLAYER_HANDLE, false)
        keepScreenOn.value = prefs.getBoolean(KEY_KEEP_SCREEN_ON, false)
        hideMiniLyrics.value = prefs.getBoolean(KEY_HIDE_MINI_LYRICS, true)
        hideStatusBarInPlayer.value = prefs.getBoolean(KEY_HIDE_STATUS_BAR_IN_PLAYER, false)
        hideSongStatus.value = prefs.getBoolean(KEY_HIDE_SONG_STATUS, false)
        showQueueHistory.value = prefs.getBoolean(KEY_SHOW_QUEUE_HISTORY, false)
        swipeToPlayNext.value = prefs.getBoolean(KEY_SWIPE_TO_PLAY_NEXT, false)
        swipeCoverToSkip.value = prefs.getBoolean(KEY_SWIPE_COVER_TO_SKIP, true)
        dontRepeatSuggestions.value = prefs.getBoolean(KEY_DONT_REPEAT_SUGGESTIONS, false)
        preferMusicOnly.value = prefs.getBoolean(KEY_PREFER_MUSIC_ONLY, false)
        hideRecents.value = prefs.getBoolean(KEY_HIDE_RECENTS, false)
        hideHomeVideos.value = prefs.getBoolean(KEY_HIDE_HOME_VIDEOS, false)
        hideTopPicks.value = prefs.getBoolean(KEY_HIDE_TOP_PICKS, false)
        hideHomeMoods.value = prefs.getBoolean(KEY_HIDE_HOME_MOODS, false)
        squareVideoThumbnails.value = prefs.getBoolean(KEY_SQUARE_VIDEO_THUMBNAILS, false)
        VideoThumbnails.square = squareVideoThumbnails.value
        smartVersionAlignment.value = prefs.getBoolean(KEY_SMART_VERSION_ALIGNMENT, true)
        solidMaterial.value = prefs.getBoolean(KEY_REDUCE_BLUR, false)
        solidTransparency.value = prefs.getBoolean(KEY_SOLID_TRANSPARENCY, false)
        disableBlendEffects.value = prefs.getBoolean(KEY_DISABLE_BLEND_EFFECTS, false)
        glassOpacity.value = prefs.getFloat(KEY_GLASS_OPACITY, 0.9f).coerceIn(0f, 1.5f)
        glassStyle.value = prefs.getString(KEY_GLASS_STYLE, null)
            ?.let { name -> GlassStyle.entries.firstOrNull { it.name == name } } ?: GlassStyle.LIQUID
        lightGlass.value = prefs.getBoolean(KEY_LIGHT_GLASS, false)
        com.music.bitchord.ui.components.GlassChoice.style = glassStyle.value
        glassAccentTint.value = prefs.getBoolean(KEY_GLASS_ACCENT_TINT, false)
        betaUpdates.value = prefs.getBoolean(KEY_BETA_UPDATES, '-' in com.music.bitchord.BuildConfig.VERSION_NAME)
        com.music.bitchord.ui.components.GlassTint.on = glassAccentTint.value
        showDjTab.value = prefs.getBoolean(KEY_SHOW_DJ_TAB, true)
        addonsEnabled.value = prefs.getBoolean(KEY_ADDONS_ENABLED, true)
        djEnabled.value = prefs.getBoolean(KEY_DJ_ENABLED, true)
        flowEnabled.value = prefs.getBoolean(KEY_FLOW_ENABLED, true)
        showFlowCard.value = prefs.getBoolean(KEY_SHOW_FLOW_CARD, true)
        waveformSeekBar.value = prefs.getBoolean(KEY_WAVEFORM_SEEK_BAR, true)
        playAlongNeuralModelEnabled.value = prefs.getBoolean(KEY_PLAY_ALONG_NEURAL_MODEL, false)
        queueTidyAuto.value = prefs.getBoolean(KEY_QUEUE_TIDY_AUTO, false)
        // The listener's groups of one song, for the queue's tidy work; kept in
        // this file so a settings backup carries them.
        com.music.bitchord.playback.SameSongLinks.load(prefs.getString(KEY_SAME_SONG_LINKS, null))
        com.music.bitchord.playback.SameSongLinks.sink = { encoded -> prefs.edit().putString(KEY_SAME_SONG_LINKS, encoded).apply() }
        milkDropVisualizerEnabled.value = prefs.getBoolean(KEY_MILKDROP_VISUALIZER, false)
        vocalSeparationEnabled.value = prefs.getBoolean(KEY_VOCAL_SEPARATION_ENABLED, false)
        replayGainEnabled.value = prefs.getBoolean(KEY_REPLAYGAIN_ENABLED, false)
        replayGainAlbumMode.value = prefs.getBoolean(KEY_REPLAYGAIN_ALBUM_MODE, false)
        replayGainLevelingMode.value = runCatching {
            ReplayGainLevelingMode.valueOf(
                prefs.getString(KEY_REPLAYGAIN_LEVELING_MODE, ReplayGainLevelingMode.STANDARD.name)
                    ?: ReplayGainLevelingMode.STANDARD.name,
            )
        }.getOrDefault(ReplayGainLevelingMode.STANDARD)
        replayGainPreampDb.value = prefs.getFloat(KEY_REPLAYGAIN_PREAMP_DB, 0f).coerceIn(-12f, 12f)
        ebuR128Enabled.value = prefs.getBoolean(KEY_EBU_R128_ENABLED, false)
        ebuR128TargetLufs.value = prefs.getFloat(KEY_EBU_R128_TARGET_LUFS, -14f).coerceIn(-23f, -9f)
        volumeBoostEnabled.value = prefs.getBoolean(KEY_VOLUME_BOOST_ENABLED, false)
        volumeBoostDb.value = prefs.getFloat(KEY_VOLUME_BOOST_DB, 6f).coerceIn(0f, 12f)
        abRepeatEnabled.value = prefs.getBoolean(KEY_AB_REPEAT_ENABLED, false)
        sponsorBlockEnabled.value = prefs.getBoolean(KEY_SPONSOR_BLOCK_ENABLED, false)
        showEmbeddedComment.value = prefs.getBoolean(KEY_SHOW_EMBEDDED_COMMENT, true)
        surround360Enabled.value = prefs.getBoolean(KEY_SURROUND_360, false)
        panorama360Enabled.value = prefs.getBoolean(KEY_PANORAMA_360, false)
        homeAnalysisEnabled.value = prefs.getBoolean(KEY_HOME_ANALYSIS_ENABLED, true)
        sponsorBlockCategories.value = prefs.getStringSet(KEY_SPONSOR_BLOCK_CATEGORIES, null)
            ?.filterTo(linkedSetOf()) { it in SponsorBlockCategory.apiValues }
            ?: SponsorBlockCategory.defaultSelection.also { defaults ->
                prefs.edit().putStringSet(KEY_SPONSOR_BLOCK_CATEGORIES, defaults.toMutableSet()).apply()
            }
        replayGainPreventClipping.value = prefs.getBoolean(KEY_REPLAYGAIN_PREVENT_CLIPPING, true)
        convolutionEqEnabled.value = prefs.getBoolean(KEY_CONVOLUTION_EQ_ENABLED, false)
        convolutionEqImpulseName.value = prefs.getString(KEY_CONVOLUTION_EQ_IMPULSE_NAME, "").orEmpty()
        parametricEqConfig.value = ParametricEqConfig.fromJsonString(
            prefs.getString(KEY_PARAMETRIC_EQ_CONFIG_JSON, null),
        ) ?: ParametricEqConfig()
        parametricEqPresets.value = ParametricEqPreset.decodeList(
            prefs.getString(KEY_PARAMETRIC_EQ_PRESETS_JSON, null),
        )
        stereoWidthEnabled.value = prefs.getBoolean(KEY_STEREO_WIDTH_ENABLED, false)
        val requestedDar = prefs.getBoolean(KEY_DAR_PCM_UPSAMPLING_ENABLED, false)
        darPcmUpsamplingEnabled.value = requestedDar
        dseeHxEnabled.value = prefs.getBoolean(KEY_DSEE_HX_ENABLED, false) && !requestedDar
        stereoWidthPercent.value = prefs.getInt(KEY_STEREO_WIDTH_PERCENT, 100).coerceIn(0, 200)
        dlnaRendererEnabled.value = prefs.getBoolean(KEY_DLNA_RENDERER_ENABLED, false)
        showLibraryStats.value = prefs.getBoolean(KEY_SHOW_LIBRARY_STATS, false)
        recentSources.value = runCatching {
            val array = org.json.JSONArray(prefs.getString(KEY_RECENT_SOURCES, "[]"))
            (0 until array.length()).mapNotNull { i ->
                val o = array.getJSONObject(i)
                val id = o.optString("id").takeIf { it.isNotBlank() } ?: return@mapNotNull null
                // The device-music and cache folders are gone from the Library (Downloads holds them) unless they were asked back.
                if ((id == "local:all" || id == "local:cache") && !separateLocalFolders.value) return@mapNotNull null
                RecentSource(id, o.optString("title"), o.optString("thumb").takeIf { it.isNotBlank() }, o.optLong("at", 0L))
            }
        }.getOrDefault(emptyList())
        libraryLinkOrder.value = prefs.getString(KEY_LIBRARY_LINK_ORDER, null)?.split(",")?.filter { it.isNotBlank() }.orEmpty()
        libraryHiddenLinks.value = prefs.getString(KEY_LIBRARY_HIDDEN_LINKS, null)?.split(",")?.filter { it.isNotBlank() }?.toSet().orEmpty()
        libraryRecentsMode.value = com.music.bitchord.ui.screens.LibraryRecentsMode.entries
            .firstOrNull { it.name == prefs.getString(KEY_LIBRARY_RECENTS_MODE, null) }
            ?: com.music.bitchord.ui.screens.LibraryRecentsMode.RECENTS
        lyricsBlur.value = prefs.getBoolean(KEY_LYRICS_BLUR, true)
        lyricsBlurAmount.value = prefs.getInt(KEY_LYRICS_BLUR_AMOUNT, DEFAULT_LYRICS_BLUR_AMOUNT).coerceIn(0, 100)
        accentColor.value = com.music.bitchord.ui.components.AccentChoice.fromKey(prefs.getString(KEY_ACCENT_COLOR, null))
        com.music.bitchord.ui.components.AppAccent.set(accentColor.value)
        com.music.bitchord.ui.components.GlassTint.accent = accentColor.value
        lyricsOffsetMs.value = prefs.getInt(KEY_LYRICS_OFFSET_MS, 0)
            .coerceIn(MIN_LYRICS_OFFSET_MS, MAX_LYRICS_OFFSET_MS)
        floatingLyrics.value = prefs.getBoolean(KEY_FLOATING_LYRICS, false)
        floatingLyricsLocked.value = prefs.getBoolean(KEY_FLOATING_LYRICS_LOCKED, false)
        floatingLyricsSize.value = prefs.getString(KEY_FLOATING_LYRICS_SIZE, null) ?: FLOATING_MEDIUM
        floatingLyricsOpacity.value = prefs.getInt(KEY_FLOATING_LYRICS_OPACITY, 85)
        floatingLyricsPinned.value = prefs.getBoolean(KEY_FLOATING_LYRICS_PINNED, false)
        floatingLyricsNextLine.value = prefs.getBoolean(KEY_FLOATING_LYRICS_NEXT_LINE, false)
        floatingLyricsEdge.value = prefs.getString(KEY_FLOATING_LYRICS_EDGE, null)
            ?.takeIf { it == FLOATING_EDGE_NONE || it == FLOATING_EDGE_SHADOW || it == FLOATING_EDGE_OUTLINE }
            ?: FLOATING_EDGE_NONE
        floatingLyricsOffsetMs.value = prefs.getInt(KEY_FLOATING_LYRICS_OFFSET, 0)
            .coerceIn(-FLOATING_OFFSET_LIMIT_MS, FLOATING_OFFSET_LIMIT_MS)
        translationLanguage.value = prefs.getString(KEY_TRANSLATION_LANGUAGE, "").orEmpty()
        if (highPerformanceMode.value) {
            reduceAnimation.value = false
            solidMaterial.value = false
        }
        applyMaterial()
        animatedCanvas.value = prefs.getBoolean(KEY_ANIMATED_CANVAS, true)
        backgroundVideo.value = prefs.getBoolean(KEY_BACKGROUND_VIDEO, animatedCanvas.value)
        anyCanvas.value = animatedCanvas.value || backgroundVideo.value
        canvasOverCellular.value = prefs.getBoolean(KEY_CANVAS_OVER_CELLULAR, false)
        spotifyCanvasAutoHide.value = prefs.getBoolean(KEY_SPOTIFY_CANVAS_AUTO_HIDE, true)
        prioritizeSpotifyCanvas.value = prefs.getBoolean(KEY_PRIORITIZE_SPOTIFY_CANVAS, false)
        signatureApiEnabled.value = prefs.getBoolean(KEY_SIGNATURE_API_ENABLED, false)
        signatureApiUrl.value = normalizeSignatureApiUrl(prefs.getString(KEY_SIGNATURE_API_URL, "").orEmpty())
        // The old full-screen switch answers until a mode has been picked.
        coverMode.value = CoverMode.of(prefs.getString(KEY_COVER_MODE, null), prefs.getBoolean(KEY_FULL_BLEED_ARTWORK, true))
        homeLocalShelves.value = prefs.getStringSet(KEY_HOME_LOCAL_SHELVES, null)?.toSet()
            ?: dev.auden.home.LocalShelfKind.entries.map { it.name }.toSet()
        djVoice.value = prefs.getBoolean(KEY_DJ_VOICE, true)
        djChatty.value = prefs.getBoolean(KEY_DJ_CHATTY, false)
        djLanguage.value = prefs.getString(KEY_DJ_LANGUAGE, null)?.takeIf { it == "es" || it == "en" } ?: djLanguage.value
        djBlockSize.value = prefs.getInt(KEY_DJ_BLOCK_SIZE, 8).coerceIn(5, 12)
        homeLocalWeight.value = prefs.getInt(KEY_HOME_LOCAL_WEIGHT, dev.auden.home.HomeSettings.DEFAULT_WEIGHT).coerceIn(0, 100)
        fullBleedDetailArtwork.value = prefs.getBoolean(KEY_FULL_BLEED_DETAIL_ARTWORK, false)
        artworkZoomScale.value = prefs.getFloat(KEY_ARTWORK_ZOOM_SCALE, 1f).coerceIn(0.5f, 1.5f)
        artworkMeltWidth.value = prefs.getFloat(KEY_ARTWORK_MELT_WIDTH, 0.04f).coerceIn(0f, 0.25f)
        artworkMeltBlurDp.value = prefs.getFloat(KEY_ARTWORK_MELT_BLUR, 0f).coerceIn(0f, 32f)
        playerTitleFontSizeSp.value = prefs.getFloat(KEY_PLAYER_TITLE_FONT_SIZE, 20f).coerceIn(12f, 36f)
        playerArtistFontSizeSp.value = prefs.getFloat(KEY_PLAYER_ARTIST_FONT_SIZE, 20f).coerceIn(12f, 36f)
        playerPlayPauseIconSizeDp.value = prefs.getFloat(KEY_PLAYER_PLAY_PAUSE_ICON_SIZE, 74f).coerceIn(40f, 78f)
        playerSeekBarThicknessDp.value = prefs.getInt(KEY_PLAYER_SEEK_BAR_THICKNESS, 7).coerceIn(2, 14)
        playerVolumeBarThicknessDp.value = prefs.getInt(KEY_PLAYER_VOLUME_BAR_THICKNESS, 6).coerceIn(2, 14)
        playerActionButtonSpacingDp.value = prefs.getFloat(KEY_PLAYER_ACTION_BUTTON_SPACING, 0f).coerceIn(0f, 160f)
        playerTransportButtonSpacingDp.value = prefs.getFloat(KEY_PLAYER_TRANSPORT_BUTTON_SPACING, 0f).coerceIn(0f, 160f)
        playerBottomActionsVerticalOffsetDp.value = prefs.getInt(KEY_PLAYER_BOTTOM_ACTIONS_VERTICAL_OFFSET, 0).coerceIn(-160, 160)
        playerTransportVerticalOffsetDp.value = prefs.getInt(KEY_PLAYER_TRANSPORT_VERTICAL_OFFSET, 0).coerceIn(-160, 160)
        playerSeekBarVerticalOffsetDp.value = prefs.getInt(KEY_PLAYER_SEEK_BAR_VERTICAL_OFFSET, 0).coerceIn(-160, 160)
        playerVolumeBarVerticalOffsetDp.value = prefs.getInt(KEY_PLAYER_VOLUME_BAR_VERTICAL_OFFSET, 0).coerceIn(-96, 16)
        playerLyricsStripVerticalOffsetDp.value = prefs.getInt(KEY_PLAYER_LYRICS_STRIP_VERTICAL_OFFSET, 0).coerceIn(-80, 80)
        playerOuterActionControlScale.value = prefs.getFloat(KEY_PLAYER_OUTER_ACTION_CONTROL_SCALE, 1f).coerceIn(0.5f, 1.6f)
        albumDetailPlayButtonScale.value = prefs.getFloat(KEY_ALBUM_DETAIL_PLAY_BUTTON_SCALE, 1f).coerceIn(0.9f, 1.7f)
        playlistDetailPlayButtonScale.value = prefs.getFloat(KEY_PLAYLIST_DETAIL_PLAY_BUTTON_SCALE, 1f).coerceIn(0.9f, 1.7f)
        artworkBackdropBlurDp.value = prefs.getFloat(KEY_ARTWORK_BACKDROP_BLUR, 32f).coerceIn(0f, 128f)
        fullBleedArtworkBottomBlurStrengthDp.value = prefs.getInt(KEY_FULL_BLEED_ARTWORK_BOTTOM_BLUR, 0).coerceIn(0, 200)
        hidePlayerArtist.value = prefs.getBoolean(KEY_HIDE_PLAYER_ARTIST, false)
        hidePlayerHeaderDuringLyrics.value = prefs.getBoolean(KEY_HIDE_PLAYER_HEADER_DURING_LYRICS, false)
        hideUnknownPlayerArtist.value = prefs.getBoolean(KEY_HIDE_UNKNOWN_PLAYER_ARTIST, false)
        hideLosslessLabel.value = prefs.getBoolean(KEY_HIDE_LOSSLESS_LABEL, false)
        showStatusBar.value = prefs.getBoolean(KEY_SHOW_STATUS_BAR, true)
        instantStatusBarOnPlayerClose.value = prefs.getBoolean(KEY_INSTANT_STATUS_BAR_ON_PLAYER_CLOSE, false)
        centerPlayerTrackInfo.value = prefs.getBoolean(KEY_CENTER_PLAYER_TRACK_INFO, false)
        keepArtworkFullSizeWhenPaused.value = prefs.getBoolean(KEY_KEEP_ARTWORK_FULL_SIZE_WHEN_PAUSED, false)
        expandFullScreenArtworkWhenVolumeBarHidden.value = prefs.getBoolean(KEY_EXPAND_FULL_SCREEN_ARTWORK_WHEN_VOLUME_BAR_HIDDEN, false)
        artworkTapOpensLyrics.value = prefs.getBoolean(KEY_ARTWORK_TAP_OPENS_LYRICS, false)
        autoShowLyricsOnPlayback.value = prefs.getBoolean(KEY_AUTO_SHOW_LYRICS_ON_PLAYBACK, false)
        playerGesturesEnabled.value = prefs.getBoolean(KEY_PLAYER_GESTURES_ENABLED, true)
        playerPlayPauseAnimation.value = prefs.getBoolean(KEY_PLAYER_PLAY_PAUSE_ANIMATION, true)
        playerSkipAnimations.value = prefs.getBoolean(KEY_PLAYER_SKIP_ANIMATIONS, false)
        playerArtworkTransition.value = prefs.getBoolean(KEY_PLAYER_ARTWORK_TRANSITION, true)
        repeatButtonUsesReferenceIcon.value = prefs.getBoolean(KEY_REPEAT_BUTTON_USES_REFERENCE_ICON, false)
        frostedPlayerDetails.value = prefs.getBoolean(KEY_FROSTED_PLAYER_DETAILS, true)
        largerFullBleedArtwork.value = prefs.getBoolean(KEY_LARGER_FULL_BLEED_ARTWORK, false)
        detailsSheetArtworkBackdrop.value = prefs.getBoolean(KEY_DETAILS_SHEET_ARTWORK_BACKDROP, false)
        visiblePlayerControls.value = prefs.getStringSet(KEY_VISIBLE_PLAYER_CONTROLS, null)
            ?.mapNotNull { runCatching { PlayerControlVis.valueOf(it) }.getOrNull() }
            ?.toSet()
            ?.takeIf { it.isNotEmpty() }
            ?: PlayerControlVis.entries.toSet()
        hiddenPlayerDetailsActions.value = prefs.getStringSet(KEY_HIDDEN_PLAYER_DETAILS_ACTIONS, null)
            ?.mapNotNull { runCatching { PlayerDetailsActionVis.valueOf(it) }.getOrNull() }
            ?.toSet()
            ?: emptySet()
        settingsFoldOpenKeys.value = prefs.getStringSet(KEY_SETTINGS_FOLD_OPEN_KEYS, null)?.toSet() ?: emptySet()
        // The old legacy mesh switch answers until a theme has been picked.
        playerTheme.value = runCatching {
            PlayerTheme.valueOf(prefs.getString(KEY_PLAYER_THEME, null).orEmpty())
        }.getOrElse {
            if (prefs.getBoolean(KEY_LEGACY_MESH_GRADIENT, false)) PlayerTheme.LEGACY else PlayerTheme.DEFAULT
        }
        lastPlayerScreen.value = runCatching {
            LastPlayerScreen.valueOf(
                prefs.getString(KEY_LAST_PLAYER_SCREEN, null) ?: LastPlayerScreen.MAIN.name,
            )
        }.getOrDefault(LastPlayerScreen.MAIN)
        syncedLyrics.value = prefs.getBoolean(KEY_SYNCED_LYRICS, true)
        lyricsSources.value = readLyricsSources()
        lyricsDownloadExtras.value = (prefs.getString(KEY_LYRICS_DOWNLOAD_EXTRAS, null) ?: "")
            .split(',').mapNotNull { name -> LyricsSource.entries.firstOrNull { it.name == name } }.toSet()
        lyricsSourceOrder.value = readLyricsSourceOrder()
        lyricsFavorites.value = LyricsFavorites.decode(prefs.getString(KEY_LYRICS_FAVORITES, null))
        prioritizeSyllableSync.value = prefs.getBoolean(KEY_PRIORITIZE_SYLLABLE_SYNC, false)
        audioCacheLimitBytes.value = clampCacheLimit(prefs.getLong(KEY_CACHE_LIMIT, DEFAULT_CACHE_LIMIT_BYTES))
        showCacheFolder.value = prefs.getBoolean(KEY_SHOW_CACHE_FOLDER, false)
        lastfmEnabled.value = prefs.getBoolean(KEY_LASTFM_ENABLED, false)
        lastfmUsername.value = prefs.getString(KEY_LASTFM_USERNAME, "").orEmpty()
        lastfmSessionKey.value = secret(KEY_LASTFM_SESSION_KEY)
        lastfmApiKey.value = secret(KEY_LASTFM_API_KEY).ifBlank { BuildConfig.LASTFM_API_KEY }
        lastfmSecret.value = secret(KEY_LASTFM_SECRET).ifBlank { BuildConfig.LASTFM_SECRET }
        lastfmEndpoint.value = prefs.getString(KEY_LASTFM_ENDPOINT, "").orEmpty()
        lastfmScrobbleEnabled.value = prefs.getBoolean(KEY_LASTFM_SCROBBLE_ENABLED, false)
        lastfmNowPlaying.value = prefs.getBoolean(KEY_LASTFM_NOW_PLAYING, false) && lastfmScrobbleEnabled.value
        lastfmPrimaryArtistOnly.value = prefs.getBoolean(KEY_LASTFM_PRIMARY_ARTIST_ONLY, false)
        scrobbleMinDuration.value = prefs.getInt(KEY_SCROBBLE_MIN_DURATION, 30)
        scrobbleDelayPercent.value = prefs.getFloat(KEY_SCROBBLE_DELAY_PERCENT, 0.5f)
        scrobbleDelaySeconds.value = prefs.getInt(KEY_SCROBBLE_DELAY_SECONDS, 180)
        listenBrainzEnabled.value = prefs.getBoolean(KEY_LISTENBRAINZ_ENABLED, false)
        listenBrainzToken.value = secret(KEY_LISTENBRAINZ_TOKEN)
        listenBrainzPrimaryArtistOnly.value = prefs.getBoolean(KEY_LISTENBRAINZ_PRIMARY_ARTIST_ONLY, false)
        resonanceEnabled.value = prefs.getBoolean(KEY_RESONANCE_ENABLED, false)
        resonanceServer.value = prefs.getString(KEY_RESONANCE_SERVER, "").orEmpty()
        resonanceUsername.value = prefs.getString(KEY_RESONANCE_USERNAME, "").orEmpty()
        resonanceApiKey.value = secret(KEY_RESONANCE_API_KEY)
        resonancePrimaryArtistOnly.value = prefs.getBoolean(KEY_RESONANCE_PRIMARY_ARTIST_ONLY, false)
        resonanceThresholdPercent.value = prefs.getInt(
            KEY_RESONANCE_THRESHOLD_PERCENT,
            DEFAULT_RESONANCE_THRESHOLD_PERCENT,
        ).coerceIn(MIN_RESONANCE_THRESHOLD_PERCENT, MAX_RESONANCE_THRESHOLD_PERCENT)
        spotifySpdcToken.value = secret(KEY_SPOTIFY_SPDC_TOKEN)
        spotifyAccountId.value = prefs.getString(KEY_SPOTIFY_ACCOUNT_ID, "").orEmpty()
        replayGenres.value = prefs.getBoolean(KEY_REPLAY_GENRES, true)
        filterNonMusicAudio.value = prefs.getBoolean(KEY_FILTER_NON_MUSIC_AUDIO, true)
        localMusicSort.value = readLocalMusicSort(KEY_LOCAL_MUSIC_SORT)
        downloadedMusicSort.value = readLocalMusicSort(KEY_DOWNLOADED_MUSIC_SORT)
        localMusicViewType.value = readLibraryViewType(KEY_LOCAL_MUSIC_VIEW_TYPE)
        downloadedMusicViewType.value = readLibraryViewType(KEY_DOWNLOADED_MUSIC_VIEW_TYPE)
        downloadsTechnical.value = prefs.getBoolean(KEY_DOWNLOADS_TECHNICAL, false)
        separateLocalFolders.value = prefs.getBoolean(KEY_SEPARATE_LOCAL_FOLDERS, false)
        filterLocalMusic.value = prefs.getBoolean(KEY_FILTER_LOCAL_MUSIC, false)
        downloadsSources.value = prefs.getString(KEY_DOWNLOADS_SOURCES, null)
            ?.split(",")?.mapNotNull { name -> DownloadsSource.entries.firstOrNull { it.name == name } }?.toSet()
            ?.takeIf { it.isNotEmpty() } ?: DEFAULT_DOWNLOADS_SOURCES
        librarySectionViewType.value = readLibraryViewType(KEY_LIBRARY_SECTION_VIEW_TYPE)
        librarySort.value = prefs.getString(KEY_LIBRARY_SORT, null)
            ?.let { saved -> LibrarySort.entries.firstOrNull { it.name == saved } }
            ?: LibrarySort.DEFAULT
        detailSongSorts.value = readDetailSongSorts()
        gridColumns.value = readGridColumns()
        localAlbumSort.value = prefs.getString(KEY_LOCAL_ALBUM_SORT, null)
            ?.let { saved -> CollectionSort.entries.firstOrNull { it.name == saved } }
            ?: CollectionSort.DEFAULT
        localArtistSort.value = prefs.getString(KEY_LOCAL_ARTIST_SORT, null)
            ?.let { saved -> ArtistSort.entries.firstOrNull { it.name == saved } }
            ?: ArtistSort.DEFAULT
        downloadedAlbumSort.value = prefs.getString(KEY_DOWNLOADED_ALBUM_SORT, null)
            ?.let { saved -> CollectionSort.entries.firstOrNull { it.name == saved } }
            ?: CollectionSort.DEFAULT
        downloadedArtistSort.value = prefs.getString(KEY_DOWNLOADED_ARTIST_SORT, null)
            ?.let { saved -> ArtistSort.entries.firstOrNull { it.name == saved } }
            ?: ArtistSort.DEFAULT
        libraryFavoriteSongSort.value = prefs.getString(KEY_LIBRARY_FAVORITE_SONG_SORT, null)
            ?.let { saved -> FavoriteSongSort.entries.firstOrNull { it.name == saved } }
            ?: FavoriteSongSort.DEFAULT
        hideLibraryNewPlaylistTapLabel.value = prefs.getBoolean(KEY_HIDE_LIBRARY_NEW_PLAYLIST_TAP_LABEL, false)
        frostedLibraryNewPlaylistMenu.value = prefs.getBoolean(KEY_FROSTED_LIBRARY_NEW_PLAYLIST_MENU, true)
        frostedLibraryOverflowMenu.value = prefs.getBoolean(KEY_FROSTED_LIBRARY_OVERFLOW_MENU, true)
        libraryGridPlaylistMenuUsesArtworkColor.value = prefs.getBoolean(KEY_LIBRARY_GRID_PLAYLIST_MENU_ARTWORK_COLOR, false)
        stopLibraryAtScrollBounds.value = prefs.getBoolean(KEY_STOP_LIBRARY_AT_SCROLL_BOUNDS, false)
        keepMusicLibraryTopBarHiddenUntilTop.value = prefs.getBoolean(KEY_KEEP_MUSIC_LIBRARY_TOP_BAR_HIDDEN_UNTIL_TOP, true)
        pinMusicLibraryTopBar.value = prefs.getBoolean(KEY_PIN_MUSIC_LIBRARY_TOP_BAR, true)
        hideStatusBarInLibraryPlaylists.value = prefs.getBoolean(KEY_HIDE_STATUS_BAR_IN_LIBRARY_PLAYLISTS, false)
        centerArtistDetailName.value = prefs.getBoolean(KEY_CENTER_ARTIST_DETAIL_NAME, true)
        artistDetailActionsLiquidGlass.value = prefs.getBoolean(KEY_ARTIST_DETAIL_ACTIONS_LIQUID_GLASS, true)
        playlistDetailLiquidGlassButtons.value = prefs.getBoolean(KEY_PLAYLIST_DETAIL_LIQUID_GLASS_BUTTONS, true)
        artistDetailMostPlayedLabelAsTracks.value = prefs.getBoolean(KEY_ARTIST_DETAIL_MOST_PLAYED_LABEL_AS_TRACKS, false)
        shuffleArtistAlbums.value = prefs.getBoolean(KEY_SHUFFLE_ARTIST_ALBUMS, false)
        hideCollectionTopBar.value = prefs.getBoolean(KEY_HIDE_COLLECTION_TOP_BAR, false)
        whiteCollectionActionButtons.value = prefs.getBoolean(KEY_WHITE_COLLECTION_ACTION_BUTTONS, false)
        keepCollectionArtworkAspectRatio.value = prefs.getBoolean(KEY_KEEP_COLLECTION_ARTWORK_ASPECT_RATIO, false)
        keepOriginalArtworkAspectRatio.value = prefs.getBoolean(KEY_KEEP_ORIGINAL_ARTWORK_ASPECT_RATIO, false)
        playlistDetailTitleNoWrap.value = prefs.getBoolean(KEY_PLAYLIST_DETAIL_TITLE_NO_WRAP, false)
        hidePlaylistPlayButtonLabel.value = prefs.getBoolean(KEY_HIDE_PLAYLIST_PLAY_BUTTON_LABEL, false)
        playlistTrackMenuUsesArtworkColor.value = prefs.getBoolean(KEY_PLAYLIST_TRACK_MENU_ARTWORK_COLOR, false)
        addToPlaylistMenuUsesArtworkColor.value = prefs.getBoolean(KEY_ADD_TO_PLAYLIST_MENU_ARTWORK_COLOR, false)
        showCollectionSongArtwork.value = prefs.getBoolean(KEY_SHOW_COLLECTION_SONG_ARTWORK, false)
        showPlaylistSongArtwork.value = prefs.getBoolean(KEY_SHOW_PLAYLIST_SONG_ARTWORK, true)
        miniPlayerArtworkColor.value = prefs.getBoolean(KEY_MINI_PLAYER_ARTWORK_COLOR, false)
        miniPlayerPlayerBackgroundColor.value = prefs.getBoolean(KEY_MINI_PLAYER_PLAYER_BACKGROUND_COLOR, false)
        miniPlayerArtworkOutline.value = prefs.getBoolean(KEY_MINI_PLAYER_ARTWORK_OUTLINE, false)
        miniPlayerPreviousButton.value = prefs.getBoolean(KEY_MINI_PLAYER_PREVIOUS_BUTTON, false)
        miniPlayerUseDoubleArrowSkipButtons.value = prefs.getBoolean(KEY_MINI_PLAYER_DOUBLE_ARROW_SKIP, false)
        miniPlayerSwipeUpExpands.value = prefs.getBoolean(KEY_MINI_PLAYER_SWIPE_UP_EXPANDS, true)
        hideUnknownMiniPlayerArtist.value = prefs.getBoolean(KEY_HIDE_UNKNOWN_MINI_PLAYER_ARTIST, false)
        navigationBarMatchesMiniPlayerColor.value = prefs.getBoolean(KEY_NAV_BAR_MATCHES_MINI_PLAYER_COLOR, false)
        navigationBarPlayerBackgroundColor.value = prefs.getBoolean(KEY_NAV_BAR_PLAYER_BACKGROUND_COLOR, false)
        showHomeTab.value = prefs.getBoolean(KEY_SHOW_HOME_TAB, true)
        showExploreTab.value = prefs.getBoolean(KEY_SHOW_EXPLORE_TAB, true)
        showLibraryTab.value = prefs.getBoolean(KEY_SHOW_LIBRARY_TAB, true)
        classicNavBar.value = prefs.getBoolean(KEY_CLASSIC_NAV_BAR, false)
        showNavigationBar.value = prefs.getBoolean(KEY_SHOW_NAVIGATION_BAR, true)
        hideNavigationBarLabels.value = prefs.getBoolean(KEY_HIDE_NAVIGATION_BAR_LABELS, false)
        forceWhiteNavigationBar.value = prefs.getBoolean(KEY_FORCE_WHITE_NAVIGATION_BAR, false)
        lockBottomBarExpanded.value = prefs.getBoolean(KEY_LOCK_BOTTOM_BAR_EXPANDED, false)
        keepScreenOnDuringLyrics.value = prefs.getBoolean(KEY_KEEP_SCREEN_ON_DURING_LYRICS, true)
        lyricsFontScale.value = prefs.getFloat(KEY_LYRICS_FONT_SCALE, 1f).coerceIn(0.5f, 2f)
        lyricsTextAlignment.value = runCatching {
            com.music.bitchord.ui.player.LyricsTextAlignment.valueOf(
                prefs.getString(KEY_LYRICS_TEXT_ALIGNMENT, null) ?: com.music.bitchord.ui.player.LyricsTextAlignment.LANE.name,
            )
        }.getOrDefault(com.music.bitchord.ui.player.LyricsTextAlignment.LANE)
        hideLyricsSavedMessage.value = prefs.getBoolean(KEY_HIDE_LYRICS_SAVED_MESSAGE, false)
        hideLyricsStatusText.value = prefs.getBoolean(KEY_HIDE_LYRICS_STATUS_TEXT, false)
        hideLyricsTranslationProgress.value = prefs.getBoolean(KEY_HIDE_LYRICS_TRANSLATION_PROGRESS, false)
        hideLyricsUnavailableLabel.value = prefs.getBoolean(KEY_HIDE_LYRICS_UNAVAILABLE_LABEL, false)
        showLyricsCloseButton.value = prefs.getBoolean(KEY_SHOW_LYRICS_CLOSE_BUTTON, false)
        liquidGlass.value = prefs.getBoolean(KEY_LIQUID_GLASS, true)
        hideQueueLabel.value = prefs.getBoolean(KEY_HIDE_QUEUE_LABEL, false)
        queueHeadingMusicNoteIcon.value = prefs.getBoolean(KEY_QUEUE_HEADING_MUSIC_NOTE_ICON, false)
        queueHeadingItalicPlayQueue.value = prefs.getBoolean(KEY_QUEUE_HEADING_ITALIC, false)
        queueClearTrashIcon.value = prefs.getBoolean(KEY_QUEUE_CLEAR_TRASH_ICON, false)
        hideAutoPlayQueueSection.value = prefs.getBoolean(KEY_HIDE_AUTOPLAY_QUEUE_SECTION, false)
        hideAutoPlayQueueDescription.value = prefs.getBoolean(KEY_HIDE_AUTOPLAY_QUEUE_DESCRIPTION, false)
        showPlayHistorySongArtwork.value = prefs.getBoolean(KEY_SHOW_PLAY_HISTORY_SONG_ARTWORK, true)
        showTrackDurationInsteadOfRemaining.value = prefs.getBoolean(KEY_SHOW_TRACK_DURATION_INSTEAD_OF_REMAINING, false)
        hideUnknownPlaylistArtist.value = prefs.getBoolean(KEY_HIDE_UNKNOWN_PLAYLIST_ARTIST, false)
        localSearchCollectionSongArtwork.value = prefs.getBoolean(KEY_LOCAL_SEARCH_COLLECTION_SONG_ARTWORK, true)
        matchButtonAccentToArtwork.value = prefs.getBoolean(KEY_MATCH_BUTTON_ACCENT_TO_ARTWORK, false)
        playlistArtworkVibrancy.value = runCatching {
            PlaylistArtworkVibrancy.valueOf(
                prefs.getString(KEY_PLAYLIST_ARTWORK_VIBRANCY, null) ?: PlaylistArtworkVibrancy.NONE.name,
            )
        }.getOrDefault(PlaylistArtworkVibrancy.NONE)
        screenOrientationMode.value = runCatching {
            ScreenOrientationMode.valueOf(
                prefs.getString(KEY_SCREEN_ORIENTATION_MODE, null) ?: ScreenOrientationMode.SYSTEM.name,
            )
        }.getOrDefault(ScreenOrientationMode.SYSTEM)
        mainNavigationTabOrder.value = runCatching {
            MainNavigationTabOrder.valueOf(
                prefs.getString(KEY_MAIN_NAVIGATION_TAB_ORDER, null) ?: MainNavigationTabOrder.HOME_EXPLORE_LIBRARY.name,
            )
        }.getOrDefault(MainNavigationTabOrder.HOME_EXPLORE_LIBRARY)
        startupTab.value = runCatching {
            StartupTab.valueOf(prefs.getString(KEY_STARTUP_TAB, null) ?: StartupTab.HOME.name)
        }.getOrDefault(StartupTab.HOME)
        localMusicTagOverrides.value = readLocalMusicTagOverrides()
        localMusicFolderUri.value = prefs.getString(KEY_LOCAL_MUSIC_FOLDER_URI, "").orEmpty()
        webdavUrl.value = prefs.getString(KEY_WEBDAV_URL, "").orEmpty()
        webdavUsername.value = prefs.getString(KEY_WEBDAV_USERNAME, "").orEmpty()
        webdavPassword.value = authStore.webdavPassword.orEmpty()
        smbHost.value = prefs.getString(KEY_SMB_HOST, "").orEmpty()
        smbShare.value = prefs.getString(KEY_SMB_SHARE, "").orEmpty()
        smbBasePath.value = prefs.getString(KEY_SMB_BASE_PATH, "").orEmpty()
        smbUsername.value = prefs.getString(KEY_SMB_USERNAME, "").orEmpty()
        smbPassword.value = authStore.smbPassword.orEmpty()
        com.music.bitchord.data.smb.SmbAuth.update(
            smbHost.value,
            smbShare.value,
            smbBasePath.value,
            smbUsername.value,
            smbPassword.value,
        )
        com.music.bitchord.data.webdav.WebDavAuth.update(
            webdavUrl.value,
            webdavUsername.value,
            webdavPassword.value,
        )
        pinnedPlaylists.value = readPinnedPlaylists()
        autoRefreshPlaylists.value = prefs.getString(KEY_AUTO_REFRESH_PLAYLISTS, null)?.split(",")?.filter { it.isNotBlank() }?.toSet().orEmpty()
        discordToken.value = authStore.discordToken.orEmpty()
        discordUsername.value = prefs.getString(KEY_DISCORD_USERNAME, "").orEmpty()
        discordName.value = prefs.getString(KEY_DISCORD_NAME, "").orEmpty()
        discordAvatar.value = prefs.getString(KEY_DISCORD_AVATAR, "").orEmpty()
        discordRpcEnabled.value = prefs.getBoolean(KEY_DISCORD_RPC_ENABLED, true)
        discordUseDetails.value = prefs.getBoolean(KEY_DISCORD_USE_DETAILS, false)
        discordShowAudioQuality.value = prefs.getBoolean(KEY_DISCORD_SHOW_AUDIO_QUALITY, true)
        discordAdvancedMode.value = prefs.getBoolean(KEY_DISCORD_ADVANCED_MODE, false)
        discordStatus.value = prefs.getString(KEY_DISCORD_STATUS, "online").orEmpty()
        discordActivityType.value = prefs.getString(KEY_DISCORD_ACTIVITY_TYPE, "listening").orEmpty()
        discordActivityName.value = prefs.getString(KEY_DISCORD_ACTIVITY_NAME, "").orEmpty()
        discordButton1Text.value = prefs.getString(KEY_DISCORD_BUTTON_1_TEXT, "").orEmpty()
        discordButton1Visible.value = prefs.getBoolean(KEY_DISCORD_BUTTON_1_VISIBLE, true)
        discordButton2Text.value = prefs.getString(KEY_DISCORD_BUTTON_2_TEXT, "").orEmpty()
        discordButton2Visible.value = prefs.getBoolean(KEY_DISCORD_BUTTON_2_VISIBLE, true)
        discordInfoDismissed.value = prefs.getBoolean(KEY_DISCORD_INFO_DISMISSED, false)
    }

    /**
     * True the first time this is called after [currentVersionCode] rises above
     * whatever was last recorded — i.e. once per update, on the first launch
     * after it installs. A fresh install has nothing to compare against, so
     * the very first call seeds the stored value from [currentVersionCode]
     * rather than reporting an update.
     *
     * BitChord ships sideloaded (see [com.music.bitchord.data.AppUpdateChecker]),
     * so installing a new APK over the old one is the only "update" there is —
     * app data, this pref included, survives it exactly like a Play Store
     * update. Call once per process start, before anything reads a cache that
     * an update should invalidate.
     */
    fun consumeVersionUpdate(currentVersionCode: Int): Boolean {
        val last = prefs.getInt(KEY_LAST_VERSION_CODE, currentVersionCode)
        if (last != currentVersionCode) {
            prefs.edit().putInt(KEY_LAST_VERSION_CODE, currentVersionCode).apply()
        }
        return currentVersionCode > last
    }

    /**
     * A ceiling saved when there was only one applies to both connections.
     * Someone who picked Low to protect a data plan would not thank us for
     * quietly putting Wi-Fi *and* mobile back on High.
     */
    private fun migrateSingleQuality() {
        val legacy = prefs.getString(KEY_QUALITY_LEGACY, null) ?: return
        prefs.edit()
            .putString(KEY_QUALITY_WIFI, legacy)
            .putString(KEY_QUALITY_CELLULAR, legacy)
            .remove(KEY_QUALITY_LEGACY)
            .apply()
    }

    private fun readQuality(key: String): AudioQuality {
        val stored = prefs.getString(key, null) ?: return AudioQuality.LOSSLESS
        return runCatching { AudioQuality.valueOf(stored) }.getOrDefault(AudioQuality.LOSSLESS)
    }

    /**
     * Write down what the download path was already doing, before it starts
     * being asked instead.
     *
     * Download quality used to be derived rather than chosen: a lossless copy
     * was kept when `SourceResolver.requestForNow()` said Lossless, which meant
     * a download quietly turned on the lossless preference and off again with
     * it. Someone who switched that off on the Sources screen was getting AAC
     * downloads on purpose, and defaulting them to Lossless now would answer a
     * question they had already answered — with thirty-five megabytes a track.
     *
     * The ceilings are deliberately *not* consulted. They were only in that
     * derivation because there was nowhere else to say "not on mobile data",
     * and [wifiOnlyDownloads] is now where that is said.
     */
    private fun migrateDownloadQuality() {
        if (prefs.contains(KEY_QUALITY_DOWNLOAD)) return
        // Was derived from the old `losslessAudio` switch, which defaulted to
        // on; LOSSLESS is what that produced for all but the few installs that
        // had turned it off, and is the default a fresh install gets anyway.
        prefs.edit().putString(KEY_QUALITY_DOWNLOAD, DownloadQuality.LOSSLESS.name).apply()
    }

    private fun readDownloadQuality(): DownloadQuality {
        val stored = prefs.getString(KEY_QUALITY_DOWNLOAD, null) ?: return DownloadQuality.LOSSLESS
        return runCatching { DownloadQuality.valueOf(stored) }.getOrDefault(DownloadQuality.LOSSLESS)
    }

    /**
     * Track the active network so [effectiveAudioQuality] can answer without
     * touching ConnectivityManager. Stream resolution happens off the main
     * thread mid-playback; a callback keeps that lookup off the hot path and
     * lets the settings page show which ceiling is currently in force.
     */
    private fun watchConnection(context: Context) {
        val manager = context.getSystemService(ConnectivityManager::class.java) ?: return
        val refresh = {
            meteredConnection.value = runCatching {
                if (manager.activeNetwork == null) null else manager.isActiveNetworkMetered
            }.getOrNull()
        }
        refresh()
        runCatching {
            manager.registerDefaultNetworkCallback(
                object : ConnectivityManager.NetworkCallback() {
                    override fun onAvailable(network: Network) = refresh()
                    override fun onLost(network: Network) = refresh()
                    override fun onCapabilitiesChanged(
                        network: Network,
                        capabilities: NetworkCapabilities,
                    ) = refresh()
                },
            )
        }
    }

    fun setAutoplay(value: Boolean) {
        autoplay.value = value
        prefs.edit().putBoolean(KEY_AUTOPLAY, value).apply()
    }

    fun setShuffleEnabled(value: Boolean) {
        shuffleEnabled.value = value
        prefs.edit().putBoolean(KEY_SHUFFLE_ENABLED, value).apply()
    }

    fun setRepeatMode(value: Int) {
        repeatMode.value = value
        prefs.edit().putInt(KEY_REPEAT_MODE, value).apply()
    }

    fun setAudioQualityWifi(value: AudioQuality) {
        audioQualityWifi.value = value
        prefs.edit().putString(KEY_QUALITY_WIFI, value.name).apply()
    }

    fun setAudioQualityCellular(value: AudioQuality) {
        audioQualityCellular.value = value
        prefs.edit().putString(KEY_QUALITY_CELLULAR, value.name).apply()
    }

    fun setUpgradeLengthSlackSeconds(value: Int) {
        val normalized = value.coerceIn(
            MIN_UPGRADE_LENGTH_SLACK_SECONDS,
            MAX_UPGRADE_LENGTH_SLACK_SECONDS,
        )
        upgradeLengthSlackSeconds.value = normalized
        prefs.edit().putInt(KEY_UPGRADE_LENGTH_SLACK_SECONDS, normalized).apply()
    }

    fun setDownloadQuality(value: DownloadQuality) {
        downloadQuality.value = value
        prefs.edit().putString(KEY_QUALITY_DOWNLOAD, value.name).apply()
    }

    fun setWifiOnlyDownloads(value: Boolean) {
        wifiOnlyDownloads.value = value
        prefs.edit().putBoolean(KEY_WIFI_ONLY_DOWNLOADS, value).apply()
    }

    fun setCrossfadeSeconds(value: Int) {
        crossfadeSeconds.value = value
        prefs.edit().putInt(KEY_CROSSFADE, value).apply()
    }

    /**
     * Turning Automix on needs its engine, which is not in the APK: without it this raises the offer to download it
     * (see [com.music.bitchord.playback.smart.AutomixEngine]) and leaves Automix off, and the engine turns it on itself
     * when it arrives. [force] is for the engine's own calls.
     */
    fun setSmartFadeEnabled(value: Boolean, force: Boolean = false) {
        if (value && !force && !com.music.bitchord.playback.smart.AutomixEngine.requestOn()) return
        smartFadeEnabled.value = value
        prefs.edit().putBoolean(KEY_SMART_FADE, value).apply()
    }

    fun setHapticFeedbackEnabled(value: Boolean) {
        hapticFeedbackEnabled.value = value
        HapticsSettings.enabled = value
        prefs.edit().putBoolean(KEY_HAPTIC_FEEDBACK, value).apply()
    }

    fun setAutomixPerformanceMode(value: AutomixPerformanceMode) {
        automixPerformanceMode.value = value
        prefs.edit().putString(KEY_AUTOMIX_PERFORMANCE_MODE, value.name).apply()
    }

    fun setAutomixTransition(value: MixChoice) {
        automixTransition.value = value
        // The last word: one chosen before for the pair coming up no longer stands.
        pairMix.value = null
        prefs.edit().putString(KEY_AUTOMIX_TRANSITION, value.name).apply()
    }

    fun setSkipSilence(value: Boolean) {
        skipSilence.value = value
        prefs.edit().putBoolean(KEY_SKIP_SILENCE, value).apply()
    }

    fun setDolbyAtmos(value: Boolean) {
        dolbyAtmos.value = value
        prefs.edit().putBoolean(KEY_DOLBY_ATMOS, value).apply()
    }

    fun setLastNowPlayingAutoPost(value: Long) {
        lastNowPlayingAutoPostMs.value = value
        prefs.edit().putLong(KEY_LAST_NOW_PLAYING_AUTO_POST, value).apply()
    }

    fun setYoutubePremiumAudio(value: Boolean) {
        youtubePremiumAudio.value = value
        prefs.edit().putBoolean(KEY_YOUTUBE_PREMIUM_AUDIO, value).apply()
        // Remembered URLs were picked under the old route; the next play asks again.
        com.music.bitchord.data.innertube.StreamResolver.forgetResolved()
    }

    fun setDirectSourceStream(value: Boolean) {
        directSourceStream.value = value
        prefs.edit().putBoolean(KEY_DIRECT_SOURCE_STREAM, value).apply()
    }

    fun setSpatialAudio(value: Boolean) {
        spatialAudio.value = value
        prefs.edit().putBoolean(KEY_SPATIAL_AUDIO, value).apply()
    }

    fun setEqualizerEnabled(value: Boolean) {
        equalizerEnabled.value = value
        prefs.edit().putBoolean(KEY_EQ_ENABLED, value).apply()
    }

    fun setEqualizerMode(value: EqualizerMode) {
        equalizerMode.value = value
        prefs.edit().putString(KEY_EQ_MODE, value.name).apply()
    }

    fun setEqualizerTone(x: Int, y: Int) {
        val steps = EqLayout.TONE_STEPS
        val clampedX = x.coerceIn(-steps, steps)
        val clampedY = y.coerceIn(-steps, steps)
        equalizerToneX.value = clampedX
        equalizerToneY.value = clampedY
        prefs.edit().putInt(KEY_EQ_TONE_X, clampedX).putInt(KEY_EQ_TONE_Y, clampedY).apply()
    }

    fun setEqualizerFocused(value: Boolean) {
        equalizerFocused.value = value
        prefs.edit().putBoolean(KEY_EQ_FOCUSED, value).apply()
    }

    fun setEqualizerBalance(value: Float) {
        val clamped = value.coerceIn(-1f, 1f)
        equalizerBalance.value = clamped
        prefs.edit().putFloat(KEY_EQ_BALANCE, clamped).apply()
    }

    /**
     * Writes the manual tab's seven gains, and renames the preset row to suit.
     *
     * Stored as text rather than seven keys of their own so that a backup
     * carries them: [exportPrefs] copies the preference file as it stands, and
     * one string is one thing to keep in step rather than seven.
     */
    fun setEqualizerBands(values: List<Float>) {
        val clamped = List(EqLayout.MANUAL_COUNT) {
            values.getOrElse(it) { 0f }.coerceIn(-EqLayout.MANUAL_RANGE_DB, EqLayout.MANUAL_RANGE_DB)
        }
        equalizerBands.value = clamped
        equalizerPreset.value = EqualizerPreset.matching(clamped)
        prefs.edit().putString(KEY_EQ_BANDS, clamped.joinToString(",")).apply()
    }

    /** Applies a preset's curve. [EqualizerPreset.CUSTOM] carries none, so it does nothing. */
    fun setEqualizerPreset(preset: EqualizerPreset) {
        if (preset == EqualizerPreset.CUSTOM) return
        setEqualizerBands(preset.bands)
    }

    private fun readEqualizerBands(): List<Float> {
        val stored = prefs.getString(KEY_EQ_BANDS, null)
            ?.split(",")
            ?.mapNotNull { it.trim().toFloatOrNull() }
            .orEmpty()
        // Padded rather than rejected: a backup written by a build with a
        // different number of bands should restore the ones it does have.
        return List(EqLayout.MANUAL_COUNT) {
            stored.getOrElse(it) { 0f }.coerceIn(-EqLayout.MANUAL_RANGE_DB, EqLayout.MANUAL_RANGE_DB)
        }
    }

    fun setPlaybackSpeed(value: Float) {
        playbackSpeed.value = value
        if (playbackFxUnsaved) return
        prefs.edit().putFloat(KEY_SPEED, value).apply()
    }

    fun setPlaybackPitchShift(value: Boolean) {
        playbackPitchShift.value = value
        if (playbackFxUnsaved) return
        prefs.edit().putBoolean(KEY_PITCH_SHIFT, value).apply()
    }

    fun setPlaybackReverb(value: Int) {
        val clamped = value.coerceIn(0, 100)
        playbackReverb.value = clamped
        if (playbackFxUnsaved) return
        prefs.edit().putInt(KEY_REVERB, clamped).apply()
    }

    fun setPlaybackMuffle(value: Int) {
        val clamped = value.coerceIn(0, 100)
        playbackMuffle.value = clamped
        if (playbackFxUnsaved) return
        prefs.edit().putInt(KEY_MUFFLE, clamped).apply()
    }

    fun setPlaybackCircle(value: Int) {
        val clamped = value.coerceIn(0, 100)
        playbackCircle.value = clamped
        if (playbackFxUnsaved) return
        prefs.edit().putInt(KEY_CIRCLE, clamped).apply()
    }

    fun setPlaybackFxChain(value: Boolean) {
        playbackFxChain.value = value
        if (playbackFxUnsaved) return
        prefs.edit().putBoolean(KEY_FX_LOCK, value).apply()
    }

    /** What Audio Effects is set to now, heard. */
    fun audioFx(): AudioFx = AudioFx(
        speed = playbackSpeed.value,
        pitchShift = playbackPitchShift.value,
        reverb = playbackReverb.value,
        muffle = playbackMuffle.value,
        circle = playbackCircle.value,
    )

    /** [fx] heard at once and not written: Audio Effects' live preview, or its undo on a dismiss. */
    fun previewAudioFx(fx: AudioFx) {
        // The pitch first, so the speed lands with it.
        playbackPitchShift.value = fx.pitchShift
        playbackSpeed.value = fx.speed
        playbackReverb.value = fx.reverb.coerceIn(0, 100)
        playbackMuffle.value = fx.muffle.coerceIn(0, 100)
        playbackCircle.value = fx.circle.coerceIn(0, 100)
    }

    /**
     * Audio Effects' Save: [fx] with its two switches.
     * - [lock] closed: [fx] are [songId]'s own, every time it plays; open: its own go.
     * - [chain] connected: [fx] carry on to the next songs (kept, as before).
     * - Chain broken, lock open: [fx] for this play (kept, and put back to
     *   normal at the next song, as before).
     * - Chain broken, lock closed: heard now, and nothing else is changed:
     *   what the chain carried stays what it was.
     */
    fun saveAudioFx(fx: AudioFx, chain: Boolean, lock: Boolean, songId: String?) {
        val rule = AudioFx.saveRule(chain, lock)
        if (songId != null) {
            if (rule.forSong) SongAudioFx.put(songId, fx) else SongAudioFx.remove(songId)
        }
        setPlaybackFxChain(chain)
        if (rule.keep) {
            writeAudioFx(fx)
            if (rule.carry) carriedFx = fx
        } else {
            previewAudioFx(fx)
        }
    }

    /** [fx] heard and kept. */
    private fun writeAudioFx(fx: AudioFx) {
        setPlaybackPitchShift(fx.pitchShift)
        setPlaybackSpeed(fx.speed)
        setPlaybackReverb(fx.reverb)
        setPlaybackMuffle(fx.muffle)
        setPlaybackCircle(fx.circle)
    }

    /** The next song starting back at normal (the chain broken): normal heard and kept. */
    fun resetAudioFxToNormal() = writeAudioFx(AudioFx.NORMAL)

    /**
     * Debug builds' "fx_unsaved": speed, pitch and reverb changes heard but not
     * written (nor synced) until a restart. Off otherwise.
     */
    @Volatile
    private var playbackFxUnsaved = false

    fun playbackFxUnsaved(): Boolean = playbackFxUnsaved

    fun keepPlaybackFxUnsaved(on: Boolean) {
        playbackFxUnsaved = on
        SongAudioFx.unsaved = on
    }

    fun setShowNerdStats(value: Boolean) {
        showNerdStats.value = value
        prefs.edit().putBoolean(KEY_NERD_STATS, value).apply()
    }

    fun setConnectEnabled(value: Boolean) {
        connectEnabled.value = value
        prefs.edit().putBoolean(KEY_CONNECT_ENABLED, value).apply()
    }

    fun setConnectPlayback(value: Boolean) {
        connectPlayback.value = value
        prefs.edit().putBoolean(KEY_CONNECT_PLAYBACK, value).apply()
    }

    fun setThemeMode(value: ThemeMode) {
        themeMode.value = value
        prefs.edit().putString(KEY_THEME, value.name).apply()
    }

    fun setAppFontBold(value: Boolean) {
        appFontBold.value = value
        prefs.edit().putBoolean(KEY_APP_FONT_BOLD, value).apply()
    }

    fun setAppFont(id: String) {
        appFont.value = id
        // Written with it, so that a saved LEGACY is not read as "bold" again once the face has been changed.
        prefs.edit().putString(KEY_APP_FONT, id).putBoolean(KEY_APP_FONT_BOLD, appFontBold.value).apply()
    }

    fun setBackdropMotion(value: BackdropMotion) {
        backdropMotion.value = value
        prefs.edit().putString(KEY_BACKDROP_MOTION, value.name).apply()
    }

    fun setReduceAnimation(value: Boolean) {
        reduceAnimation.value = value
        if (value) highPerformanceMode.value = false
        val editor = prefs.edit().putBoolean(KEY_REDUCE_ANIMATION, value)
        if (value) editor.putBoolean(KEY_HIGH_PERFORMANCE_MODE, false)
        editor.apply()
    }

    fun setOnboardingComplete() {
        onboardingComplete.value = true
        prefs.edit().putBoolean(KEY_ONBOARDING_COMPLETE, true).apply()
    }

    fun setDiwaliGreetingShown() {
        diwaliGreetingShown.value = true
        prefs.edit().putBoolean(KEY_DIWALI_GREETING_SHOWN, true).apply()
    }

    fun setStopOnTaskRemoved(value: Boolean) {
        stopOnTaskRemoved.value = value
        prefs.edit().putBoolean(KEY_STOP_ON_TASK_REMOVED, value).apply()
    }

    fun setHideVolumeBar(value: Boolean) {
        hideVolumeBar.value = value
        prefs.edit().putBoolean(KEY_HIDE_VOLUME_BAR, value).apply()
    }

    fun setHidePlayerHandle(value: Boolean) {
        hidePlayerHandle.value = value
        prefs.edit().putBoolean(KEY_HIDE_PLAYER_HANDLE, value).apply()
    }

    fun setAutoPlayOnBluetoothConnection(value: Boolean) {
        autoPlayOnBluetoothConnection.value = value
        prefs.edit().putBoolean(KEY_AUTO_PLAY_ON_BLUETOOTH_CONNECTION, value).apply()
    }

    fun setKeepScreenOn(value: Boolean) {
        keepScreenOn.value = value
        prefs.edit().putBoolean(KEY_KEEP_SCREEN_ON, value).apply()
    }

    fun setHideMiniLyrics(value: Boolean) {
        hideMiniLyrics.value = value
        prefs.edit().putBoolean(KEY_HIDE_MINI_LYRICS, value).apply()
    }

    fun setHideStatusBarInPlayer(value: Boolean) {
        hideStatusBarInPlayer.value = value
        prefs.edit().putBoolean(KEY_HIDE_STATUS_BAR_IN_PLAYER, value).apply()
    }

    fun setHideSongStatus(value: Boolean) {
        hideSongStatus.value = value
        prefs.edit().putBoolean(KEY_HIDE_SONG_STATUS, value).apply()
    }

    fun setLyricsCardLogo(value: Boolean) {
        lyricsCardLogo.value = value
        prefs.edit().putBoolean(KEY_LYRICS_CARD_LOGO, value).apply()
    }

    fun setShowQueueHistory(value: Boolean) {
        showQueueHistory.value = value
        prefs.edit().putBoolean(KEY_SHOW_QUEUE_HISTORY, value).apply()
    }

    fun setSwipeCoverToSkip(value: Boolean) {
        swipeCoverToSkip.value = value
        prefs.edit().putBoolean(KEY_SWIPE_COVER_TO_SKIP, value).apply()
    }

    fun setSwipeToPlayNext(value: Boolean) {
        swipeToPlayNext.value = value
        prefs.edit().putBoolean(KEY_SWIPE_TO_PLAY_NEXT, value).apply()
    }

    fun setDontRepeatSuggestions(value: Boolean) {
        dontRepeatSuggestions.value = value
        prefs.edit().putBoolean(KEY_DONT_REPEAT_SUGGESTIONS, value).apply()
    }

    fun setPreferMusicOnly(value: Boolean) {
        preferMusicOnly.value = value
        prefs.edit().putBoolean(KEY_PREFER_MUSIC_ONLY, value).apply()
    }

    fun setHideRecents(value: Boolean) {
        hideRecents.value = value
        prefs.edit().putBoolean(KEY_HIDE_RECENTS, value).apply()
    }

    fun setHideHomeVideos(value: Boolean) {
        hideHomeVideos.value = value
        prefs.edit().putBoolean(KEY_HIDE_HOME_VIDEOS, value).apply()
    }

    fun setHideTopPicks(value: Boolean) {
        hideTopPicks.value = value
        prefs.edit().putBoolean(KEY_HIDE_TOP_PICKS, value).apply()
    }

    fun setHideHomeMoods(value: Boolean) {
        hideHomeMoods.value = value
        prefs.edit().putBoolean(KEY_HIDE_HOME_MOODS, value).apply()
    }

    fun setSquareVideoThumbnails(value: Boolean) {
        squareVideoThumbnails.value = value
        VideoThumbnails.square = value
        prefs.edit().putBoolean(KEY_SQUARE_VIDEO_THUMBNAILS, value).apply()
    }

    fun setSmartVersionAlignment(value: Boolean) {
        smartVersionAlignment.value = value
        prefs.edit().putBoolean(KEY_SMART_VERSION_ALIGNMENT, value).apply()
    }

    fun setDisableBlendEffects(value: Boolean) {
        disableBlendEffects.value = value
        prefs.edit().putBoolean(KEY_DISABLE_BLEND_EFFECTS, value).apply()
    }

    /** The material, as everything that draws or records for it reads it. */
    private fun applyMaterial() {
        com.music.bitchord.ui.components.GlassChoice.solid = solidMaterial.value
        com.music.bitchord.ui.components.GlassChoice.seeThrough = solidTransparency.value
        com.music.bitchord.ui.components.GlassChoice.light = lightGlass.value
        reduceDynamicBlur.value = solidMaterial.value && !solidTransparency.value
    }

    /** The settings a [DevicePreset] is made of, as they are. */
    val deviceLook: Flow<DeviceLook> = combine(
        combine(solidMaterial, solidTransparency, lightGlass, ::Triple),
        combine(reduceAnimation, disableBlendEffects, ::Pair),
        combine(animatedCanvas, backgroundVideo, lyricsBlur, ::Triple),
    ) { (solid, seeThrough, light), (still, plain), (covers, video, blur) ->
        DeviceLook(solid, seeThrough, light, still, plain, covers, video, blur)
    }

    fun currentLook() = DeviceLook(
        solidMaterial.value, solidTransparency.value, lightGlass.value, reduceAnimation.value, disableBlendEffects.value,
        animatedCanvas.value, backgroundVideo.value, lyricsBlur.value,
    )

    fun applyPreset(preset: DevicePreset) {
        val look = preset.applied(currentLook())
        if (look.solid || look.reduceAnimation) highPerformanceMode.value = false
        solidMaterial.value = look.solid
        solidTransparency.value = look.solidTransparency
        lightGlass.value = look.lightGlass
        applyMaterial()
        reduceAnimation.value = look.reduceAnimation
        disableBlendEffects.value = look.plainInk
        animatedCanvas.value = look.animatedCovers
        backgroundVideo.value = look.backgroundVideo
        anyCanvas.value = look.animatedCovers || look.backgroundVideo
        lyricsBlur.value = look.lyricsBlur
        prefs.edit().putLook(look).putBoolean(KEY_HIGH_PERFORMANCE_MODE, highPerformanceMode.value).apply()
    }

    private fun android.content.SharedPreferences.Editor.putLook(look: DeviceLook) = this
        .putBoolean(KEY_REDUCE_BLUR, look.solid)
        .putBoolean(KEY_SOLID_TRANSPARENCY, look.solidTransparency)
        .putBoolean(KEY_LIGHT_GLASS, look.lightGlass)
        .putBoolean(KEY_REDUCE_ANIMATION, look.reduceAnimation)
        .putBoolean(KEY_DISABLE_BLEND_EFFECTS, look.plainInk)
        .putBoolean(KEY_ANIMATED_CANVAS, look.animatedCovers)
        .putBoolean(KEY_BACKGROUND_VIDEO, look.backgroundVideo)
        .putBoolean(KEY_LYRICS_BLUR, look.lyricsBlur)

    fun setSolidTransparency(value: Boolean) {
        solidTransparency.value = value
        applyMaterial()
        prefs.edit().putBoolean(KEY_SOLID_TRANSPARENCY, value).apply()
    }

    fun setLightGlass(value: Boolean) {
        lightGlass.value = value
        applyMaterial()
        prefs.edit().putBoolean(KEY_LIGHT_GLASS, value).apply()
    }

    fun setSolidMaterial(value: Boolean) {
        solidMaterial.value = value
        applyMaterial()
        if (value) highPerformanceMode.value = false
        val editor = prefs.edit().putBoolean(KEY_REDUCE_BLUR, value)
        if (value) editor.putBoolean(KEY_HIGH_PERFORMANCE_MODE, false)
        editor.apply()
    }

    /**
     * Whether the what's-new welcome is to be shown on this launch: once, on the first launch after the update that
     * brought it, and never on a fresh install (an app that has never been updated has nothing new to tell). Asking
     * answers for good: the install case is marked seen on the spot, the update case when [markWelcomeSeen] is called.
     */
    fun shouldShowWelcome(context: Context): Boolean {
        if (prefs.getString(KEY_WELCOME_SEEN, null) == WELCOME_ID) return false
        // Someone who has not been through the first-run setup is new to Auden: the setup is their welcome, and the
        // page about what changed in an update has nothing to tell them.
        if (!prefs.getBoolean(KEY_ONBOARDING_COMPLETE, false)) {
            markWelcomeSeen()
            return false
        }
        val info = runCatching { context.packageManager.getPackageInfo(context.packageName, 0) }.getOrNull()
        val freshInstall = info != null && info.firstInstallTime == info.lastUpdateTime
        if (freshInstall) {
            markWelcomeSeen()
            return false
        }
        return true
    }

    /**
     * Whether the note about the merged Downloads folder is shown on this launch: once, on the first launch after the update
     * that brought it, and never on a fresh install (an app that was never updated has no old folders to explain). Asking
     * answers for good for the cases that need no showing; [markLibraryNoticeSeen] closes the other.
     */
    fun shouldShowLibraryNotice(context: Context): Boolean {
        if (prefs.getBoolean(KEY_LIBRARY_NOTICE_SEEN, false)) return false
        if (!prefs.getBoolean(KEY_ONBOARDING_COMPLETE, false)) {
            markLibraryNoticeSeen()
            return false
        }
        val info = runCatching { context.packageManager.getPackageInfo(context.packageName, 0) }.getOrNull()
        if (info != null && info.firstInstallTime == info.lastUpdateTime) {
            markLibraryNoticeSeen()
            return false
        }
        return true
    }

    fun markLibraryNoticeSeen() {
        prefs.edit().putBoolean(KEY_LIBRARY_NOTICE_SEEN, true).apply()
    }

    fun markWelcomeSeen() {
        prefs.edit().putString(KEY_WELCOME_SEEN, WELCOME_ID).apply()
    }

    fun setBetaUpdates(value: Boolean) {
        betaUpdates.value = value
        prefs.edit().putBoolean(KEY_BETA_UPDATES, value).apply()
    }

    fun setGlassStyle(value: GlassStyle) {
        glassStyle.value = value
        com.music.bitchord.ui.components.GlassChoice.style = value
        prefs.edit().putString(KEY_GLASS_STYLE, value.name).apply()
    }

    fun setGlassAccentTint(value: Boolean) {
        glassAccentTint.value = value
        com.music.bitchord.ui.components.GlassTint.on = value
        prefs.edit().putBoolean(KEY_GLASS_ACCENT_TINT, value).apply()
    }

    fun setGlassOpacity(value: Float) {
        val clamped = value.coerceIn(0f, 1.5f)
        glassOpacity.value = clamped
        prefs.edit().putFloat(KEY_GLASS_OPACITY, clamped).apply()
    }

    fun setArtworkZoomScale(value: Float) {
        val clamped = value.coerceIn(0.5f, 1.5f)
        artworkZoomScale.value = clamped
        prefs.edit().putFloat(KEY_ARTWORK_ZOOM_SCALE, clamped).apply()
    }

    fun setArtworkMeltWidth(value: Float) {
        val clamped = value.coerceIn(0f, 0.25f)
        artworkMeltWidth.value = clamped
        prefs.edit().putFloat(KEY_ARTWORK_MELT_WIDTH, clamped).apply()
    }

    fun setArtworkMeltBlurDp(value: Float) {
        val clamped = value.coerceIn(0f, 32f)
        artworkMeltBlurDp.value = clamped
        prefs.edit().putFloat(KEY_ARTWORK_MELT_BLUR, clamped).apply()
    }

    fun setPlayerTitleFontSizeSp(value: Float) {
        val clamped = value.coerceIn(12f, 36f)
        playerTitleFontSizeSp.value = clamped
        prefs.edit().putFloat(KEY_PLAYER_TITLE_FONT_SIZE, clamped).apply()
    }

    fun setPlayerArtistFontSizeSp(value: Float) {
        val clamped = value.coerceIn(12f, 36f)
        playerArtistFontSizeSp.value = clamped
        prefs.edit().putFloat(KEY_PLAYER_ARTIST_FONT_SIZE, clamped).apply()
    }

    fun setPlayerPlayPauseIconSizeDp(value: Float) {
        val clamped = value.coerceIn(40f, 78f)
        playerPlayPauseIconSizeDp.value = clamped
        prefs.edit().putFloat(KEY_PLAYER_PLAY_PAUSE_ICON_SIZE, clamped).apply()
    }

    fun setPlayerSeekBarThicknessDp(value: Int) {
        val clamped = value.coerceIn(2, 14)
        playerSeekBarThicknessDp.value = clamped
        prefs.edit().putInt(KEY_PLAYER_SEEK_BAR_THICKNESS, clamped).apply()
    }

    fun setPlayerVolumeBarThicknessDp(value: Int) {
        val clamped = value.coerceIn(2, 14)
        playerVolumeBarThicknessDp.value = clamped
        prefs.edit().putInt(KEY_PLAYER_VOLUME_BAR_THICKNESS, clamped).apply()
    }

    fun setPlayerActionButtonSpacingDp(value: Float) {
        val clamped = value.coerceIn(0f, 160f)
        playerActionButtonSpacingDp.value = clamped
        prefs.edit().putFloat(KEY_PLAYER_ACTION_BUTTON_SPACING, clamped).apply()
    }

    fun setPlayerTransportButtonSpacingDp(value: Float) {
        val clamped = value.coerceIn(0f, 160f)
        playerTransportButtonSpacingDp.value = clamped
        prefs.edit().putFloat(KEY_PLAYER_TRANSPORT_BUTTON_SPACING, clamped).apply()
    }

    fun setPlayerBottomActionsVerticalOffsetDp(value: Int) {
        val clamped = value.coerceIn(-160, 160)
        playerBottomActionsVerticalOffsetDp.value = clamped
        prefs.edit().putInt(KEY_PLAYER_BOTTOM_ACTIONS_VERTICAL_OFFSET, clamped).apply()
    }

    fun setPlayerTransportVerticalOffsetDp(value: Int) {
        val clamped = value.coerceIn(-160, 160)
        playerTransportVerticalOffsetDp.value = clamped
        prefs.edit().putInt(KEY_PLAYER_TRANSPORT_VERTICAL_OFFSET, clamped).apply()
    }

    fun setPlayerSeekBarVerticalOffsetDp(value: Int) {
        val clamped = value.coerceIn(-160, 160)
        playerSeekBarVerticalOffsetDp.value = clamped
        prefs.edit().putInt(KEY_PLAYER_SEEK_BAR_VERTICAL_OFFSET, clamped).apply()
    }

    fun setPlayerVolumeBarVerticalOffsetDp(value: Int) {
        val clamped = value.coerceIn(-96, 16)
        playerVolumeBarVerticalOffsetDp.value = clamped
        prefs.edit().putInt(KEY_PLAYER_VOLUME_BAR_VERTICAL_OFFSET, clamped).apply()
    }

    fun setPlayerLyricsStripVerticalOffsetDp(value: Int) {
        val clamped = value.coerceIn(-80, 80)
        playerLyricsStripVerticalOffsetDp.value = clamped
        prefs.edit().putInt(KEY_PLAYER_LYRICS_STRIP_VERTICAL_OFFSET, clamped).apply()
    }

    fun setPlayerOuterActionControlScale(value: Float) {
        val clamped = value.coerceIn(0.5f, 1.6f)
        playerOuterActionControlScale.value = clamped
        prefs.edit().putFloat(KEY_PLAYER_OUTER_ACTION_CONTROL_SCALE, clamped).apply()
    }

    fun setAlbumDetailPlayButtonScale(value: Float) {
        val clamped = (kotlin.math.round(value * 10f) / 10f).coerceIn(0.9f, 1.7f)
        albumDetailPlayButtonScale.value = clamped
        prefs.edit().putFloat(KEY_ALBUM_DETAIL_PLAY_BUTTON_SCALE, clamped).apply()
    }

    fun setPlaylistDetailPlayButtonScale(value: Float) {
        val clamped = (kotlin.math.round(value * 10f) / 10f).coerceIn(0.9f, 1.7f)
        playlistDetailPlayButtonScale.value = clamped
        prefs.edit().putFloat(KEY_PLAYLIST_DETAIL_PLAY_BUTTON_SCALE, clamped).apply()
    }

    fun setArtworkBackdropBlurDp(value: Float) {
        val clamped = value.coerceIn(0f, 128f)
        artworkBackdropBlurDp.value = clamped
        prefs.edit().putFloat(KEY_ARTWORK_BACKDROP_BLUR, clamped).apply()
    }

    fun setFullBleedArtworkBottomBlurStrengthDp(value: Int) {
        val clamped = value.coerceIn(0, 200)
        fullBleedArtworkBottomBlurStrengthDp.value = clamped
        prefs.edit().putInt(KEY_FULL_BLEED_ARTWORK_BOTTOM_BLUR, clamped).apply()
    }

    fun setHidePlayerArtist(value: Boolean) {
        hidePlayerArtist.value = value
        prefs.edit().putBoolean(KEY_HIDE_PLAYER_ARTIST, value).apply()
    }

    fun setHidePlayerHeaderDuringLyrics(value: Boolean) {
        hidePlayerHeaderDuringLyrics.value = value
        prefs.edit().putBoolean(KEY_HIDE_PLAYER_HEADER_DURING_LYRICS, value).apply()
    }

    fun setHideUnknownPlayerArtist(value: Boolean) {
        hideUnknownPlayerArtist.value = value
        prefs.edit().putBoolean(KEY_HIDE_UNKNOWN_PLAYER_ARTIST, value).apply()
    }

    fun setHideLosslessLabel(value: Boolean) {
        hideLosslessLabel.value = value
        prefs.edit().putBoolean(KEY_HIDE_LOSSLESS_LABEL, value).apply()
    }

    fun setShowStatusBar(value: Boolean) {
        showStatusBar.value = value
        prefs.edit().putBoolean(KEY_SHOW_STATUS_BAR, value).apply()
    }

    fun setInstantStatusBarOnPlayerClose(value: Boolean) {
        instantStatusBarOnPlayerClose.value = value
        prefs.edit().putBoolean(KEY_INSTANT_STATUS_BAR_ON_PLAYER_CLOSE, value).apply()
    }

    fun setCenterPlayerTrackInfo(value: Boolean) {
        centerPlayerTrackInfo.value = value
        prefs.edit().putBoolean(KEY_CENTER_PLAYER_TRACK_INFO, value).apply()
    }

    fun setKeepArtworkFullSizeWhenPaused(value: Boolean) {
        keepArtworkFullSizeWhenPaused.value = value
        prefs.edit().putBoolean(KEY_KEEP_ARTWORK_FULL_SIZE_WHEN_PAUSED, value).apply()
    }

    fun setExpandFullScreenArtworkWhenVolumeBarHidden(value: Boolean) {
        expandFullScreenArtworkWhenVolumeBarHidden.value = value
        prefs.edit().putBoolean(KEY_EXPAND_FULL_SCREEN_ARTWORK_WHEN_VOLUME_BAR_HIDDEN, value).apply()
    }

    fun setArtworkTapOpensLyrics(value: Boolean) {
        artworkTapOpensLyrics.value = value
        prefs.edit().putBoolean(KEY_ARTWORK_TAP_OPENS_LYRICS, value).apply()
    }

    fun setAutoShowLyricsOnPlayback(value: Boolean) {
        autoShowLyricsOnPlayback.value = value
        prefs.edit().putBoolean(KEY_AUTO_SHOW_LYRICS_ON_PLAYBACK, value).apply()
    }

    fun setPlayerGesturesEnabled(value: Boolean) {
        playerGesturesEnabled.value = value
        prefs.edit().putBoolean(KEY_PLAYER_GESTURES_ENABLED, value).apply()
    }

    fun setPlayerPlayPauseAnimation(value: Boolean) {
        playerPlayPauseAnimation.value = value
        prefs.edit().putBoolean(KEY_PLAYER_PLAY_PAUSE_ANIMATION, value).apply()
    }

    fun setPlayerSkipAnimations(value: Boolean) {
        playerSkipAnimations.value = value
        prefs.edit().putBoolean(KEY_PLAYER_SKIP_ANIMATIONS, value).apply()
    }

    fun setPlayerArtworkTransition(value: Boolean) {
        playerArtworkTransition.value = value
        prefs.edit().putBoolean(KEY_PLAYER_ARTWORK_TRANSITION, value).apply()
    }

    fun setRepeatButtonUsesReferenceIcon(value: Boolean) {
        repeatButtonUsesReferenceIcon.value = value
        prefs.edit().putBoolean(KEY_REPEAT_BUTTON_USES_REFERENCE_ICON, value).apply()
    }

    fun setFrostedPlayerDetails(value: Boolean) {
        frostedPlayerDetails.value = value
        prefs.edit().putBoolean(KEY_FROSTED_PLAYER_DETAILS, value).apply()
    }

    fun setLargerFullBleedArtwork(value: Boolean) {
        largerFullBleedArtwork.value = value
        prefs.edit().putBoolean(KEY_LARGER_FULL_BLEED_ARTWORK, value).apply()
    }

    fun setDetailsSheetArtworkBackdrop(value: Boolean) {
        detailsSheetArtworkBackdrop.value = value
        prefs.edit().putBoolean(KEY_DETAILS_SHEET_ARTWORK_BACKDROP, value).apply()
    }

    /** Shows or hides one of the player's controls; the last one standing stays. */
    fun setPlayerControlVisible(control: PlayerControlVis, visible: Boolean) {
        val current = visiblePlayerControls.value
        if (!visible && current.size <= 1 && control in current) return
        val next = if (visible) current + control else current - control
        if (next == current) return
        visiblePlayerControls.value = next
        prefs.edit().putStringSet(KEY_VISIBLE_PLAYER_CONTROLS, next.map { it.name }.toSet()).apply()
    }

    /** Shows or hides one of the song menu's principal rows. */
    fun setPlayerDetailsActionVisible(action: PlayerDetailsActionVis, visible: Boolean) {
        val current = hiddenPlayerDetailsActions.value
        val next = if (visible) current - action else current + action
        if (next == current) return
        hiddenPlayerDetailsActions.value = next
        prefs.edit().putStringSet(KEY_HIDDEN_PLAYER_DETAILS_ACTIONS, next.map { it.name }.toSet()).apply()
    }

    fun setHighPerformanceMode(value: Boolean) {
        highPerformanceMode.value = value
        if (value) {
            reduceAnimation.value = false
            solidMaterial.value = false
            applyMaterial()
        }
        val editor = prefs.edit().putBoolean(KEY_HIGH_PERFORMANCE_MODE, value)
        if (value) {
            editor.putBoolean(KEY_REDUCE_ANIMATION, false)
            editor.putBoolean(KEY_REDUCE_BLUR, false)
        }
        editor.apply()
    }

    fun setPerformanceRefreshRate(value: Int) {
        val normalized = normalizePerformanceRefreshRate(value)
        performanceRefreshRate.value = normalized
        prefs.edit().putInt(KEY_PERFORMANCE_REFRESH_RATE, normalized).apply()
    }

    /** Puts [source] first among what was played lately, once. */
    fun recordRecentSource(played: RecentSource) {
        if ((played.id == "local:all" || played.id == "local:cache") && !separateLocalFolders.value) return
        // Dated when it is played, so Recents can be mixed with what was saved (see LibraryOrder.recents).
        val source = if (played.at > 0) played else played.copy(at = System.currentTimeMillis())
        // Already first with a picture, and the one it has: nothing to write. (A different one — an artist's own,
        // where a song's cover was kept before — replaces it.)
        recentSources.value.firstOrNull()?.let { first ->
            if (first.id == source.id && first.at > 0 && source.at - first.at < 5 * 60_000L && first.thumbnailUrl != null && (source.thumbnailUrl == null || source.thumbnailUrl == first.thumbnailUrl)) return
        }
        val updated = (listOf(source) + recentSources.value.filter { it.id != source.id }).take(MAX_RECENT_SOURCES)
        recentSources.value = updated
        val array = org.json.JSONArray()
        updated.forEach { r ->
            array.put(org.json.JSONObject().put("id", r.id).put("title", r.title).put("thumb", r.thumbnailUrl.orEmpty()).put("at", r.at))
        }
        prefs.edit().putString(KEY_RECENT_SOURCES, array.toString()).apply()
    }

    fun setLibraryLinkOrder(ids: List<String>) {
        libraryLinkOrder.value = ids
        prefs.edit().putString(KEY_LIBRARY_LINK_ORDER, ids.joinToString(",")).apply()
    }

    fun toggleLibraryLink(id: String) {
        val updated = libraryHiddenLinks.value.let { if (id in it) it - id else it + id }
        libraryHiddenLinks.value = updated
        prefs.edit().putString(KEY_LIBRARY_HIDDEN_LINKS, updated.joinToString(",")).apply()
    }

    fun setLibraryRecentsMode(mode: com.music.bitchord.ui.screens.LibraryRecentsMode) {
        libraryRecentsMode.value = mode
        prefs.edit().putString(KEY_LIBRARY_RECENTS_MODE, mode.name).apply()
    }

    fun setShowLibraryStats(value: Boolean) {
        showLibraryStats.value = value
        prefs.edit().putBoolean(KEY_SHOW_LIBRARY_STATS, value).apply()
    }

    fun setShowDjTab(value: Boolean) {
        showDjTab.value = value
        prefs.edit().putBoolean(KEY_SHOW_DJ_TAB, value).apply()
    }

    fun setAddonsEnabled(value: Boolean) {
        addonsEnabled.value = value
        prefs.edit().putBoolean(KEY_ADDONS_ENABLED, value).apply()
    }

    fun setDjEnabled(value: Boolean) {
        djEnabled.value = value
        prefs.edit().putBoolean(KEY_DJ_ENABLED, value).apply()
    }

    fun setFlowEnabled(value: Boolean) {
        flowEnabled.value = value
        prefs.edit().putBoolean(KEY_FLOW_ENABLED, value).apply()
    }

    fun setShowFlowCard(value: Boolean) {
        showFlowCard.value = value
        prefs.edit().putBoolean(KEY_SHOW_FLOW_CARD, value).apply()
    }

    fun setWaveformSeekBar(value: Boolean) {
        waveformSeekBar.value = value
        prefs.edit().putBoolean(KEY_WAVEFORM_SEEK_BAR, value).apply()
    }

    fun setSettingsFoldOpen(key: String, open: Boolean) {
        val next = if (open) settingsFoldOpenKeys.value + key else settingsFoldOpenKeys.value - key
        if (next == settingsFoldOpenKeys.value) return
        settingsFoldOpenKeys.value = next
        prefs.edit().putStringSet(KEY_SETTINGS_FOLD_OPEN_KEYS, next).apply()
    }

    fun setPlayAlongNeuralModelEnabled(value: Boolean) {
        playAlongNeuralModelEnabled.value = value
        prefs.edit().putBoolean(KEY_PLAY_ALONG_NEURAL_MODEL, value).apply()
    }

    fun setQueueTidyAuto(value: Boolean) {
        queueTidyAuto.value = value
        prefs.edit().putBoolean(KEY_QUEUE_TIDY_AUTO, value).apply()
    }

    fun setMilkDropVisualizerEnabled(value: Boolean) {
        milkDropVisualizerEnabled.value = value
        prefs.edit().putBoolean(KEY_MILKDROP_VISUALIZER, value).apply()
    }

    fun setVocalSeparationEnabled(value: Boolean) {
        vocalSeparationEnabled.value = value
        prefs.edit().putBoolean(KEY_VOCAL_SEPARATION_ENABLED, value).apply()
    }

    fun setReplayGainEnabled(value: Boolean) {
        replayGainEnabled.value = value
        prefs.edit().putBoolean(KEY_REPLAYGAIN_ENABLED, value).apply()
    }

    fun setEbuR128Enabled(value: Boolean) {
        ebuR128Enabled.value = value
        prefs.edit().putBoolean(KEY_EBU_R128_ENABLED, value).apply()
    }

    fun setEbuR128TargetLufs(value: Float) {
        val normalized = value.takeIf(Float::isFinite)?.coerceIn(-23f, -9f) ?: -14f
        ebuR128TargetLufs.value = normalized
        prefs.edit().putFloat(KEY_EBU_R128_TARGET_LUFS, normalized).apply()
    }

    fun setVolumeBoostEnabled(value: Boolean) {
        volumeBoostEnabled.value = value
        prefs.edit().putBoolean(KEY_VOLUME_BOOST_ENABLED, value).apply()
    }

    fun setSurround360Enabled(value: Boolean) {
        surround360Enabled.value = value
        prefs.edit().putBoolean(KEY_SURROUND_360, value).apply()
    }

    fun setPanorama360Enabled(value: Boolean) {
        panorama360Enabled.value = value
        prefs.edit().putBoolean(KEY_PANORAMA_360, value).apply()
    }

    fun setHomeAnalysisEnabled(value: Boolean) {
        homeAnalysisEnabled.value = value
        prefs.edit().putBoolean(KEY_HOME_ANALYSIS_ENABLED, value).apply()
    }

    fun setShowEmbeddedComment(value: Boolean) {
        showEmbeddedComment.value = value
        prefs.edit().putBoolean(KEY_SHOW_EMBEDDED_COMMENT, value).apply()
    }

    fun setSponsorBlockEnabled(value: Boolean) {
        sponsorBlockEnabled.value = value
        prefs.edit().putBoolean(KEY_SPONSOR_BLOCK_ENABLED, value).apply()
    }

    fun setSponsorBlockCategories(value: Set<String>) {
        val normalized = value.filterTo(linkedSetOf()) { it in SponsorBlockCategory.apiValues }
        sponsorBlockCategories.value = normalized
        prefs.edit().putStringSet(KEY_SPONSOR_BLOCK_CATEGORIES, normalized.toMutableSet()).apply()
    }

    fun setAbRepeatEnabled(value: Boolean) {
        abRepeatEnabled.value = value
        if (!value) com.music.bitchord.playback.ABRepeatController.clear()
        prefs.edit().putBoolean(KEY_AB_REPEAT_ENABLED, value).apply()
    }

    fun setVolumeBoostDb(value: Float) {
        val normalized = value.coerceIn(0f, 12f)
        volumeBoostDb.value = normalized
        prefs.edit().putFloat(KEY_VOLUME_BOOST_DB, normalized).apply()
    }

    fun setReplayGainAlbumMode(value: Boolean) {
        replayGainAlbumMode.value = value
        prefs.edit().putBoolean(KEY_REPLAYGAIN_ALBUM_MODE, value).apply()
    }

    fun setReplayGainLevelingMode(value: ReplayGainLevelingMode) {
        replayGainLevelingMode.value = value
        prefs.edit().putString(KEY_REPLAYGAIN_LEVELING_MODE, value.name).apply()
    }

    fun setReplayGainPreampDb(value: Float) {
        val normalized = value.coerceIn(-12f, 12f)
        replayGainPreampDb.value = normalized
        prefs.edit().putFloat(KEY_REPLAYGAIN_PREAMP_DB, normalized).apply()
    }

    fun setReplayGainPreventClipping(value: Boolean) {
        replayGainPreventClipping.value = value
        prefs.edit().putBoolean(KEY_REPLAYGAIN_PREVENT_CLIPPING, value).apply()
    }

    fun setDlnaRendererEnabled(value: Boolean) {
        dlnaRendererEnabled.value = value
        prefs.edit().putBoolean(KEY_DLNA_RENDERER_ENABLED, value).apply()
    }

    fun setConvolutionEqEnabled(value: Boolean) {
        val enabled = value && convolutionEqImpulseName.value.isNotBlank()
        convolutionEqEnabled.value = enabled
        prefs.edit().putBoolean(KEY_CONVOLUTION_EQ_ENABLED, enabled).apply()
    }

    fun setConvolutionEqImpulseName(value: String) {
        val safeName = value.trim().take(120)
        convolutionEqImpulseName.value = safeName
        if (safeName.isBlank()) convolutionEqEnabled.value = false
        prefs.edit()
            .putString(KEY_CONVOLUTION_EQ_IMPULSE_NAME, safeName)
            .putBoolean(KEY_CONVOLUTION_EQ_ENABLED, convolutionEqEnabled.value)
            .apply()
    }

    fun setParametricEqConfig(newConfig: ParametricEqConfig) {
        val safe = newConfig.sanitized()
        parametricEqConfig.value = safe
        prefs.edit().putString(KEY_PARAMETRIC_EQ_CONFIG_JSON, safe.toJsonString()).apply()
    }

    fun setParametricEqEnabled(value: Boolean) {
        setParametricEqConfig(parametricEqConfig.value.copy(enabled = value))
    }


    fun setDarPcmUpsamplingEnabled(value: Boolean) {
        darPcmUpsamplingEnabled.value = value
        prefs.edit().putBoolean(KEY_DAR_PCM_UPSAMPLING_ENABLED, value).apply()
        if (value) setDseeHxEnabled(false)
    }

    fun setDseeHxEnabled(value: Boolean) {
        dseeHxEnabled.value = value
        prefs.edit().putBoolean(KEY_DSEE_HX_ENABLED, value).apply()
        if (value) setDarPcmUpsamplingEnabled(false)
    }

    fun setStereoWidthEnabled(value: Boolean) {
        stereoWidthEnabled.value = value
        prefs.edit().putBoolean(KEY_STEREO_WIDTH_ENABLED, value).apply()
    }

    fun setStereoWidthPercent(value: Int) {
        val clamped = value.coerceIn(0, 200)
        stereoWidthPercent.value = clamped
        prefs.edit().putInt(KEY_STEREO_WIDTH_PERCENT, clamped).apply()
    }

    fun setParametricEqChannelBands(target: ParametricEqChannelTarget, bands: List<ParametricEqBand>) {
        val current = parametricEqConfig.value
        val updated = when (target) {
            ParametricEqChannelTarget.GLOBAL ->
                current.copy(globalBands = bands, activePresetId = null, activePresetName = null)
            ParametricEqChannelTarget.LEFT ->
                current.copy(leftBands = bands, activePresetId = null, activePresetName = null)
            ParametricEqChannelTarget.RIGHT ->
                current.copy(rightBands = bands, activePresetId = null, activePresetName = null)
        }
        setParametricEqConfig(updated)
    }

    fun setParametricEqBand(target: ParametricEqChannelTarget, index: Int, band: ParametricEqBand) {
        val current = parametricEqConfig.value
        val bands = when (target) {
            ParametricEqChannelTarget.GLOBAL -> current.globalBands
            ParametricEqChannelTarget.LEFT -> current.leftBands
            ParametricEqChannelTarget.RIGHT -> current.rightBands
        }.toMutableList()
        if (index !in bands.indices) return
        bands[index] = band
        setParametricEqChannelBands(target, bands)
    }

    /** The two preamp stages Tinque keeps apart stay in the config; the screen drives the total and the two channel offsets. */
    fun setParametricEqPreamps(globalDb: Float, leftDb: Float, rightDb: Float) {
        setParametricEqConfig(
            parametricEqConfig.value.copy(
                globalPreampDb = globalDb,
                leftGainDb = leftDb,
                rightGainDb = rightDb,
                activePresetId = null,
                activePresetName = null,
            ),
        )
    }

    fun setParametricEqSwap(swap: Boolean, beforeEq: Boolean) {
        setParametricEqConfig(
            parametricEqConfig.value.copy(swapChannels = swap, swapBeforeEq = beforeEq),
        )
    }

    fun saveParametricEqPreset(name: String): ParametricEqPreset {
        val current = parametricEqConfig.value
        val preset = ParametricEqPreset(
            name = name,
            swapChannels = current.swapChannels,
            swapBeforeEq = current.swapBeforeEq,
            globalPreampDb = current.globalPreampDb,
            lrPreampDb = current.lrPreampDb,
            leftGainDb = current.leftGainDb,
            rightGainDb = current.rightGainDb,
            globalBands = current.globalBands,
            leftBands = current.leftBands,
            rightBands = current.rightBands,
        )
        parametricEqPresets.value = parametricEqPresets.value + preset
        prefs.edit()
            .putString(KEY_PARAMETRIC_EQ_PRESETS_JSON, ParametricEqPreset.encodeList(parametricEqPresets.value))
            .apply()
        setParametricEqConfig(current.copy(activePresetId = preset.id, activePresetName = preset.name))
        return preset
    }

    fun selectParametricEqPreset(presetId: String) {
        val preset = parametricEqPresets.value.firstOrNull { it.id == presetId } ?: return
        setParametricEqConfig(preset.toConfig(enabled = true))
    }

    fun deleteParametricEqPreset(presetId: String) {
        parametricEqPresets.value = parametricEqPresets.value.filterNot { it.id == presetId }
        prefs.edit()
            .putString(KEY_PARAMETRIC_EQ_PRESETS_JSON, ParametricEqPreset.encodeList(parametricEqPresets.value))
            .apply()
        val current = parametricEqConfig.value
        if (current.activePresetId == presetId) {
            setParametricEqConfig(current.copy(activePresetId = null, activePresetName = null))
        }
    }

    fun resetParametricEq() {
        setParametricEqConfig(ParametricEqConfig())
    }

    fun setAccentColor(choice: com.music.bitchord.ui.components.AccentChoice) {
        accentColor.value = choice
        com.music.bitchord.ui.components.AppAccent.set(choice)
        com.music.bitchord.ui.components.GlassTint.accent = choice
        prefs.edit().putString(KEY_ACCENT_COLOR, choice.key).apply()
    }

    fun setLyricsBlurAmount(percent: Int) {
        val value = percent.coerceIn(0, 100)
        lyricsBlurAmount.value = value
        prefs.edit().putInt(KEY_LYRICS_BLUR_AMOUNT, value).apply()
    }

    fun setLyricsBlur(value: Boolean) {
        lyricsBlur.value = value
        prefs.edit().putBoolean(KEY_LYRICS_BLUR, value).apply()
    }

    fun setLyricsOffsetMs(value: Int) {
        val normalized = value.coerceIn(MIN_LYRICS_OFFSET_MS, MAX_LYRICS_OFFSET_MS)
        if (lyricsOffsetMs.value == normalized) return
        lyricsOffsetMs.value = normalized
        prefs.edit().putInt(KEY_LYRICS_OFFSET_MS, normalized).apply()
    }

    fun setFloatingLyrics(value: Boolean) {
        floatingLyrics.value = value
        prefs.edit().putBoolean(KEY_FLOATING_LYRICS, value).apply()
    }

    fun setFloatingLyricsLocked(value: Boolean) {
        floatingLyricsLocked.value = value
        prefs.edit().putBoolean(KEY_FLOATING_LYRICS_LOCKED, value).apply()
    }

    fun setFloatingLyricsSize(value: String) {
        floatingLyricsSize.value = value
        prefs.edit().putString(KEY_FLOATING_LYRICS_SIZE, value).apply()
    }

    fun setFloatingLyricsOpacity(value: Int) {
        floatingLyricsOpacity.value = value
        prefs.edit().putInt(KEY_FLOATING_LYRICS_OPACITY, value).apply()
    }

    fun setFloatingLyricsPinned(value: Boolean) {
        floatingLyricsPinned.value = value
        prefs.edit().putBoolean(KEY_FLOATING_LYRICS_PINNED, value).apply()
    }

    fun setFloatingLyricsNextLine(value: Boolean) {
        floatingLyricsNextLine.value = value
        prefs.edit().putBoolean(KEY_FLOATING_LYRICS_NEXT_LINE, value).apply()
    }

    fun setFloatingLyricsEdge(value: String) {
        floatingLyricsEdge.value = value
        prefs.edit().putString(KEY_FLOATING_LYRICS_EDGE, value).apply()
    }

    fun setFloatingLyricsOffsetMs(value: Int) {
        val clamped = value.coerceIn(-FLOATING_OFFSET_LIMIT_MS, FLOATING_OFFSET_LIMIT_MS)
        floatingLyricsOffsetMs.value = clamped
        prefs.edit().putInt(KEY_FLOATING_LYRICS_OFFSET, clamped).apply()
    }

    /** Blank restores "follow the app language"; see [translationLanguage]. */
    fun setTranslationLanguage(value: String) {
        translationLanguage.value = value
        prefs.edit().putString(KEY_TRANSLATION_LANGUAGE, value).apply()
    }

    fun setSyncedLyrics(value: Boolean) {
        syncedLyrics.value = value
        prefs.edit().putBoolean(KEY_SYNCED_LYRICS, value).apply()
    }

    fun setLyricsDownloadExtras(value: Set<LyricsSource>) {
        lyricsDownloadExtras.value = value
        prefs.edit().putString(KEY_LYRICS_DOWNLOAD_EXTRAS, value.joinToString(",") { it.name }).apply()
    }

    fun setLyricsSources(value: Set<LyricsSource>) {
        lyricsSources.value = value
        prefs.edit()
            .putString(KEY_LYRICS_SOURCES, value.joinToString(",") { it.name })
            // Everything that was on the list this choice was made from, so a
            // later build can tell a source the user turned off from one they
            // have never been shown. See [readLyricsSources].
            .putString(KEY_LYRICS_SOURCES_SEEN, LyricsSource.offered.joinToString(",") { it.name })
            .apply()
    }

    /**
     * Stored as a joined list of names rather than a string set: a name that
     * no longer exists — a source dropped in a later build — has to fall out
     * quietly, and the default when nothing has been saved is "all of them",
     * which a missing key and an empty set would otherwise be unable to tell
     * apart.
     *
     * A source *added* by an upgrade is enabled rather than left out. Absence
     * from a saved list is a decision only about the sources that list was
     * chosen from; a new one was never on it, so its absence says nothing, and
     * treating it as "off" would ship a source nobody could discover without
     * first going and looking for it. [KEY_LYRICS_SOURCES_SEEN] is what makes
     * the two cases distinguishable — before it existed, [LEGACY_SOURCES]
     * stands in as the list of everything there was to have an opinion about.
     */
    private fun readLyricsSources(): Set<LyricsSource> {
        val stored = prefs.getString(KEY_LYRICS_SOURCES, null)
            ?: return LyricsSource.offered.toSet()
        val chosen = stored.split(",").toSources()
        val seen = prefs.getString(KEY_LYRICS_SOURCES_SEEN, null)
            ?.split(",")?.toSources()
            ?: LEGACY_SOURCES
        return (chosen + LyricsSource.entries.filter { it !in seen }).filterNot { it.hidden }.toSet()
    }

    private fun List<String>.toSources(): Set<LyricsSource> =
        mapNotNull { name -> LyricsSource.entries.firstOrNull { it.name == name } }.toSet()

    /**
     * The sources that existed before [KEY_LYRICS_SOURCES_SEEN] was written.
     * Fixed forever: it describes what an old build could have saved, so it
     * does not grow when [LyricsSource] does.
     */
    private val LEGACY_SOURCES = setOf(
        LyricsSource.LYRICS_PLUS,
        LyricsSource.BETTER_LYRICS,
        LyricsSource.SIMP_MUSIC,
        LyricsSource.KUGOU,
        LyricsSource.LRCLIB,
        LyricsSource.GENIUS,
    )

    fun setLyricsSourceOrder(value: List<LyricsSource>) {
        lyricsSourceOrder.value = value
        prefs.edit().putString(KEY_LYRICS_SOURCE_ORDER, value.joinToString(",") { it.name }).apply()
    }

    /**
     * A named source dropped from the stored order — an upgrade removed or
     * hid it since it was saved — falls out on read; one added since slots in
     * after its declared neighbour (see [LyricsSource.ordered]), so a fresh
     * install and an upgraded one agree on where a new source lands until the
     * user says otherwise.
     */
    private fun readLyricsSourceOrder(): List<LyricsSource> {
        val stored = prefs.getString(KEY_LYRICS_SOURCE_ORDER, null)
            ?: return LyricsSource.offered
        val saved = stored.split(",")
            .mapNotNull { name -> LyricsSource.entries.firstOrNull { it.name == name } }
        return LyricsSource.ordered(saved)
    }

    /** Marks [source] as the favourite of the song [songKey], or removes its favourite when null. */
    fun setLyricsFavorite(songKey: String, source: LyricsSource?) {
        val favorites = lyricsFavorites.value
        val next = if (source == null) favorites - songKey else favorites + (songKey to source)
        lyricsFavorites.value = next
        prefs.edit().putString(KEY_LYRICS_FAVORITES, LyricsFavorites.encode(next)).apply()
    }

    fun setPrioritizeSyllableSync(value: Boolean) {
        prioritizeSyllableSync.value = value
        prefs.edit().putBoolean(KEY_PRIORITIZE_SYLLABLE_SYNC, value).apply()
    }

    /**
     * Puts the source list, its order and [prioritizeSyllableSync] back the
     * way a fresh install finds them. [syncedLyrics] itself is left alone —
     * this is "start over on *which* lyrics", not "turn lyrics off".
     */
    fun resetLyricsSourceSettings() {
        setLyricsSources(LyricsSource.offered.toSet())
        setLyricsSourceOrder(LyricsSource.offered)
        setPrioritizeSyllableSync(false)
    }

    fun setBackgroundVideo(value: Boolean) {
        backgroundVideo.value = value
        anyCanvas.value = animatedCanvas.value || value
        prefs.edit().putBoolean(KEY_BACKGROUND_VIDEO, value).apply()
    }

    fun setAnimatedCanvas(value: Boolean) {
        animatedCanvas.value = value
        anyCanvas.value = value || backgroundVideo.value
        prefs.edit().putBoolean(KEY_ANIMATED_CANVAS, value).apply()
    }

    fun setCanvasOverCellular(value: Boolean) {
        canvasOverCellular.value = value
        prefs.edit().putBoolean(KEY_CANVAS_OVER_CELLULAR, value).apply()
    }

    fun setSpotifyCanvasAutoHide(value: Boolean) {
        spotifyCanvasAutoHide.value = value
        prefs.edit().putBoolean(KEY_SPOTIFY_CANVAS_AUTO_HIDE, value).apply()
    }

    fun setPrioritizeSpotifyCanvas(value: Boolean) {
        prioritizeSpotifyCanvas.value = value
        prefs.edit().putBoolean(KEY_PRIORITIZE_SPOTIFY_CANVAS, value).apply()
    }

    fun setSignatureApiEnabled(value: Boolean) {
        signatureApiEnabled.value = value
        prefs.edit().putBoolean(KEY_SIGNATURE_API_ENABLED, value).apply()
    }

    /** Normalizes (trim + strip trailing slash); blank forgets the provider. */
    fun setSignatureApiUrl(value: String) {
        val normalized = normalizeSignatureApiUrl(value)
        signatureApiUrl.value = normalized
        prefs.edit().putString(KEY_SIGNATURE_API_URL, normalized).apply()
    }

    fun setHomeLocalShelf(kind: dev.auden.home.LocalShelfKind, on: Boolean) {
        val next = if (on) homeLocalShelves.value + kind.name else homeLocalShelves.value - kind.name
        homeLocalShelves.value = next
        prefs.edit().putStringSet(KEY_HOME_LOCAL_SHELVES, next).apply()
    }

    fun setDjVoice(value: Boolean) {
        djVoice.value = value
        prefs.edit().putBoolean(KEY_DJ_VOICE, value).apply()
    }

    fun setDjLanguage(value: String) {
        val clean = if (value == "es") "es" else "en"
        djLanguage.value = clean
        prefs.edit().putString(KEY_DJ_LANGUAGE, clean).apply()
    }

    fun setDjChatty(value: Boolean) {
        djChatty.value = value
        prefs.edit().putBoolean(KEY_DJ_CHATTY, value).apply()
    }

    fun setDjBlockSize(value: Int) {
        val clean = value.coerceIn(5, 12)
        djBlockSize.value = clean
        prefs.edit().putInt(KEY_DJ_BLOCK_SIZE, clean).apply()
    }

    fun setHomeLocalWeight(value: Int) {
        val clean = value.coerceIn(0, 100)
        homeLocalWeight.value = clean
        prefs.edit().putInt(KEY_HOME_LOCAL_WEIGHT, clean).apply()
    }

    fun setCoverMode(value: CoverMode) {
        coverMode.value = value
        prefs.edit().putString(KEY_COVER_MODE, value.name).apply()
    }

    fun setFullBleedDetailArtwork(value: Boolean) {
        fullBleedDetailArtwork.value = value
        prefs.edit().putBoolean(KEY_FULL_BLEED_DETAIL_ARTWORK, value).apply()
    }

    fun setPlayerTheme(value: PlayerTheme) {
        playerTheme.value = value
        prefs.edit().putString(KEY_PLAYER_THEME, value.name).apply()
    }

    fun setLastPlayerScreen(value: LastPlayerScreen) {
        if (lastPlayerScreen.value == value) return
        lastPlayerScreen.value = value
        prefs.edit().putString(KEY_LAST_PLAYER_SCREEN, value.name).apply()
    }

    /**
     * Clamped to [DEFAULT_CACHE_LIMIT_BYTES]..[MAX_CACHE_LIMIT_BYTES] — the floor is the default, not zero.
     * Anything past [MAX_CACHE_LIMIT_BYTES] is [UNLIMITED_CACHE_LIMIT_BYTES].
     */
    fun setAudioCacheLimitBytes(value: Long) {
        val clamped = clampCacheLimit(value)
        audioCacheLimitBytes.value = clamped
        prefs.edit().putLong(KEY_CACHE_LIMIT, clamped).apply()
    }

    private fun clampCacheLimit(value: Long): Long =
        if (value > MAX_CACHE_LIMIT_BYTES) UNLIMITED_CACHE_LIMIT_BYTES
        else value.coerceAtLeast(DEFAULT_CACHE_LIMIT_BYTES)

    fun setShowCacheFolder(value: Boolean) {
        showCacheFolder.value = value
        prefs.edit().putBoolean(KEY_SHOW_CACHE_FOLDER, value).apply()
    }

    fun setLastfmEnabled(value: Boolean) {
        lastfmEnabled.value = value
        prefs.edit().putBoolean(KEY_LASTFM_ENABLED, value).apply()
    }

    fun setLastfmUsername(value: String) {
        lastfmUsername.value = value
        prefs.edit().putString(KEY_LASTFM_USERNAME, value).apply()
    }

    fun setLastfmSessionKey(value: String) {
        lastfmSessionKey.value = value
        putSecret(KEY_LASTFM_SESSION_KEY, value)
        // Disconnecting is a sign-out: the listens waiting to be delivered belong to the account that just
        // left and must not be sent under the next one, nor left on disk for it to find.
        if (value.isBlank()) ScrobbleRetry.clearLastFm()
    }

    fun setLastfmApiKey(value: String) {
        lastfmApiKey.value = value
        putSecret(KEY_LASTFM_API_KEY, value)
    }

    fun setLastfmSecret(value: String) {
        lastfmSecret.value = value
        putSecret(KEY_LASTFM_SECRET, value)
    }

    fun setLastfmEndpoint(value: String) {
        lastfmEndpoint.value = value
        prefs.edit().putString(KEY_LASTFM_ENDPOINT, value).apply()
    }

    fun setSpotifySpdcToken(value: String) {
        spotifySpdcToken.value = value
        // Another session may be another account: the id read for the last one no longer stands.
        spotifyAccountId.value = ""
        putSecret(KEY_SPOTIFY_SPDC_TOKEN, value)
        prefs.edit().remove(KEY_SPOTIFY_ACCOUNT_ID).apply()
        SpotifyToken.invalidate()
    }

    fun setSpotifyAccountId(value: String) {
        spotifyAccountId.value = value
        prefs.edit().putString(KEY_SPOTIFY_ACCOUNT_ID, value).apply()
    }

    fun setLastfmScrobbleEnabled(value: Boolean) {
        lastfmScrobbleEnabled.value = value
        if (!value) lastfmNowPlaying.value = false
        prefs.edit()
            .putBoolean(KEY_LASTFM_SCROBBLE_ENABLED, value)
            .putBoolean(KEY_LASTFM_NOW_PLAYING, if (value) lastfmNowPlaying.value else false)
            .apply()
    }

    fun setLastfmNowPlaying(value: Boolean) {
        if (!lastfmScrobbleEnabled.value && value) return
        lastfmNowPlaying.value = value
        prefs.edit().putBoolean(KEY_LASTFM_NOW_PLAYING, value).apply()
    }

    fun setOutputPcmMode(value: OutputPcmMode) {
        outputPcmMode.value = value
        prefs.edit().putString(KEY_OUTPUT_PCM_MODE, value.name).apply()
    }

    fun setPreferUsbDac(value: Boolean) {
        preferUsbDac.value = value
        prefs.edit().putBoolean(KEY_PREFER_USB_DAC, value).apply()
    }

    fun setBitPerfectMode(value: BitPerfectMode) {
        bitPerfectMode.value = value
        prefs.edit().putString(KEY_BIT_PERFECT_MODE, value.name).apply()
    }

    fun setUsbAllowFixedVolume(value: Boolean) {
        usbAllowFixedVolume.value = value
        prefs.edit().putBoolean(KEY_USB_ALLOW_FIXED_VOLUME, value).apply()
    }

    fun setConvertForLimitedDac(value: Boolean) {
        convertForLimitedDac.value = value
        prefs.edit().putBoolean(KEY_CONVERT_FOR_LIMITED_DAC, value).apply()
    }

    fun setLoudnessOffOnSpeaker(value: Boolean) {
        loudnessOffOnSpeaker.value = value
        prefs.edit().putBoolean(KEY_LOUDNESS_OFF_ON_SPEAKER, value).apply()
    }

    fun setLoudnessNormalization(value: Boolean) {
        loudnessNormalization.value = value
        prefs.edit().putBoolean(KEY_LOUDNESS_NORMALIZATION, value).apply()
    }

    fun setDownloadTemplate(value: String) {
        if (!com.music.bitchord.download.DownloadLayout.valid(value)) return
        downloadTemplate.value = value
        prefs.edit().putString(KEY_DOWNLOAD_TEMPLATE, value).apply()
    }

    fun setDownloadConcurrency(value: Int) {
        downloadConcurrency.value = value.coerceIn(1, 4)
        prefs.edit().putInt(KEY_DOWNLOAD_CONCURRENCY, downloadConcurrency.value).apply()
    }

    fun setExportDownloads(value: Boolean) {
        exportDownloads.value = value
        prefs.edit().putBoolean(KEY_EXPORT_DOWNLOADS, value).apply()
    }

    fun setSyncDownloadedPlaylists(value: Boolean) {
        syncDownloadedPlaylists.value = value
        prefs.edit().putBoolean(KEY_SYNC_DOWNLOADED_PLAYLISTS, value).apply()
    }

    fun setYtMusicListens(value: Boolean) {
        ytMusicListens.value = value
        prefs.edit().putBoolean(KEY_YTMUSIC_LISTENS, value).apply()
        if (!value) dev.auden.ytmusic.YtMusicListens.forgetKept()
    }

    fun setDownloadCanvas(value: Boolean) {
        downloadCanvas.value = value
        prefs.edit().putBoolean(KEY_DOWNLOAD_CANVAS, value).apply()
    }

    fun setDownloadAnimatedCovers(value: Boolean) {
        downloadAnimatedCovers.value = value
        prefs.edit().putBoolean(KEY_DOWNLOAD_ANIMATED_COVERS, value).apply()
    }

    fun setLastfmPrimaryArtistOnly(value: Boolean) {
        lastfmPrimaryArtistOnly.value = value
        prefs.edit().putBoolean(KEY_LASTFM_PRIMARY_ARTIST_ONLY, value).apply()
    }

    fun setScrobbleMinDuration(value: Int) {
        scrobbleMinDuration.value = value
        prefs.edit().putInt(KEY_SCROBBLE_MIN_DURATION, value).apply()
    }

    fun setScrobbleDelayPercent(value: Float) {
        scrobbleDelayPercent.value = value
        prefs.edit().putFloat(KEY_SCROBBLE_DELAY_PERCENT, value).apply()
    }

    fun setScrobbleDelaySeconds(value: Int) {
        scrobbleDelaySeconds.value = value
        prefs.edit().putInt(KEY_SCROBBLE_DELAY_SECONDS, value).apply()
    }

    fun setListenBrainzEnabled(value: Boolean) {
        listenBrainzEnabled.value = value
        prefs.edit().putBoolean(KEY_LISTENBRAINZ_ENABLED, value).apply()
    }

    fun setListenBrainzToken(value: String) {
        listenBrainzToken.value = value
        putSecret(KEY_LISTENBRAINZ_TOKEN, value)
        if (value.isBlank()) ScrobbleRetry.clearListenBrainz()
    }

    fun setListenBrainzPrimaryArtistOnly(value: Boolean) {
        listenBrainzPrimaryArtistOnly.value = value
        prefs.edit().putBoolean(KEY_LISTENBRAINZ_PRIMARY_ARTIST_ONLY, value).apply()
    }

    fun setResonanceEnabled(value: Boolean) {
        resonanceEnabled.value = value
        prefs.edit().putBoolean(KEY_RESONANCE_ENABLED, value).apply()
    }

    fun setResonanceServer(value: String) {
        val normalized = value.trim().trimEnd('/')
        resonanceServer.value = normalized
        prefs.edit().putString(KEY_RESONANCE_SERVER, normalized).apply()
    }

    fun setResonanceUsername(value: String) {
        val normalized = value.trim()
        resonanceUsername.value = normalized
        prefs.edit().putString(KEY_RESONANCE_USERNAME, normalized).apply()
    }

    fun setResonanceApiKey(value: String) {
        resonanceApiKey.value = value
        putSecret(KEY_RESONANCE_API_KEY, value)
        if (value.isBlank()) ScrobbleRetry.clearResonance()
    }

    fun setResonancePrimaryArtistOnly(value: Boolean) {
        resonancePrimaryArtistOnly.value = value
        prefs.edit().putBoolean(KEY_RESONANCE_PRIMARY_ARTIST_ONLY, value).apply()
    }

    fun setResonanceThresholdPercent(value: Int) {
        val clamped = value.coerceIn(MIN_RESONANCE_THRESHOLD_PERCENT, MAX_RESONANCE_THRESHOLD_PERCENT)
        resonanceThresholdPercent.value = clamped
        prefs.edit().putInt(KEY_RESONANCE_THRESHOLD_PERCENT, clamped).apply()
    }

    fun clearResonance() {
        setResonanceEnabled(false)
        setResonanceServer("")
        setResonanceUsername("")
        setResonanceApiKey("")
    }

    /** Writes through to the encrypted store; pass "" to disconnect. */
    fun setDiscordToken(value: String) {
        discordToken.value = value
        authStore.discordToken = value.ifEmpty { null }
    }

    fun setDiscordAccount(username: String, name: String, avatar: String?) {
        discordUsername.value = username
        discordName.value = name
        discordAvatar.value = avatar.orEmpty()
        prefs.edit()
            .putString(KEY_DISCORD_USERNAME, username)
            .putString(KEY_DISCORD_NAME, name)
            .putString(KEY_DISCORD_AVATAR, avatar.orEmpty())
            .apply()
    }

    fun setDiscordRpcEnabled(value: Boolean) {
        discordRpcEnabled.value = value
        prefs.edit().putBoolean(KEY_DISCORD_RPC_ENABLED, value).apply()
    }

    fun setDiscordUseDetails(value: Boolean) {
        discordUseDetails.value = value
        prefs.edit().putBoolean(KEY_DISCORD_USE_DETAILS, value).apply()
    }

    fun setDiscordShowAudioQuality(value: Boolean) {
        discordShowAudioQuality.value = value
        prefs.edit().putBoolean(KEY_DISCORD_SHOW_AUDIO_QUALITY, value).apply()
    }

    fun setDiscordAdvancedMode(value: Boolean) {
        discordAdvancedMode.value = value
        prefs.edit().putBoolean(KEY_DISCORD_ADVANCED_MODE, value).apply()
    }

    fun setDiscordStatus(value: String) {
        discordStatus.value = value
        prefs.edit().putString(KEY_DISCORD_STATUS, value).apply()
    }

    fun setDiscordActivityType(value: String) {
        discordActivityType.value = value
        prefs.edit().putString(KEY_DISCORD_ACTIVITY_TYPE, value).apply()
    }

    fun setDiscordActivityName(value: String) {
        discordActivityName.value = value
        prefs.edit().putString(KEY_DISCORD_ACTIVITY_NAME, value).apply()
    }

    fun setDiscordButton1Text(value: String) {
        discordButton1Text.value = value
        prefs.edit().putString(KEY_DISCORD_BUTTON_1_TEXT, value).apply()
    }

    fun setDiscordButton1Visible(value: Boolean) {
        discordButton1Visible.value = value
        prefs.edit().putBoolean(KEY_DISCORD_BUTTON_1_VISIBLE, value).apply()
    }

    fun setDiscordButton2Text(value: String) {
        discordButton2Text.value = value
        prefs.edit().putString(KEY_DISCORD_BUTTON_2_TEXT, value).apply()
    }

    fun setDiscordButton2Visible(value: Boolean) {
        discordButton2Visible.value = value
        prefs.edit().putBoolean(KEY_DISCORD_BUTTON_2_VISIBLE, value).apply()
    }

    fun setDiscordInfoDismissed(value: Boolean) {
        discordInfoDismissed.value = value
        prefs.edit().putBoolean(KEY_DISCORD_INFO_DISMISSED, value).apply()
    }

    fun setReplayGenres(value: Boolean) {
        replayGenres.value = value
        prefs.edit().putBoolean(KEY_REPLAY_GENRES, value).apply()
    }

    fun setFilterNonMusicAudio(value: Boolean) {
        filterNonMusicAudio.value = value
        prefs.edit().putBoolean(KEY_FILTER_NON_MUSIC_AUDIO, value).apply()
    }

    fun setLocalMusicSort(value: LocalMusicSort) {
        localMusicSort.value = value
        prefs.edit().putString(KEY_LOCAL_MUSIC_SORT, value.name).apply()
    }

    fun setDownloadedMusicSort(value: LocalMusicSort) {
        downloadedMusicSort.value = value
        prefs.edit().putString(KEY_DOWNLOADED_MUSIC_SORT, value.name).apply()
    }

    fun setLibrarySort(value: LibrarySort) {
        librarySort.value = value
        prefs.edit().putString(KEY_LIBRARY_SORT, value.name).apply()
    }

    fun setDetailSongSort(browseId: String, value: SongSort) {
        detailSongSorts.value = detailSongSorts.value + (browseId to value)
        prefs.edit().putString(
            KEY_DETAIL_SONG_SORTS,
            detailSongSorts.value.entries.joinToString(",") { (id, sort) -> "$id=${sort.name}" },
        ).apply()
    }

    fun setGridColumns(surface: String, columns: Int) {
        gridColumns.value = if (columns <= 0) {
            gridColumns.value - surface
        } else {
            gridColumns.value + (surface to columns)
        }
        prefs.edit().putString(
            KEY_GRID_COLUMNS,
            gridColumns.value.entries.joinToString(",") { (name, count) -> "$name=$count" },
        ).apply()
    }

    fun setLocalAlbumSort(value: CollectionSort) {
        localAlbumSort.value = value
        prefs.edit().putString(KEY_LOCAL_ALBUM_SORT, value.name).apply()
    }

    fun setLocalArtistSort(value: ArtistSort) {
        localArtistSort.value = value
        prefs.edit().putString(KEY_LOCAL_ARTIST_SORT, value.name).apply()
    }

    fun setDownloadedAlbumSort(value: CollectionSort) {
        downloadedAlbumSort.value = value
        prefs.edit().putString(KEY_DOWNLOADED_ALBUM_SORT, value.name).apply()
    }

    fun setDownloadedArtistSort(value: ArtistSort) {
        downloadedArtistSort.value = value
        prefs.edit().putString(KEY_DOWNLOADED_ARTIST_SORT, value.name).apply()
    }

    fun setLibraryFavoriteSongSort(value: FavoriteSongSort) {
        libraryFavoriteSongSort.value = value
        prefs.edit().putString(KEY_LIBRARY_FAVORITE_SONG_SORT, value.name).apply()
    }

    fun setHideLibraryNewPlaylistTapLabel(value: Boolean) {
        hideLibraryNewPlaylistTapLabel.value = value
        prefs.edit().putBoolean(KEY_HIDE_LIBRARY_NEW_PLAYLIST_TAP_LABEL, value).apply()
    }

    fun setFrostedLibraryNewPlaylistMenu(value: Boolean) {
        frostedLibraryNewPlaylistMenu.value = value
        prefs.edit().putBoolean(KEY_FROSTED_LIBRARY_NEW_PLAYLIST_MENU, value).apply()
    }

    fun setFrostedLibraryOverflowMenu(value: Boolean) {
        frostedLibraryOverflowMenu.value = value
        prefs.edit().putBoolean(KEY_FROSTED_LIBRARY_OVERFLOW_MENU, value).apply()
    }

    fun setLibraryGridPlaylistMenuUsesArtworkColor(value: Boolean) {
        libraryGridPlaylistMenuUsesArtworkColor.value = value
        prefs.edit().putBoolean(KEY_LIBRARY_GRID_PLAYLIST_MENU_ARTWORK_COLOR, value).apply()
    }

    fun setStopLibraryAtScrollBounds(value: Boolean) {
        stopLibraryAtScrollBounds.value = value
        prefs.edit().putBoolean(KEY_STOP_LIBRARY_AT_SCROLL_BOUNDS, value).apply()
    }

    fun setKeepMusicLibraryTopBarHiddenUntilTop(value: Boolean) {
        keepMusicLibraryTopBarHiddenUntilTop.value = value
        prefs.edit().putBoolean(KEY_KEEP_MUSIC_LIBRARY_TOP_BAR_HIDDEN_UNTIL_TOP, value).apply()
    }

    fun setPinMusicLibraryTopBar(value: Boolean) {
        pinMusicLibraryTopBar.value = value
        prefs.edit().putBoolean(KEY_PIN_MUSIC_LIBRARY_TOP_BAR, value).apply()
    }

    fun setHideStatusBarInLibraryPlaylists(value: Boolean) {
        hideStatusBarInLibraryPlaylists.value = value
        prefs.edit().putBoolean(KEY_HIDE_STATUS_BAR_IN_LIBRARY_PLAYLISTS, value).apply()
    }

    fun setCenterArtistDetailName(value: Boolean) {
        centerArtistDetailName.value = value
        prefs.edit().putBoolean(KEY_CENTER_ARTIST_DETAIL_NAME, value).apply()
    }

    fun setArtistDetailActionsLiquidGlass(value: Boolean) {
        artistDetailActionsLiquidGlass.value = value
        prefs.edit().putBoolean(KEY_ARTIST_DETAIL_ACTIONS_LIQUID_GLASS, value).apply()
    }

    fun setPlaylistDetailLiquidGlassButtons(value: Boolean) {
        playlistDetailLiquidGlassButtons.value = value
        prefs.edit().putBoolean(KEY_PLAYLIST_DETAIL_LIQUID_GLASS_BUTTONS, value).apply()
    }

    fun setArtistDetailMostPlayedLabelAsTracks(value: Boolean) {
        artistDetailMostPlayedLabelAsTracks.value = value
        prefs.edit().putBoolean(KEY_ARTIST_DETAIL_MOST_PLAYED_LABEL_AS_TRACKS, value).apply()
    }

    fun setShuffleArtistAlbums(value: Boolean) {
        shuffleArtistAlbums.value = value
        prefs.edit().putBoolean(KEY_SHUFFLE_ARTIST_ALBUMS, value).apply()
    }

    fun setHideCollectionTopBar(value: Boolean) {
        hideCollectionTopBar.value = value
        prefs.edit().putBoolean(KEY_HIDE_COLLECTION_TOP_BAR, value).apply()
    }

    fun setWhiteCollectionActionButtons(value: Boolean) {
        whiteCollectionActionButtons.value = value
        prefs.edit().putBoolean(KEY_WHITE_COLLECTION_ACTION_BUTTONS, value).apply()
    }

    fun setKeepCollectionArtworkAspectRatio(value: Boolean) {
        keepCollectionArtworkAspectRatio.value = value
        prefs.edit().putBoolean(KEY_KEEP_COLLECTION_ARTWORK_ASPECT_RATIO, value).apply()
    }

    fun setKeepOriginalArtworkAspectRatio(value: Boolean) {
        keepOriginalArtworkAspectRatio.value = value
        prefs.edit().putBoolean(KEY_KEEP_ORIGINAL_ARTWORK_ASPECT_RATIO, value).apply()
    }

    fun setPlaylistDetailTitleNoWrap(value: Boolean) {
        playlistDetailTitleNoWrap.value = value
        prefs.edit().putBoolean(KEY_PLAYLIST_DETAIL_TITLE_NO_WRAP, value).apply()
    }

    fun setHidePlaylistPlayButtonLabel(value: Boolean) {
        hidePlaylistPlayButtonLabel.value = value
        prefs.edit().putBoolean(KEY_HIDE_PLAYLIST_PLAY_BUTTON_LABEL, value).apply()
    }

    fun setPlaylistTrackMenuUsesArtworkColor(value: Boolean) {
        playlistTrackMenuUsesArtworkColor.value = value
        prefs.edit().putBoolean(KEY_PLAYLIST_TRACK_MENU_ARTWORK_COLOR, value).apply()
    }

    fun setAddToPlaylistMenuUsesArtworkColor(value: Boolean) {
        addToPlaylistMenuUsesArtworkColor.value = value
        prefs.edit().putBoolean(KEY_ADD_TO_PLAYLIST_MENU_ARTWORK_COLOR, value).apply()
    }

    fun setShowCollectionSongArtwork(value: Boolean) {
        showCollectionSongArtwork.value = value
        prefs.edit().putBoolean(KEY_SHOW_COLLECTION_SONG_ARTWORK, value).apply()
    }

    fun setShowPlaylistSongArtwork(value: Boolean) {
        showPlaylistSongArtwork.value = value
        prefs.edit().putBoolean(KEY_SHOW_PLAYLIST_SONG_ARTWORK, value).apply()
    }

    fun setMiniPlayerArtworkColor(value: Boolean) {
        miniPlayerArtworkColor.value = value
        prefs.edit().putBoolean(KEY_MINI_PLAYER_ARTWORK_COLOR, value).apply()
    }

    fun setMiniPlayerPlayerBackgroundColor(value: Boolean) {
        miniPlayerPlayerBackgroundColor.value = value
        prefs.edit().putBoolean(KEY_MINI_PLAYER_PLAYER_BACKGROUND_COLOR, value).apply()
    }

    fun setMiniPlayerArtworkOutline(value: Boolean) {
        miniPlayerArtworkOutline.value = value
        prefs.edit().putBoolean(KEY_MINI_PLAYER_ARTWORK_OUTLINE, value).apply()
    }

    fun setMiniPlayerPreviousButton(value: Boolean) {
        miniPlayerPreviousButton.value = value
        prefs.edit().putBoolean(KEY_MINI_PLAYER_PREVIOUS_BUTTON, value).apply()
    }

    fun setMiniPlayerUseDoubleArrowSkipButtons(value: Boolean) {
        miniPlayerUseDoubleArrowSkipButtons.value = value
        prefs.edit().putBoolean(KEY_MINI_PLAYER_DOUBLE_ARROW_SKIP, value).apply()
    }

    fun setMiniPlayerSwipeUpExpands(value: Boolean) {
        miniPlayerSwipeUpExpands.value = value
        prefs.edit().putBoolean(KEY_MINI_PLAYER_SWIPE_UP_EXPANDS, value).apply()
    }

    fun setHideUnknownMiniPlayerArtist(value: Boolean) {
        hideUnknownMiniPlayerArtist.value = value
        prefs.edit().putBoolean(KEY_HIDE_UNKNOWN_MINI_PLAYER_ARTIST, value).apply()
    }

    fun setNavigationBarMatchesMiniPlayerColor(value: Boolean) {
        navigationBarMatchesMiniPlayerColor.value = value
        prefs.edit().putBoolean(KEY_NAV_BAR_MATCHES_MINI_PLAYER_COLOR, value).apply()
    }

    fun setNavigationBarPlayerBackgroundColor(value: Boolean) {
        navigationBarPlayerBackgroundColor.value = value
        prefs.edit().putBoolean(KEY_NAV_BAR_PLAYER_BACKGROUND_COLOR, value).apply()
    }

    fun setShowHomeTab(value: Boolean) {
        showHomeTab.value = value
        prefs.edit().putBoolean(KEY_SHOW_HOME_TAB, value).apply()
    }

    fun setShowExploreTab(value: Boolean) {
        showExploreTab.value = value
        prefs.edit().putBoolean(KEY_SHOW_EXPLORE_TAB, value).apply()
    }

    fun setShowLibraryTab(value: Boolean) {
        showLibraryTab.value = value
        prefs.edit().putBoolean(KEY_SHOW_LIBRARY_TAB, value).apply()
    }

    fun setClassicNavBar(value: Boolean) {
        classicNavBar.value = value
        prefs.edit().putBoolean(KEY_CLASSIC_NAV_BAR, value).apply()
    }

    fun setShowNavigationBar(value: Boolean) {
        showNavigationBar.value = value
        prefs.edit().putBoolean(KEY_SHOW_NAVIGATION_BAR, value).apply()
    }

    fun setHideNavigationBarLabels(value: Boolean) {
        hideNavigationBarLabels.value = value
        prefs.edit().putBoolean(KEY_HIDE_NAVIGATION_BAR_LABELS, value).apply()
    }

    fun setForceWhiteNavigationBar(value: Boolean) {
        forceWhiteNavigationBar.value = value
        prefs.edit().putBoolean(KEY_FORCE_WHITE_NAVIGATION_BAR, value).apply()
    }

    fun setLockBottomBarExpanded(value: Boolean) {
        lockBottomBarExpanded.value = value
        prefs.edit().putBoolean(KEY_LOCK_BOTTOM_BAR_EXPANDED, value).apply()
    }

    fun setKeepScreenOnDuringLyrics(value: Boolean) {
        keepScreenOnDuringLyrics.value = value
        prefs.edit().putBoolean(KEY_KEEP_SCREEN_ON_DURING_LYRICS, value).apply()
    }

    fun setHideLyricsStatusText(value: Boolean) {
        hideLyricsStatusText.value = value
        prefs.edit().putBoolean(KEY_HIDE_LYRICS_STATUS_TEXT, value).apply()
    }

    fun setHideLyricsTranslationProgress(value: Boolean) {
        hideLyricsTranslationProgress.value = value
        prefs.edit().putBoolean(KEY_HIDE_LYRICS_TRANSLATION_PROGRESS, value).apply()
    }

    fun setHideLyricsUnavailableLabel(value: Boolean) {
        hideLyricsUnavailableLabel.value = value
        prefs.edit().putBoolean(KEY_HIDE_LYRICS_UNAVAILABLE_LABEL, value).apply()
    }

    fun setShowLyricsCloseButton(value: Boolean) {
        showLyricsCloseButton.value = value
        prefs.edit().putBoolean(KEY_SHOW_LYRICS_CLOSE_BUTTON, value).apply()
    }

    fun setLiquidGlass(value: Boolean) {
        liquidGlass.value = value
        prefs.edit().putBoolean(KEY_LIQUID_GLASS, value).apply()
    }

    fun setHideQueueLabel(value: Boolean) {
        hideQueueLabel.value = value
        prefs.edit().putBoolean(KEY_HIDE_QUEUE_LABEL, value).apply()
    }

    fun setQueueHeadingMusicNoteIcon(value: Boolean) {
        queueHeadingMusicNoteIcon.value = value
        prefs.edit().putBoolean(KEY_QUEUE_HEADING_MUSIC_NOTE_ICON, value).apply()
    }

    fun setQueueHeadingItalicPlayQueue(value: Boolean) {
        queueHeadingItalicPlayQueue.value = value
        prefs.edit().putBoolean(KEY_QUEUE_HEADING_ITALIC, value).apply()
    }

    fun setQueueClearTrashIcon(value: Boolean) {
        queueClearTrashIcon.value = value
        prefs.edit().putBoolean(KEY_QUEUE_CLEAR_TRASH_ICON, value).apply()
    }

    fun setHideAutoPlayQueueSection(value: Boolean) {
        hideAutoPlayQueueSection.value = value
        prefs.edit().putBoolean(KEY_HIDE_AUTOPLAY_QUEUE_SECTION, value).apply()
    }

    fun setHideAutoPlayQueueDescription(value: Boolean) {
        hideAutoPlayQueueDescription.value = value
        prefs.edit().putBoolean(KEY_HIDE_AUTOPLAY_QUEUE_DESCRIPTION, value).apply()
    }

    fun setShowPlayHistorySongArtwork(value: Boolean) {
        showPlayHistorySongArtwork.value = value
        prefs.edit().putBoolean(KEY_SHOW_PLAY_HISTORY_SONG_ARTWORK, value).apply()
    }

    fun setShowTrackDurationInsteadOfRemaining(value: Boolean) {
        showTrackDurationInsteadOfRemaining.value = value
        prefs.edit().putBoolean(KEY_SHOW_TRACK_DURATION_INSTEAD_OF_REMAINING, value).apply()
    }

    fun setHideUnknownPlaylistArtist(value: Boolean) {
        hideUnknownPlaylistArtist.value = value
        prefs.edit().putBoolean(KEY_HIDE_UNKNOWN_PLAYLIST_ARTIST, value).apply()
    }

    fun setLocalSearchCollectionSongArtwork(value: Boolean) {
        localSearchCollectionSongArtwork.value = value
        prefs.edit().putBoolean(KEY_LOCAL_SEARCH_COLLECTION_SONG_ARTWORK, value).apply()
    }

    fun setMatchButtonAccentToArtwork(value: Boolean) {
        matchButtonAccentToArtwork.value = value
        prefs.edit().putBoolean(KEY_MATCH_BUTTON_ACCENT_TO_ARTWORK, value).apply()
    }

    fun setLyricsFontScale(value: Float) {
        val clamped = value.coerceIn(0.5f, 2f)
        lyricsFontScale.value = clamped
        prefs.edit().putFloat(KEY_LYRICS_FONT_SCALE, clamped).apply()
    }

    fun setLyricsTextAlignment(value: com.music.bitchord.ui.player.LyricsTextAlignment) {
        lyricsTextAlignment.value = value
        prefs.edit().putString(KEY_LYRICS_TEXT_ALIGNMENT, value.name).apply()
    }

    fun setPlaylistArtworkVibrancy(value: PlaylistArtworkVibrancy) {
        playlistArtworkVibrancy.value = value
        prefs.edit().putString(KEY_PLAYLIST_ARTWORK_VIBRANCY, value.name).apply()
    }

    fun setScreenOrientationMode(value: ScreenOrientationMode) {
        screenOrientationMode.value = value
        prefs.edit().putString(KEY_SCREEN_ORIENTATION_MODE, value.name).apply()
    }

    fun setMainNavigationTabOrder(value: MainNavigationTabOrder) {
        mainNavigationTabOrder.value = value
        prefs.edit().putString(KEY_MAIN_NAVIGATION_TAB_ORDER, value.name).apply()
    }

    fun setStartupTab(value: StartupTab) {
        startupTab.value = value
        prefs.edit().putString(KEY_STARTUP_TAB, value.name).apply()
    }

    fun setHideLyricsSavedMessage(value: Boolean) {
        hideLyricsSavedMessage.value = value
        prefs.edit().putBoolean(KEY_HIDE_LYRICS_SAVED_MESSAGE, value).apply()
    }

    fun setLocalTagOverride(key: String, value: LocalTagOverride) {
        localMusicTagOverrides.value = localMusicTagOverrides.value + (key to value)
        writeLocalMusicTagOverrides()
    }

    fun removeLocalTagOverrides(keys: List<String>) {
        if (keys.isEmpty()) return
        localMusicTagOverrides.value = localMusicTagOverrides.value - keys.toSet()
        writeLocalMusicTagOverrides()
    }

    private fun writeLocalMusicTagOverrides() {
        val root = org.json.JSONObject()
        for ((key, ov) in localMusicTagOverrides.value) {
            val item = org.json.JSONObject()
            item.put("title", ov.title)
            item.put("artist", ov.artist)
            item.put("album", ov.album)
            item.put("albumArtist", ov.albumArtist)
            ov.trackNumber?.let { item.put("track", it) }
            ov.discNumber?.let { item.put("disc", it) }
            item.put("genre", ov.genre)
            item.put("year", ov.year)
            root.put(key, item)
        }
        prefs.edit().putString(KEY_LOCAL_MUSIC_TAG_OVERRIDES, root.toString()).apply()
    }

    fun setLocalMusicViewType(value: LibraryViewType) {
        localMusicViewType.value = value
        prefs.edit().putString(KEY_LOCAL_MUSIC_VIEW_TYPE, value.name).apply()
    }

    fun setLibrarySectionViewType(value: LibraryViewType) {
        librarySectionViewType.value = value
        prefs.edit().putString(KEY_LIBRARY_SECTION_VIEW_TYPE, value.name).apply()
    }

    /** Shows or hides one kind of song in the Downloads list; the last one showing cannot be hidden. */
    fun setSeparateLocalFolders(value: Boolean) {
        separateLocalFolders.value = value
        prefs.edit().putBoolean(KEY_SEPARATE_LOCAL_FOLDERS, value).apply()
    }

    fun setFilterLocalMusic(value: Boolean) {
        filterLocalMusic.value = value
        prefs.edit().putBoolean(KEY_FILTER_LOCAL_MUSIC, value).apply()
    }

    fun toggleDownloadsTechnical() {
        val next = !downloadsTechnical.value
        downloadsTechnical.value = next
        prefs.edit().putBoolean(KEY_DOWNLOADS_TECHNICAL, next).apply()
    }

    /** Every kind of song showing again. */
    fun resetDownloadsSources() {
        downloadsSources.value = DEFAULT_DOWNLOADS_SOURCES
        prefs.edit().remove(KEY_DOWNLOADS_SOURCES).apply()
    }

    fun toggleDownloadsSource(source: DownloadsSource) {
        val current = downloadsSources.value
        val next = if (source in current) current - source else current + source
        if (next.isEmpty()) return
        downloadsSources.value = next
        prefs.edit().putString(KEY_DOWNLOADS_SOURCES, next.joinToString(",") { it.name }).apply()
    }

    fun setDownloadedMusicViewType(value: LibraryViewType) {
        downloadedMusicViewType.value = value
        prefs.edit().putString(KEY_DOWNLOADED_MUSIC_VIEW_TYPE, value.name).apply()
    }

    fun setLocalMusicFolderUri(value: String) {
        localMusicFolderUri.value = value
        dev.auden.library.folder.SongFolder.forget()
        com.music.bitchord.data.LocalCovers.bump()
        prefs.edit().putString(KEY_LOCAL_MUSIC_FOLDER_URI, value).apply()
    }

    fun setWebDavUrl(value: String) {
        val normalized = value.trim().trimEnd('/')
        webdavUrl.value = normalized
        prefs.edit().putString(KEY_WEBDAV_URL, normalized).apply()
        publishWebDavAuth()
    }

    fun setWebDavUsername(value: String) {
        val normalized = value.trim()
        webdavUsername.value = normalized
        prefs.edit().putString(KEY_WEBDAV_USERNAME, normalized).apply()
        publishWebDavAuth()
    }

    /** Writes through to the encrypted store; pass "" to forget. */
    fun setWebDavPassword(value: String) {
        webdavPassword.value = value
        authStore.webdavPassword = value.ifEmpty { null }
        publishWebDavAuth()
    }

    fun clearWebDav() {
        setWebDavUrl("")
        setWebDavUsername("")
        setWebDavPassword("")
    }

    fun setSmbHost(value: String) {
        val normalized = value.trim()
        smbHost.value = normalized
        prefs.edit().putString(KEY_SMB_HOST, normalized).apply()
        publishSmbAuth()
    }

    fun setSmbShare(value: String) {
        val normalized = value.trim().trim('/')
        smbShare.value = normalized
        prefs.edit().putString(KEY_SMB_SHARE, normalized).apply()
        publishSmbAuth()
    }

    fun setSmbBasePath(value: String) {
        val normalized = value.trim().trim('/')
        smbBasePath.value = normalized
        prefs.edit().putString(KEY_SMB_BASE_PATH, normalized).apply()
        publishSmbAuth()
    }

    fun setSmbUsername(value: String) {
        val normalized = value.trim()
        smbUsername.value = normalized
        prefs.edit().putString(KEY_SMB_USERNAME, normalized).apply()
        publishSmbAuth()
    }

    /** Writes through to the encrypted store; pass "" to forget. */
    fun setSmbPassword(value: String) {
        smbPassword.value = value
        authStore.smbPassword = value.ifEmpty { null }
        publishSmbAuth()
    }

    fun clearSmb() {
        setSmbHost("")
        setSmbShare("")
        setSmbBasePath("")
        setSmbUsername("")
        setSmbPassword("")
    }

    private fun publishSmbAuth() {
        if (!this::prefs.isInitialized || !this::authStore.isInitialized) return
        com.music.bitchord.data.smb.SmbAuth.update(
            smbHost.value,
            smbShare.value,
            smbBasePath.value,
            smbUsername.value,
            smbPassword.value,
        )
    }

    private fun publishWebDavAuth() {
        if (!this::prefs.isInitialized || !this::authStore.isInitialized) return
        com.music.bitchord.data.webdav.WebDavAuth.update(
            webdavUrl.value,
            webdavUsername.value,
            webdavPassword.value,
        )
    }

    private fun readLocalMusicSort(key: String): LocalMusicSort =
        prefs.getString(key, null)
            ?.let { saved -> LocalMusicSort.entries.firstOrNull { it.name == saved } }
            ?: LocalMusicSort.TITLE_ASC

    private fun readLibraryViewType(key: String): LibraryViewType =
        prefs.getString(key, null)
            ?.let { saved -> LibraryViewType.entries.firstOrNull { it.name == saved } }
            ?: LibraryViewType.LIST

    /**
     * Pins or unpins [browseId], returning whether it is pinned afterwards.
     *
     * Pinning past [MAX_PINNED_PLAYLISTS] is refused rather than evicting the
     * oldest pin: a silent swap would mean a playlist someone pinned on purpose
     * disappears from the row without them ever having touched it, the moment
     * they pin a sixth. Unpinning always succeeds.
     */
    fun togglePinnedPlaylist(browseId: String): Boolean {
        val current = pinnedPlaylists.value
        val updated = when {
            browseId in current -> current - browseId
            current.size >= MAX_PINNED_PLAYLISTS -> return false
            else -> current + browseId
        }
        pinnedPlaylists.value = updated
        prefs.edit().putString(KEY_PINNED_PLAYLISTS, updated.joinToString(",")).apply()
        return browseId in updated
    }

    /** False until [init]: the pins (and every other setting) are still their defaults. */
    val isReady: Boolean get() = this::prefs.isInitialized

    /**
     * A linked device's pins: [change] is handed the pins as they are now and returns the new ones, which are on
     * disk when this returns; false when they could not be written.
     */
    fun changePinnedPlaylists(change: (List<String>) -> List<String>): Boolean {
        if (!isReady) return false
        var updated = emptyList<String>()
        pinnedPlaylists.update { change(it).also { next -> updated = next } }
        return prefs.edit().putString(KEY_PINNED_PLAYLISTS, updated.joinToString(",")).commit()
    }

    private fun readDetailSongSorts(): Map<String, SongSort> =
        prefs.getString(KEY_DETAIL_SONG_SORTS, null)
            ?.split(",")
            ?.mapNotNull { entry ->
                val id = entry.substringBefore('=', "")
                val sort = SongSort.entries.firstOrNull { it.name == entry.substringAfter('=', "") }
                if (id.isBlank() || sort == null) null else id to sort
            }
            ?.toMap()
            ?: emptyMap()

    private fun readGridColumns(): Map<String, Int> =
        prefs.getString(KEY_GRID_COLUMNS, null)
            ?.split(",")
            ?.mapNotNull { entry ->
                val surface = entry.substringBefore('=', "")
                val count = entry.substringAfter('=', "").toIntOrNull()
                if (surface.isBlank() || count == null) null else surface to count
            }
            ?.toMap()
            ?: emptyMap()

    private fun readLocalMusicTagOverrides(): Map<String, LocalTagOverride> {
        val stored = prefs.getString(KEY_LOCAL_MUSIC_TAG_OVERRIDES, null) ?: return emptyMap()
        return runCatching {
            val root = org.json.JSONObject(stored)
            val out = LinkedHashMap<String, LocalTagOverride>()
            val keys = root.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                val item = root.optJSONObject(key) ?: continue
                out[key] = LocalTagOverride(
                    title = item.optString("title"),
                    artist = item.optString("artist"),
                    album = item.optString("album"),
                    albumArtist = item.optString("albumArtist"),
                    trackNumber = if (item.has("track")) item.optInt("track") else null,
                    discNumber = if (item.has("disc")) item.optInt("disc") else null,
                    genre = item.optString("genre"),
                    year = item.optString("year"),
                )
            }
            out
        }.getOrDefault(emptyMap())
    }

    private fun readPinnedPlaylists(): List<String> {
        val stored = prefs.getString(KEY_PINNED_PLAYLISTS, null) ?: return emptyList()
        return stored.split(",").filter { it.isNotBlank() }
    }

    /** Forgets the account: token and cached profile. */
    fun clearDiscordAccount() {
        setDiscordToken("")
        setDiscordAccount("", "", null)
    }

    // ── Backup ──────────────────────────────────────────────────────────────

    /**
     * Every stored preference, for an export.
     *
     * Read off the preference file wholesale rather than assembled from the
     * flows above, so a setting added in a later build is in the backup the day
     * it is added instead of the day somebody remembers to list it here. What is
     * *left out* is therefore the part worth stating explicitly, and it is
     * [SECRETS]: an export is a file the user is about to put in Drive or a
     * chat, and a scrobbler session key or an API secret in it is a credential
     * that has left the device in plain text. Signing back in after a restore is
     * a minute; a leaked session key is not recoverable at all.
     *
     * The Discord token is not here for the same reason and one more: it never
     * reaches this file. It lives in the encrypted store — see [AuthStore] — and
     * so does the YouTube cookie, which means neither can be exported by
     * accident.
     */
    fun exportPrefs(): Map<String, Any?> {
        if (!this::prefs.isInitialized) return emptyMap()
        return prefs.all.filterKeys { it !in SECRETS && it !in DEVICE_LOCAL }
    }

    /**
     * Replaces the preference file with [values] and re-reads it.
     *
     * A replace, not a merge: a partial restore leaves a device holding half of
     * one configuration and half of another, which is the one outcome nobody
     * asked for. Keys in [SECRETS] survive untouched — they were never in the
     * file being restored from, and clearing them would sign the user out of
     * services the backup has nothing to say about.
     */
    fun importPrefs(values: Map<String, Any?>) {
        if (!this::prefs.isInitialized) return
        val kept = prefs.all.filterKeys { it in SECRETS || it in DEVICE_LOCAL }
        prefs.edit().apply {
            clear()
            val incoming = values.filterKeys { it !in SECRETS && it !in DEVICE_LOCAL }
            (kept + incoming).forEach { (key, value) ->
                when (value) {
                    is Boolean -> putBoolean(key, value)
                    is Int -> putInt(key, value)
                    is Long -> putLong(key, value)
                    is Float -> putFloat(key, value)
                    is String -> putString(key, value)
                    is Set<*> -> putStringSet(key, value.filterIsInstance<String>().toSet())
                    else -> Unit
                }
            }
        }.apply()
        reload()
    }

    /**
     * Preferences an export must not carry — credentials, not configuration.
     * See [exportPrefs].
     */
    private val SECRETS = setOf(
        KEY_LASTFM_SESSION_KEY,
        KEY_LASTFM_API_KEY,
        KEY_LASTFM_SECRET,
        KEY_LISTENBRAINZ_TOKEN,
        KEY_RESONANCE_API_KEY,
        KEY_SPOTIFY_SPDC_TOKEN,
        KEY_PROXY_PASSWORD,
    )

    /**
     * Preferences that describe *this device* rather than this configuration,
     * and so are neither exported nor overwritten by an import.
     *
     * [Downloads][com.music.bitchord.download.Downloads] keeps its record of
     * what is saved in this same preference file, and that record is a list of
     * files on this phone's storage. Carrying it into a backup would restore a
     * folder full of tracks that are not here; clearing it on import would leave
     * the files on disk with nothing pointing at them, which is worse — the
     * Downloads page would read as empty while the space stayed used.
     */
    private val DEVICE_LOCAL = setOf(
        "downloaded_tracks",
        "downloaded_tracks_metadata",
        "downloaded_collections",
        KEY_LOCAL_MUSIC_FOLDER_URI,
        KEY_LAST_VERSION_CODE,
        KEY_ONBOARDING_COMPLETE,
        // Jobs waiting on this device's files and network; QueueStore owns the key.
        "download_queue_v1",
    )

    const val DEFAULT_CACHE_LIMIT_BYTES = 512L * 1024 * 1024
    const val MAX_CACHE_LIMIT_BYTES = 10L * 1024 * 1024 * 1024

    /** The cache limit with no ceiling: only free storage bounds it. */
    const val UNLIMITED_CACHE_LIMIT_BYTES = Long.MAX_VALUE

    const val MIN_LYRICS_OFFSET_MS = -5_000
    const val MAX_LYRICS_OFFSET_MS = 5_000

    const val DEFAULT_UPGRADE_LENGTH_SLACK_SECONDS = 5
    const val MIN_UPGRADE_LENGTH_SLACK_SECONDS = 0
    const val MAX_UPGRADE_LENGTH_SLACK_SECONDS = 10

    private const val DEFAULT_PERFORMANCE_REFRESH_RATE = 120

    private fun normalizePerformanceRefreshRate(value: Int): Int =
        value.takeIf { it in 50..240 } ?: DEFAULT_PERFORMANCE_REFRESH_RATE

    fun normalizeSignatureApiUrl(raw: String): String =
        raw.trim().trimEnd('/').take(500)

    private const val KEY_QUALITY_LEGACY = "audio_quality"
    private const val KEY_QUALITY_WIFI = "audio_quality_wifi"
    private const val KEY_QUALITY_CELLULAR = "audio_quality_cellular"
    private const val KEY_UPGRADE_LENGTH_SLACK_SECONDS = "upgrade_length_slack_seconds"
    private const val KEY_QUALITY_DOWNLOAD = "audio_quality_download"
    private const val KEY_WIFI_ONLY_DOWNLOADS = "wifi_only_downloads"
    private const val KEY_EXPORT_DOWNLOADS = "export_downloads"
    private const val KEY_DOWNLOAD_TEMPLATE = "download_template"
    private const val KEY_LYRICS_DOWNLOAD_EXTRAS = "lyrics_download_extras"
    private const val KEY_DOWNLOAD_CONCURRENCY = "download_concurrency"
    private const val KEY_LOSSLESS = "lossless_audio"
    private const val KEY_SYNC_DOWNLOADED_PLAYLISTS = "sync_downloaded_playlists"
    private const val KEY_DOWNLOAD_CANVAS = "download_canvas"
    private const val KEY_YTMUSIC_LISTENS = "ytmusic_listens"
    private const val KEY_DOWNLOAD_ANIMATED_COVERS = "download_animated_covers"
    private const val KEY_CROSSFADE = "crossfade_seconds"
    private const val KEY_SMART_FADE = "smart_fade_enabled"
    private const val KEY_HAPTIC_FEEDBACK = "haptic_feedback_enabled"
    private const val KEY_AUTOMIX_TRANSITION = "automix_transition"
    private const val KEY_AUTOMIX_PERFORMANCE_MODE = "automix_performance_mode"
    private const val KEY_SKIP_SILENCE = "skip_silence"
    private const val KEY_OUTPUT_PCM_MODE = "output_pcm_mode"
    private const val KEY_PREFER_USB_DAC = "prefer_usb_dac"
    private const val KEY_BIT_PERFECT_MODE = "bit_perfect_mode"
    private const val KEY_USB_ALLOW_FIXED_VOLUME = "usb_allow_fixed_volume"
    private const val KEY_CONVERT_FOR_LIMITED_DAC = "convert_for_limited_dac"
    private const val KEY_LOUDNESS_NORMALIZATION = "loudness_normalization"
    private const val KEY_LOUDNESS_OFF_ON_SPEAKER = "loudness_off_on_speaker"
    private const val KEY_DOLBY_ATMOS = "dolby_atmos"
    private const val KEY_DIRECT_SOURCE_STREAM = "direct_source_stream"
    private const val KEY_YOUTUBE_PREMIUM_AUDIO = "youtube_premium_audio"
    private const val KEY_LAST_NOW_PLAYING_AUTO_POST = "last_now_playing_auto_post"
    private const val KEY_LYRICS_CARD_LOGO = "lyrics_card_logo"
    private const val KEY_SPATIAL_AUDIO = "spatial_audio"
    private const val KEY_EQ_ENABLED = "equalizer_enabled"
    private const val KEY_EQ_MODE = "equalizer_mode"
    private const val KEY_EQ_TONE_X = "equalizer_tone_x"
    private const val KEY_EQ_TONE_Y = "equalizer_tone_y"
    private const val KEY_EQ_FOCUSED = "equalizer_focused"
    private const val KEY_EQ_BALANCE = "equalizer_balance"
    private const val KEY_EQ_BANDS = "equalizer_bands"
    private const val KEY_SPEED = "playback_speed"
    private const val KEY_PITCH_SHIFT = "playback_pitch_shift"
    private const val KEY_REVERB = "playback_reverb"
    private const val KEY_MUFFLE = "playback_muffle"
    private const val KEY_CIRCLE = "playback_circle"
    private const val KEY_FX_LOCK = "playback_fx_lock"
    private const val KEY_THEME = "theme_mode"
    private const val KEY_APP_FONT = "app_font"
    private const val KEY_APP_FONT_BOLD = "app_font_bold"
    private const val KEY_AUTOPLAY = "autoplay"
    private const val KEY_SHUFFLE_ENABLED = "shuffle_enabled"
    private const val KEY_REPEAT_MODE = "repeat_mode"
    private const val KEY_NERD_STATS = "show_nerd_stats"
    private const val KEY_CONNECT_ENABLED = "connect_enabled"
    private const val KEY_CONNECT_PLAYBACK = "connect_playback"
    private const val KEY_CACHE_LIMIT = "audio_cache_limit_bytes"
    private const val KEY_BACKDROP_MOTION = "backdrop_motion"
    // Read only, to carry the old switch's answer over.
    private const val KEY_REACTIVE_BACKDROP = "reactive_backdrop"
    private const val KEY_REDUCE_ANIMATION = "reduce_animation"
    private const val KEY_ONBOARDING_COMPLETE = "onboarding_complete"
    private const val KEY_DIWALI_GREETING_SHOWN = "diwali_greeting_2026_shown"
    private const val KEY_HIGH_PERFORMANCE_MODE = "high_performance_mode"
    private const val KEY_PERFORMANCE_REFRESH_RATE = "performance_refresh_rate"
    private const val KEY_STOP_ON_TASK_REMOVED = "stop_on_task_removed"
    private const val KEY_HIDE_VOLUME_BAR = "hide_volume_bar"
    private const val KEY_AUTO_PLAY_ON_BLUETOOTH_CONNECTION = "auto_play_on_bluetooth_connection"
    private const val KEY_HIDE_PLAYER_HANDLE = "hide_player_handle"
    private const val KEY_KEEP_SCREEN_ON = "keep_screen_on"
    private const val KEY_HIDE_MINI_LYRICS = "hide_mini_lyrics"
    private const val KEY_HIDE_STATUS_BAR_IN_PLAYER = "hide_status_bar_in_player"
    private const val KEY_HIDE_SONG_STATUS = "hide_song_status"
    private const val KEY_SHOW_QUEUE_HISTORY = "show_queue_history"
    private const val KEY_SWIPE_TO_PLAY_NEXT = "swipe_to_play_next"
    private const val KEY_SWIPE_COVER_TO_SKIP = "swipe_cover_to_skip"
    private const val KEY_DONT_REPEAT_SUGGESTIONS = "dont_repeat_suggestions"
    private const val KEY_PREFER_MUSIC_ONLY = "prefer_music_only"
    private const val KEY_HIDE_RECENTS = "hide_recents"
    private const val KEY_HIDE_HOME_VIDEOS = "hide_home_videos"
    private const val KEY_HIDE_TOP_PICKS = "hide_top_picks"
    private const val KEY_HIDE_HOME_MOODS = "hide_home_moods"
    private const val KEY_SQUARE_VIDEO_THUMBNAILS = "square_video_thumbnails"
    private const val KEY_SMART_VERSION_ALIGNMENT = "smart_version_alignment"
    private const val KEY_REDUCE_BLUR = "reduce_dynamic_blur"
    private const val KEY_DISABLE_BLEND_EFFECTS = "disable_blend_effects"
    private const val KEY_GLASS_OPACITY = "glass_opacity"
    private const val KEY_GLASS_ACCENT_TINT = "glass_accent_tint"
    private const val KEY_GLASS_STYLE = "glass_style"
    private const val KEY_SOLID_TRANSPARENCY = "solid_transparency"
    private const val KEY_LIGHT_GLASS = "light_glass"
    private const val KEY_BETA_UPDATES = "beta_updates"
    private const val KEY_WELCOME_SEEN = "welcome_seen"
    private const val KEY_LIBRARY_NOTICE_SEEN = "library_notice_seen"

    /** Names the welcome in the saved setting: a new welcome for a later update is a new id. */
    private const val WELCOME_ID = "rebrand-2"
    private const val KEY_LYRICS_BLUR = "lyrics_blur"
    private const val KEY_SHOW_DJ_TAB = "show_dj_tab"
    private const val KEY_ADDONS_ENABLED = "addons_enabled"
    private const val KEY_DJ_ENABLED = "dj_enabled"
    private const val KEY_FLOW_ENABLED = "flow_enabled"
    private const val KEY_SHOW_FLOW_CARD = "show_flow_card"
    private const val KEY_WAVEFORM_SEEK_BAR = "waveform_seek_bar"
    private const val KEY_PLAY_ALONG_NEURAL_MODEL = "play_along_neural_model"
    private const val KEY_QUEUE_TIDY_AUTO = "queue_tidy_auto"
    private const val KEY_SAME_SONG_LINKS = "same_song_links"
    private const val KEY_MILKDROP_VISUALIZER = "milkdrop_visualizer_enabled"
    private const val KEY_VOCAL_SEPARATION_ENABLED = "vocal_separation_enabled"
    private const val KEY_REPLAYGAIN_ENABLED = "replaygain_enabled"
    private const val KEY_EBU_R128_ENABLED = "ebu_r128_enabled"
    private const val KEY_EBU_R128_TARGET_LUFS = "ebu_r128_target_lufs"
    private const val KEY_VOLUME_BOOST_ENABLED = "volume_boost_enabled"
    private const val KEY_VOLUME_BOOST_DB = "volume_boost_db"
    private const val KEY_AB_REPEAT_ENABLED = "ab_repeat_enabled"
    private const val KEY_SPONSOR_BLOCK_ENABLED = "sponsor_block_enabled"
    private const val KEY_SPONSOR_BLOCK_CATEGORIES = "sponsor_block_categories"
    private const val KEY_SHOW_EMBEDDED_COMMENT = "show_embedded_comment"
    private const val KEY_HOME_ANALYSIS_ENABLED = "home_analysis_enabled"
    private const val KEY_SURROUND_360 = "surround_360_enabled"
    private const val KEY_PANORAMA_360 = "panorama_360_enabled"
    private const val KEY_REPLAYGAIN_ALBUM_MODE = "replaygain_album_mode"
    private const val KEY_REPLAYGAIN_LEVELING_MODE = "replaygain_leveling_mode"
    private const val KEY_REPLAYGAIN_PREAMP_DB = "replaygain_preamp_db"
    private const val KEY_REPLAYGAIN_PREVENT_CLIPPING = "replaygain_prevent_clipping"
    private const val KEY_CONVOLUTION_EQ_ENABLED = "convolution_eq_enabled"
    private const val KEY_CONVOLUTION_EQ_IMPULSE_NAME = "convolution_eq_impulse_name"
    private const val KEY_PARAMETRIC_EQ_CONFIG_JSON = "parametric_eq_config_json"
    private const val KEY_STEREO_WIDTH_ENABLED = "stereo_width_enabled"
    private const val KEY_DAR_PCM_UPSAMPLING_ENABLED = "dar_pcm_upsampling_enabled"
    private const val KEY_DSEE_HX_ENABLED = "dsee_hx_enabled"
    private const val KEY_STEREO_WIDTH_PERCENT = "stereo_width_percent"
    private const val KEY_PARAMETRIC_EQ_PRESETS_JSON = "parametric_eq_presets_json"
    private const val KEY_DLNA_RENDERER_ENABLED = "dlna_renderer_enabled"
    private const val KEY_SHOW_LIBRARY_STATS = "show_library_stats"
    private const val KEY_RECENT_SOURCES = "recent_sources"
    /** Kept well past the dozen Recents shows, so "My playlists" can be ordered by when each was last played. */
    private const val MAX_RECENT_SOURCES = 100
    private const val KEY_LIBRARY_LINK_ORDER = "library_link_order"
    private const val KEY_LIBRARY_HIDDEN_LINKS = "library_hidden_links"
    private const val KEY_LIBRARY_RECENTS_MODE = "library_recents_mode"
    private const val KEY_LYRICS_BLUR_AMOUNT = "lyrics_blur_amount"
    private const val KEY_ACCENT_COLOR = "accent_color"
    const val DEFAULT_LYRICS_BLUR_AMOUNT = 65
    private const val KEY_LYRICS_OFFSET_MS = "lyrics_offset_ms"
    private const val KEY_FLOATING_LYRICS = "floating_lyrics"
    private const val KEY_FLOATING_LYRICS_LOCKED = "floating_lyrics_locked"
    private const val KEY_FLOATING_LYRICS_SIZE = "floating_lyrics_size"
    private const val KEY_FLOATING_LYRICS_OPACITY = "floating_lyrics_opacity"
    private const val KEY_FLOATING_LYRICS_PINNED = "floating_lyrics_pinned"
    private const val KEY_FLOATING_LYRICS_NEXT_LINE = "floating_lyrics_next_line"
    private const val KEY_FLOATING_LYRICS_EDGE = "floating_lyrics_edge"
    private const val KEY_FLOATING_LYRICS_OFFSET = "floating_lyrics_offset"
    private const val KEY_TRANSLATION_LANGUAGE = "translation_language"
    private const val KEY_ANIMATED_CANVAS = "animated_canvas"
    private const val KEY_BACKGROUND_VIDEO = "background_video"
    private const val KEY_CANVAS_OVER_CELLULAR = "canvas_over_cellular"
    private const val KEY_SPOTIFY_CANVAS_AUTO_HIDE = "spotify_canvas_auto_hide"
    private const val KEY_PRIORITIZE_SPOTIFY_CANVAS = "prioritize_spotify_canvas"
    private const val KEY_SIGNATURE_API_ENABLED = "signature_api_enabled"
    private const val KEY_SIGNATURE_API_URL = "signature_api_url"
    private const val KEY_COVER_MODE = "cover_mode"
    private const val KEY_FULL_BLEED_ARTWORK = "full_bleed_artwork"
    private const val KEY_HOME_LOCAL_SHELVES = "home_local_shelves"
    private const val KEY_HOME_LOCAL_WEIGHT = "home_local_weight"
    private const val KEY_DJ_VOICE = "dj_voice"
    private const val KEY_DJ_CHATTY = "dj_chatty"
    private const val KEY_DJ_LANGUAGE = "dj_language"
    private const val KEY_DJ_BLOCK_SIZE = "dj_block_size"
    private const val KEY_FULL_BLEED_DETAIL_ARTWORK = "full_bleed_detail_artwork"
    private const val KEY_ARTWORK_ZOOM_SCALE = "artwork_zoom_scale"
    private const val KEY_ARTWORK_MELT_WIDTH = "artwork_melt_width"
    private const val KEY_ARTWORK_MELT_BLUR = "artwork_melt_blur"
    private const val KEY_PLAYER_TITLE_FONT_SIZE = "player_title_font_size"
    private const val KEY_PLAYER_ARTIST_FONT_SIZE = "player_artist_font_size"
    private const val KEY_PLAYER_PLAY_PAUSE_ICON_SIZE = "player_play_pause_icon_size"
    private const val KEY_PLAYER_SEEK_BAR_THICKNESS = "player_seek_bar_thickness"
    private const val KEY_PLAYER_VOLUME_BAR_THICKNESS = "player_volume_bar_thickness"
    private const val KEY_PLAYER_ACTION_BUTTON_SPACING = "player_action_button_spacing"
    private const val KEY_PLAYER_TRANSPORT_BUTTON_SPACING = "player_transport_button_spacing"
    private const val KEY_PLAYER_BOTTOM_ACTIONS_VERTICAL_OFFSET = "player_bottom_actions_vertical_offset"
    private const val KEY_PLAYER_TRANSPORT_VERTICAL_OFFSET = "player_transport_vertical_offset"
    private const val KEY_PLAYER_SEEK_BAR_VERTICAL_OFFSET = "player_seek_bar_vertical_offset"
    private const val KEY_PLAYER_VOLUME_BAR_VERTICAL_OFFSET = "player_volume_bar_vertical_offset"
    private const val KEY_PLAYER_LYRICS_STRIP_VERTICAL_OFFSET = "player_lyrics_strip_vertical_offset"
    private const val KEY_PLAYER_OUTER_ACTION_CONTROL_SCALE = "player_outer_action_control_scale"
    private const val KEY_ALBUM_DETAIL_PLAY_BUTTON_SCALE = "album_detail_play_button_scale"
    private const val KEY_PLAYLIST_DETAIL_PLAY_BUTTON_SCALE = "playlist_detail_play_button_scale"
    private const val KEY_ARTWORK_BACKDROP_BLUR = "artwork_backdrop_blur"
    private const val KEY_FULL_BLEED_ARTWORK_BOTTOM_BLUR = "full_bleed_artwork_bottom_blur"
    private const val KEY_HIDE_PLAYER_ARTIST = "hide_player_artist"
    private const val KEY_HIDE_PLAYER_HEADER_DURING_LYRICS = "hide_player_header_during_lyrics"
    private const val KEY_HIDE_UNKNOWN_PLAYER_ARTIST = "hide_unknown_player_artist"
    private const val KEY_HIDE_LOSSLESS_LABEL = "hide_lossless_label"
    private const val KEY_SHOW_STATUS_BAR = "show_status_bar"
    private const val KEY_INSTANT_STATUS_BAR_ON_PLAYER_CLOSE = "instant_status_bar_on_player_close"
    private const val KEY_CENTER_PLAYER_TRACK_INFO = "center_player_track_info"
    private const val KEY_KEEP_ARTWORK_FULL_SIZE_WHEN_PAUSED = "keep_artwork_full_size_when_paused"
    private const val KEY_EXPAND_FULL_SCREEN_ARTWORK_WHEN_VOLUME_BAR_HIDDEN = "expand_full_screen_artwork_when_volume_bar_hidden"
    private const val KEY_ARTWORK_TAP_OPENS_LYRICS = "artwork_tap_opens_lyrics"
    private const val KEY_AUTO_SHOW_LYRICS_ON_PLAYBACK = "auto_show_lyrics_on_playback"
    private const val KEY_PLAYER_GESTURES_ENABLED = "player_gestures_enabled"
    private const val KEY_PLAYER_PLAY_PAUSE_ANIMATION = "player_play_pause_animation"
    private const val KEY_PLAYER_SKIP_ANIMATIONS = "player_skip_animations"
    private const val KEY_PLAYER_ARTWORK_TRANSITION = "player_artwork_transition"
    private const val KEY_REPEAT_BUTTON_USES_REFERENCE_ICON = "repeat_button_uses_reference_icon"
    private const val KEY_FROSTED_PLAYER_DETAILS = "frosted_player_details"
    private const val KEY_LARGER_FULL_BLEED_ARTWORK = "larger_full_bleed_artwork"
    private const val KEY_DETAILS_SHEET_ARTWORK_BACKDROP = "details_sheet_artwork_backdrop"
    // Read under a fresh key from the fold flight on: the visibility gate itself landed
    // the day before (the player reading its fine settings), and a stored set missing
    // REPEAT quietly took the repeat pill out of the queue — a row tap while browsing
    // the new settings was enough. Starting the set over puts every control back on
    // the surface, as the pills shipped upstream; the toggles write the new key.
    private const val KEY_VISIBLE_PLAYER_CONTROLS = "visible_player_controls_v2"
    private const val KEY_HIDDEN_PLAYER_DETAILS_ACTIONS = "hidden_player_details_actions"
    private const val KEY_PLAYER_THEME = "player_theme"
    private const val KEY_LEGACY_MESH_GRADIENT = "legacy_mesh_gradient"
    private const val KEY_LAST_PLAYER_SCREEN = "last_player_screen"
    private const val KEY_SYNCED_LYRICS = "synced_lyrics"
    private const val KEY_LYRICS_SOURCES = "lyrics_sources"
    private const val KEY_LYRICS_SOURCES_SEEN = "lyrics_sources_seen"
    private const val KEY_LYRICS_SOURCE_ORDER = "lyrics_source_order"
    private const val KEY_LYRICS_FAVORITES = "lyrics_favorites"
    private const val KEY_PRIORITIZE_SYLLABLE_SYNC = "prioritize_syllable_sync"
    private const val KEY_REPLAY_GENRES = "replay_genres"
    private const val KEY_FILTER_NON_MUSIC_AUDIO = "filter_non_music_audio"
    private const val KEY_SHOW_CACHE_FOLDER = "show_cache_folder"
    private const val KEY_LOCAL_MUSIC_SORT = "local_music_sort"
    private const val KEY_DOWNLOADED_MUSIC_SORT = "downloaded_music_sort"
    private const val KEY_DOWNLOADS_SOURCES = "downloads_sources"
    private const val KEY_DOWNLOADS_TECHNICAL = "downloads_technical"
    private const val KEY_SEPARATE_LOCAL_FOLDERS = "separate_local_folders"
    private const val KEY_FILTER_LOCAL_MUSIC = "filter_local_music"
    private const val KEY_LIBRARY_SORT = "library_sort"
    private const val KEY_LIBRARY_SECTION_VIEW_TYPE = "library_section_view_type"
    private const val KEY_DETAIL_SONG_SORTS = "detail_song_sorts"
    private const val KEY_GRID_COLUMNS = "grid_columns"
    private const val KEY_LOCAL_ALBUM_SORT = "local_album_sort"
    private const val KEY_LOCAL_ARTIST_SORT = "local_artist_sort"
    private const val KEY_DOWNLOADED_ALBUM_SORT = "downloaded_album_sort"
    private const val KEY_DOWNLOADED_ARTIST_SORT = "downloaded_artist_sort"
    private const val KEY_LIBRARY_FAVORITE_SONG_SORT = "library_favorite_song_sort"
    private const val KEY_HIDE_LIBRARY_NEW_PLAYLIST_TAP_LABEL = "hide_library_new_playlist_tap_label"
    private const val KEY_FROSTED_LIBRARY_NEW_PLAYLIST_MENU = "frosted_library_new_playlist_menu"
    private const val KEY_FROSTED_LIBRARY_OVERFLOW_MENU = "frosted_library_overflow_menu"
    private const val KEY_LIBRARY_GRID_PLAYLIST_MENU_ARTWORK_COLOR = "library_grid_playlist_menu_artwork_color"
    private const val KEY_STOP_LIBRARY_AT_SCROLL_BOUNDS = "stop_library_at_scroll_bounds"
    private const val KEY_KEEP_MUSIC_LIBRARY_TOP_BAR_HIDDEN_UNTIL_TOP = "keep_music_library_top_bar_hidden_until_top"
    private const val KEY_PIN_MUSIC_LIBRARY_TOP_BAR = "pin_music_library_top_bar"
    private const val KEY_HIDE_STATUS_BAR_IN_LIBRARY_PLAYLISTS = "hide_status_bar_in_library_playlists"
    private const val KEY_CENTER_ARTIST_DETAIL_NAME = "center_artist_detail_name"
    private const val KEY_ARTIST_DETAIL_ACTIONS_LIQUID_GLASS = "artist_detail_actions_liquid_glass"
    private const val KEY_PLAYLIST_DETAIL_LIQUID_GLASS_BUTTONS = "playlist_detail_liquid_glass_buttons"
    private const val KEY_ARTIST_DETAIL_MOST_PLAYED_LABEL_AS_TRACKS = "artist_detail_most_played_label_as_tracks"
    private const val KEY_SHUFFLE_ARTIST_ALBUMS = "shuffle_artist_albums"
    private const val KEY_HIDE_COLLECTION_TOP_BAR = "hide_collection_top_bar"
    private const val KEY_WHITE_COLLECTION_ACTION_BUTTONS = "white_collection_action_buttons"
    private const val KEY_KEEP_COLLECTION_ARTWORK_ASPECT_RATIO = "keep_collection_artwork_aspect_ratio"
    private const val KEY_KEEP_ORIGINAL_ARTWORK_ASPECT_RATIO = "keep_original_artwork_aspect_ratio"
    private const val KEY_PLAYLIST_DETAIL_TITLE_NO_WRAP = "playlist_detail_title_no_wrap"
    private const val KEY_HIDE_PLAYLIST_PLAY_BUTTON_LABEL = "hide_playlist_play_button_label"
    private const val KEY_PLAYLIST_TRACK_MENU_ARTWORK_COLOR = "playlist_track_menu_artwork_color"
    private const val KEY_ADD_TO_PLAYLIST_MENU_ARTWORK_COLOR = "add_to_playlist_menu_artwork_color"
    private const val KEY_SHOW_COLLECTION_SONG_ARTWORK = "show_collection_song_artwork"
    private const val KEY_SHOW_PLAYLIST_SONG_ARTWORK = "show_playlist_song_artwork"
    private const val KEY_MINI_PLAYER_ARTWORK_COLOR = "mini_player_artwork_color"
    private const val KEY_MINI_PLAYER_PLAYER_BACKGROUND_COLOR = "mini_player_player_background_color"
    private const val KEY_MINI_PLAYER_ARTWORK_OUTLINE = "mini_player_artwork_outline"
    private const val KEY_MINI_PLAYER_PREVIOUS_BUTTON = "mini_player_previous_button"
    private const val KEY_MINI_PLAYER_DOUBLE_ARROW_SKIP = "mini_player_double_arrow_skip"
    private const val KEY_MINI_PLAYER_SWIPE_UP_EXPANDS = "mini_player_swipe_up_expands"
    private const val KEY_HIDE_UNKNOWN_MINI_PLAYER_ARTIST = "hide_unknown_mini_player_artist"
    private const val KEY_NAV_BAR_MATCHES_MINI_PLAYER_COLOR = "nav_bar_matches_mini_player_color"
    private const val KEY_NAV_BAR_PLAYER_BACKGROUND_COLOR = "nav_bar_player_background_color"
    private const val KEY_SHOW_HOME_TAB = "show_home_tab"
    private const val KEY_SHOW_EXPLORE_TAB = "show_explore_tab"
    private const val KEY_SHOW_LIBRARY_TAB = "show_library_tab"
    private const val KEY_MAIN_NAVIGATION_TAB_ORDER = "main_navigation_tab_order"
    private const val KEY_STARTUP_TAB = "startup_tab"
    private const val KEY_CLASSIC_NAV_BAR = "classic_nav_bar"
    private const val KEY_SHOW_NAVIGATION_BAR = "show_navigation_bar"
    private const val KEY_HIDE_NAVIGATION_BAR_LABELS = "hide_navigation_bar_labels"
    private const val KEY_FORCE_WHITE_NAVIGATION_BAR = "force_white_navigation_bar"
    private const val KEY_LOCK_BOTTOM_BAR_EXPANDED = "lock_bottom_bar_expanded"
    private const val KEY_KEEP_SCREEN_ON_DURING_LYRICS = "keep_screen_on_during_lyrics"
    private const val KEY_LYRICS_FONT_SCALE = "lyrics_font_scale"
    private const val KEY_LYRICS_TEXT_ALIGNMENT = "lyrics_text_alignment"
    private const val KEY_HIDE_LYRICS_SAVED_MESSAGE = "hide_lyrics_saved_message"
    private const val KEY_HIDE_LYRICS_STATUS_TEXT = "hide_lyrics_status_text"
    private const val KEY_HIDE_LYRICS_TRANSLATION_PROGRESS = "hide_lyrics_translation_progress"
    private const val KEY_HIDE_LYRICS_UNAVAILABLE_LABEL = "hide_lyrics_unavailable_label"
    private const val KEY_SHOW_LYRICS_CLOSE_BUTTON = "show_lyrics_close_button"
    private const val KEY_LIQUID_GLASS = "liquid_glass"
    private const val KEY_HIDE_QUEUE_LABEL = "hide_queue_label"
    private const val KEY_QUEUE_HEADING_MUSIC_NOTE_ICON = "queue_heading_music_note_icon"
    private const val KEY_QUEUE_HEADING_ITALIC = "queue_heading_italic"
    private const val KEY_QUEUE_CLEAR_TRASH_ICON = "queue_clear_trash_icon"
    private const val KEY_HIDE_AUTOPLAY_QUEUE_SECTION = "hide_autoplay_queue_section"
    private const val KEY_HIDE_AUTOPLAY_QUEUE_DESCRIPTION = "hide_autoplay_queue_description"
    private const val KEY_SHOW_PLAY_HISTORY_SONG_ARTWORK = "show_play_history_song_artwork"
    private const val KEY_SHOW_TRACK_DURATION_INSTEAD_OF_REMAINING = "show_track_duration_instead_of_remaining"
    private const val KEY_HIDE_UNKNOWN_PLAYLIST_ARTIST = "hide_unknown_playlist_artist"
    private const val KEY_LOCAL_SEARCH_COLLECTION_SONG_ARTWORK = "local_search_collection_song_artwork"
    private const val KEY_MATCH_BUTTON_ACCENT_TO_ARTWORK = "match_button_accent_to_artwork"
    private const val KEY_PLAYLIST_ARTWORK_VIBRANCY = "playlist_artwork_vibrancy"
    private const val KEY_SCREEN_ORIENTATION_MODE = "screen_orientation_mode"
    private const val KEY_LOCAL_MUSIC_TAG_OVERRIDES = "local_music_tag_overrides"
    private const val KEY_LOCAL_MUSIC_VIEW_TYPE = "local_music_view_type"
    private const val KEY_DOWNLOADED_MUSIC_VIEW_TYPE = "downloaded_music_view_type"
    private const val KEY_LOCAL_MUSIC_FOLDER_URI = "local_music_folder_uri"
    private const val KEY_WEBDAV_URL = "webdav_url"
    private const val KEY_WEBDAV_USERNAME = "webdav_username"
    private const val KEY_SMB_HOST = "smb_host"
    private const val KEY_SMB_SHARE = "smb_share"
    private const val KEY_SMB_BASE_PATH = "smb_base_path"
    private const val KEY_SMB_USERNAME = "smb_username"
    private const val KEY_PROXY_ENABLED = "proxy_enabled"
    private const val KEY_PROXY_PROTOCOL = "proxy_protocol"
    private const val KEY_PROXY_HOST = "proxy_host"
    private const val KEY_PROXY_PORT = "proxy_port"
    private const val KEY_PROXY_USERNAME = "proxy_username"
    private const val KEY_PROXY_PASSWORD = "proxy_password"
    /** Turns keeping [playlistId] up to date from its source on or off; returns whether it is on afterwards. */
    fun toggleAutoRefreshPlaylist(playlistId: String): Boolean {
        val current = autoRefreshPlaylists.value
        val updated = if (playlistId in current) current - playlistId else current + playlistId
        autoRefreshPlaylists.value = updated
        prefs.edit().putString(KEY_AUTO_REFRESH_PLAYLISTS, updated.joinToString(",")).apply()
        return playlistId in updated
    }

    private const val KEY_AUTO_REFRESH_PLAYLISTS = "auto_refresh_playlists"

    /** Takes [ids] out of the pins: lists that no longer show anywhere must not count against the limit. */
    fun unpinAll(ids: Collection<String>) {
        val updated = pinnedPlaylists.value.filterNot { it in ids }
        if (updated.size == pinnedPlaylists.value.size) return
        pinnedPlaylists.value = updated
        prefs.edit().putString(KEY_PINNED_PLAYLISTS, updated.joinToString(",")).apply()
    }

    private const val KEY_PINNED_PLAYLISTS = "pinned_playlists"

    private const val KEY_LASTFM_ENABLED = "lastfm_enabled"
    private const val KEY_LASTFM_USERNAME = "lastfm_username"
    private const val KEY_LASTFM_SESSION_KEY = "lastfm_session_key"
    private const val KEY_LASTFM_API_KEY = "lastfm_api_key"
    private const val KEY_LASTFM_SECRET = "lastfm_secret"
    private const val KEY_LASTFM_ENDPOINT = "lastfm_endpoint"
    private const val KEY_LASTFM_SCROBBLE_ENABLED = "lastfm_scrobble_enabled"
    private const val KEY_LASTFM_NOW_PLAYING = "lastfm_now_playing"
    private const val KEY_LASTFM_PRIMARY_ARTIST_ONLY = "lastfm_primary_artist_only"
    private const val KEY_SCROBBLE_MIN_DURATION = "scrobble_min_duration"
    private const val KEY_SCROBBLE_DELAY_PERCENT = "scrobble_delay_percent"
    private const val KEY_SCROBBLE_DELAY_SECONDS = "scrobble_delay_seconds"
    private const val KEY_LISTENBRAINZ_ENABLED = "listenbrainz_enabled"
    private const val KEY_LISTENBRAINZ_TOKEN = "listenbrainz_token"
    private const val KEY_LISTENBRAINZ_PRIMARY_ARTIST_ONLY = "listenbrainz_primary_artist_only"
    private const val KEY_RESONANCE_ENABLED = "resonance_enabled"
    private const val KEY_RESONANCE_SERVER = "resonance_server"
    private const val KEY_RESONANCE_USERNAME = "resonance_username"
    private const val KEY_RESONANCE_API_KEY = "resonance_api_key"
    private const val KEY_RESONANCE_PRIMARY_ARTIST_ONLY = "resonance_primary_artist_only"
    private const val KEY_RESONANCE_THRESHOLD_PERCENT = "resonance_threshold_percent"
    private const val KEY_SPOTIFY_SPDC_TOKEN = "spotify_spdc_token"

    const val DEFAULT_RESONANCE_THRESHOLD_PERCENT = 45
    const val MIN_RESONANCE_THRESHOLD_PERCENT = 10
    const val MAX_RESONANCE_THRESHOLD_PERCENT = 100
    private const val KEY_SPOTIFY_ACCOUNT_ID = "spotify_account_id"

    private const val KEY_DISCORD_USERNAME = "discord_username"
    private const val KEY_DISCORD_NAME = "discord_name"
    private const val KEY_DISCORD_AVATAR = "discord_avatar"
    private const val KEY_DISCORD_RPC_ENABLED = "discord_rpc_enabled"
    private const val KEY_DISCORD_USE_DETAILS = "discord_use_details"
    private const val KEY_DISCORD_SHOW_AUDIO_QUALITY = "discord_show_audio_quality"
    private const val KEY_DISCORD_ADVANCED_MODE = "discord_advanced_mode"
    private const val KEY_DISCORD_STATUS = "discord_status"
    private const val KEY_DISCORD_ACTIVITY_TYPE = "discord_activity_type"
    private const val KEY_DISCORD_ACTIVITY_NAME = "discord_activity_name"
    private const val KEY_DISCORD_BUTTON_1_TEXT = "discord_button_1_text"
    private const val KEY_DISCORD_BUTTON_1_VISIBLE = "discord_button_1_visible"
    private const val KEY_DISCORD_BUTTON_2_TEXT = "discord_button_2_text"
    private const val KEY_DISCORD_BUTTON_2_VISIBLE = "discord_button_2_visible"
    private const val KEY_DISCORD_INFO_DISMISSED = "discord_info_dismissed"
    private const val KEY_LAST_VERSION_CODE = "last_version_code"
    private const val KEY_SETTINGS_FOLD_OPEN_KEYS = "settings_fold_open_keys"
}




/** Somewhere music was played from: its page's id, its name, and the cover of the track that was playing. */
data class RecentSource(val id: String, val title: String, val thumbnailUrl: String?, val at: Long = 0L)
