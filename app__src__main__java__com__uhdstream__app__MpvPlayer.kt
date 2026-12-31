package com.uhdstream.app

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.view.SurfaceHolder
import android.view.SurfaceView
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.SimpleBasePlayer
import androidx.media3.common.TrackGroup
import androidx.media3.common.TrackSelectionParameters
import androidx.media3.common.Tracks
import androidx.media3.common.VideoSize
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import dev.jdtech.mpv.MPVLib
import java.io.File
import java.security.KeyStore
import java.security.cert.X509Certificate

/** mpv/FFmpeg engine exposed as a Media3 Player, so PlayerView and all existing dialogs keep working. */
class MpvPlayer(
    private val context: Context,
    private val url: String,
    private val headers: Map<String, String>,
    private val userAgent: String,
    private val subs: List<Triple<String, String, String>>,
    private val softwareOnly: Boolean,
    private val startMs: Long,
    private val audioLangs: String,
    private val subStyle: Map<String, String>,
    private val onDolbyVision: (Int) -> Unit
) : SimpleBasePlayer(Looper.getMainLooper()) {

    private companion object {
        var core: MPVLib? = null
        var attached = false // only touched on the worker thread
        // mpv calls can block for seconds on a slow network, so they never run on the UI thread
        val worker: Handler by lazy { Handler(android.os.HandlerThread("mpv").apply { start() }.looper) }
    }

    private fun io(block: (MPVLib) -> Unit) {
        val m = mpv ?: return
        worker.post { block(m) }
    }

    var lastHttpCode = 0
        private set

    private val main = Handler(Looper.getMainLooper())
    private var mpv: MPVLib? = core ?: createCore().also { core = it }
    private var holder: SurfaceHolder? = null
    private var fileRequested = false
    private var fileStarts = 0
    private var stopped = false
    private var videoOutput = "gpu"
    private var playState = Player.STATE_BUFFERING
    private var error: PlaybackException? = null
    private var playWhenReadyValue = true
    private var buffering = false
    private var positionMs = startMs
    private var durationMs = C.TIME_UNSET
    private var cachedMs = 0L
    private var speed = 1f
    private var width = 0
    private var height = 0
    private var firstFrame = false
    private var tracks = Tracks.EMPTY
    private var params = TrackSelectionParameters.Builder(context).build()
    private val mpvIds = HashMap<String, Int>() // Media3 group id -> mpv track id

    private val observer = object : MPVLib.EventObserver {
        override fun eventProperty(property: String) {}
        override fun eventProperty(property: String, value: Long) = onMain { onNumber(property, value.toDouble()) }
        override fun eventProperty(property: String, value: Double) = onMain { onNumber(property, value) }
        override fun eventProperty(property: String, value: Boolean) = onMain { onFlag(property, value) }
        override fun eventProperty(property: String, value: String) {}
        override fun event(eventId: Int) = onMain { onEvent(eventId) }
    }

    private val logs = object : MPVLib.LogObserver {
        override fun logMessage(prefix: String, level: Int, text: String) {
            val code = Regex("HTTP error (\\d{3})").find(text)?.groupValues?.get(1)?.toIntOrNull() ?: return
            onMain { lastHttpCode = code }
        }
    }

    private val surfaceCallback = object : SurfaceHolder.Callback {
        override fun surfaceCreated(h: SurfaceHolder) = attach(h)
        override fun surfaceChanged(h: SurfaceHolder, f: Int, w: Int, ht: Int) {
            io { it.setPropertyString("android-surface-size", "${w}x$ht") }
        }
        override fun surfaceDestroyed(h: SurfaceHolder) = detach()
    }

    init {
        val m = mpv
        if (m == null) {
            fail("mpv could not start")
        } else {
            io {
            m.addObserver(observer)
            m.addLogObserver(logs)
            fun set(k: String, v: String) { m.setPropertyString(k, v) }
            set("hwdec", if (softwareOnly) "no" else "mediacodec,mediacodec-copy")
            set("user-agent", userAgent)
            set("start", if (startMs > 0) (startMs / 1000.0).toString() else "none")
            set("pause", "no")
            set("speed", "1")
            set("alang", audioLangs)
            subStyle.forEach { (k, v) -> set(k, v) }
            listOf("vid", "aid", "sid").forEach { set(it, "auto") }
            m.command(arrayOf("change-list", "http-header-fields", "clr", ""))
            headers.filterKeys { !it.equals("User-Agent", true) }.forEach { (k, v) ->
                m.command(arrayOf("change-list", "http-header-fields", "append", "$k: $v"))
            }
            }
        }
    }

    private fun createCore(): MPVLib? {
        val m = MPVLib.create(context.applicationContext) ?: return null
        fun opt(k: String, v: String) { m.setOptionString(k, v) }
        opt("vo", "gpu")                 // lighter and more reliable than gpu-next
        opt("profile", "fast")
        opt("gpu-context", "android")
        opt("opengl-es", "yes")
        opt("ao", "audiotrack,opensles")
        opt("hwdec-codecs", "all")
        opt("keepaspect", "no")          // PlayerView sizes the surface (Fit / Fill / Stretch)
        opt("keep-open", "yes")
        opt("force-window", "no")
        // Very large files: read in pieces with a small memory cache (the app also runs a WebView)
        opt("cache", "yes")
        opt("demuxer-max-bytes", "64MiB")
        opt("demuxer-max-back-bytes", "16MiB")
        opt("network-timeout", "30")
        caFile()?.let { opt("tls-ca-file", it); opt("tls-verify", "yes") }
        m.init()
        val d = MPVLib.MpvFormat.MPV_FORMAT_DOUBLE
        val i = MPVLib.MpvFormat.MPV_FORMAT_INT64
        val f = MPVLib.MpvFormat.MPV_FORMAT_FLAG
        listOf("time-pos", "duration", "demuxer-cache-time").forEach { m.observeProperty(it, d) }
        listOf("video-params/dw", "video-params/dh", "track-list/count").forEach { m.observeProperty(it, i) }
        listOf("paused-for-cache", "eof-reached").forEach { m.observeProperty(it, f) }
        return m
    }

    /** Export Android's trusted certificates so mpv can verify HTTPS servers. */
    private fun caFile(): String? = try {
        val file = File(context.filesDir, "mpv-cacert.pem")
        val store = KeyStore.getInstance("AndroidCAStore").apply { load(null) }
        file.bufferedWriter().use { out ->
            val names = store.aliases()
            while (names.hasMoreElements()) {
                val cert = store.getCertificate(names.nextElement()) as? X509Certificate ?: continue
                out.write("-----BEGIN CERTIFICATE-----\n")
                out.write(Base64.encodeToString(cert.encoded, Base64.DEFAULT))
                out.write("-----END CERTIFICATE-----\n")
            }
        }
        file.absolutePath
    } catch (_: Exception) {
        null
    }

    private fun onMain(block: () -> Unit) {
        main.post { if (mpv != null) block() }
    }

    private fun attach(h: SurfaceHolder) {
        val load = !fileRequested
        fileRequested = true
        io { m ->
            if (!h.surface.isValid) return@io
            if (attached) m.detachSurface()
            m.attachSurface(h.surface)
            attached = true
            m.setOptionString("force-window", "yes")
            m.setPropertyString("vo", videoOutput)
            if (load) m.command(arrayOf("loadfile", url))
        }
    }

    private fun detach() {
        val done = java.util.concurrent.CountDownLatch(1)
        val m = mpv ?: return
        worker.post {
            try {
                if (!attached) return@post
                attached = false
                m.setPropertyString("vo", "null")
                m.setPropertyString("force-window", "no")
                m.detachSurface()
            } finally {
                done.countDown()
            }
        }
        // The surface must be let go before Android destroys it, but never freeze the screen for it
        done.await(3000, java.util.concurrent.TimeUnit.MILLISECONDS)
    }

    private fun fail(msg: String) {
        error = PlaybackException(msg, null, PlaybackException.ERROR_CODE_IO_UNSPECIFIED)
        playState = Player.STATE_IDLE
        invalidateState()
    }

    private fun onEvent(id: Int) {
        val m = mpv ?: return
        when (id) {
            MPVLib.MpvEvent.MPV_EVENT_START_FILE -> fileStarts++
            MPVLib.MpvEvent.MPV_EVENT_END_FILE -> {
                // keep-open=yes holds a finished file open, so an ended file means it failed.
                // Wait briefly: a playlist redirect starts a new file right away.
                val seen = fileStarts
                if (seen == 0) return // end of the previous file
                main.postDelayed({
                    if (mpv != null && !stopped && seen == fileStarts && playState != Player.STATE_ENDED) {
                        fail("mpv could not play this file")
                    }
                }, 800L)
            }
            MPVLib.MpvEvent.MPV_EVENT_FILE_LOADED -> {
                io { c ->
                    subs.forEach { (u, lang, label) ->
                        c.command(arrayOf("sub-add", u, if (lang.startsWith("en")) "select" else "auto", label, lang))
                    }
                }
                readTracks()
            }
            MPVLib.MpvEvent.MPV_EVENT_PLAYBACK_RESTART -> {
                playState = Player.STATE_READY
                firstFrame = true
                invalidateState()
            }
        }
    }

    private fun onNumber(name: String, v: Double) {
        if (fileStarts == 0) return // still the previous file
        when (name) {
            "time-pos" -> positionMs = (v * 1000).toLong()
            "duration" -> durationMs = (v * 1000).toLong()
            "demuxer-cache-time" -> cachedMs = (v * 1000).toLong()
            "video-params/dw" -> width = v.toInt()
            "video-params/dh" -> height = v.toInt()
            "track-list/count" -> { readTracks(); return }
        }
        invalidateState()
    }

    private fun onFlag(name: String, v: Boolean) {
        if (name == "paused-for-cache") buffering = v
        if (name == "eof-reached" && v) playState = Player.STATE_ENDED
        invalidateState()
    }

    private fun mime(codec: String, type: Int): String = when (codec) {
        "h264" -> MimeTypes.VIDEO_H264
        "hevc" -> MimeTypes.VIDEO_H265
        "av1" -> MimeTypes.VIDEO_AV1
        "vp9" -> MimeTypes.VIDEO_VP9
        "aac" -> MimeTypes.AUDIO_AAC
        "ac3" -> MimeTypes.AUDIO_AC3
        "eac3" -> MimeTypes.AUDIO_E_AC3
        "truehd" -> MimeTypes.AUDIO_TRUEHD
        "dts" -> MimeTypes.AUDIO_DTS
        "flac" -> MimeTypes.AUDIO_FLAC
        "opus" -> MimeTypes.AUDIO_OPUS
        "mp3" -> MimeTypes.AUDIO_MPEG
        "subrip" -> MimeTypes.APPLICATION_SUBRIP
        "ass" -> MimeTypes.TEXT_SSA
        "hdmv_pgs_subtitle" -> MimeTypes.APPLICATION_PGS
        else -> when (type) {
            C.TRACK_TYPE_VIDEO -> "video/$codec"
            C.TRACK_TYPE_AUDIO -> "audio/$codec"
            else -> "text/$codec"
        }
    }

    private fun readTracks(): Unit = io { m ->
        val groups = ArrayList<Tracks.Group>()
        val ids = HashMap<String, Int>()
        var dvProfile = 0
        for (n in 0 until (m.getPropertyInt("track-list/count") ?: 0)) {
            fun s(k: String) = m.getPropertyString("track-list/$n/$k")
            val kind = s("type")
            val type = when (kind) {
                "video" -> C.TRACK_TYPE_VIDEO
                "audio" -> C.TRACK_TYPE_AUDIO
                "sub" -> C.TRACK_TYPE_TEXT
                else -> continue
            }
            if (s("albumart") == "yes") continue
            val id = s("id")?.toIntOrNull() ?: continue
            val format = Format.Builder()
                .setSampleMimeType(mime(s("codec").orEmpty(), type))
                .setLanguage(s("lang"))
                .setLabel(s("title"))
                .setChannelCount(s("demux-channel-count")?.toIntOrNull() ?: Format.NO_VALUE)
                .setHeight(s("demux-h")?.toIntOrNull() ?: Format.NO_VALUE)
                .build()
            val key = "$kind$id"
            ids[key] = id
            val selected = s("selected") == "yes"
            if (type == C.TRACK_TYPE_VIDEO && selected) dvProfile = s("dolby-vision-profile")?.toIntOrNull() ?: 0
            groups.add(Tracks.Group(TrackGroup(key, format), false, intArrayOf(C.FORMAT_HANDLED), booleanArrayOf(selected)))
        }
        onMain {
            mpvIds.clear()
            mpvIds.putAll(ids)
            tracks = Tracks(groups)
            invalidateState()
            if (dvProfile > 0) onDolbyVision(dvProfile)
        }
    }

    /** Saves the incoming stream as it is (no re-encoding). null stops; done runs once mpv has applied it. */
    fun record(path: String?, done: () -> Unit = {}) = io {
        it.setPropertyString("stream-record", path ?: "")
        done()
    }

    /** Dolby Vision profile 5 needs software decoding in mpv to get correct colours. */
    fun useSoftwareDecoding() {
        videoOutput = "gpu-next" // only gpu-next corrects Dolby Vision colours
        io {
            it.setPropertyString("hwdec", "no")
            it.setPropertyString("vo", "gpu-next")
        }
    }

    override fun getState(): State {
        val commands = Player.Commands.Builder().addAll(
            Player.COMMAND_PLAY_PAUSE, Player.COMMAND_PREPARE, Player.COMMAND_STOP, Player.COMMAND_RELEASE,
            Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM, Player.COMMAND_SEEK_BACK, Player.COMMAND_SEEK_FORWARD,
            Player.COMMAND_SET_SPEED_AND_PITCH, Player.COMMAND_GET_CURRENT_MEDIA_ITEM, Player.COMMAND_GET_TIMELINE,
            Player.COMMAND_GET_METADATA, Player.COMMAND_GET_TRACKS, Player.COMMAND_SET_TRACK_SELECTION_PARAMETERS,
            Player.COMMAND_SET_VIDEO_SURFACE
        ).build()
        val item = MediaItemData.Builder("video")
            .setMediaItem(MediaItem.fromUri(url))
            .setTracks(tracks)
            .setDurationUs(if (durationMs == C.TIME_UNSET) C.TIME_UNSET else durationMs * 1000)
            .setIsSeekable(durationMs != C.TIME_UNSET)
            .build()
        val shown = if (playState == Player.STATE_READY && buffering) Player.STATE_BUFFERING else playState
        val builder = State.Builder()
            .setAvailableCommands(commands)
            .setPlaylist(listOf(item))
            .setPlayWhenReady(playWhenReadyValue, Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST)
            .setPlaybackState(shown)
            .setPlayerError(error)
            .setContentPositionMs(positionMs)
            .setContentBufferedPositionMs(PositionSupplier.getConstant(maxOf(cachedMs, positionMs)))
            .setPlaybackParameters(PlaybackParameters(speed))
            .setTrackSelectionParameters(params)
            .setSeekBackIncrementMs(10_000)
            .setSeekForwardIncrementMs(30_000)
            .setVideoSize(VideoSize(width, height))
        if (firstFrame) {
            builder.setNewlyRenderedFirstFrame(true)
            firstFrame = false
        }
        return builder.build()
    }

    private fun done(): ListenableFuture<*> = Futures.immediateVoidFuture()

    override fun handlePrepare(): ListenableFuture<*> = done()

    override fun handleStop(): ListenableFuture<*> {
        stopped = true
        io { it.command(arrayOf("stop")) }
        playState = Player.STATE_IDLE
        return done()
    }

    override fun handleSetPlayWhenReady(playWhenReady: Boolean): ListenableFuture<*> {
        playWhenReadyValue = playWhenReady
        io { it.setPropertyBoolean("pause", !playWhenReady) }
        return done()
    }

    override fun handleSeek(mediaItemIndex: Int, positionMs: Long, seekCommand: Int): ListenableFuture<*> {
        val target = if (positionMs == C.TIME_UNSET) 0L else positionMs
        this.positionMs = target
        if (playState == Player.STATE_ENDED) playState = Player.STATE_READY
        io { it.command(arrayOf("seek", (target / 1000.0).toString(), "absolute+keyframes")) } // jump fast, no long decode
        if (playState == Player.STATE_READY) playState = Player.STATE_BUFFERING
        return done()
    }

    override fun handleSetPlaybackParameters(playbackParameters: PlaybackParameters): ListenableFuture<*> {
        speed = playbackParameters.speed
        val rate = speed.toDouble()
        io { it.setPropertyDouble("speed", rate) }
        return done()
    }

    override fun handleSetTrackSelectionParameters(trackSelectionParameters: TrackSelectionParameters): ListenableFuture<*> {
        params = trackSelectionParameters
        val props = mapOf(C.TRACK_TYPE_VIDEO to "vid", C.TRACK_TYPE_AUDIO to "aid", C.TRACK_TYPE_TEXT to "sid")
        props.forEach { (type, prop) ->
            if (params.disabledTrackTypes.contains(type)) {
                io { it.setPropertyString(prop, "no") }
            } else {
                val picked = params.overrides.values.firstOrNull { it.type == type }
                val id = picked?.let { mpvIds[it.mediaTrackGroup.id] }
                if (id != null) io { it.setPropertyString(prop, id.toString()) }
            }
        }
        readTracks()
        return done()
    }

    override fun handleSetVideoOutput(videoOutput: Any): ListenableFuture<*> {
        val h = (videoOutput as? SurfaceView)?.holder ?: videoOutput as? SurfaceHolder
        if (h != null && h !== holder) {
            holder?.removeCallback(surfaceCallback)
            holder = h
            h.addCallback(surfaceCallback)
            if (h.surface.isValid) attach(h)
        }
        return done()
    }

    override fun handleClearVideoOutput(videoOutput: Any?): ListenableFuture<*> {
        if (holder != null) {
            holder?.removeCallback(surfaceCallback)
            holder = null
            detach()
        }
        return done()
    }

    override fun handleRelease(): ListenableFuture<*> {
        holder?.removeCallback(surfaceCallback)
        io {
            it.removeObserver(observer)
            it.removeLogObserver(logs)
            it.setPropertyString("stream-record", "") // the core is shared: never carry it over
            it.command(arrayOf("stop"))
        }
        if (holder != null) detach()
        holder = null
        mpv = null
        return done()
    }
}
