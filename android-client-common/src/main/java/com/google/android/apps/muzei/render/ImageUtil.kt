/*
 * Copyright 2014 Google Inc.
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

import android.graphics.Bitmap
import android.graphics.Color

/**
 * Computes the average relative luminance of this [Bitmap] in the range `0f` (black) to `1f` (white).
 */
fun Bitmap?.luminance(): Float {
    if (this == null || isRecycled || width <= 0 || height <= 0) {
        return 0f
    }

    val row = IntArray(width)
    var totalRed = 0L
    var totalGreen = 0L
    var totalBlue = 0L

    for (y in 0 until height) {
        getPixels(row, 0, width, 0, y, width, 1)
        for (color in row) {
            totalRed += Color.red(color)
            totalGreen += Color.green(color)
            totalBlue += Color.blue(color)
        }
    }

    val pixelCount = width.toLong() * height
    val weightedSum = 0.2126 * totalRed + 0.7152 * totalGreen + 0.0722 * totalBlue
    return (weightedSum / (pixelCount * 255.0)).toFloat()
}

/**
 * Returns the largest power-of-two sample size for [android.graphics.BitmapFactory.Options.inSampleSize]
 * that keeps the decoded dimension at least [targetSize].
 */
fun Int.sampleSize(targetSize: Int): Int {
    if (targetSize <= 0 || this <= targetSize) {
        return 1
    }
    var sampleSize = 1
    val halfSize = this / 2
    while ((halfSize / sampleSize) >= targetSize) {
        sampleSize = sampleSize shl 1
    }
    return sampleSize
}
