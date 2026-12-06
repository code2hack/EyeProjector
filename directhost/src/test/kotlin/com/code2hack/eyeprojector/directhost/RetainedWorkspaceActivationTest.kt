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
        var attachment: StreamAttachmentRequest? = StreamAttachmentRequest("owner", incarnation, 1)
        val activation = PhoneActivationEngine(core, { stored }, { stored = it }, { null }, { context },
            contextRevision = { contextRevision }, retainsWorkspace = { it == "owner" },
            admitsPresentation = { target, report ->
                attachment?.let { original ->
                    target.available && target.ownerEpoch == original.ownerEpoch &&
                        report.incarnation == original.incarnation && report.attachmentAttempt == original.attempt
                } == true
            })
        fun report(revision: Long, mode: ReceiverUsabilityMode = ReceiverUsabilityMode.PROJECTED,
            attempt: Long? = 1, source: Long = contextRevision): SessionState {
            val presentation = PresentationReport("activation", "owner", 4, incarnation, revision, mode,
                attachmentAttempt = attempt)
            return activation.command(SessionControl.Request(SessionControl.Operation.STATUS, presentation = presentation), source)
        }

        assertEquals(4L, report(1).activation!!.directive!!.wakeRevision)
        assertTrue(activation.ready)
        assertTrue(activation.inputUsable)
        attachment = null
        report(20)
        assertFalse(activation.inputUsable)
        assertFalse(activation.ready)
        context = ProjectionContext()
        contextRevision++
        activation.tick()
        assertFalse(activation.inputUsable)
        assertFalse(activation.ready)
        context = ProjectionContext("owner", "second")
        contextRevision++
        report(21, attempt = 2)
        assertFalse(activation.ready)
        attachment = StreamAttachmentRequest("owner", incarnation, 2)
        assertEquals(4L, report(22, attempt = 1).activation!!.directive!!.wakeRevision)
        assertFalse(activation.inputUsable)
        assertFalse(activation.ready)
        report(23, attempt = null)
        assertFalse(activation.ready)
        report(2, attempt = 2, source = 1)
        assertFalse(activation.ready)
        report(2, attempt = 2)
        assertTrue(activation.ready)
        assertTrue(activation.inputUsable)

        report(24, ReceiverUsabilityMode.NONE, attempt = 1)
        assertTrue(activation.ready)
        assertTrue(activation.inputUsable)
        report(3, ReceiverUsabilityMode.NONE, attempt = 2)
        activation.request(ActivationCause.PHONE_START, "explicit-start")
        assertEquals(5L, stored.current!!.wakeRevision)
        activation.request(ActivationCause.NOTIFICATION, "notification", "explicit-demand")
        assertEquals(6L, stored.current!!.wakeRevision)
    }
}
