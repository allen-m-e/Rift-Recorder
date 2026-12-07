package dev.logicaltea.recorder

import android.app.Activity
import android.content.ClipData
import android.content.ContentValues
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.util.LruCache
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.*
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.Crop
import androidx.media3.transformer.Composition
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.Effects
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.ProgressHolder
import androidx.media3.transformer.Transformer
import java.io.File
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs

@UnstableApi
class ClipEditorActivity : Activity() {
    private val handler = Handler(Looper.getMainLooper())
    private val ink = StudioStyle.background
    private val accent = StudioStyle.mint
    private lateinit var video: VideoView
    private lateinit var guide: CropGuide
    private lateinit var status: TextView
    private lateinit var trimLabel: TextView
    private lateinit var timeline: TrimTimelineView
    private lateinit var still: ImageView
    private lateinit var frameCover: TextView
    private lateinit var startFocus: Button
    private lateinit var endFocus: Button
    private lateinit var previousFrame: Button
    private lateinit var nextFrame: Button
    private lateinit var frameStatus: TextView
    private val frameWorker = Executors.newSingleThreadExecutor()
    private var frameMap: ClipFrameTimeline? = null
    private var frameIndexJob: Future<*>? = null
    private var frameJob: Future<*>? = null
    private var sourceEpoch = 0
    @Volatile private var frameEpoch = 0
    private val stills = object : LruCache<Int, Bitmap>(16 * 1024 * 1024) {
        override fun sizeOf(key: Int, value: Bitmap) = value.allocationByteCount
    }
    private val failedFrames = hashSetOf<Int>()
    private var displayedFrame = -1
    private var batchAllowed = true
    private var stepDirection = 1
    private var inForeground = false
    private var frameRequested = false
    private var frameUnavailable = false
    private var focused = TrimHandle.START
    private var stepped = false
    private var lastSeekAt = 0L
    private lateinit var exact: Button
    private lateinit var play: Button
    private lateinit var save: Button
    private lateinit var choose: Button
    private lateinit var progress: ProgressBar
    private lateinit var cancel: Button
    private lateinit var resultActions: LinearLayout
    private lateinit var controls: LinearLayout
    private lateinit var footer: LinearLayout
    private lateinit var cropOptions: LinearLayout
    private var source: Uri? = null
    private var crop = ClipCrop.FULL
    private var range: ClipRange? = null
    private var prepared = false
    private var previewFailed = false
    private var videoWidth = 0
    private var videoHeight = 0
    private var engine: Transformer? = null
    private var staged: File? = null
    private var savingCopy = false
    private var picking = false
    private val closed = AtomicBoolean(false)
    private val progressValue = ProgressHolder()
    private val busy get() = engine != null || savingCopy

    private val tick = object : Runnable {
        override fun run() {
            if (prepared && video.isPlaying && video.currentPosition >= (range?.end ?: Int.MAX_VALUE)) {
                video.pause()
                video.seekTo(range?.start ?: 0)
                play.text = "Play"
            }
            engine?.let {
                if (it.getProgress(progressValue) == Transformer.PROGRESS_STATE_AVAILABLE) {
                    progress.isIndeterminate = false
                    progress.progress = progressValue.progress
                }
            }
            handler.postDelayed(this, 100)
        }
    }

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        val shell = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(ink)
            if (android.os.Build.VERSION.SDK_INT >= 35) setOnApplyWindowInsetsListener { view, insets ->
                val edges = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
                view.setPadding(edges.left, edges.top, edges.right, edges.bottom)
                insets
            }
        }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(10), dp(16), dp(10))
        }
        val scroll = ScrollView(this).apply { isFillViewport = true; addView(root) }
        shell.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
        footer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(3), dp(16), dp(8))
            setBackgroundColor(StudioStyle.surface)
        }
        shell.addView(footer)
        setContentView(shell)
        root.label("RIFT RECORDER   /   EDIT", 12, accent)
        val header = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        root.addView(header)
        val title = header.label("Trim & crop", 26)
        title.layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
        choose = header.button("Choose video") { pickVideo() }
        status = root.label("Choose a local video to edit.", 13, StudioStyle.muted).apply {
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        controls = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(controls)
        val preview = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
            addView(VideoView(this@ClipEditorActivity).also { video = it },
                FrameLayout.LayoutParams(-1, -1, Gravity.CENTER))
            addView(ImageView(this@ClipEditorActivity).apply {
                still = this
                scaleType = ImageView.ScaleType.FIT_CENTER
                setBackgroundColor(Color.BLACK)
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                visibility = View.INVISIBLE
            }, FrameLayout.LayoutParams(-1, -1))
            addView(CropGuide().also { guide = it }, FrameLayout.LayoutParams(-1, -1))
            addView(TextView(this@ClipEditorActivity).apply {
                frameCover = this
                text = "Preparing frame preview…"
                setTextColor(Color.WHITE)
                setBackgroundColor(Color.BLACK)
                gravity = Gravity.CENTER
                visibility = View.INVISIBLE
            }, FrameLayout.LayoutParams(-1, -1))
        }
        val previewHeight = (resources.configuration.screenHeightDp * .33f).toInt().coerceIn(156, 272)
        controls.addView(preview, LinearLayout.LayoutParams(-1, dp(previewHeight)))
        play = makeButton("Play") {
            if (!prepared) return@makeButton
            if (video.isPlaying) pausePreview()
            else {
                val r = range ?: return@makeButton
                val fromFrame = frameRequested
                clearStill()
                if (fromFrame || video.currentPosition !in r.start until r.end) video.seekTo(r.start)
                video.start()
                syncFrames()
                play.text = "Pause"
            }
        }
        play.contentDescription = "Play or pause the selection"
        trimLabel = controls.label("Trim", 13, StudioStyle.muted)
        timeline = TrimTimelineView(this, accent, { focus ->
            focused = focus
            clearStill()
            pausePreview()
            range?.let { timeline.show(it, focused) }
        }, ::dragTrim)
        controls.addView(timeline, LinearLayout.LayoutParams(-1, dp(50)))
        val handles = LinearLayout(this)
        controls.addView(handles)
        startFocus = makeButton("Start frame") { previewHandle(TrimHandle.START) }
        endFocus = makeButton("End frame") { previewHandle(TrimHandle.END) }
        listOf(startFocus, endFocus, play).forEach { handles.addView(it, LinearLayout.LayoutParams(0, -2, 1f)) }
        val steps = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        controls.addView(steps)
        previousFrame = makeButton("‹") { stepFrame(-1) }.apply {
            contentDescription = "Previous frame"; textSize = 24f
        }
        nextFrame = makeButton("›") { stepFrame(1) }.apply {
            contentDescription = "Next frame"; textSize = 24f
        }
        steps.addView(previousFrame)
        frameStatus = steps.label("Fine-tune a cut", 13, accent).apply {
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        steps.addView(nextFrame)
        val tools = LinearLayout(this)
        controls.addView(tools)
        exact = makeButton("Exact times") { exactTrim() }
        val cropToggle = makeButton("Crop tools") {}
        for (button in listOf(exact, cropToggle)) tools.addView(button, LinearLayout.LayoutParams(0, -2, 1f))
        cropOptions = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = StudioStyle.shape(StudioStyle.surface, dp(12))
            setPadding(dp(8), 0, dp(8), dp(4))
            visibility = if (state?.getBoolean("cropToolsOpen") == true) View.VISIBLE else View.GONE
        }
        controls.addView(cropOptions)
        cropToggle.isSelected = cropOptions.visibility == View.VISIBLE
        cropToggle.setOnClickListener {
            val show = cropOptions.visibility != View.VISIBLE
            cropOptions.visibility = if (show) View.VISIBLE else View.GONE
            cropToggle.isSelected = show
        }
        cropOptions.label("Drag the green frame, or pick a crop size.", 13, StudioStyle.muted)
        val options = LinearLayout(this)
        cropOptions.addView(options)
        listOf("Full" to null, "16:9" to 16f/9f, "1:1" to 1f, "9:16" to 9f/16f).forEach { (name, ratio) ->
            options.addView(makeButton(name) {
                if (videoWidth > 0 && videoHeight > 0) setCrop(
                    ratio?.let { ClipCrop.fit(videoWidth, videoHeight, it) } ?: ClipCrop.FULL
                )
            }, LinearLayout.LayoutParams(0, -2, 1f))
        }
        save = footer.button("Save edited copy", true) { export() }
        progress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply { max = 100 }
        footer.addView(progress, LinearLayout.LayoutParams(-1, dp(12)))
        cancel = footer.button("Cancel export") { cancelExport() }
        resultActions = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(resultActions)
        video.setOnPreparedListener { player ->
            if (player.duration <= 0 || player.videoWidth <= 0 || player.videoHeight <= 0) {
                showPreviewError()
                return@setOnPreparedListener
            }
            prepared = true
            previewFailed = false
            videoWidth = player.videoWidth
            videoHeight = player.videoHeight
            if (range?.duration != player.duration) range = ClipRange(0, player.duration, player.duration)
            syncRange()
            video.seekTo(range?.start?.coerceAtLeast(1) ?: 1)
            play.text = "Play"
            if (!busy && resultActions.childCount == 0) status.text = "Your original stays untouched."
            guide.invalidate()
            syncUi()
            startFrameIndex(warmAtOpen = true)
        }
        video.setOnCompletionListener {
            video.seekTo(range?.start ?: 0)
            play.text = "Play"
        }
        video.setOnErrorListener { _, _, _ -> showPreviewError(); true }
        val savedUri = state?.getString("source")?.let(Uri::parse)
        val initial = savedUri ?: intent.data
        if (initial != null) {
            open(initial)
            if (savedUri != null) {
                val d = state.getInt("duration")
                if (d > 0) range = ClipRange(state.getInt("start"), state.getInt("end"), d)
                stepped = state.getBoolean("stepped")
                focused = if (state.getBoolean("endFocus")) TrimHandle.END else TrimHandle.START
                state.getFloatArray("crop")?.takeIf { it.size == 4 }
                    ?.let { crop = ClipCrop(it[0], it[1], it[2], it[3]) }
            }
        } else if (state == null) {
            root.post { if (!isFinishing && source == null && !picking) pickVideo() }
        }
        syncUi()
    }

    override fun onSaveInstanceState(out: Bundle) {
        source?.let { out.putString("source", it.toString()) }
        range?.let { out.putInt("duration", it.duration); out.putInt("start", it.start); out.putInt("end", it.end) }
        out.putBoolean("stepped", stepped)
        out.putBoolean("endFocus", focused == TrimHandle.END)
        out.putBoolean("cropToolsOpen", cropOptions.visibility == View.VISIBLE)
        out.putFloatArray("crop", floatArrayOf(crop.left, crop.top, crop.right, crop.bottom))
        super.onSaveInstanceState(out)
    }

    override fun onStart() {
        super.onStart()
        inForeground = true
        handler.post(tick)
        if (frameRequested) refreshFrameAndWarm()
    }

    override fun onStop() {
        inForeground = false
        cancelWarm()
        handler.removeCallbacks(tick)
        if (prepared) pausePreview()
        super.onStop()
    }

    override fun onDestroy() {
        closed.set(true)
        handler.removeCallbacksAndMessages(null)
        engine?.cancel()
        frameIndexJob?.cancel(true)
        frameJob?.cancel(true)
        frameWorker.shutdownNow()
        stills.evictAll()
        if (!savingCopy) staged?.delete()
        video.stopPlayback()
        super.onDestroy()
    }

    private fun pickVideo() {
        if (busy || picking) return
        pausePreview()
        picking = true
        try {
            startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
                .setType("video/*").addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                .putExtra(Intent.EXTRA_LOCAL_ONLY, true), PICK)
        } catch (_: RuntimeException) {
            picking = false
            status.text = "No Android file picker is available."
        }
    }

    @Deprecated("Framework document result")
    override fun onActivityResult(request: Int, result: Int, data: Intent?) {
        super.onActivityResult(request, result, data)
        if (request != PICK) return
        picking = false
        if (result == RESULT_OK) data?.data?.let(::open)
    }

    private fun open(uri: Uri) {
        sourceEpoch++
        frameIndexJob?.cancel(true)
        frameIndexJob = null
        frameMap = null
        frameUnavailable = false
        failedFrames.clear()
        stills.evictAll()
        batchAllowed = true
        stepDirection = 1
        stepped = false
        focused = TrimHandle.START
        clearStill()
        source = uri
        range = null
        crop = ClipCrop.FULL
        previewFailed = false
        resultActions.removeAllViews()
        loadPreview()
    }

    private fun loadPreview() {
        val uri = source ?: return
        prepared = false
        previewFailed = false
        if (resultActions.childCount == 0) status.text = "Opening local video…"
        syncUi()
        video.setVideoURI(uri)
    }

    private fun showPreviewError() {
        prepared = false
        previewFailed = true
        status.text = "This video couldn’t be opened. Choose a playable MP4 saved on your phone."
        syncUi()
    }

    private fun pausePreview() {
        if (prepared && video.isPlaying) video.pause()
        play.text = "Play"
    }

    private fun dragTrim(handle: TrimHandle, value: Int, final: Boolean) {
        if (!prepared || busy) return
        val old = range ?: return
        focused = handle
        val next = if (handle == TrimHandle.START) old.moveStart(value) else old.moveEnd(value)
        range = next
        val now = android.os.SystemClock.uptimeMillis()
        if (final || now - lastSeekAt >= 90) {
            val time = if (handle == TrimHandle.START) next.start else (next.end - 1).coerceAtLeast(next.start)
            video.seekTo(time)
            lastSeekAt = now
        }
        syncRange()
        syncUi()
        if (final) previewHandle(handle)
    }

    private fun cancelWarm() {
        frameEpoch++
        frameJob?.cancel(false)
        frameJob = null
    }

    private fun clearStill() {
        cancelWarm()
        frameRequested = false
        displayedFrame = -1
        still.setImageDrawable(null)
        still.visibility = View.INVISIBLE
        frameCover.visibility = View.INVISIBLE
    }

    private fun previewHandle(handle: TrimHandle) {
        if (!prepared || busy) return
        val r = range ?: return
        if (focused != handle) cancelWarm()
        focused = handle
        pausePreview()
        frameRequested = true
        frameMap?.shownFrame(handle, r)?.let(failedFrames::remove)
        timeline.show(r, focused)
        refreshFrameAndWarm()
        startFrameIndex(warmAtOpen = false)
    }

    private fun startFrameIndex(warmAtOpen: Boolean) {
        if (!prepared || busy || frameUnavailable || frameMap != null || frameIndexJob != null) return
        val r = range ?: return
        val uri = source ?: return
        val epoch = sourceEpoch
        val context = applicationContext
        frameIndexJob = frameWorker.submit {
            val map = runCatching { ClipFrames.index(context, uri, r.duration) }.getOrNull()
            handler.post {
                if (closed.get() || sourceEpoch != epoch) return@post
                frameIndexJob = null
                frameMap = map?.takeIf { it.size > 0 }
                frameUnavailable = frameMap == null
                if (frameRequested) refreshFrameAndWarm()
                else {
                    syncFrames()
                    if (warmAtOpen && !video.isPlaying) warmFrames(background = true)
                }
            }
        }
    }

    private fun refreshFrameAndWarm() {
        if (!prepared || busy || !frameRequested) return
        val r = range ?: return
        val map = frameMap
        val index = map?.shownFrame(focused, r) ?: -1
        val bitmap = if (index < 0) null else stills.get(index)
        if (bitmap == null) {
            // Never leave the bitmap of a different boundary visible during a seek.
            if (displayedFrame != -1) {
                displayedFrame = -1
                still.setImageDrawable(null)
                still.visibility = View.INVISIBLE
            }
            val failed = frameUnavailable || index in failedFrames
            frameCover.text = if (failed) "Frame preview unavailable" else "Preparing frame preview…"
            frameCover.visibility = View.VISIBLE
            frameStatus.text = if (failed) "Drag the timeline to another point to try again."
                else "Loading ${focused.title.lowercase()} frame…"
        } else if (map != null) {
            if (displayedFrame != index) {
                still.setImageBitmap(bitmap)
                still.visibility = View.VISIBLE
                displayedFrame = index
            }
            frameCover.visibility = View.INVISIBLE
            val pts = time((map.timeUs(index) / 1000L).toInt())
            frameStatus.text = "${focused.title} frame ${index + 1} of ${map.size}   ·   $pts"
        }
        syncFrames()
        warmFrames()
    }

    private fun warmFrames(background: Boolean = false) {
        if (!prepared || busy || !inForeground || frameJob != null || (!frameRequested && !background)) return
        val map = frameMap ?: return
        val range = range ?: return
        val uri = source ?: return
        val center = map.shownFrame(focused, range)
        val opposite = if (focused == TrimHandle.START) TrimHandle.END else TrimHandle.START
        val other = map.shownFrame(opposite, range)
        val w = videoWidth
        val h = videoHeight
        val indices = FrameWarmup.next(map.size, center, other, stepDirection, ClipFrames.batchSize(w, h)) {
            stills.get(it) != null || it in failedFrames
        } ?: return
        val ticket = ++frameEpoch
        val epoch = sourceEpoch
        val context = applicationContext
        val permitBatch = batchAllowed
        frameJob = frameWorker.submit {
            fun live() = !closed.get() && frameEpoch == ticket
            val result = runCatching {
                ClipFrames.warm(context, uri, map, indices, center, w, h, permitBatch, ::live) { i, bitmap ->
                    if (!live()) bitmap?.recycle()
                    else handler.post {
                        if (!live() || sourceEpoch != epoch) {
                            bitmap?.recycle()
                            return@post
                        }
                        if (bitmap != null) stills.put(i, bitmap) else failedFrames.add(i)
                        if (frameRequested) refreshFrameAndWarm()
                    }
                }
            }
            handler.post {
                if (!live() || sourceEpoch != epoch) return@post
                frameJob = null
                batchAllowed = result.getOrDefault(false)
                if (result.isFailure) indices.filter { stills.get(it) == null }.forEach(failedFrames::add)
                if (frameRequested) refreshFrameAndWarm()
                else if (background) warmFrames(background = true)
            }
        }
    }

    private fun readyStep(direction: Int): ClipRange? {
        val r = range ?: return null
        val map = frameMap ?: return null
        val next = map.step(focused, r, direction) ?: return null
        return next.takeIf { stills.get(map.shownFrame(focused, it)) != null }
    }

    private fun stepFrame(direction: Int) {
        if (!prepared || busy || !frameRequested) return
        val next = readyStep(direction) ?: return
        range = next
        stepped = true
        stepDirection = direction
        syncRange()
        // A button is enabled only for an already decoded frame: update in this UI turn.
        refreshFrameAndWarm()
        save.isEnabled = range?.hasCut() == true || !crop.isFull()
    }

    private fun syncFrames() {
        val ready = prepared && !busy && range != null
        startFocus.isEnabled = ready && !frameUnavailable
        endFocus.isEnabled = startFocus.isEnabled
        startFocus.isSelected = focused == TrimHandle.START
        endFocus.isSelected = focused == TrimHandle.END
        startFocus.setTextColor(if (startFocus.isSelected) accent else Color.WHITE)
        endFocus.setTextColor(if (endFocus.isSelected) accent else Color.WHITE)
        previousFrame.isEnabled = ready && frameRequested && readyStep(-1) != null
        nextFrame.isEnabled = ready && frameRequested && readyStep(1) != null
        if (!frameRequested) frameStatus.text = if (frameUnavailable)
            "Frame preview unavailable for this file. You can still drag the handles."
        else "Select a cut to step by frame"
    }

    private fun exactTrim() {
        val r = range ?: return
        val form = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(24), 0, dp(24), 0) }
        fun field(label: String, ms: Int) = EditText(this).apply {
            hint = label
            contentDescription = label
            isSingleLine = true
            setText(time(ms))
            form.label(label, 14)
            form.addView(this)
        }
        val start = field("Start (minutes:seconds)", r.start)
        val end = field("End (minutes:seconds)", r.end)
        val dialog = android.app.AlertDialog.Builder(this).setTitle("Trim times")
            .setView(form).setNegativeButton("Cancel", null).setPositiveButton("Apply", null).create()
        dialog.show()
        dialog.getButton(android.app.AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val a = parseClipTime(start.text.toString())
            val b = parseClipTime(end.text.toString())
            when {
                a == null || a >= r.duration -> start.error = "Enter a time before the end of the clip."
                b == null || b > r.duration -> end.error = "Enter a time within the clip."
                b - a < minOf(r.duration, 250) -> end.error = "Leave at least 0.25 seconds of video."
                else -> {
                    range = ClipRange(a, b, r.duration)
                    stepped = false
                    clearStill()
                    pausePreview()
                    video.seekTo(a)
                    syncRange()
                    syncUi()
                    dialog.dismiss()
                }
            }
        }
    }

    private fun syncRange() {
        val r = range ?: return
        timeline.show(r, focused)
        trimLabel.text = "Trim   ${time(r.start)} – ${time(r.end)}   (${time(r.end - r.start)})"
    }

    private fun setCrop(selection: ClipCrop) {
        crop = selection
        guide.invalidate()
        syncUi()
    }

    private fun syncUi() {
        // Keep the preview surface attached while its metadata loads.
        controls.visibility = if (source == null || previewFailed || busy) View.GONE else View.VISIBLE
        choose.isEnabled = !busy
        play.isEnabled = prepared && !busy
        timeline.isEnabled = play.isEnabled
        syncFrames()
        exact.isEnabled = play.isEnabled
        save.isEnabled = prepared && !busy && (range?.hasCut() == true || !crop.isFull())
        footer.visibility = if (busy || prepared) View.VISIBLE else View.GONE
        save.visibility = if (busy) View.GONE else View.VISIBLE
        progress.visibility = if (busy) View.VISIBLE else View.GONE
        cancel.visibility = if (engine != null) View.VISIBLE else View.GONE
        if (busy) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    private fun export() {
        if (busy || !prepared) return
        if (RecorderService.phase !in setOf(RecorderService.Phase.OFF, RecorderService.Phase.READY,
                RecorderService.Phase.ARMED)) {
            status.text = "Finish recording before exporting."
            return
        }
        val uri = source ?: return
        val r = range ?: return
        if (!r.hasCut() && crop.isFull()) return
        val cropped = !crop.isFull()
        val item = MediaItem.Builder().setUri(uri).apply {
            if (r.hasCut()) setClippingConfiguration(MediaItem.ClippingConfiguration.Builder()
                .setStartPositionMs(r.start.toLong())
                .apply { if (r.end < r.duration) setEndPositionMs(r.end.toLong()) }
                .build())
        }.build()
        val edit = EditedMediaItem.Builder(item).apply {
            if (cropped) {
                val v = crop.forEncoder(videoWidth, videoHeight).ndc()
                setEffects(Effects(emptyList(), listOf(Crop(v[0], v[1], v[2], v[3]))))
            }
        }.build()
        val temp = try {
            File.createTempFile("rift-edit-", ".mp4", cacheDir)
        } catch (_: Exception) {
            status.text = "Not enough space to prepare the export."
            return
        }
        resultActions.removeAllViews()
        clearStill()
        frameIndexJob?.cancel(true)
        frameIndexJob = null
        // Invalidate a canceled index result; keep a completed timeline for the same source.
        sourceEpoch++
        pausePreview()
        prepared = false
        video.stopPlayback() // Free the device decoder before starting the export.
        staged = temp
        progress.isIndeterminate = true
        status.text = if (cropped) "Cropping video… Keep Rift Recorder open." else "Trimming video… Keep Rift Recorder open."
        try {
            val work = Transformer.Builder(this)
                .setVideoMimeType(MimeTypes.VIDEO_H264)
                .setAudioMimeType(MimeTypes.AUDIO_AAC)
                .experimentalSetTrimOptimizationEnabled(!cropped && !stepped && r.start > 0)
                .addListener(object : Transformer.Listener {
                    override fun onCompleted(composition: Composition, exportResult: ExportResult) {
                        engine = null
                        savingCopy = true
                        syncUi()
                        status.text = "Saving the edited copy…"
                        publish(temp)
                    }

                    override fun onError(composition: Composition, exportResult: ExportResult, error: ExportException) {
                        engine = null
                        temp.delete()
                        staged = null
                        finishExport("Couldn’t export this clip (${error.errorCodeName}). Original unchanged.")
                    }
                }).build()
            engine = work
            syncUi()
            // The serial preview worker may still be releasing a decoder; wait without
            // blocking the UI or starting a competing export decoder.
            frameWorker.execute {
                handler.post {
                    if (closed.get() || engine !== work) return@post
                    try { work.start(edit, temp.absolutePath) }
                    catch (_: Exception) { failExportStart(temp) }
                }
            }
        } catch (_: Exception) {
            failExportStart(temp)
        }
    }

    private fun failExportStart(temp: File) {
        engine?.cancel()
        engine = null
        temp.delete()
        staged = null
        finishExport("Couldn’t start the export. Original unchanged.")
    }

    private fun cancelExport() {
        val active = engine ?: return
        engine = null
        active.cancel()
        staged?.delete()
        staged = null
        finishExport("Export canceled. Original unchanged.")
    }

    private fun finishExport(message: String) {
        loadPreview()
        status.text = message
        // Retain the result or error while the preview reloads.
        if (resultActions.childCount == 0) resultActions.label(message, 14)
        syncUi()
    }

    private fun publish(file: File) {
        val resolver = applicationContext.contentResolver
        Thread({
            var inserted: Uri? = null
            var saved: Uri? = null
            try {
                check(!closed.get() && file.length() > 0)
                val label = "Rift-Edit-${System.currentTimeMillis()}.mp4"
                val values = ContentValues().apply {
                    put(MediaStore.Video.Media.DISPLAY_NAME, label)
                    put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                    put(MediaStore.Video.Media.RELATIVE_PATH, "${Environment.DIRECTORY_MOVIES}/WildRiftRecorder/Edits")
                    put(MediaStore.Video.Media.IS_PENDING, 1)
                }
                val target = checkNotNull(resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values))
                inserted = target
                checkNotNull(resolver.openOutputStream(target, "w")).use { out ->
                    file.inputStream().use { input ->
                        val buffer = ByteArray(256 * 1024)
                        while (true) {
                            check(!closed.get())
                            val n = input.read(buffer)
                            if (n < 0) break
                            out.write(buffer, 0, n)
                        }
                    }
                }
                check(!closed.get())
                check(resolver.update(target, ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) },
                    null, null) == 1)
                saved = target
            } catch (_: Exception) {
                inserted?.let { runCatching { resolver.delete(it, null, null) } }
            } finally {
                file.delete()
            }
            handler.post {
                if (closed.get()) return@post
                savingCopy = false
                staged = null
                val copy = saved
                if (copy != null) {
                    resultActions.button("Play edited copy") {
                        openResult(Intent(Intent.ACTION_VIEW).setDataAndType(copy, "video/mp4"))
                    }
                    resultActions.button("Share edited copy") {
                        val send = Intent(Intent.ACTION_SEND).setType("video/mp4")
                            .putExtra(Intent.EXTRA_STREAM, copy)
                            .apply { clipData = ClipData.newRawUri("Edited recording", copy) }
                            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        openResult(Intent.createChooser(send, "Share edited copy"))
                    }
                    finishExport("Saved in Movies / WildRiftRecorder / Edits. Original unchanged.")
                } else finishExport("Couldn’t save the edited copy. Check free space and try again.")
            }
        }, "RiftClipSave").start()
    }

    private fun openResult(intent: Intent) {
        try { startActivity(intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)) }
        catch (_: RuntimeException) { Toast.makeText(this, "No app could open this video.", Toast.LENGTH_SHORT).show() }
    }

    @Deprecated("Framework back handling")
    override fun onBackPressed() {
        if (savingCopy) { Toast.makeText(this, "Saving the edited copy…", Toast.LENGTH_SHORT).show(); return }
        if (engine != null) {
            android.app.AlertDialog.Builder(this).setMessage("Cancel this export?")
                .setNegativeButton("Keep exporting", null)
                .setPositiveButton("Cancel export") { _, _ -> cancelExport() }.show()
            return
        }
        super.onBackPressed()
    }

    private fun time(ms: Int): String = String.format(Locale.ROOT, "%d:%02d.%03d",
        ms / 60000, (ms / 1000) % 60, ms % 1000)
    private fun dp(n: Int): Int = (n * resources.displayMetrics.density + 0.5f).toInt()
    private fun LinearLayout.label(value: String, size: Int, color: Int = Color.WHITE) = TextView(this@ClipEditorActivity)
        .apply {
            text = value; textSize = size.toFloat(); setTextColor(color)
            if (size >= 17) setTypeface(null, Typeface.BOLD)
            setPadding(0, dp(5), 0, dp(5))
            this@label.addView(this)
        }
    private fun makeButton(value: String, primary: Boolean = false, click: () -> Unit) =
        Button(this).apply {
            text = value
            StudioStyle.style(this, primary = primary)
            setOnClickListener { click() }
        }
    private fun LinearLayout.button(value: String, primary: Boolean = false, click: () -> Unit) =
        makeButton(value, primary, click).also { addView(it) }
    private inner class CropGuide : View(this@ClipEditorActivity) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        private var origin = ClipCrop.FULL
        private var mode = 0
        private var ox = 0f
        private var oy = 0f
        private fun surface() = RectF(video.left.toFloat(), video.top.toFloat(), video.right.toFloat(), video.bottom.toFloat())
        private fun frame(s: RectF) = RectF(
            s.left + crop.left * s.width(), s.top + crop.top * s.height(),
            s.left + crop.right * s.width(), s.top + crop.bottom * s.height()
        )

        override fun onDraw(canvas: Canvas) {
            if (!prepared) return
            val s = surface()
            val f = frame(s)
            paint.style = Paint.Style.FILL
            paint.color = 0x99000000.toInt()
            canvas.drawRect(s.left, s.top, s.right, f.top, paint)
            canvas.drawRect(s.left, f.bottom, s.right, s.bottom, paint)
            canvas.drawRect(s.left, f.top, f.left, f.bottom, paint)
            canvas.drawRect(f.right, f.top, s.right, f.bottom, paint)
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = dp(2).toFloat()
            paint.color = accent
            canvas.drawRect(f, paint)
            paint.style = Paint.Style.FILL
            val h = dp(4).toFloat()
            for (x in listOf(f.left, f.right)) for (y in listOf(f.top, f.bottom)) canvas.drawCircle(x, y, h, paint)
        }

        override fun onTouchEvent(event: MotionEvent): Boolean {
            if (!prepared || busy) return false
            val s = surface()
            if (s.width() <= 0 || s.height() <= 0) return false
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    val f = frame(s)
                    val slop = dp(22).toFloat()
                    if (!RectF(f).apply { inset(-slop, -slop) }.contains(event.x, event.y)) return false
                    mode = 0
                    val xSlop = minOf(slop, f.width() / 3)
                    val ySlop = minOf(slop, f.height() / 3)
                    if (abs(event.x - f.left) < xSlop) mode = mode or ClipCrop.LEFT
                    if (abs(event.x - f.right) < xSlop) mode = mode or ClipCrop.RIGHT
                    if (abs(event.y - f.top) < ySlop) mode = mode or ClipCrop.TOP
                    if (abs(event.y - f.bottom) < ySlop) mode = mode or ClipCrop.BOTTOM
                    if (mode == 0) {
                        if (crop.isFull()) return false
                        mode = ClipCrop.MOVE
                    }
                    origin = crop; ox = event.x; oy = event.y
                    parent.requestDisallowInterceptTouchEvent(true)
                    return true
                }
                MotionEvent.ACTION_MOVE -> {
                    if (mode == 0) return false
                    setCrop(origin.fromDrag(mode, (event.x - ox) / s.width(), (event.y - oy) / s.height()))
                    return true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    parent.requestDisallowInterceptTouchEvent(false)
                    if (event.actionMasked == MotionEvent.ACTION_UP) performClick()
                    mode = 0
                    return true
                }
            }
            return true
        }

        override fun performClick(): Boolean { super.performClick(); return true }
    }

    private companion object { const val PICK = 61 }
}
