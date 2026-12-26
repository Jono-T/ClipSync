package com.example.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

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

    @Test
    fun `matches shared classifier vectors`() {
        val candidates = listOf(
            File("../shared/classifier_vectors.json"),
            File("shared/classifier_vectors.json")
        )
        val file = candidates.firstOrNull { it.exists() }
        assertTrue("shared/classifier_vectors.json not found", file != null)
        val entryRegex = Regex(""""input"\s*:\s*"((?:\\.|[^"\\])*)"\s*,\s*"expected"\s*:\s*"([A-Z]+)"""")
        val matches = entryRegex.findAll(file!!.readText()).toList()
        assertTrue("No vectors parsed from classifier_vectors.json", matches.isNotEmpty())
        matches.forEachIndexed { index, match ->
            val input = unescapeJsonString(match.groupValues[1])
            val expected = ClipContentType.valueOf(match.groupValues[2])
            assertEquals("Mismatch for vector $index: <$input>", expected, ClipClassifier.classify(input))
        }
    }

    private fun unescapeJsonString(raw: String): String {
        val sb = StringBuilder(raw.length)
        var i = 0
        while (i < raw.length) {
            val c = raw[i]
            if (c == '\\' && i + 1 < raw.length) {
                when (val next = raw[i + 1]) {
                    'n' -> sb.append('\n')
                    'r' -> sb.append('\r')
                    't' -> sb.append('\t')
                    '"' -> sb.append('"')
                    '\\' -> sb.append('\\')
                    else -> sb.append(next)
                }
                i += 2
            } else {
                sb.append(c)
                i++
            }
        }
        return sb.toString()
    }
}


