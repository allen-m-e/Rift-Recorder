package dev.logicaltea.recorder

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.view.MotionEvent
import android.view.View
import kotlin.math.abs
import kotlin.math.roundToInt

internal class TrimTimelineView(
    context: Context,
    private val accent: Int,
    private val onSelect: (TrimHandle) -> Unit,
    private val onMove: (TrimHandle, Int, Boolean) -> Unit,
) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private var clip: ClipRange? = null
    private var active = TrimHandle.START
    private var dragging: TrimHandle? = null
    private var grabOffset = 0f
    private val inset get() = dp(18f)
    private val trackWidth get() = (width - 2f * inset).coerceAtLeast(1f)
    private fun dp(value: Float) = value * resources.displayMetrics.density
    private fun x(millis: Int, length: Int) = inset + trackWidth * millis / length

    init {
        contentDescription = "Trim timeline. Drag the start and end handles, or use the Start and End frame buttons."
        isFocusable = true
    }

    fun show(range: ClipRange?, handle: TrimHandle) {
        clip = range
        active = handle
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val r = clip ?: return
        val left = x(r.start, r.duration)
        val right = x(r.end, r.duration)
        val cy = height * .5f
        val half = dp(10f)
        paint.color = Color.rgb(38, 41, 47)
        canvas.drawRoundRect(inset, cy-half, width-inset, cy+half, dp(6f), dp(6f), paint)
        paint.color = Color.rgb(52, 109, 99)
        canvas.drawRect(left, cy-half, right, cy+half, paint)
        paint.color = Color.argb(150, 208, 234, 230)
        for (i in 0..10) {
            val mark = inset + trackWidth * i / 10
            canvas.drawRect(mark, cy+half+dp(4f), mark+dp(1f), cy+half+dp(if (i % 5 == 0) 10f else 7f), paint)
        }
        fun handle(at: Float, side: TrimHandle) {
            val selected = side == active
            paint.color = if (selected) accent else Color.rgb(208, 221, 228)
            canvas.drawRoundRect(at-dp(9f), cy-dp(16f), at+dp(9f), cy+dp(16f), dp(5f), dp(5f), paint)
            paint.color = Color.rgb(14, 31, 43)
            paint.typeface = Typeface.DEFAULT_BOLD
            paint.textSize = dp(11f)
            paint.textAlign = Paint.Align.CENTER
            canvas.drawText(if (side == TrimHandle.START) "S" else "E", at, cy + dp(4f), paint)
        }
        // Draw the focused handle on top when the two are very close together.
        if (active == TrimHandle.START) { handle(right, TrimHandle.END); handle(left, TrimHandle.START) }
        else { handle(left, TrimHandle.START); handle(right, TrimHandle.END) }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        val r = clip ?: return false
        if (!isEnabled) return false
        fun position() = ((event.x - grabOffset - inset) / trackWidth * r.duration)
            .roundToInt().coerceIn(0, r.duration)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                val left = x(r.start, r.duration)
                val right = x(r.end, r.duration)
                val dStart = abs(event.x - left)
                val dEnd = abs(event.x - right)
                val side = when {
                    abs(dStart - dEnd) < dp(3f) -> active
                    dStart < dEnd -> TrimHandle.START
                    else -> TrimHandle.END
                }
                dragging = side
                val current = if (side == TrimHandle.START) left else right
                grabOffset = if (abs(event.x - current) <= dp(16f)) event.x - current else 0f
                parent.requestDisallowInterceptTouchEvent(true)
                onSelect(side)
                if (abs(event.x - current) > dp(16f)) onMove(side, position(), false)
            }
            MotionEvent.ACTION_MOVE -> dragging?.let { onMove(it, position(), false) }
            MotionEvent.ACTION_UP -> {
                dragging?.let { onMove(it, position(), true) }
                dragging = null
                parent.requestDisallowInterceptTouchEvent(false)
                performClick()
            }
            MotionEvent.ACTION_CANCEL -> {
                dragging?.let { onMove(it, if (it == TrimHandle.START) r.start else r.end, true) }
                dragging = null
                parent.requestDisallowInterceptTouchEvent(false)
            }
            else -> return false
        }
        return true
    }
    override fun performClick(): Boolean { super.performClick(); return true }
}
