package com.code2hack.eyeprojector.protocol

import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.InetAddress
import java.util.UUID

/** Optional extension of a mutually authenticated session-control exchange, available before video. */
object AdbSetup {
    internal const val ALPN = "eyeprojector-adb-setup/1"

    data class Request(val id: UUID, val openSettings: Boolean)
    enum class SettingsState { DISCOVERY, OPEN_RECEIVER, SETTINGS_OPEN, SETTINGS_UNAVAILABLE }
    data class Report(val id: UUID, val pairingPort: Int, val connectPort: Int, val settings: SettingsState)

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

    internal fun writeReport(out: DataOutputStream, report: Report?) {
        out.writeBoolean(report != null)
        if (report != null) {
            require(report.pairingPort in 0..65535 && report.connectPort in 0..65535)
            out.uuid(report.id)
            out.writeShort(report.pairingPort)
            out.writeShort(report.connectPort)
            out.writeByte(report.settings.ordinal)
        }
        out.flush()
    }

    internal fun readReport(input: DataInputStream): Report? = if (input.readBoolean())
        Report(input.uuid(), input.readUnsignedShort(), input.readUnsignedShort(),
            SettingsState.entries[input.readUnsignedByte()]) else null

    internal fun writeRequest(out: DataOutputStream, request: Request?) {
        out.writeBoolean(request != null)
        if (request != null) {
            out.uuid(request.id)
            out.writeBoolean(request.openSettings)
        }
        out.flush()
    }

    internal fun readRequest(input: DataInputStream): Request? =
        if (input.readBoolean()) Request(input.uuid(), input.readBoolean()) else null
}

