package com.code2hack.eyeprojector.directrg

import android.view.Surface
import com.code2hack.eyeprojector.protocol.*
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Actual original stream writer/readiness; Android PowerManager and transport are modeled. */
class ReceiverPowerTest {
    @get:Rule val temporary = TemporaryFolder()
    private fun field(s: ProjectionSession, name: String) = s.javaClass.getDeclaredField(name).apply { isAccessible = true }
    private fun drain(s: ProjectionSession) {
        val lane = field(s, "scaleControls").get(s) as OrderedControlDispatcher
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
        while (lane.snapshot().let { it.pending > 0 || it.inFlight > 0 } && System.nanoTime() < deadline) Thread.yield()
        assertEquals(0L, lane.snapshot().pending + lane.snapshot().inFlight)
    }
    private fun frames(bytes: ByteArrayOutputStream) = DataInputStream(bytes.toByteArray().inputStream()).use { input ->
        buildList { while (input.available() > 0) add(Wire.readFrame(input)) }
    }
    @Test fun writerKeepsSleepThenWakeEvenWhenBothWaitBehindAnEarlierWrite() {
        val bytes = ByteArrayOutputStream()
        ProjectionSession(temporary.root, Surface(), { _, _ -> }, { _, _ -> }).use { session ->
            field(session, "output").set(session, DataOutputStream(bytes))
            field(session, "controlReady").set(session, true)
            synchronized(field(session, "outputLock").get(session)) {
                session.power(false)
                session.power(true)
            }
            drain(session)
            val facts = frames(bytes).filter { it.channel == Wire.RECEIVER_POWER }.map { ReceiverPower.from(it.payload) }
            assertEquals(listOf(false, true), facts.map { it.interactive })
            assertEquals(1, facts.map { it.connection }.distinct().size)
            assertEquals(facts.map { it.revision }.sorted().distinct(), facts.map { it.revision })
        }
    }
    @Test fun reconnectSamplesItsOwnInitialStateWithoutReusingAnOldConnectionIdentity() {
        val facts = listOf(false, true).map { awake ->
            val bytes = ByteArrayOutputStream()
            ProjectionSession(temporary.newFolder(), Surface(), { _, _ -> }, { _, _ -> }, interactiveState = { awake }).use { session ->
                field(session, "output").set(session, DataOutputStream(bytes))
                field(session, "controlReady").set(session, true)
                session.power(awake); drain(session)
                frames(bytes).first { it.channel == Wire.RECEIVER_POWER }.let { ReceiverPower.from(it.payload) }
            }
        }
        assertEquals(listOf(false, true), facts.map { it.interactive })
        assertNotEquals(facts[0].connection, facts[1].connection)
    }

    @Test fun confirmedSleepCancelsPendingControlsAndWakeDoesNotReplayThem() {
        val bytes = ByteArrayOutputStream()
        val geometry = Geometry(100, 100)
        ProjectionSession(temporary.root, Surface(), { _, _ -> }, { _, _ -> }).use { session ->
            field(session, "output").set(session, DataOutputStream(bytes))
            field(session, "controlReady").set(session, true)
            field(session, "geometry").set(session, geometry)
            val readiness = field(session, "videoReadiness").get(session) as VideoReadiness
            readiness.rendered(readiness.awaitInitialFrame(0)!!)
            val tap = Tap(2, 2, geometry)
            synchronized(field(session, "outputLock").get(session)) {
                assertTrue(session.tap(tap, 100))
                assertTrue(session.tap(tap, 60_100))
                session.power(false)
                assertFalse(session.tap(tap, 60_101))
                session.power(true)
                assertFalse(session.tap(tap, 60_102)) // Old decoder is still present.
            }
            drain(session)
            assertTrue(frames(bytes).count { it.channel == Wire.TAP } <= 1) // One prior write can already be in flight.
            val controls = field(session, "controls").get(session) as OrderedControlDispatcher
            assertTrue(controls.snapshot().canceled >= 1)
            assertEquals(0L, controls.snapshot().pending)
        }
    }
}
