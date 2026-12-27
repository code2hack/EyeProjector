package com.code2hack.eyeprojector.directhost

import android.bluetooth.Radio
import android.content.Context
import android.util.Log
import com.code2hack.eyeprojector.directhost.activation.*
import com.code2hack.eyeprojector.directhost.notifications.*
import com.code2hack.eyeprojector.protocol.*
import java.io.DataInputStream
import java.util.concurrent.ScheduledExecutorService
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Drive the actual facade's admission, worker and STATUS response, with a stalled shell callback. */
class PhoneWakeTest {
    @get:Rule val folder = TemporaryFolder()
    private val incarnation = ReceiverIncarnation("receiver", 1)

    @Test fun hidAndNotificationPublishBeforeBluetoothAndOnlyCurrentEvidenceCancelsTheDeadline() {
        Log.wake.clear()
        val context = Context(Radio().sender).apply { filesDir = folder.newFolder() }
        val phone = PhoneSessionController.get(context)
        val lane = phone.javaClass.getDeclaredField("featureLane").apply { isAccessible = true }
            .get(phone) as ScheduledExecutorService
        val command = phone.javaClass.getDeclaredMethod("command", SessionControl.Request::class.java)
            .apply { isAccessible = true }
        fun status(report: PresentationReport? = null, trigger: ActivationIntent? = null): SessionState {
            val request = SessionControl.Request(SessionControl.Operation.STATUS, intent = trigger,
                incarnation = incarnation, presentation = report)
            val input = DataInputStream(bytes { SessionControl.writeRequest(this, request, true) }.inputStream())
            val reply = command.invoke(phone, SessionControl.readRequest(input, true)) as SessionState
            return SessionControl.readState(DataInputStream(bytes { SessionControl.writeState(this, reply) }.inputStream()))
        }
        val sent = mutableListOf<ActivationDirective>()
        val callbacks = mutableListOf<IPhoneWakeResult>()
        try {
            val peer = PeerStore(folder.newFolder()).ensureIdentity()
            phone.store.ensureIdentity()
            phone.store.remember(RememberedPeer(peer, PeerEndpoint("127.0.0.1", 1)))
            phone.bootstrap.session = object : IPhoneInputSession {
                override fun asBinder(): android.os.IBinder? = null
                override fun active() = true
                override fun edge(routeId: Long, typedEdge: ByteArray, regionId: String, word: Long) = error("Unexpected input")
                override fun wake(directive: ByteArray) = error("Missing receiver incarnation")
                override fun wakeWithResult(directive: ByteArray, incarnationId: String, incarnationSequence: Long,
                    result: IPhoneWakeResult) {
                    assertEquals(incarnation, ReceiverIncarnation(incarnationId, incarnationSequence))
                    sent.add(StreamWake.decode(directive))
                    callbacks.add(result)
                }
            }
            val trigger = ActivationIntent("trigger")
            status(trigger = trigger)
            val original = status().activation!!.directive!!
            assertTrue(original.ownerEpoch.isNotEmpty())
            fun sample(d: ActivationDirective, revision: Long, mode: ReceiverUsabilityMode) =
                PresentationReport(d.activationId, d.ownerEpoch, d.wakeRevision, incarnation, revision, mode,
                    attachmentAttempt = 1)
            status(sample(original, 1, ReceiverUsabilityMode.NONE))
            val authority = phone.installHidRegion(phone.captureHidAuthority(), "region")!!
            assertNull(phone.requestHidActivation(HidWakeRequest(PhoneHidDisposition.USABLE, authority)))
            assertNotNull(phone.requestHidActivation(HidWakeRequest(PhoneHidDisposition.NONE, authority, "region", 4)))
            val reply = status(trigger = trigger)
            val hid = reply.activation!!.directive!!
            assertEquals(original.wakeRevision + 1, hid.wakeRevision)
            assertEquals(hid, sent.single())
            assertEquals(original.activationId, reply.activation!!.trigger!!.activationId)
            assertFalse("BT_FALLBACK" in Log.wake)
            status(sample(hid, 2, ReceiverUsabilityMode.LOCAL_PANEL))
            assertEquals(1, Log.wake.count { it == "WIFI_AWAKE" })

            val selection = NotificationSelection()
            assertNotNull(phone.admitNotification(selection, NotificationPolicy.Snapshot()))
            val notification = status().activation!!.directive!!
            assertEquals(ActivationGoal.PROJECTED, notification.goal)
            assertEquals(hid.wakeRevision + 1, notification.wakeRevision)
            assertEquals(listOf(hid, notification), sent)
            callbacks.first().interactive()
            status(sample(hid, 3, ReceiverUsabilityMode.LOCAL_PANEL))
            assertEquals(1, Log.wake.count { it == "WIFI_AWAKE" })
            status(sample(notification, 4, ReceiverUsabilityMode.LOCAL_PANEL))
            assertEquals(2, Log.wake.count { it == "WIFI_AWAKE" })
            phone.observeActivation(selection.handle!!) { assertNotEquals(ActivationPhase.READY, it.phase) }.close()
            phone.requestActivation(ActivationCause.NOTIFICATION)
            val last = status().activation!!.directive!!
            assertEquals(last, sent.last())
            phone.stop()
            callbacks.last().unavailable()
            assertFalse(status().activation!!.directive!!.desired)
            Thread.sleep(350)
            assertFalse("BT_FALLBACK" in Log.wake)
        } finally {
            phone.bluetoothWake.close()
            lane.shutdownNow()
            phone.javaClass.getDeclaredField("instance").apply { isAccessible = true }.set(null, null)
        }
    }
}
