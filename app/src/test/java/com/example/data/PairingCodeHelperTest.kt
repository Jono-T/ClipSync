package com.example.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PairingCodeHelperTest {

    @Test
    fun `generated codes are formatted XXXX-XXXX from the unambiguous alphabet`() {
        repeat(200) {
            val code = PairingCodeHelper.generateCode()
            assertTrue(code, Regex("^[A-HJ-NP-Z2-9]{4}-[A-HJ-NP-Z2-9]{4}$").matches(code))
        }
    }

    @Test
    fun `normalizeCode strips separators and uppercases`() {
        assertEquals("K7M9P4X2", PairingCodeHelper.normalizeCode(" k7m9-p4x2 "))
    }

    @Test
    fun `normalizeCode rejects too short or too long codes`() {
        assertNull(PairingCodeHelper.normalizeCode("AB-12"))
        assertNull(PairingCodeHelper.normalizeCode("A".repeat(17)))
    }

    @Test
    fun `formatted and raw codes map to the same room`() {
        val a = PairingCodeHelper.toRoomKey(PairingCodeHelper.normalizeCode("K7M9-P4X2")!!)
        val b = PairingCodeHelper.toRoomKey(PairingCodeHelper.normalizeCode("k7m9p4x2")!!)
        assertEquals(a, b)
        assertTrue(Regex("^[a-f0-9]{64}$").matches(a))
        assertNotEquals(a, PairingCodeHelper.toRoomKey("K7M9P4X3"))
    }

    @Test
    fun `legacy room key matches the derivation used by the Firestore rules tests`() {
        // firestore.test.js: sha256("clipbridge_pair_v1:K7M9P4X2")
        assertEquals(
            ClipClassifier.sha256Hex("clipbridge_pair_v1:K7M9P4X2"),
            PairingCodeHelper.toRoomKey("K7M9P4X2")
        )
    }
}
