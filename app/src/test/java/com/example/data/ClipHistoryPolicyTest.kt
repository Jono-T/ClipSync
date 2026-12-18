package com.example.data

import com.google.firebase.Timestamp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ClipHistoryPolicyTest {

    private fun clip(id: String, seconds: Long, pinned: Boolean = false) = ClipboardItem(
        id = id,
        pinned = pinned,
        createdAt = Timestamp(seconds, 0),
        updatedAt = Timestamp(seconds, 0)
    )

    @Test
    fun `nothing to prune at or under the limit`() {
        val clips = listOf(clip("a", 1), clip("b", 2))
        assertTrue(ClipHistoryPolicy.overflowIds(clips, 2).isEmpty())
    }

    @Test
    fun `prunes the oldest unpinned clips and never pinned ones`() {
        val clips = listOf(
            clip("old-pinned", 1, pinned = true),
            clip("oldest", 2),
            clip("older", 3),
            clip("newer", 4),
            clip("newest", 5)
        )
        assertEquals(listOf("older", "oldest"), ClipHistoryPolicy.overflowIds(clips, 2))
    }
}
