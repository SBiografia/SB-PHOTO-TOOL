package com.sb.phototool.media

import android.content.Context
import android.net.Uri
import android.provider.MediaStore
import androidx.exifinterface.media.ExifInterface
import com.sb.phototool.model.CollageFont
import com.sb.phototool.model.CollageJob
import com.sb.phototool.model.CollageText
import com.sb.phototool.model.PhotoDateText
import com.sb.phototool.model.TextAlignment
import java.time.Instant
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.time.temporal.TemporalAccessor
import java.util.Locale
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

const val DEFAULT_PHOTO_DATE_PATTERN = "yy.MM.dd HH:mm"

val PHOTO_DATE_PATTERNS = listOf(
    DEFAULT_PHOTO_DATE_PATTERN,
    "yyyy.MM.dd HH:mm",
    "yyyy-MM-dd HH:mm",
    "yyyy/MM/dd HH:mm",
    "yyyy.MM.dd",
    "yy.MM.dd",
    "MM.dd HH:mm",
    "yyyy년 M월 d일 HH:mm",
    "yyyy년 M월 d일 a h:mm",
    "yy.MM.dd a h:mm",
    "yyyy.MM.dd HH:mm:ss",
    "yyyy-MM-dd HH:mm:ss",
    "yyyy.MM.dd (EEE) HH:mm",
    "EEE yyyy.MM.dd HH:mm",
    "M/d/yyyy h:mm a",
    "dd.MM.yyyy HH:mm",
)

/** The most recently used pattern is offered first, without duplicating it. */
fun photoDatePatterns(lastUsed: String?): List<String> =
    (listOfNotNull(lastUsed?.takeIf { it.isNotBlank() }) + PHOTO_DATE_PATTERNS).distinct()

fun parseStoredPhotoDateTime(value: String): TemporalAccessor? = runCatching {
    OffsetDateTime.parse(value)
}.recoverCatching {
    LocalDateTime.parse(value)
}.getOrNull()

fun formatPhotoDateTime(value: String, pattern: String): String? {
    val temporal = parseStoredPhotoDateTime(value) ?: return null
    if (!isValidPhotoDatePattern(pattern)) return null
    return runCatching {
        DateTimeFormatter.ofPattern(pattern, Locale.KOREAN).format(temporal)
    }.getOrNull()?.takeIf { it.isNotBlank() }
}

fun isValidPhotoDatePattern(pattern: String): Boolean {
    if (pattern.isBlank() || pattern.length > 80) return false
    // A pattern made only of quoted literals would not show the date at all.
    val unquoted = pattern.replace(Regex("'[^']*'"), "")
    if (unquoted.none { it in "yYuMLdDEeHhkKmsSaA" }) return false
    return runCatching {
        DateTimeFormatter.ofPattern(pattern, Locale.KOREAN)
            .format(OffsetDateTime.of(2026, 12, 9, 21, 46, 30, 0, ZoneOffset.ofHours(9)))
    }.isSuccess
}

/** Value shown in the direct-entry field; seconds appear only when present. */
fun photoDateTimeInputValue(value: String): String {
    val temporal = parseStoredPhotoDateTime(value) ?: return ""
    val local = when (temporal) {
        is OffsetDateTime -> temporal.toLocalDateTime()
        is LocalDateTime -> temporal
        else -> return ""
    }
    val pattern = if (local.second == 0 && local.nano == 0) "yyyy-MM-dd HH:mm" else "yyyy-MM-dd HH:mm:ss"
    return local.format(DateTimeFormatter.ofPattern(pattern, Locale.ROOT))
}

fun parseManualPhotoDateTime(input: String): String? {
    val value = input.trim()
    if (value.isEmpty()) return null
    parseStoredPhotoDateTime(value)?.let { return value }
    val patterns = listOf(
        "yyyy-MM-dd HH:mm:ss", "yyyy-MM-dd HH:mm",
        "yyyy.MM.dd HH:mm:ss", "yyyy.MM.dd HH:mm",
        "yyyy/MM/dd HH:mm:ss", "yyyy/MM/dd HH:mm",
        "yyyy-MM-dd'T'HH:mm:ss", "yyyy-MM-dd'T'HH:mm",
    )
    for (pattern in patterns) {
        val parsed = runCatching {
            LocalDateTime.parse(value, DateTimeFormatter.ofPattern(pattern, Locale.ROOT))
        }.getOrNull()
        if (parsed != null) return parsed.toString()
    }
    return null
}

/** Keeps a manually edited wall time in the offset the photo recorded. */
fun withPhotoDateOffset(dateTime: String, reference: String?): String {
    val local = parseStoredPhotoDateTime(dateTime) as? LocalDateTime ?: return dateTime
    val offset = (reference?.let(::parseStoredPhotoDateTime) as? OffsetDateTime)?.offset ?: return dateTime
    return OffsetDateTime.of(local, offset).toString()
}

fun parseExifPhotoDateTime(dateTime: String?, offset: String?, subSecond: String?): String? {
    val match = Regex("""(\d{4}):(\d{2}):(\d{2})[ T](\d{2}):(\d{2}):(\d{2})""")
        .matchEntire(dateTime?.trim().orEmpty()) ?: return null
    val parts = match.groupValues.drop(1).map { it.toInt() }
    if (parts[0] <= 1900) return null
    val nanos = subSecond?.filter(Char::isDigit)?.take(9)?.padEnd(9, '0')?.toIntOrNull() ?: 0
    val local = runCatching {
        LocalDateTime.of(parts[0], parts[1], parts[2], parts[3], parts[4], parts[5], nanos)
    }.getOrNull() ?: return null
    val zoneOffset = offset?.trim()?.takeIf { it.isNotEmpty() }?.let {
        runCatching { ZoneOffset.of(it) }.getOrNull()
    }
    return if (zoneOffset == null) local.toString() else OffsetDateTime.of(local, zoneOffset).toString()
}

/**
 * Reads the capture time without converting it to this phone's time zone.
 * EXIF wall time (with its recorded offset when present) wins; MediaStore
 * DATE_TAKEN is only an epoch, so that fallback necessarily uses the
 * device zone.
 */
fun readPhotoCaptureDateTime(context: Context, uri: Uri): String? {
    val resolver = context.contentResolver
    val exif = runCatching {
        resolver.openInputStream(uri)?.use { input ->
            val tags = ExifInterface(input)
            listOf(
                Triple(
                    tags.getAttribute(ExifInterface.TAG_DATETIME_ORIGINAL),
                    tags.getAttribute(ExifInterface.TAG_OFFSET_TIME_ORIGINAL),
                    tags.getAttribute(ExifInterface.TAG_SUBSEC_TIME_ORIGINAL),
                ),
                Triple(
                    tags.getAttribute(ExifInterface.TAG_DATETIME_DIGITIZED),
                    tags.getAttribute(ExifInterface.TAG_OFFSET_TIME_DIGITIZED),
                    tags.getAttribute(ExifInterface.TAG_SUBSEC_TIME_DIGITIZED),
                ),
                Triple(
                    tags.getAttribute(ExifInterface.TAG_DATETIME),
                    tags.getAttribute(ExifInterface.TAG_OFFSET_TIME),
                    tags.getAttribute(ExifInterface.TAG_SUBSEC_TIME),
                ),
            ).firstNotNullOfOrNull { (date, offset, subSecond) ->
                parseExifPhotoDateTime(date, offset, subSecond)
            }
        }
    }.getOrNull()
    if (exif != null) return exif

    return runCatching {
        resolver.query(uri, arrayOf(MediaStore.Images.Media.DATE_TAKEN), null, null, null)?.use { cursor ->
            if (!cursor.moveToFirst()) return@use null
            val taken = cursor.getLong(0)
            if (taken <= 0L) null
            else OffsetDateTime.ofInstant(Instant.ofEpochMilli(taken), ZoneId.systemDefault()).toString()
        }
    }.getOrNull()
}

fun defaultPhotoDateStyle(display: String = "") = CollageText(
    id = "photo-date",
    text = display,
    frame = NormalizedCell(.04f, .86f, .54f, .96f),
    rotation = 0f,
    layer = 0,
    color = -1,
    font = CollageFont.SANS,
    size = .055f,
    alignment = TextAlignment.LEFT,
    outline = 0f,
    outlineColor = 0xFF000000.toInt(),
    shadow = true,
)

/**
 * Keeps a relative date frame, including its rotated bounds, inside the
 * photo frame. [frameAspect] is photo-frame width / height; relative y
 * coordinates are fractions of frame height, so rotation needs it.
 */
fun clampPhotoDateFrame(frame: NormalizedCell, rotation: Float, frameAspect: Float): NormalizedCell {
    val aspect = frameAspect.takeIf { it.isFinite() && it > 0f }?.coerceIn(.05f, 20f) ?: 1f
    var width = (frame.right - frame.left).takeIf { it.isFinite() }?.coerceIn(.01f, 1f) ?: .5f
    var height = (frame.bottom - frame.top).takeIf { it.isFinite() }?.coerceIn(.01f, 1f) ?: .1f
    val radians = Math.toRadians((rotation.takeIf { it.isFinite() } ?: 0f).toDouble())
    val cosine = abs(cos(radians)).toFloat()
    val sine = abs(sin(radians)).toFloat()

    fun rotatedBounds(): Pair<Float, Float> {
        val physicalHeight = height / aspect
        return (cosine * width + sine * physicalHeight) to
            ((sine * width + cosine * physicalHeight) * aspect)
    }

    var bounds = rotatedBounds()
    val scale = min(1f, min(1f / bounds.first, 1f / bounds.second))
    if (scale < 1f) {
        width *= scale
        height *= scale
        bounds = rotatedBounds()
    }
    val centerX = ((frame.left + frame.right) / 2f).takeIf { it.isFinite() } ?: .5f
    val centerY = ((frame.top + frame.bottom) / 2f).takeIf { it.isFinite() } ?: .5f
    val clampedX = centerX.coerceIn(bounds.first / 2f, 1f - bounds.first / 2f)
    val clampedY = centerY.coerceIn(bounds.second / 2f, 1f - bounds.second / 2f)
    return NormalizedCell(
        clampedX - width / 2f,
        clampedY - height / 2f,
        clampedX + width / 2f,
        clampedY + height / 2f,
    )
}

private fun photoDateFrameHeight(size: Float, lineSpacing: Float, frameAspect: Float): Float =
    (1.3f * size * frameAspect.coerceIn(.05f, 20f) * lineSpacing.coerceIn(.7f, 2f)).coerceIn(.02f, .92f)

fun PhotoDateText.resetPhotoDatePosition(frameAspect: Float): PhotoDateText {
    var width = (text.frame.right - text.frame.left).coerceIn(.05f, .92f)
    var size = text.size.coerceIn(.015f, .3f)
    if (text.frame.right - text.frame.left > .92f) size *= .92f / (text.frame.right - text.frame.left)
    var height = photoDateFrameHeight(size, text.lineSpacing, frameAspect)
    val unclampedHeight = 1.3f * size * frameAspect.coerceIn(.05f, 20f) * text.lineSpacing.coerceIn(.7f, 2f)
    if (unclampedHeight > .92f) {
        val scale = .92f / unclampedHeight
        size *= scale
        width *= scale
        height = .92f
    }
    val frame = clampPhotoDateFrame(
        NormalizedCell(.04f, .96f - height, .04f + width, .96f),
        rotation = 0f,
        frameAspect = frameAspect,
    )
    return copy(text = text.copy(frame = frame, rotation = 0f, size = size))
}

fun resetPhotoDatePositions(
    job: CollageJob,
    canvasAspect: Float = job.ratio.ratio ?: job.freeformCanvasAspect ?: 1f,
    indices: Set<Int>? = null,
): CollageJob {
    if (job.tiles.none { it.dateText != null }) return job
    val aspect = canvasAspect.takeIf { it.isFinite() && it > 0f } ?: 1f
    val bounds = collageTileBounds(job, aspect, 1f)
    return job.copy(tiles = job.tiles.mapIndexed { index, tile ->
        val date = tile.dateText
        if (date == null || (indices != null && index !in indices)) tile
        else {
            val frameAspect = bounds.getOrNull(index)?.let { it.width / it.height.coerceAtLeast(.00001f) } ?: 1f
            tile.copy(dateText = date.resetPhotoDatePosition(frameAspect))
        }
    })
}

private fun approximatePhotoDateWidthEm(display: String, style: CollageText): Float {
    var em = 0f
    var index = 0
    while (index < display.length) {
        val codePoint = display.codePointAt(index)
        em += when {
            codePoint == ' '.code -> .32f
            codePoint in '0'.code..'9'.code -> .56f
            codePoint < 128 && Character.isLetter(codePoint) -> .58f
            codePoint < 128 -> .36f
            else -> 1f
        }
        index += Character.charCount(codePoint)
    }
    em += style.letterSpacing.coerceIn(-.05f, .3f) * display.length
    if (style.bold) em *= 1.04f
    em *= when (style.font) {
        CollageFont.HAND -> .92f
        CollageFont.ROUND -> 1.06f
        CollageFont.SERIF -> 1.02f
        CollageFont.SANS -> 1f
    }
    // The renderer also fits the measured glyphs to this frame, so a small
    // safety margin here keeps the default width honestly under its cap.
    return (em * 1.08f).coerceAtLeast(.5f)
}

private fun sizedPhotoDateStyle(
    display: String,
    style: CollageText,
    frameAspect: Float,
    maxWidth: Float,
    preserve: NormalizedCell?,
): CollageText {
    var size = style.size.coerceIn(.015f, .3f)
    var width = approximatePhotoDateWidthEm(display, style) * size
    if (width > maxWidth) {
        size *= maxWidth / width
        width = maxWidth
    }
    var height = photoDateFrameHeight(size, style.lineSpacing, frameAspect)
    val unclampedHeight = 1.3f * size * frameAspect.coerceIn(.05f, 20f) * style.lineSpacing.coerceIn(.7f, 2f)
    if (unclampedHeight > .92f) {
        val scale = .92f / unclampedHeight
        size *= scale
        width *= scale
        height = .92f
    }
    val left = preserve?.left ?: .04f
    val bottom = preserve?.bottom ?: .96f
    val frame = clampPhotoDateFrame(
        NormalizedCell(left, bottom - height, left + width, bottom),
        style.rotation,
        frameAspect,
    )
    val finalWidth = frame.right - frame.left
    if (finalWidth < width && width > 0f) size *= finalWidth / width
    return style.copy(text = display, frame = frame, size = size)
}

data class PhotoDateApplyResult(
    val job: CollageJob,
    val added: Int = 0,
    val updated: Int = 0,
    val skippedMissing: Int = 0,
    val skippedLocked: Int = 0,
    val skippedEmpty: Int = 0,
) {
    val applied: Int get() = added + updated
}

/**
 * Adds or updates one date label per selected photo. Existing labels keep
 * their own date/time in a multi-selection; [manualDateTime] is therefore
 * only used for a single photo. Photos without capture metadata are skipped
 * in a multi-selection instead of receiving another photo's time.
 */
fun applyPhotoDateText(
    job: CollageJob,
    indices: List<Int>,
    captureDateTimes: Map<Int, String?>,
    manualDateTime: String?,
    pattern: String,
    style: CollageText,
    canvasAspect: Float,
): PhotoDateApplyResult {
    val targets = indices.distinct().filter { it in job.tiles.indices }
    val aspect = canvasAspect.takeIf { it.isFinite() && it > 0f } ?: 1f
    val bounds = collageTileBounds(job, aspect, 1f)
    var added = 0
    var updated = 0
    var skippedMissing = 0
    var skippedLocked = 0
    var skippedEmpty = 0

    val tiles = job.tiles.mapIndexed { index, tile ->
        if (index !in targets) return@mapIndexed tile
        if (tile.uri.isBlank()) {
            skippedEmpty++
            return@mapIndexed tile
        }
        if (tile.locked) {
            skippedLocked++
            return@mapIndexed tile
        }
        val existing = tile.dateText
        val dateTime = when {
            targets.size == 1 && manualDateTime != null -> manualDateTime
            existing != null -> existing.dateTime
            else -> captureDateTimes[index]
        }
        if (dateTime == null) {
            skippedMissing++
            return@mapIndexed tile
        }
        val display = formatPhotoDateTime(dateTime, pattern)
        if (display == null) {
            skippedMissing++
            return@mapIndexed tile
        }
        val frameAspect = bounds.getOrNull(index)?.let { it.width / it.height.coerceAtLeast(.00001f) } ?: 1f
        val nextStyle = sizedPhotoDateStyle(
            display = display,
            style = style.copy(
                id = existing?.text?.id ?: "photo-date",
                layer = existing?.text?.layer ?: 0,
            ),
            frameAspect = frameAspect,
            // A new label starts no wider than half its photo frame. The
            // user can enlarge it afterwards.
            maxWidth = if (existing == null) .5f else .92f,
            preserve = existing?.text?.frame,
        )
        if (existing == null) added++ else updated++
        tile.copy(dateText = PhotoDateText(dateTime, pattern, nextStyle))
    }
    return PhotoDateApplyResult(
        job = job.copy(tiles = tiles),
        added = added,
        updated = updated,
        skippedMissing = skippedMissing,
        skippedLocked = skippedLocked,
        skippedEmpty = skippedEmpty,
    )
}

fun removePhotoDateTexts(job: CollageJob, indices: Set<Int>): CollageJob =
    job.copy(tiles = job.tiles.mapIndexed { index, tile ->
        if (index in indices && !tile.locked) tile.copy(dateText = null) else tile
    })
