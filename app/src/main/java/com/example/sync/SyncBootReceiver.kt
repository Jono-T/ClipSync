package com.example.sync

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.example.data.DevicePreferences
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

class SyncBootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) return
        val pendingResult = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                val config = DevicePreferences(context.applicationContext).getSnapshot()
                if (config.roomKey.isNotBlank() && config.autoSyncEnabled) {
                    ClipboardSyncService.start(context.applicationContext)
                }
            } finally {
                pendingResult.finish()
            }
        }
    }
}
