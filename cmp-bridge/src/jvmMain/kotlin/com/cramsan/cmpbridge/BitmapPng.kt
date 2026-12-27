package com.cramsan.cmpbridge

import org.jetbrains.skia.Bitmap
import org.jetbrains.skia.ColorAlphaType
import org.jetbrains.skia.ColorType
import org.jetbrains.skia.ImageInfo
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import javax.imageio.ImageIO

/**
 * Encodes this bitmap as a PNG with the JDK. Skia's own `Image.encodeToData` changed signature in
 * Compose Multiplatform 1.13, so a build against either version fails at runtime on the other.
 *
 * The pixels are first converted to one known layout: which one a screenshot comes in depends on
 * the renderer Skiko picked on that machine, and Skiko's `toBufferedImage` rejects some of them.
 */
internal fun Bitmap.encodeToPng(): ByteArray {
    val info = ImageInfo(width, height, ColorType.BGRA_8888, ColorAlphaType.UNPREMUL)
    val bytes = readPixels(info, width * Int.SIZE_BYTES, 0, 0) ?: error("Failed to read the screenshot's pixels")
    // BGRA bytes read as little-endian integers are the ARGB values BufferedImage expects.
    val argb = IntArray(width * height)
    ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asIntBuffer().get(argb)
    val image = BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB)
    image.setRGB(0, 0, width, height, argb, 0, width)

    val png = ByteArrayOutputStream()
    check(ImageIO.write(image, "png", png)) { "Failed to encode screenshot to PNG" }
    return png.toByteArray()
}
