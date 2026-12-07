package dev.logicaltea.recorder

import android.content.ComponentCallbacks
import android.content.Context
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.InsetDrawable
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.Looper
import android.provider.Settings
import android.view.Display
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowInsets
import android.view.WindowManager
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.TextView
import kotlin.math.abs
import kotlin.math.roundToInt

/** An idle-only start button. The service must hide it before starting capture. */
class FloatingController(
    private val context: Context,
    private val onTap: () -> Unit,
    private val onDismiss: () -> Unit
) {
    private val overlayContext = windowContext(context)
    private val windows = requireNotNull(overlayContext.getSystemService(WindowManager::class.java))
    private var button: TextView? = null
    private var holdCallback: Runnable? = null
    private var anchorRight = false
    private var verticalPosition: Float? = null
    private var position: WindowManager.LayoutParams? = null
    private val configuration = object : ComponentCallbacks {
        override fun onConfigurationChanged(newConfig: Configuration) {
            val control = button ?: return
            control.post {
                val params = position ?: return@post
                if (button !== control) return@post
                positionAtEdge(params)
                updatePosition(control, params)
            }
        }

        override fun onLowMemory() = Unit
    }
    private val size = dp(44) // Overlay window and touch target.
    private val dotSize = dp(32)
    private val margin = dp(8)

    fun show(): Boolean {
        check(Looper.myLooper() == Looper.getMainLooper())
        if (button != null) return true
        if (!Settings.canDrawOverlays(context)) return false

        val params = WindowManager.LayoutParams(
            size, size, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.LEFT
            positionAtEdge(this)
        }
        val control = TextView(overlayContext).apply {
            contentDescription = "Start gameplay recording"
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
            val dot = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.rgb(214, 47, 69))
                setStroke(dp(1), Color.WHITE)
            }
            val inset = (size - dotSize) / 2
            val trailingInset = size - dotSize - inset
            background = InsetDrawable(dot, inset, inset, trailingInset, trailingInset)
            setOnClickListener {
                if (button === this) onTap()
            }
            setOnLongClickListener {
                if (button !== this) {
                    false
                } else {
                    hide()
                    onDismiss()
                    true
                }
            }
            accessibilityDelegate = object : View.AccessibilityDelegate() {
                override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfo) {
                    super.onInitializeAccessibilityNodeInfo(host, info)
                    info.className = "android.widget.Button"
                    info.removeAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_LONG_CLICK)
                    info.addAction(AccessibilityNodeInfo.AccessibilityAction(
                        AccessibilityNodeInfo.ACTION_LONG_CLICK, "Dismiss recording button"
                    ))
                }
            }
        }
        setupDrag(control, params)
        return try {
            windows.addView(control, params)
            button = control
            position = params
            overlayContext.registerComponentCallbacks(configuration)
            true
        } catch (_: WindowManager.BadTokenException) {
            false
        } catch (_: WindowManager.InvalidDisplayException) {
            false
        } catch (_: SecurityException) {
            false
        }
    }

    /** Immediate removal: don't wait for an asynchronous animation or WindowManager removal. */
    fun hide() {
        check(Looper.myLooper() == Looper.getMainLooper())
        val control = button ?: return
        cancelHold(control)
        button = null
        position = null
        overlayContext.unregisterComponentCallbacks(configuration)
        try {
            windows.removeViewImmediate(control)
        } catch (_: IllegalArgumentException) {
            // The system may already have removed the window (e.g. overlay permission revoked).
        }
    }

    private fun setupDrag(control: TextView, params: WindowManager.LayoutParams) {
        val slop = ViewConfiguration.get(overlayContext).scaledTouchSlop
        val holdMillis = ViewConfiguration.getLongPressTimeout().toLong()
        var pointerId = -1
        var downX = 0f
        var downY = 0f
        var originX = 0
        var originY = 0
        var dragged = false
        var canceled = false

        val dismissOnHold = Runnable {
            holdCallback = null
            if (button === control && pointerId != -1 && !dragged && !canceled) {
                // Consume the gesture before callback/hide so finger-up cannot start capture.
                canceled = true
                control.isPressed = false
                control.performLongClick()
            }
        }

        fun place(x: Int, y: Int) {
            val (maxX, maxY) = travel()
            params.x = x.coerceIn(margin, maxX)
            params.y = y.coerceIn(margin, maxY)
            updatePosition(control, params)
        }

        fun finishDrag() {
            val (maxX, maxY) = travel()
            anchorRight = params.x > (maxX + margin) / 2
            verticalPosition = ((params.y - margin).toFloat() / (maxY - margin).coerceAtLeast(1))
                .coerceIn(0f, 1f)
            place(if (anchorRight) maxX else margin, params.y)
        }

        control.setOnTouchListener { view, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    cancelHold(control)
                    pointerId = event.getPointerId(0)
                    downX = event.rawX
                    downY = event.rawY
                    originX = params.x
                    originY = params.y
                    dragged = false
                    canceled = false
                    view.isPressed = true
                    holdCallback = dismissOnHold
                    control.postDelayed(dismissOnHold, holdMillis)
                }
                MotionEvent.ACTION_POINTER_DOWN, MotionEvent.ACTION_POINTER_UP -> {
                    cancelHold(control)
                    canceled = true
                    view.isPressed = false
                }
                MotionEvent.ACTION_MOVE -> if (!canceled && event.findPointerIndex(pointerId) == 0) {
                    val dx = event.rawX - downX
                    val dy = event.rawY - downY
                    if (dragged || abs(dx) > slop || abs(dy) > slop) {
                        cancelHold(control)
                        dragged = true
                        view.isPressed = false
                        place(originX + dx.roundToInt(), originY + dy.roundToInt())
                    }
                }
                MotionEvent.ACTION_UP -> {
                    cancelHold(control)
                    view.isPressed = false
                    val matchingPointer = event.getPointerId(0) == pointerId
                    pointerId = -1
                    if (dragged) {
                        finishDrag()
                    } else if (!canceled && matchingPointer && button === control) {
                        val moved = abs(event.rawX - downX) > slop || abs(event.rawY - downY) > slop
                        if (!moved) {
                            // If the main thread was busy, release may beat the scheduled callback.
                            if (event.eventTime - event.downTime >= holdMillis) view.performLongClick()
                            else view.performClick()
                        }
                    }
                }
                MotionEvent.ACTION_CANCEL -> {
                    cancelHold(control)
                    canceled = true
                    view.isPressed = false
                    pointerId = -1
                    if (dragged) finishDrag()
                }
            }
            true
        }
    }

    private fun cancelHold(control: View) {
        holdCallback?.let { control.removeCallbacks(it) }
        holdCallback = null
    }

    private fun updatePosition(control: TextView, params: WindowManager.LayoutParams) {
        if (button !== control) return
        try {
            windows.updateViewLayout(control, params)
        } catch (_: IllegalArgumentException) {
            hide()
        } catch (_: SecurityException) {
            hide()
        }
    }

    private fun positionAtEdge(params: WindowManager.LayoutParams) {
        val (maxX, maxY) = travel()
        params.x = if (anchorRight) maxX else margin
        params.y = (margin + (maxY - margin) * (verticalPosition ?: 0.25f)).roundToInt()
    }

    @Suppress("DEPRECATION")
    private fun travel(): Pair<Int, Int> {
        val (width, height) = if (Build.VERSION.SDK_INT >= 30) {
            val metrics = windows.currentWindowMetrics
            val insets = metrics.windowInsets.getInsetsIgnoringVisibility(
                WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout()
            )
            metrics.bounds.width() - insets.left - insets.right to
                metrics.bounds.height() - insets.top - insets.bottom
        } else {
            val dm = android.util.DisplayMetrics()
            windows.defaultDisplay.getMetrics(dm)
            dm.widthPixels to dm.heightPixels
        }
        return (width - size - margin).coerceAtLeast(margin) to
            (height - size - margin).coerceAtLeast(margin)
    }

    private fun dp(value: Int) = (value * overlayContext.resources.displayMetrics.density).roundToInt()

    private fun windowContext(base: Context): Context {
        if (Build.VERSION.SDK_INT < 30) return base
        val display = base.getSystemService(DisplayManager::class.java)
            ?.getDisplay(Display.DEFAULT_DISPLAY) ?: return base
        return base.createDisplayContext(display)
            .createWindowContext(WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY, null)
    }
}
