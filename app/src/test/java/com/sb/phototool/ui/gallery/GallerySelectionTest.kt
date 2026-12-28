package com.sb.phototool.ui.gallery

import org.junit.Assert.*
import org.junit.Test
import com.sb.phototool.ui.compress.MAX_COMPRESSION_PHOTOS

class GallerySelectionTest {
    private fun photo(id: Int) = GalleryPhoto(id.toLong(), "content://photos/$id", "$id.jpg", 0)

    @Test fun tenthPhotoIsRejectedBeforeConfirmation() {
        val selection = GallerySelection().apply { beginSession("collage", 9) }
        repeat(9) { assertTrue(selection.toggle(photo(it))) }
        assertFalse(selection.toggle(photo(9)))
        assertEquals((0..8).map(::photo), selection.photos.toList())
    }
    @Test fun deselectThenReselectUsesNewOrderAndNoDuplicates() {
        val selection = GallerySelection().apply { beginSession("test", 9) }
        repeat(3) { selection.toggle(photo(it)) }
        assertEquals(2, selection.orderOf(photo(1).uri))
        selection.toggle(photo(1))
        assertEquals(0, selection.orderOf(photo(1).uri))
        assertEquals(2, selection.orderOf(photo(2).uri))
        selection.toggle(photo(1))
        selection.setSelected(photo(2), true)
        assertEquals(3, selection.orderOf(photo(1).uri))
        assertEquals(listOf(photo(0), photo(2), photo(1)), selection.photos.toList())
    }
    @Test fun singlePhotoReplacesSelection() {
        val selection = GallerySelection().apply { beginSession("split", 1) }
        selection.toggle(photo(1)); selection.toggle(photo(2))
        assertEquals(listOf(photo(2)), selection.photos.toList())
        selection.toggle(photo(2))
        assertTrue(selection.photos.isEmpty())
    }
    @Test fun sameSessionSurvivesRecreationButNewSessionClears() {
        val selection = GallerySelection().apply { beginSession("one", 9); toggle(photo(1)) }
        selection.beginSession("one", 9)
        assertEquals(1, selection.photos.size)
        selection.beginSession("two", 9)
        assertTrue(selection.photos.isEmpty())
    }
    @Test fun dragSelectionDoesNotToggleAlreadySelectedPhotos() {
        val selection = GallerySelection().apply { beginSession("drag", 9) }
        repeat(20) { selection.setSelected(photo(it % 6), true) }
        assertEquals(6, selection.photos.size)
        repeat(20) { selection.setSelected(photo(it % 6), false) }
        assertTrue(selection.photos.isEmpty())
    }
    @Test fun compressionRejectsTheHundredAndFirstPhoto() {
        val selection = GallerySelection().apply { beginSession("compression", MAX_COMPRESSION_PHOTOS) }
        repeat(100) { assertTrue(selection.setSelected(photo(it), true)) }
        assertFalse(selection.setSelected(photo(100), true))
        assertEquals(100, selection.photos.size)
    }
    @Test fun selectAllUsesCandidateOrderAndStopsAtOneHundred() {
        val selection = GallerySelection().apply { beginSession("compression", MAX_COMPRESSION_PHOTOS) }
        val candidates = (199 downTo 0).map(::photo)
        assertEquals(100, selection.selectAll(candidates))
        assertEquals(candidates.take(100), selection.photos.toList())
        assertEquals(0, selection.selectAll(candidates))
    }
    @Test fun selectAllPreservesOtherAlbumsAndDoesNotDuplicateExistingPhotos() {
        val selection = GallerySelection().apply { beginSession("compression", MAX_COMPRESSION_PHOTOS) }
        selection.toggle(photo(200))
        selection.toggle(photo(5))
        assertEquals(98, selection.selectAll((0..100).map(::photo)))
        assertEquals(listOf(photo(200), photo(5)), selection.photos.take(2))
        assertEquals(100, selection.photos.map { it.uri }.distinct().size)
    }
    @Test fun selectAllHandlesEmptyAndSmallAlbumsAndDuplicateCandidates() {
        val selection = GallerySelection().apply { beginSession("compression", MAX_COMPRESSION_PHOTOS) }
        assertEquals(0, selection.selectAll(emptyList()))
        assertEquals(2, selection.selectAll(listOf(photo(1), photo(1), photo(2))))
        assertEquals(listOf(photo(1), photo(2)), selection.photos.toList())
    }
}
