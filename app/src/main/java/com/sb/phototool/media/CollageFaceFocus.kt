package com.sb.phototool.media

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.PointF
import android.graphics.Rect
import android.media.FaceDetector
import com.sb.phototool.model.CollageJob
import com.sb.phototool.model.TileTransform
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

/** A face is used only to position an existing crop. Nothing about the face is saved. */
internal suspend fun focusCollageFaces(
    job: CollageJob, aspect: Float, photos: Map<String, Bitmap>,
): Pair<CollageJob, Int> {
    val bounds = collageTileBounds(job, aspect, 1f)
    val centers = mutableMapOf<String, Pair<Float, Float>?>()
    var count = 0
    val result = job.tiles.mapIndexed { index, tile ->
        currentCoroutineContext().ensureActive()
        val photo = photos[tile.uri]
        if (tile.locked || tile.fitInside || photo == null || photo.isRecycled) return@mapIndexed tile
        if (tile.uri !in centers) {
            // Snapshot the preview before leaving the UI thread so it can be safely evicted.
            val scale = minOf(1f, 384f / maxOf(photo.width, photo.height))
            val w = (photo.width * scale).roundToInt().coerceAtLeast(2) and -2
            val h = (photo.height * scale).roundToInt().coerceAtLeast(1)
            if (minOf(w, h) < 32) return@mapIndexed tile
            val sample = Bitmap.createBitmap(w, h, Bitmap.Config.RGB_565)
            centers[tile.uri] = try {
                Canvas(sample).drawBitmap(photo, null, Rect(0, 0, w, h), Paint(Paint.FILTER_BITMAP_FLAG))
                withContext(Dispatchers.Default) { faceCenter(sample) }
            } finally {
                sample.recycle()
            }
        }
        val center = centers[tile.uri] ?: return@mapIndexed tile
        count++
        centerPhotoCrop(tile, bounds[index], photo.width, photo.height, center.first, center.second)
    }
    return job.copy(tiles = result) to count
}

private fun faceCenter(sample: Bitmap): Pair<Float, Float>? {
    val faces = arrayOfNulls<FaceDetector.Face>(12)
    val count = FaceDetector(sample.width, sample.height, faces.size).findFaces(sample, faces)
    val positions = faces.take(count).filterNotNull().filter { it.confidence() >= FaceDetector.Face.CONFIDENCE_THRESHOLD }
        .map { face -> PointF().also(face::getMidPoint) }
    if (positions.isEmpty()) return null
    return (positions.minOf { it.x } + positions.maxOf { it.x }) / (2f * sample.width) to
        (positions.minOf { it.y } + positions.maxOf { it.y }) / (2f * sample.height)
}

internal fun centerPhotoCrop(
    tile: TileTransform, frame: PhotoRect, width: Int, height: Int, x: Float, y: Float,
): TileTransform {
    val (u, v) = when (tile.quarterTurns.mod(4)) {
        1 -> 1f - y to x
        2 -> 1f - x to 1f - y
        3 -> y to 1f - x
        else -> x to y
    }
    val matte = minOf(frame.width, frame.height) * tile.matte.coerceIn(0f, .2f)
    val innerWidth = frame.width - 2f * matte
    val innerHeight = frame.height * (1f - tile.bottomMatte.coerceIn(0f, .3f)) - 2f * matte
    val p = photoPlacement(width, height, innerWidth, innerHeight, tile, contentRotation = true)
    val angle = Math.toRadians(tile.frameRotation.toDouble())
    val cosine = abs(cos(angle)).toFloat()
    val sine = abs(sin(angle)).toFloat()
    // When the photo is turned inside its frame, the corners consume some of the pan range.
    fun pan(pos: Float, flipped: Boolean, drawn: Float, space: Float, cross: Float): Float {
        val extra = (drawn - space) / 2f
        if (extra < .00001f) return 0f
        val safe = ((drawn - space * cosine - cross * sine) / (2f * extra)).coerceIn(0f, 1f)
        return ((if (flipped) pos - .5f else .5f - pos) * drawn / extra).coerceIn(-safe, safe)
    }
    return tile.copy(panX = pan(u, tile.flipHorizontal, p.width, innerWidth, innerHeight),
        panY = pan(v, tile.flipVertical, p.height, innerHeight, innerWidth))
}
