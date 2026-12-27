package com.code2hack.eyeprojector.directrg

import android.content.Context
import android.os.Handler
import com.code2hack.eyeprojector.protocol.*
import java.io.Closeable
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/** The receiver service, not a visible Activity, owns the listening socket and its accepted peer. */
internal class ReceiverBluetoothWake(
    context: Context,
    private val store: PeerStore,
    private val main: Handler,
    private val owner: ReceiverSessionOwner,
) : Closeable {
    val radio = AndroidBluetoothWake(context, store)
    private val server = BluetoothWakeServer(store, radio::listen, radio::event, ::accept)
    private var paired = false
    private var closed = false

    init {
        radio.changed = ::refresh
        radio.watch()
        pairingChanged()
    }

    fun pairingChanged() {
        val present = runCatching { store.pairedPeer() != null }.getOrDefault(false)
        if (present != paired) {
            paired = present
            refresh()
        }
    }

    fun refresh() {
        if (closed) return
        if (!paired || !radio.permitted() || !radio.enabled) {
            server.stop()
            radio.event(when {
                !paired -> "STOPPED"
                !radio.permitted() -> "PERMISSION_REQUIRED"
                else -> "ADAPTER_OFF"
            })
        } else server.start()
    }

    private fun accept(directive: ActivationDirective, incarnation: ReceiverIncarnation, current: () -> Boolean): Boolean {
        val result = CompletableFuture<Boolean>()
        if (!main.post {
                val accepted = !result.isDone && !closed && current() && radio.permitted() &&
                    owner.acceptBluetoothWake(directive, incarnation)
                result.complete(accepted)
            }) return false
        // Only the socket worker waits for the main-thread decision. A late callback cannot wake
        // the display after this connection's delivery expired.
        return try {
            result.get(2, TimeUnit.SECONDS)
        } finally {
            result.cancel(false)
        }
    }

    override fun close() {
        closed = true
        server.close()
        radio.close()
    }
}
