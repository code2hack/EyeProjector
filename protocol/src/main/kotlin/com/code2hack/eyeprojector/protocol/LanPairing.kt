package com.code2hack.eyeprojector.protocol

import android.os.SystemClock
import java.io.Closeable
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/** Lifecycle owner used by either panel. Its callbacks run off the Android UI thread. */
class LanPairing private constructor(
    val store: PeerStore,
    val role: PeerRole,
    private val changed: () -> Unit,
    private val control: ((Socket) -> Unit)?,
    private val adb: AdbSetup.Phone?,
    private val command: ((SessionControl.Request) -> SessionState)?,
) : Closeable {
    constructor(store: PeerStore, role: PeerRole, changed: () -> Unit) : this(store, role, changed, null)
    constructor(store: PeerStore, role: PeerRole, changed: () -> Unit, control: ((Socket) -> Unit)?) :
        this(store, role, changed, control, null, null)
    constructor(store: PeerStore, role: PeerRole, changed: () -> Unit, adb: AdbSetup.Phone?,
                command: (SessionControl.Request) -> SessionState) : this(store, role, changed, null, adb, command)
    val codes = PairingCode(SystemClock::elapsedRealtime)
    private val peers = ConcurrentHashMap<String, Pair<DiscoveredPeer, Long>>()
    private val closed = AtomicBoolean()
    private val executor = Executors.newSingleThreadExecutor()
    private val controls = Executors.newSingleThreadExecutor()
    private val phone = PhonePairingClient(store, executor, ::phoneChanged)
    private val lifecycle = Any()
    private var listener: ServerSocket? = null
    private var discovery: LanDiscovery? = null
    private var accepting: Socket? = null
    private var activeControl: Socket? = null
    @Volatile var status: String = "Looking for the paired device on Wi-Fi or the Phone hotspot"
        private set
    val pairing: Boolean get() = phone.pairing
    @Volatile var identityId: String? = null
        private set

    fun start() {
        executor.execute {
            try {
                store.ensureIdentity()
                identityId = store.identityId()
                val server = synchronized(lifecycle) {
                    if (closed.get()) return@execute
                    val server = ServerSocket(0).also { listener = it }
                    discovery = LanDiscovery(store.identityId(), role, server.localPort, ::discovered) {
                        status = "LAN discovery unavailable. Check Wi-Fi or the Phone hotspot."; changed()
                    }.also { it.start() }
                    server
                }
                if (role == PeerRole.GLASSES || control != null || command != null) Thread({
                    while (!closed.get()) {
                        val socket = runCatching { server.accept() }.getOrNull() ?: break
                        accept(socket)
                    }
                }, "EyeProjector-pairing").start()
                status = if (store.pairedPeer() == null) "Ready to pair on Wi-Fi or the Phone hotspot" else "Paired; looking for peer"
                changed()
            } catch (_: Exception) {
                synchronized(lifecycle) { runCatching { listener?.close() }; discovery?.close() }
                if (!closed.get()) { status = "Pairing unavailable. Reopen EyeProjector and check the network."; changed() }
            }
        }
    }

    internal fun accept(socket: Socket) {
        synchronized(lifecycle) {
            if (closed.get()) return socket.close()
            accepting = socket
        }
        try {
            if (command != null) {
                // Authenticate on the original accept thread. Only a verified replacement
                // can displace an idle reader, and commands stay on one serial lane.
                val connection = SessionControl.accept(store.directory, socket, adb)
                synchronized(lifecycle) {
                    if (closed.get() || socket.isClosed) return connection.close()
                    runCatching { activeControl?.close() }
                    activeControl = socket
                    accepting = null
                    controls.execute {
                        try {
                            connection.use { it.serve(command) }
                        } catch (_: Exception) {
                            // A lost connection leaves the listener available for a fresh handshake.
                        } finally {
                            synchronized(lifecycle) { if (activeControl === socket) activeControl = null }
                            changed()
                        }
                    }
                }
            } else socket.use {
                if (role == PeerRole.GLASSES) {
                    PairingExchange.pairGlasses(it, codes, store, socket.localPort)
                    status = "Paired with Phone"
                } else control?.invoke(it)
            }
        } catch (_: Exception) {
            if (!closed.get() && role == PeerRole.GLASSES) status = "Pairing failed. Use the current code and try again."
        } finally {
            val finished = synchronized(lifecycle) {
                if (accepting !== socket) false else {
                    accepting = null
                    runCatching { socket.close() }
                    true
                }
            }
            if (finished) changed()
        }
    }

    private fun closeSockets() {
        runCatching { accepting?.close() }
        runCatching { activeControl?.close() }
    }

    private fun discovered(peer: DiscoveredPeer) {
        peers.entries.removeIf { System.nanoTime() - it.value.second >= 8_000_000_000L }
        peers[peer.identityId] = peer to System.nanoTime()
        val localHost = if (role == PeerRole.PHONE) DatagramSocket().use {
                it.connect(InetAddress.getByName(peer.endpoint.host), peer.endpoint.pairingPort)
                it.localAddress.hostAddress
            } else null
        if (store.discoveredEndpoint(peer.identityId, peer.endpoint, role, localHost)) {
            status = "Paired device available on LAN"
        }
        changed()
    }

    fun availablePeers(): List<DiscoveredPeer> = peers.values.filter { System.nanoTime() - it.second < 8_000_000_000L }
        .map { it.first }.sortedBy { it.identityId }

    private fun phoneChanged() { status = phone.status; if (!closed.get()) changed() }

    fun pair(code: String, candidate: DiscoveredPeer, finished: (Boolean) -> Unit): PairingAttempt? {
        if (closed.get()) return null
        val port = listener?.localPort ?: return null
        return phone.pair(code, candidate, port, finished)
    }

    fun cancelPairing(attempt: PairingAttempt?) = phone.cancel(attempt)

    fun forget() {
        synchronized(lifecycle) {
            closeSockets()
            store.forget(); codes.rotate(); status = "Unpaired"
        }
        changed()
    }

    override fun close() {
        synchronized(lifecycle) {
            closed.set(true); phone.close()
            closeSockets(); runCatching { listener?.close() }
            controls.shutdown()
            discovery?.close(); executor.shutdownNow()
        }
    }
}
