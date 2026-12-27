package com.code2hack.eyeprojector.directhost.input

import com.code2hack.eyeprojector.directhost.ProjectionContext
import com.code2hack.eyeprojector.directhost.IPhoneInputSession
import com.code2hack.eyeprojector.directhost.IPhoneWakeResult
import com.code2hack.eyeprojector.protocol.ReceiverIncarnation
import com.code2hack.eyeprojector.protocol.ActivationDirective
import com.code2hack.eyeprojector.protocol.StreamWake
import com.code2hack.eyeprojector.protocol.PhoneHidEdge
import com.code2hack.eyeprojector.protocol.PhoneHidPhase

/** Captured ordinary input route; stale terminal edges only retire their original Session. */
internal class PhoneHidOriginal(private val remote: IPhoneInputSession?, val context: ProjectionContext,
    private val current: () -> Boolean) {
    val discarded: Boolean get() = !current()
    fun consumeUserControl(): Boolean = current() &&
        (remote?.let { runCatching { it.active() && current() }.getOrDefault(false) } ?: !context.available)
    fun inactiveOwner(): String? {
        val source = remote ?: return null
        if (!context.available || !current()) return null
        return context.ownerEpoch.takeIf { runCatching { !source.active() && current() }.getOrDefault(false) }
    }

    fun wake(directive: ActivationDirective) {
        if (current() && context.available && context.ownerEpoch == directive.ownerEpoch) {
            // STATUS remains the durable recovery path if this original Binder disappeared.
            runCatching { remote?.wake(StreamWake.encode(directive)) }
        }
    }

    fun wake(directive: ActivationDirective, incarnation: ReceiverIncarnation, result: (Boolean) -> Unit): Boolean {
        val source = remote ?: return false
        if (!current() || !context.available || context.ownerEpoch != directive.ownerEpoch) return false
        val callback = object : IPhoneWakeResult.Stub() {
            override fun unavailable() = result(false)
            override fun interactive() = result(current())
        }
        return runCatching {
            source.wakeWithResult(StreamWake.encode(directive), incarnation.id, incarnation.sequence, callback)
            true
        }.getOrDefault(false)
    }
    fun route(down: PhoneHidEdge, region: String, word: Long, binding: Long, routeId: Long): PhoneHidRoute? {
        val source = remote ?: return null
        if (!current()) return null
        return PhoneHidRoute(down,binding) { edge ->
            if (current()) source.edge(routeId,edge.bytes(),region,word)
            else if (edge.phase != PhoneHidPhase.DOWN) source.edge(routeId,edge.copy(phase=PhoneHidPhase.CANCEL).bytes(),region,word)
        }.also { it.submit(down) }
    }
}
