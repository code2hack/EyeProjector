package com.code2hack.eyeprojector.directrg

import android.app.Activity
import android.os.SystemClock
import android.widget.Button
import com.code2hack.eyeprojector.protocol.*

/** Host boundaries for the Android main queue, sensor position, preferences and transport writer. */
internal class HeadScrollActivityCaller(values: MutableMap<String, String>) : Activity() {
    private val preferencesStore = Preferences(values)
    private lateinit var settings: LocalInputSettings
    private val root = MainQueue()
    private val edgeMotion = EdgeScrollMotion()
    private val presentation = SessionPresentation()
    private val resumed = true
    private val streaming = true
    private val pointer = Pointer()
    private lateinit var heldInput: HeldPointerDispatcher
    private var edgeScheduled = false
    private var edgeTick = newEdgeTick()
    private val currentGeometry = Geometry(480, 640)
    private val connectionStatus = "Connected"
    private val session = ScrollSession()
    val emitted get() = session.emitted.toList()
    private val controls: List<Button>

    init {
        onWindowFocusChanged(true)
        // ACTUAL_ON_CREATE_INPUT
        controls = settingsPanel.buttons
        presentation.streaming()
    }

    fun enterPanel() { presentation.showPanel(); updateEdgeScroll() }
    fun leavePanel() { presentation.requestProjected(); updateEdgeScroll() }
    fun toggleReverse() = click("Reverse head motion:")
    fun toggleHeadScroll() = click("Head-motion scrolling:")
    fun aim(y: Float) { pointer.position = PointerPosition(240f, y, true); updateEdgeScroll() }
    fun tick(afterMs: Long = 0) {
        SystemClock.nowMs += afterMs
        root.runDue()
    }
    fun manualScroll(pixels: Int) { check(remoteScroll(240f, 320f, pixels)) }
    private fun click(label: String) = controls.single { it.text.startsWith(label) }.performClick()
    private fun showStatus(value: String) {}
    private fun getSharedPreferences(name: String, mode: Int) = preferencesStore

    // ACTUAL_EDGE_CALLERS

    private class MainQueue {
        val width = 480
        val height = 640
        private val waiting = linkedMapOf<Runnable, Long>()
        fun post(task: Runnable) = postDelayed(task, 0)
        fun postDelayed(task: Runnable, delayMs: Long) { waiting[task] = SystemClock.uptimeMillis() + delayMs }
        fun removeCallbacks(task: Runnable) { waiting.remove(task) }
        fun runDue() {
            val due = waiting.filterValues { it <= SystemClock.uptimeMillis() }.keys.toList()
            due.forEach { if (waiting.remove(it) != null) it.run() }
        }
    }

    private class Pointer {
        val visibleBounds = PointerBounds(0f, 0f, 480f, 640f)
        var position = PointerPosition(240f, 320f, true)
        val expiresAtNs = Long.MAX_VALUE
        val anchorMode = false
        fun inputPosition() = position
        fun sensitivity(x: Double, y: Double) {}
        fun reverseHeadMotion(enabled: Boolean) {}
    }

    private class Preferences(private val values: MutableMap<String, String>) {
        fun getString(key: String, default: String?) = values[key] ?: default
        fun edit() = Editor()
        inner class Editor {
            private lateinit var entry: Pair<String, String>
            fun putString(key: String, value: String) = apply { entry = key to value }
            fun commit(): Boolean {
                values[entry.first] = entry.second
                return true
            }
        }
    }

    class ScrollSession {
        val emitted = mutableListOf<Pair<Int, Scroll>>()
        private fun input(kind: Int, geometry: Geometry, payload: ByteArray, at: Long, tag: String): Boolean =
            emitted.add(kind to Scroll.from(payload))
        fun cancelHeadScroll() {}
        // ACTUAL_SESSION_SCROLL
    }

    companion object { private const val MODE_PRIVATE = 0 }
}
