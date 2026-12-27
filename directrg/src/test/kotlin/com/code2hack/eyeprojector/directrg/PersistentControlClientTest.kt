package com.code2hack.eyeprojector.directrg

import com.code2hack.eyeprojector.protocol.*
import java.io.Closeable
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Real mutual TLS with disposable pairing files and the production client executor. */
class PersistentControlClientTest {
    @get:Rule val temporary = TemporaryFolder()

    private inner class Fixture(private val adb: AdbSetup.Phone? = null,
                                private val handle: (SessionControl.Request, Socket) -> SessionState) : Closeable {
        val phone = PeerStore(temporary.newFolder("phone"))
        val glasses = PeerStore(temporary.newFolder("glasses"))
        val server = ServerSocket(0, 4, InetAddress.getLoopbackAddress())
        val feature = ReceiverActivationStore(temporary.newFolder("feature").resolve("activation"))
        // The first command on each accepted socket follows the production mTLS handshake.
        val handshakes = AtomicInteger()
        val requests = LinkedBlockingQueue<SessionControl.Request>()
        val states = LinkedBlockingQueue<SessionState>()
        val unavailable = LinkedBlockingQueue<Unit>()
        val closed = LinkedBlockingQueue<Socket>()
        private val executor = Executors.newSingleThreadExecutor()

        init {
            val endpoint = PeerEndpoint("127.0.0.1", server.localPort)
            phone.remember(RememberedPeer(glasses.ensureIdentity(), endpoint))
            glasses.remember(RememberedPeer(phone.ensureIdentity(), endpoint))
            feature.bindPeer(phone.identityId())
            executor.execute {
                while (!server.isClosed) {
                    val raw = try { server.accept() } catch (_: java.io.IOException) { break }
                    var first = true
                    try {
                        raw.use {
                            SessionControl.serve(phone.directory, it, adb) { request ->
                                if (first) handshakes.incrementAndGet()
                                first = false
                                requests.add(request)
                                handle(request, raw)
                            }
                        }
                    } catch (_: java.io.IOException) {
                        // A deliberately lost link leaves the server listening for the next connection.
                    } finally { closed.add(raw) }
                }
            }
        }

        fun client(receiver: AdbSetup.Receiver? = null) =
            PairedSessionClient(glasses.directory, { states.add(it) }, { unavailable.add(Unit) },
                feature = feature, adb = receiver)

        override fun close() {
            server.close()
            executor.shutdownNow()
        }
    }

    private fun <T> LinkedBlockingQueue<T>.next(): T = poll(6, TimeUnit.SECONDS) ?: error("Missing control event")
    private val inactive = SessionState("owner", SessionPhase.INACTIVE)

    @Test fun periodicStatusAndPresentationShareOneHandshakeAndRefreshBothAdbCallbacks() {
        val setup = AdbSetup.Request(UUID.randomUUID(), true)
        val reports = LinkedBlockingQueue<AdbSetup.Report>()
        val replies = LinkedBlockingQueue<AdbSetup.Request>()
        val host = AdbSetup.Phone { _, _, report -> reports.add(checkNotNull(report)); setup }
        val receiver = object : AdbSetup.Receiver {
            override fun report(peer: String, localAddress: InetAddress) =
                AdbSetup.Report(setup.id, localAddress, 38745, AdbSetup.WirelessState.ENABLED, 39297,
                    AdbSetup.PairingPage.REQUESTED)

            override fun requested(peer: String, request: AdbSetup.Request?) { replies.add(checkNotNull(request)) }
        }
        val directive = ActivationDirective("activation", true, 1, "owner")
        Fixture(host) { _, _ -> inactive.copy(activation = ActivationReply(directive)) }.use { f ->
            f.client(receiver).use { client ->
                client.start()
                repeat(3) {
                    assertTrue(f.states.next().supportsStreamAttachment)
                    assertEquals(SessionControl.Operation.STATUS, f.requests.next().operation)
                    assertEquals(setup, replies.next())
                    assertEquals(setup.id, reports.next().id)
                }
                f.feature.report(f.feature.demand()!!, 4, ReceiverUsabilityMode.PROJECTED, "display", 2)
                client.presentationChanged()
                assertEquals(f.feature.presentation, f.requests.next().presentation)
                assertEquals(setup, replies.next())
                assertEquals(setup.id, reports.next().id)
                assertTrue(f.states.next().supportsStreamAttachment)
                assertEquals(1, f.handshakes.get())
                client.networkLost()
                assertTrue(f.closed.next().isClosed)
                client.connectivityReturned(routeChanged = true)
                assertTrue(f.states.next().supportsStreamAttachment)
                assertEquals(2, f.handshakes.get())
                f.glasses.forget()
                client.pairingRemoved()
                assertTrue(f.closed.next().isClosed)
            }
        }
    }

    @Test fun lostReplyDoesNotReplayStartAndNextStatusAuthenticatesAgain() {
        Fixture { request, raw ->
            if (request.operation == SessionControl.Operation.START) raw.close()
            inactive
        }.use { f ->
            f.client().use { client ->
                client.command(SessionControl.Operation.STATUS, "")
                f.states.next()
                client.command(SessionControl.Operation.START, "owner")
                f.unavailable.next()
                client.command(SessionControl.Operation.STATUS, "")
                f.states.next()
                assertEquals(2, f.handshakes.get())
                assertEquals(listOf(SessionControl.Operation.STATUS, SessionControl.Operation.START,
                    SessionControl.Operation.STATUS), f.requests.map { it.operation })
            }
            assertTrue(f.closed.next().isClosed)
            assertTrue(f.closed.next().isClosed)
        }
    }

    @Test fun cancellationUsesTheOriginalActivationAndCompletesBeforeForget() {
        val directive = ActivationDirective("activation", true, 1, "owner")
        Fixture { request, _ ->
            when {
                request.cancelActivation != null -> inactive.copy(activation = ActivationReply(
                    directive.copy(desired = false), cancelAcknowledged = request.cancelActivation!!.activationId))
                else -> inactive.copy(activation = ActivationReply(directive))
            }
        }.use { f ->
            f.client().use { client ->
                client.command(SessionControl.Operation.STATUS, "")
                f.states.next()
                assertEquals(SessionControl.Operation.STATUS, f.requests.next().operation)
                val done = CountDownLatch(1)
                client.disconnect("owner", complete = { done.countDown() })
                assertTrue(done.await(6, TimeUnit.SECONDS))
                assertEquals(SessionControl.Operation.STOP, f.requests.next().operation)
                assertEquals(CancelActivation("activation"), f.requests.next().cancelActivation)
                assertTrue(f.feature.state.pendingCancel.isEmpty())
                assertEquals(1, f.handshakes.get())
                f.glasses.forget()
                client.pairingRemoved()
                assertTrue(f.closed.next().isClosed)
            }
        }
    }

    @Test fun replacedPhoneCannotReceiveAnOldCommandOrQueuedDelivery() {
        Fixture { _, _ -> inactive }.use { original ->
            val deliveries = LinkedBlockingQueue<() -> Unit>()
            val states = LinkedBlockingQueue<SessionState>()
            val client = PairedSessionClient(original.glasses.directory, { states.add(it) }, {},
                deliver = { deliveries.add(it) }, feature = original.feature)
            client.use {
                client.command(SessionControl.Operation.STATUS, "")
                val oldDelivery = deliveries.next()
                val peer = PeerStore(temporary.newFolder("new-phone"))
                val endpoint = original.glasses.pairedPeer()!!.endpoint
                original.glasses.forget()
                original.glasses.remember(RememberedPeer(peer.ensureIdentity(), endpoint))
                client.command(SessionControl.Operation.START, "old")
                assertTrue(original.closed.next().isClosed)
                assertTrue(client.bindPeer(peer.identityId()))
                oldDelivery()
                assertTrue(states.isEmpty())
                assertEquals(listOf(SessionControl.Operation.STATUS), original.requests.map { it.operation })
            }
        }
    }

    @Test fun routeReplacementDuringHandshakeClosesOriginalBeforeFreshStatus() {
        val phone = PeerStore(temporary.newFolder("phone"))
        val glasses = PeerStore(temporary.newFolder("glasses"))
        val worker = Executors.newSingleThreadExecutor()
        try {
            ServerSocket(0, 2, InetAddress.getLoopbackAddress()).use { server ->
                val endpoint = PeerEndpoint("127.0.0.1", server.localPort)
                phone.remember(RememberedPeer(glasses.ensureIdentity(), endpoint))
                glasses.remember(RememberedPeer(phone.ensureIdentity(), endpoint))
                server.soTimeout = 5000
                val entered = CountDownLatch(1)
                val requests = LinkedBlockingQueue<SessionControl.Request>()
                val work = worker.submit {
                    server.accept().use { original ->
                        original.soTimeout = 4000
                        assertTrue(original.getInputStream().read() >= 0)
                        entered.countDown()
                        while (original.getInputStream().read() != -1) Unit
                    }
                    server.accept().use { raw ->
                        SessionControl.serve(phone.directory, raw) { requests.add(it); inactive }
                    }
                }
                val states = LinkedBlockingQueue<SessionState>()
                PairedSessionClient(glasses.directory, { states.add(it) }, {}).use { client ->
                    client.command(SessionControl.Operation.START, "obsolete")
                    assertTrue(entered.await(4, TimeUnit.SECONDS))
                    client.connectivityReturned(routeChanged = true)
                    assertEquals(inactive.copy(supportsStreamAttachment = true), states.next())
                    assertEquals(SessionControl.Operation.STATUS, requests.next().operation)
                }
                work.get(6, TimeUnit.SECONDS)
            }
        } finally { worker.shutdownNow() }
    }
}
