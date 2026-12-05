package com.code2hack.eyeprojector.protocol

import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.InetAddress
import java.util.UUID

/** Optional extension of a mutually authenticated session-control exchange, available before video. */
object AdbSetup {
    internal const val ALPN = "eyeprojector-adb-setup/3"
    internal const val SWITCH_ALPN = "eyeprojector-adb-setup/2"
    internal const val SETTINGS_ALPN = "eyeprojector-adb-setup/1"

    data class Request(val id: UUID, val openPairingPage: Boolean = false)
    enum class WirelessState { ENABLED, ENABLE_REQUESTED, PERMISSION_REQUIRED, ENABLE_FAILED }
    enum class PairingPage { IDLE, OPEN_RECEIVER, REQUESTED, UNAVAILABLE, UNSUPPORTED }
    data class Report(val id: UUID, val address: InetAddress, val connectPort: Int,
                      val wireless: WirelessState, val pairingPort: Int = 0,
                      val pairingPage: PairingPage = PairingPage.IDLE)

    interface Receiver {
        fun report(peer: String, localAddress: InetAddress): Report?
        fun requested(peer: String, request: Request?)
    }
    fun interface Phone {
        fun exchange(peer: String, address: InetAddress, report: Report?): Request?
    }

    private fun DataOutputStream.uuid(id: UUID) {
        writeLong(id.mostSignificantBits)
        writeLong(id.leastSignificantBits)
    }
    private fun DataInputStream.uuid() = UUID(readLong(), readLong())

    internal fun writeReport(out: DataOutputStream, report: Report?, pairing: Boolean = true) {
        out.writeBoolean(report != null)
        if (report != null) {
            require(report.connectPort in 0..65535)
            out.uuid(report.id)
            val address = report.address.address
            out.writeByte(address.size)
            out.write(address)
            out.writeShort(report.connectPort)
            out.writeByte(report.wireless.ordinal)
            if (pairing) {
                require(report.pairingPort in 0..65535)
                out.writeShort(report.pairingPort)
                out.writeByte(report.pairingPage.ordinal)
            }
        }
        out.flush()
    }

    internal fun readReport(input: DataInputStream, pairing: Boolean = true): Report? {
        if (!input.readBoolean()) return null
        val id = input.uuid()
        val length = input.readUnsignedByte()
        require(length == 4 || length == 16)
        val address = InetAddress.getByAddress(ByteArray(length).also(input::readFully))
        val port = input.readUnsignedShort()
        val wireless = WirelessState.entries[input.readUnsignedByte()]
        return if (pairing) Report(id, address, port, wireless, input.readUnsignedShort(),
            PairingPage.entries[input.readUnsignedByte()])
        else Report(id, address, port, wireless, pairingPage = PairingPage.UNSUPPORTED)
    }

    internal fun writeRequest(out: DataOutputStream, request: Request?, pairing: Boolean = true) {
        out.writeBoolean(request != null)
        if (request != null) {
            out.uuid(request.id)
            if (pairing) out.writeBoolean(request.openPairingPage)
        }
        out.flush()
    }

    internal fun readRequest(input: DataInputStream, pairing: Boolean = true): Request? =
        if (input.readBoolean()) Request(input.uuid(), pairing && input.readBoolean()) else null

    // Older peers frame these fields around the normal projection exchange. Drain their original
    // message and send an empty response so either APK can be updated first without opening Settings.
    internal fun discardSettingsRequest(input: DataInputStream) {
        if (input.readBoolean()) { input.uuid(); input.readBoolean() }
    }
    internal fun discardSettingsReport(input: DataInputStream) {
        if (input.readBoolean()) { input.uuid(); input.readUnsignedShort(); input.readUnsignedShort(); input.readUnsignedByte() }
    }
}

