package com.example.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec

class RoomCryptoTest {

    // Low iteration count keeps tests fast; the derivation logic is identical.
    private fun secrets(code: String) = RoomCrypto.deriveFromCode(code, iterations = 1_000)

    private fun cipher(code: String) = RoomCrypto.cipherFor(
        secrets(code),
        encode = { Base64.getEncoder().encodeToString(it) },
        decode = { Base64.getDecoder().decode(it) }
    )

    @Test
    fun `pbkdf2 matches RFC 7914 test vector`() {
        val dk = RoomCrypto.pbkdf2HmacSha256("passwd".toByteArray(), "salt".toByteArray(), 1, 64)
        assertEquals(
            "55ac046e56e3089fec1691c22544b605f94185216dde0465e68b9d57c20dacbc" +
                "49ca9cccf179b645991664b39d77ef317c71b845b1e30bd509112041d3a19783",
            RoomCrypto.toHex(dk)
        )
    }

    @Test
    fun `pbkdf2 matches the JDK implementation`() {
        val ours = RoomCrypto.pbkdf2HmacSha256("K7M9P4X2".toByteArray(), "clipbridge_e2e_v2".toByteArray(), 2_000, 32)
        val jdk = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
            .generateSecret(PBEKeySpec("K7M9P4X2".toCharArray(), "clipbridge_e2e_v2".toByteArray(), 2_000, 256))
            .encoded
        assertEquals(RoomCrypto.toHex(jdk), RoomCrypto.toHex(ours))
    }

    @Test
    fun `room key is deterministic, rules-compatible and differs from the legacy key`() {
        val a = secrets("K7M9P4X2")
        assertEquals(a, secrets("K7M9P4X2"))
        assertTrue(Regex("^[a-f0-9]{64}$").matches(a.roomKey))
        assertNotEquals(PairingCodeHelper.toRoomKey("K7M9P4X2"), a.roomKey)
        assertNotEquals(a.roomKey, secrets("K7M9P4X3").roomKey)
    }

    @Test
    fun `encrypt then decrypt round trips and hides the plaintext`() {
        val c = cipher("K7M9P4X2")
        val text = "hunter2 🔑 ünïcödé"
        val sealed = c.encrypt(text)
        assertTrue(sealed.startsWith("e2:"))
        assertTrue(!sealed.contains("hunter2"))
        assertNotEquals("Random IV per message", sealed, c.encrypt(text))
        assertEquals(text, c.decrypt(sealed))
    }

    @Test
    fun `wrong code, tampering and plaintext payloads do not decrypt`() {
        val sealed = cipher("K7M9P4X2").encrypt("secret")
        assertNull(cipher("K7M9P4X3").decrypt(sealed))
        val raw = Base64.getDecoder().decode(sealed.removePrefix("e2:"))
        raw[raw.size - 1] = (raw[raw.size - 1].toInt() xor 1).toByte()
        assertNull(cipher("K7M9P4X2").decrypt("e2:" + Base64.getEncoder().encodeToString(raw)))
        assertNull(cipher("K7M9P4X2").decrypt("plain old clipboard text"))
        assertNull(cipher("K7M9P4X2").decrypt("e2:not base64!!"))
    }

    @Test
    fun `content hash is keyed per room and is not plain sha256`() {
        val h = cipher("K7M9P4X2").contentHash("482913")
        assertEquals(h, cipher("K7M9P4X2").contentHash("482913"))
        assertNotEquals(h, cipher("K7M9P4X3").contentHash("482913"))
        assertNotEquals(ClipClassifier.sha256Hex("482913"), h)
        assertTrue(Regex("^[a-f0-9]{64}$").matches(h))
    }

    @Test
    fun `max size plaintext still fits the Firestore content limit`() {
        val c = cipher("K7M9P4X2")
        val huge = ClipCipher.truncateUtf8("€".repeat(60_000)) // 3 bytes per char
        assertTrue(huge.toByteArray().size <= ClipCipher.MAX_PLAINTEXT_BYTES)
        assertTrue(c.encrypt(huge).length <= 100_000)
        assertTrue(c.encrypt("a".repeat(ClipCipher.MAX_PLAINTEXT_BYTES)).length <= 100_000)
    }

    @Test
    fun `truncateUtf8 never splits a surrogate pair`() {
        val emoji = "😀".repeat(10) // 4 bytes each
        val cut = ClipCipher.truncateUtf8(emoji, maxBytes = 10)
        assertEquals("😀😀", cut)
        assertEquals("short", ClipCipher.truncateUtf8("short", maxBytes = 10))
    }

    @Test
    fun `binary content round-trips and is kept apart from text`() {
        val c = cipher("K7M9P4X2")
        val image = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 1, 2, 3)
        val sealed = c.encryptBytes(image)
        assertTrue(sealed.startsWith("e2b:"))
        assertTrue(image.contentEquals(c.decryptBytes(sealed)))
        assertNull(c.decrypt(sealed))
        assertNull(c.decryptBytes(c.encrypt("hello")))
        assertNull(cipher("ZZZZ2222").decryptBytes(sealed))
    }

    /**
     * Fixed vectors shared with the Chrome extension's tests (extension/src/crypto.test.mjs), produced
     * independently with Python's hashlib + cryptography, so both apps provably interoperate.
     */
    @Test
    fun `matches the cross-platform test vectors`() {
        val secrets = RoomCrypto.deriveFromCode("K7M9P4X2")
        assertEquals("540a6a00acd005218a57abc5ef2f39bdd175ea6d77839c965d0065e9820ed595", secrets.roomKey)
        val c = RoomCrypto.cipherFor(
            secrets,
            encode = { Base64.getEncoder().encodeToString(it) },
            decode = { Base64.getDecoder().decode(it) }
        )
        assertEquals(
            "Hello from ClipBridge \uD83D\uDC4B",
            c.decrypt("e2:AAECAwQFBgcICQoLNGha0UgPgH/YoNcVoKWWrxhRhurz3yYf+vfz8rr3P8zABdAjgPK1MuHd")
        )
        assertEquals(
            "6ad4b1a6dcaaa082045ed36f6258d3a09f57d1bf63c547fd0be0cf1ed7aa49e6",
            c.contentHash("Hello from ClipBridge \uD83D\uDC4B")
        )
        val image = c.decryptBytes("e2b:AAECAwQFBgcICQoLg9XJXSYt5Ql5CMVds5023K2u/6E165Kk")
        assertTrue(byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(), 1, 2, 3, 4).contentEquals(image))
    }
}
