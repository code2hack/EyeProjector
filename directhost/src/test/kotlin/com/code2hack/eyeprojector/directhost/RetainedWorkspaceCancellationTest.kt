package com.code2hack.eyeprojector.directhost

import com.code2hack.eyeprojector.directhost.activation.*
import com.code2hack.eyeprojector.directhost.input.PhoneHidOriginal
import com.code2hack.eyeprojector.protocol.*
import java.io.IOException
import org.junit.Assert.*
import org.junit.Test

class RetainedWorkspaceCancellationTest {
    private data class Workspace(val trigger: String, val admission: String, val activation: String, val owner: String) {
        fun cancelTrigger() = SessionControl.Request(SessionControl.Operation.STATUS,
            cancelTrigger = CancelTrigger(trigger, admission))
        fun cancelActivation() = SessionControl.Request(SessionControl.Operation.STATUS,
            cancelActivation = CancelActivation(activation))
    }

    private fun parkedReceipt(request: SessionControl.Request, owner: String): RemoteControlReceipt {
        val source = object : IPhoneInputSession {
            override fun asBinder(): android.os.IBinder? = null
            override fun active() = false
            override fun acceptsPresentation(incarnationId: String, incarnationSequence: Long, hasAttempt: Boolean,
                attachmentAttempt: Long) = false
            override fun wake(directive: ByteArray) = Unit
            override fun wakeWithResult(directive: ByteArray, incarnationId: String, incarnationSequence: Long,
                result: IPhoneWakeResult) = result.unavailable()
            override fun edge(routeId: Long, typedEdge: ByteArray, regionId: String, word: Long) = Unit
        }
        val original = PhoneHidOriginal(source, ProjectionContext(owner, "original-media")) { true }
        return RemoteControlReceipt(request, original::consumeUserControl, original::inactiveOwner)
    }

    private class Fixture {
        private var sequence = 0
        private var startedOwner: String? = null
        var stored = ActivationJournal()
            private set
        var context = ProjectionContext()
        var retained: String? = null
        var failNextCancellation = false
        val stops = mutableListOf<Pair<String?, Boolean?>>()
        val core = SessionController({ startedOwner = it }, { stops.add(startedOwner to stored.current?.desired) },
            newEpoch = { "phase-${++sequence}" })
        val activation = PhoneActivationEngine(core, { stored }, { journal ->
            if (failNextCancellation && journal.current?.desired == false) {
                failNextCancellation = false
                throw IOException("Modeled failed cancellation write")
            }
            stored = journal
        }, { null }, { context }, newId = { "feature-${++sequence}" }, retainsWorkspace = { it == retained })

        fun park(trigger: String): Workspace {
            val admission = "admission-$trigger"
            activation.command(SessionControl.Request(SessionControl.Operation.STATUS,
                startEpoch = admission, intent = ActivationIntent(trigger)))
            val owner = checkNotNull(startedOwner)
            retained = owner
            context = ProjectionContext()
            core.backend(owner, "READY")
            return Workspace(trigger, admission, checkNotNull(stored.current).id, owner)
        }

        fun deliver(receipt: RemoteControlReceipt): SessionState {
            val request = receipt.request
            return if (activation.remoteControlConsumed(request, receipt)) activation.consumeRemoteControl(request)
            else activation.command(request)
        }
    }

    @Test fun eitherOriginalCancellationEndsTheParkedDesireBeforeAcknowledgment() {
        for (triggerFirst in listOf(true, false)) {
            val f = Fixture()
            val workspace = f.park("original")
            // The receiver can also send a plain Stop before retrying its durable T/H cancels.
            f.deliver(parkedReceipt(SessionControl.Request(SessionControl.Operation.STOP, workspace.owner), workspace.owner))
            assertTrue(f.stops.isEmpty())
            val first = if (triggerFirst) workspace.cancelTrigger() else workspace.cancelActivation()
            val second = if (triggerFirst) workspace.cancelActivation() else workspace.cancelTrigger()
            val response = f.deliver(parkedReceipt(first, workspace.owner))
            assertEquals(false, response.activation?.directive?.desired)
            if (triggerFirst) assertEquals(TriggerDisposition.CANCELED, response.activation?.trigger?.disposition)
            else assertEquals(workspace.activation, response.activation?.cancelAcknowledged)
            assertTrue(workspace.activation in f.stored.canceled)
            assertTrue(f.core.ownership().releasing)
            assertEquals(listOf(workspace.owner to false), f.stops)
            assertEquals(setOf(RemoteControlKey(RemoteControlKind.STOP, workspace.owner)), f.stored.consumedControls)

            f.deliver(parkedReceipt(second, workspace.owner))
            f.core.backend(workspace.owner, "STOPPED")
            f.activation.tick()
            assertTrue(f.core.ownership().released)
            assertEquals(listOf(workspace.owner to false), f.stops)
        }
    }

    @Test fun failedParkedWriteRetriesAgainstItsOriginalWorkspaceAfterMediaReturns() {
        val f = Fixture()
        val workspace = f.park("original")
        var parked = true
        val receipt = RemoteControlReceipt(workspace.cancelActivation(), { false }, { workspace.owner.takeIf { parked } })
        f.failNextCancellation = true
        assertThrows(IOException::class.java) { f.deliver(receipt) }
        assertTrue(f.stored.current!!.desired)
        assertTrue(f.stops.isEmpty())

        parked = false
        f.context = ProjectionContext(workspace.owner, "replacement-media")
        val response = f.deliver(receipt)
        assertEquals(workspace.activation, response.activation?.cancelAcknowledged)
        assertEquals(listOf(workspace.owner to false), f.stops)
    }

    @Test fun liveArbitrationStillConsumesAnOriginalCancelWithoutStoppingAwakeInput() {
        val f = Fixture()
        val workspace = f.park("original")
        f.context = ProjectionContext(workspace.owner, "live-media")
        val receiver = ReceiverIncarnation("receiver", 1)
        val presentation = PresentationReport(workspace.activation, workspace.owner, f.stored.current!!.wakeRevision, receiver,
            1, ReceiverUsabilityMode.PROJECTED)
        f.activation.command(SessionControl.Request(SessionControl.Operation.STATUS, incarnation = receiver, presentation = presentation))
        assertTrue(f.activation.inputUsable)
        val response = f.deliver(RemoteControlReceipt(workspace.cancelTrigger(), { false }))
        assertEquals(TriggerDisposition.CANCELED, response.activation?.trigger?.disposition)
        assertTrue(f.stored.current!!.desired)
        assertEquals(presentation.wakeRevision, f.stored.current!!.wakeRevision)
        assertTrue(f.activation.inputUsable)
        assertTrue(f.stops.isEmpty())
    }

    @Test fun delayedOriginalCancellationAndRetiredReceiptCannotStopAReplacementOwner() {
        val f = Fixture()
        val original = f.park("original")
        f.activation.cancel(original.activation)
        f.core.backend(original.owner, "STOPPED")
        val replacement = f.park("replacement")
        assertNotEquals(original.owner, replacement.owner)
        assertNotEquals(original.activation, replacement.activation)

        f.deliver(RemoteControlReceipt(original.cancelActivation(), { false }, { original.owner }))
        f.deliver(RemoteControlReceipt(replacement.cancelActivation(), { false }, { original.owner }))
        assertEquals(replacement.owner, f.core.ownership().resourceOwner)
        assertEquals(replacement.activation, f.stored.current!!.id)
        assertTrue(f.stored.current!!.desired)
        assertEquals(listOf(original.owner to false), f.stops)
    }
}
