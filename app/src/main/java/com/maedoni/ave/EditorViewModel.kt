package com.maedoni.ave

import android.app.Application
import android.content.ContentValues
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.provider.MediaStore
import androidx.annotation.OptIn
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.media3.common.Effect
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.Presentation
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.transformer.Composition
import androidx.media3.transformer.DefaultEncoderFactory
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.EditedMediaItemSequence
import androidx.media3.transformer.Effects
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.ProgressHolder
import androidx.media3.transformer.Transformer
import androidx.media3.transformer.VideoEncoderSettings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

private const val MIN_PIECE_MS = 100L

@OptIn(UnstableApi::class)
class EditorViewModel(app: Application) : AndroidViewModel(app) {

    val player: ExoPlayer = ExoPlayer.Builder(app).build()

    var sourceUri by mutableStateOf<Uri?>(null)
        private set
    var sourceDurationMs by mutableLongStateOf(0L)
        private set
    var displayWidth by mutableIntStateOf(0)
        private set
    var displayHeight by mutableIntStateOf(0)
        private set
    private var rotation = 0

    // 얼굴 가리기
    var faceTracks by mutableStateOf<List<FaceTrack>>(emptyList())
        private set
    var faceAnalyzed by mutableStateOf(false)
        private set
    var analysisProgress by mutableStateOf<Float?>(null)
        private set
    private var analysisJob: Job? = null
    var maskTimeline: MaskTimeline = MaskTimeline(emptyList())
        private set

    var segments by mutableStateOf<List<Segment>>(emptyList())
        private set
    private val undoStack = ArrayDeque<List<Segment>>()
    var canUndo by mutableStateOf(false)
        private set

    var settings by mutableStateOf(ExportSettings())
    var exportProgress by mutableStateOf<Int?>(null)
        private set
    var message by mutableStateOf<String?>(null)

    private var transformer: Transformer? = null

    val totalMs: Long get() = segments.sumOf { it.lengthMs }

    // ---------- 불러오기 ----------

    fun load(uri: Uri) {
        val r = MediaMetadataRetriever()
        try {
            r.setDataSource(getApplication(), uri)
            val dur = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
            val w = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 0
            val h = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 0
            val rot = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
            if (dur <= 0L) {
                message = "영상 길이를 읽지 못했어요"
                return
            }
            sourceUri = uri
            sourceDurationMs = dur
            rotation = ((rot % 360) + 360) % 360 / 90 * 90
            if (rot == 90 || rot == 270) {
                displayWidth = h; displayHeight = w
            } else {
                displayWidth = w; displayHeight = h
            }
            segments = listOf(Segment(0, dur))
            resetFaces()
            undoStack.clear()
            canUndo = false
            settings = settings.copy(fileName = "ave_" + System.currentTimeMillis() / 1000)
            rebuildPlayer(0)
        } catch (e: Exception) {
            message = "영상을 열 수 없어요: ${e.message}"
        } finally {
            r.release()
        }
    }

    fun close() {
        resetFaces()
        player.stop()
        player.clearMediaItems()
        sourceUri = null
        segments = emptyList()
    }

    // ---------- 재생 / 위치 ----------

    private fun mediaItemFor(s: Segment): MediaItem =
        MediaItem.Builder()
            .setUri(sourceUri)
            .setClippingConfiguration(
                MediaItem.ClippingConfiguration.Builder()
                    .setStartPositionMs(s.startMs)
                    .setEndPositionMs(s.endMs)
                    .build()
            )
            .build()

    private fun rebuildPlayer(globalMs: Long) {
        if (sourceUri == null || segments.isEmpty()) return
        val (idx, off) = locate(globalMs)
        player.setMediaItems(segments.map(::mediaItemFor), idx, off)
        player.prepare()
    }

    /** 편집된 타임라인 위치 → (구간 번호, 구간 안 위치) */
    private fun locate(globalMs: Long): Pair<Int, Long> {
        var rest = globalMs.coerceIn(0, (totalMs - 1).coerceAtLeast(0))
        segments.forEachIndexed { i, s ->
            if (rest < s.lengthMs) return i to rest
            rest -= s.lengthMs
        }
        val last = segments.lastIndex.coerceAtLeast(0)
        return last to (segments.getOrNull(last)?.lengthMs ?: 0L)
    }

    fun globalPositionMs(): Long {
        if (segments.isEmpty()) return 0
        val idx = player.currentMediaItemIndex.coerceIn(0, segments.lastIndex)
        val before = segments.take(idx).sumOf { it.lengthMs }
        return before + player.currentPosition.coerceIn(0, segments[idx].lengthMs)
    }

    /** 재생 위치의 원본 영상 기준 시각 */
    fun sourcePositionMs(): Long {
        if (segments.isEmpty()) return 0
        val idx = player.currentMediaItemIndex.coerceIn(0, segments.lastIndex)
        return segments[idx].startMs + player.currentPosition.coerceIn(0, segments[idx].lengthMs)
    }

    fun seekTo(globalMs: Long) {
        if (segments.isEmpty()) return
        val (i, off) = locate(globalMs)
        player.seekTo(i, off)
    }

    fun togglePlay() {
        if (player.isPlaying) {
            player.pause()
        } else {
            if (globalPositionMs() >= totalMs - 50) seekTo(0)
            player.play()
        }
    }

    // ---------- 컷편집 ----------

    private fun commit(newSegments: List<Segment>, keepGlobalMs: Long) {
        undoStack.addLast(segments)
        if (undoStack.size > 50) undoStack.removeFirst()
        canUndo = true
        segments = newSegments
        rebuildPlayer(keepGlobalMs)
    }

    /** 재생 위치에서 구간을 둘로 나눈다 */
    fun split() {
        val g = globalPositionMs()
        val (i, off) = locate(g)
        val s = segments[i]
        if (off < MIN_PIECE_MS || s.lengthMs - off < MIN_PIECE_MS) {
            message = "구간 끝에 너무 가까워서 나눌 수 없어요"
            return
        }
        val cut = s.startMs + off
        val next = segments.toMutableList().apply {
            set(i, Segment(s.startMs, cut))
            add(i + 1, Segment(cut, s.endMs))
        }
        commit(next, g)
    }

    /** 현재 구간의 시작~재생 위치를 잘라낸다 */
    fun trimFront() {
        val g = globalPositionMs()
        val (i, off) = locate(g)
        val s = segments[i]
        if (off < MIN_PIECE_MS || s.lengthMs - off < MIN_PIECE_MS) {
            message = "자를 부분이 너무 짧아요"
            return
        }
        val next = segments.toMutableList().apply { set(i, Segment(s.startMs + off, s.endMs)) }
        commit(next, g - off)
    }

    /** 현재 구간의 재생 위치~끝을 잘라낸다 */
    fun trimBack() {
        val g = globalPositionMs()
        val (i, off) = locate(g)
        val s = segments[i]
        if (off < MIN_PIECE_MS || s.lengthMs - off < MIN_PIECE_MS) {
            message = "자를 부분이 너무 짧아요"
            return
        }
        val next = segments.toMutableList().apply { set(i, Segment(s.startMs, s.startMs + off)) }
        commit(next, g - off)
    }

    /** 재생 위치가 속한 구간 전체를 지운다 */
    fun deleteSegment() {
        if (segments.size <= 1) {
            message = "구간이 하나뿐이라 지울 수 없어요. 먼저 나누기를 해 주세요"
            return
        }
        val (i, _) = locate(globalPositionMs())
        val before = segments.take(i).sumOf { it.lengthMs }
        val next = segments.toMutableList().apply { removeAt(i) }
        commit(next, before)
    }

    fun undo() {
        val prev = undoStack.removeLastOrNull() ?: return
        canUndo = undoStack.isNotEmpty()
        val g = globalPositionMs()
        segments = prev
        rebuildPlayer(g)
    }

    // ---------- 얼굴 가리기 ----------

    private fun resetFaces() {
        analysisJob?.cancel()
        analysisJob = null
        analysisProgress = null
        faceAnalyzed = false
        setTracks(emptyList())
    }

    private fun setTracks(list: List<FaceTrack>) {
        faceTracks = list
        maskTimeline = MaskTimeline(list)
    }

    fun analyzeFaces() {
        val uri = sourceUri ?: return
        if (analysisJob != null) return
        player.pause()
        analysisProgress = 0f
        analysisJob = viewModelScope.launch {
            try {
                val tracks = FaceAnalyzer.analyze(
                    getApplication(), uri, rotation, displayWidth, displayHeight, sourceDurationMs,
                ) { p -> analysisProgress = p }
                setTracks(tracks.sortedByDescending { it.durationMs }
                    .mapIndexed { i, t -> t.copy(id = i + 1) })
                faceAnalyzed = true
                message = if (tracks.isEmpty()) "얼굴을 찾지 못했어요" else "얼굴 ${tracks.size}개를 찾았어요"
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                message = "얼굴 찾기 실패: ${e.message}"
            } finally {
                analysisProgress = null
                analysisJob = null
            }
        }
    }

    fun cancelAnalysis() {
        analysisJob?.cancel()
    }

    fun setTrackEnabled(id: Int, enabled: Boolean) {
        setTracks(faceTracks.map { if (it.id == id) it.copy(enabled = enabled) else it })
    }

    fun setAllTracks(enabled: Boolean) {
        setTracks(faceTracks.map { it.copy(enabled = enabled) })
    }

    fun jumpToTrack(id: Int) {
        val t = faceTracks.firstOrNull { it.id == id } ?: return
        // 원본 시각 → 편집된 타임라인 위치 (잘려 나간 곳이면 가장 가까운 남은 구간)
        var acc = 0L
        for (s in segments) {
            if (t.firstMs < s.endMs) {
                seekTo(acc + (t.firstMs - s.startMs).coerceAtLeast(0))
                return
            }
            acc += s.lengthMs
        }
    }

    // ---------- 내보내기 ----------

    fun outputSizeNow(): Pair<Int, Int> = outputSize(displayWidth, displayHeight, settings.resolution)

    fun estimatedMb(): Float {
        val (w, h) = outputSizeNow()
        val videoBits = bitrateFor(w, h, settings.quality).toDouble()
        val audioBits = if (settings.keepAudio) 128_000.0 else 0.0
        return ((videoBits + audioBits) * totalMs / 1000.0 / 8.0 / 1_000_000.0).toFloat()
    }

    /** target이 null이면 갤러리에 저장, 아니면 사용자가 고른 위치에 저장 */
    fun export(target: Uri?) {
        if (sourceUri == null || segments.isEmpty() || exportProgress != null) return
        player.pause()
        val app = getApplication<Application>()
        val s = settings
        val outFile = File(app.cacheDir, "export_${System.currentTimeMillis()}.mp4")

        val (w, h) = outputSizeNow()
        val videoEffects: List<Effect> =
            if (s.resolution.shortSide != null && (w != displayWidth || h != displayHeight)) {
                listOf(Presentation.createForWidthAndHeight(w, h, Presentation.LAYOUT_SCALE_TO_FIT))
            } else {
                emptyList()
            }

        val mask = maskTimeline
        val useMask = s.maskFaces && faceAnalyzed && !mask.isEmpty
        val edited = segments.map { seg ->
            val effects: List<Effect> =
                if (useMask) listOf<Effect>(MosaicEffect(seg.startMs, mask)) + videoEffects else videoEffects
            EditedMediaItem.Builder(mediaItemFor(seg))
                .setRemoveAudio(!s.keepAudio)
                .setEffects(Effects(emptyList(), effects))
                .build()
        }
        val composition = Composition.Builder(EditedMediaItemSequence(edited)).build()

        val encoderFactory = DefaultEncoderFactory.Builder(app)
            .setRequestedVideoEncoderSettings(
                VideoEncoderSettings.Builder().setBitrate(bitrateFor(w, h, s.quality)).build()
            )
            .build()

        val t = Transformer.Builder(app)
            .setVideoMimeType(MimeTypes.VIDEO_H264)
            .setEncoderFactory(encoderFactory)
            .addListener(object : Transformer.Listener {
                override fun onCompleted(composition: Composition, exportResult: ExportResult) {
                    viewModelScope.launch {
                        val ok = saveOutput(outFile, s, target)
                        exportProgress = null
                        transformer = null
                        message = if (ok) "저장했어요 ✓" else "저장에 실패했어요"
                    }
                }

                override fun onError(
                    composition: Composition,
                    exportResult: ExportResult,
                    exportException: ExportException,
                ) {
                    outFile.delete()
                    exportProgress = null
                    transformer = null
                    message = "만들기 실패: ${exportException.errorCodeName}"
                }
            })
            .build()

        transformer = t
        exportProgress = 0
        t.start(composition, outFile.absolutePath)

        viewModelScope.launch {
            val holder = ProgressHolder()
            while (transformer === t) {
                if (t.getProgress(holder) == Transformer.PROGRESS_STATE_AVAILABLE) {
                    exportProgress = holder.progress
                }
                delay(200)
            }
        }
    }

    fun cancelExport() {
        transformer?.cancel()
        transformer = null
        exportProgress = null
        message = "취소했어요"
    }

    private suspend fun saveOutput(file: File, s: ExportSettings, target: Uri?): Boolean =
        withContext(Dispatchers.IO) {
            val resolver = getApplication<Application>().contentResolver
            try {
                if (target != null) {
                    resolver.openOutputStream(target, "w")?.use { out ->
                        file.inputStream().use { it.copyTo(out) }
                    } ?: return@withContext false
                } else {
                    val name = s.fileName.ifBlank { "ave_" + System.currentTimeMillis() / 1000 }
                    val values = ContentValues().apply {
                        put(MediaStore.Video.Media.DISPLAY_NAME, "$name.mp4")
                        put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                        put(MediaStore.Video.Media.RELATIVE_PATH, "Movies/Ave")
                        put(MediaStore.Video.Media.IS_PENDING, 1)
                    }
                    val uri = resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
                        ?: return@withContext false
                    resolver.openOutputStream(uri)?.use { out ->
                        file.inputStream().use { it.copyTo(out) }
                    }
                    values.clear()
                    values.put(MediaStore.Video.Media.IS_PENDING, 0)
                    resolver.update(uri, values, null, null)
                }
                true
            } catch (e: Exception) {
                false
            } finally {
                file.delete()
            }
        }

    override fun onCleared() {
        analysisJob?.cancel()
        transformer?.cancel()
        player.release()
    }
}
