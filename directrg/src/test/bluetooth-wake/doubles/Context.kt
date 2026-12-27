package android.content

import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothDevice
import android.content.pm.PackageManager
import android.os.PowerManager
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

open class Context(val adapter: BluetoothAdapter) {
    lateinit var filesDir: java.io.File
    val applicationContext get() = this
    val packageName = "fixture"
    val power = PowerManager()
    val launches = CopyOnWriteArrayList<Intent>()
    var permitted = false
    private val preferences = SharedPreferences()
    private var receiver: BroadcastReceiver? = null

    fun checkSelfPermission(name: String) = if (permitted) PackageManager.PERMISSION_GRANTED else -1
    fun <T> getSystemService(type: Class<T>): T = type.cast(if (type == PowerManager::class.java) power else BluetoothManager(adapter))
    fun startActivity(intent: Intent) { launches.add(intent) }
    fun getSharedPreferences(name: String, mode: Int) = preferences
    fun registerReceiver(value: BroadcastReceiver, filter: IntentFilter, flags: Int) { receiver = value }
    fun unregisterReceiver(value: BroadcastReceiver) { check(receiver === value); receiver = null }
    fun changeAdapter(enabled: Boolean) {
        adapter.isEnabled = enabled
        val state = if (enabled) BluetoothAdapter.STATE_ON else 10
        receiver!!.onReceive(this, Intent(BluetoothAdapter.ACTION_STATE_CHANGED).putExtra(BluetoothAdapter.EXTRA_STATE, state))
    }
    fun acl(device: BluetoothDevice, connected: Boolean) {
        val action = if (connected) BluetoothDevice.ACTION_ACL_CONNECTED else BluetoothDevice.ACTION_ACL_DISCONNECTED
        receiver!!.onReceive(this, Intent(action).putExtra(BluetoothDevice.EXTRA_DEVICE, device))
    }
    companion object { const val MODE_PRIVATE = 0; const val RECEIVER_EXPORTED = 2 }
}

class SharedPreferences {
    private val values = ConcurrentHashMap<String, String>()
    fun getString(key: String, fallback: String?) = values[key] ?: fallback
    fun edit() = Editor()
    inner class Editor {
        fun putString(key: String, value: String) = apply { values[key] = value }
        fun clear() = apply { values.clear() }
        fun apply() = Unit
    }
}

abstract class BroadcastReceiver { abstract fun onReceive(context: Context, intent: Intent) }
class IntentFilter(action: String) { fun addAction(action: String) = Unit }
class Intent(val action: String? = null) {
    constructor(context: Context, type: Class<*>) : this()
    private val extras = mutableMapOf<String, Any?>()
    fun putExtra(key: String, value: Any?) = apply { extras[key] = value }
    fun getStringExtra(key: String) = extras[key] as? String
    fun getLongExtra(key: String, default: Long) = extras[key] as? Long ?: default
    fun getIntExtra(key: String, default: Int) = extras[key] as? Int ?: default
    @Suppress("UNCHECKED_CAST")
    fun <T> getParcelableExtra(key: String) = extras[key] as? T
    fun addFlags(value: Int) = this
    companion object {
        const val FLAG_ACTIVITY_NEW_TASK = 1
        const val FLAG_ACTIVITY_SINGLE_TOP = 2
        const val FLAG_ACTIVITY_CLEAR_TOP = 4
    }
}
