package com.code2hack.eyeprojector.directrg

import org.junit.Assert.*
import org.junit.Test

class VideoReadinessTest {
    @Test fun actualSleepSuspendsInitialFrameDeadlineAndWakeStartsAFreshWait() {
        val readiness = VideoReadiness()
        val epoch = readiness.awaitInitialFrame(0)!!
        val stale = readiness.expiry(6_000_000_000)!!
        readiness.power(false, 6_000_000_000)
        assertNull(readiness.expiry(600_000_000_000))
        assertFalse(readiness.claim(stale))
        readiness.power(true, 600_000_000_000)
        assertNull(readiness.expiry(604_000_000_000))
        assertFalse(readiness.claim(stale))
        assertFalse(readiness.rendered(epoch))
        assertFalse(readiness.claimFailure(epoch))
        assertFalse(readiness.ready)
        val resume = readiness.beginReplacement()!!
        assertTrue(readiness.awaitFrame(resume, 604_000_000_000))
        assertTrue(readiness.rendered(resume))
    }

    @Test fun sleepRetiresADecoderStillBeingReplaced() {
        val readiness = VideoReadiness()
        val replacing = readiness.beginReplacement()!!
        readiness.power(false, 10)
        assertFalse(readiness.replacing(replacing))
        assertNull(readiness.beginReplacement())
        readiness.power(true, 20)
        assertFalse(readiness.awaitFrame(replacing, 30))
        assertFalse(readiness.rendered(replacing))
        assertNotNull(readiness.expiry(5_000_000_021))
    }
    @Test fun existingFiveSecondFirstFrameBoundaryIsUnchanged() {
        val readiness = VideoReadiness()
        readiness.awaitInitialFrame(100)
        assertNull(readiness.expiry(5_000_000_100))
        val expiry = readiness.expiry(5_000_000_101)!!
        assertTrue(readiness.claim(expiry))
        assertFalse(readiness.claim(expiry))
        assertNull(readiness.beginReplacement())
    }

    @Test fun replacingRetiresOldDeadlineAndOldRenderEpoch() {
        val readiness = VideoReadiness()
        val old = readiness.beginReplacement()!!
        assertTrue(readiness.awaitFrame(old, 0))
        val expired = readiness.expiry(28_000_000_000)!!
        val next = readiness.beginReplacement()!!
        assertNull(readiness.expiry(28_000_000_000))
        assertFalse(readiness.claim(expired))
        assertFalse(readiness.rendered(old))
        assertTrue(readiness.awaitFrame(next, 28_000_000_000))
        assertNull(readiness.expiry(33_000_000_000))
        assertTrue(readiness.rendered(next))
        assertTrue(readiness.ready)
        assertNull(readiness.expiry(100_000_000_000))
    }
    @Test fun replacementRetiresOldDecoderFailureAndCurrentFailureRetiresReplacement() {
        val readiness = VideoReadiness()
        val old = readiness.beginReplacement()!!
        assertTrue(readiness.awaitFrame(old, 0))
        assertTrue(readiness.rendered(old))
        val next = readiness.beginReplacement()!!
        assertFalse(readiness.claimFailure(old))
        assertTrue(readiness.awaitFrame(next, 10))
        assertFalse(readiness.claimFailure(old))
        assertTrue(readiness.claimFailure(next))
        assertNull(readiness.beginReplacement())
        assertFalse(readiness.rendered(next))
    }
}
