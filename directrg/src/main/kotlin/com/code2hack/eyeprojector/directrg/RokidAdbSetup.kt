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

/** Discovery and the settings host belong to the Receiver service; Settings can cover the Activity. */
internal class RokidAdbSetup(private val context: Context, private val openDeveloperOptions: () -> Boolean) : AdbSetup.Receiver, Closeable {
    private val main = Handler(Looper.getMainLooper())
    private val nsd = context.getSystemService(NsdManager::class.java)
    private var closed = false
    private var current: AdbSetup.Request? = null
    private var owner: String? = null
    private var settings = AdbSetup.SettingsState.DISCOVERY
    private var wantsSettings = false
    private val listeners = mutableListOf<NsdManager.DiscoveryListener>()
    private val services = linkedMapOf<Pair<String, String>, NsdServiceInfo>()
    private val pending = ArrayDeque<Pair<String, NsdServiceInfo>>()
    private data class Port(val type: String, val localInterface: String, val number: Int)
    private val ports = mutableMapOf<Pair<String, String>, Port>()
    private var resolving = false
    private val expire = Runnable { clearRequest() }
    private data class Snapshot(val peer: String, val id: UUID, val settings: AdbSetup.SettingsState, val ports: List<Port>)
    @Volatile private var snapshot: Snapshot? = null

    override fun report(peer: String, localAddress: InetAddress): AdbSetup.Report? {
        val current = snapshot?.takeIf { it.peer == peer } ?: return null
        val network = runCatching { NetworkInterface.getByInetAddress(localAddress)?.name }.getOrNull()
        fun port(type: String) = current.ports.firstOrNull { it.type == type && it.localInterface == network }?.number ?: 0
        return AdbSetup.Report(current.id, port(PAIR), port(CONNECT), current.settings)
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
                    discover(CONNECT)
                    discover(PAIR)
                    val enabled = runCatching { Settings.Global.getInt(context.contentResolver, "adb_wifi_enabled") }.getOrNull()
                    wantsSettings = request.openSettings || enabled == 0
                    publish()
                }
            }
            showSettings()
            main.removeCallbacks(expire)
            if (current != null) main.postDelayed(expire, 60_000)
        }
    }

    private fun showSettings() {
        if (!wantsSettings) return
        settings = try {
            if (openDeveloperOptions()) AdbSetup.SettingsState.SETTINGS_OPEN else AdbSetup.SettingsState.OPEN_RECEIVER
        } catch (_: android.content.ActivityNotFoundException) {
            AdbSetup.SettingsState.SETTINGS_UNAVAILABLE
        } catch (_: SecurityException) {
            AdbSetup.SettingsState.SETTINGS_UNAVAILABLE
        }
        wantsSettings = settings == AdbSetup.SettingsState.OPEN_RECEIVER
        publish()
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
                    if (current != original) return@post
                    val key = type to info.serviceName
                    if (services.put(key, info) !== info) pending.addLast(type to info)
                    resolveNext()
                }
            }
            override fun onServiceLost(info: NsdServiceInfo) {
                main.post {
                    if (current != original) return@post
                    val key = type to info.serviceName
                    services.remove(key)
                    ports.remove(key)
                    publish()
                }
            }
        }
        listeners.add(listener)
        runCatching { nsd.discoverServices(type, NsdManager.PROTOCOL_DNS_SD, listener) }
    }

    @Suppress("DEPRECATION")
    private fun resolveNext() {
        if (resolving) return
        val (type, info) = pending.removeFirstOrNull() ?: return
        val key = type to info.serviceName
        if (services[key] !== info) { resolveNext(); return }
        resolving = true
        fun complete(resolved: NsdServiceInfo?, retry: Boolean) {
            main.post {
                resolving = false
                if (services[key] === info) {
                    val address = resolved?.host
                    val network = address?.let { runCatching { NetworkInterface.getByInetAddress(it)?.name }.getOrNull() }
                    if (network != null && resolved.port in 1..65535) {
                        ports[key] = Port(type, network, resolved.port)
                        publish()
                    } else if (retry) {
                        main.postDelayed({
                            if (services[key] === info) { pending.addLast(type to info); resolveNext() }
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
        snapshot = Snapshot(peer, request.id, settings, ports.values.toList())
    }

    private fun clearRequest() {
        main.removeCallbacks(expire)
        if (AdbSetupIdentityReceiver.activeRequest == current?.id) AdbSetupIdentityReceiver.activeRequest = null
        current = null
        owner = null
        snapshot = null
        wantsSettings = false
        settings = AdbSetup.SettingsState.DISCOVERY
        services.clear()
        ports.clear()
        pending.clear()
        listeners.forEach { runCatching { nsd.stopServiceDiscovery(it) } }
        listeners.clear()
    }
    override fun close() { closed = true; clearRequest() }

    private companion object {
        const val CONNECT = "_adb-tls-connect._tcp"
        const val PAIR = "_adb-tls-pairing._tcp"
    }
}

