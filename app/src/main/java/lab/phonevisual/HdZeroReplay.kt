package lab.phonevisual

import android.content.ContentResolver
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.*
import java.nio.ByteBuffer
import kotlin.math.roundToInt

internal object HdZeroNative {
    init { System.loadLibrary("phonevisual") }
    external fun open(offset: Double, narrow: Boolean): Long
    external fun close(handle: Long)
    external fun push(handle: Long, buffer: ByteBuffer, bytes: Int): Int
    external fun status(handle: Long, metadata: IntArray, cells: ShortArray)
    external fun frame(handle: Long, pixels: IntArray)
}

private const val SAMPLE_RATE = 40_000_000L
private const val IQ_STRIDE = 4

private data class Snapshot(
    val video: Bitmap?,
    val cols: Int,
    val rows: Int,
    val cells: ShortArray,
    val lock: Boolean,
    val good: Int,
    val bad: Int,
    val held: Int,
    val frames: Long,
    val fps: Float?,
    val wide: Boolean
)

@Composable
internal fun HdZeroReplay(foreground: Boolean, fullScreen: Boolean, toggleFullScreen: () -> Unit) {
    val context = LocalContext.current
    val resolver = context.contentResolver
    var source by rememberSaveable { mutableStateOf<String?>(null) }
    var offsetKHz by rememberSaveable { mutableStateOf("0") }
    var narrow by rememberSaveable { mutableStateOf(false) }
    var showOsd by rememberSaveable { mutableStateOf(true) }
    var generation by remember { mutableIntStateOf(0) }
    var active by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var snapshot by remember { mutableStateOf<Snapshot?>(null) }
    val offsetHz = offsetKHz.replace(',', '.').toDoubleOrNull()?.times(1000)
        ?.takeIf { it.isFinite() && it in -15e6..15e6 }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            runCatching { resolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
            source = uri.toString()
            generation++
        }
    }

    LaunchedEffect(generation, foreground) {
        val uri = source?.let(Uri::parse) ?: return@LaunchedEffect
        val shift = offsetHz ?: return@LaunchedEffect
        if (!foreground || generation == 0) return@LaunchedEffect
        val band = narrow
        active = true
        snapshot = null
        error = null
        try {
            withContext(Dispatchers.IO) {
                replayFile(resolver, uri, shift, band) { value ->
                    withContext(Dispatchers.Main) { snapshot = value }
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            error = failure.message ?: "Не удалось декодировать запись"
        } finally {
            active = false
        }
    }

    if (!fullScreen) {
        Text("HDZero · анализ записи I/Q")
        Text("Вход: чередующиеся I/Q int16 LE, 40 MS/s. Подходит .cs16 или .sigmf-data с типом ci16_le.")
        OutlinedTextField(
            value = offsetKHz,
            onValueChange = { offsetKHz = it },
            label = { Text("Несущая относительно центра записи, кГц") },
            enabled = !active,
            isError = offsetHz == null,
            singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
            modifier = Modifier.fillMaxWidth()
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilterChip(selected = !narrow, onClick = { narrow = false }, enabled = !active,
                label = { Text("27 МГц") })
            FilterChip(selected = narrow, onClick = { narrow = true }, enabled = !active,
                label = { Text("17 МГц") })
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = { picker.launch(arrayOf("*/*")) }, enabled = offsetHz != null && !active) {
                Text("Открыть I/Q")
            }
            if (source != null) {
                OutlinedButton(onClick = { generation++ }, enabled = offsetHz != null && !active) {
                    Text("Повторить")
                }
            }
        }
        if (active) OutlinedButton(onClick = { generation = 0 }) { Text("Остановить") }
    }
    val result = snapshot
    if (result?.video != null) {
        Box((if (fullScreen) Modifier.fillMaxSize() else Modifier.fillMaxWidth().aspectRatio(16f / 9f))
            .background(Color.Black).clickable(onClick = toggleFullScreen), contentAlignment = Alignment.Center) {
            Image(result.video.asImageBitmap(), "HDZero",
                Modifier.aspectRatio(if (result.wide) 16f / 9f else 4f / 3f),
                contentScale = ContentScale.FillBounds)
            if (showOsd) HdZeroOverlay(result, Modifier.matchParentSize())
        }
    }
    if (result?.video == null) VideoNoise(Modifier.fillMaxWidth().aspectRatio(16f / 9f))
    if (fullScreen) return
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        FilterChip(selected = showOsd, onClick = { showOsd = !showOsd }, label = { Text("OSD") })
    }
    error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
    if (result != null) {
        val fps = result.fps?.let { "%.1f".format(it) } ?: if (active) "…" else "—"
        Text("Декодировано ${result.frames} · $fps fps · OSD пакеты ${result.good} · ошибки ${result.bad}")
        when {
            result.held > 0 && result.frames == 0L -> Text("Запись сообщает неподдерживаемый режим видео")
            !active && result.frames == 0L -> Text("Кадры не найдены. Проверь частоту дискретизации, полосу и смещение.")
            active && !result.lock -> Text("Поиск синхронизации OFDM")
        }
    }
}

private suspend fun replayFile(
    resolver: ContentResolver,
    uri: Uri,
    offset: Double,
    narrow: Boolean,
    publish: suspend (Snapshot) -> Unit
) {
    val pointer = HdZeroNative.open(offset, narrow)
    try {
        val descriptor = checkNotNull(resolver.openFileDescriptor(uri, "r")) { "Не удалось открыть I/Q" }
        ParcelFileDescriptor.AutoCloseInputStream(descriptor).use { input ->
            val block = ByteBuffer.allocateDirect(65536 * IQ_STRIDE)
            val info = IntArray(9)
            val cells = ShortArray(53 * 20)
            var pixelData = IntArray(0)
            var picture: Bitmap? = null
            var frameCount = 0L
            var pendingFrames = 0
            var samples = 0L
            var lastPublish = 0L
            var fpsTick = 0L
            var fpsFrames = 0L
            var fps: Float? = null
            val start = SystemClock.elapsedRealtime()

            suspend fun publishCurrent(now: Long) {
                HdZeroNative.status(pointer, info, cells)
                if (pendingFrames > 0 && info[0] > 0 && info[1] > 0) {
                    val required = info[0] * info[1]
                    if (pixelData.size != required) pixelData = IntArray(required)
                    HdZeroNative.frame(pointer, pixelData)
                    picture = Bitmap.createBitmap(pixelData, info[0], info[1], Bitmap.Config.ARGB_8888)
                    pendingFrames = 0
                }
                if (fpsTick == 0L) {
                    fpsTick = now
                    fpsFrames = frameCount
                } else if (now - fpsTick >= 1000) {
                    fps = (frameCount - fpsFrames) * 1000f / (now - fpsTick)
                    fpsTick = now
                    fpsFrames = frameCount
                }
                publish(Snapshot(picture, info[3], info[4], cells.copyOf(), info[2] == 1, info[5], info[6],
                    info[7], frameCount, fps, info[8] != 0))
                lastPublish = now
            }

            while (currentCoroutineContext().isActive) {
                block.clear()
                while (block.hasRemaining()) {
                    if (input.channel.read(block) <= 0) break
                }
                val bytes = block.position()
                if (bytes == 0) break
                require(bytes % IQ_STRIDE == 0) { "Размер записи не кратен четырём байтам" }
                val count = HdZeroNative.push(pointer, block, bytes)
                frameCount += count
                pendingFrames += count
                samples += bytes / IQ_STRIDE
                val elapsed = SystemClock.elapsedRealtime()
                if (elapsed - lastPublish >= 66) publishCurrent(elapsed)
                val lead = samples * 1000 / SAMPLE_RATE - (elapsed - start)
                if (lead >= 1) delay(lead)
            }
            require(samples > 0) { "Файл I/Q пуст" }
            publishCurrent(SystemClock.elapsedRealtime())
        }
    } finally {
        HdZeroNative.close(pointer)
    }
}

@Composable
private fun HdZeroOverlay(result: Snapshot, modifier: Modifier) {
    val context = LocalContext.current
    val font = remember(context) {
        val bitmap = context.assets.open("osd/BTFL_000.bmp").use { BitmapFactory.decodeStream(it) }
        val pixels = IntArray(bitmap.width * bitmap.height)
        bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
        for (i in pixels.indices) if (pixels[i] and 0xffffff == 0x7f7f7f) pixels[i] = 0
        Bitmap.createBitmap(pixels, bitmap.width, bitmap.height, Bitmap.Config.ARGB_8888).asImageBitmap()
    }
    Canvas(modifier) {
        if (result.cols <= 0 || result.rows <= 0) return@Canvas
        val scale = minOf(size.width / 1280, size.height / 720)
        val x0 = size.width / 2 + scale * if (result.cols == 50) -620 else -result.cols * 12
        val y0 = size.height / 2 + scale * if (result.rows == 18) -320 else -result.rows * 18
        for (row in 0 until result.rows) for (col in 0 until result.cols) {
            val code = result.cells[row * result.cols + col].toInt() and 511
            if (code == 0) continue
            val start = IntOffset(code % 16 * 24, code / 16 * 36)
            if (start.x + 24 > font.width || start.y + 36 > font.height) continue
            val left = (x0 + col * 24 * scale).roundToInt()
            val top = (y0 + row * 36 * scale).roundToInt()
            val right = (x0 + (col + 1) * 24 * scale).roundToInt()
            val bottom = (y0 + (row + 1) * 36 * scale).roundToInt()
            if (right <= left || bottom <= top) continue
            drawImage(font, srcOffset = start, srcSize = IntSize(24, 36),
                dstOffset = IntOffset(left, top), dstSize = IntSize(right - left, bottom - top))
        }
    }
}
