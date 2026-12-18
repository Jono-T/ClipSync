package com.example.data

import android.content.Context
import android.os.Build
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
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
    val lastSyncedHash: String = "",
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
        val LAST_SYNCED_HASH = stringPreferencesKey("last_synced_hash")
    }

    val configFlow: Flow<LocalSyncConfig> = appContext.clipBridgeDataStore.data.map { prefs ->
        LocalSyncConfig(
            deviceId = prefs[Keys.DEVICE_ID] ?: "",
            deviceName = prefs[Keys.DEVICE_NAME] ?: defaultDeviceName(),
            pairingCode = prefs[Keys.PAIRING_CODE] ?: "",
            roomKey = prefs[Keys.ROOM_KEY] ?: "",
            autoSyncEnabled = prefs[Keys.AUTO_SYNC_ENABLED] ?: true,
            autoCopyIncoming = prefs[Keys.AUTO_COPY_INCOMING] ?: true,
            lastSyncedHash = prefs[Keys.LAST_SYNCED_HASH] ?: "",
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
        val id = ensureDeviceId()
        val prefs = appContext.clipBridgeDataStore.data.first()
        return LocalSyncConfig(
            deviceId = id,
            deviceName = prefs[Keys.DEVICE_NAME] ?: defaultDeviceName(),
            pairingCode = prefs[Keys.PAIRING_CODE] ?: "",
            roomKey = prefs[Keys.ROOM_KEY] ?: "",
            autoSyncEnabled = prefs[Keys.AUTO_SYNC_ENABLED] ?: true,
            autoCopyIncoming = prefs[Keys.AUTO_COPY_INCOMING] ?: true,
            lastSyncedHash = prefs[Keys.LAST_SYNCED_HASH] ?: "",
            loaded = true
        )
    }

    suspend fun createNewPairingRoom(): LocalSyncConfig {
        val deviceId = ensureDeviceId()
        val code = PairingCodeHelper.generateCode()
        val normalized = PairingCodeHelper.normalizeCode(code)!!
        val roomKey = PairingCodeHelper.toRoomKey(normalized)
        appContext.clipBridgeDataStore.edit { prefs ->
            prefs[Keys.DEVICE_ID] = deviceId
            if (prefs[Keys.DEVICE_NAME].isNullOrBlank()) {
                prefs[Keys.DEVICE_NAME] = defaultDeviceName()
            }
            prefs[Keys.PAIRING_CODE] = code
            prefs[Keys.ROOM_KEY] = roomKey
            prefs[Keys.LAST_SYNCED_HASH] = ""
        }
        return getSnapshot()
    }

    suspend fun joinPairingRoom(rawCode: String): Result<LocalSyncConfig> {
        val normalized = PairingCodeHelper.normalizeCode(rawCode)
            ?: return Result.failure(IllegalArgumentException("Enter a pairing code with at least 6 letters or numbers."))
        val formatted = PairingCodeHelper.formatDisplay(normalized)
        val roomKey = PairingCodeHelper.toRoomKey(normalized)
        val deviceId = ensureDeviceId()
        appContext.clipBridgeDataStore.edit { prefs ->
            prefs[Keys.DEVICE_ID] = deviceId
            if (prefs[Keys.DEVICE_NAME].isNullOrBlank()) {
                prefs[Keys.DEVICE_NAME] = defaultDeviceName()
            }
            prefs[Keys.PAIRING_CODE] = formatted
            prefs[Keys.ROOM_KEY] = roomKey
            prefs[Keys.LAST_SYNCED_HASH] = ""
        }
        return Result.success(getSnapshot())
    }

    suspend fun leavePairingRoom() {
        appContext.clipBridgeDataStore.edit { prefs ->
            prefs.remove(Keys.PAIRING_CODE)
            prefs.remove(Keys.ROOM_KEY)
            prefs.remove(Keys.LAST_SYNCED_HASH)
        }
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

    suspend fun setLastSyncedHash(hash: String) {
        appContext.clipBridgeDataStore.edit { it[Keys.LAST_SYNCED_HASH] = hash }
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
