package com.music.bitchord.data.posting

import android.content.Context
import android.graphics.Bitmap
import com.music.bitchord.R
import com.music.bitchord.data.DebugLog as Log
import com.music.bitchord.data.model.Song
import com.music.bitchord.data.settings.AppSettings
import com.music.bitchord.data.sources.SourceConfig
import com.music.bitchord.data.sources.SourceKind
import com.music.bitchord.data.sources.SourceRegistry
import com.music.bitchord.data.sources.SourceUserSettings
import com.music.bitchord.data.stats.ListeningRecorder
import com.music.bitchord.ui.player.renderNowPlayingPosterBitmap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import java.io.ByteArrayOutputStream

/**
 * Posting what is playing, in the two shapes settled for it:
 *
 * - **Automatically, to Bluesky only**, once a play has gone far
 *   enough — far enough being the posting row's own timing field:
 *   half the track (the app's play judgement, and the default),
 *   thirty seconds of real playing time, or the moment the track
 *   starts. [ListeningRecorder]'s played-time accumulation is the
 *   ground all three stand on, and each fires once per play, so a
 *   skip is never announced as a listen. A minimum-interval field
 *   can hold a post back until enough time has passed since the
 *   last one. Governed by the posting row's own auto-post switch
 *   field, which reads as on until it is set to off.
 * - **From the player's Post action, to Bluesky and X together** —
 *   whichever of the two is configured. Each is attempted on its own:
 *   one service's failure never costs the other its post, and the
 *   answer says per service what happened.
 *
 * The values both shapes spend are read through the posting row's
 * effective settings (see [SourceUserSettings.effectiveSettings]):
 * the feature's own fields — the Bluesky identifier, the auto-post
 * switch, its timing and interval — live in the row's
 * [SourceConfig.settings], and every credential (the Bluesky app
 * password, the four X values) is a password-typed field whose value
 * lives in the secrets store, never in the settings map. Nothing
 * here persists a value, and nothing logs one.
 */
object NowPlayingPostService {

    private const val TAG = "NowPlayingPost"

    // The posting row's declared setting keys — see SourceUserSettings.
    private const val KEY_BLUESKY_IDENTIFIER = "bluesky_identifier"
    private const val KEY_BLUESKY_APP_PASSWORD = "bluesky_app_password"
    private const val KEY_BLUESKY_AUTO_POST = "bluesky_auto_post"
    private const val KEY_BLUESKY_AUTO_POST_TIMING = "bluesky_auto_post_timing"
    private const val KEY_BLUESKY_AUTO_POST_INTERVAL = "bluesky_auto_post_interval"
    private const val KEY_X_API_KEY = "x_api_key"
    private const val KEY_X_API_SECRET = "x_api_secret"
    private const val KEY_X_ACCESS_TOKEN = "x_access_token"
    private const val KEY_X_ACCESS_TOKEN_SECRET = "x_access_token_secret"

    private const val BLUESKY_TEXT_LIMIT = 300
    private const val X_TEXT_LIMIT = 280

    /** The "30s" timing, in the milliseconds the recorder counts in. */
    private const val AUTO_POST_THIRTY_SECONDS_MS = 30_000L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** The posting row's config, when it exists and its switch is on. */
    private fun postConfig(): SourceConfig? =
        SourceRegistry.configs.value.firstOrNull {
            it.kind == SourceKind.NOW_PLAYING_POST && it.enabled
        }

    @Volatile
    private var appContextRef: Context? = null

    /** The application context, handed over at startup: the secrets store is opened with it. */
    fun attach(context: Context) {
        appContextRef = context.applicationContext
    }

    /**
     * The posting row's effective settings: its feature values from the
     * settings map, its credential values from the secrets store.
     */
    private fun postSettings(config: SourceConfig): Map<String, String> =
        SourceUserSettings.effectiveSettings(appContextRef, config)

    private fun Map<String, String>.value(key: String): String? =
        this[key]?.trim()?.takeIf { it.isNotBlank() }

    /** The Bluesky sign-in pair, when both halves are filled in. */
    fun blueskyCredentials(settings: Map<String, String>): Pair<String, String>? {
        val identifier = settings.value(KEY_BLUESKY_IDENTIFIER) ?: return null
        val appPassword = settings.value(KEY_BLUESKY_APP_PASSWORD) ?: return null
        return identifier to appPassword
    }

    /** The X credential set, when all four values are filled in — a partial set posts nothing. */
    fun xCredentials(settings: Map<String, String>): XClient.Credentials? {
        val apiKey = settings.value(KEY_X_API_KEY) ?: return null
        val apiSecret = settings.value(KEY_X_API_SECRET) ?: return null
        val accessToken = settings.value(KEY_X_ACCESS_TOKEN) ?: return null
        val accessTokenSecret = settings.value(KEY_X_ACCESS_TOKEN_SECRET) ?: return null
        return XClient.Credentials(apiKey, apiSecret, accessToken, accessTokenSecret)
    }

    /**
     * Whether the automatic Bluesky post is armed: credentials present,
     * and the row's auto-post switch not set to off. Unset reads as on —
     * the switch's declared default.
     */
    fun autoPostArmed(settings: Map<String, String>): Boolean =
        settings[KEY_BLUESKY_AUTO_POST]?.trim()?.lowercase() != "off" &&
            blueskyCredentials(settings) != null

    /** When an automatic post falls due, as the timing field states it. */
    private enum class AutoPostTiming { HALF, THIRTY_SECONDS, START }

    /** The timing field's reading: an unset or unrecognised value is the default, half. */
    private fun autoPostTiming(settings: Map<String, String>): AutoPostTiming =
        when (settings.value(KEY_BLUESKY_AUTO_POST_TIMING)) {
            "30s" -> AutoPostTiming.THIRTY_SECONDS
            "start" -> AutoPostTiming.START
            else -> AutoPostTiming.HALF
        }

    /**
     * The shortest gap between two automatic posts, in milliseconds:
     * the interval field's reading, where an unset or unrecognised
     * value is no restriction at all.
     */
    private fun autoPostIntervalMs(settings: Map<String, String>): Long =
        when (settings.value(KEY_BLUESKY_AUTO_POST_INTERVAL)) {
            "15m" -> 15 * 60 * 1000L
            "30m" -> 30 * 60 * 1000L
            "1h" -> 60 * 60 * 1000L
            else -> 0L
        }

    /**
     * How much real playing time a track of [trackLengthMs] must
     * accumulate before its automatic post falls due — the question
     * [ListeningRecorder] asks through the provider wired to this
     * function. Null when no post can be owed: the row off, the
     * auto-post unarmed, or Bluesky unconfigured. Zero is a real
     * answer — the "start" timing is due the moment the track begins.
     */
    fun autoPostThresholdMs(trackLengthMs: Long): Long? {
        val settings = postConfig()?.let(::postSettings) ?: return null
        if (!autoPostArmed(settings)) return null
        return when (autoPostTiming(settings)) {
            AutoPostTiming.START -> 0L
            AutoPostTiming.THIRTY_SECONDS -> AUTO_POST_THIRTY_SECONDS_MS
            AutoPostTiming.HALF -> ListeningRecorder.playThresholdMs(trackLengthMs)
        }
    }

    /** What the posting row's health line may say: which services are armed — presence, never values. */
    internal fun configuredSummary(settings: Map<String, String>): String {
        val ready = buildList {
            if (blueskyCredentials(settings) != null) add("Bluesky")
            if (xCredentials(settings) != null) add("X")
        }
        return if (ready.isEmpty()) {
            "Not set up yet — add a Bluesky app password or X keys to post"
        } else {
            "Ready to post: " + ready.joinToString(" · ")
        }
    }

    /** The post's text: title, artist and album — each when the song states it — under the tag she chose. */
    fun postText(song: Song): String =
        listOf(
            song.title,
            song.artist.takeIf { it.isNotBlank() },
            song.albumName?.takeIf { it.isNotBlank() },
            "#NowPlaying",
        )
            .filterNotNull()
            .joinToString("\n")

    // ── The button ───────────────────────────────────────────────────

    /**
     * Post [song] to every configured service, and say how it went in
     * one toast-sized sentence: a plain success when all of them took
     * it, a plain failure when none did, and a per-service account
     * when they split. With nothing configured the sentence is the
     * directions to where the accounts are set up.
     */
    suspend fun postFromButton(context: Context, song: Song): String {
        val settings = postConfig()?.let(::postSettings).orEmpty()
        val bluesky = blueskyCredentials(settings)
        val x = xCredentials(settings)
        if (bluesky == null && x == null) {
            return context.getString(R.string.now_playing_post_not_configured)
        }
        val jpeg = posterJpeg(context, song)
        val outcomes = coroutineScope {
            val attempts = mutableListOf<kotlinx.coroutines.Deferred<Pair<String, Result<Unit>>>>()
            if (bluesky != null) {
                attempts += async {
                    "Bluesky" to BlueskyClient.post(
                        identifier = bluesky.first,
                        appPassword = bluesky.second,
                        text = fit(postText(song), BLUESKY_TEXT_LIMIT, ::graphemeWeight),
                        jpeg = jpeg?.bytes,
                        jpegWidth = jpeg?.width ?: 0,
                        jpegHeight = jpeg?.height ?: 0,
                    )
                }
            }
            if (x != null) {
                attempts += async {
                    "X" to XClient.post(x, fit(postText(song), X_TEXT_LIMIT, ::xWeight), jpeg?.bytes)
                }
            }
            attempts.map { it.await() }
        }
        return when {
            outcomes.all { it.second.isSuccess } ->
                context.getString(R.string.now_playing_posted)
            outcomes.all { it.second.isFailure } ->
                context.getString(R.string.now_playing_post_failed)
            else -> outcomes.joinToString(" · ") { (name, result) ->
                context.getString(
                    R.string.now_playing_post_outcome,
                    name,
                    context.getString(
                        if (result.isSuccess) R.string.now_playing_post_ok_word
                        else R.string.now_playing_post_ng_word,
                    ),
                )
            }
        }
    }

    // ── The automatic post ───────────────────────────────────────────

    /**
     * An automatic post fell due — post it to Bluesky, if the row is
     * set up for that and the minimum interval has passed since the
     * last one. The interval is stamped as the post is launched, not
     * as it lands: a failed post still counts against the gap, so a
     * bad connection cannot turn into a post per track. Fire-and-
     * forget by design: playback never waits on it, a failure is a
     * log line and nothing more, and nothing retries, so nothing can
     * post twice for one play.
     */
    fun onAutoPostDue(context: Context, song: Song) {
        val config = postConfig() ?: return
        val settings = postSettings(config)
        if (!autoPostArmed(settings)) return
        val (identifier, appPassword) = blueskyCredentials(settings) ?: return
        val intervalMs = autoPostIntervalMs(settings)
        val now = System.currentTimeMillis()
        if (intervalMs > 0 && now - AppSettings.lastNowPlayingAutoPostMs.value < intervalMs) {
            Log.d(TAG, "Auto-post held by the minimum interval: ${song.title}")
            return
        }
        AppSettings.setLastNowPlayingAutoPost(now)
        val appContext = context.applicationContext
        scope.launch {
            val jpeg = posterJpeg(appContext, song)
            BlueskyClient.post(
                identifier = identifier,
                appPassword = appPassword,
                text = fit(postText(song), BLUESKY_TEXT_LIMIT, ::graphemeWeight),
                jpeg = jpeg?.bytes,
                jpegWidth = jpeg?.width ?: 0,
                jpegHeight = jpeg?.height ?: 0,
            ).onSuccess {
                Log.d(TAG, "Auto-posted: ${song.title}")
            }.onFailure { error ->
                Log.e(TAG, "Auto-post failed: ${song.title}", error)
            }
        }
    }

    // ── The poster, as uploadable bytes ──────────────────────────────

    private class PosterJpeg(val bytes: ByteArray, val width: Int, val height: Int)

    /**
     * The poster card as a JPEG. The share sheet sends a PNG; both
     * posting services cap image size well under what a 1080×1440 PNG
     * of a photograph weighs, and the poster has no transparency to
     * lose, so the posting copy is a JPEG.
     */
    private suspend fun posterJpeg(context: Context, song: Song): PosterJpeg? {
        val bitmap = renderNowPlayingPosterBitmap(context, song) ?: return null
        val stream = ByteArrayOutputStream()
        if (!bitmap.compress(Bitmap.CompressFormat.JPEG, 90, stream)) return null
        return PosterJpeg(stream.toByteArray(), bitmap.width, bitmap.height)
    }

    // ── Fitting a post to a service's counting ───────────────────────

    /**
     * [text] shortened to [limit] weighted units by trimming the title
     * line — the artist and the tag are the post's point, the title is
     * what can give. A title already within budget is never touched.
     */
    private fun fit(text: String, limit: Int, weight: (String) -> Int): String {
        if (weight(text) <= limit) return text
        val lines = text.split("\n").toMutableList()
        while (lines.isNotEmpty() && weight(lines.joinToString("\n")) > limit) {
            val first = lines.first()
            if (first.length <= 1) {
                lines.removeAt(0)
            } else {
                lines[0] = first.dropLast(1)
            }
        }
        return lines.joinToString("\n")
    }

    /** Bluesky counts graphemes; code points are the close-enough measure for a title. */
    private fun graphemeWeight(text: String): Int = text.codePointCount(0, text.length)

    /**
     * X's weighted count, approximately: the wide ranges — CJK, kana,
     * hangul, fullwidth forms, emoji — weigh two, everything else one,
     * against a limit of 280. (A URL would weigh a flat 23; the post
     * carries none, by design.)
     */
    private fun xWeight(text: String): Int {
        var total = 0
        var index = 0
        while (index < text.length) {
            val codePoint = text.codePointAt(index)
            total += if (isDoubleWeight(codePoint)) 2 else 1
            index += Character.charCount(codePoint)
        }
        return total
    }

    private fun isDoubleWeight(codePoint: Int): Boolean = when {
        codePoint > 0xFFFF -> true
        codePoint in 0x1100..0x11FF -> true
        codePoint in 0x2E80..0x9FFF -> true
        codePoint in 0xA000..0xA4CF -> true
        codePoint in 0xAC00..0xD7A3 -> true
        codePoint in 0xF900..0xFAFF -> true
        codePoint in 0xFE10..0xFE1F -> true
        codePoint in 0xFE30..0xFE6F -> true
        codePoint in 0xFF00..0xFF60 -> true
        codePoint in 0xFFE0..0xFFE6 -> true
        else -> false
    }
}
