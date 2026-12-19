package com.example.data

import org.junit.Assert.assertEquals
import org.junit.Test

class RedactRoomKeysTest {
    @Test
    fun `room keys in Firestore paths are shortened before logging`() {
        val key = "a".repeat(64)
        assertEquals("syncRooms/aaaaaa…/clips/abc", redactRoomKeys("syncRooms/$key/clips/abc"))
        assertEquals("syncRooms/short/clips", redactRoomKeys("syncRooms/short/clips"))
    }
}
