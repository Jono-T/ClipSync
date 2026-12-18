package com.example.data

import org.junit.Assert.assertEquals
import org.junit.Test

class ClipClassifierTest {

    @Test
    fun `sha256Hex matches a known vector`() {
        assertEquals(
            "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
            ClipClassifier.sha256Hex("abc")
        )
    }

    @Test
    fun `classifies urls emails and otps`() {
        assertEquals(ClipContentType.URL, ClipClassifier.classify("https://example.com/a?b=c"))
        assertEquals(ClipContentType.EMAIL, ClipClassifier.classify(" someone@example.org "))
        assertEquals(ClipContentType.OTP, ClipClassifier.classify("482913"))
    }

    @Test
    fun `classifies code snippets`() {
        assertEquals(ClipContentType.CODE, ClipClassifier.classify("fun main() { println(1) }"))
        assertEquals(ClipContentType.CODE, ClipClassifier.classify("SELECT * FROM clips"))
    }

    @Test
    fun `plain text stays text`() {
        assertEquals(ClipContentType.TEXT, ClipClassifier.classify("Pick up milk on the way home"))
        assertEquals(ClipContentType.TEXT, ClipClassifier.classify("123"))
    }
}
