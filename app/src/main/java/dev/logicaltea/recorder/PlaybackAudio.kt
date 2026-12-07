package dev.logicaltea.recorder

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.AudioTimestamp
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.projection.MediaProjection
import java.nio.ByteBuffer
import java.nio.ByteOrder
import android.util.Log

internal fun isPendingDequeueCancellation(error: IllegalStateException): Boolean {
    val codec = error as? MediaCodec.CodecException
    if (codec != null && !codec.isTransient) return false
    return error.message?.contains("pending dequeue output buffer request cancelled", ignoreCase = true) == true
}

internal fun captureErrorSummary(error: Throwable): String = when (error) {
    is MediaCodec.CodecException -> "${error.javaClass.simpleName} code ${error.errorCode} ${error.diagnosticInfo}: ${error.message.orEmpty()}"
    is PlaybackAudioFailure -> "${error.stage}: ${captureErrorSummary(error.cause ?: error.original)}"
    else -> "${error.javaClass.simpleName}${error.message?.let { ": $it" }.orEmpty()}"
}

private class PlaybackAudioFailure(val stage: String, val original: Exception) :
    IllegalStateException(stage, original)

private inline fun <T> audioStep(stage: String, action: () -> T): T = try {
    action()
} catch (error: Exception) {
    throw PlaybackAudioFailure(stage, error)
}

/**
 * Same-profile Android playback capture, never a microphone source.
 * Nonblocking PCM goes straight into the AAC codec's bounded input buffers.
 * All codec calls after creation are owned by CaptureEngine's drain thread.
 */
internal class PlaybackAudio private constructor(
    private val recorder: AudioRecord,
    private val encoder: MediaCodec,
) {
    var format: MediaFormat? = null
        private set
    var eos = false
        private set
    var signalDetected = false
        private set
    private val info = MediaCodec.BufferInfo()
    private val timestamp = AudioTimestamp()
    private var pcmFrames = 0L
    private var pcmEpochUs: Long? = null
    private var heldInput = -1
    private var eosQueued = false
    private var stopped = false
    private var cancelRetries = 0
    private var consecutiveCancelRetries = 0

    fun pump(stop: Boolean, write: (ByteBuffer, MediaCodec.BufferInfo) -> Unit) {
        if (eos) return
        if (stop && !stopped) {
            stopped = true
            audioStep("stop playback reader") { recorder.stop() }
        }
        if (!eosQueued) {
            if (heldInput < 0) heldInput = audioStep("AAC dequeue input") { encoder.dequeueInputBuffer(0) }
            if (heldInput >= 0) {
                if (stop) {
                    audioStep("AAC signal end of input") {
                        encoder.queueInputBuffer(
                            heldInput, 0, 0, presentationTimeUs(), MediaCodec.BUFFER_FLAG_END_OF_STREAM,
                        )
                    }
                    heldInput = -1
                    eosQueued = true
                } else {
                    val input = audioStep("AAC get input buffer") {
                        checkNotNull(encoder.getInputBuffer(heldInput))
                    }
                    input.clear()
                    input.order(ByteOrder.nativeOrder())
                    val capacity = minOf(input.capacity(), CHUNK_BYTES) / FRAME_BYTES * FRAME_BYTES
                    check(capacity > 0) { "AAC input buffer is too small." }
                    val read = audioStep("read playback PCM") {
                        recorder.read(input, capacity, AudioRecord.READ_NON_BLOCKING).also { count ->
                            check(count >= 0) { "AudioRecord returned $count." }
                            check(count % FRAME_BYTES == 0) { "Android returned an incomplete audio frame." }
                        }
                    }
                    if (read > 0) {
                        if (pcmEpochUs == null) pcmEpochUs = firstTimestampUs(read / FRAME_BYTES)
                        if (!signalDetected) {
                            // Ignore tiny mixer noise; once active, no PCM scan on the hot path.
                            var offset = 0
                            while (offset < read) {
                                val sample = input.getShort(offset).toInt()
                                if (sample > SIGNAL_FLOOR || sample < -SIGNAL_FLOOR) {
                                    signalDetected = true
                                    break
                                }
                                offset += 2
                            }
                        }
                        audioStep("AAC queue PCM") {
                            encoder.queueInputBuffer(heldInput, 0, read, presentationTimeUs(), 0)
                        }
                        heldInput = -1
                        pcmFrames += read / FRAME_BYTES
                    }
                }
            }
        }
        // Limit work per pump so audio cannot starve the video drain.
        repeat(4) {
            val index = try {
                encoder.dequeueOutputBuffer(info, 0).also { consecutiveCancelRetries = 0 }
            } catch (error: IllegalStateException) {
                if (isPendingDequeueCancellation(error) &&
                    consecutiveCancelRetries < 2 && cancelRetries < 6
                ) {
                    ++consecutiveCancelRetries
                    ++cancelRetries
                    Log.w("RiftRecorder", "Retrying interrupted AAC dequeue $cancelRetries", error)
                    return // Retry during the next video drain iteration, no blocking.
                }
                throw PlaybackAudioFailure("AAC dequeue output", error)
            }
            if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                check(format == null) { "AAC encoder changed formats during recording." }
                format = audioStep("AAC get output format") { encoder.outputFormat }
            } else if (index >= 0) {
                var outputError: Throwable? = null
                try {
                    if (info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                        val buffer = audioStep("AAC get output buffer") {
                            checkNotNull(encoder.getOutputBuffer(index))
                        }
                        buffer.position(info.offset)
                        buffer.limit(info.offset + info.size)
                        write(buffer, info)
                    }
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) {
                        eos = true
                        return
                    }
                } catch (error: Throwable) {
                    outputError = error
                    throw error
                } finally {
                    try {
                        audioStep("AAC release output buffer") { encoder.releaseOutputBuffer(index, false) }
                    } catch (error: Exception) {
                        if (outputError != null) outputError.addSuppressed(error) else throw error
                    }
                }
            } else if (index == MediaCodec.INFO_TRY_AGAIN_LATER) return
        }
    }

    fun close() {
        if (!stopped) runCatching { recorder.stop() }
        runCatching { recorder.release() }
        runCatching { encoder.stop() }
        runCatching { encoder.release() }
    }

    private fun presentationTimeUs(): Long =
        (pcmEpochUs ?: System.nanoTime() / 1_000L) + framesToUs(pcmFrames)

    private fun firstTimestampUs(firstReadFrames: Int): Long {
        val nowUs = System.nanoTime() / 1_000L
        val result = runCatching {
            recorder.getTimestamp(timestamp, AudioTimestamp.TIMEBASE_MONOTONIC)
        }.getOrDefault(AudioRecord.ERROR)
        if (result == AudioRecord.SUCCESS) {
            // Timestamp denotes time at framePosition; back-project to the first
            // PCM frame. Prefer the same monotonic clock used by display buffers.
            val estimatedUs = timestamp.nanoTime / 1_000L - framesToUs(timestamp.framePosition)
            if (estimatedUs in (nowUs - 1_000_000L)..nowUs) return estimatedUs
        }
        // Vendors can delay AudioTimestamp until after capture has warmed up.
        // Fall back once and advance using the sample count to avoid read jitter.
        return nowUs - framesToUs(firstReadFrames.toLong())
    }

    companion object {
        private const val SAMPLE_RATE = 48_000
        private const val CHANNELS = 2
        private const val FRAME_BYTES = CHANNELS * 2
        private const val CHUNK_BYTES = 1024 * FRAME_BYTES
        private const val SIGNAL_FLOOR = 12

        private fun framesToUs(frames: Long): Long = frames * 1_000_000L / SAMPLE_RATE

        fun create(projection: MediaProjection): PlaybackAudio {
            val playback = AudioPlaybackCaptureConfiguration.Builder(projection)
                .addMatchingUsage(AudioAttributes.USAGE_GAME)
                .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                .build()
            val format = AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(SAMPLE_RATE)
                .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
                .build()
            val minBytes = AudioRecord.getMinBufferSize(
                SAMPLE_RATE, AudioFormat.CHANNEL_IN_STEREO, AudioFormat.ENCODING_PCM_16BIT,
            )
            check(minBytes in 1..65_536) { "Android playback audio buffer is unsupported." }
            val recorder = audioStep("open Android playback reader") {
                AudioRecord.Builder()
                    .setAudioPlaybackCaptureConfig(playback)
                    .setAudioFormat(format)
                    .setBufferSizeInBytes(maxOf(CHUNK_BYTES * 4, minBytes * 2))
                    .build()
            }
            var encoder: MediaCodec? = null
            try {
                check(recorder.state == AudioRecord.STATE_INITIALIZED) {
                    "Android could not open internal playback audio."
                }
                val codec = audioStep("open AAC encoder") {
                    MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
                }.also { encoder = it }
                val aac = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, SAMPLE_RATE, CHANNELS)
                aac.setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                aac.setInteger(MediaFormat.KEY_BIT_RATE, 96_000)
                aac.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, CHUNK_BYTES)
                audioStep("configure AAC encoder") {
                    codec.configure(aac, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                }
                audioStep("start AAC encoder") { codec.start() }
                audioStep("start playback reader") { recorder.startRecording() }
                check(recorder.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                    "Android did not start internal playback audio."
                }
                return PlaybackAudio(recorder, codec)
            } catch (error: Exception) {
                runCatching { recorder.release() }
                runCatching { encoder?.release() }
                throw error
            }
        }
    }
}
