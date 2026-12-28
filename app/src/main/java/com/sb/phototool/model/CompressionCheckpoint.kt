package com.sb.phototool.model

import org.json.JSONArray
import org.json.JSONObject

/**
 * Resume point of a long compression job. WorkManager ends one execution after roughly ten
 * minutes, so the worker stores what is already finished here and continues from [nextIndex]
 * on its next run instead of dropping the remaining photos.
 */
data class CompressionCheckpoint(
    val nextIndex: Int = 0,
    val succeeded: Int = 0,
    val failed: Int = 0,
    val details: List<String> = emptyList(),
    val inputBytes: Long = 0,
    val outputBytes: Long = 0,
    val measuredFiles: Int = 0,
    val compressedOriginalUris: List<String> = emptyList(),
    val publishingUri: String? = null,
    val publishingHash: String? = null,
    val publishingInputBytes: Long = 0,
    val publishingOutputBytes: Long = 0,
) {
    fun encode(): String = JSONObject().apply {
        if (publishingUri != null) {
            put("publishingUri", publishingUri)
            put("publishingHash", publishingHash)
            put("publishingInputBytes", publishingInputBytes)
            put("publishingOutputBytes", publishingOutputBytes)
        }
        put("nextIndex", nextIndex)
        put("succeeded", succeeded)
        put("failed", failed)
        put("details", JSONArray(details))
        put("inputBytes", inputBytes)
        put("outputBytes", outputBytes)
        put("measuredFiles", measuredFiles)
        put("compressedOriginalUris", JSONArray(compressedOriginalUris))
    }.toString()

    companion object {
        fun decode(raw: String): CompressionCheckpoint {
            val root = JSONObject(raw)
            fun strings(key: String): List<String> {
                val array = root.optJSONArray(key) ?: return emptyList()
                return List(array.length()) { array.getString(it) }
            }
            return CompressionCheckpoint(
                publishingUri = root.optString("publishingUri").takeIf { it.isNotBlank() },
                publishingHash = root.optString("publishingHash").takeIf { it.isNotBlank() },
                publishingInputBytes = root.optLong("publishingInputBytes", 0),
                publishingOutputBytes = root.optLong("publishingOutputBytes", 0),
                nextIndex = root.optInt("nextIndex", 0),
                succeeded = root.optInt("succeeded", 0),
                failed = root.optInt("failed", 0),
                details = strings("details"),
                inputBytes = root.optLong("inputBytes", 0L),
                outputBytes = root.optLong("outputBytes", 0L),
                measuredFiles = root.optInt("measuredFiles", 0),
                compressedOriginalUris = strings("compressedOriginalUris"),
            )
        }
    }
}
