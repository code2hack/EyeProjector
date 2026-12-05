package com.code2hack.eyeprojector.directrg

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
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

/** An authorized ADB shell can identify the receiver from its current paired setup request. */
class AdbSetupIdentityReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == ACTION) activeRequest?.let { setResult(Activity.RESULT_OK, it.toString(), null) }
    }
    companion object {
        const val ACTION = "com.code2hack.eyeprojector.directrg.ADB_SETUP_IDENTITY"
        @Volatile internal var activeRequest: UUID? = null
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
internal class RokidAdbSetup(private val context: Context) : AdbSetup.Receiver, Closeable {
    private val main = Handler(Looper.getMainLooper())
    private val nsd = context.getSystemService(NsdManager::class.java)
    private var closed = false
    private var current: AdbSetup.Request? = null
    private var owner: String? = null
    private var wireless = AdbSetup.WirelessState.ENABLE_REQUESTED
    private val portReader = Executors.newSingleThreadExecutor()
    private var readingPort = false
    private var localPort = 0
    private var listener: NsdManager.DiscoveryListener? = null
    private val services = mutableMapOf<String, NsdServiceInfo>()
    private val pending = ArrayDeque<NsdServiceInfo>()
    private data class Port(val localInterface: String, val number: Int)
    private val ports = mutableMapOf<String, Port>()
    private var resolving = false
    private val expire = Runnable { clearRequest() }
    private data class Snapshot(val peer: String, val id: UUID, val wireless: AdbSetup.WirelessState,
                                val localPort: Int, val ports: List<Port>)
    @Volatile private var snapshot: Snapshot? = null

    override fun report(peer: String, localAddress: InetAddress): AdbSetup.Report? {
        val current = snapshot?.takeIf { it.peer == peer } ?: return null
        val network = runCatching { NetworkInterface.getByInetAddress(localAddress)?.name }.getOrNull()
        val connect = when {
            current.wireless == AdbSetup.WirelessState.ENABLE_FAILED -> 0
            current.localPort > 0 -> current.localPort
            else -> current.ports.firstOrNull { it.localInterface == network }?.number ?: 0
        }
        val state = if (connect != 0) AdbSetup.WirelessState.ENABLED else current.wireless
        return AdbSetup.Report(current.id, localAddress, connect, state)
    }

    override fun requested(peer: String, request: AdbSetup.Request?) {
        main.post {
            if (closed || (current == null && request == null)) return@post
            if (owner != peer || request != current) {
                clearRequest()
                if (request != null) {
                    owner = peer
                    current = request
                    AdbSetupIdentityReceiver.activeRequest = request.id
                    wireless = requestWirelessDebugging(wirelessEnabled()) {
                        Settings.Global.putInt(context.contentResolver, "adb_wifi_enabled", 1)
                    }
                    discover()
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
                refreshLocalPort(request)
                main.postDelayed(expire, 60_000)
            }
        }
    }

    private fun wirelessEnabled(): Boolean? = try {
        when (Settings.Global.getInt(context.contentResolver, "adb_wifi_enabled", -1)) {
            0 -> false
            1 -> true
            else -> null
        }
    } catch (_: RuntimeException) { null }

    private fun refreshLocalPort(original: AdbSetup.Request) {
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

    private fun discover() {
        val original = current ?: return
        val listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(t: String) {}
            override fun onDiscoveryStopped(t: String) {}
            override fun onStartDiscoveryFailed(t: String, error: Int) {}
            override fun onStopDiscoveryFailed(t: String, error: Int) {}
            override fun onServiceFound(info: NsdServiceInfo) {
                main.post {
                    if (current != original) return@post
                    if (services.put(info.serviceName, info) !== info) pending.addLast(info)
                    resolveNext()
                }
            }
            override fun onServiceLost(info: NsdServiceInfo) {
                main.post {
                    if (current != original) return@post
                    services.remove(info.serviceName)
                    ports.remove(info.serviceName)
                    publish()
                }
            }
        }
        this.listener = listener
        runCatching { nsd.discoverServices(CONNECT, NsdManager.PROTOCOL_DNS_SD, listener) }
    }

    @Suppress("DEPRECATION")
    private fun resolveNext() {
        if (resolving) return
        val info = pending.removeFirstOrNull() ?: return
        val key = info.serviceName
        if (services[key] !== info) { resolveNext(); return }
        resolving = true
        fun complete(resolved: NsdServiceInfo?, retry: Boolean) {
            main.post {
                resolving = false
                if (services[key] === info) {
                    val address = resolved?.host
                    val network = address?.let { runCatching { NetworkInterface.getByInetAddress(it)?.name }.getOrNull() }
                    if (network != null && resolved.port in 1..65535) {
                        ports[key] = Port(network, resolved.port)
                        publish()
                    } else if (retry) {
                        main.postDelayed({
                            if (services[key] === info) { pending.addLast(info); resolveNext() }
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
        snapshot = Snapshot(peer, request.id, wireless, localPort, ports.values.toList())
    }

    private fun clearRequest() {
        main.removeCallbacks(expire)
        if (AdbSetupIdentityReceiver.activeRequest == current?.id) AdbSetupIdentityReceiver.activeRequest = null
        current = null
        owner = null
        snapshot = null
        localPort = 0
        services.clear()
        ports.clear()
        pending.clear()
        listener?.let { runCatching { nsd.stopServiceDiscovery(it) } }
        listener = null
    }
    override fun close() { closed = true; clearRequest(); portReader.shutdownNow() }

    private companion object {
        const val CONNECT = "_adb-tls-connect._tcp"
    }
}

