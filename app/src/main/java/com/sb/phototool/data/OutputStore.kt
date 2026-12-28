package com.sb.phototool.data

import android.content.Context
import android.util.AtomicFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import java.io.File

/**
 * Keeps the published files of the most recent finished photo edit, collage and animation jobs so the home screen
 * can offer "보기 / 공유" without relying on WorkManager output data size limits. Compression and
 * split results are not stored here. Only MediaStore locations are kept, never file contents.
 */
class OutputStore(context: Context) {
    private val directory = File(context.filesDir, "saved-outputs").apply { mkdirs() }

    suspend fun save(jobId: String, files: List<SavedFile>) = withContext(Dispatchers.IO) {
        require(JobStore.isValidId(jobId))
        lock.withLock {
            val target = File(directory, "$jobId.json")
            if (files.isEmpty()) {
                target.delete()
                return@withLock
            }
            val file = AtomicFile(target)
            val output = file.startWrite()
            try {
                output.write(savedFilesToArray(files).toString().toByteArray(Charsets.UTF_8))
                file.finishWrite(output)
            } catch (failure: Throwable) {
                file.failWrite(output)
                throw failure
            }
            prune()
        }
    }

    suspend fun load(jobId: String): List<SavedFile> = withContext(Dispatchers.IO) {
        if (!JobStore.isValidId(jobId)) return@withContext emptyList()
        lock.withLock {
            val raw = runCatching {
                AtomicFile(File(directory, "$jobId.json")).readFully().toString(Charsets.UTF_8)
            }.getOrNull() ?: return@withLock emptyList()
            savedFilesFromArray(runCatching { JSONArray(raw) }.getOrNull())
        }
    }

    /** Only the last few jobs are offered on the home screen. */
    private fun prune() {
        val files = directory.listFiles()?.sortedByDescending { it.lastModified() } ?: return
        files.drop(MAX_ENTRIES).forEach { it.delete() }
    }

    private companion object {
        val lock = Mutex()

        /** Only the last few shareable jobs are offered on the home screen. */
        const val MAX_ENTRIES = 10
    }
}
