package com.code2hack.eyeprojector.directhost.adb

import com.code2hack.eyeprojector.protocol.AdbSetup
import java.net.InetAddress
import org.junit.Assert.*
import org.junit.Test

class PhoneAdbRequestsTest {
    @Test fun onlyOriginalPairedPeerAndCurrentPanelCanPublishEndpoints() {
        val requests = PhoneAdbRequests()
        val host = InetAddress.getLoopbackAddress()
        val first = requests.begin("rokid-A")
        val old = AdbSetup.Report(first, host, 41057, AdbSetup.WirelessState.ENABLED)
        assertNull(requests.exchange("rokid-B", host, old))
        assertEquals(AdbSetup.Request(first), requests.exchange("rokid-A", host, old))
        assertEquals(41057, requests.latest(first)!!.report.connectPort)
        assertEquals(host, requests.latest(first)!!.report.address)
        requests.pairing(first, true)
        assertEquals(AdbSetup.Request(first, true), requests.exchange("rokid-A", host, old))
        val next = requests.begin("rokid-A")
        requests.pairing(first, true)
        requests.end(first)
        assertEquals(AdbSetup.Request(next), requests.exchange("rokid-A", host, old))
        assertNull(requests.latest(next))
        requests.clear()
        assertFalse(requests.active(next))
        assertNull(requests.exchange("rokid-A", host, null))
    }
}

