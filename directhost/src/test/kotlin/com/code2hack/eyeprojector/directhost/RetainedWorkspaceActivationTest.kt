package com.code2hack.eyeprojector.directhost

import com.code2hack.eyeprojector.directhost.activation.*
import com.code2hack.eyeprojector.protocol.*
import org.junit.Assert.*
import org.junit.Test

class RetainedWorkspaceActivationTest {
    @Test fun replacementRetiresOldPresentationWithoutRequestingWake() {
        val core = SessionController({}, {}, newEpoch = { "baseline" })
        core.start(startEpoch = "owner")
        core.backend("owner", "READY")
        val incarnation = ReceiverIncarnation("receiver", 1)
        var stored = ActivationJournal(current = DesiredActivation("activation", wakeRevision = 4,
            attempt = "owner", ownerEpoch = "owner"), incarnation = incarnation,
            attempts = mapOf("owner" to FeatureAttempt("activation", "baseline")))
        var context = ProjectionContext("owner", "first")
        var contextRevision = 1L
        val activation = PhoneActivationEngine(core, { stored }, { stored = it }, { null }, { context },
            contextRevision = { contextRevision }, retainsWorkspace = { it == "owner" })
        fun report(revision: Long, mode: ReceiverUsabilityMode = ReceiverUsabilityMode.PROJECTED,
            source: Long = contextRevision, wakeRevision: Long = 4): SessionState {
            val presentation = PresentationReport("activation", "owner", wakeRevision, incarnation, revision, mode, "")
            return activation.command(SessionControl.Request(SessionControl.Operation.STATUS, presentation = presentation), source)
        }

        assertEquals(4L, report(1).activation!!.directive!!.wakeRevision)
        assertTrue(activation.ready)
        assertTrue(activation.inputUsable)
        context = ProjectionContext()
        contextRevision++
        activation.tick()
        assertFalse(activation.inputUsable)
        assertFalse(activation.ready)
        context = ProjectionContext("owner", "second")
        contextRevision++
        assertEquals(4L, report(2, source = 1).activation!!.directive!!.wakeRevision)
        assertFalse(activation.inputUsable)
        assertFalse(activation.ready)
        report(1)
        assertFalse(activation.ready)
        report(3)
        assertTrue(activation.ready)
        assertTrue(activation.inputUsable)

        report(4, ReceiverUsabilityMode.NONE)
        activation.request(ActivationCause.PHONE_START, "explicit-start")
        assertEquals(5L, stored.current!!.wakeRevision)
        activation.request(ActivationCause.NOTIFICATION, "notification", "explicit-demand")
        assertEquals(6L, stored.current!!.wakeRevision)
    }
}
