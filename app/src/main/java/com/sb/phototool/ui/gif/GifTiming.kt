package com.sb.phototool.ui.gif

import com.sb.phototool.model.GifOutputFormat
import com.sb.phototool.model.mp4FramesPerPhoto
import java.util.Locale

internal const val MP4_EDITOR_FPS = 12

internal data class AnimationTiming(val frames: Int, val durationMs: Long, val intervalMs: Long)

internal fun animationTiming(photos: Int, delayMs: Int, format: GifOutputFormat): AnimationTiming {
    if (format == GifOutputFormat.GIF) return AnimationTiming(photos, photos * delayMs.toLong(), delayMs.toLong())
    val perPhoto = mp4FramesPerPhoto(delayMs, MP4_EDITOR_FPS)
    val frames = photos * perPhoto
    // Round once for the whole video, so rounding individual intervals does not accumulate.
    fun millis(count: Int) = (count * 1000L + MP4_EDITOR_FPS / 2) / MP4_EDITOR_FPS
    return AnimationTiming(frames, millis(frames), millis(perPhoto))
}

fun gifTime(ms: Long): String = String.format(Locale.US, "%.2f초", ms / 1000.0)

fun <T> movedFrame(frames: List<T>, from: Int, to: Int): List<T> =
    if (from !in frames.indices || to !in frames.indices) frames else frames.toMutableList().apply { add(to, removeAt(from)) }
