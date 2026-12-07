package dev.logicaltea.recorder

import kotlin.math.abs

fun main() {
    val range = ClipRange(0, 120_000, 120_000)
    check(!range.hasCut())
    check(range.moveStart(120_000).start == 119_750)
    check(range.moveStart(2000).moveEnd(1000).end == 2250)
    check(ClipRange(0, 100, 100).moveStart(80).start == 0)
    check(parseClipTime("14:09.012") == 849012)
    check(parseClipTime("0:00.250") == 250)
    check(parseClipTime("9,2") == 9200)
    check(listOf("5:61", "-1", "1e3", "2:2:2", "999999999:00").all { parseClipTime(it) == null })
    val sq = ClipCrop.fit(1280,720,1f)
    check(abs((sq.right - sq.left) * 1280 - 720) < .01f)
    check(!sq.isFull() && ClipCrop.fit(1280, 720, 16f/9f).isFull())
    check(sq.ndc().contentEquals(floatArrayOf(-.5625f,.5625f,-1f,1f)))
    check(ClipCrop(0f, .25f, 1f, .5f).ndc().contentEquals(floatArrayOf(-1f, 1f, 0f, .5f)))
    val sqRight = sq.fromDrag(ClipCrop.MOVE, 5f, -5f)
    check(sqRight.right == 1f && sqRight.top == 0f)
    val narrow = ClipCrop.FULL.fromDrag(ClipCrop.RIGHT or ClipCrop.BOTTOM, -5f, -5f)
    check(narrow.right == .1f && narrow.bottom == .1f)
    check(ClipCrop.fit(720,1280,9f/16f).isFull())
    val fitted = ClipCrop.fit(640, 360, 9f/16f).forEncoder(640, 360)
    check(abs((fitted.right - fitted.left) * 640 - 202) < .01f && fitted.bottom == 1f)
    println("PASS 16 trim bounds, time parsing, crop ratios, axes, drag bounds and portrait checks")
}
