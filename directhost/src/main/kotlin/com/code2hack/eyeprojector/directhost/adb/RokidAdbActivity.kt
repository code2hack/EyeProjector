package com.code2hack.eyeprojector.directhost.adb

import android.app.Activity
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.code2hack.eyeprojector.directhost.PhoneSessionController
import com.code2hack.eyeprojector.protocol.AdbSetup
import java.util.UUID
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

class RokidAdbActivity : Activity() {
    private val main = Handler(Looper.getMainLooper())
    private lateinit var sessions: PhoneSessionController
    private lateinit var status: TextView
    private lateinit var retry: Button
    private lateinit var openTcp: Button
    private lateinit var helper: Button
    private var worker: ExecutorService? = null
    private var client: RokidAdbClient? = null
    private var peer: String? = null
    private var request: UUID? = null
    private var connected: RokidAdbClient.Target? = null
    private var tried: RokidAdbClient.Target? = null
    private var busy = false
    private var checking = false
    private var lastCheck = 0L
    private var began = 0L
    private var message = ""

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        sessions = PhoneSessionController.get(this)
        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val inset = (16 * resources.displayMetrics.density).toInt()
            setPadding(inset, inset, inset, inset)
        }
        fun button(label: String, action: () -> Unit) = Button(this).apply {
            text = label; isAllCaps = false
            setOnClickListener { action() }
            column.addView(this)
        }
        status = TextView(this).apply { textSize = 18f; column.addView(this) }
        retry = button("Retry connection") { begin() }
        openTcp = button("Open and connect 5555") { switchToTcp() }
        helper = button("Check/Start helper") { checkHelper() }
        setContentView(ScrollView(this).apply { addView(column) })
    }

    override fun onStart() {
        super.onStart()
        peer = runCatching { sessions.store.pairedPeer()?.identityId }.getOrNull()
        worker = Executors.newSingleThreadExecutor()
        client = RokidAdbClient(applicationContext)
        begin()
        main.post(refresh)
    }

    private fun begin() {
        val originalPeer = peer ?: return
        request = sessions.adbRequests.begin(originalPeer)
        connected = null
        tried = null
        checking = false
        lastCheck = 0L
        message = ""
        began = SystemClock.elapsedRealtime()
        render()
    }

    private val refresh = object : Runnable {
        override fun run() {
            if (worker == null) return
            val id = request
            if (id != null && !sessions.adbRequests.active(id)) {
                finish()
                return
            }
            render()
            main.postDelayed(this, 500)
        }
    }

    private fun render() {
        val id = request
        val endpoint = id?.let(sessions.adbRequests::latest)
        val live = connected
        val now = SystemClock.elapsedRealtime()
        val report = endpoint?.report
        openTcp.isEnabled = live != null && !busy
        helper.isEnabled = live != null && !busy
        val waiting = !busy && live == null && id != null && (message.isNotEmpty() || now - began > 10_000)
        retry.visibility = if (waiting) View.VISIBLE else View.GONE
        val summary = when {
            peer == null -> "Pair EyeProjector with the Rokid first."
            live != null -> listOf("ADB connected to ${live.serial}", message).filter(String::isNotBlank).joinToString("\n")
            message.isNotBlank() -> message
            report == null -> "Waiting for the paired Rokid to answer the wireless debugging request."
            report.wireless == AdbSetup.WirelessState.PERMISSION_REQUIRED ->
                "Android has not granted Rokid EyeProjector permission to enable wireless debugging."
            report.wireless == AdbSetup.WirelessState.ENABLE_FAILED ->
                "Android could not enable wireless debugging on the Rokid."
            else -> "Waiting for the Rokid’s wireless ADB connection port."
        }
        status.text = buildString {
            append(summary)
            if (report != null) {
                append("\nRokid IP ").append(report.address.hostAddress)
                if (report.connectPort != 0) append("\nConnection port ").append(report.connectPort)
            }
        }
        if (id == null || busy) return
        if (live != null) {
            if (!checking && now - lastCheck >= 2500) {
                val original = client ?: return
                checking = true
                lastCheck = now
                worker?.execute {
                    val online = runCatching { original.connected(live) }.getOrDefault(false)
                    main.post {
                        if (id != request) return@post
                        checking = false
                        if (!online && live == connected && !busy) {
                            connected = null
                            tried = null
                            message = "ADB disconnected."
                            render()
                        }
                    }
                }
            }
        } else if (endpoint != null && endpoint.report.connectPort > 0) {
            val target = RokidAdbClient.Target(endpoint.address, endpoint.report.connectPort)
            if (tried != target) {
                tried = target
                perform("Connecting to ${target.serial}…", { it.connect(target, id) }) {
                    connected = target
                    message = ""
                }
            }
        }
    }

    private fun switchToTcp() {
        val id = request ?: return
        val original = connected ?: return
        perform("Opening port 5555 and reconnecting…", { it.openTcp(original, id) }) {
            connected = it
            message = "Connected on port 5555."
        }
    }

    private fun checkHelper() {
        val id = request ?: return
        val original = connected ?: return
        perform("Checking the Rokid helper…", { it.checkHelper(original, id) }) { message = it }
    }

    private fun <T> perform(progress: String, work: (RokidAdbClient) -> T, done: (T) -> Unit) {
        val original = client ?: return
        val executor = worker ?: return
        val id = request ?: return
        if (busy || !sessions.adbRequests.active(id)) return
        val previous = connected
        busy = true
        message = progress
        render()
        executor.execute {
            val result = runCatching { work(original) }
            val lostConnection = result.isFailure && previous != null &&
                runCatching { original.verify(previous, id) }.isFailure
            main.post {
                if (request != id || client !== original || !sessions.adbRequests.active(id)) return@post
                busy = false
                result.fold(done) { error ->
                    message = error.message?.take(200) ?: "ADB request failed."
                    if (lostConnection) connected = null
                }
                render()
            }
        }
    }

    override fun onStop() {
        main.removeCallbacks(refresh)
        request?.let(sessions.adbRequests::end)
        request = null
        peer = null
        connected = null
        checking = false
        busy = false
        client?.close()
        client = null
        worker?.shutdownNow()
        worker = null
        super.onStop()
    }
}

