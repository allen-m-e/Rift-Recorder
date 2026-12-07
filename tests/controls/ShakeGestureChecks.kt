package dev.logicaltea.recorder

fun main() {
    class Trace {
        val gesture = ShakeGesture()
        var time = 0L
        var triggers = 0
        fun feed(ax: Float = 0f, ay: Float = 0f, az: Float = 9.8f, stepMs: Long = 35L) {
            time += stepMs * 1_000_000L
            if (gesture.sample(time, ax, ay, az)) triggers++
        }
        fun warmUp() = repeat(15) { feed() }
        fun pulse(direction: Float) {
            feed(ax = 13f * direction)
            repeat(3) { feed() }
        }
        fun twoShakes() = listOf(1f, -1f, 1f, -1f).forEach(::pulse)
    }
    fun checkTrace(expected: Int, name: String, steps: Trace.() -> Unit) {
        val trace = Trace()
        trace.steps()
        check(trace.triggers == expected) { "$name: expected $expected, got ${trace.triggers}" }
        println("PASS $name")
    }
    checkTrace(1, "two deliberate shakes") { warmUp(); twoShakes() }
    checkTrace(0, "single bump and rebound") {
        warmUp(); pulse(1f); pulse(-1f)
        repeat(20) { feed() }
    }
    checkTrace(0, "normal small grip changes") {
        warmUp()
        repeat(160) { i ->
            val a = ((i % 13) - 6).toFloat() / 2
            feed(ax = a, ay = -a / 2, az = 9.8f + a / 3)
        }
    }
    checkTrace(0, "high impulses in one direction do not count") {
        warmUp()
        repeat(5) { pulse(1f) }
    }
    checkTrace(0, "high impulses spaced too far apart") {
        warmUp()
        repeat(4) { i ->
            pulse(if (i % 2 == 0) 1f else -1f)
            repeat(12) { feed() }
        }
    }
    checkTrace(0, "initial sensor events after restart are not a gesture") {
        warmUp(); pulse(1f); pulse(-1f); gesture.reset(); pulse(1f); pulse(-1f)
    }
    checkTrace(1, "capture can recover after an isolated bump") {
        warmUp(); pulse(1f); repeat(16) { feed() }; twoShakes()
    }
    checkTrace(0, "a sensor delivery gap resets half a gesture") {
        warmUp(); pulse(1f); pulse(-1f); feed(stepMs = 600); pulse(1f); pulse(-1f)
    }
}
