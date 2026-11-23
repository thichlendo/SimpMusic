package com.maxrave.media3.audio

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.util.UnstableApi
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.roundToInt

/**
 * Media3 [AudioProcessor] for real-time Karaoke vocal reduction on PCM 16-bit Stereo streams.
 *
 * Uses a 1st-order 150 Hz low-pass filter to preserve kick/bass (`lowL`/`lowR`), cancels center
 * vocals on the high-pass band via OOPS (`side = (highL - highR) * 0.5f`), and blends smoothly
 * with the original stereo signal via [vocalReduction] (`0f..1f`).
 */
@UnstableApi
class KaraokeAudioProcessor(
    private val vocalReductionProvider: (() -> Float)? = null,
) : BaseAudioProcessor() {
    @Volatile
    var vocalReduction: Float = 0.0f

    private var lpfAlpha = 0f
    private var lowL = 0f
    private var lowR = 0f
    private var wasActive = false

    override fun onConfigure(inputAudioFormat: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat {
        if (inputAudioFormat.encoding != C.ENCODING_PCM_16BIT ||
            inputAudioFormat.channelCount != 2 ||
            inputAudioFormat.sampleRate <= 0
        ) {
            return AudioProcessor.AudioFormat.NOT_SET
        }
        lpfAlpha = (1.0 - exp(-2.0 * PI * CUTOFF_HZ / inputAudioFormat.sampleRate)).toFloat().coerceIn(0f, 1f)
        lowL = 0f
        lowR = 0f
        return inputAudioFormat
    }

    // Never override isActive(): BaseAudioProcessor keeps this processor active for PCM 16-bit
    // Stereo across the entire playback session so toggling Karaoke mid-track causes zero glitches.

    override fun onFlush() {
        lowL = 0f
        lowR = 0f
    }

    override fun onReset() {
        lowL = 0f
        lowR = 0f
        lpfAlpha = 0f
        wasActive = false
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        val remaining = inputBuffer.remaining()
        if (remaining == 0) return

        val output = replaceOutputBuffer(remaining)
        val raw = vocalReductionProvider?.invoke() ?: vocalReduction
        val reduction = if (raw.isNaN()) 0f else raw.coerceIn(0f, 1f)
        if (reduction <= 0f) {
            if (wasActive) {
                lowL = 0f
                lowR = 0f
                wasActive = false
            }
            output.put(inputBuffer)
            output.flip()
            return
        }

        wasActive = true
        val alpha = lpfAlpha
        val dry = 1f - reduction

        inputBuffer.order(ByteOrder.nativeOrder())
        while (inputBuffer.remaining() >= STEREO_PCM16_FRAME_BYTES) {
            val l = inputBuffer.short.toFloat()
            val r = inputBuffer.short.toFloat()

            lowL += alpha * (l - lowL)
            lowR += alpha * (r - lowR)

            val highL = l - lowL
            val highR = r - lowR
            val side = (highL - highR) * 0.5f

            val karaokeL = lowL + side
            val karaokeR = lowR - side

            val outL = (l * dry + karaokeL * reduction).coerceIn(PCM16_MIN, PCM16_MAX).roundToInt().toShort()
            val outR = (r * dry + karaokeR * reduction).coerceIn(PCM16_MIN, PCM16_MAX).roundToInt().toShort()

            output.putShort(outL)
            output.putShort(outR)
        }
        while (inputBuffer.hasRemaining()) {
            output.put(inputBuffer.get())
        }
        output.flip()
    }

    private companion object {
        const val CUTOFF_HZ = 150.0
        const val PCM16_MIN = -32_768f
        const val PCM16_MAX = 32_767f
        const val STEREO_PCM16_FRAME_BYTES = 4
    }
}
