package com.example.sync

import android.app.Notification
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.provider.Telephony
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.RemoteInput
import androidx.core.os.BundleCompat
import com.example.data.DevicePreferences
import com.example.data.ForwardedMessage
import com.example.data.LocalSyncConfig
import com.example.data.MessageApps
import com.example.data.MessageRepository
import com.example.data.MessageSource
import com.example.data.ReplyStatus
import com.google.firebase.firestore.ListenerRegistration
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Forwards message notifications (SMS, WhatsApp, and any other apps the user picks) to the
 * paired Chrome extension, and answers replies queued there through the notification's own
 * quick-reply action. Android keeps a notification listener bound while access is granted, so
 * this also hosts the Firestore listener for queued replies.
 */
class MessageListenerService : NotificationListenerService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private lateinit var preferences: DevicePreferences
    private lateinit var repository: MessageRepository

    @Volatile private var config = LocalSyncConfig()
    @Volatile private var deviceId = ""
    private var configJob: Job? = null
    private var replyRegistration: ListenerRegistration? = null
    private var replyListenerFor: String? = null

    /** Newest forwarded message time per notification, so re-posted history isn't sent twice. */
    private val lastForwardedAt = ConcurrentHashMap<String, Long>()
    /** For notifications without MessagingStyle: the last forwarded title+text per notification. */
    private val lastForwardedText = ConcurrentHashMap<String, String>()
    /** Message documents per notification key, to mark them unanswerable when it goes away. */
    private val messageIdsByKey = ConcurrentHashMap<String, MutableList<String>>()
    /** Monotonic generation per key so an in-flight push after removal won't re-create an entry. */
    private val keyGenerations = ConcurrentHashMap<String, Long>()
    private val generationSeq = AtomicLong(0L)
    /** Coalesces notifications received before settings finish loading. */
    private val pendingStartupNotifications = ConcurrentHashMap<String, StatusBarNotification>()
    private val waitingForConfig = AtomicBoolean(false)
    /** Bounded set of recently handled reply IDs to prevent unbounded memory growth. */
    private val handledReplies = LinkedHashMap<String, Boolean>(64, 0.75f, false)
    @Volatile private var lastPruneAt = 0L

    override fun onCreate() {
        super.onCreate()
        preferences = DevicePreferences(applicationContext)
        repository = MessageRepository(applicationContext)
    }

    override fun onListenerConnected() {
        super.onListenerConnected()
        MessageForwardingStatus.setConnected(true)
        configJob?.cancel()
        configJob = scope.launch {
            deviceId = preferences.ensureDeviceId()
            preferences.configFlow.collect { cfg ->
                config = cfg
                updateReplyListener(cfg)
            }
        }
    }

    override fun onListenerDisconnected() {
        MessageForwardingStatus.setConnected(false)
        configJob?.cancel()
        stopReplyListener()
        super.onListenerDisconnected()
    }

    override fun onDestroy() {
        MessageForwardingStatus.setConnected(false)
        stopReplyListener()
        scope.cancel()
        super.onDestroy()
    }

    // ---------- forwarding ----------

    override fun onNotificationPosted(sbn: StatusBarNotification) {
        if (sbn.packageName == packageName || sbn.isOngoing) return
        // The settings load asynchronously when the listener connects; wait for them briefly
        // rather than dropping the first notification.
        if (!config.loaded) {
            pendingStartupNotifications[sbn.key] = sbn
            if (waitingForConfig.compareAndSet(false, true)) {
                scope.launch {
                    try {
                        withTimeoutOrNull(5_000) { preferences.configFlow.first { it.loaded } }?.let { config = it }
                        val pending = pendingStartupNotifications.values.toList()
                        pendingStartupNotifications.clear()
                        if (config.loaded) pending.forEach { onNotificationPosted(it) }
                    } finally {
                        waitingForConfig.set(false)
                    }
                }
            }
            return
        }
        val cfg = config
        if (cfg.roomKey.isBlank()) {
            MessageForwardingStatus.noteNotification("${sbn.packageName}: this phone isn't paired")
            return
        }
        val notification = sbn.notification ?: return
        if (notification.flags and Notification.FLAG_GROUP_SUMMARY != 0) return

        val pkg = sbn.packageName
        val defaultSms = defaultSmsPackage()
        val source = MessageApps.sourceOf(pkg, defaultSms)
        val label = appLabel(pkg, notification)
        val messages = extractMessages(sbn, notification, source, label)
        if (messages.isEmpty()) return

        val summary = if (source == MessageSource.APP) label else source.label
        if (!MessageApps.shouldForward(pkg, defaultSms, cfg.messageForwarding)) {
            MessageForwardingStatus.noteNotification("$summary: not turned on below")
            // Offer the app as a toggle in settings.
            if (source == MessageSource.APP) scope.launch { preferences.rememberMessageApp(pkg, label) }
            return
        }

        val canReply = cfg.messageForwarding.allowReplies && findReplyAction(notification) != null
        val roomKey = cfg.roomKey
        val sbnKey = sbn.key
        val generation = generationSeq.incrementAndGet()
        keyGenerations[sbnKey] = generation
        MessageForwardingStatus.noteNotification("$summary · ${messages.last().title}: forwarding")
        scope.launch {
            val cipher = preferences.cipherForRoom(roomKey)
            if (cipher == null) {
                MessageForwardingStatus.noteError("This phone has no encryption key for its pairing. Re-enter the pairing code.")
                return@launch
            }
            if (deviceId.isBlank()) deviceId = preferences.ensureDeviceId()
            for (message in messages) {
                try {
                    val id = repository.pushMessage(roomKey, cipher, deviceId, message, canReply)
                    MessageForwardingStatus.noteForwarded()
                    if (keyGenerations[sbnKey] == generation) {
                        val list = messageIdsByKey.computeIfAbsent(sbnKey) { mutableListOf() }
                        synchronized(list) {
                            list.add(id)
                            if (list.size > 50) list.removeAt(0)
                        }
                    } else if (canReply) {
                        // Notification was dismissed while pushMessage was in flight.
                        runCatching { repository.markNotReplyable(roomKey, listOf(id)) }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w(TAG, "Couldn't forward message", e)
                    MessageForwardingStatus.noteError(e)
                }
            }
            pruneOccasionally(roomKey)
        }
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification) {
        pendingStartupNotifications.remove(sbn.key)
        keyGenerations.remove(sbn.key)
        lastForwardedAt.remove(sbn.key)
        lastForwardedText.remove(sbn.key)
        val ids = messageIdsByKey.remove(sbn.key) ?: return
        val roomKey = config.roomKey.ifBlank { return }
        scope.launch {
            runCatching { repository.markNotReplyable(roomKey, synchronized(ids) { ids.toList() }) }
                .onFailure { Log.w(TAG, "Couldn't mark messages unanswerable", it) }
        }
    }

    private fun extractMessages(
        sbn: StatusBarNotification,
        notification: Notification,
        source: MessageSource,
        label: String
    ): List<ForwardedMessage> {
        val extras = notification.extras ?: Bundle()
        val key = sbn.key
        val style = NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(notification)
        if (style != null) {
            val isGroup = style.isGroupConversation
            val conversation = style.conversationTitle?.toString()
                ?: extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()
            // A null person means the phone's owner (e.g. a reply we just sent): skip those.
            val incoming = style.messages.filter { it.person != null && !it.text.isNullOrBlank() }
            if (incoming.isEmpty()) return emptyList()
            val last = lastForwardedAt[key]
            val fresh = if (last == null) {
                // First sighting: only the newest message, and only if it's recent.
                listOf(incoming.last()).filter { System.currentTimeMillis() - it.timestamp < FIRST_SIGHT_WINDOW_MS }
            } else {
                incoming.filter { it.timestamp > last }.takeLast(MAX_PER_UPDATE)
            }
            lastForwardedAt[key] = maxOf(last ?: 0L, incoming.maxOf { it.timestamp })
            return fresh.map { msg ->
                val sender = msg.person?.name?.toString().orEmpty().ifBlank { conversation ?: label }
                ForwardedMessage(
                    packageName = sbn.packageName,
                    appLabel = label,
                    source = source,
                    title = (if (isGroup) conversation else null)?.ifBlank { null } ?: sender,
                    sender = sender,
                    isGroup = isGroup,
                    text = msg.text.toString().take(MAX_TEXT),
                    postedAt = msg.timestamp.takeIf { it > 0 } ?: sbn.postTime,
                    notificationKey = key
                ).trimmed()
            }
        }

        val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty()
        val text = (extras.getCharSequence(Notification.EXTRA_BIG_TEXT)
            ?: extras.getCharSequence(Notification.EXTRA_TEXT))?.toString().orEmpty()
        if (text.isBlank()) return emptyList()
        val signature = "$title\u0000$text"
        if (lastForwardedText.put(key, signature) == signature) return emptyList()
        val sender = title.ifBlank { label }
        return listOf(
            ForwardedMessage(
                packageName = sbn.packageName,
                appLabel = label,
                source = source,
                title = sender,
                sender = sender,
                isGroup = false,
                text = text.take(MAX_TEXT),
                postedAt = sbn.postTime,
                notificationKey = key
            ).trimmed()
        )
    }

    private fun ForwardedMessage.trimmed() = copy(
        title = title.take(200),
        sender = sender.take(200),
        appLabel = appLabel.take(60)
    )

    private suspend fun pruneOccasionally(roomKey: String) {
        val now = System.currentTimeMillis()
        if (now - lastPruneAt < PRUNE_EVERY_MS) return
        lastPruneAt = now
        runCatching { repository.prune(roomKey, KEEP_MESSAGES_MS) }
            .onFailure { Log.w(TAG, "Couldn't prune old messages", it) }
    }

    private fun defaultSmsPackage(): String? =
        runCatching { Telephony.Sms.getDefaultSmsPackage(this) }.getOrNull()

    private fun appLabel(pkg: String, notification: Notification): String {
        val pm = packageManager
        runCatching { return pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString() }
        // Package visibility can hide other apps; notifications carry their app's info.
        notification.extras?.let { extras ->
            BundleCompat.getParcelable(extras, "android.appInfo", ApplicationInfo::class.java)
                ?.let { info -> runCatching { return info.loadLabel(pm).toString() } }
        }
        return pkg
    }

    // ---------- replies ----------

    private fun updateReplyListener(cfg: LocalSyncConfig) {
        val wanted = if (cfg.loaded && cfg.roomKey.isNotBlank() && deviceId.isNotBlank()) {
            "${cfg.roomKey}/$deviceId"
        } else {
            null
        }
        if (wanted == replyListenerFor) return
        stopReplyListener()
        if (wanted == null) return
        replyListenerFor = wanted
        val roomKey = cfg.roomKey
        replyRegistration = repository.listenForQueuedReplies(roomKey, deviceId) { reply ->
            if (markReplyHandled(reply.id)) scope.launch { handleReply(roomKey, reply) }
        }
    }

    private fun markReplyHandled(replyId: String): Boolean {
        synchronized(handledReplies) {
            if (handledReplies.containsKey(replyId)) return false
            handledReplies[replyId] = true
            while (handledReplies.size > MAX_HANDLED_REPLIES) {
                val eldest = handledReplies.entries.iterator()
                if (eldest.hasNext()) {
                    eldest.next()
                    eldest.remove()
                }
            }
            return true
        }
    }

    private fun stopReplyListener() {
        replyRegistration?.remove()
        replyRegistration = null
        replyListenerFor = null
    }

    private suspend fun handleReply(roomKey: String, reply: MessageRepository.QueuedReply) {
        val error: String? = try {
            sendReply(roomKey, reply)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Reply failed", e)
            "Couldn't send: ${e.message ?: e.javaClass.simpleName}"
        }
        runCatching {
            if (error == null) repository.setReplyStatus(roomKey, reply.id, ReplyStatus.SENT)
            else repository.setReplyStatus(roomKey, reply.id, ReplyStatus.FAILED, error)
        }.onFailure { Log.w(TAG, "Couldn't update reply status", it) }
    }

    /** Fires the notification's quick-reply action. Returns null on success, else why it failed. */
    private suspend fun sendReply(roomKey: String, reply: MessageRepository.QueuedReply): String? {
        if (!config.messageForwarding.allowReplies) return "Replies from Chrome are turned off on the phone"
        if (System.currentTimeMillis() - reply.createdAt > REPLY_TIMEOUT_MS) return "Timed out"
        repository.setReplyStatus(roomKey, reply.id, ReplyStatus.SENDING)
        val cipher = preferences.cipherForRoom(roomKey) ?: return "This phone is no longer paired"
        val text = cipher.decrypt(reply.payload)?.trim().orEmpty()
        if (text.isEmpty()) return "Couldn't read the reply"
        val message = repository.readMessage(roomKey, cipher, reply.messageId) ?: return "Message no longer exists"
        val sbn = runCatching { activeNotifications }.getOrNull()
            ?.firstOrNull { it.key == message.notificationKey }
            ?: return "notification expired"
        val action = findReplyAction(sbn.notification) ?: return "notification expired"
        val inputs = action.remoteInputs ?: return "notification expired"
        val pendingIntent = action.actionIntent ?: return "notification expired"
        val intent = Intent().addFlags(Intent.FLAG_RECEIVER_FOREGROUND)
        val results = Bundle().apply { inputs.forEach { putCharSequence(it.resultKey, text) } }
        RemoteInput.addResultsToIntent(inputs, intent, results)
        try {
            pendingIntent.send(this, 0, intent)
        } catch (_: android.app.PendingIntent.CanceledException) {
            return "notification expired"
        }
        return null
    }

    companion object {
        private const val TAG = "MessageListener"
        private const val MAX_TEXT = 4000
        private const val MAX_PER_UPDATE = 5
        private const val FIRST_SIGHT_WINDOW_MS = 10 * 60 * 1000L
        private const val REPLY_TIMEOUT_MS = 15 * 60 * 1000L
        private const val PRUNE_EVERY_MS = 6 * 60 * 60 * 1000L
        private const val KEEP_MESSAGES_MS = 3 * 24 * 60 * 60 * 1000L
        private const val MAX_HANDLED_REPLIES = 500

        fun findReplyAction(notification: Notification): NotificationCompat.Action? {
            val actions = (0 until NotificationCompat.getActionCount(notification))
                .mapNotNull { NotificationCompat.getAction(notification, it) } +
                NotificationCompat.WearableExtender(notification).actions
            val replyable = actions.filter { action ->
                action.actionIntent != null && action.remoteInputs?.any { it.allowFreeFormInput } == true
            }
            return replyable.firstOrNull { it.semanticAction == NotificationCompat.Action.SEMANTIC_ACTION_REPLY }
                ?: replyable.firstOrNull()
        }

        /**
         * Asks Android to reconnect the listener. Android often leaves it disconnected after the
         * app is updated or killed, even though access is still granted; toggling the component
         * forces a fresh bind where requestRebind alone isn't enough.
         */
        fun restartListener(context: Context) {
            val component = ComponentName(context, MessageListenerService::class.java)
            val pm = context.packageManager
            runCatching {
                pm.setComponentEnabledSetting(component, PackageManager.COMPONENT_ENABLED_STATE_DISABLED, PackageManager.DONT_KILL_APP)
                pm.setComponentEnabledSetting(component, PackageManager.COMPONENT_ENABLED_STATE_ENABLED, PackageManager.DONT_KILL_APP)
            }.onFailure { Log.w(TAG, "Couldn't toggle the listener component", it) }
            runCatching { requestRebind(component) }
                .onFailure { Log.w(TAG, "requestRebind failed", it) }
        }

        fun hasNotificationAccess(context: Context): Boolean =
            NotificationManagerCompat.getEnabledListenerPackages(context).contains(context.packageName)

        /** Opens Android's notification access screen, on this app's own entry where supported. */
        fun openAccessSettings(context: Context) {
            val component = ComponentName(context, MessageListenerService::class.java)
            val detail = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                Intent(Settings.ACTION_NOTIFICATION_LISTENER_DETAIL_SETTINGS)
                    .putExtra(Settings.EXTRA_NOTIFICATION_LISTENER_COMPONENT_NAME, component.flattenToString())
            } else {
                null
            }
            val list = Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)
            for (intent in listOfNotNull(detail, list)) {
                val ok = runCatching {
                    context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                }.isSuccess
                if (ok) return
            }
        }
    }
}
