package com.code2hack.eyeprojector.directhost

import com.code2hack.eyeprojector.protocol.ReceiverPower

/** One Session's video demand. No presentation, Phone power or network heuristic participates. */
internal class ProjectionVideoPower {
    private var fact: ReceiverPower? = null
    private var retired = false
    private var generation = 0L
    private var pauseRequired = false
    @get:Synchronized val interactive: Boolean get() = !retired && fact?.interactive == true
    @get:Synchronized val revision: Long get() = fact?.revision ?: -1
    @get:Synchronized val epoch: Long get() = generation
    @Synchronized fun observe(next: ReceiverPower): Boolean {
        val before = fact
        if (retired || before != null && (before.connection != next.connection || next.revision <= before.revision)) return false
        if (before?.interactive != next.interactive) {
            generation++
            if (!next.interactive) pauseRequired = true
        }
        fact = next
        (this as java.lang.Object).notifyAll()
        return true
    }
    @Synchronized fun takePause(): Boolean = pauseRequired.also { pauseRequired = false }
    @Synchronized fun permits(epoch: Long): Boolean = !retired && fact?.interactive == true && generation == epoch && !pauseRequired
    @Synchronized fun awaitWake(): Boolean {
        while (!retired && fact?.interactive != true) (this as java.lang.Object).wait()
        return !retired
    }
    @Synchronized fun retire() { retired = true; (this as java.lang.Object).notifyAll() }
}
