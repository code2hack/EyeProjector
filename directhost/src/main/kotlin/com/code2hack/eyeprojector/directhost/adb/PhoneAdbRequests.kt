package com.code2hack.eyeprojector.directhost.adb

import com.code2hack.eyeprojector.protocol.AdbSetup
import java.net.InetAddress
import java.util.UUID

/** Only the active Phone panel can ask its already-paired receiver to start wireless debugging. */
internal class PhoneAdbRequests : AdbSetup.Phone {
    data class Endpoint(val address: InetAddress, val report: AdbSetup.Report)
    private data class Panel(val peer: String, val request: AdbSetup.Request)
    private var panel: Panel? = null
    private var endpoint: Endpoint? = null

    @Synchronized fun begin(peer: String): UUID {
        val request = AdbSetup.Request(UUID.randomUUID())
        panel = Panel(peer, request)
        endpoint = null
        return request.id
    }

    @Synchronized override fun exchange(peer: String, address: InetAddress, report: AdbSetup.Report?): AdbSetup.Request? {
        val active = panel?.takeIf { it.peer == peer } ?: return null
        endpoint = report?.takeIf { it.id == active.request.id }?.let { Endpoint(address, it) }
        return active.request
    }

    @Synchronized fun latest(id: UUID): Endpoint? = endpoint?.takeIf { it.report.id == id }
    @Synchronized fun pairing(id: UUID, open: Boolean) {
        val original = panel?.takeIf { it.request.id == id } ?: return
        panel = original.copy(request = original.request.copy(openPairingPage = open))
    }
    @Synchronized fun active(id: UUID): Boolean = panel?.request?.id == id
    @Synchronized fun end(id: UUID) { if (panel?.request?.id == id) clear() }
    @Synchronized fun clear() { panel = null; endpoint = null }
}

