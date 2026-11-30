package com.maedoni.ave

/** 원본 영상의 한 구간. 편집은 원본을 건드리지 않고 이 목록만 바꾼다. */
data class Segment(val startMs: Long, val endMs: Long) {
    val lengthMs: Long get() = endMs - startMs
}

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
    PICK("직접 위치 선택 (갤러리에 안 보이게)"),
}

data class ExportSettings(
    val resolution: Resolution = Resolution.ORIGINAL,
    val quality: Quality = Quality.NORMAL,
    val keepAudio: Boolean = true,
    val maskFaces: Boolean = true,
    val saveTarget: SaveTarget = SaveTarget.GALLERY,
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
    val m = totalSec / 60
    val s = totalSec % 60
    val tenth = (ms.coerceAtLeast(0) % 1000) / 100
    return "%d:%02d.%d".format(m, s, tenth)
}
