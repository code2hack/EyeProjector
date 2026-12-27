package com.code2hack.eyeprojector.protocol

import java.net.Socket

/** The test uses the real STATUS codecs without starting discovery or a LAN listener. */
class LanPairing(store: PeerStore, role: PeerRole, changed: () -> Unit, control: (Socket) -> Unit) {
    fun start() = Unit
}
