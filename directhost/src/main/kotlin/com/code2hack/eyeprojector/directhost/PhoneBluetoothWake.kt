package com.code2hack.eyeprojector.directhost

import android.content.Context
import com.code2hack.eyeprojector.protocol.*

/** Only an admitted Phone request can submit a wake. Ordinary session updates just prepare the link. */
internal class PhoneBluetoothWake(
    context: Context,
    store: PeerStore,
    private val current: (ActivationDirective, ReceiverIncarnation) -> Boolean,
) {
    val radio = AndroidBluetoothWake(context, store)
    private val client = BluetoothWakeClient(store, radio::open, radio::event)
    private data class Owner(val activation: String, val epoch: String, val incarnation: ReceiverIncarnation)
    private data class Pending(val previous: ActivationDirective, val directive: ActivationDirective)
    private var owner: Owner? = null
    private var pending: Pending? = null

    init {
        radio.changed = ::radioChanged
        radio.watch()
    }

    @Synchronized fun update(directive: ActivationDirective?, incarnation: ReceiverIncarnation?) {
        val next = if (directive?.desired == true && directive.ownerEpoch.isNotEmpty() && incarnation != null)
            Owner(directive.activationId, directive.ownerEpoch, incarnation) else null
        if (next != owner) {
            retire()
            owner = next
            if (next != null) client.prepare()
        }
        if (pending?.directive != directive) pending = null
    }

    @Synchronized fun retire() {
        if (owner != null) radio.event("STOPPED")
        owner = null
        pending = null
        client.reset()
    }

    @Synchronized private fun radioChanged() {
        // A permission or adapter change may invalidate both an in-progress setup and a retained socket.
        // Keep the original deadline and Wi-Fi fallback for an outstanding wake.
        if (pending != null) return
        client.reset()
        if (owner != null && radio.enabled) client.prepare()
        else if (!radio.enabled) radio.event("ADAPTER_OFF")
    }

    @Synchronized fun deliver(
        previous: ActivationDirective,
        directive: ActivationDirective,
        incarnation: ReceiverIncarnation,
        fallback: () -> Unit,
    ) {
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
}
