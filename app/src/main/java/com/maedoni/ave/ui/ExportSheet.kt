package com.maedoni.ave.ui

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.maedoni.ave.EditorViewModel
import com.maedoni.ave.OutputVersion
import com.maedoni.ave.Quality
import com.maedoni.ave.Resolution
import com.maedoni.ave.SaveTarget
import com.maedoni.ave.formatTime

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ExportSheet(vm: EditorViewModel, onDismiss: () -> Unit, onStart: () -> Unit) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val s = vm.settings
    val (w, h) = vm.outputSizeNow()
    val folderPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) vm.setFolder(uri)
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = Surface1,
    ) {
        Column(
            Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp)
                .padding(bottom = 32.dp),
        ) {
            Text("만들기 설정", fontSize = 20.sp, fontWeight = FontWeight.Bold, color = Color.White)
            Spacer(Modifier.height(16.dp))

            Label("만들 버전")
            Choices(OutputVersion.entries, s.version, { it.label }) {
                vm.settings = s.copy(version = it)
            }
            if (s.version != OutputVersion.FULL) {
                Text(
                    if (vm.teaserSegments.isEmpty()) "미리보기판이 아직 없어요 (가리기 탭 → 분석하기)"
                    else "미리보기판 ${vm.teaserSegments.size}컷 · ${formatTime(vm.teaserSegments.sumOf { it.lengthMs })}",
                    color = Muted, fontSize = 12.sp, modifier = Modifier.padding(top = 4.dp),
                )
            }

            Label("해상도")
            Choices(Resolution.entries, s.resolution, { it.label }) {
                vm.settings = s.copy(resolution = it)
            }

            Label("화질")
            Choices(Quality.entries, s.quality, { it.label }) {
                vm.settings = s.copy(quality = it)
            }

            Row(
                Modifier.fillMaxWidth().padding(vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("소리 포함", color = Color.White, modifier = Modifier.weight(1f))
                Switch(
                    checked = s.keepAudio,
                    onCheckedChange = { vm.settings = s.copy(keepAudio = it) },
                )
            }

            Row(
                Modifier.fillMaxWidth().padding(vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text("얼굴 모자이크", color = Color.White)
                    Text(
                        if (vm.analyzed) "켜 둔 얼굴 ${vm.faceTracks.count { it.enabled }}개를 가려요"
                        else "가리기 탭에서 '분석하기'를 먼저 해 주세요",
                        color = Muted,
                        fontSize = 12.sp,
                    )
                }
                Switch(
                    checked = s.maskFaces && vm.analyzed,
                    enabled = vm.analyzed,
                    onCheckedChange = { vm.settings = s.copy(maskFaces = it) },
                )
            }

            Label("저장 위치")
            SaveTarget.entries.forEach { t ->
                Choice(t.label, selected = s.saveTarget == t, fill = true) {
                    if (t == SaveTarget.FOLDER && s.folderUri == null) folderPicker.launch(null)
                    else vm.settings = s.copy(saveTarget = t)
                }
            }
            if (s.saveTarget == SaveTarget.FOLDER) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        s.folderUri?.let { folderName(it) } ?: "폴더 없음",
                        color = Muted, fontSize = 12.sp, modifier = Modifier.weight(1f),
                    )
                    TextButton(onClick = { folderPicker.launch(null) }) {
                        Text("폴더 바꾸기", color = Accent, fontSize = 12.sp)
                    }
                }
            }

            Spacer(Modifier.height(12.dp))
            OutlinedTextField(
                value = s.fileName,
                onValueChange = { vm.settings = s.copy(fileName = it.replace("/", "")) },
                label = { Text("파일 이름") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )

            Spacer(Modifier.height(20.dp))
            Text(
                "${w}×${h} · 예상 약 %.0fMB".format(vm.estimatedMb()),
                color = Muted,
                fontSize = 13.sp,
            )
            Spacer(Modifier.height(12.dp))
            Button(onClick = onStart, modifier = Modifier.fillMaxWidth(), enabled = !vm.busyForUi()) {
                Text(if (vm.busyForUi()) "분석이 끝난 뒤에 만들 수 있어요" else "만들기", fontSize = 16.sp)
            }
        }
    }
}

private fun folderName(uri: String): String =
    Uri.decode(uri).substringAfterLast(':').ifBlank { "선택한 폴더" }.let { "📁 $it" }

@Composable
private fun Label(text: String) {
    Text(text, color = Muted, fontSize = 13.sp, modifier = Modifier.padding(top = 8.dp, bottom = 6.dp))
}

@Composable
private fun <T> Choices(items: List<T>, selected: T, label: (T) -> String, onSelect: (T) -> Unit) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        items.forEach { item ->
            Choice(label(item), selected = item == selected, modifier = Modifier.weight(1f)) {
                onSelect(item)
            }
        }
    }
}

@Composable
private fun Choice(
    text: String,
    selected: Boolean,
    modifier: Modifier = Modifier,
    fill: Boolean = false,
    onClick: () -> Unit,
) {
    val m = if (fill) modifier.fillMaxWidth() else modifier
    if (selected) {
        Button(onClick = onClick, modifier = m) { Text(text, fontSize = 13.sp, maxLines = 1) }
    } else {
        OutlinedButton(onClick = onClick, modifier = m) {
            Text(text, fontSize = 13.sp, color = Color.White, maxLines = 1)
        }
    }
}
