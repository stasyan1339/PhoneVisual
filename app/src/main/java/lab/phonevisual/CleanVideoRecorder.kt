package lab.phonevisual

import android.content.ContentValues
import android.content.Context
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.media.MediaMuxer
import android.os.Environment
import android.os.SystemClock
import android.provider.MediaStore
import java.io.File

internal enum class LabVideoFormat(val width: Int, val height: Int, val fps: Int) {
    PAL(768, 576, 25),
    NTSC(640, 480, 30)
}

internal interface EncodedVideoSink {
    fun format(format: MediaFormat)
    fun sample(data: java.nio.ByteBuffer, info: MediaCodec.BufferInfo)
}

internal class CleanVideoRecorder(
    private val context: Context,
    private val width: Int,
    private val height: Int,
    private val fps: Int,
    private val colorVideo: Boolean = false,
    private val surfaceInput: Boolean = false,
    private val encoded: EncodedVideoSink? = null
) : AutoCloseable {
    constructor(context: Context, layout: LabVideoFormat, fps: Int) :
        this(context, layout.width, layout.height, fps)

    private external fun convertYuv(pixels: IntArray, output: ByteArray, width: Int, height: Int, planar: Boolean)
    var inputSurface: android.view.Surface? = null
        private set
    private var planar = false
    private var surfaceFrames = 0
    private val mime = MediaFormat.MIMETYPE_VIDEO_AVC
    private val lumaSize = width * height
    private val frame = ByteArray(lumaSize * 3 / 2) { 128.toByte() }
    private val info = MediaCodec.BufferInfo()
    private val file = File.createTempFile("phonevisual-", ".mp4", context.cacheDir)
    private lateinit var codec: MediaCodec
    private lateinit var muxer: MediaMuxer
    private var track = -1
    private var firstFrameNs = 0L
    private var lastTimestampUs = -1L
    private var samples = 0
    private var closed = false

    init {
        try {
            // The monochrome source uses neutral chroma, so the same bytes fit both YUV420 layouts.
            val supported = if (surfaceInput) listOf(MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                else listOf(MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Planar,
                MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420SemiPlanar)
            val encoders = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
                .filter { it.isEncoder && mime in it.supportedTypes }
            val candidates = encoders.mapNotNull { encoder ->
                val caps = encoder.getCapabilitiesForType(mime)
                val color = supported.firstOrNull { it in caps.colorFormats } ?: return@mapNotNull null
                val rate = caps.videoCapabilities.bitrateRange.clamp(if (encoded != null) 6_000_000 else if (colorVideo) 24_000_000 else 12_000_000)
                val format = MediaFormat.createVideoFormat(mime, width, height).apply {
                    setInteger(MediaFormat.KEY_COLOR_FORMAT, color)
                    setInteger(MediaFormat.KEY_BIT_RATE, rate)
                    setInteger(MediaFormat.KEY_FRAME_RATE, fps)
                    setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, if (encoded == null) 2 else 0)
                    if (encoded != null) setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
                    setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED)
                    if (caps.encoderCapabilities.isBitrateModeSupported(MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR))
                        setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR)
                }
                val high = caps.profileLevels.any { it.profile == MediaCodecInfo.CodecProfileLevel.AVCProfileHigh }
                if (high) {
                    format.setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.AVCProfileHigh)
                    if (!caps.isFormatSupported(format)) format.removeKey(MediaFormat.KEY_PROFILE)
                }
                if (caps.isFormatSupported(format)) Triple(encoder.name, format, rate) else null
            }.sortedWith(compareByDescending<Triple<String, MediaFormat, Int>> { candidate ->
                encoders.first { it.name == candidate.first }.isHardwareAccelerated
            }.thenByDescending { it.third }
                .thenByDescending { it.second.containsKey(MediaFormat.KEY_PROFILE) })
            check(candidates.isNotEmpty()) { "No compatible H.264 encoder" }
            var lastFailure: Exception? = null
            for ((name, format) in candidates) {
                val candidate = MediaCodec.createByCodecName(name)
                try {
                    candidate.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                    if (surfaceInput) inputSurface = candidate.createInputSurface()
                    candidate.start()
                    planar = format.getInteger(MediaFormat.KEY_COLOR_FORMAT) == supported.first()
                    codec = candidate
                    break
                } catch (failure: Exception) {
                    inputSurface?.release()
                    inputSurface = null
                    runCatching { candidate.release() }
                    lastFailure = failure
                }
            }
            check(::codec.isInitialized) { "H.264 encoder: ${lastFailure?.message}" }
            if (encoded == null) muxer = MediaMuxer(file.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        } catch (failure: Exception) {
            close()
            throw failure
        }
    }

    fun write(pixels: IntArray, capturedNs: Long) {
        require(pixels.size == lumaSize)
        if (colorVideo) convertYuv(pixels, frame, width, height, planar)
        else for (i in pixels.indices) frame[i] = (16 + (pixels[i] and 255) * 219 / 255).toByte()
        val index = inputIndex()
        val input = checkNotNull(codec.getInputBuffer(index))
        input.clear()
        input.put(frame)
        if (lastTimestampUs < 0) firstFrameNs = capturedNs
        val timestamp = maxOf(lastTimestampUs + 1, (capturedNs - firstFrameNs) / 1000)
        codec.queueInputBuffer(index, 0, frame.size, timestamp, 0)
        lastTimestampUs = timestamp
        drain(0)
    }

    fun surfaceFrameSubmitted() {
        check(surfaceInput)
        surfaceFrames++
        drain(0)
    }

    fun finish(): String? {
        try {
            if (surfaceInput) {
                if (surfaceFrames == 0) return null
                codec.signalEndOfInputStream()
            } else {
                if (lastTimestampUs < 0) return null
            codec.queueInputBuffer(inputIndex(), 0, 0, lastTimestampUs + 1_000_000L / fps,
                MediaCodec.BUFFER_FLAG_END_OF_STREAM)
            }
            val deadline = SystemClock.elapsedRealtime() + 3000
            while (!drain(10_000)) check(SystemClock.elapsedRealtime() < deadline) { "Кодировщик не завершил MP4" }
            check(samples > 0) { "Кодировщик не вернул кадров" }
            if (encoded != null) return null
            muxer.stop()
            track = -1
            return publish()
        } finally {
            close()
        }
    }

    private fun inputIndex(): Int {
        val deadline = SystemClock.elapsedRealtime() + 2000
        while (SystemClock.elapsedRealtime() < deadline) {
            drain(0)
            val index = codec.dequeueInputBuffer(10_000)
            if (index >= 0) return index
        }
        error("Нет входного буфера H.264")
    }

    private fun drain(waitUs: Long): Boolean {
        while (true) {
            when (val index = codec.dequeueOutputBuffer(info, waitUs)) {
                MediaCodec.INFO_TRY_AGAIN_LATER -> return false
                MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    if (encoded != null) encoded.format(codec.outputFormat)
                    else {
                        check(track == -1)
                        track = muxer.addTrack(codec.outputFormat)
                        muxer.start()
                    }
                }
                else -> if (index >= 0) {
                    val flags = info.flags
                    try {
                        if (info.size > 0 && flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                            check(encoded != null || track >= 0)
                            val output = checkNotNull(codec.getOutputBuffer(index))
                            output.position(info.offset)
                            output.limit(info.offset + info.size)
                            if (encoded != null) encoded.sample(output, info)
                            else muxer.writeSampleData(track, output, info)
                            samples++
                        }
                    } finally {
                        codec.releaseOutputBuffer(index, false)
                    }
                    if (flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) return true
                }
            }
        }
    }

    private fun publish(): String {
        val name = "PhoneVisual-${System.currentTimeMillis()}.mp4"
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, name)
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            put(MediaStore.Video.Media.RELATIVE_PATH, "${Environment.DIRECTORY_MOVIES}/PhoneVisual")
            put(MediaStore.Video.Media.IS_PENDING, 1)
        }
        val uri = checkNotNull(resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values))
        try {
            checkNotNull(resolver.openOutputStream(uri)).use { output ->
                file.inputStream().use { it.copyTo(output) }
            }
            val ready = ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) }
            check(resolver.update(uri, ready, null, null) == 1)
            return name
        } catch (failure: Exception) {
            resolver.delete(uri, null, null)
            throw failure
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        inputSurface?.release()
        inputSurface = null
        if (::codec.isInitialized) runCatching { codec.release() }
        if (::muxer.isInitialized) runCatching { muxer.release() }
        file.delete()
    }
}
