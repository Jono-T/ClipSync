package com.example.ui

import android.content.ClipboardManager
import android.content.Context
import android.net.Uri
import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.example.data.ClipClassifier
import com.example.data.ClipContentType
import com.example.data.ClipboardItem
import com.example.data.ClipboardRepository
import com.example.data.DevicePreferences
import com.example.data.ForwardedMessage
import com.example.data.ImageClipCodec
import com.example.data.LocalSyncConfig
import com.example.data.MessageRepository
import com.example.data.MessageSource
import com.example.data.PendingClipQueue
import com.example.data.SyncDevice
import com.example.sync.BridgeDiagnosticState
import com.example.sync.ClipContentReader
import com.example.sync.ClipboardSyncService
import com.example.sync.LocalClip
import com.example.sync.MessageForwardingStatus
import com.example.sync.SharedImageStore
import com.example.sync.ShizukuBridge
import com.example.sync.newClipData
import com.google.firebase.firestore.FirebaseFirestoreException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

sealed interface UiState<out T> {
    data object Loading : UiState<Nothing>
    data class Success<T>(val data: T) : UiState<T>
    data class Error(val message: String) : UiState<Nothing>
}

enum class ClipFilter(val label: String) {
    ALL("All"),
    PINNED("Pinned"),
    TEXT("Text"),
    URL("Links"),
    CODE("Code"),
    OTP("OTP"),
    IMAGES("Images")
}

data class SnackbarEvent(
    val message: String,
    val actionLabel: String? = null,
    val onAction: (() -> Unit)? = null
)

class MainViewModel(
    private val repository: ClipboardRepository,
    private val preferences: DevicePreferences,
    private val roomKey: String
) : ViewModel() {

    private val _searchQuery = MutableStateFlow("")
    val searchQuery: StateFlow<String> = _searchQuery.asStateFlow()

    private val _activeFilter = MutableStateFlow(ClipFilter.ALL)
    val activeFilter: StateFlow<ClipFilter> = _activeFilter.asStateFlow()

    private val _bridgeState = MutableStateFlow(BridgeDiagnosticState())
    val bridgeState: StateFlow<BridgeDiagnosticState> = _bridgeState.asStateFlow()

    private val _localClipboardPreview = MutableStateFlow("")
    val localClipboardPreview: StateFlow<String> = _localClipboardPreview.asStateFlow()

    private val _snackbarEvents = MutableSharedFlow<SnackbarEvent>(extraBufferCapacity = 8)
    val snackbarEvents = _snackbarEvents.asSharedFlow()

    /** Temporarily hidden clips awaiting Undo Snackbar timeout before remote deletion. */
    private val pendingDeletedIds = MutableStateFlow<Set<String>>(emptySet())
    private val pendingDeleteJobs = mutableMapOf<String, Job>()

    val localConfig: StateFlow<LocalSyncConfig> = preferences.configFlow
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(STOP_TIMEOUT_MILLIS),
            initialValue = LocalSyncConfig(roomKey = roomKey)
        )

    private val rawClipsState: StateFlow<UiState<List<ClipboardItem>>> = repository.observeClipsShared(roomKey)
        .map<List<ClipboardItem>, UiState<List<ClipboardItem>>> { UiState.Success(it) }
        .catch { error ->
            val firestoreError = generateSequence(error) { it.cause }
                .filterIsInstance<FirebaseFirestoreException>()
                .firstOrNull()
            if (firestoreError == null && error is CancellationException) throw error
            val rootError = firestoreError ?: error
            Log.w(TAG, "Error observing clips", rootError)
            emit(UiState.Error(rootError.message ?: "Failed to observe clipboard history"))
        }
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(STOP_TIMEOUT_MILLIS),
            initialValue = UiState.Loading
        )

    private val visibleClipsState: StateFlow<UiState<List<ClipboardItem>>> = combine(
        rawClipsState,
        pendingDeletedIds
    ) { state, hidden ->
        when (state) {
            is UiState.Success -> if (hidden.isEmpty()) state else UiState.Success(state.data.filterNot { it.id in hidden })
            else -> state
        }
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(STOP_TIMEOUT_MILLIS),
        initialValue = UiState.Loading
    )

    val hasAnyClips: StateFlow<Boolean> = visibleClipsState
        .map { (it as? UiState.Success)?.data?.isNotEmpty() == true }
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(STOP_TIMEOUT_MILLIS),
            initialValue = false
        )

    val filterCounts: StateFlow<Map<ClipFilter, Int>> = visibleClipsState
        .map { state ->
            val items = (state as? UiState.Success)?.data ?: return@map emptyMap()
            buildMap {
                put(ClipFilter.ALL, items.size)
                put(ClipFilter.PINNED, items.count { it.pinned })
                put(ClipFilter.TEXT, items.count { !it.isImage && it.parsedType == ClipContentType.TEXT })
                put(ClipFilter.URL, items.count { it.parsedType == ClipContentType.URL })
                put(ClipFilter.CODE, items.count { it.parsedType == ClipContentType.CODE })
                put(ClipFilter.OTP, items.count { it.parsedType == ClipContentType.OTP })
                put(ClipFilter.IMAGES, items.count { it.isImage })
            }
        }
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(STOP_TIMEOUT_MILLIS),
            initialValue = emptyMap()
        )

    val filteredClipsState: StateFlow<UiState<List<ClipboardItem>>> = combine(
        visibleClipsState,
        _searchQuery,
        _activeFilter
    ) { state, query, filter ->
        when (state) {
            is UiState.Loading -> UiState.Loading
            is UiState.Error -> state
            is UiState.Success -> {
                val q = query.trim().lowercase()
                val filtered = state.data.filter { item ->
                    val matchesFilter = when (filter) {
                        ClipFilter.ALL -> true
                        ClipFilter.PINNED -> item.pinned
                        ClipFilter.TEXT -> !item.isImage && item.parsedType == ClipContentType.TEXT
                        ClipFilter.URL -> item.parsedType == ClipContentType.URL
                        ClipFilter.CODE -> item.parsedType == ClipContentType.CODE
                        ClipFilter.OTP -> item.parsedType == ClipContentType.OTP
                        ClipFilter.IMAGES -> item.isImage
                    }
                    val matchesQuery = q.isEmpty() ||
                        item.content.lowercase().contains(q) ||
                        item.sourceDeviceName.lowercase().contains(q)
                    matchesFilter && matchesQuery
                }
                UiState.Success(filtered)
            }
        }
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(STOP_TIMEOUT_MILLIS),
        initialValue = UiState.Loading
    )

    val devicesState: StateFlow<UiState<List<SyncDevice>>> = repository.observeDevices(roomKey)
        .map<List<SyncDevice>, UiState<List<SyncDevice>>> { UiState.Success(it) }
        .catch { error ->
            val firestoreError = generateSequence(error) { it.cause }
                .filterIsInstance<FirebaseFirestoreException>()
                .firstOrNull()
            if (firestoreError == null && error is CancellationException) throw error
            val rootError = firestoreError ?: error
            Log.w(TAG, "Error observing devices", rootError)
            emit(UiState.Error(rootError.message ?: "Failed to observe paired devices"))
        }
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(STOP_TIMEOUT_MILLIS),
            initialValue = UiState.Loading
        )

    private fun emitMessage(message: String) {
        _snackbarEvents.tryEmit(SnackbarEvent(message))
    }

    fun initialize(context: Context) {
        refreshBridgeState(context)
        refreshLocalClipboardPreview(context)
        viewModelScope.launch {
            val config = preferences.getSnapshot()
            if (config.roomKey.isBlank()) return@launch
            val diag = ShizukuBridge.inspectState(context)
            repository.upsertDevice(
                roomKey = config.roomKey,
                deviceId = config.deviceId,
                deviceName = config.deviceName,
                syncEnabled = config.autoSyncEnabled,
                backgroundMode = diag.activeMode
            )
            if (config.autoSyncEnabled && !ClipboardSyncService.isRunning.value) {
                ClipboardSyncService.start(context.applicationContext)
            }
        }
    }

    fun updateSearchQuery(query: String) {
        _searchQuery.value = query
    }

    fun updateFilter(filter: ClipFilter) {
        _activeFilter.value = filter
    }

    fun clearFilters() {
        _searchQuery.value = ""
        _activeFilter.value = ClipFilter.ALL
    }

    fun refreshBridgeState(context: Context, message: String? = null) {
        _bridgeState.value = ShizukuBridge.inspectState(context, message)
    }

    fun refreshLocalClipboardPreview(context: Context) {
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val preview = runCatching {
            if (!cm.hasPrimaryClip()) ""
            else when (val clip = ClipContentReader.read(context, cm.primaryClip)) {
                is LocalClip.Text -> clip.text
                is LocalClip.Image -> IMAGE_PREVIEW
                null -> ""
            }
        }.getOrDefault("")
        _localClipboardPreview.value = preview
    }

    fun pushLocalClipboard(context: Context) {
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val local = runCatching { ClipContentReader.read(context, cm.primaryClip) }.getOrNull()
        if (local is LocalClip.Image) {
            pushImage(context, local.uri)
            return
        }
        refreshLocalClipboardPreview(context)
        val text = _localClipboardPreview.value
        if (text.isBlank()) {
            emitMessage("System clipboard is currently empty")
            return
        }
        pushClipText(context, text)
    }

    fun pushClipText(context: Context, content: String) {
        val appContext = context.applicationContext
        val trimmed = content.trim()
        if (trimmed.isEmpty()) {
            emitMessage("Clip content cannot be empty")
            return
        }
        viewModelScope.launch {
            val config = preferences.getSnapshot()
            val result = repository.pushClip(
                roomKey = roomKey,
                content = trimmed,
                sourceDeviceId = config.deviceId,
                sourceDeviceName = config.deviceName
            )
            if (result.isSuccess) {
                preferences.setLastSyncedHash(ClipClassifier.sha256Hex(trimmed))
                emitMessage("Synced to paired devices")
            } else {
                PendingClipQueue(appContext).enqueue(
                    roomKey = roomKey,
                    hash = ClipClassifier.sha256Hex(trimmed),
                    content = trimmed,
                    sourceDeviceId = config.deviceId,
                    sourceDeviceName = config.deviceName
                )
                emitMessage("Offline — queued to sync when reconnected")
            }
        }
    }

    fun pushImage(context: Context, uri: Uri) {
        val appContext = context.applicationContext
        viewModelScope.launch {
            emitMessage("Sending image…")
            val bytes = withContext(Dispatchers.IO) { ImageClipCodec.encodeForSync(appContext, uri) }
            if (bytes == null) {
                emitMessage("Couldn't read that image")
                return@launch
            }
            val config = preferences.getSnapshot()
            val result = repository.pushImage(roomKey, bytes, config.deviceId, config.deviceName)
            emitMessage(
                if (result.isSuccess) "Image synced to paired devices"
                else result.exceptionOrNull()?.localizedMessage ?: "Failed to sync image"
            )
        }
    }

    suspend fun loadFullImage(clip: ClipboardItem): ByteArray? =
        repository.loadFullImageBytes(roomKey, clip)

    /** Copies a clip (text or image) from the history onto this device's clipboard. */
    fun copyClip(context: Context, clip: ClipboardItem) {
        val appContext = context.applicationContext
        if (!clip.isImage) {
            copyToLocalClipboard(appContext, clip.content, "Copied from ${clip.sourceDeviceName}")
            return
        }
        viewModelScope.launch {
            val image = repository.loadFullImageBytes(roomKey, clip)
            if (image == null) {
                emitMessage("Couldn't load image")
                return@launch
            }
            withContext(Dispatchers.Main) {
                val cm = appContext.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                runCatching { cm.setPrimaryClip(SharedImageStore.clipDataFor(appContext, image)) }
                    .onSuccess { emitMessage("Image copied from ${clip.sourceDeviceName}") }
                    .onFailure { emitMessage("Couldn't copy image") }
            }
        }
    }

    fun copyToLocalClipboard(context: Context, content: String, label: String = "Copied to clipboard") {
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(newClipData(content))
        _localClipboardPreview.value = content
        emitMessage(label)
        viewModelScope.launch {
            preferences.setLastSyncedHash(ClipClassifier.sha256Hex(content))
        }
    }

    fun togglePin(clip: ClipboardItem) {
        viewModelScope.launch {
            val result = repository.togglePin(roomKey, clip.id, !clip.pinned)
            if (result.isFailure) {
                emitMessage(result.exceptionOrNull()?.localizedMessage ?: "Unable to update pin")
            }
        }
    }

    /** Soft-hides the clip and offers an Undo snackbar before deleting remotely. */
    fun deleteClipWithUndo(clipId: String) {
        if (clipId in pendingDeletedIds.value) return
        pendingDeletedIds.value = pendingDeletedIds.value + clipId
        val job = viewModelScope.launch {
            delay(UNDO_DELETE_DELAY_MS)
            commitDelete(clipId)
        }
        pendingDeleteJobs[clipId] = job
        _snackbarEvents.tryEmit(
            SnackbarEvent(
                message = "Clip deleted",
                actionLabel = "Undo",
                onAction = { undoDelete(clipId) }
            )
        )
    }

    private fun undoDelete(clipId: String) {
        pendingDeleteJobs.remove(clipId)?.cancel()
        pendingDeletedIds.value = pendingDeletedIds.value - clipId
    }

    private suspend fun commitDelete(clipId: String) {
        pendingDeleteJobs.remove(clipId)
        val result = repository.deleteClip(roomKey, clipId)
        pendingDeletedIds.value = pendingDeletedIds.value - clipId
        if (result.isFailure) {
            emitMessage(result.exceptionOrNull()?.localizedMessage ?: "Failed to delete clip")
        }
    }

    fun clearUnpinnedClips() {
        viewModelScope.launch {
            val result = repository.clearUnpinnedClips(roomKey)
            result.onSuccess { count ->
                emitMessage(
                    if (count == 0) "No unpinned clips to clear"
                    else "Cleared $count unpinned clips"
                )
            }.onFailure { err ->
                emitMessage(err.localizedMessage ?: "Failed to clear clips")
            }
        }
    }

    fun updateDeviceName(context: Context, newName: String) {
        val cleaned = newName.trim()
        if (cleaned.isEmpty()) return
        viewModelScope.launch {
            preferences.setDeviceName(cleaned)
            val config = preferences.getSnapshot()
            val diag = ShizukuBridge.inspectState(context)
            val res = repository.upsertDevice(
                roomKey = roomKey,
                deviceId = config.deviceId,
                deviceName = config.deviceName,
                syncEnabled = config.autoSyncEnabled,
                backgroundMode = diag.activeMode
            )
            if (res.isSuccess) {
                emitMessage("Device renamed to $cleaned")
            }
        }
    }

    fun setAutoSyncEnabled(context: Context, enabled: Boolean) {
        viewModelScope.launch {
            preferences.setAutoSyncEnabled(enabled)
            if (enabled) {
                ClipboardSyncService.start(context.applicationContext)
            } else {
                ClipboardSyncService.stop(context.applicationContext)
            }
            val config = preferences.getSnapshot()
            val diag = ShizukuBridge.inspectState(context)
            repository.upsertDevice(
                roomKey = roomKey,
                deviceId = config.deviceId,
                deviceName = config.deviceName,
                syncEnabled = enabled,
                backgroundMode = diag.activeMode
            )
        }
    }

    fun setNotifyIncoming(enabled: Boolean) {
        viewModelScope.launch { preferences.setNotifyIncoming(enabled) }
    }

    fun setForwardSms(enabled: Boolean) {
        viewModelScope.launch { preferences.setForwardSms(enabled) }
    }

    fun setForwardWhatsApp(enabled: Boolean) {
        viewModelScope.launch { preferences.setForwardWhatsApp(enabled) }
    }

    fun setAllowReplies(enabled: Boolean) {
        viewModelScope.launch { preferences.setAllowReplies(enabled) }
    }

    fun setForwardOtherApp(packageName: String, enabled: Boolean) {
        viewModelScope.launch { preferences.setForwardOtherApp(packageName, enabled) }
    }

    /** Sends a test message to the Chrome extension, so forwarding can be checked end to end. */
    fun sendTestMessage(context: Context) {
        val appContext = context.applicationContext
        viewModelScope.launch {
            try {
                val config = preferences.getSnapshot()
                val cipher = preferences.cipherForRoom(roomKey)
                    ?: throw IllegalStateException("This phone has no encryption key for its pairing. Re-enter the pairing code.")
                val now = System.currentTimeMillis()
                MessageRepository(appContext).pushMessage(
                    roomKey = roomKey,
                    cipher = cipher,
                    deviceId = config.deviceId,
                    message = ForwardedMessage(
                        packageName = appContext.packageName,
                        appLabel = "ClipBridge",
                        source = MessageSource.APP,
                        title = "Test message",
                        sender = config.deviceName,
                        isGroup = false,
                        text = "Message forwarding from ${config.deviceName} works.",
                        postedAt = now,
                        notificationKey = ""
                    ),
                    canReply = false
                )
                MessageForwardingStatus.noteForwarded()
                emitMessage("Test message sent. It should appear in Chrome now.")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                MessageForwardingStatus.noteError(e)
                emitMessage("Test failed: ${MessageForwardingStatus.describe(e)}")
            }
        }
    }

    fun setAutoCopyIncoming(enabled: Boolean) {
        viewModelScope.launch { preferences.setAutoCopyIncoming(enabled) }
    }

    fun deleteDevice(deviceId: String) {
        viewModelScope.launch {
            val result = repository.deleteDevice(roomKey, deviceId)
            if (result.isSuccess) {
                emitMessage("Device removed from pairing room")
            } else {
                emitMessage(result.exceptionOrNull()?.localizedMessage ?: "Failed to remove device")
            }
        }
    }

    fun createNewPairingRoom() {
        viewModelScope.launch {
            val updated = preferences.createNewPairingRoom()
            emitMessage("New pairing code: ${updated.pairingCode}")
        }
    }

    fun joinPairingRoom(rawCode: String, onError: (String) -> Unit = {}) {
        viewModelScope.launch {
            val result = preferences.joinPairingRoom(rawCode)
            result.onSuccess { updated ->
                emitMessage("Joined pairing code ${updated.pairingCode}")
            }.onFailure { err ->
                val msg = err.message ?: "Invalid pairing code"
                onError(msg)
                emitMessage(msg)
            }
        }
    }

    fun leavePairingRoom(context: Context) {
        viewModelScope.launch {
            ClipboardSyncService.stop(context.applicationContext)
            preferences.leavePairingRoom()
        }
    }

    fun activateViaShizuku(context: Context) {
        viewModelScope.launch {
            if (!ShizukuBridge.isShizukuRunning()) {
                refreshBridgeState(context, "Open Shizuku app and start the service first.")
                emitMessage("Shizuku service is not running")
                return@launch
            }
            if (!ShizukuBridge.hasShizukuPermission()) {
                ShizukuBridge.requestShizukuPermission()
                return@launch
            }
            val result = ShizukuBridge.grantBackgroundClipboardViaShizuku(context)
            result.onSuccess { msg ->
                refreshBridgeState(context, msg)
                emitMessage(msg)
                val config = preferences.getSnapshot()
                if (config.autoSyncEnabled) {
                    ClipboardSyncService.start(context.applicationContext)
                }
                val diag = ShizukuBridge.inspectState(context)
                repository.upsertDevice(
                    roomKey = roomKey,
                    deviceId = config.deviceId,
                    deviceName = config.deviceName,
                    syncEnabled = config.autoSyncEnabled,
                    backgroundMode = diag.activeMode
                )
            }.onFailure { err ->
                val msg = err.localizedMessage ?: "Failed to grant background access via Shizuku"
                refreshBridgeState(context, msg)
                emitMessage(msg)
            }
        }
    }

    fun testShizukuRead(context: Context) {
        viewModelScope.launch(Dispatchers.IO) {
            val text = ShizukuBridge.readClipboardViaShizuku(context.applicationContext)
            val err = ShizukuBridge.lastReadError
            val message = when {
                err != null -> err
                !text.isNullOrBlank() -> "Shizuku read OK (${text.take(28)})"
                else -> "Shizuku connected; clipboard is currently empty"
            }
            refreshBridgeState(context, message)
            emitMessage(message)
        }
    }

    override fun onCleared() {
        super.onCleared()
        // Commit any pending deletes if the screen/ViewModel is torn down before Undo expires.
        pendingDeleteJobs.keys.toList().forEach { id ->
            pendingDeleteJobs.remove(id)?.cancel()
        }
    }

    private companion object {
        const val TAG = "MainViewModel"
        const val STOP_TIMEOUT_MILLIS = 5000L
        const val UNDO_DELETE_DELAY_MS = 4500L
        const val IMAGE_PREVIEW = "[Image]"
    }
}
