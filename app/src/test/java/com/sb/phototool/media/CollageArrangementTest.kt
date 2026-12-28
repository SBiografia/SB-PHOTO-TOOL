package com.sb.phototool.media

import com.sb.phototool.model.JobCodec
import com.sb.phototool.model.TileTransform
import com.sb.phototool.ui.collage.CollageEditorState
import kotlin.random.Random
import org.junit.Assert.*
import org.junit.Test

class CollageArrangementTest {
    private fun draft(n: Int) = CollageEditorState.create(List(n) { "photo-$it" }).document

    @Test fun adaptivePartitionsCoverMixedPanoramasAndNeverScoreBelowTheDefault() {
        val random = Random(41)
        for (count in 2..MAX_COLLAGE_PHOTOS) {
            val options = collageLayouts(count)
            assertTrue(options.any { it.id == DIAGONAL_LAYOUT })
            assertTrue(options.any { it.id == FILM_LAYOUT })
            for (canvas in listOf(.5f, 1f, 1.77f)) {
                val ratios = List(count) { listOf(.04f, .65f, 1f, 1.5f, 999f, Float.NaN).random(random) }
                val layouts = adaptiveLayouts(ratios, canvas)
                assertEquals(3, layouts.size)
                for (layout in layouts) {
                    assertTrue("count $count / ${layout.id}", validCollageCells(layout.cells, count))
                    val job = draft(count).copy(layoutId = layout.id, customCells = layout.cells)
                    assertEquals(job, JobCodec.decode(JobCodec.encode(job)))
                }
                val suggested = layouts.first()
                assertTrue(visibleFraction(suggested.cells, ratios, canvas) >= visibleFraction(collageCells(count), ratios, canvas))
                for (hero in 0 until count) {
                    val cells = heroCells(count, hero, canvas)
                    assertTrue(validCollageCells(cells, count))
                    val cell = cells[hero]
                    assertEquals(.6f, (cell.right - cell.left) * (cell.bottom - cell.top), .00001f)
                }
            }
        }
    }

    @Test fun justifiedRowsMatchThePhotoRatiosWhenTheStripFitsExactly() {
        val ratios = listOf(.5f, 1.5f, 1.25f, .75f)
        val rows = adaptiveLayouts(ratios, 1f).single { it.id == "justified" }
        assertEquals(1f, visibleFraction(rows.cells, ratios, 1f), .0001f)
        assertEquals(.25f, rows.cells.first().right, .0001f)
    }

    @Test fun diagonalEdgesAreSharedAndHitTestingUsesTheClipAtEveryScale() {
        for (n in 2..MAX_COLLAGE_PHOTOS) {
            val job = draft(n).copy(layoutId = DIAGONAL_LAYOUT, gapPercent = 0f)
            val preview = collageTileBounds(job, 400f, 600f)
            val export = collageTileBounds(job, 1600f, 2400f)
            for (i in preview.indices) {
                val r = preview[i]
                assertTrue(r.slanted)
                assertEquals(4 * r.topLeftCut, export[i].topLeftCut, .0001f)
                if (r.bottomRightCut == 0f) continue
                val right = preview[i + 1]
                assertEquals(r.right, right.left + right.topLeftCut, .0001f)
                assertEquals(r.right - r.bottomRightCut, right.left, .0001f)
                val x = r.right - r.bottomRightCut / 2f
                assertTrue(r.containsPoint(x, r.top + 2))
                assertFalse(right.containsPoint(x, r.top + 2))
                assertTrue(right.containsPoint(x, r.bottom - 2))
                assertFalse(r.containsPoint(x, r.bottom - 2))
            }
        }
    }

    @Test fun splittingCreatesOnlyAnEmptySlotAndMergingNeverDiscardsPhotos() {
        val before = draft(3)
        for (horizontal in listOf(true, false)) {
            val split = splitCollageCell(before, 0, horizontal, 1f)
            assertEquals(4, split.tiles.size)
            assertEquals(before.tiles, split.tiles.take(3))
            assertEquals("", split.tiles.last().uri)
            assertTrue(3 in mergeCandidates(split, 0))
            val merged = mergeCollageCells(split, 3, 0, 1f)
            assertEquals(before.tiles, merged.tiles)
            assertEquals(collageCells(3), merged.customCells)
        }
        assertEquals(before, mergeCollageCells(before, 1, 2, 1f))
        val full = draft(15)
        assertEquals(full, splitCollageCell(full, 1, true, 1f))
        val locked = before.copy(tiles = before.tiles.map { it.copy(locked = true) })
        assertEquals(locked, splitCollageCell(locked, 1, true, 1f))
    }

    @Test fun shuffleRetainsLocksSlotIdsAndEmptyPositions() {
        val source = draft(4)
        val job = source.copy(tiles = source.tiles.mapIndexed { i, t -> when (i) {
            0 -> t.copy(locked = true)
            2 -> t.copy(uri = "")
            else -> t
        } })
        val result = shuffleCollage(job, 1f, Random(40))
        assertEquals(job.tiles[0], result.tiles[0])
        assertEquals(job.tiles[2], result.tiles[2])
        assertEquals(job.tiles[3].uri, result.tiles[1].uri)
        assertEquals(job.tiles[1].uri, result.tiles[3].uri)
        assertEquals(job.tiles.map { it.elementId }, result.tiles.map { it.elementId })
    }

    @Test fun faceCropRespectsQuarterTurnsAndMirrors() {
        val slot = PhotoRect(0f, 0f, 1f, 1f)
        val tile = TileTransform("p")
        fun adjusted(t: TileTransform) = centerPhotoCrop(t, slot, 200, 100, .25f, .5f)
        assertEquals(1f, adjusted(tile).panX, .001f)
        assertEquals(-1f, adjusted(tile.copy(flipHorizontal = true)).panX, .001f)
        assertEquals(1f, adjusted(tile.copy(quarterTurns = 1)).panY, .001f)
        assertEquals(-1f, adjusted(tile.copy(quarterTurns = 3)).panY, .001f)
    }

    @Test fun faceCropKeepsCornersCoveredWhenTheContentIsTilted() {
        val frame = PhotoRect(0f, 0f, 1f, 1f)
        val tile = TileTransform("p", frameRotation = 45f)
        val centered = centerPhotoCrop(tile, frame, 200, 100, .05f, .95f)
        val bounds = photoPlacement(200, 100, 1f, 1f, centered, contentRotation = true)
        val halfDiagonal = kotlin.math.sqrt(.5f)
        assertTrue(bounds.left <= .5f - halfDiagonal + .00001f)
        assertTrue(bounds.right >= .5f + halfDiagonal - .00001f)
        assertEquals(0f, centered.panY, .0001f)
    }
}
