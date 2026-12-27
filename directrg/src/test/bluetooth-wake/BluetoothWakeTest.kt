package com.code2hack.eyeprojector.directrg

import android.Manifest
import android.app.Activity
import android.bluetooth.Radio
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.code2hack.eyeprojector.directhost.*
import com.code2hack.eyeprojector.directhost.input.PhoneHidOriginal
import com.code2hack.eyeprojector.protocol.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

internal class ReceiverActivity

/** Real endpoints, certificates, activation store and screen-wake route. Android radio, UI and power
 * are modeled. The media writer runs on a captured stream without a video decoder. */
class BluetoothWakeTest {
    @get:Rule val folder = TemporaryFolder()

    private fun await(condition: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (!condition() && System.nanoTime() < deadline) Thread.sleep(5)
        assertTrue("Events: ${Log.wake}", condition())
    }

    private inner class Pair : AutoCloseable {
        val radio = Radio()
        val phone = Activity(radio.sender)
        val glasses = Activity(radio.receiver)
        val senderStore = PeerStore(folder.newFolder())
        val receiverStore = PeerStore(folder.newFolder())
        val initial = ActivationDirective("activation", true, 1, "session")
        val feature = ReceiverActivationStore(folder.newFile().also { it.delete() })
        val incarnation = feature.startIncarnation()
        val wake = ReceiverWake(glasses, feature) { false }
        val owner: ReceiverSessionOwner
        val sender: PhoneBluetoothWake
        val receiver: ReceiverBluetoothWake
        val phoneButton: BluetoothWakeButton
        val glassesButton: BluetoothWakeButton
        @Volatile var current = initial
        lateinit var status: (SessionState) -> Unit
        val media = ByteArrayOutputStream()
        val stream = StreamWakeDelivery()
        val power = ProjectionVideoPower()
        var bindingCurrent = true
        val sent = mutableListOf<ActivationDirective>()
        var onSend: (Frame) -> Unit = ::receive
        private fun receive(frame: Frame) = owner.session!!.receive(frame)
        val route = PhoneHidOriginal(object : IPhoneInputSession {
            override fun asBinder(): android.os.IBinder? = null
            override fun active() = bindingCurrent
            override fun edge(routeId: Long, typedEdge: ByteArray, regionId: String, word: Long) = error("Unexpected input")
            override fun wake(directive: ByteArray) = error("Expected original incarnation")
            override fun wakeWithResult(directive: ByteArray, incarnationId: String, incarnationSequence: Long,
                result: IPhoneWakeResult) {
                val request = StreamWake.decode(directive)
                val source = ReceiverIncarnation(incarnationId, incarnationSequence)
                assertEquals(incarnation, source)
                stream.send(request, source, result) {
                    sent.add(request)
                    onSend(Frame(Wire.RECEIVER_WAKE, payload = directive))
                }
            }
        }, ProjectionContext(initial.ownerEpoch, "media")) { bindingCurrent }

        init {
            Log.wake.clear()
            val endpoint = PeerEndpoint("127.0.0.1", 1)
            senderStore.remember(RememberedPeer(receiverStore.ensureIdentity(), endpoint))
            receiverStore.remember(RememberedPeer(senderStore.ensureIdentity(), endpoint))
            feature.accept(ActivationReply(initial))
            wake.sleepObserved()
            owner = ReceiverSessionOwner(receiverStore.directory, glasses, { it() }, {}, {}, { _, _ -> },
                feature = feature, wake = wake::request, interactiveState = { glasses.power.isInteractive },
                startSession = { source ->
                    // The actual media writer and owner run over a captured byte stream, without a decoder.
                    source.javaClass.getDeclaredField("output").apply { isAccessible = true }
                        .set(source, DataOutputStream(media))
                    source.javaClass.getDeclaredField("controlReady").apply { isAccessible = true }.set(source, true)
                    source.power(false)
                },
                clientFactory = { state, unavailable ->
                    status = state
                    PairedSessionClient(receiverStore.directory, state, unavailable, { _, _ -> null }, feature = feature)
                })
            receiver = ReceiverBluetoothWake(glasses, receiverStore, Handler(Looper.getMainLooper()), owner)
            sender = PhoneBluetoothWake(phone, senderStore) { directive, inc ->
                directive == current && inc == incarnation
            }
            phoneButton = BluetoothWakeButton(phone, true).apply { bind(sender.radio) }
            glassesButton = BluetoothWakeButton(glasses, false).apply { bind(receiver.radio) }
        }

        fun grant() {
            glassesButton.performClick()
            assertEquals(listOf(Manifest.permission.BLUETOOTH_CONNECT), glasses.requested)
            glasses.permitted = true
            glassesButton.permissionResult(glasses.requestCode)
            await { radio.listener != null }
            grantPhone()
        }

        fun grantPhone() {
            phoneButton.performClick()
            assertEquals(listOf(Manifest.permission.BLUETOOTH_CONNECT), phone.requested)
            phone.permitted = true
            phoneButton.permissionResult(phone.requestCode)
            val choices = phone.choices.poll(2, TimeUnit.SECONDS)!!
            assertEquals(2, choices.size)
            choices.single { it.first.endsWith("22:22") }.second()
        }

        fun prepare() {
            sender.update(initial, incarnation)
            await { Log.wake.count { it == "CONNECTED" } == 2 }
            assertTrue(glasses.launches.isEmpty())
        }

        fun state(directive: ActivationDirective = current) = SessionState(directive.ownerEpoch,
            SessionPhase.STREAMING, activation = ActivationReply(directive), supportsStreamAttachment = true)

        fun issue(goal: ActivationGoal = current.goal, route: PhoneHidOriginal? = null) {
            val previous = current
            val next = previous.copy(wakeRevision = previous.wakeRevision + 1, goal = goal)
            current = next
            sender.deliver(next, incarnation, route)
            sender.update(next, incarnation)
        }

        fun wifi() {
            val reply = state()
            feature.accept(reply.activation)
            status(reply)
        }

        fun frames(): List<Frame> = DataInputStream(media.toByteArray().inputStream()).use { input ->
            buildList { while (input.available() > 0) add(Wire.readFrame(input)) }
        }

        fun attach() {
            wifi()
            await { frames().any { it.channel == Wire.RECEIVER_USABILITY } }
            assertEquals(Wire.STREAM_WAKE_CAPABILITY, frames().first { it.channel == Wire.RECEIVER_USABILITY }.stamp)
            wake.sleepObserved()
            glasses.launches.clear()
        }

        fun observe(frame: Frame) {
            when (frame.channel) {
                Wire.RECEIVER_POWER -> {
                    assertEquals(0L, frame.stamp)
                    power.observe(ReceiverPower.from(frame.payload))
                }
                Wire.RECEIVER_USABILITY -> if (power.interactive)
                    stream.observe(ReceiverUsability.from(frame.payload), frame.stamp)
            }
        }

        fun expectFallback() {
            await { Log.wake.any { it in setOf("CONNECT_FAILED", "WAKE_FAILED", "TIMEOUT") } }
            assertEquals(1, Log.wake.count { it == "BT_FALLBACK" })
        }

        override fun close() {
            radio.stall?.countDown()
            sender.close()
            stream.retire()
            receiver.close()
            owner.close()
        }
    }

    @Test fun wifiConfirmsFromAndroidBeforeAnyVideoAndKeepsThePreparedLink() = Pair().use { pair ->
        pair.grant()
        pair.prepare()
        pair.attach()
        pair.issue(route = pair.route)
        assertEquals(listOf(pair.current), pair.sent)
        assertEquals(1, pair.glasses.launches.size)
        assertFalse(pair.owner.session!!.projectedVideoReady())
        pair.glasses.power.isInteractive = true
        pair.owner.powerChanged(true)
        await { pair.frames().any { it.channel == Wire.RECEIVER_USABILITY && it.stamp == -pair.current.wakeRevision } }
        val frames = pair.frames()
        val report = frames.last { it.channel == Wire.RECEIVER_USABILITY }
        assertEquals(ReceiverUsabilityMode.NONE, ReceiverUsability.from(report.payload).mode)
        frames.forEach(pair::observe)
        assertEquals(1, Log.wake.count { it == "WIFI_AWAKE" })
        assertFalse(pair.owner.session!!.projectedVideoReady())
        Thread.sleep(350)
        assertFalse("BT_SENT" in Log.wake)
        assertEquals(1, pair.radio.connects.get())
        assertEquals(4, pair.radio.writes.get())
        assertTrue(pair.glasses.power.locks.none { it.isHeld })
    }

    @Test fun slowWifiFallsBackOnceAndLateDeliveryCannotWakeAfterSleep() = Pair().use { pair ->
        pair.grant()
        pair.prepare()
        pair.attach()
        val delayed = AtomicReference<Frame>()
        pair.onSend = { delayed.set(it) }
        val start = System.nanoTime()
        pair.issue(route = pair.route)
        assertEquals(pair.current, StreamWake.decode(delayed.get().payload))
        assertFalse("BT_SENT" in Log.wake)
        await { "BT_SENT" in Log.wake }
        assertTrue(System.nanoTime() - start >= TimeUnit.MILLISECONDS.toNanos(300))
        await { "BT_ACK" in Log.wake }
        pair.wake.sleepObserved()
        pair.owner.session!!.receive(delayed.get())
        pair.wifi()
        pair.wake.retryPending()
        assertEquals(1, pair.glasses.launches.size)
        assertEquals(1, Log.wake.count { it == "BT_FALLBACK" })
        assertEquals(1, pair.radio.connects.get())
    }

    @Test fun wifiFirstThenSleepThenBluetoothDuplicateKeepsTheAuthenticatedSocket() = Pair().use { pair ->
        pair.grant()
        pair.prepare()
        pair.attach()
        pair.issue(route = pair.route)
        assertEquals(1, pair.glasses.launches.size)
        pair.wake.sleepObserved()
        await { "BT_ACK" in Log.wake }
        pair.wake.retryPending()
        assertEquals(1, pair.glasses.launches.size)
        pair.issue(ActivationGoal.PROJECTED)
        await { Log.wake.count { it == "BT_ACK" } == 2 }
        assertEquals(2, pair.glasses.launches.size)
        assertEquals(1, pair.radio.connects.get())
    }

    @Test fun oldFramesAndOldReportsCannotConfirmTheNewWake() = Pair().use { pair ->
        pair.grant()
        pair.prepare()
        pair.onSend = {}
        pair.issue(route = pair.route)
        val original = pair.current
        pair.issue(ActivationGoal.PROJECTED, pair.route)
        val current = pair.current
        val fact = ReceiverUsability(current.ownerEpoch, pair.incarnation, 11, 1, ReceiverUsabilityMode.PROJECTED)
        pair.stream.observe(fact, Wire.STREAM_WAKE_CAPABILITY) // Old receiver capability only.
        pair.stream.observe(fact, -original.wakeRevision)
        pair.stream.observe(fact.copy(ownerEpoch = "old"), -current.wakeRevision)
        pair.stream.observe(fact.copy(incarnation = pair.incarnation.copy(sequence = 0)), -current.wakeRevision)
        val report = PresentationReport(current.activationId, current.ownerEpoch, current.wakeRevision, pair.incarnation,
            1, ReceiverUsabilityMode.LOCAL_PANEL)
        pair.sender.observed(report.copy(wakeRevision = original.wakeRevision))
        pair.sender.observed(report.copy(mode = ReceiverUsabilityMode.NONE))
        pair.sender.observed(report.copy(incarnation = pair.incarnation.copy(sequence = 0)))
        await { "BT_ACK" in Log.wake }
        assertEquals(1, Log.wake.count { it == "BT_FALLBACK" })
        assertEquals(current, pair.feature.directive)
        assertEquals(1, pair.glasses.launches.size)
        assertFalse("WIFI_AWAKE" in Log.wake)
    }

    @Test fun failedWifiImmediatelyStartsBluetoothAndRejectsLateSuccess() = Pair().use { pair ->
        pair.grant()
        pair.prepare()
        pair.onSend = { throw IOException("Dropped transport") }
        pair.issue(route = pair.route)
        assertEquals(1, Log.wake.count { it == "BT_FALLBACK" })
        await { "BT_ACK" in Log.wake }
        assertEquals(1, pair.glasses.launches.size)
        assertFalse("WIFI_AWAKE" in Log.wake)
    }

    @Test fun blockedWriteCannotBlockTheTimerOrRepeatTheWakeAfterRelease() = Pair().use { pair ->
        pair.grant()
        pair.prepare()
        pair.attach()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        pair.onSend = { frame ->
            entered.countDown()
            check(release.await(5, TimeUnit.SECONDS))
            pair.owner.session!!.receive(frame)
        }
        val writer = Thread { pair.issue(route = pair.route) }.apply { start() }
        try {
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            await { "BT_ACK" in Log.wake }
            assertTrue(writer.isAlive)
            pair.wake.sleepObserved()
        } finally {
            release.countDown()
            writer.join(2000)
        }
        assertFalse(writer.isAlive)
        assertEquals(1, Log.wake.count { it == "BT_FALLBACK" })
        assertEquals(1, pair.glasses.launches.size)
        assertEquals(pair.current, pair.feature.directive)
    }

    @Test fun stopAndReplacementRetireTheOriginalDeadlineAndCallback() = Pair().use { pair ->
        pair.grant()
        pair.prepare()
        pair.onSend = {}
        pair.issue(route = pair.route)
        val original = pair.current
        pair.sender.retire()
        pair.bindingCurrent = false
        pair.sender.update(original.copy(ownerEpoch = "replacement"), pair.incarnation)
        pair.stream.observe(ReceiverUsability(original.ownerEpoch, pair.incarnation, 5, 1, ReceiverUsabilityMode.NONE),
            -original.wakeRevision)
        Thread.sleep(350)
        assertFalse("BT_FALLBACK" in Log.wake)
        assertFalse("WIFI_AWAKE" in Log.wake)
        assertTrue(pair.glasses.launches.isEmpty())
    }

    @Test fun adbSetupPreparesOnlyThePreviouslyFailedSelectedLinkWithoutWaking() = Pair().use { pair ->
        pair.grantPhone()
        pair.sender.prepareAfterAdbSetup()
        assertEquals(0, pair.radio.connects.get())
        pair.sender.update(pair.initial, pair.incarnation)
        await { "CONNECT_FAILED" in Log.wake }
        assertEquals(1, pair.radio.connects.get())
        pair.glasses.permitted = true
        pair.receiver.refresh()
        await { pair.radio.listener != null }
        pair.sender.prepareAfterAdbSetup()
        await { Log.wake.count { it == "CONNECTED" } == 2 }
        pair.sender.prepareAfterAdbSetup()
        assertEquals(2, pair.radio.connects.get())
        assertEquals(0, pair.radio.accessory.contacts)
        assertTrue(pair.glasses.requested.isEmpty())
        assertTrue(pair.glasses.launches.isEmpty())
        assertTrue("BT_SENT" !in Log.wake)
        pair.issue()
        await { "BT_ACK" in Log.wake }
        assertEquals(1, pair.glasses.launches.size)
    }

    @Test fun retainedSocketWakesOncePerDemandAndNeverTouchesTheOtherBond() = Pair().use { pair ->
        pair.grant()
        pair.prepare()
        assertEquals(4, pair.radio.writes.get())
        pair.issue()
        await { "BT_ACK" in Log.wake }
        assertEquals(pair.current.wakeRevision, ReceiverWake.readIntent(pair.glasses.launches.single())!!.wakeRevision)
        pair.wake.sleepObserved()
        pair.wifi()
        pair.wake.retryPending()
        assertEquals(1, pair.glasses.launches.size)
        pair.issue(ActivationGoal.PROJECTED)
        await { Log.wake.count { it == "BT_ACK" } == 2 }
        assertEquals(2, pair.glasses.launches.size)
        assertEquals(1, pair.radio.connects.get())
        assertEquals(8, pair.radio.writes.get())
        assertEquals(0, pair.radio.accessory.contacts)
        assertTrue(pair.glasses.power.locks.none { it.isHeld })
        assertTrue(Log.wake.none { it.contains("activation") || it.contains("session") || it.contains("22:22") })
    }

    @Test fun statusDeliversCurrentWakeEvenWhenBluetoothSetupStalls() = Pair().use { pair ->
        pair.grant()
        pair.radio.stall = CountDownLatch(1)
        pair.issue()
        await { pair.radio.connects.get() == 1 }
        pair.wifi()
        assertEquals(pair.current, pair.feature.directive)
        assertEquals(1, pair.glasses.launches.size)
        pair.expectFallback()
        pair.radio.stall!!.countDown()
        await { Log.wake.count { it == "CONNECTED" } == 2 }
        assertTrue("BT_SENT" !in Log.wake)
        pair.wifi()
        assertEquals(1, pair.glasses.launches.size)
        assertTrue("TIMEOUT" in Log.wake)
        pair.wake.sleepObserved()
        pair.issue()
        await { "BT_ACK" in Log.wake }
        assertEquals(1, pair.radio.connects.get())
        assertEquals(2, pair.glasses.launches.size)
    }

    @Test fun missingOrCorruptReceiptFallsBackWithoutWakingAgainAfterSleep() {
        for (missing in listOf(true, false)) Pair().use { pair ->
            pair.grant()
            pair.prepare()
            pair.radio.dropReceipt = missing
            pair.radio.corruptReceipt = !missing
            pair.issue()
            await { "BT_ACCEPTED" in Log.wake }
            pair.wake.sleepObserved()
            pair.expectFallback()
            pair.wifi()
            pair.wake.retryPending()
            assertEquals(1, pair.glasses.launches.size)
            assertFalse("BT_ACK" in Log.wake)
            assertTrue(Log.wake.indexOf("BT_FALLBACK") < Log.wake.indexOf("BT_SENT"))
        }
    }

    @Test fun deniedPermissionNoBondAdapterOffAndOldPeerLeaveWifiAvailable() {
        for (failure in listOf("permission", "bond", "adapter", "old peer", "unbonded receiver")) Pair().use { pair ->
            if (failure != "permission") pair.grant()
            when (failure) {
                "permission" -> {
                    pair.phoneButton.performClick()
                    pair.phoneButton.permissionResult(pair.phone.requestCode)
                    assertTrue(pair.phoneButton.text.contains("Nearby devices"))
                }
                "bond" -> pair.radio.sender.bondedDevices.remove(pair.radio.glasses)
                "adapter" -> pair.phone.changeAdapter(false)
                "old peer" -> pair.radio.oldPeer = true
                "unbonded receiver" -> pair.radio.incomingBonded = false
            }
            pair.issue()
            pair.expectFallback()
            assertEquals(0, pair.glasses.launches.size)
            assertEquals(0, pair.radio.accessory.contacts)
            pair.wifi()
            assertEquals(1, pair.glasses.launches.size)
        }
    }

    @Test fun bothPinsMustMatchEvenWithAValidBond() {
        for (wrongPhone in listOf(true, false)) Pair().use { pair ->
            val impostor = PeerStore(folder.newFolder()).ensureIdentity()
            val store = if (wrongPhone) pair.receiverStore else pair.senderStore
            store.remember(RememberedPeer(impostor, PeerEndpoint("127.0.0.1", 1)))
            pair.grant()
            pair.issue()
            pair.expectFallback()
            assertTrue(pair.glasses.launches.isEmpty())
            assertFalse("BT_SENT" in Log.wake)
        }
    }

    @Test fun stopInvalidatesPendingSetupAndForgetInvalidatesTheOriginalChoice() = Pair().use { pair ->
        pair.grant()
        pair.radio.stall = CountDownLatch(1)
        pair.issue()
        await { pair.radio.connects.get() == 1 }
        pair.sender.retire()
        pair.feature.cancel(null, pair.initial.activationId)
        pair.sender.radio.forget()
        pair.senderStore.forget()
        pair.radio.stall!!.countDown()
        Thread.sleep(250)
        assertTrue(pair.glasses.launches.isEmpty())
        assertFalse(pair.owner.acceptBluetoothWake(pair.current, pair.incarnation))
        pair.senderStore.remember(RememberedPeer(pair.receiverStore.identityCertificate(), PeerEndpoint("127.0.0.1", 1)))
        pair.issue()
        await { "CONNECT_FAILED" in Log.wake }
        assertEquals(1, pair.radio.connects.get())
    }

    @Test fun staleReceiverOwnerAndRevisionNeverAdvanceTheCurrentDemand() = Pair().use { pair ->
        val next = pair.initial.copy(wakeRevision = 2)
        assertFalse(pair.owner.acceptBluetoothWake(next, pair.incarnation.copy(sequence = 0)))
        assertFalse(pair.owner.acceptBluetoothWake(next.copy(ownerEpoch = "older"), pair.incarnation))
        assertFalse(pair.owner.acceptBluetoothWake(next.copy(activationId = "older"), pair.incarnation))
        assertFalse(pair.owner.acceptBluetoothWake(pair.initial, pair.incarnation))
        assertTrue(pair.glasses.launches.isEmpty())
        assertTrue(pair.owner.acceptBluetoothWake(next, pair.incarnation))
        pair.wake.sleepObserved()
        assertTrue(pair.owner.acceptBluetoothWake(next, pair.incarnation))
        assertEquals(1, pair.glasses.launches.size)
    }

    @Test fun adapterAndPermissionChangesReopenTheServerWithoutPolling() = Pair().use { pair ->
        pair.grant()
        pair.glasses.changeAdapter(false)
        await { pair.radio.listener == null }
        pair.glasses.changeAdapter(true)
        await { pair.radio.listener != null }
        pair.glasses.permitted = false
        pair.receiver.refresh()
        await { pair.radio.listener == null }
        pair.glasses.permitted = true
        pair.receiver.refresh()
        await { pair.radio.listener != null }
        pair.issue()
        await { "BT_ACK" in Log.wake }
        assertEquals(1, pair.glasses.launches.size)
    }

    @Test fun reconnectPrimesOnlyTheSelectedAclAndOnlyForALiveOwner() = Pair().use { pair ->
        pair.grant()
        pair.phone.acl(pair.radio.glasses, true)
        assertEquals(0, pair.radio.connects.get())
        pair.prepare()
        pair.phone.acl(pair.radio.accessory, false)
        pair.phone.acl(pair.radio.accessory, true)
        assertEquals(1, pair.radio.connects.get())
        pair.phone.acl(pair.radio.glasses, false)
        pair.phone.acl(pair.radio.glasses, true)
        await { Log.wake.count { it == "CONNECTED" } == 4 }
        assertEquals(2, pair.radio.connects.get())
        assertEquals(0, pair.radio.accessory.contacts)
        assertTrue(pair.glasses.launches.isEmpty())
        pair.issue()
        await { "BT_ACK" in Log.wake }
        assertEquals(1, pair.glasses.launches.size)
        pair.sender.retire()
        pair.phone.acl(pair.radio.glasses, true)
        assertEquals(2, pair.radio.connects.get())
    }

    @Test fun stopWhileWaitingForReceiptCancelsFallbackAndClosesTheLink() = Pair().use { pair ->
        pair.grant()
        pair.prepare()
        pair.radio.dropReceipt = true
        pair.issue()
        await { "BT_ACCEPTED" in Log.wake }
        pair.sender.retire()
        pair.feature.cancel(null, pair.initial.activationId)
        await { "DISCONNECTED" in Log.wake }
        Thread.sleep(2200)
        assertFalse("BT_ACK" in Log.wake)
        assertEquals(1, pair.glasses.launches.size)
    }

    @Test fun onlyTheNewestDemandSurvivesAStalledConnection() = Pair().use { pair ->
        pair.grant()
        pair.radio.stall = CountDownLatch(1)
        pair.issue()
        await { pair.radio.connects.get() == 1 }
        pair.issue(ActivationGoal.PROJECTED)
        pair.radio.stall!!.countDown()
        await { "BT_ACK" in Log.wake }
        assertEquals(1, pair.radio.connects.get())
        assertEquals(1, pair.glasses.launches.size)
        assertEquals(pair.current, pair.feature.directive)
    }
}
