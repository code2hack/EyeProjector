package com.code2hack.eyeprojector.directrg

import android.media.MediaCodec
import android.net.Network
import android.opengl.EGL14
import android.os.SystemClock
import android.view.Surface
import com.code2hack.eyeprojector.directrg.VideoStreamTimeoutTest.Peer
import com.code2hack.eyeprojector.protocol.*
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.IOException
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Real owner, control reconciliation, media framing and decoder on modeled network/Android boundaries. */
class PairedMediaRecoveryTest {
    @get:Rule val temporary = TemporaryFolder()
    private val tick = TimeUnit.SECONDS.toNanos(1)

    @Test fun wifiCallbackReportsEachReplacementOnceInEitherOrder() {
        val changes = mutableListOf<Boolean>()
        val callback = WifiRouteCallback { changes.add(it) }
        val old = Network(1)
        val next = Network(2)
        val spare = Network(3)
        callback.onAvailable(old)
        callback.onAvailable(Network(1))
        callback.onAvailable(spare)
        callback.onLost(spare)
        callback.onLost(spare)
        callback.onAvailable(next)
        assertEquals(listOf(false), changes)
        callback.onLost(old)
        callback.onLost(old)
        callback.onAvailable(next)
        assertEquals(listOf(false, true), changes)
        callback.onLost(next)
        assertEquals(listOf(false, true), changes)
        callback.onAvailable(spare)
        callback.onAvailable(spare)
        assertEquals(listOf(false, true, true), changes)
    }

    @Test fun scheduledHeartbeatRecoversBlackholedMediaAfterWifiReturnsWhileSleeping() {
        Fixture().use { f ->
            val callback = WifiRouteCallback(f.owner::networkRestored)
            val old = Network(1)
            callback.onAvailable(old)
            val first = f.attachment(1)
            val original = f.owner.session!!
            f.await("initial heartbeat") { first.frames().any { it.channel == Wire.PING } }
            f.replyToProbe(first, original, 1)
            f.sleep()
            f.await("original sleep reported") { !f.power(first).interactive }
            f.online = false
            callback.onLost(old)
            f.await("paired transport failed") { f.unavailable.get() > 0 }
            f.online = true
            callback.onAvailable(Network(2))
            // The original socket accepts every write indefinitely. Only the replacement responds.
            val next = f.attachment(2)
            assertEquals(first.attachment().copy(attempt = 2), next.attachment())
            assertTrue(first.isClosed)
            assertFalse(f.power(next).interactive)
            assertEquals(1, f.wakes.get())
            assertEquals(2, f.peers.size)
        }
    }

    @Test fun nativeWakeRechecksRetainedMediaAndIgnoresPongsFromBeforeSuspend() {
        Fixture().use { f ->
            val first = f.attachment(1)
            val original = f.owner.session!!
            f.quietTimer(original, first)
            val size = Geometry(480, 640)
            f.video(first, size, f.power(first).revision)
            f.await("decoded before sleep") { original.projectedVideoReady() }
            f.sleep()
            val before = SystemClock.elapsedRealtimeNanos()
            original.heartbeat(elapsedNs = before)
            val oldPing = first.frames().last { it.channel == Wire.PING }.stamp
            f.online = false
            f.await("paired STATUS failed") { f.unavailable.get() > 0 }

            f.awake = true
            f.online = true
            f.owner.powerChanged(true)
            val resumed = before + 30 * tick
            original.heartbeat(elapsedNs = resumed)
            original.receive(Frame(Wire.PONG, oldPing))
            original.heartbeat(elapsedNs = resumed + tick)
            assertTrue(original.transportActive())
            // A second timer gap must not start another ten-probe sequence.
            original.heartbeat(elapsedNs = resumed + 5 * tick)
            assertFalse(original.transportActive())
            val replacement = f.attachment(2)
            assertTrue(first.isClosed)
            assertEquals(first.attachment().copy(attempt = 2), replacement.attachment())
            assertFalse(original.navigate(Navigation.HOME))
            assertEquals(1, f.wakes.get())
            f.installCodec()
            f.video(replacement, size, f.power(replacement).revision)
            f.await("fresh frame on the same workspace") { f.owner.session?.projectedVideoReady() == true }
            assertEquals(2, f.peers.size)
        }
    }

    @Test fun nativeWakeInterruptsStatusThatSpannedSuspendBeforeMediaTimesOut() {
        Fixture().use { f ->
            val first = f.attachment(1)
            val original = f.owner.session!!
            f.quietTimer(original, first)
            f.replyToProbe(first, original, 1)
            val opened = CountDownLatch(1)
            val interrupted = CountDownLatch(1)
            f.blockStatus.set { register ->
                register(object : Socket() { override fun close() { interrupted.countDown() } })
                opened.countDown()
                check(interrupted.await(3, TimeUnit.SECONDS))
                SessionState("old", SessionPhase.INACTIVE)
            }
            f.sleep()
            assertTrue(opened.await(3, TimeUnit.SECONDS))
            val now = SystemClock.elapsedRealtimeNanos()
            val oldReplies = f.statusReplies.get()
            try {
                SystemClock.elapsedNs = now + 30 * tick
                f.awake = true
                f.owner.powerChanged(true)
                assertTrue(interrupted.await(1, TimeUnit.SECONDS))
                f.await("new authenticated STATUS") { f.statusReplies.get() > oldReplies }
                assertSame(original, f.owner.session)
                assertTrue(original.transportActive())
            } finally { SystemClock.elapsedNs = null }
        }
    }

    @Test fun sleepingAndStaticMediaThatAnswersAfterReturnKeepsTheOriginalSocket() {
        Fixture().use { f ->
            val callback = WifiRouteCallback(f.owner::networkRestored)
            val old = Network(1)
            callback.onAvailable(old)
            val peer = f.attachment(1)
            val original = f.owner.session!!
            f.quietTimer(original, peer)
            f.replyToProbe(peer, original, 1)
            f.sleep()
            callback.onAvailable(Network(2))
            callback.onLost(old)
            val now = SystemClock.elapsedRealtimeNanos() + 30 * tick
            original.heartbeat(elapsedNs = now)
            original.heartbeat(elapsedNs = now + tick)
            f.replyToProbe(peer, original, 2)
            assertFalse(f.power(peer).interactive)
            assertEquals(1, f.wakes.get())
            f.awake = true
            f.owner.powerChanged(true)
            f.owner.powerChanged(true)
            original.heartbeat(elapsedNs = now + 2 * tick)
            f.replyToProbe(peer, original, 3)
            f.video(peer, Geometry(480, 640), f.power(peer).revision)
            f.await("fresh frame on original socket") { original.projectedVideoReady() }
            repeat(3) { i ->
                original.heartbeat(elapsedNs = now + (i + 3) * tick)
                f.replyToProbe(peer, original, (i + 4).toLong())
            }
            assertSame(original, f.owner.session)
            assertEquals(1, f.peers.size)
            assertEquals(1, f.wakes.get())
        }
    }

    @Test fun overlappingWifiHandoverReobservesEvenWithOldStatusBlockedAndNoNativeWake() {
        Fixture().use { f ->
            val callback = WifiRouteCallback(f.owner::networkRestored)
            val old = Network(1)
            callback.onAvailable(old)
            val first = f.attachment(1)
            val original = f.owner.session!!
            f.quietTimer(original, first)
            f.replyToProbe(first, original, 1)
            f.sleep()
            val entered = CountDownLatch(1)
            val interrupted = CountDownLatch(1)
            f.blockStatus.set { opened ->
                opened(object : Socket() { override fun close() { interrupted.countDown() } })
                entered.countDown()
                check(interrupted.await(3, TimeUnit.SECONDS))
                // This reply belongs to the old route, including an obsolete wake request.
                SessionState("obsolete", SessionPhase.STREAMING,
                    activation = ActivationReply(ActivationDirective("obsolete-H", true, 9, "obsolete")))
            }
            assertTrue(entered.await(3, TimeUnit.SECONDS))
            // Keep the heartbeat continuous so only the Wi-Fi callback can start the short check.
            val now = SystemClock.elapsedRealtimeNanos()
            original.heartbeat(elapsedNs = now)
            f.replyToProbe(first, original, 2)
            callback.onAvailable(Network(2))
            callback.onLost(old)
            assertTrue(interrupted.await(1, TimeUnit.SECONDS))
            original.heartbeat(elapsedNs = now + tick)
            original.heartbeat(elapsedNs = now + 2 * tick)
            original.heartbeat(elapsedNs = now + 3 * tick)
            val next = f.attachment(2)
            assertEquals(first.attachment().copy(attempt = 2), next.attachment())
            assertFalse(f.power(next).interactive)
            assertEquals("H", f.store.directive?.activationId)
            assertEquals(1, f.wakes.get())
            assertEquals(2, f.peers.size)
            f.wakeRevision = 2
            f.await("new authenticated pending Lock/Wake observed") { f.wakes.get() == 2 }
        }
    }

    @Test fun stopDuringRecoverySuppressesLateStatusAndNetworkReturn() {
        Fixture().use { f ->
            val first = f.attachment(1)
            val original = f.owner.session!!
            f.quietTimer(original, first)
            f.replyToProbe(first, original, 1)
            f.sleep()
            f.online = false
            f.owner.networkRestored(routeChanged = true)
            val now = SystemClock.elapsedRealtimeNanos()
            repeat(3) { original.heartbeat(elapsedNs = now + it * tick) }
            f.await("stalled session retired") { f.owner.session == null }
            f.owner.disconnect(scope = f.scope, activationId = "H")
            f.online = true
            f.owner.networkRestored(routeChanged = true)
            f.await("offline Stop reconciled") { "H" !in f.store.state.pendingCancel }
            f.await("peer offered a new epoch") {
                f.epoch = "after-stop"
                f.owner.snapshot().peer?.epoch == "after-stop"
            }
            assertNull(f.owner.session)
            assertEquals(1, f.peers.size)
            assertEquals(1, f.wakes.get())
            assertTrue(first.isClosed)
        }
    }

    @Test fun delayedConnectCannotSendAnAttachmentAfterItsRouteWasReplaced() {
        val opening = CountDownLatch(1)
        val release = CountDownLatch(1)
        Fixture(initialConnect = {
            opening.countDown()
            check(release.await(5, TimeUnit.SECONDS))
        }).use { f ->
            try {
                f.await("old media connect started") { opening.count == 0L }
                val old = f.owner.session!!
                f.owner.networkRestored(routeChanged = true)
                val replacement = f.attachment(2)
                assertFalse(old.transportActive())
                assertEquals(2L, replacement.attachment().attempt)
                assertEquals("retained", replacement.attachment().ownerEpoch)
                assertTrue(f.power(replacement).interactive)
                release.countDown()
                f.await("late socket closed") { f.peers.first().isClosed }
                assertTrue(runCatching { f.peers.first().request() }.isFailure)
                assertEquals(2, f.peers.size)
                assertEquals(1, f.wakes.get())
            } finally { release.countDown() }
        }
    }

    @Test fun unansweredStartupRetainsTenProbesEvenAfterScreenOn() {
        Fixture().use { f ->
            val peer = f.attachment(1)
            val source = f.owner.session!!
            f.quietTimer(source, peer)
            f.sleep()
            f.awake = true
            f.owner.powerChanged(true)
            val now = SystemClock.elapsedRealtimeNanos() + 10 * tick
            repeat(10) { source.heartbeat(elapsedNs = now + it * tick) }
            assertTrue(source.transportActive())
            source.heartbeat(elapsedNs = now + 10 * tick)
            assertFalse(source.transportActive())
        }
    }

    @Test fun mediaOperationFollowsNegotiatedSupportForEachCurrentPeer() {
        Fixture(initialSupport = false, initialPhase = SessionPhase.AVAILABLE).use { f ->
            val view = RetainedReceiverSessionTest.View()
            f.owner.attach(view, Surface())
            f.owner.presentation(view, true, true)
            val legacy = f.media(1, Wire.STREAM)
            assertNotNull(f.owner.snapshot().peer?.activation?.directive)
            assertTrue(f.power(legacy).interactive)
            assertNull(f.sentPresentation("retained", ReceiverUsabilityMode.LOCAL_PANEL).attachmentAttempt)

            f.supportsStreamAttachment = true
            f.phase = SessionPhase.STREAMING
            f.epoch = "matched-phone"
            val matched = f.attachment(2)
            assertEquals("matched-phone", matched.attachment().ownerEpoch)
            assertEquals(1L, matched.attachment().attempt)
            assertTrue(f.power(matched).interactive)

            f.supportsStreamAttachment = false
            f.phase = SessionPhase.AVAILABLE
            f.epoch = "other-legacy-phone"
            assertTrue(f.power(f.media(3, Wire.STREAM)).interactive)
            assertEquals("other-legacy-phone", f.owner.snapshot().epoch)
            assertNull(f.sentPresentation("other-legacy-phone", ReceiverUsabilityMode.LOCAL_PANEL).attachmentAttempt)
        }
    }

    @Test fun presentationSampledOnOriginalRemainsBoundToItAfterFreshSameWorkspaceAttachment() {
        Fixture().use { f ->
            val view = RetainedReceiverSessionTest.View()
            f.owner.attach(view, Surface())
            f.owner.presentation(view, true, false)
            val original = f.attachment(1)
            f.video(original, Geometry(480, 640), f.power(original).revision)
            // Hold the report from the sent control request until S2 is current.
            val delayedS1 = f.sentPresentation("retained", ReceiverUsabilityMode.PROJECTED)
            val s1 = original.attachment()

            f.frame(original, Frame(Wire.END))
            val replacement = f.attachment(2)
            val s2 = replacement.attachment()
            assertTrue(original.isClosed)
            assertTrue(f.power(replacement).interactive)
            assertFalse("S2 has yet to present", f.store.presentation?.presented == true)
            assertEquals(s1.ownerEpoch, delayedS1.ownerEpoch)
            assertEquals(s1.incarnation, delayedS1.incarnation)
            assertEquals(s1.attempt, delayedS1.attachmentAttempt)

            f.owner.presentation(view, true, true)
            val freshS2 = f.sentPresentation("retained", ReceiverUsabilityMode.LOCAL_PANEL)

            assertEquals(s1.ownerEpoch, freshS2.ownerEpoch)
            assertEquals(delayedS1.activationId, freshS2.activationId)
            assertEquals(delayedS1.wakeRevision, freshS2.wakeRevision)
            assertEquals(s2.incarnation, freshS2.incarnation)
            assertEquals(s2.attempt, freshS2.attachmentAttempt)
            assertTrue(freshS2.revision > delayedS1.revision)
            assertNull("A real local panel is ready before replacement video", f.owner.session?.geometry)
        }
    }

    @Test fun brokenMediaRejoinsStaleStreamingWhileAsleepAfterADeclinedAttempt() {
        Fixture().use { f ->
            val first = f.attachment(1)
            val original = f.owner.session!!
            f.quietTimer(original, first)
            f.video(first, Geometry(480, 640), f.power(first).revision)
            f.await("original decoded") { original.projectedVideoReady() }
            original.heartbeat(nowNs = System.nanoTime() + TimeUnit.MINUTES.toNanos(1))
            f.replyToProbe(first, original, 1)
            assertTrue(original.transportActive())
            f.sleep()
            f.online = false
            f.await("control unavailable during the same outage") { f.unavailable.get() > 0 }

            // The input arrives before the media failure, but remains queued until the old socket is gone.
            original.receive(Frame(Wire.RECEIVER_INPUT, payload = ReceiverInput(ReceiverInputKind.PANEL, 7).bytes()))
            f.stopAnswering(original)
            f.await("original released") { f.owner.session == null }
            assertTrue(first.isClosed)
            assertEquals(0, f.inputs.get())
            assertTrue(f.owner.snapshot().requested)
            assertFalse(f.commands.any { it.operation == SessionControl.Operation.FAILED })
            assertEquals(1, f.peers.size)

            f.refuseNext = true
            f.online = true
            val declined = f.attachment(2)
            val replacement = f.attachment(3)
            assertTrue(declined.isClosed)
            val requests = listOf(first, declined, replacement).map { it.attachment() }
            assertEquals(listOf("retained", "retained", "retained"), requests.map { it.ownerEpoch })
            assertEquals(listOf(1L, 2L, 3L), requests.map { it.attempt })
            assertEquals(1, requests.map { it.incarnation }.distinct().size)
            assertFalse(f.power(replacement).interactive)
            val next = f.owner.session!!
            assertNotSame(original, next)
            assertNull(next.geometry)
            assertFalse(original.navigate(Navigation.HOME))
            assertEquals("The same demand must stay asleep across reattachment", 1, f.wakes.get())
            f.frame(replacement, Frame(Wire.RECEIVER_WAKE, payload =
                StreamWake.encode(ActivationDirective("H", true, 2, "retained"))))
            f.await("a genuine new Lock/Wake revision still requests wake") { f.wakes.get() == 2 }

            f.installCodec()
            val configs = f.configs.get()
            f.awake = true
            f.owner.powerChanged(true)
            f.await("new power revision sent") { f.power(replacement).interactive }
            val size = Geometry(640, 480)
            f.video(replacement, size, f.power(replacement).revision)
            f.await("fresh geometry, config and keyframe decoded") {
                next.geometry == size && next.projectedVideoReady() && f.configs.get() == configs + 1
            }
            assertSame(next, f.owner.session)
            assertEquals(3, f.peers.size)
            assertFalse(f.commands.any { it.operation == SessionControl.Operation.FAILED })
        }
    }

    @Test fun phoneProcessRebaseStaysAsleepUntilFreshWake() {
        Fixture().use { f ->
            val old = f.attachment(1)
            f.sleep()
            val rebase = WakeRevision.nextBase(f.wakeRevision)
            f.wakeRevision = rebase
            f.await("rebased demand received") { f.owner.snapshot().peer?.activation?.directive?.wakeRevision == rebase }
            assertEquals(1, f.wakes.get())
            old.close()
            f.await("old media released") { f.owner.session == null }
            val replacement = f.attachment(2)
            assertFalse(f.power(replacement).interactive)
            assertEquals(1, f.wakes.get())
            f.wakeRevision = rebase + 1
            f.await("explicit wake after clean rebase") { f.wakes.get() == 2 }
        }
    }

    @Test fun cleanEndWaitsForAuthoritativeFreshOwnerAndDoesNotWakeSameDemand() {
        Fixture().use { f ->
            val old = f.attachment(1)
            f.sleep()
            f.frame(old, Frame(Wire.END))
            f.await("clean end released old transport") { f.owner.session == null && old.isClosed }
            f.phase = SessionPhase.STOPPING
            f.await("peer is stopping") { f.owner.snapshot().peer?.phase == SessionPhase.STOPPING }
            assertTrue(f.owner.snapshot().requested)
            assertEquals(1, f.peers.size)

            f.epoch = "fresh"
            f.phase = SessionPhase.AVAILABLE
            val replacement = f.attachment(2)
            assertEquals("fresh", replacement.attachment().ownerEpoch)
            assertEquals(2L, replacement.attachment().attempt)
            assertFalse(f.power(replacement).interactive)
            assertEquals(1, f.wakes.get())
            assertFalse(f.commands.any { it.operation == SessionControl.Operation.FAILED })
        }
    }

    @Test fun offlineStopPersistsOriginalCancellationAndFencesRestoredStaleStatus() {
        Fixture().use { f ->
            val old = f.attachment(1)
            f.online = false
            old.close()
            f.await("unclean socket loss released original media") { f.owner.session == null }
            val settled = AtomicInteger()
            f.owner.disconnect(scope = f.scope, activationId = "H", complete = { settled.incrementAndGet() })
            val restored = ReceiverActivationStore(f.journal)
            assertTrue(restored.state.triggers.getValue(f.scope.trigger).canceled)
            assertTrue("H" in restored.state.pendingCancel)
            assertNull(restored.intent())

            // The Phone still advertises the old desire, even after transport delivery is restored.
            f.online = true
            f.await("durable cancellation reconciled") { settled.get() == 1 }
            val observed = f.statusReplies.get()
            f.await("stale status returned after Stop") { f.statusReplies.get() > observed }
            f.epoch = "fresh-with-old-desire"
            f.await("a new workspace for the canceled activation was rejected") {
                f.owner.snapshot().peer?.epoch == "fresh-with-old-desire"
            }
            assertNull(f.owner.session)
            assertFalse(f.owner.snapshot().requested)
            assertEquals(1, f.peers.size)
            assertTrue(f.commands.any { it.cancelActivation?.activationId == "H" })
        }
    }

    @Test fun delayedTimerAndRepliesKeepSleepingMediaAlive() {
        Fixture().use { f ->
            val peer = f.attachment(1)
            val source = f.owner.session!!
            f.quietTimer(source, peer)
            val tick = 1_000_000_000L
            val now = SystemClock.elapsedRealtimeNanos() + 10 * tick
            for (i in 0..9) source.heartbeat(elapsedNs = now + i * tick)
            assertTrue(source.transportActive())
            // Suspend leaves unanswered probes. This tick must send a fresh one.
            var elapsed = now + 60 * tick
            source.heartbeat(elapsedNs = elapsed)
            assertTrue(source.transportActive())
            f.sleep()
            repeat(12) { i ->
                elapsed += tick
                source.heartbeat(nowNs = System.nanoTime() + 60 * tick, elapsedNs = elapsed)
                f.replyToProbe(peer, source, i.toLong())
            }
            assertSame(source, f.owner.session)
            assertFalse(f.power(peer).interactive)
            assertNull(source.geometry)
        }
    }

    @Test fun pongsDoNotExtendAwakeDecoderDeadlineAndNewGeometryStartsItsOwnWait() {
        Fixture().use { f ->
            val peer = f.attachment(1)
            val source = f.owner.session!!
            f.quietTimer(source, peer)
            val started = System.nanoTime()
            val tick = 1_000_000_000L
            source.heartbeat(nowNs = started + 4 * tick)
            f.replyToProbe(peer, source, 1)
            assertTrue(source.transportActive())

            val size = Geometry(480, 640)
            f.frame(peer, Frame(Wire.GEOMETRY, f.power(peer).revision, size.bytes()))
            f.await("original geometry reached awake decoder") { source.geometry == size }
            source.heartbeat(nowNs = System.nanoTime() + 4 * tick)
            f.replyToProbe(peer, source, 2)
            assertTrue(source.transportActive())
            assertFalse(source.projectedVideoReady())

            source.heartbeat(nowNs = System.nanoTime() + 6 * tick)
            assertFalse(source.transportActive())
            f.await("awake renderer timeout released original media") { f.owner.session == null }
            val replacement = f.attachment(2)
            assertEquals("retained", replacement.attachment().ownerEpoch)
            assertFalse(f.commands.any { it.operation == SessionControl.Operation.FAILED })
        }
    }

    private inner class Fixture(
        initialSupport: Boolean = true,
        initialPhase: SessionPhase = SessionPhase.STREAMING,
        initialConnect: () -> Unit = {},
    ) : AutoCloseable {
        val journal = temporary.newFolder().resolve("receiver.properties")
        val store = ReceiverActivationStore(journal)
        val scope = ReceiverLaunchScope("scope", "trigger", 1)
        val peers = CopyOnWriteArrayList<Peer>()
        val commands = CopyOnWriteArrayList<SessionControl.Request>()
        val unavailable = AtomicInteger()
        val statusReplies = AtomicInteger()
        val inputs = AtomicInteger()
        val wakes = AtomicInteger()
        val configs = AtomicInteger()
        val blockStatus = AtomicReference<(((Socket) -> Unit) -> SessionState)?>(null)
        @Volatile var wakeRevision = 1L
        private val delivery = LinkedBlockingQueue<() -> Unit>()
        @Volatile var online = true
        @Volatile var refuseNext = false
        @Volatile var awake = true
        @Volatile var epoch = "retained"
        @Volatile var phase = initialPhase
        @Volatile var supportsStreamAttachment = initialSupport

        val owner: ReceiverSessionOwner
        init {
            EGL14.failCurrent = false
            EGL14.failQuery = false
            EGL14.failSwap = false
            EGL14.error = 0
            installCodec()
            owner = ReceiverSessionOwner(temporary.newFolder().resolve("session"), null,
                { delivery.add(it) }, {}, {}, { _, _ -> inputs.incrementAndGet() },
                feature = store, wake = { wakes.incrementAndGet() },
                clientFactory = { state, unavailableCallback ->
                    PairedSessionClient(temporary.newFolder(), state, unavailableCallback, { request, opened ->
                        commands.add(request)
                        if (!online) {
                            unavailable.incrementAndGet()
                            throw IOException("Modeled hotspot loss")
                        }
                        val ownerEpoch = epoch
                        val status = request.operation == SessionControl.Operation.STATUS &&
                            request.cancelTrigger == null && request.cancelActivation == null
                        if (status) statusReplies.incrementAndGet()
                        val delayed = if (status) blockStatus.getAndSet(null) else null
                        delayed?.invoke(opened) ?: SessionState(ownerEpoch, phase, receipt = AttemptReceipt(request.startEpoch, ownerEpoch,
                            AttemptDisposition.OBSERVED), activation = ActivationReply(
                            ActivationDirective("H", true, wakeRevision, ownerEpoch),
                            (request.intent?.triggerId ?: request.cancelTrigger?.triggerId)?.let {
                                TriggerReceipt(it, "H", if (request.cancelTrigger == null) TriggerDisposition.MAPPED else TriggerDisposition.CANCELED)
                            }, request.cancelActivation?.activationId), supportsStreamAttachment = supportsStreamAttachment)
                    }, { delivery.add(it) }, store)
                }, interactiveState = { awake }, connectMedia = {
                    Peer(setupTimeoutMs = 1000).also { peer ->
                        peers.add(peer)
                        if (peers.size == 1) initialConnect()
                        if (refuseNext) { refuseNext = false; peer.close() }
                        else peer.offer(bytes(Wire::writeWelcome))
                    }
                })
            owner.launch(scope)
            owner.start()
        }

        fun installCodec() {
            val codec = MediaCodec()
            MediaCodec.created = codec
            val packets = LinkedBlockingQueue<Long>()
            var rendering = 0L
            codec.queuedInput = { pts, flags ->
                if (flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) configs.incrementAndGet()
                else packets.add(pts)
            }
            codec.output = { info -> packets.poll()?.let {
                rendering = it; info.presentationTimeUs = it; 0
            } ?: -1 }
            codec.releasedOutput = { render ->
                if (render) {
                    codec.configuredSurface!!.texture!!.frame(rendering)
                    codec.frameListener!!.onFrameRendered(codec, rendering, System.nanoTime())
                }
            }
        }

        fun await(message: String, condition: () -> Boolean) {
            val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (!condition() && System.nanoTime() < end) delivery.poll(10, TimeUnit.MILLISECONDS)?.invoke()
            assertTrue(message, condition())
        }

        fun attachment(number: Int): Peer {
            await("typed attachment $number") {
                peers.getOrNull(number - 1)?.let { runCatching { it.attachment() }.isSuccess } == true
            }
            return peers[number - 1]
        }

        fun media(number: Int, operation: Int): Peer {
            await("media operation $number") {
                peers.getOrNull(number - 1)?.let { runCatching { it.request() }.isSuccess } == true
            }
            return peers[number - 1].also { assertEquals(operation, it.request()) }
        }

        fun sentPresentation(epoch: String, mode: ReceiverUsabilityMode): PresentationReport {
            fun sample() = commands.asReversed().firstNotNullOfOrNull { request ->
                request.presentation?.takeIf { it.ownerEpoch == epoch && it.mode == mode }
            }
            await("control sent $mode presentation for $epoch") { sample() != null }
            return checkNotNull(sample())
        }

        fun sleep() {
            awake = false
            owner.powerChanged(false)
        }

        fun power(peer: Peer): ReceiverPower {
            await("power sent after welcome") { peer.frames().any { it.channel == Wire.RECEIVER_POWER } }
            return ReceiverPower.from(peer.frames().last { it.channel == Wire.RECEIVER_POWER }.payload)
        }

        fun quietTimer(source: ProjectionSession, peer: Peer) {
            await("timer started") { peer.frames().any { it.channel == Wire.PING } }
            val timer = ProjectionSession::class.java.getDeclaredField("timer").apply { isAccessible = true }
                .get(source) as ScheduledExecutorService
            timer.shutdown()
        }

        fun stopAnswering(source: ProjectionSession) {
            val tick = 1_000_000_000L
            val now = SystemClock.elapsedRealtimeNanos() + 10 * tick
            for (i in 0..10) {
                if (!source.transportActive()) break
                source.heartbeat(elapsedNs = now + i * tick)
            }
        }

        fun replyToProbe(peer: Peer, source: ProjectionSession, sequence: Long) {
            val stamp = peer.frames().last { it.channel == Wire.PING }.stamp
            frame(peer, Frame(Wire.PONG, stamp))
            // This marker is parsed on the same reader after the PONG.
            val marker = ScaleState(sequence, 1.0, null, null, ScaleStatus.READY, false)
            frame(peer, Frame(Wire.SCALE_STATE, payload = marker.bytes()))
            await("PONG consumed by media reader") { source.scaleState?.requestId == sequence }
        }

        fun video(peer: Peer, size: Geometry, revision: Long) {
            frame(peer, Frame(Wire.GEOMETRY, revision, size.bytes()))
            frame(peer, Frame(Wire.VIDEO, Scrcpy.CONFIG, byteArrayOf(7)))
            frame(peer, Frame(Wire.VIDEO, Scrcpy.KEY_FRAME, byteArrayOf(8)))
        }

        fun frame(peer: Peer, frame: Frame) = peer.offer(bytes { Wire.writeFrame(it, frame) })

        override fun close() {
            owner.close()
            peers.forEach(Peer::close)
        }
    }

    private fun bytes(write: (DataOutputStream) -> Unit): ByteArray =
        ByteArrayOutputStream().also { write(DataOutputStream(it)) }.toByteArray()
}
