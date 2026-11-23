package com.maxrave.simpmusic.ui.component

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.blur
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.unit.dp
import com.maxrave.common.AppleMusicKaraokeConfig
import com.maxrave.simpmusic.expect.ui.rememberIsLowRamDevice
import com.maxrave.simpmusic.expect.ui.rememberReducedMotionEnabled
import com.maxrave.simpmusic.expect.ui.supportsDepthBlur
import com.maxrave.simpmusic.expect.ui.toReadableBitmap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

@Immutable
internal data class DynamicBackdropPalette(
    val primary: Color,
    val secondary: Color,
    val accent: Color,
    val base: Color,
)

private val DefaultBackdropPalette =
    DynamicBackdropPalette(
        primary = Color(0xFF283044),
        secondary = Color(0xFF1F2738),
        accent = Color(0xFF3A2D4C),
        base = Color(0xFF12151E),
    )

/**
 * Dynamic ambient lyrics backdrop extracting 2-3 dominant colors from album artwork,
 * cross-fading smoothly over 800ms on track changes, and drifting gently without any
 * harsh black overlay at the bottom.
 */
@Composable
fun DynamicLyricsBackdrop(
    bitmap: ImageBitmap?,
    fallbackSeedColor: Color,
    modifier: Modifier = Modifier,
    reducedMotion: Boolean = rememberReducedMotionEnabled(),
    isLowRam: Boolean = rememberIsLowRamDevice(),
) {
    val fallbackPalette = remember(fallbackSeedColor) { paletteFromSeed(fallbackSeedColor) }
    var targetPalette by remember(fallbackPalette) { mutableStateOf(fallbackPalette) }

    LaunchedEffect(bitmap, fallbackPalette) {
        if (bitmap == null) {
            targetPalette = fallbackPalette
            return@LaunchedEffect
        }
        val extracted =
            withContext(Dispatchers.Default) {
                runCatching { extractAlbumBackdropPalette(bitmap) }.getOrNull()
            }
        targetPalette = extracted ?: fallbackPalette
    }

    val animSpec =
        remember(reducedMotion) {
            tween<Color>(durationMillis = if (reducedMotion) 0 else AppleMusicKaraokeConfig.BACKDROP_CROSSFADE_MS)
        }
    val primary by animateColorAsState(targetPalette.primary, animationSpec = animSpec, label = "backdropPrimary")
    val secondary by animateColorAsState(targetPalette.secondary, animationSpec = animSpec, label = "backdropSecondary")
    val accent by animateColorAsState(targetPalette.accent, animationSpec = animSpec, label = "backdropAccent")
    val base by animateColorAsState(targetPalette.base, animationSpec = animSpec, label = "backdropBase")

    val driftPhase: Float =
        if (reducedMotion) {
            0.25f
        } else {
            val transition = rememberInfiniteTransition(label = "lyricsBackdropDrift")
            val phase by transition.animateFloat(
                initialValue = 0f,
                targetValue = (2.0 * PI).toFloat(),
                animationSpec =
                    infiniteRepeatable(
                        animation =
                            tween(
                                durationMillis = AppleMusicKaraokeConfig.BACKDROP_DRIFT_CYCLE_MS,
                                easing = LinearEasing,
                            ),
                        repeatMode = RepeatMode.Restart,
                    ),
                label = "lyricsBackdropPhase",
            )
            phase
        }

    val blurSupported = remember { supportsDepthBlur() }
    val blurModifier =
        if (!blurSupported || isLowRam || reducedMotion) {
            Modifier
        } else {
            Modifier.blur(AppleMusicKaraokeConfig.BACKDROP_BLUR_DP.dp)
        }

    Canvas(
        modifier =
            modifier
                .fillMaxSize()
                .background(base)
                .then(blurModifier),
    ) {
        val w = size.width
        val h = size.height
        if (w <= 0f || h <= 0f) return@Canvas
        val maxDim = max(w, h)

        val c1 =
            Offset(
                x = w * (0.28f + 0.16f * cos(driftPhase)),
                y = h * (0.24f + 0.14f * sin(driftPhase)),
            )
        val c2 =
            Offset(
                x = w * (0.74f + 0.15f * sin(driftPhase * 0.8f + 1.2f)),
                y = h * (0.58f + 0.16f * cos(driftPhase * 0.7f + 0.5f)),
            )
        val c3 =
            Offset(
                x = w * (0.42f + 0.18f * cos(driftPhase * 0.6f + 2.4f)),
                y = h * (0.82f + 0.12f * sin(driftPhase * 0.9f + 2.1f)),
            )

        drawCircle(
            brush =
                Brush.radialGradient(
                    colors = listOf(primary.copy(alpha = 0.85f), primary.copy(alpha = 0f)),
                    center = c1,
                    radius = maxDim * 0.80f,
                ),
            radius = maxDim * 0.80f,
            center = c1,
        )
        drawCircle(
            brush =
                Brush.radialGradient(
                    colors = listOf(secondary.copy(alpha = 0.80f), secondary.copy(alpha = 0f)),
                    center = c2,
                    radius = maxDim * 0.78f,
                ),
            radius = maxDim * 0.78f,
            center = c2,
        )
        drawCircle(
            brush =
                Brush.radialGradient(
                    colors = listOf(accent.copy(alpha = 0.72f), accent.copy(alpha = 0f)),
                    center = c3,
                    radius = maxDim * 0.75f,
                ),
            radius = maxDim * 0.75f,
            center = c3,
        )
    }
}

private fun paletteFromSeed(seed: Color): DynamicBackdropPalette {
    if (seed == Color.Black || seed == Color.Transparent) return DefaultBackdropPalette
    val base = lerp(seed, Color.Black, 0.72f)
    val primary = lerp(seed, Color.Black, 0.28f)
    val secondary = lerp(seed, Color(0xFF1A1B2E), 0.42f)
    val accent = lerp(seed, Color.White, 0.08f).let { lerp(it, Color.Black, 0.38f) }
    return DynamicBackdropPalette(primary = primary, secondary = secondary, accent = accent, base = base)
}

private fun extractAlbumBackdropPalette(bitmap: ImageBitmap): DynamicBackdropPalette? {
    if (bitmap.width < 1 || bitmap.height < 1) return null
    val sampleSize = 36
    val pixels = IntArray(sampleSize * sampleSize)
    bitmap.toReadableBitmap(sampleSize, sampleSize).readPixels(pixels)

    // Quantize into 12 hue buckets + dark/neutral bucket
    val hueSumR = LongArray(13)
    val hueSumG = LongArray(13)
    val hueSumB = LongArray(13)
    val hueScore = FloatArray(13)
    val hueCount = IntArray(13)

    for (argb in pixels) {
        val r = (argb shr 16) and 0xFF
        val g = (argb shr 8) and 0xFF
        val b = argb and 0xFF
        val rf = r / 255f
        val gf = g / 255f
        val bf = b / 255f
        val maxC = max(rf, max(gf, bf))
        val minC = min(rf, min(gf, bf))
        val delta = maxC - minC
        val lum = (maxC + minC) * 0.5f
        val sat = if (delta == 0f) 0f else delta / (1f - abs(2f * lum - 1f))

        val bucket =
            if (sat < 0.16f || maxC < 0.10f) {
                12
            } else {
                val hue =
                    when (maxC) {
                        rf -> ((gf - bf) / delta).mod(6f)
                        gf -> (bf - rf) / delta + 2f
                        else -> (rf - gf) / delta + 4f
                    } * 60f
                ((hue / 30f).toInt()).coerceIn(0, 11)
            }

        // Favor vibrant mid-bright pixels while still preserving overall dark mood
        val weight = 0.4f + sat * 1.4f + (1f - abs(lum - 0.5f)) * 0.5f
        hueSumR[bucket] += r.toLong()
        hueSumG[bucket] += g.toLong()
        hueSumB[bucket] += b.toLong()
        hueScore[bucket] += weight
        hueCount[bucket]++
    }

    val ranked =
        (0..12)
            .filter { hueCount[it] > 0 }
            .sortedByDescending { hueScore[it] }
    if (ranked.isEmpty()) return null

    fun bucketColor(b: Int): Color {
        val cnt = hueCount[b].coerceAtLeast(1)
        val raw = Color((hueSumR[b] / cnt).toInt(), (hueSumG[b] / cnt).toInt(), (hueSumB[b] / cnt).toInt())
        val lum = 0.299f * raw.red + 0.587f * raw.green + 0.114f * raw.blue
        // Keep backdrop rich and dark enough so white lyrics maintain crisp contrast
        val darken = (0.30f + 0.48f * lum).coerceIn(0.28f, 0.78f)
        return lerp(raw, Color.Black, darken)
    }

    val primary = bucketColor(ranked[0])
    val secondary = ranked.getOrNull(1)?.let { bucketColor(it) } ?: lerp(primary, Color.Black, 0.25f)
    val accent = ranked.getOrNull(2)?.let { bucketColor(it) } ?: lerp(secondary, primary, 0.5f)
    val base = lerp(primary, Color.Black, 0.62f)
    return DynamicBackdropPalette(primary = primary, secondary = secondary, accent = accent, base = base)
}
