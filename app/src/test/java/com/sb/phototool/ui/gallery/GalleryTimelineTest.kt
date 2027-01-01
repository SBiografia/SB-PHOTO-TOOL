package com.sb.phototool.ui.gallery

import java.time.Instant
import java.time.ZoneId
import org.junit.Assert.*
import org.junit.Test

class GalleryTimelineTest {
    private val first = Instant.parse("2026-12-27T15:00:00Z").toEpochMilli()
    private fun photo(id: Int, date: Long = first) = GalleryPhoto(id.toLong(), "content://gallery/$id", "$id.jpg", date)

    @Test fun onlyNewRowsAreAppendedAndDayHeaderSpansPages() {
        val timeline = GalleryTimeline(true, ZoneId.of("Asia/Seoul"))
        assertTrue(timeline.append(listOf(photo(1), photo(2))))
        val oldHeader = timeline.entries.first()
        assertTrue(timeline.append(listOf(photo(2), photo(3, first - 1), photo(4, first - 2))))
        assertSame(oldHeader, timeline.entries.first())
        assertEquals(4, timeline.size)
        assertEquals(listOf("2026년 12월 28일 (월)", "2026년 12월 27일 (일)"),
            timeline.entries.filterIsInstance<GalleryEntry.Day>().map { it.label })
        assertEquals(photo(4, first - 2), timeline.lastPhoto)
        assertFalse(timeline.append(listOf(photo(1), photo(4))))
        assertFalse(timeline.append(emptyList()))
        assertEquals(photo(4, first - 2), timeline.lastPhoto)
    }

    @Test fun sizeSortHasNoHeadersAndPreservesProviderOrder() {
        val timeline = GalleryTimeline(false)
        val page = listOf(photo(6, Long.MAX_VALUE), photo(2, 0), photo(9))
        timeline.append(page)
        assertEquals(page.map { GalleryEntry.Photo(it) }, timeline.entries.toList())
    }

    @Test fun invalidDatesDoNotAbortThePage() {
        val timeline = GalleryTimeline(true)
        timeline.append(listOf(photo(6, Long.MAX_VALUE), photo(2, 0), photo(9)))
        assertEquals("날짜 미상", (timeline.entries.first() as GalleryEntry.Day).label)
        assertEquals(3, timeline.size)
    }

    @Test fun repeatedPageBoundariesDoNotMultiplyRows() {
        val timeline = GalleryTimeline(true)
        repeat(100) { page ->
            val start = 120 * page
            timeline.append((start..(start + 120)).map { photo(it) })
        }
        assertEquals(12_001, timeline.size)
        assertEquals(12_002, timeline.entries.size)
        assertEquals(photo(12_000), timeline.lastPhoto)
    }
}
