package com.code2hack.eyeprojector.directhost

import android.content.Context
import com.code2hack.eyeprojector.protocol.*
import java.io.Closeable

/** Only an admitted Phone request can submit a wake. Ordinary session updates just prepare the link. */
internal class PhoneBluetoothWake(
    context: Context,
    store: PeerStore,
    private val current: (ActivationDirective, ReceiverIncarnation) -> Boolean,
) : Closeable {
    val radio = AndroidBluetoothWake(context, store)
    private val client = BluetoothWakeClient(store, radio::open, radio::event)
    private data class Owner(val activation: String, val epoch: String, val incarnation: ReceiverIncarnation)
    private data class Pending(val previous: ActivationDirective, val directive: ActivationDirective)
    private var owner: Owner? = null
    private var pending: Pending? = null

    init {
        radio.changed = ::radioChanged
        radio.aclChanged = ::aclChanged
        radio.watch()
    }

    @Synchronized fun update(directive: ActivationDirective?, incarnation: ReceiverIncarnation?) {
        val next = if (directive?.desired == true && directive.ownerEpoch.isNotEmpty() && incarnation != null)
            Owner(directive.activationId, directive.ownerEpoch, incarnation) else null
        if (replaceOwner(next) && next != null) client.prepare()
        if (pending?.directive != directive) pending = null
    }

    private fun replaceOwner(next: Owner?): Boolean {
        if (owner == next) return false
        retire()
        owner = next
        return true
    }

    @Synchronized fun retire() {
        if (owner != null) radio.event("STOPPED")
        owner = null
        pending = null
        client.reset()
    }

    @Synchronized private fun radioChanged() {
        if (!radio.enabled || !radio.permitted()) {
            client.disconnected()
            radio.event(if (radio.enabled) "PERMISSION_REQUIRED" else "ADAPTER_OFF")
            return
        }
        if (pending != null) return
        client.reset()
        if (owner != null) client.prepare()
    }

    @Synchronized private fun aclChanged(connected: Boolean) {
        if (!connected) client.disconnected()
        else if (owner != null && radio.enabled) client.prepare()
    }

    @Synchronized fun prepareAfterAdbSetup() {
        if (owner != null && radio.enabled && radio.permitted()) client.prepare()
    }

    @Synchronized fun deliver(
        previous: ActivationDirective,
        directive: ActivationDirective,
        incarnation: ReceiverIncarnation,
        fallback: () -> Unit,
    ) {
        // The first local request can arrive before the first publication of a restored owner.
        replaceOwner(Owner(directive.activationId, directive.ownerEpoch, incarnation))
        val original = Pending(pending?.previous ?: previous, directive)
        pending = original
        client.wake(directive, incarnation, { current(directive, incarnation) }) { accepted ->
            synchronized(this) {
                if (pending !== original) return@wake
                pending = null
            }
            if (!accepted && current(directive, incarnation)) {
                radio.event("WIFI_FALLBACK")
                fallback()
            }
        }
    }

    /** Let concurrent STATUS exchanges continue, exposing the new revision only after the BT attempt.
     * Cancellation, owner changes, trigger receipts and presentation remain authoritative throughout. */
    @Synchronized fun wifiReply(state: SessionState): SessionState {
        val original = pending ?: return state
        val reply = state.activation ?: return state
        if (reply.directive != original.directive) return state
        return state.copy(activation = reply.copy(directive = original.previous))
    }

    override fun close() {
        retire()
        client.close()
        radio.close()
    }
}
