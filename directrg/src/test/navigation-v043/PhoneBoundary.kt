package com.code2hack.eyeprojector.directhost

import com.code2hack.eyeprojector.directhost.input.*
import com.code2hack.eyeprojector.directhost.anchor.position.*
import com.code2hack.eyeprojector.protocol.*
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** Session transport, usability publication and Android launch are explicit host boundaries. */
internal class PhoneNavigationBoundary(initialUsability: Boolean = true) : AutoCloseable, NavigationHidEntry {
    val size = Geometry(480, 640)
    val running = AtomicBoolean(true)
    val geometry = AtomicReference(size)
    private val videoPower = ProjectionVideoPower()
    private val receiverUsability = SessionUsability(ProjectionContext("owner", "projection"))
    private var powerRevision = 0L
    private var usabilityRevision = 0L
    private var streamWakeSupported = false
    val powerEpoch get() = videoPower.epoch
    val usability get() = receiverUsability.snapshot().fact
    fun power(interactive: Boolean) {
        receiveControl(Frame(Wire.RECEIVER_POWER, payload = ReceiverPower("original-stream", ++powerRevision, interactive).bytes()))
    }
    fun finishProducerPause() { check(videoPower.takePause()) }
    fun publishUsability(revision: Long, projected: Boolean = true, incarnation: ReceiverIncarnation = usability!!.incarnation) {
        val fact = ReceiverUsability("owner", incarnation, ++usabilityRevision, revision,
            if (projected) ReceiverUsabilityMode.PROJECTED else ReceiverUsabilityMode.LOCAL_PANEL)
        receiveControl(Frame(Wire.RECEIVER_USABILITY, payload = fact.bytes()))
    }
    private fun prepareHidRegionAsync() = Unit // Fixture installs an actual region before input starts.
    var component = ProjectionLaunchCommands.HOME_COMPONENT
    var launchesCount = 0
    var observations = 0
    @Volatile var beforeObservation: () -> Unit = {}
    var beforeBackMode: () -> Unit = {}
    var beforeModeDecision: (CoordinateOperation) -> Unit = {}
    val controls = ConcurrentLinkedQueue<ByteArray>()
    val events = ConcurrentLinkedQueue<ReceiverInput>()
    val effects = ConcurrentLinkedQueue<String>()
    private val ordinaryWork = InputWork()
    private val timer = Executors.newSingleThreadScheduledExecutor()
    private val inputTrace: PhoneInputTrace? = null
    private val touches = AtomicLong()
    private val controlLock = Any()
    private val failure = AtomicReference<Exception?>()
    private var modePackage: String? = null
    val saved = mutableMapOf<String, List<AnchorPosition>>()
    val anchors = CoordinateAnchorController(object : AnchorPositionStorage {
        override fun read(packageName: String) = saved[packageName].orEmpty()
        override fun write(packageName: String, positions: List<AnchorPosition>) { saved[packageName] = positions }
    })
    private fun modeDecision(operation: CoordinateOperation, point: Tap?): CoordinateModeResult {
        check(!Thread.holdsLock(controlLock))
        beforeModeDecision(operation)
        val result = when (operation) {
            CoordinateOperation.BACK -> { beforeBackMode(); anchors.dispatch(AnchorModeAction.Back) }
            CoordinateOperation.TAP -> anchors.dispatch(AnchorModeAction.Tap(AnchorPosition(point!!.x.toDouble(), point.y.toDouble())))
            else -> AnchorModeResult(anchors.snapshot(), false)
        }
        return CoordinateModeResult(result.state, result.consumed)
    }
    val inputControls = PhoneTouchDispatcher(controlLock) {
        check(!Thread.holdsLock(controlLock))
        controls.add(it); effects.add("stock:${it[0]}")
    }.apply { geometry(size) }
    // ACTUAL_COORDINATE_ROUTER
    private fun cancelOrdinaryInput(): Boolean { coordinateInput.cancel(); return inputControls.cancel() }
    private val phoneInput = PhoneInputMerger(controlLock, SystemClock::uptimeMillis, ::scheduleInput, { size },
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
    init {
        power(true)
        if (initialUsability) publishUsability(0, incarnation = ReceiverIncarnation("receiver", 1))
        check(receiverUsability.prepareRegion())
        launches.initialize(47)
        launches.snapshot(true)
    }
    private fun refreshModeApp() {
        modePackage = launches.currentModePackage()
        anchors.dispatch(AnchorModeAction.AppChanged(modePackage))
    }
    private fun sessionFailureReason(error: Exception, control: Boolean) = Unit
    private fun closeSafely(reason: Unit, error: Exception) { failure.compareAndSet(null, error); close() }
    private fun send(frame: Frame) {
        check(!Thread.holdsLock(controlLock))
        check(frame.channel == Wire.RECEIVER_INPUT)
        val event = ReceiverInput.from(frame.payload)
        events.add(event); effects.add("receiver:${event.kind}")
    }
    fun wire(action: Navigation) { receiveControl(Frame(Wire.NAVIGATE, payload = Navigate(action, size).bytes())) }
    fun tap() { receiveControl(Frame(Wire.TAP, payload = Tap(20, 40, size).bytes())) }
    fun scroll() { receiveControl(Frame(Wire.SCROLL, payload = Scroll(Tap(20, 40, size), 160).bytes())) }
    private fun receiveControlBody(frame: Frame): Boolean {
        when (frame.channel) {
            // ACTUAL_WIRE_INPUT
        }
        return true
    }
    private var pointerSequence = 0L
    private var routeId = 0L
    fun hid(action: PhoneHidAction, projected: Boolean, revision: Long, stamped: Boolean = false,
        bindings: Map<PhoneHidAction, PhoneHidGesture> = emptyMap()) {
        publishUsability(revision, projected)
        val source = receiverUsability.snapshot()
        val position = HeadPointerState(revision, ++pointerSequence, true, projected, 20f, 30f, Fit(0, 0, 480, 640), size)
        receiveControl(Frame(Wire.HEAD_POINTER, payload = position.bytes()))
        val now = SystemClock.uptimeMillis()
        val edge = PhoneHidEdge(action, PhoneHidPhase.DOWN, 1, 30, 30, now, now)
            .copy(bindings = bindings)
        val route = ++routeId
        val up = edge.copy(phase = PhoneHidPhase.UP)
        if (stamped) {
            phoneHidStampedEdge(route, edge, source.regionId!!, source.word)
            phoneHidStampedEdge(route, up, source.regionId!!, source.word)
        } else {
            phoneHidEdge(route, edge)
            phoneHidEdge(route, up)
        }
    }
    fun holdForeground(second: Boolean = true): Pair<CountDownLatch, CountDownLatch> {
        val entered = CountDownLatch(1); val release = CountDownLatch(1)
        val target = observations + if (second) 2 else 1
        beforeObservation = {
            if (observations == target) {
                entered.countDown()
                try { check(release.await(4, TimeUnit.SECONDS)) }
                catch (_: InterruptedException) { Thread.currentThread().interrupt() }
            }
        }
        return entered to release
    }
    fun queueHomeDuringBack(committing: CountDownLatch) {
        val receipt = receiveUserControl()
        val source = receiverUsability.snapshot().fact
        launches.contextualHome({
            committing.countDown()
            commitUserControl(receipt, source)
        }, { currentUserControl(receipt, source) })
    }
    fun settle() {
        drainInput()
        launches.snapshot(true)
        drainInput()
    }
    private fun drainInput() {
        val done = CountDownLatch(1)
        ordinaryWork.submit { done.countDown() }
        check(done.await(5, TimeUnit.SECONDS)) { "Input queue did not drain: ${failure.get()}" }
        failure.get()?.let { throw it }
    }
    fun awaitInputStopped() {
        val ended = CountDownLatch(1)
        ordinaryWork.whenTerminated { ended.countDown() }
        check(ended.await(2, TimeUnit.SECONDS)) { "Original input worker stayed active after Stop" }
    }
    override fun close() {
        running.set(false)
        receiverUsability.retire()
        videoPower.retire()
        ordinaryWork.close()
        timer.shutdownNow()
        launches.close()
        receiverUsability.closeResources()
    }
    // ACTUAL_PHONE_METHODS
}
internal class SessionInputReceipt(val current: () -> Boolean)
private interface PhoneInputTrace { fun <T> withFrame(frame: Frame, action: () -> T): T }
internal interface NavigationHidEntry {
    fun phoneHidEdge(routeId: Long, edge: PhoneHidEdge)
    fun phoneHidStampedEdge(routeId: Long, edge: PhoneHidEdge, regionId: String, word: Long)
}
private object SystemClock { fun uptimeMillis() = System.nanoTime() / 1_000_000 }
private object Process { fun myTid() = 0 }
private object Log { fun i(tag: String, msg: String) {} }
