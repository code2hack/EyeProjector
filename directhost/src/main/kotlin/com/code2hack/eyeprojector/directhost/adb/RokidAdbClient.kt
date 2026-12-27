package com.code2hack.eyeprojector.directhost.adb

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.DeadObjectException
import android.os.IBinder
import android.os.SystemClock
import java.io.Closeable
import java.io.IOException
import java.net.Inet6Address
import java.net.InetAddress
import java.util.UUID

internal const val ADB_PAIRING_REQUIRED = "PAIRING_REQUIRED"

/** The visible setup panel owns the binding to the Phone's private ADB client service. */
internal class RokidAdbClient(context: Context) : Closeable {
    private val app = context.applicationContext
    private val lock = Object()
    private var service: IRokidAdb? = null
    private var closed = false
    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, binder: IBinder) = synchronized(lock) {
            if (!closed) service = IRokidAdb.Stub.asInterface(binder)
            lock.notifyAll()
        }
        override fun onServiceDisconnected(name: ComponentName) = synchronized(lock) {
            service = null
            lock.notifyAll()
        }
    }
    private val bound = app.bindService(Intent(app, RokidAdbService::class.java), connection, Context.BIND_AUTO_CREATE)

    data class Target(val address: InetAddress, val port: Int) {
        init { require(port in 1..65535) }
        val host: String get() = requireNotNull(address.hostAddress)
        val serial: String get() = if (address is Inet6Address) "[$host]:$port" else "$host:$port"
    }

    private fun remote(): IRokidAdb = synchronized(lock) {
        val deadline = SystemClock.elapsedRealtime() + 5000
        while (bound && !closed && service == null) {
            val left = deadline - SystemClock.elapsedRealtime()
            if (left <= 0) break
            lock.wait(left)
        }
        if (closed) throw IOException("ADB setup closed.")
        service ?: throw IOException("The Phone ADB client is unavailable.")
    }

    private fun action(name: String, target: Target, request: UUID): String {
        try {
            return remote().command(name, target.host, target.port, request.toString())
        } catch (_: DeadObjectException) {
            throw IOException("The ADB connection ended. Retry from the Phone.")
        }
    }

    fun connected(target: Target): Boolean = remote().connected(target.host, target.port)
    fun verify(target: Target, request: UUID) { action("verify", target, request) }
    /** Null means Android requires authorization of this key. Other connection failures throw. */
    fun connect(target: Target, request: UUID): AdbWakeResult? =
        action("connect", target, request).takeUnless { it == ADB_PAIRING_REQUIRED }?.let(AdbWakeResult::valueOf)
    fun pair(target: Target, code: String) {
        try {
            remote().pair(target.host, target.port, code)
        } catch (_: DeadObjectException) {
            throw IOException("Pairing timed out. Use a fresh code from the Rokid.")
        }
    }
    fun checkHelper(target: Target, request: UUID): String = action("helper", target, request)
    fun openTcp(target: Target, request: UUID): AdbWakeResult = AdbWakeResult.valueOf(action("tcp", target, request))

    override fun close() {
        synchronized(lock) {
            if (closed) return
            closed = true
            service = null
            lock.notifyAll()
        }
        if (bound) app.unbindService(connection)
    }
}

