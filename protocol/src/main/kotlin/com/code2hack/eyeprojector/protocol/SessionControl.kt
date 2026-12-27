package com.code2hack.eyeprojector.protocol

import java.io.Closeable
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.net.InetSocketAddress
import java.net.Socket
import javax.net.ssl.SSLSocket

/** Session commands use the existing paired certificate pins; discovery only supplies an address. */
object SessionControl {
    private const val MAGIC = 0x45505331 // EPS1; separate from pairing and media framing.
    private const val VERSION = 3 // Typed attempt receipts; independent of media Wire7.
    private const val ATTACHMENT = "eyeprojector-stream-attachment/2"
    private const val ATTACHMENT_ADB = "eyeprojector-stream-attachment-adb/2" // Same ADB extension as setup /3.
    private const val PERSISTENT = "eyeprojector-stream-attachment/3"
    private const val PERSISTENT_ADB = "eyeprojector-stream-attachment-adb/3"
    enum class Operation { STATUS, START, STOP, CONNECTING, RENDERED, FAILED }
    // startEpoch is the admission identity, allocated before STATUS; empty retains legacy owner operations.
    data class Request(val operation: Operation, val epoch: String = "", val startEpoch: String = "",
        val intent: ActivationIntent? = null, val cancelTrigger: CancelTrigger? = null,
        val cancelActivation: CancelActivation? = null, val incarnation: ReceiverIncarnation? = null,
        val presentation: PresentationReport? = null) {
        companion object {
            fun observeAttempt(id: String) = Request(Operation.STATUS, startEpoch = id)
            fun cancelStart(baseline: String, proposal: String) = Request(Operation.STOP, baseline, proposal)
        }
    }

    fun exchange(directory: File, peer: RememberedPeer, request: Request, opened: (Socket) -> Unit = {}): SessionState =
        exchange(directory, peer, request, null, opened)

    fun exchange(directory: File, peer: RememberedPeer, request: Request, adb: AdbSetup.Receiver?,
                 opened: (Socket) -> Unit): SessionState =
        connect(directory, peer, adb, false, opened).use { it.exchange(request) }

    /** One serial caller owns the connection. A failed exchange is never replayed. */
    class Client(private val directory: File, private val adb: AdbSetup.Receiver? = null) : Closeable {
        @Volatile private var retained: Connection? = null

        fun exchange(peer: RememberedPeer, request: Request, opened: (Socket) -> Unit): SessionState {
            val current = retained
            if (current != null && !current.matches(peer)) close()
            val connection = retained ?: connect(directory, peer, adb, true, opened)
            try {
                if (connection === retained) opened(connection.raw)
                if (connection.persistent) retained = connection
                return connection.exchange(request)
            } catch (failure: Throwable) {
                closeConnection(connection)
                throw failure
            } finally {
                if (!connection.persistent) closeConnection(connection)
            }
        }

        private fun closeConnection(connection: Connection) {
            if (retained === connection) retained = null
            runCatching { connection.close() }
        }

        override fun close() {
            retained?.let(::closeConnection)
        }
    }

    private fun connect(directory: File, peer: RememberedPeer, adb: AdbSetup.Receiver?, reuse: Boolean,
                        opened: (Socket) -> Unit): Connection {
        val store = PeerStore(directory)
        val revision = store.pairingRevision()
        val raw = Socket()
        try {
            opened(raw)
            raw.connect(InetSocketAddress(peer.endpoint.host, peer.endpoint.pairingPort), 3000)
            val socket = Tls.context(directory).socketFactory.createSocket(raw, peer.tlsName, peer.endpoint.pairingPort, true) as SSLSocket
            try {
                configure(socket, adb != null, reuse)
                socket.sslParameters = socket.sslParameters.apply { endpointIdentificationAlgorithm = "HTTPS" }
                socket.startHandshake()
                Tls.requireTrustedPeer(socket, directory)
                return Connection(raw, socket, peer, adb, store, revision)
            } catch (failure: Throwable) {
                socket.close()
                throw failure
            }
        } catch (failure: Throwable) {
            raw.close()
            throw failure
        }
    }

    private class Connection(val raw: Socket, private val socket: SSLSocket, private val peer: RememberedPeer,
                             private val adb: AdbSetup.Receiver?, private val store: PeerStore,
                             private val revision: Long) : Closeable {
        private val profile = Profile(socket.applicationProtocol)
        val persistent get() = profile.persistent
        private val input = DataInputStream(socket.inputStream)
        private val output = DataOutputStream(socket.outputStream)

        fun matches(current: RememberedPeer) = peer == current && !raw.isClosed && revision == store.pairingRevision()

        private fun checkPairing() {
            check(!raw.isClosed && store.pairingRevision() == revision && store.pairedPeer() == peer)
            (socket.session.peerCertificates.first() as java.security.cert.X509Certificate).checkValidity()
        }

        fun exchange(request: Request): SessionState {
            if (persistent) checkPairing()
            writeRequest(output, request, profile.attachment)
            if (profile.directAdb) {
                AdbSetup.writeReport(output, checkNotNull(adb).report(peer.identityId, socket.localAddress), profile.pairing)
            } else if (profile.settings) {
                AdbSetup.writeReport(output, null)
            }
            val state = readState(input)
            val setup = if (profile.directAdb) AdbSetup.readRequest(input, profile.pairing) else null
            if (profile.settings) AdbSetup.discardSettingsRequest(input)
            if (persistent) checkPairing()
            if (profile.directAdb) checkNotNull(adb).requested(peer.identityId, setup)
            return state.copy(supportsStreamAttachment = profile.attachment)
        }

        override fun close() = socket.close()
    }

    fun serve(directory: File, raw: Socket, handle: (Request) -> SessionState) = serve(directory, raw, null, handle)

    /** Peers without a matching profile continue using the original control framing. */
    fun serve(directory: File, raw: Socket, adb: AdbSetup.Phone?, handle: (Request) -> SessionState) =
        accept(directory, raw, adb).use { it.serve(handle) }

    internal fun accept(directory: File, raw: Socket, adb: AdbSetup.Phone?): Accepted {
        val store = PeerStore(directory)
        val revision = store.pairingRevision()
        val peer = store.pairedPeer()
        val socket = Tls.context(directory).socketFactory.createSocket(raw, raw.inetAddress.hostAddress, raw.port, true) as SSLSocket
        try {
            socket.useClientMode = false
            socket.needClientAuth = true
            configure(socket, adb != null, true)
            socket.startHandshake()
            Tls.requireTrustedPeer(socket, directory)
            return Accepted(raw, socket, adb, store, revision, peer).also { it.checkPairing() }
        } catch (failure: Throwable) {
            socket.close()
            throw failure
        }
    }

    internal class Accepted(private val raw: Socket, private val socket: SSLSocket, private val adb: AdbSetup.Phone?,
                            private val store: PeerStore, private val revision: Long, private val peer: RememberedPeer?) : Closeable {
        private val profile = Profile(socket.applicationProtocol)
        private val input = DataInputStream(java.io.BufferedInputStream(socket.inputStream))
        private val output = DataOutputStream(socket.outputStream)
        private val certificate = socket.session.peerCertificates.first() as java.security.cert.X509Certificate
        private val identity = PeerStore.fingerprint(certificate)

        fun checkPairing() {
            check(!raw.isClosed && store.pairingRevision() == revision && store.pairedPeer() == peer)
            certificate.checkValidity()
        }

        fun serve(handle: (Request) -> SessionState) {
            while (true) {
                val decoded = readRequest(input, profile.attachment)
                val request = if (profile.attachment && decoded.presentation != null && decoded.presentation.attachmentAttempt == null)
                    decoded.copy(presentation = null) else decoded
                if (profile.settings) AdbSetup.discardSettingsReport(input)
                val report = if (profile.directAdb) AdbSetup.readReport(input, profile.pairing) else null
                // Recheck the original pairing after the blocking read, immediately before dispatch.
                checkPairing()
                val state = handle(request)
                writeState(output, state)
                if (profile.directAdb) {
                    checkPairing()
                    AdbSetup.writeRequest(output, checkNotNull(adb).exchange(identity, raw.inetAddress, report), profile.pairing)
                } else if (profile.settings) {
                    AdbSetup.writeRequest(output, null)
                }
                if (!profile.persistent) break
                // EOF between complete requests is a normal end of the session. A truncated
                // request still fails in the existing decoder.
                // Idle time between polls is not a blocked request. Keep the existing
                // read deadline for handshake, first request and all in-progress frames.
                socket.soTimeout = 0
                input.mark(1)
                if (input.read() == -1) break
                input.reset()
                socket.soTimeout = 4000
            }
        }

        override fun close() = socket.close()
    }

    private class Profile(protocol: String?) {
        val persistent = protocol == PERSISTENT || protocol == PERSISTENT_ADB
        val attachment = persistent || protocol == ATTACHMENT || protocol == ATTACHMENT_ADB
        val pairing = protocol == PERSISTENT_ADB || protocol == ATTACHMENT_ADB || protocol == AdbSetup.ALPN
        val directAdb = pairing || protocol == AdbSetup.SWITCH_ALPN
        val settings = protocol == AdbSetup.SETTINGS_ALPN
    }

    private fun configure(socket: SSLSocket, adb: Boolean, reuse: Boolean) {
        socket.soTimeout = 4000; socket.tcpNoDelay = true
        socket.enabledProtocols = socket.supportedProtocols.filter { it in listOf("TLSv1.3", "TLSv1.2") }.toTypedArray()
        val profiles = buildList {
            if (reuse && adb) add(PERSISTENT_ADB)
            if (reuse) add(PERSISTENT)
            if (adb) add(ATTACHMENT_ADB)
            add(ATTACHMENT)
            if (adb) {
                add(AdbSetup.ALPN)
                add(AdbSetup.SWITCH_ALPN)
            }
            if (adb || socket.useClientMode) add(AdbSetup.SETTINGS_ALPN)
        }
        if (socket.useClientMode) {
            // Setup /1 exchanges empty fields with v0.4.3 without invoking either ADB callback.
            socket.sslParameters = socket.sslParameters.apply {
                applicationProtocols = profiles.toTypedArray()
            }
        } else {
            socket.setHandshakeApplicationProtocolSelector { _, offered ->
                // Empty selects ordinary session control when the older client only offers ADB.
                profiles.firstOrNull { it in offered }.orEmpty()
            }
        }
    }

    internal fun writeRequest(output: DataOutputStream, request: Request, attachment: Boolean = false) {
        require(request.epoch.length <= 64 && request.startEpoch.length <= 64)
        output.writeInt(MAGIC); output.writeInt(VERSION)
        output.writeByte(request.operation.ordinal); output.writeUTF(request.epoch); output.writeUTF(request.startEpoch)
        output.optional(request.intent) { id(it.triggerId) }
        output.optional(request.cancelTrigger) { id(it.triggerId); id(it.admissionId) }
        output.optional(request.cancelActivation) { id(it.activationId) }
        output.optional(request.incarnation) { incarnation(it) }
        output.optional(request.presentation) {
            id(it.activationId); id(it.ownerEpoch); writeLong(it.wakeRevision); incarnation(it.incarnation)
            writeLong(it.revision); writeByte(it.mode.ordinal); detail(it.detail)
            if (attachment) optional(it.attachmentAttempt) { writeLong(it) }
        }
        output.flush()
    }

    internal fun readRequest(input: DataInputStream, attachment: Boolean = false): Request {
        require(input.readInt() == MAGIC && input.readInt() == VERSION)
        val operation = Operation.entries[input.readUnsignedByte()]
        val epoch = input.readUTF().also { require(it.length <= 64) }
        val startEpoch = input.readUTF().also { require(it.length <= 64) }
        val intent = input.optional { ActivationIntent(id()) }
        val cancelTrigger = input.optional { CancelTrigger(id(), id()) }
        val cancelActivation = input.optional { CancelActivation(id()) }
        val incarnation = input.optional { incarnation() }
        val presentation = input.optional {
            PresentationReport(id(), id(), readLong(), incarnation(), readLong(),
                ReceiverUsabilityMode.entries[readUnsignedByte()], detail(),
                if (attachment) optional { readLong() } else null)
        }
        return Request(operation, epoch, startEpoch, intent, cancelTrigger, cancelActivation, incarnation, presentation)
    }

    internal fun writeState(output: DataOutputStream, state: SessionState) {
        require(state.epoch.length <= 64 && state.detail.length <= 128)
        output.writeInt(MAGIC); output.writeInt(VERSION)
        output.writeUTF(state.epoch); output.writeByte(state.phase.ordinal); output.writeUTF(state.detail)
        output.writeBoolean(state.receipt != null)
        state.receipt?.let {
            require(it.id.length <= 64 && (it.owner?.length ?: 0) <= 64)
            output.writeUTF(it.id); output.writeUTF(it.owner.orEmpty()); output.writeByte(it.disposition.ordinal)
        }
        output.optional(state.activation) { reply ->
            optional(reply.directive) { id(it.activationId); writeBoolean(it.desired); writeLong(it.wakeRevision); id(it.ownerEpoch); writeByte(it.goal.ordinal) }
            optional(reply.trigger) { id(it.triggerId); id(it.activationId.orEmpty()); writeByte(it.disposition.ordinal) }
            optional(reply.cancelAcknowledged) { id(it) }
        }
        output.flush()
    }

    internal fun readState(input: DataInputStream): SessionState {
        require(input.readInt() == MAGIC && input.readInt() == VERSION)
        val epoch = input.readUTF().also { require(it.length <= 64) }
        val phase = SessionPhase.entries[input.readUnsignedByte()]
        val detail = input.readUTF().also { require(it.length <= 128) }
        val receipt = if (input.readBoolean()) {
            val id = input.readUTF().also { require(it.length <= 64) }
            val owner = input.readUTF().also { require(it.length <= 64) }.takeIf { it.isNotEmpty() }
            AttemptReceipt(id, owner, AttemptDisposition.entries[input.readUnsignedByte()])
        } else null
        val activation = input.optional {
            val directive = optional { ActivationDirective(id(), readBoolean(), readLong(), id(), ActivationGoal.entries[readUnsignedByte()]) }
            val trigger = optional { TriggerReceipt(id(), id().takeIf { it.isNotEmpty() }, TriggerDisposition.entries[readUnsignedByte()]) }
            ActivationReply(directive, trigger, optional { id() })
        }
        return SessionState(epoch, phase, detail, receipt, activation)
    }

    private fun DataOutputStream.id(value: String) { require(value.length <= 64); writeUTF(value) }
    private fun DataInputStream.id() = readUTF().also { require(it.length <= 64) }
    private fun DataOutputStream.detail(value: String) { require(value.length <= 128); writeUTF(value) }
    private fun DataInputStream.detail() = readUTF().also { require(it.length <= 128) }
    private fun DataOutputStream.incarnation(value: ReceiverIncarnation) { id(value.id); writeLong(value.sequence) }
    private fun DataInputStream.incarnation() = ReceiverIncarnation(id(), readLong())
    private fun <T> DataOutputStream.optional(value: T?, write: DataOutputStream.(T) -> Unit) {
        writeBoolean(value != null); if (value != null) write(value)
    }
    private fun <T> DataInputStream.optional(read: DataInputStream.() -> T): T? = if (readBoolean()) read(this) else null
}
