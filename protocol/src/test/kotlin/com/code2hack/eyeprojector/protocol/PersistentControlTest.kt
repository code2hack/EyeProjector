package com.code2hack.eyeprojector.protocol

import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLSocket
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PersistentControlTest {
    @get:Rule val temporary = TemporaryFolder()
    private val phone by lazy { PeerStore(temporary.newFolder("phone")) }
    private val glasses by lazy { PeerStore(temporary.newFolder("glasses")) }
    private val status = SessionControl.Request.observeAttempt("admission")
    private val reply = SessionState("owner", SessionPhase.AVAILABLE)

    private fun pair(server: ServerSocket) {
        val endpoint = PeerEndpoint("127.0.0.1", server.localPort)
        phone.remember(RememberedPeer(glasses.ensureIdentity(), endpoint))
        glasses.remember(RememberedPeer(phone.ensureIdentity(), endpoint))
    }

    @Test fun oldPhoneNegotiatesOneShotEvenWhenClientOffersReuse() {
        val worker = Executors.newSingleThreadExecutor()
        try {
            ServerSocket(0, 2, InetAddress.getLoopbackAddress()).use { server ->
                pair(server)
                server.soTimeout = 5000
                val oldPhone = worker.submit {
                    repeat(2) {
                        val raw = server.accept()
                        val tls = Tls.context(phone.directory).socketFactory
                            .createSocket(raw, raw.inetAddress.hostAddress, raw.port, true) as SSLSocket
                        tls.use {
                            it.useClientMode = false
                            it.needClientAuth = true
                            it.soTimeout = 4000
                            it.sslParameters = it.sslParameters.apply {
                                applicationProtocols = arrayOf("eyeprojector-stream-attachment/2")
                            }
                            it.startHandshake()
                            Tls.requireTrustedPeer(it, phone.directory)
                            assertEquals("eyeprojector-stream-attachment/2", it.applicationProtocol)
                            assertEquals(status, SessionControl.readRequest(DataInputStream(it.inputStream), true))
                            SessionControl.writeState(DataOutputStream(it.outputStream), reply)
                        }
                    }
                }
                SessionControl.Client(glasses.directory).use { client ->
                    repeat(2) {
                        assertEquals(reply.copy(supportsStreamAttachment = true),
                            client.exchange(glasses.pairedPeer()!!, status) {})
                    }
                }
                oldPhone.get(8, TimeUnit.SECONDS)
            }
        } finally { worker.shutdownNow() }
    }

    @Test fun authenticatedReplacementPreemptsIdleReaderAndRejectsLateCommand() {
        val worker = Executors.newSingleThreadExecutor()
        val seen = CopyOnWriteArrayList<SessionControl.Request>()
        val listener = LanPairing(phone, PeerRole.PHONE, {}, null) { seen.add(it); reply }
        try {
            ServerSocket(0, 2, InetAddress.getLoopbackAddress()).use { server ->
                pair(server)
                server.soTimeout = 5000
                val accepted = worker.submit {
                    repeat(3) { listener.accept(server.accept()) }
                }
                SessionControl.Client(glasses.directory).use { first ->
                    val peer = glasses.pairedPeer()!!
                    first.exchange(peer, status) {}
                    val rogue = PeerStore(temporary.newFolder("rogue"))
                    rogue.ensureIdentity()
                    rogue.remember(peer)
                    assertThrows(Exception::class.java) { SessionControl.exchange(rogue.directory, peer, status) }
                    // The unauthorized connection did not interrupt the authenticated one.
                    first.exchange(peer, status) {}
                    SessionControl.Client(glasses.directory).use { replacement ->
                        val rendered = SessionControl.Request(SessionControl.Operation.RENDERED, "owner")
                        replacement.exchange(peer, rendered) {}
                        assertThrows(Exception::class.java) {
                            first.exchange(peer, SessionControl.Request.cancelStart("owner", "old")) {}
                        }
                        replacement.exchange(peer, status) {}
                        assertEquals(listOf(status, status, rendered, status), seen)
                        listener.forget()
                        assertThrows(Exception::class.java) { replacement.exchange(peer, status) {} }
                        assertEquals(4, seen.size)
                    }
                }
                accepted.get(8, TimeUnit.SECONDS)
            }
        } finally { listener.close(); worker.shutdownNow() }
    }

    @Test fun externalForgetAndRepairCannotReviveAnAlreadyAuthenticatedReader() {
        val worker = Executors.newSingleThreadExecutor()
        val seen = CopyOnWriteArrayList<SessionControl.Request>()
        try {
            ServerSocket(0, 2, InetAddress.getLoopbackAddress()).use { server ->
                pair(server)
                server.soTimeout = 5000
                val old = worker.submit {
                    server.accept().use { raw ->
                        SessionControl.serve(phone.directory, raw) { seen.add(it); reply }
                    }
                }
                val peer = glasses.pairedPeer()!!
                SessionControl.Client(glasses.directory).use { client ->
                    client.exchange(peer, status) {}
                    val original = phone.pairedPeer()!!
                    val otherHandle = PeerStore(phone.directory)
                    otherHandle.forget()
                    otherHandle.remember(original)
                    assertThrows(Exception::class.java) {
                        client.exchange(peer, SessionControl.Request.cancelStart("owner", "old")) {}
                    }
                    assertThrows(java.util.concurrent.ExecutionException::class.java) { old.get(4, TimeUnit.SECONDS) }
                    assertEquals(listOf(status), seen)
                    val fresh = worker.submit {
                        server.accept().use { raw ->
                            SessionControl.serve(phone.directory, raw) { seen.add(it); reply }
                        }
                    }
                    client.exchange(peer, status) {}
                    assertEquals(listOf(status, status), seen)
                    client.close()
                    fresh.get(4, TimeUnit.SECONDS)
                }
            }
        } finally { worker.shutdownNow() }
    }

    @Test fun replacementDuringCommandKeepsDispatchSerialAndDropsOldBufferedStop() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val replaced = CountDownLatch(1)
        val seen = CopyOnWriteArrayList<SessionControl.Request>()
        val worker = Executors.newFixedThreadPool(2)
        val listener = LanPairing(phone, PeerRole.PHONE, {}, null) {
            seen.add(it)
            if (it.operation == SessionControl.Operation.START) {
                entered.countDown()
                check(release.await(4, TimeUnit.SECONDS))
            }
            reply
        }
        try {
            ServerSocket(0, 2, InetAddress.getLoopbackAddress()).use { server ->
                pair(server)
                server.soTimeout = 5000
                val accepted = worker.submit {
                    listener.accept(server.accept())
                    listener.accept(server.accept())
                    replaced.countDown()
                }
                val peer = glasses.pairedPeer()!!
                val old = Tls.context(glasses.directory).socketFactory.createSocket(
                    Socket(peer.endpoint.host, peer.endpoint.pairingPort), peer.tlsName, peer.endpoint.pairingPort, true
                ) as SSLSocket
                old.use {
                    it.sslParameters = it.sslParameters.apply {
                        endpointIdentificationAlgorithm = "HTTPS"
                        applicationProtocols = arrayOf("eyeprojector-stream-attachment/3")
                    }
                    it.startHandshake()
                    Tls.requireTrustedPeer(it, glasses.directory)
                    val output = DataOutputStream(it.outputStream)
                    val start = SessionControl.Request(SessionControl.Operation.START, "owner", "old")
                    SessionControl.writeRequest(output, start, true)
                    assertTrue(entered.await(3, TimeUnit.SECONDS))
                    SessionControl.writeRequest(output, SessionControl.Request.cancelStart("owner", "old"), true)
                    val next = worker.submit<SessionState> {
                        SessionControl.Client(glasses.directory).use { client -> client.exchange(peer, status) {} }
                    }
                    assertTrue(replaced.await(3, TimeUnit.SECONDS))
                    assertEquals(listOf(start), seen)
                    release.countDown()
                    assertEquals(reply.copy(supportsStreamAttachment = true), next.get(4, TimeUnit.SECONDS))
                    assertEquals(listOf(start, status), seen)
                }
                accepted.get(4, TimeUnit.SECONDS)
            }
        } finally { release.countDown(); listener.close(); worker.shutdownNow() }
    }
}
