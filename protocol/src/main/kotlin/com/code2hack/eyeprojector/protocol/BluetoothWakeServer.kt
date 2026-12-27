package com.code2hack.eyeprojector.protocol

import java.io.Closeable
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit

/** The service owns the listener. A blocking accept/read sleeps until traffic or an explicit close. */
class BluetoothWakeServer(
    private val store: PeerStore,
    private val listen: () -> BluetoothWakeListener,
    private val event: (String) -> Unit,
    private val accept: (ActivationDirective, ReceiverIncarnation, () -> Boolean) -> Boolean,
) : Closeable {
    private val workers = Executors.newCachedThreadPool()
    private val listener = Executors.newSingleThreadExecutor()
    private val deadlines = ScheduledThreadPoolExecutor(1).apply { removeOnCancelPolicy = true }
    private var running: Listener? = null
    private var closed = false

    private class Listener {
        var server: BluetoothWakeListener? = null
        var socket: BluetoothWakeSocket? = null
    }

    @Synchronized fun start() {
        if (closed || running != null) return
        val original = Listener()
        running = original
        listener.execute {
            try {
                // Prepare the local key before accepting a socket, including after a paired restart.
                PeerProof.privateKey(store)
                listen().use { server ->
                    synchronized(this) {
                        if (running !== original) return@execute
                        original.server = server
                        event("LISTENING")
                    }
                    while (current(original)) {
                        server.accept().use { socket ->
                            synchronized(this) {
                                if (running !== original) return@execute
                                original.socket = socket
                            }
                            try {
                                serve(original, socket)
                            } catch (_: Exception) {
                                if (current(original)) event("DISCONNECTED")
                            } finally {
                                synchronized(this) { original.socket = null }
                            }
                        }
                    }
                }
            } catch (_: Exception) {
                synchronized(this) {
                    if (running === original) {
                        running = null
                        event("LISTEN_FAILED")
                    }
                }
            }
        }
    }

    @Synchronized private fun current(original: Listener) = running === original

    private fun serve(original: Listener, socket: BluetoothWakeSocket) {
        check(socket.bonded())
        // An incomplete handshake must release the listener for the paired Phone. An authenticated
        // idle connection has no timer, heartbeat or CPU lock.
        val expiry = deadlines.schedule({ runCatching { socket.close() } }, 2, TimeUnit.SECONDS)
        val channel = try {
            BluetoothWakeChannel(socket, store).also { it.authenticateGlasses() }
        } finally {
            expiry.cancel(false)
        }
        check(channel.current() && socket.bonded() && current(original))
        event("CONNECTED")
        val revision = store.pairingRevision()
        while (current(original)) {
            channel.receive { directive, incarnation ->
                check(socket.bonded() && channel.current())
                val accepted = accept(directive, incarnation) {
                    current(original) && socket.connected && store.pairingRevision() == revision
                }
                if (accepted) event("BT_ACCEPTED")
                accepted
            }
        }
    }

    @Synchronized fun stop() {
        val original = running ?: return
        running = null
        workers.execute {
            runCatching { original.server?.close() }
            runCatching { original.socket?.close() }
        }
    }

    @Synchronized override fun close() {
        closed = true
        stop()
        deadlines.shutdownNow()
        listener.shutdown()
        workers.shutdown()
    }
}
