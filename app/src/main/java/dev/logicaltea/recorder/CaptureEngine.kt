package dev.logicaltea.recorder

import android.content.ContentValues
import android.content.Context
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.media.MediaMuxer
import android.media.MediaMetadataRetriever
import android.util.Log
import android.media.projection.MediaProjection
import android.net.Uri
import android.os.Environment
import android.os.SystemClock
import android.provider.MediaStore
import android.view.Surface
import java.nio.ByteBuffer
import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

internal data class VideoPreset(val width: Int, val height: Int, val fps: Int, val bitrate: Int) {
    fun forOrientation(portrait: Boolean): VideoPreset =
        if (portrait) copy(width = height, height = width) else this

    fun format() = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
        setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
        setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
        setInteger(MediaFormat.KEY_FRAME_RATE, fps)
        setFloat(MediaFormat.KEY_MAX_FPS_TO_ENCODER, fps.toFloat())
        setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2)
        setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
    }
}

internal object NativePresets {
    init { System.loadLibrary("wildrift_presets") }

    @JvmStatic external fun packed(id: Int): Long

    fun get(id: Int): VideoPreset {
        val value = packed(id)
        require(value != 0L) { "Unknown recording preset." }
        return VideoPreset(
            (value ushr 48).toInt(),
            ((value ushr 32) and 0xffff).toInt(),
            ((value ushr 24) and 0xff).toInt(),
            (value and 0xffffff).toInt(),
        )
    }
}

/**
 * Worker-owned lifecycle: start, stop, and abort must be serialized by the caller.
 * The caller owns the MediaProjection, its registered callback, and foreground service.
 * An optional shared VirtualDisplay is caller-owned and must be idle when handed over.
 * The drain thread owns the codec/surface/muxer after start; onFailure runs off the main thread.
 */
class CaptureEngine(
    private val context: Context,
    private val projection: MediaProjection,
    private val preset: Int,
    private val gameAudio: Boolean = false,
    private val onAudioNotice: (String) -> Unit = {},
    private val portrait: Boolean = false,
    private val sharedDisplay: VirtualDisplay? = null,
    private val onFailure: (Throwable) -> Unit,
) {
    private val stopRequested = AtomicBoolean()
    private val abortRequested = AtomicBoolean()
    private val failure = AtomicReference<Throwable?>()
    private val playable = AtomicBoolean()
    private val resolver = context.contentResolver
    private val displayLock = Any()
    private var display: VirtualDisplay? = null
    private var drainThread: Thread? = null
    private var output: Uri? = null
    private var started = false

    /** User-facing outcome set when playback audio was requested; read after stop(). */
    @Volatile
    var audioOutcome: String? = null
        private set

    /** Set when a verified nonempty clip was recovered after an interruption. */
    @Volatile
    var captureOutcome: String? = null
        private set

    fun start() {
        check(!started) { "This capture session has already started." }
        started = true
        val profile = NativePresets.get(preset).forOrientation(portrait)
        val format = profile.format()
        val mode = if (portrait) "portrait" else "landscape"
        val encoderName = hardwareEncoder(profile, format)
            ?: error("Hardware encoding does not support this $mode preset (${profile.width} × ${profile.height} at ${profile.fps} FPS). Try a lower preset.")
        var codec: MediaCodec? = null
        var inputSurface: Surface? = null
        var muxer: MediaMuxer? = null
        var playback: PlaybackAudio? = null
        try {
            val encoder = MediaCodec.createByCodecName(encoderName).also { codec = it }
            encoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            val surface = encoder.createInputSurface().also { inputSurface = it }
            val uri = createPendingOutput()
            output = uri
            val writer = checkNotNull(resolver.openFileDescriptor(uri, "rw")) {
                "Could not open a file for recording."
            }.use { descriptor ->
                MediaMuxer(descriptor.fileDescriptor, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            }.also { muxer = it }
            encoder.start()
            if (gameAudio) {
                try {
                    playback = PlaybackAudio.create(projection)
                } catch (error: Exception) {
                    audioDiagnostic("Internal playback audio unavailable; recording video only", error)
                }
            }
            val displayStartUs = System.nanoTime() / 1_000L
            // Projection and encoder use the same fixed orientation and dimensions.
            // Android can letterbox a later rotation; no mid-session codec resize.
            val density = context.resources.displayMetrics.densityDpi
            if (sharedDisplay != null) {
                // This projection has already spent its one createVirtualDisplay call.
                // Retain the handle before resize/attach so an exception still detaches it.
                display = sharedDisplay
                sharedDisplay.resize(profile.width, profile.height, density)
                sharedDisplay.setSurface(surface)
            } else {
                display = projection.createVirtualDisplay(
                    "Wild Rift Recorder",
                    profile.width,
                    profile.height,
                    density,
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                    surface,
                    null,
                    null,
                ) ?: error("Android could not create a screen capture.")
            }
            val audio = playback
            val worker = Thread(
                { drain(encoder, surface, writer, audio, displayStartUs) }, "RecorderMediaDrain",
            )
            worker.start()
            drainThread = worker
        } catch (error: Throwable) {
            releaseDisplay()
            playback?.close()
            runCatching { codec?.release() }
            runCatching { inputSurface?.release() }
            runCatching { muxer?.release() }
            discardOutput()
            throw error
        }
    }

    /** Returns a published, playable MP4, or null if recording stopped before a frame was saved. */
    fun stop(): Uri? {
        val worker = drainThread ?: return null
        try {
            // Detach before asking the codec to flush, so no new frames race with EOS.
            releaseDisplay()
            stopRequested.set(true)
            worker.join(STOP_TIMEOUT_MS)
            check(!worker.isAlive) { "The video encoder did not finish saving in time." }
            val drainFailure = failure.get()
            if (drainFailure != null && (!playable.get() || !canDecodePartial(output))) {
                throw drainFailure
            }
            if (!playable.get()) {
                discardOutput()
                return null
            }
            val uri = checkNotNull(output)
            val ready = ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) }
            check(resolver.update(uri, ready, null, null) == 1) {
                "The recording could not be added to Gallery."
            }
            output = null
            if (drainFailure != null) {
                captureOutcome = "Partial clip saved. The video encoder was interrupted."
            }
            return uri
        } catch (error: Throwable) {
            abortRequested.set(true)
            discardOutput()
            throw error
        } finally {
            drainThread = null
        }
    }

    /** Discard any unfinished output, without publishing it to the gallery. */
    fun abort() {
        abortRequested.set(true)
        releaseDisplay()
        // Avoid blocking again after a failed stop; the drain thread owns codec cleanup.
        val worker = drainThread
        if (worker != null && worker != Thread.currentThread()) {
            runCatching { worker.join(STOP_TIMEOUT_MS) }
        }
        drainThread = null
        discardOutput()
    }

    private fun createPendingOutput(): Uri {
        val stamp = SimpleDateFormat("yyyy-MM-dd_HH-mm-ss-SSS", Locale.ROOT).format(Date())
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, "WildRift_$stamp.mp4")
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            put(MediaStore.Video.Media.RELATIVE_PATH, Environment.DIRECTORY_MOVIES + "/WildRiftRecorder")
            put(MediaStore.Video.Media.IS_PENDING, 1)
        }
        val gallery = MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        return checkNotNull(resolver.insert(gallery, values)) {
            "Could not create a recording. Check available storage."
        }
    }

    private fun releaseDisplay() {
        synchronized(displayLock) {
            val handle = display ?: return
            display = null
            if (handle === sharedDisplay) {
                // Detach our clip surface; the consent-session owner alone releases the display.
                runCatching { handle.setSurface(null) }.onFailure {
                    Log.w("RiftRecorder", "Could not detach the shared display surface", it)
                }
            } else {
                runCatching { handle.release() }
            }
        }
    }

    private fun discardOutput() {
        val uri = output
        output = null
        if (uri != null) runCatching { resolver.delete(uri, null, null) }
    }

    private fun audioNotice(message: String) {
        audioOutcome = message
        runCatching { onAudioNotice(message) }
    }

    private fun audioDiagnostic(message: String, error: Exception) {
        Log.w("RiftRecorder", message, error)
        audioNotice("$message (${captureErrorSummary(error)}).")
    }

    private fun canDecodePartial(uri: Uri?): Boolean {
        if (uri == null) return false
        return try {
            val frame = MediaMetadataRetriever().use { retriever ->
                retriever.setDataSource(context, uri)
                if (retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_VIDEO) != "yes") null
                else retriever.getScaledFrameAtTime(
                    0L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, 160, 90,
                )
            }
            if (frame == null) false else {
                frame.recycle()
                true
            }
        } catch (error: Exception) {
            Log.w("RiftRecorder", "Could not decode interrupted clip", error)
            false
        }
    }

    private class VideoEncoderFailure(stage: String, cause: Exception) :
        IllegalStateException("Video $stage: ${captureErrorSummary(cause)}", cause)

    private inline fun <T> videoStep(stage: String, op: () -> T): T = try {
        op()
    } catch (error: Exception) {
        throw VideoEncoderFailure(stage, error)
    }

    private class CachedSample(val data: ByteBuffer, val info: MediaCodec.BufferInfo) {
        companion object {
            fun copy(data: ByteBuffer, info: MediaCodec.BufferInfo): CachedSample {
                val bytes = ByteBuffer.allocateDirect(info.size)
                bytes.put(data.duplicate())
                bytes.flip()
                return CachedSample(bytes, MediaCodec.BufferInfo().apply {
                    set(0, info.size, info.presentationTimeUs, info.flags)
                })
            }
        }
    }

    /** A muxer failure is not an audio-capture failure (e.g. storage disappeared). */
    private class AudioWriteFailure(cause: Throwable) : RuntimeException(cause)

    private fun drain(
        codec: MediaCodec,
        surface: Surface,
        muxer: MediaMuxer,
        initialAudio: PlaybackAudio?,
        displayStartUs: Long,
    ) {
        var audio = initialAudio
        var videoFormat: MediaFormat? = null
        var videoTrack = -1
        var audioTrack = -1
        var videoPts = -1L
        var audioPts = -1L
        var videoSamples = 0
        var audioSamples = 0
        var eosDeadline = 0L
        var videoEnded = false
        var audioStopDeadline = 0L
        var muxerStarted = false
        var problem: Throwable? = null
        var cancelRetries = 0
        var consecutiveCancelRetries = 0
        var muxerFinalized = false
        var videoOriginUs: Long? = null
        var rawVideoOriginUs = 0L
        var videoQueueBytes = 0
        var audioQueueBytes = 0
        val videoQueue = ArrayDeque<CachedSample>()
        val audioQueue = ArrayDeque<CachedSample>()
        val startupDeadlineUs = displayStartUs + AAC_STARTUP_TIMEOUT_US
        val videoInfo = MediaCodec.BufferInfo()
        val muxAudioInfo = MediaCodec.BufferInfo()

        fun forgetAudio(message: String) {
            audioNotice(message)
            audio?.close()
            audio = null
            audioQueue.clear()
            audioQueueBytes = 0
        }

        fun writeVideo(buffer: ByteBuffer, info: MediaCodec.BufferInfo) {
            val relativeUs = (info.presentationTimeUs - rawVideoOriginUs).coerceAtLeast(0)
            info.presentationTimeUs = maxOf(relativeUs, videoPts + 1)
            muxer.writeSampleData(videoTrack, buffer, info)
            videoPts = info.presentationTimeUs
            videoSamples++
        }

        fun writeAudio(buffer: ByteBuffer, info: MediaCodec.BufferInfo) {
            val origin = videoOriginUs ?: return
            val relativeUs = info.presentationTimeUs - origin
            // Exclude AAC frames ending before the first visible video frame.
            if (relativeUs <= -AAC_FRAME_US || audioTrack < 0) return
            muxAudioInfo.set(
                info.offset, info.size, maxOf(0L, relativeUs, audioPts + 1), info.flags,
            )
            muxer.writeSampleData(audioTrack, buffer, muxAudioInfo)
            audioPts = muxAudioInfo.presentationTimeUs
            audioSamples++
        }

        fun maybeStartMux(force: Boolean = false) {
            val video = videoFormat ?: return
            if (muxerStarted) return
            val origin = videoOriginUs
            val aacFormat = audio?.format
            val audioReady = aacFormat != null && origin != null &&
                audioQueue.any { it.info.presentationTimeUs > origin - AAC_FRAME_US }
            if (audio != null && !audioReady) {
                if (!force && System.nanoTime() / 1_000L < startupDeadlineUs) return
                forgetAudio("Playback audio did not start in time; recording video only.")
            }
            videoTrack = muxer.addTrack(video)
            if (audioReady) {
                audioTrack = muxer.addTrack(aacFormat)
            }
            muxer.start()
            muxerStarted = true
            while (!videoQueue.isEmpty()) videoQueue.removeFirst().let { writeVideo(it.data, it.info) }
            videoQueueBytes = 0
            while (!audioQueue.isEmpty()) audioQueue.removeFirst().let { writeAudio(it.data, it.info) }
            audioQueueBytes = 0
        }

        try {
            while (!abortRequested.get()) {
                if (stopRequested.get() && eosDeadline == 0L) {
                    videoStep("end of input") { codec.signalEndOfInputStream() }
                    eosDeadline = SystemClock.elapsedRealtime() + ENCODER_FLUSH_TIMEOUT_MS
                    audioStopDeadline = SystemClock.elapsedRealtime() + AAC_FLUSH_TIMEOUT_MS
                }
                if (!videoEnded && eosDeadline != 0L && SystemClock.elapsedRealtime() > eosDeadline) {
                    throw VideoEncoderFailure("finish", IllegalStateException("Timed out flushing video."))
                }

                audio?.let { capture ->
                    try {
                        capture.pump(stopRequested.get()) { buffer, info ->
                            if (muxerStarted) {
                                try {
                                    writeAudio(buffer, info)
                                } catch (error: Exception) {
                                    throw AudioWriteFailure(error)
                                }
                            } else {
                                check(audioQueue.size < MAX_PENDING_AUDIO_SAMPLES &&
                                    info.size <= MAX_PENDING_AUDIO_BYTES - audioQueueBytes
                                ) { "Playback audio startup buffer is full." }
                                audioQueue.addLast(CachedSample.copy(buffer, info))
                                audioQueueBytes += info.size
                            }
                        }
                        if (audioStopDeadline != 0L && !capture.eos &&
                            SystemClock.elapsedRealtime() > audioStopDeadline
                        ) {
                            forgetAudio(
                                if (audioSamples > 0) "Playback audio may end early; video was preserved."
                                else "Playback audio could not finish; recording video only.",
                            )
                        }
                    } catch (error: AudioWriteFailure) {
                        throw error.cause ?: error
                    } catch (error: Exception) {
                        val message = if (audioSamples > 0) "Playback audio ended early; video was preserved"
                            else "Playback audio became unavailable; recording video only"
                        Log.w("RiftRecorder", message, error)
                        forgetAudio("$message (${captureErrorSummary(error)}).")
                    }
                }

                if (!videoEnded) {
                    val index = try {
                        codec.dequeueOutputBuffer(videoInfo, 8_000).also { consecutiveCancelRetries = 0 }
                    } catch (error: IllegalStateException) {
                        if (isPendingDequeueCancellation(error) &&
                            consecutiveCancelRetries < MAX_CONSECUTIVE_CANCEL_RETRIES &&
                            cancelRetries < MAX_SESSION_CANCEL_RETRIES &&
                            !abortRequested.get()
                        ) {
                            ++consecutiveCancelRetries
                            ++cancelRetries
                            Log.w("RiftRecorder", "Retrying interrupted video dequeue $cancelRetries", error)
                            Thread.sleep(DEQUEUE_RETRY_DELAY_MS)
                            continue
                        }
                        throw VideoEncoderFailure("dequeue output", error)
                    }
                    when {
                        index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            check(videoFormat == null) { "The video encoder changed formats mid-recording." }
                            videoFormat = videoStep("get output format") { codec.outputFormat }
                        }
                        index >= 0 -> {
                            val end = videoInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                            var sampleError: Throwable? = null
                            try {
                                val config = videoInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0
                                if (!config && videoInfo.size > 0) {
                                    check(videoFormat != null) { "The video encoder did not provide an output format." }
                                    if (videoOriginUs == null) {
                                        rawVideoOriginUs = videoInfo.presentationTimeUs
                                        // Surface buffer timestamps are normally monotonic. Some
                                        // vendor codecs rebase them; use projection start if so.
                                        val nowUs = System.nanoTime() / 1_000L
                                        videoOriginUs = if (rawVideoOriginUs in
                                            (displayStartUs - 100_000L)..(nowUs + 100_000L)
                                        ) rawVideoOriginUs else displayStartUs
                                    }
                                    val buffer = videoStep("get output buffer") {
                                        checkNotNull(codec.getOutputBuffer(index))
                                    }
                                    buffer.position(videoInfo.offset)
                                    buffer.limit(videoInfo.offset + videoInfo.size)
                                    val queueFull = videoQueue.size >= MAX_PENDING_VIDEO_SAMPLES ||
                                        videoInfo.size > MAX_PENDING_VIDEO_BYTES - videoQueueBytes
                                    maybeStartMux(force = queueFull)
                                    if (muxerStarted) writeVideo(buffer, videoInfo)
                                    else {
                                        videoQueueBytes += videoInfo.size
                                        videoQueue.addLast(CachedSample.copy(buffer, videoInfo))
                                    }
                                }
                            } catch (error: Throwable) {
                                sampleError = error
                                throw error
                            } finally {
                                try {
                                    videoStep("release output buffer") { codec.releaseOutputBuffer(index, false) }
                                } catch (error: Exception) {
                                    if (sampleError != null) sampleError.addSuppressed(error) else throw error
                                }
                            }
                            if (end) {
                                if (!stopRequested.get()) throw VideoEncoderFailure(
                                    "end of output", IllegalStateException("Ended before stop was requested."),
                                )
                                videoEnded = true
                            }
                        }
                    }
                } else if (audio?.eos == false) {
                    Thread.sleep(3)
                }
                maybeStartMux(force = videoEnded && (audio?.eos != false))
                if (videoEnded && audio?.eos != false) break
            }
        } catch (error: Throwable) {
            problem = error
        } finally {
            if (muxerStarted) {
                try {
                    muxer.stop()
                    muxerFinalized = true
                } catch (error: Throwable) {
                    val previous = problem
                    if (previous != null) previous.addSuppressed(error)
                    else if (videoSamples > 0) problem = error
                }
            }
            // A native failure can reach the drain cleanup before the service's stop.
            // Detach first so the owner is left with a surface-free shared display.
            if (sharedDisplay != null) releaseDisplay()
            runCatching { muxer.release() }
            runCatching { codec.stop() }
            runCatching { codec.release() }
            runCatching { surface.release() }
            val signal = audio?.signalDetected == true
            audio?.close()
            if (gameAudio && muxerFinalized && videoSamples > 0 && !abortRequested.get() && audioOutcome == null) {
                audioOutcome = when {
                    audioSamples == 0 -> "No playback audio was saved."
                    !signal -> "Playback audio appears silent. The game may be muted or block capture."
                    else -> "Playback audio track saved."
                }
            }
            // Only codec interruptions may produce a recoverable clip. A failed muxer
            // write/finalization or user abort is never published. stop() additionally
            // decodes a sync frame from any proposed partial clip.
            if ((problem == null || problem is VideoEncoderFailure) && muxerFinalized &&
                videoSamples > 0 && !abortRequested.get()
            ) playable.set(true)
        }
        problem?.let { error ->
            failure.set(error)
            if (!abortRequested.get() && !stopRequested.get()) onFailure(error)
        }
    }

    companion object {
        private const val MAX_CONSECUTIVE_CANCEL_RETRIES = 2
        private const val MAX_SESSION_CANCEL_RETRIES = 6
        private const val DEQUEUE_RETRY_DELAY_MS = 12L
        private const val AAC_FRAME_US = 21_334L
        private const val AAC_STARTUP_TIMEOUT_US = 650_000L
        private const val AAC_FLUSH_TIMEOUT_MS = 600L
        private const val MAX_PENDING_AUDIO_SAMPLES = 48
        private const val MAX_PENDING_AUDIO_BYTES = 256 * 1024
        private const val MAX_PENDING_VIDEO_SAMPLES = 48
        private const val MAX_PENDING_VIDEO_BYTES = 6 * 1024 * 1024
        private const val ENCODER_FLUSH_TIMEOUT_MS = 4_000L
        private const val STOP_TIMEOUT_MS = 6_000L

        @JvmStatic
        @JvmOverloads
        fun isPresetSupported(id: Int, portrait: Boolean = false): Boolean = runCatching {
            val profile = NativePresets.get(id).forOrientation(portrait)
            hardwareEncoder(profile, profile.format()) != null
        }.getOrDefault(false)

        private fun hardwareEncoder(profile: VideoPreset, format: MediaFormat): String? =
            MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.firstOrNull { codec ->
                codec.isEncoder && codec.isHardwareAccelerated && !codec.isSoftwareOnly &&
                    runCatching {
                        val capabilities = codec.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_AVC)
                        capabilities.colorFormats.contains(MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface) &&
                            capabilities.videoCapabilities?.areSizeAndRateSupported(
                                profile.width, profile.height, profile.fps.toDouble(),
                            ) == true && capabilities.isFormatSupported(format)
                    }.getOrDefault(false)
            }?.name
    }
}
