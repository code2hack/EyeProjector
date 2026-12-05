package com.code2hack.eyeprojector.directhost.adb

import android.app.Activity
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.InputFilter
import android.text.InputType
import android.view.View
import android.widget.Button
import android.widget.EditText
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
    private lateinit var code: EditText
    private lateinit var pair: Button
    private lateinit var retry: Button
    private lateinit var settings: Button
    private lateinit var openTcp: Button
    private lateinit var helper: Button
    private var worker: ExecutorService? = null
    private var client: RokidAdbClient? = null
    private var peer: String? = null
    private var request: UUID? = null
    private var connected: RokidAdbClient.Target? = null
    private var tried: RokidAdbClient.Target? = null
    private var needsCode = false
    private var busy = false
    private var checking = false
    private var lastCheck = 0L
    private var began = 0L
    private var message = ""
    private val remembered by lazy { getSharedPreferences("rokid-adb-pairing", MODE_PRIVATE) }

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
        code = EditText(this).apply {
            hint = "6-digit Rokid pairing code"
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD
            filters = arrayOf(InputFilter.LengthFilter(6))
            isSaveEnabled = false
            column.addView(this)
        }
        pair = button("Pair") { pairWithCode() }
        retry = button("Retry connection") { begin(false) }
        settings = button("Open pairing settings") { begin(true) }
        openTcp = button("Open and connect 5555") { switchToTcp() }
        helper = button("Check/Start helper") { checkHelper() }
        setContentView(ScrollView(this).apply { addView(column) })
    }

    override fun onStart() {
        super.onStart()
        peer = runCatching { sessions.store.pairedPeer()?.identityId }.getOrNull()
        worker = Executors.newSingleThreadExecutor()
        client = RokidAdbClient(applicationContext)
        begin(peer?.let { !remembered.getBoolean(it, false) } ?: false)
        main.post(refresh)
    }

    private fun begin(pairing: Boolean) {
        val originalPeer = peer ?: return
        needsCode = pairing
        request = sessions.adbRequests.begin(originalPeer, pairing)
        connected = null
        tried = null
        checking = false
        lastCheck = 0L
        message = ""
        code.text.clear()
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
        val showCode = needsCode && endpoint != null && endpoint.report.pairingPort > 0
        code.visibility = if (showCode) View.VISIBLE else View.GONE
        pair.visibility = code.visibility
        code.isEnabled = !busy
        pair.isEnabled = !busy
        openTcp.isEnabled = live != null && !busy
        helper.isEnabled = live != null && !busy
        val waiting = !busy && live == null && id != null && !showCode && (message.isNotEmpty() || now - began > 10_000)
        settings.visibility = if (waiting) View.VISIBLE else View.GONE
        retry.visibility = if (waiting && !needsCode) View.VISIBLE else View.GONE
        status.text = when {
            peer == null -> "Pair EyeProjector with the Rokid first."
            live != null -> listOf("ADB connected to ${live.serial}", message).filter(String::isNotBlank).joinToString("\n")
            message.isNotBlank() -> message
            endpoint == null -> "Waiting for the paired Rokid. Open EyeProjector on the glasses."
            showCode -> "Enter the code shown on the Rokid. Pairing endpoint: ${RokidAdbClient.Target(endpoint.address, endpoint.report.pairingPort).serial}"
            endpoint.report.settings == AdbSetup.SettingsState.OPEN_RECEIVER -> "Open EyeProjector on the Rokid to show Developer options."
            endpoint.report.settings == AdbSetup.SettingsState.SETTINGS_UNAVAILABLE -> "Open Wireless debugging in the Rokid’s Developer options."
            needsCode -> "On the Rokid, enable Wireless debugging and choose Pair device with pairing code."
            else -> "Waiting for the Rokid’s wireless ADB connection port."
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
        } else if (!needsCode && endpoint != null && endpoint.report.connectPort > 0) {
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

    private fun pairWithCode() {
        val id = request ?: return
        val endpoint = sessions.adbRequests.latest(id) ?: return
        if (endpoint.report.pairingPort == 0) return
        val digits = code.text.toString()
        if (!digits.matches(Regex("[0-9]{6}"))) { code.error = "Enter all six digits."; return }
        val originalPeer = peer ?: return
        code.text.clear()
        val target = RokidAdbClient.Target(endpoint.address, endpoint.report.pairingPort)
        perform("Pairing with the Rokid…", { it.pair(target, digits) }) {
            remembered.edit().putBoolean(originalPeer, true).apply()
            needsCode = false
            tried = null
            message = "Paired. Waiting for the wireless connection port."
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
        code.text.clear()
        client?.close()
        client = null
        worker?.shutdownNow()
        worker = null
        super.onStop()
    }
}

