package dev.logicaltea.recorder

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.app.StatusBarManager
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.Icon
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.widget.*
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.Future

class MainActivity : Activity() {
    private val ui = Handler(Looper.getMainLooper())
    private lateinit var status: TextView
    private lateinit var phaseLabel: TextView
    private val ink = StudioStyle.background
    private val panel = StudioStyle.surface
    private val line = StudioStyle.border
    private val accent = StudioStyle.mint
    private val secondary = StudioStyle.muted
    private val alert = StudioStyle.warning
    private lateinit var captureSummary: TextView
    private val clipWorker = Executors.newSingleThreadExecutor()
    private var clipJob: Future<*>? = null
    private lateinit var arm: Button
    private lateinit var armOnce: Button
    private lateinit var record: Button
    private lateinit var stop: Button
    private lateinit var hide: Button
    private lateinit var last: LinearLayout
    private lateinit var resolution: Spinner
    private lateinit var speed: Spinner
    private lateinit var combinationStatus: TextView
    private lateinit var audio: CheckBox
    private lateinit var floatingPanel: LinearLayout
    private lateinit var settingsPanel: LinearLayout
    private data class Resolution(val label: String, val slow: Int, val fast: Int)
    private val modes = listOf(
        Resolution("1200 × 540", 3, 5), Resolution("1600 × 720", 0, 4),
        Resolution("1920 × 864", 1, 6), Resolution("2400 × 1080 (experimental)", 2, 7)
    )
    private val hardware = mutableMapOf<Pair<Int, Boolean>, Boolean>()
    private var desiredAction: String? = null
    private var displayedUri: Uri? = null
    private var firstRead = true
    private var selected = 4
    private val refresh = object : Runnable {
        override fun run() { refresh(); ui.postDelayed(this, 500) }
    }

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        val settings = getSharedPreferences(RecorderService.PREFS, MODE_PRIVATE)
        selected = settings.getInt(RecorderService.PRESET, 4)
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(20), dp(18), dp(30))
            setBackgroundColor(ink)
        }
        val scroll = ScrollView(this).apply {
            if (Build.VERSION.SDK_INT >= 35) setOnApplyWindowInsetsListener { view, insets ->
                val edges = insets.getInsets(android.view.WindowInsets.Type.systemBars())
                view.setPadding(edges.left, edges.top, edges.right, edges.bottom)
                insets
            }
            addView(content)
        }
        setContentView(scroll)
        content.label("RIFT RECORDER   /   1.4.2", 12, true, accent)
        content.label("Capture", 32, true)

        val controls = content.card()
        phaseLabel = controls.label("READY", 12, true, accent)
        status = controls.label("", 14, color = secondary).apply {
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        val actions = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        controls.addView(actions)
        record = actions.button("●  Record") { requestStart(RecorderService.REQUEST) }.apply {
            StudioStyle.style(this, record = true)
            contentDescription = "Record screen"
        }
        armOnce = actions.button("Arm once") {
            if (RecorderService.sharingArmed) dispatch(RecorderService.DISARM)
            else requestStart(RecorderService.ARM_ONCE)
        }
        stop = actions.button("Stop & save", primary = true) { dispatch(RecorderService.STOP) }
        captureSummary = controls.label("", 13, color = secondary)

        val recent = content.card()
        last = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        recent.addView(last)
        recent.button("Edit a video") {
            if (editorAvailable()) startActivity(Intent(this, ClipEditorActivity::class.java))
        }

        val floatingCard = content.card()
        val floatingControls = floatingCard.disclosure("Floating controls", state?.getBoolean("floatingOpen") == true)
        floatingPanel = floatingControls
        arm = floatingControls.button("Enable floating button") { requestStart(RecorderService.ARM) }
        floatingControls.button("Add Quick Settings tile") { addArmTile() }
        hide = floatingControls.button("Dismiss floating button") { dispatch(RecorderService.DISARM) }
        floatingControls.label("Tap the red dot to record, drag to move, or hold to dismiss. Shake twice while recording to stop.", 13, color = secondary)
        floatingControls.label("Arm once keeps screen sharing on without recording between clips. Disarm when done, or it ends after 15 idle minutes.", 13, color = secondary)

        val settingsCard = content.card().disclosure("Recording settings", state?.getBoolean("settingsOpen") == true)
        settingsPanel = settingsCard
        settingsCard.label("Portrait or landscape is detected when you tap record. Keep the same orientation until you stop.", 14, color = secondary)
        val resLabel = settingsCard.label("Resolution", 15, true, secondary)
        resolution = settingsCard.selector(modes.map { it.label }).apply { id = View.generateViewId() }
        resLabel.labelFor = resolution.id
        val initialResolution = modes.indexOfFirst { it.slow == selected || it.fast == selected }
            .takeIf { it >= 0 } ?: 1
        resolution.setSelection(initialResolution)
        val fpsLabel = settingsCard.label("Frame rate", 15, true, secondary)
        speed = settingsCard.selector(listOf("30 FPS", "60 FPS")).apply { id = View.generateViewId() }
        fpsLabel.labelFor = speed.id
        speed.setSelection(if (modes[initialResolution].fast == selected) 1 else 0)
        combinationStatus = settingsCard.label("", 14, true, accent)
        audio = CheckBox(this).apply {
            text = "Internal audio"
            textSize = 16f
            setTextColor(Color.WHITE)
            isChecked = settings.getBoolean(RecorderService.GAME_AUDIO, false)
            minHeight = dp(48)
            buttonTintList = ColorStateList.valueOf(accent)
        }
        settingsCard.addView(audio)
        settingsCard.label("Captures eligible app playback only. Pause other media for a clean clip.", 14, color = secondary)

        settingsCard.label("If gameplay stutters, try 1600 × 720 at 30 FPS.", 13, color = secondary)
        val listen = object : AdapterView.OnItemSelectedListener {
            override fun onNothingSelected(parent: AdapterView<*>?) = Unit
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                syncSelection()
            }
        }
        resolution.onItemSelectedListener = listen
        speed.onItemSelectedListener = listen
        audio.setOnCheckedChangeListener { _, checked ->
            settings.edit().putBoolean(RecorderService.GAME_AUDIO, checked).apply()
            updateSummary()
            if (RecorderService.phase == RecorderService.Phase.READY ||
                RecorderService.phase == RecorderService.Phase.ARMED) requestStart(RecorderService.ARM)
        }
        syncSelection()
    }

    private fun supported(id: Int, portrait: Boolean) =
        hardware.getOrPut(id to portrait) { CaptureEngine.isPresetSupported(id, portrait) }

    private fun supported(id: Int) = supported(id, false) || supported(id, true)

    private fun syncSelection() {
        val row = modes[resolution.selectedItemPosition.coerceIn(0, modes.lastIndex)]
        val next = if (speed.selectedItemPosition == 1) row.fast else row.slow
        val changed = next != selected
        selected = next
        updateSummary()
        getSharedPreferences(RecorderService.PREFS, MODE_PRIVATE).edit().putInt(RecorderService.PRESET, selected).apply()
        val landscape = supported(selected, false)
        val portrait = supported(selected, true)
        val canRecord = landscape || portrait
        combinationStatus.setTextColor(if (landscape && portrait) accent else alert)
        combinationStatus.text = when {
            !canRecord -> "Unavailable in portrait and landscape. Choose another resolution or frame rate."
            !portrait -> "Landscape only at this setting. For portrait, choose a lower resolution or frame rate."
            !landscape -> "Portrait only at this setting."
            selected == 4 -> "Portrait and landscape available. Tested with Wild Rift in landscape."
            selected == 2 || selected == 7 || selected == 6 -> "Portrait and landscape supported by the encoder. This combination is experimental."
            else -> "Portrait and landscape supported by the encoder."
        }
        if (changed && (RecorderService.phase == RecorderService.Phase.READY ||
                RecorderService.phase == RecorderService.Phase.ARMED)) {
            if (canRecord) requestStart(RecorderService.ARM) else dispatch(RecorderService.DISARM)
        }
        refresh()
    }

    private fun updateSummary() {
        val res = modes[resolution.selectedItemPosition.coerceIn(0, modes.lastIndex)].label.substringBefore(" (")
        val fps = if (speed.selectedItemPosition == 1) 60 else 30
        captureSummary.text = "$res  ·  $fps FPS  ·  Game audio ${if (audio.isChecked) "on" else "off"}"
    }

    private fun addArmTile() {
        if (Build.VERSION.SDK_INT >= 33) {
            try {
                val statusBar = getSystemService(StatusBarManager::class.java)
                if (statusBar != null) {
                    statusBar.requestAddTileService(
                        ComponentName(this, ArmOnceTileService::class.java), "Rift Arm once",
                        Icon.createWithResource(this, R.drawable.ic_record), mainExecutor,
                    ) { result ->
                        if (result == StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ADDED ||
                            result == StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ALREADY_ADDED) {
                            Toast.makeText(this, "Rift Arm once is in Quick Settings.", Toast.LENGTH_SHORT).show()
                        } else if (result != StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_NOT_ADDED) showTileSteps()
                    }
                    return
                }
            } catch (_: RuntimeException) { /* Some Control Center variants only expose manual editing. */ }
        }
        showTileSteps()
    }

    private fun showTileSteps() {
        if (isFinishing || isDestroyed) return
        AlertDialog.Builder(this).setTitle("Add Rift Arm once")
            .setMessage("Open Android Quick Settings (Control Center), tap Edit, then add the Rift Arm once tile.")
            .setPositiveButton("OK", null).show()
    }

    override fun onSaveInstanceState(out: Bundle) {
        out.putBoolean("floatingOpen", floatingPanel.visibility == View.VISIBLE)
        out.putBoolean("settingsOpen", settingsPanel.visibility == View.VISIBLE)
        super.onSaveInstanceState(out)
    }

    override fun onDestroy() {
        clipJob?.cancel(true)
        clipWorker.shutdownNow()
        ui.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    override fun onResume() { super.onResume(); ui.removeCallbacks(refresh); ui.post(refresh) }
    override fun onPause() { ui.removeCallbacks(refresh); super.onPause() }

    private fun requestStart(action: String) {
        val usesOverlay = action == RecorderService.ARM || action == RecorderService.ARM_ONCE
        if (usesOverlay && !Settings.canDrawOverlays(this)) {
            status.text = "Allow display over other apps, then return and enable the controller."
            try {
                startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:$packageName")))
            } catch (_: ActivityNotFoundException) {
                Toast.makeText(this, "Open Android settings and allow display over other apps.", Toast.LENGTH_LONG).show()
            }
            return
        }
        if (action == RecorderService.REQUEST && !supported(selected, captureIsPortrait(this))) return
        if (usesOverlay && !supported(selected)) return
        val needed = missingPermissions()
        if (needed.isNotEmpty()) {
            desiredAction = action
            requestPermissions(needed.toTypedArray(), 19)
        } else dispatch(action)
    }

    private fun missingPermissions(): List<String> = buildList {
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED)
            add(Manifest.permission.POST_NOTIFICATIONS)
        if (audio.isChecked && checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED)
            add(Manifest.permission.RECORD_AUDIO)
    }

    @Deprecated("Activity permission callback")
    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grants: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grants)
        if (requestCode != 19) return
        val action = desiredAction
        desiredAction = null
        val denied = missingPermissions()
        if (denied.isEmpty()) {
            action?.let(::dispatch)
            return
        }
        if (RecorderService.phase == RecorderService.Phase.READY ||
            RecorderService.phase == RecorderService.Phase.ARMED) dispatch(RecorderService.DISARM)
        val explanation = if (Manifest.permission.RECORD_AUDIO in denied)
            "Allow audio permission to capture game playback, or switch internal audio off."
        else "Allow notifications for the backup Stop & save button."
        Toast.makeText(this, explanation, Toast.LENGTH_LONG).show()
    }

    private fun dispatch(action: String) {
        val intent = Intent(this, RecorderService::class.java)
            .setAction(action).putExtra(RecorderService.PRESET, selected)
            .putExtra(RecorderService.GAME_AUDIO, audio.isChecked)
        if (action == RecorderService.ARM || action == RecorderService.REQUEST ||
            action == RecorderService.ARM_ONCE) startForegroundService(intent)
        else startService(intent)
    }

    private fun refresh() {
        val state = RecorderService.phase
        val idle = state == RecorderService.Phase.OFF || state == RecorderService.Phase.READY || state == RecorderService.Phase.ARMED
        val sharing = RecorderService.sharingArmed
        val available = supported(selected)
        arm.visibility = if (state == RecorderService.Phase.OFF) View.VISIBLE else View.GONE
        arm.isEnabled = idle && available
        armOnce.text = if (sharing) "Disarm" else "Arm once"
        armOnce.isEnabled = idle && (sharing || available)
        record.isEnabled = idle && supported(selected, captureIsPortrait(this))
        stop.visibility = if (state == RecorderService.Phase.STARTING || state == RecorderService.Phase.RECORDING)
            View.VISIBLE else View.GONE
        record.visibility = if (stop.visibility == View.VISIBLE) View.GONE else View.VISIBLE
        armOnce.visibility = record.visibility
        hide.visibility = if (state == RecorderService.Phase.READY && !sharing) View.VISIBLE else View.GONE
        resolution.isEnabled = idle
        speed.isEnabled = idle
        audio.isEnabled = idle
        val (label, color) = when (state) {
            RecorderService.Phase.OFF -> "RECORDER OFF" to secondary
            RecorderService.Phase.READY -> "FLOATING REC READY" to accent
            RecorderService.Phase.CONSENT -> "WAITING FOR PERMISSION" to alert
            RecorderService.Phase.ARMING -> "ARMING SCREEN SHARE" to alert
            RecorderService.Phase.ARMED -> "ARMED · NOT RECORDING" to accent
            RecorderService.Phase.STARTING -> "STARTING" to alert
            RecorderService.Phase.RECORDING -> "●  RECORDING" to StudioStyle.recording
            RecorderService.Phase.SAVING -> "SAVING MP4" to accent
        }
        if (phaseLabel.text != label) {
            phaseLabel.text = label
            phaseLabel.setTextColor(color)
        }
        if (status.text != RecorderService.detail) status.text = RecorderService.detail
        val uri = getSharedPreferences(RecorderService.PREFS, MODE_PRIVATE)
            .getString(RecorderService.LAST, null)?.let(Uri::parse)
        if (firstRead || uri != displayedUri) {
            firstRead = false
            displayedUri = uri
            showLatest(uri)
        }
    }

    private fun showLatest(uri: Uri?) {
        clipJob?.cancel(true)
        last.removeAllViews()
        last.label("Latest clip", 19, true)
        if (uri == null) {
            last.label("Your first recording will appear here.", 14, color = secondary)
            return
        }
        val thumbnail = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        val art = FrameLayout(this).apply {
            background = box(ink, line, 12)
            clipToOutline = true
            addView(thumbnail, FrameLayout.LayoutParams(-1, -1))
            val playBadge = TextView(this@MainActivity).apply {
                text = "▶"
                gravity = Gravity.CENTER
                textSize = 22f
                setTextColor(StudioStyle.text)
                background = StudioStyle.shape(0xc9111215.toInt(), dp(24))
            }
            addView(playBadge, FrameLayout.LayoutParams(dp(48), dp(48), Gravity.CENTER))
            contentDescription = "Play latest recording"
            isFocusable = true
            setOnClickListener { open(Intent(Intent.ACTION_VIEW).setDataAndType(uri, "video/mp4")) }
        }
        last.addView(art, LinearLayout.LayoutParams(-1, dp(112)))
        val duration = last.label("Local MP4", 13, color = secondary)
        getSharedPreferences(RecorderService.PREFS, MODE_PRIVATE)
            .getString(RecorderService.LAST_AUDIO, null)?.let { last.label(it, 12, color = secondary) }
        val row = LinearLayout(this)
        last.addView(row)
        val edit = makeButton("Edit", true) {
            if (editorAvailable()) startActivity(Intent(this, ClipEditorActivity::class.java).setData(uri))
        }
        val share = makeButton("Share") {
            val send = Intent(Intent.ACTION_SEND).setType("video/mp4")
                .putExtra(Intent.EXTRA_STREAM, uri)
                .apply { clipData = ClipData.newRawUri("Wild Rift recording", uri) }
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            open(Intent.createChooser(send, "Share recording"))
        }
        for (button in listOf(edit, share)) row.addView(button, LinearLayout.LayoutParams(0, -2, 1f))
        last.button("Show in Gallery") {
            val library = Intent(Intent.ACTION_VIEW).setDataAndType(
                MediaStore.Video.Media.EXTERNAL_CONTENT_URI, "vnd.android.cursor.dir/video")
            if (!open(library, false)) open(Intent(Intent.ACTION_VIEW).setDataAndType(uri, "video/mp4"))
        }
        val context = applicationContext
        clipJob = clipWorker.submit {
            val retriever = MediaMetadataRetriever()
            val info = try {
                retriever.setDataSource(context, uri)
                val length = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull()
                val bitmap = runCatching { retriever.getScaledFrameAtTime(0,
                    MediaMetadataRetriever.OPTION_CLOSEST_SYNC, 440, 248) }.getOrNull()
                length to bitmap
            } catch (_: Exception) {
                null to null
            } finally { runCatching { retriever.release() } }
            ui.post {
                if (isDestroyed || displayedUri != uri) {
                    info.second?.recycle()
                    return@post
                }
                info.second?.let(thumbnail::setImageBitmap)
                info.first?.let {
                    val seconds = it / 1000
                    duration.text = "Local MP4  ·  " + String.format(Locale.ROOT, "%d:%02d", seconds / 60, seconds % 60)
                    art.contentDescription = "Play latest recording, ${seconds / 60} minutes ${seconds % 60} seconds"
                }
            }
        }
    }

    private fun editorAvailable(): Boolean {
        if (RecorderService.phase in setOf(RecorderService.Phase.OFF, RecorderService.Phase.READY,
                RecorderService.Phase.ARMED)) return true
        Toast.makeText(this, "Finish recording before opening the editor.", Toast.LENGTH_SHORT).show()
        return false
    }

    private fun open(intent: Intent, warn: Boolean = true): Boolean = try {
        startActivity(intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)); true
    } catch (_: RuntimeException) {
        if (warn) Toast.makeText(this, "No app could open this recording.", Toast.LENGTH_SHORT).show()
        false
    }

    private fun dp(n: Int): Int = (n * resources.displayMetrics.density + .5f).toInt()
    private fun LinearLayout.card(): LinearLayout {
        val section = LinearLayout(this@MainActivity)
        section.orientation = LinearLayout.VERTICAL
        section.background = box(panel, line, 16)
        section.setPadding(dp(16), dp(12), dp(16), dp(12))
        val space = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
        space.topMargin = dp(12)
        addView(section, space)
        return section
    }
    private fun box(fill: Int, border: Int, radius: Int) = GradientDrawable().apply {
        setColor(fill)
        setStroke(dp(1), border)
        cornerRadius = dp(radius).toFloat()
    }
    private fun LinearLayout.label(textValue: String, size: Int, bold: Boolean = false, color: Int = Color.WHITE): TextView {
        val label = TextView(this@MainActivity)
        label.text = textValue
        label.textSize = size.toFloat()
        label.setTextColor(color)
        if (bold) label.setTypeface(null, Typeface.BOLD)
        label.setPadding(0, dp(5), 0, dp(6))
        addView(label)
        return label
    }
    private fun LinearLayout.selector(labels: List<String>): Spinner {
        val dropdown = Spinner(this@MainActivity, Spinner.MODE_DROPDOWN)
        dropdown.adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_item, labels)
            .also { it.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item) }
        dropdown.minimumHeight = dp(48)
        dropdown.setPadding(dp(8), 0, dp(8), 0)
        addView(dropdown, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(48)))
        return dropdown
    }
    private fun makeButton(textValue: String, primary: Boolean = false, onClick: () -> Unit) =
        Button(this).apply {
            text = textValue
            StudioStyle.style(this, primary = primary)
            setOnClickListener { onClick() }
        }

    private fun LinearLayout.button(textValue: String, primary: Boolean = false, onClick: () -> Unit) =
        makeButton(textValue, primary, onClick).also { addView(it) }

    private fun LinearLayout.disclosure(title: String, expanded: Boolean): LinearLayout {
        val body = LinearLayout(this@MainActivity).apply { orientation = LinearLayout.VERTICAL }
        val toggle = button(title) {}
        fun update() {
            val open = body.visibility == View.VISIBLE
            toggle.text = if (open) "$title   ▾" else "$title   ▸"
            if (Build.VERSION.SDK_INT >= 30) toggle.stateDescription = if (open) "Expanded" else "Collapsed"
        }
        body.visibility = if (expanded) View.VISIBLE else View.GONE
        toggle.setOnClickListener {
            body.visibility = if (body.visibility == View.VISIBLE) View.GONE else View.VISIBLE
            update()
        }
        update()
        addView(body)
        return body
    }
}
