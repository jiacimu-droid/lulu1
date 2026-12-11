package com.jiacimu.lulu

import kotlin.math.roundToInt

internal object PhoneEditorialLayout {
    fun portraitHeightDp(availableDp: Float): Float =
        minOf(availableDp * .32f, 246f).coerceAtLeast(0f)

    const val portraitVerticalBias = .25f

    internal data class PortraitCrop(val scaleX: Float, val scaleY: Float, val left: Float, val top: Float) {
        fun sourceY(displayY: Float): Float = (displayY - top) / scaleY
    }

    // Match Image's centered horizontal Crop, rounded BiasAlignment offset,
    // and its scale around the center of the clipped portrait (not the bands).
    fun portraitCrop(
        sourceWidth: Int, sourceHeight: Int, width: Int, height: Int, breathe: Float,
    ): PortraitCrop {
        val fit = maxOf(width.toFloat() / sourceWidth, height.toFloat() / sourceHeight)
        val drawnWidth = (sourceWidth * fit).roundToInt()
        val drawnHeight = (sourceHeight * fit).roundToInt()
        val left = ((width - drawnWidth) * .5f).roundToInt()
        val top = ((height - drawnHeight) * (.5f + portraitVerticalBias * .5f)).roundToInt()
        return PortraitCrop(
            scaleX = drawnWidth.toFloat() / sourceWidth * breathe,
            scaleY = drawnHeight.toFloat() / sourceHeight * breathe,
            left = width * .5f + (left - width * .5f) * breathe,
            top = height * .5f + (top - height * .5f) * breathe,
        )
    }

    // Distance from the picture edge, always increasing outwards.
    val edgeWhiteAlpha = FloatArray(17) { i ->
        val t = i / 16f
        t * t * t * (t * (t * 6f - 15f) + 10f)
    }

    // The current caption occupies the actual center, independent of how
    // many earlier lines there are or how large the system font is.
    fun currentTop(areaHeight: Int, lineHeight: Int): Int =
        (areaHeight - lineHeight).coerceAtLeast(0) / 2
}
