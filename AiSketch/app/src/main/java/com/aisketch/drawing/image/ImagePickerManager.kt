package com.aisketch.drawing.image

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ImageDecoder
import android.net.Uri
import com.aisketch.drawing.engine.GrayImage
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import kotlin.math.max
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Carries a message that is safe and understandable to show to the user. */
class ImageLoadException(val userMessage: String, cause: Throwable? = null) : Exception(userMessage, cause)

/**
 * [flat]: opaque ARGB_8888 bitmap (transparency composited on white), at most [ImagePickerManager.MAX_DECODE] px.
 * [jpeg]: copy scaled to at most [ImagePickerManager.AI_IMAGE_SIDE] px, sent to Gemini and cached for restarts.
 */
class LoadedImage(val flat: Bitmap, val jpeg: ByteArray)

enum class ImageFormat { JPEG, PNG, WEBP }

/**
 * Photo selection and safe image loading.
 *
 * Picking uses the system Photo Picker (no storage permission). The chosen image is copied into the
 * app's cache straight away, because picker URI grants are short-lived; everything afterwards works
 * from that private copy, which also lets an interrupted drawing be restarted.
 */
class ImagePickerManager(context: Context) {
    private val app = context.applicationContext

    private val sourceFile = File(app.cacheDir, "picked_image.bin")
    private val analysisFile = File(app.cacheDir, "last_analysis.json")

    /** Intent for the invisible activity that hosts the Photo Picker. */
    fun pickerIntent(): Intent =
        Intent(app, PickerActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION)

    fun hasCachedSource(): Boolean = sourceFile.isFile && sourceFile.length() > 0

    fun cachedSource(): File = sourceFile

    fun cachedAnalysisJson(): String? =
        try {
            if (analysisFile.isFile) analysisFile.readText() else null
        } catch (e: IOException) {
            null
        }

    fun saveAnalysisJson(json: String) {
        try {
            analysisFile.writeText(json)
        } catch (e: IOException) {
            // cache only; the drawing still works
        }
    }

    fun clearCache() {
        sourceFile.delete()
        analysisFile.delete()
    }

    fun removeCachedAnalysis() {
        analysisFile.delete()
    }

    /** Copies the picked image into the cache and verifies it is a JPG, PNG or WEBP. */
    suspend fun importFromUri(uri: Uri): File = withContext(Dispatchers.IO) {
        try {
            val input = app.contentResolver.openInputStream(uri)
                ?: throw ImageLoadException("Could not open the selected image.")
            input.use { ins ->
                sourceFile.outputStream().use { out ->
                    val buf = ByteArray(64 * 1024)
                    var total = 0L
                    while (true) {
                        val n = ins.read(buf)
                        if (n < 0) break
                        total += n
                        if (total > MAX_FILE_BYTES) throw ImageLoadException("This image file is too large (limit 80 MB).")
                        out.write(buf, 0, n)
                    }
                }
            }
        } catch (e: ImageLoadException) {
            sourceFile.delete()
            throw e
        } catch (e: SecurityException) {
            sourceFile.delete()
            throw ImageLoadException("Android did not allow access to this image. Please pick it again.", e)
        } catch (e: FileNotFoundException) {
            sourceFile.delete()
            throw ImageLoadException("The selected image could not be found.", e)
        } catch (e: IOException) {
            sourceFile.delete()
            throw ImageLoadException("The image could not be read.", e)
        }
        if (detectFormat(sourceFile) == null) {
            sourceFile.delete()
            throw ImageLoadException("Unsupported image format. Please choose a JPG, PNG or WEBP photo.")
        }
        analysisFile.delete()
        sourceFile
    }

    /** Decodes [file] safely (down-sampled while decoding, EXIF rotation applied) and prepares the Gemini copy. */
    suspend fun load(file: File): LoadedImage = withContext(Dispatchers.IO) {
        if (detectFormat(file) == null) {
            throw ImageLoadException("Unsupported image format. Please choose a JPG, PNG or WEBP photo.")
        }
        val decoded: Bitmap = try {
            ImageDecoder.decodeBitmap(ImageDecoder.createSource(file)) { decoder, info, _ ->
                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                val longest = max(info.size.width, info.size.height)
                if (longest > MAX_DECODE) {
                    val f = MAX_DECODE.toFloat() / longest
                    decoder.setTargetSize(
                        max(1, (info.size.width * f).roundToInt()),
                        max(1, (info.size.height * f).roundToInt()),
                    )
                }
            }
        } catch (e: OutOfMemoryError) {
            throw ImageLoadException("Not enough memory to open this image. Try a smaller photo.", e)
        } catch (e: IOException) {
            throw ImageLoadException("This image appears to be corrupted and can't be opened.", e)
        } catch (e: RuntimeException) {
            throw ImageLoadException("This image appears to be corrupted and can't be opened.", e)
        }

        try {
            val flat = Bitmap.createBitmap(decoded.width, decoded.height, Bitmap.Config.ARGB_8888)
            Canvas(flat).apply {
                drawColor(Color.WHITE)
                drawBitmap(decoded, 0f, 0f, null)
            }
            decoded.recycle()
            LoadedImage(flat, encodeForAi(flat))
        } catch (e: OutOfMemoryError) {
            throw ImageLoadException("Not enough memory to process this image. Try a smaller photo.", e)
        }
    }

    private fun encodeForAi(flat: Bitmap): ByteArray {
        val longest = max(flat.width, flat.height)
        val scaled = if (longest > AI_IMAGE_SIDE) {
            val f = AI_IMAGE_SIDE.toFloat() / longest
            Bitmap.createScaledBitmap(
                flat,
                max(1, (flat.width * f).roundToInt()),
                max(1, (flat.height * f).roundToInt()),
                true,
            )
        } else {
            flat
        }
        val out = ByteArrayOutputStream()
        scaled.compress(Bitmap.CompressFormat.JPEG, 88, out)
        if (scaled !== flat) scaled.recycle()
        return out.toByteArray()
    }

    /** Resizes to the quality-dependent working size and converts to luminance. */
    fun toGray(flat: Bitmap, workSize: Int): GrayImage {
        val longest = max(flat.width, flat.height)
        val scaled = if (longest != workSize) {
            val f = workSize.toFloat() / longest
            Bitmap.createScaledBitmap(
                flat,
                max(1, (flat.width * f).roundToInt()),
                max(1, (flat.height * f).roundToInt()),
                true,
            )
        } else {
            flat
        }
        val w = scaled.width
        val h = scaled.height
        val px = IntArray(w * h)
        scaled.getPixels(px, 0, w, 0, 0, w, h)
        if (scaled !== flat) scaled.recycle()
        return GrayImage.fromArgb(px, w, h)
    }

    companion object {
        const val MAX_DECODE = 2048
        const val AI_IMAGE_SIDE = 1024
        private const val MAX_FILE_BYTES = 80L * 1024 * 1024

        /** Identifies the format from the file's magic bytes; file names and MIME types can lie. */
        fun detectFormat(file: File): ImageFormat? {
            val head = ByteArray(12)
            val n = try {
                file.inputStream().use { it.read(head) }
            } catch (e: IOException) {
                return null
            }
            if (n < 12) return null
            fun b(i: Int) = head[i].toInt() and 0xFF
            return when {
                b(0) == 0xFF && b(1) == 0xD8 && b(2) == 0xFF -> ImageFormat.JPEG
                b(0) == 0x89 && b(1) == 0x50 && b(2) == 0x4E && b(3) == 0x47 &&
                    b(4) == 0x0D && b(5) == 0x0A && b(6) == 0x1A && b(7) == 0x0A -> ImageFormat.PNG
                b(0) == 'R'.code && b(1) == 'I'.code && b(2) == 'F'.code && b(3) == 'F'.code &&
                    b(8) == 'W'.code && b(9) == 'E'.code && b(10) == 'B'.code && b(11) == 'P'.code -> ImageFormat.WEBP
                else -> null
            }
        }
    }
}
