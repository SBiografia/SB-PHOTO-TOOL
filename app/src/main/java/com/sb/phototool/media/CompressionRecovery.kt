package com.sb.phototool.media

import android.content.Context
import android.net.Uri
import android.provider.MediaStore
import com.sb.phototool.model.CompressionCheckpoint
import java.security.MessageDigest
import java.util.Base64

/** Reconcile the narrow interval between MediaStore publication and the next atomic checkpoint. */
internal fun recoverPublished(context: Context, record: CompressionCheckpoint): Boolean {
    val uri = Uri.parse(requireNotNull(record.publishingUri))
    val collection = MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
    require(uri == android.content.ContentUris.withAppendedId(collection, android.content.ContentUris.parseId(uri)))
    val resolver = context.contentResolver
    val fields = arrayOf(MediaStore.MediaColumns.IS_PENDING, MediaStore.MediaColumns.RELATIVE_PATH,
        MediaStore.MediaColumns.OWNER_PACKAGE_NAME)
    val cursor = resolver.query(uri, fields, null, null, null)
        ?: throw UserVisibleException("이전 압축본의 저장 상태를 확인할 수 없어요.")
    val pending = cursor.use {
        if (!it.moveToFirst()) return false
        check(it.getString(1)?.startsWith("Pictures/SB PHOTO TOOL/Compress/") == true &&
            it.getString(2) == context.packageName) { "이전 압축본의 저장 위치를 확인할 수 없어요." }
        it.getInt(0) == 1
    }
    val digest = MessageDigest.getInstance("SHA-256")
    val input = resolver.openInputStream(uri) ?: throw UserVisibleException("이전 압축본을 읽을 수 없어요.")
    input.use {
        val buffer = ByteArray(65536)
        while (true) {
            val count = it.read(buffer)
            if (count < 0) break
            digest.update(buffer, 0, count)
        }
    }
    check(digest.digest().contentEquals(Base64.getDecoder().decode(requireNotNull(record.publishingHash)))) {
        "중단된 작업의 압축본이 변경되어 중복 저장을 중지했어요. 원본을 확인해 주세요."
    }
    if (pending) {
        // This app's verified but still private row can be safely replaced on retry.
        check(resolver.delete(uri, "is_pending = 1", null) == 1)
        return false
    }
    return true
}
