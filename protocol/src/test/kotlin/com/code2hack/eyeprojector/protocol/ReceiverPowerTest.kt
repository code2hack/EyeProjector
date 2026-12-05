package com.code2hack.eyeprojector.protocol

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.ByteArrayOutputStream
import org.junit.Assert.*
import org.junit.Test

class ReceiverPowerTest {
    @Test fun actualPowerFramesRoundTripIndependentlyOfPresentationAndWakeCommands() {
        for (awake in listOf(false, true)) {
            val original = ReceiverPower("current-stream", 17, awake)
            val output = ByteArrayOutputStream()
            Wire.writeFrame(DataOutputStream(output), Frame(Wire.RECEIVER_POWER, payload = original.bytes()))
            val frame = Wire.readFrame(DataInputStream(output.toByteArray().inputStream()))
            assertEquals(Wire.RECEIVER_POWER, frame.channel)
            assertEquals(original, ReceiverPower.from(frame.payload))
            assertThrows(Exception::class.java) { ReceiverPower.from(frame.payload + 0.toByte()) }
            assertThrows(Exception::class.java) { ReceiverPower.from(frame.payload.copyOf(frame.payload.size - 1)) }
        }
    }
}
