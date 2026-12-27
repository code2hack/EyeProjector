package com.code2hack.eyeprojector.directhost

import android.content.Context
import com.code2hack.eyeprojector.directhost.input.PhoneHidOriginal
import com.code2hack.eyeprojector.protocol.*
import java.io.Closeable
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit

/** Only an admitted Phone request can submit a wake. Ordinary session updates just prepare the link. */
internal class PhoneBluetoothWake(
    context: Context,
    store: PeerStore,
    private val current: (ActivationDirective, ReceiverIncarnation) -> Boolean,
) : Closeable {
    val radio = AndroidBluetoothWake(context, store)
    private val client = BluetoothWakeClient(store, radio::open, radio::event)
    private data class Owner(val activation: String, val epoch: String, val incarnation: ReceiverIncarnation)
    private val deadlines = ScheduledThreadPoolExecutor(1).apply { removeOnCancelPolicy = true }
    private class Pending(val directive: ActivationDirective, val incarnation: ReceiverIncarnation) {
        lateinit var timeout: ScheduledFuture<*>
    }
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
        if (pending?.directive != directive) clearPending()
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
        clearPending()
        client.reset()
    }

    private fun clearPending() {
        pending?.timeout?.cancel(false)
        pending = null
    }

    @Synchronized private fun radioChanged() {
        if (!radio.enabled || !radio.permitted()) {
            client.disconnected()
            radio.event(if (radio.enabled) "PERMISSION_REQUIRED" else "ADAPTER_OFF")
            return
        }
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

    fun deliver(
        directive: ActivationDirective,
        incarnation: ReceiverIncarnation,
        route: PhoneHidOriginal?,
    ) {
        val original = Pending(directive, incarnation)
        synchronized(this) {
            val changed = replaceOwner(Owner(directive.activationId, directive.ownerEpoch, incarnation))
            if (changed && route != null) client.prepare()
            clearPending()
            pending = original
            original.timeout = deadlines.schedule({ fallback(original) }, 300, TimeUnit.MILLISECONDS)
        }
        // Binder dispatch only submits the original request. A stalled stream writer cannot delay the timer.
        val submitted = route?.wake(directive, incarnation) { awake ->
            if (awake) confirmed(original) else fallback(original)
        }
        if (submitted != true) fallback(original)
    }

    /** Only the presentation already admitted by the activation engine on this control turn. */
    @Synchronized fun observed(report: PresentationReport) {
        val original = pending ?: return
        val directive = original.directive
        if (report.presented && report.incarnation == original.incarnation && report.ownerEpoch == directive.ownerEpoch &&
            report.activationId == directive.activationId && report.wakeRevision == directive.wakeRevision)
            confirmed(original)
    }

    @Synchronized private fun confirmed(original: Pending) {
        if (pending !== original) return
        clearPending()
        radio.event("WIFI_AWAKE")
    }

    private fun fallback(original: Pending) {
        // Never acquire the controller's fast lock while holding this monitor.
        val directive = original.directive
        val incarnation = original.incarnation
        if (!current(directive, incarnation)) return
        synchronized(this) {
            if (pending !== original) return
            clearPending()
            radio.event("BT_FALLBACK")
            client.wake(directive, incarnation, { current(directive, incarnation) }) {}
        }
    }

    override fun close() {
        retire()
        deadlines.shutdownNow()
        client.close()
        radio.close()
    }
}
