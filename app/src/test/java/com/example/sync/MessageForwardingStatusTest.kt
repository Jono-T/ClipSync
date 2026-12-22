package com.example.sync

import com.google.firebase.firestore.FirebaseFirestoreException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class MessageForwardingStatusTest {
    @Test
    fun `permission denied points at the rules`() {
        val error = RuntimeException(
            "wrapped",
            FirebaseFirestoreException("denied", FirebaseFirestoreException.Code.PERMISSION_DENIED)
        )
        assertTrue(MessageForwardingStatus.describe(error).contains("firestore.rules"))
    }

    @Test
    fun `a successful forward clears the last error`() {
        MessageForwardingStatus.noteError("boom")
        assertEquals("boom", MessageForwardingStatus.state.value.lastError)
        MessageForwardingStatus.noteForwarded()
        assertNull(MessageForwardingStatus.state.value.lastError)
    }
}
