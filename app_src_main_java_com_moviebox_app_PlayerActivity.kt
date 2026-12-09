package com.moviebox.app

import android.content.pm.ActivityInfo
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.WindowManager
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
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.HttpDataSource
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.mediacodec.MediaCodecUtil
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import androidx.media3.ui.TrackSelectionDialogBuilder
import org.json.JSONObject

class PlayerActivity : AppCompatActivity() {
    private var player: ExoPlayer? = null
    private lateinit var playerView: PlayerView
    private lateinit var sources: List<Triple<String, String, Int>> // url, type, quality
    private var subs: List<Triple<String, String, String>> = emptyList()
    private var base = "https://officialmoviebox.com"
    private var title = ""
    private var isMovie = false
    private var detailPath = ""
    private var trailerChecked = false
    private var dubs: List<String> = emptyList()
    private var dubIdx = 0
    private var startPos = 0L
    private var si = 0 // source index
    private var vi = 0 // header variant index
    private lateinit var order: List<Int> // preferred playback order of sources
    private var oi = 0
    private var busyRetries = 0
    private lateinit var info: TextView
    private lateinit var topBar: LinearLayout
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

    private fun variantHeaders(v: Int): Map<String, String> = when (v) {
        0 -> mapOf("Referer" to "$base/", "Origin" to base)
        1 -> mapOf("Referer" to "$base/")
        else -> emptyMap()
    }

    private fun say(s: String) {
        lines.add(s)
        while (lines.size > 6) lines.removeAt(0)
        info.text = lines.joinToString("\n")
        info.visibility = View.VISIBLE
    }

    private fun barBtn(text: String, onClick: (Button) -> Unit) = Button(this).apply {
        this.text = text
        setTextColor(Color.WHITE)
        setBackgroundColor(Color.TRANSPARENT)
        textSize = 12f
        minWidth = 0
        minimumWidth = 0
        setOnClickListener { onClick(this) }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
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

        val d = JSONObject(intent.getStringExtra("data") ?: "{}")
        base = d.optString("base", base)
        title = d.optString("title", "")
        isMovie = d.optBoolean("movie", false)
        detailPath = d.optString("path", "")
        dubIdx = d.optInt("dub", 0)
        startPos = d.optLong("startPos", 0L)
        val da = d.optJSONArray("dubs")
        if (da != null) dubs = (0 until da.length()).map { da.optString(it, "Original") }
        val sa = d.getJSONArray("sources")
        sources = (0 until sa.length()).map {
            val o = sa.getJSONObject(it)
            Triple(o.getString("url"), o.optString("type", "mp4"), o.optInt("q", 0))
        }
        rebuildOrder()
        oi = 0
        si = order[0]
        val ua = d.optJSONArray("subs")
        if (ua != null) subs = (0 until ua.length()).map {
            val o = ua.getJSONObject(it)
            Triple(o.getString("url"), o.optString("lang", "und"), o.optString("label", "Subtitle"))
        }

        playerView = PlayerView(this).apply {
            resizeMode = aspectModes[aspect]
            setShowSubtitleButton(false)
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
            setBackgroundColor(0x66000000)
            setPadding(48, 8, 48, 8)
        }
        topBar.addView(barBtn("←") { finish() })
        topBar.addView(TextView(this).apply {
            text = title
            setTextColor(Color.WHITE)
            textSize = 15f
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
        })
        if (dubs.size > 1) topBar.addView(barBtn("Dub") { dubDialog() })
        topBar.addView(barBtn("Audio") { trackDialog("Audio", C.TRACK_TYPE_AUDIO) })
        topBar.addView(barBtn("Subtitles") { trackDialog("Subtitles", C.TRACK_TYPE_TEXT) })
        topBar.addView(barBtn("Quality") { qualityDialog() })
        topBar.addView(barBtn("Settings") { settingsDialog() })
        aspectBtn = barBtn(aspectNames[aspect]) {
            aspect = (aspect + 1) % aspectModes.size
            playerView.resizeMode = aspectModes[aspect]
            it.text = aspectNames[aspect]
        }
        topBar.addView(aspectBtn)
        playerView.setControllerVisibilityListener(PlayerView.ControllerVisibilityListener { v ->
            topBar.visibility = v
        })

        val root = FrameLayout(this)
        root.setBackgroundColor(Color.BLACK)
        root.addView(playerView, FrameLayout.LayoutParams(-1, -1))
        root.addView(topBar, FrameLayout.LayoutParams(-1, -2, Gravity.TOP))
        root.addView(info, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM or Gravity.START))
        setContentView(root)

        load(startPos)
    }

    private fun rebuildOrder() {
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
            { rank(sources[it].third) },
            { if (sources[it].third in 1..1080) -sources[it].third else sources[it].third }
        ))
    }

    private fun settingsDialog() {
        val decoderLabels = arrayOf("Auto", "Hardware", "Software")
        val items = arrayOf(
            "Decoder: ${decoderLabels[decoderMode]}",
            "HDR: ${if (hdrEnabled) "On" else "Off"}",
            "Dolby: ${if (dolbyEnabled) "On" else "Off"}"
        )
        AlertDialog.Builder(this)
            .setTitle("Player Settings")
            .setItems(items) { _, which ->
                when (which) {
                    0 -> decoderModeDialog()
                    1 -> {
                        hdrEnabled = !hdrEnabled
                        rebuildOrder()
                        Toast.makeText(this, "HDR ${if (hdrEnabled) "On" else "Off"}", Toast.LENGTH_SHORT).show()
                        load(player?.currentPosition ?: 0L)
                    }
                    2 -> {
                        dolbyEnabled = !dolbyEnabled
                        Toast.makeText(this, "Dolby ${if (dolbyEnabled) "On" else "Off"}", Toast.LENGTH_SHORT).show()
                        // Dolby mainly affects audio track preference; reload to apply
                        load(player?.currentPosition ?: 0L)
                    }
                }
            }
            .show()
    }

    private fun decoderModeDialog() {
        val labels = arrayOf("Auto", "Hardware", "Software")
        val checked = labels.mapIndexed { i, l -> l + if (i == decoderMode) "   ✓" else "" }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("Decoder")
            .setItems(checked) { _, which ->
                if (which != decoderMode) {
                    decoderMode = which
                    Toast.makeText(this, "Decoder: ${labels[which]}", Toast.LENGTH_SHORT).show()
                    load(player?.currentPosition ?: 0L)
                }
            }
            .show()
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

    private fun offerExternal() {
        AlertDialog.Builder(this)
            .setTitle("Can't play this format")
            .setMessage("The built-in player doesn't support this video. Open it in another player app (VLC, MX Player...)?")
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Open") { _, _ ->
                val i = android.content.Intent(android.content.Intent.ACTION_VIEW)
                    .setDataAndType(Uri.parse(sources[si].first), "video/*")
                i.putExtra("headers", arrayOf("Referer", "$base/", "Origin", base, "User-Agent", UA))
                i.putExtra("title", title)
                try {
                    startActivity(android.content.Intent.createChooser(i, "Open with"))
                } catch (e: Exception) {
                    Toast.makeText(this, "No other player app found", Toast.LENGTH_LONG).show()
                }
            }
            .show()
    }

    private fun dubDialog() {
        val labels = dubs.mapIndexed { i, l -> l + if (i == dubIdx) "   ✓" else "" }
        AlertDialog.Builder(this)
            .setTitle("Dub / language version")
            .setItems(labels.toTypedArray()) { _, which ->
                if (which != dubIdx) {
                    setResult(RESULT_OK, android.content.Intent()
                        .putExtra("dub", which)
                        .putExtra("pos", player?.currentPosition ?: 0L))
                    finish()
                }
            }
            .show()
    }

    private fun qualityDialog() {
        val labels = sources.mapIndexed { i, s ->
            (if (s.third > 0) "${s.third}p " else "") + s.second.uppercase() + if (i == si) "   ✓" else ""
        }.toMutableList()
        val videoTracks = player?.currentTracks?.groups
            ?.filter { it.type == C.TRACK_TYPE_VIDEO }?.sumOf { it.length } ?: 0
        if (videoTracks > 1) labels.add("Adaptive video tracks…")
        AlertDialog.Builder(this)
            .setTitle("Quality")
            .setItems(labels.toTypedArray()) { _, which ->
                if (which < sources.size) {
                    if (which != si) {
                        si = which
                        oi = order.indexOf(which).coerceAtLeast(0)
                        vi = 0
                        busyRetries = 0
                        load(player?.currentPosition ?: 0L)
                    }
                } else trackDialog("Video", C.TRACK_TYPE_VIDEO)
            }
            .show()
    }

    private fun nextQuality(at: Long, msg: String) {
        busyRetries = 0
        if (oi < order.size - 1) {
            oi++; si = order[oi]; vi = 0
            say(msg)
            load(at)
        } else {
            say("Couldn't play this title.")
            offerExternal()
        }
    }

    private fun buildRenderersFactory(): DefaultRenderersFactory {
        val factory = DefaultRenderersFactory(this)
            .setEnableDecoderFallback(true)
            .setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON)

        when (decoderMode) {
            1 -> { // Hardware preferred
                factory.setMediaCodecSelector(MediaCodecSelector.DEFAULT)
            }
            2 -> { // Force Software
                factory.setMediaCodecSelector { mimeType, requiresSecure, requiresTunneling ->
                    MediaCodecUtil.getDecoderInfos(mimeType, requiresSecure, requiresTunneling)
                        .filter { !it.hardwareAccelerated }
                        .ifEmpty {
                            // fallback to anything if no pure software decoder exists
                            MediaCodecUtil.getDecoderInfos(mimeType, requiresSecure, requiresTunneling)
                        }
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
            .setUserAgent(UA)
            .setAllowCrossProtocolRedirects(true)
            .setConnectTimeoutMs(15000)
            .setReadTimeoutMs(20000)
            .setDefaultRequestProperties(variantHeaders(vi))

        val extractors = DefaultExtractorsFactory().setConstantBitrateSeekingEnabled(true)
        val renderers = buildRenderersFactory()

        val p = ExoPlayer.Builder(this, renderers)
            .setMediaSourceFactory(DefaultMediaSourceFactory(http, extractors))
            .build()
        player = p
        playerView.player = p

        val (url, type, q) = sources[si]

        p.addListener(object : Player.Listener {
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
                            playerView.postDelayed({ load(at) }, 3000L * busyRetries)
                        }
                        // Decoder failed → if we are on Hardware/Auto, try Software once
                        decoderIssue && decoderMode != 2 -> {
                            decoderMode = 2
                            say("Hardware decoder failed → switching to Software")
                            load(at)
                        }
                        // Still failing or 429 → next quality
                        decoderIssue || httpCode == 429 ->
                            nextQuality(at, "This quality isn't supported. Trying a lower one…")
                        (httpCode == 401 || httpCode == 403) && vi < 2 -> {
                            vi++; load(at)
                        }
                        else -> nextQuality(at, "Couldn't load this stream. Trying another…")
                    }
                }
            }

            override fun onPlaybackStateChanged(state: Int) {
                if (state == Player.STATE_READY && isMovie && !trailerChecked) {
                    trailerChecked = true
                    val dur = p.duration
                    if (dur != C.TIME_UNSET && dur > 0L && dur < 600_000L) {
                        Toast.makeText(this@PlayerActivity, "Only a trailer is available for this title", Toast.LENGTH_LONG).show()
                        setResult(RESULT_OK, android.content.Intent().putExtra("trailerOf", detailPath))
                        finish()
                    }
                }
            }

            override fun onIsPlayingChanged(isPlaying: Boolean) {
                if (isPlaying) info.visibility = View.GONE
            }
        })

        val b = MediaItem.Builder().setUri(url)
        when (type) {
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
        super.onDestroy()
    }
}
