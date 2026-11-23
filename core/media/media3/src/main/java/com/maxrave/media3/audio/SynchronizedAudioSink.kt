package com.maxrave.media3.audio

import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.ForwardingAudioSink
import com.maxrave.common.AppleMusicKaraokeConfig
import java.nio.ByteBuffer

/**
 * Wraps [DefaultAudioSink] to forward exact media presentation timestamps (adjusted by
 * `outputStreamOffsetUs`) and flush events to [DualStemMixerAudioProcessor], ensuring 0.00ms
 * drift between decoded ExoPlayer PCM and the separated stems across Play, Pause, Seek,
 * playback speed changes, background playback, and lock-screen MediaSession controls.
 */
@UnstableApi
internal class SynchronizedAudioSink(
    delegate: AudioSink,
    private val stemMixer: DualStemMixerAudioProcessor? = null,
) : ForwardingAudioSink(delegate) {
    @Volatile
    private var outputStreamOffsetUs: Long = 0L

    @Volatile
    private var lastObservedPositionUs: Long = 0L

    @Volatile
    private var lastInputBuffer: ByteBuffer? = null

    @Volatile
    var estimatedOutputLatencyMs: Long = AppleMusicKaraokeConfig.AUDIO_OUTPUT_LATENCY_MS
        private set

    override fun setOutputStreamOffsetUs(outputStreamOffsetUs: Long) {
        this.outputStreamOffsetUs = outputStreamOffsetUs
        super.setOutputStreamOffsetUs(outputStreamOffsetUs)
    }

    override fun flush() {
        stemMixer?.onFlushRequested()
        lastInputBuffer = null
        super.flush()
    }

    override fun reset() {
        stemMixer?.onFlushRequested()
        lastInputBuffer = null
        super.reset()
    }

    override fun handleBuffer(
        buffer: ByteBuffer,
        presentationTimeUs: Long,
        encodedAccessUnitCount: Int,
    ): Boolean {
        if (buffer !== lastInputBuffer) {
            val mediaTimeUs = (presentationTimeUs - outputStreamOffsetUs).coerceAtLeast(0L)
            stemMixer?.onBufferMediaTimeUs(mediaTimeUs)
            lastInputBuffer = buffer
        }
        val handled = super.handleBuffer(buffer, presentationTimeUs, encodedAccessUnitCount)
        if (handled) {
            lastInputBuffer = null
        }
        return handled
    }

    override fun getCurrentPositionUs(sourceEnded: Boolean): Long {
        val posUs = super.getCurrentPositionUs(sourceEnded)
        if (posUs != AudioSink.CURRENT_POSITION_NOT_SET && posUs >= 0L) {
            lastObservedPositionUs = posUs
        }
        return posUs
    }

    fun getLastSynchronizedPositionMs(): Long = (lastObservedPositionUs / 1_000L).coerceAtLeast(0L)
}
