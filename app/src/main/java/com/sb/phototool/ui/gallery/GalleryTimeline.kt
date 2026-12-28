package com.sb.phototool.ui.gallery

import androidx.compose.runtime.mutableStateListOf
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

internal sealed interface GalleryEntry {
    data class Day(val label: String, val firstUri: String) : GalleryEntry
    data class Photo(val photo: GalleryPhoto) : GalleryEntry
}

/** Pages arrive in display order. Only new rows need duplicate checks and day headers. */
internal class GalleryTimeline(showDates: Boolean, private val zone: ZoneId = ZoneId.systemDefault()) {
    private val format = if (showDates) DateTimeFormatter.ofPattern("yyyy년 M월 d일 (E)", Locale.KOREAN) else null
    private val knownUris = hashSetOf<String>()
    private var previousDay: LocalDate? = null
    val entries = mutableStateListOf<GalleryEntry>()
    var lastPhoto: GalleryPhoto? = null
        private set
    val size get() = knownUris.size

    fun append(page: List<GalleryPhoto>): Boolean {
        val added = ArrayList<GalleryEntry>(page.size)
        for (photo in page) {
            if (!knownUris.add(photo.uri)) continue
            if (format != null) {
                val day = if (photo.addedSeconds in 1..253402300799L) {
                    Instant.ofEpochSecond(photo.addedSeconds).atZone(zone).toLocalDate()
                } else LocalDate.MIN
                if (day != previousDay) {
                    val title = if (day == LocalDate.MIN) "날짜 미상" else format.format(day)
                    added += GalleryEntry.Day(title, photo.uri)
                }
                previousDay = day
            }
            added += GalleryEntry.Photo(photo)
            lastPhoto = photo
        }
        if (added.isEmpty()) return false
        entries.addAll(added)
        return true
    }
}
