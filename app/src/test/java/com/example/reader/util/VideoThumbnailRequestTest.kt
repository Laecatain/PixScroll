package com.example.reader.util

import com.example.reader.data.model.MediaItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class VideoThumbnailRequestTest {
    @get:Rule val temp = TemporaryFolder()
    private val video = MediaItem(null, "clip.mp4", "video/mp4", 100, 12, "/Movies/clip.mp4")

    @Test fun `Coil distinguishes strategy and video revision while decoder receives strategy name`() {
        val first = video.videoFrameParameters(VideoCoverStrategy.EXACT_1S)
        val middle = video.videoFrameParameters(VideoCoverStrategy.MID_FRAME)
        assertEquals("MID_FRAME", middle.value<String>("video_cover_strategy"))
        assertNotEquals(first.memoryCacheKeys(), middle.memoryCacheKeys())
        val replaced = video.copy(dateModified = 13).videoFrameParameters(VideoCoverStrategy.MID_FRAME)
        assertNotEquals(middle.memoryCacheKeys(), replaced.memoryCacheKeys())
    }

    @Test fun `stale paths and missing or empty files do not count as hits`() {
        val manager = ThumbnailManager(temp.root)
        val old = checkNotNull(manager.gridThumbnailTarget(video, VideoCoverStrategy.EXACT_1S))
        old.writeText("old")
        val stale = video.copy(thumbnailPath = old.absolutePath)
        val current = checkNotNull(manager.gridThumbnailTarget(stale, VideoCoverStrategy.MID_FRAME))
        assertNotEquals(old, current)
        assertFalse(current.isUsableThumbnail())
        current.createNewFile()
        assertFalse(current.isUsableThumbnail())
        current.writeText("new")
        assertTrue(current.isUsableThumbnail())
        assertTrue(old.isUsableThumbnail())
        assertFalse(temp.root.isUsableThumbnail())
        assertNull(manager.gridThumbnailTarget(stale.copy(folderPath = ""), VideoCoverStrategy.MID_FRAME))
    }
}
