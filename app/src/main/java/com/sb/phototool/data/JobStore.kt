package com.sb.phototool.data

import android.content.Context
import android.util.AtomicFile
import com.sb.phototool.model.CompressionCheckpoint
import com.sb.phototool.model.JobCodec
import com.sb.phototool.model.JobSpec
import java.io.File
import java.io.FileNotFoundException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Only active work lives here. Serialize cancellation with publication checkpoints. */
class JobStore(context: Context) {
    private val directory = File(context.filesDir, "active-jobs").apply { mkdirs() }

    private fun record(id: String, progress: Boolean = false): AtomicFile {
        require(isValidId(id))
        return AtomicFile(File(directory, if (progress) "$id.progress.json" else "$id.json"))
    }

    private fun AtomicFile.commit(text: String) {
        val stream = startWrite()
        try {
            stream.write(text.toByteArray(Charsets.UTF_8))
            finishWrite(stream)
        } catch (failure: Throwable) {
            failWrite(stream)
            throw failure
        }
    }

    private fun AtomicFile.readText(): String? = try {
        readFully().toString(Charsets.UTF_8)
    } catch (_: FileNotFoundException) { null }

    suspend fun save(job: JobSpec) = withContext(Dispatchers.IO) {
        synchronized(lock) { record(job.id).commit(JobCodec.encode(job)) }
    }

    suspend fun load(id: String): JobSpec? = withContext(Dispatchers.IO) {
        synchronized(lock) { record(id).readText()?.let(JobCodec::decode) }
    }

    // Called on the processor's IO dispatcher immediately before making a photo visible.
    internal fun commitCheckpoint(id: String, checkpoint: CompressionCheckpoint) = synchronized(lock) {
        if (!record(id).baseFile.exists()) throw CancellationException("작업이 취소됐어요.")
        record(id, true).commit(checkpoint.encode())
    }

    suspend fun loadCheckpoint(jobId: String): CompressionCheckpoint? = withContext(Dispatchers.IO) {
        synchronized(lock) { record(jobId, true).readText()?.let(CompressionCheckpoint::decode) }
    }

    suspend fun remove(id: String) = withContext(Dispatchers.IO) {
        synchronized(lock) {
            record(id).delete()
            record(id, true).delete()
        }
    }

    internal companion object {
        private val lock = Any()
        private val validId = Regex("[a-zA-Z0-9_-]{1,128}")
        fun isValidId(id: String) = id.matches(validId)
    }
}
