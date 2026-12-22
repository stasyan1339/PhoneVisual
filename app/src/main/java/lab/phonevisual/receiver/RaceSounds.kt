// SPDX-License-Identifier: GPL-2.0-only
package lab.phonevisual.receiver

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.Handler
import android.os.Looper
import kotlin.math.abs
import kotlin.math.pow
import kotlin.math.roundToInt

internal class RaceSounds {
    private val handler = Handler(Looper.getMainLooper())
    private val active = mutableSetOf<AudioTrack>()

    fun play(signal: Boolean) {
        val samples = if (signal) long else short
        val track = AudioTrack.Builder()
            .setAudioAttributes(AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_GAME)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build())
            .setAudioFormat(AudioFormat.Builder().setSampleRate(SAMPLE_RATE)
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
            .setTransferMode(AudioTrack.MODE_STATIC)
            .setBufferSizeInBytes(samples.size * Short.SIZE_BYTES)
            .build()
        try {
            check(track.write(samples, 0, samples.size) == samples.size)
            track.play()
            active += track
            handler.postDelayed({
                if (active.remove(track)) track.release()
            }, samples.size * 1000L / SAMPLE_RATE + 150)
        } catch (failure: Exception) {
            track.release()
            throw failure
        }
    }

    fun clear() {
        handler.removeCallbacksAndMessages(null)
        active.forEach { it.release() }
        active.clear()
    }

    private companion object {
        const val SAMPLE_RATE = 48_000
        // Same triangle waves and exponential gain envelope as the C3 panel.
        val short by lazy { samples(440, holdMs = 100, fadeMs = 1000) }
        val long by lazy { samples(880, holdMs = 700, fadeMs = 250) }

        fun samples(frequency: Int, holdMs: Int, fadeMs: Int): ShortArray {
            val hold = SAMPLE_RATE * holdMs / 1000
            val fade = SAMPLE_RATE * fadeMs / 1000
            return ShortArray(hold + fade) { index ->
                val phase = (index.toLong() * frequency % SAMPLE_RATE).toDouble() / SAMPLE_RATE
                val wave = 1 - 4 * abs((phase + .25) % 1 - .5)
                val gain = .00001.pow((index - hold).coerceAtLeast(0).toDouble() / fade)
                (wave * gain * Short.MAX_VALUE).roundToInt().toShort()
            }
        }
    }
}
