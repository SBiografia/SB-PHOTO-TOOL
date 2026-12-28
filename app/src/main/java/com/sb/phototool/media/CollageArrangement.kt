package com.sb.phototool.media

import com.sb.phototool.model.CollageJob
import com.sb.phototool.model.CollageMode
import com.sb.phototool.model.TileTransform
import java.util.UUID
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt
import kotlin.random.Random

internal const val DIAGONAL_LAYOUT = "diagonal"
internal const val FILM_LAYOUT = "film"

private fun Float.safeRatio() = takeIf { it.isFinite() && it > 0f }?.coerceIn(.1f, 10f) ?: 1f

/** Reserve the minimum cell side before distributing the rest among extreme panoramas. */
private fun intervals(weights: List<Float>, minimum: Float = .026f): List<Pair<Float, Float>> {
    val total = weights.sum()
    val floor = if (weights.min() / total < minimum) minimum else 0f
    var end = 0f
    return weights.mapIndexed { index, weight ->
        val start = end
        end = if (index == weights.lastIndex) 1f else start + floor + (1f - weights.size * floor) * weight / total
        start to end
    }
}

/** Fraction of an image visible with a centered cover crop, averaged over all photos. */
internal fun visibleFraction(cells: List<NormalizedCell>, aspects: List<Float>, canvas: Float): Float =
    cells.indices.sumOf { i ->
        val cell = cells[i]
        val ratio = canvas.safeRatio() * (cell.right - cell.left) / (cell.bottom - cell.top) / aspects[i].safeRatio()
        min(ratio, 1f / ratio).toDouble()
    }.toFloat() / cells.size

/** Find line breaks for each possible row count. Source order stays intact. */
private fun justifiedRows(aspects: List<Float>, canvas: Float): List<NormalizedCell> {
    val n = aspects.size
    val prefix = aspects.runningFold(0f, Float::plus)
    var best = emptyList<NormalizedCell>()
    var score = -1f
    for (count in 1..n) {
        val target = prefix.last() / count
        val costs = Array(count + 1) { FloatArray(n + 1) { Float.POSITIVE_INFINITY } }
        val breaks = Array(count + 1) { IntArray(n + 1) }
        costs[0][0] = 0f
        for (line in 1..count) for (end in line..n) {
            for (start in line - 1 until end) {
                val d = prefix[end] - prefix[start] - target
                val cost = costs[line - 1][start] + d * d
                if (cost < costs[line][end]) {
                    costs[line][end] = cost
                    breaks[line][end] = start
                }
            }
        }
        var end = n
        val rows = (count downTo 1).map { line ->
            val start = breaks[line][end]
            aspects.subList(start, end).also { end = start }
        }.reversed()
        val heights = intervals(rows.map { 1f / it.sum() })
        val cells = rows.flatMapIndexed { row, items ->
            val (top, bottom) = heights[row]
            intervals(items).map { (left, right) -> NormalizedCell(left, top, right, bottom) }
        }
        val visible = visibleFraction(cells, aspects, canvas)
        if (visible > score) { score = visible; best = cells }
    }
    return best
}

/** Place each successive photo in the shortest column, then fit entire columns to the canvas. */
private fun masonry(aspects: List<Float>, canvas: Float): List<NormalizedCell> {
    val count = sqrt(aspects.size * canvas / aspects.average()).roundToInt().coerceIn(2, aspects.size)
    val columns = List(count) { mutableListOf<Int>() }
    val heights = FloatArray(count)
    aspects.forEachIndexed { index, ratio ->
        val column = columns.indices.minBy { heights[it] }
        columns[column].add(index)
        heights[column] += 1f / ratio
    }
    val widths = intervals(heights.map { 1f / it })
    val cells = arrayOfNulls<NormalizedCell>(aspects.size)
    columns.forEachIndexed { column, items ->
        val (left, right) = widths[column]
        val spans = intervals(items.map { 1f / aspects[it] })
        items.forEachIndexed { i, index ->
            val (top, bottom) = spans[i]
            cells[index] = NormalizedCell(left, top, right, bottom)
        }
    }
    return cells.map { requireNotNull(it) }
}

internal fun adaptiveLayouts(sourceAspects: List<Float>, canvasAspect: Float): List<CollageLayout> {
    if (sourceAspects.size !in 2..MAX_COLLAGE_PHOTOS) return emptyList()
    val aspects = sourceAspects.map { it.safeRatio() }
    val canvas = canvasAspect.safeRatio()
    val rows = CollageLayout("justified", "비율 맞춤", justifiedRows(aspects, canvas))
    val columns = CollageLayout("masonry", "메이슨리", masonry(aspects, canvas))
    val suggested = (collageLayouts(aspects.size) + rows + columns)
        .filterNot { it.id == DIAGONAL_LAYOUT || it.id == FILM_LAYOUT }
        .maxBy { visibleFraction(it.cells, aspects, canvas) }
    return listOf(CollageLayout("suggested", "잘림 최소", suggested.cells), rows, columns)
}

internal fun heroCells(count: Int, index: Int, canvas: Float): List<NormalizedCell> {
    if (count !in 2..MAX_COLLAGE_PHOTOS || index !in 0 until count) return emptyList()
    val side = count - 1
    val columns = sqrt(side * .4f).roundToInt().coerceAtLeast(1)
    val other = (0 until columns).flatMap { column ->
        val rows = side / columns + if (column < side % columns) 1 else 0
        List(rows) { row ->
            NormalizedCell(.6f + .4f * column / columns, row.toFloat() / rows,
                if (column + 1 == columns) 1f else .6f + .4f * (column + 1) / columns, (row + 1f) / rows)
        }
    }.toMutableList()
    other.add(index, NormalizedCell(0f, 0f, .6f, 1f))
    return if (canvas >= 1f) other else other.map { NormalizedCell(it.top, it.left, it.bottom, it.right) }
}

internal fun shuffleCollage(job: CollageJob, aspect: Float, random: Random = Random.Default): CollageJob {
    val indices = job.tiles.indices.filter { !job.tiles[it].locked && job.tiles[it].uri.isNotBlank() }
    if (indices.size < 2) return job
    val sources = indices.shuffled(random).let { if (it == indices) it.drop(1) + it.first() else it }
    val tiles = job.tiles.toMutableList()
    val moved = mutableSetOf<Int>()
    indices.forEachIndexed { i, destination ->
        if (destination != sources[i]) {
            tiles[destination] = photoContent(tiles[destination], job.tiles[sources[i]])
            moved += destination
        }
    }
    return resetPhotoDatePositions(job.copy(tiles = tiles), aspect, moved)
}

internal fun CollageJob.canEditGrid() = mode == CollageMode.LAYOUT && !placementLocked &&
    layoutId != DIAGONAL_LAYOUT && layoutId != FILM_LAYOUT

internal fun splitCollageCell(job: CollageJob, index: Int, sideBySide: Boolean, aspect: Float): CollageJob {
    if (!job.canEditGrid() || job.tiles.size >= MAX_COLLAGE_PHOTOS || job.tiles.getOrNull(index)?.locked != false) return job
    val cells = resolvedCollageCells(job.tiles.size, job.layoutId, job.customCells).toMutableList()
    val c = cells[index]
    val mid = if (sideBySide) (c.left + c.right) / 2 else (c.top + c.bottom) / 2
    cells[index] = if (sideBySide) c.copy(right = mid) else c.copy(bottom = mid)
    cells.add(if (sideBySide) c.copy(left = mid) else c.copy(top = mid))
    if (!validCollageCells(cells, cells.size)) return job
    val blank = TileTransform("", elementId = "photo-" + UUID.randomUUID())
    return resetPhotoDatePositions(job.copy(tiles = job.tiles + blank, layoutId = "custom", customCells = cells), aspect, setOf(index))
}

private fun mergeable(a: NormalizedCell, b: NormalizedCell): Boolean {
    fun same(x: Float, y: Float) = abs(x - y) < .00001f
    return (same(a.top, b.top) && same(a.bottom, b.bottom) && (same(a.left, b.right) || same(a.right, b.left))) ||
        (same(a.left, b.left) && same(a.right, b.right) && (same(a.top, b.bottom) || same(a.bottom, b.top)))
}

internal fun mergeCandidates(job: CollageJob, index: Int): List<Int> {
    if (!job.canEditGrid() || job.tiles.getOrNull(index)?.locked != false) return emptyList()
    val cells = resolvedCollageCells(job.tiles.size, job.layoutId, job.customCells)
    return cells.indices.filter { other ->
        other != index && !job.tiles[other].locked &&
            (job.tiles[other].uri.isBlank() || job.tiles[index].uri.isBlank()) && mergeable(cells[index], cells[other])
    }
}

/** One side must be empty. Merging can never discard a photo or its edits. */
internal fun mergeCollageCells(job: CollageJob, index: Int, other: Int, aspect: Float): CollageJob {
    if (other !in mergeCandidates(job, index)) return job
    val keep = if (job.tiles[other].uri.isBlank()) index else other
    val remove = if (keep == index) other else index
    val cells = resolvedCollageCells(job.tiles.size, job.layoutId, job.customCells).toMutableList()
    val a = cells[keep]
    val b = cells[remove]
    cells[keep] = NormalizedCell(minOf(a.left, b.left), minOf(a.top, b.top), maxOf(a.right, b.right), maxOf(a.bottom, b.bottom))
    cells.removeAt(remove)
    if (!validCollageCells(cells, cells.size)) return job
    val remaining = job.tiles.toMutableList().apply { removeAt(remove) }
    val newIndex = if (keep > remove) keep - 1 else keep
    return resetPhotoDatePositions(job.copy(tiles = remaining, layoutId = "custom", customCells = cells), aspect, setOf(newIndex))
}
