package dev.logicaltea.recorder

import kotlin.math.roundToInt

/** An axis-aligned selection in upright preview space; origin is top left. */
internal data class ClipCrop(val left: Float, val top: Float, val right: Float, val bottom: Float) {
    fun isFull() = this == FULL
    // Media3 Crop takes left, right, bottom, top, with positive y upward.
    fun ndc() = floatArrayOf(2f * left - 1f, 2f * right - 1f, 1f - 2f * bottom, 1f - 2f * top)

    fun forEncoder(width: Int, height: Int): ClipCrop {
        if (isFull() || width < 2 || height < 2) return this
        fun start(a: Float, size: Int) = (a * size).roundToInt().coerceIn(0, size - 2)
        fun count(a: Float, b: Float, size: Int, start: Int) =
            2 * (((b - a) * size / 2f).roundToInt().coerceIn(1, (size - start) / 2))
        val x = start(left, width)
        val y = start(top, height)
        val w = count(left, right, width, x)
        val h = count(top, bottom, height, y)
        return ClipCrop(x.toFloat() / width, y.toFloat() / height,
            (x + w).toFloat() / width, (y + h).toFloat() / height)
    }

    fun fromDrag(mode: Int, dx: Float, dy: Float): ClipCrop {
        val min = 0.10f
        if (mode == MOVE) {
            val x = dx.coerceIn(-left, 1f - right)
            val y = dy.coerceIn(-top, 1f - bottom)
            return ClipCrop(left + x, top + y, right + x, bottom + y)
        }
        return ClipCrop(
            if (mode and LEFT != 0) (left + dx).coerceIn(0f, (right - min).coerceAtLeast(0f)) else left,
            if (mode and TOP != 0) (top + dy).coerceIn(0f, (bottom - min).coerceAtLeast(0f)) else top,
            if (mode and RIGHT != 0) (right + dx).coerceIn((left + min).coerceAtMost(1f), 1f) else right,
            if (mode and BOTTOM != 0) (bottom + dy).coerceIn((top + min).coerceAtMost(1f), 1f) else bottom
        )
    }

    companion object {
        val FULL = ClipCrop(0f, 0f, 1f, 1f)
        const val LEFT = 1
        const val TOP = 2
        const val RIGHT = 4
        const val BOTTOM = 8
        const val MOVE = 16

        fun fit(width: Int, height: Int, ratio: Float): ClipCrop {
            require(width > 0 && height > 0 && ratio > 0f)
            val source = width.toFloat() / height
            val w = (ratio / source).coerceAtMost(1f)
            val h = (source / ratio).coerceAtMost(1f)
            return ClipCrop((1f - w) / 2f, (1f - h) / 2f, (1f + w) / 2f, (1f + h) / 2f)
        }
    }
}

internal data class ClipRange(val start: Int, val end: Int, val duration: Int) {
    init { require(duration > 0 && start >= 0 && end <= duration && end > start) }
    private val minimum get() = minOf(duration, end - start, 250)
    fun moveStart(value: Int) = copy(start = value.coerceIn(0, end - minimum))
    fun moveEnd(value: Int) = copy(end = value.coerceIn(start + minimum, duration))
    fun hasCut() = start != 0 || end != duration
}

/** Accept MM:SS.mmm or decimal seconds without interpreting invalid text as zero. */
internal fun parseClipTime(raw: String): Int? {
    val chunks = raw.trim().replace(',', '.').split(':')
    if (chunks.size !in 1..2 || !Regex("[0-9]+(\\.[0-9]{1,3})?").matches(chunks.last())) return null
    val last = chunks.last().split('.')
    val seconds = last[0].toLongOrNull()?.takeIf { it <= Int.MAX_VALUE / 1000L } ?: return null
    val minutes = if (chunks.size == 1) 0L else {
        if (seconds >= 60L || !Regex("[0-9]+").matches(chunks[0])) return null
        chunks[0].toLongOrNull()?.takeIf { it <= Int.MAX_VALUE / 60000L } ?: return null
    }
    val fraction = last.getOrNull(1)?.padEnd(3, '0')?.toInt() ?: 0
    return (minutes * 60_000L + seconds * 1000 + fraction).takeIf { it <= Int.MAX_VALUE }?.toInt()
}
