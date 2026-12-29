package com.uhdstream.app

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.pm.ActivityInfo
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.animation.LinearInterpolator
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * YouTube / Twitch / AnyFilm live channels.
 * The embedded site's own buttons are hidden (they can't be reached with a remote); our own controls
 * (Back, Play/Pause, Fit/Fill/Stretch, Speed) overlay the top of the video and are fully remote-friendly.
 * Back: 1st press hides the controls, 2nd press leaves. Touch: tap the screen to show / hide the controls.
 */
class EmbedActivity : AppCompatActivity() {
    private lateinit var web: WebView
    private lateinit var bar: FrameLayout
    private lateinit var seek: android.widget.SeekBar
    private lateinit var time: TextView
    private var vod = false      // YouTube trailer / video: can seek
    private lateinit var playBtn: android.widget.ImageButton
    private lateinit var aspectBtn: Button
    private var anyfilm = false
    private lateinit var loader: LinearLayout
    private lateinit var shine: ShineLine
    private var loaderOn = true
    private var loadStart = 0L

    // 0 = Fit, 1 = Fill (zoom, crops edges), 2 = Stretch
    private var aspect = 2
    private val aspectNames = arrayOf("Fit", "Fill", "Stretch")

    private val ACCENT = Color.WHITE
    private val base = "https://com.uhdstream.app/"
    private val hideBar = Runnable { bar.visibility = View.GONE }

    private val tv by lazy {
        getSharedPreferences("ui", MODE_PRIVATE).getString("mode", "") == "tv" ||
            (getSystemService(UI_MODE_SERVICE) as? android.app.UiModeManager)?.currentModeType ==
            android.content.res.Configuration.UI_MODE_TYPE_TELEVISION ||
            !packageManager.hasSystemFeature(android.content.pm.PackageManager.FEATURE_TOUCHSCREEN)
    }

    private fun dp(v: Int): Int = (resources.displayMetrics.density * v).toInt()

    private fun showBar() {
        bar.visibility = View.VISIBLE
        bar.removeCallbacks(hideBar)
        bar.postDelayed(hideBar, if (tv) 8000L else 5000L)
    }

    private fun hideBarNow() {
        bar.removeCallbacks(hideBar)
        currentFocus?.clearFocus()
        bar.visibility = View.GONE
    }

    private fun togglePlay() {
        web.evaluateJavascript(if (anyfilm) ANYFILM_TOGGLE else "toggle()", null)
    }

    private fun iconBtn(icon: Int, action: () -> Unit) = android.widget.ImageButton(this).apply {
        setImageResource(icon)
        scaleType = android.widget.ImageView.ScaleType.FIT_CENTER
        setPadding(dp(14), dp(14), dp(14), dp(14))
        isFocusable = true
        isFocusableInTouchMode = tv
        fun paint(on: Boolean) {
            background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(if (on) Color.WHITE else 0x66000000) }
            setColorFilter(if (on) Color.BLACK else Color.WHITE)
        }
        paint(false)
        setOnFocusChangeListener { _, has -> paint(has) }
        setOnClickListener { showBar(); action() }
    }

    private fun seekBy(sec: Int) {
        if (vod) web.evaluateJavascript("if(window.p&&p.seekTo)p.seekTo(p.getCurrentTime()+($sec),true)", null)
    }

    private fun clock(s: Int) = if (s >= 3600) "%d:%02d:%02d".format(s / 3600, s / 60 % 60, s % 60) else "%d:%02d".format(s / 60, s % 60)

    // Keeps the seek bar, play icon and buffering line in step with the YouTube player
    private val tick = object : Runnable {
        override fun run() {
            if (isDestroyed) return
            web.evaluateJavascript("(window.p&&p.getDuration)?[p.getCurrentTime()|0,p.getDuration()|0,p.getPlayerState()]:null") { r ->
                val v = r.trim('[', ']').split(",").mapNotNull { it.toIntOrNull() }
                if (v.size == 3) {
                    if (!seek.isPressed) { seek.max = v[1]; seek.progress = v[0] }
                    time.text = clock(v[0]) + " / " + clock(v[1])
                    playBtn.setImageResource(if (v[2] == 1 || v[2] == 3) android.R.drawable.ic_media_pause else android.R.drawable.ic_media_play)
                    if (!loaderOn) {
                        val buffering = v[2] == 3
                        loader.setBackgroundColor(Color.TRANSPARENT)
                        loader.alpha = 1f
                        loader.visibility = if (buffering) View.VISIBLE else View.GONE
                    }
                }
            }
            web.postDelayed(this, 500)
        }
    }

    // Hide the loading screen once the video really plays (or after 25 s, so it can never stay stuck)
    private val pollPlaying = object : Runnable {
        override fun run() {
            if (!loaderOn || isDestroyed) return
            if (android.os.SystemClock.uptimeMillis() - loadStart > 25000L) { hideLoader(); return }
            web.evaluateJavascript(playingJs()) { r -> if (r == "true") hideLoader() }
            web.postDelayed(this, 500)
        }
    }

    private fun playingJs(): String = when {
        anyfilm -> "(function(){function f(d){var v=d.querySelector('video');if(v)return v;" +
            "var fr=d.querySelectorAll('iframe');for(var i=0;i<fr.length;i++){try{var r=f(fr[i].contentDocument);if(r)return r}catch(e){}}return null}" +
            "var v=f(document);return !!(v&&!v.paused&&v.readyState>=3&&v.currentTime>0)})()"
        else -> "(function(){try{if(window.__playing===true)return true;return !!(window.p&&p.getPlayerState&&p.getPlayerState()==1)}catch(e){return false}})()"
    }

    private fun hideLoader() {
        if (!loaderOn) return
        loaderOn = false
        loader.visibility = View.GONE
    }

    private fun applyAspect() {
        web.evaluateJavascript(if (anyfilm) anyfilmJs() else "setAspect($aspect)", null)
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        // Back is handled by the back callback (1st press hides the controls, 2nd leaves)
        if (event.keyCode == KeyEvent.KEYCODE_BACK) return super.dispatchKeyEvent(event)
        if (event.action == KeyEvent.ACTION_DOWN) {
            when (event.keyCode) {
                KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_MEDIA_PLAY, KeyEvent.KEYCODE_MEDIA_PAUSE -> {
                    if (event.repeatCount == 0) togglePlay()
                    showBar()
                    return true
                }
            }
            val k = event.keyCode
            if (vod && (k == KeyEvent.KEYCODE_MEDIA_REWIND || k == KeyEvent.KEYCODE_MEDIA_FAST_FORWARD ||
                        bar.visibility != View.VISIBLE && (k == KeyEvent.KEYCODE_DPAD_LEFT || k == KeyEvent.KEYCODE_DPAD_RIGHT))) {
                seekBy(if (k == KeyEvent.KEYCODE_MEDIA_REWIND || k == KeyEvent.KEYCODE_DPAD_LEFT) -10 else 10)
                showBar()
                playBtn.requestFocus()
                return true
            }
            if (bar.visibility != View.VISIBLE) {
                // First key press only brings the controls back, with focus on Play / Pause
                showBar()
                playBtn.requestFocus()
                return true
            }
            showBar()   // keep the controls up while the user moves along them
        }
        return super.dispatchKeyEvent(event)
    }

    private fun btn(label: String, action: (Button) -> Unit): Button = Button(this).apply {
        text = label
        setAllCaps(false)
        textSize = 13f
        typeface = Typeface.DEFAULT_BOLD
        minWidth = 0
        minimumWidth = 0
        minHeight = 0
        minimumHeight = 0
        setPadding(dp(16), dp(8), dp(16), dp(8))
        isFocusable = true
        isFocusableInTouchMode = tv   // on phones this would make every button need two taps
        fun paint(on: Boolean) {
            background = GradientDrawable().apply {
                cornerRadius = dp(10).toFloat()
                setColor(if (on) ACCENT else 0x66000000)
            }
            setTextColor(if (on) Color.BLACK else Color.WHITE)
        }
        paint(false)
        setOnFocusChangeListener { _, has -> paint(has) }
        setOnClickListener { showBar(); action(this) }
    }

    private fun lp(): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(8) }

    @SuppressLint("SetJavaScriptEnabled", "ClickableViewAccessibility")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val d = JSONObject(intent.getStringExtra("data") ?: "{}")
        val url = d.getJSONArray("sources").getJSONObject(0).getString("url")
        val twitch = url.contains("twitch.tv")
        anyfilm = url.contains("anyfilmtv.pages.dev")
        vod = !d.optBoolean("live", false) && !twitch && !anyfilm

        web = WebView(this).apply {
            setBackgroundColor(Color.BLACK)
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.mediaPlaybackRequiresUserGesture = false
            webChromeClient = object : WebChromeClient() {
                // WebView draws a grey "play" poster on a <video> before its first frame (stretched by Fill/Stretch): never show it
                override fun getDefaultVideoPoster(): android.graphics.Bitmap =
                    android.graphics.Bitmap.createBitmap(1, 1, android.graphics.Bitmap.Config.ARGB_8888)
                override fun getVideoLoadingProgressView(): View = View(this@EmbedActivity)
            }
            // The page never takes remote focus; our own buttons do (otherwise D-pad Down "falls into" the page and the buttons stop responding)
            isFocusable = false
            isFocusableInTouchMode = false
            descendantFocusability = android.view.ViewGroup.FOCUS_BLOCK_DESCENDANTS
            if (anyfilm) webViewClient = object : WebViewClient() {
                override fun onPageFinished(view: WebView, url: String?) {
                    view.evaluateJavascript(anyfilmJs(), null)   // hide the site's own buttons, go full screen
                }
            }
        }

        val top = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(24), dp(10), dp(24), dp(10))
        }
        top.addView(btn("←") { finish() }, LinearLayout.LayoutParams(-2, -2))
        top.addView(TextView(this).apply {
            text = d.optString("title"); setTextColor(Color.WHITE); textSize = 15f; maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END; setPadding(dp(14), 0, dp(14), 0)
        }, LinearLayout.LayoutParams(0, -2, 1f))

        playBtn = iconBtn(android.R.drawable.ic_media_pause) { togglePlay() }
        val middle = LinearLayout(this).apply { gravity = Gravity.CENTER }
        fun mid(v: View, size: Int) = middle.addView(v, LinearLayout.LayoutParams(dp(size), dp(size)).apply { leftMargin = dp(28); rightMargin = dp(28) })
        if (vod) mid(iconBtn(android.R.drawable.ic_media_rew) { seekBy(-10) }, 64)
        mid(playBtn, 80)
        if (vod) mid(iconBtn(android.R.drawable.ic_media_ff) { seekBy(10) }, 64)

        seek = android.widget.SeekBar(this).apply {
            progressTintList = android.content.res.ColorStateList.valueOf(Color.WHITE)
            thumbTintList = android.content.res.ColorStateList.valueOf(Color.WHITE)
            keyProgressIncrement = 10
            setOnFocusChangeListener { v, has -> v.scaleY = if (has) 1.6f else 1f }
            setOnSeekBarChangeListener(object : android.widget.SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(b: android.widget.SeekBar, v: Int, user: Boolean) {
                    if (user) { showBar(); web.evaluateJavascript("p.seekTo($v,true)", null) }
                }
                override fun onStartTrackingTouch(b: android.widget.SeekBar) {}
                override fun onStopTrackingTouch(b: android.widget.SeekBar) {}
            })
        }
        time = TextView(this).apply { setTextColor(Color.WHITE); textSize = 13f }
        val bottom = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(32), 0, dp(32), dp(12)) }
        if (vod) bottom.addView(LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(seek, LinearLayout.LayoutParams(0, dp(32), 1f)); addView(time)
        })
        val actions = LinearLayout(this)
        aspectBtn = btn(aspectNames[aspect]) { b ->
            aspect = (aspect + 1) % aspectNames.size
            b.text = aspectNames[aspect]
            applyAspect()
        }
        actions.addView(aspectBtn, lp())
        if (!twitch && !anyfilm) actions.addView(btn("Speed") { speedDialog() }, lp())
        actions.addView(btn("PiP") { enterPip() }, lp())
        bottom.addView(actions)

        bar = FrameLayout(this).apply { setBackgroundColor(0x77000000) }
        bar.addView(top, FrameLayout.LayoutParams(-1, -2, Gravity.TOP))
        bar.addView(middle, FrameLayout.LayoutParams(-1, -2, Gravity.CENTER))
        bar.addView(bottom, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))

        // Loading screen while the channel starts: white shining line + "Loading" (taps pass through to the page)
        shine = ShineLine(this)
        loader = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(Color.BLACK)
            isClickable = false
            isFocusable = false
        }
        loader.addView(shine, LinearLayout.LayoutParams(dp(if (tv) 340 else 240), dp(16)))
        loader.addView(TextView(this).apply {
            text = "Loading"
            setTextColor(0xB3FFFFFF.toInt())
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            letterSpacing = 0.12f
            setPadding(0, dp(10), 0, 0)
        }, LinearLayout.LayoutParams(-2, -2))

        val root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        root.addView(web, FrameLayout.LayoutParams(-1, -1))
        // Blocker: no touch ever reaches the embedded page, so its own buttons cannot work
        val gestures = android.view.GestureDetector(this, object : android.view.GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent) = true
            override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                if (bar.visibility == View.VISIBLE) hideBarNow() else showBar()
                return true
            }
            override fun onDoubleTap(e: MotionEvent): Boolean {
                seekBy(if (e.x < window.decorView.width / 2) -10 else 10)
                return true
            }
        })
        val blocker = View(this).apply { setOnTouchListener { _, e -> gestures.onTouchEvent(e); true } }
        root.addView(blocker, FrameLayout.LayoutParams(-1, -1))
        root.addView(loader, FrameLayout.LayoutParams(-1, -1))
        root.addView(bar, FrameLayout.LayoutParams(-1, -1))
        setContentView(root)

        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowInsetsControllerCompat(window, window.decorView).hide(WindowInsetsCompat.Type.systemBars())

        // Back: 1st press hides the controls, 2nd press leaves the player
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() { if (bar.visibility == View.VISIBLE) hideBarNow() else finish() }
        })
        showBar()
        if (tv) playBtn.requestFocus()
        loadStart = android.os.SystemClock.uptimeMillis()
        web.postDelayed(pollPlaying, 500)
        web.postDelayed(tick, 500)

        if (anyfilm) {
            web.loadUrl(url)
        } else if (twitch) {
            val name = Regex("twitch\\.tv/([A-Za-z0-9_]+)").find(url)?.groupValues?.get(1) ?: return fail()
            show("""<script src="https://player.twitch.tv/js/embed/v1.js"></script><script>
                var p=new Twitch.Player("p",{channel:"$name",width:"100%",height:"100%",controls:false,parent:["com.uhdstream.app"]});
                p.addEventListener('playing',function(){window.__playing=true});
                function toggle(){p.isPaused()?p.play():p.pause()}</script>""")
        } else Thread {
            val id = videoId(url)
            runOnUiThread {
                if (isDestroyed) return@runOnUiThread
                if (id == null) fail() else show("""<script src="https://www.youtube.com/iframe_api"></script><script>
                    var p;function onYouTubeIframeAPIReady(){p=new YT.Player("p",{videoId:"$id",width:"100%",height:"100%",
                    playerVars:{autoplay:1,controls:0,fs:0,disablekb:1,modestbranding:1,rel:0,iv_load_policy:3,playsinline:1,origin:"https://com.uhdstream.app"}})}
                    function toggle(){p.getPlayerState()==1?p.pauseVideo():p.playVideo()}</script>""")
            }
        }.start()
    }

    // YouTube / Twitch iframe: 16:9 box centred on screen, then Fit (as is), Fill (uniform zoom to cover) or Stretch (to the whole screen, +9%)
    private fun show(script: String) = web.loadDataWithBaseURL(base,
        "<style>html,body{margin:0;width:100%;height:100%;background:#000000;overflow:hidden}#p{width:100%;height:100%}" +
        "iframe{position:fixed;left:50%;top:50%;width:100vw!important;height:calc(56.25vw + 400px)!important;border:0}</style><div id=\"p\"></div>" +
        "<script>var AM=$aspect;function setAspect(m){AM=m;fit()}" +
        "function fit(){var f=document.querySelector('iframe');if(!f)return;var vr=innerHeight/(innerWidth*0.5625),t;" +
        "if(AM==0)t='scale(1,1)';else if(AM==1){var s=Math.max(1,vr);t='scale('+s+','+s+')'}else t='scale(1.09,'+(vr*1.09)+')';" +
        "f.style.transform='translate(-50%,-50%) '+t}setInterval(fit,500)</script>$script",
        "text/html", "UTF-8", null)

    // AnyFilm page: hide the site's own player buttons, make its <video> fill the screen, apply Fit / Fill / Stretch
    private fun anyfilmJs(): String = """
        (function(){
          window.__uhdAM=$aspect;
          var M=['contain','cover','fill'];
          function fix(doc){try{
            var s=doc.getElementById('__uhd');
            if(!s){s=doc.createElement('style');s.id='__uhd';(doc.head||doc.documentElement).appendChild(s)}
            s.textContent='video::-webkit-media-controls{display:none!important}'+
              'video{position:fixed!important;left:0!important;top:0!important;width:100vw!important;height:100vh!important;'+
              'max-width:none!important;max-height:none!important;z-index:2147483646!important;background:#000!important;'+
              'object-fit:'+M[window.__uhdAM]+'!important}html,body{overflow:hidden!important;background:#000!important}';
            doc.querySelectorAll('video').forEach(function(v){v.removeAttribute('controls');v.controls=false});
            doc.querySelectorAll('iframe').forEach(function(f){try{if(f.contentDocument)fix(f.contentDocument)}catch(e){}});
          }catch(e){}}
          fix(document);
          if(window.__uhdI)clearInterval(window.__uhdI);
          window.__uhdI=setInterval(function(){fix(document)},700);
        })();
    """.trimIndent()

    private val ANYFILM_TOGGLE = "(function(){function f(d){var v=d.querySelector('video');if(v)return v;" +
        "var fr=d.querySelectorAll('iframe');for(var i=0;i<fr.length;i++){try{var r=f(fr[i].contentDocument);if(r)return r}catch(e){}}return null}" +
        "var v=f(document);if(v){v.paused?v.play():v.pause()}})()"

    private fun fail() {
        Toast.makeText(this, "This channel isn't live right now", Toast.LENGTH_LONG).show()
        finish()
    }

    // Channel "/live" links don't carry a video ID, so read it from the page's canonical link
    private fun videoId(url: String): String? {
        Regex("(?:v=|youtu\\.be/|/embed/|/live/)([A-Za-z0-9_-]{11})(?![A-Za-z0-9_-])").find(url)?.let { return it.groupValues[1] }
        return try {
            val c = URL(url).openConnection() as HttpURLConnection
            c.connectTimeout = 15000
            c.readTimeout = 15000
            c.setRequestProperty("User-Agent", "Mozilla/5.0")
            c.setRequestProperty("Cookie", "SOCS=CAI")
            val html = c.inputStream.bufferedReader().use { it.readText() }
            Regex("rel=\"canonical\" href=\"https://www\\.youtube\\.com/watch\\?v=([A-Za-z0-9_-]{11})\"").find(html)?.groupValues?.get(1)
        } catch (_: Exception) {
            null
        }
    }

    private fun speedDialog() {
        val speeds = arrayOf("0.5", "0.75", "1", "1.25", "1.5", "2")
        AlertDialog.Builder(this).setTitle("Speed").setItems(speeds.map { "${it}x" }.toTypedArray()) { _, i ->
            web.evaluateJavascript("p.setPlaybackRate(${speeds[i]})", null)
        }.show()
    }

    private fun enterPip() {
        try {
            enterPictureInPictureMode(android.app.PictureInPictureParams.Builder().setAspectRatio(android.util.Rational(16, 9)).build())
        } catch (_: Exception) {}
    }
    override fun onUserLeaveHint() { super.onUserLeaveHint(); enterPip() }
    override fun onPictureInPictureModeChanged(inPip: Boolean, config: android.content.res.Configuration) {
        super.onPictureInPictureModeChanged(inPip, config)
        if (inPip) hideBarNow() else showBar()
    }
    override fun onPause() { super.onPause(); if (!isInPictureInPictureMode) web.onPause() }
    override fun onStop() { super.onStop(); web.onPause() }
    override fun onResume() { super.onResume(); web.onResume() }
    override fun onDestroy() {
        loaderOn = false
        web.removeCallbacks(pollPlaying)
        web.removeCallbacks(tick)
        shine.stop()
        web.destroy()
        super.onDestroy()
    }
}

/** White shining line: a bright streak sweeping across a faint track (same look as the page's play loader). */
class ShineLine(context: android.content.Context) : View(context) {
    private val track = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x24FFFFFF }
    private val streak = Paint(Paint.ANTI_ALIAS_FLAG)
    private val halo = Paint(Paint.ANTI_ALIAS_FLAG)
    private val clip = Path()
    private val rect = RectF()
    private var t = 0f
    private val anim = ValueAnimator.ofFloat(0f, 1f).apply {
        duration = 1050
        repeatCount = ValueAnimator.INFINITE
        interpolator = LinearInterpolator()
        addUpdateListener { t = it.animatedFraction; invalidate() }
    }

    fun stop() { anim.cancel() }

    override fun onVisibilityAggregated(isVisible: Boolean) {
        super.onVisibilityAggregated(isVisible)
        if (isVisible) { if (!anim.isStarted) anim.start() } else anim.cancel()
    }

    override fun onDetachedFromWindow() { anim.cancel(); super.onDetachedFromWindow() }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        val th = h * 0.2f                       // track thickness
        val top = (h - th) / 2f
        val sw = w * 0.38f
        val x = w * (-0.40f + 1.42f * t)
        // soft glow around the streak
        halo.shader = LinearGradient(x, 0f, x + sw, 0f, intArrayOf(0x00FFFFFF, 0x55FFFFFF, 0x00FFFFFF), floatArrayOf(0f, 0.5f, 1f), Shader.TileMode.CLAMP)
        canvas.drawRoundRect(x, top - th * 1.6f, x + sw, top + th * 2.6f, h / 2f, h / 2f, halo)
        // track + streak (clipped to the track)
        rect.set(0f, top, w, top + th)
        canvas.drawRoundRect(rect, th / 2f, th / 2f, track)
        clip.reset(); clip.addRoundRect(rect, th / 2f, th / 2f, Path.Direction.CW)
        canvas.save()
        canvas.clipPath(clip)
        streak.shader = LinearGradient(x, 0f, x + sw, 0f, intArrayOf(0x00FFFFFF, 0xFFFFFFFF.toInt(), 0x00FFFFFF), floatArrayOf(0f, 0.5f, 1f), Shader.TileMode.CLAMP)
        canvas.drawRect(x, top, x + sw, top + th, streak)
        canvas.restore()
    }
}
