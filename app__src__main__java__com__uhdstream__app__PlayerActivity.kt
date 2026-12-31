package com.uhdstream.app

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
import androidx.media3.exoplayer.drm.DefaultDrmSessionManager
import androidx.media3.exoplayer.drm.FrameworkMediaDrm
import androidx.media3.exoplayer.drm.LocalMediaDrmCallback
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
        fun playing() = current != null
        @Volatile var current: PlayerActivity? = null
        private val GOLD = Color.parseColor("#FFFFFF")
        private val GOLD_LIGHT = Color.parseColor("#FFFFFF")
        private val INK = Color.parseColor("#000000")
        private val CARD = Color.parseColor("#141414")
        private val MUTED = Color.parseColor("#AAAAAA")
        private val ERR = Color.parseColor("#FF9B8F")
    }

    private var player: Player? = null
    // Set when Android's decoder can't handle a stream, so it is replayed with mpv
    private var forceMpv = false
    private var pendingAudio = -1
    private var pendingEp: Pair<Int, Int>? = null   // set while the next episode is being fetched
    private var autoNext = true
    private var subSize = 1      // index into subScales
    private var subColor = 0     // index into subColorNames
    private var subBack = 1      // 0 none, 1 outline, 2 box
    private val subScales = floatArrayOf(0.8f, 1f, 1.3f, 1.6f)
    private val subSizeNames = listOf("Small", "Medium", "Large", "Extra large")
    private val subColorNames = listOf("White", "Yellow", "Cyan", "Green")
    private val subColorHex = listOf("#FFFFFF", "#FFEB3B", "#4DE8FF", "#76FF7A")
    private val subBackNames = listOf("None", "Outline", "Box")

    private fun applySubtitleStyle() {
        val sv = playerView.subtitleView ?: return
        sv.setApplyEmbeddedStyles(false)
        sv.setFractionalTextSize(0.0533f * subScales[subSize])
        sv.setStyle(androidx.media3.ui.CaptionStyleCompat(
            Color.parseColor(subColorHex[subColor]),
            if (subBack == 2) 0xB0000000.toInt() else Color.TRANSPARENT,
            Color.TRANSPARENT,
            if (subBack == 1) androidx.media3.ui.CaptionStyleCompat.EDGE_TYPE_OUTLINE
            else androidx.media3.ui.CaptionStyleCompat.EDGE_TYPE_NONE,
            Color.BLACK, null))
    }

    private fun subtitleSetting(title: String, names: List<String>, current: Int, save: (Int) -> Unit) {
        choiceDialog(title, names, current) {
            save(it)
            savePlayerPrefs()
            applySubtitleStyle()
            if (player is MpvPlayer) load(player?.currentPosition ?: 0L)
        }
    }

    private fun resumeKey() = "$baseTitle|$seasonNum|$episodeNum"

    private fun saveResume() {
        val p = player ?: return
        if (isLive) return
        val pos = p.currentPosition
        val dur = p.duration
        if (pos < 10_000L) return   // a stream that never started must not erase the saved spot
        val prefs = getSharedPreferences("resume", MODE_PRIVATE).edit()
        if (dur > 0 && pos > dur - 60_000L) prefs.remove(resumeKey()) else prefs.putLong(resumeKey(), pos)
        prefs.apply()
    }
    private var autoNextJob: Runnable? = null

    private var recFile: java.io.File? = null
    private var recPending = false   // waiting for mpv to start playing
    private var recBtn: Button? = null

    private fun hasDrmSource() = srcInfo[sources[si].first]?.let {
        it.optString("drmScheme").isNotBlank() && it.optString("drmLicenseUrl").isNotBlank()
    } == true

    private fun toast(msg: String) = Toast.makeText(applicationContext, msg, Toast.LENGTH_LONG).show()

    private fun toggleRecording() {
        if (recFile != null || recPending) { recPending = false; stopRecording(); recBtn?.text = "Record"; return }
        if (hasDrmSource()) { toast("Protected streams can't be recorded"); return }
        recPending = true
        recBtn?.text = "Stop Rec"
        val p = player
        if (p is MpvPlayer) { if (p.isPlaying) startRecording() }
        else { forceMpv = true; load(p?.currentPosition ?: 0L) }   // only mpv can record
    }

    private fun startRecording() {
        val mp = player as? MpvPlayer ?: return
        val dir = getExternalFilesDir(android.os.Environment.DIRECTORY_MOVIES) ?: filesDir
        val title = baseTitle.replace(Regex("[^\\p{L}\\p{N} ._-]"), "_").take(60)
        val file = java.io.File(dir, "${title}_${System.currentTimeMillis()}.mkv")
        recPending = false
        recFile = file
        mp.record(file.absolutePath)
        toast("Recording started")
        playerView.postDelayed({
            if (recFile == file && file.length() == 0L) { stopRecording(); toast("This stream couldn't be recorded") }
        }, 10_000L)
    }

    private fun stopRecording() {
        val file = recFile ?: return
        recFile = null
        recBtn?.text = "Record"
        val app = applicationContext
        (player as? MpvPlayer)?.record(null) { thread { publishRecording(app, file) } }
    }

    // Move the finished file to the public Movies folder (Android 10+) so other apps can open it
    private fun publishRecording(app: android.content.Context, file: java.io.File) {
        if (file.length() == 0L) { file.delete(); return }
        var msg = "Saved: ${file.absolutePath}"
        if (Build.VERSION.SDK_INT >= 29) {
            var uri: Uri? = null
            try {
                val values = android.content.ContentValues().apply {
                    put(android.provider.MediaStore.MediaColumns.DISPLAY_NAME, file.name)
                    put(android.provider.MediaStore.MediaColumns.MIME_TYPE, "video/x-matroska")
                    put(android.provider.MediaStore.MediaColumns.RELATIVE_PATH, "Movies/UHD Stream")
                }
                uri = app.contentResolver.insert(android.provider.MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
                app.contentResolver.openOutputStream(uri!!)!!.use { out -> file.inputStream().use { it.copyTo(out, 1 shl 20) } }
                file.delete()
                msg = "Saved in Movies/UHD Stream"
            } catch (_: Exception) {
                uri?.let { app.contentResolver.delete(it, null, null) }   // keep the original file
            }
        }
        android.os.Handler(app.mainLooper).post { Toast.makeText(app, msg, Toast.LENGTH_LONG).show() }
    }

    private fun cancelAutoNext(): Boolean {
        val job = autoNextJob ?: return false
        playerView.removeCallbacks(job)
        autoNextJob = null
        info.visibility = View.GONE
        return true
    }

    private fun scheduleAutoNext() {
        if (!autoNext || isLive || autoNextJob != null || nextSameSeason() == null) return
        info.removeCallbacks(hideInfoRunnable)
        info.setTextColor(Color.WHITE)
        info.text = "Next episode in 8 seconds. Press Back to cancel."
        info.visibility = View.VISIBLE
        val job = Runnable {
            autoNextJob = null
            info.visibility = View.GONE
            if (!isFinishing && !isDestroyed) nextEpisode()
        }
        autoNextJob = job
        playerView.postDelayed(job, 8000L)
    }

    // A provider's episode list covers one season, so stay inside it
    private fun nextSameSeason(): Pair<Int, Int>? {
        val idx = episodesList.indexOfFirst { it.first == seasonNum && it.second == episodeNum }
        if (idx < 0) return null
        return episodesList.getOrNull(idx + 1)?.takeIf { it.first == seasonNum }
    }
    private var prefLangs = listOf("Hindi", "English")
    private val langCodes = mapOf("Hindi" to "hi,hin", "English" to "en,eng", "Tamil" to "ta,tam",
        "Telugu" to "te,tel", "Malayalam" to "ml,mal", "Kannada" to "kn,kan", "Bengali" to "bn,ben",
        "Punjabi" to "pa,pan", "Japanese" to "ja,jpn", "Korean" to "ko,kor", "Spanish" to "es,spa", "French" to "fr,fre,fra")
    // Audio tracks in the preferred order; with no match the file's original/default track plays
    private fun audioCodes(): List<String> = prefLangs.flatMap { langCodes[it]?.split(",") ?: emptyList() }

    private fun prefRank(i: Int): Int {
        val o = srcInfo[sources[i].first]
        val text = listOf("langs", "name", "file").joinToString(" ") { o?.optString(it).orEmpty() }
        val first = prefLangs.getOrElse(0) { "" }
        val second = prefLangs.getOrElse(1) { "" }
        return when {
            text.contains(first, true) -> 0
            text.contains("dual", true) || text.contains("multi", true) -> 1
            text.contains(second, true) -> 2
            langCodes.keys.none { text.contains(it, true) } -> 3
            else -> 4
        }
    }
    private var loadToken = 0
    private lateinit var playerView: PlayerView
    private var isLive = false
    private var liveSpeed = 1f
    private lateinit var sources: List<Triple<String, String, Int>> // url, type, quality
    private var subs: List<Triple<String, String, String>> = emptyList()
    // Per-stream request headers supplied by the providers, keyed by stream URL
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
            .putBoolean("auto_next", autoNext)
            .putInt("sub_size", subSize)
            .putInt("sub_color", subColor)
            .putInt("sub_back", subBack)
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
            lang = o.optString("langName").ifEmpty { o.optString("lang", "Original") },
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
                val curFullId = if (cur != null) cur.provider + "|" + cur.subjectId + "|" + cur.lang else null
                val curId = if (cur != null) cur.provider + "|" + cur.subjectId else null
                val nv = parseDubVers(JSONArray(json))
                dubVers = nv
                dubs = nv.map { it.lang }
                if (curFullId != null) {
                    val niExact = nv.indexOfFirst { it.provider + "|" + it.subjectId + "|" + it.lang == curFullId }
                    val ni = if (niExact >= 0) niExact else nv.indexOfFirst { it.provider + "|" + it.subjectId == curId }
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
        loadingText.text = if (isLive) "Loading" else msg   // live TV: white shining line + "Loading"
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
        this.text = text
        setTextColor(Color.WHITE); setBackgroundColor(Color.TRANSPARENT)
        textSize = if (tvMode) 14f else 12f; setAllCaps(false); typeface = Typeface.DEFAULT_BOLD
        minWidth = 0; minimumWidth = 0; setPadding(dp(12), 0, dp(12), 0)
        isFocusable = true
        isFocusableInTouchMode = tvMode
        setOnFocusChangeListener { _, has ->
            setTextColor(if (has) Color.BLACK else Color.WHITE)
            setBackgroundColor(if (has) Color.WHITE else Color.TRANSPARENT)
            if (has) showControls()
        }
        setOnClickListener { showControls(); onClick(this) }
    }

    private val tvMode by lazy {
        getSharedPreferences("ui", MODE_PRIVATE).getString("mode", "") == "tv" ||
            (getSystemService(UI_MODE_SERVICE) as? android.app.UiModeManager)?.currentModeType ==
            android.content.res.Configuration.UI_MODE_TYPE_TELEVISION ||
            !packageManager.hasSystemFeature(android.content.pm.PackageManager.FEATURE_TOUCHSCREEN)
    }

    private lateinit var overlay: FrameLayout
    private lateinit var actionBar: LinearLayout
    private lateinit var seekRow: LinearLayout
    private lateinit var seekBar: android.widget.SeekBar
    private lateinit var timeText: TextView
    private lateinit var playBtn: android.widget.ImageView
    private lateinit var rewBtn: android.widget.ImageView
    private lateinit var fwdBtn: android.widget.ImageView
    private lateinit var unlockBtn: Button
    private var locked = false
    private val uiHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private var hideAt = 0L
    private val tick = object : Runnable {
        override fun run() {
            if (overlay.visibility != View.VISIBLE) return
            refreshControls()
            if (playerView.player?.isPlaying == true && System.currentTimeMillis() > hideAt) hideControls()
            else uiHandler.postDelayed(this, 500)
        }
    }

    private class Icon(private val kind: Int) : android.graphics.drawable.Drawable() {
        private val p = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
        override fun draw(c: android.graphics.Canvas) {
            c.save()
            c.translate(bounds.left.toFloat(), bounds.top.toFloat())
            c.scale(bounds.width() / 24f, bounds.height() / 24f)
            p.style = android.graphics.Paint.Style.FILL
            when (kind) {
                0 -> c.drawPath(android.graphics.Path().apply { moveTo(7f, 4f); lineTo(20f, 12f); lineTo(7f, 20f); close() }, p)
                1 -> { c.drawRect(6f, 4f, 10f, 20f, p); c.drawRect(14f, 4f, 18f, 20f, p) }
                else -> {   // 2 = back 10s, 3 = forward 10s
                    p.textAlign = android.graphics.Paint.Align.CENTER; p.textSize = 7f; p.typeface = Typeface.DEFAULT_BOLD
                    c.drawText("10", 12f, 15.5f, p)
                    p.style = android.graphics.Paint.Style.STROKE; p.strokeWidth = 1.8f
                    if (kind == 2) c.scale(-1f, 1f, 12f, 12f)
                    c.drawArc(3f, 3f, 21f, 21f, -60f, 300f, false, p)
                    c.drawLines(floatArrayOf(12f, 1f, 15.5f, 4.5f, 15.5f, 4.5f, 12f, 7f), p)
                }
            }
            c.restore()
        }
        override fun setAlpha(a: Int) { p.alpha = a }
        override fun setColorFilter(f: android.graphics.ColorFilter?) { p.colorFilter = f }
        @Deprecated("Deprecated in Java")
        override fun getOpacity() = android.graphics.PixelFormat.TRANSLUCENT
    }

    private fun iconBtn(kind: Int, size: Int, onClick: () -> Unit) = android.widget.ImageView(this).apply {
        setImageDrawable(Icon(kind))
        setPadding(dp(size / 5), dp(size / 5), dp(size / 5), dp(size / 5))
        layoutParams = LinearLayout.LayoutParams(dp(size), dp(size)).apply { leftMargin = dp(28); rightMargin = dp(28) }
        isFocusable = true
        isFocusableInTouchMode = tvMode
        setOnFocusChangeListener { v, has ->
            v.background = if (has) GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(0x55FFFFFF) } else null
            if (has) showControls()
        }
        setOnClickListener { showControls(); onClick() }
    }

    private fun timeOf(ms: Long): String {
        val t = ms.coerceAtLeast(0L) / 1000
        return if (t >= 3600) "%d:%02d:%02d".format(t / 3600, t / 60 % 60, t % 60) else "%d:%02d".format(t / 60, t % 60)
    }

    private fun refreshControls() {
        val p = playerView.player ?: return
        playBtn.setImageDrawable(Icon(if (p.isPlaying) 1 else 0))
        val d = p.duration
        if (d > 0) {
            seekBar.max = (d / 1000).toInt()
            seekBar.keyProgressIncrement = 10
            if (!seekBar.isPressed) seekBar.progress = (p.currentPosition / 1000).toInt()
            timeText.text = "${timeOf(p.currentPosition)} / ${timeOf(d)}"
        }
    }

    private fun seekBy(ms: Long) {
        val p = playerView.player ?: return
        if (isLive) return
        val end = if (p.duration > 0) p.duration else Long.MAX_VALUE
        p.seekTo((p.currentPosition + ms).coerceIn(0L, end))
    }

    private fun togglePlay() {
        val p = playerView.player ?: return
        if (p.isPlaying) p.pause() else p.play()
    }

    private fun showControls() {
        if (isInPictureInPictureMode) return
        hideAt = System.currentTimeMillis() + if (tvMode) 8000L else 4000L
        if (locked) { unlockBtn.visibility = View.VISIBLE; return }
        if (overlay.visibility != View.VISIBLE) overlay.visibility = View.VISIBLE
        uiHandler.removeCallbacks(tick)
        tick.run()
    }

    private fun buildControls(): FrameLayout {
        overlay = FrameLayout(this).apply { setBackgroundColor(0x77000000); visibility = View.GONE }
        rewBtn = iconBtn(2, 72) { seekBy(-10_000L) }
        playBtn = iconBtn(0, 84) { togglePlay(); refreshControls() }
        fwdBtn = iconBtn(3, 72) { seekBy(10_000L) }
        val middle = LinearLayout(this).apply { gravity = Gravity.CENTER; addView(rewBtn); addView(playBtn); addView(fwdBtn) }
        seekBar = android.widget.SeekBar(this).apply {
            progressTintList = ColorStateList.valueOf(Color.WHITE)
            thumbTintList = ColorStateList.valueOf(Color.WHITE)
            isFocusable = true
            isFocusableInTouchMode = tvMode
            setOnFocusChangeListener { v, has -> v.scaleY = if (has) 1.6f else 1f; if (has) showControls() }
            setOnSeekBarChangeListener(object : android.widget.SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(b: android.widget.SeekBar, v: Int, user: Boolean) {
                    if (user) { playerView.player?.seekTo(v * 1000L); hideAt = System.currentTimeMillis() + 6000L }
                }
                override fun onStartTrackingTouch(b: android.widget.SeekBar) { hideAt = Long.MAX_VALUE }
                override fun onStopTrackingTouch(b: android.widget.SeekBar) { showControls() }
            })
        }
        timeText = TextView(this).apply { setTextColor(Color.WHITE); textSize = 13f }
        seekRow = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(seekBar, LinearLayout.LayoutParams(0, dp(32), 1f)); addView(timeText)
        }
        val scroll = android.widget.HorizontalScrollView(this).apply { isFillViewport = true; addView(actionBar) }
        val bottom = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(32), 0, dp(32), dp(12))
            addView(seekRow); addView(scroll)
        }
        overlay.addView(middle, FrameLayout.LayoutParams(-1, -2, Gravity.CENTER))
        overlay.addView(topBar, FrameLayout.LayoutParams(-1, -2, Gravity.TOP))
        overlay.addView(bottom, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))
        return overlay
    }

    // Phone: tap shows or hides, double tap seeks, swipe sets brightness (left) or volume (right)
    private fun gestures(): View.OnTouchListener {
        var width = 1
        var travel = 0f
        val am = getSystemService(AUDIO_SERVICE) as android.media.AudioManager
        val g = android.view.GestureDetector(this, object : android.view.GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: android.view.MotionEvent) = true
            override fun onSingleTapConfirmed(e: android.view.MotionEvent): Boolean {
                if (overlay.visibility == View.VISIBLE) hideControls() else showControls()
                return true
            }
            override fun onDoubleTap(e: android.view.MotionEvent): Boolean {
                if (!locked) seekBy(if (e.x < width / 2) -10_000L else 10_000L)
                return true
            }
            override fun onScroll(a: android.view.MotionEvent?, b: android.view.MotionEvent, dx: Float, dy: Float): Boolean {
                if (locked) return true
                travel += dy
                if (kotlin.math.abs(travel) < dp(16)) return true
                val up = if (travel > 0) 1 else -1
                travel = 0f
                if (b.x > width / 2) am.adjustStreamVolume(android.media.AudioManager.STREAM_MUSIC, up, android.media.AudioManager.FLAG_SHOW_UI)
                else window.attributes = window.attributes.apply {
                    val now = if (screenBrightness < 0f) 0.5f else screenBrightness
                    screenBrightness = (now + up * 0.06f).coerceIn(0.02f, 1f)
                }
                return true
            }
        })
        return View.OnTouchListener { v, e -> width = v.width; g.onTouchEvent(e) }
    }

    private fun controlsShown() = overlay.visibility == View.VISIBLE

    private fun hideControls() {
        uiHandler.removeCallbacks(tick)
        currentFocus?.clearFocus()
        overlay.visibility = View.GONE
        unlockBtn.visibility = View.GONE
        playerView.requestFocus()
    }

    override fun dispatchKeyEvent(event: android.view.KeyEvent): Boolean {
        if (event.keyCode == K.KEYCODE_BACK) return super.dispatchKeyEvent(event)
        val p = playerView.player ?: return super.dispatchKeyEvent(event)
        val down = event.action == K.ACTION_DOWN
        val first = down && event.repeatCount == 0
        val step = (10_000L * (1 + event.repeatCount / 4)).coerceAtMost(120_000L)
        when (event.keyCode) {
            K.KEYCODE_MEDIA_PLAY_PAUSE -> if (first) { togglePlay(); showControls() }
            K.KEYCODE_MEDIA_PLAY -> if (first) p.play()
            K.KEYCODE_MEDIA_PAUSE -> if (first) { p.pause(); showControls() }
            K.KEYCODE_MEDIA_STOP -> if (first) finish()
            K.KEYCODE_MEDIA_FAST_FORWARD, K.KEYCODE_MEDIA_SKIP_FORWARD -> if (down) { seekBy(30_000L); showControls() }
            K.KEYCODE_MEDIA_REWIND, K.KEYCODE_MEDIA_SKIP_BACKWARD -> if (down) { seekBy(-30_000L); showControls() }
            K.KEYCODE_MEDIA_NEXT -> if (first && hasNextEpisode()) nextEpisode()
            K.KEYCODE_MEDIA_PREVIOUS -> if (first) { if (!isLive) p.seekTo(0L); showControls() }
            else -> {
                val dpad = event.keyCode in listOf(K.KEYCODE_DPAD_LEFT, K.KEYCODE_DPAD_RIGHT, K.KEYCODE_DPAD_UP,
                    K.KEYCODE_DPAD_DOWN, K.KEYCODE_DPAD_CENTER, K.KEYCODE_ENTER, K.KEYCODE_NUMPAD_ENTER, K.KEYCODE_MENU)
                if (!dpad) return super.dispatchKeyEvent(event)
                if (controlsShown()) {   // the remote moves between buttons
                    hideAt = System.currentTimeMillis() + 8000L
                    if (currentFocus == null || currentFocus === playerView) {   // nothing selected yet
                        if (down) (if (locked) unlockBtn else playBtn).requestFocus()
                        return true
                    }
                    return super.dispatchKeyEvent(event)
                }
                if (!down) return true
                when (event.keyCode) {
                    K.KEYCODE_DPAD_LEFT -> seekBy(-step)
                    K.KEYCODE_DPAD_RIGHT -> seekBy(step)
                    else -> if (first) {
                        if (event.keyCode != K.KEYCODE_DPAD_UP && event.keyCode != K.KEYCODE_DPAD_DOWN &&
                            event.keyCode != K.KEYCODE_MENU) togglePlay()
                        showControls()
                        if (locked) unlockBtn.requestFocus() else playBtn.requestFocus()
                    }
                }
            }
        }
        return true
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
        autoNext = prefs.getBoolean("auto_next", true)
        subSize = prefs.getInt("sub_size", 1)
        subColor = prefs.getInt("sub_color", 0)
        subBack = prefs.getInt("sub_back", 1)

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
        isLive = d.optBoolean("live", false)
        dubIdx = d.optInt("dub", 0)
        startPos = d.optLong("startPos", 0L)
        val da = d.optJSONArray("dubs")
        if (da != null) dubs = (0 until da.length()).map { da.optString(it, "Original") }
        val dva = d.optJSONArray("dubVers")
        if (dva != null) dubVers = parseDubVers(dva)
        d.optJSONArray("prefLangs")?.let { a -> prefLangs = (0 until a.length()).map { a.optString(it) } }
        sources = parseSources(d.getJSONArray("sources"))
        rebuildOrder()
        oi = 0
        si = order[0]
        subs = parseSubs(d.optJSONArray("subs"))

        playerView = PlayerView(this).apply {
            resizeMode = aspectModes[aspect]
            setShowSubtitleButton(false)
            // never cover the video with a black shutter while sound is already playing
            setShutterBackgroundColor(Color.TRANSPARENT)
            setShowBuffering(PlayerView.SHOW_BUFFERING_NEVER)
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
            setPadding(dp(24), dp(8), dp(24), dp(8))
        }
        actionBar = LinearLayout(this).apply { gravity = Gravity.CENTER }
        topBar.addView(barBtn("←") { finish() })
        titleView = TextView(this).apply {
            text = title
            setTextColor(Color.WHITE)
            textSize = 17f
            gravity = Gravity.CENTER
            typeface = Typeface.DEFAULT_BOLD
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
        }
        topBar.addView(titleView)
        nextEpBtn = barBtn("Next Ep") { nextEpisode() }
        updateNextEpBtn()
        actionBar.addView(nextEpBtn)
        if (!isMovie && !isLive) actionBar.addView(barBtn("Skip +85s") {
            player?.let { p -> p.seekTo(p.currentPosition + 85_000L) }
        })
        actionBar.addView(barBtn("Providers") { providersDialog() })
        actionBar.addView(barBtn("Dub") { dubDialog() })
        actionBar.addView(barBtn("Audio") { tracksDialog("Audio", C.TRACK_TYPE_AUDIO) })
        actionBar.addView(barBtn("Subtitles") { tracksDialog("Subtitles", C.TRACK_TYPE_TEXT) })
        actionBar.addView(barBtn("Quality") { qualityDialog() })
        actionBar.addView(barBtn("Settings") { settingsDialog() })
        aspectBtn = barBtn(aspectNames[aspect]) {
            aspect = (aspect + 1) % aspectModes.size
            playerView.resizeMode = aspectModes[aspect]
            it.text = aspectNames[aspect]
            val z = if (isLive && aspect == 2) 1.09f else 1f
            playerView.videoSurfaceView?.apply { scaleX = z; scaleY = z }
        }
        actionBar.addView(aspectBtn)
        if (!tvMode) actionBar.addView(barBtn("Lock") {
            locked = true; overlay.visibility = View.GONE; unlockBtn.visibility = View.VISIBLE
        })
        unlockBtn = barBtn("Unlock") { locked = false; unlockBtn.visibility = View.GONE; showControls() }
        unlockBtn.visibility = View.GONE
        unlockBtn.setBackgroundColor(0xCC000000.toInt())
        playerView.useController = false
        val touch = gestures()
        playerView.setOnTouchListener(touch)
        val root = FrameLayout(this)
        root.setBackgroundColor(Color.BLACK)
        root.addView(playerView, FrameLayout.LayoutParams(-1, -1))
        root.addView(buildControls(), FrameLayout.LayoutParams(-1, -1))
        overlay.setOnTouchListener(touch)
        root.addView(unlockBtn, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER_VERTICAL or Gravity.START))
        root.addView(info, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM or Gravity.START))

        loadingBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            visibility = View.GONE
            isClickable = false   // never blocks the player controls underneath
        }
        loadingBox.addView(ShineLine(this), LinearLayout.LayoutParams(dp(if (tvMode) 340 else 240), dp(16)))
        loadingText = TextView(this).apply {
            setTextColor(0xB3FFFFFF.toInt()); textSize = 13f; typeface = Typeface.DEFAULT_BOLD
            letterSpacing = 0.12f; setPadding(0, dp(10), 0, 0)
        }
        loadingBox.addView(loadingText)
        root.addView(loadingBox, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER))
        if (isLive) {
            // Live TV: only back, speed and play/pause
            playerView.resizeMode = androidx.media3.ui.AspectRatioFrameLayout.RESIZE_MODE_FILL
            playerView.videoSurfaceView?.apply { scaleX = 1.09f; scaleY = 1.09f }
            actionBar.removeAllViews()
            actionBar.addView(barBtn("Speed") { speedDialog() })
            aspect = 2; aspectBtn.text = aspectNames[aspect]
            actionBar.addView(aspectBtn)   // Fit / Fill / Stretch for live channels too
            seekRow.visibility = View.GONE
            rewBtn.visibility = View.GONE
            fwdBtn.visibility = View.GONE
        }
        recBtn = barBtn("Record") { toggleRecording() }
        actionBar.addView(recBtn)
        actionBar.addView(barBtn("PiP") { enterPip() })
        setContentView(root)
        if (tvMode) playerView.requestFocus()
        showControls()
        onBackPressedDispatcher.addCallback(this, object : androidx.activity.OnBackPressedCallback(true) {
            override fun handleOnBackPressed() { if (cancelAutoNext()) return; if (locked) { showControls(); return }; if (controlsShown()) hideControls() else finish() }
        })

        applySubtitleStyle()
        if (startPos <= 0L && !isLive) startPos = getSharedPreferences("resume", MODE_PRIVATE).getLong(resumeKey(), 0L)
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
        forceMpv = false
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
            { prefRank(it) },
            { if (!hdrEnabled && sources[it].third > 1080) 1 else 0 },
            { -sources[it].third }
        ))
    }

    private fun speedDialog() {
        val speeds = listOf(0.5f, 0.75f, 1f, 1.25f, 1.5f, 2f)
        choiceDialog("Speed", speeds.map { "${it}x" }, speeds.indexOf(liveSpeed)) {
            liveSpeed = speeds[it]
            playerView.player?.setPlaybackSpeed(liveSpeed)
        }
    }

    private fun settingsDialog() {
        val decoderLabels = arrayOf("Auto", "Hardware", "Software")
        val items = listOf(
            "Decoder: ${decoderLabels[decoderMode]}",
            "HDR: ${if (hdrEnabled) "On" else "Off"}",
            "Dolby: ${if (dolbyEnabled) "On" else "Off"}",
            "Auto-play next episode: ${if (autoNext) "On" else "Off"}",
            "Subtitle size: ${subSizeNames[subSize]}",
            "Subtitle colour: ${subColorNames[subColor]}",
            "Subtitle background: ${subBackNames[subBack]}"
        )
        choiceDialog("Player Settings", items, -1) { which ->
            when (which) {
                4 -> subtitleSetting("Subtitle size", subSizeNames, subSize) { subSize = it }
                5 -> subtitleSetting("Subtitle colour", subColorNames, subColor) { subColor = it }
                6 -> subtitleSetting("Subtitle background", subBackNames, subBack) { subBack = it }
                3 -> {
                    autoNext = !autoNext
                    if (!autoNext) cancelAutoNext()
                    savePlayerPrefs()
                    Toast.makeText(this, "Auto-play ${if (autoNext) "On" else "Off"}", Toast.LENGTH_SHORT).show()
                }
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
            // Streams are resolved by the page's provider engine.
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
    private fun switchViaJs(which: Int, ver: DubVer, episode: Pair<Int, Int>? = null) {
        val main = MainActivity.instance ?: return
        val tok = ++switchToken
        switchingDub = true
        pendingSwitchIdx = which
        cancelAutoNext()
        pendingEp = episode
        pendingSwitchAt = if (episode != null) 0L else player?.currentPosition ?: 0L
        player?.pause()
        showLoading(if (episode != null) "Loading episode ${episode.second}…" else "Switching to ${nameOf(ver)}…")
        main.requestPlayerSwitch(tok, which, episode?.first ?: seasonNum, episode?.second ?: episodeNum)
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
            pendingEp?.let { (se, ep) ->
                saveResume()
                seasonNum = se
                episodeNum = ep
                title = "$baseTitle · S$se E$ep"
                titleView.text = title
                updateNextEpBtn()
                pendingRevert = null   // never fall back to the episode that just ended
                pendingEp = null
            }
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
        cancelAutoNext()
        if (switchingDub || !hasNextEpisode()) return
        val next = nextSameSeason()
        val ver = dubVers.getOrNull(dubIdx)
        if (next == null || ver == null || MainActivity.instance == null) {
            Toast.makeText(this, "Go back and pick the next season from the list", Toast.LENGTH_LONG).show()
            return
        }
        switchViaJs(dubIdx, ver, next)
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
                setColor(INK); cornerRadius = dp(20).toFloat(); setStroke(dp(1), 0x66FFFFFF)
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
                    setColor(if (isSel) 0x33FFFFFF else CARD)
                    cornerRadius = dp(14).toFloat()
                    setStroke(if (isSel) dp(2) else dp(1), if (isSel) GOLD else 0x2EFFFFFF)
                }
                isClickable = true
                isFocusable = true
                isFocusableInTouchMode = true
                setOnFocusChangeListener { v, has -> v.alpha = if (has) 1f else 0.7f; v.scaleX = if (has) 1.03f else 1f; v.scaleY = v.scaleX }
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
            setOnFocusChangeListener { v, has -> v.setBackgroundColor(if (has) 0x44FFFFFF else 0) }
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
            else -> v.provider.replaceFirstChar { it.uppercase() }
        }
    }

    private fun provSuffix(): String {
        val v = dubVers.getOrNull(dubIdx) ?: return ""
        return " · " + nameOf(v)
    }

    private val languageNames = listOf("Hindi", "English", "Tamil", "Telugu", "Malayalam", "Kannada", "Bengali",
        "Marathi", "Punjabi", "Gujarati", "Urdu", "Japanese", "Korean", "Chinese", "Spanish", "French",
        "German", "Italian", "Russian", "Arabic", "Thai", "Turkish", "Portuguese", "Indonesian")

    // Some providers put a file title ("1080p [2GB]") where the language goes: keep only real language words
    private fun dubName(v: DubVer): String {
        val found = languageNames.filter { v.lang.contains(it, ignoreCase = true) }
        return when {
            found.isNotEmpty() -> found.joinToString(" + ")
            v.lang.contains("dual", ignoreCase = true) -> "Dual Audio"
            v.lang.contains("multi", ignoreCase = true) -> "Multi Audio"
            v.lang.equals("Original", ignoreCase = true) -> "Original"
            else -> ""
        }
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
            val langs = group.map { dubName(it) }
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
        val names = sameProv.map { dubName(dubVers[it]) }.filter { it.isNotEmpty() }.distinct()
        if (cur != null && names.size > 1) {
            choiceDialog("Dub" + provSuffix(), names, names.indexOf(dubName(cur))) { which ->
                val t = sameProv.first { dubName(dubVers[it]) == names[which] }
                if (names[which] != dubName(cur)) switchDubInPlace(t)
            }
            return
        }
        // Otherwise: language groups found in this provider's streams
        val groups = sources.indices.map { langOf(it) }.filter { it.isNotEmpty() }.distinct()
        if (groups.size <= 1) {
            val only = groups.firstOrNull() ?: names.firstOrNull()
            // No language named by the provider: show what is really inside this file
            if (only == null) tracksDialog("Audio", C.TRACK_TYPE_AUDIO)
            else choiceDialog("Dub" + provSuffix(), listOf(only), 0) { }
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
        // Other files this same provider has for the same language
        val cur = dubVers.getOrNull(dubIdx)
        val others = if (cur == null) emptyList() else dubVers.indices.filter {
            it != dubIdx && keyOf(dubVers[it]) == keyOf(cur) && dubName(dubVers[it]) == dubName(cur)
        }
        val othersAt = labels.size
        others.forEach { labels.add(dubVers[it].lang + "\nAnother file from " + nameOf(cur) + " · tap to load") }
        val size = player?.videoSize
        val playing = if (size != null && size.height > 0) " · playing ${size.width}×${size.height}" else ""
        choiceDialog("Quality" + provSuffix() + playing, labels, sel) { which ->
            when {
                which >= othersAt -> switchDubInPlace(others[which - othersAt])
                which < idxs.size -> {
                    val t = idxs[which]
                    if (t != si) {
                        si = t
                        oi = order.indexOf(t).coerceAtLeast(0)
                        vi = 0
                        busyRetries = 0
                        forceMpv = false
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
                if (!g.isTrackSupported(j) && type == C.TRACK_TYPE_AUDIO && p is ExoPlayer) {
                    pendingAudio = items.take(which - offset).size
                    forceMpv = true
                    load(p.currentPosition)
                    return@choiceDialog
                }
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
        forceMpv = false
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

    private fun buildRenderersFactory(): DefaultRenderersFactory =
        DefaultRenderersFactory(this).setEnableDecoderFallback(true)

    private fun displaySupportsHdr(): Boolean {
        @Suppress("DEPRECATION")
        val caps = windowManager.defaultDisplay.hdrCapabilities
        return caps != null && caps.supportedHdrTypes.isNotEmpty()
    }

    // Android's hardware decoder runs off the UI thread and stays much cooler, so it goes first.
    // mpv takes over when Android can't play the file (see onTracksChanged / onPlayerError).
    private fun useAndroidDecoder(i: Int): Boolean {
        if (forceMpv || decoderMode == 2 || fallbackSoftware) return false
        if (isDolbyVisionSource(i)) return dolbyEnabled && hasDolbyVisionDecoder
        val tags = srcInfo[sources[i].first]?.optString("tags").orEmpty()
        return hdrEnabled || !tags.contains("HDR", ignoreCase = true)
    }

    private fun hexToBase64Url(hex: String): String {
        val clean = hex.replace("-", "").trim()
        val bytes = ByteArray(clean.length / 2) { i ->
            clean.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        }
        return android.util.Base64.encodeToString(
            bytes,
            android.util.Base64.URL_SAFE or android.util.Base64.NO_PADDING or android.util.Base64.NO_WRAP
        )
    }

    private fun buildClearKeyJwk(spec: String): ByteArray? {
        val trimmed = spec.trim()
        if (trimmed.startsWith("{")) return trimmed.toByteArray(Charsets.UTF_8)
        val keys = JSONArray()
        for (entry in trimmed.split(',')) {
            val parts = entry.split(':')
            if (parts.size != 2) continue
            val kid = parts[0].trim()
            val key = parts[1].trim()
            if (kid.isEmpty() || key.isEmpty()) continue
            keys.put(
                JSONObject()
                    .put("kty", "oct")
                    .put("kid", hexToBase64Url(kid))
                    .put("k", hexToBase64Url(key))
            )
        }
        if (keys.length() == 0) return null
        return JSONObject().put("keys", keys).put("type", "temporary").toString().toByteArray(Charsets.UTF_8)
    }

    private fun createExo(url: String): ExoPlayer {
        val h = headersFor(url)
        val http = DefaultHttpDataSource.Factory()
            .setUserAgent(h["User-Agent"] ?: UA)
            .setAllowCrossProtocolRedirects(true)
            .setConnectTimeoutMs(15000)
            .setReadTimeoutMs(20000)
            .setDefaultRequestProperties(h)
        val extractors = DefaultExtractorsFactory()
            .setConstantBitrateSeekingEnabled(true)
            .setTsExtractorFlags(DefaultTsPayloadReaderFactory.FLAG_ENABLE_HDMV_DTS_AUDIO_STREAMS)
        // Start and resume after about 1 s of video instead of the default 2.5 s / 5 s
        val buffering = androidx.media3.exoplayer.DefaultLoadControl.Builder()
            .setBufferDurationsMs(20_000, 50_000, 1_000, 2_000)
            .build()
        val mediaSourceFactory = DefaultMediaSourceFactory(DefaultDataSource.Factory(this, http), extractors)
        val sourceInfo = srcInfo[url]
        val drmScheme = sourceInfo?.optString("drmScheme").orEmpty().lowercase()
        val drmUrl = sourceInfo?.optString("drmLicenseUrl").orEmpty().trim()
        if (drmScheme == "clearkey" && drmUrl.isNotEmpty() &&
            !drmUrl.startsWith("http://", true) && !drmUrl.startsWith("https://", true)
        ) {
            buildClearKeyJwk(drmUrl)?.let { jwk ->
                val drmMgr = DefaultDrmSessionManager.Builder()
                    .setUuidAndExoMediaDrmProvider(C.CLEARKEY_UUID, FrameworkMediaDrm.DEFAULT_PROVIDER)
                    .build(LocalMediaDrmCallback(jwk))
                mediaSourceFactory.setDrmSessionManagerProvider { drmMgr }
            }
        }
        return ExoPlayer.Builder(this, buildRenderersFactory())
            .setLoadControl(buffering)
            .setMediaSourceFactory(mediaSourceFactory)
            .build()
    }

    private fun createMpv(url: String, pos: Long): MpvPlayer {
        val h = headersFor(url)
        return MpvPlayer(this, url, h, h["User-Agent"] ?: UA, subs, decoderMode == 2 || fallbackSoftware, pos, audioCodes().joinToString(","),
            mapOf("sub-scale" to subScales[subSize].toString(), "sub-color" to subColorHex[subColor],
                "sub-border-style" to if (subBack == 2) "background-box" else "outline-and-shadow",
                "sub-border-size" to if (subBack == 1) "3" else "0",
                "sub-back-color" to if (subBack == 2) "#B0000000" else "#00000000")) { profile ->
            val mp = player as? MpvPlayer ?: return@MpvPlayer
            if (dolbyEnabled && hasDolbyVisionDecoder && !forceMpv && decoderMode != 2 && !fallbackSoftware) {
                // Provider didn't tag it, but the file is Dolby Vision: move to the Dolby Vision decoder
                val at = mp.currentPosition
                playerView.post { if (player === mp) load(at, true) }
            } else if (profile == 5) {
                mp.useSoftwareDecoding()
            }
        }
    }

    private fun load(pos: Long, dolbyVisionFile: Boolean = false) {
        if (isLive) showLoading("Loading")
        cancelAutoNext()
        stopRecording()   // a reload ends the current file
        if (recPending && hasDrmSource()) { recPending = false; recBtn?.text = "Record" }
        if (recPending) forceMpv = true
        val token = ++loadToken
        val (url, type, _) = sources[si]
        val sourceInfo = srcInfo[url]
        val drmScheme = sourceInfo?.optString("drmScheme").orEmpty().lowercase()
        val drmUrl = sourceInfo?.optString("drmLicenseUrl").orEmpty()
        val hasDrm = drmScheme.isNotBlank() && drmUrl.isNotBlank()
        val exo = hasDrm || dolbyVisionFile || useAndroidDecoder(si)
        val old = player
        val switchingEngine = old != null && (old is ExoPlayer) != exo
        playerView.player = null
        old?.release()
        player = null
        val surface = playerView.videoSurfaceView
        if (switchingEngine && surface != null) {
            // The two engines can't share one video surface: make a fresh one, or the picture stays black
            surface.visibility = View.GONE
            playerView.postDelayed({
                if (token == loadToken && !isFinishing && !isDestroyed) {
                    surface.visibility = View.VISIBLE
                    load(pos, dolbyVisionFile)
                }
            }, 150L)
            return
        }
        val p: Player = if (exo) createExo(url) else createMpv(url, pos)
        player = p
        playerView.player = p
        var codecChecked = false
        // our white shining line replaces the built-in ring
        showLoading("Loading")
        p.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(state: Int) {
                if (player !== p || switchingDub) return
                if (state == Player.STATE_BUFFERING) showLoading("Loading")
                else if (state == Player.STATE_READY) hideLoading()
            }
        })

        p.addListener(object : Player.Listener {
            // MKV/MP4 can contain video or audio codecs this phone can't decode (HEVC 10-bit, Dolby Vision,
            // DTS, TrueHD, E-AC3...). ExoPlayer then silently skips the track: the seek bar moves but the
            // screen is black and/or there is no sound. Detect that and recover instead of hanging.
            override fun onTracksChanged(tracks: Tracks) {
                if (p is MpvPlayer && pendingAudio >= 0) {
                    tracks.groups.filter { it.type == C.TRACK_TYPE_AUDIO }.getOrNull(pendingAudio)?.let { g ->
                        pendingAudio = -1
                        playerView.post {
                            p.trackSelectionParameters = p.trackSelectionParameters.buildUpon()
                                .clearOverridesOfType(C.TRACK_TYPE_AUDIO)
                                .addOverride(TrackSelectionOverride(g.mediaTrackGroup, 0))
                                .build()
                        }
                    }
                }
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
                    if (p !is MpvPlayer) {
                        // Android can't decode this video or audio track: mpv can
                        forceMpv = true
                        load(at)
                        return@post
                    }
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
                val httpCode = (p as? MpvPlayer)?.lastHttpCode
                    ?: (error.cause as? HttpDataSource.InvalidResponseCodeException)?.responseCode ?: 0
                val ec = error.errorCode
                val decoderIssue = ec == PlaybackException.ERROR_CODE_DECODER_INIT_FAILED ||
                        ec == PlaybackException.ERROR_CODE_DECODING_FAILED ||
                        ec == PlaybackException.ERROR_CODE_DECODING_FORMAT_EXCEEDS_CAPABILITIES ||
                        ec == PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED ||
                        ec == PlaybackException.ERROR_CODE_DECODER_QUERY_FAILED
                val at = p.currentPosition
                playerView.post {
                    if (p !is MpvPlayer && httpCode == 0) {
                        forceMpv = true
                        load(at)
                        return@post
                    }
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

            override fun onPlaybackStateChanged(playbackState: Int) {
                if (playbackState == Player.STATE_ENDED && player === p && !switchingDub) {
                    stopRecording()
                    getSharedPreferences("resume", MODE_PRIVATE).edit().remove(resumeKey()).apply()
                    scheduleAutoNext()
                }
            }

            override fun onIsPlayingChanged(isPlaying: Boolean) {
                    if (isLive && isPlaying) playerView.player?.setPlaybackSpeed(liveSpeed)
                if (isPlaying) {
                    info.visibility = View.GONE
                    hideLoading()
                    pendingRevert = null   // the stream we switched to plays fine
                    if (recPending && player === p) startRecording()
                }
            }
        })

        val b = MediaItem.Builder().setUri(url)
        val isRemoteLicense = drmUrl.startsWith("http://", true) || drmUrl.startsWith("https://", true)
        if (hasDrm && isRemoteLicense) {
            val schemeUuid = when (drmScheme) {
                "widevine" -> C.WIDEVINE_UUID
                "playready" -> C.PLAYREADY_UUID
                "clearkey" -> C.CLEARKEY_UUID
                else -> null
            }
            if (schemeUuid != null) {
                val licenseHeaders = LinkedHashMap<String, String>()
                val drmHeadersJson = sourceInfo?.optJSONObject("drmHeaders")
                if (drmHeadersJson != null) drmHeadersJson.keys().forEach { k -> licenseHeaders[k] = drmHeadersJson.optString(k) }
                b.setDrmConfiguration(MediaItem.DrmConfiguration.Builder(schemeUuid)
                    .setLicenseUri(Uri.parse(drmUrl))
                    .setLicenseRequestHeaders(licenseHeaders)
                    .build())
            }
        }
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
        if (p is ExoPlayer) {
            p.trackSelectionParameters = p.trackSelectionParameters.buildUpon()
                .setPreferredAudioLanguages(*audioCodes().toTypedArray())
                .build()
        }
        p.setMediaItem(b.build(), pos)
        p.prepare()
        p.playWhenReady = true
    }

    private fun enterPip() {
        try {
            val b = android.app.PictureInPictureParams.Builder().setAspectRatio(android.util.Rational(16, 9))
            enterPictureInPictureMode(b.build())
        } catch (_: Exception) {}   // device without picture-in-picture
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        if (player?.playWhenReady == true) enterPip()
    }

    override fun onPictureInPictureModeChanged(inPip: Boolean, config: android.content.res.Configuration) {
        super.onPictureInPictureModeChanged(inPip, config)
        if (inPip) hideControls() else showControls()
    }

    override fun onStop() {
        super.onStop()
        cancelAutoNext()
        saveResume()
        stopRecording()
        player?.pause()
    }

    override fun onDestroy() {
        uiHandler.removeCallbacks(tick)
        stopRecording()
        player?.release()
        player = null
        if (current === this) current = null
        super.onDestroy()
    }
}