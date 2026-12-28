package com.sb.phototool.data

import android.content.ClipData
import android.content.Intent
import android.net.Uri
import org.json.JSONArray
import org.json.JSONObject

/**
 * A published MediaStore file a finished edit, collage or animation job produced, with the type needed to
 * open it. Compression and split results are saved to the gallery only and never become a [SavedFile].
 */
data class SavedFile(val uri: String, val mimeType: String = "*/*")

internal fun savedFilesToArray(files: List<SavedFile>): JSONArray = JSONArray().apply {
    files.forEach { file -> put(JSONObject().put("uri", file.uri).put("mimeType", file.mimeType)) }
}

internal fun savedFilesFromArray(array: JSONArray?): List<SavedFile> {
    if (array == null) return emptyList()
    return List(array.length()) { index ->
        val item = array.getJSONObject(index)
        SavedFile(item.getString("uri"), item.optString("mimeType", "*/*"))
    }
}

/** Intents that hand saved files to a viewer or to the share sheet. */
object SavedOutputIntents {
    fun view(file: SavedFile): Intent = Intent(Intent.ACTION_VIEW)
        .setDataAndType(Uri.parse(file.uri), file.mimeType)
        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)

    fun share(files: List<SavedFile>): Intent? {
        val distinct = files.filter { it.uri.isNotBlank() }.distinctBy { it.uri }
        if (distinct.isEmpty()) return null
        val mimeType = distinct.map { it.mimeType }.distinct().singleOrNull() ?: "*/*"
        val intent = if (distinct.size == 1) {
            Intent(Intent.ACTION_SEND).apply {
                type = mimeType
                putExtra(Intent.EXTRA_STREAM, Uri.parse(distinct.single().uri))
            }
        } else {
            Intent(Intent.ACTION_SEND_MULTIPLE).apply {
                type = mimeType
                putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(distinct.map { Uri.parse(it.uri) }))
            }
        }
        intent.clipData = clip(distinct)
        return intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }

    private fun clip(files: List<SavedFile>): ClipData =
        ClipData.newRawUri(null, Uri.parse(files.first().uri)).apply {
            files.drop(1).forEach { file -> addItem(ClipData.Item(Uri.parse(file.uri))) }
        }
}
