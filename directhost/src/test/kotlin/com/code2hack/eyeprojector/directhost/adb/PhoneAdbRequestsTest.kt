package com.code2hack.eyeprojector.directhost.adb

import com.code2hack.eyeprojector.protocol.AdbSetup
import java.net.InetAddress
import org.junit.Assert.*
import org.junit.Test

class PhoneAdbRequestsTest {
    @Test fun onlyOriginalPairedPeerAndCurrentPanelCanPublishEndpoints() {
        val requests = PhoneAdbRequests()
        val host = InetAddress.getLoopbackAddress()
        val first = requests.begin("rokid-A", true)
        val old = AdbSetup.Report(first, 37291, 41057, AdbSetup.SettingsState.SETTINGS_OPEN)
        assertNull(requests.exchange("rokid-B", host, old))
        assertEquals(AdbSetup.Request(first, true), requests.exchange("rokid-A", host, old))
        assertEquals(41057, requests.latest(first)!!.report.connectPort)
        val next = requests.begin("rokid-A", false)
        requests.end(first)
        assertEquals(AdbSetup.Request(next, false), requests.exchange("rokid-A", host, old))
        assertNull(requests.latest(next))
        requests.clear()
        assertFalse(requests.active(next))
        assertNull(requests.exchange("rokid-A", host, null))
    }
}

