package com.code2hack.eyeprojector.protocol

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.ServerSocket
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** Real local TCP and mTLS exchanges with synthetic app-private identities. */
class SessionControlTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun activationScopesRoundTripIndependentlyOfAttemptsAndMedia() {
        val incarnation = ReceiverIncarnation("receiver-incarnation", 7)
        val request = SessionControl.Request(SessionControl.Operation.STATUS, "backend", "admission",
            ActivationIntent("original-trigger"), CancelTrigger("canceled-trigger", "original-admission"),
            CancelActivation("whole-activation"), incarnation,
            PresentationReport("whole-activation", "backend", 3, incarnation, 9, ReceiverUsabilityMode.NONE, "DISPLAY_DETACHED"))
        val encoded = ByteArrayOutputStream().also { SessionControl.writeRequest(DataOutputStream(it), request) }
        assertEquals(request, SessionControl.readRequest(DataInputStream(encoded.toByteArray().inputStream())))
        val state = SessionState("backend", SessionPhase.STOPPING, receipt = AttemptReceipt("admission", "backend", AttemptDisposition.CANCEL_PENDING),
            activation = ActivationReply(ActivationDirective("whole-activation", false, 3, "backend"),
                TriggerReceipt("original-trigger", "whole-activation", TriggerDisposition.CANCELED), "whole-activation"))
        val reply = ByteArrayOutputStream().also { SessionControl.writeState(DataOutputStream(it), state) }
        assertEquals(state, SessionControl.readState(DataInputStream(reply.toByteArray().inputStream())))
        val negotiated = ByteArrayOutputStream().also {
            SessionControl.writeState(DataOutputStream(it), state.copy(supportsStreamAttachment = true))
        }
        assertArrayEquals(reply.toByteArray(), negotiated.toByteArray())
    }

    @Test fun typedGoalsAndPresentationModesRoundTripWithoutCollapsingLocalAndProjected() {
        val i = ReceiverIncarnation("typed-receiver", 2)
        for (mode in ReceiverUsabilityMode.entries) {
            val report = PresentationReport("H", "A", 4, i, 7, mode)
            val request = SessionControl.Request(SessionControl.Operation.STATUS, incarnation = i, presentation = report)
            val bytes = ByteArrayOutputStream().also { SessionControl.writeRequest(DataOutputStream(it), request) }
            val decoded = SessionControl.readRequest(DataInputStream(bytes.toByteArray().inputStream()))
            assertEquals(request, decoded)
            assertEquals(mode != ReceiverUsabilityMode.NONE, decoded.presentation!!.presented)
        }
        for (goal in ActivationGoal.entries) {
            val state = SessionState("A", SessionPhase.STREAMING, activation = ActivationReply(ActivationDirective("H", true, 4, "A", goal)))
            val bytes = ByteArrayOutputStream().also { SessionControl.writeState(DataOutputStream(it), state) }
            assertEquals(state, SessionControl.readState(DataInputStream(bytes.toByteArray().inputStream())))
        }
    }

    @Test fun onlyNegotiatedPresentationCarriesAnAttachmentAttempt() {
        val report = PresentationReport("activation", "owner", 4, ReceiverIncarnation("receiver", 2),
            12, ReceiverUsabilityMode.NONE, "DISPLAY_DETACHED", attachmentAttempt = 7)
        val request = SessionControl.Request(SessionControl.Operation.STATUS, presentation = report)
        val legacy = request.copy(presentation = report.copy(attachmentAttempt = null))
        fun encode(value: SessionControl.Request, negotiated: Boolean) = ByteArrayOutputStream().also {
            SessionControl.writeRequest(DataOutputStream(it), value, negotiated)
        }.toByteArray()
        assertArrayEquals(encode(legacy, false), encode(request, false))
        for (value in listOf(request, legacy)) {
            val input = DataInputStream(encode(value, true).inputStream())
            assertEquals(value, SessionControl.readRequest(input, attachment = true))
            assertEquals(-1, input.read())
        }
    }

    @Test fun typedStateRoundTripSeparatesListenerAndRenderedReadiness() {
        for (phase in SessionPhase.entries) {
            val bytes = ByteArrayOutputStream()
            val state = SessionState("generation", phase, "fixture")
            SessionControl.writeState(DataOutputStream(bytes), state)
            assertEquals(state, SessionControl.readState(DataInputStream(bytes.toByteArray().inputStream())))
        }
        for (operation in SessionControl.Operation.entries) {
            val bytes = ByteArrayOutputStream()
            val request = SessionControl.Request(operation, "observed-epoch")
            SessionControl.writeRequest(DataOutputStream(bytes), request)
            assertEquals(request, SessionControl.readRequest(DataInputStream(bytes.toByteArray().inputStream())))
        }
        val bytes = ByteArrayOutputStream()
        val cancellation = SessionControl.Request.cancelStart("baseline", "proposal")
        SessionControl.writeRequest(DataOutputStream(bytes), cancellation)
        assertEquals(cancellation, SessionControl.readRequest(DataInputStream(bytes.toByteArray().inputStream())))
    }

    @Test fun admissionReceiptsRoundTripWithoutConfusingAcceptanceWithRelease() {
        for (disposition in AttemptDisposition.entries) {
            for (owner in listOf(null, "actual-owner")) {
                val state = SessionState("actual", SessionPhase.UNKNOWN, "retry detail", AttemptReceipt("before-status", owner, disposition))
                val bytes = ByteArrayOutputStream()
                SessionControl.writeState(DataOutputStream(bytes), state)
                assertEquals(state, SessionControl.readState(DataInputStream(bytes.toByteArray().inputStream())))
            }
        }
        val bytes = ByteArrayOutputStream()
        val observation = SessionControl.Request.observeAttempt("before-status")
        SessionControl.writeRequest(DataOutputStream(bytes), observation)
        assertEquals(observation, SessionControl.readRequest(DataInputStream(bytes.toByteArray().inputStream())))
    }

    @Test fun pairedControlUsesBothRememberedIdentityPins() {
        val phone = PeerStore(temporary.newFolder("phone"))
        val glasses = PeerStore(temporary.newFolder("glasses"))
        val phoneIdentity = phone.ensureIdentity()
        val glassesIdentity = glasses.ensureIdentity()
        val executor = Executors.newSingleThreadExecutor()
        ServerSocket(0).use { server ->
            server.soTimeout = 5000
            val endpoint = PeerEndpoint("127.0.0.1", server.localPort)
            phone.remember(RememberedPeer(glassesIdentity, endpoint))
            glasses.remember(RememberedPeer(phoneIdentity, endpoint))
            val future = executor.submit(Callable {
                server.accept().use { socket ->
                    SessionControl.serve(phone.directory, socket) { request ->
                        assertEquals(SessionControl.Operation.START, request.operation)
                        assertEquals("observed", request.epoch)
                        SessionState("fresh", SessionPhase.STARTING)
                    }
                }
            })
            try {
                val reply = SessionControl.exchange(glasses.directory, glasses.pairedPeer()!!,
                    SessionControl.Request(SessionControl.Operation.START, "observed"))
                assertEquals(SessionState("fresh", SessionPhase.STARTING, supportsStreamAttachment = true), reply)
                future.get(8, TimeUnit.SECONDS)
            } finally { executor.shutdownNow() }
        }
    }

    @Test fun adbSetupIsBidirectionalBeforeProjectionAndOptionalForOlderPeers() {
        val phone = PeerStore(temporary.newFolder("phone-adb"))
        val glasses = PeerStore(temporary.newFolder("rokid-adb"))
        val p = phone.ensureIdentity()
        val g = glasses.ensureIdentity()
        val request = AdbSetup.Request(java.util.UUID.randomUUID(), true)
        val report = AdbSetup.Report(request.id, java.net.InetAddress.getLoopbackAddress(), 38745,
            AdbSetup.WirelessState.ENABLED, 39297, AdbSetup.PairingPage.REQUESTED)
        val peerRequests = mutableListOf<AdbSetup.Request?>()
        val phoneReports = mutableListOf<AdbSetup.Report?>()
        val receiver = object : AdbSetup.Receiver {
            override fun report(peer: String, localAddress: java.net.InetAddress): AdbSetup.Report {
                assertEquals(phone.identityId(), peer)
                assertTrue(localAddress.isLoopbackAddress)
                return report
            }
            override fun requested(peer: String, request: AdbSetup.Request?) { peerRequests.add(request) }
        }
        val host = AdbSetup.Phone { peer, address, value ->
            assertEquals(glasses.identityId(), peer)
            assertTrue(address.isLoopbackAddress)
            phoneReports.add(value)
            request
        }
        val executor = Executors.newSingleThreadExecutor()
        try {
            ServerSocket(0).use { server ->
                val endpoint = PeerEndpoint("127.0.0.1", server.localPort)
                phone.remember(RememberedPeer(g, endpoint))
                glasses.remember(RememberedPeer(p, endpoint))
                val state = SessionState("", SessionPhase.INACTIVE)
                val control = SessionControl.Request(SessionControl.Operation.STATUS,
                    presentation = PresentationReport("activation", "owner", 1, ReceiverIncarnation("receiver", 1),
                        2, ReceiverUsabilityMode.PROJECTED, attachmentAttempt = 1))
                for ((serverExtension, clientExtension) in listOf(host to receiver, null to receiver, host to null, null to null)) {
                    val result = executor.submit(Callable { server.accept().use { socket ->
                        SessionControl.serve(phone.directory, socket, serverExtension) { incoming ->
                            assertEquals(control, incoming)
                            state
                        }
                    } })
                    assertEquals(state.copy(supportsStreamAttachment = true), SessionControl.exchange(glasses.directory, glasses.pairedPeer()!!,
                        control, clientExtension) {})
                    result.get(8, TimeUnit.SECONDS)
                }
                assertEquals(listOf(report), phoneReports)
                assertEquals(listOf(request), peerRequests)
            }
        } finally { executor.shutdownNow() }
    }

    @Test fun v043PhoneActivationAndAdbProfilesDoNotAdvertiseStreamAttachment() {
        val phone = PeerStore(temporary.newFolder("phone-v043"))
        val glasses = PeerStore(temporary.newFolder("glasses-new"))
        val p = phone.ensureIdentity()
        val g = glasses.ensureIdentity()
        val state = SessionState("owner", SessionPhase.STREAMING,
            activation = ActivationReply(ActivationDirective("activation", true, 1, "owner")))
        val report = PresentationReport("activation", "owner", 1, ReceiverIncarnation("receiver", 1),
            2, ReceiverUsabilityMode.PROJECTED, attachmentAttempt = 1)
        val request = SessionControl.Request(SessionControl.Operation.STATUS, presentation = report)
        val receiver = object : AdbSetup.Receiver {
            override fun report(peer: String, localAddress: java.net.InetAddress): AdbSetup.Report? = null
            override fun requested(peer: String, request: AdbSetup.Request?) { assertNull(request) }
        }
        val executor = Executors.newSingleThreadExecutor()
        try {
            ServerSocket(0).use { server ->
                val endpoint = PeerEndpoint("127.0.0.1", server.localPort)
                phone.remember(RememberedPeer(g, endpoint))
                glasses.remember(RememberedPeer(p, endpoint))
                for ((adb, expected) in listOf(receiver to AdbSetup.ALPN, null to AdbSetup.SETTINGS_ALPN)) {
                    val result = executor.submit(Callable {
                        server.accept().use { raw ->
                            val socket = Tls.context(phone.directory).socketFactory
                                .createSocket(raw, raw.inetAddress.hostAddress, raw.port, true) as javax.net.ssl.SSLSocket
                            socket.use {
                                it.useClientMode = false
                                it.needClientAuth = true
                                it.soTimeout = 4000
                                // The installed v0.4.3 Phone offers these three profiles in this order.
                                it.sslParameters = it.sslParameters.apply {
                                    applicationProtocols = arrayOf(AdbSetup.ALPN, AdbSetup.SWITCH_ALPN, AdbSetup.SETTINGS_ALPN)
                                }
                                it.startHandshake()
                                Tls.requireTrustedPeer(it, phone.directory)
                                assertEquals(expected, it.applicationProtocol)
                                val input = DataInputStream(it.inputStream)
                                assertEquals(request.copy(presentation = report.copy(attachmentAttempt = null)),
                                    SessionControl.readRequest(input))
                                assertFalse(input.readBoolean())
                                val output = DataOutputStream(it.outputStream)
                                SessionControl.writeState(output, state)
                                AdbSetup.writeRequest(output, null)
                            }
                        }
                    })
                    assertEquals(state, SessionControl.exchange(glasses.directory, glasses.pairedPeer()!!, request, adb) {})
                    result.get(8, TimeUnit.SECONDS)
                }
            }
        } finally { executor.shutdownNow() }
    }

    @Test fun matchedPhoneAdvertisesStreamAttachmentWhenAdbHasNoPendingData() {
        val phone = PeerStore(temporary.newFolder("phone-idle-adb"))
        val glasses = PeerStore(temporary.newFolder("glasses-idle-adb"))
        val p = phone.ensureIdentity()
        val g = glasses.ensureIdentity()
        val status = SessionState("owner", SessionPhase.AVAILABLE)
        val unbound = PresentationReport("activation", "owner", 1, ReceiverIncarnation("receiver", 1),
            2, ReceiverUsabilityMode.PROJECTED)
        val reports = AtomicInteger()
        val requests = AtomicInteger()
        val receiver = object : AdbSetup.Receiver {
            override fun report(peer: String, localAddress: java.net.InetAddress): AdbSetup.Report? = null
            override fun requested(peer: String, request: AdbSetup.Request?) {
                assertNull(request)
                requests.incrementAndGet()
            }
        }
        val executor = Executors.newSingleThreadExecutor()
        try {
            ServerSocket(0).use { server ->
                val endpoint = PeerEndpoint("127.0.0.1", server.localPort)
                phone.remember(RememberedPeer(g, endpoint))
                glasses.remember(RememberedPeer(p, endpoint))
                val result = executor.submit(Callable {
                    server.accept().use { raw ->
                        SessionControl.serve(phone.directory, raw, AdbSetup.Phone { _, _, report ->
                            assertNull(report)
                            reports.incrementAndGet()
                            null
                        }) { incoming -> assertNull(incoming.presentation); status }
                    }
                })
                assertEquals(status.copy(supportsStreamAttachment = true),
                    SessionControl.exchange(glasses.directory, glasses.pairedPeer()!!,
                        SessionControl.Request(SessionControl.Operation.STATUS, presentation = unbound), receiver) {})
                result.get(8, TimeUnit.SECONDS)
                assertEquals(1, reports.get())
                assertEquals(1, requests.get())
            }
        } finally { executor.shutdownNow() }
    }

    @Test fun switchOnlyPeerGetsItsOriginalWireFormatWithoutPairingFields() {
        val id = java.util.UUID.randomUUID()
        val addr = java.net.InetAddress.getByName("127.0.0.1")
        val report = AdbSetup.Report(id, addr, 43210, AdbSetup.WirelessState.ENABLED,
            39876, AdbSetup.PairingPage.REQUESTED)
        val stream = java.io.ByteArrayOutputStream()
        DataOutputStream(stream).use {
            AdbSetup.writeReport(it, report, pairing = false)
            AdbSetup.writeRequest(it, AdbSetup.Request(id, true), pairing = false)
        }
        val original = java.io.ByteArrayOutputStream()
        DataOutputStream(original).use {
            it.writeBoolean(true); it.writeLong(id.mostSignificantBits); it.writeLong(id.leastSignificantBits)
            it.writeByte(4); it.write(addr.address); it.writeShort(43210); it.writeByte(0)
            it.writeBoolean(true); it.writeLong(id.mostSignificantBits); it.writeLong(id.leastSignificantBits)
        }
        assertArrayEquals(original.toByteArray(), stream.toByteArray())
        DataInputStream(original.toByteArray().inputStream()).use {
            assertEquals(report.copy(pairingPort = 0, pairingPage = AdbSetup.PairingPage.UNSUPPORTED),
                AdbSetup.readReport(it, pairing = false))
            assertEquals(AdbSetup.Request(id, false), AdbSetup.readRequest(it, pairing = false))
            assertEquals(-1, it.read())
        }
    }

    @Test fun oldSettingsPeersCompleteProjectionWithoutStartingAdbSetup() {
        val phone = PeerStore(temporary.newFolder("phone-settings"))
        val glasses = PeerStore(temporary.newFolder("glasses-settings"))
        val p = phone.ensureIdentity()
        val g = glasses.ensureIdentity()
        val request = SessionControl.Request(SessionControl.Operation.STATUS)
        val state = SessionState("active", SessionPhase.STREAMING)
        val executor = Executors.newSingleThreadExecutor()
        try {
            ServerSocket(0).use { server ->
                val endpoint = PeerEndpoint("127.0.0.1", server.localPort)
                phone.remember(RememberedPeer(g, endpoint))
                glasses.remember(RememberedPeer(p, endpoint))
                fun oldTls(raw: java.net.Socket, local: PeerStore, client: Boolean): javax.net.ssl.SSLSocket {
                    val ssl = Tls.context(local.directory).socketFactory.createSocket(raw,
                        local.pairedPeer()!!.tlsName, raw.port, true) as javax.net.ssl.SSLSocket
                    ssl.useClientMode = client
                    if (!client) ssl.needClientAuth = true
                    ssl.soTimeout = 4000
                    ssl.sslParameters = ssl.sslParameters.apply { applicationProtocols = arrayOf("eyeprojector-adb-setup/1") }
                    ssl.startHandshake()
                    Tls.requireTrustedPeer(ssl, local.directory)
                    assertEquals("eyeprojector-adb-setup/1", ssl.applicationProtocol)
                    return ssl
                }

                val newPhone = executor.submit(Callable {
                    server.accept().use { raw ->
                        SessionControl.serve(phone.directory, raw, AdbSetup.Phone { _, _, _ ->
                            error("Legacy glasses cannot handle direct setup")
                        }) { state }
                    }
                })
                oldTls(java.net.Socket(endpoint.host, endpoint.pairingPort), glasses, true).use { ssl ->
                    val output = DataOutputStream(ssl.outputStream)
                    val input = DataInputStream(ssl.inputStream)
                    SessionControl.writeRequest(output, request)
                    // Version 1 report with an outstanding Settings session.
                    output.writeBoolean(true)
                    output.writeLong(1); output.writeLong(2)
                    output.writeShort(31000); output.writeShort(32000); output.writeByte(2)
                    output.flush()
                    assertEquals(state, SessionControl.readState(input))
                    assertFalse(input.readBoolean())
                }
                newPhone.get(8, TimeUnit.SECONDS)

                val oldPhone = executor.submit(Callable {
                    oldTls(server.accept(), phone, false).use { ssl ->
                        val output = DataOutputStream(ssl.outputStream)
                        val input = DataInputStream(ssl.inputStream)
                        assertEquals(request, SessionControl.readRequest(input))
                        assertFalse(input.readBoolean())
                        SessionControl.writeState(output, state)
                        output.writeBoolean(true)
                        output.writeLong(1); output.writeLong(2); output.writeBoolean(true)
                        output.flush()
                    }
                })
                val newGlasses = object : AdbSetup.Receiver {
                    override fun report(peer: String, localAddress: java.net.InetAddress) = error("Legacy setup")
                    override fun requested(peer: String, request: AdbSetup.Request?) = error("Legacy setup")
                }
                assertEquals(state, SessionControl.exchange(glasses.directory, glasses.pairedPeer()!!, request, newGlasses) {})
                oldPhone.get(8, TimeUnit.SECONDS)
            }
        } finally { executor.shutdownNow() }
    }

    @Test fun unpairedIdentityNeverReachesSessionCommandHandler() {
        val phone = PeerStore(temporary.newFolder("phone"))
        val glasses = PeerStore(temporary.newFolder("glasses"))
        val rogue = PeerStore(temporary.newFolder("rogue"))
        val phoneIdentity = phone.ensureIdentity()
        val glassesIdentity = glasses.ensureIdentity()
        rogue.ensureIdentity()
        val admitted = AtomicInteger()
        val executor = Executors.newSingleThreadExecutor()
        ServerSocket(0).use { server ->
            server.soTimeout = 5000
            val endpoint = PeerEndpoint("127.0.0.1", server.localPort)
            phone.remember(RememberedPeer(glassesIdentity, endpoint))
            rogue.remember(RememberedPeer(phoneIdentity, endpoint))
            val future = executor.submit(Callable {
                runCatching { server.accept().use { socket ->
                    SessionControl.serve(phone.directory, socket) {
                        admitted.incrementAndGet(); SessionState("never", SessionPhase.STARTING)
                    }
                } }
            })
            try {
                assertThrows(Exception::class.java) {
                    SessionControl.exchange(rogue.directory, rogue.pairedPeer()!!, SessionControl.Request(SessionControl.Operation.START))
                }
                future.get(8, TimeUnit.SECONDS)
                assertEquals(0, admitted.get())
            } finally { executor.shutdownNow() }
        }
    }
}
