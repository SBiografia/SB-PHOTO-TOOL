package com.sb.phototool.media

import com.sb.phototool.model.CollageJob
import com.sb.phototool.model.CollageMode
import com.sb.phototool.model.TileTransform
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

internal val collagePhotoZoomRange = .1f..3f

data class PhotoRect(val left: Float, val top: Float, val right: Float, val bottom: Float,
    val topLeftCut: Float = 0f, val bottomRightCut: Float = 0f) {
    val width get() = right - left
    val height get() = bottom - top
    val slanted get() = topLeftCut > 0f || bottomRightCut > 0f

    fun containsPoint(x: Float, y: Float): Boolean {
        if (height <= 0f || y !in top..bottom) return false
        val t = (y - top) / height
        return x >= left + topLeftCut * (1f - t) && x <= right - bottomRightCut * t
    }
}

fun collageTileBounds(job: CollageJob, width: Float, height: Float): List<PhotoRect> {
    if (job.mode == CollageMode.FREEFORM) return job.tiles.indices.map { index ->
        freeformFrame(job, index).let { PhotoRect(it.left * width, it.top * height, it.right * width, it.bottom * height) }
    }
    val margin = min(width, height) * job.outerMarginPercent.coerceIn(0f, .12f)
    val innerWidth = width - margin * 2
    val innerHeight = height - margin * 2
    val gap = min(width, height) * job.gapPercent.coerceIn(0f, .08f)
    val cells = resolvedCollageCells(job.tiles.size, job.layoutId, job.customCells)
    // Every cell must use the same offset at a shared line, including at maximum gutter width.
    val tilt = if (job.layoutId == DIAGONAL_LAYOUT && cells.isNotEmpty())
        cells.minOf { it.right - it.left } * innerWidth * .17f else 0f
    return cells.map { cell ->
        // Very small cells keep a positive content area even at the largest gap.
        val inset = min(gap / 2f, min((cell.right - cell.left) * innerWidth, (cell.bottom - cell.top) * innerHeight) *
            if (tilt > 0f) .25f else .4f)
        val l = if (cell.left > 0f) tilt else 0f
        val r = if (cell.right < 1f) tilt else 0f
        val frame = PhotoRect(margin + cell.left * innerWidth + inset - l, margin + cell.top * innerHeight + inset,
            margin + cell.right * innerWidth - inset + r, margin + cell.bottom * innerHeight - inset, l * 2, r * 2)
        if (job.layoutId != FILM_LAYOUT) frame else {
            val rail = min(frame.width, frame.height) * .11f
            PhotoRect(frame.left + rail, frame.top + rail * .45f, frame.right - rail, frame.bottom - rail * .45f)
        }
    }
}

/** |cos| and |sin| of a turn, or null when the photo is not turned at all (nothing to compensate). */
private fun rotationAxes(degrees: Float): Pair<Float, Float>? {
    if (!degrees.isFinite()) return null
    val turn = ((degrees % 360f) + 360f) % 360f
    if (turn == 0f) return null
    val radians = Math.toRadians(turn.toDouble())
    return abs(cos(radians)).toFloat() to abs(sin(radians)).toFloat()
}

/**
 * How much a turned photo has to grow to keep a fixed cell covered.
 * A photo that only spans the cell leaves the four corner wedges empty as soon as it turns,
 * because the turned rectangle cuts the corners of its own slot.
 */
fun rotationCoverScale(rotation: Float, width: Float, height: Float, imageWidth: Float, imageHeight: Float): Float {
    if (imageWidth <= 0f || imageHeight <= 0f) return 1f
    val (cosine, sine) = rotationAxes(rotation) ?: return 1f
    return max((width * cosine + height * sine) / imageWidth, (width * sine + height * cosine) / imageHeight).coerceAtLeast(1f)
}

/** The matching reduction so a photo shown whole (fitInside) still fits in its cell once it turns. */
fun rotationFitScale(rotation: Float, width: Float, height: Float, imageWidth: Float, imageHeight: Float): Float {
    if (imageWidth <= 0f || imageHeight <= 0f) return 1f
    val (cosine, sine) = rotationAxes(rotation) ?: return 1f
    return min(width / (imageWidth * cosine + imageHeight * sine), height / (imageWidth * sine + imageHeight * cosine)).coerceAtMost(1f)
}

/**
 * [contentRotation] marks a photo whose frame is fixed by the layout cell and only whose content
 * turns. The base size compensates for that turn before applying the user's zoom.
 * A freeform photo turns together with its own frame, so it needs no compensation.
 */
fun photoPlacement(sourceWidth: Int, sourceHeight: Int, width: Float, height: Float, tile: TileTransform,
    contentRotation: Boolean = false): PhotoRect {
    val sideways = tile.quarterTurns.mod(2) == 1
    val rotatedWidth = (if (sideways) sourceHeight else sourceWidth).coerceAtLeast(1).toFloat()
    val rotatedHeight = (if (sideways) sourceWidth else sourceHeight).coerceAtLeast(1).toFloat()
    val base = if (tile.fitInside) min(width / rotatedWidth, height / rotatedHeight) else max(width / rotatedWidth, height / rotatedHeight)
    val compensation = when {
        !contentRotation -> 1f
        tile.fitInside -> rotationFitScale(tile.frameRotation, width, height, rotatedWidth * base, rotatedHeight * base)
        else -> rotationCoverScale(tile.frameRotation, width, height, rotatedWidth * base, rotatedHeight * base)
    }
    val scale = base * compensation * tile.zoom.coerceIn(collagePhotoZoomRange)
    val drawWidth = rotatedWidth * scale
    val drawHeight = rotatedHeight * scale
    val extraX = max(0f, (drawWidth - width) / 2f)
    val extraY = max(0f, (drawHeight - height) / 2f)
    val x = (width - drawWidth) / 2 + tile.panX.coerceIn(-1f, 1f) * extraX
    val y = (height - drawHeight) / 2 + tile.panY.coerceIn(-1f, 1f) * extraY
    return PhotoRect(x, y, x + drawWidth, y + drawHeight)
}

fun transformPhoto(
    tile: TileTransform, sourceWidth: Int, sourceHeight: Int, width: Float, height: Float,
    panX: Float, panY: Float, zoomChange: Float, focalX: Float, focalY: Float,
    contentRotation: Boolean = false,
): TileTransform {
    if (width <= 0f || height <= 0f) return tile
    val old = photoPlacement(sourceWidth, sourceHeight, width, height, tile, contentRotation)
    val zoom = tile.zoom.coerceIn(collagePhotoZoomRange)
    val next = tile.copy(zoom = (zoom * zoomChange).coerceIn(collagePhotoZoomRange))
    val rect = photoPlacement(sourceWidth, sourceHeight, width, height, next, contentRotation)
    val factor = next.zoom / zoom
    val x = focalX - (focalX - old.left) * factor + panX
    val y = focalY - (focalY - old.top) * factor + panY
    val extraX = max(0f, (rect.width - width) / 2f)
    val extraY = max(0f, (rect.height - height) / 2f)
    return next.copy(
        panX = if (extraX < .001f) 0f else ((x + extraX) / extraX).coerceIn(-1f, 1f),
        panY = if (extraY < .001f) 0f else ((y + extraY) / extraY).coerceIn(-1f, 1f),
    )
}
