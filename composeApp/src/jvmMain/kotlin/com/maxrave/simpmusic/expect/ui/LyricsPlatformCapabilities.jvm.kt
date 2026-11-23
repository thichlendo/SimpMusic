package com.maxrave.simpmusic.expect.ui

import androidx.compose.runtime.Composable

actual fun supportsDepthBlur(): Boolean = true

@Composable
actual fun rememberReducedMotionEnabled(): Boolean = false

@Composable
actual fun rememberIsLowRamDevice(): Boolean = false

actual fun isStemSeparationPlatformSupported(): Boolean = false
