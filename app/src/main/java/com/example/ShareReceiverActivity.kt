package com.example

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.lifecycle.lifecycleScope
import com.example.data.ClipClassifier
import com.example.data.ClipboardRepository
import com.example.data.DevicePreferences
import com.example.data.ImageClipCodec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * "Send to paired devices" in the Android share sheet. Sends shared text or an image to the
 * room without opening the app. This is also the reliable way to sync images, since Android
 * doesn't let background apps read copied images.
 */
class ShareReceiverActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState != null) {
            finish()
            return
        }
        val shared = intent
        lifecycleScope.launch {
            val message = runCatching { send(shared) }.getOrElse { it.localizedMessage ?: "Couldn't send" }
            Toast.makeText(applicationContext, message, Toast.LENGTH_SHORT).show()
            finish()
        }
    }

    private suspend fun send(intent: Intent): String {
        if (intent.action != Intent.ACTION_SEND) return "Nothing to send"
        val preferences = DevicePreferences(applicationContext)
        val config = preferences.getSnapshot()
        if (config.roomKey.isBlank()) return "Pair ClipBridge with another device first"
        val repository = ClipboardRepository(applicationContext)

        val type = intent.type.orEmpty()
        val imageUri = streamUri(intent)
        if (type.startsWith("image/") && imageUri != null) {
            val bytes = withContext(Dispatchers.IO) { ImageClipCodec.encodeForSync(applicationContext, imageUri) }
                ?: return "Couldn't read that image"
            repository.pushImage(config.roomKey, bytes, config.deviceId, config.deviceName).getOrThrow()
            return "Image sent to paired devices"
        }
        val text = intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString()?.trim().orEmpty()
        if (text.isEmpty()) return "Nothing to send"
        repository.pushClip(config.roomKey, text, config.deviceId, config.deviceName).getOrThrow()
        preferences.setLastSyncedHash(ClipClassifier.sha256Hex(text))
        return "Sent to paired devices"
    }

    private fun streamUri(intent: Intent): Uri? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(Intent.EXTRA_STREAM)
        }
}
