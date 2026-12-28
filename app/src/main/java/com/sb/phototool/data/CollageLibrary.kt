package com.sb.phototool.data

import android.content.Context
import android.net.Uri
import android.system.ErrnoException
import android.system.Os
import com.sb.phototool.media.collageTemplateWithoutPhotos
import com.sb.phototool.model.CollageJob
import com.sb.phototool.model.JobCodec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong

data class SavedCollage(val id: String, val name: String, val template: Boolean, val savedAt: Long)

/** Only explicit saves create entries. Draft photos are independent private copies. */
class CollageLibrary(private val context: Context) {
    private val root by lazy { File(context.filesDir, "collage-library").apply { mkdirs() } }
    private fun directory(id: String): File {
        require(id.matches(Regex("[0-9a-f-]{36}")))
        return File(root, id).also { require(it.canonicalFile.parentFile == root.canonicalFile) }
    }

    private fun linkPrivateFile(source: File, destination: File): Boolean = try {
        Os.link(source.path, destination.path)
        true
    } catch (_: ErrnoException) { false }

    private fun isOpenSnapshot(file: File): Boolean {
        val folder = file.parentFile ?: return false
        return file.name.matches(photoName) && folder.name.matches(openFolder) &&
            folder.parentFile == context.cacheDir.canonicalFile && file.isFile
    }
    fun list(): List<SavedCollage> = root.listFiles().orEmpty().filter { it.isDirectory && !it.name.startsWith(".") }.mapNotNull { folder ->
        runCatching { val j = JSONObject(File(folder, "entry.json").readText()); SavedCollage(folder.name, j.getString("name"), j.getBoolean("template"), j.getLong("savedAt")) }.getOrNull()
    }.sortedByDescending { it.savedAt }

    fun save(name: String, job: CollageJob, template: Boolean): SavedCollage = synchronized(openLock) {
        require(name.isNotBlank() && name.length <= 60)
        require(list().size < 30) { "보관함은 30개까지 저장할 수 있어요. 사용하지 않는 항목을 삭제해 주세요." }
        val entry = SavedCollage(UUID.randomUUID().toString(), name.trim(), template, System.currentTimeMillis())
        val destination = directory(entry.id)
        val staging = File(root, ".${entry.id}").apply { check(mkdir()) }
        try {
            val copies = mutableMapOf<String, String>()
            fun copyPhoto(uri: String): String {
                if (uri.isBlank()) return uri
                return copies.getOrPut(uri) {
                    val filename = "photo-${copies.size}.image"
                    val target = File(staging, filename)
                    val parsed = Uri.parse(uri)
                    val snapshot = if (parsed.scheme == "file") parsed.path?.let { File(it).canonicalFile } else null
                    if (snapshot == null || !isOpenSnapshot(snapshot) || !linkPrivateFile(snapshot, target)) {
                        context.contentResolver.openInputStream(parsed).use { input ->
                            requireNotNull(input) { "사진을 읽을 수 없어요. 사진 권한과 원본을 확인해 주세요." }
                            target.outputStream().use { output -> input.copyTo(output, 131072) }
                        }
                    }
                    Uri.fromFile(File(destination, filename)).toString()
                }
            }
            val document = if (template) collageTemplateWithoutPhotos(job) else job.copy(
                id = "draft", tiles = job.tiles.map { it.copy(uri = copyPhoto(it.uri)) },
                background = job.background.copy(uri = if (job.background.kind in listOf(com.sb.phototool.model.BackgroundKind.PHOTO, com.sb.phototool.model.BackgroundKind.BLUR)) copyPhoto(job.background.uri) else ""),
            )
            File(staging, "entry.json").writeText(JSONObject().put("name", entry.name).put("template", template)
                .put("savedAt", entry.savedAt).put("document", JobCodec.encode(document)).toString())
            check(staging.renameTo(destination)) { "보관함 저장을 마치지 못했어요." }
            entry
        } finally { if (staging.exists()) staging.deleteRecursively() }
    }
    fun load(id: String): CollageJob = synchronized(openLock) {
        val folder = directory(id).canonicalFile
        val job = JobCodec.decode(JSONObject(File(folder, "entry.json").readText()).getString("document")) as CollageJob
        val cache = File(context.cacheDir, "collage-open-$id")
        val retained = mutableMapOf<String, String>()
        fun retain(uri: String): String = if (uri.isBlank()) uri else retained.getOrPut(uri) {
            val source = File(requireNotNull(Uri.parse(uri).path)).canonicalFile
            require(source.parentFile == folder && source.name.matches(photoName) && source.isFile)
            require(cache.canonicalFile.parentFile == context.cacheDir.canonicalFile)
            check(cache.isDirectory || cache.mkdir())
            val target = File(cache, source.name)
            if (!target.isFile || target.length() != source.length()) {
                // A saved draft is immutable. A second directory entry keeps the bytes alive
                // even if the user deletes that draft while it is still being edited.
                if (!linkPrivateFile(source, target)) {
                    val pending = File.createTempFile("opening-", ".tmp", cache)
                    try {
                        source.copyTo(pending, overwrite = true, bufferSize = 131072)
                        check(pending.length() == source.length() && pending.renameTo(target))
                    } finally { pending.delete() }
                }
            }
            Uri.fromFile(target).toString()
        }
        val document = job.copy(tiles = job.tiles.map { it.copy(uri = retain(it.uri)) },
            background = job.background.copy(uri = retain(job.background.uri)))
        if (retained.isNotEmpty()) lastOpened[cache.name] = sequence.incrementAndGet()
        document
    }

    /** Called when discarding the editor, never while a submission is awaiting permission. */
    suspend fun releaseOpenPhotos() {
        val cutoff = sequence.get()
        withContext(Dispatchers.IO) {
            synchronized(openLock) {
                // Avoid racing a queued export, including a spec being written or recovered.
                val jobs = File(context.filesDir, "active-jobs")
                if (jobs.exists() && jobs.list()?.isEmpty() != true) return@synchronized
                val base = context.cacheDir.canonicalFile
                base.listFiles().orEmpty().forEach { folder ->
                    if (!folder.name.matches(openFolder) || !folder.isDirectory || folder.canonicalFile != folder) return@forEach
                    if ((lastOpened[folder.name] ?: 0L) <= cutoff && folder.deleteRecursively()) {
                        lastOpened.remove(folder.name)
                    }
                }
            }
        }
    }

    fun delete(id: String) = synchronized(openLock) {
        val file = directory(id)
        check(!file.exists() || file.deleteRecursively()) { "보관함 항목을 삭제하지 못했어요." }
    }

    private companion object {
        val openLock = Any()
        val sequence = AtomicLong()
        val lastOpened = mutableMapOf<String, Long>()
        val photoName = Regex("photo-[0-9]+[.]image")
        val openFolder = Regex("collage-open-[0-9a-f-]{36}")
    }
}
