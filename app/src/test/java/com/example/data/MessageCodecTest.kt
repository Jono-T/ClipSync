package com.example.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

// org.json is part of Android, so this runs under Robolectric.
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class MessageCodecTest {
    @Test
    fun `message survives encode and decode`() {
        val message = ForwardedMessage(
            packageName = "com.whatsapp",
            appLabel = "WhatsApp",
            source = MessageSource.WHATSAPP,
            title = "Family",
            sender = "Mum",
            isGroup = true,
            text = "Dinner at 7? \"quotes\" and emoji 🍝",
            postedAt = 1_766_000_000_000L,
            notificationKey = "0|com.whatsapp|1|abc|10123"
        )
        assertEquals(message, MessageCodec.decode(MessageCodec.encode(message)))
    }

    @Test
    fun `garbage decodes to null`() {
        assertNull(MessageCodec.decode("not json"))
    }
}
