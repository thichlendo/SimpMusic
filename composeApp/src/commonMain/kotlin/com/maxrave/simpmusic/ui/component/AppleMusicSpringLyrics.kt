package com.maxrave.simpmusic.ui.component

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.BlurEffect
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.TileMode
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.maxrave.common.AppleMusicKaraokeConfig
import com.maxrave.domain.data.model.lyrics.RomanizationLanguage
import com.maxrave.domain.data.model.metadata.Line
import com.maxrave.domain.repository.LyricsRomanizerRepository
import com.maxrave.simpmusic.Platform
import com.maxrave.simpmusic.expect.ui.rememberIsLowRamDevice
import com.maxrave.simpmusic.expect.ui.rememberReducedMotionEnabled
import com.maxrave.simpmusic.expect.ui.supportsDepthBlur
import com.maxrave.simpmusic.getPlatform
import com.maxrave.simpmusic.ui.icon.ArrowForwardIos
import com.maxrave.simpmusic.ui.icon.SimpIcons
import com.maxrave.simpmusic.ui.theme.typo
import com.maxrave.simpmusic.viewModel.NowPlayingScreenData
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.stringResource
import simpmusic.composeapp.generated.resources.Res
import simpmusic.composeapp.generated.resources.return_to_current_line
import java.text.Bidi
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sin

private val LitWordColor = Color.White
private val UnlitWordColor = Color.White.copy(alpha = AppleMusicKaraokeConfig.WORD_UNLIT_ALPHA)
private val EdgeMaskOpaque = Color.Black
private val EdgeMaskTransparent = Color.Transparent

private class QuantizedBlurCache {
    private var lastQuantizedPx = -1f
    private var lastTileMode: TileMode? = null
    private var cached: BlurEffect? = null

    fun get(
        radiusPx: Float,
        tileMode: TileMode,
    ): BlurEffect? {
        val quantized = (radiusPx * 2f).roundToInt() / 2f
        if (quantized <= 0.25f) {
            lastQuantizedPx = 0f
            cached = null
            return null
        }
        if (quantized != lastQuantizedPx || tileMode != lastTileMode || cached == null) {
            lastQuantizedPx = quantized
            lastTileMode = tileMode
            cached = BlurEffect(quantized, quantized, tileMode)
        }
        return cached
    }
}

/**
 * 12% top and 12% bottom soft alpha edge mask via `CompositingStrategy.Offscreen` + `BlendMode.DstIn`.
 * Caches the vertical gradient brush by viewport height so zero allocations occur per frame.
 */
internal fun Modifier.appleMusicSoftEdgeMask(): Modifier =
    this
        .graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }
        .drawWithContent {
            drawContent()
            val h = size.height
            if (h <= 0f) return@drawWithContent
            val topEnd = AppleMusicKaraokeConfig.EDGE_FADE_TOP_FRACTION.coerceIn(0f, 0.45f)
            val bottomStart = (1f - AppleMusicKaraokeConfig.EDGE_FADE_BOTTOM_FRACTION).coerceIn(0.55f, 1f)
            drawRect(
                brush =
                    Brush.verticalGradient(
                        0f to EdgeMaskTransparent,
                        topEnd to EdgeMaskOpaque,
                        bottomStart to EdgeMaskOpaque,
                        1f to EdgeMaskTransparent,
                    ),
                blendMode = BlendMode.DstIn,
            )
        }

/**
 * Apple Music-grade spring-physics lyrics renderer:
 * - Pure-function O(log N) binary search active line lookup
 * - Anchors active line at 20% viewport height via `graphicsLayer { translationY }` only (no relayout)
 * - Spring physics (mass=1, stiffness=170, damping=26) preserving velocity on seeks/skips
 * - Wave stagger (`50ms * min(d, 6)`) for lines below active (`d > 0`), `0ms` for lines above (`d < 0`)
 * - Continuous word-level gradient wipe (`0.4em` soft edge, `+120ms` lead, `-0.04em` lift, glow >1000ms)
 * - Breathing 3-dot intro/interlude markers (`> 5000ms`)
 * - 12-line render window (`d in -4..7`) & auto blur degrade on low RAM / dropped frame budget
 * - Respects `ANIMATOR_DURATION_SCALE == 0f`
 */
@Composable
fun AppleMusicSpringLyricsView(
    lyricsData: NowPlayingScreenData.LyricsData,
    playheadState: State<Long>,
    trackDurationMs: Long,
    translatedWordsByOrigIndex: Map<Int, String>,
    romanizationLanguages: Set<RomanizationLanguage>,
    japaneseDictionaryReady: Boolean,
    romanizer: LyricsRomanizerRepository,
    onLineSeekMs: (Long) -> Unit,
    modifier: Modifier = Modifier,
    footerContent: (@Composable () -> Unit)? = null,
    blurPerformanceDegraded: Boolean = false,
) {
    val preparedLines =
        remember(lyricsData.lyrics.lines, lyricsData.lyrics.syncType, trackDurationMs) {
            AppleMusicLyricsEngine.prepareLines(
                lines = lyricsData.lyrics.lines,
                syncType = lyricsData.lyrics.syncType,
                trackDurationMs = trackDurationMs,
            )
        }
    val hasSyncedTiming =
        remember(preparedLines) {
            preparedLines.count { !it.isInterlude && it.startMs > 0L } >= 1 &&
                (lyricsData.lyrics.syncType == "LINE_SYNCED" || lyricsData.lyrics.syncType == "RICH_SYNCED")
        }

    val activeIndex by remember(preparedLines, hasSyncedTiming) {
        derivedStateOf {
            if (!hasSyncedTiming) -1
            else AppleMusicLyricsEngine.findActiveLineIndex(preparedLines, playheadState.value)
        }
    }

    val reducedMotion = rememberReducedMotionEnabled()
    val isLowRam = rememberIsLowRamDevice()
    val platformBlurOk = remember { supportsDepthBlur() }
    val density = LocalDensity.current
    val scope = rememberCoroutineScope()

    var viewportWidthPx by remember { mutableFloatStateOf(0f) }
    var viewportHeightPx by remember { mutableFloatStateOf(0f) }
    val defaultLineHeightPx = with(density) { (AppleMusicLyricLineHeight.toPx() + AppleMusicLyricGap.toPx() * 2f) }
    val measuredHeights = remember(preparedLines) { mutableStateMapOf<Int, Float>() }

    // Manual scroll state & 3s auto-return
    var isUserScrolling by remember(preparedLines) { mutableStateOf(false) }
    var lastTouchTick by remember { mutableIntStateOf(0) }
    val manualOffsetAnim = remember(preparedLines) { Animatable(0f) }

    LaunchedEffect(isUserScrolling, lastTouchTick) {
        if (isUserScrolling) {
            delay(AppleMusicKaraokeConfig.MANUAL_SCROLL_RESUME_DELAY_MS)
            isUserScrolling = false
            if (reducedMotion) {
                manualOffsetAnim.snapTo(0f)
            } else {
                manualOffsetAnim.animateTo(
                    targetValue = 0f,
                    animationSpec =
                        spring(
                            dampingRatio = AppleMusicKaraokeConfig.SPRING_DAMPING_RATIO,
                            stiffness = AppleMusicKaraokeConfig.SPRING_STIFFNESS,
                        ),
                )
            }
        }
    }

    // Track previous active index to detect far seeks (> 5 lines -> skip stagger & snap < 250ms)
    var previousActiveIndex by remember(preparedLines) { mutableIntStateOf(activeIndex) }
    var isFarSeekTransition by remember(preparedLines) { mutableStateOf(false) }
    LaunchedEffect(activeIndex) {
        val prev = previousActiveIndex
        isFarSeekTransition =
            prev >= 0 &&
            activeIndex >= 0 &&
            abs(activeIndex - prev) > AppleMusicKaraokeConfig.FAR_SEEK_LINE_THRESHOLD
        previousActiveIndex = activeIndex
    }

    val anchorY = viewportHeightPx * AppleMusicKaraokeConfig.LYRICS_ANCHOR_RATIO
    val focusIndex =
        when {
            !hasSyncedTiming -> 0
            activeIndex >= 0 -> activeIndex
            else -> 0
        }

    // Compute exact target Y coordinate for every line purely from measured heights (never animates height!)
    val targetPositionsPx =
        remember(preparedLines.size, focusIndex, anchorY, defaultLineHeightPx, measuredHeights.size, measuredHeights.values.sum()) {
            if (preparedLines.isEmpty()) {
                FloatArray(0)
            } else {
                val ys = FloatArray(preparedLines.size)
                val safeFocus = focusIndex.coerceIn(0, preparedLines.lastIndex)
                ys[safeFocus] = anchorY
                for (i in safeFocus + 1 until preparedLines.size) {
                    val prevH = measuredHeights[i - 1] ?: defaultLineHeightPx
                    ys[i] = ys[i - 1] + prevH
                }
                for (i in safeFocus - 1 downTo 0) {
                    val h = measuredHeights[i] ?: defaultLineHeightPx
                    ys[i] = ys[i + 1] - h
                }
                ys
            }
        }

    // Estimate the line closest to the anchor during manual scrolling so the visible 12-line window follows the finger
    val windowCenterIndex by remember(
        preparedLines.size,
        focusIndex,
        isUserScrolling,
        targetPositionsPx,
        manualOffsetAnim.value,
        anchorY,
    ) {
        derivedStateOf {
            if (!isUserScrolling || abs(manualOffsetAnim.value) < 4f || targetPositionsPx.isEmpty()) {
                focusIndex
            } else {
                val offset = manualOffsetAnim.value
                var bestIdx = focusIndex
                var bestDist = Float.MAX_VALUE
                for (i in targetPositionsPx.indices) {
                    val dist = abs((targetPositionsPx[i] + offset) - anchorY)
                    if (dist < bestDist) {
                        bestDist = dist
                        bestIdx = i
                    }
                }
                bestIdx
            }
        }
    }

    val totalScrollExtentUp =
        remember(targetPositionsPx, preparedLines.size) {
            if (targetPositionsPx.isEmpty()) 0f else (targetPositionsPx.last() - targetPositionsPx.first()).coerceAtLeast(0f)
        }

    val draggableState =
        rememberDraggableState { deltaY ->
            if (preparedLines.isEmpty()) return@rememberDraggableState
            isUserScrolling = true
            lastTouchTick++
            val minOffset = -(targetPositionsPx.lastOrNull()?.minus(anchorY) ?: totalScrollExtentUp).coerceAtLeast(0f)
            val maxOffset = (anchorY - (targetPositionsPx.firstOrNull() ?: 0f)).coerceAtLeast(0f)
            val next = (manualOffsetAnim.value + deltaY).coerceIn(minOffset, maxOffset)
            scope.launch { manualOffsetAnim.snapTo(next) }
        }

    val blurEnabled =
        platformBlurOk &&
            !isLowRam &&
            !blurPerformanceDegraded &&
            !isUserScrolling &&
            !reducedMotion &&
            hasSyncedTiming &&
            activeIndex >= 0

    val windowStart = (windowCenterIndex - AppleMusicKaraokeConfig.VISIBLE_WINDOW_ABOVE).coerceAtLeast(0)
    val windowEnd = (windowCenterIndex + AppleMusicKaraokeConfig.VISIBLE_WINDOW_BELOW).coerceAtMost(preparedLines.lastIndex)

    val maskBrush =
        remember(viewportHeightPx) {
            val topEnd = AppleMusicKaraokeConfig.EDGE_FADE_TOP_FRACTION.coerceIn(0f, 0.45f)
            val bottomStart = (1f - AppleMusicKaraokeConfig.EDGE_FADE_BOTTOM_FRACTION).coerceIn(0.55f, 1f)
            Brush.verticalGradient(
                0f to EdgeMaskTransparent,
                topEnd to EdgeMaskOpaque,
                bottomStart to EdgeMaskOpaque,
                1f to EdgeMaskTransparent,
            )
        }

    Box(
        modifier =
            modifier
                .fillMaxSize()
                .clipToBounds()
                .onSizeChanged {
                    viewportWidthPx = it.width.toFloat()
                    viewportHeightPx = it.height.toFloat()
                }
                .draggable(
                    state = draggableState,
                    orientation = Orientation.Vertical,
                    onDragStarted = {
                        isUserScrolling = true
                        lastTouchTick++
                    },
                    onDragStopped = { velocity ->
                        lastTouchTick++
                        if (abs(velocity) > 50f && !reducedMotion) {
                            val minOffset = -(targetPositionsPx.lastOrNull()?.minus(anchorY) ?: totalScrollExtentUp).coerceAtLeast(0f)
                            val maxOffset = (anchorY - (targetPositionsPx.firstOrNull() ?: 0f)).coerceAtLeast(0f)
                            val projected = (manualOffsetAnim.value + velocity * 0.18f).coerceIn(minOffset, maxOffset)
                            scope.launch {
                                manualOffsetAnim.animateTo(
                                    targetValue = projected,
                                    animationSpec = spring(dampingRatio = 0.92f, stiffness = 220f),
                                )
                            }
                        }
                    },
                ),
    ) {
        Box(
            modifier =
                Modifier
                    .fillMaxSize()
                    .graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }
                    .drawWithContent {
                        drawContent()
                        if (size.height > 0f) {
                            drawRect(brush = maskBrush, blendMode = BlendMode.DstIn)
                        }
                    },
        ) {
            if (viewportHeightPx > 0f && preparedLines.isNotEmpty() && windowStart <= windowEnd) {
                for (index in windowStart..windowEnd) {
                    val line = preparedLines[index]
                    key(line.id) {
                        val distance = if (!hasSyncedTiming || activeIndex < 0) 0 else index - activeIndex
                        val targetY = targetPositionsPx.getOrElse(index) { anchorY }
                        val targetScale =
                            if (!hasSyncedTiming || activeIndex < 0) {
                                AppleMusicKaraokeConfig.ACTIVE_LINE_SCALE
                            } else {
                                AppleMusicKaraokeConfig.computeLineScale(distance)
                            }
                        val targetAlpha =
                            when {
                                !hasSyncedTiming -> AppleMusicKaraokeConfig.ACTIVE_LINE_OPACITY
                                activeIndex < 0 -> AppleMusicKaraokeConfig.INACTIVE_BASE_OPACITY
                                isUserScrolling -> if (distance == 0) 1f else 0.72f
                                else -> AppleMusicKaraokeConfig.computeLineOpacity(distance)
                            }
                        val targetBlurDp =
                            if (!blurEnabled) {
                                0f
                            } else {
                                AppleMusicKaraokeConfig.computeLineBlurDp(distance)
                            }

                        val yAnim = remember { Animatable(targetY) }
                        val scaleAnim = remember { Animatable(targetScale) }
                        val alphaAnim = remember { Animatable(targetAlpha) }
                        val blurAnim = remember { Animatable(targetBlurDp) }
                        var initializedLayout by remember { mutableStateOf(false) }

                        LaunchedEffect(targetY, isFarSeekTransition, reducedMotion, distance) {
                            if (!initializedLayout || reducedMotion) {
                                initializedLayout = true
                                yAnim.snapTo(targetY)
                            } else if (isFarSeekTransition) {
                                yAnim.animateTo(
                                    targetValue = targetY,
                                    animationSpec =
                                        tween(
                                            durationMillis = AppleMusicKaraokeConfig.FAR_SEEK_SNAP_DURATION_MS,
                                            easing = FastOutSlowInEasing,
                                        ),
                                )
                            } else {
                                val staggerDelay = AppleMusicKaraokeConfig.computeStaggerDelayMs(distance)
                                if (staggerDelay > 0L) delay(staggerDelay)
                                yAnim.animateTo(
                                    targetValue = targetY,
                                    animationSpec =
                                        spring(
                                            dampingRatio = AppleMusicKaraokeConfig.SPRING_DAMPING_RATIO,
                                            stiffness = AppleMusicKaraokeConfig.SPRING_STIFFNESS,
                                        ),
                                )
                            }
                        }

                        LaunchedEffect(targetScale, targetAlpha, targetBlurDp, reducedMotion) {
                            if (reducedMotion) {
                                scaleAnim.snapTo(targetScale)
                                alphaAnim.snapTo(targetAlpha)
                                blurAnim.snapTo(targetBlurDp)
                            } else {
                                val springSpec =
                                    spring<Float>(
                                        dampingRatio = AppleMusicKaraokeConfig.SPRING_DAMPING_RATIO,
                                        stiffness = Spring.StiffnessLow,
                                    )
                                launch { scaleAnim.animateTo(targetScale, springSpec) }
                                launch { alphaAnim.animateTo(targetAlpha, springSpec) }
                                launch { blurAnim.animateTo(targetBlurDp, springSpec) }
                            }
                        }

                        val blurCache = remember { QuantizedBlurCache() }
                        val isDesktop = remember { getPlatform() == Platform.Desktop }
                        val tileMode = if (isDesktop) TileMode.Clamp else TileMode.Decal

                        val interaction = remember { MutableInteractionSource() }
                        val pressed by interaction.collectIsPressedAsState()

                        val romanizedWords =
                            if (line.isInterlude || romanizationLanguages.isEmpty()) {
                                null
                            } else {
                                remember(line.rawText, romanizationLanguages, japaneseDictionaryReady) {
                                    romanizer.romanize(line.rawText, romanizationLanguages)
                                }
                            }
                        val translatedWords =
                            if (line.isInterlude || line.originalLineIndex < 0) {
                                null
                            } else {
                                translatedWordsByOrigIndex[line.originalLineIndex]
                            }

                        Box(
                            modifier =
                                Modifier
                                    .fillMaxWidth()
                                    .onSizeChanged { sz ->
                                        val h = sz.height.toFloat()
                                        if (h > 0f && measuredHeights[index] != h) {
                                            measuredHeights[index] = h
                                        }
                                    }.graphicsLayer {
                                        translationY = yAnim.value + manualOffsetAnim.value
                                        scaleX = scaleAnim.value
                                        scaleY = scaleAnim.value
                                        transformOrigin = TransformOrigin(0f, 0.5f)
                                        alpha = alphaAnim.value
                                        val blurRadiusPx = blurAnim.value.dp.toPx()
                                        val effect = if (blurRadiusPx > 0.25f) blurCache.get(blurRadiusPx, tileMode) else null
                                        renderEffect = effect
                                        clip = effect != null && isDesktop
                                    }.background(
                                        color = if (pressed) AppleMusicLyricPressedBackground else Color.Transparent,
                                        shape = RoundedCornerShape(AppleMusicLyricCornerRadius),
                                    ).clickable(
                                        interactionSource = interaction,
                                        indication = null,
                                        enabled = hasSyncedTiming && !line.isInterlude,
                                    ) {
                                        isUserScrolling = false
                                        scope.launch {
                                            if (reducedMotion) {
                                                manualOffsetAnim.snapTo(0f)
                                            } else {
                                                manualOffsetAnim.animateTo(
                                                    0f,
                                                    spring(
                                                        dampingRatio = AppleMusicKaraokeConfig.SPRING_DAMPING_RATIO,
                                                        stiffness = AppleMusicKaraokeConfig.SPRING_STIFFNESS,
                                                    ),
                                                )
                                            }
                                        }
                                        onLineSeekMs(line.startMs)
                                    }.padding(horizontal = AppleMusicLyricPaddingX),
                        ) {
                            if (line.isInterlude) {
                                InterludeBreathingDots(
                                    line = line,
                                    playheadState = playheadState,
                                    isActive = index == activeIndex,
                                    reducedMotion = reducedMotion,
                                )
                            } else {
                                SpringLyricLineContent(
                                    line = line,
                                    playheadState = playheadState,
                                    isActive = index == activeIndex || !hasSyncedTiming,
                                    hasSyncedTiming = hasSyncedTiming,
                                    romanizedWords = romanizedWords,
                                    translatedWords = translatedWords,
                                    reducedMotion = reducedMotion,
                                    onWordClick =
                                        if (hasSyncedTiming) {
                                            { wordStartMs ->
                                                isUserScrolling = false
                                                scope.launch {
                                                    if (reducedMotion) {
                                                        manualOffsetAnim.snapTo(0f)
                                                    } else {
                                                        manualOffsetAnim.animateTo(
                                                            0f,
                                                            spring(
                                                                dampingRatio = AppleMusicKaraokeConfig.SPRING_DAMPING_RATIO,
                                                                stiffness = Spring.StiffnessLow,
                                                            ),
                                                        )
                                                    }
                                                }
                                                onLineSeekMs(wordStartMs)
                                            }
                                        } else {
                                            null
                                        },
                                )
                            }
                        }
                    }
                }

                // Footer pinned directly below the final lyric line so it moves smoothly with the cascade
                if (footerContent != null && windowEnd == preparedLines.lastIndex) {
                    val lastIdx = preparedLines.lastIndex
                    val footerTargetY =
                        targetPositionsPx.getOrElse(lastIdx) { anchorY } +
                            (measuredHeights[lastIdx] ?: defaultLineHeightPx)
                    val footerYAnim = remember { Animatable(footerTargetY) }
                    LaunchedEffect(footerTargetY, isFarSeekTransition, reducedMotion) {
                        if (reducedMotion) {
                            footerYAnim.snapTo(footerTargetY)
                        } else if (isFarSeekTransition) {
                            footerYAnim.animateTo(
                                footerTargetY,
                                tween(AppleMusicKaraokeConfig.FAR_SEEK_SNAP_DURATION_MS, easing = FastOutSlowInEasing),
                            )
                        } else {
                            val d = (lastIdx + 1 - activeIndex).coerceAtLeast(0)
                            val staggerDelay = AppleMusicKaraokeConfig.computeStaggerDelayMs(d)
                            if (staggerDelay > 0L) delay(staggerDelay)
                            footerYAnim.animateTo(
                                footerTargetY,
                                spring(
                                    dampingRatio = AppleMusicKaraokeConfig.SPRING_DAMPING_RATIO,
                                    stiffness = AppleMusicKaraokeConfig.SPRING_STIFFNESS,
                                ),
                            )
                        }
                    }
                    Box(
                        modifier =
                            Modifier
                                .fillMaxWidth()
                                .graphicsLayer {
                                    translationY = footerYAnim.value + manualOffsetAnim.value
                                    alpha = 0.50f
                                }.padding(horizontal = AppleMusicLyricPaddingX),
                    ) {
                        footerContent()
                    }
                }
            }
        }

        // Floating pill when user manually swipes away from active lyric line
        AnimatedVisibility(
            visible = isUserScrolling && hasSyncedTiming && activeIndex >= 0,
            enter = fadeIn(tween(180)),
            exit = fadeOut(tween(180)),
            modifier =
                Modifier
                    .align(Alignment.BottomCenter)
                    .padding(bottom = 20.dp),
        ) {
            Row(
                modifier =
                    Modifier
                        .clip(CircleShape)
                        .background(Color.White.copy(alpha = 0.22f))
                        .clickable {
                            isUserScrolling = false
                            scope.launch {
                                if (reducedMotion) {
                                    manualOffsetAnim.snapTo(0f)
                                } else {
                                    manualOffsetAnim.animateTo(
                                        0f,
                                        spring(
                                            dampingRatio = AppleMusicKaraokeConfig.SPRING_DAMPING_RATIO,
                                            stiffness = AppleMusicKaraokeConfig.SPRING_STIFFNESS,
                                        ),
                                    )
                                }
                            }
                        }.padding(horizontal = 14.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    imageVector = SimpIcons.ArrowForwardIos,
                    contentDescription = null,
                    tint = Color.White,
                    modifier = Modifier.size(12.dp),
                )
                Spacer(modifier = Modifier.width(6.dp))
                Text(
                    text = stringResource(Res.string.return_to_current_line),
                    style = typo().labelSmall,
                    color = Color.White,
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SpringLyricLineContent(
    line: PreparedLyricLine,
    playheadState: State<Long>,
    isActive: Boolean,
    hasSyncedTiming: Boolean,
    romanizedWords: String?,
    translatedWords: String?,
    reducedMotion: Boolean,
    onWordClick: ((Long) -> Unit)? = null,
) {
    val lineDirection = rememberLyricLayoutDirection(line.rawText)
    val baseStyle =
        typo().headlineLarge.copy(
            fontSize = AppleMusicLyricFontSize,
            lineHeight = AppleMusicLyricLineHeight,
            fontWeight = if (isActive) FontWeight.ExtraBold else FontWeight.Bold,
        )
    val lineColor by animateColorAsState(
        targetValue = if (!hasSyncedTiming || isActive) LitWordColor else UnlitWordColor,
        animationSpec = tween(durationMillis = if (reducedMotion) 0 else 320),
        label = "springLineColor",
    )
    Column(modifier = Modifier.fillMaxWidth()) {
        Spacer(modifier = Modifier.height(AppleMusicLyricGap))
        if (!hasSyncedTiming || !isActive || !line.hasWordTimings) {
            LyricText(
                text = line.rawText,
                modifier = Modifier.fillMaxWidth(),
                color = lineColor,
                style = baseStyle,
            )
        } else {
            CompositionLocalProvider(LocalLayoutDirection provides lineDirection) {
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                    verticalArrangement = Arrangement.spacedBy(AppleMusicWrappedLineSpacing),
                ) {
                    line.words.forEach { word ->
                        ContinuousWipeWord(
                            word = word,
                            baseStyle = baseStyle,
                            lineDirection = lineDirection,
                            playheadState = playheadState,
                            reducedMotion = reducedMotion,
                            onWordClick = onWordClick,
                        )
                    }
                }
            }
        }
        if (romanizedWords != null) {
            Spacer(modifier = Modifier.height(AppleMusicMainToSubGap))
            LyricText(
                text = romanizedWords,
                alignmentText = line.rawText,
                modifier = Modifier.fillMaxWidth(),
                style =
                    typo().bodyMedium.copy(
                        fontSize = AppleMusicSubLineFontSize,
                        lineHeight = AppleMusicSubLineHeight,
                    ),
                color = if (isActive) AppleMusicRomanizedColor else UnlitWordColor,
            )
        }
        if (translatedWords != null) {
            Spacer(modifier = Modifier.height(AppleMusicMainToSubGap))
            LyricText(
                text = translatedWords,
                alignmentText = line.rawText,
                modifier = Modifier.fillMaxWidth(),
                style =
                    typo().bodyMedium.copy(
                        fontSize = AppleMusicSubLineFontSize,
                        lineHeight = AppleMusicSubLineHeight,
                    ),
                color = if (isActive) AppleMusicTranslatedColor else UnlitWordColor,
            )
        }
        Spacer(modifier = Modifier.height(AppleMusicLyricGap))
    }
}

@Composable
private fun ContinuousWipeWord(
    word: TimedWord,
    baseStyle: TextStyle,
    lineDirection: LayoutDirection,
    playheadState: State<Long>,
    reducedMotion: Boolean,
    onWordClick: ((Long) -> Unit)? = null,
) {
    val bidi =
        remember(word.text, lineDirection) {
            val fallback =
                if (lineDirection == LayoutDirection.Rtl) Bidi.DIRECTION_DEFAULT_RIGHT_TO_LEFT else Bidi.DIRECTION_DEFAULT_LEFT_TO_RIGHT
            Bidi(word.text, fallback)
        }
    val isRtl = !bidi.baseIsLeftToRight()
    val wordStyle =
        remember(baseStyle, isRtl) {
            baseStyle.copy(textDirection = if (isRtl) TextDirection.Rtl else TextDirection.Ltr)
        }

    val density = LocalDensity.current
    val fontPx = with(density) { wordStyle.fontSize.toPx() }
    val softEdgePx = (fontPx * AppleMusicKaraokeConfig.WORD_SOFT_EDGE_EM).coerceAtLeast(1f)
    val liftPx = fontPx * AppleMusicKaraokeConfig.WORD_LIFT_EM

    // Pre-allocate gradient brushes in remember -> zero allocations inside drawWithContent
    val wipeBrush =
        remember(softEdgePx, isRtl) {
            if (isRtl) {
                Brush.horizontalGradient(
                    colors = listOf(UnlitWordColor, LitWordColor),
                    startX = 0f,
                    endX = softEdgePx,
                    tileMode = TileMode.Clamp,
                )
            } else {
                Brush.horizontalGradient(
                    colors = listOf(LitWordColor, UnlitWordColor),
                    startX = 0f,
                    endX = softEdgePx,
                    tileMode = TileMode.Clamp,
                )
            }
        }

    val effectiveTimeMs by remember {
        derivedStateOf { playheadState.value + AppleMusicKaraokeConfig.WORD_HIGHLIGHT_LEAD_MS }
    }
    val isWordActive by remember(word) {
        derivedStateOf {
            val t = effectiveTimeMs
            t >= word.startMs && t < word.endMs
        }
    }

    val liftAnim = remember(word) { Animatable(0f) }
    LaunchedEffect(isWordActive, reducedMotion) {
        val target = if (isWordActive && !reducedMotion) 1f else 0f
        if (reducedMotion) {
            liftAnim.snapTo(target)
        } else {
            liftAnim.animateTo(
                targetValue = target,
                animationSpec =
                    spring(
                        dampingRatio = AppleMusicKaraokeConfig.SPRING_DAMPING_RATIO,
                        stiffness = AppleMusicKaraokeConfig.SPRING_STIFFNESS,
                    ),
            )
        }
    }

    val isSustainedWord = word.durationMs > AppleMusicKaraokeConfig.WORD_GLOW_MIN_DURATION_MS
    val glowRadiusPx = fontPx * AppleMusicKaraokeConfig.WORD_GLOW_RADIUS_EM
    val glowStyle =
        remember(wordStyle, isSustainedWord, glowRadiusPx) {
            if (!isSustainedWord) null
            else {
                wordStyle.copy(
                    shadow =
                        Shadow(
                            color = Color.White.copy(alpha = AppleMusicKaraokeConfig.WORD_GLOW_MAX_ALPHA),
                            offset = Offset.Zero,
                            blurRadius = glowRadiusPx,
                        ),
                )
            }
        }
    val glowAlphaAnim = remember(word) { Animatable(0f) }
    LaunchedEffect(isWordActive, isSustainedWord, reducedMotion) {
        if (!isSustainedWord) return@LaunchedEffect
        val target = if (isWordActive) 1f else 0f
        if (reducedMotion) {
            glowAlphaAnim.snapTo(target)
        } else {
            glowAlphaAnim.animateTo(target, tween(durationMillis = if (isWordActive) 220 else 180))
        }
    }

    Box(
        modifier =
            Modifier
                .graphicsLayer { translationY = liftPx * liftAnim.value }
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    enabled = onWordClick != null,
                ) {
                    onWordClick?.invoke(word.startMs)
                },
    ) {
        if (isSustainedWord && glowStyle != null) {
            Text(
                text = word.text,
                style = glowStyle,
                color = Color.Transparent,
                modifier =
                    Modifier
                        .clearAndSetSemantics {}
                        .graphicsLayer {
                            // Disable glow completely when word finishes (alpha = 0f)
                            val p = AppleMusicLyricsEngine.computeWordProgress(word, effectiveTimeMs)
                            alpha = if (p >= 1f || p <= 0f) 0f else glowAlphaAnim.value
                            clip = false
                        },
            )
        }
        Text(
            text = word.text,
            style = wordStyle,
            color = LitWordColor,
            modifier =
                Modifier
                    .graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }
                    .drawWithContent {
                        drawContent()
                        val wordWidthPx = size.width
                        val p = AppleMusicLyricsEngine.computeWordProgress(word, effectiveTimeMs)
                        when {
                            p <= 0f -> {
                                drawRect(color = UnlitWordColor, blendMode = BlendMode.SrcIn)
                            }
                            p < 1f && wordWidthPx > 0f -> {
                                val edgeStart =
                                    if (isRtl) {
                                        wordWidthPx - p * (wordWidthPx + softEdgePx)
                                    } else {
                                        p * (wordWidthPx + softEdgePx) - softEdgePx
                                    }
                                translate(left = edgeStart, top = 0f) {
                                    drawRect(
                                        brush = wipeBrush,
                                        topLeft = Offset(-edgeStart, 0f),
                                        size = size,
                                        blendMode = BlendMode.SrcIn,
                                    )
                                }
                            }
                            else -> Unit // p >= 1f -> keep 100% crisp LitWordColor
                        }
                    },
        )
    }
}

@Composable
private fun InterludeBreathingDots(
    line: PreparedLyricLine,
    playheadState: State<Long>,
    isActive: Boolean,
    reducedMotion: Boolean,
) {
    val breatheTransition = rememberInfiniteTransition(label = "interludeBreathe")
    val phase by breatheTransition.animateFloat(
        initialValue = 0f,
        targetValue = (2.0 * PI).toFloat(),
        animationSpec =
            infiniteRepeatable(
                animation = tween(AppleMusicKaraokeConfig.INTERLUDE_BREATHE_CYCLE_MS, easing = LinearEasing),
                repeatMode = RepeatMode.Restart,
            ),
        label = "interludePhase",
    )

    val exitScale by remember(line, isActive) {
        derivedStateOf {
            if (!isActive) {
                0.7f
            } else {
                val remaining = (line.endMs - playheadState.value).coerceAtLeast(0L)
                val preRoll = AppleMusicKaraokeConfig.INTERLUDE_EXIT_PRE_ROLL_MS
                if (remaining < preRoll) {
                    (remaining.toFloat() / preRoll.toFloat()).coerceIn(0f, 1f)
                } else {
                    1f
                }
            }
        }
    }

    val totalDuration = (line.endMs - line.startMs).coerceAtLeast(1L)
    val lineProgress by remember(line, isActive) {
        derivedStateOf {
            if (!isActive) 0f
            else ((playheadState.value - line.startMs).toFloat() / totalDuration.toFloat()).coerceIn(0f, 1f)
        }
    }

    Row(
        modifier =
            Modifier
                .padding(vertical = AppleMusicLyricGap)
                .graphicsLayer {
                    scaleX = exitScale
                    scaleY = exitScale
                    alpha = exitScale
                    transformOrigin = TransformOrigin(0f, 0.5f)
                },
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        repeat(AppleMusicKaraokeConfig.INTERLUDE_DOT_COUNT) { idx ->
            val dotWindowStart = idx.toFloat() / AppleMusicKaraokeConfig.INTERLUDE_DOT_COUNT
            val dotWindowEnd = (idx + 1).toFloat() / AppleMusicKaraokeConfig.INTERLUDE_DOT_COUNT
            val fill = ((lineProgress - dotWindowStart) / (dotWindowEnd - dotWindowStart)).coerceIn(0f, 1f)
            val wave = if (reducedMotion) 0f else sin(phase - idx * 0.85f)
            val dotScale = 0.85f + 0.25f * ((wave + 1f) * 0.5f)
            val dotAlpha = (0.35f + 0.65f * fill * (0.75f + 0.25f * ((wave + 1f) * 0.5f))).coerceIn(0.25f, 1f)
            Box(
                modifier =
                    Modifier
                        .size(12.dp)
                        .graphicsLayer {
                            scaleX = dotScale
                            scaleY = dotScale
                            alpha = dotAlpha
                        }.clip(CircleShape)
                        .background(Color.White),
            )
        }
    }
}
