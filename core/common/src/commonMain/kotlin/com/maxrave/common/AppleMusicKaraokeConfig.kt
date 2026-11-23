package com.maxrave.common

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Centralized DSP, AI 2-stem separation, physics, timing, opacity, blur, and performance
 * configuration for Karaoke vocal separation and Apple Music-style smooth lyrics.
 */
object AppleMusicKaraokeConfig {
    // ========== Part A1: Vocal / Beat Mixing & Smooth Gain Ramp ==========
    const val MIN_SLIDER_PERCENT = 0f
    const val MAX_SLIDER_PERCENT = 100f
    const val DEFAULT_SLIDER_PERCENT = 50f

    /** Per-sample PCM gain ramp duration to eliminate click/pop artifacts (30..50ms). */
    const val GAIN_RAMP_DURATION_MS = 40f
    const val USE_COSINE_GAIN_RAMP = true

    const val TARGET_SAMPLE_RATE_HZ = 44_100
    const val TARGET_CHANNEL_COUNT = 2
    const val PCM_RING_BUFFER_SECONDS = 4
    const val AUDIO_OUTPUT_LATENCY_MS = 50L
    const val STEM_SEEK_WAIT_TIMEOUT_MS = 45L
    const val STEM_DRIFT_RESYNC_THRESHOLD_MS = 25L

    val HAPTIC_DETENTS = floatArrayOf(0f, 50f, 100f)
    const val HAPTIC_DETENT_TOLERANCE = 1.5f

    /**
     * Beat gain for slider percent `value` in 0..100:
     * `p = value / 100f`; `beatGain = min(1f, 2f * p)`, strictly `0f` at 0%.
     */
    fun computeBeatGain(sliderPercent: Float): Float {
        val safe = if (sliderPercent.isNaN()) DEFAULT_SLIDER_PERCENT else sliderPercent
        val p = (safe / 100f).coerceIn(0f, 1f)
        return if (p <= 0f) 0f else min(1f, 2f * p)
    }

    /**
     * Vocal gain for slider percent `value` in 0..100:
     * `p = value / 100f`; `vocalGain = min(1f, 2f * (1f - p))`, strictly `0f` at 100%.
     */
    fun computeVocalGain(sliderPercent: Float): Float {
        val safe = if (sliderPercent.isNaN()) DEFAULT_SLIDER_PERCENT else sliderPercent
        val p = (safe / 100f).coerceIn(0f, 1f)
        return if (p >= 1f) 0f else min(1f, 2f * (1f - p))
    }

    fun computeGainRampFrames(sampleRateHz: Int): Int =
        ((GAIN_RAMP_DURATION_MS / 1000f) * sampleRateHz.coerceAtLeast(8_000))
            .roundToInt()
            .coerceAtLeast(1)

    // ========== Part A2: HT-Demucs ONNX 2-Stem Separation & Hybrid Server ==========
    const val STEM_WINDOW_HIGH_SEC = 7.8f
    const val STEM_WINDOW_LOW_SEC = 3.9f
    const val LOW_RAM_STEM_THRESHOLD_MB = 8_192L
    const val STEM_OVERLAP_RATIO = 0.25f

    const val STEM_AAC_BITRATE_BPS = 256_000
    const val STEM_AAC_FALLBACK_BITRATE_BPS = 192_000
    const val STEM_CACHE_MAX_BYTES = 512L * 1024L * 1024L
    const val STEM_CACHE_DIR_NAME = "ai_stems"
    const val MODEL_CACHE_DIR_NAME = "htdemucs_models"

    const val MODEL_FILE_HIGH = "htdemucs.onnx"
    const val MODEL_FILE_LOW = "htdemucs_int8.onnx"
    const val DEFAULT_MODEL_URL_HIGH =
        "https://huggingface.co/datasets/simpmusic/htdemucs-onnx/resolve/main/htdemucs.onnx"
    const val DEFAULT_MODEL_URL_LOW =
        "https://huggingface.co/datasets/simpmusic/htdemucs-onnx/resolve/main/htdemucs_int8.onnx"

    const val MAX_STEM_TRACK_DURATION_MS = 15L * 60L * 1_000L
    const val MAX_STEM_SOURCE_BYTES = 64L * 1024L * 1024L
    const val REMOTE_POLL_INTERVAL_MS = 1_500L
    const val REMOTE_TIMEOUT_MS = 180_000L

    fun selectStemWindowSeconds(totalRamMb: Long): Float =
        if (totalRamMb in 1..LOW_RAM_STEM_THRESHOLD_MB) STEM_WINDOW_LOW_SEC else STEM_WINDOW_HIGH_SEC

    fun useQuantizedModel(totalRamMb: Long): Boolean =
        totalRamMb in 1..LOW_RAM_STEM_THRESHOLD_MB

    // ========== Part B: Apple Music Lyrics Physics, Styling, Timing & Performance ==========
    /** Vertical anchor of active line inside lyrics viewport (upper 1/3 region). */
    const val LYRICS_ANCHOR_RATIO = 0.30f

    const val SPRING_MASS = 1f
    const val SPRING_STIFFNESS = 200f
    const val SPRING_DAMPING_RATIO = 0.8f

    const val ACTIVE_LINE_SCALE = 1.05f
    const val INACTIVE_LINE_SCALE = 1.0f
    const val ACTIVE_LINE_OPACITY = 1.0f
    const val INACTIVE_BASE_OPACITY = 0.48f
    const val INACTIVE_OPACITY_STEP = 0.05f
    const val INACTIVE_MIN_OPACITY = 0.38f
    const val ACTIVE_LINE_BLUR_DP = 0f
    const val INACTIVE_BLUR_STEP_DP = 1.0f
    const val INACTIVE_MAX_BLUR_DP = 2.0f

    /** Stagger per line below active line (0..100ms, default 50ms); lines above get 0ms. */
    const val STAGGER_DELAY_PER_LINE_MS = 50L
    const val STAGGER_MAX_DELAY_LINES = 6
    const val STAGGER_ABOVE_DELAY_MS = 0L

    /** Continuous word gradient wipe & lift/glow constants. */
    const val WORD_SOFT_EDGE_EM = 0.40f
    const val WORD_UNLIT_ALPHA = 0.40f
    const val WORD_LIT_ALPHA = 1.0f
    const val WORD_LIFT_EM = -0.04f
    const val WORD_GLOW_MIN_DURATION_MS = 1_000L
    const val WORD_GLOW_RADIUS_EM = 0.28f
    const val WORD_GLOW_MAX_ALPHA = 0.85f
    const val WORD_HIGHLIGHT_LEAD_MS = 120L
    const val LYRICS_OFFSET_MIN_MS = -500
    const val LYRICS_OFFSET_MAX_MS = 500
    const val LYRICS_OFFSET_STEP_MS = 10

    /** Soft DstIn edge fade mask fractions & dynamic backdrop parameters. */
    const val EDGE_FADE_TOP_FRACTION = 0.12f
    const val EDGE_FADE_BOTTOM_FRACTION = 0.12f
    const val BACKDROP_CROSSFADE_MS = 800
    const val BACKDROP_BLUR_DP = 48f
    const val BACKDROP_DRIFT_CYCLE_MS = 18_000

    /** Intro / interlude dots & interaction timings. */
    const val INTERLUDE_MIN_GAP_MS = 4_000L
    const val INTERLUDE_DOT_COUNT = 3
    const val INTERLUDE_BREATHE_CYCLE_MS = 1_800
    const val INTERLUDE_EXIT_PRE_ROLL_MS = 450L

    const val FAR_SEEK_LINE_THRESHOLD = 5
    const val FAR_SEEK_SNAP_DURATION_MS = 220
    const val MANUAL_SCROLL_RESUME_DELAY_MS = 2_500L

    /** Render window (d in -4..7 => 12 lines) & frame-budget auto-degrade thresholds. */
    const val VISIBLE_WINDOW_ABOVE = 4
    const val VISIBLE_WINDOW_BELOW = 7
    const val FRAME_BUDGET_MS = 16.6f
    const val FRAME_BUDGET_JITTER_MARGIN_MS = 4.0f
    const val FRAME_BUDGET_CONSECUTIVE_DROPS = 6
    const val BLUR_LOW_RAM_DISABLE_MB = 4_096L

    /** Frame-interpolated playhead tuning. */
    const val PLAYHEAD_CATCH_UP_MS = 100.0
    const val PLAYHEAD_SNAP_THRESHOLD_MS = 250.0
    const val PLAYHEAD_MAX_EXTRAPOLATION_MS = 250.0
    const val PLAYHEAD_MAX_FRAME_STEP_MS = 100.0

    fun computeLineScale(distance: Int): Float =
        if (distance == 0) ACTIVE_LINE_SCALE else INACTIVE_LINE_SCALE

    fun computeLineOpacity(distance: Int): Float =
        if (distance == 0) {
            ACTIVE_LINE_OPACITY
        } else {
            max(INACTIVE_MIN_OPACITY, INACTIVE_BASE_OPACITY - INACTIVE_OPACITY_STEP * (abs(distance) - 1))
        }

    fun computeLineBlurDp(distance: Int): Float =
        if (distance == 0) {
            ACTIVE_LINE_BLUR_DP
        } else {
            min(INACTIVE_MAX_BLUR_DP, INACTIVE_BLUR_STEP_DP * abs(distance))
        }

    fun computeStaggerDelayMs(distance: Int): Long =
        if (distance > 0) {
            STAGGER_DELAY_PER_LINE_MS * min(distance, STAGGER_MAX_DELAY_LINES)
        } else {
            STAGGER_ABOVE_DELAY_MS
        }
}
