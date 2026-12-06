package com.code2hack.eyeprojector.directrg

import android.media.MediaCodec
import android.opengl.EGL14
import android.os.SystemClock
import android.view.Surface
import com.code2hack.eyeprojector.directrg.VideoStreamTimeoutTest.Peer
import com.code2hack.eyeprojector.protocol.*
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Real owner, control reconciliation, media framing and decoder on modeled network/Android boundaries. */
class PairedMediaRecoveryTest {
    @get:Rule val temporary = TemporaryFolder()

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
                    PairedSessionClient(temporary.newFolder(), state, unavailableCallback, { request, _ ->
                        commands.add(request)
                        if (!online) {
                            unavailable.incrementAndGet()
                            throw IOException("Modeled hotspot loss")
                        }
                        val ownerEpoch = epoch
                        if (request.operation == SessionControl.Operation.STATUS &&
                            request.cancelTrigger == null && request.cancelActivation == null) statusReplies.incrementAndGet()
                        SessionState(ownerEpoch, phase, receipt = AttemptReceipt(request.startEpoch, ownerEpoch,
                            AttemptDisposition.OBSERVED), activation = ActivationReply(
                            ActivationDirective("H", true, 1, ownerEpoch),
                            (request.intent?.triggerId ?: request.cancelTrigger?.triggerId)?.let {
                                TriggerReceipt(it, "H", if (request.cancelTrigger == null) TriggerDisposition.MAPPED else TriggerDisposition.CANCELED)
                            }, request.cancelActivation?.activationId), supportsStreamAttachment = supportsStreamAttachment)
                    }, { delivery.add(it) }, store)
                }, interactiveState = { awake }, connectMedia = {
                    Peer(setupTimeoutMs = 1000).also { peer ->
                        peers.add(peer)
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
            for (i in 0..10) source.heartbeat(elapsedNs = now + i * tick)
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
