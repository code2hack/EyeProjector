package com.code2hack.eyeprojector.directhost

import com.code2hack.eyeprojector.directhost.input.*
import com.code2hack.eyeprojector.directhost.anchor.position.*
import com.code2hack.eyeprojector.protocol.*
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.ConcurrentLinkedQueue

/** Session transport, usability publication and Android launch are explicit host boundaries. */
internal class PhoneNavigationBoundary : AutoCloseable {
    val size = Geometry(480, 640)
    val running = AtomicBoolean(true)
    val geometry = AtomicReference(size)
    data class Usability(val fact: ReceiverUsability?, val retired: Boolean = false)
    class UsabilityBoundary {
        var value = Usability(ReceiverUsability("owner", ReceiverIncarnation("receiver", 1), 1, 0, ReceiverUsabilityMode.PROJECTED))
        fun snapshot() = value
    }
    val receiverUsability = UsabilityBoundary()
    var component = ProjectionLaunchCommands.HOME_COMPONENT
    var launchesCount = 0
    var observations = 0
    var beforeObservation: () -> Unit = {}
    val controls = mutableListOf<ByteArray>()
    val events = ConcurrentLinkedQueue<ReceiverInput>()
    private val work = ConcurrentLinkedQueue<() -> Unit>()
    var now = 1000L
    val saved = mutableMapOf<String, List<AnchorPosition>>()
    val anchors = CoordinateAnchorController(object : AnchorPositionStorage {
        override fun read(packageName: String) = saved[packageName].orEmpty()
        override fun write(packageName: String, positions: List<AnchorPosition>) { saved[packageName] = positions }
    })
    private fun decision(operation: CoordinateOperation, point: Tap?): CoordinateModeResult {
        val result = when (operation) {
            CoordinateOperation.BACK -> anchors.dispatch(AnchorModeAction.Back)
            else -> AnchorModeResult(anchors.snapshot(), false)
        }
        return CoordinateModeResult(result.state, result.consumed)
    }
    val inputControls = PhoneTouchDispatcher { controls.add(it) }.apply { geometry(size) }
    val coordinateInput = CoordinateInputRouter(::decision, inputControls::touch, inputControls::tap, inputControls::scroll)
    private fun cancelOrdinaryInput(): Boolean { coordinateInput.cancel(); return inputControls.cancel() }
    private val phoneInput = PhoneInputMerger(Any(), { now }, { _, _ -> {} }, { size },
        coordinateInput::touch, { coordinateInput.scroll(it) }, ::phoneNavigation, { cancelOrdinaryInput() },
        { events.add(it) }, { running.get() }, hidAction = { action, point ->
            point.projected && action == PhoneHidAction.BACK && coordinateInput.back()
        })
    val launches = ProjectedAppLaunch("original", object : ProjectionLaunchAdapter {
        override fun launch(displayId: Int, packageName: String, home: Boolean): ProjectionCommandResult {
            check(displayId == 47 && home); launchesCount++; component = ProjectionLaunchCommands.HOME_COMPONENT
            return ProjectionCommandResult(0, "Status: ok\nActivity: $component")
        }
        override fun foreground(displayId: Int) = component.substringBefore('/')
        override fun foregroundComponent(displayId: Int): String { observations++; beforeObservation(); return component }
        override fun close() {}
    }, beforeLaunch = { cancelOrdinaryInput() })
    init { launches.initialize(47); settle() }
    private fun inputOperation(action: () -> Unit) { work.add(action) }
    private fun send(frame: Frame) { check(frame.channel == Wire.RECEIVER_INPUT); events.add(ReceiverInput.from(frame.payload)) }
    fun wire(action: Navigation) {
        val frame = Frame(Wire.NAVIGATE, payload = Navigate(action, size).bytes())
        when (frame.channel) {
            // ACTUAL_WIRE_NAVIGATE
        }
    }
    fun hid(action: PhoneHidAction, projected: Boolean, revision: Long) {
        val fact = receiverUsability.value.fact!!.copy(inputRevision = revision,
            mode = if (projected) ReceiverUsabilityMode.PROJECTED else ReceiverUsabilityMode.LOCAL_PANEL)
        receiverUsability.value = Usability(fact)
        phoneInput.pointer(HeadPointerState(revision, ++now, true, projected, 20f, 30f, Fit(0, 0, 480, 640), size), fact)
        val edge = PhoneHidEdge(action, PhoneHidPhase.DOWN, 1, 30, 30, now, now)
        phoneInput.edge(1, edge); now += 20
        phoneInput.edge(1, edge.copy(phase = PhoneHidPhase.UP, eventTimeMs = now))
    }
    fun settle() {
        launches.snapshot(true) // Same executor: all preceding foreground/navigation decisions have completed.
        while (true) (work.poll() ?: break).invoke()
    }
    override fun close() { running.set(false); launches.close() }
    // ACTUAL_PHONE_METHODS
}
internal class SessionInputReceipt(val current: () -> Boolean)
