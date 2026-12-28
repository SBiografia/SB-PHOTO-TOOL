package com.sb.phototool.ui.gif

import com.sb.phototool.model.GifOutputFormat
import org.junit.Assert.*
import org.junit.Test

class GifTimingTest {
    @Test fun mp4PreviewUsesWholeFramesAndRoundsTheTotalOnce() {
        assertEquals(AnimationTiming(8, 667L, 333L), animationTiming(2, 300, GifOutputFormat.MP4))
        assertEquals(AnimationTiming(12, 1000L, 83L), animationTiming(12, 20, GifOutputFormat.MP4))
        assertEquals(AnimationTiming(2400, 200_000L, 2000L), animationTiming(100, 2000, GifOutputFormat.MP4))
        assertEquals(AnimationTiming(2, 600L, 300L), animationTiming(2, 300, GifOutputFormat.GIF))
    }

    @Test fun reorder_keepsEveryPhotoExactlyOnce() {
        val photos = listOf("one", "two", "three")
        assertEquals(listOf("two", "three", "one"), movedFrame(photos, 0, 2))
        assertEquals(listOf("three", "one", "two"), movedFrame(photos, 2, 0))
        assertEquals(photos, movedFrame(photos, 0, -1))
        assertEquals("1.25초", gifTime(1250))
    }
}
