// SPDX-License-Identifier: GPL-2.0-only
package lab.phonevisual.receiver

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.view.Surface
import android.util.Log
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.os.SystemClock
import android.widget.Toast
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import lab.phonevisual.CleanVideoRecorder
import kotlin.math.ceil
import kotlin.math.roundToInt

internal class AutoDvr(context: Context, private val settings: Settings, private val race: Zasechka) {
    private val app = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var job: Job? = null
    private var requested: Capture? = null
    private var lastPicture = 0L
    private var failed: Capture? = null
    private var noPicture = true
    @Volatile private var telemetry: FlightStatus? = null
    @Volatile private var started = 0L

    private data class Capture(val mhz: Int, val digital: Boolean, val aspect: Float, val hdzOsd: Boolean, val hud: Boolean, val race: Boolean)
    private external fun configure(armed: Boolean, hdz: Boolean, osd: Boolean, widthHint: Int, heightHint: Int)
    private external fun latestFrameSize(): Int
    private external fun openSurface(surface: Surface, width: Int, height: Int, fps: Double, aspect: Double): Long
    private external fun render(handle: Long, hud: Bitmap?): Boolean
    private external fun closeSurface(handle: Long)
    private external fun dropped(): Long

    val elapsedMs: Long? get() = started.takeIf { it > 0 }?.let { SystemClock.elapsedRealtime() - it }

    fun update(status: FlightStatus?) {
        telemetry = status
        val raceActive = race.allowRecording(status)
        if (status == null || (!raceActive && (!settings.autoDvr || race.connected))) {
            stop()
            failed = null
            return
        }
        val now = SystemClock.elapsedRealtime()
        if (status.locked) lastPicture = now
        val next = Capture(status.mhz, status.digital, status.aspect, settings.dvrHdzOsd, settings.dvrHud || raceActive, raceActive)
        if (!status.locked && (noPicture || now - lastPicture >= 1500)) {
            stop()
            failed = null
            return
        }
        if (status.locked) noPicture = false
        if (requested != null && requested != next) {
            stop()
            if (!status.locked) return
            noPicture = false
        }
        if (status.locked && job?.isCompleted != false && failed != next) start(next, status)
    }

    fun stop() {
        noPicture = true
        started = 0
        if (job?.isActive == true) job?.cancel()
        requested = null
    }

    private fun start(config: Capture, signal: FlightStatus) {
        requested = config
        job = scope.launch {
            recordingLock.withLock {
                var recorder: CleanVideoRecorder? = null
                try {
                    withContext(Dispatchers.IO) {

                        val deadline = SystemClock.elapsedRealtime() + 3000
                        var size = 0
                        while (size == 0) {
                            ensureActive()
                            check(SystemClock.elapsedRealtime() < deadline) { "No decoded frames received" }
                            size = latestFrameSize()
                            if (size == 0) delay(8)
                        }
                        val srcW = size ushr 16
                        val srcH = size and 0xffff
                        val ratio = if (config.race) 16f / 9f else config.aspect
                        val h = if (config.race) 540 else maxOf(srcH, ceil(srcW / ratio).toInt()).coerceAtMost(1080).let { (it + 1) and -2 }
                        val w = ceil(h * ratio).toInt().let { (it + 1) and -2 }
                        val sourceFps = (signal.frameRate.takeIf { it > 0 } ?: 60.0).coerceIn(24.0, if (config.race) 60.0 else 90.0)
                        val fps = sourceFps.roundToInt()
                        val samples = race.video.takeIf { config.race }
                        samples?.reset()
                        val output = CleanVideoRecorder(app, w, h, fps, colorVideo = true, surfaceInput = true, encoded = samples)
                        recorder = output
                        val hud = if (config.hud) Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888) else null
                        val canvas = hud?.let(::Canvas)
                        val artist = FlightOverlayPainter()
                        val raceArtist = RaceCanvas()
                        val inset = h * 0.012f
                        val bounds = RectF(inset, inset, w - inset, h - inset)
                        val handle = openSurface(checkNotNull(output.inputSurface), w, h, sourceFps, if (config.race) config.aspect.toDouble() else 0.0)
                        try {
                            configure(true, config.digital, config.hdzOsd, srcW, srcH)
                            var origin = 0L
                            var lastHud = 0L
                            while (isActive) {
                                val now = SystemClock.elapsedRealtime()
                                val redraw = hud != null && now - lastHud >= 250
                                if (redraw) {
                                    hud?.eraseColor(Color.TRANSPARENT)
                                    val overlay = checkNotNull(canvas)
                                    artist.draw(overlay, bounds, telemetry ?: signal, if (origin > 0) now - origin else 0)
                                    if (config.race) race.hud?.let {
                                        raceArtist.draw(overlay, w.toFloat(), h.toFloat(), it)
                                    }
                                }
                                if (render(handle, hud.takeIf { redraw })) {
                                    output.surfaceFrameSubmitted()
                                    if (origin == 0L) origin = now
                                    started = origin
                                    if (redraw) lastHud = now
                                }
                            }
                        } finally {
                            closeSurface(handle)
                            hud?.recycle()
                            Log.i("PhoneVisualDVR", "capture queue drops=${dropped()}")
                        }
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    failed = config
                    Toast.makeText(app, "DVR: ${failure.message}", Toast.LENGTH_LONG).show()
                } finally {
                    started = 0L
                    val result = withContext(NonCancellable + Dispatchers.IO) {
                        configure(false, false, false, 0, 0)
                        runCatching { recorder?.finish() }
                    }
                    val name = result.getOrNull()
                    if (name != null) Toast.makeText(app, "DVR: $name", Toast.LENGTH_SHORT).show()
                    else result.exceptionOrNull()?.let { Toast.makeText(app, "DVR: ${it.message}", Toast.LENGTH_LONG).show() }
                }
            }
        }
    }

    private companion object { val recordingLock = Mutex() }
}
