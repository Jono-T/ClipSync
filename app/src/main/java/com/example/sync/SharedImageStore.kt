package com.example.sync

import android.content.ClipData
import android.content.Context
import android.net.Uri
import androidx.core.content.FileProvider
import com.example.data.ImageClipCodec
import java.io.File
import java.security.MessageDigest

/**
 * Keeps incoming images in the app's cache and exposes them through a FileProvider, so they can
 * be put on the system clipboard and pasted into other apps.
 * Call [uriFor] / [clipDataFor] from a background dispatcher (performs disk I/O).
 */
object SharedImageStore {
    private const val DIR = "shared_clips"
    private const val KEEP_FILES = 5

    fun authority(context: Context): String = "${context.packageName}.clipimages"

    fun uriFor(context: Context, bytes: ByteArray): Uri {
        val dir = File(context.cacheDir, DIR).apply { mkdirs() }
        val name = "clip_${sha256Hex(bytes).take(24)}." +
            ImageClipCodec.extensionFor(ImageClipCodec.mimeType(bytes))
        val file = File(dir, name)
        if (!file.exists() || file.length() != bytes.size.toLong()) file.writeBytes(bytes)
        file.setLastModified(System.currentTimeMillis())
        dir.listFiles()
            ?.sortedByDescending { it.lastModified() }
            ?.drop(KEEP_FILES)
            ?.forEach { it.delete() }
        return FileProvider.getUriForFile(context, authority(context), file)
    }

    fun clipDataFor(context: Context, bytes: ByteArray): ClipData =
        ClipData.newUri(context.contentResolver, "ClipBridge image", uriFor(context, bytes))

    private fun sha256Hex(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        val hex = CharArray(digest.size * 2)
        val digits = "0123456789abcdef"
        for (i in digest.indices) {
            val v = digest[i].toInt() and 0xFF
            hex[i * 2] = digits[v ushr 4]
            hex[i * 2 + 1] = digits[v and 0x0F]
        }
        return String(hex)
    }
}

