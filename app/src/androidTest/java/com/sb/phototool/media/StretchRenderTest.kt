package com.sb.phototool.media

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.net.Uri
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.sb.phototool.model.*
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class StretchRenderTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private fun source(): Bitmap {
        val bitmap = Bitmap.createBitmap(320, 320, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.drawColor(Color.WHITE)
        val paint = Paint()
        paint.color = Color.RED
        canvas.drawRect(110f, 110f, 160f, 210f, paint)
        paint.color = Color.BLUE
        canvas.drawRect(160f, 110f, 210f, 210f, paint)
        paint.color = Color.BLACK
        canvas.drawCircle(160f, 160f, 14f, paint)
        return bitmap
    }
    private val mask = SubjectMask(ByteArray(320 * 320) {
        if (it / 320 in 110..209 && it % 320 in 110..209) -1 else 0
    })

    @Test fun stretchKeepsSoftAlphaWhileCutoutProtectsExistingTransparency() = runBlocking {
        val photo = Bitmap.createBitmap(320, 320, Bitmap.Config.ARGB_8888)
        try {
            photo.setPixel(160, 160, 0x80ff0000.toInt())
            val stretch = SubjectSegmenter.detect(context, photo, useSourceAlpha = true)
            val cutout = SubjectSegmenter.detect(context, photo)
            assertEquals(128, stretch.alpha[160 * 320 + 160].toInt() and 255)
            assertEquals(255, cutout.alpha[160 * 320 + 160].toInt() and 255)
            assertEquals(0, stretch.alpha.first().toInt())
        } finally { photo.recycle() }
    }

    @Test fun offlineModelSeparatesForegroundFromBackground() = runBlocking {
        val photo = source()
        val detected = SubjectSegmenter.detect(context, photo)
        assertTrue(detected.alpha[160 * 320 + 160] < 0)
        assertFalse(detected.alpha[20 * 320 + 20] < 0)
    }

    @Test fun drawsOnlyBehindSubject_andHonorsDirectionLengthAndOpacity() {
        val input = source()
        val settings = StretchEffect(path = listOf(StretchPoint(0f, -.25f)))
        val straight = renderStretch(input, mask, settings)
        assertEquals(Color.RED, straight.getPixel(125, 60))
        assertEquals(Color.BLUE, straight.getPixel(184, 60))
        assertEquals(Color.WHITE, straight.getPixel(125, 20))
        assertEquals(Color.BLACK, straight.getPixel(160, 160))
        assertEquals(Color.WHITE, straight.getPixel(125, 250))
        val narrow = renderStretch(input, mask, settings.copy(width = .35f))
        assertEquals(Color.WHITE, narrow.getPixel(125, 40))
        assertEquals(Color.BLUE, narrow.getPixel(170, 40))
        val both = renderStretch(input, mask, settings.copy(bothWays = true, opacity = .5f))
        assertTrue(Color.blue(both.getPixel(125, 250)) in 120..135)
        assertEquals(Color.WHITE, both.getPixel(70, 250))
        val diagonal = renderStretch(input, mask, settings.copy(path = listOf(StretchPoint(.4f, -.4f))))
        assertNotEquals(Color.WHITE, diagonal.getPixel(259, 55))
        assertEquals(Color.WHITE, diagonal.getPixel(115, 50))
        assertEquals(Color.WHITE, input.getPixel(125, 60))
    }

    @Test fun curvedTrailTurnsAndExportsToANewShareableJpeg() = runBlocking {
        val photo = source()
        val effect = StretchEffect(listOf(StretchPoint(0f, -.18f), StretchPoint(.1f, -.25f), StretchPoint(.48f, -.25f)), curved = true)
        val preview = renderStretch(photo, mask, effect)
        assertNotEquals(Color.WHITE, preview.getPixel(280, 45))
        assertEquals(Color.BLACK, preview.getPixel(160, 160))
        val sourceFile = File.createTempFile("stretch-qa-", ".png", context.cacheDir)
        try {
            sourceFile.outputStream().use { photo.compress(Bitmap.CompressFormat.PNG, 100, it) }
            val original = sourceFile.readBytes()
            val job = StretchJob("stretch-export", Uri.fromFile(sourceFile).toString(), mask.encoded, effect)
            val summary = MediaProcessor(context).execute(JobCodec.decode(JobCodec.encode(job))) { _, _, _ -> }
            val output = summary.outputs.single()
            val uri = Uri.parse(output.uri)
            try {
                assertEquals("image/jpeg", output.mimeType)
                val saved = context.contentResolver.openInputStream(uri)!!.use { BitmapFactory.decodeStream(it)!! }
                assertEquals(photo.width, saved.width)
                assertEquals(photo.height, saved.height)
                assertTrue(Color.green(saved.getPixel(280, 45)) < 40)
                assertArrayEquals(original, sourceFile.readBytes())
            } finally { context.contentResolver.delete(uri, null, null) }
        } finally { sourceFile.delete() }
    }
}
