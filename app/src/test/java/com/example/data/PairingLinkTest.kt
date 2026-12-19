package com.example.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PairingLinkTest {
    @Test
    fun `builds a link with the display code`() {
        assertEquals("clipbridge://pair?code=K7M9-P4X2", PairingLink.build("k7m9p4x2"))
    }

    @Test
    fun `parses links and bare codes`() {
        assertEquals("K7M9-P4X2", PairingLink.parse("clipbridge://pair?code=K7M9-P4X2"))
        assertEquals("K7M9-P4X2", PairingLink.parse("CLIPBRIDGE://pair?foo=1&code=k7m9p4x2"))
        assertEquals("K7M9-P4X2", PairingLink.parse("  k7m9-p4x2 "))
    }

    @Test
    fun `rejects other QR codes`() {
        assertNull(PairingLink.parse("https://example.com/some/page"))
        assertNull(PairingLink.parse("https://example.com"))
        assertNull(PairingLink.parse("clipbridge://pair"))
        assertNull(PairingLink.parse(""))
    }
}
