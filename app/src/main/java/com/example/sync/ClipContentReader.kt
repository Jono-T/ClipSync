package com.example.sync

import android.content.ClipData
import android.content.Context
import android.net.Uri
import android.os.Build

/** What's on the local clipboard, in the form the sync code needs. */
sealed interface LocalClip {
    data class Text(val text: String) : LocalClip

    /** [sourceKey] identifies this particular copy, so the same image isn't re-sent. */
    data class Image(val uri: Uri, val sourceKey: String) : LocalClip
}

object ClipContentReader {
    /** The content:// URI of an image clip, or null for text and other clips. */
    fun imageUriOf(clip: ClipData): Uri? {
        if (clip.itemCount <= 0) return null
        val uri = clip.getItemAt(0).uri ?: return null
        val description = clip.description
        val isImage = (0 until description.mimeTypeCount).any {
            description.getMimeType(it).orEmpty().startsWith("image/")
        }
        return if (isImage) uri else null
    }

    fun read(context: Context, clip: ClipData?): LocalClip? {
        if (clip == null || clip.itemCount <= 0) return null
        imageUriOf(clip)?.let { uri ->
            // Our own incoming images: they came from a peer, so don't send them back.
            if (uri.authority == SharedImageStore.authority(context)) return null
            val timestamp = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) clip.description.timestamp else 0L
            return LocalClip.Image(uri, "img:$uri:$timestamp")
        }
        val text = clip.getItemAt(0).coerceToText(context)?.toString()?.takeIf { it.isNotBlank() }
            ?: return null
        return LocalClip.Text(text)
    }
}
