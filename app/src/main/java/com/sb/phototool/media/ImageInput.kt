package com.sb.phototool.media

import java.io.File
import java.io.InputStream

/** Each stage reads from the start. A source is consumed by one stage at a time. */
internal class ImageInput(private val size: Long, val inputStream: () -> InputStream) {
    constructor(file: File) : this(file.length(), { file.inputStream() })

    fun length() = size
}
