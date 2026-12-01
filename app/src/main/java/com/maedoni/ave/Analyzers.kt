package com.maedoni.ave

import android.content.Context
import android.graphics.RectF
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.face.FaceDetection
import com.google.mlkit.vision.face.FaceDetectorOptions
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.ShortBuffer
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/** 분석 결과 전체. 얼굴 가리기와 미리보기판이 같이 쓴다. */
class AnalysisResult(
    val faceTracks: List<FaceTrack>,
    val motionTimesMs: LongArray,
    val motion: FloatArray,
    /** 100ms 단위 여성 음역대 목소리 강도 */
    val voice: FloatArray,
)

// ===================== 영상: 얼굴 + 움직임 (구간 나눠 병렬) =====================

object VideoAnalyzer {
    private const val STEP_WITH_FACE_US = 150_000L   // 얼굴이 보이는 동안: 초당 약 7번
    private const val STEP_NO_FACE_US = 300_000L     // 얼굴이 없을 때: 초당 약 3번 (속도↑)

    private class Partial(
        val detections: List<Pair<Long, List<RectF>>>,
        val motion: List<Pair<Long, Float>>,
    )

    suspend fun analyze(
        context: Context,
        uri: Uri,
        rotation: Int,
        displayW: Int,
        displayH: Int,
        durationMs: Long,
        stop: AtomicBoolean,
        onProgress: (Float) -> Unit,
    ): Triple<List<FaceTrack>, LongArray, FloatArray> {
        val workers = when {
            durationMs < 60_000 -> 1
            durationMs < 10 * 60_000 -> 2
            else -> 3
        }
        val parts = try {
            runParallel(context, uri, rotation, displayW, displayH, durationMs, workers, stop, onProgress)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (workers == 1 || stop.get()) throw e
            // 디코더를 여러 개 못 여는 기기면 하나로 다시
            runParallel(context, uri, rotation, displayW, displayH, durationMs, 1, stop, onProgress)
        }

        val detections = parts.flatMap { it.detections }.sortedBy { it.first }
        val tracker = SimpleTracker()
        detections.forEach { (ms, rects) -> tracker.add(ms, rects) }

        val motion = parts.flatMap { it.motion }.sortedBy { it.first }
        return Triple(
            tracker.result(),
            LongArray(motion.size) { motion[it].first },
            FloatArray(motion.size) { motion[it].second },
        )
    }

    private suspend fun runParallel(
        context: Context, uri: Uri, rotation: Int, displayW: Int, displayH: Int,
        durationMs: Long, workers: Int, stop: AtomicBoolean, onProgress: (Float) -> Unit,
    ): List<Partial> = coroutineScope {
        val chunkUs = durationMs * 1000 / workers
        val progress = FloatArray(workers)
        (0 until workers).map { w ->
            async(Dispatchers.Default) {
                val start = w * chunkUs
                val end = if (w == workers - 1) Long.MAX_VALUE else (w + 1) * chunkUs
                scanRange(context, uri, rotation, start, end, stop) { p ->
                    progress[w] = p
                    onProgress(progress.average().toFloat())
                }
            }
        }.awaitAll()
    }

    private suspend fun scanRange(
        context: Context, uri: Uri, rotation: Int,
        startUs: Long, endUs: Long, stop: AtomicBoolean, onProgress: (Float) -> Unit,
    ): Partial = withContext(Dispatchers.Default) {
        val extractor = MediaExtractor()
        extractor.setDataSource(context, uri, null)
        var trackIndex = -1
        var format: MediaFormat? = null
        for (i in 0 until extractor.trackCount) {
            val f = extractor.getTrackFormat(i)
            if (f.getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true) {
                trackIndex = i; format = f; break
            }
        }
        if (format == null) {
            extractor.release()
            throw IllegalStateException("영상 트랙이 없어요")
        }
        extractor.selectTrack(trackIndex)
        extractor.seekTo(startUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
        val mime = format.getString(MediaFormat.KEY_MIME)!!
        val trackDurUs = if (format.containsKey(MediaFormat.KEY_DURATION)) format.getLong(MediaFormat.KEY_DURATION) else 0L
        val spanUs = ((if (endUs == Long.MAX_VALUE) trackDurUs else endUs) - startUs).coerceAtLeast(1)
        format.setInteger(
            MediaFormat.KEY_COLOR_FORMAT,
            MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible,
        )
        val codec = MediaCodec.createDecoderByType(mime)
        // 조각마다 전용 스레드 → 얼굴 검출이 서로 기다리지 않고 진짜 동시에 돈다
        val detectExecutor = Executors.newSingleThreadExecutor()
        val detector = FaceDetection.getClient(
            FaceDetectorOptions.Builder()
                .setPerformanceMode(FaceDetectorOptions.PERFORMANCE_MODE_ACCURATE)
                .setMinFaceSize(0.05f)
                .setExecutor(detectExecutor)
                .build()
        )
        val detections = ArrayList<Pair<Long, List<RectF>>>()
        val motion = ArrayList<Pair<Long, Float>>()
        var prevGrid: IntArray? = null
        val info = MediaCodec.BufferInfo()
        var inputDone = false
        var nextSampleUs = startUs

        try {
            codec.configure(format, null, null, 0)
            codec.start()
            loop@ while (true) {
                ensureActive()
                if (stop.get()) throw CancellationException("취소")
                if (!inputDone) {
                    val inIdx = codec.dequeueInputBuffer(5_000)
                    if (inIdx >= 0) {
                        val buf = codec.getInputBuffer(inIdx)!!
                        val size = extractor.readSampleData(buf, 0)
                        val t = extractor.sampleTime
                        // 맡은 구간 + 여유 1초를 넘으면 입력 종료
                        if (size < 0 || (endUs != Long.MAX_VALUE && t > endUs + 1_000_000)) {
                            codec.queueInputBuffer(inIdx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            codec.queueInputBuffer(inIdx, 0, size, t, 0)
                            extractor.advance()
                        }
                    }
                }
                val outIdx = codec.dequeueOutputBuffer(info, 5_000)
                if (outIdx < 0) continue@loop
                val pts = info.presentationTimeUs
                val eos = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                if (pts >= endUs) {
                    codec.releaseOutputBuffer(outIdx, false)
                    break@loop
                }
                if (info.size > 0 && pts >= startUs && pts >= nextSampleUs) {
                    val image = try { codec.getOutputImage(outIdx) } catch (e: Exception) { null }
                    var foundFace = false
                    if (image != null) {
                        // 움직임: 밝기 격자 비교
                        val grid = lumaGrid(image)
                        val prev = prevGrid
                        if (grid != null && prev != null) {
                            var sum = 0L
                            for (i in grid.indices) sum += abs(grid[i] - prev[i])
                            motion.add(pts / 1000 to sum.toFloat() / grid.size)
                        }
                        prevGrid = grid

                        // 얼굴: 긴 변 720px로 줄인 사본으로 검출 (원본 그대로 넣는 것보다 몇 배 빠름)
                        val small = SmallFrame.from(image, 720)
                        val rects: List<RectF> = if (small == null) emptyList() else {
                        val input = InputImage.fromByteArray(
                            small.nv21, small.width, small.height, rotation, InputImage.IMAGE_FORMAT_NV21,
                        )
                        val faces = Tasks.await(detector.process(input))
                        val normW = (if (rotation % 180 == 0) small.width else small.height).toFloat()
                        val normH = (if (rotation % 180 == 0) small.height else small.width).toFloat()
                        faces.map { f ->
                            val b = f.boundingBox
                            RectF(
                                (b.left / normW).coerceIn(0f, 1f),
                                (b.top / normH).coerceIn(0f, 1f),
                                (b.right / normW).coerceIn(0f, 1f),
                                (b.bottom / normH).coerceIn(0f, 1f),
                            )
                        }
                        }
                        detections.add(pts / 1000 to rects)
                        foundFace = rects.isNotEmpty()
                    }
                    nextSampleUs = pts + if (foundFace) STEP_WITH_FACE_US else STEP_NO_FACE_US
                    onProgress(((pts - startUs).toFloat() / spanUs).coerceIn(0f, 1f))
                }
                codec.releaseOutputBuffer(outIdx, false)
                if (eos) break@loop
            }
        } finally {
            try { codec.stop() } catch (_: Exception) {}
            codec.release()
            extractor.release()
            detector.close()
            detectExecutor.shutdown()
        }
        onProgress(1f)
        Partial(detections, motion)
    }

    /** Y(밝기) 평면에서 48x27 점을 뽑는다 */
    private fun lumaGrid(image: android.media.Image): IntArray? {
        return try {
            val plane = image.planes[0]
            val buf = plane.buffer
            val rowStride = plane.rowStride
            val pixStride = plane.pixelStride
            val w = image.width
            val h = image.height
            val gx = 48
            val gy = 27
            IntArray(gx * gy) { i ->
                val x = (i % gx) * w / gx + w / (gx * 2)
                val y = (i / gx) * h / gy + h / (gy * 2)
                buf.get(y * rowStride + x * pixStride).toInt() and 0xFF
            }
        } catch (e: Exception) {
            null
        }
    }
}

// ===================== 소리: 여성 음역대 목소리 강도 =====================

object AudioAnalyzer {
    /** 100ms마다 하나: 높은 음(약 180Hz 이상)의 유성음 크기. 남자 목소리는 대부분 걸러진다. */
    suspend fun analyze(
        context: Context,
        uri: Uri,
        durationMs: Long,
        stop: AtomicBoolean,
        onProgress: (Float) -> Unit,
    ): FloatArray = withContext(Dispatchers.Default) {
        val extractor = MediaExtractor()
        extractor.setDataSource(context, uri, null)
        var format: MediaFormat? = null
        for (i in 0 until extractor.trackCount) {
            val f = extractor.getTrackFormat(i)
            if (f.getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true) {
                extractor.selectTrack(i); format = f; break
            }
        }
        if (format == null) {
            extractor.release()
            onProgress(1f)
            return@withContext FloatArray(0)
        }
        val codec = MediaCodec.createDecoderByType(format.getString(MediaFormat.KEY_MIME)!!)
        val out = FloatList()
        val info = MediaCodec.BufferInfo()
        var inputDone = false
        var sampleRate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
        var channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
        val durUs = (durationMs * 1000).coerceAtLeast(1)

        var analyzer = BinAnalyzer(sampleRate)
        var decim = analyzer.factor
        var acc = 0f
        var accN = 0

        try {
            codec.configure(format, null, null, 0)
            codec.start()
            while (true) {
                ensureActive()
                if (stop.get()) throw CancellationException("취소")
                if (!inputDone) {
                    val inIdx = codec.dequeueInputBuffer(5_000)
                    if (inIdx >= 0) {
                        val buf = codec.getInputBuffer(inIdx)!!
                        val size = extractor.readSampleData(buf, 0)
                        if (size < 0) {
                            codec.queueInputBuffer(inIdx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            codec.queueInputBuffer(inIdx, 0, size, extractor.sampleTime, 0)
                            extractor.advance()
                        }
                    }
                }
                val outIdx = codec.dequeueOutputBuffer(info, 5_000)
                if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    val f = codec.outputFormat
                    sampleRate = f.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                    channels = f.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                    analyzer = BinAnalyzer(sampleRate)
                    decim = analyzer.factor
                    continue
                }
                if (outIdx < 0) continue
                if (info.size > 0) {
                    val bb: ByteBuffer = codec.getOutputBuffer(outIdx)!!
                    bb.position(info.offset)
                    bb.limit(info.offset + info.size)
                    val sb: ShortBuffer = bb.order(ByteOrder.nativeOrder()).asShortBuffer()
                    val frames = sb.remaining() / channels
                    for (fIdx in 0 until frames) {
                        var mono = 0f
                        for (c in 0 until channels) mono += sb.get(fIdx * channels + c)
                        acc += mono / channels / 32768f
                        accN++
                        if (accN == decim) {
                            analyzer.push(acc / accN, out)
                            acc = 0f; accN = 0
                        }
                    }
                    onProgress((info.presentationTimeUs.toFloat() / durUs).coerceIn(0f, 1f))
                }
                codec.releaseOutputBuffer(outIdx, false)
                if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
            }
        } finally {
            try { codec.stop() } catch (_: Exception) {}
            codec.release()
            extractor.release()
        }
        onProgress(1f)
        out.toArray()
    }

    /** 약 8kHz로 줄인 신호를 100ms씩 모아 강도를 계산 */
    private class BinAnalyzer(sampleRate: Int) {
        val factor = max(1, sampleRate / 8000)
        private val rate = sampleRate / factor
        private val binLen = rate / 10
        private val buf = FloatArray(binLen)
        private var n = 0
        private val win = min(512, binLen)
        private val minLag = max(2, rate / 1000)   // 1000Hz
        private val maxLag = min(win - 1, rate / 180) // 180Hz

        fun push(x: Float, out: FloatList) {
            buf[n++] = x
            if (n == binLen) {
                out.add(score())
                n = 0
            }
        }

        private fun score(): Float {
            var e = 0.0
            for (v in buf) e += v * v
            val rms = sqrt(e / binLen).toFloat()
            if (rms < 0.003f) return 0f
            // 정규화 자기상관으로 높은 음 유성음인지 판별
            var best = 0f
            for (lag in minLag..maxLag) {
                var xy = 0f; var xx = 0f; var yy = 0f
                for (i in 0 until win - lag) {
                    val a = buf[i]; val b = buf[i + lag]
                    xy += a * b; xx += a * a; yy += b * b
                }
                val r = if (xx > 0f && yy > 0f) xy / sqrt(xx * yy) else 0f
                if (r > best) best = r
            }
            return if (best > 0.55f) rms * best else 0f
        }
    }
}

/** 크기 자동으로 늘어나는 FloatArray */
class FloatList {
    private var data = FloatArray(1024)
    var size = 0
        private set

    fun add(v: Float) {
        if (size == data.size) data = data.copyOf(size * 2)
        data[size++] = v
    }

    fun toArray(): FloatArray = data.copyOf(size)
}

// ===================== 미리보기판 자동 구성 =====================

object TeaserBuilder {
    private const val BIN_MS = 500L

    /**
     * 강도가 치솟기 '직전'까지만 보여주는 짧은 클립들.
     * 약한 장면 → 센 장면 순서로 배치해서, 마지막이 가장 센 정점 바로 앞에서 끊긴다.
     */
    fun build(full: List<Segment>, durationMs: Long, a: AnalysisResult): List<Segment> {
        val nBins = (durationMs / BIN_MS + 1).toInt()
        if (nBins < 10) return emptyList()

        val voice = FloatArray(nBins)
        if (a.voice.isNotEmpty()) {
            for (b in 0 until nBins) {
                var s = 0f; var c = 0
                for (k in 0 until 5) {
                    val i = b * 5 + k
                    if (i < a.voice.size) { s += a.voice[i]; c++ }
                }
                voice[b] = if (c > 0) s / c else 0f
            }
        }
        val motion = FloatArray(nBins)
        run {
            val sums = FloatArray(nBins); val cnt = IntArray(nBins)
            for (i in a.motionTimesMs.indices) {
                val b = (a.motionTimesMs[i] / BIN_MS).toInt().coerceIn(0, nBins - 1)
                sums[b] += a.motion[i]; cnt[b]++
            }
            var last = 0f
            for (b in 0 until nBins) {
                if (cnt[b] > 0) last = sums[b] / cnt[b]
                motion[b] = last
            }
        }
        normalize(voice); normalize(motion)
        val hasVoice = voice.any { it > 0f }
        val raw = FloatArray(nBins) { if (hasVoice) 0.65f * voice[it] + 0.35f * motion[it] else motion[it] }
        val score = smooth(raw, 5)

        // 편집에서 잘라낸 부분은 쓰지 않음
        for (b in 0 until nBins) {
            val t = b * BIN_MS + BIN_MS / 2
            if (full.none { t >= it.startMs && t < it.endMs }) score[b] = -1f
        }

        // 정점 찾기
        val peaks = (4 until nBins - 4).filter { b ->
            score[b] > 0.05f && (1..4).all { k -> score[b] >= score[b - k] && score[b] >= score[b + k] }
        }.sortedByDescending { score[it] }

        val want = (durationMs / 240_000L).toInt().coerceIn(4, 10)
        val chosen = ArrayList<Int>()
        for (p in peaks) {
            if (chosen.all { abs(it - p) * BIN_MS >= 30_000 }) chosen.add(p)
            if (chosen.size == want) break
        }
        if (chosen.isEmpty()) return emptyList()

        // 약한 것부터 센 것 순서, 센 정점일수록 조금 더 길게 (2~3.5초)
        val ordered = chosen.sortedBy { score[it] }
        val clips = ArrayList<Segment>()
        ordered.forEachIndexed { rank, p ->
            val peakMs = p * BIN_MS + BIN_MS / 2
            val seg = full.firstOrNull { peakMs >= it.startMs && peakMs < it.endMs } ?: return@forEachIndexed
            val len = 2000L + 1500L * rank / max(1, ordered.size - 1)
            val end = (peakMs - 300).coerceAtMost(seg.endMs)
            val start = (end - len).coerceAtLeast(seg.startMs)
            if (end - start >= 1000) clips.add(Segment(start, end))
        }
        return clips
    }

    private fun normalize(x: FloatArray) {
        val sorted = x.sortedArray()
        val p95 = sorted[(sorted.size * 0.95).toInt().coerceIn(0, sorted.size - 1)]
        if (p95 <= 0f) { x.fill(0f); return }
        for (i in x.indices) x[i] = (x[i] / p95).coerceIn(0f, 1.5f)
    }

    private fun smooth(x: FloatArray, w: Int): FloatArray {
        val out = FloatArray(x.size)
        for (i in x.indices) {
            var s = 0f; var c = 0
            for (k in -w / 2..w / 2) {
                val j = i + k
                if (j in x.indices) { s += x[j]; c++ }
            }
            out[i] = s / c
        }
        return out
    }
}

/** 디코더 출력(YUV)을 정해진 크기 이하의 NV21로 줄여 복사 */
class SmallFrame(val nv21: ByteArray, val width: Int, val height: Int) {
    companion object {
        fun from(image: android.media.Image, maxSide: Int): SmallFrame? = try {
            val w = image.width
            val h = image.height
            val step = max(1, (max(w, h) + maxSide - 1) / maxSide)
            val ow = (w / step) and 1.inv()
            val oh = (h / step) and 1.inv()
            val out = ByteArray(ow * oh * 3 / 2)
            val yP = image.planes[0]
            val uP = image.planes[1]
            val vP = image.planes[2]
            val yB = yP.buffer; val uB = uP.buffer; val vB = vP.buffer
            val yRow = yP.rowStride; val yPix = yP.pixelStride
            val uRow = uP.rowStride; val uPix = uP.pixelStride
            val vRow = vP.rowStride; val vPix = vP.pixelStride
            for (y in 0 until oh) {
                val row = y * step * yRow
                val o = y * ow
                for (x in 0 until ow) out[o + x] = yB.get(row + x * step * yPix)
            }
            val base = ow * oh
            for (y in 0 until oh / 2) {
                val sy = y * step
                val o = base + y * ow
                for (x in 0 until ow / 2) {
                    val sx = x * step
                    out[o + 2 * x] = vB.get(sy * vRow + sx * vPix)
                    out[o + 2 * x + 1] = uB.get(sy * uRow + sx * uPix)
                }
            }
            SmallFrame(out, ow, oh)
        } catch (e: Exception) {
            null
        }
    }
}
