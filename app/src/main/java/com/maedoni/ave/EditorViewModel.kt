package com.maedoni.ave

import android.app.Application
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.SystemClock
import android.provider.DocumentsContract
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
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlin.coroutines.coroutineContext
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

private const val MIN_PIECE_MS = 100L

@OptIn(UnstableApi::class)
class EditorViewModel(app: Application) : AndroidViewModel(app) {

    val player: ExoPlayer = ExoPlayer.Builder(app).build()
    private val prefs = app.getSharedPreferences("ave", Context.MODE_PRIVATE)

    var sourceUri by mutableStateOf<Uri?>(null)
        private set
    var sourceDurationMs by mutableLongStateOf(0L)
        private set
    var displayWidth by mutableIntStateOf(0)
        private set
    var displayHeight by mutableIntStateOf(0)
        private set
    private var rotation = 0

    // ---------- 타임라인 (풀버전 / 미리보기판) ----------
    var mode by mutableStateOf(EditMode.FULL)
        private set
    var fullSegments by mutableStateOf<List<Segment>>(emptyList())
        private set
    var teaserSegments by mutableStateOf<List<Segment>>(emptyList())
        private set
    val segments: List<Segment>
        get() = if (mode == EditMode.FULL) fullSegments else teaserSegments

    private fun setSegments(v: List<Segment>) {
        if (mode == EditMode.FULL) fullSegments = v else teaserSegments = v
    }

    private val undoStack = ArrayDeque<List<Segment>>()
    var canUndo by mutableStateOf(false)
        private set

    // ---------- 분석 ----------
    var analysis by mutableStateOf<AnalysisResult?>(null)
        private set
    val analyzed: Boolean get() = analysis != null
    var faceTracks by mutableStateOf<List<FaceTrack>>(emptyList())
        private set
    var maskTimeline: MaskTimeline = MaskTimeline(emptyList())
        private set
    var analysisProgress by mutableStateOf<Float?>(null)
        private set
    var workStartedAt by mutableLongStateOf(0L)
        private set
    private var analysisJob: Job? = null
    private var analysisStop: AtomicBoolean? = null

    // ---------- 내보내기 ----------
    private var _settings by mutableStateOf(loadSettings())
    var settings: ExportSettings
        get() = _settings
        set(v) { _settings = v; saveSettings(v) }
    var exportProgress by mutableStateOf<Int?>(null)
        private set
    var exportLabel by mutableStateOf("")
        private set
    private var exportJob: Job? = null

    var message by mutableStateOf<String?>(null)

    val totalMs: Long get() = segments.sumOf { it.lengthMs }
    val busy: Boolean get() = analysisJob != null || exportJob != null

    /** 화면용 (상태 값 기반이라 바뀌면 다시 그려짐) */
    fun busyForUi(): Boolean = analysisProgress != null || exportProgress != null

    // ---------- 불러오기 ----------

    fun load(uri: Uri) {
        if (busy) { message = "작업이 끝난 뒤에 바꿀 수 있어요"; return }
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
            if (rotation == 90 || rotation == 270) {
                displayWidth = h; displayHeight = w
            } else {
                displayWidth = w; displayHeight = h
            }
            mode = EditMode.FULL
            fullSegments = listOf(Segment(0, dur))
            teaserSegments = emptyList()
            resetAnalysis()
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
        if (busy) { message = "작업 중에는 닫을 수 없어요"; return }
        resetAnalysis()
        player.stop()
        player.clearMediaItems()
        sourceUri = null
        fullSegments = emptyList()
        teaserSegments = emptyList()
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
        if (sourceUri == null) return
        if (segments.isEmpty()) {
            player.stop()
            player.clearMediaItems()
            return
        }
        val (idx, off) = locate(globalMs)
        player.setMediaItems(segments.map(::mediaItemFor), idx, off)
        player.prepare()
    }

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
        if (segments.isEmpty()) return
        if (player.isPlaying) {
            player.pause()
        } else {
            if (globalPositionMs() >= totalMs - 50) seekTo(0)
            player.play()
        }
    }

    fun switchMode(m: EditMode) {
        if (m == mode) return
        if (m == EditMode.TEASER && teaserSegments.isEmpty()) {
            if (!analyzed) {
                message = "먼저 '분석하기'를 해 주세요 (가리기 탭)"
            } else {
                teaserSegments = buildTeaser()
                if (teaserSegments.isEmpty()) message = "뚜렷한 장면을 찾지 못했어요"
            }
        }
        player.pause()
        mode = m
        undoStack.clear()
        canUndo = false
        rebuildPlayer(0)
    }

    private fun buildTeaser(): List<Segment> {
        val a = analysis ?: return emptyList()
        return TeaserBuilder.build(fullSegments, sourceDurationMs, a)
    }

    fun regenerateTeaser() {
        if (!analyzed) return
        val next = buildTeaser()
        if (mode == EditMode.TEASER) commit(next, 0) else teaserSegments = next
        message = if (next.isEmpty()) "뚜렷한 장면을 찾지 못했어요" else "미리보기판을 다시 뽑았어요 (${next.size}컷)"
    }

    // ---------- 컷편집 ----------

    private fun commit(newSegments: List<Segment>, keepGlobalMs: Long) {
        undoStack.addLast(segments)
        if (undoStack.size > 50) undoStack.removeFirst()
        canUndo = true
        setSegments(newSegments)
        rebuildPlayer(keepGlobalMs)
    }

    fun split() {
        if (segments.isEmpty()) return
        val g = globalPositionMs()
        val (i, off) = locate(g)
        val s = segments[i]
        if (off < MIN_PIECE_MS || s.lengthMs - off < MIN_PIECE_MS) {
            message = "구간 끝에 너무 가까워서 나눌 수 없어요"
            return
        }
        val cut = s.startMs + off
        commit(segments.toMutableList().apply {
            set(i, Segment(s.startMs, cut))
            add(i + 1, Segment(cut, s.endMs))
        }, g)
    }

    fun trimFront() {
        if (segments.isEmpty()) return
        val g = globalPositionMs()
        val (i, off) = locate(g)
        val s = segments[i]
        if (off < MIN_PIECE_MS || s.lengthMs - off < MIN_PIECE_MS) {
            message = "자를 부분이 너무 짧아요"; return
        }
        commit(segments.toMutableList().apply { set(i, Segment(s.startMs + off, s.endMs)) }, g - off)
    }

    fun trimBack() {
        if (segments.isEmpty()) return
        val g = globalPositionMs()
        val (i, off) = locate(g)
        val s = segments[i]
        if (off < MIN_PIECE_MS || s.lengthMs - off < MIN_PIECE_MS) {
            message = "자를 부분이 너무 짧아요"; return
        }
        commit(segments.toMutableList().apply { set(i, Segment(s.startMs, s.startMs + off)) }, g - off)
    }

    fun deleteSegment() {
        if (segments.size <= 1) {
            message = "구간이 하나뿐이라 지울 수 없어요. 먼저 나누기를 해 주세요"
            return
        }
        val (i, _) = locate(globalPositionMs())
        val before = segments.take(i).sumOf { it.lengthMs }
        commit(segments.toMutableList().apply { removeAt(i) }, before)
    }

    fun undo() {
        val prev = undoStack.removeLastOrNull() ?: return
        canUndo = undoStack.isNotEmpty()
        val g = globalPositionMs()
        setSegments(prev)
        rebuildPlayer(g)
    }

    // ---------- 분석 (얼굴 + 움직임 + 소리, 한 번에) ----------

    private fun resetAnalysis() {
        analysisJob?.cancel()
        analysisJob = null
        analysisProgress = null
        analysis = null
        setTracks(emptyList())
    }

    private fun setTracks(list: List<FaceTrack>) {
        faceTracks = list
        maskTimeline = MaskTimeline(list)
    }

    fun analyze() {
        val uri = sourceUri ?: return
        if (busy) return
        player.pause()
        val app = getApplication<Application>()
        analysisProgress = 0f
        workStartedAt = SystemClock.elapsedRealtime()
        WorkService.begin(app, "분석 중")
        val stop = AtomicBoolean(false)
        analysisStop = stop
        analysisJob = viewModelScope.launch {
            var vp = 0f
            var ap = 0f
            fun report() {
                if (stop.get()) return // 취소된 뒤 늦게 들어온 진행률은 무시
                val p = vp * 0.85f + ap * 0.15f
                analysisProgress = p
                WorkService.update("분석 중", (p * 100).toInt())
            }
            try {
                val video = async {
                    VideoAnalyzer.analyze(
                        app, uri, rotation, displayWidth, displayHeight, sourceDurationMs, stop,
                    ) { p -> vp = p; report() }
                }
                val audio = async {
                    try {
                        AudioAnalyzer.analyze(app, uri, sourceDurationMs, stop) { p -> ap = p; report() }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        FloatArray(0) // 소리 분석 실패해도 움직임만으로 진행
                    }
                }
                val (tracks, mt, mv) = video.await()
                if (stop.get()) return@launch
                val voice = audio.await()
                val numbered = tracks.sortedByDescending { it.durationMs }
                    .mapIndexed { i, t -> t.copy(id = i + 1) }
                val result = AnalysisResult(numbered, mt, mv, voice)
                analysis = result
                setTracks(numbered)
                teaserSegments = TeaserBuilder.build(fullSegments, sourceDurationMs, result)
                val took = formatElapsed(SystemClock.elapsedRealtime() - workStartedAt)
                message = "분석 끝 ($took) · 얼굴 ${numbered.size}개 · 미리보기 ${teaserSegments.size}컷"
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                message = "분석 실패: ${e.message}"
            } finally {
                // 취소로 이미 정리됐으면(다른 분석이 새로 시작됐을 수도) 건드리지 않음
                if (analysisStop === stop) {
                    analysisStop = null
                    analysisProgress = null
                    analysisJob = null
                    WorkService.end()
                }
            }
        }
    }

    /** 즉시 멈춤: 화면·알림은 바로 정리하고, 돌던 스레드는 다음 확인 지점에서 빠져나감 */
    fun cancelAnalysis() {
        analysisStop?.set(true)
        analysisJob?.cancel()
        analysisStop = null
        analysisJob = null
        analysisProgress = null
        WorkService.end()
        message = "분석을 취소했어요"
    }

    fun setTrackEnabled(id: Int, enabled: Boolean) {
        setTracks(faceTracks.map { if (it.id == id) it.copy(enabled = enabled) else it })
    }

    fun setAllTracks(enabled: Boolean) {
        setTracks(faceTracks.map { it.copy(enabled = enabled) })
    }

    fun jumpToTrack(id: Int) {
        val t = faceTracks.firstOrNull { it.id == id } ?: return
        var acc = 0L
        for (s in segments) {
            if (t.firstMs < s.endMs) {
                seekTo(acc + (t.firstMs - s.startMs).coerceAtLeast(0))
                return
            }
            acc += s.lengthMs
        }
    }

    // ---------- 설정 저장 ----------

    private fun loadSettings(): ExportSettings {
        fun <T : Enum<T>> e(key: String, values: Array<T>, def: T): T =
            values.firstOrNull { it.name == prefs.getString(key, null) } ?: def
        return ExportSettings(
            resolution = e("res", Resolution.entries.toTypedArray(), Resolution.ORIGINAL),
            quality = e("q", Quality.entries.toTypedArray(), Quality.NORMAL),
            keepAudio = prefs.getBoolean("audio", true),
            maskFaces = prefs.getBoolean("mask", true),
            maskStyle = e("mstyle", MaskStyle.entries.toTypedArray(), MaskStyle.PIXEL),
            maskStrength = e("mstr", MaskStrength.entries.toTypedArray(), MaskStrength.MEDIUM),
            saveTarget = e("target", SaveTarget.entries.toTypedArray(), SaveTarget.GALLERY),
            folderUri = prefs.getString("folder", null),
            version = e("ver", OutputVersion.entries.toTypedArray(), OutputVersion.FULL),
        )
    }

    private fun saveSettings(s: ExportSettings) {
        prefs.edit()
            .putString("res", s.resolution.name)
            .putString("q", s.quality.name)
            .putBoolean("audio", s.keepAudio)
            .putBoolean("mask", s.maskFaces)
            .putString("mstyle", s.maskStyle.name)
            .putString("mstr", s.maskStrength.name)
            .putString("target", s.saveTarget.name)
            .putString("folder", s.folderUri)
            .putString("ver", s.version.name)
            .apply()
    }

    fun setFolder(uri: Uri) {
        try {
            getApplication<Application>().contentResolver.takePersistableUriPermission(
                uri, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
            )
        } catch (_: Exception) {}
        settings = settings.copy(folderUri = uri.toString(), saveTarget = SaveTarget.FOLDER)
    }

    // ---------- 내보내기 ----------

    fun outputSizeNow(): Pair<Int, Int> = outputSize(displayWidth, displayHeight, settings.resolution)

    private fun segmentsFor(v: OutputVersion): List<List<Segment>> = when (v) {
        OutputVersion.FULL -> listOf(fullSegments)
        OutputVersion.TEASER -> listOf(teaserSegments)
        OutputVersion.BOTH -> listOf(fullSegments, teaserSegments)
    }

    fun estimatedMb(): Float {
        val (w, h) = outputSizeNow()
        val bits = bitrateFor(w, h, settings.quality).toDouble() + if (settings.keepAudio) 128_000.0 else 0.0
        val ms = segmentsFor(settings.version).sumOf { list -> list.sumOf { it.lengthMs } }
        return (bits * ms / 1000.0 / 8.0 / 1_000_000.0).toFloat()
    }

    fun startExport() {
        if (sourceUri == null || busy) return
        val s = settings
        if (s.version != OutputVersion.FULL && teaserSegments.isEmpty()) {
            message = "미리보기판이 비어 있어요. 분석 후 미리보기판 탭을 확인해 주세요"
            return
        }
        if (s.saveTarget == SaveTarget.FOLDER && s.folderUri == null) {
            message = "저장할 폴더를 먼저 골라 주세요"
            return
        }
        player.pause()
        val app = getApplication<Application>()
        val base = s.fileName.ifBlank { "ave_" + System.currentTimeMillis() / 1000 }
        val jobs = when (s.version) {
            OutputVersion.FULL -> listOf(Triple("풀버전", fullSegments, base))
            OutputVersion.TEASER -> listOf(Triple("미리보기판", teaserSegments, "${base}_preview"))
            OutputVersion.BOTH -> listOf(
                Triple("풀버전", fullSegments, base),
                Triple("미리보기판", teaserSegments, "${base}_preview"),
            )
        }
        workStartedAt = SystemClock.elapsedRealtime()
        exportProgress = 0
        WorkService.begin(app, "만드는 중")
        exportJob = viewModelScope.launch {
            var saved = 0
            try {
                jobs.forEachIndexed { i, (label, segs, name) ->
                    exportLabel = if (jobs.size > 1) "$label (${i + 1}/${jobs.size})" else label
                    val out = File(app.cacheDir, "export_${System.currentTimeMillis()}.mp4")
                    try {
                        runTransformer(segs, s, out) { p ->
                            exportProgress = p
                            WorkService.update("만드는 중 · $exportLabel", p)
                        }
                        if (saveOutput(out, s, name)) saved++
                    } finally {
                        out.delete()
                    }
                }
                val took = formatElapsed(SystemClock.elapsedRealtime() - workStartedAt)
                message = if (saved == jobs.size) "저장했어요 ✓ ($took)" else "일부 저장에 실패했어요"
            } catch (e: CancellationException) {
                message = "취소했어요"
                throw e
            } catch (e: ExportException) {
                message = "만들기 실패: ${e.errorCodeName}"
            } catch (e: Exception) {
                message = "만들기 실패: ${e.message}"
            } finally {
                if (exportJob === coroutineContext[Job]) {
                    exportProgress = null
                    exportJob = null
                    WorkService.end()
                }
            }
        }
    }

    fun cancelExport() {
        exportJob?.cancel()
        exportJob = null
        exportProgress = null
        WorkService.end()
    }

    private suspend fun runTransformer(
        segs: List<Segment>,
        s: ExportSettings,
        outFile: File,
        onProgress: (Int) -> Unit,
    ) {
        val app = getApplication<Application>()
        val (w, h) = outputSizeNow()
        val videoEffects: List<Effect> =
            if (s.resolution.shortSide != null && (w != displayWidth || h != displayHeight)) {
                listOf(Presentation.createForWidthAndHeight(w, h, Presentation.LAYOUT_SCALE_TO_FIT))
            } else emptyList()
        val mask = maskTimeline
        val useMask = s.maskFaces && analyzed && !mask.isEmpty
        val edited = segs.map { seg ->
            val effects: List<Effect> =
                if (useMask) listOf<Effect>(MosaicEffect(seg.startMs, mask, s.maskStyle, s.maskStrength)) + videoEffects
                else videoEffects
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

        var transformer: Transformer? = null
        val poll = viewModelScope.launch {
            val holder = ProgressHolder()
            while (isActive) {
                val t = transformer
                if (t != null && t.getProgress(holder) == Transformer.PROGRESS_STATE_AVAILABLE) {
                    onProgress(holder.progress)
                }
                delay(300)
            }
        }
        try {
            suspendCancellableCoroutine<Unit> { cont ->
                val t = Transformer.Builder(app)
                    .setVideoMimeType(MimeTypes.VIDEO_H264)
                    .setEncoderFactory(encoderFactory)
                    .addListener(object : Transformer.Listener {
                        override fun onCompleted(composition: Composition, exportResult: ExportResult) {
                            if (cont.isActive) cont.resume(Unit)
                        }

                        override fun onError(
                            composition: Composition,
                            exportResult: ExportResult,
                            exportException: ExportException,
                        ) {
                            if (cont.isActive) cont.resumeWithException(exportException)
                        }
                    })
                    .build()
                transformer = t
                cont.invokeOnCancellation { t.cancel() }
                t.start(composition, outFile.absolutePath)
            }
        } finally {
            poll.cancel()
        }
    }

    private suspend fun saveOutput(file: File, s: ExportSettings, name: String): Boolean =
        withContext(Dispatchers.IO) {
            val resolver = getApplication<Application>().contentResolver
            try {
                if (s.saveTarget == SaveTarget.FOLDER && s.folderUri != null) {
                    val tree = Uri.parse(s.folderUri)
                    val parent = DocumentsContract.buildDocumentUriUsingTree(
                        tree, DocumentsContract.getTreeDocumentId(tree),
                    )
                    val doc = DocumentsContract.createDocument(resolver, parent, "video/mp4", "$name.mp4")
                        ?: return@withContext false
                    resolver.openOutputStream(doc, "w")?.use { out ->
                        file.inputStream().use { it.copyTo(out) }
                    } ?: return@withContext false
                } else {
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
            }
        }

    override fun onCleared() {
        analysisJob?.cancel()
        exportJob?.cancel()
        WorkService.end()
        player.release()
    }
}
