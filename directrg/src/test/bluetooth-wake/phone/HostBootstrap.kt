package com.code2hack.eyeprojector.directhost

import android.content.Context
import com.code2hack.eyeprojector.directhost.activation.*
import com.code2hack.eyeprojector.directhost.input.PhoneHidOriginal
import com.code2hack.eyeprojector.directhost.input.PhoneHidRoute
import com.code2hack.eyeprojector.directhost.notifications.*
import com.code2hack.eyeprojector.protocol.*
import java.io.Closeable

/** Only the shell/Binder boundary. The actual Phone controller, stores and activation engine run. */
class HostBootstrap private constructor() {
    enum class Setup { AVAILABLE }
    data class Status(val backend: String, val sessionEpoch: String = "", val projectionToken: String = "") {
        val setup = Setup.AVAILABLE
        val rejectedEpoch: String? = null
        val detail: String? = null
        val projectionContext get() = ProjectionContext(sessionEpoch, projectionToken)
        fun retainsWorkspace(epoch: String) = epoch == sessionEpoch
    }
    private var state = Status("STOPPED")
    private lateinit var authority: ActivationContextAuthority
    private lateinit var observer: (Status) -> Unit
    internal var session: IPhoneInputSession? = null
    internal val modeOwner = ModeOwner()
    internal inner class ModeOwner {
        fun captureOriginal(): PhoneHidOriginal {
            val source = session
            return PhoneHidOriginal(source, state.projectionContext) { session === source }
        }
        fun acceptsPresentation(context: ProjectionContext, report: PresentationReport) =
            context == state.projectionContext && report.ownerEpoch == state.sessionEpoch
    }
    internal fun registerActivationAuthority(authority: ActivationContextAuthority): Closeable {
        this.authority = authority
        return Closeable { authority.detach(this) }
    }
    fun observeRetiredBackendWitness(observer: (Status) -> Unit) = Closeable {}
    fun observe(observer: (Status) -> Unit) { this.observer = observer; observer(state) }
    fun status() = state
    fun start(epoch: String) {
        state = Status("STREAMING", epoch, "media")
        authority.install(this, ActivationContextFact(this, 1, 1, state.projectionContext, true))
        observer(state)
    }
    fun stop() { state = Status("STOPPED", state.sessionEpoch); authority.detach(this); observer(state) }
    fun userControl(expected: ProjectionContext? = null, kind: Int = 0) = true
    fun stopBeforeForget(done: () -> Unit) = done()
    fun capturePhoneHidRoute(down: PhoneHidEdge): PhoneHidRoute? = null
    fun launchApp(name: String, target: ProjectionContext, done: (ProjectionDisplayState?) -> Unit): Unit = error("Unused")
    fun launchNotification(carrier: NotificationLaunchCarrier, done: (NotificationDispatchOutcome) -> Unit): Unit = error("Unused")
    fun projectionDisplayState(target: ProjectionContext, done: (ProjectionDisplayState?) -> Unit): Unit = error("Unused")
    fun projectionDisplayState(done: (ProjectionDisplayState?) -> Unit): Unit = error("Unused")
    fun requestScale(value: Double, target: ProjectionContext, done: (ScaleState?) -> Unit): Unit = error("Unused")
    fun scaleState(target: ProjectionContext, done: (ScaleState?) -> Unit): Unit = error("Unused")
    fun requestPanelOff(done: (PanelPowerState?) -> Unit): Unit = error("Unused")
    fun requestPanelOff(target: ProjectionContext, done: (PanelPowerState?) -> Unit): Unit = error("Unused")
    fun panelState(done: (PanelPowerState?) -> Unit): Unit = error("Unused")
    companion object { fun get(context: Context) = HostBootstrap() }
}
class PanelPowerState
