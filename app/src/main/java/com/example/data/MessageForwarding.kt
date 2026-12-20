package com.example.data

/** Which phone notifications are forwarded to the Chrome extension, and whether it may reply. */
data class MessageForwardingConfig(
    val forwardSms: Boolean = true,
    val forwardWhatsApp: Boolean = true,
    val allowReplies: Boolean = true,
    /** Package names of other apps whose message notifications are forwarded. */
    val enabledOtherApps: Set<String> = emptySet(),
    /** Apps that have posted message notifications on this phone: package name -> label. */
    val seenApps: Map<String, String> = emptyMap()
)

enum class MessageSource(val label: String) {
    SMS("SMS"),
    WHATSAPP("WhatsApp"),
    APP("App")
}

/** A message read from a phone notification. Encrypted as JSON before it leaves the phone. */
data class ForwardedMessage(
    val packageName: String,
    val appLabel: String,
    val source: MessageSource,
    /** Conversation or group name, or the sender for one-to-one chats. */
    val title: String,
    /** Who sent it; equals [title] in one-to-one chats. */
    val sender: String,
    val isGroup: Boolean,
    val text: String,
    val postedAt: Long,
    /** StatusBarNotification key, used to find the notification's reply action later. */
    val notificationKey: String
)

object MessageApps {
    val WHATSAPP_PACKAGES = setOf("com.whatsapp", "com.whatsapp.w4b")

    /** Common SMS apps; the phone's default SMS app is always treated as SMS too. */
    val SMS_PACKAGES = setOf(
        "com.google.android.apps.messaging",
        "com.samsung.android.messaging",
        "com.android.mms",
        "com.android.messaging",
        "com.oneplus.mms",
        "com.motorola.messaging",
        "com.sonyericsson.conversations",
        "com.textra",
        "com.verizon.messaging.vzmsgs"
    )

    private const val MAX_SEEN_APPS = 60
    private const val SEPARATOR = '|'

    fun sourceOf(packageName: String, defaultSmsPackage: String?): MessageSource = when {
        packageName in WHATSAPP_PACKAGES -> MessageSource.WHATSAPP
        packageName in SMS_PACKAGES || packageName == defaultSmsPackage -> MessageSource.SMS
        else -> MessageSource.APP
    }

    fun shouldForward(
        packageName: String,
        defaultSmsPackage: String?,
        config: MessageForwardingConfig
    ): Boolean = when (sourceOf(packageName, defaultSmsPackage)) {
        MessageSource.SMS -> config.forwardSms
        MessageSource.WHATSAPP -> config.forwardWhatsApp
        MessageSource.APP -> packageName in config.enabledOtherApps
    }

    fun encodeSeenApps(apps: Map<String, String>): Set<String> =
        apps.entries.take(MAX_SEEN_APPS).map { (pkg, label) ->
            pkg + SEPARATOR + label.replace(SEPARATOR, ' ').take(60)
        }.toSet()

    fun decodeSeenApps(raw: Set<String>): Map<String, String> =
        raw.mapNotNull { entry ->
            val i = entry.indexOf(SEPARATOR)
            if (i <= 0) null else entry.substring(0, i) to entry.substring(i + 1).ifBlank { entry.substring(0, i) }
        }.sortedBy { it.second.lowercase() }.toMap()
}

/** Status of a reply queued from the Chrome extension, as stored in Firestore. */
enum class ReplyStatus { QUEUED, SENDING, SENT, FAILED }
