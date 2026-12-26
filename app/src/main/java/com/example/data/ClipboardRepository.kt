package com.example.data

import android.content.Context
import com.example.BuildConfig
import com.example.R
import com.google.firebase.Timestamp
import com.google.firebase.firestore.DocumentSnapshot
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.FirebaseFirestoreException
import com.google.firebase.firestore.snapshots
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.shareIn
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap

class ClipboardRepository(
    private val db: FirebaseFirestore,
    /** Returns the end-to-end cipher for a room, or null if this device has no key for it. */
    private val cipherProvider: suspend (roomKey: String) -> ClipCipher?
) {
    constructor(context: Context) : this(
        FirebaseFirestore.getInstance(
            context.applicationContext.getString(R.string.firestore_database_id)
        ),
        DevicePreferences(context.applicationContext)::cipherForRoom
    )

    private data class DecryptedCacheEntry(
        val rawContent: String,
        val decrypted: ClipboardItem?
    )

    private val sharedScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val sharedClipFlows = ConcurrentHashMap<String, Flow<List<ClipboardItem>>>()
    private val decryptCaches = ConcurrentHashMap<String, ConcurrentHashMap<String, DecryptedCacheEntry>>()
    private val registeredDevices = ConcurrentHashMap.newKeySet<String>()

    private suspend fun requireCipher(validKey: String): ClipCipher =
        cipherProvider(validKey)
            ?: throw IllegalStateException("Missing encryption key for this room. Re-enter the pairing code.")

    /** Swaps the encrypted payload for plaintext; drops clips that don't decrypt with our key. */
    private fun decryptItem(item: ClipboardItem, cipher: ClipCipher): ClipboardItem? {
        cipher.decryptThumbnail(item.content)?.let { thumbBytes ->
            return item.copy(
                content = "",
                // Keep server contentHash (the keyed hash of the full image) or fallback to thumb hash.
                contentHash = item.contentHash.ifBlank { ClipClassifier.sha256Hex(thumbBytes) },
                contentType = ClipContentType.IMAGE.name,
                imageBytes = thumbBytes,
                hasExternalBlob = true
            )
        }
        cipher.decryptBytes(item.content)?.let { bytes ->
            return item.copy(
                content = "",
                contentHash = ClipClassifier.sha256Hex(bytes),
                contentType = ClipContentType.IMAGE.name,
                imageBytes = bytes,
                hasExternalBlob = false
            )
        }
        val plaintext = cipher.decrypt(item.content) ?: return null
        return item.copy(
            content = plaintext,
            // Callers compare against SHA-256 of local clipboard text, so expose that locally;
            // the server only ever sees the keyed hash.
            contentHash = ClipClassifier.sha256Hex(plaintext),
            contentType = ClipClassifier.classify(plaintext).name,
            hasExternalBlob = false
        )
    }

    private fun decodeSnapshot(
        validKey: String,
        docs: List<ClipboardItem>,
        cipher: ClipCipher
    ): List<ClipboardItem> {
        val cache = decryptCaches.getOrPut(validKey) { ConcurrentHashMap() }
        val seenIds = HashSet<String>(docs.size * 2)
        val out = ArrayList<ClipboardItem>(docs.size)
        for (raw in docs) {
            seenIds.add(raw.id)
            val cached = cache[raw.id]
            val decrypted = if (cached != null && cached.rawContent == raw.content) {
                cached.decrypted?.copy(
                    id = raw.id,
                    roomKey = raw.roomKey,
                    sourceDeviceId = raw.sourceDeviceId,
                    sourceDeviceName = raw.sourceDeviceName,
                    pinned = raw.pinned,
                    createdAt = raw.createdAt,
                    updatedAt = raw.updatedAt
                )
            } else {
                decryptItem(raw, cipher).also { entry ->
                    cache[raw.id] = DecryptedCacheEntry(raw.content, entry)
                }
            }
            if (decrypted != null) out.add(decrypted)
        }
        cache.keys.retainAll(seenIds)
        out.sortWith(
            compareByDescending<ClipboardItem> { it.pinned }
                .thenByDescending { timestampMillis(it.updatedAt ?: it.createdAt) }
        )
        return out
    }

    private fun validateRoomKey(roomKey: String): String {
        val clean = roomKey.trim().lowercase()
        require(ROOM_KEY_REGEX.matches(clean)) { "Device is not paired to a valid sync room." }
        return clean
    }

    /**
     * Shares a single Firestore listener & decryption pipeline across the foreground service and
     * ViewModel so image clips aren't downloaded or decrypted twice when the app is open.
     */
    fun observeClipsShared(roomKey: String): Flow<List<ClipboardItem>> {
        val validKey = validateRoomKey(roomKey)
        return sharedClipFlows.getOrPut(validKey) {
            observeClips(validKey).shareIn(
                scope = sharedScope,
                started = SharingStarted.WhileSubscribed(stopTimeoutMillis = 5_000L, replayExpirationMillis = 0L),
                replay = 1
            )
        }
    }

    fun observeClips(roomKey: String): Flow<List<ClipboardItem>> = flow {
        val validKey = validateRoomKey(roomKey)
        val path = "syncRooms/$validKey/clips"
        val cipher = requireCipher(validKey)
        emitAll(
            db.collection("syncRooms").document(validKey).collection("clips")
                .snapshots()
                .map { snapshot ->
                    val rawItems = snapshot.toObjects(
                        ClipboardItem::class.java,
                        DocumentSnapshot.ServerTimestampBehavior.ESTIMATE
                    )
                    decodeSnapshot(validKey, rawItems, cipher)
                }
                .flowOn(Dispatchers.Default)
                .catch { error ->
                    val firestoreError = generateSequence(error) { it.cause }
                        .filterIsInstance<FirebaseFirestoreException>()
                        .firstOrNull()
                    if (firestoreError == null && error is CancellationException) throw error
                    val exceptionToLog = firestoreError ?: (error as? Exception)
                    if (exceptionToLog != null) {
                        handleFirestoreError(exceptionToLog, OperationType.LIST, path)
                    }
                    throw error
                }
        )
    }

    fun observeDevices(roomKey: String): Flow<List<SyncDevice>> = flow {
        val validKey = validateRoomKey(roomKey)
        val path = "syncRooms/$validKey/devices"
        emitAll(
            db.collection("syncRooms").document(validKey).collection("devices")
                .snapshots()
                .map { snapshot ->
                    snapshot.toObjects(
                        SyncDevice::class.java,
                        DocumentSnapshot.ServerTimestampBehavior.ESTIMATE
                    ).sortedByDescending { timestampMillis(it.lastSeenAt ?: it.updatedAt) }
                }
                .catch { error ->
                    val firestoreError = generateSequence(error) { it.cause }
                        .filterIsInstance<FirebaseFirestoreException>()
                        .firstOrNull()
                    if (firestoreError == null && error is CancellationException) throw error
                    val exceptionToLog = firestoreError ?: (error as? Exception)
                    if (exceptionToLog != null) {
                        handleFirestoreError(exceptionToLog, OperationType.LIST, path)
                    }
                    throw error
                }
        )
    }

    suspend fun pushClip(
        roomKey: String,
        content: String,
        sourceDeviceId: String,
        sourceDeviceName: String
    ): Result<String> = pushEncrypted(roomKey, sourceDeviceId, sourceDeviceName) { cipher ->
        val normalized = ClipCipher.truncateUtf8(content)
        require(normalized.isNotBlank()) { "Clipboard content cannot be empty." }
        // Only ciphertext and a keyed hash leave the device.
        SealedClip(
            content = cipher.encrypt(normalized),
            hash = cipher.contentHash(normalized)
        )
    }

    /**
     * Uploads an already-encoded image (see [ImageClipCodec.encodeForSync]). When a small thumbnail
     * can be produced, stores only the encrypted thumbnail in `clips/{hash}` and the full encrypted
     * payload in `clipBlobs/{hash}` so list listeners stay lightweight.
     */
    suspend fun pushImage(
        roomKey: String,
        imageBytes: ByteArray,
        sourceDeviceId: String,
        sourceDeviceName: String
    ): Result<String> {
        require(imageBytes.isNotEmpty()) { "Image is empty." }
        require(imageBytes.size <= ImageClipCodec.MAX_ENCODED_BYTES) { "Image is too large to sync." }
        val thumbBytes = withContext(Dispatchers.Default) { ImageClipCodec.encodeThumbnail(imageBytes) }
        val result = pushEncrypted(roomKey, sourceDeviceId, sourceDeviceName) { cipher ->
            val hash = cipher.contentHash(imageBytes)
            if (thumbBytes != null) {
                SealedClip(
                    content = cipher.encryptThumbnail(thumbBytes),
                    hash = hash,
                    externalBlobPayload = cipher.encryptBytes(imageBytes)
                )
            } else {
                SealedClip(
                    content = cipher.encryptBytes(imageBytes),
                    hash = hash
                )
            }
        }
        result.onSuccess { clipId -> ClipThumbnailCache.putFullBlob(clipId, imageBytes) }
        return result
    }

    /** Fetches the full image bytes for [clip], using an in-memory LRU cache. */
    suspend fun loadFullImageBytes(roomKey: String, clip: ClipboardItem): ByteArray? {
        if (!clip.hasExternalBlob) return clip.imageBytes
        ClipThumbnailCache.getFullBlob(clip.id)?.let { return it }
        return runCatching {
            val validKey = validateRoomKey(roomKey)
            val cipher = requireCipher(validKey)
            val snap = db.collection("syncRooms").document(validKey)
                .collection("clipBlobs").document(clip.id)
                .get().await()
            val payload = snap.getString("payload") ?: return@runCatching clip.imageBytes
            val bytes = withContext(Dispatchers.Default) { cipher.decryptBytes(payload) }
            if (bytes != null) ClipThumbnailCache.putFullBlob(clip.id, bytes)
            bytes ?: clip.imageBytes
        }.getOrElse { clip.imageBytes }
    }

    private data class SealedClip(
        val content: String,
        val hash: String,
        val externalBlobPayload: String? = null
    )

    /**
     * Writes a clip using the keyed [hash] as the document ID, atomically creating or bumping the
     * existing clip via a transaction (eliminating the extra collection query per push).
     */
    private suspend fun pushEncrypted(
        roomKey: String,
        sourceDeviceId: String,
        sourceDeviceName: String,
        seal: (ClipCipher) -> SealedClip
    ): Result<String> {
        var docPath = "syncRooms/$roomKey/clips"
        return try {
            val validKey = validateRoomKey(roomKey)
            val cipher = requireCipher(validKey)
            val sealed = withContext(Dispatchers.Default) { seal(cipher) }
            val cleanDeviceId = sourceDeviceId.replace(Regex("[^a-zA-Z0-9_\\-]"), "_").take(128).ifBlank { "android_device" }
            val cleanDeviceName = sourceDeviceName.trim().take(100).ifBlank { "Android Device" }
            val contentType = ClipContentType.TEXT.name

            val roomRef = db.collection("syncRooms").document(validKey)
            val docRef = roomRef.collection("clips").document(sealed.hash)
            val blobRef = roomRef.collection("clipBlobs").document(sealed.hash)
            docPath = docRef.path

            val updateFields = mapOf(
                "content" to sealed.content,
                "contentHash" to sealed.hash,
                "contentType" to contentType,
                "sourceDeviceId" to cleanDeviceId,
                "sourceDeviceName" to cleanDeviceName,
                "updatedAt" to FieldValue.serverTimestamp()
            )
            val createFields = updateFields + mapOf(
                "roomKey" to validKey,
                "pinned" to false,
                "createdAt" to FieldValue.serverTimestamp()
            )

            db.runTransaction { tx ->
                val existingClip = tx.get(docRef)
                val existingBlob = if (sealed.externalBlobPayload != null) tx.get(blobRef) else null
                if (sealed.externalBlobPayload != null) {
                    if (existingBlob?.exists() == true) {
                        tx.update(
                            blobRef,
                            mapOf(
                                "payload" to sealed.externalBlobPayload,
                                "updatedAt" to FieldValue.serverTimestamp()
                            )
                        )
                    } else {
                        tx.set(
                            blobRef,
                            mapOf(
                                "roomKey" to validKey,
                                "payload" to sealed.externalBlobPayload,
                                "createdAt" to FieldValue.serverTimestamp(),
                                "updatedAt" to FieldValue.serverTimestamp()
                            )
                        )
                    }
                }
                if (existingClip.exists()) {
                    tx.update(docRef, updateFields)
                } else {
                    tx.set(docRef, createFields)
                }
            }.await()
            Result.success(docRef.id)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.WRITE, docPath)
            Result.failure(e)
        }
    }

    suspend fun togglePin(roomKey: String, clipId: String, pinned: Boolean): Result<Unit> {
        var docPath = "syncRooms/$roomKey/clips/$clipId"
        return try {
            val validKey = validateRoomKey(roomKey)
            require(clipId.isNotBlank()) { "Clip ID must not be blank." }
            val docRef = db.collection("syncRooms").document(validKey).collection("clips").document(clipId)
            docPath = docRef.path
            docRef.update(
                mapOf(
                    "pinned" to pinned,
                    "updatedAt" to FieldValue.serverTimestamp()
                )
            ).await()
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.UPDATE, docPath)
            Result.failure(e)
        }
    }

    suspend fun deleteClip(roomKey: String, clipId: String): Result<Unit> {
        var docPath = "syncRooms/$roomKey/clips/$clipId"
        return try {
            val validKey = validateRoomKey(roomKey)
            require(clipId.isNotBlank()) { "Clip ID must not be blank." }
            val roomRef = db.collection("syncRooms").document(validKey)
            val docRef = roomRef.collection("clips").document(clipId)
            val blobRef = roomRef.collection("clipBlobs").document(clipId)
            docPath = docRef.path
            db.batch()
                .delete(docRef)
                .delete(blobRef)
                .commit()
                .await()
            ClipThumbnailCache.evictBlob(clipId)
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.DELETE, docPath)
            Result.failure(e)
        }
    }

    suspend fun clearUnpinnedClips(roomKey: String): Result<Int> {
        var path = "syncRooms/$roomKey/clips"
        return try {
            val validKey = validateRoomKey(roomKey)
            val roomRef = db.collection("syncRooms").document(validKey)
            val clipsRef = roomRef.collection("clips")
            val blobsRef = roomRef.collection("clipBlobs")
            path = clipsRef.path
            val snapshot = clipsRef.whereEqualTo("pinned", false).get().await()
            if (snapshot.isEmpty) return Result.success(0)
            var count = 0
            // 200 clips per batch because each clip also queues a clipBlobs delete (<= 400 ops).
            snapshot.documents.chunked(200).forEach { chunk ->
                val batch = db.batch()
                chunk.forEach {
                    batch.delete(it.reference)
                    batch.delete(blobsRef.document(it.id))
                    ClipThumbnailCache.evictBlob(it.id)
                }
                batch.commit().await()
                count += chunk.size
            }
            Result.success(count)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.DELETE, path)
            Result.failure(e)
        }
    }

    suspend fun deleteClips(roomKey: String, clipIds: List<String>): Result<Int> {
        var path = "syncRooms/$roomKey/clips"
        return try {
            val validKey = validateRoomKey(roomKey)
            val roomRef = db.collection("syncRooms").document(validKey)
            val clipsRef = roomRef.collection("clips")
            val blobsRef = roomRef.collection("clipBlobs")
            path = clipsRef.path
            val ids = clipIds.filter { it.isNotBlank() }.distinct()
            ids.chunked(200).forEach { chunk ->
                val batch = db.batch()
                chunk.forEach {
                    batch.delete(clipsRef.document(it))
                    batch.delete(blobsRef.document(it))
                    ClipThumbnailCache.evictBlob(it)
                }
                batch.commit().await()
            }
            Result.success(ids.size)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.DELETE, path)
            Result.failure(e)
        }
    }

    /**
     * Upserts the device registration without reading first on every heartbeat once registered
     * for this room/device pair. Falls back to `set()` if the device doc was removed remotely.
     */
    suspend fun upsertDevice(
        roomKey: String,
        deviceId: String,
        deviceName: String,
        syncEnabled: Boolean,
        backgroundMode: BackgroundAccessMode,
        appVersion: String = BuildConfig.VERSION_NAME
    ): Result<Unit> {
        val cleanId = sanitizeDeviceId(deviceId)
        var docPath = "syncRooms/$roomKey/devices/$cleanId"
        return try {
            val validKey = validateRoomKey(roomKey)
            val cleanName = deviceName.trim().take(100).ifBlank { "Android Device" }
            val cleanVersion = appVersion.trim().take(32).ifBlank { "4.0" }
            val docRef = db.collection("syncRooms").document(validKey).collection("devices").document(cleanId)
            docPath = docRef.path
            val cacheKey = "$validKey/$cleanId"

            val updateFields = mapOf(
                "deviceName" to cleanName,
                "syncEnabled" to syncEnabled,
                "backgroundMode" to backgroundMode.name,
                "appVersion" to cleanVersion,
                "lastSeenAt" to FieldValue.serverTimestamp(),
                "updatedAt" to FieldValue.serverTimestamp()
            )
            val createFields = updateFields + mapOf(
                "roomKey" to validKey,
                "createdAt" to FieldValue.serverTimestamp()
            )

            try {
                docRef.update(updateFields).await()
                registeredDevices.add(cacheKey)
            } catch (e: FirebaseFirestoreException) {
                if (e.code == FirebaseFirestoreException.Code.NOT_FOUND) {
                    docRef.set(createFields).await()
                    registeredDevices.add(cacheKey)
                } else {
                    registeredDevices.remove(cacheKey)
                    throw e
                }
            }
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.WRITE, docPath)
            Result.failure(e)
        }
    }

    suspend fun deleteDevice(roomKey: String, deviceId: String): Result<Unit> {
        require(deviceId.isNotBlank()) { "Device ID must not be blank." }
        val cleanId = sanitizeDeviceId(deviceId)
        var docPath = "syncRooms/$roomKey/devices/$cleanId"
        return try {
            val validKey = validateRoomKey(roomKey)
            val docRef = db.collection("syncRooms").document(validKey).collection("devices").document(cleanId)
            docPath = docRef.path
            docRef.delete().await()
            registeredDevices.remove("$validKey/$cleanId")
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.DELETE, docPath)
            Result.failure(e)
        }
    }

    private fun sanitizeDeviceId(deviceId: String): String =
        deviceId.replace(Regex("[^a-zA-Z0-9_\\-]"), "_").take(128).ifBlank { "android_device" }

    companion object {
        private val ROOM_KEY_REGEX = Regex("^[a-f0-9]{64}$")

        @Volatile
        private var instance: ClipboardRepository? = null

        fun getInstance(context: Context): ClipboardRepository {
            return instance ?: synchronized(this) {
                instance ?: ClipboardRepository(context.applicationContext).also { instance = it }
            }
        }
    }
}
