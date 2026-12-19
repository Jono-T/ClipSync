package com.example.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ImageClipCodecTest {
    @Test
    fun `detects image types from magic bytes`() {
        assertEquals("image/jpeg", ImageClipCodec.mimeType(byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0)))
        assertEquals("image/png", ImageClipCodec.mimeType(byteArrayOf(0x89.toByte(), 'P'.code.toByte(), 'N'.code.toByte(), 'G'.code.toByte(), 13, 10, 26, 10)))
        assertEquals("image/webp", ImageClipCodec.mimeType("RIFF\u0000\u0000\u0000\u0000WEBPVP8 ".toByteArray(Charsets.ISO_8859_1)))
        assertNull(ImageClipCodec.mimeType("hello".toByteArray()))
    }

    @Test
    fun `scales only images larger than the limit`() {
        assertEquals(1f, ImageClipCodec.scaleToFit(1000, 800, 2048))
        assertEquals(0.5f, ImageClipCodec.scaleToFit(4096, 1000, 2048))
        assertEquals(0.5f, ImageClipCodec.scaleToFit(1000, 4096, 2048))
    }
}
