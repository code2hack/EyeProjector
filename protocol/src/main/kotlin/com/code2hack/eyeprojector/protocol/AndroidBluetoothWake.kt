package com.code2hack.eyeprojector.protocol

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothSocket
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Handler
import android.os.Looper
import android.os.Build
import android.util.Log
import java.io.Closeable
import java.util.UUID
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.Executors

/** The only outbound target is the bond explicitly chosen for the current EyeProjector pin. */
@SuppressLint("MissingPermission") // Every operation checks CONNECT and can still fail if Android revokes it.
class AndroidBluetoothWake(context: Context, private val store: PeerStore) : Closeable {
    private val app = context.applicationContext
    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()
    private val preferences = app.getSharedPreferences("bluetooth-wake", Context.MODE_PRIVATE)
    private val observers = CopyOnWriteArraySet<() -> Unit>()
    private val changes = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == BluetoothAdapter.ACTION_STATE_CHANGED) {
                enabled = intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR) == BluetoothAdapter.STATE_ON
                changed()
                return
            }
            if (!permitted()) return
            @Suppress("DEPRECATION") // The receiver also runs on API 32.
            val device = intent.getParcelableExtra<BluetoothDevice>(BluetoothDevice.EXTRA_DEVICE) ?: return
            if (device.address != preferences.getString("address", null)) return
            if (intent.action == BluetoothDevice.ACTION_BOND_STATE_CHANGED) {
                changed()
                return
            }
            if (Build.VERSION.SDK_INT >= 33 &&
                intent.getIntExtra(BluetoothDevice.EXTRA_TRANSPORT, BluetoothDevice.TRANSPORT_BREDR) == BluetoothDevice.TRANSPORT_LE) return
            aclChanged(intent.action == BluetoothDevice.ACTION_ACL_CONNECTED)
        }
    }

    var changed: () -> Unit = {}
    var aclChanged: (Boolean) -> Unit = {}
    var enabled = true
        private set
    private var registered = false
    @Volatile var status = "Bluetooth wake"
        private set

    fun watch() {
        if (registered) return
        val filter = IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED).apply {
            addAction(BluetoothDevice.ACTION_BOND_STATE_CHANGED)
            addAction(BluetoothDevice.ACTION_ACL_CONNECTED)
            addAction(BluetoothDevice.ACTION_ACL_DISCONNECTED)
        }
        registered = runCatching { app.registerReceiver(changes, filter, Context.RECEIVER_EXPORTED) }.isSuccess
    }

    fun observe(observer: () -> Unit) {
        observers.add(observer)
        observer()
    }

    fun remove(observer: () -> Unit) {
        observers.remove(observer)
    }

    fun permitted() = app.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED

    fun event(code: String) {
        Log.i("EyeProjectorWake", code)
        status = when (code) {
            "PERMISSION_REQUIRED" -> "Allow Nearby devices for Bluetooth wake"
            "ADAPTER_OFF" -> "Bluetooth off · Wi-Fi wake"
            "BOND_REQUIRED" -> "Choose paired glasses for Bluetooth wake"
            "LISTENING" -> "Bluetooth wake · Waiting for Phone"
            "CONNECTED", "BT_ACK", "BT_ACCEPTED" -> "Bluetooth wake · Connected"
            "CONNECT_FAILED", "WAKE_FAILED", "TIMEOUT", "CONNECT_TIMEOUT", "LINK_LOST" -> "Bluetooth unavailable · Wi-Fi wake"
            "LISTEN_FAILED" -> "Bluetooth unavailable · Tap to retry"
            "DISCONNECTED" -> "Bluetooth wake · Waiting for Phone"
            "SELECTED" -> "Bluetooth wake · Glasses selected"
            "STOPPED" -> "Bluetooth wake · Standby"
            else -> return
        }
        main.post { observers.forEach { it() } }
    }

    private fun adapter(): BluetoothAdapter {
        if (!permitted()) {
            event("PERMISSION_REQUIRED")
            throw SecurityException()
        }
        val adapter = app.getSystemService(BluetoothManager::class.java)?.adapter
        if (adapter?.isEnabled != true) {
            event("ADAPTER_OFF")
            error("Bluetooth unavailable")
        }
        return adapter
    }

    fun open(): BluetoothWakeSocket {
        val adapter = adapter()
        val peer = store.pairedPeer()
        val address = preferences.getString("address", null)
        val device = if (peer != null && peer.identityId == preferences.getString("peer", null))
            adapter.bondedDevices.singleOrNull { it.address == address && it.bondState == BluetoothDevice.BOND_BONDED }
        else null
        if (device == null) {
            event("BOND_REQUIRED")
            error("No selected bond")
        }
        return Socket(device.createRfcommSocketToServiceRecord(SERVICE))
    }

    fun listen(): BluetoothWakeListener {
        val server = adapter().listenUsingRfcommWithServiceRecord("EyeProjector wake", SERVICE)
        return object : BluetoothWakeListener {
            override fun accept() = Socket(server.accept())
            override fun close() = server.close()
        }
    }

    private inner class Socket(private val socket: BluetoothSocket) : BluetoothWakeSocket {
        override val input get() = socket.inputStream
        override val output get() = socket.outputStream
        override val connected get() = socket.isConnected
        override fun connect() = socket.connect()
        override fun bonded(): Boolean = permitted() && socket.remoteDevice.bondState == BluetoothDevice.BOND_BONDED &&
            adapter().bondedDevices.contains(socket.remoteDevice)
        override fun close() = socket.close()
    }

    /** Display names help the user choose. Neither a name nor a bond grants wake authority. */
    fun choices(show: (List<Choice>) -> Unit) {
        worker.execute {
            val result = runCatching {
                val revision = store.pairingRevision()
                val peer = requireNotNull(store.pairedPeer())
                adapter().bondedDevices.filter { it.bondState == BluetoothDevice.BOND_BONDED }.map { device ->
                    val label = device.name ?: "Bluetooth device"
                    val address = device.address
                    Choice("$label · " + address.takeLast(5)) {
                        if (revision == store.pairingRevision() && permitted()) {
                            preferences.edit().putString("peer", peer.identityId).putString("address", address).apply()
                            event("SELECTED")
                            changed()
                        }
                    }
                }
            }.getOrNull()
            if (result != null) {
                if (result.isEmpty()) event("BOND_REQUIRED")
                main.post { show(result) }
            }
        }
    }

    class Choice(val label: String, val select: () -> Unit)

    fun forget() {
        preferences.edit().clear().apply()
        changed()
    }

    override fun close() {
        if (registered) app.unregisterReceiver(changes)
        worker.shutdownNow()
        observers.clear()
    }

    private companion object {
        val SERVICE: UUID = UUID.fromString("6e74615e-5341-4f85-8909-88d5ad722333")
    }
}
