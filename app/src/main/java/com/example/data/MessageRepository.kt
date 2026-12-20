package com.example.data

import android.content.Context
import android.util.Log
import com.example.R
import com.google.firebase.Timestamp
import com.google.firebase.firestore.DocumentSnapshot
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.ListenerRegistration
import kotlinx.coroutines.tasks.await
import org.json.JSONObject

/**
 * Forwarded phone messages and the replies queued for them, end-to-end encrypted like clips.
 *
 *     syncRooms/{roomKey}/messages/{id}: roomKey, payload (encrypted JSON), sourceDeviceId,
 *                                        canReply, createdAt
 *     syncRooms/{roomKey}/replies/{id}:  roomKey, messageId, targetDeviceId, sourceDeviceId,
 *                                        payload (encrypted reply text), status, error,
 *                                        createdAt, updatedAt
 *
 * Which app, who sent it and what it says only ever exist inside the encrypted payload.
 */
class MessageRepository(private val db: FirebaseFirestore) {
    constructor(context: Context) : this(
        FirebaseFirestore.getInstance(context.applicationContext.getString(R.string.firestore_database_id))
    )

    private fun room(roomKey: String) = db.collection("syncRooms").document(roomKey)

    /** Uploads a message; returns its document id. */
    suspend fun pushMessage(
        roomKey: String,
        cipher: ClipCipher,
        deviceId: String,
        message: ForwardedMessage,
        canReply: Boolean
    ): String {
        val ref = room(roomKey).collection("messages").document()
        ref.set(
            mapOf(
                "roomKey" to roomKey,
                "payload" to cipher.encrypt(MessageCodec.encode(message)),
                "sourceDeviceId" to cleanId(deviceId),
                "canReply" to canReply,
                "createdAt" to FieldValue.serverTimestamp()
            )
        ).await()
        return ref.id
    }

    /** The notification was dismissed or answered on the phone, so it can't be replied to anymore. */
    suspend fun markNotReplyable(roomKey: String, messageIds: Collection<String>) {
        if (messageIds.isEmpty()) return
        val batch = db.batch()
        messageIds.forEach { batch.update(room(roomKey).collection("messages").document(it), "canReply", false) }
        batch.commit().await()
    }

    suspend fun readMessage(roomKey: String, cipher: ClipCipher, messageId: String): ForwardedMessage? {
        val snap = room(roomKey).collection("messages").document(messageId).get().await()
        val payload = snap.getString("payload") ?: return null
        return cipher.decrypt(payload)?.let { MessageCodec.decode(it) }
    }

    /** Calls [onReply] for each reply queued for this phone. */
    fun listenForQueuedReplies(
        roomKey: String,
        deviceId: String,
        onReply: (QueuedReply) -> Unit
    ): ListenerRegistration =
        room(roomKey).collection("replies")
            .whereEqualTo("targetDeviceId", cleanId(deviceId))
            .whereEqualTo("status", ReplyStatus.QUEUED.name)
            .addSnapshotListener { snap, error ->
                if (error != null) {
                    Log.w(TAG, "Reply listener failed", error)
                    return@addSnapshotListener
                }
                snap?.documents?.forEach { doc -> doc.toQueuedReply()?.let(onReply) }
            }

    suspend fun setReplyStatus(roomKey: String, replyId: String, status: ReplyStatus, error: String = "") {
        room(roomKey).collection("replies").document(replyId).update(
            mapOf(
                "status" to status.name,
                "error" to error.take(200),
                "updatedAt" to FieldValue.serverTimestamp()
            )
        ).await()
    }

    /** Deletes messages and replies older than [maxAgeMillis]. */
    suspend fun prune(roomKey: String, maxAgeMillis: Long) {
        val cutoff = Timestamp(java.util.Date(System.currentTimeMillis() - maxAgeMillis))
        for (name in listOf("messages", "replies")) {
            val old = room(roomKey).collection(name).whereLessThan("createdAt", cutoff).limit(400).get().await()
            if (old.isEmpty) continue
            val batch = db.batch()
            old.documents.forEach { batch.delete(it.reference) }
            batch.commit().await()
        }
    }

    private fun DocumentSnapshot.toQueuedReply(): QueuedReply? {
        val messageId = getString("messageId") ?: return null
        val payload = getString("payload") ?: return null
        val created = getTimestamp("createdAt", DocumentSnapshot.ServerTimestampBehavior.ESTIMATE)
        return QueuedReply(id, messageId, payload, created?.toDate()?.time ?: System.currentTimeMillis())
    }

    data class QueuedReply(val id: String, val messageId: String, val payload: String, val createdAt: Long)

    companion object {
        private const val TAG = "MessageRepository"
        fun cleanId(id: String) = id.replace(Regex("[^a-zA-Z0-9_\\-]"), "_").take(128).ifBlank { "android_device" }
    }
}

/** JSON inside the encrypted message payload. The Chrome extension reads the same fields. */
object MessageCodec {
    fun encode(m: ForwardedMessage): String = JSONObject()
        .put("v", 1)
        .put("app", m.packageName)
        .put("appLabel", m.appLabel)
        .put("source", m.source.name)
        .put("title", m.title)
        .put("sender", m.sender)
        .put("isGroup", m.isGroup)
        .put("text", m.text)
        .put("postedAt", m.postedAt)
        .put("key", m.notificationKey)
        .toString()

    fun decode(json: String): ForwardedMessage? = try {
        val o = JSONObject(json)
        ForwardedMessage(
            packageName = o.optString("app"),
            appLabel = o.optString("appLabel"),
            source = MessageSource.entries.firstOrNull { it.name == o.optString("source") } ?: MessageSource.APP,
            title = o.optString("title"),
            sender = o.optString("sender"),
            isGroup = o.optBoolean("isGroup"),
            text = o.optString("text"),
            postedAt = o.optLong("postedAt"),
            notificationKey = o.optString("key")
        )
    } catch (_: Exception) {
        null
    }
}
