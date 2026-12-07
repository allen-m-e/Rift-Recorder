package dev.logicaltea.recorder

import android.content.Context
import android.content.res.Configuration
import android.graphics.Point
import android.hardware.display.DisplayManager
import android.view.Display

/** Use the displayed screen, not the physical tilt sensor or the consent activity. */
internal fun captureIsPortrait(context: Context): Boolean {
    val configuration = context.resources.configuration
    val display = context.getSystemService(DisplayManager::class.java)?.getDisplay(Display.DEFAULT_DISPLAY)
    val size = Point()
    @Suppress("DEPRECATION") // Full display metrics, not the app's window or inset-adjusted area.
    display?.getRealSize(size)
    return captureIsPortrait(size.x, size.y, configuration.orientation)
}

internal fun captureIsPortrait(width: Int, height: Int, configuration: Int): Boolean =
    if (width > 0 && height > 0 && width != height) height > width
    else configuration != Configuration.ORIENTATION_LANDSCAPE
