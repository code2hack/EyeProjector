package com.code2hack.eyeprojector.directrg

import com.code2hack.eyeprojector.protocol.AdbSetup.WirelessState
import org.junit.Assert.assertEquals
import org.junit.Test

class RokidAdbSwitchTest {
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
