// SPDX-License-Identifier: GPL-2.0-only
package lab.phonevisual.receiver

import android.content.ContentValues
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.media.MediaCodec
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.provider.MediaStore
import android.view.View
import java.net.HttpURLConnection
import java.net.URL
import java.nio.ByteBuffer
import java.util.Locale
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import lab.phonevisual.EncodedVideoSink
import org.json.JSONObject

internal data class RacePilot(val slot: Int, val name: String, val freq: Int, val band: Int, val laps: List<Int>, val gateAge: Double) {
    val label get() = name.ifBlank { "Пилот ${slot + 1}" }
    val digital get() = band >= 14
}

private data class RaceSample(val id: Int, val state: Int, val format: Int, val limit: Int,
    val duration: Int, val elapsed: Int, val waiting: Boolean, val sampledAt: Long, val pilots: List<RacePilot>,
    val countdown: Int = 0)

internal data class RaceHud(val pilot: String, val clock: String, val metrics: String, val format: String, val leader: String)

internal data class RaceSettings(val format: Int, val durationMs: Int, val laps: Int, val minimumMs: Int) {
    val timed get() = format == 1 || format == 4
    companion object {
        fun read(config: JSONObject): RaceSettings {
            val laps = config.getInt("limit")
            return RaceSettings(config.optInt("formatMode").takeIf { it in 1..4 } ?: if (laps > 0) 3 else 1,
                config.getInt("duration"), laps, config.getInt("minimum"))
        }
    }
}

internal fun raceSeconds(ms: Int) = if (ms > 0) String.format(Locale.US, "%.3f с", ms / 1000.0) else "—"

internal class RaceCanvas {
    private val ink = Paint(Paint.ANTI_ALIAS_FLAG).apply { typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL) }
    private val panel = Paint().apply { color = 0xee10191f.toInt() }

    fun draw(canvas: Canvas, width: Float, height: Float, hud: RaceHud) {
        val scale = width / 640f
        val green = 0xffb1f5ea.toInt()
        val row = 23 * scale
        val bottom = height - row
        canvas.drawRect(0f, bottom, width, height, panel)
        ink.color = green
        canvas.drawRect(0f, bottom, width, bottom + scale, ink)
        ink.textSize = 13 * scale
        val raceLine = listOf(hud.pilot, hud.clock, hud.metrics, hud.format, hud.leader).joinToString("  ·  ")
        val available = width - 16 * scale
        ink.textSize *= minOf(1f, available / ink.measureText(raceLine).coerceAtLeast(1f))
        canvas.drawText(raceLine, (width - ink.measureText(raceLine)) / 2,
            bottom + row / 2 - (ink.ascent() + ink.descent()) / 2, ink)
    }
}

internal class RaceOverlayView(context: Context) : View(context) {
    private val painter = RaceCanvas()
    var race: RaceHud? = null
    override fun onDraw(canvas: Canvas) {
        val hud = race ?: return
        val w = minOf(width.toFloat(), height * 16f / 9f)
        val h = w * 9f / 16f
        canvas.save()
        canvas.translate((width - w) / 2, (height - h) / 2)
        painter.draw(canvas, w, h, hud)
        canvas.restore()
    }
}

internal class RaceVideoBuffer : EncodedVideoSink {
    internal data class Sample(val pts: Long, val flags: Int, val bytes: ByteArray)
    internal data class Clip(val format: MediaFormat, val samples: List<Sample>)
    private val frames = ArrayDeque<Sample>()
    private var size = 0L
    private var codecFormat: MediaFormat? = null

    @Synchronized fun reset() { frames.clear(); size = 0; codecFormat = null }
    @Synchronized override fun format(format: MediaFormat) { codecFormat = format }
    @Synchronized override fun sample(data: ByteBuffer, info: MediaCodec.BufferInfo) {
        val bytes = ByteArray(info.size).also(data::get)
        frames.addLast(Sample(info.presentationTimeUs, info.flags, bytes))
        size += bytes.size
        while (frames.size > 1 && (size > 96L * 1024 * 1024 || frames.first().pts < info.presentationTimeUs - 120_000_000L)) {
            size -= frames.removeFirst().bytes.size
        }
    }

    @Synchronized fun cut(startMs: Long, endMs: Long): Clip? {
        val format = codecFormat ?: return null
        val all = frames.filter { it.pts in startMs * 1000..endMs * 1000 }
        val count = all.indexOfFirst { it.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0 }
        if (count < 0) return null
        val chosen = all.drop(count)
        if (chosen.size < 2 || chosen.first().pts / 1000 - startMs > 500 || endMs - chosen.last().pts / 1000 > 500) return null
        return Clip(format, chosen)
    }
}

internal class Zasechka(private val context: Context, private val tune: (RacePilot) -> Unit, private val changed: () -> Unit) {
    private data class Best(val first: Int, val last: Int, val sum: Int, val from: Long, val to: Long)
    private data class Capture(val race: Int, val result: Best, val name: String)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    val video = RaceVideoBuffer()
    var armed = false
        private set
    var manual = false
        private set
    private var manualStart = 0L
    private var manualJob: Job? = null
    var connected = false
        private set
    var count = 1
        private set
    var pilots = emptyList<RacePilot>()
        private set
    var slot: Int? = null
        private set
    var status = "Подключитесь к Wi‑Fi засечки."
        private set
    var report = ""
        private set
    var savedFile: Uri? = null
        private set
    @Volatile var hud: RaceHud? = null
        private set
    private var poll: Job? = null
    private var control: Job? = null
    private val requests = Mutex()
    private var reachable = false
    var raceSettings: RaceSettings? = null
        private set
    val canConfigure get() = reachable && control?.isActive != true && latest?.state != 1 && raceSettings != null
    private val preferences = context.getSharedPreferences("zasechka", Context.MODE_PRIVATE)
    var soundEnabled = preferences.getBoolean("race_sound", true)
        private set
    private val sounds = RaceSounds()
    fun setSound(enabled: Boolean) {
        soundEnabled = enabled
        preferences.edit().putBoolean("race_sound", enabled).apply()
        if (!enabled) sounds.clear()
        changed()
    }
    var commandMessage = ""
        private set
    val canStart get() = reachable && control?.isActive != true && latest?.state != 1 && pilots.isNotEmpty()
    val canStop get() = reachable && control?.isActive != true && latest?.state == 1
    val raceStatus get() = latest?.takeIf { reachable }?.let {
        when {
            it.waiting -> "Ожидание старта"
            it.state == 1 -> "Гонка идёт"
            it.state == 2 -> "Финиш"
            else -> "Готово к старту"
        }
    }.orEmpty()
    private var latest: RaceSample? = null
    private var raceKey: String? = null
    private var seen = 0
    private var best: Best? = null
    private var capture: Capture? = null
    private var clip: RaceVideoBuffer.Clip? = null
    private var preparing: Job? = null
    private var finalized = false
    private var validVideo = false
    val seriesAllowed get() = latest?.format == 1

    fun connect() {
        if (connected) { disconnect(); return }
        connected = true
        status = "Подключаемся к засечке…"
        changed()
        poll = scope.launch {
            while (isActive) {
                try {
                    requests.withLock {
                        if (raceSettings == null) raceSettings = withContext(Dispatchers.IO) { readRaceSettings() }
                        apply(withContext(Dispatchers.IO) { read() })
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    hud = null
                    reachable = false
                    validVideo = false
                    status = "Засечка недоступна. Проверьте Wi‑Fi и дев‑прошивку C3."
                    changed()
                }
                delay(400)
            }
        }
    }
    fun disconnect() {
        connected = false
        sounds.clear()
        manual = false
        manualJob?.cancel()
        poll?.cancel()
        control?.cancel()
        control = null
        reachable = false
        raceSettings = null
        commandMessage = ""
        preparing?.cancel()
        latest = null
        hud = null
        validVideo = false
        pilots = emptyList()
        slot = null
        raceKey = null
        best = null
        capture = null
        clip = null
        status = "Подключитесь к Wi‑Fi засечки."
        changed()
    }
    fun close() {
        scope.cancel()
        sounds.clear()
    }

    fun select(value: Int) {
        if (slot == value) return
        slot = value
        raceKey = null
        latest?.let(::apply)
    }
    fun setArmed(value: Boolean) {
        armed = value
        if (!value) {
            preparing?.cancel()
            clip = null
            capture = null
        } else raceKey = null
        changed()
    }
    fun changeCount(value: Int) {
        count = value.coerceIn(1, 10)
        raceKey = null
        latest?.let(::apply)
    }
    fun toggleManual() {
        if (!manual) {
            if (!validVideo) return
            manualStart = System.nanoTime() / 1_000_000
            manual = true
            report = "Ручной DVR записывается."
            changed()
            return
        }
        if (manualJob?.isActive == true) return
        val end = System.nanoTime() / 1_000_000
        manualJob = scope.launch {
            delay(220)
            val start = manualStart
            val selected = withContext(Dispatchers.Default) { video.cut(start, end) }
            manual = false
            if (selected == null) {
                report = "Ручной DVR не сохранён: в буфере нет полного видео."
                changed()
            } else {
                save("PhoneVisual-DVR-${System.currentTimeMillis()}.mp4", selected)
            }
        }
    }

    private fun save(name: String, selected: RaceVideoBuffer.Clip, job: Capture? = null) {
        scope.launch {
            val published = withContext(Dispatchers.IO) { runCatching { publish(name, selected) } }
            if (job == null || capture == job) {
                savedFile = published.getOrNull()
                val frames = selected.samples
                val rate = (frames.size - 1) * 1_000_000.0 / (frames.last().pts - frames.first().pts).coerceAtLeast(1)
                val fps = String.format(Locale.US, "%.1f кадр/с", rate)
                report += if (savedFile != null) "\nСохранено в Movies/PhoneVisual · $fps\n$name"
                else "\nНе удалось сохранить DVR: ${published.exceptionOrNull()?.message}"
                changed()
            }
        }
    }

    fun allowRecording(signal: FlightStatus?): Boolean {
        if (!connected || signal == null) return false
        val running = latest?.let { it.state == 1 && !it.waiting } == true
        val finishingClip = latest?.state == 2 && preparing?.isActive == true
        return (manual || armed && (running || finishingClip)) &&
            pilots.any { it.slot == slot && it.freq == signal.mhz && it.digital == signal.digital }
    }

    fun raceCommand(start: Boolean) {
        if (!(if (start) canStart else canStop)) return
        runCommand(if (start) "Запускаем гонку…" else "Останавливаем гонку…") {
            val payload = JSONObject().put("action", if (start) "start" else "stop")
            if (start) payload.put("date", System.currentTimeMillis() / 1000)
            withContext(Dispatchers.IO) { post("/api/race", payload) }
            if (start) "Команда старта принята." else "Гонка остановлена."
        }
    }

    fun changeRaceSettings(format: Int, durationMs: Int, laps: Int) {
        if (!canConfigure) return
        if (format !in 1..4 || durationMs !in 1000..3600000 || (format in 2..3 && laps !in 1..128)) {
            commandMessage = "Укажите время от 1 секунды до 60 минут и от 1 до 128 кругов для режима по кругам."
            changed()
            return
        }
        runCommand("Сохраняем настройки гонки…") {
            raceSettings = withContext(Dispatchers.IO) {
                val config = readConfig()
                if (durationMs < config.getInt("minimum")) throw RaceCommandRejected("below-minimum")
                val limit = if (format in 2..3) laps else 0
                if (RaceSettings.read(config).let { it.format == format && it.durationMs == durationMs && it.laps == limit }) {
                    RaceSettings.read(config)
                } else {
                    config.put("formatMode", format).put("duration", durationMs).put("limit", limit)
                    RaceSettings.read(post("/api/config", config))
                }
            }
            "Настройки сохранены на C3."
        }
    }

    private fun runCommand(message: String, task: suspend () -> String) {
        commandMessage = message
        val request = scope.launch(start = CoroutineStart.LAZY) {
            try {
                requests.withLock {
                    commandMessage = task()
                    apply(withContext(Dispatchers.IO) { read() })
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: RaceCommandRejected) {
                commandMessage = when (error.reason) {
                    "busy" -> "C3 занята гонкой, калибровкой или записью результата."
                    "receiver" -> "C5 ещё не передаёт данные по каналам пилотов."
                    "no-pilots" -> "В настройках засечки нет активных пилотов."
                    "below-minimum" -> "Длительность меньше минимального времени круга в настройках C3."
                    "invalid-settings" -> "C3 отклонила параметры гонки."
                    else -> "Засечка отклонила команду."
                }
            } catch (_: Exception) {
                reachable = false
                commandMessage = "Не удалось подтвердить команду. Проверяем состояние засечки."
            } finally {
                if (control === coroutineContext[Job]) {
                    control = null
                    changed()
                }
            }
        }
        control = request
        request.start()
        changed()
    }

    private class RaceCommandRejected(val reason: String) : Exception()

    private fun post(path: String, payload: JSONObject): JSONObject {
        val data = payload.toString().toByteArray(Charsets.UTF_8)
        val request = connection(path)
        request.requestMethod = "POST"
        request.doOutput = true
        request.setRequestProperty("Content-Type", "application/json")
        request.setFixedLengthStreamingMode(data.size)
        try {
            request.outputStream.use { it.write(data) }
            val code = request.responseCode
            if (code == 400) {
                val reason = request.errorStream?.bufferedReader()?.use { it.readLine() }.orEmpty()
                throw RaceCommandRejected(reason.trim())
            }
            check(code == 200)
            return request.inputStream.bufferedReader().use { JSONObject(it.readText()) }
        } finally { request.disconnect() }
    }

    private fun readConfig(): JSONObject {
        return readJson("/api/config")
    }

    private fun readJson(path: String): JSONObject {
        val request = connection(path)
        try {
            check(request.responseCode == 200)
            return request.inputStream.bufferedReader().use { JSONObject(it.readText()) }
        } finally { request.disconnect() }
    }

    private fun readRaceSettings() = RaceSettings.read(readConfig())

    private fun connection(path: String): HttpURLConnection {
        val address = URL("http://192.168.4.1$path")
        val manager = context.getSystemService(ConnectivityManager::class.java)
        @Suppress("DEPRECATION")
        val wifi = manager?.allNetworks?.firstOrNull {
            manager.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
        }
        return ((wifi?.openConnection(address) ?: address.openConnection()) as HttpURLConnection).apply {
            connectTimeout = 1700
            readTimeout = 1700
            instanceFollowRedirects = false
        }
    }

    private fun read(): RaceSample {
        val request = connection("/api/picture")
        request.setRequestProperty("Origin", "https://pvisual.fpvs.workers.dev")
        try {
            val sent = System.nanoTime()
            check(request.responseCode == 200)
            val midpoint = (sent + (System.nanoTime() - sent) / 2) / 1_000_000
            val obj = request.inputStream.bufferedReader().use { JSONObject(it.readText()) }
            val list = obj.getJSONArray("pilots")
            val lanes = (0 until list.length()).map { index ->
                val row = list.getJSONObject(index)
                val laps = row.getJSONArray("laps")
                RacePilot(row.getInt("slot"), row.optString("name"), row.getInt("freq"), row.optInt("band"),
                    List(laps.length()) { laps.getInt(it) }, row.optDouble("gateAge"))
            }
            val id = obj.getInt("id")
            val waiting = obj.optBoolean("waiting")
            val countdown = if (waiting && soundEnabled) runCatching {
                readJson("/api/live").takeIf { it.getInt("id") == id && it.optBoolean("waitingForStart") }
                    ?.optInt("countdown") ?: 0
            }.getOrDefault(0) else 0
            return RaceSample(id, obj.getInt("state"), obj.getInt("format"), obj.getInt("limit"),
                obj.getInt("duration"), obj.getInt("elapsed"), waiting, midpoint, lanes, countdown)
        } finally { request.disconnect() }
    }

    private fun apply(sample: RaceSample) {
        val previous = latest
        if (reachable && soundEnabled && previous != null) {
            val started = sample.state == 1 && !sample.waiting &&
                (previous.id != sample.id || previous.state != 1 || previous.waiting)
            val ended = sample.state == 2 && previous.id == sample.id && previous.state == 1
            val startTick = sample.waiting && sample.countdown in 1..3 &&
                (previous.id != sample.id || previous.countdown != sample.countdown)
            val endTick = sample.state == 1 && !sample.waiting && sample.format in listOf(1, 4) &&
                remainingSeconds(sample) in 1..3 && remainingSeconds(previous) != remainingSeconds(sample)
            if (started || ended || startTick || endTick) runCatching {
                sounds.play(signal = started || ended)
            }
        }
        reachable = true
        latest = sample
        pilots = sample.pilots
        val pilot = pilots.firstOrNull { it.slot == slot } ?: pilots.firstOrNull()
        slot = pilot?.slot
        status = "Засечка подключена"
        validVideo = pilot != null
        if (pilot == null) {
            hud = null
            changed()
            return
        }
        tune(pilot)
        hud = makeHud(sample, pilot)
        val length = if (seriesAllowed) count else 1
        val key = "${sample.id}:${pilot.slot}:${pilot.freq}:${pilot.band}:$length"
        if (raceKey != key) {
            preparing?.cancel()
            raceKey = key
            report = ""
            savedFile = null
            seen = pilot.laps.size
            best = series(pilot, length, 0, 0, Int.MAX_VALUE)
            capture = null
            clip = null
            finalized = false
        } else if (armed && pilot.laps.size > seen && pilot.gateAge.isFinite()) {
            val result = series(pilot, length, seen, sample.sampledAt - pilot.gateAge.toLong(), best?.sum ?: Int.MAX_VALUE)
            seen = pilot.laps.size
            if (result != null) {
                best = result
                val prefix = pilot.label.replace(Regex("""[<>:"/\\|?*\p{Cc}]"""), "_").take(50)
                val span = if (result.first == result.last) "L${result.last + 1}" else "L${result.first + 1}-${result.last + 1}"
                val job = Capture(sample.id, result, "${prefix}_${pilot.freq}MHz_${span}_${System.currentTimeMillis()}.mp4")
                capture = job
                clip = null
                val numbers = (result.first..result.last).joinToString(" · ") { "Круг ${it + 1}: ${raceSeconds(pilot.laps[it])}" }
                report = "$numbers\nСумма: ${raceSeconds(result.sum)}\n${job.name}"
                preparing?.cancel()
                preparing = scope.launch {
                    delay(240)
                    if (capture != job) return@launch
                    val selected = withContext(Dispatchers.Default) { video.cut(result.from, result.to) }
                    if (capture != job) return@launch
                    clip = selected
                    if (latest?.state == 2) finish() else changed()
                }
            }
        }
        if (sample.state == 2 && preparing?.isActive != true) finish()
        changed()
    }

    private fun remainingSeconds(sample: RaceSample) = ((sample.duration - sample.elapsed).coerceAtLeast(0) + 999) / 1000

    private fun finish() {
        if (finalized) return
        finalized = true
        val job = capture
        val selected = clip
        if (!armed || job == null || selected == null) {
            val reason = when {
                !armed -> "авто-DVR выключено"
                !pilots.firstOrNull { it.slot == slot }?.gateAge.let { it != null && it.isFinite() } && best != null -> "обновите дев-прошивку C3"
                best == null -> "недостаточно кругов"
                else -> "нет полного видео между воротами"
            }
            report = listOf(report, "Клип не создан: $reason.").filter(String::isNotBlank).joinToString("\n")
            changed()
            return
        }
        clip = null
        save(job.name, selected, job)
    }

    private fun series(pilot: RacePilot, length: Int, seen: Int, finish: Long, best: Int): Best? {
        var end = finish
        var fastest = best
        var result: Best? = null
        for (last in pilot.laps.lastIndex downTo maxOf(seen, length - 1)) {
            val first = last - length + 1
            val sum = pilot.laps.subList(first, last + 1).sum()
            if (sum < fastest) { fastest = sum; result = Best(first, last, sum, end - sum, end) }
            end -= pilot.laps[last]
        }
        return result
    }

    private fun makeHud(race: RaceSample, pilot: RacePilot): RaceHud {
        val timed = race.format == 1 || race.format == 4
        val lapMode = race.format == 2 || race.format == 4
        val ready = race.pilots.filter { it.laps.isNotEmpty() && (timed || it.laps.size >= race.limit) }
        fun score(lane: RacePilot) = if (lapMode) lane.laps.minOrNull() ?: 0 else lane.laps.sum()
        val leader = ready.minWithOrNull(compareBy<RacePilot> { if (race.format == 1) -it.laps.size else 0 }.thenBy(::score))
        val format = when (race.format) {
            2 -> "Лучший круг · ${race.limit} кр."
            3 -> "Сумма времени · ${race.limit} кр."
            4 -> "Лучший круг · ${clock(race.duration)}"
            else -> "Больше кругов · ${clock(race.duration)}"
        }
        val time = when {
            race.state == 2 -> "Финиш"
            race.state == 0 || race.waiting -> "До старта"
            timed -> clock(race.duration - race.elapsed)
            else -> clock(race.elapsed)
        }
        val metric = if (race.format == 3) "Сумма ${raceSeconds(pilot.laps.sum())}" else "Круги ${pilot.laps.size}"
        val leaderText = leader?.let {
            "Лидер · ${it.label} · " + (if (race.format == 1) "${it.laps.size} кр. · " else "") + raceSeconds(score(it))
        } ?: "Пока без результата"
        return RaceHud("${pilot.label} · ${pilot.freq} МГц", time,
            "$metric · Последний ${raceSeconds(pilot.laps.lastOrNull() ?: 0)} · Лучший ${raceSeconds(pilot.laps.minOrNull() ?: 0)}",
            format, leaderText)
    }

    private fun clock(ms: Int): String {
        val seconds = (ms.coerceAtLeast(0) + 999) / 1000
        return String.format(Locale.US, "%d:%02d", seconds / 60, seconds % 60)
    }

    private fun publish(name: String, clip: RaceVideoBuffer.Clip): Uri {
        val resolver = context.contentResolver
        val uri = checkNotNull(resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, name)
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            put(MediaStore.Video.Media.RELATIVE_PATH, "Movies/PhoneVisual")
            put(MediaStore.Video.Media.IS_PENDING, 1)
        }))
        try {
            checkNotNull(resolver.openFileDescriptor(uri, "rw")).use { descriptor ->
                val muxer = MediaMuxer(descriptor.fileDescriptor, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
                try {
                    val track = muxer.addTrack(clip.format)
                    muxer.start()
                    val first = clip.samples.first().pts
                    for (sample in clip.samples) {
                        val info = MediaCodec.BufferInfo().apply { set(0, sample.bytes.size, sample.pts - first, sample.flags) }
                        muxer.writeSampleData(track, ByteBuffer.wrap(sample.bytes), info)
                    }
                    muxer.stop()
                } finally { muxer.release() }
            }
            check(resolver.update(uri, ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) }, null, null) == 1)
            return uri
        } catch (error: Exception) {
            resolver.delete(uri, null, null)
            throw error
        }
    }
}
