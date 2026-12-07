package dev.logicaltea.recorder

internal enum class TrimHandle(val title: String) { START("Start"), END("End") }

/** Actual, sorted presentation times, not estimates based on a nominal frame rate. */
internal class ClipFrameTimeline private constructor(private val timesUs: LongArray) {
    val size get() = timesUs.size
    fun timeUs(index: Int) = timesUs[index]

    fun shownFrame(handle: TrimHandle, range: ClipRange): Int {
        if (size == 0) return -1
        return when (handle) {
            TrimHandle.START -> lowerBound(range.start * 1000L).coerceAtMost(size - 1)
            TrimHandle.END -> (lowerBound(range.end * 1000L) - 1).coerceAtLeast(0)
        }
    }

    fun step(handle: TrimHandle, range: ClipRange, by: Int): ClipRange? {
        if (size == 0 || by !in listOf(-1, 1)) return null
        val index = shownFrame(handle, range) + by
        if (index !in 0 until size) return null
        return when (handle) {
            TrimHandle.START -> {
                val start = (timeUs(index) / 1000L).toInt()
                if (start in 0 until range.end && start != range.start) range.copy(start = start) else null
            }
            TrimHandle.END -> {
                // The end frame is included. The following frame is the exclusive cutoff.
                val end = if (index == size - 1) range.duration else
                    (timeUs(index + 1) / 1000L).toInt().coerceAtMost(range.duration)
                if (end > range.start && end != range.end) range.copy(end = end) else null
            }
        }
    }

    private fun lowerBound(timeUs: Long): Int {
        var from = 0
        var to = size
        while (from < to) {
            val mid = (from + to) ushr 1
            if (timesUs[mid] < timeUs) from = mid + 1 else to = mid
        }
        return from
    }

    companion object {
        fun fromSamples(samples: LongArray, durationMs: Int): ClipFrameTimeline {
            val maxUs = durationMs * 1000L
            samples.sort()
            var n = 0
            for (t in samples) {
                if (t < 0L || t >= maxUs || (n > 0 && samples[n - 1] == t)) continue
                samples[n++] = t
            }
            return ClipFrameTimeline(samples.copyOf(n))
        }
    }
}

/** Pick small contiguous batches, filling the active cut before the other handle. */
internal object FrameWarmup {
    fun next(
        size: Int, center: Int, other: Int, direction: Int, batch: Int, known: (Int) -> Boolean,
    ): IntRange? {
        if (size <= 0 || center !in 0 until size) return null
        val limit = batch.coerceIn(1, 7)
        fun expand(point: Int, lo: Int, hi: Int, prefer: Int): IntRange {
            var left = point
            var right = point
            while (right - left + 1 < limit) {
                val canLeft = left > lo && !known(left - 1)
                val canRight = right < hi && !known(right + 1)
                if (!canLeft && !canRight) break
                if (canRight && (!canLeft || (prefer >= 0 && right - point <= point - left) ||
                            (prefer < 0 && right - point < point - left))) right++ else left--
            }
            return left..right
        }
        val initialMin = (center - 2).coerceAtLeast(0)
        val initialMax = (center + 2).coerceAtMost(size - 1)
        if (!known(center)) return expand(center, initialMin, initialMax, direction)
        val order = if (direction < 0) listOf(-1, 1) else listOf(1, -1)
        for (side in order) {
            val immediate = center + side
            if (immediate in 0 until size && !known(immediate)) {
                return expand(immediate, initialMin, initialMax, side)
            }
        }
        for (side in order) {
            val lo = (center - 6).coerceAtLeast(0)
            val hi = (center + 6).coerceAtMost(size - 1)
            for (distance in 2..6) {
                val next = center + side * distance
                if (next in lo..hi && !known(next)) {
                    return expand(next, if (side < 0) lo else center + 1,
                        if (side < 0) center - 1 else hi, side)
                }
            }
        }
        if (other in 0 until size) {
            val lo = (other - 1).coerceAtLeast(0)
            val hi = (other + 1).coerceAtMost(size - 1)
            val point = listOf(other, other + 1, other - 1).firstOrNull { it in lo..hi && !known(it) }
            if (point != null) return expand(point, lo, hi, 1)
        }
        return null
    }
}
