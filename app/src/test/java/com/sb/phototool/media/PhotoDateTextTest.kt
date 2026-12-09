package com.sb.phototool.media

import com.sb.phototool.model.CanvasRatio
import com.sb.phototool.model.CollageJob
import com.sb.phototool.model.CollageMode
import com.sb.phototool.model.ExportSize
import com.sb.phototool.model.JobCodec
import com.sb.phototool.model.PhotoDateText
import com.sb.phototool.model.TileTransform
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PhotoDateTextTest {
    private fun job(tiles: List<TileTransform>, mode: CollageMode = CollageMode.LAYOUT) = CollageJob(
        id = "draft",
        tiles = tiles,
        ratio = CanvasRatio.SQUARE,
        gapPercent = 0f,
        cornerPercent = 0f,
        backgroundColor = -1,
        exportSize = ExportSize(),
        mode = mode,
        freeformCanvasAspect = if (mode == CollageMode.FREEFORM) 1f else null,
    )

    private fun date(
        dateTime: String = "2026-12-09T21:46:30+09:00",
        frame: NormalizedCell = NormalizedCell(.2f, .7f, .6f, .9f),
    ) = PhotoDateText(
        dateTime = dateTime,
        pattern = DEFAULT_PHOTO_DATE_PATTERN,
        text = defaultPhotoDateStyle("26.12.09 21:46").copy(frame = frame),
    )

    @Test fun exifWallTimeAndOffsetArePreserved() {
        val stored = parseExifPhotoDateTime("2026:12:09 21:46:30", "+09:00", "25")
        assertEquals("2026-12-09T21:46:30.250+09:00", stored)
        assertEquals("26.12.09 21:46", formatPhotoDateTime(stored!!, DEFAULT_PHOTO_DATE_PATTERN))
        assertEquals("2026년 12월 9일 오후 9:46", formatPhotoDateTime(stored, "yyyy년 M월 d일 a h:mm"))
        assertNull(parseExifPhotoDateTime("0000:00:00 00:00:00", "+09:00", null))
    }

    @Test fun patternsValidateAndLastUsedComesFirst() {
        assertEquals("yyyy-MM-dd", photoDatePatterns("yyyy-MM-dd").first())
        assertEquals(1, photoDatePatterns(DEFAULT_PHOTO_DATE_PATTERN).count { it == DEFAULT_PHOTO_DATE_PATTERN })
        assertTrue(isValidPhotoDatePattern("yyyy.MM.dd (EEE) HH:mm"))
        assertFalse(isValidPhotoDatePattern("'날짜'"))
        assertFalse(isValidPhotoDatePattern("yyyy-##-dd"))
        assertNull(formatPhotoDateTime("2026-12-09T21:46", "yyyy.MM.dd Z"))
    }

    @Test fun manualEntryKeepsRecordedOffset() {
        val manual = parseManualPhotoDateTime("2026.12.09 22:01")
        assertEquals("2026-12-09T22:01", manual)
        assertEquals(
            "2026-12-09T22:01+09:00",
            withPhotoDateOffset(manual!!, "2026-12-09T21:46+09:00"),
        )
        assertNull(parseManualPhotoDateTime("2026-13-09 22:01"))
    }

    @Test fun multiApplyAddsOnlyPossiblePhotosAndDefaultsToBottomLeft() {
        val before = job(listOf(
            TileTransform("a", elementId = "a"),
            TileTransform("b", elementId = "b"),
            TileTransform("c", elementId = "c", locked = true),
        ))
        val result = applyPhotoDateText(
            job = before,
            indices = listOf(0, 1, 2),
            captureDateTimes = mapOf(
                0 to "2026-12-09T21:46+09:00",
                1 to null,
                2 to "2026-12-08T10:00+09:00",
            ),
            manualDateTime = null,
            pattern = DEFAULT_PHOTO_DATE_PATTERN,
            style = defaultPhotoDateStyle(),
            canvasAspect = 1f,
        )
        assertEquals(1, result.added)
        assertEquals(1, result.skippedMissing)
        assertEquals(1, result.skippedLocked)
        val added = result.job.tiles[0].dateText!!
        assertEquals("26.12.09 21:46", added.text.text)
        assertEquals(-1, added.text.color)
        assertTrue(added.text.shadow)
        assertEquals(.04f, added.text.frame.left, .0001f)
        assertEquals(.96f, added.text.frame.bottom, .0001f)
        assertTrue(added.text.frame.right - added.text.frame.left <= .5f)
        assertNull(result.job.tiles[1].dateText)
        assertNull(result.job.tiles[2].dateText)
    }

    @Test fun singleMissingMetadataCanUseManualDateAndModifyKeepsPosition() {
        val before = job(listOf(TileTransform("a", elementId = "a", dateText = date())))
        val result = applyPhotoDateText(
            job = before,
            indices = listOf(0),
            captureDateTimes = emptyMap(),
            manualDateTime = "2027-01-02T03:04+09:00",
            pattern = "yyyy-MM-dd HH:mm",
            style = before.tiles[0].dateText!!.text,
            canvasAspect = 1f,
        )
        assertEquals(1, result.updated)
        val updated = result.job.tiles[0].dateText!!
        assertEquals("2027-01-02 03:04", updated.text.text)
        assertEquals(.2f, updated.text.frame.left, .0001f)
        assertEquals(.9f, updated.text.frame.bottom, .0001f)
    }

    @Test fun draggingAndScalingStayInsidePhotoFrame() {
        val before = job(listOf(TileTransform("a", elementId = "a", dateText = date())))
        val id = photoDateElementId(before.tiles[0], 0)
        val moved = updateDesignElement(
            before, id,
            frame = NormalizedCell(.9f, .9f, 1.3f, 1.1f),
            canvasAspect = 1f,
        )
        val movedFrame = moved.tiles[0].dateText!!.text.frame
        assertTrue(movedFrame.left >= 0f && movedFrame.top >= 0f)
        assertTrue(movedFrame.right <= 1f && movedFrame.bottom <= 1f)

        val scaled = updateDesignElement(
            before, id,
            frame = NormalizedCell(.1f, .6f, .9f, 1f),
            canvasAspect = 1f,
        )
        assertTrue(scaled.tiles[0].dateText!!.text.size > before.tiles[0].dateText!!.text.size)
        assertTrue(scaled.tiles[0].dateText!!.text.frame.right <= 1f)

        val locked = before.copy(tiles = listOf(before.tiles[0].copy(locked = true)))
        assertEquals(locked, updateDesignElement(locked, id, frame = NormalizedCell(0f, 0f, .4f, .2f), canvasAspect = 1f))
    }

    @Test fun freeformMoveKeepsRelativePlaceButResizeAndModeChangeReset() {
        val tile = TileTransform(
            "a", elementId = "a",
            freeform = NormalizedCell(.1f, .1f, .6f, .6f),
            dateText = date(),
        )
        val before = job(listOf(tile), CollageMode.FREEFORM)
        val moved = updateDesignElement(
            before, "a",
            frame = NormalizedCell(.2f, .1f, .7f, .6f),
            canvasAspect = 1f,
        )
        assertEquals(date().text.frame, moved.tiles[0].dateText!!.text.frame)

        val resized = updateDesignElement(
            before, "a",
            frame = NormalizedCell(.1f, .1f, .9f, .8f),
            canvasAspect = 1f,
        )
        assertEquals(.04f, resized.tiles[0].dateText!!.text.frame.left, .0001f)
        assertEquals(.96f, resized.tiles[0].dateText!!.text.frame.bottom, .0001f)

        val layout = job(listOf(tile.copy(freeform = null)))
        val freeform = changeCollageMode(layout, CollageMode.FREEFORM, canvasAspect = 1f)
        assertEquals(.04f, freeform.tiles[0].dateText!!.text.frame.left, .0001f)
        assertEquals(.96f, freeform.tiles[0].dateText!!.text.frame.bottom, .0001f)
    }

    @Test fun swapMovesDateAndReplaceOrEmptyDeletesIt() {
        val a = TileTransform("a", elementId = "slot-a", dateText = date("2026-12-09T21:46+09:00"))
        val b = TileTransform("b", elementId = "slot-b", dateText = date("2026-12-08T10:00+09:00"))
        val swapped = swapCollagePhotos(job(listOf(a, b)), 0, 1, canvasAspect = 1f)
        assertEquals("b", swapped.tiles[0].uri)
        assertEquals("2026-12-08T10:00+09:00", swapped.tiles[0].dateText!!.dateTime)
        assertEquals("2026-12-09T21:46+09:00", swapped.tiles[1].dateText!!.dateTime)
        assertEquals(.04f, swapped.tiles[0].dateText!!.text.frame.left, .0001f)
        assertEquals(.96f, swapped.tiles[1].dateText!!.text.frame.bottom, .0001f)

        assertNull(photoContent(a, TileTransform("new")).dateText)
        assertNull(photoContent(a, TileTransform("")).dateText)
    }

    @Test fun templateApplyKeepsDatesAndResetsPositions() {
        val current = job(listOf(
            TileTransform("a", elementId = "a", dateText = date()),
            TileTransform("b", elementId = "b", dateText = date("2026-12-08T10:00+09:00")),
        ))
        val template = collageTemplates.first { it.photoCount >= 2 }.document
        val applied = applyCollageTemplate(current, template)
        val dates = applied.tiles.mapNotNull { it.dateText }
        assertEquals(2, dates.size)
        dates.forEach {
            assertEquals(.04f, it.text.frame.left, .0001f)
            assertEquals(.96f, it.text.frame.bottom, .0001f)
        }
        assertTrue(applied.placementLocked)
        assertNotNull(collageDesignElements(applied, 1f).firstOrNull { it.kind == DesignElementKind.PHOTO_DATE })
    }

    @Test fun removingDateOrPhotoAndCodecRoundTrip() {
        val before = job(listOf(
            TileTransform("a", elementId = "a", dateText = date()),
            TileTransform("b", elementId = "b", dateText = date("2026-12-08T10:00+09:00")),
        ))
        assertEquals(before, JobCodec.decode(JobCodec.encode(before)))

        val dateRemoved = removeDesignElements(before, setOf(photoDateElementId(before.tiles[0], 0)), 1f)
        assertNull(dateRemoved.tiles[0].dateText)
        assertNotNull(dateRemoved.tiles[1].dateText)
        assertEquals(.2f, dateRemoved.tiles[1].dateText!!.text.frame.left, .0001f)

        val photoRemoved = removeDesignElements(before, setOf("a"), 1f)
        assertEquals(1, photoRemoved.tiles.size)
        assertEquals(.04f, photoRemoved.tiles[0].dateText!!.text.frame.left, .0001f)
        assertEquals(.96f, photoRemoved.tiles[0].dateText!!.text.frame.bottom, .0001f)
    }
}
