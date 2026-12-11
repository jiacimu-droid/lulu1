package com.jiacimu.lulu

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PhonePortraitEdgePaintTest {
    @Test fun fadesDifferentVisibleEdgeColorsWithoutPaintingOverThePhoto() {
        val portrait = Bitmap.createBitmap(100, 200, Bitmap.Config.ARGB_8888)
        val darkRed = Color.rgb(80, 8, 14)
        val warm = Color.rgb(95, 57, 13)
        val navy = Color.rgb(11, 21, 69)
        for (y in 0 until 200) for (x in 0 until 100) {
            portrait.setPixel(x, y, when {
                y < 40 || y >= 170 -> Color.GREEN // hidden by the existing crop
                y < 110 && x < 50 -> darkRed
                y < 110 -> warm
                else -> navy
            })
        }

        for (breathe in listOf(1f, 1.012f)) {
            val frame = Bitmap.createBitmap(100, 172, Bitmap.Config.ARGB_8888)
            frame.eraseColor(Color.MAGENTA)
            PhonePortraitEdgePaint(portrait, width = 100, top = 50, height = 100, bottom = 172f)
                .draw(Canvas(frame), breathe)

            assertEquals(darkRed, frame.getPixel(25, 49))
            assertEquals(warm, frame.getPixel(75, 49))
            assertEquals(navy, frame.getPixel(25, 150))
            assertEquals(Color.MAGENTA, frame.getPixel(25, 50))
            assertEquals(Color.MAGENTA, frame.getPixel(25, 149))
            assertEquals(Color.WHITE, frame.getPixel(25, 0))
            assertEquals(Color.WHITE, frame.getPixel(25, 171))
            assertTrue(Color.red(frame.getPixel(25, 25)) in 140..185)
            assertTrue(Color.blue(frame.getPixel(25, 160)) in 135..170)
        }
    }
}
