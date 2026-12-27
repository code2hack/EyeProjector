package com.code2hack.eyeprojector.directrg

import com.code2hack.eyeprojector.protocol.AdbSetup.WirelessState
import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.UUID

class RokidAdbSwitchTest {
    @Test fun onlyTheCurrentWakeCheckRefreshesTheListenerWhenAccessIsGranted() {
        val id = UUID.randomUUID()
        var refreshes = 0
        val request = AdbWakeRequest(id) { refreshes++ }
        assertEquals(id.toString(), request.reply(null) { error("Plain identity check") })
        assertEquals(id.toString(), request.reply(UUID.randomUUID().toString()) { error("Stale request") })
        assertEquals("$id:missing", request.reply(id.toString()) { false })
        assertEquals(0, refreshes)
        assertEquals("$id:granted", request.reply(id.toString()) { true })
        assertEquals(1, refreshes)
    }

    @Test fun anEnabledReceiverSkipsTheWrite() {
        assertEquals(WirelessState.ENABLED, requestWirelessDebugging(true) { error("Unexpected write") })
    }

    @Test fun aSuccessfulWriteReportsTheRequestBeforeAnEndpointExists() {
        var calls = 0
        assertEquals(WirelessState.ENABLE_REQUESTED, requestWirelessDebugging(false) { calls++; true })
        assertEquals(1, calls)
    }

    @Test fun deniedOrRejectedWritesReturnTheActualOutcome() {
        assertEquals(WirelessState.PERMISSION_REQUIRED,
            requestWirelessDebugging(null) { throw SecurityException() })
        assertEquals(WirelessState.ENABLE_FAILED, requestWirelessDebugging(false) { false })
        assertEquals(WirelessState.ENABLE_FAILED, requestWirelessDebugging(null) { throw IllegalStateException() })
    }
}
