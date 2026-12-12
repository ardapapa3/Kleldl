package com.aisketch.drawing.engine

/** Luminance image, values 0 (black) .. 1 (white), row-major. */
class GrayImage(val width: Int, val height: Int, val data: FloatArray) {
    init {
        require(width > 0 && height > 0) { "Empty image" }
        require(data.size == width * height) { "Pixel buffer does not match size" }
    }

    companion object {
        /**
         * Converts ARGB_8888 pixels to luminance. Transparent pixels are composited on white,
         * because the drawing page is white.
         */
        fun fromArgb(pixels: IntArray, width: Int, height: Int): GrayImage {
            val out = FloatArray(width * height)
            for (i in out.indices) {
                val p = pixels[i]
                val a = ((p ushr 24) and 0xFF) / 255f
                val r = ((p shr 16) and 0xFF) / 255f
                val g = ((p shr 8) and 0xFF) / 255f
                val b = (p and 0xFF) / 255f
                val lum = 0.299f * r + 0.587f * g + 0.114f * b
                out[i] = lum * a + (1f - a)
            }
            return GrayImage(width, height, out)
        }
    }
}
