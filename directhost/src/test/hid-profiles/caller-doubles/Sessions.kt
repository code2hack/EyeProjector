package com.code2hack.eyeprojector.directhost

import android.content.Context
import com.code2hack.eyeprojector.directhost.activation.*
import com.code2hack.eyeprojector.directhost.activation.snapshot.*
import com.code2hack.eyeprojector.directhost.input.PhoneHidRoute
import com.code2hack.eyeprojector.protocol.PhoneHidEdge

data class ProjectionContext(val ownerEpoch: String, val projectionToken: String) {
    val available get() = ownerEpoch.isNotEmpty() && projectionToken.isNotEmpty()
}
internal object UserControls { const val RECOGNITION = "recognition" }
internal class PhoneSessionController {
    val bootstrap = Bootstrap(this)
    val calls = mutableListOf<Triple<String, PhoneHidRoute, PhoneHidEdge?>>()
    val wakeRequests = mutableListOf<Pair<HidWakeRequest, HidInputAuthority?>>()
    val context = ProjectionContext("fixture-attempt", "fixture-session")
    val handle = ActivationHandle()
    lateinit var snapshot: NativeSnapshotWriter
    fun openSnapshot(mode: Int?) {
        snapshot = NativeSnapshotWriter.create(context)
        if (mode != null) snapshot.publish(mode)
    }
    var stateChanged: () -> Unit = {}
    var invalidateInput: (Boolean) -> Unit = {}
    var next = 0
    fun userControl() = true
    fun captureHidAuthority() = HidInputAuthority(handle, context.ownerEpoch, context, 0, 0, 0)
    fun isHidAuthorityCurrent(authority: HidInputAuthority) = authority == captureHidAuthority()
    fun retireHidRegion(authority: HidInputAuthority) = Unit
    fun installHidRegion(authority: HidInputAuthority, region: String): HidInputAuthority? = authority
    fun requestHidActivation(wake: HidWakeRequest, original: HidInputAuthority? = null) =
        handle.also { wakeRequests.add(wake to original) }
    fun onHidInputInvalidated(callback: (Boolean) -> Unit) { invalidateInput = callback }
    fun observeState(callback: () -> Unit) { stateChanged = callback }
    fun capture(down: PhoneHidEdge): PhoneHidRoute = PhoneHidRoute(++next).also { calls.add(Triple("capture", it, down)) }
    fun submitPhoneHid(route: PhoneHidRoute, edge: PhoneHidEdge) { calls.add(Triple("submit", route, edge)) }
    fun cancelPhoneHid(route: PhoneHidRoute, at: Long) { calls.add(Triple("cancel", route, null)) }
    companion object {
        val fixture = PhoneSessionController()
        fun get(context: Context) = fixture
    }
}
internal class Bootstrap(private val sessions: PhoneSessionController) {
    val modeOwner = ModeOwner()
    fun userControl(kind: String) = true
    fun capturePhoneHidSnapshot(expected: ProjectionContext): PhoneHidSnapshotSource = object : PhoneHidSnapshotSource {
        override val context = sessions.context
        override fun current() = context == expected
        override fun prepare() = NativeSnapshotReadLane.prepare(sessions.snapshot.descriptor(), this.context)
        override fun route(down: PhoneHidEdge, regionId: String, word: Long): PhoneHidRoute {
            check(regionId == sessions.snapshot.regionId && SnapshotWord.stamp(word) != 0L)
            return sessions.capture(down)
        }
    }
}
internal class ModeOwner { fun captureOriginal(): com.code2hack.eyeprojector.directhost.input.PhoneHidOriginal? = null }
