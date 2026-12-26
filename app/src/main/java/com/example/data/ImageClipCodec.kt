package com.example.data

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.net.Uri
import android.os.Build
import java.io.ByteArrayOutputStream
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Turns clipboard images into small, sync-friendly files and back.
 *
 * Images are re-encoded before upload (JPEG, or WebP when the image has transparency) and
 * shrunk until they fit [MAX_ENCODED_BYTES], so an encrypted image stays well inside
 * Firestore's 1 MiB document limit.
 */
object ImageClipCodec {
    /** Largest encoded image we upload. Encrypted + base64 that's ~800k characters. */
    const val MAX_ENCODED_BYTES = 600_000
    private const val MAX_DIMENSION = 2048
    private val QUALITY_STEPS = intArrayOf(85, 70, 55)
    private const val MAX_SHRINK_STEPS = 6

    fun mimeType(bytes: ByteArray): String? = when {
        bytes.size >= 3 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xD8.toByte() && bytes[2] == 0xFF.toByte() ->
            "image/jpeg"
        bytes.size >= 8 && bytes[0] == 0x89.toByte() && bytes[1] == 'P'.code.toByte() &&
            bytes[2] == 'N'.code.toByte() && bytes[3] == 'G'.code.toByte() -> "image/png"
        bytes.size >= 12 && String(bytes, 0, 4, Charsets.US_ASCII) == "RIFF" &&
            String(bytes, 8, 4, Charsets.US_ASCII) == "WEBP" -> "image/webp"
        bytes.size >= 6 && String(bytes, 0, 4, Charsets.US_ASCII) == "GIF8" -> "image/gif"
        else -> null
    }

    fun extensionFor(mime: String?): String = when (mime) {
        "image/png" -> "png"
        "image/webp" -> "webp"
        "image/gif" -> "gif"
        else -> "jpg"
    }

    /** Scale factor that brings the longest side down to [maxDimension] (never enlarges). */
    fun scaleToFit(width: Int, height: Int, maxDimension: Int = MAX_DIMENSION): Float {
        val longest = max(width, height)
        return if (longest <= maxDimension || longest <= 0) 1f else maxDimension.toFloat() / longest
    }

    /** Reads and re-encodes the image at [uri]; null if it can't be read or won't fit. */
    fun encodeForSync(context: Context, uri: Uri): ByteArray? {
        val bitmap = decodeUri(context, uri) ?: return null
        return try {
            compressToFit(bitmap)
        } finally {
            if (!bitmap.isRecycled) bitmap.recycle()
        }
    }

    fun compressToFit(source: Bitmap): ByteArray? {
        var bitmap = source
        val transparent = source.hasAlpha()
        try {
            repeat(MAX_SHRINK_STEPS) {
                for (quality in QUALITY_STEPS) {
                    val bytes = compress(bitmap, transparent, quality)
                    if (bytes.size <= MAX_ENCODED_BYTES) return bytes
                }
                val w = (bitmap.width * 0.75f).roundToInt().coerceAtLeast(1)
                val h = (bitmap.height * 0.75f).roundToInt().coerceAtLeast(1)
                val next = Bitmap.createScaledBitmap(bitmap, w, h, true)
                if (bitmap !== source && bitmap !== next && !bitmap.isRecycled) {
                    bitmap.recycle()
                }
                bitmap = next
            }
            return null
        } finally {
            if (bitmap !== source && !bitmap.isRecycled) {
                bitmap.recycle()
            }
        }
    }

    /** Decodes [bytes] at roughly [maxDimension] on the longest side, for thumbnails. */
    fun decodeSampled(bytes: ByteArray, maxDimension: Int): Bitmap? = runCatching {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        var sample = 1
        while (max(bounds.outWidth, bounds.outHeight) / (sample * 2) >= maxDimension) sample *= 2
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sample })
    }.getOrNull()

    /** Produces a tiny JPEG thumbnail (<= 24 KB) stored inline in clip documents. */
    fun encodeThumbnail(bytes: ByteArray, maxDimension: Int = 256, maxBytes: Int = 24_000): ByteArray? {
        val decoded = decodeSampled(bytes, maxDimension) ?: return null
        val scale = scaleToFit(decoded.width, decoded.height, maxDimension)
        val scaled = if (scale < 1f) {
            Bitmap.createScaledBitmap(
                decoded,
                (decoded.width * scale).roundToInt().coerceAtLeast(1),
                (decoded.height * scale).roundToInt().coerceAtLeast(1),
                true
            )
        } else {
            decoded
        }
        return try {
            runCatching {
                for (quality in intArrayOf(70, 52, 36, 24)) {
                    val out = ByteArrayOutputStream().use {
                        scaled.compress(Bitmap.CompressFormat.JPEG, quality, it)
                        it.toByteArray()
                    }
                    if (out.size <= maxBytes) return out
                }
                null
            }.getOrNull()
        } finally {
            if (scaled !== decoded && !scaled.isRecycled) scaled.recycle()
            if (!decoded.isRecycled) decoded.recycle()
        }
    }

    private fun compress(bitmap: Bitmap, transparent: Boolean, quality: Int): ByteArray {
        val format = when {
            !transparent -> Bitmap.CompressFormat.JPEG
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.R -> Bitmap.CompressFormat.WEBP_LOSSY
            else -> @Suppress("DEPRECATION") Bitmap.CompressFormat.WEBP
        }
        return ByteArrayOutputStream().use { out ->
            bitmap.compress(format, quality, out)
            out.toByteArray()
        }
    }

    private fun decodeUri(context: Context, uri: Uri): Bitmap? = runCatching {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            // ImageDecoder applies EXIF rotation, so camera photos come out the right way up.
            val source = ImageDecoder.createSource(context.contentResolver, uri)
            ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
                val scale = scaleToFit(info.size.width, info.size.height)
                if (scale < 1f) {
                    decoder.setTargetSize(
                        (info.size.width * scale).roundToInt().coerceAtLeast(1),
                        (info.size.height * scale).roundToInt().coerceAtLeast(1)
                    )
                }
                // Hardware bitmaps can't be re-compressed.
                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            }
        } else {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            context.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return@runCatching null
            var sample = 1
            while (max(bounds.outWidth, bounds.outHeight) / (sample * 2) >= MAX_DIMENSION) sample *= 2
            val decoded = context.contentResolver.openInputStream(uri)?.use {
                BitmapFactory.decodeStream(it, null, BitmapFactory.Options().apply { inSampleSize = sample })
            } ?: return@runCatching null
            val scale = scaleToFit(decoded.width, decoded.height)
            if (scale < 1f) {
                val scaled = Bitmap.createScaledBitmap(
                    decoded,
                    (decoded.width * scale).roundToInt().coerceAtLeast(1),
                    (decoded.height * scale).roundToInt().coerceAtLeast(1),
                    true
                )
                if (scaled !== decoded && !decoded.isRecycled) decoded.recycle()
                scaled
            } else {
                decoded
            }
        }
    }.getOrNull()
}
