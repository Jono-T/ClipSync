package com.example.sync

import android.content.ClipData
import android.content.ClipDescription
import android.os.Build
import android.os.PersistableBundle
import com.example.data.ClipClassifier
import com.example.data.ClipContentType

/**
 * Builds the ClipData ClipBridge writes to the system clipboard. One-time codes are flagged as
 * sensitive so Android 13+ hides them in the clipboard preview and keyboard suggestions.
 */
fun newClipData(text: String): ClipData {
    val clip = ClipData.newPlainText("ClipBridge", text)
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
        ClipClassifier.classify(text) == ClipContentType.OTP
    ) {
        clip.description.extras = PersistableBundle().apply {
            putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true)
        }
    }
    return clip
}
