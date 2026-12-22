package lab.phonevisual

import android.graphics.Bitmap
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.SystemClock
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.ui.Alignment
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.BufferOverflow
import kotlin.random.Random
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import org.json.JSONObject

internal object LiveRadio {
    val session = Mutex()
    init { System.loadLibrary("phonevisual") }
    external fun open(fd: Int, hz: Double): Long
    external fun close(handle: Long)
    external fun frame(handle: Long, pixels: IntArray): Long
    external fun status(handle: Long): String
    external fun usb3(fd: Int): String
    external fun yuv(pixels: IntArray, output: ByteArray, width: Int, height: Int, planar: Boolean)
}

@Composable
internal fun LiveAnalog(
    usb: UsbManager, device: UsbDevice?, foreground: Boolean, permissionChanges: Int,
    requestPermission: (UsbDevice) -> Unit, fullScreen: Boolean,
    showVideo: Boolean, showDvr: Boolean, wide: Boolean, toggleFullScreen: () -> Unit
) {
    var frequency by rememberSaveable { mutableStateOf("5820") }
    var active by remember { mutableStateOf(false) }
    var report by remember { mutableStateOf("Подключите Archer T3U Plus через USB OTG") }
    var frame by remember { mutableStateOf<Bitmap?>(null) }
    val context = LocalContext.current.applicationContext
    var recording by remember { mutableStateOf(false) }
    var saving by remember { mutableStateOf(false) }
    var dvrStatus by remember { mutableStateOf("") }
    var libraryVersion by remember { mutableIntStateOf(0) }
    var dvrInput by remember { mutableStateOf<Channel<CapturedFrame>?>(null) }
    LaunchedEffect(recording && active && foreground) {
        if (!recording || !active || !foreground) return@LaunchedEffect
        val input = Channel<CapturedFrame>(capacity = 2, onBufferOverflow = BufferOverflow.DROP_OLDEST)
        dvrInput = input
        val aspectWide = wide
        var recorder: CleanVideoRecorder? = null
        var failure: String? = null
        try {
            withContext(Dispatchers.IO) {
                val first = input.receiveCatching().getOrNull() ?: return@withContext
                val pal = first.bitmap.height >= 540
                val height = if (pal) 576 else 540
                val width = if (pal) { if (aspectWide) 1024 else 768 } else { if (aspectWide) 960 else 720 }
                val output = CleanVideoRecorder(context, width, height, if (pal) 50 else 60, colorVideo = true)
                recorder = output
                val pixels = IntArray(width * height)
                fun encode(item: CapturedFrame) {
                    val scaled = Bitmap.createScaledBitmap(item.bitmap, width, height, true)
                    try {
                        scaled.getPixels(pixels, 0, width, 0, 0, width, height)
                        output.write(pixels, item.timestamp)
                    } finally {
                        if (scaled !== item.bitmap) scaled.recycle()
                    }
                }
                encode(first)
                for (item in input) {
                    check(item.bitmap.height == first.bitmap.height) { "Изменился стандарт видеосигнала" }
                    encode(item)
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            failure = error.message ?: "Не удалось записать видео"
        } finally {
            dvrInput = null
            input.cancel()
            recording = false
            saving = true
            withContext(NonCancellable) {
                try {
                    val name = withContext(Dispatchers.IO) { recorder?.finish() }
                    if (name != null) libraryVersion++
                    dvrStatus = failure ?: if (name != null) "Сохранено в Movies/PhoneVisual" else "Видео для записи не поступило"
                } catch (error: Exception) {
                    dvrStatus = error.message ?: "Не удалось сохранить DVR"
                } finally {
                    saving = false
                }
            }
        }
    }
    val mhz = frequency.toIntOrNull()?.takeIf { it in 4900..5925 }
    val granted = remember(device, permissionChanges) { device?.let(usb::hasPermission) == true }

    LaunchedEffect(device, foreground) {
        if (!foreground || device == null) {
            active = false
            frame = null
        }
    }

    LaunchedEffect(permissionChanges) {
        if (active && !granted) {
            active = false
            report = "Разрешение USB не предоставлено"
        }
    }
    LaunchedEffect(device, granted, active, foreground, mhz) {
        if (!active || !foreground || device == null || !granted || mhz == null) return@LaunchedEffect
        frame = null
        report = "Инициализация приёмника…"
        var handle = 0L
        var connection: android.hardware.usb.UsbDeviceConnection? = null
        LiveRadio.session.lock()
        try {
            withContext(Dispatchers.IO + NonCancellable) {
                val opened = usb.openDevice(device) ?: error("Android не открыл адаптер")
                connection = opened
                val result = LiveRadio.usb3(opened.fileDescriptor)
                if (result.startsWith("requested")) {
                    error("Адаптер переключается на USB 3. После появления устройства нажмите «Начать приём» снова.")
                }
                handle = LiveRadio.open(opened.fileDescriptor, mhz * 1_000_000.0)
            }
            val pixels = IntArray(720 * 576)
            var lastStats = 0L
            var lastProgress = SystemClock.elapsedRealtime()
            var lastBanks = 0L
            var lastFrameAt = 0L
            var locked = false
            while (isActive) {
                val image = withContext(Dispatchers.Default) {
                    val header = LiveRadio.frame(handle, pixels)
                    if (header == 0L) null else {
                        val width = (header ushr 16).toInt() and 0xffff
                        val height = header.toInt() and 0xffff
                        Bitmap.createBitmap(pixels, width, height, Bitmap.Config.ARGB_8888)
                    }
                }
                if (image != null) {
                    lastFrameAt = SystemClock.elapsedRealtime()
                    if (locked) {
                        frame = image
                        dvrInput?.trySend(CapturedFrame(image, SystemClock.elapsedRealtimeNanos()))
                    }
                }
                val now = SystemClock.elapsedRealtime()
                if (now - lastFrameAt >= 180) frame = null
                if (now - lastStats >= 200) {
                    val status = withContext(Dispatchers.IO) { JSONObject(LiveRadio.status(handle)) }
                    val banks = status.optLong("banks")
                    if (banks != lastBanks) lastProgress = now
                    val video = status.optJSONObject("video")
                    locked = video?.optBoolean("locked") == true
                    if (!locked) frame = null
                    val fps = video?.optDouble("fps", 0.0) ?: 0.0
                    val rate = status.optInt("fs")
                    report = buildString {
                        append(if (status.optBoolean("usb3")) "USB SuperSpeed" else "USB без SuperSpeed")
                        append(" · " + (if (rate > 0) "${rate / 1e6} MS/s" else "ожидание потока"))
                        append(" · I/Q $banks · пропуски ${status.optLong("stream_dropped")}")
                        append(" · перезапуски ${status.optLong("restarts")}")
                        if (now - lastProgress >= 1000) append(" · нет свежих I/Q")
                        if (video?.optBoolean("locked") == true) {
                            append(" · ${video.optString("std")} · ${"%.1f".format(fps)} fps")
                        } else append(" · поиск видеосинхронизации")
                        if (now - lastProgress >= 1000) {
                            status.optString("last_fault").takeIf { it.isNotBlank() }?.let { append(" · $it") }
                        }
                    }
                    lastStats = now
                    lastBanks = banks
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            report = error.message ?: "Ошибка приёма"
            active = false
        } finally {
            try {
                withContext(Dispatchers.IO + NonCancellable) {
                    try { if (handle != 0L) LiveRadio.close(handle) } finally { connection?.close() }
                }
            } finally {
                LiveRadio.session.unlock()
            }
        }
    }

    if (showVideo) AnalogPreview(frame, fullScreen, wide, toggleFullScreen)
    if (showVideo && !fullScreen) {
        OutlinedTextField(
            value = frequency, onValueChange = { frequency = it.filter(Char::isDigit).take(4) },
            label = { Text("Частота, МГц") }, enabled = !active, singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number)
        )
        Text("F5 · 5820 МГц по умолчанию · аналог PAL / NTSC · 20 MS/s")
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(enabled = device != null && mhz != null, onClick = {
                if (active) {
                    active = false
                    frame = null
                    report = "Приём остановлен"
                } else {
                    active = true
                    if (!granted) {
                        report = "Ожидание разрешения USB"
                        requestPermission(checkNotNull(device))
                    }
                }
            }) { Text(if (active) "Стоп" else "Начать приём") }
        }
    }
    if (showDvr) {
        Text("DVR", style = MaterialTheme.typography.titleLarge)
        if (!active && !saving) Text("Запустите аналоговый приём на вкладке «Видео».")
        Button(enabled = (active || recording) && !saving, onClick = {
            if (recording) {
                dvrInput?.close()
                if (dvrInput == null) recording = false
            } else {
                dvrStatus = "Ожидание видеосигнала"
                recording = true
            }
        }) { Text(if (saving) "Сохранение…" else if (recording) "Остановить запись" else "Записать MP4") }
        if (dvrStatus.isNotEmpty()) Text(dvrStatus)
        DvrLibrary(libraryVersion)
    }
    if ((showVideo && !fullScreen) || showDvr) Text(report)
}

private data class CapturedFrame(val bitmap: Bitmap, val timestamp: Long)

@Composable
internal fun AnalogPreview(frame: Bitmap?, fullScreen: Boolean, wide: Boolean, toggle: () -> Unit) {
    val aspect = if (wide) 16f / 9 else 4f / 3
    val area = if (fullScreen) Modifier.fillMaxSize() else Modifier.fillMaxWidth().aspectRatio(aspect)
    BoxWithConstraints(area.background(Color.Black), contentAlignment = Alignment.Center) {
        val width = minOf(maxWidth, maxHeight * aspect)
        val picture = Modifier.width(width).height(width / aspect)
        if (frame == null) {
            VideoNoise(picture.then(if (fullScreen) Modifier.clickable(onClick = toggle) else Modifier))
        } else {
            Image(frame.asImageBitmap(), "Видео — коснитесь для изменения полноэкранного режима",
                picture.clickable(onClick = toggle), contentScale = ContentScale.FillBounds)
        }
    }
}

@Composable
internal fun VideoNoise(modifier: Modifier) {
    val field = remember { Bitmap.createBitmap(160, 90, Bitmap.Config.ARGB_8888) }
    val pixels = remember { IntArray(field.width * field.height) }
    var tick by remember { mutableIntStateOf(0) }
    LaunchedEffect(Unit) {
        while (isActive) {
            for (i in pixels.indices) {
                val grey = Random.nextInt(16, 200)
                pixels[i] = 0xff000000.toInt() or (grey * 0x010101)
            }
            field.setPixels(pixels, 0, field.width, 0, 0, field.width, field.height)
            tick++
            delay(40)
        }
    }
    androidx.compose.foundation.Canvas(modifier) {
        if (tick >= 0) drawImage(field.asImageBitmap(), dstSize = androidx.compose.ui.unit.IntSize(
            size.width.toInt(), size.height.toInt()))
    }
}