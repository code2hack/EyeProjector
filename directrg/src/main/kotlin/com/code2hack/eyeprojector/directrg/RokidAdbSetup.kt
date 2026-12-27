package com.code2hack.eyeprojector.directrg

import android.Manifest
import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import com.code2hack.eyeprojector.protocol.AdbSetup
import java.io.Closeable
import java.net.InetAddress
import java.net.NetworkInterface
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** The optional wake check belongs to the same live request as the identity reply. */
internal class AdbWakeRequest(val id: UUID, private val refresh: () -> Unit) {
    fun reply(wakeRequest: String?, permitted: () -> Boolean): String {
        if (wakeRequest != id.toString()) return id.toString()
        if (!permitted()) return "$id:missing"
        refresh()
        return "$id:granted"
    }
}

/** An authorized ADB shell can identify the receiver from its current paired setup request. */
class AdbSetupIdentityReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION) return
        val request = activeRequest ?: return
        val reply = request.reply(intent.getStringExtra("wakeRequest")) {
            context.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
        }
        setResult(Activity.RESULT_OK, reply, null)
    }
    companion object {
        const val ACTION = "com.code2hack.eyeprojector.directrg.ADB_SETUP_IDENTITY"
        @Volatile internal var activeRequest: AdbWakeRequest? = null
    }
}

internal fun requestWirelessDebugging(enabled: Boolean?, enable: () -> Boolean): AdbSetup.WirelessState {
    if (enabled == true) return AdbSetup.WirelessState.ENABLED
    return try {
        if (enable()) AdbSetup.WirelessState.ENABLE_REQUESTED else AdbSetup.WirelessState.ENABLE_FAILED
    } catch (_: SecurityException) {
        AdbSetup.WirelessState.PERMISSION_REQUIRED
    } catch (_: RuntimeException) {
        AdbSetup.WirelessState.ENABLE_FAILED
    }
}

/** The authenticated control request is handled by the Receiver service even while it projects. */
internal class RokidAdbSetup(
    private val context: Context,
    private val openWirelessDebugging: () -> Boolean,
    private val refreshBluetoothWake: () -> Unit,
) : AdbSetup.Receiver, Closeable {
    private val main = Handler(Looper.getMainLooper())
    private val nsd = context.getSystemService(NsdManager::class.java)
    private var closed = false
    private var current: UUID? = null
    private var owner: String? = null
    private var wireless = AdbSetup.WirelessState.ENABLE_REQUESTED
    private val portReader = Executors.newSingleThreadExecutor()
    private var readingPort = false
    private var localPort = 0
    private var page = AdbSetup.PairingPage.IDLE
    val pairingPageRequested: Boolean get() = page == AdbSetup.PairingPage.REQUESTED
    private val listeners = mutableMapOf<String, NsdManager.DiscoveryListener>()
    private data class Service(val type: String, val name: String)
    private val services = mutableMapOf<Service, NsdServiceInfo>()
    private val pending = ArrayDeque<Pair<Service, NsdServiceInfo>>()
    private data class Port(val type: String, val localInterface: String, val number: Int)
    private val ports = mutableMapOf<Service, Port>()
    private var resolving = false
    private val expire = Runnable { clearRequest() }
    private data class Snapshot(val peer: String, val id: UUID, val wireless: AdbSetup.WirelessState,
                                val localPort: Int, val ports: List<Port>, val page: AdbSetup.PairingPage)
    @Volatile private var snapshot: Snapshot? = null

    override fun report(peer: String, localAddress: InetAddress): AdbSetup.Report? {
        val current = snapshot?.takeIf { it.peer == peer } ?: return null
        val network = runCatching { NetworkInterface.getByInetAddress(localAddress)?.name }.getOrNull()
        fun port(type: String) = current.ports.firstOrNull { it.type == type && it.localInterface == network }?.number ?: 0
        val connect = when {
            current.wireless == AdbSetup.WirelessState.ENABLE_FAILED -> 0
            current.localPort > 0 -> current.localPort
            else -> port(CONNECT)
        }
        val state = if (connect != 0) AdbSetup.WirelessState.ENABLED else current.wireless
        return AdbSetup.Report(current.id, localAddress, connect, state, port(PAIR), current.page)
    }

    override fun requested(peer: String, request: AdbSetup.Request?) {
        main.post {
            if (closed || (current == null && request == null)) return@post
            if (owner != peer || request?.id != current) {
                clearRequest()
                if (request != null) {
                    owner = peer
                    current = request.id
                    AdbSetupIdentityReceiver.activeRequest = AdbWakeRequest(request.id, refreshBluetoothWake)
                    wireless = requestWirelessDebugging(wirelessEnabled()) {
                        Settings.Global.putInt(context.contentResolver, "adb_wifi_enabled", 1)
                    }
                    discover(CONNECT)
                    publish()
                }
            } else if (request != null) {
                // Android can decline the switch or turn it back off pending network approval.
                val observed = when (wirelessEnabled()) {
                    true -> AdbSetup.WirelessState.ENABLED
                    false -> if (wireless == AdbSetup.WirelessState.ENABLE_REQUESTED ||
                        wireless == AdbSetup.WirelessState.ENABLED) AdbSetup.WirelessState.ENABLE_FAILED else wireless
                    null -> wireless
                }
                if (observed != wireless) {
                    wireless = observed
                    publish()
                }
            }
            main.removeCallbacks(expire)
            if (request != null) {
                updatePairingPage(request.openPairingPage)
                refreshLocalPort(request.id)
                main.postDelayed(expire, 60_000)
            }
        }
    }

    private fun updatePairingPage(requested: Boolean) {
        if (!requested) {
            if (page != AdbSetup.PairingPage.IDLE) {
                stopDiscovery(PAIR)
                page = AdbSetup.PairingPage.IDLE
                publish()
            }
            return
        }
        if (page == AdbSetup.PairingPage.IDLE) discover(PAIR)
        if (page != AdbSetup.PairingPage.IDLE && page != AdbSetup.PairingPage.OPEN_RECEIVER) return
        val result = try {
            if (openWirelessDebugging()) AdbSetup.PairingPage.REQUESTED else AdbSetup.PairingPage.OPEN_RECEIVER
        } catch (_: android.content.ActivityNotFoundException) {
            AdbSetup.PairingPage.UNAVAILABLE
        } catch (_: SecurityException) {
            AdbSetup.PairingPage.UNAVAILABLE
        }
        if (result != page) {
            page = result
            publish()
        }
    }

    private fun wirelessEnabled(): Boolean? = try {
        when (Settings.Global.getInt(context.contentResolver, "adb_wifi_enabled", -1)) {
            0 -> false
            1 -> true
            else -> null
        }
    } catch (_: RuntimeException) { null }

    private fun refreshLocalPort(original: UUID) {
        if (readingPort) return
        readingPort = true
        portReader.execute {
            val port = readLocalPort()
            main.post {
                readingPort = false
                if (!closed && current == original && port != localPort) {
                    localPort = port
                    publish()
                }
            }
        }
    }

    private fun readLocalPort(): Int {
        val process = try { ProcessBuilder("/system/bin/getprop", "service.adb.tls.port").start() }
            catch (_: java.io.IOException) { return 0 }
        return try {
            if (!process.waitFor(500, TimeUnit.MILLISECONDS) || process.exitValue() != 0) return 0
            process.inputStream.bufferedReader().use { it.readLine()?.toIntOrNull()?.takeIf { p -> p in 1..65535 } ?: 0 }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            0
        } catch (_: java.io.IOException) {
            0
        } finally { process.destroy() }
    }

    private fun discover(type: String) {
        val original = current ?: return
        val listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(t: String) {}
            override fun onDiscoveryStopped(t: String) {}
            override fun onStartDiscoveryFailed(t: String, error: Int) {}
            override fun onStopDiscoveryFailed(t: String, error: Int) {}
            override fun onServiceFound(info: NsdServiceInfo) {
                main.post {
                    if (current != original || listeners[type] !== this) return@post
                    val key = Service(type, info.serviceName)
                    if (services.put(key, info) !== info) pending.addLast(key to info)
                    resolveNext()
                }
            }
            override fun onServiceLost(info: NsdServiceInfo) {
                main.post {
                    if (current != original || listeners[type] !== this) return@post
                    val key = Service(type, info.serviceName)
                    services.remove(key)
                    ports.remove(key)
                    publish()
                }
            }
        }
        listeners[type] = listener
        runCatching { nsd.discoverServices(type, NsdManager.PROTOCOL_DNS_SD, listener) }
    }

    private fun stopDiscovery(type: String) {
        listeners.remove(type)?.let { runCatching { nsd.stopServiceDiscovery(it) } }
        services.keys.removeAll { it.type == type }
        ports.keys.removeAll { it.type == type }
        pending.removeAll { it.first.type == type }
    }

    @Suppress("DEPRECATION")
    private fun resolveNext() {
        if (resolving) return
        val (key, info) = pending.removeFirstOrNull() ?: return
        if (services[key] !== info) { resolveNext(); return }
        resolving = true
        fun complete(resolved: NsdServiceInfo?, retry: Boolean) {
            main.post {
                resolving = false
                if (services[key] === info) {
                    val address = resolved?.host
                    val network = address?.let { runCatching { NetworkInterface.getByInetAddress(it)?.name }.getOrNull() }
                    if (network != null && resolved.port in 1..65535) {
                        ports[key] = Port(key.type, network, resolved.port)
                        publish()
                    } else if (retry) {
                        main.postDelayed({
                            if (services[key] === info) { pending.addLast(key to info); resolveNext() }
                        }, 1000)
                    }
                }
                resolveNext()
            }
        }
        try {
            nsd.resolveService(info, object : NsdManager.ResolveListener {
                override fun onServiceResolved(resolved: NsdServiceInfo) = complete(resolved, false)
                override fun onResolveFailed(service: NsdServiceInfo, error: Int) = complete(null, true)
            })
        } catch (_: RuntimeException) { complete(null, true) }
    }

    private fun publish() {
        val request = current ?: return
        val peer = owner ?: return
        snapshot = Snapshot(peer, request, wireless, localPort, ports.values.toList(), page)
    }

    private fun clearRequest() {
        main.removeCallbacks(expire)
        if (AdbSetupIdentityReceiver.activeRequest?.id == current) AdbSetupIdentityReceiver.activeRequest = null
        current = null
        owner = null
        snapshot = null
        localPort = 0
        page = AdbSetup.PairingPage.IDLE
        listeners.keys.toList().forEach(::stopDiscovery)
    }
    override fun close() { closed = true; clearRequest(); portReader.shutdownNow() }

    private companion object {
        const val CONNECT = "_adb-tls-connect._tcp"
        const val PAIR = "_adb-tls-pairing._tcp"
    }
}

