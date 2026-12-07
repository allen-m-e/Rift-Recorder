package dev.logicaltea.recorder

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Handler
import android.os.Looper
import kotlin.math.sqrt

/** Register only during active recording. All lifecycle calls and callbacks run on the main thread. */
class ShakeDetector(context: Context, private val onShake: () -> Unit) : SensorEventListener {
    private val sensors = context.getSystemService(SensorManager::class.java)
    private val main = Handler(Looper.getMainLooper())
    private val gesture = ShakeGesture()
    private var listening = false

    fun start(): Boolean {
        check(Looper.myLooper() == Looper.getMainLooper())
        if (listening) return true
        val manager = sensors ?: return false
        val accelerometer = manager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER) ?: return false
        gesture.reset()
        listening = try {
            // Roughly 29 Hz, no batching or wake locks. Only sample during a recording.
            manager.registerListener(this, accelerometer, 35_000, main)
        } catch (_: RuntimeException) {
            false
        }
        return listening
    }

    fun stop() {
        check(Looper.myLooper() == Looper.getMainLooper())
        if (!listening) return
        listening = false
        sensors?.unregisterListener(this)
        gesture.reset()
    }

    override fun onSensorChanged(event: SensorEvent) {
        if (!listening || event.sensor.type != Sensor.TYPE_ACCELEROMETER || event.values.size < 3) return
        if (gesture.sample(event.timestamp, event.values[0], event.values[1], event.values[2])) {
            stop() // one-shot: prevent duplicate saves while the foreground service is stopping
            onShake()
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
}

/** Two quick back-and-forth shakes: four strong, alternating impulses, not four consecutive samples. */
internal class ShakeGesture {
    private companion object {
        const val WARMUP_NS = 400_000_000L
        const val MIN_PULSE_GAP_NS = 65_000_000L
        const val MAX_PULSE_GAP_NS = 380_000_000L
        const val MAX_SEQUENCE_NS = 1_000_000_000L
        const val SENSOR_GAP_NS = 500_000_000L
        const val HIGH = 9.5f // m/s² after subtracting estimated gravity
        const val LOW = 4.4f
        const val OPPOSITION = -0.62f
    }

    private var warmupStart = Long.MIN_VALUE
    private var lastSample = Long.MIN_VALUE
    private var lastPulse = Long.MIN_VALUE
    private var firstPulse = Long.MIN_VALUE
    private var gx = 0f
    private var gy = 0f
    private var gz = 0f
    private var prevX = 0f
    private var prevY = 0f
    private var prevZ = 0f
    private var pulses = 0
    private var readyForPulse = true

    fun reset() {
        warmupStart = Long.MIN_VALUE
        lastSample = Long.MIN_VALUE
        clearSequence()
    }

    private fun clearSequence() {
        pulses = 0
        lastPulse = Long.MIN_VALUE
        firstPulse = Long.MIN_VALUE
        readyForPulse = true
    }

    fun sample(ns: Long, x: Float, y: Float, z: Float): Boolean {
        if (!x.isFinite() || !y.isFinite() || !z.isFinite() || ns < 0L ||
            (lastSample != Long.MIN_VALUE && ns <= lastSample)) return false
        if (warmupStart == Long.MIN_VALUE || ns - lastSample > SENSOR_GAP_NS) {
            clearSequence()
            warmupStart = ns
            lastSample = ns
            gx = x; gy = y; gz = z
            return false
        }
        lastSample = ns

        val dx = x - gx
        val dy = y - gy
        val dz = z - gz
        val squared = dx * dx + dy * dy + dz * dz
        // Let the estimate catch up to slow grip changes without following high-acceleration pulses.
        val alpha = if (squared >= HIGH * HIGH) 0.03f else 0.18f
        gx += alpha * dx; gy += alpha * dy; gz += alpha * dz
        if (ns - warmupStart < WARMUP_NS) return false

        if (pulses > 0 && (ns - lastPulse > MAX_PULSE_GAP_NS || ns - firstPulse > MAX_SEQUENCE_NS)) {
            clearSequence()
        }
        if (squared < LOW * LOW) readyForPulse = true
        if (squared < HIGH * HIGH) return false

        val strength = sqrt(squared)
        val ux = dx / strength
        val uy = dy / strength
        val uz = dz / strength
        if (pulses == 0) {
            firstPulse = ns
            pulses = 1
        } else {
            val opposite = ux * prevX + uy * prevY + uz * prevZ < OPPOSITION
            if (ns - lastPulse < MIN_PULSE_GAP_NS) return false
            if (!opposite && !readyForPulse) return false
            if (!opposite) {
                firstPulse = ns
                pulses = 1
            } else {
                pulses++
            }
        }
        prevX = ux; prevY = uy; prevZ = uz
        lastPulse = ns
        readyForPulse = false
        if (pulses < 4) return false
        clearSequence()
        return true
    }
}
