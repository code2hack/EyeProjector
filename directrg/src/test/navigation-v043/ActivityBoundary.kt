package com.code2hack.eyeprojector.directrg

import com.code2hack.eyeprojector.protocol.*
import android.content.*
import java.io.File
import org.json.JSONObject

internal object Gravity { const val CENTER = 17 }
internal object FrameLayout { data class LayoutParams(val width: Int, val height: Int, val gravity: Int) }

/** Android widgets, retained owner/session and cancellation are named host boundaries. */
internal class Node {
    var visibility = View.VISIBLE
    var width = 1000; var height = 800
    var layoutParams = FrameLayout.LayoutParams(0, 0, Gravity.CENTER)
    fun scrollTo(x: Int, y: Int) {}
    fun stop() {}
}
internal object View { const val VISIBLE = 0; const val GONE = 8 }
internal object Log { fun w(tag: String, text: String) {} }
internal data class ReceiverLaunchScope(val id: String, val trigger: String)
internal class ProjectionSession {
    val workspace = Any()
    val queued = mutableListOf<Navigation>()
    var onNavigate: () -> Unit = {}
    fun navigate(action: Navigation): Boolean { queued.add(action); onNavigate(); return true }
}
internal class ReceiverSessionOwner(var session: ProjectionSession?) {
    var inputRevision = 0L
    data class Snapshot(val session: ProjectionSession?, val epoch: String)
    fun snapshot() = Snapshot(session, "original-epoch")
    val cancellations = mutableListOf<Triple<ReceiverLaunchScope, ProjectionSession?, String?>>()
    var onDisconnect: () -> Unit = {}
    fun disconnect(scope: ReceiverLaunchScope, activationId: String?, originalSession: ProjectionSession?, originalEpoch: String?) {
        cancellations.add(Triple(scope, originalSession, originalEpoch)); onDisconnect()
    }
}
internal object ReceiverSessionService {
    fun cancelIntent(context: Any, scope: ReceiverLaunchScope, activation: String?) = scope to activation
}
internal class Sleep : NodeBoundary() {
    fun sleep() = true
}
internal open class NodeBoundary { fun stop() {} }
internal class ActivityNavigationBoundary : Context() {
    var session: ProjectionSession? = ProjectionSession()
    var owner: ReceiverSessionOwner? = ReceiverSessionOwner(session)
    val presentation = SessionPresentation().apply { streaming() }
    val root = Node(); val connectionView = Node().apply { visibility = View.GONE }; val mainControls = Node()
    val connectionScroll = Node()
    val screen = Node()
    val filesDir = File(System.getProperty("java.io.tmpdir"), "navigation-fixture-${System.nanoTime()}").apply { mkdirs(); deleteOnExit() }
    class Display(val rotation: Int = 0)
    val display: Display? = Display()
    val nativeSwipeInput = NativeSwipeNavigationInput(this) { if (usable()) dispatchNavigation(it, ReceiverControlSource.NATIVE_SWIPE) }
    val longTouch = Node(); val padContact = Node(); val pointer = Node(); val shellPadContact = Sleep()
    var currentGeometry: Geometry? = Geometry(480, 640)
    var streaming = true; var resumed = true; var bindingValid = true; var focus = true
    var inputGeneration = 0L
    val launchScope = ReceiverLaunchScope("original-scope", "original-trigger")
    val visibleActivation: String? = "original-activation"
    var pendingExit: Pair<ReceiverLaunchScope, String?>? = null
    var finished = false
    var launcher: Intent? = null
    var serviceCancellation: Pair<ReceiverLaunchScope, String?>? = null
    var onCancel: () -> Unit = {}
    var onPublication: () -> Unit = {}
    val completed = CompletedReceiverInput({ 1000 }, { inputGeneration }, { usable() && localInputVisible() }, {},
        { true }, { _, _ -> true }, {}, ::completedNavigation)
    init { nativeSwipeInput.start() }
    private fun usable() = resumed && focus
    private fun localInputVisible() = connectionView.visibility == View.VISIBLE
    private fun projectedInput() = streaming && presentation.projectedInput
    // ACTUAL_CONTEXT
    private fun cancelInputRevision(): Long? = cancelInputOperation()?.first
    private fun cancelInput(): Boolean = cancelInputRevision() != null
    private fun cancelInputOperation(cancelFunction: Boolean = true, reason: String = "input"): Pair<Long, InputRetirement>? {
        val originalSession = session; val originalOwner = owner
        val revision = ++inputGeneration; owner?.inputRevision = revision
        originalSession?.queued?.clear() // Models the real queue retirement, including queued navigation.
        onCancel()
        val retirement = InputRetirement({}, {
            session !== originalSession || owner !== originalOwner || inputGeneration != revision
        })
        val result = (revision to retirement).takeUnless { retirement.superseded() }
        if (result != null) onPublication()
        return result
    }
    private fun updatePointerBounds() {}
    private fun publishHeadPointer() { onPublication() }
    private fun finish() { finished = true }
    private fun startActivity(intent: Intent) { launcher = intent }
    private fun startForegroundService(intent: Pair<ReceiverLaunchScope, String?>) { serviceCancellation = intent }
    fun swipe(action: ContextualNavigationAction) {
        val firmware = if (action == ContextualNavigationAction.BACK) "com.android.action.ACTION_TWO_FINGER_SWIPE_BACK"
            else "com.android.action.ACTION_TWO_FINGER_SWIPE_FORWARD"
        receivers.single().onReceive(this, Intent(firmware))
    }
    fun completed(kind: ReceiverInputKind) = completed.accept(ReceiverInput(kind, inputGeneration))
    // ACTUAL_ACTIVITY_METHODS
}
internal data class PointerPosition(val x: Float, val y: Float, val available: Boolean)
internal class HeldPointerDispatcher {
    data class Event(val phase: Touch.Phase, val contactId: Long, val timeMs: Long, val position: PointerPosition)
}
