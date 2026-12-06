package com.code2hack.eyeprojector.directhost

import com.code2hack.eyeprojector.protocol.ReceiverPower
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test

class ProjectionVideoPowerTest {
    @Test fun initialSleepAndWakeUseOnlyTheCurrentConnectionsNewerObservations() {
        val original = ProjectionVideoPower()
        assertFalse(original.interactive)
        assertTrue(original.observe(ReceiverPower("stream-one", 4, false)))
        assertTrue(original.takePause())
        assertFalse(original.observe(ReceiverPower("stream-one", 4, true)))
        assertFalse(original.observe(ReceiverPower("stream-one", 3, true)))
        assertFalse(original.observe(ReceiverPower("old-stream", 500, true)))
        assertFalse(original.interactive)
        assertTrue(original.observe(ReceiverPower("stream-one", 5, true)))
        val epoch = original.epoch
        assertTrue(original.permits(epoch))
        assertTrue(original.observe(ReceiverPower("stream-one", 6, true)))
        assertTrue(original.permits(epoch)) // Duplicate state must not discard codec configuration.
        val replacement = ProjectionVideoPower()
        assertTrue(replacement.observe(ReceiverPower("stream-two", 0, true)))
        original.retire()
        assertFalse(original.observe(ReceiverPower("stream-one", 7, false)))
        assertTrue(replacement.interactive)
    }

    @Test fun quickSleepWakeStillRetiresTheOldCodecEpoch() {
        val state = ProjectionVideoPower()
        state.observe(ReceiverPower("stream", 0, true))
        val original = state.epoch
        state.observe(ReceiverPower("stream", 1, false))
        state.observe(ReceiverPower("stream", 2, true))
        assertFalse(state.permits(original))
        assertFalse(state.permits(state.epoch))
        assertTrue(state.takePause()) // Producer must detach even if wake overtakes its next turn.
        assertTrue(state.permits(state.epoch))
        assertFalse(state.takePause())
    }

    @Test fun stopWhilePausedReleasesTheOriginalWaitWithoutWakingAReplacement() {
        val state = ProjectionVideoPower()
        state.observe(ReceiverPower("stream", 0, false))
        val entered = CountDownLatch(1)
        val ended = CountDownLatch(1)
        var resumed: Boolean? = null
        val thread = Thread { entered.countDown(); resumed = state.awaitWake(); ended.countDown() }
        thread.start()
        assertTrue(entered.await(1, TimeUnit.SECONDS))
        state.retire()
        assertTrue(ended.await(1, TimeUnit.SECONDS))
        thread.join(1000)
        assertEquals(false, resumed)
        assertFalse(state.interactive)
    }
}
