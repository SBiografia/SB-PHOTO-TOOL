package com.sb.phototool.model

internal data class BrushPoint(val x: Float, val y: Float)

data class PhotoEditJob(
    override val id: String,
    override val type: JobType,
    val uris: List<String>,
    val mask: String = "",
    val blocks: Int = 32,
    val text: String = "",
    val logo: String = "",
    val anchor: Int = 8,
    val size: Float = .28f,
    val opacity: Float = .75f,
    val color: Int = -1,
) : JobSpec {
    init {
        require(type == JobType.MOSAIC || type == JobType.CUTOUT || type == JobType.WATERMARK)
        require(uris.size in 1..(if (type == JobType.WATERMARK) 100 else 1) && uris.none(String::isBlank))
        require(anchor in 0..8 && size in 0.05f..0.9f && opacity in .05f..1f && blocks in 6..128)
        require(text.length <= 100 && mask.length <= 150000)
    }
}
