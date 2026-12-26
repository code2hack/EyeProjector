package com.code2hack.eyeprojector.protocol

import org.junit.Assert.*
import org.junit.Test
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.ByteArrayOutputStream

class PhoneInputTest {
    @Test fun dedicatedNavigationRoundTripsInMatchedWireVersion() {
        assertEquals((0..7).toList(), listOf(ReceiverInputKind.DOWN, ReceiverInputKind.MOVE, ReceiverInputKind.UP,
            ReceiverInputKind.CANCEL, ReceiverInputKind.SCROLL, ReceiverInputKind.PANEL, ReceiverInputKind.BACK,
            ReceiverInputKind.EXIT).map { it.ordinal })
        for ((kind, id) in listOf(ReceiverInputKind.HOME to 8, ReceiverInputKind.LOCK to 9)) {
            val event = ReceiverInput(kind, 19)
            assertEquals(id, event.bytes()[0].toInt())
            val b = ByteArrayOutputStream()
            Wire.writeFrame(DataOutputStream(b), Frame(Wire.RECEIVER_INPUT, payload = event.bytes()))
            val frame = Wire.readFrame(DataInputStream(b.toByteArray().inputStream()))
            assertEquals(event, ReceiverInput.from(frame.payload))
        }
        val home = Navigate(Navigation.CONTEXTUAL_HOME, Geometry(480, 640))
        assertEquals(-2, Navigation.CONTEXTUAL_HOME.keycode)
        assertEquals(home, Navigate.from(home.bytes()))
        assertEquals(listOf(4, 3, -2), Navigation.entries.take(3).map { it.keycode })
    }

    @Test fun sevenSemanticRolesRetainGestureIdentityAndTypedEdgeFacts() {
        val roles = listOf("TAP", "SCROLL_DOWN", "SCROLL_UP", "BACK", "HOME", "LOCK", "MODE")
        assertEquals(roles, PhoneHidAction.entries.map { it.name })
        for ((id, name) in roles.withIndex()) {
            // This edge is Phone Binder-local; both consumers update together.
            val payload = bytes {
                writeByte(id); writeByte(1); writeInt(7); writeInt(66); writeInt(23)
                writeLong(1234); writeLong(1299); writeInt(0)
                writeByte(PhoneHidGesture.Kind.SINGLE.ordinal); writeInt(1)
            }
            val edge = PhoneHidEdge.from(payload)
            assertEquals(name, edge.action.name)
            assertEquals(PhoneHidPhase.UP, edge.phase)
            assertEquals(39, payload.size)
            assertArrayEquals(payload, edge.bytes())
        }
    }

    @Test fun typedPointerPreservesActualFitAndFreshVersusHeldMapping() {
        val state = HeadPointerState(8, 20, true, true, 120f, 240f, Fit(20, 40, 240, 320), Geometry(480, 640))
        assertEquals(state, HeadPointerState.from(state.bytes()))
        assertEquals(Tap(200, 400, Geometry(480, 640)), state.target())
        val outside = state.copy(x = -50f, y = 900f)
        assertNull(outside.target())
        assertEquals(Tap(0, 638, Geometry(480, 640)), outside.target(held = true))
        val local = HeadPointerState(9, 21, true, false, 25f, 50f, null, null)
        assertEquals(local, HeadPointerState.from(local.bytes())); assertNull(local.target())
    }

    @Test fun phoneActualEdgesAreTypedLocalFactsAndCompletedUiHasNoHidFields() {
        val edge = PhoneHidEdge(PhoneHidAction.TAP, PhoneHidPhase.DOWN, 7, 66, 23, 1234, 1237)
        assertEquals(edge, PhoneHidEdge.from(edge.bytes()))
        assertTrue(edge.samePress(edge.copy(phase = PhoneHidPhase.UP, eventTimeMs = 1299)))
        assertFalse(edge.samePress(edge.copy(attachmentId = 8)))
        val ui = ReceiverInput(ReceiverInputKind.MOVE, 4, 99, 7f, 10f, heldMs = 23)
        assertEquals(ui, ReceiverInput.from(ui.bytes()))
        assertThrows(IllegalArgumentException::class.java) { HeadPointerState.from(stateBytesWithTrailingData()) }
        assertThrows(IllegalArgumentException::class.java) { PhoneHidEdge.from(edge.bytes() + 0.toByte()) }
        assertThrows(IllegalArgumentException::class.java) { ReceiverInput.from(ui.bytes() + 0.toByte()) }
    }

    @Test fun sharedCandidateCodecRetainsOriginalMapAndRejectsConflictingOrPartialRecords() {
        val base = PhoneHidEdge(PhoneHidAction.MODE, PhoneHidPhase.DOWN, 7, 66, 23, 1234, 1237)
        val candidates = linkedMapOf(PhoneHidAction.MODE to PhoneHidGesture.SINGLE,
            PhoneHidAction.HOME to PhoneHidGesture.clicks(2), PhoneHidAction.BACK to PhoneHidGesture.clicks(3))
        val edge = base.copy(bindings = candidates)
        assertEquals(PhoneHidAction.MODE,edge.candidates().actionsByGesture()[PhoneHidGesture.LONG])
        assertEquals(PhoneHidAction.MODE,base.candidates().actionsByGesture()[PhoneHidGesture.LONG])
        assertThrows(IllegalArgumentException::class.java) { base.copy(bindings = candidates + (PhoneHidAction.LOCK to PhoneHidGesture.LONG)) }
        assertEquals(edge, PhoneHidEdge.from(edge.bytes()))
        assertEquals(base, PhoneHidEdge.from(base.bytes()))
        assertFalse(edge.samePress(base)); assertTrue(edge.samePress(edge.copy(phase = PhoneHidPhase.UP)))
        for (length in 1 until edge.bytes().size - base.bytes().size) {
            assertThrows(IllegalArgumentException::class.java) { PhoneHidEdge.from(edge.bytes().copyOf(base.bytes().size + length)) }
        }
        assertThrows(IllegalArgumentException::class.java) { base.copy(bindings = candidates + (PhoneHidAction.LOCK to PhoneHidGesture.SINGLE)) }
        assertThrows(IllegalArgumentException::class.java) { base.copy(bindings = candidates + (PhoneHidAction.TAP to PhoneHidGesture.SINGLE)) }
        assertThrows(IllegalArgumentException::class.java) { base.copy(bindings = mapOf(PhoneHidAction.HOME to PhoneHidGesture.LONG)) }
        val duplicatedRole = base.bytes() + bytes {
            writeInt(2)
            repeat(2) { writeByte(PhoneHidAction.BACK.ordinal); writeByte(PhoneHidGesture.Kind.SINGLE.ordinal); writeInt(1) }
        }
        assertThrows(IllegalArgumentException::class.java) { PhoneHidEdge.from(duplicatedRole) }
    }

    private fun stateBytesWithTrailingData() = HeadPointerState(0, 0, false, false, 0f, 0f, null, null).bytes() + 0.toByte()

    @Test fun wireFifteenMatchesBothNewDirectionsAndRejectsThePriorHandshakes() {
        assertEquals(16, Wire.VERSION); assertEquals(15, Wire.HEAD_POINTER); assertEquals(16, Wire.RECEIVER_INPUT)
        assertEquals(14, Wire.TOUCH); assertEquals(3, Wire.TAP); assertEquals(8, Wire.SCROLL)
        val frames = listOf(Frame(Wire.HEAD_POINTER, payload = HeadPointerState(1, 2, false, false, 0f, 0f, null, null).bytes()),
            Frame(Wire.RECEIVER_INPUT, payload = ReceiverInput(ReceiverInputKind.PANEL, 1).bytes()))
        for (frame in frames) {
            val b = ByteArrayOutputStream(); Wire.writeFrame(DataOutputStream(b), frame)
            val decoded = Wire.readFrame(DataInputStream(b.toByteArray().inputStream()))
            assertEquals(frame.channel, decoded.channel); assertArrayEquals(frame.payload, decoded.payload)
        }
        for (revision in listOf(5, 6, 7, 8, 9, 10, 11)) {
            val old = bytes { writeInt(Wire.MAGIC); writeInt(revision); writeByte(Wire.STREAM) }
            assertThrows(IllegalArgumentException::class.java) { Wire.readRequest(DataInputStream(old.inputStream())) }
            val oldWelcome=bytes { writeInt(Wire.MAGIC);writeInt(revision);writeUTF(Wire.SCRCPY_VERSION);writeInt(Wire.H264) }
            assertThrows(IllegalArgumentException::class.java) { Wire.readWelcome(DataInputStream(oldWelcome.inputStream())) }
        }
        assertEquals(17,Wire.RECEIVER_USABILITY)
    }
}
