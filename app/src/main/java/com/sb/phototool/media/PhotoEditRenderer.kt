package com.sb.phototool.media

import android.graphics.*
import com.sb.phototool.model.JobType
import com.sb.phototool.model.PhotoEditJob
import kotlin.math.min
import kotlin.math.roundToInt

/** Reuse one small texture throughout a drag. Both mosaic and cutout apply it via DST_IN so
 * hardware previews and software exports always use identical coordinates. */
internal class MaskTexture(@Suppress("UNUSED_PARAMETER") cutout: Boolean = true) {
    private val size = SubjectMask.SIZE
    private val rgba = IntArray(size * size)
    private val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
    private var previous: SubjectMask? = null

    fun update(mask: SubjectMask): Bitmap {
        if (mask !== previous) {
            for (i in rgba.indices) rgba[i] = mask.alpha[i].toInt() shl 24
            bitmap.setPixels(rgba, 0, size, 0, 0, size, size)
            previous = mask
        }
        return bitmap
    }
}

internal fun mosaicSample(photo: Bitmap, blocks: Int): Bitmap {
    val scale = (blocks.toFloat() / min(photo.width, photo.height)).coerceAtMost(.5f)
    return Bitmap.createScaledBitmap(photo, (photo.width * scale).roundToInt().coerceAtLeast(1),
        (photo.height * scale).roundToInt().coerceAtLeast(1), true)
}

/** The caller draws the source first. Preview and export use the same image-local coordinates. */
internal fun drawPhotoEdit(
    canvas: Canvas, width: Float, height: Float, job: PhotoEditJob,
    mask: Bitmap?, mosaic: Bitmap?, logo: Bitmap?,
) {
    val bounds = RectF(0f, 0f, width, height)
    when (job.type) {
        JobType.MOSAIC -> if (mask != null && mosaic != null) {
            val save = canvas.saveLayer(bounds, null)
            canvas.drawBitmap(mosaic, null, bounds, Paint().apply { isFilterBitmap = false })
            canvas.drawBitmap(mask, null, bounds, Paint(Paint.FILTER_BITMAP_FLAG).apply {
                blendMode = BlendMode.DST_IN
            })
            canvas.restoreToCount(save)
        }
        JobType.CUTOUT -> if (mask != null) {
            canvas.drawBitmap(mask, null, bounds, Paint(Paint.FILTER_BITMAP_FLAG).apply {
                blendMode = BlendMode.DST_IN
            })
        }
        JobType.WATERMARK -> {
            val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply {
                color = job.color
                alpha = (job.opacity * 255).roundToInt()
                typeface = Typeface.DEFAULT_BOLD
                textSize = 100f
            }
            val text = job.text.trim()
            val baseWidth = logo?.width?.toFloat() ?: paint.measureText(text)
            val baseHeight = logo?.height?.toFloat() ?: (paint.descent() - paint.ascent())
            if (baseWidth <= 0f || baseHeight <= 0f) return
            val scale = min(width * job.size / baseWidth, height * .8f / baseHeight)
            val w = baseWidth * scale
            val h = baseHeight * scale
            val margin = min(width, height) * .035f
            val x = margin + (width - w - 2 * margin) * (job.anchor % 3) / 2
            val y = margin + (height - h - 2 * margin) * (job.anchor / 3) / 2
            if (logo != null) canvas.drawBitmap(logo, null, RectF(x, y, x + w, y + h), paint)
            else {
                paint.textSize *= scale
                val shadow = paint.textSize * .035f
                paint.setShadowLayer(shadow, 0f, shadow, 0x88000000.toInt())
                canvas.drawText(text, x, y - paint.ascent(), paint)
            }
        }
        else -> error("지원하지 않는 편집 도구예요.")
    }
}
