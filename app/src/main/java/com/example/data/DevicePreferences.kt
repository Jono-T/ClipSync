package com.example.data

import android.content.Context
import android.os.Build
import android.util.Base64
import android.util.Log
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.UUID

private val Context.clipBridgeDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "clipbridge_prefs"
)

data class LocalSyncConfig(
    val deviceId: String = "",
    val deviceName: String = "Android Device",
    val pairingCode: String = "",
    val roomKey: String = "",
    val autoSyncEnabled: Boolean = true,
    val autoCopyIncoming: Boolean = true,
    val notifyIncoming: Boolean = true,
    val lastSyncedHash: String = "",
    val messageForwarding: MessageForwardingConfig = MessageForwardingConfig(),
    val loaded: Boolean = false
)

class DevicePreferences(context: Context) {
    private val appContext = context.applicationContext

    private object Keys {
        val DEVICE_ID = stringPreferencesKey("device_id")
        val DEVICE_NAME = stringPreferencesKey("device_name")
        val PAIRING_CODE = stringPreferencesKey("pairing_code")
        val ROOM_KEY = stringPreferencesKey("room_key")
        val AUTO_SYNC_ENABLED = booleanPreferencesKey("auto_sync_enabled")
        val AUTO_COPY_INCOMING = booleanPreferencesKey("auto_copy_incoming")
        val NOTIFY_INCOMING = booleanPreferencesKey("notify_incoming")
        val LAST_SYNCED_HASH = stringPreferencesKey("last_synced_hash")
        val ROOM_SECRET = stringPreferencesKey("room_secret_v2")
        val FORWARD_SMS = booleanPreferencesKey("forward_sms")
        val FORWARD_WHATSAPP = booleanPreferencesKey("forward_whatsapp")
        val ALLOW_REPLIES = booleanPreferencesKey("allow_message_replies")
        val FORWARD_OTHER_APPS = stringSetPreferencesKey("forward_other_apps")
        val SEEN_MESSAGE_APPS = stringSetPreferencesKey("seen_message_apps")
    }

    private fun forwardingFrom(prefs: Preferences) = MessageForwardingConfig(
        forwardSms = prefs[Keys.FORWARD_SMS] ?: true,
        forwardWhatsApp = prefs[Keys.FORWARD_WHATSAPP] ?: true,
        allowReplies = prefs[Keys.ALLOW_REPLIES] ?: true,
        enabledOtherApps = prefs[Keys.FORWARD_OTHER_APPS] ?: emptySet(),
        seenApps = MessageApps.decodeSeenApps(prefs[Keys.SEEN_MESSAGE_APPS] ?: emptySet())
    )

    val configFlow: Flow<LocalSyncConfig> = appContext.clipBridgeDataStore.data
        .onStart { migrateToEncryptedRoomIfNeeded() }
        .map { prefs ->
            LocalSyncConfig(
                deviceId = prefs[Keys.DEVICE_ID] ?: "",
                deviceName = prefs[Keys.DEVICE_NAME] ?: defaultDeviceName(),
                pairingCode = SecretProtector.decrypt(prefs[Keys.PAIRING_CODE] ?: ""),
                roomKey = prefs[Keys.ROOM_KEY] ?: "",
                autoSyncEnabled = prefs[Keys.AUTO_SYNC_ENABLED] ?: true,
                autoCopyIncoming = prefs[Keys.AUTO_COPY_INCOMING] ?: true,
                notifyIncoming = prefs[Keys.NOTIFY_INCOMING] ?: true,
                lastSyncedHash = prefs[Keys.LAST_SYNCED_HASH] ?: "",
                messageForwarding = forwardingFrom(prefs),
                loaded = true
            )
        }

    suspend fun ensureDeviceId(): String {
        val current = appContext.clipBridgeDataStore.data.first()[Keys.DEVICE_ID]
        if (!current.isNullOrBlank()) return current
        val generated = "android_${UUID.randomUUID().toString().replace("-", "").take(16)}"
        appContext.clipBridgeDataStore.edit { prefs ->
            prefs[Keys.DEVICE_ID] = generated
            if (prefs[Keys.DEVICE_NAME].isNullOrBlank()) {
                prefs[Keys.DEVICE_NAME] = defaultDeviceName()
            }
        }
        return generated
    }

    suspend fun getSnapshot(): LocalSyncConfig {
        migrateToEncryptedRoomIfNeeded()
        val id = ensureDeviceId()
        val prefs = appContext.clipBridgeDataStore.data.first()
        return LocalSyncConfig(
            deviceId = id,
            deviceName = prefs[Keys.DEVICE_NAME] ?: defaultDeviceName(),
            pairingCode = SecretProtector.decrypt(prefs[Keys.PAIRING_CODE] ?: ""),
            roomKey = prefs[Keys.ROOM_KEY] ?: "",
            autoSyncEnabled = prefs[Keys.AUTO_SYNC_ENABLED] ?: true,
            autoCopyIncoming = prefs[Keys.AUTO_COPY_INCOMING] ?: true,
            notifyIncoming = prefs[Keys.NOTIFY_INCOMING] ?: true,
            lastSyncedHash = prefs[Keys.LAST_SYNCED_HASH] ?: "",
            messageForwarding = forwardingFrom(prefs),
            loaded = true
        )
    }

    suspend fun createNewPairingRoom(): LocalSyncConfig {
        val deviceId = ensureDeviceId()
        val code = PairingCodeHelper.generateCode()
        val normalized = PairingCodeHelper.normalizeCode(code)!!
        val secrets = deriveSecrets(normalized)
        val wrappedCode = SecretProtector.encrypt(code)
        val wrappedSecret = SecretProtector.encrypt(secrets.masterSecretHex)
        appContext.clipBridgeDataStore.edit { prefs ->
            prefs[Keys.DEVICE_ID] = deviceId
            if (prefs[Keys.DEVICE_NAME].isNullOrBlank()) {
                prefs[Keys.DEVICE_NAME] = defaultDeviceName()
            }
            prefs[Keys.PAIRING_CODE] = wrappedCode
            prefs[Keys.ROOM_KEY] = secrets.roomKey
            prefs[Keys.ROOM_SECRET] = wrappedSecret
            prefs[Keys.LAST_SYNCED_HASH] = ""
        }
        return getSnapshot()
    }

    suspend fun joinPairingRoom(rawCode: String): Result<LocalSyncConfig> {
        val normalized = PairingCodeHelper.normalizeCode(rawCode)
            ?: return Result.failure(IllegalArgumentException("Enter a pairing code with at least 6 letters or numbers."))
        val formatted = PairingCodeHelper.formatDisplay(normalized)
        val secrets = deriveSecrets(normalized)
        val deviceId = ensureDeviceId()
        val wrappedCode = SecretProtector.encrypt(formatted)
        val wrappedSecret = SecretProtector.encrypt(secrets.masterSecretHex)
        appContext.clipBridgeDataStore.edit { prefs ->
            prefs[Keys.DEVICE_ID] = deviceId
            if (prefs[Keys.DEVICE_NAME].isNullOrBlank()) {
                prefs[Keys.DEVICE_NAME] = defaultDeviceName()
            }
            prefs[Keys.PAIRING_CODE] = wrappedCode
            prefs[Keys.ROOM_KEY] = secrets.roomKey
            prefs[Keys.ROOM_SECRET] = wrappedSecret
            prefs[Keys.LAST_SYNCED_HASH] = ""
        }
        return Result.success(getSnapshot())
    }

    suspend fun leavePairingRoom() {
        appContext.clipBridgeDataStore.edit { prefs ->
            prefs.remove(Keys.PAIRING_CODE)
            prefs.remove(Keys.ROOM_KEY)
            prefs.remove(Keys.ROOM_SECRET)
            prefs.remove(Keys.LAST_SYNCED_HASH)
        }
    }

    /** The end-to-end cipher for [roomKey], or null if it isn't the room this device is paired to. */
    suspend fun cipherForRoom(roomKey: String): ClipCipher? {
        migrateToEncryptedRoomIfNeeded()
        val prefs = appContext.clipBridgeDataStore.data.first()
        val storedSecret = prefs[Keys.ROOM_SECRET] ?: return null
        val secret = SecretProtector.decrypt(storedSecret)
        if (secret.isBlank() || prefs[Keys.ROOM_KEY] != roomKey) return null
        return RoomCrypto.cipherFor(
            RoomCrypto.RoomSecrets(roomKey, secret),
            encode = { Base64.encodeToString(it, Base64.NO_WRAP) },
            decode = { Base64.decode(it, Base64.NO_WRAP) }
        )
    }

    /**
     * Devices paired before end-to-end encryption only stored the old SHA-256(code) room key.
     * Re-derive the encrypted room from the stored pairing code once, and wrap any plaintext
     * secret/pairing code with Android Keystore AES-GCM.
     */
    private suspend fun migrateToEncryptedRoomIfNeeded() {
        if (migrationChecked) return
        migrationLock.withLock {
            if (migrationChecked) return
            val prefs = appContext.clipBridgeDataStore.data.first()
            if (needsMigration(prefs)) {
                val rawCode = SecretProtector.decrypt(prefs[Keys.PAIRING_CODE].orEmpty())
                val normalized = PairingCodeHelper.normalizeCode(rawCode)
                val secrets = normalized?.let { deriveSecrets(it) }
                appContext.clipBridgeDataStore.edit { edit ->
                    if (secrets == null) {
                        Log.w(TAG, "Stored pairing code is unusable; unpairing so the user can pair again")
                        edit.remove(Keys.PAIRING_CODE)
                        edit.remove(Keys.ROOM_KEY)
                    } else {
                        edit[Keys.PAIRING_CODE] = SecretProtector.encrypt(PairingCodeHelper.formatDisplay(normalized))
                        edit[Keys.ROOM_KEY] = secrets.roomKey
                        edit[Keys.ROOM_SECRET] = SecretProtector.encrypt(secrets.masterSecretHex)
                    }
                    edit.remove(Keys.LAST_SYNCED_HASH)
                }
            } else {
                val storedSecret = prefs[Keys.ROOM_SECRET].orEmpty()
                val storedCode = prefs[Keys.PAIRING_CODE].orEmpty()
                val wrapSecret = storedSecret.isNotBlank() && !SecretProtector.isEncrypted(storedSecret)
                val wrapCode = storedCode.isNotBlank() && !SecretProtector.isEncrypted(storedCode)
                if (wrapSecret || wrapCode) {
                    appContext.clipBridgeDataStore.edit { edit ->
                        if (wrapSecret) edit[Keys.ROOM_SECRET] = SecretProtector.encrypt(storedSecret)
                        if (wrapCode) edit[Keys.PAIRING_CODE] = SecretProtector.encrypt(storedCode)
                    }
                }
            }
            migrationChecked = true
        }
    }

    private fun needsMigration(prefs: Preferences): Boolean =
        !prefs[Keys.ROOM_KEY].isNullOrBlank() && prefs[Keys.ROOM_SECRET].isNullOrBlank()

    private suspend fun deriveSecrets(normalizedCode: String): RoomCrypto.RoomSecrets =
        withContext(Dispatchers.Default) { RoomCrypto.deriveFromCode(normalizedCode) }

    private companion object {
        const val TAG = "DevicePreferences"
        // DataStore is process-wide, so the migration guard must be too.
        val migrationLock = Mutex()
        @Volatile
        var migrationChecked = false
    }

    suspend fun setDeviceName(name: String) {
        val cleaned = name.trim().take(100)
        if (cleaned.isEmpty()) return
        val id = ensureDeviceId()
        appContext.clipBridgeDataStore.edit {
            it[Keys.DEVICE_ID] = id
            it[Keys.DEVICE_NAME] = cleaned
        }
    }

    suspend fun setAutoSyncEnabled(enabled: Boolean) {
        appContext.clipBridgeDataStore.edit { it[Keys.AUTO_SYNC_ENABLED] = enabled }
    }

    suspend fun setAutoCopyIncoming(enabled: Boolean) {
        appContext.clipBridgeDataStore.edit { it[Keys.AUTO_COPY_INCOMING] = enabled }
    }

    suspend fun setNotifyIncoming(enabled: Boolean) {
        appContext.clipBridgeDataStore.edit { it[Keys.NOTIFY_INCOMING] = enabled }
    }

    suspend fun setLastSyncedHash(hash: String) {
        appContext.clipBridgeDataStore.edit { it[Keys.LAST_SYNCED_HASH] = hash }
    }

    suspend fun setForwardSms(enabled: Boolean) {
        appContext.clipBridgeDataStore.edit { it[Keys.FORWARD_SMS] = enabled }
    }

    suspend fun setForwardWhatsApp(enabled: Boolean) {
        appContext.clipBridgeDataStore.edit { it[Keys.FORWARD_WHATSAPP] = enabled }
    }

    suspend fun setAllowReplies(enabled: Boolean) {
        appContext.clipBridgeDataStore.edit { it[Keys.ALLOW_REPLIES] = enabled }
    }

    suspend fun setForwardOtherApp(packageName: String, enabled: Boolean) {
        appContext.clipBridgeDataStore.edit { prefs ->
            val current = prefs[Keys.FORWARD_OTHER_APPS] ?: emptySet()
            prefs[Keys.FORWARD_OTHER_APPS] = if (enabled) current + packageName else current - packageName
        }
    }

    /** Remembers an app that posted a message notification, so it can be offered as a toggle. */
    suspend fun rememberMessageApp(packageName: String, label: String) {
        appContext.clipBridgeDataStore.edit { prefs ->
            val current = MessageApps.decodeSeenApps(prefs[Keys.SEEN_MESSAGE_APPS] ?: emptySet())
            if (current[packageName] == label) return@edit
            prefs[Keys.SEEN_MESSAGE_APPS] = MessageApps.encodeSeenApps(mapOf(packageName to label) + (current - packageName))
        }
    }

    private fun defaultDeviceName(): String {
        val manufacturer = Build.MANUFACTURER.orEmpty().trim()
        val model = Build.MODEL.orEmpty().trim()
        val combined = when {
            model.startsWith(manufacturer, ignoreCase = true) -> model
            manufacturer.isNotBlank() && model.isNotBlank() -> "$manufacturer $model"
            model.isNotBlank() -> model
            else -> "Android Device"
        }
        return combined.replaceFirstChar { it.uppercase() }.take(100)
    }
}
