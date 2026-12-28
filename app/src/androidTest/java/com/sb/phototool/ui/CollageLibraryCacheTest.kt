package com.sb.phototool.ui

import android.content.ContextWrapper
import android.net.Uri
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.sb.phototool.data.CollageLibrary
import com.sb.phototool.data.JobStore
import com.sb.phototool.ui.collage.CollageEditorState
import java.io.File
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CollageLibraryCacheTest {
    @Test fun repeatedLoadsReuseFilesAndCleanupWaitsForQueuedExport() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val root = File(context.cacheDir, "library-test-${UUID.randomUUID()}")
        val isolated = object : ContextWrapper(context) {
            override fun getFilesDir() = File(root, "files").apply { mkdirs() }
            override fun getCacheDir() = File(root, "cache").apply { mkdirs() }
        }
        try {
            val library = CollageLibrary(isolated)
            val bytes = ByteArray(2048) { it.toByte() }
            val original = File(isolated.filesDir, "input.image").apply { writeBytes(bytes) }
            val job = CollageEditorState.create(listOf(Uri.fromFile(original).toString())).document
            val draft = library.save("한 번만 저장", job, false)
            val first = library.load(draft.id).copy(id = UUID.randomUUID().toString())
            val snapshot = File(requireNotNull(Uri.parse(first.tiles.single().uri).path))
            repeat(10) { assertEquals(first.tiles, library.load(draft.id).tiles) }
            assertEquals(1, isolated.cacheDir.listFiles()!!.size)
            assertEquals(1, snapshot.parentFile!!.listFiles()!!.size)
            assertTrue(snapshot.delete())
            library.load(draft.id)
            original.delete()
            library.delete(draft.id)
            val second = library.save("다시 저장", first, false)
            val jobs = JobStore(isolated)
            jobs.save(first)
            library.releaseOpenPhotos()
            assertArrayEquals(bytes, snapshot.readBytes())
            jobs.remove(first.id)
            library.releaseOpenPhotos()
            assertFalse(snapshot.exists())
            val reopened = library.load(second.id).tiles.single()
            assertArrayEquals(bytes, File(requireNotNull(Uri.parse(reopened.uri).path)).readBytes())
        } finally { root.deleteRecursively() }
    }
}
