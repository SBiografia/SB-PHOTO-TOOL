package com.sb.phototool.media

import android.content.ContentResolver
import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RectF
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import android.os.StatFs
import android.os.SystemClock
import android.provider.MediaStore
import android.provider.OpenableColumns
import androidx.exifinterface.media.ExifInterface
import com.sb.phototool.data.DiagnosticLog
import com.sb.phototool.data.SavedFile
import com.sb.phototool.model.CanvasRatio
import com.sb.phototool.model.CompressionCheckpoint
import com.sb.phototool.model.BackgroundKind
import com.sb.phototool.model.CollageJob
import com.sb.phototool.model.CollageMode
import com.sb.phototool.model.CompressJob
import com.sb.phototool.model.ConflictPolicy
import com.sb.phototool.model.ExportSize
import com.sb.phototool.model.ExportSizeMode
import com.sb.phototool.model.GifJob
import com.sb.phototool.model.GifOutputFormat
import com.sb.phototool.model.ImageFormat
import com.sb.phototool.model.JobSpec
import com.sb.phototool.model.PhotoEditJob
import com.sb.phototool.model.JobType
import com.sb.phototool.model.SplitFitMode
import com.sb.phototool.model.SplitJob
import com.sb.phototool.model.StretchJob
import com.squareup.gifencoder.GifEncoder
import com.squareup.gifencoder.ImageOptions
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.Dispatchers
import java.nio.ByteBuffer
import java.io.File
import java.io.OutputStream
import java.util.concurrent.TimeUnit
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

class UserVisibleException(message: String) : Exception(message)

private const val MAX_VISIBLE_DETAILS = 4

data class ProcessingSummary(
    val succeeded: Int,
    val failed: Int,
    val details: List<String>,
    val inputBytes: Long = 0,
    val outputBytes: Long = 0,
    val measuredFiles: Int = 0,
    val compressedOriginalUris: List<String> = emptyList(),
    /**
     * Published MediaStore files the home screen can offer again as 보기 / 공유, in save order.
     * Photo edits, collage and animations fill this in. A compression job’s up to
     * 100 results and a split grid go straight to the gallery, so keeping their URIs would only
     * cost memory and disk for buttons the app does not show.
     */
    val outputs: List<SavedFile> = emptyList(),
    /** Next photo index of a compression batch, -1 when the job is finished. */
    val resumeIndex: Int = -1,
) {
    val userMessage: String
        get() {
            val headline = when {
                failed == 0 -> "${succeeded}개 파일을 저장했어요."
                succeeded == 0 -> "저장하지 못했어요."
                else -> "${succeeded}개 저장, ${failed}개를 처리하지 못했어요."
            }
            val shown = details.take(MAX_VISIBLE_DETAILS)
            val extra = if (details.size > MAX_VISIBLE_DETAILS) {
                listOf("추가 안내 ${details.size - MAX_VISIBLE_DETAILS}건이 있어요. 원본은 그대로 보관해 주세요.")
            } else emptyList()
            return (listOf(headline) + shown + extra).joinToString(separator = "\n")
        }
}

data class CompressionPreview(val inputBytes: Long, val outputBytes: Long, val width: Int, val height: Int, val bitmap: Bitmap, val copied: Boolean, val targetMet: Boolean, val warnings: List<String> = emptyList())
private class PreparedCompression(
    private val encoded: File?,
    val source: CompressionSource,
    val inputBytes: Long,
    val copied: Boolean,
    val targetMet: Boolean,
) : java.io.Closeable {
    val file = encoded?.let(::ImageInput) ?: source.file

    override fun close() {
        try { encoded?.delete() } finally { source.close() }
    }
}

private class EncodedFile(val file: File, val bufferedJpeg: CompressionProbe? = null)

private data class ImageBounds(val width: Int, val height: Int)

/**
 * All transformations run on URI streams and temporary app files. Only a
 * completed result is published to MediaStore, so originals never change.
 */
class MediaProcessor(private val context: Context) {
    private val resolver: ContentResolver = context.contentResolver

    suspend fun execute(
        job: JobSpec,
        resume: CompressionCheckpoint = CompressionCheckpoint(),
        deadlineMillis: Long = Long.MAX_VALUE,
        checkpoint: ((CompressionCheckpoint) -> Unit)? = null,
        onProgress: suspend (current: Int, total: Int, label: String) -> Unit,
    ): ProcessingSummary = withContext(Dispatchers.IO) {
        when (job) {
            is CompressJob -> compress(job, onProgress, resume, deadlineMillis, checkpoint)
            is CollageJob -> createCollage(job, onProgress)
            is SplitJob -> splitImage(job, onProgress)
            is StretchJob -> stretchImage(job, onProgress)
            is GifJob -> createGif(job, onProgress)
            is PhotoEditJob -> editPhotos(job, onProgress)
        }
    }

    /**
     * Compresses [job] from [resume.nextIndex] on. When [deadlineMillis] (an elapsed-realtime
     * instant) passes between photos the batch stops and the summary reports the next index, so
     * the worker can save a checkpoint and resume instead of losing the remaining photos to the
     * WorkManager execution limit.
     */
    private suspend fun compress(
        job: CompressJob,
        onProgress: suspend (Int, Int, String) -> Unit,
        resume: CompressionCheckpoint,
        deadlineMillis: Long,
        checkpoint: ((CompressionCheckpoint) -> Unit)?,
    ): ProcessingSummary {
        require(job.uris.isNotEmpty()) { "압축할 사진을 선택해 주세요." }
        val details = resume.details.toMutableList()
        var succeeded = resume.succeeded
        var failed = resume.failed
        var inputBytes = resume.inputBytes
        var outputBytes = resume.outputBytes
        var measuredFiles = resume.measuredFiles
        val compressedOriginalUris = resume.compressedOriginalUris.toMutableList()
        var index = resume.nextIndex.coerceIn(0, job.uris.size)
        var resumeIndex = -1
        fun snapshot() = CompressionCheckpoint(index, succeeded, failed, details.take(MAX_RETAINED_DETAILS),
            inputBytes, outputBytes, measuredFiles, compressedOriginalUris.toList())

        if (resume.publishingUri != null && index < job.uris.size && recoverPublished(context, resume)) {
            // Publication was complete, but post-scan metadata verification may have been interrupted.
            // Never offer to move this original without the normal verification result.
            succeeded++
            index++
            inputBytes += resume.publishingInputBytes
            outputBytes += resume.publishingOutputBytes
            measuredFiles++
            details.add(0, "중단 전에 저장한 사진의 내용은 확인했어요. 촬영 정보 확인을 위해 원본은 그대로 보관해 주세요.")
            checkpoint?.invoke(snapshot())
        }

        while (index < job.uris.size) {
            // At least one photo runs per batch, so a slow photo can never stall the job.
            if (index > resume.nextIndex && SystemClock.elapsedRealtime() >= deadlineMillis) {
                resumeIndex = index
                break
            }
            currentCoroutineContext().ensureActive()
            onProgress(index, job.uris.size, "사진 ${index + 1}/${job.uris.size} 처리 중")
            val rawUri = job.uris[index]
            var filename: String? = null
            try {
                val uri = Uri.parse(rawUri)
                val sourceName = displayName(uri).also { filename = it }
                val prepared = prepareCompression(uri, job, sourceName)
                try {
                    currentCoroutineContext().ensureActive()
                    val publication = CompressionStorage(context).publish(prepared.file, prepared.source, job.keepMetadata) { destination, hash ->
                        checkpoint?.invoke(snapshot().copy(
                            publishingUri = destination.toString(),
                            publishingHash = java.util.Base64.getEncoder().encodeToString(hash),
                            publishingInputBytes = prepared.inputBytes,
                            publishingOutputBytes = prepared.file.length(),
                        ))
                    }
                    val warnings = publication.warnings + if (job.keepMetadata && !prepared.copied) prepared.source.metadata.preservationWarnings else emptyList()
                    warnings.forEach { details += "$sourceName: $it" }
                    if (prepared.inputBytes >= 0) {
                        inputBytes += prepared.inputBytes
                        outputBytes += prepared.file.length()
                        measuredFiles++
                    }
                    if (!prepared.targetMet) details += "$sourceName: 해상도 또는 촬영 정보 보존으로 목표 용량을 넘겼어요."
                    succeeded++
                    // Compression results are not offered as 보기 / 공유, so the published URI is
                    // deliberately not collected: nothing downstream would use it.
                    if (warnings.isEmpty()) compressedOriginalUris += rawUri
                } finally {
                    prepared.close()
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                failed++
                val reason = error.userMessage().take(500)
                val privateName = filename?.takeIf { it.isNotBlank() }
                DiagnosticLog.record(context, "compress/file_failed",
                    if (privateName != null) reason.replace(privateName, "<photo>") else reason)
                details.add(0, "${filename ?: "사진"}: ${error.userMessage()}")
            }
            while (details.size > MAX_RETAINED_DETAILS) details.removeAt(details.size - 1)
            index++
            checkpoint?.invoke(snapshot())
        }
        if (resumeIndex < 0) onProgress(job.uris.size, job.uris.size, "압축 완료")
        return ProcessingSummary(
            succeeded = succeeded,
            failed = failed,
            details = details.toList(),
            inputBytes = inputBytes,
            outputBytes = outputBytes,
            measuredFiles = measuredFiles,
            compressedOriginalUris = compressedOriginalUris.distinct(),
            resumeIndex = resumeIndex,
        )
    }

    suspend fun previewCompression(job: CompressJob): CompressionPreview = withContext(Dispatchers.IO) {
        require(job.uris.isNotEmpty()) { "테스트할 사진을 선택해 주세요." }
        val prepared = prepareCompression(Uri.parse(job.uris.first()), job)
        try {
            currentCoroutineContext().ensureActive()
            val bounds = compressionBounds(prepared.file)
            val orientation = exifOrientation(prepared.file)
            val swap = orientation in ExifInterface.ORIENTATION_TRANSPOSE..ExifInterface.ORIENTATION_ROTATE_270
            val previewOptions = BitmapFactory.Options().apply {
                inSampleSize = calculateInSampleSize(bounds.outWidth, bounds.outHeight, 768)
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
            val preview = prepared.file.inputStream().use { BitmapFactory.decodeStream(it, null, previewOptions) }
                ?: throw UserVisibleException("압축본 미리보기를 읽지 못했어요.")
            val oriented = applyExifOrientation(preview, orientation)
            if (oriented !== preview) preview.recycleSafely()
            // These bounded preview pixels are owned by Compose/GC, not the export bitmap pool.
            CompressionPreview(prepared.inputBytes, prepared.file.length(),
                if (swap) bounds.outHeight else bounds.outWidth, if (swap) bounds.outWidth else bounds.outHeight,
                oriented, prepared.copied, prepared.targetMet,
                prepared.source.warnings + if (job.keepMetadata && !prepared.copied) prepared.source.metadata.preservationWarnings else emptyList())
        } finally { prepared.close() }
    }

    private fun prepareCompression(uri: Uri, job: CompressJob, sourceName: String = displayName(uri)): PreparedCompression {
        val source = CompressionStorage(context).stage(uri, sourceName, job.keepMetadata)
        try {
            val format = when (source.metadata.format) { "jpeg" -> ImageFormat.JPEG; "png" -> ImageFormat.PNG; else -> ImageFormat.WEBP }
            CompressionStorage.metadataOperation { CompressionStorage.validateName(source.name, source.metadata.format) }
            val sourceSize = source.file.length()
            if (job.resizeMode == com.sb.phototool.model.ResizeMode.NONE && job.keepMetadata && (job.maxBytes <= 0 || sourceSize <= job.maxBytes)) {
                return PreparedCompression(null, source, sourceSize, true, true)
            }
            if (job.keepMetadata) CompressionStorage.metadataOperation { source.metadata.checkRecompressionSupport() }
            // Preserve encoded pixel orientation along with the original EXIF orientation.
            var bitmap = decodeCompressionPixels(source.file, job)
            try {
                if (format == ImageFormat.JPEG && bitmap.hasAlpha()) {
                    val flattened = flattenForJpeg(bitmap, Color.WHITE)
                    if (flattened !== bitmap) { bitmap.recycleSafely(); bitmap = flattened }
                }
                val encodedColorSpace = bitmap.colorSpace
                val encoded = encodeBitmap(bitmap, format, job.maxBytes, job.conflictPolicy, "compress_",
                    bufferJpeg = job.keepMetadata && format == ImageFormat.JPEG && !source.metadata.hasGainMap)
                try {
                    // Metadata restoration may need a second copy of a large HDR or motion payload.
                    bitmap.recycleSafely()
                    if (job.keepMetadata) {
                        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                        val jpeg = encoded.bufferedJpeg
                        if (jpeg == null) BitmapFactory.decodeFile(encoded.file.absolutePath, bounds)
                        else BitmapFactory.decodeByteArray(jpeg.bytes, 0, jpeg.size.toInt(), bounds)
                        if (bounds.outColorSpace != encodedColorSpace) throw UserVisibleException("압축 중 색공간이 바뀌어 원본 색상 프로파일을 그대로 기록할 수 없어요.")
                        CompressionStorage.metadataOperation {
                            source.metadata.restoreTo(encoded.file, bounds.outWidth, bounds.outHeight,
                                jpeg?.let { it.bytes.inputStream(0, it.size.toInt()) })
                        }
                    }
                    source.verifyUnchanged()
                    return PreparedCompression(encoded.file, source, sourceSize, false, job.maxBytes <= 0 || encoded.file.length() <= job.maxBytes)
                } catch (error: Throwable) { encoded.file.delete(); throw error }
            } finally { bitmap.recycleSafely() }
        } catch (error: Throwable) { source.close(); throw error }
    }

    private fun compressionBounds(file: ImageInput): BitmapFactory.Options {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        file.inputStream().use { BitmapFactory.decodeStream(it, null, bounds) }
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) throw UserVisibleException("원본 사진 크기를 확인하지 못했어요.")
        return bounds
    }

    private fun decodeCompressionPixels(file: ImageInput, job: CompressJob): Bitmap {
        val bounds = compressionBounds(file)
        val plan = compressionPlan(bounds.outWidth, bounds.outHeight, job)
        val options = BitmapFactory.Options().apply {
            inSampleSize = plan.sample
            if (plan.decoderScale < 1.0) {
                inScaled = true
                inDensity = 1_000_000
                inTargetDensity = (inDensity * plan.decoderScale).roundToInt().coerceAtLeast(1)
            }
            inPreferredConfig = Bitmap.Config.ARGB_8888
            if (job.keepMetadata) inPreferredColorSpace = bounds.outColorSpace
        }
        var decoded = file.inputStream().use { BitmapFactory.decodeStream(it, null, options) } ?: throw UserVisibleException("원본 사진을 해석하지 못했어요.")
        try {
            if (job.keepMetadata && bounds.outColorSpace != null && decoded.colorSpace != bounds.outColorSpace) {
                throw UserVisibleException("원본 색공간을 유지하며 사진을 읽지 못했어요.")
            }
            // The original encoded gain map is restored byte-for-byte at publication.
            if (job.keepMetadata && android.os.Build.VERSION.SDK_INT >= 34 && decoded.hasGainmap()) decoded.setGainmap(null)
            decoded = scaleBitmap(decoded, plan.width, plan.height)
            if (!job.keepMetadata) {
                val rotated = applyExifOrientation(decoded, exifOrientation(file))
                if (rotated !== decoded) decoded.recycleSafely()
                decoded = rotated
            }
            return decoded
        } catch (failure: Throwable) {
            decoded.recycleSafely()
            throw failure
        }
    }

    private suspend fun createCollage(
        job: CollageJob,
        onProgress: suspend (Int, Int, String) -> Unit,
    ): ProcessingSummary {
        require(job.tiles.size in 1..MAX_COLLAGE_PHOTOS && job.tiles.any { it.uri.isNotBlank() }) { "콜라주는 사진 1~15장이 필요해요." }
        onProgress(0, 1, "콜라주 캔버스 준비 중")
        val bounds = mutableMapOf<String, ImageBounds>()
        fun sourceBounds(uri: String) = bounds.getOrPut(uri) { imageBounds(Uri.parse(uri)) }
        val firstBounds = sourceBounds(job.tiles.first { it.uri.isNotBlank() }.uri)
        val (requestedWidth, requestedHeight) = exportDimensions(job.exportSize, job.ratio, firstBounds)
        val (width, height) = canvasSizeWithinHeap(requestedWidth, requestedHeight)
        val canvasBitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        try {
            val sceneCanvas = Canvas(canvasBitmap)
            val bg = job.background
            var backgroundBitmap: Bitmap? = null
            try {
                if (bg.kind == BackgroundKind.PHOTO || bg.kind == BackgroundKind.BLUR) {
                    require(bg.uri.isNotBlank()) { "배경 사진을 선택해 주세요." }
                    val edge = if (bg.kind == BackgroundKind.BLUR) 320 else max(width, height)
                    val decoded = decodeStillBitmap(context, Uri.parse(bg.uri), edge, edge.toLong() * edge)
                    backgroundBitmap = if (bg.kind == BackgroundKind.BLUR) {
                        try { blurredCollageBackground(decoded, bg.blur) } finally { decoded.recycleSafely() }
                    } else decoded
                }
                drawCollageBackground(sceneCanvas, job, width.toFloat(), height.toFloat(), backgroundBitmap)
            } finally { backgroundBitmap?.recycleSafely() }
            val radius = min(width, height) * job.cornerPercent.coerceIn(0f, 0.25f)
            val border = min(width, height) * job.borderWidthPercent.coerceIn(0f, .02f)
            val destinations = collageTileBounds(job, width.toFloat(), height.toFloat())
            val elements = collageDesignElements(job, width.toFloat() / height.coerceAtLeast(1)).sortedBy { it.layer }
            elements.forEachIndexed { progress, element ->
                currentCoroutineContext().ensureActive()
                onProgress(progress, elements.size, "콜라주 요소 " + (progress + 1) + "/" + elements.size + " 배치 중")
                when (element.kind) {
                    DesignElementKind.PHOTO -> {
                        val tile = job.tiles[element.index]
                        if (tile.uri.isNotBlank()) {
                            val destination = destinations[element.index]
                            val source = sourceBounds(tile.uri)
                            val placement = photoPlacement(source.width, source.height, destination.width, destination.height, tile,
                                contentRotation = job.mode == CollageMode.LAYOUT)
                            val decodeEdge = kotlin.math.ceil(max(placement.width, placement.height)).toInt().coerceIn(1, MAX_STATIC_LONG_EDGE)
                            val bitmap = decodeStillBitmap(context, Uri.parse(tile.uri), decodeEdge, decodeEdge.toLong() * decodeEdge)
                            try {
                                drawCollagePhoto(sceneCanvas, bitmap, destination, tile, radius, border, job.borderColor,
                                    clipToDestination = job.mode == CollageMode.LAYOUT)
                                drawPhotoDateText(sceneCanvas, job, element.index, destination,
                                    CollageFonts.get(context, tile.dateText?.text?.font ?: com.sb.phototool.model.CollageFont.SANS))
                            }
                            finally { bitmap.recycleSafely() }
                        }
                    }
                    DesignElementKind.PHOTO_DATE -> Unit // drawn with its photo above
                    DesignElementKind.TEXT -> job.texts[element.index].let {
                        drawCollageText(sceneCanvas, it, width.toFloat(), height.toFloat(), CollageFonts.get(context, it.font))
                    }
                    DesignElementKind.DECORATION -> drawCollageDecoration(sceneCanvas, job.decorations[element.index], width.toFloat(), height.toFloat())
                }
            }
            onProgress(1, 1, "콜라주 저장 중")
            // The canvas is already filled with an opaque background, so clearing the alpha flag
            // lets Bitmap.compress() read the canvas pixels directly. Without it flattenForJpeg()
            // copies the whole canvas first, up to 64 MB at 4096px. A background colour that is
            // not fully opaque keeps the old copy so the composite stays identical.
            if (Color.alpha(job.backgroundColor) == 255) canvasBitmap.markOpaque()
            val jpegBitmap = flattenForJpeg(canvasBitmap, job.backgroundColor)
            val published = try {
                publishImage(jpegBitmap, "SBPhotoTool_collage_${System.currentTimeMillis()}.jpg", "Collage")
            } finally {
                if (jpegBitmap !== canvasBitmap) jpegBitmap.recycleSafely()
            }
            return ProcessingSummary(1, 0, emptyList(), outputs = listOf(SavedFile(published.toString(), ImageFormat.JPEG.mimeType)))
        } finally {
            canvasBitmap.recycleSafely()
        }
    }

    private suspend fun stretchImage(
        job: StretchJob,
        onProgress: suspend (Int, Int, String) -> Unit,
    ): ProcessingSummary {
        onProgress(0, 2, "픽셀 스트레치 적용 중")
        val mask = SubjectMask.decode(job.mask)
        val source = decodeStillBitmap(context, Uri.parse(job.uri), MAX_STATIC_LONG_EDGE, editorPreviewPixelBudget(1))
        val result = try {
            currentCoroutineContext().ensureActive()
            renderStretch(source, mask, job.effect)
        } finally { source.recycleSafely() }
        val published = try {
            onProgress(1, 2, "픽셀 스트레치 저장 중")
            publishImage(result, "SBPhotoTool_stretch_${System.currentTimeMillis()}.jpg", "Stretch")
        } finally { result.recycleSafely() }
        return ProcessingSummary(1, 0, emptyList(), outputs = listOf(SavedFile(published.toString(), ImageFormat.JPEG.mimeType)))
    }

    private suspend fun splitImage(
        job: SplitJob,
        onProgress: suspend (Int, Int, String) -> Unit,
    ): ProcessingSummary {
        require(job.columns in 1..MAX_GRID_AXIS && job.rows in 1..MAX_GRID_AXIS) { "가로와 세로는 각각 1~10칸으로 설정해 주세요." }
        onProgress(0, job.columns * job.rows, "분할 캔버스 준비 중")
        val sourceUri = Uri.parse(job.uri)
        val sourceBounds = imageBounds(sourceUri)
        val baseRatio = job.columns.toFloat() / job.rows.toFloat()
        var (width, height) = exportDimensions(job.exportSize, CanvasRatio.ORIGINAL, sourceBounds, baseRatio)
        width = max(job.columns, width / job.columns * job.columns)
        height = max(job.rows, height / job.rows * job.rows)

        val source = decodeStillBitmap(context, sourceUri, max(width, height), MAX_STATIC_LONG_EDGE.toLong() * MAX_STATIC_LONG_EDGE)
        var backdrop: Bitmap? = null
        var tile: Bitmap? = null
        try {
            if (job.useBlurBackground && job.fitMode == SplitFitMode.FIT) {
                backdrop = fittedBitmap(source, max(24, width / 28), max(24, height / 28), Color.BLACK, fill = true)
            }
            val baseName = displayName(sourceUri).substringBeforeLast('.', "photo")
            val splitId = System.currentTimeMillis()
            val cells = instagramPostOrder(job.columns, job.rows)
            val full = RectF(0f, 0f, width.toFloat(), height.toFloat())
            val buffer = Bitmap.createBitmap(width / job.columns, height / job.rows, Bitmap.Config.ARGB_8888)
            tile = buffer
            val canvas = Canvas(buffer)
            val filter = Paint(Paint.FILTER_BITMAP_FLAG)
            val failures = mutableListOf<String>()
            cells.forEachIndexed { index, (row, column) ->
                currentCoroutineContext().ensureActive()
                onProgress(index, cells.size, "분할 이미지 ${index + 1}/${cells.size} 저장 중")
                val save = canvas.save()
                try {
                    // Translate the same full-image transform for every tile to keep seams aligned.
                    canvas.translate(-column * buffer.width.toFloat(), -row * buffer.height.toFloat())
                    buffer.eraseColor(job.backgroundColor)
                    if (backdrop != null) {
                        canvas.drawBitmap(backdrop, null, full, filter)
                        canvas.drawColor(Color.argb(46, 0, 0, 0))
                    }
                    if (job.crop != null && job.fitMode == SplitFitMode.FILL) {
                        drawGridCrop(canvas, source, job.crop, full.width(), full.height())
                    } else drawFitted(canvas, source, full, job.fitMode == SplitFitMode.FILL)
                    publishImage(buffer, "${baseName}_${job.columns}x${job.rows}_${splitId}_${(index + 1).toString().padStart(2, '0')}.jpg", "Split")
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    failures += error.userMessage()
                } finally {
                    canvas.restoreToCount(save)
                }
            }
            return ProcessingSummary(cells.size - failures.size, failures.size, failures.take(3))
        } finally {
            source.recycleSafely()
            backdrop?.recycleSafely()
            tile?.recycleSafely()
        }
    }

    private suspend fun editPhotos(job: PhotoEditJob, onProgress: suspend (Int, Int, String) -> Unit): ProcessingSummary {
        val cutout = job.type == JobType.CUTOUT
        val watermark = job.type == JobType.WATERMARK
        require(!watermark || job.text.isNotBlank() || job.logo.isNotBlank()) { "워터마크 문구나 로고를 선택해 주세요." }
        val album = if (cutout) "Cutout" else if (watermark) "Watermark" else "Mosaic"
        val mask = if (watermark) null else MaskTexture(cutout).update(SubjectMask.decode(job.mask).also { require(it.hasSubject) })
        val logo = if (watermark && job.logo.isNotEmpty()) decodeStillBitmap(context, Uri.parse(job.logo), 1536, 1536L * 1536) else null
        val outputs = mutableListOf<SavedFile>()
        val failed = mutableListOf<String>()
        try {
            job.uris.forEachIndexed { i, raw ->
                currentCoroutineContext().ensureActive()
                onProgress(i, job.uris.size, "사진 ${i + 1}/${job.uris.size} 저장 중")
                try {
                    val uri = Uri.parse(raw)
                    val bitmap = decodeStillBitmap(context, uri, MAX_STATIC_LONG_EDGE, MAX_STATIC_LONG_EDGE.toLong() * MAX_STATIC_LONG_EDGE, mutable = true)
                    try {
                        val png = cutout || bitmap.hasAlpha()
                        val format = if (png) ImageFormat.PNG else ImageFormat.JPEG
                        if (cutout) bitmap.setHasAlpha(true)
                        val mosaic = if (job.type == JobType.MOSAIC) mosaicSample(bitmap, job.blocks) else null
                        try {
                            drawPhotoEdit(Canvas(bitmap), bitmap.width.toFloat(), bitmap.height.toFloat(), job, mask, mosaic, logo)
                        } finally { if (mosaic !== bitmap) mosaic?.recycle() }
                        val name = outputName(displayName(uri), album, format.extension)
                        val saved = publishImage(bitmap, name, album, png)
                        outputs += SavedFile(saved.toString(), format.mimeType)
                    } finally { bitmap.recycleSafely() }
                } catch (cancelled: CancellationException) { throw cancelled }
                catch (error: Exception) { failed += "${i + 1}번째 사진: ${error.userMessage()}" }
            }
        } finally { logo?.recycle(); mask?.recycle() }
        return ProcessingSummary(outputs.size, failed.size, failed.take(MAX_VISIBLE_DETAILS), outputs = outputs)
    }

    private suspend fun createGif(
        job: GifJob,
        onProgress: suspend (Int, Int, String) -> Unit,
    ): ProcessingSummary {
        require(job.uris.isNotEmpty()) { "애니메이션으로 만들 사진을 선택해 주세요." }
        return when (job.outputFormat) {
            GifOutputFormat.GIF -> createPhotoGif(job, onProgress)
            GifOutputFormat.MP4 -> createPhotoMp4(job, onProgress)
        }
    }

    private suspend fun createPhotoGif(
        job: GifJob,
        onProgress: suspend (Int, Int, String) -> Unit,
    ): ProcessingSummary {
        val firstBounds = imageBounds(Uri.parse(job.uris.first()))
        val (width, height) = gifDimensions(firstBounds, job.targetLongEdge)
        verifyGifSafety(width, height, job.uris.size)
        val published = publish("SBPhotoTool_gif_${System.currentTimeMillis()}.gif", "image/gif", "GIF") { uri ->
            val pixels = IntArray(width * height)
            val frame = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            try {
                val canvas = Canvas(frame)
                val full = RectF(0f, 0f, width.toFloat(), height.toFloat())
                val stream = resolver.openOutputStream(uri) ?: throw UserVisibleException("GIF 저장 위치를 열지 못했어요.")
                stream.buffered(65536).use { output ->
                    val encoder = GifEncoder(output, width, height, job.loopCount.coerceAtLeast(0))
                    val options = ImageOptions().apply {
                        setDelay(job.photoDelayMs.coerceIn(20, 2000).toLong(), TimeUnit.MILLISECONDS)
                    }
                    job.uris.forEachIndexed { index, rawUri ->
                        currentCoroutineContext().ensureActive()
                        onProgress(index, job.uris.size, "GIF 프레임 ${index + 1}/${job.uris.size} 생성 중")
                        val source = decodeStillBitmap(context, Uri.parse(rawUri), max(width, height), width.toLong() * height)
                        try {
                            frame.eraseColor(job.backgroundColor)
                            drawFitted(canvas, source, full, fill = false)
                        } finally { source.recycleSafely() }
                        frame.getPixels(pixels, 0, width, 0, 0, width, height)
                        encoder.addImage(pixels, width, options)
                    }
                    encoder.finishEncoding()
                }
            } finally { frame.recycle() }
        }
        return ProcessingSummary(1, 0, emptyList(), outputs = listOf(SavedFile(published.toString(), "image/gif")))
    }

    private suspend fun createPhotoMp4(
        job: GifJob,
        onProgress: suspend (Int, Int, String) -> Unit,
    ): ProcessingSummary {
        val fps = job.fps.coerceIn(1, 30)
        val framesPerPhoto = com.sb.phototool.model.mp4FramesPerPhoto(job.photoDelayMs, fps)
        val totalFrames = job.uris.size.toLong() * framesPerPhoto
        val firstBounds = imageBounds(Uri.parse(job.uris.first()))
        val (requestedWidth, requestedHeight) = gifDimensions(firstBounds, job.targetLongEdge)
        val width = (requestedWidth / 2 * 2).coerceAtLeast(2)
        val height = (requestedHeight / 2 * 2).coerceAtLeast(2)
        verifyMp4Safety(width, height, totalFrames, fps)
        val published = publish("SBPhotoTool_animation_${System.currentTimeMillis()}.mp4", "video/mp4", "Animation") { uri ->
            val descriptor = resolver.openFileDescriptor(uri, "rw") ?: throw UserVisibleException("동영상 저장 위치를 열지 못했어요.")
            descriptor.use {
                encodeMp4(job, width, height, fps, framesPerPhoto, it.fileDescriptor, onProgress)
                check(it.statSize > 0L) { "MP4 파일을 만들지 못했어요." }
            }
        }
        return ProcessingSummary(1, 0, emptyList(), outputs = listOf(SavedFile(published.toString(), "video/mp4")))
    }

    private suspend fun encodeMp4(
        job: GifJob, width: Int, height: Int, fps: Int, framesPerPhoto: Int,
        destination: java.io.FileDescriptor, onProgress: suspend (Int, Int, String) -> Unit,
    ) {
        var codec: MediaCodec? = null
        var muxer: MediaMuxer? = null
        var muxerStarted = false
        try {
            val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)
                setInteger(MediaFormat.KEY_BIT_RATE, (width.toLong() * height * fps * 0.12).toInt().coerceIn(400_000, 8_000_000))
                setInteger(MediaFormat.KEY_FRAME_RATE, fps)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            }
            codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            codec.start()
            muxer = MediaMuxer(destination, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)

            var outputTrack = -1
            val bufferInfo = MediaCodec.BufferInfo()
            var submittedFrames = 0L
            var samples = 0L
            val coroutine = currentCoroutineContext()
            var lastProgress = SystemClock.elapsedRealtime()
            fun checkEncoder() {
                coroutine.ensureActive()
                if (SystemClock.elapsedRealtime() - lastProgress > 15_000L) {
                    throw UserVisibleException("동영상 인코더가 응답하지 않아요. 해상도를 낮춰 다시 시도해 주세요.")
                }
            }
            fun drainEncoder(endOfStream: Boolean): Boolean {
                while (true) {
                    checkEncoder()
                    val outputIndex = codec.dequeueOutputBuffer(bufferInfo, if (endOfStream) 10_000 else 0)
                    when {
                        outputIndex == MediaCodec.INFO_TRY_AGAIN_LATER -> return false
                        outputIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            check(!muxerStarted) { "동영상 출력 형식이 여러 번 변경됐어요." }
                            outputTrack = muxer.addTrack(codec.outputFormat)
                            muxer.start()
                            muxerStarted = true
                        }
                        outputIndex == MediaCodec.INFO_OUTPUT_BUFFERS_CHANGED -> Unit
                        outputIndex >= 0 -> {
                            val encoded = codec.getOutputBuffer(outputIndex)
                            val end = bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                            if (bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) bufferInfo.size = 0
                            if (bufferInfo.size > 0) {
                                check(muxerStarted && outputTrack >= 0) { "동영상 인코더 출력을 시작하지 못했어요." }
                                val sample = encoded ?: throw UserVisibleException("동영상 프레임을 읽지 못했어요.")
                                sample.position(bufferInfo.offset)
                                sample.limit(bufferInfo.offset + bufferInfo.size)
                                muxer.writeSampleData(outputTrack, sample, bufferInfo)
                                samples++
                                lastProgress = SystemClock.elapsedRealtime()
                            }
                            codec.releaseOutputBuffer(outputIndex, false)
                            if (end) return true
                        }
                    }
                }
            }

            job.uris.forEachIndexed { index, rawUri ->
                currentCoroutineContext().ensureActive()
                onProgress(index, job.uris.size, "MP4 사진 ${index + 1}/${job.uris.size} 인코딩 중")
                val source = decodeStillBitmap(context, Uri.parse(rawUri), max(width, height), width.toLong() * height)
                val fitted = try { fittedBitmap(source, width, height, job.backgroundColor, fill = false) }
                finally { source.recycleSafely() }
                try {
                    val yuv = bitmapToYuv420(fitted)
                    lastProgress = SystemClock.elapsedRealtime()
                    repeat(framesPerPhoto) {
                        currentCoroutineContext().ensureActive()
                        var inputIndex = codec.dequeueInputBuffer(10_000)
                        while (inputIndex < 0) {
                            currentCoroutineContext().ensureActive()
                            drainEncoder(endOfStream = false)
                            inputIndex = codec.dequeueInputBuffer(10_000)
                        }
                        val inputImage = codec.getInputImage(inputIndex)
                            ?: throw UserVisibleException("이 기기에서 MP4 입력 프레임을 준비하지 못했어요.")
                        try {
                            writeYuv420(inputImage, yuv)
                        } finally {
                            inputImage.close()
                        }
                        val presentationTimeUs = submittedFrames * 1_000_000L / fps
                        codec.queueInputBuffer(inputIndex, 0, width * height * 3 / 2, presentationTimeUs, 0)
                        lastProgress = SystemClock.elapsedRealtime()
                        submittedFrames++
                        drainEncoder(endOfStream = false)
                    }
                } finally {
                    fitted.recycleSafely()
                }
            }
            currentCoroutineContext().ensureActive()
            var eosInput = codec.dequeueInputBuffer(10_000)
            while (eosInput < 0) {
                drainEncoder(endOfStream = false)
                eosInput = codec.dequeueInputBuffer(10_000)
            }
            codec.queueInputBuffer(eosInput, 0, 0, submittedFrames * 1_000_000L / fps, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
            while (!drainEncoder(endOfStream = true)) currentCoroutineContext().ensureActive()
            check(muxerStarted && samples == submittedFrames) { "동영상 프레임을 모두 저장하지 못했어요." }
            muxerStarted = false
            muxer.stop()
        } catch (error: Exception) {
            if (error is CancellationException) throw error
            if (error is UserVisibleException) throw error
            throw UserVisibleException("MP4를 만들지 못했어요. 저장 공간을 확인하거나 더 낮은 해상도로 다시 시도해 주세요.")
        } finally {
            runCatching { if (muxerStarted) muxer?.stop() }
            runCatching { muxer?.release() }
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
        }
    }

    private data class Yuv420Frame(val y: ByteArray, val u: ByteArray, val v: ByteArray)

    private fun bitmapToYuv420(bitmap: Bitmap): Yuv420Frame {
        val width = bitmap.width
        val height = bitmap.height
        val pixels = IntArray(width * 2)
        val yPlane = ByteArray(width * height)
        val chromaSize = (width / 2) * (height / 2)
        val uPlane = ByteArray(chromaSize)
        val vPlane = ByteArray(chromaSize)
        for (row in 0 until height step 2) {
            bitmap.getPixels(pixels, 0, width, 0, row, width, 2)
            for (column in 0 until width step 2) {
                var red = 0
                var green = 0
                var blue = 0
                repeat(2) { dy -> repeat(2) { dx ->
                    val index = dy * width + column + dx
                    val color = pixels[index]
                    val r = Color.red(color)
                    val g = Color.green(color)
                    val b = Color.blue(color)
                    yPlane[row * width + index] = (16 + ((66 * r + 129 * g + 25 * b) shr 8)).toByte()
                    red += r
                    green += g
                    blue += b
                } }
                red /= 4
                green /= 4
                blue /= 4
                val chromaIndex = (row / 2) * (width / 2) + column / 2
                uPlane[chromaIndex] = (128 + ((-38 * red - 74 * green + 112 * blue) shr 8)).coerceIn(0, 255).toByte()
                vPlane[chromaIndex] = (128 + ((112 * red - 94 * green - 18 * blue) shr 8)).coerceIn(0, 255).toByte()
            }
        }
        return Yuv420Frame(yPlane, uPlane, vPlane)
    }

    private fun writeYuv420(image: android.media.Image, frame: Yuv420Frame) {
        val width = image.width
        val height = image.height
        val planes = image.planes
        writePlane(planes[0].buffer, frame.y, width, height, planes[0].rowStride, planes[0].pixelStride)
        writePlane(planes[1].buffer, frame.u, width / 2, height / 2, planes[1].rowStride, planes[1].pixelStride)
        writePlane(planes[2].buffer, frame.v, width / 2, height / 2, planes[2].rowStride, planes[2].pixelStride)
    }

    private fun writePlane(buffer: ByteBuffer, source: ByteArray, width: Int, height: Int, rowStride: Int, pixelStride: Int) {
        val base = buffer.position()
        if (pixelStride == 1) {
            if (rowStride == width) buffer.put(source)
            else for (row in 0 until height) {
                buffer.position(base + row * rowStride)
                buffer.put(source, row * width, width)
            }
            return
        }
        for (row in 0 until height) {
            val sourceOffset = row * width
            val targetOffset = base + row * rowStride
            for (column in 0 until width) {
                buffer.put(targetOffset + column * pixelStride, source[sourceOffset + column])
            }
        }
    }

    private fun encodeBitmap(
        bitmap: Bitmap,
        format: ImageFormat,
        maxBytes: Long,
        conflictPolicy: ConflictPolicy,
        prefix: String,
        bufferJpeg: Boolean,
    ): EncodedFile {
        val compressFormat = when (format) {
            ImageFormat.JPEG -> Bitmap.CompressFormat.JPEG
            ImageFormat.PNG -> Bitmap.CompressFormat.PNG
            ImageFormat.WEBP -> Bitmap.CompressFormat.WEBP
        }
        var working = bitmap
        fun encode(quality: Int, stream: OutputStream) {
            if (!working.compress(compressFormat, quality, stream)) throw UserVisibleException("이미지를 저장하지 못했어요.")
        }
        fun measure(output: CompressionProbe, quality: Int) {
            output.reset(quality)
            encode(quality, output)
        }
        fun finish(winner: CompressionProbe? = null): EncodedFile {
            val file = File.createTempFile(prefix, ".${format.extension}", context.cacheDir)
            try {
                if (winner != null && winner.retained && bufferJpeg) return EncodedFile(file, winner)
                file.outputStream().buffered(64 * 1024).use { stream ->
                    when {
                        winner != null && winner.retained -> stream.write(winner.bytes, 0, winner.size.toInt())
                        winner == null && bufferJpeg -> {
                            val singlePass = CompressionProbe(Long.MAX_VALUE, stream)
                            encode(DEFAULT_QUALITY, singlePass)
                            if (singlePass.retained) return EncodedFile(file, singlePass)
                        }
                        else -> encode(winner?.quality ?: DEFAULT_QUALITY, stream)
                    }
                }
                if (winner != null && file.length() > maxBytes) throw UserVisibleException("선택한 최대 용량을 맞출 수 없어요.")
                return EncodedFile(file)
            } catch (failure: Throwable) {
                file.delete()
                throw failure
            }
        }
        if (maxBytes <= 0L || conflictPolicy == ConflictPolicy.PRESERVE_RESOLUTION) return finish()

        val probe = CompressionProbe(maxBytes)
        fun cannotFit(): Nothing = throw UserVisibleException("원본 형식으로 최대 용량을 맞출 수 없어요. 최대 용량을 늘려 주세요.")

        // Alternate between the current best and a single reusable trial buffer. The fallback
        // also considers quality levels below the probe when resolution cannot shrink further.
        fun highestQuality(probeFits: Boolean): EncodedFile {
            var best = probe.takeIf { probeFits }
            var trial = CompressionProbe(maxBytes)
            var low = if (probeFits) probe.quality + 1 else MIN_QUALITY
            var high = if (probeFits) {
                if (probe.quality < PROBE_QUALITY) PROBE_QUALITY - 1 else MAX_QUALITY
            } else probe.quality - 1
            var steps = if (probeFits) QUALITY_SEARCH_STEPS else Int.MAX_VALUE
            while (low <= high && steps-- > 0) {
                val quality = (low + high) / 2
                measure(trial, quality)
                if (trial.size <= maxBytes) {
                    val previous = best ?: probe
                    best = trial
                    trial = previous
                    low = quality + 1
                } else high = quality - 1
            }
            return finish(best ?: cannotFit())
        }

        val lossless = format == ImageFormat.PNG
        try {
            for (step in 0..MAX_TARGET_RESIZE_STEPS) {
                measure(probe, if (lossless) DEFAULT_QUALITY else PROBE_QUALITY)
                if (probe.size <= maxBytes) return if (lossless) finish(probe) else highestQuality(true)
                // If a modest quality adjustment fits, retain the requested dimensions. Estimate
                // any subsequent resize from the original probe, not from the lower-quality one.
                val initialSize = probe.size
                if (!lossless && step == 0 && initialSize <= maxBytes * 1.65) {
                    measure(probe, 65)
                    if (probe.size <= maxBytes) return highestQuality(true)
                }
                if (step == MAX_TARGET_RESIZE_STEPS || min(working.width, working.height) <= MIN_OUTPUT_SIDE) {
                    return if (lossless) cannotFit() else highestQuality(false)
                }
                val scale = if (lossless) TARGET_SIZE_STEP else
                    sqrt(maxBytes.toDouble() / initialSize).coerceIn(TARGET_SIZE_STEP_MIN, TARGET_SIZE_STEP_MAX)
                // Clamp the scale once. Clamping the two sides independently distorts panoramas.
                val boundedScale = max(scale, MIN_OUTPUT_SIDE.toDouble() / min(working.width, working.height))
                val nextWidth = (working.width * boundedScale).roundToInt()
                val nextHeight = (working.height * boundedScale).roundToInt()
                working = scaleBitmap(working, nextWidth, nextHeight)
            }
            cannotFit()
        } finally {
            if (working !== bitmap) working.recycleSafely()
        }
    }

    private suspend fun publishImage(bitmap: Bitmap, name: String, album: String, png: Boolean = false): Uri {
        val format = if (png) Bitmap.CompressFormat.PNG else Bitmap.CompressFormat.JPEG
        return publish(name, if (png) "image/png" else "image/jpeg", album) { uri ->
            val stream = resolver.openOutputStream(uri) ?: throw UserVisibleException("결과 파일을 열 수 없어요.")
            stream.buffered(65536).use {
                if (!bitmap.compress(format, DEFAULT_QUALITY, it)) throw UserVisibleException("이미지를 저장하지 못했어요.")
            }
        }
    }

    private suspend fun publish(displayName: String, mimeType: String, album: String, write: suspend (Uri) -> Unit): Uri {
        currentCoroutineContext().ensureActive()
        val isVideo = mimeType.startsWith("video/")
        val collection = if (isVideo) MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        else MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, displayName)
            put(MediaStore.MediaColumns.MIME_TYPE, mimeType)
            put(MediaStore.MediaColumns.RELATIVE_PATH, "${if (isVideo) "Movies" else "Pictures"}/SB PHOTO TOOL/$album")
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = resolver.insert(collection, values) ?: throw UserVisibleException("결과 앨범을 만들 수 없어요.")
        return try {
            write(uri)
            currentCoroutineContext().ensureActive()
            values.clear()
            values.put(MediaStore.MediaColumns.IS_PENDING, 0)
            check(resolver.update(uri, values, null, null) == 1)
            uri
        } catch (error: Throwable) {
            runCatching { resolver.delete(uri, null, null) }
            throw error
        }
    }

    internal fun sourceAspectRatio(uri: Uri): Float = imageBounds(uri).let { it.width.toFloat() / it.height }

    private fun imageBounds(uri: Uri): ImageBounds {
        val size = try { readStillImageBounds(context, uri) }
        catch (missing: java.io.FileNotFoundException) {
            throw java.io.FileNotFoundException("사진을 찾지 못했어요. 원본을 다시 선택해 주세요.").apply { initCause(missing) }
        }
        catch (_: SecurityException) { throw UserVisibleException("사진 접근 권한을 확인해 주세요.") }
        catch (_: Exception) { throw UserVisibleException("지원하지 않는 이미지 형식이에요.") }
        return ImageBounds(size.width, size.height)
    }

    private fun exifOrientation(input: ImageInput): Int = runCatching {
        input.inputStream().use { ExifInterface(it).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL) }
    }.getOrDefault(ExifInterface.ORIENTATION_NORMAL)

    private fun applyExifOrientation(source: Bitmap, orientation: Int): Bitmap {
        val matrix = Matrix()
        when (orientation) {
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> matrix.setScale(-1f, 1f)
            ExifInterface.ORIENTATION_ROTATE_180 -> matrix.setRotate(180f)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> matrix.setScale(1f, -1f)
            ExifInterface.ORIENTATION_TRANSPOSE -> {
                matrix.setRotate(90f)
                matrix.postScale(-1f, 1f)
            }

            ExifInterface.ORIENTATION_ROTATE_90 -> matrix.setRotate(90f)
            ExifInterface.ORIENTATION_TRANSVERSE -> {
                matrix.setRotate(-90f)
                matrix.postScale(-1f, 1f)
            }

            ExifInterface.ORIENTATION_ROTATE_270 -> matrix.setRotate(-90f)
            else -> return source
        }
        return Bitmap.createBitmap(source, 0, 0, source.width, source.height, matrix, true)
    }

    private fun exportDimensions(
        export: ExportSize,
        ratio: CanvasRatio,
        source: ImageBounds,
        overrideRatio: Float? = null,
    ): Pair<Int, Int> {
        val desiredRatio = overrideRatio ?: ratio.ratio ?: source.width.toFloat() / source.height
        val sourceLongEdge = max(source.width, source.height)
        val longEdge = when (export.mode) {
            ExportSizeMode.ORIGINAL -> min(sourceLongEdge, MAX_STATIC_LONG_EDGE)
            ExportSizeMode.SOCIAL_1080 -> 1080
            ExportSizeMode.CUSTOM -> export.customLongEdge.coerceIn(320, MAX_STATIC_LONG_EDGE)
        }
        return if (desiredRatio >= 1f) {
            longEdge to max(1, (longEdge / desiredRatio).roundToInt())
        } else {
            max(1, (longEdge * desiredRatio).roundToInt()) to longEdge
        }
    }

    private fun gifDimensions(source: ImageBounds, requestedLongEdge: Int): Pair<Int, Int> {
        val longEdge = requestedLongEdge.coerceAtLeast(MIN_GIF_LONG_EDGE)
        val ratio = source.width.toFloat() / source.height
        return if (ratio >= 1f) longEdge to max(1, (longEdge / ratio).roundToInt())
        else max(1, (longEdge * ratio).roundToInt()) to longEdge
    }

    private fun verifyGifSafety(width: Int, height: Int, frameCount: Int) {
        val pixels = width.toDouble() * height.toDouble()
        val frameBytes = pixels * 4.0
        val runtimeBudget = Runtime.getRuntime().maxMemory().toDouble() / 5.0
        val cacheFree = StatFs(context.cacheDir.absolutePath).availableBytes
        val estimatedOutput = pixels * frameCount.toDouble() / 5.0
        if (!frameBytes.isFinite() || frameBytes > runtimeBudget) {
            throw UserVisibleException("선택한 해상도는 이 기기에서 GIF로 처리하기에 너무 커요. 해상도를 낮춰 주세요.")
        }
        if (!estimatedOutput.isFinite() || estimatedOutput > cacheFree.toDouble() / 2.0) {
            throw UserVisibleException("GIF 예상 크기에 비해 저장 공간이 부족해요. 해상도·FPS·구간을 줄여 주세요.")
        }
    }

    private fun verifyMp4Safety(width: Int, height: Int, frameCount: Long, fps: Int) {
        if (frameCount <= 0L || frameCount > 10_000L) {
            throw UserVisibleException("사진 수 또는 표시 시간이 너무 길어요. 사진 수나 장당 간격을 줄여 주세요.")
        }
        val frameBytes = width.toDouble() * height.toDouble() * 4.0
        val runtimeBudget = Runtime.getRuntime().maxMemory().toDouble() / 5.0
        if (!frameBytes.isFinite() || frameBytes > runtimeBudget) {
            throw UserVisibleException("선택한 해상도는 이 기기에서 MP4로 처리하기에 너무 커요. 해상도를 낮춰 주세요.")
        }
        val bitrate = (width.toDouble() * height * fps * 0.12).coerceIn(400_000.0, 8_000_000.0)
        val estimatedOutput = bitrate * frameCount.toDouble() / fps / 8.0
        val cacheFree = StatFs(context.cacheDir.absolutePath).availableBytes.toDouble()
        if (!estimatedOutput.isFinite() || estimatedOutput > cacheFree / 2.0) {
            throw UserVisibleException("MP4 예상 크기에 비해 저장 공간이 부족해요. 해상도나 표시 시간을 줄여 주세요.")
        }
    }

    private fun drawFitted(canvas: Canvas, bitmap: Bitmap, destination: RectF, fill: Boolean) {
        val scale = if (fill) max(destination.width() / bitmap.width, destination.height() / bitmap.height)
        else min(destination.width() / bitmap.width, destination.height() / bitmap.height)
        val width = bitmap.width * scale
        val height = bitmap.height * scale
        val target = RectF(
            destination.centerX() - width / 2f,
            destination.centerY() - height / 2f,
            destination.centerX() + width / 2f,
            destination.centerY() + height / 2f,
        )
        val save = canvas.save()
        canvas.clipRect(destination)
        canvas.drawBitmap(bitmap, null, target, Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG))
        canvas.restoreToCount(save)
    }

    private fun fittedBitmap(source: Bitmap, width: Int, height: Int, background: Int, fill: Boolean): Bitmap {
        val result = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(result)
        canvas.drawColor(background)
        drawFitted(canvas, source, RectF(0f, 0f, width.toFloat(), height.toFloat()), fill)
        return result
    }

    private fun flattenedCopy(source: Bitmap, background: Int): Bitmap {
        val copy = Bitmap.createBitmap(source.width, source.height, Bitmap.Config.ARGB_8888)
        Canvas(copy).apply {
            drawColor(background)
            drawBitmap(source, 0f, 0f, Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG))
        }
        return copy
    }

    private fun flattenForJpeg(source: Bitmap, background: Int): Bitmap = if (source.hasAlpha()) flattenedCopy(source, background) else source

    /**
     * ARGB_8888 reports an alpha channel even when every pixel is opaque, which made
     * flattenForJpeg() duplicate a full canvas before every collage save. Clearing the flag keeps
     * the encoded result identical and lets the encoder read the canvas in place. Devices that
     * reject the flag simply fall back to the copy.
     */
    private fun Bitmap.markOpaque() {
        if (isRecycled || !hasAlpha()) return
        try {
            setHasAlpha(false)
        } catch (_: RuntimeException) {
            // Keep the previous behaviour: flattenForJpeg() copies the canvas instead.
        }
    }

    /**
     * Keeps a collage canvas inside this device's heap. The canvas holds one ARGB pixel per
     * point while a photo and encoder buffers are alive next to it, so the full 4096px grid is
     * only used when the heap has room for it.
     */
    private fun canvasSizeWithinHeap(width: Int, height: Int): Pair<Int, Int> {
        val pixels = width.toLong() * height.toLong()
        val heapPixels = Runtime.getRuntime().maxMemory() / CANVAS_HEAP_DIVISOR / BYTES_PER_PIXEL
        if (pixels <= heapPixels.coerceAtLeast(MIN_CANVAS_PIXELS)) return width to height
        val budget = heapPixels.coerceAtLeast(MIN_CANVAS_PIXELS).toDouble()
        val scale = sqrt(budget / pixels.toDouble())
        val safeWidth = max(MIN_OUTPUT_SIDE, (width * scale).roundToInt())
        val safeHeight = max(MIN_OUTPUT_SIDE, (height * scale).roundToInt())
        DiagnosticLog.record(context, "collage/canvas_limited", "${width}x$height -> ${safeWidth}x$safeHeight")
        return safeWidth to safeHeight
    }

    private fun scaleBitmap(source: Bitmap, width: Int, height: Int): Bitmap {
        if (source.width == width && source.height == height) return source
        val scaled = Bitmap.createScaledBitmap(source, width, height, true)
        if (scaled !== source) source.recycleSafely()
        return scaled
    }

    private fun calculateInSampleSize(width: Int, height: Int, maxSide: Int): Int {
        var sample = 1
        var currentWidth = width
        var currentHeight = height
        while (max(currentWidth, currentHeight) > maxSide && sample < 32) {
            sample *= 2
            currentWidth /= 2
            currentHeight /= 2
        }
        return sample
    }

    private fun displayName(uri: Uri): String {
        if (uri.scheme == "file") return uri.path?.let { File(it).name } ?: "photo"
        resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
            val column = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            if (cursor.moveToFirst() && column >= 0) return cursor.getString(column)
        }
        return "photo"
    }

    private fun outputName(source: String, suffix: String, extension: String): String {
        val base = source.substringBeforeLast('.', source).replace(Regex("[^A-Za-z0-9가-힣._-]"), "_")
        return "${base}_${suffix}_${System.currentTimeMillis()}.$extension"
    }

    private fun Throwable.userMessage(): String = when (this) {
        is UserVisibleException -> message ?: "처리하지 못했어요."
        is SecurityException -> "사진 접근 권한이 만료됐어요. 다시 선택해 주세요."
        is OutOfMemoryError -> "사진이 너무 커서 처리하지 못했어요. 더 작은 해상도를 선택해 주세요."
        else -> "처리하지 못했어요."
    }

    private fun Bitmap.recycleSafely() {
        if (!isRecycled) recycle()
    }

    private companion object {
        const val MAX_STATIC_LONG_EDGE = 4096
        const val MIN_GIF_LONG_EDGE = 160
        const val MIN_OUTPUT_SIDE = 64
        const val MAX_TARGET_RESIZE_STEPS = 12
        const val DEFAULT_QUALITY = 92
        const val PROBE_QUALITY = 85
        const val QUALITY_SEARCH_STEPS = 4
        const val MIN_QUALITY = 12
        const val TARGET_SIZE_STEP = 0.84
        const val TARGET_SIZE_STEP_MIN = 0.2
        const val TARGET_SIZE_STEP_MAX = 0.95
        const val MAX_QUALITY = 96
        const val MAX_RETAINED_DETAILS = 40
        const val CANVAS_HEAP_DIVISOR = 6L
        const val BYTES_PER_PIXEL = 4L
        const val MIN_CANVAS_PIXELS = 1_000_000L
    }
}
