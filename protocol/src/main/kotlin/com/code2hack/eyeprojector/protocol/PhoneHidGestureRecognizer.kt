package com.code2hack.eyeprojector.protocol

/** Serialized gesture grammar shared by Phone learning and runtime matching.
 * Learning discovers short/multi after 500 ms of silence following UP. A captured saved gesture
 * completes on its matching release unless a larger configured click count remains possible.
 * A hold resolves at the original DOWN deadline, or on UP if the timer is late.
 * Every sequence retains its first context. Cancellation and stale timers cannot finish a successor.
 */
class PhoneHidGestureRecognizer<C : Any>(
    private val now: () -> Long,
    private val current: (C) -> Boolean,
    private val schedule: (Long, () -> Unit) -> (() -> Unit),
    private val dispatch: (PhoneHidGesture, C) -> Unit,
    val multiClickMs: Long = 500,
    val longPressMs: Long = LONG_PRESS_MS,
    private val match: (C) -> PhoneHidGesture? = { null },
    private val matches: (C) -> Set<PhoneHidGesture>? = { match(it)?.let(::setOf) },
) {
    companion object {
        const val LONG_PRESS_MS = 400L
    }

    private class Sequence<C>(val source: Any, val captured: C, val expected: Set<PhoneHidGesture>?) {
        val members = mutableSetOf<Any>()
        var held: Any? = null
        var downAt = 0L
        var releasedAt = 0L
        var clicks = 0
    }
    private var sequence: Sequence<C>? = null
    private var cancelTimer: (() -> Unit)? = null
    private var generation = 0L

    fun capturedSequence(press: Any): C? = sequence?.takeIf { press in it.members }?.captured

    fun down(press: Any, source: Any, captured: C, at: Long) {
        var old = sequence
        if (old != null && press in old.members) return
        if (old != null && (!current(old.captured) || old.source != source || old.held != null)) {
            cancel(); old = null
        }
        if (old != null && at >= old.releasedAt + multiClickMs) {
            expire(old)
            // Completion may reenter and install its own successor.
            if (sequence != null) return
            old = null
        }
        if (!current(captured)) return
        val next = old ?: Sequence(source, captured, matches(captured)?.toSet())
        sequence = next
        next.members.add(press)
        next.held = press
        next.downAt = at
        if (next.expected?.contains(PhoneHidGesture.LONG) != false) arm(next, at + longPressMs)
        else clearTimer()
    }

    fun up(press: Any, at: Long) {
        val old = sequence ?: return
        if (old.held != press) return
        old.held = null
        if (!current(old.captured) || at < old.downAt) { cancel(); return }
        if (at - old.downAt >= longPressMs) {
            finishHold(old)
        } else {
            old.clicks++
            old.releasedAt = at
            val expected = old.expected
            if (expected != null && expected.any { it.kind != PhoneHidGesture.Kind.LONG } &&
                expected.none { it.kind != PhoneHidGesture.Kind.LONG && it.clicks > old.clicks })
                finish(old, PhoneHidGesture.clicks(old.clicks))
            else arm(old, at + multiClickMs)
        }
    }

    fun cancel(press: Any? = null) {
        if (press != null && sequence?.members?.contains(press) != true) return
        sequence = null
        clearTimer()
    }

    private fun clearTimer() {
        generation++
        val cancel = cancelTimer
        cancelTimer = null
        cancel?.invoke()
    }

    private fun arm(old: Sequence<C>, deadline: Long) {
        clearTimer()
        val expected = generation
        val cancel = schedule(deadline) {
            if (sequence !== old || generation != expected) return@schedule
            if (!current(old.captured)) cancel()
            else if (now() < deadline) arm(old, deadline)
            else if (old.held != null) finishHold(old)
            else expire(old)
        }
        if (sequence === old && generation == expected) cancelTimer = cancel else cancel()
    }

    private fun finishHold(old: Sequence<C>) {
        // A hold following clicks is neither a complete click sequence nor a separate long.
        if (old.clicks == 0) finish(old, PhoneHidGesture.LONG) else cancel()
    }

    private fun expire(old: Sequence<C>) {
        finish(old, PhoneHidGesture.clicks(old.clicks))
    }

    private fun finish(old: Sequence<C>, gesture: PhoneHidGesture) {
        if (sequence !== old) return
        sequence = null
        clearTimer()
        if (current(old.captured) && (old.expected == null || gesture in old.expected)) dispatch(gesture, old.captured)
    }
}
