package com.maxrave.media3.audio

import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import com.maxrave.common.AppleMusicKaraokeConfig
import com.maxrave.logger.Logger
import java.io.Closeable
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlin.math.abs

/**
 * Sample-accurate dual-stem PCM source locked to the host ExoPlayer pipeline clock.
 */
interface StemPcmSource : Closeable {
    fun configure(
        targetSampleRateHz: Int,
        targetChannelCount: Int,
    )

    fun seekToFrame(targetFrameIndex: Long)

    fun waitForSeekReady(timeoutMs: Long): Boolean

    fun readFrames(
        destBeat: FloatArray,
        destVocal: FloatArray,
        frameCount: Int,
    ): Int
}

/**
 * Decodes `instrumental.m4a` and `vocals.m4a` in lockstep on a background daemon thread into a
 * stereo ring buffer resampled to the host ExoPlayer AudioSink's sample rate.
 */
class FileSynchronizedStemPcmSource(
    private val instrumentalPath: String,
    private val vocalsPath: String,
) : StemPcmSource {
    private val lock = ReentrantLock()
    private val dataAvailable = lock.newCondition()
    private val spaceAvailable = lock.newCondition()
    private val seekDone = lock.newCondition()

    @Volatile
    private var targetSampleRateHz = AppleMusicKaraokeConfig.TARGET_SAMPLE_RATE_HZ

    @Volatile
    private var targetChannels = AppleMusicKaraokeConfig.TARGET_CHANNEL_COUNT

    @Volatile
    private var closed = false

    @Volatile
    private var decoderStarted = false

    @Volatile
    private var eosReached = false

    private var ringCapacityFrames =
        AppleMusicKaraokeConfig.TARGET_SAMPLE_RATE_HZ * AppleMusicKaraokeConfig.PCM_RING_BUFFER_SECONDS
    private var ringBeat = FloatArray(ringCapacityFrames * 2)
    private var ringVocal = FloatArray(ringCapacityFrames * 2)

    // Frame indices in targetSampleRateHz space
    private val readFrameIndex = AtomicLong(0L)
    private val writeFrameIndex = AtomicLong(0L)
    private val pendingSeekFrame = AtomicLong(-1L)
    private val seekGeneration = AtomicInteger(0)
    private val completedSeekGeneration = AtomicInteger(0)

    private var decoderThread: Thread? = null

    override fun configure(
        targetSampleRateHz: Int,
        targetChannelCount: Int,
    ) {
        val safeRate = targetSampleRateHz.coerceAtLeast(8_000)
        val safeChannels = targetChannelCount.coerceIn(1, 2)
        if (decoderStarted && safeRate == this.targetSampleRateHz && safeChannels == this.targetChannels) {
            return
        }
        lock.withLock {
            val rateChanged = safeRate != this.targetSampleRateHz
            this.targetSampleRateHz = safeRate
            this.targetChannels = safeChannels
            if (rateChanged || !decoderStarted) {
                ringCapacityFrames = safeRate * AppleMusicKaraokeConfig.PCM_RING_BUFFER_SECONDS
                ringBeat = FloatArray(ringCapacityFrames * 2)
                ringVocal = FloatArray(ringCapacityFrames * 2)
                val resumeFrame = readFrameIndex.get()
                writeFrameIndex.set(resumeFrame)
                eosReached = false
                if (decoderStarted) {
                    val gen = seekGeneration.incrementAndGet()
                    pendingSeekFrame.set(resumeFrame)
                    completedSeekGeneration.set(gen - 1)
                }
            }
            if (!decoderStarted && !closed) {
                decoderStarted = true
                decoderThread =
                    Thread(::decodeLoop, "StemDecoder-${instrumentalPath.hashCode()}").apply {
                        isDaemon = true
                        priority = Thread.NORM_PRIORITY + 1
                        start()
                    }
            }
            spaceAvailable.signalAll()
        }
    }

    override fun seekToFrame(targetFrameIndex: Long) {
        val clamped = targetFrameIndex.coerceAtLeast(0L)
        lock.withLock {
            readFrameIndex.set(clamped)
            writeFrameIndex.set(clamped)
            eosReached = false
            pendingSeekFrame.set(clamped)
            seekGeneration.incrementAndGet()
            spaceAvailable.signalAll()
            dataAvailable.signalAll()
        }
    }

    override fun waitForSeekReady(timeoutMs: Long): Boolean {
        val deadlineNanos = System.nanoTime() + timeoutMs.coerceAtLeast(1L) * 1_000_000L
        lock.withLock {
            while (!closed) {
                val targetGen = seekGeneration.get()
                val seekSatisfied = completedSeekGeneration.get() >= targetGen && pendingSeekFrame.get() < 0L
                val bufferedFrames = writeFrameIndex.get() - readFrameIndex.get()
                if (seekSatisfied && (bufferedFrames > 0 || eosReached)) {
                    return true
                }
                val remaining = deadlineNanos - System.nanoTime()
                if (remaining <= 0L) return false
                seekDone.awaitNanos(remaining)
            }
            return false
        }
    }

    override fun readFrames(
        destBeat: FloatArray,
        destVocal: FloatArray,
        frameCount: Int,
    ): Int {
        if (closed || frameCount <= 0) return 0
        lock.withLock {
            if (pendingSeekFrame.get() >= 0L) return 0
            val available = (writeFrameIndex.get() - readFrameIndex.get()).toInt().coerceAtLeast(0)
            val toRead = minOf(frameCount, available)
            if (toRead <= 0) return 0

            val startFrame = readFrameIndex.get()
            val cap = ringCapacityFrames
            for (i in 0 until toRead) {
                val slot = ((startFrame + i) % cap).toInt() * 2
                val outIdx = i * 2
                destBeat[outIdx] = ringBeat[slot]
                destBeat[outIdx + 1] = ringBeat[slot + 1]
                destVocal[outIdx] = ringVocal[slot]
                destVocal[outIdx + 1] = ringVocal[slot + 1]
            }
            readFrameIndex.addAndGet(toRead.toLong())
            spaceAvailable.signalAll()
            return toRead
        }
    }

    override fun close() {
        lock.withLock {
            if (closed) return
            closed = true
            spaceAvailable.signalAll()
            dataAvailable.signalAll()
            seekDone.signalAll()
        }
        runCatching { decoderThread?.interrupt() }
        decoderThread = null
    }

    private fun decodeLoop() {
        var beatDecoder: TrackDecoder? = null
        var vocalDecoder: TrackDecoder? = null
        try {
            beatDecoder = TrackDecoder(instrumentalPath)
            vocalDecoder = TrackDecoder(vocalsPath)
            var currentOutFrame = 0L
            val chunkBeat = FloatArray(DECODE_RESAMPLE_CHUNK * 2)
            val chunkVocal = FloatArray(DECODE_RESAMPLE_CHUNK * 2)

            while (!closed) {
                val requestedSeek = pendingSeekFrame.get()
                if (requestedSeek >= 0L) {
                    val gen = seekGeneration.get()
                    val rate = targetSampleRateHz
                    val targetUs = (requestedSeek * 1_000_000L) / rate
                    beatDecoder.seekToUs(targetUs)
                    vocalDecoder.seekToUs(targetUs)
                    val targetSrcFrameBeat = (requestedSeek.toDouble() * beatDecoder.sampleRate / rate).toLong()
                    val targetSrcFrameVocal = (requestedSeek.toDouble() * vocalDecoder.sampleRate / rate).toLong()
                    beatDecoder.skipUntilSourceFrame(targetSrcFrameBeat)
                    vocalDecoder.skipUntilSourceFrame(targetSrcFrameVocal)

                    lock.withLock {
                        if (seekGeneration.get() == gen) {
                            currentOutFrame = requestedSeek
                            readFrameIndex.set(requestedSeek)
                            writeFrameIndex.set(requestedSeek)
                            eosReached = false
                            pendingSeekFrame.set(-1L)
                            completedSeekGeneration.set(gen)
                            seekDone.signalAll()
                        }
                    }
                    continue
                }

                val rate = targetSampleRateHz
                val freeFrames =
                    lock.withLock {
                        if (closed || pendingSeekFrame.get() >= 0L) {
                            0
                        } else {
                            val used = (writeFrameIndex.get() - readFrameIndex.get()).toInt().coerceAtLeast(0)
                            val free = ringCapacityFrames - used
                            if (free < MIN_RING_WRITE_FRAMES && !eosReached) {
                                spaceAvailable.await(15, TimeUnit.MILLISECONDS)
                                0
                            } else {
                                free.coerceAtMost(DECODE_RESAMPLE_CHUNK)
                            }
                        }
                    }
                if (freeFrames <= 0) {
                    if (eosReached && !closed) {
                        lock.withLock {
                            if (pendingSeekFrame.get() < 0L && !closed) {
                                spaceAvailable.await(50, TimeUnit.MILLISECONDS)
                            }
                        }
                    }
                    continue
                }

                val producedBeat = beatDecoder.readResampledStereo(chunkBeat, freeFrames, rate, currentOutFrame)
                val producedVocal = vocalDecoder.readResampledStereo(chunkVocal, freeFrames, rate, currentOutFrame)
                val produced = minOf(producedBeat, producedVocal)

                if (produced <= 0) {
                    if (beatDecoder.isEos && vocalDecoder.isEos) {
                        lock.withLock {
                            eosReached = true
                            dataAvailable.signalAll()
                            seekDone.signalAll()
                        }
                    }
                    continue
                }

                lock.withLock {
                    if (pendingSeekFrame.get() < 0L && !closed) {
                        val cap = ringCapacityFrames
                        val base = writeFrameIndex.get()
                        for (i in 0 until produced) {
                            val slot = ((base + i) % cap).toInt() * 2
                            val inIdx = i * 2
                            ringBeat[slot] = chunkBeat[inIdx]
                            ringBeat[slot + 1] = chunkBeat[inIdx + 1]
                            ringVocal[slot] = chunkVocal[inIdx]
                            ringVocal[slot + 1] = chunkVocal[inIdx + 1]
                        }
                        currentOutFrame += produced
                        writeFrameIndex.addAndGet(produced.toLong())
                        dataAvailable.signalAll()
                        seekDone.signalAll()
                    }
                }
            }
        } catch (t: Throwable) {
            if (!closed && t !is InterruptedException) {
                Logger.w(TAG, "Dual-stem decoder loop stopped: ${t.message}")
            }
        } finally {
            runCatching { beatDecoder?.close() }
            runCatching { vocalDecoder?.close() }
        }
    }

    private class TrackDecoder(
        path: String,
    ) : Closeable {
        private val extractor = MediaExtractor()
        private val codec: MediaCodec
        private val info = MediaCodec.BufferInfo()

        var sampleRate: Int
            private set
        private var channels: Int
        private var floatPcm: Boolean = false
        private var inputEos = false
        var isEos = false
            private set

        // Staging buffer in source sample rate, stereo interleaved
        private var stageBuf = FloatArray(16_384 * 2)
        private var stageHead = 0
        private var stageTail = 0
        private var stageStartFrame = 0L

        init {
            extractor.setDataSource(path)
            val trackIndex =
                (0 until extractor.trackCount).firstOrNull {
                    extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
                } ?: error("No audio track in stem: $path")
            extractor.selectTrack(trackIndex)
            val format = extractor.getTrackFormat(trackIndex)
            val mime = format.getString(MediaFormat.KEY_MIME) ?: error("Missing MIME in stem")
            sampleRate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceAtLeast(1)
            floatPcm =
                format.containsKey(MediaFormat.KEY_PCM_ENCODING) &&
                format.getInteger(MediaFormat.KEY_PCM_ENCODING) == AudioFormat.ENCODING_PCM_FLOAT

            codec = MediaCodec.createDecoderByType(mime)
            codec.configure(format, null, null, 0)
            codec.start()
        }

        fun seekToUs(targetUs: Long) {
            extractor.seekTo(targetUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
            codec.flush()
            inputEos = false
            isEos = false
            stageHead = 0
            stageTail = 0
            val sampleTimeUs = extractor.sampleTime.coerceAtLeast(0L)
            stageStartFrame = (sampleTimeUs * sampleRate) / 1_000_000L
        }

        fun skipUntilSourceFrame(targetSrcFrame: Long) {
            while (!isEos) {
                val available = stageTail - stageHead
                val currentFrame = stageStartFrame + stageHead
                if (currentFrame >= targetSrcFrame && available >= 2) {
                    return
                }
                if (currentFrame + available <= targetSrcFrame) {
                    stageStartFrame += stageTail
                    stageHead = 0
                    stageTail = 0
                    if (!fillStageBuffer()) return
                } else {
                    val drop = (targetSrcFrame - currentFrame).toInt().coerceIn(0, available)
                    stageHead += drop
                    return
                }
            }
        }

        fun readResampledStereo(
            dest: FloatArray,
            outFrameCount: Int,
            targetRate: Int,
            outStartFrame: Long,
        ): Int {
            if (targetRate == sampleRate) {
                var written = 0
                while (written < outFrameCount) {
                    if (stageHead >= stageTail) {
                        if (!fillStageBuffer()) break
                    }
                    val avail = stageTail - stageHead
                    val take = minOf(outFrameCount - written, avail)
                    if (take <= 0) break
                    System.arraycopy(stageBuf, stageHead * 2, dest, written * 2, take * 2)
                    stageHead += take
                    written += take
                }
                return written
            }

            val ratio = sampleRate.toDouble() / targetRate.toDouble()
            var written = 0
            while (written < outFrameCount) {
                val srcPos = (outStartFrame + written) * ratio
                val srcIdx = srcPos.toLong()
                val frac = (srcPos - srcIdx).toFloat()

                while (stageStartFrame + stageTail <= srcIdx + 1) {
                    if (!fillStageBuffer()) {
                        return written
                    }
                }
                val rel0 = (srcIdx - stageStartFrame).toInt()
                if (rel0 < 0) {
                    // Resync stage index if extractor started slightly after requested seek
                    val outIdx = written * 2
                    dest[outIdx] = stageBuf[0]
                    dest[outIdx + 1] = stageBuf[1]
                    written++
                    continue
                }
                val rel1 = (rel0 + 1).coerceAtMost(stageTail - 1)
                val s0 = rel0 * 2
                val s1 = rel1 * 2
                val outIdx = written * 2
                dest[outIdx] = stageBuf[s0] + (stageBuf[s1] - stageBuf[s0]) * frac
                dest[outIdx + 1] = stageBuf[s0 + 1] + (stageBuf[s1 + 1] - stageBuf[s0 + 1]) * frac
                written++
                val discardable = (rel0 - 2).coerceAtLeast(0)
                if (discardable > stageHead) {
                    stageHead = discardable
                }
            }
            return written
        }

        private fun fillStageBuffer(): Boolean {
            if (stageHead > 0) {
                val remaining = stageTail - stageHead
                if (remaining > 0) {
                    System.arraycopy(stageBuf, stageHead * 2, stageBuf, 0, remaining * 2)
                }
                stageStartFrame += stageHead
                stageHead = 0
                stageTail = remaining
            }

            var spin = 0
            while (!isEos && spin < 64) {
                spin++
                if (!inputEos) {
                    val inIndex = codec.dequeueInputBuffer(CODEC_TIMEOUT_US)
                    if (inIndex >= 0) {
                        val inBuf = codec.getInputBuffer(inIndex)
                        val size = if (inBuf != null) extractor.readSampleData(inBuf, 0) else -1
                        if (size < 0) {
                            codec.queueInputBuffer(inIndex, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputEos = true
                        } else {
                            codec.queueInputBuffer(inIndex, 0, size, extractor.sampleTime, 0)
                            extractor.advance()
                        }
                    }
                }
                val outIndex = codec.dequeueOutputBuffer(info, CODEC_TIMEOUT_US)
                if (outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    val outFmt = codec.outputFormat
                    sampleRate = outFmt.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                    channels = outFmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceAtLeast(1)
                    floatPcm =
                        outFmt.containsKey(MediaFormat.KEY_PCM_ENCODING) &&
                        outFmt.getInteger(MediaFormat.KEY_PCM_ENCODING) == AudioFormat.ENCODING_PCM_FLOAT
                } else if (outIndex >= 0) {
                    val outBuf = codec.getOutputBuffer(outIndex)
                    val decodedFrames =
                        if (outBuf != null && info.size > 0) {
                            outBuf.position(info.offset)
                            outBuf.limit(info.offset + info.size)
                            appendToStage(outBuf.order(ByteOrder.nativeOrder()))
                        } else {
                            0
                        }
                    codec.releaseOutputBuffer(outIndex, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) {
                        isEos = true
                    }
                    if (decodedFrames > 0) return true
                }
            }
            return stageTail > stageHead
        }

        private fun appendToStage(buffer: ByteBuffer): Int {
            val bytesPerSample = if (floatPcm) 4 else 2
            val frames = buffer.remaining() / (bytesPerSample * channels)
            if (frames <= 0) return 0
            val neededFloats = (stageTail + frames) * 2
            if (neededFloats > stageBuf.size) {
                stageBuf = stageBuf.copyOf(maxOf(neededFloats, stageBuf.size * 2))
            }
            for (f in 0 until frames) {
                var l = 0f
                var r = 0f
                if (channels == 1) {
                    val s = if (floatPcm) buffer.float else buffer.short / 32768f
                    l = s
                    r = s
                } else {
                    for (c in 0 until channels) {
                        val s = if (floatPcm) buffer.float else buffer.short / 32768f
                        if (c == 0) l = s else if (c == 1) r = s
                    }
                }
                val dst = (stageTail + f) * 2
                stageBuf[dst] = l
                stageBuf[dst + 1] = r
            }
            stageTail += frames
            return frames
        }

        override fun close() {
            runCatching { codec.stop() }
            runCatching { codec.release() }
            runCatching { extractor.release() }
        }
    }

    private companion object {
        const val TAG = "SynchronizedStemPcm"
        const val CODEC_TIMEOUT_US = 5_000L
        const val DECODE_RESAMPLE_CHUNK = 2_048
        const val MIN_RING_WRITE_FRAMES = 512
    }
}
