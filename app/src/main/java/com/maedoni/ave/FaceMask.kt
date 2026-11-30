package com.maedoni.ave

import android.content.Context
import android.graphics.RectF
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.opengl.GLES20
import androidx.annotation.OptIn
import androidx.media3.common.VideoFrameProcessingException
import androidx.media3.common.util.GlProgram
import androidx.media3.common.util.GlUtil
import androidx.media3.common.util.Size
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.BaseGlShaderProgram
import androidx.media3.effect.GlEffect
import androidx.media3.effect.GlShaderProgram
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.face.FaceDetection
import com.google.mlkit.vision.face.FaceDetectorOptions
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

// ===================== 데이터 =====================

/** 한 사람의 얼굴이 연속으로 잡힌 기록. 박스는 0~1 정규화 좌표(왼쪽 위 원점). */
data class FaceTrack(
    val id: Int,
    val timesMs: LongArray,
    val boxes: List<RectF>,
    val enabled: Boolean = true,
) {
    val firstMs: Long get() = timesMs.first()
    val lastMs: Long get() = timesMs.last()
    val durationMs: Long get() = lastMs - firstMs

    /** 해당 시각의 (여유를 둔) 박스. 없으면 null */
    fun rectAt(ms: Long): RectF? {
        if (ms < firstMs - LEAD_MS || ms > lastMs + TAIL_MS) return null
        val pos = timesMs.binarySearch(ms)
        val raw: RectF = when {
            pos >= 0 -> boxes[pos]
            else -> {
                val ins = -pos - 1
                when {
                    ins <= 0 -> boxes.first()
                    ins >= timesMs.size -> boxes.last()
                    else -> {
                        val t0 = timesMs[ins - 1]
                        val t1 = timesMs[ins]
                        val a = boxes[ins - 1]
                        val b = boxes[ins]
                        if (t1 - t0 > MAX_GAP_MS) {
                            if (ms - t0 < t1 - ms) a else b
                        } else {
                            val f = (ms - t0).toFloat() / (t1 - t0)
                            RectF(
                                a.left + (b.left - a.left) * f,
                                a.top + (b.top - a.top) * f,
                                a.right + (b.right - a.right) * f,
                                a.bottom + (b.bottom - a.bottom) * f,
                            )
                        }
                    }
                }
            }
        }
        return pad(raw)
    }

    override fun equals(other: Any?): Boolean =
        other is FaceTrack && other.id == id && other.enabled == enabled && other.timesMs.contentEquals(timesMs)

    override fun hashCode(): Int = id * 31 + enabled.hashCode()

    companion object {
        const val LEAD_MS = 200L
        const val TAIL_MS = 300L
        const val MAX_GAP_MS = 800L

        /** 얼굴 박스는 머리카락·턱을 덜 덮으니 넉넉히 키운다 */
        fun pad(r: RectF): RectF {
            val w = r.width()
            val h = r.height()
            return RectF(
                (r.left - w * 0.30f).coerceIn(0f, 1f),
                (r.top - h * 0.40f).coerceIn(0f, 1f),
                (r.right + w * 0.30f).coerceIn(0f, 1f),
                (r.bottom + h * 0.25f).coerceIn(0f, 1f),
            )
        }
    }
}

/** 켜진 얼굴들의 시각별 가림 영역 */
class MaskTimeline(tracks: List<FaceTrack>) {
    private val active = tracks.filter { it.enabled }

    val isEmpty: Boolean get() = active.isEmpty()

    fun rectsAt(ms: Long): List<Pair<Int, RectF>> {
        val out = ArrayList<Pair<Int, RectF>>(4)
        for (t in active) {
            val r = t.rectAt(ms) ?: continue
            out.add(t.id to r)
        }
        if (out.size > MosaicEffect.MAX_RECTS) {
            out.sortByDescending { it.second.width() * it.second.height() }
            return out.subList(0, MosaicEffect.MAX_RECTS)
        }
        return out
    }
}

// ===================== 분석 (폰 안에서, 하드웨어 디코더 + ML Kit) =====================

object FaceAnalyzer {
    private const val SAMPLE_STEP_US = 150_000L // 초당 약 6~7번 검사

    suspend fun analyze(
        context: Context,
        uri: Uri,
        rotation: Int,
        displayW: Int,
        displayH: Int,
        durationMs: Long,
        onProgress: (Float) -> Unit,
    ): List<FaceTrack> = withContext(Dispatchers.Default) {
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
        val mime = format.getString(MediaFormat.KEY_MIME)!!
        format.setInteger(
            MediaFormat.KEY_COLOR_FORMAT,
            MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible,
        )
        val codec = MediaCodec.createDecoderByType(mime)
        codec.configure(format, null, null, 0)
        codec.start()

        val detector = FaceDetection.getClient(
            FaceDetectorOptions.Builder()
                .setPerformanceMode(FaceDetectorOptions.PERFORMANCE_MODE_ACCURATE)
                .setMinFaceSize(0.05f)
                .build()
        )
        val tracker = SimpleTracker()
        val durationUs = (durationMs * 1000).coerceAtLeast(1)
        val info = MediaCodec.BufferInfo()
        var inputDone = false
        var nextSampleUs = 0L

        try {
            while (true) {
                ensureActive()
                if (!inputDone) {
                    val inIdx = codec.dequeueInputBuffer(10_000)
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
                val outIdx = codec.dequeueOutputBuffer(info, 10_000)
                if (outIdx >= 0) {
                    val pts = info.presentationTimeUs
                    if (info.size > 0 && pts >= nextSampleUs) {
                        val image = try { codec.getOutputImage(outIdx) } catch (e: Exception) { null }
                        if (image != null) {
                            val input = InputImage.fromMediaImage(image, rotation)
                            val faces = Tasks.await(detector.process(input))
                            val iw = input.width.toFloat().let { if (rotation % 180 == 0) it else input.height.toFloat() }
                            val ih = input.height.toFloat().let { if (rotation % 180 == 0) it else input.width.toFloat() }
                            val normW = if (displayW > 0) displayW.toFloat() else iw
                            val normH = if (displayH > 0) displayH.toFloat() else ih
                            val rects = faces.map { f ->
                                val b = f.boundingBox
                                RectF(
                                    (b.left / normW).coerceIn(0f, 1f),
                                    (b.top / normH).coerceIn(0f, 1f),
                                    (b.right / normW).coerceIn(0f, 1f),
                                    (b.bottom / normH).coerceIn(0f, 1f),
                                )
                            }
                            tracker.add(pts / 1000, rects)
                        }
                        nextSampleUs = pts + SAMPLE_STEP_US
                        onProgress((pts.toFloat() / durationUs).coerceIn(0f, 1f))
                    }
                    codec.releaseOutputBuffer(outIdx, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
                }
            }
        } finally {
            try { codec.stop() } catch (_: Exception) {}
            codec.release()
            extractor.release()
            detector.close()
        }
        onProgress(1f)
        tracker.result()
    }
}

/** 이전 박스와 겹침/거리로 같은 얼굴을 이어 붙이는 단순 추적기 */
private class SimpleTracker {
    private class Building(val id: Int) {
        val times = ArrayList<Long>()
        val boxes = ArrayList<RectF>()
        val last: RectF get() = boxes.last()
        val lastMs: Long get() = times.last()
    }

    private val all = ArrayList<Building>()
    private var nextId = 1

    fun add(ms: Long, rects: List<RectF>) {
        val candidates = all.filter { ms - it.lastMs <= 1000 }.toMutableList()
        for (r in rects.sortedByDescending { it.width() * it.height() }) {
            var best: Building? = null
            var bestScore = 0f
            for (c in candidates) {
                val s = score(c.last, r)
                if (s > bestScore) { bestScore = s; best = c }
            }
            val target = if (best != null && bestScore > 0.15f) {
                candidates.remove(best); best
            } else {
                Building(nextId++).also { all.add(it) }
            }
            target.times.add(ms)
            target.boxes.add(r)
        }
    }

    private fun score(a: RectF, b: RectF): Float {
        val ix = max(0f, min(a.right, b.right) - max(a.left, b.left))
        val iy = max(0f, min(a.bottom, b.bottom) - max(a.top, b.top))
        val inter = ix * iy
        val union = a.width() * a.height() + b.width() * b.height() - inter
        val iou = if (union > 0) inter / union else 0f
        val dist = abs(a.centerX() - b.centerX()) + abs(a.centerY() - b.centerY())
        val near = (1f - dist / (a.width() + a.height()).coerceAtLeast(0.01f)).coerceAtLeast(0f) * 0.5f
        return max(iou, near)
    }

    fun result(): List<FaceTrack> = all.map {
        FaceTrack(it.id, it.times.toLongArray(), it.boxes.toList())
    }
}

// ===================== 모자이크 효과 (내보내기용 GPU 셰이더) =====================

/**
 * 구간 하나에 붙는 모자이크 효과.
 * 첫 프레임의 타임스탬프를 구간 시작으로 맞춰서 원본 시각을 계산한다.
 */
@OptIn(UnstableApi::class)
class MosaicEffect(
    private val segmentStartMs: Long,
    private val timeline: MaskTimeline,
) : GlEffect {
    override fun toGlShaderProgram(context: Context, useHdr: Boolean): GlShaderProgram =
        MosaicShaderProgram(segmentStartMs, timeline, useHdr)

    companion object {
        const val MAX_RECTS = 8
    }
}

@OptIn(UnstableApi::class)
private class MosaicShaderProgram(
    private val segmentStartMs: Long,
    private val timeline: MaskTimeline,
    useHdr: Boolean,
) : BaseGlShaderProgram(useHdr, 1) {

    private val glProgram: GlProgram = try {
        GlProgram(VERTEX, FRAGMENT)
    } catch (e: GlUtil.GlException) {
        throw VideoFrameProcessingException(e)
    }
    private var width = 1
    private var height = 1
    private var basePtsUs: Long = Long.MIN_VALUE

    init {
        glProgram.setBufferAttribute(
            "aFramePosition",
            GlUtil.getNormalizedCoordinateBounds(),
            GlUtil.HOMOGENEOUS_COORDINATE_VECTOR_SIZE,
        )
    }

    override fun configure(inputWidth: Int, inputHeight: Int): Size {
        width = inputWidth
        height = inputHeight
        return Size(inputWidth, inputHeight)
    }

    override fun drawFrame(inputTexId: Int, presentationTimeUs: Long) {
        if (basePtsUs == Long.MIN_VALUE) basePtsUs = presentationTimeUs
        val sourceMs = segmentStartMs + (presentationTimeUs - basePtsUs) / 1000
        val rects = timeline.rectsAt(sourceMs)
        try {
            glProgram.use()
            glProgram.setSamplerTexIdUniform("uTexSampler", inputTexId, 0)
            glProgram.setFloatsUniform("uTexSize", floatArrayOf(width.toFloat(), height.toFloat()))
            // 얼굴 크기에 비례한 칸 크기 (최소 12px)
            glProgram.setFloatUniform("uBlock", max(12f, min(width, height) / 28f))
            glProgram.setFloatUniform("uCount", rects.size.toFloat())
            for (i in 0 until MosaicEffect.MAX_RECTS) {
                val r = rects.getOrNull(i)?.second
                // GL 텍스처 좌표는 아래쪽이 0 → y 뒤집기
                val v = if (r != null) floatArrayOf(r.left, 1f - r.bottom, r.right, 1f - r.top)
                else floatArrayOf(0f, 0f, 0f, 0f)
                glProgram.setFloatsUniform("uRect$i", v)
            }
            glProgram.bindAttributesAndUniforms()
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
            GlUtil.checkGlError()
        } catch (e: GlUtil.GlException) {
            throw VideoFrameProcessingException(e, presentationTimeUs)
        }
    }

    override fun release() {
        super.release()
        try { glProgram.delete() } catch (_: GlUtil.GlException) {}
    }

    companion object {
        private const val VERTEX = """
attribute vec4 aFramePosition;
varying vec2 vTexSamplingCoord;
void main() {
  gl_Position = aFramePosition;
  vTexSamplingCoord = vec2(aFramePosition.x * 0.5 + 0.5, aFramePosition.y * 0.5 + 0.5);
}
"""
        private const val FRAGMENT = """
precision highp float;
uniform sampler2D uTexSampler;
uniform vec2 uTexSize;
uniform float uBlock;
uniform float uCount;
uniform vec4 uRect0;
uniform vec4 uRect1;
uniform vec4 uRect2;
uniform vec4 uRect3;
uniform vec4 uRect4;
uniform vec4 uRect5;
uniform vec4 uRect6;
uniform vec4 uRect7;
varying vec2 vTexSamplingCoord;

bool inside(vec4 r, vec2 p) {
  return p.x >= r.x && p.x <= r.z && p.y >= r.y && p.y <= r.w;
}

void main() {
  vec2 p = vTexSamplingCoord;
  bool hit = false;
  if (uCount > 0.5 && inside(uRect0, p)) hit = true;
  if (uCount > 1.5 && inside(uRect1, p)) hit = true;
  if (uCount > 2.5 && inside(uRect2, p)) hit = true;
  if (uCount > 3.5 && inside(uRect3, p)) hit = true;
  if (uCount > 4.5 && inside(uRect4, p)) hit = true;
  if (uCount > 5.5 && inside(uRect5, p)) hit = true;
  if (uCount > 6.5 && inside(uRect6, p)) hit = true;
  if (uCount > 7.5 && inside(uRect7, p)) hit = true;
  if (hit) {
    vec2 cell = vec2(uBlock) / uTexSize;
    p = (floor(p / cell) + 0.5) * cell;
  }
  gl_FragColor = texture2D(uTexSampler, p);
}
"""
    }
}
