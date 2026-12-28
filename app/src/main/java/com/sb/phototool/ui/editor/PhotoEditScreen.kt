package com.sb.phototool.ui.editor

import android.graphics.Bitmap
import android.graphics.RectF
import android.net.Uri
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.sb.phototool.EditorPreviewState
import com.sb.phototool.media.*
import com.sb.phototool.model.BrushPoint
import com.sb.phototool.model.JobType
import com.sb.phototool.model.PhotoEditJob
import java.util.UUID
import kotlin.math.roundToInt
import kotlinx.coroutines.CancellationException

private val maskSaver = Saver<SubjectMask, String>({ it.encoded }, { SubjectMask.decode(it) })

@Composable
internal fun PhotoEditScreen(
    type: JobType, uris: List<Uri>, logo: Uri?, onPick: () -> Unit, onPickLogo: () -> Unit,
    onBack: () -> Unit, onSubmit: (PhotoEditJob) -> Unit,
) {
    val cutout = type == JobType.CUTOUT
    val watermark = type == JobType.WATERMARK
    val title = if (cutout) "배경 제거" else if (watermark) "일괄 워터마크" else "모자이크"
    ToolEditor(title, onBack, onPick, if (uris.isEmpty()) "사진 선택" else "다시 선택") {
        if (uris.isEmpty()) {
            EmptyEditor(when (type) {
                JobType.CUTOUT -> "배경을 지울 사진을 선택해 주세요."
                JobType.WATERMARK -> "워터마크를 넣을 사진을 최대 100장 선택하세요."
                else -> "모자이크를 칠할 사진을 선택해 주세요."
            }, onPick, Modifier.fillMaxWidth().weight(1f))
            return@ToolEditor
        }
        var index by rememberSaveable(uris) { mutableIntStateOf(0) }
        val uri = uris[index.coerceIn(uris.indices)]
        val context = LocalContext.current
        val state = key(uri) { rememberPhoto(uri, "edit", maxEdge = 1280) }
        val photo = (state as? EditorPreviewState.Ready)?.bitmap
        var mask by rememberSaveable(uri, stateSaver = maskSaver) { mutableStateOf(SubjectMask.empty()) }
        var analyzed by rememberSaveable(uri) { mutableStateOf(false) }
        var detecting by remember(uri) { mutableStateOf(false) }
        var problem by rememberSaveable(uri) { mutableStateOf<String?>(null) }
        var retry by remember(uri) { mutableIntStateOf(0) }
        val undo = remember(uri) { mutableStateListOf<SubjectMask>() }
        val redo = remember(uri) { mutableStateListOf<SubjectMask>() }
        fun beginStroke() {
            if (undo.size >= 20) undo.removeAt(0)
            undo.add(mask)
            redo.clear()
        }
        var restore by rememberSaveable(uri) { mutableStateOf(false) }
        var original by rememberSaveable(uri) { mutableStateOf(false) }
        var radius by rememberSaveable { mutableFloatStateOf(.055f) }
        var blocks by rememberSaveable { mutableIntStateOf(32) }
        var tab by rememberSaveable { mutableIntStateOf(0) }
        var text by rememberSaveable { mutableStateOf("") }
        var useLogo by rememberSaveable { mutableStateOf(false) }
        var anchor by rememberSaveable { mutableIntStateOf(8) }
        var markSize by rememberSaveable { mutableFloatStateOf(.28f) }
        var opacity by rememberSaveable { mutableFloatStateOf(.75f) }
        var color by rememberSaveable { mutableIntStateOf(-1) }
        val logoState = key(logo) { rememberPhoto(if (useLogo) logo else null, "logo", maxEdge = 768) }
        val logoImage = (logoState as? EditorPreviewState.Ready)?.bitmap
        val spec = PhotoEditJob("", type, remember(uris) { uris.map(Uri::toString) },
            blocks = blocks, text = if (useLogo) "" else text, logo = if (useLogo) logo?.toString().orEmpty() else "",
            anchor = anchor, size = markSize, opacity = opacity, color = color)
        LaunchedEffect(photo, retry) {
            if (!cutout || photo == null || analyzed) return@LaunchedEffect
            detecting = true
            problem = null
            try {
                val detected = SubjectSegmenter.detect(context, photo)
                if (detected.hasSubject) {
                    if (mask.hasSubject) beginStroke()
                    mask = detected
                    restore = false
                } else {
                    problem = "피사체를 찾지 못했어요. 남길 부분을 칠해 주세요."
                    restore = true
                }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { problem = "자동 선택에 실패했어요. 남길 부분을 칠해 주세요."; restore = true }
            catch (_: LinkageError) { problem = "이 기기에서는 직접 선택해 주세요."; restore = true }
            catch (_: OutOfMemoryError) { problem = "자동 선택에 필요한 메모리가 부족해요. 남길 부분을 칠해 주세요."; restore = true }
            finally { detecting = false }
            analyzed = true
        }
        Box(Modifier.weight(1f).fillMaxWidth().padding(12.dp), contentAlignment = Alignment.Center) {
            if (photo != null) {
                val aspect = photo.width.toFloat() / photo.height
                val texture = remember(uri, type) { if (watermark) null else MaskTexture(cutout) }
                val sample = remember(photo, blocks) { if (type == JobType.MOSAIC) mosaicSample(photo, blocks) else null }
                val brush = if (watermark || detecting || original) Modifier else Modifier.pointerInput(uri, radius, restore) {
                    awaitEachGesture {
                        val down = awaitFirstDown()
                        down.consume()
                        beginStroke()
                        problem = null
                        fun point(x: Float, y: Float) = BrushPoint((x / size.width).coerceIn(0f, 1f), (y / size.height).coerceIn(0f, 1f))
                        var last = point(down.position.x, down.position.y)
                        val add = if (cutout) restore else !restore
                        mask = mask.stroke(last, last, radius, aspect, add)
                        while (true) {
                            val move = awaitPointerEvent().changes.firstOrNull { it.id == down.id } ?: break
                            move.consume()
                            if (!move.pressed) break
                            val next = point(move.position.x, move.position.y)
                            if (next != last) mask = mask.stroke(last, next, radius, aspect, add)
                            last = next
                        }
                    }
                }
                Canvas(Modifier.aspectRatio(aspect).testTag("photo-edit-preview").then(brush)) {
                    val w = size.width
                    val h = size.height
                    val canvas = drawContext.canvas.nativeCanvas
                    val rect = RectF(0f, 0f, w, h)
                    if (cutout) {
                        drawRect(Color(0xff454650))
                        val cell = 12.dp.toPx()
                        for (y in 0..(h / cell).toInt()) for (x in y % 2..(w / cell).toInt() step 2) {
                            drawRect(Color(0xff5e606b), androidx.compose.ui.geometry.Offset(x * cell, y * cell),
                                androidx.compose.ui.geometry.Size(cell.coerceAtMost(w - x * cell), cell.coerceAtMost(h - y * cell)))
                        }
                    }
                    val save = if (cutout) canvas.saveLayer(rect, null) else canvas.save()
                    canvas.drawBitmap(photo, null, rect, android.graphics.Paint(android.graphics.Paint.FILTER_BITMAP_FLAG))
                    if (!original) {
                        val maskImage = if (mask.hasSubject || (cutout && undo.isNotEmpty())) texture?.update(mask) else null
                        drawPhotoEdit(canvas, w, h, spec, maskImage, sample, if (useLogo) logoImage else null)
                    }
                    canvas.restoreToCount(save)
                }
            } else if (state == EditorPreviewState.Failed) Text("사진을 열지 못했어요. 다시 선택해 주세요.")
            else CircularProgressIndicator()
            if (detecting) Surface(shape = MaterialTheme.shapes.medium) {
                Text("기기에서 피사체 찾는 중…", Modifier.padding(16.dp))
            }
        }
        if (watermark) {
            if (uris.size > 1) Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically) {
                TextButton({ index-- }, enabled = index > 0) { Text("이전") }
                Text("${index + 1} / ${uris.size}")
                TextButton({ index++ }, enabled = index < uris.lastIndex) { Text("다음") }
            }
            ToolDock(listOf("내용", "위치", "크기와 농도"), tab, { tab = it }) {
                when (tab) {
                    0 -> {
                        Choices(listOf(false, true), useLogo, { if (it) "로고" else "글자" }) { useLogo = it }
                        if (useLogo) {
                            OutlinedButton(onPickLogo) { Text(if (logo == null) "로고 선택" else "로고 바꾸기") }
                            if (logoState == EditorPreviewState.Failed) ToolHint("로고를 열지 못했어요.")
                        } else {
                            OutlinedTextField(text, { text = it.take(100) }, Modifier.fillMaxWidth(),
                                label = { Text("워터마크 문구") }, singleLine = true)
                            Choices(listOf(-1, android.graphics.Color.BLACK), color, { if (it == -1) "흰색" else "검은색" }) { color = it }
                        }
                    }
                    1 -> {
                        val labels = listOf("왼쪽 위", "위", "오른쪽 위", "왼쪽", "가운데", "오른쪽", "왼쪽 아래", "아래", "오른쪽 아래")
                        repeat(3) { row ->
                            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                repeat(3) { col ->
                                    val n = row * 3 + col
                                    FilterChip(anchor == n, { anchor = n }, { Text(labels[n]) }, Modifier.weight(1f))
                                }
                            }
                        }
                    }
                    else -> {
                        CompactSlider("너비", "${(markSize * 100).roundToInt()}%", markSize, { markSize = it }, 0.05f..0.9f)
                        CompactSlider("불투명도", "${(opacity * 100).roundToInt()}%", opacity, { opacity = it }, .05f..1f)
                        ToolHint("모든 사진에 같은 비율과 위치로 적용합니다.")
                    }
                }
            }
        } else {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
                TextButton({ redo.add(mask); mask = undo.removeAt(undo.lastIndex) }, enabled = undo.isNotEmpty() && !detecting) { Text("실행 취소") }
                TextButton({ undo.add(mask); mask = redo.removeAt(redo.lastIndex) }, enabled = redo.isNotEmpty() && !detecting) { Text("다시 실행") }
                TextButton({ original = !original }) { Text(if (original) "편집 보기" else "원본 보기") }
            }
            ToolDock(listOf(if (cutout) "피사체 선택" else "모자이크 브러시"), 0, {}) {
                ToolHint(problem ?: if (original) "편집 보기로 돌아가면 칠할 수 있어요." else if (cutout) "체크무늬 부분은 투명하게 저장됩니다." else "사진에서 가릴 곳을 손가락으로 칠하세요.")
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Choices(listOf(false, true), restore, {
                        if (cutout) { if (it) "남기기" else "지우기" } else if (it) "지우개" else "칠하기"
                    }) { restore = it; original = false }
                    Spacer(Modifier.weight(1f))
                    if (cutout) TextButton({ analyzed = false; original = false; retry++ }, enabled = !detecting) { Text("자동 선택") }
                    else TextButton({ beginStroke(); mask = SubjectMask.empty() }, enabled = mask.hasSubject) { Text("초기화") }
                }
                CompactSlider("붓 크기", "${(radius * 200).roundToInt()}%", radius, { radius = it }, .008f.. .22f)
                if (!cutout) CompactSlider("블록 크기", "${102 - blocks}", 102f - blocks, { blocks = 102 - it.roundToInt() }, 2f..94f)
            }
        }
        val valid = if (watermark) (if (useLogo) logoImage != null else text.isNotBlank()) else mask.hasSubject && !original
        ToolFooter(if (watermark) "${uris.size}장에 적용하고 저장" else if (cutout) "투명 PNG 저장" else "모자이크 저장",
            photo != null && !detecting && valid, onSave = {
                onSubmit(spec.copy(id = UUID.randomUUID().toString(), mask = if (watermark) "" else mask.encoded))
            })
    }
}
