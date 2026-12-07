package dev.logicaltea.recorder

import android.app.*
import android.content.*
import android.content.pm.ServiceInfo
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.*
import android.provider.Settings

class RecorderService : Service() {
    enum class Phase { OFF, READY, CONSENT, ARMING, ARMED, STARTING, RECORDING, SAVING }
    companion object {
        const val ARM = "dev.logicaltea.recorder.ARM"
        const val ARM_ONCE = "dev.logicaltea.recorder.ARM_ONCE"
        const val REQUEST = "dev.logicaltea.recorder.REQUEST"
        const val SHORTCUT_APPROVED = "dev.logicaltea.recorder.SHORTCUT_APPROVED"
        const val SHORTCUT_PORTRAIT = "shortcutPortrait"
        const val CONSENT = "dev.logicaltea.recorder.CONSENT"
        const val STOP = "dev.logicaltea.recorder.STOP"
        const val DISARM = "dev.logicaltea.recorder.DISARM"
        const val RESULT = "result"
        const val CONSENT_ID = "consentId"
        const val GRANT = "grant"
        const val PRESET = "preset"
        const val GAME_AUDIO = "gameAudio"
        const val LAST_AUDIO = "lastAudioStatus"
        const val PREFS = "recorder"
        const val LAST = "lastClip"
        private const val CHANNEL = "recording"
        private const val ID = 505
        private const val IDLE_SHARING_TIMEOUT = 15 * 60 * 1000L
        @Volatile var sharingArmed = false
            private set
        @Volatile var phase = Phase.OFF
            private set
        @Volatile var detail = "Recorder is off."
            private set
    }

    private val main = Handler(Looper.getMainLooper())
    private val workerThread = HandlerThread("capture-session")
    private lateinit var worker: Handler
    private lateinit var controller: FloatingController
    private lateinit var shake: ShakeDetector
    private var repeatRequested = false
    private var requestNonce = 0L
    private var sessionGeneration = 0
    private var endAfterSave = false
    private var closing = false
    private val screenOff = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == Intent.ACTION_SCREEN_OFF && sharingArmed && !closing)
                dismissController()
        }
    }
    private val idleExpiry = Runnable {
        if (phase == Phase.ARMED) endArmedSession("Disarmed after 15 minutes without recording.")
    }
    private var overlay = false
    private var foreground = false
    private var id = 0
    private var startedAt = 0L
    private var preset = 4
    private var wantsAudio = false
    private var portraitAtRequest = false
    private var captureNotice: String? = null
    private data class Saved(
        val uri: Uri?, val audioStatus: String?, val captureStatus: String?, val error: Throwable?,
    )
    private var destroyed = false
    private val notifications by lazy { requireNotNull(getSystemService(NotificationManager::class.java)) }
    // Only accessed from the capture-session thread.
    private var engine: CaptureEngine? = null
    private var projection: MediaProjection? = null
    private var sharedDisplay: VirtualDisplay? = null
    private var projectionCallback: MediaProjection.Callback? = null

    override fun onCreate() {
        super.onCreate()
        workerThread.start()
        worker = Handler(workerThread.looper)
        controller = FloatingController(this, onTap = { askForGrant() }, onDismiss = { dismissController() })
        shake = ShakeDetector(this) { if (phase == Phase.RECORDING) finishCapture() }
        notifications.createNotificationChannel(
            NotificationChannel(CHANNEL, "Recording controls", NotificationManager.IMPORTANCE_LOW)
        )
        val filter = IntentFilter(Intent.ACTION_SCREEN_OFF)
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(screenOff, filter, RECEIVER_NOT_EXPORTED)
        else @Suppress("DEPRECATION") registerReceiver(screenOff, filter)
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ARM, ARM_ONCE, REQUEST -> {
                if (closing) return START_NOT_STICKY
                val action = intent.action
                if (phase == Phase.OFF || phase == Phase.READY || phase == Phase.ARMED) {
                    if (action == ARM || action == ARM_ONCE) overlay = true
                    preset = intent.getIntExtra(PRESET, 4)
                    wantsAudio = intent.getBooleanExtra(GAME_AUDIO, false)
                    if (phase == Phase.ARMED) {
                        if (action == REQUEST) askForGrant() else showArmedReady()
                    } else if (promote(false, "Ready to record")) {
                        phase = Phase.READY
                        when (action) {
                            ARM_ONCE -> askForGrant(armOnce = true)
                            REQUEST -> askForGrant()
                            else -> showReady()
                        }
                    } else stopSelf()
                }
            }
            SHORTCUT_APPROVED -> {
                val grant = if (Build.VERSION.SDK_INT >= 33)
                    intent.getParcelableExtra(GRANT, Intent::class.java)
                else @Suppress("DEPRECATION") intent.getParcelableExtra<Intent>(GRANT)
                if (grant != null && !closing && !sharingArmed && Settings.canDrawOverlays(this) &&
                    (phase == Phase.OFF || phase == Phase.READY)) {
                    val settings = getSharedPreferences(PREFS, MODE_PRIVATE)
                    overlay = true
                    preset = settings.getInt(PRESET, 4)
                    wantsAudio = settings.getBoolean(GAME_AUDIO, false)
                    portraitAtRequest = intent.getBooleanExtra(SHORTCUT_PORTRAIT, captureIsPortrait(this))
                    launchArmedSession(grant)
                } else if (!foreground) stopSelf()
            }
            CONSENT -> {
                if (phase == Phase.CONSENT && requestNonce != 0L &&
                    intent.getLongExtra(CONSENT_ID, 0L) == requestNonce) {
                    requestNonce = 0
                    val data = if (Build.VERSION.SDK_INT >= 33)
                        intent.getParcelableExtra(GRANT, Intent::class.java)
                    else @Suppress("DEPRECATION") intent.getParcelableExtra<Intent>(GRANT)
                    if (intent.getIntExtra(RESULT, Activity.RESULT_CANCELED) == Activity.RESULT_OK && data != null) {
                        if (repeatRequested) launchArmedSession(data) else launchCapture(data)
                    } else showReady("Screen capture canceled.")
                } else if (!foreground) stopSelf()
            }
            STOP -> if (phase == Phase.RECORDING || phase == Phase.STARTING) finishCapture()
                else if (!foreground) stopSelf()
            DISARM -> dismissController()
            else -> if (!foreground) stopSelf()
        }
        return START_NOT_STICKY
    }

    private fun dismissController() {
        if (sharingArmed) {
            when (phase) {
                Phase.STARTING, Phase.RECORDING -> {
                    endAfterSave = true
                    finishCapture()
                }
                Phase.SAVING -> endAfterSave = true
                else -> endArmedSession("Screen sharing disarmed.")
            }
            return
        }
        if (phase != Phase.READY && phase != Phase.CONSENT && phase != Phase.OFF) return
        requestNonce = 0
        controller.hide()
        overlay = false
        detail = "Floating button dismissed. Enable it again whenever you’re ready."
        stopSelf()
    }

    private fun promote(recording: Boolean, label: String): Boolean = try {
        val note = notification(label, recording)
        if (Build.VERSION.SDK_INT >= 34) {
            val type = if (recording) ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
                else ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            startForeground(ID, note, type)
        } else if (recording) {
            startForeground(ID, note, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        } else {
            // Before API 34 the armed overlay needs no typed foreground service.
            @Suppress("DEPRECATION")
            startForeground(ID, note, 0)
        }
        foreground = true
        true
    } catch (e: RuntimeException) {
        detail = "Android would not start the recorder: ${e.message ?: e.javaClass.simpleName}"
        false
    }

    private fun askForGrant(armOnce: Boolean = false) {
        if (phase != Phase.READY && phase != Phase.ARMED) return
        // Record display orientation before launching any Android UI.
        portraitAtRequest = captureIsPortrait(this)
        if (!armOnce && !CaptureEngine.isPresetSupported(preset, portraitAtRequest)) {
            val name = if (portraitAtRequest) "portrait" else "landscape"
            val message = "This resolution and FPS are unavailable in $name. Try a lower setting."
            if (phase == Phase.ARMED) showArmedReady(message) else showReady(message)
            return
        }
        if (phase == Phase.ARMED) {
            launchCapture(null)
            return
        }
        repeatRequested = armOnce
        requestNonce = SystemClock.elapsedRealtimeNanos().coerceAtLeast(1L)
        phase = Phase.CONSENT
        detail = "Waiting for Android screen sharing permission."
        controller.hide()
        try {
            startActivity(Intent(this, CaptureConsentActivity::class.java)
                .putExtra(CONSENT_ID, requestNonce).addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS,
                ))
        } catch (_: RuntimeException) {
            requestNonce = 0
            showReady("Open Rift Recorder to grant screen capture permission.")
        }
    }

    private fun launchArmedSession(data: Intent) {
        val generation = ++sessionGeneration
        val initialPreset = preset
        val initialPortrait = portraitAtRequest
        sharingArmed = true
        endAfterSave = false
        phase = Phase.ARMING
        detail = "Arming screen sharing. Not recording."
        if (!promote(true, detail)) {
            sharingArmed = false
            showReady(detail)
            return
        }
        worker.post {
            try {
                val proj = requireNotNull(getSystemService(MediaProjectionManager::class.java))
                    .getMediaProjection(Activity.RESULT_OK, data)
                    ?: error("Screen capture permission expired.")
                projection = proj
                val callback = object : MediaProjection.Callback() {
                    override fun onStop() {
                        main.post {
                            if (destroyed || generation != sessionGeneration || !sharingArmed) return@post
                            when (phase) {
                                Phase.STARTING, Phase.RECORDING -> {
                                    endAfterSave = true
                                    finishCapture()
                                }
                                Phase.SAVING -> endAfterSave = true
                                else -> endArmedSession("Android ended screen sharing. Arm again to continue.")
                            }
                        }
                    }
                }
                projectionCallback = callback
                proj.registerCallback(callback, worker)
                // One virtual display per grant, with NO attached capture or encoding Surface while idle.
                val dimensions = NativePresets.get(initialPreset).forOrientation(initialPortrait)
                sharedDisplay = proj.createVirtualDisplay(
                    "Rift Recorder — armed", dimensions.width, dimensions.height, resources.displayMetrics.densityDpi,
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, null, null, worker,
                ) ?: error("Android could not arm screen sharing.")
                main.post armedResult@{
                    if (destroyed || generation != sessionGeneration || phase != Phase.ARMING) return@armedResult
                    showArmedReady()
                }
            } catch (failure: Exception) {
                closeProjection()
                main.post {
                    if (!destroyed && generation == sessionGeneration && phase == Phase.ARMING) {
                        sharingArmed = false
                        showReady("Could not arm: ${failure.message ?: failure.javaClass.simpleName}")
                    }
                }
            }
        }
    }

    private fun showArmedReady(message: String? = null) {
        if (destroyed || closing) return
        phase = Phase.ARMED
        detail = listOfNotNull(message, "Armed. Not recording.").joinToString(" ")
        if (!controller.show()) {
            detail += " Open the app to start a clip."
        }
        notifications.notify(ID, notification(detail, true))
        main.removeCallbacks(idleExpiry)
        main.postDelayed(idleExpiry, IDLE_SHARING_TIMEOUT)
    }

    private fun endArmedSession(message: String) {
        if (closing) return
        closing = true
        controller.hide()
        main.removeCallbacks(idleExpiry)
        ++sessionGeneration
        requestNonce = 0
        detail = message
        worker.post {
            closeProjection()
            main.post { if (!destroyed) stopSelf() }
        }
    }

    private fun showReady(message: String? = null) {
        if (destroyed) return
        if (!overlay) {
            controller.hide()
            phase = Phase.OFF
            detail = message ?: "Recorder is off."
            stopSelf()
            return
        }
        phase = Phase.READY
        if (!promote(false, message ?: "Floating controller ready")) {
            stopSelf()
            return
        }
        detail = message ?: "Floating controller ready. Open your game."
        if (!Settings.canDrawOverlays(this) || !controller.show()) {
            detail = message ?: "Floating controller unavailable. Open the app to record."
        }
    }

    private fun launchCapture(data: Intent?) {
        val reuse = data == null
        main.removeCallbacks(idleExpiry)
        controller.hide()
        phase = Phase.STARTING
        detail = "Preparing hardware capture…"
        val token = ++id
        val selected = preset
        val captureAudio = wantsAudio
        val portrait = portraitAtRequest
        captureNotice = null
        if (!reuse && !promote(true, "Preparing recording…")) {
            showReady(detail)
            return
        }
        if (reuse) notifications.notify(ID, notification(detail, true))
        // Let consent or overlay window leave the compositor before attaching an encoder.
        main.postDelayed({
            if (destroyed || phase != Phase.STARTING || token != id) return@postDelayed
            worker.post {
                try {
                    val proj = if (reuse) checkNotNull(projection) { "Screen sharing is no longer armed." } else {
                        val consent = requireNotNull(data)
                        val fresh = requireNotNull(getSystemService(MediaProjectionManager::class.java))
                            .getMediaProjection(Activity.RESULT_OK, consent)
                            ?: error("Screen capture permission expired.")
                        projection = fresh
                        val callback = object : MediaProjection.Callback() {
                            override fun onStop() {
                                main.post { if (!destroyed && token == id &&
                                    (phase == Phase.RECORDING || phase == Phase.STARTING)) finishCapture() }
                            }
                        }
                        projectionCallback = callback
                        fresh.registerCallback(callback, worker)
                        fresh
                    }
                    val borrowedDisplay = if (reuse) checkNotNull(sharedDisplay) else null
                    val capture = CaptureEngine(this, proj, selected,
                        gameAudio = captureAudio,
                        portrait = portrait,
                        sharedDisplay = borrowedDisplay,
                        onAudioNotice = { notice ->
                            main.post {
                                if (!destroyed && token == id &&
                                    (phase == Phase.STARTING || phase == Phase.RECORDING)) {
                                    captureNotice = notice
                                    detail = notice
                                    if (phase == Phase.RECORDING) notifications.notify(ID, notification(detail, true))
                                }
                            }
                        }
                    ) { failure ->
                        main.post {
                            if (!destroyed && token == id &&
                                (phase == Phase.RECORDING || phase == Phase.STARTING)) finishCapture(failure)
                        }
                    }
                    engine = capture
                    capture.start()
                    main.post started@{
                        if (destroyed || token != id || phase != Phase.STARTING) return@started
                        phase = Phase.RECORDING
                        startedAt = System.currentTimeMillis()
                        val gesture = shake.start()
                        detail = captureNotice ?: if (gesture) "Recording • Shake twice to stop."
                            else "Recording • Stop from the notification."
                        notifications
                            .notify(ID, notification(detail, true))
                    }
                } catch (t: Throwable) {
                    cleanup(false, closeSession = !reuse)
                    main.post {
                        if (!destroyed && token == id && phase == Phase.STARTING) {
                            val message = "Could not start: ${t.message ?: t.javaClass.simpleName}"
                            if (reuse) showArmedReady(message) else showReady(message)
                        }
                    }
                }
            }
        }, if (reuse) 100 else 450)
    }

    private fun finishCapture(failure: Throwable? = null) {
        phase = Phase.SAVING
        startedAt = 0
        detail = "Finishing MP4…"
        shake.stop()
        notifications.notify(ID, notification(detail, true))
        val keepSharing = sharingArmed
        worker.post {
            // The encoder can fail after valid frames were written. Finalize rather than
            // discard; CaptureEngine decides if the partial file is safe to publish.
            val saved = cleanup(true, closeSession = !keepSharing)
            val uri = saved.uri
            main.post saved@{
                if (destroyed) return@saved
                if (uri != null) {
                    val clipDetail = listOfNotNull(saved.captureStatus, saved.audioStatus)
                        .joinToString(" ").ifBlank { null }
                    getSharedPreferences(PREFS, MODE_PRIVATE).edit().putString(LAST, uri.toString())
                        .putString(LAST_AUDIO, clipDetail).apply()
                    vibrateSaved()
                    if (notifications.areNotificationsEnabled()) {
                        notifications.notify(
                            ID + 1, Notification.Builder(this, CHANNEL)
                                .setSmallIcon(R.drawable.ic_record)
                                .setContentTitle(if (saved.captureStatus == null) "Recording saved" else "Partial recording saved")
                                .setContentText(clipDetail ?: "Tap to play your MP4.")
                                .setContentIntent(PendingIntent.getActivity(this, ID + 1,
                                    Intent(Intent.ACTION_VIEW).setDataAndType(uri, "video/mp4")
                                        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION),
                                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE))
                                .setAutoCancel(true).build()
                        )
                    }
                }
                val problem = failure ?: saved.error
                val outcome = if (uri != null)
                    listOfNotNull(saved.captureStatus ?: "Recording saved.", saved.audioStatus).joinToString(" ")
                    else if (problem != null) "No clip saved: ${problem.message ?: problem.javaClass.simpleName}"
                    else "No clip saved. The capture may have been too short or storage unavailable."
                if (!keepSharing) showReady(outcome)
                else if (endAfterSave) endArmedSession("$outcome Screen sharing ended.")
                else showArmedReady(outcome)
            }
        }
    }

    private fun cleanup(save: Boolean, closeSession: Boolean = true): Saved {
        val active = engine
        engine = null
        var result: Uri? = null
        var error: Throwable? = null
        try { if (save) result = active?.stop() else active?.abort() }
        catch (problem: Throwable) {
            error = problem
            runCatching { active?.abort() }
        }
        if (closeSession) closeProjection()
        return Saved(result, active?.audioOutcome, active?.captureOutcome, error)
    }

    private fun closeProjection() {
        runCatching { sharedDisplay?.release() }
        sharedDisplay = null
        runCatching { projectionCallback?.let { projection?.unregisterCallback(it) } }
        projectionCallback = null
        runCatching { projection?.stop() }
        projection = null
    }

    private fun vibrateSaved() {
        val vibrator = if (Build.VERSION.SDK_INT >= 31)
            getSystemService(VibratorManager::class.java)?.defaultVibrator
        else @Suppress("DEPRECATION") getSystemService(Vibrator::class.java)
        vibrator?.vibrate(VibrationEffect.createOneShot(35, VibrationEffect.DEFAULT_AMPLITUDE))
    }

    private fun notification(label: String, recording: Boolean): Notification {
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getService(this, 1,
            Intent(this, RecorderService::class.java).setAction(STOP), PendingIntent.FLAG_IMMUTABLE)
        val disarm = PendingIntent.getService(this, 2,
            Intent(this, RecorderService::class.java).setAction(DISARM), PendingIntent.FLAG_IMMUTABLE)
        val clip = recording && (phase == Phase.RECORDING || phase == Phase.STARTING || phase == Phase.SAVING)
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_record).setContentTitle("Rift Recorder")
            .setContentText(label).setContentIntent(open).setOngoing(true).setOnlyAlertOnce(true)
            .apply {
                if (clip && startedAt > 0) setWhen(startedAt).setUsesChronometer(true)
                if (clip) addAction(Notification.Action.Builder(null, "Stop & save", stop).build())
                if (!clip && overlay && !sharingArmed && phase == Phase.READY) {
                    addAction(Notification.Action.Builder(null, "Arm once", ArmOnceShortcut.pending(this@RecorderService)).build())
                }
                if (!clip || sharingArmed)
                    addAction(Notification.Action.Builder(null,
                        if (sharingArmed) "Disarm" else "Hide controller", disarm).build())
            }.build()
    }

    override fun onDestroy() {
        destroyed = true
        ++id
        ++sessionGeneration
        requestNonce = 0
        main.removeCallbacks(idleExpiry)
        runCatching { unregisterReceiver(screenOff) }
        shake.stop()
        controller.hide()
        worker.post { cleanup(false); workerThread.quitSafely() }
        if (foreground) stopForeground(STOP_FOREGROUND_REMOVE)
        sharingArmed = false
        phase = Phase.OFF
        super.onDestroy()
    }
}
