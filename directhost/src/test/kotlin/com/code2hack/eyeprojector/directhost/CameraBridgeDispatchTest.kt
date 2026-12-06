package com.code2hack.eyeprojector.directhost

import com.code2hack.eyeprojector.directhost.camera.*
import com.code2hack.eyeprojector.protocol.*
import org.junit.Assert.*
import org.junit.Test
import java.io.*
import java.util.concurrent.*
import java.util.concurrent.atomic.*
import javax.net.ssl.SSLSocket

/** Constructs the actual Session without running its Android stock-capture setup. */
private class CameraBridgeOriginal(peers: PhoneCameraTestPeers, ownerEpoch: String, resumable: Boolean = false,
    attachmentAttempt: Long = 1) : AutoCloseable {
    private val type = Class.forName("com.code2hack.eyeprojector.directhost.Session")
    private val timer = Executors.newSingleThreadScheduledExecutor()
    private val client: SSLSocket
    val session: Any
    init {
        val accepting = Executors.newSingleThreadExecutor()
        try {
            val server = accepting.submit(Callable { peers.accept() })
            client = Tls.connect(peers.receiver)
            val peer = server.get(3, TimeUnit.SECONDS)
            session = type.declaredConstructors.single().apply { isAccessible = true }.newInstance(
                peer, DataInputStream(peer.inputStream), peers.phone, File(peers.phone, "unused.jar"), timer, ownerEpoch,
                if (resumable) ProjectionContext(ownerEpoch, "workspace") else null,
                if (resumable) StreamAttachmentRequest(ownerEpoch, ReceiverIncarnation("receiver", 1), attachmentAttempt) else null,
                {} as () -> Unit, { _: Any -> })
        } finally { accepting.shutdownNow() }
    }
    fun field(name: String): Any? = type.getDeclaredField(name).apply { isAccessible = true }.get(session)
    fun setField(name: String, value: Any) = type.getDeclaredField(name).apply { isAccessible = true }.set(session, value)
    val input get() = field("inputControls") as PhoneTouchDispatcher
    fun retentionFailed() = type.getDeclaredMethod("terminalAttachment").apply { isAccessible = true }.invoke(session) as Boolean
    fun readyToTransfer() = type.getDeclaredMethod("readyForAttachment").apply { isAccessible = true }.invoke(session) as Boolean
    fun transferDisplay(to: CameraBridgeOriginal) =
        type.getDeclaredMethod("transferDisplayTo", type).apply { isAccessible = true }.invoke(session, to.session)
    fun presentationBinding(): IPhoneInputSession {
        lateinit var binding: IPhoneInputSession
        val mode = object : IPhoneModeOwner.Stub() {
            override fun onSession(ownerEpoch: String, projectionToken: String, session: IPhoneInputSession) {
                binding = session
            }
            override fun decide(owner: String, token: String, packageName: String?, operation: Int, x: Double, y: Double): ByteArray? = null
        }
        type.getDeclaredMethod("installModeOwner", IPhoneModeOwner::class.java).apply { isAccessible = true }.invoke(session, mode)
        return binding
    }
    fun sendWelcome() {
        type.getDeclaredMethod("sendWelcome").apply { isAccessible = true }.invoke(session)
        Wire.readWelcome(DataInputStream(client.inputStream))
    }
    fun detach() {
        type.getDeclaredMethod("close", SessionStopReason::class.java).apply { isAccessible = true }
            .invoke(session, SessionStopReason.CONTROL_IO)
        type.getDeclaredMethod("finishAttachment").apply { isAccessible = true }.invoke(session)
    }
    override fun close() {
        type.getDeclaredMethod("close", SessionStopReason::class.java).apply { isAccessible = true }.invoke(session, SessionStopReason.OWNER_CLOSE)
        client.close(); timer.shutdownNow()
        assertTrue((field("nativeSetup") as ExecutorService).awaitTermination(3, TimeUnit.SECONDS))
    }
}

/** Actual Bridge.serve/Session ownership; only stock Android display/process resources are modeled. */
class CameraBridgeDispatchTest {
    class CapturePosition(val x: Int, val y: Int, val width: Int, val height: Int)
    class CaptureMapper { fun map(point: CapturePosition) = point }
    private val size = Geometry(480, 640)
    private fun contact(phase: Touch.Phase) = Touch(phase, 1, Tap(20, 40, size))

    @Test fun presentationBindingMatchesOnlyItsWelcomedOriginalAttachment() {
        PhoneCameraTestPeers().use { peers ->
            CameraBridgeOriginal(peers, "bridge-owner", resumable = true).use { first ->
                val old = first.presentationBinding()
                assertFalse(old.acceptsPresentation("receiver", 1, true, 1))
                first.sendWelcome()
                assertTrue(old.acceptsPresentation("receiver", 1, true, 1))
                first.detach()
                assertFalse(old.acceptsPresentation("receiver", 1, true, 1))
                CameraBridgeOriginal(peers, "bridge-owner", resumable = true, attachmentAttempt = 2).use { next ->
                    val replacement = next.presentationBinding()
                    assertFalse(replacement.acceptsPresentation("receiver", 1, true, 2))
                    next.sendWelcome()
                    assertFalse(replacement.acceptsPresentation("receiver", 1, true, 1))
                    assertFalse(replacement.acceptsPresentation("receiver", 1, false, 2))
                    assertFalse(replacement.acceptsPresentation("receiver", 2, true, 2))
                    assertFalse(replacement.acceptsPresentation("different-receiver", 1, true, 2))
                    assertTrue(replacement.acceptsPresentation("receiver", 1, true, 2))
                }
            }
        }
    }

    @Test fun managedHeldContactCancelsBeforeReplacementAndRejectsLateOriginalInput() {
        verifyHeldContactReplacement(legacy = false)
    }

    @Test fun legacyHeldContactCancelsBeforeReplacementAndRejectsLateOriginalInput() {
        verifyHeldContactReplacement(legacy = true)
    }

    private fun verifyHeldContactReplacement(legacy: Boolean) {
        PhoneCameraTestPeers().use { peers ->
            CameraBridgeOriginal(peers, "bridge-owner", resumable = true).use { original ->
                val events = CopyOnWriteArrayList<String>()
                val legacyDisplay = if (legacy) {
                    val loader = object : ClassLoader() {
                        override fun loadClass(name: String): Class<*> =
                            if (name == "com.genymobile.scrcpy.model.Position") CapturePosition::class.java else super.loadClass(name)
                    }
                    val capture = LegacyProjectionDisplay::class.java.getDeclaredConstructor(ClassLoader::class.java)
                        .apply { isAccessible = true }.newInstance(loader)
                    LegacyProjectionDisplay::class.java.getDeclaredField("mapper").apply { isAccessible = true }
                        .set(capture, CaptureMapper())
                    LegacyProjectionDisplay::class.java.getDeclaredField("targetGeometry").apply { isAccessible = true }
                        .set(capture, size)
                    original.setField("legacyDisplay", capture)
                    // This is the original stock child's normal EOF/exit observation.
                    original.setField("server", object : Process() {
                        override fun getOutputStream(): OutputStream = ByteArrayOutputStream()
                        override fun getInputStream(): InputStream = ByteArrayInputStream(byteArrayOf())
                        override fun getErrorStream(): InputStream = ByteArrayInputStream(byteArrayOf())
                        override fun waitFor(): Int = 0
                        override fun waitFor(timeout: Long, unit: TimeUnit): Boolean = true
                        override fun exitValue(): Int = 0
                        override fun destroy() = error("Expected graceful EOF")
                    })
                    capture
                } else null
                val originalTarget = legacyDisplay?.input { events.add("old:" + it[1]) }
                    ?: motionTarget { events.add("old:" + it.phase.action); true }
                original.input.bindMotionTarget(originalTarget)
                original.input.geometry(size)
                assertTrue(original.input.touch(contact(Touch.Phase.DOWN)))
                val lateTimer = Runnable { assertFalse(original.input.touch(contact(Touch.Phase.MOVE))) }
                original.detach()
                assertFalse(original.retentionFailed())
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
                while (!original.readyToTransfer() && System.nanoTime() < deadline) Thread.yield()
                assertTrue(original.readyToTransfer())
                assertEquals(listOf("old:0", "old:3"), events)
                CameraBridgeOriginal(peers, "bridge-owner", resumable = true).use { successor ->
                    original.transferDisplay(successor)
                    if (legacyDisplay != null) assertSame(legacyDisplay, successor.field("legacyDisplay"))
                    successor.input.bindMotionTarget(motionTarget { events.add("new:" + it.phase.action); true })
                    successor.input.geometry(size)
                    assertTrue(successor.input.touch(contact(Touch.Phase.DOWN)))
                    lateTimer.run()
                    assertFalse(original.input.touch(contact(Touch.Phase.UP)))
                    assertTrue(successor.input.touch(contact(Touch.Phase.UP)))
                    assertEquals(listOf("old:0", "old:3", "new:0", "new:1"), events)
                }
            }
        }
    }

    @Test fun rejectedOriginalTerminalMakesWorkspaceIneligibleForTransfer() {
        PhoneCameraTestPeers().use { peers -> CameraBridgeOriginal(peers, "bridge-owner", resumable = true).use { original ->
            original.input.bindMotionTarget(motionTarget { it.phase != Touch.Phase.CANCEL })
            original.input.geometry(size)
            assertTrue(original.input.touch(contact(Touch.Phase.DOWN)))
            original.detach()
            assertTrue(original.retentionFailed())
            assertFalse(original.readyToTransfer())
        } }
    }

    private fun motionTarget(touch: (Touch) -> Boolean) = object : PhoneTouchDispatcher.MotionTarget {
        override fun geometry(next: Geometry) {}
        override fun touch(event: Touch) = touch.invoke(event)
        override fun tap(event: Tap) = error("No tap expected")
        override fun scroll(event: Scroll) = error("No scroll expected")
    }

    @Test fun attachedStopKeepsItsInputReceiptAndDetachedStopReleasesTheWorkspace() {
        PhoneCameraTestPeers().use { peers -> CameraBridgeOriginal(peers, "bridge-owner", resumable = true).use { fixture ->
            val statuses = CopyOnWriteArrayList<String>()
            val bridge = Bridge(peers.phone, File(peers.phone, "unused.jar"), listener = peers.listener,
                reportStatus = statuses::add, ownerEpoch = "bridge-owner")
            @Suppress("UNCHECKED_CAST")
            val active = bridge.javaClass.getDeclaredField("active").apply { isAccessible = true }.get(bridge) as AtomicReference<Any?>
            val admission = bridge.javaClass.getDeclaredField("admission").apply { isAccessible = true }.get(bridge)
            active.set(fixture.session)
            val usability = fixture.field("receiverUsability") as SessionUsability
            val initial = ReceiverUsability("bridge-owner", ReceiverIncarnation("receiver", 1), 1, 1, ReceiverUsabilityMode.PROJECTED)
            assertTrue(usability.publish(initial))
            val result = CompletableFuture<Boolean>()
            val worker = Thread { result.complete(bridge.stopFromUser()) }
            try {
                synchronized(admission) {
                    worker.start()
                    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
                    while (worker.state != Thread.State.BLOCKED && !result.isDone && System.nanoTime() < deadline) Thread.yield()
                    assertEquals(Thread.State.BLOCKED, worker.state)
                    assertTrue(usability.publish(initial.copy(revision = 2, inputRevision = 2)))
                }
                assertFalse(result.get(2, TimeUnit.SECONDS))
                assertTrue(bridge.recognizeUserInput())
                assertFalse(statuses.contains("HOST_STOPPING"))
                fixture.detach()
                assertFalse(bridge.recognizeUserInput())
                assertTrue(bridge.stopFromUser())
                assertTrue(statuses.contains("HOST_STOPPED"))
            } finally { bridge.close(); worker.join(2000) }
        } }
    }

    @Test fun noOriginalSessionRejectsCameraWithoutWaitingForHello() {
        PhoneCameraTestPeers().use { peers ->
            val timer = Executors.newSingleThreadScheduledExecutor()
            val bridge = Bridge(peers.phone, File(peers.phone, "unused.jar"), timer, peers.listener, {})
            val serve = bridge.javaClass.getDeclaredMethod("serve", SSLSocket::class.java).apply { isAccessible = true }
            val executor = Executors.newSingleThreadExecutor()
            try {
                val accepted = executor.submit { serve.invoke(bridge, peers.listener.accept() as SSLSocket) }
                Tls.connect(peers.receiver).use { socket ->
                    Wire.writeRequest(DataOutputStream(socket.outputStream), Wire.CAMERA)
                    assertEquals(-1, socket.inputStream.read()) // No hello, scrcpy welcome or projection dispatch.
                }
                accepted.get(2, TimeUnit.SECONDS)
            } finally { bridge.close(); executor.shutdownNow(); timer.shutdownNow() }
        }
    }
    @Test fun stalledCameraHellosLeaveActualSecondGenericWorkerAvailableForStop() {
        PhoneCameraTestPeers().use { peers -> CameraBridgeOriginal(peers, "bridge-owner").use { fixture ->
            val statuses = CopyOnWriteArrayList<String>()
            val timer = Executors.newSingleThreadScheduledExecutor()
            val bridge = Bridge(peers.phone, File(peers.phone, "unused.jar"), timer, peers.listener, statuses::add, "bridge-owner")
            val active = bridge.javaClass.getDeclaredField("active").apply { isAccessible = true }.get(bridge) as AtomicReference<Any?>
            active.set(fixture.session)
            val workers = bridge.javaClass.getDeclaredField("workers").apply { isAccessible = true }.get(bridge) as ThreadPoolExecutor
            assertEquals(2, workers.maximumPoolSize)
            val serve = bridge.javaClass.getDeclaredMethod("serve", SSLSocket::class.java).apply { isAccessible = true }
            val heldProjection = CountDownLatch(1); val projectionEntered = CountDownLatch(1)
            workers.execute { projectionEntered.countDown(); try { heldProjection.await() } catch (_: InterruptedException) {} }
            assertTrue(projectionEntered.await(2, TimeUnit.SECONDS))
            val acceptor = Executors.newSingleThreadExecutor()
            val clients = ArrayList<SSLSocket>()
            fun accepted(): Future<*> = acceptor.submit {
                val socket = peers.listener.accept() as SSLSocket
                workers.execute { serve.invoke(bridge, socket) }
            }
            try {
                repeat(3) {
                    val acceptance = accepted()
                    val client = Tls.connect(peers.receiver); clients.add(client)
                    Wire.writeRequest(DataOutputStream(client.outputStream), Wire.CAMERA) // Deliberately no hello.
                    acceptance.get(2, TimeUnit.SECONDS)
                    workers.submit {}.get(2, TimeUnit.SECONDS) // Actual serve has relinquished generic lane.
                }
                val camera = fixture.field("cameraRoles") as PhoneCameraMediaRole
                assertEquals(3, camera.snapshot().size)
                // A real bound test consumer and one attached role now stall in the actual media read.
                val delivered = CopyOnWriteArrayList<Any>()
                val consumer = object : PhoneCameraMediaConsumer {
                    override fun description(original: PublishedCameraUse, role: PendingCameraRole, stream: CameraStreamRef, value: CameraStreamDescription) { delivered.add(value) }
                    override fun accessUnit(original: PublishedCameraUse, role: PendingCameraRole, stream: CameraStreamRef, value: CameraAccessUnit) { delivered.add(value) }
                    override fun remoteEnd(original: PublishedCameraUse, role: PendingCameraRole, value: CameraMediaEnd) { delivered.add(value) }
                    override fun roleEnded(original: PublishedCameraUse, role: PendingCameraRole, reason: CameraEndReason) {}
                    override fun requestRetire(original: PublishedCameraUse, reason: CameraEndReason) { delivered.add(reason) }
                }
                val use = camera.publishConfigured(object : OriginalPhoneDemandGroup {}, CameraStreamRequest(640, 480, 35, "video/avc"), consumer)
                val cameraAcceptance = accepted()
                val attached = Tls.connect(peers.receiver); clients.add(attached)
                Wire.writeRequest(DataOutputStream(attached.outputStream), Wire.CAMERA)
                CameraFeed.writeHello(DataOutputStream(attached.outputStream), use.ref)
                assertEquals(CameraAttachDisposition.ATTACHED_TO_CAPTURED_USE, CameraFeed.readWelcome(DataInputStream(attached.inputStream), use.ref))
                cameraAcceptance.get(2, TimeUnit.SECONDS)
                workers.submit {}.get(2, TimeUnit.SECONDS)
                assertEquals(4, camera.snapshot().size)
                assertTrue((fixture.field("running") as AtomicBoolean).get())
                val acceptance = accepted()
                Tls.connect(peers.receiver).use { Wire.writeRequest(DataOutputStream(it.outputStream), Wire.STOP_HOST) }
                acceptance.get(2, TimeUnit.SECONDS)
                assertTrue(workers.awaitTermination(3, TimeUnit.SECONDS))
                assertTrue(statuses.contains("HOST_STOPPING")); assertTrue(statuses.contains("HOST_STOPPED"))
                assertFalse((fixture.field("running") as AtomicBoolean).get())
                val complete = CountDownLatch(4)
                val rolesField = camera.javaClass.getDeclaredField("roles").apply { isAccessible = true }
                @Suppress("UNCHECKED_CAST") val roles = (rolesField.get(camera) as List<PendingCameraRole>).toList()
                roles.forEach { it.closeAsync(Executor { action -> action.run() }) { snapshot ->
                    assertTrue(snapshot.readerReturned); assertTrue(snapshot.readerJoined); complete.countDown()
                } }
                assertTrue(complete.await(3, TimeUnit.SECONDS))
            } finally {
                clients.forEach { runCatching { it.close() } }; heldProjection.countDown()
                bridge.close(); acceptor.shutdownNow(); timer.shutdownNow()
            }
        } }
    }
    @Test fun cameraEofAndUnknownUseNeverCloseActualProjectionSession() {
        PhoneCameraTestPeers().use { peers -> CameraBridgeOriginal(peers, "bridge-owner").use { fixture ->
            val timer = Executors.newSingleThreadScheduledExecutor()
            val bridge = Bridge(peers.phone, File(peers.phone, "unused.jar"), timer, peers.listener, {}, "bridge-owner")
            @Suppress("UNCHECKED_CAST") val active = bridge.javaClass.getDeclaredField("active").apply { isAccessible = true }.get(bridge) as AtomicReference<Any?>
            active.set(fixture.session)
            val serve = bridge.javaClass.getDeclaredMethod("serve", SSLSocket::class.java).apply { isAccessible = true }
            val executor = Executors.newSingleThreadExecutor()
            try {
                val future = executor.submit { serve.invoke(bridge, peers.listener.accept() as SSLSocket) }
                Tls.connect(peers.receiver).use { socket ->
                    val use = CameraUseRef("bridge-owner", "unpublished", 0)
                    Wire.writeRequest(DataOutputStream(socket.outputStream), Wire.CAMERA); CameraFeed.writeHello(DataOutputStream(socket.outputStream), use)
                    assertEquals(CameraAttachDisposition.UNKNOWN_ORIGINAL_USE, CameraFeed.readWelcome(DataInputStream(socket.inputStream), use))
                }
                future.get(2, TimeUnit.SECONDS)
                assertTrue((fixture.field("running") as AtomicBoolean).get()); assertSame(fixture.session, active.get())
            } finally { bridge.close(); executor.shutdownNow(); timer.shutdownNow() }
        } }
    }
}
