package com.code2hack.eyeprojector.protocol

import java.io.Closeable
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit

/** One retained connection per active projection. All radio operations, including close, run on I/O workers. */
class BluetoothWakeClient(
    private val store: PeerStore,
    private val open: () -> BluetoothWakeSocket,
    private val event: (String) -> Unit,
    private val timeoutMs: Long = 2_000,
) : Closeable {
    private val io = Executors.newCachedThreadPool()
    private val deadlines = ScheduledThreadPoolExecutor(1).apply { removeOnCancelPolicy = true }
    private var link: Link? = null
    private var closed = false

    private class Link {
        var socket: BluetoothWakeSocket? = null
        var channel: BluetoothWakeChannel? = null
        var setupDeadline: ScheduledFuture<*>? = null
        var wakeDeadline: ScheduledFuture<*>? = null
        var request: Request? = null
    }

    private class Request(
        val directive: ActivationDirective,
        val incarnation: ReceiverIncarnation,
        val current: () -> Boolean,
        val complete: (Boolean) -> Unit,
    )

    @Synchronized fun prepare() {
        if (!closed && link == null) start()
    }

    @Synchronized fun wake(
        directive: ActivationDirective,
        incarnation: ReceiverIncarnation,
        current: () -> Boolean,
        complete: (Boolean) -> Unit,
    ) {
        if (closed) return
        val request = Request(directive, incarnation, current, complete)
        // A later original demand replaces an unanswered one. Its receipt must use its own connection.
        if (link?.request != null && link?.channel != null) reset()
        val active = link ?: start()
        active.wakeDeadline?.cancel(false)
        active.request = request
        active.wakeDeadline = deadlines.schedule({ expireWake(active, request) }, timeoutMs, TimeUnit.MILLISECONDS)
        if (active.channel != null) send(active, request)
    }

    private fun start(): Link {
        val original = Link()
        link = original
        original.setupDeadline = deadlines.schedule({
            synchronized(this) {
                if (original.channel == null) fail(original, "CONNECT_TIMEOUT")
            }
        }, 8, TimeUnit.SECONDS)
        io.execute {
            try {
                // Load the local identity before the receiver's handshake window starts.
                store.identityCertificate()
                synchronized(this) { if (link !== original) return@execute }
                val socket = open()
                val owned = synchronized(this) {
                    if (link !== original) false
                    else { original.socket = socket; true }
                }
                if (!owned) {
                    socket.close()
                    return@execute
                }
                socket.connect()
                val channel = BluetoothWakeChannel(socket, store)
                channel.authenticatePhone()
                check(socket.bonded() && channel.current())
                synchronized(this) {
                    if (link !== original) return@execute
                    original.channel = channel
                    original.setupDeadline?.cancel(false)
                    event("CONNECTED")
                    original.request?.let { send(original, it) }
                }
            } catch (_: Exception) {
                fail(original, "CONNECT_FAILED")
            }
        }
        return original
    }

    private fun send(original: Link, request: Request) {
        io.execute {
            try {
                val channel = original.channel!!
                check(original.socket!!.bonded() && channel.current() && request.current())
                synchronized(this) {
                    if (link !== original) return@execute
                }
                event("BT_SENT")
                channel.send(request.directive, request.incarnation)
                check(channel.current() && original.socket!!.bonded())
                synchronized(this) {
                    if (link !== original) return@execute
                    original.wakeDeadline?.cancel(false)
                    original.request = null
                }
                if (request.current()) event("BT_ACK")
                request.complete(true)
            } catch (_: Exception) {
                fail(original, "WAKE_FAILED")
            }
        }
    }

    /** A slow connection may benefit the next press. Never send this expired request after fallback. */
    @Synchronized private fun expireWake(original: Link, request: Request) {
        if (link !== original || original.request !== request) return
        original.request = null
        if (original.channel != null) reset()
        event("TIMEOUT")
        io.execute { request.complete(false) }
    }

    @Synchronized private fun fail(original: Link, reason: String) {
        if (link !== original) return
        reset()
        event(reason)
        original.request?.let { request ->
            io.execute { request.complete(false) }
        }
    }

    @Synchronized fun reset() {
        val original = link ?: return
        link = null
        original.setupDeadline?.cancel(false)
        original.wakeDeadline?.cancel(false)
        original.socket?.let { io.execute { runCatching { it.close() } } }
    }

    @Synchronized fun disconnected() {
        val original = link ?: return
        fail(original, "LINK_LOST")
    }

    @Synchronized override fun close() {
        closed = true
        reset()
        deadlines.shutdownNow()
        io.shutdown()
    }
}
