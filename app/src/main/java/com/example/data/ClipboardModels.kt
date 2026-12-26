package com.example.data

import androidx.annotation.Keep
import com.google.firebase.Timestamp
import com.google.firebase.firestore.DocumentId
import com.google.firebase.firestore.Exclude
import com.google.firebase.firestore.IgnoreExtraProperties
import com.google.firebase.firestore.ServerTimestamp
import java.security.MessageDigest
import java.security.SecureRandom

enum class ClipContentType(val label: String) {
    TEXT("Text"),
    URL("Link"),
    CODE("Code"),
    OTP("OTP"),
    EMAIL("Email"),

    /** Local only: images are always stored as TEXT on the server so it can't tell them apart. */
    IMAGE("Image");

    companion object {
        fun fromRaw(raw: String?): ClipContentType =
            entries.firstOrNull { it.name == raw } ?: TEXT
    }
}

enum class BackgroundAccessMode(val label: String) {
    STANDARD("Foreground"),
    SHIZUKU("Shizuku"),
    ADB("ADB"),

    /** The Chrome extension. */
    WEB("Web");

    companion object {
        fun fromRaw(raw: String?): BackgroundAccessMode =
            entries.firstOrNull { it.name == raw } ?: STANDARD
    }
}

@Keep
@IgnoreExtraProperties
data class ClipboardItem(
    @DocumentId val id: String = "",
    val roomKey: String = "",
    val content: String = "",
    val contentHash: String = "",
    val contentType: String = ClipContentType.TEXT.name,
    val sourceDeviceId: String = "",
    val sourceDeviceName: String = "",
    val pinned: Boolean = false,
    @ServerTimestamp val createdAt: Timestamp? = null,
    @ServerTimestamp val updatedAt: Timestamp? = null,
    /** Decrypted image (or thumbnail if [hasExternalBlob] is true). Never written to Firestore. */
    @get:Exclude val imageBytes: ByteArray? = null,
    /** True when the full image bytes live in clipBlobs/{id} instead of inline in content. */
    @get:Exclude val hasExternalBlob: Boolean = false
) {
    @get:Exclude
    val parsedType: ClipContentType get() = ClipContentType.fromRaw(contentType)

    @get:Exclude
    val isImage: Boolean get() = imageBytes != null || contentType == ClipContentType.IMAGE.name
}

/** Converts a Firestore Timestamp to epoch millis without allocating a java.util.Date. */
fun timestampMillis(ts: Timestamp?): Long =
    if (ts == null) 0L else ts.seconds * 1000L + ts.nanoseconds / 1_000_000L

@Keep
@IgnoreExtraProperties
data class SyncDevice(
    @DocumentId val id: String = "",
    val roomKey: String = "",
    val deviceName: String = "",
    val syncEnabled: Boolean = true,
    val backgroundMode: String = BackgroundAccessMode.STANDARD.name,
    val appVersion: String = "4.0",
    @ServerTimestamp val lastSeenAt: Timestamp? = null,
    @ServerTimestamp val createdAt: Timestamp? = null,
    @ServerTimestamp val updatedAt: Timestamp? = null
) {
    val parsedBackgroundMode: BackgroundAccessMode get() = BackgroundAccessMode.fromRaw(backgroundMode)
}

object PairingCodeHelper {
    private const val ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"
    private val random = SecureRandom()
    private val validCodeRegex = Regex("^[A-Z0-9]{6,16}$")

    fun generateCode(): String {
        val raw = buildString(8) {
            repeat(8) {
                append(ALPHABET[random.nextInt(ALPHABET.length)])
            }
        }
        return formatDisplay(raw)
    }

    fun normalizeCode(input: String): String? {
        val cleaned = input.uppercase().replace(Regex("[^A-Z0-9]"), "")
        return if (validCodeRegex.matches(cleaned)) cleaned else null
    }

    fun formatDisplay(normalizedOrRaw: String): String {
        val cleaned = normalizedOrRaw.uppercase().replace(Regex("[^A-Z0-9]"), "")
        return if (cleaned.length == 8) {
            "${cleaned.substring(0, 4)}-${cleaned.substring(4)}"
        } else {
            cleaned
        }
    }

    /**
     * Legacy (pre-encryption) room key: a fast SHA-256 of the code. New rooms use
     * [RoomCrypto.deriveFromCode]; this remains for reference and the rules tests.
     */
    fun toRoomKey(normalizedCode: String): String {
        return ClipClassifier.sha256Hex("clipbridge_pair_v1:$normalizedCode")
    }
}

object ClipClassifier {
    private val urlRegex = Regex("^https?://\\S+$", RegexOption.IGNORE_CASE)
    private val emailRegex = Regex("^[A-Za-z0-9+_.-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}$")
    private val otpRegex = Regex("^\\d{4,8}$")

    fun classify(content: String): ClipContentType {
        val trimmed = content.trim()
        return when {
            urlRegex.matches(trimmed) -> ClipContentType.URL
            emailRegex.matches(trimmed) -> ClipContentType.EMAIL
            otpRegex.matches(trimmed) -> ClipContentType.OTP
            trimmed.contains("{") && trimmed.contains("}") ||
                trimmed.contains("fun ") ||
                trimmed.contains("const ") ||
                trimmed.contains("import ") ||
                trimmed.contains("adb ") ||
                trimmed.contains("SELECT ", ignoreCase = true) ||
                trimmed.lines().size >= 3 && (trimmed.contains(";") || trimmed.contains("=>")) -> ClipContentType.CODE
            else -> ClipContentType.TEXT
        }
    }

    fun sha256Hex(content: String): String = sha256Hex(content.toByteArray(Charsets.UTF_8))

    fun sha256Hex(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        return digest.joinToString("") { "%02x".format(it) }
    }
}

object ClipHistoryPolicy {
    /**
     * Returns the ids of the unpinned clips that fall outside the newest [maxUnpinned], plus any
     * unpinned images beyond the newest [maxUnpinnedImages] (images are large, so fewer are
     * kept). Ordered by last update. Pinned clips are never returned.
     */
    fun overflowIds(
        clips: List<ClipboardItem>,
        maxUnpinned: Int,
        maxUnpinnedImages: Int = Int.MAX_VALUE
    ): List<String> {
        val unpinned = clips
            .filter { !it.pinned && it.id.isNotBlank() }
            .sortedByDescending { timestampMillis(it.updatedAt ?: it.createdAt) }
        val overflow = linkedSetOf<String>()
        unpinned.drop(maxUnpinned.coerceAtLeast(0)).mapTo(overflow) { it.id }
        unpinned.filter { it.isImage }.drop(maxUnpinnedImages.coerceAtLeast(0)).mapTo(overflow) { it.id }
        return overflow.toList()
    }
}

/** The text inside a pairing QR code: clipbridge://pair?code=K7M9-P4X2 */
object PairingLink {
    private const val PREFIX = "clipbridge://pair?code="
    private val BARE_CODE = Regex("^[A-Za-z0-9\\- ]+$")

    fun build(pairingCode: String): String =
        PREFIX + PairingCodeHelper.formatDisplay(pairingCode)

    /** Pulls a pairing code out of a scanned QR (a pairing link or a bare code), or null. */
    fun parse(scanned: String): String? {
        val trimmed = scanned.trim()
        val candidate = if (trimmed.startsWith("clipbridge://", ignoreCase = true)) {
            Regex("[?&]code=([^&#]+)").find(trimmed)?.groupValues?.get(1) ?: return null
        } else {
            trimmed
        }
        // A bare code is letters/digits with optional dashes or spaces; anything else (a URL) isn't.
        if (!BARE_CODE.matches(candidate)) return null
        return PairingCodeHelper.normalizeCode(candidate)?.let { PairingCodeHelper.formatDisplay(it) }
    }
}
