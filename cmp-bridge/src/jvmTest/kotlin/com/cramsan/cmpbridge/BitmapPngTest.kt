package com.cramsan.cmpbridge

import org.jetbrains.skia.Bitmap
import org.jetbrains.skia.Canvas
import org.jetbrains.skia.ColorAlphaType
import org.jetbrains.skia.ColorType
import org.jetbrains.skia.ImageInfo
import org.jetbrains.skia.Paint
import org.jetbrains.skia.Rect
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertEquals

class BitmapPngTest {
    @Test
    fun `keeps every pixel's color whatever layout the renderer produced`() {
        for (colorType in listOf(ColorType.RGBA_8888, ColorType.BGRA_8888, ColorType.RGB_888X)) {
            val alphaType = if (colorType == ColorType.RGB_888X) ColorAlphaType.OPAQUE else ColorAlphaType.PREMUL
            val bitmap = Bitmap().apply { allocPixels(ImageInfo(3, 2, colorType, alphaType)) }
            Canvas(bitmap).apply {
                clear(RED)
                drawRect(Rect.makeXYWH(1f, 0f, 1f, 2f), Paint().apply { color = BLUE })
            }

            val image = ImageIO.read(bitmap.encodeToPng().inputStream())

            assertEquals(3 to 2, image.width to image.height, "$colorType")
            assertEquals(listOf(RED, BLUE, RED), (0..2).map { image.getRGB(it, 1) }, "$colorType")
        }
    }

    private companion object {
        const val RED = 0xFFC81E14.toInt()
        const val BLUE = 0xFF1428C8.toInt()
    }
}
