package com.maedoni.ave.ui

import android.graphics.Color as AndroidColor
import androidx.annotation.OptIn
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.util.UnstableApi
import androidx.media3.ui.PlayerView
import com.maedoni.ave.EditorViewModel
import android.os.SystemClock
import com.maedoni.ave.EditMode
import com.maedoni.ave.MaskStrength
import com.maedoni.ave.MaskStyle
import com.maedoni.ave.formatElapsed
import com.maedoni.ave.formatTime
import kotlinx.coroutines.delay

private enum class Tool { CUT, MASK, VOICE }

@OptIn(UnstableApi::class)
@Composable
fun EditorScreen(vm: EditorViewModel, onPickNew: () -> Unit) {
    var position by remember { mutableLongStateOf(0L) }
    var sourcePos by remember { mutableLongStateOf(0L) }
    var nowMs by remember { mutableLongStateOf(SystemClock.elapsedRealtime()) }
    var playing by remember { mutableStateOf(false) }
    var tool by remember { mutableStateOf(Tool.CUT) }
    var showExport by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        while (true) {
            position = vm.globalPositionMs()
            sourcePos = vm.sourcePositionMs()
            nowMs = SystemClock.elapsedRealtime()
            playing = vm.player.isPlaying
            delay(33)
        }
    }

    Column(Modifier.fillMaxSize()) {
        // 상단 바
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            TextButton(onClick = onPickNew) { Text("다른 영상", color = Muted) }
            Spacer(Modifier.weight(1f))
            ModeToggle(vm)
            Spacer(Modifier.weight(1f))
            Button(onClick = { showExport = true }) { Text("만들기") }
        }

        // 분석 진행 (어느 탭에 있든 보이게)
        vm.analysisProgress?.let { p ->
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    "분석 중 ${(p * 100).toInt()}% · " + speedText(p, nowMs - vm.workStartedAt, vm.sourceDurationMs),
                    color = Color.White, fontSize = 12.sp, modifier = Modifier.weight(1f),
                )
                TextButton(onClick = vm::cancelAnalysis) { Text("취소", color = Muted, fontSize = 12.sp) }
            }
            LinearProgressIndicator(progress = { p }, modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp))
        }

        // 미리보기
        Box(Modifier.fillMaxWidth().weight(1f).background(Color.Black)) {
            AndroidView(
                factory = { ctx ->
                    PlayerView(ctx).apply {
                        player = vm.player
                        useController = false
                        setShutterBackgroundColor(AndroidColor.BLACK)
                    }
                },
                modifier = Modifier.fillMaxSize(),
            )
            if (vm.segments.isEmpty()) {
                Text(
                    if (vm.mode == EditMode.TEASER) "미리보기판이 비어 있어요\n가리기 탭에서 분석하기를 먼저 해 주세요" else "",
                    color = Muted, fontSize = 13.sp, modifier = Modifier.align(Alignment.Center),
                )
            }
            if (vm.settings.maskFaces && vm.analyzed) {
                MaskOverlay(vm = vm, sourceMs = sourcePos)
            }
            // 화면 탭 = 재생/정지
            Box(
                Modifier.fillMaxSize()
                    .pointerInput(Unit) { detectTapGestures { vm.togglePlay() } }
            )
        }

        // 시간 + 재생
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            TextButton(onClick = { vm.togglePlay() }) {
                Text(if (playing) "❚❚" else "▶", fontSize = 20.sp, color = Color.White)
            }
            Spacer(Modifier.width(8.dp))
            Text(
                "${formatTime(position)} / ${formatTime(vm.totalMs)}",
                color = Color.White,
                fontSize = 14.sp,
            )
            Spacer(Modifier.weight(1f))
            Text("구간 ${vm.segments.size}개", color = Muted, fontSize = 12.sp)
        }

        // 타임라인
        Timeline(vm = vm, position = position)

        Spacer(Modifier.height(12.dp))

        // 도구 상세
        when (tool) {
            Tool.CUT -> Column {
                if (vm.mode == EditMode.TEASER && vm.analyzed) {
                    Row(
                        Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text("자동으로 뽑은 ${vm.segments.size}컷 · 직접 다듬어도 돼요", color = Muted, fontSize = 12.sp)
                        Spacer(Modifier.weight(1f))
                        TextButton(onClick = vm::regenerateTeaser) { Text("다시 뽑기", color = Accent, fontSize = 12.sp) }
                    }
                }
                ToolRow(
                listOf(
                    "나누기" to vm::split,
                    "앞 자르기" to vm::trimFront,
                    "뒤 자르기" to vm::trimBack,
                    "구간 삭제" to vm::deleteSegment,
                ),
                undoEnabled = vm.canUndo,
                onUndo = vm::undo,
            )
            }
            Tool.MASK -> MaskTool(vm)
            Tool.VOICE -> ComingSoon("목소리 변환은 3단계에서 추가돼요")
        }

        Spacer(Modifier.height(8.dp))

        // 메인 버튼 3개
        Row(
            Modifier.fillMaxWidth().background(Surface1).padding(vertical = 10.dp),
            horizontalArrangement = Arrangement.SpaceEvenly,
        ) {
            MainTab("자르기", tool == Tool.CUT) { tool = Tool.CUT }
            MainTab("가리기", tool == Tool.MASK) { tool = Tool.MASK }
            MainTab("목소리", tool == Tool.VOICE) { tool = Tool.VOICE }
        }
    }

    if (showExport) {
        ExportSheet(
            vm = vm,
            onDismiss = { showExport = false },
            onStart = {
                showExport = false
                vm.startExport()
            },
        )
    }

    vm.exportProgress?.let { p ->
        AlertDialog(
            onDismissRequest = {},
            title = { Text("${vm.exportLabel} 만드는 중… $p%") },
            text = {
                Column {
                    LinearProgressIndicator(
                        progress = { p / 100f },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Spacer(Modifier.height(8.dp))
                    Text(
                        speedText(p / 100f, nowMs - vm.workStartedAt, null),
                        color = Muted, fontSize = 12.sp,
                    )
                }
            },
            confirmButton = {},
            dismissButton = { TextButton(onClick = vm::cancelExport) { Text("취소") } },
        )
    }
}

@Composable
private fun Timeline(vm: EditorViewModel, position: Long) {
    val total = vm.totalMs.coerceAtLeast(1)
    val segments = vm.segments
    Canvas(
        Modifier
            .fillMaxWidth()
            .height(56.dp)
            .padding(horizontal = 16.dp)
            .pointerInput(total) {
                detectTapGestures { o -> vm.seekTo((o.x / size.width * total).toLong()) }
            }
            .pointerInput(total) {
                detectHorizontalDragGestures { change, _ ->
                    vm.seekTo((change.position.x.coerceIn(0f, size.width.toFloat()) / size.width * total).toLong())
                }
            },
    ) {
        val w = size.width
        val h = size.height
        val gap = 3.dp.toPx()
        var acc = 0L
        segments.forEach { s ->
            val x0 = acc.toFloat() / total * w
            val x1 = (acc + s.lengthMs).toFloat() / total * w
            val active = position >= acc && position < acc + s.lengthMs
            val left = x0 + gap / 2
            val width = (x1 - x0 - gap).coerceAtLeast(1f)
            drawRoundRect(
                color = Surface2,
                topLeft = Offset(left, 8f),
                size = Size(width, h - 16f),
                cornerRadius = CornerRadius(8f, 8f),
            )
            if (active) {
                drawRoundRect(
                    color = Accent,
                    topLeft = Offset(left, 8f),
                    size = Size(width, h - 16f),
                    cornerRadius = CornerRadius(8f, 8f),
                    style = Stroke(width = 2.dp.toPx()),
                )
            }
            acc += s.lengthMs
        }
        val px = position.toFloat() / total * w
        drawLine(Color.White, Offset(px, 0f), Offset(px, h), strokeWidth = 2.dp.toPx())
    }
}

@Composable
private fun ToolRow(
    actions: List<Pair<String, () -> Unit>>,
    undoEnabled: Boolean,
    onUndo: () -> Unit,
) {
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 8.dp),
        horizontalArrangement = Arrangement.SpaceEvenly,
    ) {
        actions.forEach { (label, action) ->
            TextButton(onClick = action) { Text(label, color = Color.White, fontSize = 13.sp) }
        }
        TextButton(onClick = onUndo, enabled = undoEnabled) {
            Text("되돌리기", color = if (undoEnabled) Accent else Muted, fontSize = 13.sp)
        }
    }
}

@Composable
private fun ComingSoon(text: String) {
    Box(Modifier.fillMaxWidth().height(48.dp), contentAlignment = Alignment.Center) {
        Text(text, color = Muted, fontSize = 13.sp)
    }
}

@Composable
private fun MainTab(label: String, selected: Boolean, onClick: () -> Unit) {
    TextButton(
        onClick = onClick,
        modifier = Modifier.clip(RoundedCornerShape(12.dp)),
    ) {
        Text(
            label,
            color = if (selected) Accent else Muted,
            fontSize = 16.sp,
            fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
        )
    }
}

/** 미리보기 위에 가림 영역을 모자이크처럼 그린다 (실제 모자이크는 내보낼 때 GPU로 적용) */
@Composable
private fun MaskOverlay(vm: EditorViewModel, sourceMs: Long) {
    val measurer = rememberTextMeasurer()
    val rects = vm.maskTimeline.rectsAt(sourceMs)
    Canvas(Modifier.fillMaxSize()) {
        if (vm.displayWidth <= 0 || vm.displayHeight <= 0) return@Canvas
        val aspect = vm.displayWidth.toFloat() / vm.displayHeight
        val boxAspect = size.width / size.height
        val cw: Float
        val ch: Float
        if (boxAspect > aspect) { ch = size.height; cw = ch * aspect } else { cw = size.width; ch = cw / aspect }
        val ox = (size.width - cw) / 2
        val oy = (size.height - ch) / 2
        val style = vm.settings.maskStyle
        val cell = (minOf(cw, ch) / vm.settings.maskStrength.divisor).coerceAtLeast(4.dp.toPx())
        rects.forEach { (id, r) ->
            val l = ox + r.left * cw
            val t = oy + r.top * ch
            val rr = ox + r.right * cw
            val b = oy + r.bottom * ch
            if (style == MaskStyle.BLACK) {
                drawRect(Color.Black, Offset(l, t), Size(rr - l, b - t))
            } else if (style == MaskStyle.BLUR) {
                drawRoundRect(
                    Color(0xE0707070), Offset(l, t), Size(rr - l, b - t),
                    cornerRadius = CornerRadius(cell, cell),
                )
            } else {
            var y = t
            var row = 0
            while (y < b) {
                var x = l
                var col = 0
                val h = minOf(cell, b - y)
                while (x < rr) {
                    val w = minOf(cell, rr - x)
                    val shade = if ((row + col) % 2 == 0) Color(0xFF3A3A3A) else Color(0xFF555555)
                    drawRect(shade, Offset(x, y), Size(w, h))
                    x += cell; col++
                }
                y += cell; row++
            }
            }
            drawText(
                measurer,
                "$id",
                topLeft = Offset(l + 6f, t + 4f),
                style = TextStyle(color = Accent, fontSize = 14.sp, fontWeight = FontWeight.Bold),
            )
        }
    }
}

@Composable
private fun MaskTool(vm: EditorViewModel) {
    val progress = vm.analysisProgress
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
        when {
            progress != null -> {
                Text("분석이 끝나면 여기서 얼굴을 켜고 끌 수 있어요", color = Muted, fontSize = 12.sp)
            }
            !vm.analyzed -> {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        "얼굴 모자이크 + 미리보기판 장면을\n한 번에 분석해요 (폰 안에서)",
                        color = Muted,
                        fontSize = 12.sp,
                        modifier = Modifier.weight(1f),
                    )
                    Button(onClick = vm::analyze) { Text("분석하기") }
                }
            }
            else -> {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("얼굴 ${vm.faceTracks.size}개 · 숫자 눌러 켜고 끄기", color = Muted, fontSize = 12.sp)
                    Spacer(Modifier.weight(1f))
                    val allOn = vm.faceTracks.all { it.enabled }
                    TextButton(onClick = { vm.setAllTracks(!allOn) }) {
                        Text(if (allOn) "모두 끄기" else "모두 켜기", color = Accent, fontSize = 12.sp)
                    }
                    TextButton(onClick = vm::analyze) { Text("다시 분석", color = Muted, fontSize = 12.sp) }
                }
                MaskStyleRow(vm)
                Row(
                    Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    vm.faceTracks.forEach { t ->
                        val label = "${t.id} · ${"%.1f".format(t.durationMs / 1000f)}초"
                        val onClick = {
                            vm.setTrackEnabled(t.id, !t.enabled)
                            vm.jumpToTrack(t.id)
                        }
                        if (t.enabled) {
                            Button(onClick = onClick) { Text(label, fontSize = 12.sp) }
                        } else {
                            OutlinedButton(onClick = onClick) { Text(label, fontSize = 12.sp, color = Muted) }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ModeToggle(vm: EditorViewModel) {
    Row(
        Modifier.clip(RoundedCornerShape(20.dp)).background(Surface2),
    ) {
        EditMode.entries.forEach { m ->
            val selected = vm.mode == m
            Box(
                Modifier
                    .clip(RoundedCornerShape(20.dp))
                    .background(if (selected) Accent else Color.Transparent)
                    .pointerInput(m) { detectTapGestures { vm.switchMode(m) } }
                    .padding(horizontal = 14.dp, vertical = 7.dp),
            ) {
                Text(m.label, color = if (selected) Color.Black else Muted, fontSize = 13.sp)
            }
        }
    }
}

/** 진행률 + 경과 + 배속 + 남은 시간 */
private fun speedText(p: Float, elapsedMs: Long, videoMs: Long?): String {
    val parts = mutableListOf(formatElapsed(elapsedMs))
    if (p > 0.02f && elapsedMs > 3000) {
        if (videoMs != null && videoMs > 0) {
            val speed = p * videoMs / elapsedMs.toFloat()
            parts.add("%.1f배속".format(speed))
        }
        val remain = (elapsedMs * (1 - p) / p).toLong()
        parts.add("남은 시간 약 ${formatElapsed(remain)}")
    }
    return parts.joinToString(" · ")
}

@Composable
private fun MaskStyleRow(vm: EditorViewModel) {
    val s = vm.settings
    Row(
        Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        MaskStyle.entries.forEach { st ->
            SmallChip(st.label, s.maskStyle == st) { vm.settings = s.copy(maskStyle = st) }
        }
        if (s.maskStyle != MaskStyle.BLACK) {
            Text("|", color = Muted, fontSize = 12.sp, modifier = Modifier.padding(horizontal = 4.dp))
            MaskStrength.entries.forEach { m ->
                SmallChip(m.label, s.maskStrength == m) { vm.settings = s.copy(maskStrength = m) }
            }
        }
    }
}

@Composable
private fun SmallChip(text: String, selected: Boolean, onClick: () -> Unit) {
    TextButton(onClick = onClick) {
        Text(
            text,
            color = if (selected) Accent else Muted,
            fontSize = 12.sp,
            fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
        )
    }
}
