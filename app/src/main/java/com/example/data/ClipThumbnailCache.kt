package com.example.data

import android.util.LruCache
import androidx.compose.ui.graphics.ImageBitmap

/**
 * In-memory LRU caches for decoded clip thumbnails and on-demand full image blobs.
 */
object ClipThumbnailCache {
    private val maxThumbBytes = (16 * 1024 * 1024) // 16 MB bitmap budget
    private val thumbnails = object : LruCache<String, ImageBitmap>(maxThumbBytes) {
        override fun sizeOf(key: String, value: ImageBitmap): Int =
            (value.width * value.height * 4).coerceAtLeast(1)
    }

    private val fullBlobs = object : LruCache<String, ByteArray>(12 * 1024 * 1024) {
        override fun sizeOf(key: String, value: ByteArray): Int = value.size.coerceAtLeast(1)
    }

    fun getThumbnail(key: String): ImageBitmap? = thumbnails.get(key)

    fun putThumbnail(key: String, bitmap: ImageBitmap) {
        thumbnails.put(key, bitmap)
    }

    fun getFullBlob(clipId: String): ByteArray? = fullBlobs.get(clipId)

    fun putFullBlob(clipId: String, bytes: ByteArray) {
        fullBlobs.put(clipId, bytes)
    }

    fun evictBlob(clipId: String) {
        fullBlobs.remove(clipId)
    }
}
