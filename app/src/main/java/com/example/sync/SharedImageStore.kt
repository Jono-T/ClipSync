package com.example.sync

import android.content.ClipData
import android.content.Context
import android.net.Uri
import androidx.core.content.FileProvider
import com.example.data.ClipClassifier
import com.example.data.ImageClipCodec
import java.io.File

/**
 * Keeps incoming images in the app's cache and exposes them through a FileProvider, so they can
 * be put on the system clipboard and pasted into other apps.
 */
object SharedImageStore {
    private const val DIR = "shared_clips"
    private const val KEEP_FILES = 5

    fun authority(context: Context): String = "${context.packageName}.clipimages"

    fun uriFor(context: Context, bytes: ByteArray): Uri {
        val dir = File(context.cacheDir, DIR).apply { mkdirs() }
        val name = "clip_${ClipClassifier.sha256Hex(bytes.toHexPrefix()).take(12)}." +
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

    // Hashing a short sample is enough to give each image a stable, unique-enough file name.
    private fun ByteArray.toHexPrefix(): String {
        val sample = if (size <= 4096) this else copyOfRange(0, 2048) + copyOfRange(size - 2048, size)
        return size.toString() + ":" + sample.joinToString("") { "%02x".format(it) }
    }
}
