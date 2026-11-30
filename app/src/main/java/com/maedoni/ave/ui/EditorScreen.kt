package com.maedoni.ave.ui

import android.graphics.Color as AndroidColor
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.OptIn
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.util.UnstableApi
import androidx.media3.ui.PlayerView
import com.maedoni.ave.EditorViewModel
import com.maedoni.ave.SaveTarget
import com.maedoni.ave.formatTime
import kotlinx.coroutines.delay

private enum class Tool { CUT, MASK, VOICE }

@OptIn(UnstableApi::class)
@Composable
fun EditorScreen(vm: EditorViewModel, onPickNew: () -> Unit) {
    var position by remember { mutableLongStateOf(0L) }
    var playing by remember { mutableStateOf(false) }
    var tool by remember { mutableStateOf(Tool.CUT) }
    var showExport by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        while (true) {
            position = vm.globalPositionMs()
            playing = vm.player.isPlaying
            delay(33)
        }
    }

    val saveLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("video/mp4")
    ) { uri ->
        if (uri != null) vm.export(uri)
    }

    Column(Modifier.fillMaxSize()) {
        // 상단 바
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            TextButton(onClick = onPickNew) { Text("다른 영상", color = Muted) }
            Spacer(Modifier.weight(1f))
            Button(onClick = { showExport = true }) { Text("만들기") }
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
            Tool.CUT -> ToolRow(
                listOf(
                    "나누기" to vm::split,
                    "앞 자르기" to vm::trimFront,
                    "뒤 자르기" to vm::trimBack,
                    "구간 삭제" to vm::deleteSegment,
                ),
                undoEnabled = vm.canUndo,
                onUndo = vm::undo,
            )
            Tool.MASK -> ComingSoon("얼굴·부위 가리기는 2단계에서 추가돼요")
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
                if (vm.settings.saveTarget == SaveTarget.PICK) {
                    saveLauncher.launch(vm.settings.fileName.ifBlank { "ave" } + ".mp4")
                } else {
                    vm.export(null)
                }
            },
        )
    }

    vm.exportProgress?.let { p ->
        AlertDialog(
            onDismissRequest = {},
            title = { Text("만드는 중… $p%") },
            text = {
                LinearProgressIndicator(
                    progress = { p / 100f },
                    modifier = Modifier.fillMaxWidth(),
                )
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
