// SPDX-License-Identifier: GPL-2.0-only
package lab.phonevisual.receiver

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.view.Choreographer
import android.view.View
import java.util.Locale
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.min

internal data class FlightStatus(
    val channel: String, val mhz: Int, val digital: Boolean, val locked: Boolean,
    val snr: Double?, val fps: Double, val sampleRate: Double, val frameRate: Double, val aspect: Float,
    val antenna1: Double? = null, val antenna2: Double? = null, val latencyMs: Double? = null,
    val estimatedLatency: Boolean = false
)

private fun antennaFraction(snr: Double?): Float = ((snr ?: 0.0) / 55).coerceIn(0.0, 1.0).toFloat()

internal class FlightOverlay(context: Context) : View(context) {
    private val artist = FlightOverlayPainter()
    private val panel = RectF()
    private var frameClock = 0L
    private var animating = false
    private var targetA = 0f
    private var targetB = 0f
    private var first = 0f
    private var second = 0f
    private val frames = Choreographer.getInstance()
    private val tick = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            val elapsed = if (frameClock == 0L) 16_666_667L
                else (frameTimeNanos - frameClock).coerceIn(0L, 33_333_333L)
            frameClock = frameTimeNanos
            val weight = (1.0 - exp(-elapsed.toDouble() / 220_000_000.0)).toFloat()
            first = advance(first, targetA, weight)
            second = advance(second, targetB, weight)
            invalidate()
            if (first != targetA || second != targetB) frames.postFrameCallback(this)
            else animating = false
        }
    }

    var signal: FlightStatus? = null
        set(value) {
            val channelChanged = value?.mhz != field?.mhz || value?.digital != field?.digital
            field = value
            targetA = antennaFraction(value?.antenna1)
            targetB = antennaFraction(value?.antenna2)
            if (channelChanged) {
                haltAnimation()
                first = 0f
                second = 0f
            }
            startAnimation()
        }
    var recordingMs: Long? = null

    private fun advance(value: Float, target: Float, weight: Float): Float =
        if (abs(target - value) < .001f) target else value + (target - value) * weight

    private fun startAnimation() {
        if (animating || !isAttachedToWindow || !isShown || signal == null || (first == targetA && second == targetB)) return
        frameClock = 0L
        animating = true
        frames.postFrameCallback(tick)
    }

    private fun haltAnimation() {
        if (animating) frames.removeFrameCallback(tick)
        animating = false
        frameClock = 0L
    }

    override fun onVisibilityAggregated(isVisible: Boolean) {
        super.onVisibilityAggregated(isVisible)
        if (isVisible) startAnimation() else haltAnimation()
    }

    override fun onDetachedFromWindow() {
        haltAnimation()
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        val status = signal ?: return
        val density = resources.displayMetrics.density
        val cutout = rootWindowInsets?.displayCutout
        val safeLeft = (cutout?.safeInsetLeft ?: 0).toFloat()
        val inset = 8f * density
        val pictureWidth = min(width.toFloat(), height * status.aspect)
        val leftEdge = (width - pictureWidth) / 2
        val inBlack = leftEdge - safeLeft >= 104f * density
        val left = safeLeft + inset
        val right = if (inBlack) leftEdge - inset else left + 144f * density
        val top = (cutout?.safeInsetTop ?: 0) + 24f * density
        panel.set(left, top, right, height.toFloat() - inset)
        artist.draw(canvas, panel, status, recordingMs, first, second, opaque = !inBlack, maxTextSize = 13f * density)
    }
}

internal class FlightOverlayPainter {
    private val ink = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private var lastStatus: FlightStatus? = null
    private var title = ""
    private var rate = ""
    private var video = ""
    private var antennaA = ""
    private var antennaB = ""
    private var lastSecond: Long? = null
    private var timer = ""

    fun draw(
        canvas: Canvas, bounds: RectF, signal: FlightStatus, recordingMs: Long?,
        first: Float = antennaFraction(signal.antenna1), second: Float = antennaFraction(signal.antenna2),
        opaque: Boolean = true, maxTextSize: Float = min(bounds.height() / 32f, bounds.width() / 10f)
    ) {
        if (signal != lastStatus) {
            lastStatus = signal
            title = if (signal.channel.isBlank()) "${signal.mhz} MHz" else "${signal.channel} · ${signal.mhz} MHz"
            rate = if (signal.sampleRate > 0) String.format(Locale.US, "%.0f MS/s", signal.sampleRate) else "I/Q —"
            val delay = signal.latencyMs?.let {
                String.format(Locale.US, "%s%.0f ms", if (signal.estimatedLatency) "≈" else "", it)
            } ?: "— ms"
            video = if (signal.locked) String.format(Locale.US, "%.1f FPS · %s", signal.fps, delay) else "No sync"
            fun antenna(index: Int, db: Double?) = "ANT $index   " +
                    (db?.let { String.format(Locale.US, "%.1f dB", it) } ?: "—")
            antennaA = antenna(1, signal.antenna1)
            antennaB = antenna(2, signal.antenna2)
        }
        val seconds = recordingMs?.div(1000)
        if (seconds != lastSecond) {
            lastSecond = seconds
            timer = if (seconds == null) "" else if (seconds >= 3600)
                String.format(Locale.US, "● REC %d:%02d:%02d", seconds / 3600, seconds / 60 % 60, seconds % 60)
            else String.format(Locale.US, "● REC %02d:%02d", seconds / 60, seconds % 60)
        }
        val size = min(maxTextSize, bounds.height() / 12f)
        if (size <= 1f) return
        val pad = size * .5f
        val step = size * 1.4f
        val textX = bounds.left + pad
        val labelWidth = maxOf(1f, min(bounds.width() - 2 * pad, size * 12f))
        val y = bounds.top + pad + size
        val themeDim = 0xffa6b8c5.toInt()
        val themeSignal = 0xff56e4d3.toInt()
        if (opaque) {
            fill.color = 0xc0182026.toInt()
            canvas.drawRoundRect(bounds.left, bounds.top, textX + labelWidth + pad,
                y + step * (if (timer.isNotEmpty()) 6 else 5) + pad, pad, pad, fill)
        }
        fun label(text: String, baseline: Float, color: Int) {
            ink.textSize = size
            val measured = ink.measureText(text)
            if (measured > labelWidth) ink.textSize *= labelWidth / measured
            ink.color = color
            canvas.drawText(text, textX, baseline, ink)
        }
        fun bar(text: String, amount: Float, baseline: Float) {
            label(text, baseline, themeSignal)
            val top = baseline + size * .23f
            val height = size * .14f
            val radius = height / 2
            fill.color = 0xff283b49.toInt()
            canvas.drawRoundRect(textX, top, textX + labelWidth, top + height, radius, radius, fill)
            if (amount > 0) {
                fill.color = themeSignal
                canvas.drawRoundRect(textX, top, textX + labelWidth * amount, top + height, radius, radius, fill)
            }
        }
        label(title, y, 0xfff2f7fb.toInt())
        label(rate, y + step, themeDim)
        label(video, y + step * 2, themeDim)
        bar(antennaA, first, y + step * 3.2f)
        bar(antennaB, second, y + step * 4.65f)
        if (timer.isNotEmpty()) label(timer, y + step * 5.85f, 0xffff7d78.toInt())
    }
}
