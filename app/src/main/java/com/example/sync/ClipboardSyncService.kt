package com.example.sync

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.example.MainActivity
import com.example.R
import android.net.ConnectivityManager
import android.net.Network
import com.example.data.ClipClassifier
import com.example.data.ClipHistoryPolicy
import com.example.data.ClipboardItem
import com.example.data.ClipboardRepository
import com.example.data.DevicePreferences
import com.example.data.ImageClipCodec
import com.example.data.LocalSyncConfig
import com.example.data.PendingClipQueue
import com.example.data.timestampMillis
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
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
    private lateinit var pendingQueue: PendingClipQueue
    private var connectivityManager: ConnectivityManager? = null
    private var networkCallbackRegistered = false

    private var remoteObserverJob: Job? = null
    private var heartbeatJob: Job? = null
    private var shizukuMonitorJob: Job? = null
    private var queueDrainJob: Job? = null
    private val drainSignal = Channel<Unit>(Channel.CONFLATED)

    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            drainSignal.trySend(Unit)
        }
    }

    @Volatile
    private var lastOutgoingHash: String = ""

    @Volatile
    private var lastIncomingHash: String = ""

    @Volatile
    private var initialSnapshotProcessed: Boolean = false

    @Volatile
    private var hasActiveRoom: Boolean = false

    /** Latest decrypted clips by id, so a notification's Copy button can find its clip. */
    @Volatile
    private var latestClipsById: Map<String, ClipboardItem> = emptyMap()

    /** Signalled by the Shizuku clipboard listener when the clipboard changes. */
    private val shizukuClipChanged = Channel<Unit>(Channel.CONFLATED)
    private var shizukuListener: ShizukuBridge.ClipListenerHandle? = null

    /** Set when the listener registered but missed a change; we then poll like before. */
    @Volatile
    private var shizukuListenerUnreliable: Boolean = false

    private val clipListener = ClipboardManager.OnPrimaryClipChangedListener {
        handleLocalClipboardChange()
    }

    override fun onCreate() {
        super.onCreate()
        clipboardManager = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        repository = ClipboardRepository.getInstance(applicationContext)
        preferences = DevicePreferences(applicationContext)
        pendingQueue = PendingClipQueue(applicationContext)
        connectivityManager = getSystemService(ConnectivityManager::class.java)
        runCatching {
            connectivityManager?.registerDefaultNetworkCallback(networkCallback)
            networkCallbackRegistered = true
        }
        createNotificationChannel()
        IncomingClipNotifier.createChannel(this)
        _isRunning.value = true
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopSyncService()
                return START_NOT_STICKY
            }
            ACTION_SYNC_NOW -> {
                handleLocalClipboardChange(forcePush = true)
            }
            ACTION_COPY_CLIP -> {
                intent.getStringExtra(EXTRA_CLIP_ID)?.let { copyClipFromNotification(it) }
            }
            ACTION_CAPTURE -> {
                // Opportunistic read (e.g. when the app gains focus): respect dedupe so an
                // unchanged clipboard is not re-pushed over newer clips from other devices.
                handleLocalClipboardChange(forcePush = false)
            }
        }

        try {
            startForeground(NOTIFICATION_ID, buildNotification())
        } catch (e: Exception) {
            // e.g. ForegroundServiceStartNotAllowedException when started from the background.
            // Stop quietly instead of letting the system crash the app.
            Log.w(TAG, "Not allowed to start in the foreground right now", e)
            stopSelf()
            return START_NOT_STICKY
        }
        attachClipboardListener()
        startShizukuBackgroundMonitor()
        startRemoteObserver()
        startQueueDrainer()
        startDeviceHeartbeat()
        return START_STICKY
    }

    /**
     * Android 15+ calls this when a time-limited foreground service type runs out of time. Our
     * type (specialUse) has no limit, but stop cleanly if the system ever asks: a service that
     * ignores this is crashed by the system.
     */
    override fun onTimeout(startId: Int, fgsType: Int) {
        Log.w(TAG, "Foreground service timed out (type=$fgsType); stopping")
        stopSyncService()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        super.onDestroy()
        runCatching { clipboardManager.removePrimaryClipChangedListener(clipListener) }
        if (networkCallbackRegistered) {
            runCatching { connectivityManager?.unregisterNetworkCallback(networkCallback) }
            networkCallbackRegistered = false
        }
        shizukuMonitorJob?.cancel()
        remoteObserverJob?.cancel()
        queueDrainJob?.cancel()
        heartbeatJob?.cancel()
        serviceScope.cancel()
        _isRunning.value = false
    }

    private fun attachClipboardListener() {
        runCatching {
            clipboardManager.removePrimaryClipChangedListener(clipListener)
            clipboardManager.addPrimaryClipChangedListener(clipListener)
        }.onFailure {
            Log.w(TAG, "Unable to attach primary clip listener", it)
        }
    }

    /**
     * Watches the clipboard through Shizuku while the app is in the background. It registers a
     * clipboard listener so it only reads when something changes; a slow safety read catches a
     * listener that never fires, and then it falls back to polling (only while the screen is on).
     */
    private fun startShizukuBackgroundMonitor() {
        if (shizukuMonitorJob?.isActive == true) return
        shizukuMonitorJob = serviceScope.launch {
            try {
                while (isActive) {
                    val ready = hasActiveRoom &&
                        ShizukuBridge.isShizukuRunning() &&
                        ShizukuBridge.hasShizukuPermission()
                    if (!ready) {
                        releaseShizukuListener()
                        delay(SHIZUKU_IDLE_CHECK_MS)
                        continue
                    }
                    if (shizukuListener == null && !shizukuListenerUnreliable) {
                        shizukuListener = ShizukuBridge.registerClipChangedListener {
                            shizukuClipChanged.trySend(Unit)
                        }
                        Log.i(TAG, if (shizukuListener != null) "Shizuku clip listener active" else "Shizuku clip listener unavailable; polling")
                    }
                    val listening = shizukuListener != null
                    val signalled = if (listening) {
                        withTimeoutOrNull(SHIZUKU_SAFETY_READ_MS) { shizukuClipChanged.receive() } != null
                    } else {
                        delay(if (isScreenOn()) SHIZUKU_POLL_MS else SHIZUKU_SCREEN_OFF_POLL_MS)
                        false
                    }
                    val clip = ClipContentReader.read(applicationContext, ShizukuBridge.readClipDataViaShizuku())
                        ?: continue
                    val pushed = processDetectedClip(clip, forcePush = false)
                    if (listening && !signalled && pushed) {
                        Log.w(TAG, "Clipboard changed without a listener callback; switching to polling")
                        shizukuListenerUnreliable = true
                        releaseShizukuListener()
                    }
                }
            } finally {
                releaseShizukuListener()
            }
        }
    }

    private fun releaseShizukuListener() {
        shizukuListener?.let { ShizukuBridge.unregisterClipChangedListener(it) }
        shizukuListener = null
    }

    private fun isScreenOn(): Boolean =
        runCatching { getSystemService(PowerManager::class.java).isInteractive }.getOrDefault(true)

    private fun handleLocalClipboardChange(forcePush: Boolean = false) {
        serviceScope.launch {
            val config = preferences.getSnapshot()
            if (config.roomKey.isBlank()) return@launch
            hasActiveRoom = true
            val clip = readCurrentClip() ?: return@launch
            processDetectedClip(clip, forcePush = forcePush)
        }
    }

    /** Pushes [clip] unless it was already synced. Returns true if something new was pushed. */
    private suspend fun processDetectedClip(clip: LocalClip, forcePush: Boolean): Boolean {
        val config = preferences.getSnapshot()
        if (config.roomKey.isBlank()) return false
        val hash = when (clip) {
            is LocalClip.Text -> ClipClassifier.sha256Hex(clip.text)
            is LocalClip.Image -> ClipClassifier.sha256Hex(clip.sourceKey)
        }
        if (!forcePush && (hash == lastIncomingHash || hash == lastOutgoingHash)) {
            return false
        }
        if (!forcePush && !config.autoSyncEnabled) return false
        if (!forcePush && config.lastSyncedHash == hash) {
            lastOutgoingHash = hash
            return false
        }

        val result = when (clip) {
            is LocalClip.Text -> repository.pushClip(
                roomKey = config.roomKey,
                content = clip.text,
                sourceDeviceId = config.deviceId,
                sourceDeviceName = config.deviceName
            )
            is LocalClip.Image -> {
                val bytes = withContext(Dispatchers.IO) {
                    ImageClipCodec.encodeForSync(applicationContext, clip.uri)
                }
                if (bytes == null) {
                    // Usually a URI we weren't granted (e.g. read via Shizuku in the background).
                    Log.i(TAG, "Couldn't read the copied image; open ClipBridge or share it to sync it")
                    return false
                }
                repository.pushImage(config.roomKey, bytes, config.deviceId, config.deviceName)
            }
        }
        if (result.isSuccess) {
            lastOutgoingHash = hash
            preferences.setLastSyncedHash(hash)
            if (clip is LocalClip.Text) {
                pendingQueue.markSucceeded(config.roomKey, hash)
            }
            _lastEventText.value = when (clip) {
                is LocalClip.Text -> "Synced copy (${clip.text.take(28)})"
                is LocalClip.Image -> "Synced image"
            }
            return true
        }
        if (clip is LocalClip.Text) {
            pendingQueue.enqueue(
                roomKey = config.roomKey,
                hash = hash,
                content = clip.text,
                sourceDeviceId = config.deviceId,
                sourceDeviceName = config.deviceName
            )
            drainSignal.trySend(Unit)
            _lastEventText.value = "Queued offline (${clip.text.take(22)})"
        }
        Log.w(TAG, "Failed to push clipboard for room=${config.roomKey.take(8)}")
        return false
    }

    private fun startQueueDrainer() {
        if (queueDrainJob?.isActive == true) return
        queueDrainJob = serviceScope.launch {
            while (isActive) {
                val config = preferences.getSnapshot()
                if (config.roomKey.isNotBlank()) {
                    val ready = pendingQueue.readyEntries(config.roomKey)
                    for (entry in ready) {
                        val res = repository.pushClip(
                            roomKey = entry.roomKey,
                            content = entry.content,
                            sourceDeviceId = entry.sourceDeviceId,
                            sourceDeviceName = entry.sourceDeviceName
                        )
                        if (res.isSuccess) {
                            pendingQueue.markSucceeded(entry.roomKey, entry.hash)
                            lastOutgoingHash = entry.hash
                            preferences.setLastSyncedHash(entry.hash)
                            _lastEventText.value = "Synced queued copy"
                        } else {
                            pendingQueue.markFailed(entry.roomKey, entry.hash)
                        }
                    }
                    val nextWait = pendingQueue.nextDelayMs(config.roomKey) ?: QUEUE_IDLE_WAIT_MS
                    withTimeoutOrNull(nextWait) { drainSignal.receive() }
                } else {
                    withTimeoutOrNull(QUEUE_IDLE_WAIT_MS) { drainSignal.receive() }
                }
            }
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
                            repository.observeClipsShared(roomKey).collectLatest { clips ->
                                latestClipsById = clips.associateBy { it.id }
                                val latest = clips
                                    .maxByOrNull { timestampMillis(it.updatedAt ?: it.createdAt) }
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
                                handleIncomingClip(latest, config)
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
        val overflow = ClipHistoryPolicy.overflowIds(clips, MAX_UNPINNED_CLIPS, MAX_UNPINNED_IMAGES)
        if (overflow.isEmpty()) return
        repository.deleteClips(roomKey, overflow).onFailure {
            Log.w(TAG, "Failed to prune ${overflow.size} old clips", it)
        }
    }

    /** Auto-copies and/or notifies for a clip that arrived from another device. */
    private suspend fun handleIncomingClip(clip: ClipboardItem, config: LocalSyncConfig) {
        if (clip.sourceDeviceId == config.deviceId) return
        if (clip.content.isBlank() && clip.imageBytes == null) return
        val hash = clip.contentHash.ifBlank { ClipClassifier.sha256Hex(clip.content) }
        if (hash == lastIncomingHash || hash == lastOutgoingHash) return
        lastIncomingHash = hash

        var copied = false
        if (config.autoCopyIncoming) {
            lastOutgoingHash = ""
            preferences.setLastSyncedHash(hash)
            copied = writeToSystemClipboard(config.roomKey, clip)
            if (copied) _lastEventText.value = "Received from ${clip.sourceDeviceName}"
        }
        if (config.notifyIncoming) {
            IncomingClipNotifier.show(applicationContext, clip, copied)
        }
    }

    private fun copyClipFromNotification(clipId: String) {
        serviceScope.launch {
            val clip = latestClipsById[clipId] ?: run {
                IncomingClipNotifier.cancel(applicationContext)
                return@launch
            }
            val config = preferences.getSnapshot()
            val hash = clip.contentHash.ifBlank { ClipClassifier.sha256Hex(clip.content) }
            lastIncomingHash = hash
            lastOutgoingHash = ""
            preferences.setLastSyncedHash(hash)
            if (writeToSystemClipboard(config.roomKey, clip)) {
                _lastEventText.value = "Copied from ${clip.sourceDeviceName}"
                IncomingClipNotifier.show(applicationContext, clip, copied = true)
            }
        }
    }

    /** Puts [clip] on this device's clipboard. Apps may set the clipboard from the background. */
    private suspend fun writeToSystemClipboard(roomKey: String, clip: ClipboardItem): Boolean {
        val image = if (clip.isImage) repository.loadFullImageBytes(roomKey, clip) else null
        if (image == null && !clip.isImage && ShizukuBridge.writeClipboardViaShizuku(clip.content)) return true
        val data = runCatching {
            if (image != null) {
                withContext(Dispatchers.IO) { SharedImageStore.clipDataFor(applicationContext, image) }
            } else {
                newClipData(clip.content)
            }
        }.getOrElse {
            Log.w(TAG, "Failed to prepare incoming clip for system clipboard", it)
            return false
        }
        return withContext(Dispatchers.Main) {
            runCatching {
                clipboardManager.setPrimaryClip(data)
                true
            }.getOrElse {
                Log.w(TAG, "Failed to write incoming clip to system clipboard", it)
                false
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
                delay(HEARTBEAT_INTERVAL_MS)
            }
        }
    }

    private fun readCurrentClip(): LocalClip? {
        ClipContentReader.read(applicationContext, ShizukuBridge.readClipDataViaShizuku())?.let { return it }
        return runCatching {
            if (!clipboardManager.hasPrimaryClip()) return@runCatching null
            ClipContentReader.read(applicationContext, clipboardManager.primaryClip)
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
        const val ACTION_COPY_CLIP = "com.example.sync.ACTION_COPY_CLIP"
        const val EXTRA_CLIP_ID = "clip_id"
        private const val MAX_UNPINNED_CLIPS = 200
        // Images are up to ~800 KB each in Firestore, so keep far fewer of them.
        private const val MAX_UNPINNED_IMAGES = 10
        private const val SHIZUKU_IDLE_CHECK_MS = 5_000L
        private const val SHIZUKU_SAFETY_READ_MS = 30_000L
        private const val SHIZUKU_POLL_MS = 1_000L
        private const val SHIZUKU_SCREEN_OFF_POLL_MS = 10_000L
        // "Last seen" only needs minute-level accuracy; 15 min cuts wakeups and Firestore writes.
        private const val HEARTBEAT_INTERVAL_MS = 15 * 60 * 1000L
        private const val QUEUE_IDLE_WAIT_MS = 30_000L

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
                if (_isRunning.value) {
                    context.startService(intent)
                } else {
                    ContextCompat.startForegroundService(context, intent)
                }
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
