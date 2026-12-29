package com.sb.phototool.media

import android.graphics.Bitmap
import android.graphics.BlendMode
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PathMeasure
import android.graphics.Rect
import androidx.core.graphics.createBitmap
import androidx.core.graphics.get
import com.sb.phototool.media.SubjectMask.Companion.SIZE
import com.sb.phototool.model.StretchEffect
import com.sb.phototool.model.StretchStyle
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

internal fun SubjectMask.overlay(color: Int): Bitmap {
    val pixels = IntArray(alpha.size) { (alpha[it].toInt() shl 24) or (color and 0xffffff) }
    return Bitmap.createBitmap(pixels, SIZE, SIZE, Bitmap.Config.ARGB_8888)
}

/** Sweep a cross-section of the selected object's leading edge, then put the subject back on top. */
internal fun renderStretch(source: Bitmap, mask: SubjectMask, effect: StretchEffect): Bitmap {
    require(mask.hasSubject) { "늘릴 피사체를 먼저 선택해 주세요." }
    val result = createBitmap(source.width, source.height)
    val canvas = Canvas(result)
    drawTrail(canvas, source, mask, effect, 1f)
    if (effect.bothWays) drawTrail(canvas, source, mask, effect, -1f)
    val matte = mask.overlay(Color.WHITE)
    val paint = Paint(Paint.FILTER_BITMAP_FLAG)
    val frame = Rect(0, 0, source.width, source.height)
    try {
        paint.blendMode = BlendMode.DST_OUT
        canvas.drawBitmap(matte, null, frame, paint)
    } finally { matte.recycle() }
    paint.blendMode = BlendMode.DST_OVER
    canvas.drawBitmap(source, null, frame, paint)
    if (source.hasAlpha()) canvas.drawColor(Color.WHITE, BlendMode.DST_OVER)
    result.setHasAlpha(false)
    return result
}

private fun drawTrail(canvas: Canvas, photo: Bitmap, mask: SubjectMask, effect: StretchEffect, sign: Float) {
    val w = photo.width.toFloat()
    val h = photo.height.toFloat()
    val shortSide = min(w, h)
    val route = Path().apply {
        moveTo(0f, 0f)
        if (effect.curved) {
            for (i in 0 until effect.path.lastIndex) {
                val a = effect.path[i]
                val b = effect.path[i + 1]
                quadTo(a.x * w * sign, a.y * h * sign, (a.x + b.x) * w * sign / 2, (a.y + b.y) * h * sign / 2)
            }
        }
        lineTo(effect.path.last().x * w * sign, effect.path.last().y * h * sign)
    }
    val measure = PathMeasure(route, false)
    val length = measure.length
    if (length < .01f) return
    val pos = FloatArray(2)
    val tangent = FloatArray(2)
    val a = FloatArray(2)
    val b = FloatArray(2)
    fun frame(distance: Float) {
        measure.getPosTan(distance, pos, tangent)
        // Average the tangent over a small distance so hand jitter doesn't fold a wide ribbon.
        val window = min(length / 3f, shortSide * .075f)
        measure.getPosTan(max(0f, distance - window), a, null)
        measure.getPosTan(min(length, distance + window), b, null)
        val norm = hypot(b[0] - a[0], b[1] - a[1])
        if (norm > .001f) {
            tangent[0] = (b[0] - a[0]) / norm
            tangent[1] = (b[1] - a[1]) / norm
        }
    }
    frame(0f)
    val dx = tangent[0]
    val dy = tangent[1]
    val across = abs(dy) * w + abs(dx) * h
    val along = abs(dx) * w + abs(dy) * h
    val count = ceil(across).toInt().coerceIn(2, 2048)
    val colors = IntArray(count)
    val edge = FloatArray(count)
    val step = .5f / (SIZE * max(abs(dx) / w, abs(dy) / h))
    var first = count
    var last = -1
    var furthest = -along
    var nearest = along
    // Walk parallel rays in mask space. Sample slightly inside the first continuous region
    // instead of stretching background pixels from an antialiased outline.
    for (column in 0 until count) {
        val side = ((column + .5f) / count - .5f) * across
        val x0 = w * .5f - dy * side
        val y0 = h * .5f + dx * side
        // Restrict the scan to the part of the ray inside the image, including panoramas.
        val xNear = if (dx == 0f) -along else (if (dx > 0) -x0 else w - x0) / dx
        val xFar = if (dx == 0f) along else (if (dx > 0) w - x0 else -x0) / dx
        val yNear = if (dy == 0f) -along else (if (dy > 0) -y0 else h - y0) / dy
        val yFar = if (dy == 0f) along else (if (dy > 0) h - y0 else -y0) / dy
        val stop = max(xNear, yNear)
        var distance = min(xFar, yFar) - step / 2
        var front = Float.NaN
        while (distance >= stop) {
            val x = ((x0 + distance * dx) * SIZE / w).toInt()
            val y = ((y0 + distance * dy) * SIZE / h).toInt()
            if (x in 0 until SIZE && y in 0 until SIZE && mask.alpha[y * SIZE + x] < 0) {
                if (front.isNaN()) front = distance
            } else if (!front.isNaN()) break
            distance -= step
        }
        if (front.isNaN()) continue
        val thickness = max(0f, front - distance - step)
        val fraction = column.toFloat() / count
        val depthShift = when (effect.style) {
            StretchStyle.MELT -> .15f * sin(fraction * 35f)
            StretchStyle.FALL -> .13f * sin(fraction * 397f)
            StretchStyle.GLITCH -> ((fraction * 26).toInt() * 7 % 11) * .055f
            else -> 0f
        }
        val inset = thickness * (effect.depth + depthShift).coerceIn(0f, 1f)
        val sample = front - max(min(step * 4f, thickness / 2f), inset)
        val x = (x0 + dx * sample).toInt().coerceIn(0, photo.width - 1)
        val y = (y0 + dy * sample).toInt().coerceIn(0, photo.height - 1)
        val color = photo[x, y]
        colors[column] = if (effect.style == StretchStyle.NEON) neon(color, fraction) else color
        edge[column] = front
        first = min(first, column)
        last = column
        furthest = max(furthest, front)
        nearest = min(nearest, front)
    }
    if (last < first) return
    val span = last - first + 1
    val center = ((first + last + 1) * .5f / count - .5f) * across
    val depth = (nearest + furthest) * .5f
    val ox = w * .5f - dy * center + dx * depth
    val oy = h * .5f + dx * center + dy * depth
    val rows = when {
        effect.curved -> ceil(length * 70f / shortSide).toInt().coerceIn(2, 160)
        effect.width < 1f -> 20
        else -> 1
    }
    val cols = min(span, 160)
    val vertices = FloatArray((cols + 1) * (rows + 1) * 2)
    val frames = Array(rows + 1) { i ->
        frame(length * i / rows)
        floatArrayOf(pos[0], pos[1], tangent[0], tangent[1])
    }
    // Each stripe follows the same arc at a different starting distance. Rotating the
    // silhouette as a rigid cross-section would fold jagged edges into the middle of a bend.
    val offsets = FloatArray(cols + 1)
    val variations = FloatArray(cols + 1)
    for (col in 0..cols) {
        val u = col.toFloat() / cols
        val lane = first + (u * (span - 1)).roundToInt()
        offsets[col] = if (colors[lane] == 0) 0f else edge[lane] - depth
        variations[col] = when (effect.style) {
            StretchStyle.MELT -> .23f * sin(u * 37f) + .12f * sin(u * 97f)
            StretchStyle.FALL -> .13f * sin(u * 243f) - .08f * sin(u * 61f)
            StretchStyle.GLITCH -> ((col / 5 * 37 % 13) - 6) * .055f
            else -> 0f
        }
    }
    var index = 0
    for (row in 0..rows) {
        val t = row.toFloat() / rows
        for (col in 0..cols) {
            val u = col.toFloat() / cols
            val taper = (t * length / (shortSide * .20f)).coerceIn(0f, 1f)
            val side = (u - .5f) * span * across / count * (1f + (effect.width - 1f) * taper)
            // Start underneath the foreground so a turn immediately after touch-down
            // can't pull the first strip away from the object's leading edge.
            val start = min(0f, offsets[col]) - step * 3f
            val end = offsets[col] + (1f + variations[col]) * length
            val distance = start + (end - start) * t
            val clamped = distance.coerceIn(0f, length)
            val f = clamped / length * rows
            val low = f.toInt().coerceAtMost(rows - 1)
            val p = frames[low]
            val q = frames[low + 1]
            val mix = f - low
            val tx = p[2] + mix * (q[2] - p[2])
            val ty = p[3] + mix * (q[3] - p[3])
            val extra = distance - clamped
            vertices[index++] = ox + p[0] + mix * (q[0] - p[0]) - ty * side + tx * extra
            vertices[index++] = oy + p[1] + mix * (q[1] - p[1]) + tx * side + ty * extra
        }
    }
    val texture = Bitmap.createBitmap(colors, first, count, span, 1, Bitmap.Config.ARGB_8888)
    try {
        val paint = Paint(Paint.FILTER_BITMAP_FLAG).apply { alpha = (effect.opacity * 255).roundToInt() }
        canvas.drawBitmapMesh(texture, cols, rows, vertices, 0, null, 0, paint)
    } finally { texture.recycle() }
}

private fun neon(color: Int, fraction: Float): Int {
    val value = maxOf(Color.red(color), Color.green(color), Color.blue(color)) / 255f
    return Color.HSVToColor(floatArrayOf(175 + 155 * fraction, .83f, .35f + .65f * value))
}
