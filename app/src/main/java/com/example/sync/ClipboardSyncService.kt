package com.example.sync

import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import android.os.SystemClock
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.example.MainActivity
import com.example.R
import com.example.data.ClipClassifier
import com.example.data.ClipHistoryPolicy
import com.example.data.ClipboardItem
import com.example.data.ClipboardRepository
import com.example.data.DevicePreferences
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

class ClipboardSyncService : Service() {
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private lateinit var clipboardManager: ClipboardManager
    private lateinit var repository: ClipboardRepository
    private lateinit var preferences: DevicePreferences

    private var remoteObserverJob: Job? = null
    private var heartbeatJob: Job? = null
    private var shizukuMonitorJob: Job? = null

    @Volatile
    private var lastOutgoingHash: String = ""

    @Volatile
    private var lastIncomingHash: String = ""

    @Volatile
    private var initialSnapshotProcessed: Boolean = false

    @Volatile
    private var userStoppedExplicitly: Boolean = false

    @Volatile
    private var hasActiveRoom: Boolean = false

    private val clipListener = ClipboardManager.OnPrimaryClipChangedListener {
        handleLocalClipboardChange()
    }

    override fun onCreate() {
        super.onCreate()
        clipboardManager = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        repository = ClipboardRepository(applicationContext)
        preferences = DevicePreferences(applicationContext)
        createNotificationChannel()
        _isRunning.value = true
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                userStoppedExplicitly = true
                stopSyncService()
                return START_NOT_STICKY
            }
            ACTION_SYNC_NOW -> {
                handleLocalClipboardChange(forcePush = true)
            }
            ACTION_CAPTURE -> {
                // Opportunistic read (e.g. when the app gains focus): respect dedupe so an
                // unchanged clipboard is not re-pushed over newer clips from other devices.
                handleLocalClipboardChange(forcePush = false)
            }
        }

        userStoppedExplicitly = false
        startForeground(NOTIFICATION_ID, buildNotification())
        attachClipboardListener()
        startShizukuBackgroundMonitor()
        startRemoteObserver()
        startDeviceHeartbeat()
        return START_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
        if (!userStoppedExplicitly && hasActiveRoom) {
            scheduleServiceRestart()
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        super.onDestroy()
        runCatching { clipboardManager.removePrimaryClipChangedListener(clipListener) }
        shizukuMonitorJob?.cancel()
        remoteObserverJob?.cancel()
        heartbeatJob?.cancel()
        serviceScope.cancel()
        _isRunning.value = false
    }

    private fun scheduleServiceRestart() {
        runCatching {
            val restartIntent = Intent(applicationContext, SyncRestartReceiver::class.java)
            val pendingIntent = PendingIntent.getBroadcast(
                applicationContext,
                2002,
                restartIntent,
                PendingIntent.FLAG_ONE_SHOT or PendingIntent.FLAG_IMMUTABLE
            )
            val alarmManager = getSystemService(Context.ALARM_SERVICE) as AlarmManager
            alarmManager.set(
                AlarmManager.ELAPSED_REALTIME_WAKEUP,
                SystemClock.elapsedRealtime() + 1500L,
                pendingIntent
            )
        }.onFailure {
            Log.w(TAG, "Unable to schedule service restart", it)
        }
    }

    private fun attachClipboardListener() {
        runCatching {
            clipboardManager.removePrimaryClipChangedListener(clipListener)
            clipboardManager.addPrimaryClipChangedListener(clipListener)
        }.onFailure {
            Log.w(TAG, "Unable to attach primary clip listener", it)
        }
    }

    private fun startShizukuBackgroundMonitor() {
        if (shizukuMonitorJob?.isActive == true) return
        shizukuMonitorJob = serviceScope.launch {
            while (isActive) {
                if (hasActiveRoom &&
                    ShizukuBridge.isShizukuRunning() &&
                    ShizukuBridge.hasShizukuPermission()
                ) {
                    val text = ShizukuBridge.readClipboardViaShizuku(applicationContext)
                    if (!text.isNullOrBlank()) {
                        processDetectedClipboardText(text, forcePush = false)
                    }
                }
                delay(1000L)
            }
        }
    }

    private fun handleLocalClipboardChange(forcePush: Boolean = false) {
        serviceScope.launch {
            val config = preferences.getSnapshot()
            if (config.roomKey.isBlank()) return@launch
            hasActiveRoom = true
            val text = readCurrentClipboardText() ?: return@launch
            processDetectedClipboardText(text, forcePush = forcePush)
        }
    }

    private suspend fun processDetectedClipboardText(text: String, forcePush: Boolean) {
        val config = preferences.getSnapshot()
        if (config.roomKey.isBlank()) return
        val hash = ClipClassifier.sha256Hex(text)
        if (!forcePush && (hash == lastIncomingHash || hash == lastOutgoingHash)) {
            return
        }
        if (!forcePush && !config.autoSyncEnabled) return
        if (!forcePush && config.lastSyncedHash == hash) {
            lastOutgoingHash = hash
            return
        }

        lastOutgoingHash = hash
        lastIncomingHash = ""
        val result = repository.pushClip(
            roomKey = config.roomKey,
            content = text,
            sourceDeviceId = config.deviceId,
            sourceDeviceName = config.deviceName
        )
        if (result.isSuccess) {
            preferences.setLastSyncedHash(hash)
            _lastEventText.value = "Synced copy (${text.take(28)})"
        } else {
            Log.w(TAG, "Failed to push clipboard for room=${config.roomKey.take(8)}")
        }
    }

    private fun startRemoteObserver() {
        if (remoteObserverJob?.isActive == true) return
        remoteObserverJob = serviceScope.launch {
            preferences.configFlow
                .map { it.roomKey }
                .distinctUntilChanged()
                .collectLatest { roomKey ->
                    hasActiveRoom = roomKey.isNotBlank()
                    initialSnapshotProcessed = false
                    lastIncomingHash = ""
                    lastOutgoingHash = ""
                    if (roomKey.isBlank()) return@collectLatest

                    while (isActive) {
                        try {
                            repository.observeClips(roomKey).collectLatest { clips ->
                                val latest = clips
                                    .maxByOrNull { (it.updatedAt ?: it.createdAt)?.toDate()?.time ?: 0L }
                                if (!initialSnapshotProcessed) {
                                    // Mark the first snapshot as seen even when the room is empty,
                                    // otherwise the first clip ever sent to a new room is skipped.
                                    initialSnapshotProcessed = true
                                    if (latest != null && latest.contentHash.isNotBlank()) {
                                        lastIncomingHash = latest.contentHash
                                    }
                                    pruneHistoryIfNeeded(roomKey, clips)
                                    return@collectLatest
                                }
                                if (latest == null) return@collectLatest
                                val config = preferences.getSnapshot()
                                applyRemoteClipIfNeeded(latest, config.deviceId, config.autoCopyIncoming)
                                pruneHistoryIfNeeded(roomKey, clips)
                            }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            Log.w(TAG, "Remote observer reconnecting after error", e)
                        }
                        delay(5000L)
                    }
                }
        }
    }

    /**
     * Keeps the room bounded: every unique copy creates a document, so without pruning the
     * history (and every snapshot the observers download) grows forever. Pinned clips are kept.
     */
    private suspend fun pruneHistoryIfNeeded(roomKey: String, clips: List<ClipboardItem>) {
        val overflow = ClipHistoryPolicy.overflowIds(clips, MAX_UNPINNED_CLIPS)
        if (overflow.isEmpty()) return
        repository.deleteClips(roomKey, overflow).onFailure {
            Log.w(TAG, "Failed to prune ${overflow.size} old clips", it)
        }
    }

    private suspend fun applyRemoteClipIfNeeded(
        clip: ClipboardItem,
        localDeviceId: String,
        autoCopyIncoming: Boolean
    ) {
        if (!autoCopyIncoming) return
        if (clip.sourceDeviceId == localDeviceId) return
        if (clip.content.isBlank()) return
        val hash = clip.contentHash.ifBlank { ClipClassifier.sha256Hex(clip.content) }
        if (hash == lastIncomingHash || hash == lastOutgoingHash) return

        lastIncomingHash = hash
        lastOutgoingHash = ""
        preferences.setLastSyncedHash(hash)

        val wroteViaShizuku = ShizukuBridge.writeClipboardViaShizuku(clip.content)
        if (wroteViaShizuku) {
            _lastEventText.value = "Received from ${clip.sourceDeviceName}"
            return
        }

        kotlinx.coroutines.withContext(Dispatchers.Main) {
            runCatching {
                clipboardManager.setPrimaryClip(ClipData.newPlainText("ClipBridge", clip.content))
                _lastEventText.value = "Received from ${clip.sourceDeviceName}"
            }.onFailure {
                Log.w(TAG, "Failed to write incoming clip to system clipboard", it)
            }
        }
    }

    private fun startDeviceHeartbeat() {
        if (heartbeatJob?.isActive == true) return
        heartbeatJob = serviceScope.launch {
            while (isActive) {
                val config = preferences.getSnapshot()
                hasActiveRoom = config.roomKey.isNotBlank()
                if (config.roomKey.isNotBlank()) {
                    val diag = ShizukuBridge.inspectState(applicationContext)
                    repository.upsertDevice(
                        roomKey = config.roomKey,
                        deviceId = config.deviceId,
                        deviceName = config.deviceName,
                        syncEnabled = config.autoSyncEnabled,
                        backgroundMode = diag.activeMode
                    )
                }
                delay(120_000L)
            }
        }
    }

    private fun readCurrentClipboardText(): String? {
        val shizukuText = ShizukuBridge.readClipboardViaShizuku(applicationContext)
        if (!shizukuText.isNullOrBlank()) return shizukuText
        return runCatching {
            if (!clipboardManager.hasPrimaryClip()) return@runCatching null
            val item = clipboardManager.primaryClip?.getItemAt(0) ?: return@runCatching null
            item.coerceToText(applicationContext)?.toString()?.takeIf { it.isNotBlank() }
        }.getOrNull()
    }

    private fun stopSyncService() {
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                getString(R.string.sync_service_channel_name),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = getString(R.string.sync_service_channel_desc)
                setShowBadge(false)
            }
            val manager = getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val syncNowIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, ClipboardSyncService::class.java).apply { action = ACTION_SYNC_NOW },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val stopIntent = PendingIntent.getService(
            this,
            2,
            Intent(this, ClipboardSyncService::class.java).apply { action = ACTION_STOP },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val diag = ShizukuBridge.inspectState(applicationContext)
        val modeLabel = diag.activeMode.label

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_sync_notification)
            .setContentTitle(getString(R.string.sync_service_notification_title))
            .setContentText("${getString(R.string.sync_service_notification_text)} • $modeLabel")
            .setContentIntent(openIntent)
            .setOngoing(true)
            .setSilent(true)
            .addAction(0, getString(R.string.sync_service_pull_action), syncNowIntent)
            .addAction(0, getString(R.string.sync_service_stop_action), stopIntent)
            .build()
    }

    companion object {
        private const val TAG = "ClipboardSyncService"
        private const val CHANNEL_ID = "clipbridge_sync_channel"
        private const val NOTIFICATION_ID = 1001
        const val ACTION_START = "com.example.sync.ACTION_START"
        const val ACTION_STOP = "com.example.sync.ACTION_STOP"
        const val ACTION_SYNC_NOW = "com.example.sync.ACTION_SYNC_NOW"
        const val ACTION_CAPTURE = "com.example.sync.ACTION_CAPTURE"
        private const val MAX_UNPINNED_CLIPS = 200

        private val _isRunning = MutableStateFlow(false)
        val isRunning = _isRunning.asStateFlow()

        private val _lastEventText = MutableStateFlow<String?>(null)
        val lastEventText = _lastEventText.asStateFlow()

        fun start(context: Context) {
            val intent = Intent(context, ClipboardSyncService::class.java).apply {
                action = ACTION_START
            }
            runCatching {
                ContextCompat.startForegroundService(context, intent)
            }.onFailure {
                Log.w(TAG, "Failed to start foreground sync service", it)
            }
        }

        fun stop(context: Context) {
            val intent = Intent(context, ClipboardSyncService::class.java).apply {
                action = ACTION_STOP
            }
            runCatching {
                context.startService(intent)
            }
        }

        /** Reads the clipboard and pushes it only if it changed since the last sync. */
        fun captureIfChanged(context: Context) {
            val intent = Intent(context, ClipboardSyncService::class.java).apply {
                action = ACTION_CAPTURE
            }
            runCatching {
                ContextCompat.startForegroundService(context, intent)
            }
        }

        fun syncNow(context: Context) {
            val intent = Intent(context, ClipboardSyncService::class.java).apply {
                action = ACTION_SYNC_NOW
            }
            runCatching {
                ContextCompat.startForegroundService(context, intent)
            }
        }
    }
}
