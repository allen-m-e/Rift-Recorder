package dev.logicaltea.recorder

import android.content.Context
import android.graphics.Bitmap
import android.media.MediaExtractor
import android.media.MediaMetadataRetriever
import android.net.Uri

internal object ClipFrames {
    fun index(context: Context, uri: Uri, durationMs: Int): ClipFrameTimeline {
        val reader = MediaExtractor()
        try {
            reader.setDataSource(context, uri, null)
            val video = (0 until reader.trackCount).firstOrNull { track ->
                reader.getTrackFormat(track).getString("mime")?.startsWith("video/") == true
            } ?: error("No video track")
            reader.selectTrack(video)
            // Advance through the sample table without copying encoded frames into app memory.
            var samples = LongArray(8192)
            var count = 0
            while (!Thread.currentThread().isInterrupted) {
                val t = reader.sampleTime
                if (t < 0L) break
                check(count < 2_000_000) { "Clip too long to index" }
                if (count == samples.size) samples = samples.copyOf(samples.size * 2)
                samples[count++] = t
                if (!reader.advance()) break
            }
            check(!Thread.currentThread().isInterrupted)
            return ClipFrameTimeline.fromSamples(samples.copyOf(count), durationMs)
        } finally {
            reader.release()
        }
    }

    // Bound transient allocations even if a decoder ignores the RGB_565 preference.
    fun batchSize(width: Int, height: Int): Int =
        (26L * 1024 * 1024 / (width.toLong() * height * 4).coerceAtLeast(1L)).toInt().coerceIn(1, 7)

    /**
     * Decode a contiguous window with one retriever/seek if the track exposes an exact
     * index. Other sources reuse the same retriever for scaled timestamp lookups.
     */
    fun warm(
        context: Context, uri: Uri, map: ClipFrameTimeline, indices: IntRange, focus: Int,
        width: Int, height: Int, permitBatch: Boolean, active: () -> Boolean,
        deliver: (Int, Bitmap?) -> Unit,
    ): Boolean {
        var batchOk = permitBatch
        val decoder = MediaMetadataRetriever()
        try {
            decoder.setDataSource(context, uri)
            val landscape = width >= height
            val factor = minOf(1f, (if (landscape) 640f else 360f) / width,
                (if (landscape) 360f else 640f) / height)
            val w = (width * factor).toInt().coerceAtLeast(1)
            val h = (height * factor).toInt().coerceAtLeast(1)
            val total = decoder.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_FRAME_COUNT)?.toIntOrNull()
            if (active() && permitBatch && total == map.size && indices.count() > 1) {
                val bitmaps = runCatching {
                    if (android.os.Build.VERSION.SDK_INT >= 30) {
                        val params = MediaMetadataRetriever.BitmapParams().apply {
                            preferredConfig = Bitmap.Config.RGB_565
                        }
                        decoder.getFramesAtIndex(indices.first, indices.count(), params)
                    } else decoder.getFramesAtIndex(indices.first, indices.count())
                }.getOrNull()
                if (bitmaps != null && bitmaps.size == indices.count()) {
                    bitmaps.forEachIndexed { i, bitmap ->
                        if (!active()) bitmap.recycle()
                        else {
                            val scale = minOf(1f, w.toFloat() / bitmap.width, h.toFloat() / bitmap.height)
                            val scaled = Bitmap.createScaledBitmap(bitmap, (bitmap.width * scale).toInt().coerceAtLeast(1),
                                (bitmap.height * scale).toInt().coerceAtLeast(1), true)
                            if (scaled !== bitmap) bitmap.recycle()
                            deliver(indices.first + i, scaled)
                        }
                    }
                    return true
                }
                bitmaps?.forEach { it.recycle() }
                batchOk = false
            } else if (total != map.size) batchOk = false
            for (i in indices.sortedBy { kotlin.math.abs(it - focus) }) {
                if (!active()) break
                val bitmap = runCatching {
                    decoder.getScaledFrameAtTime(map.timeUs(i), MediaMetadataRetriever.OPTION_CLOSEST, w, h)
                }.getOrNull()
                if (active()) deliver(i, bitmap) else bitmap?.recycle()
            }
            return batchOk
        } finally {
            decoder.release()
        }
    }
}
