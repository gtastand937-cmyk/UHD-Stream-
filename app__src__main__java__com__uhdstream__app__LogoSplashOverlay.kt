package com.uhdstream.app

import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.app.Activity
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.SystemClock
import android.view.Gravity
import android.view.View
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import android.widget.ImageView

/**
 * Start screen that stays until the catalogue is on screen (4s at least, 20s at most).
 * Only moves ready-made GPU layers, so nothing is redrawn per frame.
 */
class LogoSplashOverlay(activity: Activity, private val onDone: () -> Unit) : FrameLayout(activity) {
    /** Calls back with true once the catalogue has loaded. */
    var ready: (((Boolean) -> Unit) -> Unit)? = null
    private var finished = false
    private val start = SystemClock.uptimeMillis()
    private val dp = resources.displayMetrics.density
    private var pulse: ObjectAnimator? = null

    init {
        setBackgroundColor(Color.BLACK)
        isClickable = true
        val m = resources.displayMetrics
        val side = minOf(m.widthPixels, m.heightPixels)
        val size = (side * 0.52f).toInt()

        val logo = ImageView(activity).apply {
            setImageResource(R.drawable.uhd_logo)
            alpha = 0f; scaleX = 1.12f; scaleY = 1.12f
        }
        addView(logo, LayoutParams(size, size, Gravity.CENTER))

        val line = View(activity).apply {
            background = GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT,
                intArrayOf(0x00FF0A14, 0xFFFF2A32.toInt(), 0x00FF0A14))
            scaleX = 0f
            translationY = size / 2f + side * 0.07f
        }
        addView(line, LayoutParams((side * 0.72f).toInt(), (2 * dp).toInt(), Gravity.CENTER))

        logo.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(1100)
            .setInterpolator(DecelerateInterpolator(2f)).withLayer().start()
        line.animate().scaleX(1f).setStartDelay(600).setDuration(900)
            .setInterpolator(DecelerateInterpolator()).withLayer()
            .withEndAction {
                // gentle breathing while the catalogue is still loading
                pulse = ObjectAnimator.ofFloat(line, View.ALPHA, 1f, 0.3f).apply {
                    duration = 900; repeatCount = ValueAnimator.INFINITE; repeatMode = ValueAnimator.REVERSE
                    start()
                }
            }.start()
        postDelayed({ check() }, 4000)
    }

    private fun check() {
        if (finished) return
        val ask = ready
        if (ask == null || SystemClock.uptimeMillis() - start > 20000) { close(); return }
        ask { ok -> if (ok) close() }
        postDelayed({ check() }, 500)
    }

    private fun close() {
        if (finished) return
        finished = true
        pulse?.cancel()
        animate().alpha(0f).setDuration(400).withLayer().withEndAction {
            (parent as? android.view.ViewGroup)?.removeView(this)
            onDone()
        }.start()
    }

    fun cancel() {
        finished = true
        pulse?.cancel()
    }
}
