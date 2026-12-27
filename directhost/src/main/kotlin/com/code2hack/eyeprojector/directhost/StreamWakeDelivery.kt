package com.code2hack.eyeprojector.directhost

import com.code2hack.eyeprojector.protocol.ActivationDirective
import com.code2hack.eyeprojector.protocol.ReceiverIncarnation
import com.code2hack.eyeprojector.protocol.ReceiverUsability

/** One outstanding wake per authenticated media connection. Writes and callbacks run outside the gate. */
internal class StreamWakeDelivery {
    private class Pending(val directive: ActivationDirective, val incarnation: ReceiverIncarnation,
        val result: IPhoneWakeResult)
    private var pending: Pending? = null
    private var retired = false

    fun send(directive: ActivationDirective, incarnation: ReceiverIncarnation, result: IPhoneWakeResult,
        write: () -> Unit) {
        val original = Pending(directive, incarnation, result)
        val accepted = synchronized(this) {
            if (retired) false else {
                pending = original
                true
            }
        }
        if (!accepted) {
            runCatching { result.unavailable() }
            return
        }
        try {
            write()
        } catch (error: Exception) {
            retire()
            throw error
        }
    }

    fun observe(fact: ReceiverUsability, stamp: Long) {
        val result = synchronized(this) {
            val original = pending ?: return
            if (stamp != -original.directive.wakeRevision || fact.ownerEpoch != original.directive.ownerEpoch ||
                fact.incarnation != original.incarnation) return
            pending = null
            original.result
        }
        runCatching { result.interactive() }
    }

    fun retire() {
        val result = synchronized(this) {
            retired = true
            pending.also { pending = null }?.result
        }
        runCatching { result?.unavailable() }
    }
}
