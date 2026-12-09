package com.sb.phototool.model

import com.sb.phototool.media.NormalizedCell
import org.json.JSONArray
import org.json.JSONObject

internal object CollageDesignCodec {
    private fun NormalizedCell.json() = JSONArray(listOf(left, top, right, bottom))
    private fun JSONObject.frame() = getJSONArray("frame").let { NormalizedCell(it.getDouble(0).toFloat(), it.getDouble(1).toFloat(), it.getDouble(2).toFloat(), it.getDouble(3).toFloat()) }
    private inline fun <reified T : Enum<T>> JSONObject.enum(key: String, default: T): T = enumValues<T>().firstOrNull { it.name == optString(key) } ?: default
    private fun JSONObject.number(key: String, default: Float) = optDouble(key, default.toDouble()).toFloat().takeIf { it.isFinite() } ?: default

    private fun CollageText.json() = JSONObject().apply {
        put("id", id); put("text", text); put("frame", frame.json()); put("rotation", rotation.toDouble())
        put("layer", layer); put("color", color); put("font", font.name); put("size", size.toDouble())
        put("alignment", alignment.name); put("outline", outline.toDouble()); put("outlineColor", outlineColor); put("shadow", shadow)
        put("bold", bold); put("italic", italic); put("underline", underline); put("strikeThrough", strikeThrough)
        put("letterSpacing", letterSpacing.toDouble()); put("lineSpacing", lineSpacing.toDouble())
    }

    private fun JSONObject.collageText() = CollageText(
        optString("id", "text"), optString("text", ""), frame(), number("rotation", 0f), optInt("layer", 100),
        optInt("color", 0xFF262626.toInt()), enum("font", CollageFont.SANS), number("size", .055f),
        enum("alignment", TextAlignment.CENTER), number("outline", 0f), optInt("outlineColor", -1), optBoolean("shadow", false),
        optBoolean("bold"), optBoolean("italic"), optBoolean("underline"), optBoolean("strikeThrough"),
        number("letterSpacing", 0f).coerceIn(-.05f, .3f), number("lineSpacing", 1f).coerceIn(.7f, 2f))

    private fun JSONObject.photoDateText(): PhotoDateText? {
        val dateTime = optString("dateTime").takeIf { it.isNotBlank() } ?: return null
        val pattern = optString("pattern").takeIf { it.isNotBlank() } ?: return null
        val text = optJSONObject("text")?.let { runCatching { it.collageText() }.getOrNull() } ?: return null
        return PhotoDateText(dateTime, pattern, text)
    }

    fun encode(job: CollageJob) = JSONObject().apply {
        put("version", 2)
        put("photoEdits", JSONArray().apply { job.tiles.forEach { p -> put(JSONObject().apply {
            put("locked", p.locked); put("fitInside", p.fitInside)
            put("brightness", p.adjustments.brightness.toDouble()); put("contrast", p.adjustments.contrast.toDouble())
            put("saturation", p.adjustments.saturation.toDouble()); put("filter", p.adjustments.filter.name); put("intensity", p.adjustments.intensity.toDouble())
            p.dateText?.let { date -> put("dateText", JSONObject().apply {
                put("dateTime", date.dateTime); put("pattern", date.pattern); put("text", date.text.json())
            }) }
        }) } })
        put("templateId", job.templateId ?: JSONObject.NULL)
        put("placementLocked", job.placementLocked)
        put("snapping", job.snapping)
        put("background", JSONObject().apply {
            put("kind", job.background.kind.name); put("secondaryColor", job.background.secondaryColor)
            put("angle", job.background.angle.toDouble()); put("pattern", job.background.pattern.name)
            put("uri", job.background.uri); put("blur", job.background.blur.toDouble())
        })
        put("texts", JSONArray().apply { job.texts.forEach { t -> put(t.json()) } })
        put("decorations", JSONArray().apply { job.decorations.forEach { d -> put(JSONObject().apply {
            put("id", d.id); put("kind", d.kind.name); put("frame", d.frame.json()); put("rotation", d.rotation.toDouble())
            put("layer", d.layer); put("color", d.color); put("opacity", d.opacity.toDouble())
        }) } })
    }

    fun decode(job: CollageJob, json: JSONObject?): CollageJob {
        if (json == null) return job
        val bg = json.optJSONObject("background") ?: JSONObject()
        val ts = json.optJSONArray("texts") ?: JSONArray()
        val ds = json.optJSONArray("decorations") ?: JSONArray()
        return job.copy(
            tiles = job.tiles.mapIndexed { i, p -> json.optJSONArray("photoEdits")?.optJSONObject(i)?.let { edit ->
                p.copy(locked = edit.optBoolean("locked", false), fitInside = edit.optBoolean("fitInside", false),
                    adjustments = PhotoAdjustments(edit.number("brightness", 0f).coerceIn(-1f, 1f), edit.number("contrast", 1f).coerceIn(.5f, 1.5f),
                        edit.number("saturation", 1f).coerceIn(0f, 2f), edit.enum("filter", PhotoFilter.NONE), edit.number("intensity", 1f).coerceIn(0f, 1f)),
                    dateText = edit.optJSONObject("dateText")?.photoDateText())
            } ?: p },
            templateId = if (json.isNull("templateId")) null else json.optString("templateId").takeIf { it.isNotBlank() },
            placementLocked = json.optBoolean("placementLocked", false), snapping = json.optBoolean("snapping", true),
            background = CollageBackground(bg.enum("kind", BackgroundKind.SOLID), bg.optInt("secondaryColor", 0xFFE4D7C4.toInt()),
                bg.number("angle", 90f), bg.enum("pattern", BackgroundPattern.PAPER), bg.optString("uri", ""), bg.number("blur", .5f)),
            texts = List(ts.length()) { index -> ts.getJSONObject(index).collageText() },
            decorations = List(ds.length()) { index -> ds.getJSONObject(index).let { d -> CollageDecoration(
                d.getString("id"), d.enum("kind", DecorationKind.TAPE), d.frame(), d.number("rotation", 0f), d.optInt("layer", 50),
                d.optInt("color", 0xFFD5BB91.toInt()), d.number("opacity", 1f)) } },
        )
    }
}
