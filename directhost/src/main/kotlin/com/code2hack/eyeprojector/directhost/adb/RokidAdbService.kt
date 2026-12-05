package com.code2hack.eyeprojector.directhost.adb

import android.app.Service
import android.content.Intent
import android.os.IBinder
import android.os.Process
import android.os.SystemClock
import io.github.muntashirakon.adb.AbsAdbConnectionManager
import io.github.muntashirakon.adb.AdbAuthenticationFailedException
import io.github.muntashirakon.adb.AdbPairingRequiredException
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.security.PrivateKey
import java.security.cert.Certificate
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** The app-private service owns the ADB connection for the visible Phone panel. */
class RokidAdbService : Service() {
    private val timer = Executors.newSingleThreadScheduledExecutor()
    private val manager by lazy {
        val identity = RokidAdbIdentity.load(noBackupFilesDir)
        object : AbsAdbConnectionManager() {
            override fun getPrivateKey(): PrivateKey = identity.key
            override fun getCertificate(): Certificate = identity.certificate
            override fun getDeviceName() = "EyeProjector Phone"
        }.apply {
            api = 32
            setTimeout(6, TimeUnit.SECONDS)
        }
    }
    private var currentAddress: String? = null
    private var currentPort = 0

    private val binder = object : IRokidAdb.Stub() {
        @Synchronized override fun connected(address: String, port: Int): Boolean =
            currentAddress == address && currentPort == port && manager.isConnected

        @Synchronized override fun pair(address: String, pairingPort: Int, code: String) {
            require(pairingPort in 1..65535 && code.matches(Regex("[0-9]{6}")))
            val deadline = timer.schedule({ Process.killProcess(Process.myPid()) }, 30, TimeUnit.SECONDS)
            try {
                check(manager.pair(address, pairingPort, code))
            } catch (_: Exception) {
                throw IllegalStateException("Pairing failed. Open a fresh code on the Rokid and try again.")
            } finally {
                deadline.cancel(false)
            }
        }

        @Synchronized override fun command(action: String, address: String, port: Int, requestId: String): String {
            val deadline = timer.schedule({ Process.killProcess(Process.myPid()) }, 30, TimeUnit.SECONDS)
            try {
                require(port in 1..65535)
                val request = UUID.fromString(requestId)
                if (action == "connect") {
                    connect(address, port, request)
                    return ""
                }
                if (!connected(address, port)) throw IOException("ADB disconnected.")
                verify(request)
                return when (action) {
                    "verify" -> ""
                    "helper" -> {
                        val script = assets.open("rokid-start-helper.sh").bufferedReader().use { it.readText() }
                        shell(script).lineSequence().lastOrNull() ?: throw IOException("Empty helper response.")
                    }
                    "tcp" -> {
                        if (port != 5555) {
                            // Restarting adbd can close the original stream before the acknowledgment arrives.
                            try { manager.openStream("tcpip:5555").use { } } catch (_: IOException) { }
                            val until = SystemClock.elapsedRealtime() + 16_000
                            while (true) {
                                try {
                                    connect(address, 5555, request)
                                    break
                                } catch (error: Exception) {
                                    if (SystemClock.elapsedRealtime() >= until) throw IOException(
                                        "Could not reconnect to port 5555. Check the Rokid’s authorization prompt.", error)
                                    Thread.sleep(500)
                                }
                            }
                        }
                        ""
                    }
                    else -> throw IllegalArgumentException("Unknown ADB action.")
                }
            } catch (error: Exception) {
                if (action == "connect" && (error is AdbPairingRequiredException || error is AdbAuthenticationFailedException))
                    return ADB_PAIRING_REQUIRED
                val detail = when (error) {
                    is AdbPairingRequiredException, is AdbAuthenticationFailedException ->
                        "Android on the Rokid has not authorized this Phone’s ADB key."
                    else -> error.message?.take(180) ?: "The Rokid ADB request failed."
                }
                throw IllegalStateException(detail)
            } finally {
                deadline.cancel(false)
            }
        }
    }

    private fun connect(address: String, port: Int, request: UUID) {
        currentAddress = null
        manager.disconnect()
        if (!manager.connect(address, port)) throw IOException("The Rokid ADB connection timed out.")
        try {
            verify(request)
            currentAddress = address
            currentPort = port
        } catch (error: Exception) {
            manager.disconnect()
            throw error
        }
    }

    private fun verify(request: UUID) {
        val result = shell("am broadcast --user current -a com.code2hack.eyeprojector.directrg.ADB_SETUP_IDENTITY " +
            "-n com.code2hack.eyeprojector.directrg/.AdbSetupIdentityReceiver")
        if (!result.contains("data=\"$request\""))
            throw IOException("This ADB connection could not be verified against the paired EyeProjector.")
    }

    private fun shell(command: String): String {
        val marker = "\nEYEPROJECTOR_EXIT="
        val script = "shell:(\n$command\n); printf '\\nEYEPROJECTOR_EXIT=%d\\n' \"\$?\""
        manager.openStream(script).use { stream ->
            val bytes = ByteArrayOutputStream()
            val block = ByteArray(1024)
            while (bytes.size() < 16_384) {
                val n = stream.read(block, 0, block.size)
                if (n <= 0) break
                bytes.write(block, 0, n)
                val response = bytes.toString("UTF-8").replace("\r", "")
                val end = response.lastIndexOf(marker)
                if (end >= 0 && response.endsWith('\n')) {
                    val output = response.substring(0, end).trim()
                    if (response.substring(end + marker.length).trim() != "0")
                        throw IOException(output.lineSequence().lastOrNull()?.take(160) ?: "Rokid command failed.")
                    return output
                }
            }
        }
        throw IOException("The Rokid closed the ADB command before returning its result.")
    }

    override fun onBind(intent: Intent): IBinder = binder

    override fun onDestroy() {
        timer.shutdownNow()
        super.onDestroy()
        // Only this service lives in :rokid_adb. Unbinding closes its original transport sockets.
        Process.killProcess(Process.myPid())
    }
}

