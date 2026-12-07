package dev.logicaltea.recorder

import android.content.res.Configuration

fun main() {
    // The actual display wins over stale app resources, e.g. an overlay above a game.
    check(captureIsPortrait(1080, 2400, Configuration.ORIENTATION_LANDSCAPE))
    check(!captureIsPortrait(2400, 1080, Configuration.ORIENTATION_PORTRAIT))
    // Invalid or square display bounds fall back to app configuration.
    check(captureIsPortrait(0, 0, Configuration.ORIENTATION_PORTRAIT))
    check(!captureIsPortrait(0, 0, Configuration.ORIENTATION_LANDSCAPE))
    check(!captureIsPortrait(1080, 1080, Configuration.ORIENTATION_LANDSCAPE))
    check(captureIsPortrait(1080, 1080, Configuration.ORIENTATION_UNDEFINED))
    println("6 orientation decision checks passed")
}
