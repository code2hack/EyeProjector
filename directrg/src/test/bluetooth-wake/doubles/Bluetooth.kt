package android.bluetooth

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger

/** Two app endpoints with independent grants and bonds. Only the selected bond can open the local link. */
class Radio {
    @Volatile var listener: ServerSocket? = null
    val connects = AtomicInteger()
    val writes = AtomicInteger()
    @Volatile var stall: CountDownLatch? = null
    @Volatile var dropReceipt = false
    @Volatile var corruptReceipt = false
    @Volatile var oldPeer = false
    @Volatile var incomingBonded = true
    val phone = BluetoothDevice(this, "11:11:11:11:11:11", "Phone")
    val glasses = BluetoothDevice(this, "22:22:22:22:22:22", "Glasses")
    val accessory = BluetoothDevice(this, "33:33:33:33:33:33", "Glasses")
    val sender = BluetoothAdapter(this, mutableSetOf(glasses, accessory))
    val receiver = BluetoothAdapter(this, mutableSetOf(phone))
}

class BluetoothManager(val adapter: BluetoothAdapter)
class BluetoothAdapter(val radio: Radio, val bondedDevices: MutableSet<BluetoothDevice>) {
    @Volatile var isEnabled = true

    fun listenUsingRfcommWithServiceRecord(name: String, uuid: UUID): BluetoothServerSocket {
        check(isEnabled)
        val listener = ServerSocket(0, 1, InetAddress.getLoopbackAddress())
        radio.listener = listener
        return BluetoothServerSocket(radio, listener)
    }

    companion object {
        const val ACTION_STATE_CHANGED = "state"
        const val EXTRA_STATE = "adapter"
        const val STATE_ON = 12
        const val ERROR = -1
    }
}

class BluetoothDevice(private val radio: Radio, val address: String, val name: String) {
    var bondState = BOND_BONDED
    var contacts = 0

    fun createRfcommSocketToServiceRecord(uuid: UUID): BluetoothSocket {
        contacts++
        check(this === radio.glasses)
        return BluetoothSocket(radio, this, Socket(), false)
    }

    companion object {
        const val BOND_BONDED = 12
        const val ACTION_BOND_STATE_CHANGED = "bond"
        const val ACTION_ACL_CONNECTED = "connected"
        const val ACTION_ACL_DISCONNECTED = "disconnected"
        const val EXTRA_DEVICE = "device"
        const val EXTRA_TRANSPORT = "transport"
        const val TRANSPORT_LE = 2
        const val TRANSPORT_BREDR = 1
    }
}

class BluetoothServerSocket(private val radio: Radio, private val listener: ServerSocket) {
    fun accept(): BluetoothSocket {
        val accepted = listener.accept()
        if (!radio.incomingBonded) radio.phone.bondState = 0
        return BluetoothSocket(radio, radio.phone, accepted, true)
    }
    fun close() {
        listener.close()
        if (radio.listener === listener) radio.listener = null
    }
}

class BluetoothSocket(
    private val radio: Radio,
    val remoteDevice: BluetoothDevice,
    private val socket: Socket,
    private val incoming: Boolean,
) {
    private var sent = 0
    val isConnected get() = socket.isConnected && !socket.isClosed
    val inputStream get() = socket.getInputStream()
    val outputStream = object : OutputStream() {
        override fun write(value: Int) = error("Expected a complete frame")
        override fun write(bytes: ByteArray, offset: Int, length: Int) {
            radio.writes.incrementAndGet()
            sent++
            if (incoming && sent > 2 && radio.dropReceipt) return
            val frame = bytes.copyOfRange(offset, offset + length)
            if (incoming && sent > 2 && radio.corruptReceipt) frame[frame.lastIndex] = (frame.last().toInt() xor 1).toByte()
            socket.getOutputStream().write(frame)
        }
    }

    fun connect() {
        radio.connects.incrementAndGet()
        radio.stall?.await()
        if (radio.oldPeer) throw IOException("Service unavailable")
        val listener = radio.listener ?: throw IOException("No listener")
        socket.connect(listener.localSocketAddress)
    }

    fun close() = socket.close()
}
