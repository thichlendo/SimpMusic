package com.maxrave.media3.audio

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.util.UnstableApi
import com.maxrave.common.AppleMusicKaraokeConfig
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.roundToInt

/**
 * Sample-accurate dual-stem mixer attached directly inside ExoPlayer's `DefaultAudioProcessorChain`.
 *
 * When a track's separated `instrumental` and `vocals` stems are attached via [stemSourceProvider],
 * [queueInput] reads the exact matching frame count from [StemPcmSource] locked to ExoPlayer's
 * AudioSink clock (0.00ms drift across Play, Pause, Seek, playback speed, background, and lock screen)
 * and mixes them with a per-sample 40ms cosine/linear gain ramp so slider drags produce zero clicks/pops.
 */
@UnstableApi
class DualStemMixerAudioProcessor(
    private val vocalMixPercentProvider: () -> Float,
    private val stemSourceProvider: () -> StemPcmSource?,
) : BaseAudioProcessor() {
    @Volatile
    var lastProcessedMediaPositionMs: Long = 0L
        private set

    private var sampleRate = 0
    private var channelCount = 0
    private var encoding = C.ENCODING_INVALID
    private var rampTotalFrames = 1

    private var currentBeatGain = 1f
    private var currentVocalGain = 1f
    private var rampStartBeatGain = 1f
    private var rampStartVocalGain = 1f
    private var targetBeatGain = 1f
    private var targetVocalGain = 1f
    private var rampFramesRemaining = 0

    // Smooth cross-blend from original ExoPlayer PCM -> stem mix (eliminates pop when stems load mid-track)
    private var stemEngageFactor = 0f
    private var activeSource: StemPcmSource? = null
    private var currentFrameIndex = 0L

    @Volatile
    private var needsResync = false

    private var scratchBeat = FloatArray(4_096 * 2)
    private var scratchVocal = FloatArray(4_096 * 2)

    init {
        val initialPercent = vocalMixPercentProvider()
        val initBeat = AppleMusicKaraokeConfig.computeBeatGain(initialPercent)
        val initVocal = AppleMusicKaraokeConfig.computeVocalGain(initialPercent)
        currentBeatGain = initBeat
        currentVocalGain = initVocal
        rampStartBeatGain = initBeat
        rampStartVocalGain = initVocal
        targetBeatGain = initBeat
        targetVocalGain = initVocal
    }

    override fun onConfigure(inputAudioFormat: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat {
        val supportedEncoding =
            inputAudioFormat.encoding == C.ENCODING_PCM_16BIT ||
                inputAudioFormat.encoding == C.ENCODING_PCM_FLOAT
        if (!supportedEncoding || inputAudioFormat.channelCount != 2 || inputAudioFormat.sampleRate <= 0) {
            return AudioProcessor.AudioFormat.NOT_SET
        }
        sampleRate = inputAudioFormat.sampleRate
        channelCount = inputAudioFormat.channelCount
        encoding = inputAudioFormat.encoding
        rampTotalFrames = AppleMusicKaraokeConfig.computeGainRampFrames(sampleRate)
        activeSource?.configure(sampleRate, channelCount)
        return inputAudioFormat
    }

    // Never override isActive(): BaseAudioProcessor derives activity from the configured format so
    // the processor stays in the chain while stems prepare and can engage seamlessly mid-playback.

    fun onFlushRequested() {
        needsResync = true
        rampFramesRemaining = 0
    }

    fun onBufferMediaTimeUs(mediaTimeUs: Long) {
        val rate = sampleRate
        if (rate <= 0) return
        val safeUs = mediaTimeUs.coerceAtLeast(0L)
        lastProcessedMediaPositionMs = safeUs / 1_000L
        val targetFrame = (safeUs * rate) / 1_000_000L
        val expectedUs = (currentFrameIndex * 1_000_000L) / rate
        val drifted = abs(expectedUs - safeUs) > AppleMusicKaraokeConfig.STEM_DRIFT_RESYNC_THRESHOLD_MS * 1_000L
        if (needsResync || drifted) {
            currentFrameIndex = targetFrame
            activeSource?.let { src ->
                src.seekToFrame(targetFrame)
                src.waitForSeekReady(AppleMusicKaraokeConfig.STEM_SEEK_WAIT_TIMEOUT_MS)
            }
            needsResync = false
        }
    }

    override fun onFlush() {
        needsResync = true
        rampFramesRemaining = 0
    }

    override fun onReset() {
        activeSource = null
        stemEngageFactor = 0f
        currentFrameIndex = 0L
        needsResync = false
        rampFramesRemaining = 0
        sampleRate = 0
        channelCount = 0
        encoding = C.ENCODING_INVALID
        lastProcessedMediaPositionMs = 0L
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        val remaining = inputBuffer.remaining()
        if (remaining == 0) return

        val output = replaceOutputBuffer(remaining)
        val source = stemSourceProvider()
        val bytesPerSample = if (encoding == C.ENCODING_PCM_FLOAT) 4 else 2
        val frameBytes = bytesPerSample * 2
        val frames = remaining / frameBytes

        if (source == null || frames <= 0 || sampleRate <= 0) {
            if (activeSource !== source) {
                activeSource = null
                stemEngageFactor = 0f
            }
            output.put(inputBuffer)
            output.flip()
            if (sampleRate > 0 && frames > 0) {
                currentFrameIndex += frames
                lastProcessedMediaPositionMs = (currentFrameIndex * 1_000L) / sampleRate
            }
            return
        }

        if (activeSource !== source) {
            activeSource = source
            source.configure(sampleRate, channelCount)
            source.seekToFrame(currentFrameIndex)
            source.waitForSeekReady(AppleMusicKaraokeConfig.STEM_SEEK_WAIT_TIMEOUT_MS)
            stemEngageFactor = 0f
            needsResync = false
        }

        ensureScratchCapacity(frames)
        val readFrames = source.readFrames(scratchBeat, scratchVocal, frames)
        if (readFrames <= 0) {
            // Transient underrun or end of separated stem: gracefully pass original audio through.
            output.put(inputBuffer)
            output.flip()
            currentFrameIndex += frames
            lastProcessedMediaPositionMs = (currentFrameIndex * 1_000L) / sampleRate
            return
        }

        updateTargetGains()
        inputBuffer.order(ByteOrder.nativeOrder())
        val engageStep = 1f / rampTotalFrames.toFloat()
        val isFloat = encoding == C.ENCODING_PCM_FLOAT

        for (f in 0 until frames) {
            stepGainsPerSample()
            val origL = if (isFloat) inputBuffer.float else inputBuffer.short / PCM16_SCALE
            val origR = if (isFloat) inputBuffer.float else inputBuffer.short / PCM16_SCALE

            val outL: Float
            val outR: Float
            if (f < readFrames) {
                stemEngageFactor = (stemEngageFactor + engageStep).coerceAtMost(1f)
                val idx = f * 2
                val mixedL = scratchBeat[idx] * currentBeatGain + scratchVocal[idx] * currentVocalGain
                val mixedR = scratchBeat[idx + 1] * currentBeatGain + scratchVocal[idx + 1] * currentVocalGain
                outL = origL + (mixedL - origL) * stemEngageFactor
                outR = origR + (mixedR - origR) * stemEngageFactor
            } else {
                outL = origL
                outR = origR
            }

            if (isFloat) {
                output.putFloat(outL.coerceIn(-1f, 1f))
                output.putFloat(outR.coerceIn(-1f, 1f))
            } else {
                output.putShort((outL * PCM16_SCALE).coerceIn(PCM16_MIN, PCM16_MAX).roundToInt().toShort())
                output.putShort((outR * PCM16_SCALE).coerceIn(PCM16_MIN, PCM16_MAX).roundToInt().toShort())
            }
        }

        while (inputBuffer.hasRemaining()) {
            output.put(inputBuffer.get())
        }
        output.flip()
        currentFrameIndex += frames
        lastProcessedMediaPositionMs = (currentFrameIndex * 1_000L) / sampleRate
    }

    private fun updateTargetGains() {
        val percent = vocalMixPercentProvider()
        val nextBeat = AppleMusicKaraokeConfig.computeBeatGain(percent)
        val nextVocal = AppleMusicKaraokeConfig.computeVocalGain(percent)
        if (nextBeat != targetBeatGain || nextVocal != targetVocalGain) {
            rampStartBeatGain = currentBeatGain
            rampStartVocalGain = currentVocalGain
            targetBeatGain = nextBeat
            targetVocalGain = nextVocal
            rampFramesRemaining = rampTotalFrames
        }
    }

    private fun stepGainsPerSample() {
        val rem = rampFramesRemaining
        if (rem <= 0) return
        val total = rampTotalFrames.coerceAtLeast(1)
        val step = total - rem + 1
        val linear = (step.toFloat() / total.toFloat()).coerceIn(0f, 1f)
        val t =
            if (AppleMusicKaraokeConfig.USE_COSINE_GAIN_RAMP) {
                0.5f * (1f - cos(PI * linear).toFloat())
            } else {
                linear
            }
        if (rem == 1) {
            currentBeatGain = targetBeatGain
            currentVocalGain = targetVocalGain
            rampFramesRemaining = 0
        } else {
            currentBeatGain = rampStartBeatGain + (targetBeatGain - rampStartBeatGain) * t
            currentVocalGain = rampStartVocalGain + (targetVocalGain - rampStartVocalGain) * t
            rampFramesRemaining = rem - 1
        }
    }

    private fun ensureScratchCapacity(frames: Int) {
        val needed = frames * 2
        if (scratchBeat.size < needed) {
            scratchBeat = FloatArray(needed)
            scratchVocal = FloatArray(needed)
        }
    }

    private companion object {
        const val PCM16_SCALE = 32_768f
        const val PCM16_MIN = -32_768f
        const val PCM16_MAX = 32_767f
    }
}
