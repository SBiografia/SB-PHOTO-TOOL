package com.sb.phototool.ui.stretch

import android.graphics.Bitmap
import android.net.Uri
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.Undo
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Shuffle
import androidx.compose.material.icons.outlined.Visibility
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.sb.phototool.EditorPreviewState
import com.sb.phototool.data.DiagnosticLog
import com.sb.phototool.media.SubjectMask
import com.sb.phototool.media.SubjectSegmenter
import com.sb.phototool.media.overlay
import com.sb.phototool.media.renderStretch
import com.sb.phototool.model.BrushPoint
import com.sb.phototool.model.StretchEffect
import com.sb.phototool.model.StretchJob
import com.sb.phototool.model.StretchPoint
import com.sb.phototool.model.StretchStyle
import com.sb.phototool.ui.editor.*
import java.util.UUID
import kotlin.math.roundToInt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.withContext
import org.json.JSONObject

private val effectSaver = Saver<StretchEffect, String>({ it.toJson().toString() }, { StretchEffect.fromJson(JSONObject(it)) })
private val maskSaver = Saver<SubjectMask, String>({ it.encoded }, { SubjectMask.decode(it) })
private enum class Panel(val label: String) { TRAIL("효과"), TUNE("조정"), MASK("피사체") }

@Composable
internal fun StretchEditorScreen(uri: Uri?, onBack: () -> Unit, onPick: () -> Unit, onSubmit: (StretchJob) -> Unit) {
    key(uri) {
        val context = LocalContext.current
        var retry by remember { mutableIntStateOf(0) }
        val preview = rememberPhoto(uri, "stretch", retry, maxEdge = 1280)
        val photo = (preview as? EditorPreviewState.Ready)?.bitmap
        var automatic by rememberSaveable { mutableStateOf<String?>(null) }
        var mask by rememberSaveable(stateSaver = maskSaver) { mutableStateOf(SubjectMask.empty()) }
        var effect by rememberSaveable(stateSaver = effectSaver) { mutableStateOf(StretchEffect()) }
        var panel by rememberSaveable { mutableStateOf(Panel.TRAIL) }
        var adding by rememberSaveable { mutableStateOf(true) }
        var brush by rememberSaveable { mutableFloatStateOf(.045f) }
        var previousMask by remember { mutableStateOf<SubjectMask?>(null) }
        var previousEffect by remember { mutableStateOf<StretchEffect?>(null) }
        var original by remember { mutableStateOf(false) }
        val editingMask = panel == Panel.MASK
        val ready = photo != null && automatic != null
        LaunchedEffect(photo) {
            if (photo == null || automatic != null) return@LaunchedEffect
            mask = try {
                SubjectSegmenter.detect(context.applicationContext, photo, useSourceAlpha = true)
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                DiagnosticLog.recordException(context, "stretch/segment", e)
                SubjectMask.empty()
            } catch (e: LinkageError) {
                DiagnosticLog.recordException(context, "stretch/runtime", e)
                SubjectMask.empty()
            }
            automatic = mask.encoded
            if (!mask.hasSubject) panel = Panel.MASK
        }

        var rendered by remember { mutableStateOf<Pair<StretchEffect, Bitmap>?>(null) }
        var renderFailed by remember { mutableStateOf(false) }
        LaunchedEffect(photo, mask, editingMask) {
            rendered = null
            if (photo == null || !mask.hasSubject || editingMask) return@LaunchedEffect
            val selected = mask
            snapshotFlow { effect }.conflate().collect { params ->
                try {
                    val result = withContext(Dispatchers.Default) { renderStretch(photo, selected, params) }
                    rendered = params to result
                    renderFailed = false
                } catch (e: CancellationException) { throw e }
                catch (e: Exception) {
                    DiagnosticLog.recordException(context, "stretch/preview", e)
                    renderFailed = true
                    rendered = null
                }
            }
        }
        fun update(value: StretchEffect) {
            previousEffect = effect
            effect = value
            original = false
        }
        ToolEditor("픽셀 스트레치", onBack, onPick, "사진 선택", headerAction = {
            TextButton(onClick = onPick) { Text(if (uri == null) "사진 선택" else "다시 선택", fontSize = 12.sp) }
            if (uri != null) Button(
                onClick = {
                    if (editingMask) { panel = Panel.TRAIL; original = false }
                    else onSubmit(StretchJob(UUID.randomUUID().toString(), uri.toString(), mask.encoded, effect))
                },
                enabled = ready && mask.hasSubject && (editingMask || (!original && rendered?.first == effect && effect.hasTrail)),
                modifier = Modifier.height(40.dp).testTag("tool-save"),
                contentPadding = PaddingValues(horizontal = 14.dp),
            ) { Text(if (editingMask) "적용" else "저장") }
        }) {
            val area = Modifier.weight(1f).fillMaxWidth()
            when {
                uri == null -> EmptyEditor("사진 한 장으로 피사체의 색을 늘려 보세요", onPick, area)
                preview is EditorPreviewState.Failed -> Box(area, contentAlignment = Alignment.Center) {
                    TextButton(onClick = { retry++ }) { Text("사진을 열지 못했어요 · 다시 시도") }
                }
                photo == null || !ready -> Box(area, contentAlignment = Alignment.Center) {
                    if (photo != null) Image(photo.asImageBitmap(), null, Modifier.fillMaxSize(), alpha = .45f)
                    Surface(shape = RoundedCornerShape(16.dp), color = MaterialTheme.colorScheme.surface.copy(alpha = .9f)) {
                        Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            CircularProgressIndicator(Modifier.size(22.dp), strokeWidth = 2.dp)
                            Text(if (photo == null) "사진 여는 중…" else "피사체 분리 중…")
                        }
                    }
                }
                else -> {
                    StretchCanvas(
                        photo, if (original || editingMask) null else rendered?.second, mask, effect, editingMask,
                        adding, brush, original, area.padding(horizontal = 10.dp),
                        onStart = { if (editingMask) previousMask = mask else previousEffect = effect },
                        onMask = { mask = it }, onEffect = { effect = it },
                    )
                    Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                        ToolHint(when {
                            original -> "원본 · 눈 아이콘을 다시 눌러 돌아가세요"
                            editingMask && !mask.hasSubject -> "늘릴 피사체를 손가락으로 칠해 주세요"
                            editingMask -> "파란색 영역이 피사체예요"
                            renderFailed -> "미리보기를 만들지 못했어요. 초기화해 주세요"
                            !mask.hasSubject -> "피사체 탭에서 영역을 칠해 주세요"
                            effect.curved -> "사진 위에 원하는 곡선을 그리세요"
                            else -> "늘릴 방향으로 사진을 드래그하세요"
                        }, Modifier.weight(1f))
                        IconButton(onClick = {
                            original = false
                            if (editingMask) { previousMask?.let { mask = it }; previousMask = null }
                            else { previousEffect?.let { effect = it }; previousEffect = null }
                        }, enabled = if (editingMask) previousMask != null else previousEffect != null) {
                            Icon(Icons.AutoMirrored.Outlined.Undo, "실행 취소")
                        }
                        if (!editingMask) IconButton(onClick = { update(StretchEffect()) }) {
                            Icon(Icons.Outlined.Refresh, "효과 초기화")
                        }
                        IconToggleButton(checked = original, onCheckedChange = { original = it }) {
                            Icon(Icons.Outlined.Visibility, "원본 비교")
                        }
                    }
                    StretchControls(
                        panel, { panel = it; original = false }, effect, ::update,
                        adding, { adding = it; original = false }, brush, { brush = it },
                        onReplace = { clear ->
                            previousMask = mask
                            mask = if (clear) SubjectMask.empty() else SubjectMask.decode(checkNotNull(automatic))
                            original = false
                        },
                    )
                }
            }
        }
    }
}

@Composable
private fun StretchControls(
    panel: Panel, onPanel: (Panel) -> Unit, effect: StretchEffect, update: (StretchEffect) -> Unit,
    adding: Boolean, onAdding: (Boolean) -> Unit, brush: Float, onBrush: (Float) -> Unit,
    onReplace: (Boolean) -> Unit,
) {
    val compact = LocalConfiguration.current.screenHeightDp < 500
    Surface(shape = RoundedCornerShape(topStart = 22.dp, topEnd = 22.dp)) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 14.dp)) {
            Row(Modifier.fillMaxWidth()) {
                Panel.entries.forEach { option ->
                    TextButton(onClick = { onPanel(option) }, modifier = Modifier.weight(1f).semantics { selected = option == panel }) {
                        Text(option.label, color = if (option == panel) ToolAccent else MaterialTheme.colorScheme.onSurfaceVariant,
                            fontWeight = if (option == panel) FontWeight.Bold else FontWeight.Normal)
                    }
                }
            }
            HorizontalDivider(color = Color.White.copy(alpha = .08f))
            Column(Modifier.heightIn(max = if (compact) 80.dp else 162.dp).verticalScroll(rememberScrollState()).padding(vertical = 6.dp)) {
                when (panel) {
                    Panel.TRAIL -> {
                        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            FilterChip(!effect.curved, { update(effect.copy(curved = false)) }, { Text("직선") })
                            FilterChip(effect.curved, { update(effect.copy(curved = true)) }, { Text("곡선") })
                            FilterChip(effect.bothWays, { update(effect.copy(bothWays = !effect.bothWays)) }, { Text("양방향") })
                            if (effect.curved) TextButton(onClick = { update(effect.copy(path = listOf(StretchPoint(0f, 0f)))) }) { Text("지우기") }
                        }
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            IconButton(onClick = { update(effect.copy(style = (StretchStyle.entries - effect.style).random())) }) {
                                Icon(Icons.Outlined.Shuffle, "스타일 셔플")
                            }
                            Choices(StretchStyle.entries, effect.style, { it.label }) { update(effect.copy(style = it)) }
                        }
                    }
                    Panel.TUNE -> {
                        CompactSlider("색띠 폭", "${(effect.width * 100).roundToInt()}%", effect.width, { update(effect.copy(width = it)) }, .2f..1f)
                        CompactSlider("불투명도", "${(effect.opacity * 100).roundToInt()}%", effect.opacity, { update(effect.copy(opacity = it)) }, .05f..1f)
                        CompactSlider("색 추출 깊이", "${(effect.depth * 100).roundToInt()}%", effect.depth, { update(effect.copy(depth = it)) }, 0f..1f)
                    }
                    Panel.MASK -> {
                        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            FilterChip(adding, { onAdding(true) }, { Text("추가") })
                            FilterChip(!adding, { onAdding(false) }, { Text("빼기") })
                            TextButton(onClick = { onReplace(false) }) { Text("자동 선택 복원") }
                            TextButton(onClick = { onReplace(true) }) { Text("전체 지우기") }
                        }
                        CompactSlider("브러시 크기", "${(brush * 200).roundToInt()}%", brush, onBrush, .008f..0.15f)
                    }
                }
            }
        }
    }
}

@Composable
private fun StretchCanvas(
    photo: Bitmap, result: Bitmap?, mask: SubjectMask, effect: StretchEffect, editingMask: Boolean,
    adding: Boolean, brush: Float, original: Boolean, modifier: Modifier,
    onStart: () -> Unit, onMask: (SubjectMask) -> Unit, onEffect: (StretchEffect) -> Unit,
) {
    val aspect = photo.width.toFloat() / photo.height
    val latestMask by rememberUpdatedState(mask)
    val latestEffect by rememberUpdatedState(effect)
    var start by remember { mutableStateOf<Offset?>(null) }
    var cursor by remember { mutableStateOf<Offset?>(null) }
    Box(modifier, contentAlignment = Alignment.Center) {
        Box(Modifier.aspectRatio(aspect).clipToBounds().testTag("stretch-canvas")
            .pointerInput(editingMask, adding, brush, original, effect.curved) {
                if (original) return@pointerInput
                awaitEachGesture {
                    val down = awaitFirstDown()
                    down.consume()
                    val w = size.width.toFloat()
                    val h = size.height.toFloat()
                    fun normalized(p: Offset) = BrushPoint((p.x / w).coerceIn(0f, 1f), (p.y / h).coerceIn(0f, 1f))
                    var selected = latestMask
                    var last = down.position
                    val params = latestEffect
                    val points = mutableListOf<StretchPoint>()
                    start = down.position
                    cursor = last
                    onStart()
                    fun paint(to: Offset) {
                        selected = selected.stroke(normalized(last), normalized(to), brush, aspect, adding)
                        onMask(selected)
                    }
                    if (editingMask) paint(last)
                    try {
                        while (true) {
                            val change = awaitPointerEvent().changes.firstOrNull { it.id == down.id } ?: break
                            val to = change.position
                            change.consume()
                            cursor = to
                            if ((to - last).getDistance() >= if (params.curved && !editingMask) minOf(w, h) * .009f else 1f) {
                                if (editingMask) paint(to)
                                else {
                                    val delta = to - down.position
                                    val point = StretchPoint((delta.x / w).coerceIn(-2f, 2f), (delta.y / h).coerceIn(-2f, 2f))
                                    if (!params.curved) points.clear()
                                    if (points.size == StretchEffect.MAX_POINTS) {
                                        val reduced = points.filterIndexed { i, _ -> i % 2 == 0 }
                                        points.clear()
                                        points.addAll(reduced)
                                    }
                                    points.add(point)
                                    onEffect(params.copy(path = points.toList()))
                                }
                                last = to
                            }
                            if (!change.pressed) break
                        }
                    } finally {
                        start = null
                        cursor = null
                    }
                }
            }) {
            Image((result ?: photo).asImageBitmap(), "픽셀 스트레치 미리보기", Modifier.fillMaxSize(), contentScale = ContentScale.FillBounds)
            if (editingMask && !original) {
                val overlay = remember(mask) { mask.overlay(0x358AFF).asImageBitmap() }
                Image(overlay, null, Modifier.fillMaxSize(), contentScale = ContentScale.FillBounds, alpha = .55f)
            }
            Canvas(Modifier.fillMaxSize()) {
                val first = start ?: return@Canvas
                if (editingMask) {
                    drawCircle(Color.White, size.minDimension * brush, cursor ?: first, style = Stroke(1.5.dp.toPx()))
                } else if (effect.curved && cursor != first) {
                    val guide = Path().apply {
                        moveTo(first.x, first.y)
                        effect.path.forEach { lineTo(first.x + it.x * size.width, first.y + it.y * size.height) }
                    }
                    drawPath(guide, Color.White.copy(alpha = .85f), style = Stroke(1.5.dp.toPx()))
                }
            }
        }
    }
}
