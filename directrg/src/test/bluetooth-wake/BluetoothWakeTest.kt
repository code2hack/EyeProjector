package com.code2hack.eyeprojector.directrg

import android.Manifest
import android.app.Activity
import android.bluetooth.Radio
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.code2hack.eyeprojector.directhost.PhoneBluetoothWake
import com.code2hack.eyeprojector.protocol.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

internal class ReceiverActivity

/** Real endpoints, certificates, activation store and screen-wake route. Android radio, UI and power
 * are modeled. The media connection is deliberately absent so delivery cannot depend on its progress. */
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
        val fallback = LinkedBlockingQueue<ActivationDirective>()
        val owner: ReceiverSessionOwner
        val sender: PhoneBluetoothWake
        val receiver: ReceiverBluetoothWake
        val phoneButton: BluetoothWakeButton
        val glassesButton: BluetoothWakeButton
        @Volatile var current = initial
        lateinit var status: (SessionState) -> Unit

        init {
            Log.wake.clear()
            val endpoint = PeerEndpoint("127.0.0.1", 1)
            senderStore.remember(RememberedPeer(receiverStore.ensureIdentity(), endpoint))
            receiverStore.remember(RememberedPeer(senderStore.ensureIdentity(), endpoint))
            feature.accept(ActivationReply(initial))
            wake.sleepObserved()
            owner = ReceiverSessionOwner(receiverStore.directory, glasses, { it() }, {}, {}, { _, _ -> },
                feature = feature, wake = wake::request, interactiveState = { false },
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

        fun issue(goal: ActivationGoal = current.goal) {
            val previous = current
            val next = previous.copy(wakeRevision = previous.wakeRevision + 1, goal = goal)
            current = next
            sender.deliver(previous, next, incarnation) { fallback.add(next) }
            sender.update(next, incarnation)
        }

        fun wifi() {
            val reply = sender.wifiReply(state())
            feature.accept(reply.activation)
            status(reply)
        }

        fun expectFallback() {
            assertEquals(current, fallback.poll(4, TimeUnit.SECONDS))
            assertEquals(1, Log.wake.count { it == "WIFI_FALLBACK" })
            assertEquals(current, sender.wifiReply(state()).activation?.directive)
        }

        override fun close() {
            radio.stall?.countDown()
            sender.close()
            receiver.close()
            owner.close()
        }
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
        assertTrue(pair.fallback.isEmpty())
        assertTrue(pair.glasses.power.locks.none { it.isHeld })
        assertTrue(Log.wake.none { it.contains("activation") || it.contains("session") || it.contains("22:22") })
    }

    @Test fun coldWakePrecedesWifiEvenWhenSetupStalls() = Pair().use { pair ->
        pair.grant()
        pair.radio.stall = CountDownLatch(1)
        pair.issue()
        await { pair.radio.connects.get() == 1 }
        assertEquals(pair.initial, pair.sender.wifiReply(pair.state()).activation?.directive)
        val canceled = pair.state(pair.current.copy(desired = false))
        assertEquals(canceled, pair.sender.wifiReply(canceled))
        assertTrue(pair.fallback.isEmpty())
        pair.expectFallback()
        pair.radio.stall!!.countDown()
        await { Log.wake.count { it == "CONNECTED" } == 2 }
        assertTrue("BT_SENT" !in Log.wake)
        assertTrue(pair.glasses.launches.isEmpty())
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
            assertTrue(Log.wake.indexOf("BT_SENT") < Log.wake.indexOf("WIFI_FALLBACK"))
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
        assertNull(pair.fallback.poll(250, TimeUnit.MILLISECONDS))
        assertTrue(pair.glasses.launches.isEmpty())
        assertFalse(pair.owner.acceptBluetoothWake(pair.current, pair.incarnation))
        pair.senderStore.remember(RememberedPeer(pair.receiverStore.identityCertificate(), PeerEndpoint("127.0.0.1", 1)))
        pair.issue()
        pair.expectFallback()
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
        assertFalse(pair.owner.acceptBluetoothWake(next, pair.incarnation))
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
        assertNull(pair.fallback.poll(2200, TimeUnit.MILLISECONDS))
        assertFalse("BT_ACK" in Log.wake)
        assertEquals(1, pair.glasses.launches.size)
    }

    @Test fun onlyTheNewestDemandSurvivesAStalledConnection() = Pair().use { pair ->
        pair.grant()
        pair.radio.stall = CountDownLatch(1)
        pair.issue()
        await { pair.radio.connects.get() == 1 }
        pair.issue(ActivationGoal.PROJECTED)
        assertEquals(pair.initial, pair.sender.wifiReply(pair.state()).activation?.directive)
        pair.radio.stall!!.countDown()
        await { "BT_ACK" in Log.wake }
        assertEquals(1, pair.radio.connects.get())
        assertEquals(1, pair.glasses.launches.size)
        assertEquals(pair.current, pair.feature.directive)
        assertTrue(pair.fallback.isEmpty())
    }
}
