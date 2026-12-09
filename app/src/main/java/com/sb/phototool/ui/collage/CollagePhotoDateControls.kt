package com.sb.phototool.ui.collage

import android.net.Uri
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.DatePicker
import androidx.compose.material3.DatePickerDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TimePicker
import androidx.compose.material3.rememberDatePickerState
import androidx.compose.material3.rememberTimePickerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.sb.phototool.data.CollageSettingsStore
import com.sb.phototool.media.DEFAULT_PHOTO_DATE_PATTERN
import com.sb.phototool.media.applyPhotoDateText
import com.sb.phototool.media.defaultPhotoDateStyle
import com.sb.phototool.media.formatPhotoDateTime
import com.sb.phototool.media.isValidPhotoDatePattern
import com.sb.phototool.media.parseManualPhotoDateTime
import com.sb.phototool.media.parseStoredPhotoDateTime
import com.sb.phototool.media.photoDatePatterns
import com.sb.phototool.media.photoDateTimeInputValue
import com.sb.phototool.media.readPhotoCaptureDateTime
import com.sb.phototool.media.removePhotoDateTexts
import com.sb.phototool.media.withPhotoDateOffset
import com.sb.phototool.model.CollageText
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneOffset

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
internal fun PhotoDateControls(
    editor: CollageEditorState,
    indices: List<Int>,
    canvasAspect: Float,
    onDone: (String?) -> Unit,
) {
    val context = LocalContext.current
    val job = editor.document
    val targets = indices.distinct().filter { it in job.tiles.indices }
    val targetKey = targets.joinToString(",") { index ->
        val tile = job.tiles[index]
        "$index:${tile.uri}:${tile.dateText?.dateTime}:${tile.dateText?.pattern}"
    }
    val store = remember(context) { CollageSettingsStore(context) }
    val lastPattern = remember(targetKey) { store.loadLastPhotoDatePattern() }
    val existing = targets.mapNotNull { job.tiles[it].dateText }
    val single = targets.size == 1
    val singleTile = targets.singleOrNull()?.let { job.tiles[it] }

    var metadata by remember(targetKey) { mutableStateOf<Map<Int, String?>>(emptyMap()) }
    var loading by remember(targetKey) { mutableStateOf(true) }
    var pattern by remember(targetKey) {
        mutableStateOf(existing.firstOrNull()?.pattern ?: lastPattern ?: DEFAULT_PHOTO_DATE_PATTERN)
    }
    var style by remember(targetKey) {
        mutableStateOf(existing.firstOrNull()?.text ?: defaultPhotoDateStyle())
    }
    var manualInput by remember(targetKey) {
        mutableStateOf(singleTile?.dateText?.let { photoDateTimeInputValue(it.dateTime) } ?: "")
    }
    var manualInitialized by remember(targetKey) { mutableStateOf(singleTile?.dateText != null) }
    var showDatePicker by remember(targetKey) { mutableStateOf(false) }
    var showTimePicker by remember(targetKey) { mutableStateOf(false) }

    LaunchedEffect(targetKey) {
        loading = true
        val needed = targets.filter { index ->
            val tile = job.tiles[index]
            tile.uri.isNotBlank() && !tile.locked && tile.dateText == null
        }
        metadata = withContext(Dispatchers.IO) {
            needed.associateWith { index ->
                readPhotoCaptureDateTime(context, Uri.parse(job.tiles[index].uri))
            }
        }
        loading = false
    }
    LaunchedEffect(loading, targetKey) {
        if (!loading && single && !manualInitialized) {
            val initial = targets.singleOrNull()?.let { metadata[it] }
            manualInput = initial?.let(::photoDateTimeInputValue)
                ?: photoDateTimeInputValue(LocalDateTime.now().withSecond(0).withNano(0).toString())
            manualInitialized = true
        }
    }

    val unlockedTargets = targets.filter { job.tiles[it].uri.isNotBlank() && !job.tiles[it].locked }
    val lockedCount = targets.count { job.tiles[it].uri.isNotBlank() && job.tiles[it].locked }
    val missingIndices = if (loading) emptyList() else unlockedTargets.filter { index ->
        job.tiles[index].dateText == null && metadata[index] == null
    }
    val referenceDateTime = if (single) {
        singleTile?.dateText?.dateTime ?: targets.singleOrNull()?.let { metadata[it] }
    } else {
        targets.firstNotNullOfOrNull { index -> job.tiles[index].dateText?.dateTime ?: metadata[index] }
    }
    val manualDateTime = if (single) {
        parseManualPhotoDateTime(manualInput)?.let { withPhotoDateOffset(it, referenceDateTime) }
    } else null
    val previewDateTime = manualDateTime ?: referenceDateTime
        ?: LocalDateTime.now().withSecond(0).withNano(0).toString()
    val preview = formatPhotoDateTime(previewDateTime, pattern)
    val patternValid = isValidPhotoDatePattern(pattern) && preview != null
    val possibleCount = unlockedTargets.count { index ->
        job.tiles[index].dateText != null || metadata[index] != null || single
    }
    val canApply = !loading && patternValid && possibleCount > 0 &&
        (!single || manualDateTime != null)
    val allExisting = unlockedTargets.isNotEmpty() && unlockedTargets.all { job.tiles[it].dateText != null }

    Text(
        when {
            targets.size > 1 -> "날짜/시간 추가·수정"
            allExisting -> "날짜/시간 수정"
            else -> "날짜/시간 추가"
        },
        fontSize = 21.sp,
        fontWeight = FontWeight.SemiBold,
    )
    Text(
        if (targets.size > 1) {
            "선택한 ${targets.size}장에 각 사진의 촬영 날짜/시간을 넣습니다."
        } else {
            "사진 메타데이터의 촬영 날짜/시간을 사진틀 안에 표시합니다."
        },
        fontSize = 13.sp,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    if (loading) Text("촬영 정보를 읽는 중이에요.", fontSize = 13.sp)
    if (!loading && single && singleTile?.dateText == null && metadata[targets.single()] == null) {
        Text(
            "촬영 날짜/시간 정보가 없어요. 아래에서 직접 선택하거나 입력해 주세요.",
            color = MaterialTheme.colorScheme.error,
            fontSize = 13.sp,
        )
    }
    if (!loading && targets.size > 1 && missingIndices.isNotEmpty()) {
        Text(
            "촬영 정보가 없는 ${missingIndices.size}장은 건너뜁니다.",
            color = MaterialTheme.colorScheme.error,
            fontSize = 13.sp,
        )
    }
    if (lockedCount > 0) {
        Text("잠긴 사진 ${lockedCount}장은 변경하지 않습니다.", fontSize = 13.sp)
    }

    if (single) {
        val manualError = manualInitialized && manualInput.isNotBlank() && manualDateTime == null
        OutlinedTextField(
            value = manualInput,
            onValueChange = { manualInput = it },
            label = { Text("촬영 날짜/시간 직접 입력") },
            supportingText = {
                Text(if (manualError) "yyyy-MM-dd HH:mm 형식으로 입력해 주세요." else "예: 2026-12-09 21:46")
            },
            isError = manualError,
            singleLine = true,
            modifier = Modifier.fillMaxWidth().testTag("design-photo-date-input"),
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = { showDatePicker = true }) { Text("날짜 선택") }
            OutlinedButton(onClick = { showTimePicker = true }) { Text("시간 선택") }
        }
        if (!loading && singleTile?.dateText == null && metadata[targets.single()] != null) {
            Text("사진 메타데이터에서 촬영 시간을 읽었어요.", fontSize = 12.sp)
        }
    } else if (!loading) {
        targets.forEach { index ->
            val tile = job.tiles[index]
            val value = tile.dateText?.dateTime ?: metadata[index]
            val shown = value?.let { formatPhotoDateTime(it, pattern) ?: photoDateTimeInputValue(it) }
            Text(
                "사진 ${index + 1} · " + when {
                    tile.uri.isBlank() -> "빈 사진"
                    tile.locked -> "잠김"
                    shown != null -> shown
                    else -> "촬영 정보 없음"
                },
                fontSize = 12.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }

    Spacer(Modifier.height(4.dp))
    Text("표시 서식", fontWeight = FontWeight.Medium)
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        photoDatePatterns(lastPattern).forEach { candidate ->
            FilterChip(
                selected = pattern == candidate,
                onClick = { pattern = candidate },
                label = { Text(candidate, fontSize = 12.sp) },
                modifier = Modifier.testTag("design-photo-date-pattern-$candidate"),
            )
        }
    }
    OutlinedTextField(
        value = pattern,
        onValueChange = { pattern = it },
        label = { Text("서식 패턴 직접 입력") },
        supportingText = {
            Text(
                if (patternValid) "예: yy.MM.dd HH:mm · yyyy년 M월 d일 a h:mm"
                else "사용할 수 없는 서식이에요. 날짜·시간 문자를 확인해 주세요.",
            )
        },
        isError = !patternValid,
        singleLine = true,
        modifier = Modifier.fillMaxWidth().testTag("design-photo-date-pattern"),
    )
    Text(
        "미리보기: " + (preview ?: "서식을 확인해 주세요"),
        fontSize = 15.sp,
        fontWeight = FontWeight.Medium,
        modifier = Modifier.testTag("design-photo-date-preview"),
    )

    Spacer(Modifier.height(4.dp))
    Text("글자 스타일", fontWeight = FontWeight.Medium)
    CollageTextStyleControls(
        text = style,
        onChange = { style = it },
        showContent = false,
        showRotation = true,
        previewDark = true,
        previewText = preview ?: "26.12.09 21:46",
        sizeRange = .015f.. .3f,
        defaultStyle = defaultPhotoDateStyle(),
    )

    if (existing.isNotEmpty()) {
        TextButton(
            onClick = {
                editor.update(removePhotoDateTexts(editor.document, unlockedTargets.toSet()))
                onDone("날짜/시간을 삭제했어요.")
            },
            enabled = unlockedTargets.any { job.tiles[it].dateText != null },
            modifier = Modifier.testTag("design-photo-date-delete"),
        ) { Text("날짜/시간 삭제") }
    }
    Button(
        onClick = {
            val result = applyPhotoDateText(
                job = editor.document,
                indices = targets,
                captureDateTimes = metadata,
                manualDateTime = manualDateTime,
                pattern = pattern,
                style = style,
                canvasAspect = canvasAspect,
            )
            if (result.applied > 0) {
                editor.update(result.job)
                store.saveLastPhotoDatePattern(pattern)
            }
            val parts = mutableListOf<String>()
            if (result.applied > 0) parts += "날짜/시간을 ${result.applied}장에 적용했어요."
            if (result.skippedMissing > 0) parts += "촬영 정보가 없는 ${result.skippedMissing}장은 건너뛰었어요."
            if (result.skippedLocked > 0) parts += "잠긴 ${result.skippedLocked}장은 변경하지 않았어요."
            if (parts.isEmpty()) parts += "적용할 날짜/시간이 없어요."
            onDone(parts.joinToString(" "))
        },
        enabled = canApply,
        modifier = Modifier.fillMaxWidth().testTag("design-photo-date-apply"),
    ) {
        Text(
            when {
                targets.size > 1 -> "날짜/시간 적용"
                allExisting -> "날짜/시간 수정"
                else -> "날짜/시간 추가"
            },
        )
    }

    val pickerDateTime = parseStoredPhotoDateTime(manualDateTime ?: previewDateTime)?.let { temporal ->
        when (temporal) {
            is java.time.OffsetDateTime -> temporal.toLocalDateTime()
            is LocalDateTime -> temporal
            else -> LocalDateTime.now()
        }
    } ?: LocalDateTime.now()

    if (showDatePicker) {
        val state = rememberDatePickerState(
            initialSelectedDateMillis = pickerDateTime.toLocalDate().atStartOfDay(ZoneOffset.UTC)
                .toInstant().toEpochMilli(),
        )
        DatePickerDialog(
            onDismissRequest = { showDatePicker = false },
            confirmButton = {
                TextButton(onClick = {
                    val selected = state.selectedDateMillis?.let { millis ->
                        Instant.ofEpochMilli(millis).atZone(ZoneOffset.UTC).toLocalDate()
                    } ?: pickerDateTime.toLocalDate()
                    manualInput = photoDateTimeInputValue(
                        LocalDateTime.of(selected, pickerDateTime.toLocalTime()).toString(),
                    )
                    manualInitialized = true
                    showDatePicker = false
                }) { Text("선택") }
            },
            dismissButton = {
                TextButton(onClick = { showDatePicker = false }) { Text("취소") }
            },
        ) {
            DatePicker(state = state)
        }
    }
    if (showTimePicker) {
        val state = rememberTimePickerState(
            initialHour = pickerDateTime.hour,
            initialMinute = pickerDateTime.minute,
            is24Hour = true,
        )
        AlertDialog(
            onDismissRequest = { showTimePicker = false },
            title = { Text("촬영 시간 선택") },
            text = { TimePicker(state = state) },
            confirmButton = {
                TextButton(onClick = {
                    manualInput = photoDateTimeInputValue(
                        LocalDateTime.of(
                            pickerDateTime.toLocalDate(),
                            LocalTime.of(state.hour, state.minute),
                        ).toString(),
                    )
                    manualInitialized = true
                    showTimePicker = false
                }) { Text("선택") }
            },
            dismissButton = {
                TextButton(onClick = { showTimePicker = false }) { Text("취소") }
            },
        )
    }
}
