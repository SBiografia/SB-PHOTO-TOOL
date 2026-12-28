package com.sb.phototool.media

import com.sb.phototool.model.CompressJob
import com.sb.phototool.model.ConflictPolicy
import com.sb.phototool.model.ResizeMode
import java.io.OutputStream
import kotlin.math.roundToInt

internal data class CompressionPlan(val width: Int, val height: Int, val sample: Int, val decoderScale: Double)

/** Dimensions refer to encoded pixels. EXIF rotation, when baked in, happens after scaling. */
internal fun compressionPlan(width: Int, height: Int, job: CompressJob): CompressionPlan {
    require(width > 0 && height > 0)
    val edge = maxOf(width, height).toDouble()
    val cap = if (job.conflictPolicy == ConflictPolicy.PRESERVE_RESOLUTION) 8192 else 4096
    val requested = when (job.resizeMode) {
        ResizeMode.NONE -> 1.0
        ResizeMode.PERCENT -> job.percent.coerceIn(1, 100) / 100.0
        ResizeMode.PIXELS -> if (job.targetLongEdge > 0) job.targetLongEdge / edge else 1.0
    }
    val ratio = minOf(requested, cap / edge, 1.0)
    val targetWidth = (width * ratio).roundToInt().coerceAtLeast(1)
    val targetHeight = (height * ratio).roundToInt().coerceAtLeast(1)
    var sample = 1
    while (sample < (1 shl 29) && (width / (sample * 2)).coerceAtLeast(1) >= targetWidth &&
        (height / (sample * 2)).coerceAtLeast(1) >= targetHeight && edge >= sample * 2
    ) sample *= 2
    return CompressionPlan(targetWidth, targetHeight, sample, minOf(1.0, ratio * sample))
}

/** Trials discard overflow. A single-pass final encode can instead spill it to its destination. */
internal class CompressionProbe(maxBytes: Long, private val overflow: OutputStream? = null) : OutputStream() {
    private val capacity = maxBytes.coerceIn(0, 1024 * 1024).toInt()
    var bytes = ByteArray(minOf(capacity, 64 * 1024))
        private set
    var size = 0L
        private set
    var quality = 0
        private set
    val retained: Boolean get() = size <= capacity

    fun reset(quality: Int) {
        size = 0
        this.quality = quality
    }

    private fun reserve(length: Int): Boolean {
        val previous = size
        size += length
        if (!retained) {
            if (previous <= capacity) overflow?.write(bytes, 0, previous.toInt())
            return false
        }
        if (size > bytes.size) bytes = bytes.copyOf(minOf(capacity, maxOf(bytes.size * 2, size.toInt())))
        return true
    }

    override fun write(value: Int) {
        if (reserve(1)) bytes[size.toInt() - 1] = value.toByte()
        else overflow?.write(value)
    }

    override fun write(data: ByteArray, offset: Int, length: Int) {
        if (reserve(length)) data.copyInto(bytes, size.toInt() - length, offset, offset + length)
        else overflow?.write(data, offset, length)
    }
}
