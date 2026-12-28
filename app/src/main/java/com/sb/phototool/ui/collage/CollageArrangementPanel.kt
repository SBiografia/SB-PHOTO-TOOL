package com.sb.phototool.ui.collage

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.sb.phototool.EditorPreviewState
import com.sb.phototool.media.*
import com.sb.phototool.model.CollageJob
import com.sb.phototool.model.CollageMode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@Composable
private fun ArrangementActions(content: @Composable RowScope.() -> Unit) {
    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp),
        content = content)
}

@Composable
internal fun CollageArrangementPanel(
    job: CollageJob, aspect: Float, previews: Map<String, EditorPreviewState>, initial: Int?,
    onChange: (CollageJob) -> Unit,
) {
    if (job.tiles.isEmpty()) {
        Text("사진 칸을 추가한 뒤 배치를 선택해 주세요.")
        return
    }
    val scope = rememberCoroutineScope()
    var focusRunning by remember { mutableStateOf(false) }
    var note by remember { mutableStateOf<String?>(null) }
    var manual by rememberSaveable { mutableStateOf(initial != null || job.tiles.size == 1) }
    var slot by rememberSaveable { mutableIntStateOf(initial ?: 0) }
    val active = slot.coerceIn(job.tiles.indices)
    val photos = job.tiles.mapNotNull { tile ->
        (previews[tile.uri] as? EditorPreviewState.Ready)?.bitmap?.let { tile.uri to it }
    }.toMap()
    val ratios = photos.mapValues { (_, bitmap) -> bitmap.width.toFloat() / bitmap.height }
    val grid = remember(job, aspect, ratios) { changeCollageMode(job, CollageMode.LAYOUT, aspect, ratios) }
    val tileRatios = grid.tiles.map { tile ->
        val ratio = ratios[tile.uri] ?: 1f
        if (tile.quarterTurns.mod(2) == 0) ratio else 1f / ratio
    }
    val adaptive = remember(tileRatios, aspect) { adaptiveLayouts(tileRatios, aspect) }
    val catalog = collageLayouts(job.tiles.size)
    val editable = !job.placementLocked && job.tiles.none { it.locked }
    val ready = job.tiles.all { it.uri.isBlank() || it.uri in photos }

    fun update(next: CollageJob) {
        note = null
        onChange(next)
    }
    fun applyLayout(layout: CollageLayout, generated: Boolean = false) {
        if (!editable || focusRunning) return
        val changed = grid.copy(layoutId = layout.id, customCells = if (generated) layout.cells else emptyList(), templateId = null)
        update(resetPhotoDatePositions(changed, aspect))
    }

    ArrangementActions {
        FilterChip(!manual, { manual = false; note = null }, label = { Text("자동 배치") },
            enabled = !focusRunning, modifier = Modifier.testTag("collage-automatic"))
        FilterChip(manual, { manual = true; note = null }, label = { Text("칸 편집") },
            enabled = !focusRunning, modifier = Modifier.testTag("collage-manual"))
    }
    when {
        job.placementLocked -> Text("배치 편집을 켜면 레이아웃을 바꿀 수 있어요.", fontSize = 13.sp)
        !editable -> Text("잠근 사진의 위치를 유지하고 있어요. 전체 배치를 바꾸려면 잠금을 해제하세요.", fontSize = 13.sp)
        !manual -> Text("사진 비율에 맞추거나 아래 그림을 눌러 비교하세요.", fontSize = 13.sp)
        else -> Unit
    }
    if (!manual) {
        if (adaptive.isNotEmpty()) ArrangementActions {
            adaptive.forEach { layout ->
                FilterChip(selected = job.mode == CollageMode.LAYOUT && job.layoutId == layout.id && job.customCells == layout.cells,
                    onClick = { applyLayout(layout, true) }, enabled = editable && ready && !focusRunning,
                    label = { Text(layout.label) }, modifier = Modifier.testTag("collage-adaptive-" + layout.id))
            }
            catalog.filter { it.id == DIAGONAL_LAYOUT || it.id == FILM_LAYOUT }.forEach { layout ->
                FilterChip(selected = job.mode == CollageMode.LAYOUT && job.layoutId == layout.id,
                    onClick = { applyLayout(layout) }, enabled = editable && !focusRunning, label = { Text(layout.label) },
                    modifier = Modifier.testTag("collage-style-" + layout.id))
            }
        }
        Box(Modifier.fillMaxWidth().height(138.dp)) {
            LayoutPanel(job, editable && !focusRunning) { applyLayout(it) }
        }
        ArrangementActions {
            TextButton(onClick = { update(shuffleCollage(job, aspect)) },
                enabled = !focusRunning && job.tiles.count { it.uri.isNotBlank() && !it.locked } >= 2,
                modifier = Modifier.testTag("collage-shuffle")) { Text("사진 섞기") }
            TextButton(onClick = {
                focusRunning = true
                note = null
                scope.launch {
                    try {
                        val (next, count) = focusCollageFaces(job, aspect, photos)
                        if (count > 0) onChange(next)
                        note = if (count == 0) "얼굴을 찾지 못해 현재 위치를 유지했어요." else "${count}장의 얼굴을 중심으로 맞췄어요."
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        note = "얼굴을 인식할 수 없어 현재 위치를 유지했어요."
                    } catch (_: LinkageError) {
                        note = "이 기기에서는 얼굴 인식을 사용할 수 없어요."
                    } finally {
                        focusRunning = false
                    }
                }
            }, enabled = !focusRunning && ready && job.mode == CollageMode.LAYOUT &&
                job.tiles.any { !it.locked && it.uri.isNotBlank() && !it.fitInside },
                modifier = Modifier.testTag("collage-face-focus")) { Text(if (focusRunning) "얼굴 찾는 중…" else "얼굴 중심 맞춤") }
        }
        note?.let { Text(it, fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant) }
        return
    }
    note?.let { Text(it, fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant) }
    Text("편집할 칸 · ${active + 1}번", style = MaterialTheme.typography.titleSmall)
    ArrangementActions {
        job.tiles.forEachIndexed { index, tile ->
            val picked = active == index
            val label = "${index + 1}번 " + if (tile.uri.isBlank()) "빈칸" else "사진"
            val shape = RoundedCornerShape(8.dp)
            Box(Modifier.size(52.dp).clip(shape).background(MaterialTheme.colorScheme.surfaceVariant)
                .clickable { slot = index; note = null }
                .semantics { contentDescription = label; selected = picked }
                .testTag("collage-slot-" + index)
                .then(if (picked) Modifier.border(3.dp, EditorAccent, shape) else Modifier)) {
                photos[tile.uri]?.let { Image(it.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop) }
                Text((index + 1).toString(), Modifier.align(Alignment.BottomStart).background(Color.Black.copy(alpha = .6f))
                    .padding(horizontal = 5.dp), color = Color.White, fontSize = 11.sp)
            }
        }
    }
    val canSplit = job.canEditGrid() && !job.tiles[active].locked && job.tiles.size < MAX_COLLAGE_PHOTOS
    val candidates = mergeCandidates(job, active)
    ArrangementActions {
        TextButton(onClick = { applyLayout(CollageLayout("hero-picked", "대표 사진", heroCells(job.tiles.size, active, aspect)), true) },
            enabled = editable && !focusRunning && job.tiles.size > 1 && job.tiles[active].uri.isNotBlank(),
            modifier = Modifier.testTag("collage-hero")) { Text("대표 사진") }
        listOf(true, false).forEach { horizontal ->
            TextButton(onClick = {
                val next = splitCollageCell(job, active, horizontal, aspect)
                if (next == job) note = "칸이 너무 작아요. 먼저 경계를 넓혀 주세요."
                else update(next)
            }, enabled = canSplit && !focusRunning,
                modifier = Modifier.testTag(if (horizontal) "collage-split-x" else "collage-split-y")) {
                Text(if (horizontal) "좌우 분할" else "상하 분할")
            }
        }
    }
    if (candidates.isNotEmpty()) ArrangementActions {
        candidates.forEach { other ->
            OutlinedButton(onClick = {
                val merged = mergeCollageCells(job, active, other, aspect)
                if (merged != job) {
                    val kept = if (job.tiles[other].uri.isBlank()) active else other
                    val removed = if (kept == active) other else active
                    slot = if (removed < kept) kept - 1 else kept
                    update(merged)
                }
            }, enabled = !focusRunning, modifier = Modifier.testTag("collage-merge-" + other)) { Text("${other + 1}번 칸과 합치기") }
        }
    } else Text(if (job.canEditGrid()) "분할하면 빈칸이 생겨요. 변이 맞닿은 빈칸과 합칠 수 있어요."
        else "일반 레이아웃에서 칸을 나누거나 합칠 수 있어요.", fontSize = 12.sp,
        color = MaterialTheme.colorScheme.onSurfaceVariant)
}
