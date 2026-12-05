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

    private fun action(name: String, target: Target, request: UUID? = null, code: String = ""): String {
        try {
            return remote().command(name, target.host, target.port, request?.toString().orEmpty(), code)
        } catch (_: DeadObjectException) {
            throw IOException("The ADB connection ended. Retry from the Phone.")
        }
    }

    fun pair(target: Target, code: String) { action("pair", target, code = code) }
    fun connected(target: Target): Boolean = remote().connected(target.host, target.port)
    fun verify(target: Target, request: UUID) { action("verify", target, request) }
    fun connect(target: Target, request: UUID) { action("connect", target, request) }
    fun checkHelper(target: Target, request: UUID): String = action("helper", target, request)
    fun openTcp(target: Target, request: UUID): Target {
        action("tcp", target, request)
        return Target(target.address, 5555)
    }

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

