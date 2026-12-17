package com.example.reader.ui.classification

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class VideoDisplayNameTest {
    @Test fun `unique names and repeated copies of the same path need no hint`() {
        val paths = listOf("/A/clip.mp4", "/A/clip.mp4", "/B/otherclip.mp4", "/C/clip.mkv")
        assertTrue(disambiguatedVideoNames(paths).isEmpty())
        assertTrue(disambiguatedVideoNames(emptyList()).isEmpty())
    }

    @Test fun `each repeated name reveals only the shortest distinguishing parent suffix`() {
        val expected = mapOf(
            "/private/one/旅行/clip.mp4" to "one/旅行",
            "/private/two/旅行/clip.mp4" to "two/旅行",
            "/private/three/别的旅行/clip.mp4" to "别的旅行",
            "/private/one/旅行/video.mp4" to "旅行",
            "/private/two/其他/video.mp4" to "其他",
        )
        val paths = expected.keys.toList() + listOf("/private/other/unique.mp4", expected.keys.first())
        assertEquals(expected, disambiguatedVideoNames(paths))
        assertEquals(expected, disambiguatedVideoNames(paths.reversed()))
    }

    @Test fun `root and a path that is an entire suffix are distinguishable`() {
        val expected = mapOf(
            "/clip.mp4" to "/",
            "/Movies/clip.mp4" to "/Movies",
            "/private/old/Movies/clip.mp4" to "old/Movies",
        )
        assertEquals(expected, disambiguatedVideoNames(expected.keys.toList()))
    }

    @Test fun `unsafe text is visible and cannot collide with literal escapes`() {
        val expected = mapOf(
            "/A\nB/clip.mp4" to "A\\u000aB",
            "/A\\u000aB/clip.mp4" to "A\\\\u000aB",
            "/A\u202eB/clip.mp4" to "A\\u202eB",
            "/A\u2028B/clip.mp4" to "A\\u2028B",
            "/A /clip.mp4" to "A\\u0020",
            "/A/clip.mp4" to "A",
            "/📷 旅行/clip.mp4" to "📷 旅行",
        )
        assertEquals(expected, disambiguatedVideoNames(expected.keys.toList()))
        assertEquals("片\\u0009名\\u2066.mp4", safeVideoName("片\t名\u2066.mp4"))
    }

    @Test fun `large shared filename group retains distinct short hints`() {
        val paths = List(50_000) { "/private/set-$it/Movies/clip.mp4" }
        val hints = disambiguatedVideoNames(paths)
        assertEquals(paths.size, hints.size)
        paths.forEachIndexed { i, path -> assertEquals("set-$i/Movies", hints[path]) }
    }
}
