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
        var deadline: ScheduledFuture<*>? = null
        var request: Request? = null
    }

    private class Request(
        val directive: ActivationDirective,
        val incarnation: ReceiverIncarnation,
        val current: () -> Boolean,
        val complete: (Boolean) -> Unit,
    )

    @Synchronized fun prepare() {
        if (!closed && link == null) start(null)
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
        if (link?.request != null) reset()
        val active = link
        if (active == null) start(request)
        else {
            active.request = request
            if (active.channel != null) send(active, request)
        }
    }

    private fun start(request: Request?) {
        val original = Link()
        link = original
        original.request = request
        deadline(original)
        io.execute {
            try {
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
                    original.deadline?.cancel(false)
                    event("CONNECTED")
                    original.request?.let { send(original, it) }
                }
            } catch (_: Exception) {
                fail(original, "CONNECT_FAILED")
            }
        }
    }

    private fun send(original: Link, request: Request) {
        deadline(original)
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
                    original.deadline?.cancel(false)
                    original.request = null
                }
                if (request.current()) event("BT_ACK")
                request.complete(true)
            } catch (_: Exception) {
                fail(original, "WAKE_FAILED")
            }
        }
    }

    private fun deadline(original: Link) {
        val channel = original.channel
        original.deadline = deadlines.schedule({
            synchronized(this) {
                if (original.channel === channel && (channel == null || original.request != null))
                    fail(original, "TIMEOUT")
            }
        }, timeoutMs, TimeUnit.MILLISECONDS)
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
        original.deadline?.cancel(false)
        original.socket?.let { io.execute { runCatching { it.close() } } }
    }

    @Synchronized override fun close() {
        closed = true
        reset()
        deadlines.shutdownNow()
        io.shutdown()
    }
}
