package com.aksonocr.scan.data.recognition

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class CharsetLoaderTest {

    @Test
    fun `parses the chars array of the real file layout`() {
        val json = """{"chars": ["", "ก", "ข", "ผู้", "ใช้"]}"""
        assertEquals(listOf("", "ก", "ข", "ผู้", "ใช้"), CharsetLoader.parse(json))
    }

    @Test
    fun `parses a bare json array`() {
        assertEquals(listOf("", "a", "b"), CharsetLoader.parse("""["", "a", "b"]"""))
    }

    @Test
    fun `ignores other keys that contain arrays`() {
        val json = """{"version": 1, "labels": [1, 2, 3], "chars": ["", "ก", "ข"]}"""
        assertEquals(listOf("", "ก", "ข"), CharsetLoader.parse(json))
    }

    @Test
    fun `handles escaped quotes and backslashes`() {
        val json = """{"chars": ["\"", "\\", "\n"]}"""
        assertEquals(listOf("\"", "\\", "\n"), CharsetLoader.parse(json))
    }

    @Test
    fun `fails loudly on broken input`() {
        assertThrows(IllegalArgumentException::class.java) { CharsetLoader.parse("") }
        assertThrows(IllegalArgumentException::class.java) { CharsetLoader.parse("{}") }
        assertThrows(IllegalArgumentException::class.java) { CharsetLoader.parse("""{"chars": []}""") }
    }
}
