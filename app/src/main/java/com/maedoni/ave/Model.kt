package com.maedoni.ave

/** 원본 영상의 한 구간. 편집은 원본을 건드리지 않고 이 목록만 바꾼다. */
data class Segment(val startMs: Long, val endMs: Long) {
    val lengthMs: Long get() = endMs - startMs
}

enum class EditMode(val label: String) { FULL("풀버전"), TEASER("미리보기판") }

enum class Resolution(val label: String, val shortSide: Int?) {
    ORIGINAL("원본", null),
    P1080("1080p", 1080),
    P720("720p", 720),
    P480("480p", 480),
}

enum class Quality(val label: String, val bitsPerPixel: Float) {
    HIGH("높음", 0.20f),
    NORMAL("보통", 0.12f),
    SMALL("저용량", 0.06f),
}

enum class SaveTarget(val label: String) {
    GALLERY("갤러리 (Movies/Ave)"),
    FOLDER("내가 고른 폴더 (갤러리에 안 보이게)"),
}

enum class MaskStyle(val label: String, val shaderMode: Float) {
    PIXEL("모자이크", 0f),
    BLUR("블러", 1f),
    BLACK("검은 박스", 2f),
}

enum class MaskStrength(val label: String, val divisor: Float) {
    WEAK("약하게", 40f),
    MEDIUM("보통", 26f),
    STRONG("세게", 14f),
}

enum class OutputVersion(val label: String) {
    FULL("풀버전"),
    TEASER("미리보기판"),
    BOTH("둘 다"),
}

data class ExportSettings(
    val resolution: Resolution = Resolution.ORIGINAL,
    val quality: Quality = Quality.NORMAL,
    val keepAudio: Boolean = true,
    val maskFaces: Boolean = true,
    val maskStyle: MaskStyle = MaskStyle.PIXEL,
    val maskStrength: MaskStrength = MaskStrength.MEDIUM,
    val saveTarget: SaveTarget = SaveTarget.GALLERY,
    val folderUri: String? = null,
    val version: OutputVersion = OutputVersion.FULL,
    val fileName: String = "",
)

/** 출력 해상도(짝수 맞춤)를 계산. 원본보다 키우지는 않는다. */
fun outputSize(srcW: Int, srcH: Int, res: Resolution): Pair<Int, Int> {
    if (srcW <= 0 || srcH <= 0) return 0 to 0
    val target = res.shortSide ?: return srcW to srcH
    val short = minOf(srcW, srcH)
    if (target >= short) return srcW to srcH
    val scale = target.toFloat() / short
    fun even(v: Float) = (Math.round(v / 2f) * 2).coerceAtLeast(2)
    return even(srcW * scale) to even(srcH * scale)
}

fun bitrateFor(w: Int, h: Int, quality: Quality): Int =
    (w.toLong() * h * 30 * quality.bitsPerPixel).toLong().coerceIn(500_000L, 60_000_000L).toInt()

fun formatTime(ms: Long): String {
    val totalSec = (ms.coerceAtLeast(0) / 1000)
    val h = totalSec / 3600
    val m = (totalSec % 3600) / 60
    val s = totalSec % 60
    val tenth = (ms.coerceAtLeast(0) % 1000) / 100
    return if (h > 0) "%d:%02d:%02d".format(h, m, s) else "%d:%02d.%d".format(m, s, tenth)
}

fun formatElapsed(ms: Long): String {
    val sec = ms / 1000
    return if (sec >= 60) "${sec / 60}분 ${sec % 60}초" else "${sec}초"
}
