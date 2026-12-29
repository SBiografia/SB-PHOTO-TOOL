package com.sb.phototool.media

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import android.graphics.Bitmap
import androidx.core.graphics.scale
import com.sb.phototool.media.SubjectMask.Companion.SIZE
import java.nio.FloatBuffer
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal object SubjectSegmenter {
    // A cancelled native run can outlive a photo change. Avoid overlapping two sessions.
    private val inference = Mutex()

    suspend fun detect(context: Context, photo: Bitmap, useSourceAlpha: Boolean = false): SubjectMask = withContext(Dispatchers.Default) {
        inference.withLock {
            val scaled = photo.scale(SIZE, SIZE)
            val pixels = IntArray(SIZE * SIZE)
            scaled.getPixels(pixels, 0, SIZE, 0, 0, SIZE, SIZE)
            if (scaled !== photo) scaled.recycle()
            if (pixels.count { it ushr 24 < 32 } > pixels.size / 20) {
                // Stretch uses the original alpha as coverage. Cutout already applies source alpha at export.
                return@withLock SubjectMask(ByteArray(pixels.size) {
                    val alpha = pixels[it] ushr 24
                    if (useSourceAlpha || alpha == 0) alpha.toByte() else -1
                })
            }

            val input = FloatArray(pixels.size * 3)
            val peak = pixels.maxOf { maxOf(it shr 16 and 255, it shr 8 and 255, it and 255) }.coerceAtLeast(1).toFloat()
            pixels.forEachIndexed { i, pixel ->
                input[i] = ((pixel shr 16 and 255) / peak - .485f) / .229f
                input[i + pixels.size] = ((pixel shr 8 and 255) / peak - .456f) / .224f
                input[i + 2 * pixels.size] = ((pixel and 255) / peak - .406f) / .225f
            }
            currentCoroutineContext().ensureActive()
            val env = OrtEnvironment.getEnvironment()
            val model = context.assets.open("segmentation/u2netp.onnx").use { it.readBytes() }
            val prediction = FloatArray(pixels.size)
            OrtSession.SessionOptions().use { options ->
                options.setIntraOpNumThreads(2)
                env.createSession(model, options).use { session ->
                    val shape = longArrayOf(1, 3, SIZE.toLong(), SIZE.toLong())
                    OnnxTensor.createTensor(env, FloatBuffer.wrap(input), shape).use { tensor ->
                        val output = session.outputNames.first()
                        session.run(mapOf(session.inputNames.first() to tensor), setOf(output)).use {
                            (it[0] as OnnxTensor).floatBuffer.get(prediction)
                        }
                    }
                }
            }
            currentCoroutineContext().ensureActive()
            val min = prediction.min()
            val range = prediction.max() - min
            if (range < .08f) return@withLock SubjectMask.empty()
            val mask = SubjectMask(ByteArray(prediction.size) { i ->
                val probability = (prediction[i] - min) / range
                ((probability - .2f) / .6f * 255).roundToInt().coerceIn(0, 255).toByte()
            })
            if (mask.alpha.count { it < 0 } in 32..(pixels.size * 98 / 100)) mask else SubjectMask.empty()
        }
    }
}
