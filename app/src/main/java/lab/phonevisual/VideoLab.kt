package lab.phonevisual

import android.graphics.Bitmap
import android.os.SystemClock
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.*

@Composable
internal fun VideoLab(fullScreen: Boolean, foreground: Boolean, toggleFullScreen: () -> Unit) {
    val context = LocalContext.current.applicationContext
    var pal by rememberSaveable { mutableStateOf(true) }
    var running by rememberSaveable { mutableStateOf(false) }
    var requested by remember { mutableStateOf(false) }
    var saving by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf("") }
    var test60 by rememberSaveable { mutableStateOf(false) }
    val layout = if (pal) LabVideoFormat.PAL else LabVideoFormat.NTSC
    val fps = if (test60) 60 else layout.fps
    var measuredFps by remember { mutableStateOf<Float?>(null) }
    var image by remember { mutableStateOf<Bitmap?>(null) }

    LaunchedEffect(pal, fps, running, foreground) {
        measuredFps = null
        if (!foreground) {
            requested = false
            return@LaunchedEffect
        }
        val pixels = IntArray(layout.width * layout.height)
        var frame = 0
        var fpsWindowStartNs = 0L
        var framesInWindow = 0
        val framePeriodNs = 1_000_000_000L / fps
        var nextFrameNs = SystemClock.elapsedRealtimeNanos()
        var recorder: CleanVideoRecorder? = null

        suspend fun finish() {
            val current = recorder ?: return
            recorder = null
            saving = true
            try {
                withContext(NonCancellable) {
                    status = try {
                        val name = withContext(Dispatchers.IO) { current.finish() }
                        if (name == null) "Кадры не записаны" else "Movies/PhoneVisual/$name"
                    } catch (failure: Exception) {
                        "Ошибка сохранения: ${failure.message}"
                    }
                }
            } finally {
                saving = false
            }
        }

        try {
            do {
                val tick = SystemClock.elapsedRealtimeNanos()
                if (!requested) finish()
                if (requested && recorder == null) {
                    // Assign ownership before leaving the non-cancellable setup block.
                    withContext(NonCancellable) {
                        try {
                            recorder = withContext(Dispatchers.IO) { CleanVideoRecorder(context, layout, fps) }
                            status = ""
                        } catch (failure: Exception) {
                            requested = false
                            status = "Ошибка запуска записи: ${failure.message}"
                        }
                    }
                }
                image = withContext(Dispatchers.Default) {
                    Native.video(pixels, pal, frame++ % 64)
                    Bitmap.createBitmap(pixels, layout.width, layout.height, Bitmap.Config.ARGB_8888)
                }
                if (running) {
                    val completedNs = SystemClock.elapsedRealtimeNanos()
                    if (fpsWindowStartNs == 0L) {
                        fpsWindowStartNs = completedNs
                    } else {
                        framesInWindow++
                        val elapsed = completedNs - fpsWindowStartNs
                        if (elapsed >= 1_000_000_000L) {
                            measuredFps = framesInWindow * 1_000_000_000f / elapsed
                            framesInWindow = 0
                            fpsWindowStartNs = completedNs
                        }
                    }
                }
                val current = recorder
                if (current != null) {
                    try {
                        withContext(Dispatchers.IO) { current.write(pixels, tick) }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (failure: Exception) {
                        withContext(Dispatchers.IO + NonCancellable) { current.close() }
                        recorder = null
                        requested = false
                        status = "Ошибка записи: ${failure.message}"
                    }
                }
                if (running) {
                    val now = SystemClock.elapsedRealtimeNanos()
                    nextFrameNs = maxOf(nextFrameNs + framePeriodNs, now)
                    val remainingNs = nextFrameNs - now
                    if (remainingNs > 0) delay((remainingNs + 999_999) / 1_000_000)
                    else yield()
                }
            } while (running)
        } finally {
            if (recorder != null) {
                requested = false
                finish()
            }
        }
    }

    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        FilterChip(selected = pal, enabled = !requested && !saving, onClick = { pal = true },
            label = { Text("PAL") })
        FilterChip(selected = !pal, enabled = !requested && !saving, onClick = { pal = false },
            label = { Text("NTSC") })
        OutlinedButton(onClick = toggleFullScreen) { Text(if (fullScreen) "Свернуть" else "Развернуть") }
    }
    image?.let {
        Image(it.asImageBitmap(), "Демодулированная серая шкала",
            Modifier.fillMaxWidth().heightIn(max = if (fullScreen) 520.dp else 320.dp))
    }
    FilterChip(
        selected = test60,
        enabled = !requested && !saving,
        onClick = { test60 = !test60 },
        label = { Text("60 fps") }
    )
    Text("Синтетический FM · монохромный CVBS")
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedButton(enabled = !requested && !saving, onClick = { running = !running }) {
            Text(if (running) "Пауза" else "Запустить тест")
        }
        Button(enabled = !saving, onClick = {
            requested = !requested
            if (requested) running = true
        }) { Text(if (saving) "Сохранение…" else if (requested) "■ Стоп" else "● Запись MP4") }
    }
    val analogRate = if (!running || !foreground) null else measuredFps
    val analogLabel = when {
        !running || !foreground -> "пауза"
        analogRate == null -> "измерение…"
        else -> "${"%.1f".format(analogRate)} fps"
    }
    Text("Аналог (тест) · $analogLabel")

    if (status.isNotEmpty()) Text(status)
}

