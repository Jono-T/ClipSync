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
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.tasks.await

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

    private suspend fun requireCipher(validKey: String): ClipCipher =
        cipherProvider(validKey)
            ?: throw IllegalStateException("Missing encryption key for this room. Re-enter the pairing code.")

    /** Swaps the encrypted payload for plaintext; drops clips that don't decrypt with our key. */
    private fun decryptItem(item: ClipboardItem, cipher: ClipCipher): ClipboardItem? {
        cipher.decryptBytes(item.content)?.let { bytes ->
            return item.copy(
                content = "",
                contentHash = ClipClassifier.sha256Hex(bytes),
                contentType = ClipContentType.IMAGE.name,
                imageBytes = bytes
            )
        }
        val plaintext = cipher.decrypt(item.content) ?: return null
        return item.copy(
            content = plaintext,
            // Callers compare against SHA-256 of local clipboard text, so expose that locally;
            // the server only ever sees the keyed hash.
            contentHash = ClipClassifier.sha256Hex(plaintext),
            contentType = ClipClassifier.classify(plaintext).name
        )
    }

    private fun validateRoomKey(roomKey: String): String {
        val clean = roomKey.trim().lowercase()
        require(ROOM_KEY_REGEX.matches(clean)) { "Device is not paired to a valid sync room." }
        return clean
    }

    fun observeClips(roomKey: String): Flow<List<ClipboardItem>> = flow {
        val validKey = validateRoomKey(roomKey)
        val path = "syncRooms/$validKey/clips"
        val cipher = requireCipher(validKey)
        emitAll(
            db.collection("syncRooms").document(validKey).collection("clips")
                .snapshots()
                .map { snapshot ->
                    snapshot.toObjects(
                        ClipboardItem::class.java,
                        DocumentSnapshot.ServerTimestampBehavior.ESTIMATE
                    ).mapNotNull { decryptItem(it, cipher) }.sortedWith(
                        compareByDescending<ClipboardItem> { it.pinned }
                            .thenByDescending { it.updatedAt ?: it.createdAt ?: Timestamp(0, 0) }
                    )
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
                    ).sortedByDescending { it.lastSeenAt ?: it.updatedAt ?: Timestamp(0, 0) }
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
        cipher.encrypt(normalized) to cipher.contentHash(normalized)
    }

    /** Uploads an already-encoded image (see [ImageClipCodec.encodeForSync]). */
    suspend fun pushImage(
        roomKey: String,
        imageBytes: ByteArray,
        sourceDeviceId: String,
        sourceDeviceName: String
    ): Result<String> = pushEncrypted(roomKey, sourceDeviceId, sourceDeviceName) { cipher ->
        require(imageBytes.isNotEmpty()) { "Image is empty." }
        require(imageBytes.size <= ImageClipCodec.MAX_ENCODED_BYTES) { "Image is too large to sync." }
        cipher.encryptBytes(imageBytes) to cipher.contentHash(imageBytes)
    }

    /**
     * Writes a clip, or bumps the existing clip with the same keyed hash to the top. [seal]
     * returns the encrypted content and its keyed hash. The type is recomputed after
     * decryption, so the server always sees TEXT rather than learning "this is an OTP".
     */
    private suspend fun pushEncrypted(
        roomKey: String,
        sourceDeviceId: String,
        sourceDeviceName: String,
        seal: (ClipCipher) -> Pair<String, String>
    ): Result<String> {
        var docPath = "syncRooms/$roomKey/clips"
        return try {
            val validKey = validateRoomKey(roomKey)
            val cipher = requireCipher(validKey)
            val (encrypted, hash) = seal(cipher)
            val cleanDeviceId = sourceDeviceId.replace(Regex("[^a-zA-Z0-9_\\-]"), "_").take(128).ifBlank { "android_device" }
            val cleanDeviceName = sourceDeviceName.trim().take(100).ifBlank { "Android Device" }
            val contentType = ClipContentType.TEXT.name

            val clipsRef = db.collection("syncRooms").document(validKey).collection("clips")
            val existingQuery = clipsRef.whereEqualTo("contentHash", hash).limit(1).get().await()
            val existingDoc = existingQuery.documents.firstOrNull()

            if (existingDoc != null) {
                docPath = existingDoc.reference.path
                existingDoc.reference.update(
                    mapOf(
                        "content" to encrypted,
                        "contentHash" to hash,
                        "contentType" to contentType,
                        "sourceDeviceId" to cleanDeviceId,
                        "sourceDeviceName" to cleanDeviceName,
                        "updatedAt" to FieldValue.serverTimestamp()
                    )
                ).await()
                Result.success(existingDoc.id)
            } else {
                val docRef = clipsRef.document()
                docPath = docRef.path
                docRef.set(
                    mapOf(
                        "roomKey" to validKey,
                        "content" to encrypted,
                        "contentHash" to hash,
                        "contentType" to contentType,
                        "sourceDeviceId" to cleanDeviceId,
                        "sourceDeviceName" to cleanDeviceName,
                        "pinned" to false,
                        "createdAt" to FieldValue.serverTimestamp(),
                        "updatedAt" to FieldValue.serverTimestamp()
                    )
                ).await()
                Result.success(docRef.id)
            }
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
            val docRef = db.collection("syncRooms").document(validKey).collection("clips").document(clipId)
            docPath = docRef.path
            docRef.delete().await()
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
            val clipsRef = db.collection("syncRooms").document(validKey).collection("clips")
            path = clipsRef.path
            val snapshot = clipsRef.whereEqualTo("pinned", false).get().await()
            if (snapshot.isEmpty) return Result.success(0)
            var count = 0
            snapshot.documents.chunked(400).forEach { chunk ->
                val batch = db.batch()
                chunk.forEach { batch.delete(it.reference) }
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
            val clipsRef = db.collection("syncRooms").document(validKey).collection("clips")
            path = clipsRef.path
            val ids = clipIds.filter { it.isNotBlank() }.distinct()
            ids.chunked(400).forEach { chunk ->
                val batch = db.batch()
                chunk.forEach { batch.delete(clipsRef.document(it)) }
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

    suspend fun upsertDevice(
        roomKey: String,
        deviceId: String,
        deviceName: String,
        syncEnabled: Boolean,
        backgroundMode: BackgroundAccessMode,
        appVersion: String = BuildConfig.VERSION_NAME
    ): Result<Unit> {
        val cleanId = deviceId.replace(Regex("[^a-zA-Z0-9_\\-]"), "_").take(128).ifBlank { "android_device" }
        var docPath = "syncRooms/$roomKey/devices/$cleanId"
        return try {
            val validKey = validateRoomKey(roomKey)
            val cleanName = deviceName.trim().take(100).ifBlank { "Android Device" }
            val cleanVersion = appVersion.trim().take(32).ifBlank { "4.0" }
            val docRef = db.collection("syncRooms").document(validKey).collection("devices").document(cleanId)
            docPath = docRef.path
            val existing = docRef.get().await()
            if (existing.exists()) {
                docRef.update(
                    mapOf(
                        "deviceName" to cleanName,
                        "syncEnabled" to syncEnabled,
                        "backgroundMode" to backgroundMode.name,
                        "appVersion" to cleanVersion,
                        "lastSeenAt" to FieldValue.serverTimestamp(),
                        "updatedAt" to FieldValue.serverTimestamp()
                    )
                ).await()
            } else {
                docRef.set(
                    mapOf(
                        "roomKey" to validKey,
                        "deviceName" to cleanName,
                        "syncEnabled" to syncEnabled,
                        "backgroundMode" to backgroundMode.name,
                        "appVersion" to cleanVersion,
                        "lastSeenAt" to FieldValue.serverTimestamp(),
                        "createdAt" to FieldValue.serverTimestamp(),
                        "updatedAt" to FieldValue.serverTimestamp()
                    )
                ).await()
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
        var docPath = "syncRooms/$roomKey/devices/$deviceId"
        return try {
            val validKey = validateRoomKey(roomKey)
            require(deviceId.isNotBlank()) { "Device ID must not be blank." }
            val docRef = db.collection("syncRooms").document(validKey).collection("devices").document(deviceId)
            docPath = docRef.path
            docRef.delete().await()
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.DELETE, docPath)
            Result.failure(e)
        }
    }

    companion object {
        private val ROOM_KEY_REGEX = Regex("^[a-f0-9]{64}$")
    }
}
