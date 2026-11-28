/*
 * Copyright 2026 Google Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.google.android.apps.muzei.render

import android.app.ActivityManager
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.core.content.getSystemService
import com.google.android.apps.muzei.util.isReducedMotionEnabled
import me.saket.telephoto.ExperimentalTelephotoApi
import me.saket.telephoto.zoomable.EnabledZoomGestures
import me.saket.telephoto.zoomable.HardwareShortcutsSpec
import me.saket.telephoto.zoomable.Viewport
import me.saket.telephoto.zoomable.coil3.ZoomableAsyncImage
import me.saket.telephoto.zoomable.rememberZoomableImageState
import me.saket.telephoto.zoomable.rememberZoomableState
import me.saket.telephoto.zoomable.spatial.CoordinateSpace
import net.nurik.roman.muzei.androidclientcommon.R
import kotlin.math.max
import kotlin.math.min

private const val ANIMATION_CYCLE_TIME_MILLIS = 35000

@OptIn(ExperimentalTelephotoApi::class)
@Composable
fun DemoBackground(
    modifier: Modifier = Modifier,
) {
    val zoomableState = rememberZoomableState(
        hardwareShortcutsSpec = HardwareShortcutsSpec.Disabled,
    )
    val zoomableImageState = rememberZoomableImageState(zoomableState)
    var fullyLoaded by remember { mutableStateOf(false) }
    LaunchedEffect(zoomableImageState.isImageDisplayedInFullQuality) {
        if (zoomableImageState.isImageDisplayedInFullQuality) {
            fullyLoaded = true
        }
    }
    val context = LocalContext.current
    LaunchedEffect(fullyLoaded) {
        if (fullyLoaded) {
            // Always start at a set initial state
            zoomableState.resetZoom(
                snap()
            )
            val activityManager = context.getSystemService<ActivityManager>()
            if (activityManager?.isLowRamDevice == true || context.isReducedMotionEnabled) {
                // Don't pan if we are on a low ram device or reduced motion is enabled
                return@LaunchedEffect
            }
            val initialOffsets = zoomableState.contentTransformation.offset
            val contentBounds = zoomableState.coordinateSystem.contentBounds(false)
            val contentBoundInViewport = with(zoomableState.coordinateSystem) {
                contentBounds.sizeIn(CoordinateSpace.Viewport)
            }
            val viewportSize = zoomableState.coordinateSystem.viewportSize
            val widthDifference = contentBoundInViewport.width - viewportSize.width
            val heightDifference = contentBoundInViewport.height - viewportSize.height
            // Our demo automatically pans back and forth,
            // so first we find out how much we can pan at maximum
            val maxOffsets = if (widthDifference != 0f && heightDifference == 0f) {
                // Horizontal panning
                val maxHorizontalPan = contentBoundInViewport.width - viewportSize.width
                val halfway = maxHorizontalPan / 2
                // At most pan across 1.8 screenfuls (2 screenfuls + some parallax)
                val totalPanDistance = viewportSize.width * 0.8f
                val minimum = max(0f, halfway - totalPanDistance / 2)
                val maximum = min(maxHorizontalPan, halfway + totalPanDistance / 2)
                // Start at the minimum, removing any initial offsets
                zoomableState.panBy(Offset(-initialOffsets.x - minimum, 0f), snap())
                Offset(- maximum + minimum, 0f)
            } else if (widthDifference == 0f && heightDifference != 0f) {
                // Vertical panning
                val maxVerticalPan = contentBoundInViewport.height - viewportSize.height
                val halfway = maxVerticalPan / 2
                // At most pan across 1.8 screenfuls (2 screenfuls + some parallax)
                val totalPanDistance = viewportSize.height * 0.8f
                val minimum = max(0f, halfway - totalPanDistance / 2)
                val maximum = min(maxVerticalPan, halfway + totalPanDistance / 2)
                // Start at the minimum, removing any initial offsets
                zoomableState.panBy(Offset(0f, -initialOffsets.y - minimum), snap())
                Offset(0f, - maximum + minimum)
            } else {
                // Wow, the image perfectly fits the aspect ratio of this device
                // so no panning is necessary
                return@LaunchedEffect
            }
            // Now limit the offset to go between only the middle ~1.8 screen widths
            // Animate back and forth continuously
            while (true) {
                zoomableState.panBy(
                    maxOffsets,
                    tween(ANIMATION_CYCLE_TIME_MILLIS, easing = LinearEasing)
                )
                zoomableState.panBy(
                    -maxOffsets,
                    tween(ANIMATION_CYCLE_TIME_MILLIS, easing = LinearEasing)
                )
            }
        }
    }
    ZoomableAsyncImage(
        "file:///android_asset/starrynight.jpg",
        contentDescription = stringResource(R.string.app_name),
        modifier = modifier
            .blur(10.dp)//, edgeTreatment = BlurredEdgeTreatment.Unbounded)
            .drawWithCache {
                // Dimming
                val color = Color(red = 0, green = 0, blue = 0, alpha = 64)
                onDrawWithContent {
                    drawContent()
                    drawRect(color)
                }
            },
        state = zoomableImageState,
        contentScale = ContentScale.Crop,
        gestures = EnabledZoomGestures.None,
    )
}