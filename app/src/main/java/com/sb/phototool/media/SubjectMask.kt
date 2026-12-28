package com.sb.phototool.media

import com.sb.phototool.model.StretchPoint
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.util.Base64
import java.util.zip.DeflaterOutputStream
import java.util.zip.InflaterInputStream
import kotlin.math.ceil
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.roundToInt

/** The same soft mask is used for interactive edits and the queued export, even after restart. */
internal class SubjectMask(val alpha: ByteArray) {
    init { require(alpha.size == SIZE * SIZE) }

    val hasSubject = alpha.any { it < 0 } // unsigned alpha >= 128
    val encoded: String by lazy {
        val bytes = ByteArrayOutputStream()
        DeflaterOutputStream(bytes).use { it.write(alpha) }
        Base64.getEncoder().encodeToString(bytes.toByteArray())
    }

    fun stroke(from: StretchPoint, to: StretchPoint, radius: Float, aspect: Float, add: Boolean): SubjectMask {
        val result = alpha.copyOf()
        val rx = radius * SIZE * min(1f, 1f / aspect)
        val ry = radius * SIZE * min(1f, aspect)
        val dx = (to.x - from.x) * SIZE
        val dy = (to.y - from.y) * SIZE
        val steps = ceil(2f * hypot(dx / rx, dy / ry)).toInt().coerceAtLeast(1)
        for (step in 0..steps) {
            val cx = from.x * SIZE + dx * step / steps - .5f
            val cy = from.y * SIZE + dy * step / steps - .5f
            for (y in (cy - ry).toInt().coerceAtLeast(0)..(cy + ry).roundToInt().coerceAtMost(SIZE - 1)) {
                val v = (y - cy) / ry
                for (x in (cx - rx).toInt().coerceAtLeast(0)..(cx + rx).roundToInt().coerceAtMost(SIZE - 1)) {
                    val u = (x - cx) / rx
                    if (u * u + v * v <= 1f) result[y * SIZE + x] = if (add) -1 else 0
                }
            }
        }
        return SubjectMask(result)
    }

    companion object {
        const val SIZE = 320
        fun empty() = SubjectMask(ByteArray(SIZE * SIZE))

        fun decode(encoded: String): SubjectMask {
            val bytes = Base64.getDecoder().decode(encoded)
            return DataInputStream(InflaterInputStream(bytes.inputStream())).use { input ->
                val data = ByteArray(SIZE * SIZE)
                input.readFully(data)
                require(input.read() == -1)
                SubjectMask(data)
            }
        }
    }
}
