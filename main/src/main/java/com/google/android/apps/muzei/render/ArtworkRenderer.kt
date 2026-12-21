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

import androidx.compose.animation.core.animateIntAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ColorMatrix
import androidx.compose.ui.graphics.Paint
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import coil3.request.ImageRequest
import coil3.request.allowHardware
import coil3.toBitmap
import com.google.android.apps.muzei.room.Artwork
import com.google.android.apps.muzei.util.LoadAwareAnimatedContent
import me.saket.telephoto.zoomable.EnabledZoomGestures
import me.saket.telephoto.zoomable.coil3.ZoomableAsyncImage
import me.saket.telephoto.zoomable.rememberZoomableImageState
import kotlin.math.sqrt

@Composable
fun ArtworkRenderer(
    currentArtwork: Artwork?,
    modifier: Modifier = Modifier,
    blurAmount: Int = 0,
    dimAmount: Int = 0,
    greyAmount: Int = 0,
    gestures: EnabledZoomGestures = EnabledZoomGestures.ZoomAndPan,
    onClick: ((Offset) -> Unit)? = null,
    onLongClick: ((Offset) -> Unit)? = null,
) {
    val currentBlurAmount by animateIntAsState(
        targetValue = blurAmount,
        animationSpec = tween(durationMillis = 750),
        label = "ArtworkRendererBlur"
    )
    val currentDimAmount by animateIntAsState(
        targetValue = dimAmount,
        animationSpec = tween(durationMillis = 750),
        label = "ArtworkRendererDim"
    )
    val currentGreyAmount by animateIntAsState(
        targetValue = greyAmount,
        animationSpec = tween(durationMillis = 750),
        label = "ArtworkRendererGrey"
    )
    Surface(modifier = modifier) {
        LoadAwareAnimatedContent(
            currentArtwork,
            label = "backgroundImage",
            modifier = Modifier.fillMaxSize(),
            transitionSpec = {
                fadeIn(animationSpec = tween(750))
                    .togetherWith(fadeOut(animationSpec = tween(750)))
            },
            contentAlignment = Alignment.Center,
            contentKey = { it?.id }
        ) { artwork, onLoadComplete ->
            if (artwork != null) {
                val artworkUri = artwork.imageUri
                val artworkTitle = artwork.title
                val zoomableImageState = rememberZoomableImageState()
                LaunchedEffect(zoomableImageState.isImageDisplayedInFullQuality) {
                    if (zoomableImageState.isImageDisplayedInFullQuality) {
                        onLoadComplete(artwork)
                    }
                }
                val maxBlur = 25.dp
                val scaledBlurAmount = maxBlur * currentBlurAmount / 500f
                var luminance by remember { mutableFloatStateOf(1f) }
                val context = LocalContext.current
                ZoomableAsyncImage(
                    model = ImageRequest.Builder(context)
                        .data(artworkUri)
                        .allowHardware(false)
                        .listener(onSuccess = { _, result ->
                            val image = result.image
                            val bitmap = image.toBitmap(64, 64 * image.height / image.width)
                            luminance = bitmap.luminance()
                        })
                        .build(),
                    contentDescription = artworkTitle,
                    gestures = gestures,
                    modifier = modifier
                        .blur(scaledBlurAmount)
                        .drawWithCache {
                            val scaledDimAmount =
                                currentDimAmount * (0.5f + 0.5f * sqrt(luminance)) / 255f
                            val dimOverlayColor = Color(0f, 0f, 0f, alpha = scaledDimAmount)
                            val scaledGreyAmount = currentGreyAmount / 500f
                            val colorMatrix = ColorMatrix()
                            colorMatrix.setToSaturation(1 - scaledGreyAmount)
                            val greyPaint = Paint().apply {
                                colorFilter = ColorFilter.colorMatrix(colorMatrix)
                            }
                            onDrawWithContent {
                                if (scaledGreyAmount == 0f) {
                                    drawContent()
                                } else {
                                    drawIntoCanvas { canvas ->
                                        canvas.saveLayer(
                                            Rect(
                                                Offset.Zero,
                                                size
                                            ), greyPaint
                                        ); drawContent(); canvas.restore()
                                    }
                                }
                                if (currentDimAmount != 0) {
                                    drawRect(dimOverlayColor)
                                }
                            }
                        },
                    state = zoomableImageState,
                    contentScale = ContentScale.Crop,
                    onClick = onClick,
                    onLongClick = onLongClick,
                )
            }
        }
    }
}