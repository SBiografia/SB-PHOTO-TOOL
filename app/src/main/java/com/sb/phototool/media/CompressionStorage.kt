package com.sb.phototool.media

import android.Manifest
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import android.system.Os
import android.system.OsConstants
import androidx.core.content.ContextCompat
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import java.io.Closeable
import java.io.File
import java.nio.file.Files
import java.nio.file.Paths
import java.nio.file.attribute.FileTime
import java.security.DigestInputStream
import java.security.MessageDigest
import java.time.Instant
import java.util.UUID
import kotlin.coroutines.resume

internal class CompressionSource(
    val file: ImageInput,
    val name: String,
    val metadata: ImageMetadata,
    val modified: FileTime?,
    val dateTaken: Long?,
    val warnings: List<String>,
    private val descriptor: ParcelFileDescriptor?,
    private val temporaryCopy: File?,
    private val originalSize: Long,
) : Closeable {
    fun verifyUnchanged() {
        if (descriptor == null) return
        val stat = Os.fstat(descriptor.fileDescriptor)
        check(stat.st_size == originalSize && stat.modifiedTime() == modified) {
            "처리 도중 원본 사진이 변경됐어요. 사진을 다시 선택해 주세요."
        }
    }

    override fun close() {
        try { descriptor?.close() } finally { temporaryCopy?.delete() }
    }
}

private fun android.system.StructStat.modifiedTime(): FileTime =
    FileTime.from(Instant.ofEpochSecond(st_mtim.tv_sec, st_mtim.tv_nsec))

internal data class CompressionPublication(val uri: Uri, val warnings: List<String>)

/** Only this publisher applies source timestamps; collage/split/GIF keep their own policies. */
internal class CompressionStorage(private val context: Context) {
    private val resolver = context.contentResolver

    fun stage(source: Uri, name: String, keepMetadata: Boolean): CompressionSource {
        val warnings = mutableListOf<String>()
        val media = if (source.authority == MediaStore.AUTHORITY) source else if (source.scheme == "content") {
            try { MediaStore.getMediaUri(context, source) } catch (_: Exception) { null }
        } else null
        val readable = if (keepMetadata && media != null) {
            if (ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_MEDIA_LOCATION) != PackageManager.PERMISSION_GRANTED) {
                throw UserVisibleException("GPS를 포함한 원본 촬영 정보를 읽으려면 위치 메타데이터 권한을 허용해 주세요.")
            }
            MediaStore.setRequireOriginal(media)
        } else {
            if (keepMetadata && source.scheme != "file") {
                throw UserVisibleException("이 공급자는 원본 메타데이터 접근을 확인할 수 없어요. 사진 선택에서 원본을 다시 선택해 주세요.")
            }
            source
        }
        val sourceDate = media?.takeIf { keepMetadata }?.let {
            try { queryLong(it, MediaStore.MediaColumns.DATE_TAKEN)?.takeIf { value -> value > 0 } }
            catch (_: Exception) { warnings += "원본 미디어 DB 촬영일을 읽지 못했어요."; null }
        }
        val descriptor = resolver.openFileDescriptor(readable, "r")
            ?: throw UserVisibleException("원본 사진을 열 수 없어요.")
        var temporaryCopy: File? = null
        try {
            val stat = try { Os.fstat(descriptor.fileDescriptor).takeIf { OsConstants.S_ISREG(it.st_mode) } }
                catch (_: Exception) { null }
            val modified = stat?.modifiedTime()
            // Read only through the original permission grant, including providers that redact GPS.
            // A dup shares its offset. Each consumer closes its stream before the next rewind.
            val borrow = stat != null && stat.st_size > 0 && try {
                Os.lseek(descriptor.fileDescriptor, 0, OsConstants.SEEK_SET) == 0L
            } catch (_: Exception) { false }
            val file = if (borrow) {
                ImageInput(requireNotNull(stat).st_size) {
                    Os.lseek(descriptor.fileDescriptor, 0, OsConstants.SEEK_SET)
                    ParcelFileDescriptor.AutoCloseInputStream(ParcelFileDescriptor.dup(descriptor.fileDescriptor))
                }
            } else {
                val copy = File.createTempFile("compression_source_", ".tmp", context.cacheDir)
                temporaryCopy = copy
                ParcelFileDescriptor.AutoCloseInputStream(descriptor).use { input ->
                    copy.outputStream().use { output -> input.copyTo(output, 64 * 1024) }
                }
                ImageInput(copy)
            }
            val metadata = metadataOperation { ImageMetadata.read(file) }
            if (modified == null) warnings += "원본의 실제 파일 수정일을 확인하지 못해 수정일을 보존할 수 없어요."
            val taken = if (keepMetadata) sourceDate ?: metadataOperation { metadata.captureTimeMillis() } else null
            if (keepMetadata && taken == null && metadata.originalDate != null) {
                warnings += "EXIF 촬영일의 시간대가 없거나 유효하지 않아 미디어 DB 촬영일을 확정할 수 없어요."
            }
            return CompressionSource(file, name, metadata, modified, taken, warnings,
                descriptor.takeIf { borrow }, temporaryCopy, stat?.st_size ?: 0L).also { it.verifyUnchanged() }
        } catch (failure: Throwable) {
            try { descriptor.close() } finally { temporaryCopy?.delete() }
            throw failure
        }
    }

    suspend fun publish(
        file: ImageInput,
        source: CompressionSource,
        keepMetadata: Boolean,
        beforePublish: (Uri, ByteArray) -> Unit = { _, _ -> },
    ): CompressionPublication {
        val warnings = source.warnings.toMutableList()
        val mime = when (source.metadata.format) { "jpeg" -> "image/jpeg"; "png" -> "image/png"; else -> "image/webp" }
        validateName(source.name, source.metadata.format)
        val collection = MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        fun insert(path: String): Uri = resolver.insert(collection, ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, source.name)
            put(MediaStore.MediaColumns.MIME_TYPE, mime)
            put(MediaStore.MediaColumns.RELATIVE_PATH, path)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
            if (keepMetadata) source.dateTaken?.let { put(MediaStore.MediaColumns.DATE_TAKEN, it) }
        }) ?: throw UserVisibleException("압축본 저장 위치를 만들지 못했어요.")

        var uri = insert("Pictures/SB PHOTO TOOL/Compress/")
        try {
            // Pending rows can keep the requested display name while the allocated path is already uniquified.
            var row = publicationRow(uri)
            fun matchesName(): Boolean = row.name == source.name &&
                row.path?.let {
                    File(it).name.replace(Regex("^\\.pending-\\d+-"), "") == source.name
                } == true
            fun targetExists(): Boolean {
                val path = row.path ?: return true
                if (File(File(path).parentFile, source.name).exists()) return true
                val relative = row.relativePath ?: return true
                return resolver.query(collection, arrayOf(MediaStore.MediaColumns._ID),
                    "${MediaStore.MediaColumns.RELATIVE_PATH} = ? AND ${MediaStore.MediaColumns.DISPLAY_NAME} = ? AND ${MediaStore.MediaColumns._ID} != ?",
                    arrayOf(relative, source.name, android.content.ContentUris.parseId(uri).toString()), null)?.use { it.moveToFirst() } ?: true
            }
            if (!matchesName() || targetExists()) {
                check(resolver.delete(uri, null, null) == 1)
                uri = insert("Pictures/SB PHOTO TOOL/Compress/${UUID.randomUUID()}/")
                row = publicationRow(uri)
            }
            check(matchesName()) { "원본 파일명 그대로 저장할 수 없어요." }
            val copyDigest = MessageDigest.getInstance("SHA-256")
            resolver.openOutputStream(uri, "w")?.use { output ->
                DigestInputStream(file.inputStream(), copyDigest).use { it.copyTo(output, 64 * 1024) }
            } ?: throw UserVisibleException("압축본을 기록하지 못했어요.")
            val hash = copyDigest.digest()
            check(resolver.openInputStream(uri)?.use(::digest)?.contentEquals(hash) == true) { "최종 파일 내용 검증에 실패했어요." }
            val modified = source.modified
            if (modified != null) setModified(uri, modified)
            source.verifyUnchanged()
            beforePublish(uri, hash.copyOf())
            check(resolver.update(uri, ContentValues().apply {
                put(MediaStore.MediaColumns.IS_PENDING, 0)
                if (keepMetadata) source.dateTaken?.let { put(MediaStore.MediaColumns.DATE_TAKEN, it) }
            }, null, null) == 1) { "압축본 공개를 완료하지 못했어요." }

            val path = queryString(uri, MediaStore.MediaColumns.DATA)
            val scanned = if (path != null) scan(path, mime) else false
            if (!scanned) warnings += "미디어 정보 갱신 완료를 확인하지 못했어요. 갤러리 촬영일을 확인해 주세요."
            var modifiedMatches = modified != null && modifiedTime(uri) == modified
            if (modified != null && !modifiedMatches) {
                modifiedMatches = setModified(uri, modified) && scan(path, mime) && modifiedTime(uri) == modified
                if (!modifiedMatches) {
                    warnings += "미디어 갱신 후 실제 파일 수정일이 원본과 달라졌어요."
                }
            }
            row = publicationRow(uri)
            if (keepMetadata && source.dateTaken != null && row.dateTaken != source.dateTaken) {
                // Some providers permit app-owned date updates; never claim success without reading back.
                try { resolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.DATE_TAKEN, source.dateTaken) }, null, null) }
                catch (_: Exception) { }
                row = publicationRow(uri)
                if (row.dateTaken != source.dateTaken) warnings += "Android 미디어 DB 촬영일을 원본과 같게 유지하지 못했어요."
            }
            if (modified != null && modifiedMatches && row.dateModified != modified.toMillis() / 1000) {
                warnings += "실제 수정일은 보존했지만 미디어 DB 수정일 갱신을 확인하지 못했어요."
            }
            check(row.name == source.name) { "저장 중 파일명이 변경됐어요: ${row.name} (원본 ${source.name})" }
            check(resolver.openInputStream(uri)?.use(::digest)?.contentEquals(hash) == true) { "미디어 갱신 후 파일 내용이 변경됐어요." }
            return CompressionPublication(uri, warnings.distinct())
        } catch (failure: Throwable) {
            try { resolver.delete(uri, null, null) } catch (_: Exception) { }
            if (failure is kotlinx.coroutines.CancellationException) throw failure
            throw UserVisibleException("압축본 저장·메타데이터 검증 실패: ${failure.message ?: "원인을 확인하지 못했어요."}")
        }
    }

    private suspend fun scan(path: String?, mime: String): Boolean {
        if (path == null) return false
        return withTimeoutOrNull(15_000) {
            suspendCancellableCoroutine { continuation ->
                MediaScannerConnection.scanFile(context, arrayOf(path), arrayOf(mime)) { _, result ->
                    if (continuation.isActive) continuation.resume(result != null)
                }
            }
        } ?: false
    }

    private fun modifiedTime(uri: Uri): FileTime? = try {
        resolver.openFileDescriptor(uri, "r")?.use {
            Os.fstat(it.fileDescriptor).modifiedTime()
        }
    } catch (_: Exception) { null }

    private fun setModified(uri: Uri, time: FileTime): Boolean {
        try {
            resolver.openFileDescriptor(uri, "rw")?.use {
                Files.setLastModifiedTime(Paths.get("/proc/self/fd/${it.fd}"), time)
            }
            if (modifiedTime(uri) == time) return true
        } catch (_: Exception) { }
        try {
            val path = queryString(uri, MediaStore.MediaColumns.DATA) ?: return false
            Files.setLastModifiedTime(Paths.get(path), time)
            return modifiedTime(uri) == time
        } catch (_: Exception) { return false }
    }

    private fun queryLong(uri: Uri, column: String): Long? = resolver.query(uri, arrayOf(column), null, null, null)?.use {
        if (it.moveToFirst() && !it.isNull(0)) it.getLong(0) else null
    }

    private fun queryString(uri: Uri, column: String): String? = resolver.query(uri, arrayOf(column), null, null, null)?.use {
        if (it.moveToFirst() && !it.isNull(0)) it.getString(0) else null
    }

    private data class PublicationRow(
        val name: String?,
        val path: String?,
        val relativePath: String?,
        val dateTaken: Long?,
        val dateModified: Long?,
    )

    private fun publicationRow(uri: Uri): PublicationRow {
        val columns = arrayOf(MediaStore.MediaColumns.DISPLAY_NAME, MediaStore.MediaColumns.DATA,
            MediaStore.MediaColumns.RELATIVE_PATH, MediaStore.MediaColumns.DATE_TAKEN, MediaStore.MediaColumns.DATE_MODIFIED)
        return resolver.query(uri, columns, null, null, null)?.use { cursor ->
            if (!cursor.moveToFirst()) return@use null
            PublicationRow(cursor.getString(0), cursor.getString(1), cursor.getString(2),
                if (cursor.isNull(3)) null else cursor.getLong(3), if (cursor.isNull(4)) null else cursor.getLong(4))
        } ?: throw UserVisibleException("압축본의 저장 정보를 확인하지 못했어요.")
    }

    companion object {
        fun validateName(name: String, format: String) {
            val extension = name.substringAfterLast('.', "").lowercase(java.util.Locale.ROOT)
            check(name.isNotBlank() && name.none { it in "/\\\u0000" } && when (format) {
                "jpeg" -> extension in setOf("jpg", "jpeg")
                "png" -> extension == "png"
                "webp" -> extension == "webp"
                else -> false
            }) { "원본 파일 확장자와 실제 형식이 달라 이름을 그대로 사용할 수 없어요." }
        }

        fun <T> metadataOperation(block: () -> T): T = try { block() }
        catch (failure: Exception) { throw UserVisibleException("메타데이터 보존 실패: ${failure.message ?: "정보를 읽거나 기록하지 못했어요."}") }

        private fun digest(input: java.io.InputStream): ByteArray {
            val digest = MessageDigest.getInstance("SHA-256")
            val buffer = ByteArray(64 * 1024)
            while (true) { val count = input.read(buffer); if (count < 0) break; digest.update(buffer, 0, count) }
            return digest.digest()
        }
    }
}
