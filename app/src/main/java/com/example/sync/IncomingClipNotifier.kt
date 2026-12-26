package com.example.sync

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.example.MainActivity
import com.example.R
import com.example.data.ClipContentType
import com.example.data.ClipboardItem
import com.example.data.ImageClipCodec

/**
 * Shows a notification when a clip arrives from another device. When the clip wasn't copied
 * automatically (auto-paste off), it has a Copy button. Only the latest clip is shown.
 */
object IncomingClipNotifier {
    private const val CHANNEL_ID = "clipbridge_incoming_clips"
    private const val NOTIFICATION_ID = 2001
    private const val REQUEST_CODE_COPY = 1
    private const val PREVIEW_CHARS = 400

    fun createChannel(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val channel = NotificationChannel(
            CHANNEL_ID,
            context.getString(R.string.incoming_channel_name),
            NotificationManager.IMPORTANCE_DEFAULT
        ).apply {
            description = context.getString(R.string.incoming_channel_desc)
            setShowBadge(false)
        }
        context.getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
    }

    fun show(context: Context, clip: ClipboardItem, copied: Boolean) {
        if (!canPost(context)) return
        val device = clip.sourceDeviceName.ifBlank { "another device" }
        val title = if (copied) {
            context.getString(R.string.incoming_copied_title, device)
        } else {
            context.getString(R.string.incoming_new_title, device)
        }
        val openIntent = PendingIntent.getActivity(
            context,
            0,
            Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val builder = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_sync_notification)
            .setContentTitle(title)
            .setContentIntent(openIntent)
            .setAutoCancel(true)
            .setOnlyAlertOnce(false)
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)

        val image = clip.imageBytes
        if (image != null) {
            builder.setContentText(context.getString(R.string.incoming_image_text))
            ImageClipCodec.decodeSampled(image, 1024)?.let { bitmap ->
                builder.setLargeIcon(bitmap)
                builder.setStyle(NotificationCompat.BigPictureStyle().bigPicture(bitmap).bigLargeIcon(null as android.graphics.Bitmap?))
            }
        } else {
            val preview = clip.content.take(PREVIEW_CHARS)
            builder.setContentText(preview)
                .setStyle(NotificationCompat.BigTextStyle().bigText(preview))
            if (clip.parsedType == ClipContentType.OTP) {
                // Hide one-time codes on the lock screen.
                builder.setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
                    .setPublicVersion(
                        NotificationCompat.Builder(context, CHANNEL_ID)
                            .setSmallIcon(R.drawable.ic_sync_notification)
                            .setContentTitle(title)
                            .setContentText(context.getString(R.string.incoming_hidden_text))
                            .build()
                    )
            }
        }

        if (!copied && clip.id.isNotBlank()) {
            val actionIntent = Intent(context, ClipboardSyncService::class.java)
                .setAction(ClipboardSyncService.ACTION_COPY_CLIP)
                .putExtra(ClipboardSyncService.EXTRA_CLIP_ID, clip.id)
            val flags = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            val copyIntent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                PendingIntent.getForegroundService(context, REQUEST_CODE_COPY, actionIntent, flags)
            } else {
                PendingIntent.getService(context, REQUEST_CODE_COPY, actionIntent, flags)
            }
            builder.addAction(0, context.getString(R.string.incoming_copy_action), copyIntent)
        }

        runCatching { NotificationManagerCompat.from(context).notify(NOTIFICATION_ID, builder.build()) }
    }

    fun cancel(context: Context) {
        NotificationManagerCompat.from(context).cancel(NOTIFICATION_ID)
    }

    private fun canPost(context: Context): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED
}
