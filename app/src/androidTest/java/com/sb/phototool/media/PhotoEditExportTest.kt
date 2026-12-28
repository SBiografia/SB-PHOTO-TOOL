package com.sb.phototool.media

import android.graphics.*
import android.media.MediaExtractor
import android.net.Uri
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.sb.phototool.data.JobStore
import com.sb.phototool.model.*
import com.sb.phototool.model.ImageFormat
import java.io.File
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PhotoEditExportTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val files = mutableListOf<File>()
    private val outputs = mutableSetOf<Uri>()
    private val processor get() = MediaProcessor(context)
    private val id get() = UUID.randomUUID().toString()

    private fun photo(background: Int = Color.BLACK, bars: Boolean = false): File {
        val bitmap = Bitmap.createBitmap(400, 240, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.drawColor(background)
        val paint = Paint().apply { color = Color.WHITE }
        if (bars) for (x in 0 until 400 step 4) canvas.drawRect(x.toFloat(), 0f, x + 2f, 240f, paint)
        val file = File.createTempFile("edit-", ".jpg", context.cacheDir)
        file.outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.JPEG, 100, it)) }
        bitmap.recycle()
        files.add(file)
        return file
    }

    private fun File.url() = Uri.fromFile(this).toString()
    private suspend fun export(job: JobSpec): List<Uri> {
        val decoded = JobCodec.decode(JobCodec.encode(job))
        assertEquals(job, decoded)
        val result = processor.execute(decoded) { _, _, _ -> }
        val saved = result.outputs.map { Uri.parse(it.uri) }
        outputs.addAll(saved)
        assertEquals(result.userMessage, 0, result.failed)
        return saved
    }
    private fun read(uri: Uri): Bitmap = context.contentResolver.openInputStream(uri)!!.use { BitmapFactory.decodeStream(it)!! }

    @After fun cleanup() {
        outputs.forEach { context.contentResolver.delete(it, null, null) }
        files.forEach { it.delete() }
    }

    @Test fun maskOnlyChangesPaintedAreaAndCutoutKeepsTransparency() = runBlocking {
        val source = photo(bars = true)
        val bytes = source.readBytes()
        val point = BrushPoint(.5f, .5f)
        val mask = SubjectMask.empty().stroke(point, point, .28f, 400f / 240, true)
        val job = PhotoEditJob(id, JobType.MOSAIC, listOf(source.url()), mask.encoded, blocks = 12)
        val mosaic = read(export(job).single())
        fun contrast(x: Int) = (0 until 12).map { Color.red(mosaic.getPixel(it + x, 120)) }.let { it.max() - it.min() }
        assertTrue("Outside must retain stripes", contrast(20) > 175)
        assertTrue("Inside must be pixelated", contrast(202) < 30)
        mosaic.recycle()
        val cutout = read(export(job.copy(type = JobType.CUTOUT)).single())
        assertEquals(0, Color.alpha(cutout.getPixel(10, 10)))
        assertEquals(255, Color.alpha(cutout.getPixel(200, 120)))
        cutout.recycle()
        assertArrayEquals(bytes, source.readBytes())
    }

    @Test fun highResMosaicPreservesBlockPitchWithoutDoubleScaling() = runBlocking {
        // 1600x1200 image with 20 alternating red/blue vertical columns (80px each).
        // With blocks = 15, min(1600, 1200) / 15 = 80px per block (20 blocks across width),
        // so painting across the full width must keep multiple distinct color transitions instead of
        // smearing into 1-2 giant blocks from software-canvas shader double scaling.
        val width = 1600
        val height = 1200
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        val paint = Paint()
        for (i in 0 until 20) {
            paint.color = if (i % 2 == 0) Color.RED else Color.BLUE
            canvas.drawRect(i * 80f, 0f, (i + 1) * 80f, height.toFloat(), paint)
        }
        val mask = SubjectMask.empty().stroke(BrushPoint(.05f, .5f), BrushPoint(.95f, .5f), .2f, width.toFloat() / height, true)
        val mosaic = mosaicSample(bitmap, blocks = 15)
        val job = PhotoEditJob(id, JobType.MOSAIC, listOf("file:///hi.jpg"), mask.encoded, blocks = 15)
        try {
            drawPhotoEdit(Canvas(bitmap), width.toFloat(), height.toFloat(), job, MaskTexture(false).update(mask), mosaic, null)
            var transitions = 0
            var prevRed = Color.red(bitmap.getPixel(120, height / 2)) > Color.blue(bitmap.getPixel(120, height / 2))
            for (x in 160 until width - 120 step 40) {
                val pixel = bitmap.getPixel(x, height / 2)
                val isRed = Color.red(pixel) > Color.blue(pixel)
                if (isRed != prevRed) {
                    transitions++
                    prevRed = isRed
                }
            }
            assertTrue("Expected fine mosaic blocks across painted width, got only $transitions transitions", transitions >= 10)
        } finally {
            mosaic.recycle()
            bitmap.recycle()
        }
    }

    @Test fun automaticMaskRunsOfflineAndKeepsCentralSubject() = runBlocking {
        val bitmap = Bitmap.createBitmap(400, 400, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.drawColor(Color.WHITE)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.RED }
        canvas.drawCircle(200f, 214f, 108f, paint)
        paint.color = Color.rgb(20, 100, 30)
        canvas.drawOval(190f, 64f, 254f, 114f, paint)
        val mask = SubjectSegmenter.detect(context, bitmap)
        assertTrue(mask.hasSubject)
        assertTrue(mask.alpha[160 * 320 + 160] < 0)
        assertEquals(0, mask.alpha.first().toInt())
        bitmap.recycle()
    }

    @Test fun existingTransparencyIsNotAppliedTwice() = runBlocking {
        val bitmap = Bitmap.createBitmap(320, 320, Bitmap.Config.ARGB_8888)
        Canvas(bitmap).drawRect(64f, 64f, 256f, 256f, Paint().apply { color = 0x80ff0000.toInt() })
        val mask = SubjectSegmenter.detect(context, bitmap)
        val texture = MaskTexture(true)
        val job = PhotoEditJob(id, JobType.CUTOUT, listOf("file:///sample.png"), mask.encoded)
        drawPhotoEdit(Canvas(bitmap), 320f, 320f, job, texture.update(mask), null, null)
        assertEquals(128, Color.alpha(bitmap.getPixel(160, 160)))
        assertEquals(0, Color.alpha(bitmap.getPixel(0, 0)))
        bitmap.recycle()
    }

    @Test fun textAndLogoApplyToEverySourceInOrder() = runBlocking {
        val inputs = listOf(photo(), photo(Color.BLUE))
        val job = PhotoEditJob(id, JobType.WATERMARK, inputs.map { it.url() }, text = "SB", anchor = 4, opacity = 1f)
        val text = export(job)
        assertEquals(2, text.size)
        text.forEach {
            val picture = read(it)
            assertTrue((140..260).any { x -> (85..155).any { y -> Color.red(picture.getPixel(x, y)) > 200 } })
            picture.recycle()
        }
        val marked = export(job.copy(text = "", logo = photo(Color.RED).url(), anchor = 0))
        assertEquals(2, marked.size)
        marked.forEachIndexed { i, uri ->
            val picture = read(uri)
            assertTrue(Color.red(picture.getPixel(25, 25)) > 230)
            assertTrue(kotlin.math.abs((if (i == 0) 0 else 255) - Color.blue(picture.getPixel(390, 230))) <= 5)
            picture.recycle()
        }
    }

    @Test fun mp4IsFinalizedWithAllEightFrames() = runBlocking {
        val job = GifJob(id, listOf(photo(Color.BLUE).url(), photo(Color.RED).url()), GifOutputFormat.MP4, 12, 720, 0, 300, Color.BLACK)
        val uri = export(job).single()
        val reader = MediaExtractor()
        try {
            reader.setDataSource(context, uri, null)
            assertEquals(1, reader.trackCount)
            reader.selectTrack(0)
            var samples = 0
            while (reader.sampleTime >= 0 && samples < 20) { samples++; reader.advance() }
            assertEquals(8, samples)
        } finally { reader.release() }
    }

    @Test fun interruptedPublishReconcilesWithoutSecondCopyOrArchivingOriginal() = runBlocking {
        val source = photo()
        val job = CompressJob(id, listOf(source.url()), ImageFormat.JPEG, ResizeMode.NONE, 100, 0, 0, ConflictPolicy.MAX_SIZE_FIRST, true)
        val store = JobStore(context)
        store.save(job)
        try {
            val snapshots = mutableListOf<CompressionCheckpoint>()
            val first = processor.execute(job, checkpoint = { record ->
                snapshots.add(record)
                record.publishingUri?.let { outputs += Uri.parse(it) }
                store.commitCheckpoint(job.id, record)
            }) { _, _, _ -> }
            assertEquals(first.userMessage, 1, first.succeeded)
            assertEquals(1, store.loadCheckpoint(job.id)!!.nextIndex)
            val inFlight = snapshots.first { it.publishingUri != null }
            store.commitCheckpoint(job.id, inFlight)
            val restored = store.loadCheckpoint(job.id)!!
            assertEquals(inFlight, restored)
            val second = processor.execute(job, resume = restored, checkpoint = {
                it.publishingUri?.let { saved -> outputs += Uri.parse(saved) }
                assertNull("Re-published a completed file", it.publishingUri)
            }) { _, _, _ -> }
            assertEquals(1, second.succeeded)
            assertEquals(first.outputBytes, second.outputBytes)
            assertTrue(second.compressedOriginalUris.isEmpty())
            assertTrue(source.exists())
        } finally { store.remove(job.id) }
    }
}
