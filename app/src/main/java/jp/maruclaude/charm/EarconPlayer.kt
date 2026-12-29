package jp.maruclaude.charm

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import jp.nuits.muse.protocol.RealtimeVoiceCall
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.Executors
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * 通話の開始・準備完了・終了を知らせる短いチャイム。
 * echo-muse (MIT) の EarconPlayer を移植したもの。
 */
object EarconPlayer {
    private const val SAMPLE_RATE = RealtimeVoiceCall.SAMPLE_RATE

    private data class ToneSpec(
        val freqHz: Double,
        val durationMs: Int,
        val startOffsetMs: Int,
        val amplitude: Double,
        val decayRate: Double = 7.5,
    )

    private val executor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "maru-charm-earcon").apply { isDaemon = true }
    }

    private val wakeChimePcm: ByteArray by lazy {
        synthesize(
            totalDurationMs = 270,
            tones = listOf(
                ToneSpec(523.25, 115, 0, 0.56, 8.0),
                ToneSpec(783.99, 185, 85, 0.62, 7.0),
            ),
        )
    }
    private val readyChimePcm: ByteArray by lazy {
        synthesize(135, listOf(ToneSpec(1046.50, 130, 0, 0.44, 12.0)))
    }
    private val endChimePcm: ByteArray by lazy {
        synthesize(
            totalDurationMs = 250,
            tones = listOf(
                ToneSpec(783.99, 100, 0, 0.45, 9.0),
                ToneSpec(523.25, 165, 80, 0.48, 8.0),
            ),
        )
    }

    // 3.3: ローカル音声コマンドが効いたときの音 (通話のチャイムと区別する
    // 高めの2音)。オフラインで処理したことが耳でも分かるようにする。
    private val localDoneChimePcm: ByteArray by lazy {
        synthesize(
            totalDurationMs = 220,
            tones = listOf(
                ToneSpec(880.0, 100, 0, 0.5, 9.0),
                ToneSpec(1318.5, 140, 70, 0.55, 8.0),
            ),
        )
    }

    // 5.3: 撫で・引っ張りの喜び音 (短く高めの2音、控えめな音量)。
    private val petChimePcm: ByteArray by lazy {
        synthesize(
            totalDurationMs = 200,
            tones = listOf(
                ToneSpec(1318.5, 85, 0, 0.30, 10.0),
                ToneSpec(1760.0, 120, 65, 0.32, 9.0),
            ),
        )
    }

    fun playPetChime() = playPcmAsync(petChimePcm)
    fun playWakeChime() = playPcmAsync(wakeChimePcm)
    fun playReadyChime() = playPcmAsync(readyChimePcm)
    fun playEndChime() = playPcmAsync(endChimePcm)
    fun playLocalDoneChime() = playPcmAsync(localDoneChimePcm)

    private fun synthesize(totalDurationMs: Int, tones: List<ToneSpec>): ByteArray {
        val totalSamples = (SAMPLE_RATE * totalDurationMs) / 1000
        val mix = DoubleArray(totalSamples)
        for (tone in tones) {
            val startIdx = (SAMPLE_RATE * tone.startOffsetMs) / 1000
            val lenSamples = (SAMPLE_RATE * tone.durationMs) / 1000
            val attackSamples = ((SAMPLE_RATE * 8) / 1000).coerceAtLeast(1)
            val releaseSamples = ((SAMPLE_RATE * 18) / 1000).coerceAtLeast(1)
            for (i in 0 until lenSamples) {
                val outIdx = startIdx + i
                if (outIdx >= totalSamples) break
                val t = i.toDouble() / SAMPLE_RATE
                val attack = if (i < attackSamples) 0.5 * (1.0 - cos(PI * i / attackSamples)) else 1.0
                val rem = lenSamples - 1 - i
                val release = if (rem < releaseSamples) 0.5 * (1.0 - cos(PI * rem / releaseSamples)) else 1.0
                val env = attack * release * exp(-tone.decayRate * t)
                val wave = 0.82 * sin(2.0 * PI * tone.freqHz * t) +
                    0.18 * sin(2.0 * PI * (tone.freqHz * 2.0) * t)
                mix[outIdx] += tone.amplitude * env * wave
            }
        }
        val bytes = ByteArray(totalSamples * 2)
        val bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until totalSamples) {
            bb.putShort((mix[i].coerceIn(-0.95, 0.95) * 32767.0).roundToInt().toShort())
        }
        return bytes
    }

    private fun playPcmAsync(pcm: ByteArray) {
        executor.execute {
            var track: AudioTrack? = null
            try {
                track = AudioTrack.Builder()
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_ASSISTANT)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                            .build()
                    )
                    .setAudioFormat(
                        AudioFormat.Builder()
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setSampleRate(SAMPLE_RATE)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                            .build()
                    )
                    .setBufferSizeInBytes(pcm.size)
                    .setTransferMode(AudioTrack.MODE_STATIC)
                    .build()
                track.write(pcm, 0, pcm.size)
                track.play()
                Thread.sleep((pcm.size / 2L) * 1000L / SAMPLE_RATE + 90L)
            } catch (_: Exception) {
            } finally {
                runCatching { track?.stop() }
                runCatching { track?.release() }
            }
        }
    }
}
