package com.maxrave.simpmusic.ui.component

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.maxrave.simpmusic.ui.icon.GraphicEq
import com.maxrave.simpmusic.ui.icon.RestartAlt
import com.maxrave.simpmusic.ui.icon.SimpIcons
import com.maxrave.simpmusic.ui.theme.typo
import org.jetbrains.compose.resources.stringResource
import simpmusic.composeapp.generated.resources.Res
import simpmusic.composeapp.generated.resources.karaoke_mode
import simpmusic.composeapp.generated.resources.karaoke_vocal_reduction
import simpmusic.composeapp.generated.resources.vocal_separation
import simpmusic.composeapp.generated.resources.vocal_separation_reset_original
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Compact pill button for toggling and tuning real-time Karaoke vocal reduction.
 */
@Composable
fun VocalSeparationFloatingButton(
    enabled: Boolean,
    vocalReduction: Float,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val active = enabled && vocalReduction > 0f
    val containerColor =
        if (active) {
            MaterialTheme.colorScheme.primary.copy(alpha = 0.90f)
        } else {
            Color.White.copy(alpha = 0.24f)
        }
    Box(
        modifier =
            modifier
                .clip(CircleShape)
                .background(containerColor)
                .clickable(onClick = onClick)
                .padding(horizontal = 12.dp, vertical = 7.dp),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Icon(
                imageVector = SimpIcons.GraphicEq,
                contentDescription = null,
                tint = Color.White,
                modifier = Modifier.size(16.dp),
            )
            val pct = (vocalReduction.coerceIn(0f, 1f) * 100f).roundToInt()
            val baseLabel = stringResource(Res.string.vocal_separation)
            Text(
                text = if (active) "$baseLabel · $pct%" else baseLabel,
                style = typo().labelSmall,
                color = Color.White,
                maxLines = 1,
            )
        }
    }
}

/**
 * Bottom sheet controlling real-time OOPS + <150 Hz bass-preserving Karaoke vocal reduction (`0%–100%`).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun VocalSeparationBottomSheet(
    enabled: Boolean,
    vocalReduction: Float,
    onEnabledChange: (Boolean) -> Unit,
    onReductionChange: (Float) -> Unit,
    onReductionCommit: (Float) -> Unit,
    onReset: () -> Unit,
    onDismiss: () -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val haptics = LocalHapticFeedback.current
    var localReduction by remember { mutableFloatStateOf(vocalReduction.coerceIn(0f, 1f)) }
    var lastDetent by remember { mutableStateOf<Float?>(findDetent(localReduction)) }

    LaunchedEffect(vocalReduction) {
        if (abs(localReduction - vocalReduction) > 0.01f) {
            localReduction = vocalReduction.coerceIn(0f, 1f)
            lastDetent = findDetent(localReduction)
        }
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = Color(0xFF1A1A1F),
        contentColor = Color.White,
        shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp),
    ) {
        Column(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 24.dp)
                    .padding(bottom = 28.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = stringResource(Res.string.karaoke_mode),
                    style = typo().titleMedium.copy(fontWeight = FontWeight.SemiBold),
                    color = Color.White,
                )
                Switch(
                    checked = enabled,
                    onCheckedChange = onEnabledChange,
                )
            }

            val pctInt = (localReduction * 100f).roundToInt().coerceIn(0, 100)
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = stringResource(Res.string.karaoke_vocal_reduction),
                    style = typo().bodyMedium,
                    color = Color.White.copy(alpha = 0.85f),
                )
                Text(
                    text = "$pctInt%",
                    style = typo().labelLarge.copy(fontWeight = FontWeight.Bold),
                    color = MaterialTheme.colorScheme.primary,
                )
            }

            Slider(
                value = localReduction,
                onValueChange = { raw ->
                    val clamped = raw.coerceIn(0f, 1f)
                    val detent = findDetent(clamped)
                    val snapped = detent ?: clamped
                    if (detent != null && detent != lastDetent) {
                        haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    }
                    lastDetent = detent
                    localReduction = snapped
                    onReductionChange(snapped)
                },
                onValueChangeFinished = {
                    onReductionCommit(localReduction)
                },
                colors =
                    SliderDefaults.colors(
                        thumbColor = Color.White,
                        activeTrackColor = MaterialTheme.colorScheme.primary,
                        inactiveTrackColor = Color.White.copy(alpha = 0.24f),
                    ),
                modifier = Modifier.fillMaxWidth(),
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.Center,
            ) {
                FilledTonalButton(
                    onClick = {
                        localReduction = 0f
                        lastDetent = 0f
                        haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        onReset()
                    },
                    colors =
                        ButtonDefaults.filledTonalButtonColors(
                            containerColor = Color.White.copy(alpha = 0.14f),
                            contentColor = Color.White,
                        ),
                ) {
                    Icon(
                        imageVector = SimpIcons.RestartAlt,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = stringResource(Res.string.vocal_separation_reset_original),
                        style = typo().labelMedium,
                    )
                }
            }
        }
    }
}

private fun findDetent(value: Float): Float? =
    listOf(0f, 0.5f, 1f).firstOrNull { detent ->
        abs(value - detent) <= 0.02f
    }
