package com.code2hack.eyeprojector.directhost

import com.code2hack.eyeprojector.protocol.ReceiverIncarnation
import com.code2hack.eyeprojector.protocol.StreamAttachmentRequest
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class StreamAttachmentOrderTest {
    @Test fun retriesAndNewIncarnationsCanSupersedeWhileOlderOrForeignRequestsCannot() {
        val order = StreamAttachmentOrder("workspace")
        val original = StreamAttachmentRequest("workspace", ReceiverIncarnation("old", 5), 1)
        val replacement = original.copy(attempt = 2)
        val restarted = original.copy(incarnation = ReceiverIncarnation("new", 6))
        assertTrue(order.admit(original))
        assertFalse(order.admit(replacement.copy(ownerEpoch = "retired-workspace")))
        assertFalse(order.admit(replacement.copy(incarnation = ReceiverIncarnation("different-id", 5))))
        assertTrue(order.admit(replacement))
        assertFalse(order.admit(original))
        assertFalse(order.admit(replacement))
        assertTrue(order.admit(restarted))
        assertFalse(order.admit(replacement.copy(attempt = Long.MAX_VALUE)))
        assertFalse(order.admit(restarted))
        assertTrue(order.admit(restarted.copy(attempt = 2)))
    }
}
