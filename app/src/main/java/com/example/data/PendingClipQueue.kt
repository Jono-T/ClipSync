package com.example.data

import android.content.Context
import android.util.Log
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Lightweight persistent offline queue for outgoing text clips that failed to push while offline.
 * Stored in [Context.getNoBackupFilesDir] so queued clips are never backed up to the cloud.
 */
class PendingClipQueue(private val file: File) {
    constructor(context: Context) : this(File(context.applicationContext.noBackupFilesDir, FILE_NAME))

    data class Entry(
        val roomKey: String,
        val hash: String,
        val content: String,
        val sourceDeviceId: String,
        val sourceDeviceName: String,
        val attempts: Int = 0,
        val nextRetryAtMs: Long = 0L,
        val createdAtMs: Long = System.currentTimeMillis()
    )

    private val mutex = Mutex()

    suspend fun enqueue(
        roomKey: String,
        hash: String,
        content: String,
        sourceDeviceId: String,
        sourceDeviceName: String
    ) = mutex.withLock {
        val current = readUnlocked().filterNot { it.roomKey == roomKey && it.hash == hash }.toMutableList()
        current.add(
            Entry(
                roomKey = roomKey,
                hash = hash,
                content = ClipCipher.truncateUtf8(content),
                sourceDeviceId = sourceDeviceId,
                sourceDeviceName = sourceDeviceName,
                attempts = 0,
                nextRetryAtMs = System.currentTimeMillis() + INITIAL_BACKOFF_MS
            )
        )
        while (current.size > MAX_ENTRIES) current.removeAt(0)
        writeUnlocked(current)
    }

    suspend fun readyEntries(roomKey: String, nowMs: Long = System.currentTimeMillis()): List<Entry> =
        mutex.withLock {
            readUnlocked().filter { it.roomKey == roomKey && it.nextRetryAtMs <= nowMs }
        }

    suspend fun hasPending(roomKey: String): Boolean = mutex.withLock {
        readUnlocked().any { it.roomKey == roomKey }
    }

    suspend fun markSucceeded(roomKey: String, hash: String) = mutex.withLock {
        writeUnlocked(readUnlocked().filterNot { it.roomKey == roomKey && it.hash == hash })
    }

    suspend fun markFailed(roomKey: String, hash: String, nowMs: Long = System.currentTimeMillis()) = mutex.withLock {
        val updated = readUnlocked().mapNotNull { entry ->
            if (entry.roomKey != roomKey || entry.hash != hash) return@mapNotNull entry
            val nextAttempts = entry.attempts + 1
            if (nextAttempts > MAX_ATTEMPTS) return@mapNotNull null
            entry.copy(
                attempts = nextAttempts,
                nextRetryAtMs = nowMs + backoffMillis(nextAttempts)
            )
        }
        writeUnlocked(updated)
    }

    suspend fun clearForRoom(roomKey: String) = mutex.withLock {
        writeUnlocked(readUnlocked().filterNot { it.roomKey == roomKey })
    }

    suspend fun nextDelayMs(roomKey: String, nowMs: Long = System.currentTimeMillis()): Long? = mutex.withLock {
        val earliest = readUnlocked()
            .filter { it.roomKey == roomKey }
            .minOfOrNull { it.nextRetryAtMs }
            ?: return@withLock null
        (earliest - nowMs).coerceAtLeast(1_000L)
    }

    private fun readUnlocked(): List<Entry> {
        if (!file.exists()) return emptyList()
        return runCatching {
            val arr = JSONArray(file.readText())
            buildList(arr.length()) {
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val content = o.optString("content")
                    val roomKey = o.optString("roomKey")
                    val hash = o.optString("hash")
                    if (roomKey.isBlank() || hash.isBlank() || content.isBlank()) continue
                    add(
                        Entry(
                            roomKey = roomKey,
                            hash = hash,
                            content = content,
                            sourceDeviceId = o.optString("deviceId"),
                            sourceDeviceName = o.optString("deviceName"),
                            attempts = o.optInt("attempts", 0),
                            nextRetryAtMs = o.optLong("nextRetryAtMs", 0L),
                            createdAtMs = o.optLong("createdAtMs", 0L)
                        )
                    )
                }
            }
        }.getOrElse {
            Log.w(TAG, "Ignoring unreadable pending clip queue", it)
            emptyList()
        }
    }

    private fun writeUnlocked(entries: List<Entry>) {
        runCatching {
            if (entries.isEmpty()) {
                if (file.exists()) file.delete()
                return@runCatching
            }
            val arr = JSONArray()
            entries.forEach { e ->
                arr.put(
                    JSONObject()
                        .put("roomKey", e.roomKey)
                        .put("hash", e.hash)
                        .put("content", e.content)
                        .put("deviceId", e.sourceDeviceId)
                        .put("deviceName", e.sourceDeviceName)
                        .put("attempts", e.attempts)
                        .put("nextRetryAtMs", e.nextRetryAtMs)
                        .put("createdAtMs", e.createdAtMs)
                )
            }
            file.parentFile?.mkdirs()
            val tmp = File(file.parentFile, "${file.name}.tmp")
            tmp.writeText(arr.toString())
            if (!tmp.renameTo(file)) {
                file.writeText(arr.toString())
                tmp.delete()
            }
        }.onFailure { Log.w(TAG, "Failed to persist pending clip queue", it) }
    }

    companion object {
        private const val TAG = "PendingClipQueue"
        private const val FILE_NAME = "pending_clips.json"
        private const val MAX_ENTRIES = 25
        private const val MAX_ATTEMPTS = 8
        private const val INITIAL_BACKOFF_MS = 5_000L
        private const val MAX_BACKOFF_MS = 5 * 60 * 1000L

        fun backoffMillis(attempts: Int): Long {
            val shift = (attempts - 1).coerceIn(0, 8)
            return (INITIAL_BACKOFF_MS * (1L shl shift)).coerceAtMost(MAX_BACKOFF_MS)
        }
    }
}
