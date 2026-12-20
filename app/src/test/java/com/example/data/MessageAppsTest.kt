package com.example.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MessageAppsTest {
    @Test
    fun `whatsapp and sms apps are recognised`() {
        assertEquals(MessageSource.WHATSAPP, MessageApps.sourceOf("com.whatsapp", null))
        assertEquals(MessageSource.WHATSAPP, MessageApps.sourceOf("com.whatsapp.w4b", null))
        assertEquals(MessageSource.SMS, MessageApps.sourceOf("com.google.android.apps.messaging", null))
        assertEquals(MessageSource.SMS, MessageApps.sourceOf("org.custom.sms", "org.custom.sms"))
        assertEquals(MessageSource.APP, MessageApps.sourceOf("org.telegram.messenger", null))
    }

    @Test
    fun `forwarding follows the toggles`() {
        val config = MessageForwardingConfig(
            forwardSms = false,
            forwardWhatsApp = true,
            enabledOtherApps = setOf("org.telegram.messenger")
        )
        assertFalse(MessageApps.shouldForward("com.google.android.apps.messaging", null, config))
        assertTrue(MessageApps.shouldForward("com.whatsapp", null, config))
        assertTrue(MessageApps.shouldForward("org.telegram.messenger", null, config))
        assertFalse(MessageApps.shouldForward("com.slack", null, config))
    }

    @Test
    fun `seen apps round trip and sort by label`() {
        val encoded = MessageApps.encodeSeenApps(mapOf("com.slack" to "Slack", "org.signal" to "Sig|nal"))
        val decoded = MessageApps.decodeSeenApps(encoded)
        assertEquals(listOf("org.signal", "com.slack"), decoded.keys.toList())
        assertEquals("Sig nal", decoded["org.signal"])
    }

    @Test
    fun `seen apps ignore malformed entries`() {
        assertTrue(MessageApps.decodeSeenApps(setOf("|nolabel", "")).isEmpty())
        assertEquals("pkg.only", MessageApps.decodeSeenApps(setOf("pkg.only|"))["pkg.only"])
    }
}
