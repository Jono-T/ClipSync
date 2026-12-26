package com.example.data

import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.CodingErrorAction
import java.security.GeneralSecurityException
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * End-to-end encryption for a pairing room.
 *
 * Everything is derived from the pairing code, which never leaves the devices:
 *
 *     master  = PBKDF2-HMAC-SHA256(code, "clipbridge_e2e_v2", 300k iterations)
 *     roomKey = HMAC(master, "room-id")   -> Firestore path (64 hex chars, as the rules expect)
 *     encKey  = HMAC(master, "clip-enc")  -> AES-256-GCM key for clip content
 *     hashKey = HMAC(master, "clip-hash") -> keyed dedupe hash stored as contentHash
 *
 * The room key is derived from the slow master secret, so it can't be used to brute-force the
 * code cheaply the way the old SHA-256(code) room key could.
 */
object RoomCrypto {
    const val KDF_ITERATIONS = 300_000
    private const val KDF_SALT = "clipbridge_e2e_v2"
    private const val HMAC = "HmacSHA256"

    data class RoomSecrets(val roomKey: String, val masterSecretHex: String)

    /** Slow (hundreds of ms on a phone): call off the main thread. */
    fun deriveFromCode(normalizedCode: String, iterations: Int = KDF_ITERATIONS): RoomSecrets {
        val master = pbkdf2HmacSha256(
            password = normalizedCode.toByteArray(Charsets.UTF_8),
            salt = KDF_SALT.toByteArray(Charsets.UTF_8),
            iterations = iterations,
            keyLength = 32
        )
        return RoomSecrets(
            roomKey = toHex(hmac(master, "room-id")),
            masterSecretHex = toHex(master)
        )
    }

    fun cipherFor(
        secrets: RoomSecrets,
        encode: (ByteArray) -> String,
        decode: (String) -> ByteArray
    ): ClipCipher {
        val master = fromHex(secrets.masterSecretHex)
        return ClipCipher(
            roomKey = secrets.roomKey,
            encKey = hmac(master, "clip-enc"),
            hashKey = hmac(master, "clip-hash"),
            encode = encode,
            decode = decode
        )
    }

    /** PBKDF2-HMAC-SHA256 (RFC 8018). Implemented on Mac so it works on every API level we support. */
    fun pbkdf2HmacSha256(password: ByteArray, salt: ByteArray, iterations: Int, keyLength: Int): ByteArray {
        require(iterations >= 1 && keyLength >= 1)
        val mac = Mac.getInstance(HMAC).apply { init(SecretKeySpec(password, HMAC)) }
        val hLen = mac.macLength
        val blocks = (keyLength + hLen - 1) / hLen
        val out = ByteArray(blocks * hLen)
        for (block in 1..blocks) {
            mac.update(salt)
            mac.update(ByteBuffer.allocate(4).putInt(block).array())
            var u = mac.doFinal()
            val t = u.copyOf()
            repeat(iterations - 1) {
                u = mac.doFinal(u)
                for (i in t.indices) t[i] = (t[i].toInt() xor u[i].toInt()).toByte()
            }
            t.copyInto(out, (block - 1) * hLen)
        }
        return out.copyOf(keyLength)
    }

    internal fun hmac(key: ByteArray, label: String): ByteArray =
        Mac.getInstance(HMAC).run {
            init(SecretKeySpec(key, HMAC))
            doFinal(label.toByteArray(Charsets.UTF_8))
        }

    internal fun toHex(bytes: ByteArray): String = bytes.joinToString("") { "%02x".format(it) }

    internal fun fromHex(hex: String): ByteArray {
        require(hex.length % 2 == 0) { "Invalid hex" }
        return ByteArray(hex.length / 2) { hex.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
    }
}

class ClipCipher internal constructor(
    private val roomKey: String,
    private val encKey: ByteArray,
    private val hashKey: ByteArray,
    private val encode: (ByteArray) -> String,
    private val decode: (String) -> ByteArray
) {
    private val random = SecureRandom()

    /** Encrypts [plaintext] as "e2:" + base64(iv || ciphertext || tag), bound to this room. */
    fun encrypt(plaintext: String): String = PREFIX + encode(seal(plaintext.toByteArray(Charsets.UTF_8)))

    /** Returns null when [payload] isn't ours, was tampered with, or belongs to another room. */
    fun decrypt(payload: String): String? {
        if (!payload.startsWith(PREFIX)) return null
        return open(payload.substring(PREFIX.length))?.let { String(it, Charsets.UTF_8) }
    }

    /** Encrypts binary content (images) as "e2b:" + base64(iv || ciphertext || tag). */
    fun encryptBytes(data: ByteArray): String = BINARY_PREFIX + encode(seal(data))

    fun decryptBytes(payload: String): ByteArray? {
        if (!payload.startsWith(BINARY_PREFIX)) return null
        return open(payload.substring(BINARY_PREFIX.length))
    }

    /** Encrypts a small preview thumbnail (stored inline in clips) as "e2t:" + base64(...). */
    fun encryptThumbnail(data: ByteArray): String = THUMBNAIL_PREFIX + encode(seal(data))

    fun decryptThumbnail(payload: String): ByteArray? {
        if (!payload.startsWith(THUMBNAIL_PREFIX)) return null
        return open(payload.substring(THUMBNAIL_PREFIX.length))
    }

    private fun seal(data: ByteArray): ByteArray {
        val iv = ByteArray(IV_BYTES).also { random.nextBytes(it) }
        val cipher = Cipher.getInstance(TRANSFORMATION).apply {
            init(Cipher.ENCRYPT_MODE, SecretKeySpec(encKey, "AES"), GCMParameterSpec(TAG_BITS, iv))
            updateAAD(roomKey.toByteArray(Charsets.UTF_8))
        }
        return iv + cipher.doFinal(data)
    }

    private fun open(encoded: String): ByteArray? {
        return try {
            val raw = decode(encoded)
            if (raw.size <= IV_BYTES) return null
            val cipher = Cipher.getInstance(TRANSFORMATION).apply {
                init(
                    Cipher.DECRYPT_MODE,
                    SecretKeySpec(encKey, "AES"),
                    GCMParameterSpec(TAG_BITS, raw, 0, IV_BYTES)
                )
                updateAAD(roomKey.toByteArray(Charsets.UTF_8))
            }
            cipher.doFinal(raw, IV_BYTES, raw.size - IV_BYTES)
        } catch (_: GeneralSecurityException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    /** Keyed hash for server-side dedupe: equal clips match, but the server can't test guesses (e.g. OTPs). */
    fun contentHash(plaintext: String): String = contentHash(plaintext.toByteArray(Charsets.UTF_8))

    fun contentHash(data: ByteArray): String =
        RoomCrypto.toHex(
            Mac.getInstance("HmacSHA256").run {
                init(SecretKeySpec(hashKey, "HmacSHA256"))
                doFinal(data)
            }
        )

    companion object {
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val PREFIX = "e2:"
        private const val BINARY_PREFIX = "e2b:"
        private const val THUMBNAIL_PREFIX = "e2t:"
        private const val IV_BYTES = 12
        private const val TAG_BITS = 128

        /**
         * Largest text plaintext (UTF-8 bytes) we sync. firestore.rules allows up to 950,000
         * characters so encrypted images (<=600 KB) fit, while text clips are intentionally capped
         * lower to keep list snapshots fast and lightweight.
         */
        const val MAX_PLAINTEXT_BYTES = 74_000

        /** Truncates to at most [maxBytes] of UTF-8 without splitting a character. */
        fun truncateUtf8(text: String, maxBytes: Int = MAX_PLAINTEXT_BYTES): String {
            if (text.length * 3 <= maxBytes) return text
            val encoder = Charsets.UTF_8.newEncoder()
                .onMalformedInput(CodingErrorAction.REPLACE)
                .onUnmappableCharacter(CodingErrorAction.REPLACE)
            val input = CharBuffer.wrap(text)
            encoder.encode(input, ByteBuffer.allocate(maxBytes), true)
            return text.substring(0, input.position())
        }
    }
}
