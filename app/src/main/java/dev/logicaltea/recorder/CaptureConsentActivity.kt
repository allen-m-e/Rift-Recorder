package dev.logicaltea.recorder

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.provider.Settings
import android.widget.Toast

/**
 * Transparent, isolated task. Bringing this activity forward must not bring the recorder's
 * main task forward. Only Android's screen-capture UI can issue a usable grant.
 */
class CaptureConsentActivity : Activity() {
    private var resultSent = false
    private val fromShortcut get() = intent.action == ArmOnceShortcut.ACTION
    private var shortcutPortrait = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        shortcutPortrait = savedInstanceState?.getBoolean("shortcutPortrait") ?: captureIsPortrait(this)
        if (savedInstanceState != null) return // Android retains the outstanding activity result.
        if (fromShortcut && !readyForShortcut()) {
            complete(RESULT_CANCELED, null)
            return
        }
        try {
            val manager = requireNotNull(getSystemService(MediaProjectionManager::class.java))
            val permission = if (Build.VERSION.SDK_INT >= 34) {
                manager.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
            } else {
                manager.createScreenCaptureIntent()
            }
            @Suppress("DEPRECATION")
            startActivityForResult(permission, REQUEST_CAPTURE)
        } catch (e: RuntimeException) {
            Log.w(TAG, "Android capture consent could not be opened", e)
            complete(RESULT_CANCELED, null)
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putBoolean("shortcutPortrait", shortcutPortrait)
        super.onSaveInstanceState(outState)
    }

    private fun readyForShortcut(): Boolean {
        val phase = RecorderService.phase
        if (RecorderService.sharingArmed) {
            Toast.makeText(this, "Rift is already armed.", Toast.LENGTH_SHORT).show()
            return false
        }
        if (phase != RecorderService.Phase.OFF && phase != RecorderService.Phase.READY) {
            Toast.makeText(this, "Rift is busy.", Toast.LENGTH_SHORT).show()
            return false
        }
        val settings = getSharedPreferences(RecorderService.PREFS, MODE_PRIVATE)
        val missingAudio = settings.getBoolean(RecorderService.GAME_AUDIO, false) &&
            checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED
        val missingNotifications = Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        if (!Settings.canDrawOverlays(this) || missingAudio || missingNotifications) {
            Toast.makeText(this, "Open Rift Recorder once to finish setting up permissions.", Toast.LENGTH_LONG).show()
            return false
        }
        return true
    }

    @Deprecated("MediaProjection consent result", level = DeprecationLevel.WARNING)
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQUEST_CAPTURE) complete(resultCode, data)
    }

    override fun onDestroy() {
        if (isFinishing && !resultSent) forwardResult(RESULT_CANCELED, null)
        super.onDestroy()
    }

    private fun complete(result: Int, grant: Intent?) {
        try {
            forwardResult(result, grant)
        } finally {
            // Never remove another activity's task, even if accidentally launched without NEW_TASK.
            if (isTaskRoot) finishAndRemoveTask() else finish()
        }
    }

    private fun forwardResult(result: Int, grant: Intent?) {
        if (resultSent) return
        resultSent = true
        val approved = result == RESULT_OK && grant != null
        if (fromShortcut) {
            // On cancellation no service starts. On approval send the fresh system grant
            // straight to the private service while this consent activity is still present.
            if (approved) {
                try {
                    startForegroundService(Intent(this, RecorderService::class.java)
                        .setAction(RecorderService.SHORTCUT_APPROVED)
                        .putExtra(RecorderService.GRANT, grant)
                        .putExtra(RecorderService.SHORTCUT_PORTRAIT, shortcutPortrait))
                } catch (e: RuntimeException) {
                    Log.w(TAG, "Rift could not arm after Android consent", e)
                    Toast.makeText(this, "Rift couldn't arm. Try Arm once in the app.", Toast.LENGTH_LONG).show()
                }
            }
            return
        }
        val id = intent.getLongExtra(RecorderService.CONSENT_ID, 0L)
        if (id == 0L) return
        try {
            startService(Intent(this, RecorderService::class.java).setAction(RecorderService.CONSENT)
                .putExtra(RecorderService.CONSENT_ID, id)
                .putExtra(RecorderService.RESULT, if (approved) RESULT_OK else RESULT_CANCELED)
                .putExtra(RecorderService.GRANT, if (approved) grant else null))
        } catch (e: RuntimeException) {
            Log.w(TAG, "Recorder could not receive the Android consent result", e)
        }
    }

    private companion object {
        const val REQUEST_CAPTURE = 42
        const val TAG = "CaptureConsent"
    }
}
