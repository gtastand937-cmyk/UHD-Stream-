package com.moviebox.app

import android.app.Dialog
import android.content.Intent
import android.content.res.ColorStateList
import android.content.pm.ActivityInfo
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.view.KeyEvent as K
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.HttpDataSource
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.mediacodec.MediaCodecUtil
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.extractor.ts.DefaultTsPayloadReaderFactory
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import androidx.media3.ui.TrackSelectionDialogBuilder
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import java.net.HttpURLConnection
import java.net.URL
import kotlin.concurrent.thread

class PlayerActivity : AppCompatActivity() {
    private data class DubVer(
        val lang: String,
        val subjectId: String,
        val detailPath: String,
        val fallbackSubjectId: String,
        val fallbackDetailPath: String,
        val provider: String = "",
        val pname: String = "",   // provider display name (e.g. "UHDMovies")
        val pkey: String = ""     // stable provider key used to group versions
    )

    companion object {
        @Volatile var current: PlayerActivity? = null
        private val GOLD = Color.parseColor("#D4AF37")
        private val GOLD_LIGHT = Color.parseColor("#F0D69A")
        private val INK = Color.parseColor("#0B0A07")
        private val CARD = Color.parseColor("#17140E")
        private val MUTED = Color.parseColor("#AAA18F")
        private val ERR = Color.parseColor("#FF9B8F")
    }

    private var player: ExoPlayer? = null
    private lateinit var playerView: PlayerView
    private lateinit var sources: List<Triple<String, String, Int>> // url, type, quality
    private var subs: List<Triple<String, String, String>> = emptyList()
    // Per-stream request headers supplied by external (Vega) providers, keyed by stream URL
    private val urlHeaders = HashMap<String, Map<String, String>>()
    // Extra display info per stream URL (file name, size, provider, Dolby/HDR tags, container)
    private val srcInfo = HashMap<String, JSONObject>()
    private var base = ""
    private var title = ""
    private var baseTitle = ""
    private var isMovie = false
    private var detailPath = ""
    private var seasonNum = 0
    private var episodeNum = 0
    private var episodesList: List<Pair<Int, Int>> = emptyList()
    private var trailerChecked = false
    private var dubs: List<String> = emptyList()
    private var dubVers: List<DubVer> = emptyList()
    private var dubIdx = 0
    private var switchingDub = false
    private var switchToken = 0
    private var pendingSwitchIdx = 0
    private var pendingSwitchAt = 0L
    // Snapshot of the source we were playing before a switch, used if the new one can't play
    private class Revert(
        val sources: List<Triple<String, String, Int>>,
        val subs: List<Triple<String, String, String>>,
        val dubIdx: Int,
        val detailPath: String
    )
    private var pendingRevert: Revert? = null
    private lateinit var loadingBox: LinearLayout
    private lateinit var loadingText: TextView
    private var startPos = 0L
    private var si = 0 // source index
    private var vi = 0 // header variant index
    private lateinit var order: List<Int> // preferred playback order of sources
    private var oi = 0
    private var busyRetries = 0
    private lateinit var info: TextView
    private lateinit var topBar: LinearLayout
    private lateinit var titleView: TextView
    private lateinit var nextEpBtn: Button
    private lateinit var aspectBtn: Button
    private val lines = ArrayList<String>()

    // 0 = Fit, 1 = Zoom (fills the screen, crops edges), 2 = Stretch
    private var aspect = 1
    private val aspectNames = arrayOf("Fit", "Fill", "Stretch")
    private val aspectModes = intArrayOf(
        AspectRatioFrameLayout.RESIZE_MODE_FIT,
        AspectRatioFrameLayout.RESIZE_MODE_ZOOM,
        AspectRatioFrameLayout.RESIZE_MODE_FILL
    )

    // ===== Player Settings =====
    // 0 = Auto, 1 = Hardware, 2 = Software
    private var decoderMode = 0
    private var hdrEnabled = true
    private var dolbyEnabled = true
    // Set automatically after a hardware decoder failure. Kept separate from decoderMode so the
    // user's own choice is not overwritten; cleared when the user picks a decoder manually.
    private var fallbackSoftware = false
    // Stream whose video plays but whose audio can't be decoded; used as a silent last resort
    private var silentIdx = -1
    private var silentMode = false

    private fun savePlayerPrefs() {
        getSharedPreferences("player_prefs", MODE_PRIVATE).edit()
            .putInt("decoder_mode", decoderMode)
            .putBoolean("hdr_enabled", hdrEnabled)
            .putBoolean("dolby_enabled", dolbyEnabled)
            .apply()
    }

    private fun variantHeaders(v: Int): Map<String, String> = if (base.isEmpty()) emptyMap() else when (v) {
        0 -> mapOf("Referer" to "$base/", "Origin" to base)
        1 -> mapOf("Referer" to "$base/")
        2 -> mapOf("Referer" to "https://www.febbox.com/", "Origin" to "https://www.febbox.com")
        else -> emptyMap()
    }

    // Provider-supplied headers win; the generic header variants stay as the retry ladder.
    private fun headersFor(url: String?): Map<String, String> {
        val own = if (url != null) urlHeaders[url].orEmpty() else emptyMap()
        return if (own.isNotEmpty() && vi == 0) own else variantHeaders(vi) + own
    }

    private fun parseDubVers(dva: JSONArray): List<DubVer> = (0 until dva.length()).map { idx ->
        val o = dva.getJSONObject(idx)
        DubVer(
            lang = o.optString("lang", "Original"),
            subjectId = o.optString("subjectId", ""),
            detailPath = o.optString("detailPath", detailPath),
            fallbackSubjectId = o.optString("fallbackSubjectId", ""),
            fallbackDetailPath = o.optString("fallbackDetailPath", ""),
            provider = o.optString("provider", ""),
            pname = o.optString("pname", ""),
            pkey = o.optString("pkey", "")
        )
    }

    // Called (through MainActivity) when providers that finished searching late are added.
    fun updateDubVersFromJs(json: String) {
        runOnUiThread {
            try {
                val cur = dubVers.getOrNull(dubIdx)
                val curId = if (cur != null) cur.provider + "|" + cur.subjectId else null
                val nv = parseDubVers(JSONArray(json))
                dubVers = nv
                dubs = nv.map { it.lang }
                if (curId != null) {
                    val ni = nv.indexOfFirst { it.provider + "|" + it.subjectId == curId }
                    if (ni >= 0) dubIdx = ni
                }
            } catch (_: Exception) {
            }
        }
    }

    /** Extract a media extension without being confused by signed URL query parameters. */
    private fun mediaExtension(url: String): String {
        val path = try { Uri.parse(url).path.orEmpty() } catch (_: Exception) { url.substringBefore('?') }
        return path.substringAfterLast('.', "").lowercase(Locale.ROOT)
    }

    /**
     * Keep adaptive formats explicit; leave progressive containers to Media3's extractor sniffing.
     * DefaultExtractorsFactory includes Matroska, MP4, WebM, Ogg, TS, PS, FLV, WAV, FLAC,
     * ADTS, AC3/AC4 and AMR extractors. Codec decoding still depends on device decoders.
     */
    private fun normalizedStreamType(url: String, declaredType: String): String {
        val declared = declaredType.trim().lowercase(Locale.ROOT).removePrefix(".")
        val ext = mediaExtension(url)
        val value = if (declared.isBlank() || declared == "unknown") ext else declared
        return when (value) {
            "m3u8", "hls", "application/vnd.apple.mpegurl" -> "m3u8"
            "mpd", "dash", "application/dash+xml" -> "mpd"
            "ism", "isml", "smoothstreaming", "application/vnd.ms-sstr+xml" -> "ism"
            else -> value.ifBlank { ext.ifBlank { "auto" } }
        }
    }

    private fun parseSources(sa: JSONArray): List<Triple<String, String, Int>> = (0 until sa.length()).map {
        val o = sa.getJSONObject(it)
        val u = o.getString("url")
        srcInfo[u] = o
        val hj = o.optJSONObject("headers")
        if (hj != null && hj.length() > 0) {
            val hm = HashMap<String, String>()
            hj.keys().forEach { k -> hm[k] = hj.optString(k) }
            urlHeaders[u] = hm
        }
        Triple(u, normalizedStreamType(u, o.optString("type", o.optString("ext", ""))), o.optInt("q", 0))
    }

    private fun parseSubs(ua: JSONArray?): List<Triple<String, String, String>> =
        if (ua == null) emptyList() else (0 until ua.length()).map {
            val o = ua.getJSONObject(it)
            Triple(o.getString("url"), o.optString("lang", "und"), o.optString("label", "Subtitle"))
        }

    private fun dp(v: Int): Int = (resources.displayMetrics.density * v).toInt()

    private fun showLoading(msg: String) {
        loadingText.text = msg
        loadingBox.visibility = View.VISIBLE
    }

    private fun hideLoading() {
        loadingBox.visibility = View.GONE
    }

    // Clear, visible error (stays a few seconds); playback controls remain usable underneath
    private fun notifyError(msg: String) {
        info.setTextColor(ERR)
        info.text = msg
        info.visibility = View.VISIBLE
        info.removeCallbacks(hideInfoRunnable)
        info.postDelayed(hideInfoRunnable, 7000L)
    }

    private val hideInfoRunnable = Runnable {
        info.visibility = View.GONE
        info.setTextColor(Color.WHITE)
    }

    private fun say(s: String) {
        info.setTextColor(Color.WHITE)
        lines.add(s)
        while (lines.size > 6) lines.removeAt(0)
        info.text = lines.joinToString("\n")
        info.visibility = View.VISIBLE
    }

    private fun barBtn(text: String, onClick: (Button) -> Unit) = Button(this).apply {
        isFocusable = true
        isFocusableInTouchMode = true
        setOnFocusChangeListener { v, has ->
            v.setBackgroundColor(if (has) 0x44E9C77B else Color.TRANSPARENT)
        }
        this.text = text
        setTextColor(GOLD_LIGHT)
        setBackgroundColor(Color.TRANSPARENT)
        textSize = 12f
        setAllCaps(false)
        typeface = Typeface.DEFAULT_BOLD
        minWidth = 0
        minimumWidth = 0
        setOnClickListener { onClick(this) }
    }

    // TV remote handling is on when the user picked TV mode, or the device itself is a TV / has no touchscreen.
    private val tvMode by lazy {
        getSharedPreferences("ui", MODE_PRIVATE).getString("mode", "") == "tv" ||
            (getSystemService(UI_MODE_SERVICE) as? android.app.UiModeManager)?.currentModeType ==
            android.content.res.Configuration.UI_MODE_TYPE_TELEVISION ||
            !packageManager.hasSystemFeature(android.content.pm.PackageManager.FEATURE_TOUCHSCREEN)
    }

    private fun ctrlView(name: String): View? =
        playerView.findViewById(resources.getIdentifier(name, "id", packageName))

    private fun makeFocusable(v: View) {
        if (v is android.view.ViewGroup) {
            for (i in 0 until v.childCount) makeFocusable(v.getChildAt(i))
        } else if (v.isFocusable && v !== topBar) {
            v.isFocusableInTouchMode = true
            v.setOnFocusChangeListener { x, has -> x.setBackgroundColor(if (has) 0x55E9C77B else 0) }
        }
    }

    override fun dispatchKeyEvent(event: android.view.KeyEvent): Boolean {
        val p = playerView.player ?: return super.dispatchKeyEvent(event)
        val down = event.action == K.ACTION_DOWN
        val first = down && event.repeatCount == 0
        val inBar = topBar.hasFocus()
        val focused = currentFocus
        val inCtrl = !inBar && focused != null && focused !== playerView && playerView.hasFocus()
        // Show the controller but keep focus on the video, so LEFT/RIGHT keep seeking instead of walking the buttons
        fun pulse() { playerView.showController(); if (!inBar && !inCtrl) playerView.requestFocus() }
        // Holding a key seeks faster and faster (10s up to 2 min per step)
        fun step(): Long = (10_000L * (1 + event.repeatCount / 4)).coerceAtMost(120_000L)
        fun seek(ms: Long) {
            val end = if (p.duration > 0) p.duration else Long.MAX_VALUE
            p.seekTo((p.currentPosition + ms).coerceIn(0L, end))
            pulse()
        }
        fun toggle() { if (p.isPlaying) p.pause() else p.play(); pulse() }
        when (event.keyCode) {
            K.KEYCODE_MEDIA_PLAY_PAUSE -> if (first) toggle()
            K.KEYCODE_MEDIA_PLAY -> if (first) p.play()
            K.KEYCODE_MEDIA_PAUSE -> if (first) p.pause()
            K.KEYCODE_MEDIA_STOP -> if (first) finish()
            K.KEYCODE_MEDIA_FAST_FORWARD, K.KEYCODE_MEDIA_SKIP_FORWARD -> if (down) seek(30_000)
            K.KEYCODE_MEDIA_REWIND, K.KEYCODE_MEDIA_SKIP_BACKWARD -> if (down) seek(-30_000)
            K.KEYCODE_MEDIA_NEXT -> if (first && hasNextEpisode()) nextEpisode()
            K.KEYCODE_MEDIA_PREVIOUS -> if (first) { p.seekTo(0L); pulse() }
            else -> {
                if (!tvMode) return super.dispatchKeyEvent(event)
                val kc = event.keyCode
                if (inBar) {
                    if (kc == K.KEYCODE_BACK) {
                        if (!down) { topBar.clearFocus(); playerView.requestFocus() }
                        return true
                    }
                    playerView.showController()   // keep the bar on screen while the user moves along it
                    if (kc == K.KEYCODE_DPAD_DOWN) {
                        if (first) { topBar.clearFocus(); (ctrlView("exo_play_pause") ?: playerView).requestFocus() }
                        return true
                    }
                    return super.dispatchKeyEvent(event)
                }
                if (inCtrl) {
                    if (kc == K.KEYCODE_BACK) {
                        if (!down) { focused?.clearFocus(); playerView.requestFocus(); playerView.hideController() }
                        return true
                    }
                    playerView.showController()
                    if (kc == K.KEYCODE_DPAD_UP) {
                        val next = focused?.focusSearch(View.FOCUS_UP)
                        if (next == null || next === focused || !isInside(next, playerView)) {
                            if (first) topBar.getChildAt(0)?.requestFocus()
                            return true
                        }
                    }
                    return super.dispatchKeyEvent(event)
                }
                when (kc) {
                    K.KEYCODE_DPAD_LEFT -> if (down) seek(-step())
                    K.KEYCODE_DPAD_RIGHT -> if (down) seek(step())
                    K.KEYCODE_DPAD_CENTER, K.KEYCODE_ENTER, K.KEYCODE_NUMPAD_ENTER -> if (first) toggle()
                    K.KEYCODE_DPAD_UP, K.KEYCODE_MENU -> if (first) {
                        playerView.showController(); topBar.visibility = View.VISIBLE
                        topBar.getChildAt(0)?.requestFocus()
                    }
                    K.KEYCODE_DPAD_DOWN -> if (first) {
                        playerView.showController()
                        (ctrlView("exo_play_pause") ?: playerView).requestFocus()
                    }
                    K.KEYCODE_BACK -> {
                        // First Back hides the controls, the next one leaves the player
                        if (playerView.isControllerFullyVisible) { if (!down) playerView.hideController() }
                        else return super.dispatchKeyEvent(event)
                    }
                    else -> return super.dispatchKeyEvent(event)
                }
            }
        }
        return true
    }

    private fun isInside(v: View, root: View): Boolean {
        var x: View? = v
        while (x != null) { if (x === root) return true; x = x.parent as? View }
        return false
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        current = this
        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        if (Build.VERSION.SDK_INT >= 28) {
            window.attributes.layoutInDisplayCutoutMode =
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowInsetsControllerCompat(window, window.decorView).apply {
            hide(WindowInsetsCompat.Type.systemBars())
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }

        val prefs = getSharedPreferences("player_prefs", MODE_PRIVATE)
        decoderMode = prefs.getInt("decoder_mode", 0)
        hdrEnabled = prefs.getBoolean("hdr_enabled", true)
        dolbyEnabled = prefs.getBoolean("dolby_enabled", true)

        val d = JSONObject(intent.getStringExtra("data") ?: "{}")
        base = d.optString("base", base)
        title = d.optString("title", "")
        baseTitle = d.optString("baseTitle", title)
        isMovie = d.optBoolean("movie", false)
        detailPath = d.optString("path", "")
        seasonNum = d.optInt("se", 0)
        episodeNum = d.optInt("ep", 0)
        val ela = d.optJSONArray("epList")
        if (ela != null) {
            episodesList = (0 until ela.length()).mapNotNull { idx ->
                val o = ela.optJSONObject(idx) ?: return@mapNotNull null
                val s = o.optInt("se", 0)
                val e = o.optInt("ep", 0)
                if (s > 0 && e > 0) Pair(s, e) else null
            }
        }
        dubIdx = d.optInt("dub", 0)
        startPos = d.optLong("startPos", 0L)
        val da = d.optJSONArray("dubs")
        if (da != null) dubs = (0 until da.length()).map { da.optString(it, "Original") }
        val dva = d.optJSONArray("dubVers")
        if (dva != null) dubVers = parseDubVers(dva)
        sources = parseSources(d.getJSONArray("sources"))
        rebuildOrder()
        oi = 0
        si = order[0]
        subs = parseSubs(d.optJSONArray("subs"))

        playerView = PlayerView(this).apply {
            resizeMode = aspectModes[aspect]
            setShowSubtitleButton(false)
            isFocusable = true
            isFocusableInTouchMode = true
        }
        playerView.subtitleView?.let { sv ->
            (sv.parent as? android.view.ViewGroup)?.removeView(sv)
            val insertIdx = (0 until playerView.childCount).firstOrNull {
                playerView.getChildAt(it) is AspectRatioFrameLayout
            }?.plus(1) ?: 1
            playerView.addView(
                sv,
                insertIdx.coerceAtMost(playerView.childCount),
                FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT
                )
            )
            sv.setBottomPaddingFraction(0.09f)
        }
        info = TextView(this).apply {
            setTextColor(Color.WHITE)
            setBackgroundColor(0xAA000000.toInt())
            textSize = 11f
            setPadding(16, 8, 16, 8)
        }

        // Top bar
        topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(0xEE000000.toInt(), 0x00000000)
            )
            setPadding(48, 8, 48, 24)
        }
        topBar.addView(barBtn("←") { finish() })
        titleView = TextView(this).apply {
            text = title
            setTextColor(Color.WHITE)
            textSize = 15f
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
        }
        topBar.addView(titleView)
        nextEpBtn = barBtn("Next Ep") { nextEpisode() }
        updateNextEpBtn()
        topBar.addView(nextEpBtn)
        topBar.addView(barBtn("Providers") { providersDialog() })
        topBar.addView(barBtn("Dub") { dubDialog() })
        topBar.addView(barBtn("Audio") { tracksDialog("Audio", C.TRACK_TYPE_AUDIO) })
        topBar.addView(barBtn("Subtitles") { tracksDialog("Subtitles", C.TRACK_TYPE_TEXT) })
        topBar.addView(barBtn("Quality") { qualityDialog() })
        topBar.addView(barBtn("Settings") { settingsDialog() })
        aspectBtn = barBtn(aspectNames[aspect]) {
            aspect = (aspect + 1) % aspectModes.size
            playerView.resizeMode = aspectModes[aspect]
            it.text = aspectNames[aspect]
        }
        topBar.addView(aspectBtn)
        makeFocusable(playerView)
        playerView.controllerShowTimeoutMs = if (tvMode) 8000 else 5000
        (ctrlView("exo_progress") as? androidx.media3.ui.DefaultTimeBar)?.setKeyTimeIncrement(10_000L)
        playerView.setControllerVisibilityListener(PlayerView.ControllerVisibilityListener { v ->
            topBar.visibility = v
        })

        val root = FrameLayout(this)
        root.setBackgroundColor(Color.BLACK)
        root.addView(playerView, FrameLayout.LayoutParams(-1, -1))
        root.addView(topBar, FrameLayout.LayoutParams(-1, -2, Gravity.TOP))
        root.addView(info, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM or Gravity.START))

        loadingBox = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(18), dp(12), dp(20), dp(12))
            background = GradientDrawable().apply {
                setColor(0xEE0B0A07.toInt()); cornerRadius = dp(16).toFloat(); setStroke(dp(1), GOLD)
            }
            visibility = View.GONE
            isClickable = false   // never blocks the player controls underneath
        }
        loadingBox.addView(ProgressBar(this).apply {
            isIndeterminate = true
            indeterminateTintList = ColorStateList.valueOf(GOLD)
        }, LinearLayout.LayoutParams(dp(26), dp(26)).apply { rightMargin = dp(12) })
        loadingText = TextView(this).apply { setTextColor(GOLD_LIGHT); textSize = 14f; typeface = Typeface.DEFAULT_BOLD }
        loadingBox.addView(loadingText)
        root.addView(loadingBox, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER))
        setContentView(root)
        if (tvMode) playerView.requestFocus()

        load(startPos)
    }

    // Decoder capabilities, checked once. Empty/false if the query fails.
    private fun deviceDecodes(mime: String): Boolean = try {
        MediaCodecUtil.getDecoderInfos(mime, false, false).isNotEmpty()
    } catch (_: MediaCodecUtil.DecoderQueryException) {
        false
    }

    private val hasDolbyVisionDecoder by lazy { deviceDecodes("video/dolby-vision") }

    // True when the stream's own metadata says it is Dolby Vision (tags come from the provider JSON)
    private fun isDolbyVisionSource(i: Int): Boolean {
        val tags = srcInfo[sources[i].first]?.optString("tags").orEmpty()
        return tags.contains("dolby", ignoreCase = true) || tags.contains("DV", ignoreCase = false)
    }

    // Streams the device is known not to decode go last, so a playable one is tried first.
    private fun likelyUnplayable(i: Int): Boolean =
        !hasDolbyVisionDecoder && isDolbyVisionSource(i)

    private fun rebuildOrder() {
        // A new source list gets a fresh decoder attempt
        fallbackSoftware = false
        silentIdx = -1
        silentMode = false
        // When HDR is off we strongly prefer ≤1080p
        val rank = { q: Int ->
            when {
                !hdrEnabled && q > 1080 -> 3          // push 4K to the end when HDR off
                q in 720..1080 -> 0
                q in 1..719 -> 1
                q == 0 -> 2
                else -> if (hdrEnabled) 2 else 3
            }
        }
        order = sources.indices.sortedWith(compareBy<Int>(
            { if (likelyUnplayable(it)) 1 else 0 },
            { rank(sources[it].third) },
            { if (sources[it].third in 1..1080) -sources[it].third else sources[it].third }
        ))
    }

    private fun settingsDialog() {
        val decoderLabels = arrayOf("Auto", "Hardware", "Software")
        val items = listOf(
            "Decoder: ${decoderLabels[decoderMode]}",
            "HDR: ${if (hdrEnabled) "On" else "Off"}",
            "Dolby: ${if (dolbyEnabled) "On" else "Off"}"
        )
        choiceDialog("Player Settings", items, -1) { which ->
            when (which) {
                0 -> decoderModeDialog()
                1 -> {
                    hdrEnabled = !hdrEnabled
                    savePlayerPrefs()
                    rebuildOrder()
                    Toast.makeText(this, "HDR ${if (hdrEnabled) "On" else "Off"}", Toast.LENGTH_SHORT).show()
                    load(player?.currentPosition ?: 0L)
                }
                2 -> {
                    dolbyEnabled = !dolbyEnabled
                    savePlayerPrefs()
                    Toast.makeText(this, "Dolby ${if (dolbyEnabled) "On" else "Off"}", Toast.LENGTH_SHORT).show()
                    // Dolby mainly affects audio track preference; reload to apply
                    load(player?.currentPosition ?: 0L)
                }
            }
        }
    }

    private fun decoderModeDialog() {
        val labels = listOf("Auto", "Hardware", "Software")
        choiceDialog("Decoder", labels, decoderMode) { which ->
            if (which != decoderMode) {
                decoderMode = which
                fallbackSoftware = false
                savePlayerPrefs()
                Toast.makeText(this, "Decoder: ${labels[which]}", Toast.LENGTH_SHORT).show()
                load(player?.currentPosition ?: 0L)
            }
        }
    }

    private fun trackDialog(name: String, type: Int) {
        val p = player ?: return
        val has = p.currentTracks.groups.any { it.type == type && it.length > 0 }
        if (!has) {
            Toast.makeText(this, "No $name tracks in this stream", Toast.LENGTH_SHORT).show()
            return
        }
        TrackSelectionDialogBuilder(this, name, p, type)
            .setShowDisableOption(type == C.TRACK_TYPE_TEXT)
            .setAllowAdaptiveSelections(false)
            .build()
            .show()
    }

    private fun switchDubInPlace(which: Int) {
        if (switchingDub) return
        val ver = dubVers.getOrNull(which)
        if (ver != null && MainActivity.instance != null) {
            // Castle / add-on streams are resolved by the page's provider engine.
            // Ask it from here so the player never has to close.
            switchViaJs(which, ver)
            return
        }
        // Fallback to legacy return if dubVers weren't provided
        setResult(RESULT_OK, Intent()
            .putExtra("dub", which)
            .putExtra("pos", player?.currentPosition ?: 0L))
        finish()
    }

    // Switch provider/dub in place for providers whose streams are resolved by the page (JS) engine.
    private fun switchViaJs(which: Int, ver: DubVer) {
        val main = MainActivity.instance ?: return
        val tok = ++switchToken
        switchingDub = true
        pendingSwitchIdx = which
        pendingSwitchAt = player?.currentPosition ?: 0L
        player?.pause()
        showLoading("Switching to ${nameOf(ver)}…")
        main.requestPlayerSwitch(tok, which, seasonNum, episodeNum)
        // If the page never answers, say so and keep the current stream playing
        playerView.postDelayed({
            if (switchingDub && switchToken == tok && !isFinishing && !isDestroyed) {
                switchingDub = false
                hideLoading()
                notifyError("${nameOf(ver)} didn't respond in time. Staying on the current source.")
                player?.play()
            }
        }, 45000L)
    }

    // Answer from the page's provider engine (MainActivity.Bridge.deliverPlayerSwitch)
    fun onSwitchResult(tok: Int, json: String) {
        runOnUiThread {
            if (tok != switchToken || !switchingDub || isFinishing || isDestroyed) return@runOnUiThread
            switchingDub = false
            val ver = dubVers.getOrNull(pendingSwitchIdx)
            val o = try { JSONObject(json) } catch (_: Exception) { null }
            val sa = o?.optJSONArray("sources")
            if (o == null || !o.optBoolean("ok", false) || sa == null || sa.length() == 0) {
                val why = o?.optString("error").orEmpty().ifEmpty { "the provider returned no playable streams" }
                hideLoading()
                notifyError("Couldn't load ${nameOf(ver)}: $why. Staying on the current source.")
                player?.play()
                return@runOnUiThread
            }
            val newSources = try { parseSources(sa) } catch (e: Exception) {
                hideLoading()
                notifyError("Couldn't read the streams from ${nameOf(ver)}: ${e.message}")
                player?.play()
                return@runOnUiThread
            }
            pendingRevert = Revert(sources, subs, dubIdx, detailPath)
            sources = newSources
            subs = parseSubs(o.optJSONArray("subs"))
            dubIdx = o.optInt("dub", pendingSwitchIdx)
            dubFilter = null
            rebuildOrder()
            oi = 0
            si = order[0]
            vi = 0
            busyRetries = 0
            showLoading("Loading ${nameOf(ver)}…")
            load(pendingSwitchAt)   // same position as before the switch
        }
    }

    private fun hasNextEpisode(): Boolean {
        if (isMovie || episodesList.isEmpty()) return false
        val idx = episodesList.indexOfFirst { it.first == seasonNum && it.second == episodeNum }
        return idx >= 0 && idx < episodesList.size - 1
    }

    private fun updateNextEpBtn() {
        nextEpBtn.visibility = if (hasNextEpisode()) View.VISIBLE else View.GONE
    }

    private fun nextEpisode() {
        if (switchingDub) return
        val idx = episodesList.indexOfFirst { it.first == seasonNum && it.second == episodeNum }
        if (idx < 0 || idx >= episodesList.size - 1) return
        val ver = dubVers.getOrNull(dubIdx) ?: dubVers.firstOrNull()
        if (ver != null) {
            Toast.makeText(this, "Go back and pick the next episode from the list", Toast.LENGTH_LONG).show()
            return
        }
        Toast.makeText(this, "Episode info unavailable", Toast.LENGTH_SHORT).show()
    }

    // ---------- selection dialogs (selected row is gold) ----------
    private var dubFilter: String? = null

    // Black & gold selection dialog. The selected row has a gold border and a check mark; the rest stay
    // white/grey. A label's first line is the title, any further lines are secondary text (never truncated).
    private fun choiceDialog(title: String, labels: List<String>, selected: Int, onPick: (Int) -> Unit) {
        val dlg = Dialog(this)
        dlg.requestWindowFeature(Window.FEATURE_NO_TITLE)
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                setColor(INK); cornerRadius = dp(20).toFloat(); setStroke(dp(1), 0x66D4AF37)
            }
            setPadding(dp(16), dp(16), dp(16), dp(12))
        }
        card.addView(TextView(this).apply {
            text = title
            setTextColor(GOLD_LIGHT)
            textSize = 17f
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(4), 0, dp(4), dp(12))
        })
        val list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        var focusRow: View? = null
        labels.forEachIndexed { i, label ->
            val isSel = i == selected
            val parts = label.split("\n")
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(14), dp(11), dp(14), dp(11))
                background = GradientDrawable().apply {
                    setColor(if (isSel) 0x24D4AF37 else CARD)
                    cornerRadius = dp(14).toFloat()
                    setStroke(if (isSel) dp(2) else dp(1), if (isSel) GOLD else 0x2EFFFFFF)
                }
                isClickable = true
                isFocusable = true
                isFocusableInTouchMode = true
                setOnFocusChangeListener { v, has -> v.alpha = if (has) 1f else 0.75f; v.setBackgroundColor(if (has) 0x44E9C77B else 0) }
                setOnClickListener { dlg.dismiss(); onPick(i) }
            }
            val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            col.addView(TextView(this).apply {
                text = parts[0]
                setTextColor(if (isSel) GOLD_LIGHT else Color.WHITE)
                textSize = 15f
                typeface = if (isSel) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
            })
            parts.drop(1).filter { it.isNotEmpty() }.forEach { extra ->
                col.addView(TextView(this).apply {
                    text = extra
                    setTextColor(if (isSel) GOLD else MUTED)
                    textSize = 12f
                    setPadding(0, dp(2), 0, 0)
                })
            }
            row.addView(col, LinearLayout.LayoutParams(0, -2, 1f))
            if (isSel) row.addView(TextView(this).apply {
                text = "✓"; setTextColor(GOLD); textSize = 18f; typeface = Typeface.DEFAULT_BOLD
                setPadding(dp(10), 0, 0, 0)
            })
            if (isSel || focusRow == null) focusRow = row
            list.addView(row, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) })
        }
        val maxH = (resources.displayMetrics.heightPixels * 0.62f).toInt()
        val scroll = object : ScrollView(this) {
            override fun onMeasure(w: Int, h: Int) {
                super.onMeasure(w, View.MeasureSpec.makeMeasureSpec(maxH, View.MeasureSpec.AT_MOST))
            }
        }
        scroll.addView(list)
        card.addView(scroll, LinearLayout.LayoutParams(-1, -2))
        card.addView(TextView(this).apply {
            text = "Close"
            setTextColor(GOLD_LIGHT)
            textSize = 14f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setPadding(0, dp(10), 0, dp(6))
            isFocusable = true
            isFocusableInTouchMode = true
            setOnFocusChangeListener { v, has -> v.setBackgroundColor(if (has) 0x44E9C77B else 0) }
            setOnClickListener { dlg.dismiss() }
        })
        dlg.setContentView(card)
        dlg.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        dlg.show()
        focusRow?.requestFocus()
        val w = minOf(dp(520), (resources.displayMetrics.widthPixels * 0.92f).toInt())
        dlg.window?.setLayout(w, ViewGroup.LayoutParams.WRAP_CONTENT)
    }

    private fun keyOf(v: DubVer?): String = if (v == null) "" else v.pkey.ifEmpty { v.provider }

    private fun nameOf(v: DubVer?): String {
        if (v == null) return "Provider"
        if (v.pname.isNotEmpty()) return v.pname
        return when (v.provider) {
            "castle" -> "Castle"
            "showbox" -> "Showbox"
            "4khdhub" -> "4KHDHub"
            "vega" -> v.lang.substringBefore(" (Vega)")
            else -> v.provider.replaceFirstChar { it.uppercase() }
        }
    }

    private fun provSuffix(): String {
        val v = dubVers.getOrNull(dubIdx) ?: return ""
        return " · " + nameOf(v)
    }

    private fun providersDialog() {
        val keys = dubVers.map { keyOf(it) }.distinct()
        if (keys.isEmpty()) {
            Toast.makeText(this, "No other providers have this title yet", Toast.LENGTH_SHORT).show()
            return
        }
        val firstOf = keys.map { k -> dubVers.first { keyOf(it) == k } }
        val labels = firstOf.map { v ->
            val group = dubVers.filter { keyOf(it) == keyOf(v) }
            val langs = group.map { if (it.provider == "vega") it.lang.substringAfter(" · ", "") else it.lang }
                .filter { it.isNotEmpty() }.distinct().joinToString(", ")
            nameOf(v) + (if (group.size > 1) "  (${group.size} versions)" else "") +
                (if (langs.isNotEmpty()) "\n$langs" else "")
        }
        val sel = keys.indexOf(keyOf(dubVers.getOrNull(dubIdx)))
        choiceDialog("Providers", labels, sel) { which ->
            if (which != sel) {
                val idx = dubVers.indexOfFirst { keyOf(it) == keys[which] }
                if (idx >= 0) switchDubInPlace(idx)
            }
        }
    }

    private fun dubDialog() {
        val cur = dubVers.getOrNull(dubIdx)
        val sameProv = dubVers.indices.filter { keyOf(dubVers[it]) == keyOf(cur) }
        if (cur != null && sameProv.size > 1) {
            // Provider offers separate language versions (e.g. Hindi / English): switch between them
            val labels = sameProv.map { dubVers[it].lang }
            choiceDialog("Dub" + provSuffix(), labels, sameProv.indexOf(dubIdx)) { which ->
                val t = sameProv[which]
                if (t != dubIdx) switchDubInPlace(t)
            }
            return
        }
        // Otherwise: language groups found in this provider's streams
        val groups = sources.indices.map { langOf(it) }.filter { it.isNotEmpty() }.distinct()
        if (groups.size <= 1) {
            val only = groups.firstOrNull() ?: cur?.lang ?: "Original"
            choiceDialog("Dub" + provSuffix(), listOf(only), 0) { }
            return
        }
        val labels = mutableListOf("All languages")
        groups.forEach { g -> labels.add(g + "  (" + sources.indices.count { langOf(it) == g } + ")") }
        val sel = if (dubFilter == null) 0 else groups.indexOf(dubFilter) + 1
        choiceDialog("Dub" + provSuffix(), labels, sel) { which ->
            dubFilter = if (which == 0) null else groups[which - 1]
            val vis = visibleSources()
            if (vis.isNotEmpty() && si !in vis) {
                si = vis[0]
                oi = order.indexOf(si).coerceAtLeast(0)
                vi = 0
                busyRetries = 0
                load(player?.currentPosition ?: 0L)
            }
        }
    }

    private fun langOf(i: Int): String = srcInfo[sources[i].first]?.optString("langs").orEmpty()

    private fun visibleSources(): List<Int> =
        sources.indices.filter { dubFilter == null || langOf(it) == dubFilter }
            .sortedWith(compareByDescending<Int> { sources[it].third }.thenBy { it })

    private fun qualityLabel(s: Triple<String, String, Int>): String {
        val info = srcInfo[s.first]
        val ext = (info?.optString("ext").orEmpty().ifEmpty { mediaExtension(s.first).ifEmpty { s.second } }).uppercase()
        val head = listOf(
            if (s.third > 0) "${s.third}p" else "",
            ext,
            info?.optString("size").orEmpty(),
            info?.optString("tags").orEmpty()
        ).filter { it.isNotEmpty() }.joinToString(" · ")
        val file = info?.optString("file").orEmpty()
        val src = listOf(info?.optString("provider").orEmpty(), info?.optString("name").orEmpty(), info?.optString("langs").orEmpty())
            .filter { it.isNotEmpty() }.joinToString(" · ")
        return buildString {
            append(head.ifEmpty { ext })
            if (file.isNotEmpty()) append("\n").append(file)
            if (src.isNotEmpty()) append("\n").append(src)
        }
    }

    private fun qualityDialog() {
        val idxs = visibleSources()
        val labels = idxs.map { qualityLabel(sources[it]) }.toMutableList()
        val sel = idxs.indexOf(si)
        val videoTracks = player?.currentTracks?.groups
            ?.filter { it.type == C.TRACK_TYPE_VIDEO }?.sumOf { it.length } ?: 0
        var adaptiveAt = -1
        if (videoTracks > 1) { adaptiveAt = labels.size; labels.add("Adaptive video tracks…") }
        choiceDialog("Quality" + provSuffix(), labels, sel) { which ->
            when {
                which < idxs.size -> {
                    val t = idxs[which]
                    if (t != si) {
                        si = t
                        oi = order.indexOf(t).coerceAtLeast(0)
                        vi = 0
                        busyRetries = 0
                        fallbackSoftware = false
                        silentIdx = -1
                        silentMode = false
                        load(player?.currentPosition ?: 0L)
                    }
                }
                which == adaptiveAt -> tracksDialog("Video", C.TRACK_TYPE_VIDEO)
            }
        }
    }

    // ---------- audio / subtitle track lists ----------
    private fun codecName(mime: String?, codecs: String?): String {
        val m = (mime ?: "").lowercase()
        val c = (codecs ?: "").lowercase()
        return when {
            m == "audio/eac3-joc" || c.contains("ec-3") && c.contains("joc") -> "Dolby Atmos"
            m == "audio/eac3" -> "Dolby Digital+"
            m == "audio/ac3" -> "Dolby Digital"
            m == "audio/true-hd" -> "Dolby TrueHD"
            m == "audio/ac4" -> "Dolby AC-4"
            m == "audio/vnd.dts" -> "DTS"
            m == "audio/vnd.dts.hd" -> if (c.contains("dtsx")) "DTS:X" else "DTS-HD"
            m.startsWith("audio/vnd.dts") -> "DTS"
            m == "audio/mp4a-latm" -> "AAC"
            m == "audio/mpeg" -> "MP3"
            m == "audio/mpeg-l2" -> "MP2"
            m == "audio/opus" -> "Opus"
            m == "audio/vorbis" -> "Vorbis"
            m == "audio/flac" -> "FLAC"
            m == "audio/alac" -> "ALAC"
            m == "audio/raw" -> "PCM"
            m == "application/x-subrip" -> "SRT"
            m == "text/vtt" -> "VTT"
            m == "text/x-ssa" -> "SSA/ASS"
            m == "application/pgs" -> "PGS"
            m == "application/vobsub" -> "VobSub"
            m == "application/dvbsubs" -> "DVB"
            m == "application/ttml+xml" -> "TTML"
            m.contains("cea-608") || m.contains("cea-708") -> "Closed captions"
            m.isEmpty() -> ""
            else -> m.substringAfter('/').uppercase()
        }
    }

    private fun channelName(n: Int): String = when (n) {
        1 -> "1.0"
        2 -> "2.0"
        6 -> "5.1"
        8 -> "7.1"
        else -> if (n > 0) "${n}ch" else ""
    }

    private fun langName(code: String?): String {
        if (code.isNullOrEmpty() || code == "und") return ""
        val n = Locale.forLanguageTag(code).displayLanguage
        return if (n.isNullOrEmpty()) code else n
    }

    private fun tracksDialog(name: String, type: Int) {
        val p = player ?: return
        val items = ArrayList<Triple<Tracks.Group, Int, String>>()
        p.currentTracks.groups.forEach { g ->
            if (g.type != type) return@forEach
            for (j in 0 until g.length) {
                val f = g.getTrackFormat(j)
                val ok = g.isTrackSupported(j)
                val line1 = if (type == C.TRACK_TYPE_AUDIO) {
                    listOf(
                        langName(f.language).ifEmpty { "Track ${items.size + 1}" },
                        codecName(f.sampleMimeType, f.codecs),
                        channelName(f.channelCount)
                    ).filter { it.isNotEmpty() }.joinToString(" · ")
                } else if (type == C.TRACK_TYPE_VIDEO) {
                    listOf(
                        if (f.height > 0) "${f.height}p" else "Video ${items.size + 1}",
                        codecName(f.sampleMimeType, f.codecs)
                    ).filter { it.isNotEmpty() }.joinToString(" · ")
                } else {
                    listOf(
                        langName(f.language).ifEmpty { "Subtitle ${items.size + 1}" },
                        codecName(f.sampleMimeType, f.codecs)
                    ).filter { it.isNotEmpty() }.joinToString(" · ")
                }
                val extra = buildList {
                    if (!f.label.isNullOrEmpty() && f.label != langName(f.language)) add(f.label!!)
                    if ((type == C.TRACK_TYPE_AUDIO || type == C.TRACK_TYPE_VIDEO) && f.bitrate > 0) add("${f.bitrate / 1000} kbps")
                    if (!ok) add("not supported on this device")
                }.joinToString(" · ")
                items.add(Triple(g, j, if (extra.isEmpty()) line1 else line1 + "\n" + extra))
            }
        }
        if (items.isEmpty()) {
            Toast.makeText(this, "No $name tracks in this stream", Toast.LENGTH_SHORT).show()
            return
        }
        val isText = type == C.TRACK_TYPE_TEXT
        val offset = if (isText) 1 else 0
        val labels = ArrayList<String>()
        if (isText) labels.add("Off")
        items.forEach { labels.add(it.third) }
        var sel = items.indexOfFirst { it.first.isTrackSelected(it.second) }.let { if (it < 0) -1 else it + offset }
        if (isText && p.trackSelectionParameters.disabledTrackTypes.contains(type)) sel = 0
        if (isText && sel < 0) sel = 0
        choiceDialog(name, labels, sel) { which ->
            val params = p.trackSelectionParameters.buildUpon()
            if (isText && which == 0) {
                params.setTrackTypeDisabled(type, true)
            } else {
                val (g, j, _) = items[which - offset]
                if (!g.isTrackSupported(j)) {
                    Toast.makeText(this, "This $name format isn't supported on this device", Toast.LENGTH_LONG).show()
                    return@choiceDialog
                }
                params.setTrackTypeDisabled(type, false)
                    .clearOverridesOfType(type)
                    .addOverride(TrackSelectionOverride(g.mediaTrackGroup, j))
            }
            p.trackSelectionParameters = params.build()
        }
    }

    private fun nextQuality(at: Long, msg: String) {
        busyRetries = 0
        // Each stream gets its own decoder attempt; don't carry the software fallback over
        fallbackSoftware = false
        if (oi < order.size - 1) {
            oi++; si = order[oi]; vi = 0
            say(msg)
            load(at)
        } else if (silentIdx >= 0 && !silentMode) {
            // No stream with working audio: play the first video that works, without sound
            silentMode = true
            oi = order.indexOf(silentIdx).coerceAtLeast(0)
            si = order[oi]; vi = 0
            say("No stream with supported audio. Playing without sound.")
            load(at)
        } else {
            val rv = pendingRevert
            if (rv != null) {
                // The stream we just switched to can't play: go back to the one that worked
                val failedName = nameOf(dubVers.getOrNull(dubIdx))
                pendingRevert = null
                sources = rv.sources
                subs = rv.subs
                dubIdx = rv.dubIdx
                detailPath = rv.detailPath
                rebuildOrder()
                oi = 0
                si = order[0]
                vi = 0
                hideLoading()
                notifyError("$failedName can't play on this device or is unavailable. Went back to the previous source.")
                load(at)
            } else {
                hideLoading()
                notifyError("Couldn't play this title. Try another provider from the Providers menu.")
            }
        }
    }

    private fun buildRenderersFactory(): DefaultRenderersFactory {
        val factory = DefaultRenderersFactory(this)
            .setEnableDecoderFallback(true)
            .setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON)

        when (if (fallbackSoftware) 2 else decoderMode) {
            1 -> { // Hardware preferred
                factory.setMediaCodecSelector(MediaCodecSelector.DEFAULT)
            }
            2 -> { // Force Software
                factory.setMediaCodecSelector { mimeType, requiresSecure, requiresTunneling ->
                    val all = MediaCodecUtil.getDecoderInfos(mimeType, requiresSecure, requiresTunneling)
                    all.filter { it.softwareOnly || !it.hardwareAccelerated }
                        .sortedByDescending { it.softwareOnly }
                        .ifEmpty { all }
                }
            }
            else -> { // Auto
                factory.setMediaCodecSelector(MediaCodecSelector.DEFAULT)
            }
        }
        return factory
    }

    private fun load(pos: Long) {
        player?.release()
        val http = DefaultHttpDataSource.Factory()
            .setUserAgent(headersFor(sources.getOrNull(si)?.first)["User-Agent"] ?: UA)
            .setAllowCrossProtocolRedirects(true)
            .setConnectTimeoutMs(15000)
            .setReadTimeoutMs(20000)
            .setDefaultRequestProperties(headersFor(sources.getOrNull(si)?.first))

        val extractors = DefaultExtractorsFactory()
            .setConstantBitrateSeekingEnabled(true)
            .setTsExtractorFlags(DefaultTsPayloadReaderFactory.FLAG_ENABLE_HDMV_DTS_AUDIO_STREAMS)
        val renderers = buildRenderersFactory()

        val p = ExoPlayer.Builder(this, renderers)
            .setMediaSourceFactory(DefaultMediaSourceFactory(DefaultDataSource.Factory(this, http), extractors))
            .build()
        player = p
        playerView.player = p

        val (url, type, q) = sources[si]
        var codecChecked = false

        p.addListener(object : Player.Listener {
            // MKV/MP4 can contain video or audio codecs this phone can't decode (HEVC 10-bit, Dolby Vision,
            // DTS, TrueHD, E-AC3...). ExoPlayer then silently skips the track: the seek bar moves but the
            // screen is black and/or there is no sound. Detect that and recover instead of hanging.
            override fun onTracksChanged(tracks: Tracks) {
                if (codecChecked) return
                val vGroups = tracks.groups.filter { it.type == C.TRACK_TYPE_VIDEO }
                val aGroups = tracks.groups.filter { it.type == C.TRACK_TYPE_AUDIO }
                if (vGroups.isEmpty() && aGroups.isEmpty()) return
                // allowExceedsCapabilities = true: a 4K/HDR stream whose decoder exists but is rated lower
                // must still be attempted. Only a missing decoder counts as unsupported.
                val videoBad = vGroups.isNotEmpty() && !tracks.isTypeSupported(C.TRACK_TYPE_VIDEO, true)
                val audioBad = aGroups.isNotEmpty() && !tracks.isTypeSupported(C.TRACK_TYPE_AUDIO, true)
                if (!videoBad && !audioBad) { codecChecked = true; return }
                codecChecked = true
                val vm = vGroups.firstOrNull()?.getTrackFormat(0)?.sampleMimeType?.substringAfter('/') ?: "?"
                val am = aGroups.firstOrNull()?.getTrackFormat(0)?.sampleMimeType?.substringAfter('/') ?: "?"
                val at = p.currentPosition
                playerView.post {
                    when {
                        // Software decoders can't do Dolby Vision either, so only retry for other codecs
                        videoBad && !fallbackSoftware && vm != "dolby-vision" -> {
                            fallbackSoftware = true
                            say("Video codec ($vm) isn't supported by hardware → trying software decoder")
                            load(at)
                        }
                        videoBad -> nextQuality(at, "Video codec ($vm) isn't supported on this device. Trying another stream…")
                        audioBad -> {
                            if (silentIdx < 0) silentIdx = si
                            if (silentMode) say("Audio codec ($am) isn't supported — playing without sound")
                            else nextQuality(at, "Audio codec ($am) isn't supported on this device. Trying another stream…")
                        }
                    }
                }
            }

            override fun onPlayerError(error: PlaybackException) {
                val httpCode = (error.cause as? HttpDataSource.InvalidResponseCodeException)?.responseCode ?: 0
                val ec = error.errorCode
                val decoderIssue = ec == PlaybackException.ERROR_CODE_DECODER_INIT_FAILED ||
                        ec == PlaybackException.ERROR_CODE_DECODING_FAILED ||
                        ec == PlaybackException.ERROR_CODE_DECODING_FORMAT_EXCEEDS_CAPABILITIES ||
                        ec == PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED ||
                        ec == PlaybackException.ERROR_CODE_DECODER_QUERY_FAILED
                val at = p.currentPosition
                playerView.post {
                    when {
                        // Rate limit
                        httpCode == 429 && busyRetries < 3 -> {
                            busyRetries++
                            say("Server is busy, retrying…")
                            // Do not reload if the user already left: that would create a new ExoPlayer
                            // (and hardware decoder) after onDestroy() and never release it.
                            playerView.postDelayed({ if (!isFinishing && !isDestroyed) load(at) }, 3000L * busyRetries)
                        }
                        // Decoder failed → if we are on Hardware/Auto, try Software once
                        decoderIssue && !fallbackSoftware -> {
                            fallbackSoftware = true
                            say("Hardware decoder failed → switching to Software")
                            load(at)
                        }
                        // Still failing or 429 → next quality
                        decoderIssue || httpCode == 429 ->
                            nextQuality(at, "This quality isn't supported. Trying a lower one…")
                        (httpCode == 401 || httpCode == 403) && vi < 3 -> {
                            vi++; load(at)
                        }
                        else -> {
                            android.util.Log.e(
                                "UHD",
                                "stream failed code=${error.errorCodeName} http=$httpCode url=${sources.getOrNull(si)?.first}",
                                error
                            )
                            nextQuality(at, "Couldn't load this stream. Trying another…")
                        }
                    }
                }
            }

            override fun onPlaybackStateChanged(state: Int) {
                if (state == Player.STATE_READY && isMovie && !trailerChecked) {
                    trailerChecked = true
                    val dur = p.duration
                    if (dur != C.TIME_UNSET && dur > 0L && dur < 600_000L) {
                        Toast.makeText(this@PlayerActivity, "Only a trailer is available for this title", Toast.LENGTH_LONG).show()
                        setResult(RESULT_OK, Intent().putExtra("trailerOf", detailPath))
                        finish()
                    }
                }
            }

            override fun onIsPlayingChanged(isPlaying: Boolean) {
                if (isPlaying) {
                    info.visibility = View.GONE
                    hideLoading()
                    pendingRevert = null   // the stream we switched to plays fine
                }
            }
        })

        val b = MediaItem.Builder().setUri(url)
        // Force MIME only for adaptive manifests. For MKV/MP4/WebM/TS/etc. allow the
        // progressive extractors to sniff the actual container, including signed URLs
        // whose path has no extension or whose provider labels the format imprecisely.
        when (normalizedStreamType(url, type)) {
            "m3u8" -> b.setMimeType(MimeTypes.APPLICATION_M3U8)
            "mpd" -> b.setMimeType(MimeTypes.APPLICATION_MPD)
            "ism" -> b.setMimeType(MimeTypes.APPLICATION_SS)
        }
        b.setSubtitleConfigurations(subs.map { (u, lang, label) ->
            MediaItem.SubtitleConfiguration.Builder(Uri.parse(u))
                .setMimeType(if (u.contains(".vtt")) MimeTypes.TEXT_VTT else MimeTypes.APPLICATION_SUBRIP)
                .setLanguage(lang).setLabel(label)
                .setSelectionFlags(if (lang.startsWith("en")) C.SELECTION_FLAG_DEFAULT else 0)
                .build()
        })
        p.setMediaItem(b.build(), pos)
        p.prepare()
        p.playWhenReady = true
    }

    override fun onStop() {
        super.onStop()
        player?.pause()
    }

    override fun onDestroy() {
        player?.release()
        player = null
        if (current === this) current = null
        super.onDestroy()
    }
}