package com.code2hack.eyeprojector.protocol

import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.InetAddress
import java.util.UUID

/** Optional extension of a mutually authenticated session-control exchange, available before video. */
object AdbSetup {
    internal const val ALPN = "eyeprojector-adb-setup/2"
    internal const val SETTINGS_ALPN = "eyeprojector-adb-setup/1"

    data class Request(val id: UUID)
    enum class WirelessState { ENABLED, ENABLE_REQUESTED, PERMISSION_REQUIRED, ENABLE_FAILED }
    data class Report(val id: UUID, val address: InetAddress, val connectPort: Int,
                      val wireless: WirelessState)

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
            require(report.connectPort in 0..65535)
            out.uuid(report.id)
            val address = report.address.address
            out.writeByte(address.size)
            out.write(address)
            out.writeShort(report.connectPort)
            out.writeByte(report.wireless.ordinal)
        }
        out.flush()
    }

    internal fun readReport(input: DataInputStream): Report? {
        if (!input.readBoolean()) return null
        val id = input.uuid()
        val length = input.readUnsignedByte()
        require(length == 4 || length == 16)
        val address = InetAddress.getByAddress(ByteArray(length).also(input::readFully))
        return Report(id, address, input.readUnsignedShort(),
            WirelessState.entries[input.readUnsignedByte()])
    }

    internal fun writeRequest(out: DataOutputStream, request: Request?) {
        out.writeBoolean(request != null)
        if (request != null) out.uuid(request.id)
        out.flush()
    }

    internal fun readRequest(input: DataInputStream): Request? =
        if (input.readBoolean()) Request(input.uuid()) else null

    // Older peers frame these fields around the normal projection exchange. Drain their original
    // message and send an empty response so either APK can be updated first without opening Settings.
    internal fun discardSettingsRequest(input: DataInputStream) {
        if (input.readBoolean()) { input.uuid(); input.readBoolean() }
    }
    internal fun discardSettingsReport(input: DataInputStream) {
        if (input.readBoolean()) { input.uuid(); input.readUnsignedShort(); input.readUnsignedShort(); input.readUnsignedByte() }
    }
}

