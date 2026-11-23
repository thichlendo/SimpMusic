package com.maxrave.simpmusic.expect.ui

import androidx.compose.runtime.Composable

/** True when depth-of-field RenderEffect blur is supported safely (Android 12+ / Desktop). */
expect fun supportsDepthBlur(): Boolean

/** True when OS reduced-motion setting (`ANIMATOR_DURATION_SCALE == 0f` on Android) is active. */
@Composable
expect fun rememberReducedMotionEnabled(): Boolean

/** True when the device is low-RAM and heavy dynamic blur should degrade to pure opacity. */
@Composable
expect fun rememberIsLowRamDevice(): Boolean

/** True when the platform audio pipeline supports AI 2-stem vocal/instrumental mixing. */
expect fun isStemSeparationPlatformSupported(): Boolean
