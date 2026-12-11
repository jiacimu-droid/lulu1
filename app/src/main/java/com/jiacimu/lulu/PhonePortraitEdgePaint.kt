package com.jiacimu.lulu

import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Shader
import kotlin.math.abs
import kotlin.math.roundToInt

/** Draws only outside the existing image clip. Reuses the decoded avatar and GPU shaders. */
internal class PhonePortraitEdgePaint(
    private val bitmap: Bitmap,
    private val width: Int,
    private val top: Int,
    private val height: Int,
    private val bottom: Float,
) {
    private val shader = BitmapShader(bitmap, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
    private val sample = Paint(Paint.FILTER_BITMAP_FLAG).apply { shader = this@PhonePortraitEdgePaint.shader }
    private val matrix = Matrix()
    private val start = top.toFloat()
    private val end = start + height
    private val topFade = fade(start, 0f)
    private val bottomFade = fade(end, bottom)

    private fun fade(seam: Float, outer: Float): Paint? {
        if (seam == outer) return null
        // Reach solid white at the last *sampled* pixel, not just outside it.
        val whiteAt = if (abs(seam - outer) > 2f) {
            outer + if (seam > outer) 1f else -1f
        } else outer
        val alpha = PhoneEditorialLayout.edgeWhiteAlpha
        return Paint().apply {
            shader = LinearGradient(
                0f, seam, 0f, whiteAt,
                IntArray(alpha.size) { (Color.WHITE and 0xffffff) or ((alpha[it] * 255).roundToInt() shl 24) },
                null, Shader.TileMode.CLAMP,
            )
        }
    }

    fun draw(canvas: Canvas, breathe: Float) {
        val crop = PhoneEditorialLayout.portraitCrop(bitmap.width, bitmap.height, width, height, breathe)
        fun extend(from: Float, to: Float, seam: Float, visibleRow: Float, fading: Paint?) {
            if (to <= from || fading == null) return
            // Map the entire band to a narrow slice of its nearest displayed
            // row. Keep horizontal sampling identical to the existing crop.
            val rowScale = maxOf(1f, to - from) * 256f
            matrix.setScale(crop.scaleX, rowScale)
            matrix.postTranslate(crop.left, seam - crop.sourceY(visibleRow) * rowScale)
            shader.setLocalMatrix(matrix)
            canvas.drawRect(0f, from, width.toFloat(), to, sample)
            canvas.drawRect(0f, from, width.toFloat(), to, fading)
        }
        extend(0f, start, start, .5f, topFade)
        extend(end, bottom, end, height - .5f, bottomFade)
    }
}
