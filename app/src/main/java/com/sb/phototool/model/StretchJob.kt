package com.sb.phototool.model

import org.json.JSONArray
import org.json.JSONObject

data class StretchJob(
    override val id: String,
    val uri: String,
    val mask: String,
    val effect: StretchEffect,
) : JobSpec {
    override val type = JobType.STRETCH
}

enum class StretchStyle(val label: String) {
    CLASSIC("기본"), MELT("멜트"), FALL("폭포"), GLITCH("글리치"), NEON("네온"),
}

// Offsets from the start of the gesture, in fractions of the oriented photo's width and height.
data class StretchPoint(val x: Float, val y: Float)

data class StretchEffect(
    val path: List<StretchPoint> = listOf(StretchPoint(0f, -.65f)),
    val curved: Boolean = false,
    val bothWays: Boolean = false,
    val style: StretchStyle = StretchStyle.CLASSIC,
    val opacity: Float = 1f,
    val depth: Float = .18f,
    val width: Float = 1f,
) {
    init {
        require(path.size in 1..MAX_POINTS && path.all { it.x in -2f..2f && it.y in -2f..2f })
        require(opacity in 0f..1f && depth in 0f..1f && width in .2f..1f)
    }

    val hasTrail: Boolean get() = if (curved) path.any { it.x != 0f || it.y != 0f }
        else path.last().let { it.x != 0f || it.y != 0f }

    internal fun toJson() = JSONObject()
        .put("path", JSONArray().apply { path.forEach { put(JSONArray(listOf(it.x, it.y))) } })
        .put("curved", curved).put("bothWays", bothWays).put("style", style.name)
        .put("opacity", opacity.toDouble()).put("depth", depth.toDouble())
        .put("width", width.toDouble())

    companion object {
        const val MAX_POINTS = 192

        internal fun fromJson(json: JSONObject) = StretchEffect(
            path = json.getJSONArray("path").let { points ->
                require(points.length() in 1..MAX_POINTS)
                List(points.length()) { index ->
                    val pair = points.getJSONArray(index)
                    StretchPoint(pair.getDouble(0).toFloat(), pair.getDouble(1).toFloat())
                }
            },
            curved = json.getBoolean("curved"),
            bothWays = json.getBoolean("bothWays"),
            style = StretchStyle.valueOf(json.getString("style")),
            opacity = json.getDouble("opacity").toFloat(),
            depth = json.getDouble("depth").toFloat(),
            width = json.optDouble("width", 1.0).toFloat(),
        )
    }
}
