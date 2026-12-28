package com.sb.phototool.ui

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.net.Uri
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.sb.phototool.media.SubjectMask
import com.sb.phototool.model.JobType
import com.sb.phototool.model.PhotoEditJob
import com.sb.phototool.ui.editor.PhotoEditScreen
import java.io.File
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PhotoEditScreenTest {
    @get:Rule val compose = createComposeRule()
    private val files = mutableListOf<File>()
    private var saved: PhotoEditJob? = null
    private fun photo(): Uri {
        val dir = InstrumentationRegistry.getInstrumentation().targetContext.cacheDir
        val file = File.createTempFile("brush-", ".jpg", dir).also(files::add)
        val bitmap = Bitmap.createBitmap(480, 320, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.drawColor(Color.WHITE)
        canvas.drawCircle(240f, 160f, 90f, Paint().apply { color = Color.RED })
        file.outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.JPEG, 95, it)) }
        bitmap.recycle()
        return Uri.fromFile(file)
    }

    private fun previewReady() = compose.waitUntil(20_000) {
        compose.onAllNodesWithTag("photo-edit-preview").fetchSemanticsNodes().isNotEmpty()
    }
    private fun saveReady() = compose.waitUntil(30_000) {
        compose.onAllNodes(hasTestTag("tool-save") and isEnabled()).fetchSemanticsNodes().isNotEmpty()
    }
    @After fun cleanup() { files.forEach { it.delete() } }

    @Test fun mosaicSupportsUndoRedoAndRestoration() {
        val photos = listOf(photo())
        val tester = StateRestorationTester(compose)
        tester.setContent { PhotoEditScreen(JobType.MOSAIC, photos, null, {}, {}, {}, { saved = it }) }
        previewReady()
        compose.onNodeWithTag("tool-save").assertIsNotEnabled()
        compose.onNodeWithTag("photo-edit-preview").performTouchInput { swipe(centerLeft, centerRight, 350) }
        saveReady()
        compose.onNodeWithText("실행 취소").performClick()
        compose.onNodeWithTag("tool-save").assertIsNotEnabled()
        compose.onNodeWithText("다시 실행").performClick()
        tester.emulateSavedInstanceStateRestore()
        saveReady()
        compose.onNodeWithTag("tool-save").performClick()
        assertTrue(SubjectMask.decode(saved!!.mask).hasSubject)
    }

    @Test fun watermarkAnchorsAndBothPhotoUrisReachExport() {
        val photos = listOf(photo(), photo())
        compose.setContent { PhotoEditScreen(JobType.WATERMARK, photos, null, {}, {}, {}, { saved = it }) }
        previewReady()
        compose.onNodeWithTag("tool-save").assertIsNotEnabled()
        compose.onNode(hasSetTextAction()).performTextInput("SB")
        compose.onNodeWithText("위치").performClick()
        compose.onNodeWithText("가운데").performScrollTo().performClick()
        compose.onNodeWithText("다음").performClick()
        saveReady()
        compose.onNodeWithTag("tool-save").performClick()
        assertEquals("SB", saved!!.text)
        assertEquals(4, saved!!.anchor)
        assertEquals(photos.map { it.toString() }, saved!!.uris)
    }

    @Test fun cutoutAllowsManualRetouchAndComparison() {
        val photos = listOf(photo())
        compose.setContent { PhotoEditScreen(JobType.CUTOUT, photos, null, {}, {}, {}, { saved = it }) }
        previewReady()
        saveReady()
        compose.onNodeWithText("남기기").performClick()
        compose.onNodeWithTag("photo-edit-preview").performTouchInput { click(percentOffset(.1f, .1f)) }
        compose.onNodeWithText("원본 보기").performClick()
        compose.onNodeWithTag("tool-save").assertIsNotEnabled()
        compose.onNodeWithText("편집 보기").performClick()
        compose.onNodeWithTag("tool-save").performClick()
        assertTrue(SubjectMask.decode(saved!!.mask).alpha[32 * 320 + 32] < 0)
    }
}
