package dev.logicaltea.recorder

import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.InsetDrawable
import android.graphics.drawable.RippleDrawable
import android.graphics.drawable.StateListDrawable
import android.widget.Button

internal object StudioStyle {
    val background = Color.rgb(16, 17, 20)
    val surface = Color.rgb(25, 27, 32)
    val raised = Color.rgb(36, 39, 45)
    val border = Color.rgb(53, 57, 64)
    val text = Color.rgb(245, 246, 248)
    val muted = Color.rgb(178, 184, 194)
    val mint = Color.rgb(163, 230, 212)
    val red = Color.rgb(196, 37, 55)
    val recording = Color.rgb(255, 114, 126)
    val warning = Color.rgb(255, 197, 154)

    fun shape(fill: Int, radiusPx: Int, borderPx: Int = 0): GradientDrawable =
        GradientDrawable().apply {
            setColor(fill)
            cornerRadius = radiusPx.toFloat()
            if (borderPx > 0) setStroke(borderPx, border)
        }

    /** A short visual pill with the same 48dp touch target as the other controls. */
    fun style(button: Button, primary: Boolean = false, record: Boolean = false, selected: Boolean = false) {
        fun dp(n: Int) = (button.resources.displayMetrics.density * n + .5f).toInt()
        val compact = record
        val enabled = when {
            record -> red
            primary -> mint
            selected -> Color.rgb(47, 66, 62)
            else -> raised
        }
        val fill = StateListDrawable().apply {
            addState(intArrayOf(-android.R.attr.state_enabled), shape(raised, dp(if (compact) 18 else 11)))
            if (!primary && !record) addState(intArrayOf(android.R.attr.state_selected),
                shape(Color.rgb(47, 66, 62), dp(11)))
            addState(intArrayOf(), shape(enabled, dp(if (compact) 18 else 11)))
        }
        val ripple = RippleDrawable(ColorStateList.valueOf(0x28ffffff), fill, null)
        button.background = InsetDrawable(ripple, dp(2), dp(if (compact) 7 else 3), dp(2), dp(if (compact) 7 else 3))
        button.minHeight = dp(48)
        button.minimumHeight = dp(48)
        button.minWidth = dp(48)
        button.minimumWidth = dp(48)
        button.setPadding(dp(if (compact) 15 else 9), 0, dp(if (compact) 15 else 9), 0)
        button.setTextColor(ColorStateList(arrayOf(intArrayOf(-android.R.attr.state_enabled), intArrayOf()),
            intArrayOf(Color.rgb(145, 151, 161), if (primary && !record) background else if (selected) mint else text)))
        button.textSize = 14f
        button.typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        button.isAllCaps = false
    }
}
