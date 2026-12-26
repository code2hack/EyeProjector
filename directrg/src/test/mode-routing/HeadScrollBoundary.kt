package com.code2hack.eyeprojector.directrg

import android.app.Activity
import android.os.SystemClock
import android.widget.Button
import android.view.View
import com.code2hack.eyeprojector.protocol.*
import java.util.concurrent.atomic.AtomicBoolean

/** Host boundaries for the Android main queue, sensor position, preferences and transport writer. */
internal class HeadScrollActivityCaller(values: MutableMap<String, String>) : Activity() {
    private val preferencesStore = Preferences(values)
    private lateinit var settings: LocalInputSettings
    private val root = MainQueue()
    private val edgeMotion = EdgeScrollMotion()
    private val presentation = SessionPresentation()
    private val resumed = true
    private val streaming = true
    private lateinit var pointer: Pointer
    private lateinit var heldInput: HeldPointerDispatcher
    private var edgeScheduled = false
    private var edgeTick = newEdgeTick()
    private val currentGeometry = Geometry(480, 640)
    private val connectionView = View(this)
    private val inputGeneration = 1L
    private val sessionView = Any()
    private val owner = Owner()
    private val connectionStatus = "Connected"
    private val session = ScrollSession()
    val emitted get() = session.emitted.toList()
    private val controls: List<Button>

    init {
        pointer = Pointer(this)
        onWindowFocusChanged(true)
        // ACTUAL_ON_CREATE_INPUT
        controls = settingsPanel.buttons
        presentation.streaming()
        connectionView.visibility=View.GONE
    }

    fun enterPanel() { presentation.showPanel(); connectionView.visibility=View.VISIBLE; updateEdgeScroll() }
    fun leavePanel() { presentation.requestProjected(); connectionView.visibility=View.GONE; updateEdgeScroll() }
    fun toggleReverse() = click("Reverse head motion:")
    fun toggleHeadScroll() = click("Head-motion scrolling:")
    fun aim(y: Float) { pointer.position = PointerPosition(400f, y, true); updateEdgeScroll() }
    fun tick(afterMs: Long = 0) {
        SystemClock.nowMs += afterMs
        root.runDue()
    }
    fun manualScroll(pixels: Int) { check(remoteScroll(400f, 320f, pixels)) }
    fun enterHome() {
        owner.coordinateMode = CoordinateModeResult(CoordinateAnchorState())
        publishHeadPointer()
        updateEdgeScroll()
    }
    fun publish() = publishHeadPointer()
    fun tap(x:Float, y:Float) = remoteTap(x,y)
    fun scroll(x:Float, y:Float, pixels:Int, passive:Boolean=false) = remoteScroll(x,y,pixels,headMotion=passive)
    val taps get() = session.taps.toList()
    val published get() = session.points.toList()
    fun flushPoint() = session.flushPoint()
    private fun click(label: String) = controls.single { it.text.startsWith(label) }.performClick()
    private fun showStatus(value: String) {}
    private fun getSharedPreferences(name: String, mode: Int) = preferencesStore

    // ACTUAL_EDGE_CALLERS

    private class MainQueue {
        val width = 800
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

    private class Owner {
        var coordinateMode = CoordinateModeResult(CoordinateAnchorState("app"))
        fun presentation(view:Any, usable:Boolean, panel:Boolean) {}
    }

    private class Pointer(context:android.content.Context) {
        // Existing edge tests set a synthetic pose. Home uses the actual overlay and fitted bounds.
        private val overlay = PointerOverlay(context).apply { bounds(160f,0f,640f,640f,0);start() }
        val visibleBounds get() = overlay.visibleBounds
        var position = PointerPosition(400f, 320f, true)
            get() = if (projectedHome) overlay.position else field
        val expiresAtNs get() = if (projectedHome) overlay.expiresAtNs else Long.MAX_VALUE
        val anchorMode get() = overlay.anchorMode
        val projectedHome get() = overlay.projectedHome
        fun coordinateState(state:CoordinateAnchorState, geometry:Geometry?, projected:Boolean) =
            overlay.coordinateState(state,geometry,projected)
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
        val taps = mutableListOf<Tap>()
        val points = mutableListOf<HeadPointerState>()
        private var pending: (() -> Unit)? = null
        private val headPointer = LatestHeadPointer({ pending=it;true },
            { points.add(HeadPointerState.from(it.bytes())) },SystemClock::elapsedRealtimeNanos)
        private val inputLock = Any()
        private val running = AtomicBoolean(true)
        private val geometry: Geometry? = Geometry(480,640)
        private var pointerSequence = 0L
        private val presentationUsable = true
        private var lastHeadPointer: HeadPointerState? = null
        fun flushPoint() { pending?.invoke();pending=null }
        private fun input(kind: Int, geometry: Geometry, payload: ByteArray, at: Long, tag: String = "input"): Boolean =
            if (kind == Wire.TAP) taps.add(Tap.from(payload)) else emitted.add(kind to Scroll.from(payload))
        fun cancelHeadScroll() {}
        // ACTUAL_SESSION_SCROLL
    }

    companion object { private const val MODE_PRIVATE = 0 }
}
