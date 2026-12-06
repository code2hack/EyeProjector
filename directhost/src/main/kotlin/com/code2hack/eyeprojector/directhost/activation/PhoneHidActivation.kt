package com.code2hack.eyeprojector.directhost.activation

import com.code2hack.eyeprojector.directhost.input.PhoneHidOriginal
import com.code2hack.eyeprojector.directhost.input.PhoneHidRoute
import com.code2hack.eyeprojector.protocol.PhoneHidEdge

/** One fresh-DOWN decision. Route closure holds primitives/original proxy, never a native mapping. */
internal data class PhoneHidCapture(
    val disposition: PhoneHidDisposition,
    val wake: HidWakeRequest? = null,
    val route: ((PhoneHidEdge) -> PhoneHidRoute?)? = null,
    val routeOriginal: ((PhoneHidEdge, com.code2hack.eyeprojector.directhost.input.PhoneHidOriginal) -> PhoneHidRoute?)? = null,
    val origin: PhoneHidOrigin? = null,
)

/** Pinned DOWN receipt. The snapshot word is sampled later, on the reader's own lane. */
internal class PhoneHidOrigin(val route: PhoneHidOriginal, val authority: HidInputAuthority,
    private val currentAuthority: () -> Boolean) {
    fun current(): Boolean = !route.discarded && currentAuthority()
}

/** Local injection seam; a capture is not a platform wake or injection result. */
internal interface PhoneHidActivation {
    /** Pure current-state snapshot. Must not publish feedback or reenter input. */
    fun needsWake(): Boolean
    /** Compatibility defaults let isolated port tests declare their local state explicitly. */
    fun capture(): PhoneHidCapture = PhoneHidCapture(if (needsWake()) PhoneHidDisposition.UNKNOWN else PhoneHidDisposition.USABLE)
    fun capture(origin: PhoneHidOrigin): PhoneHidCapture? = capture().copy(origin = origin)
    fun request(cause: ActivationCause, capture: PhoneHidCapture) = request(cause)
    /** May reenter input, including Stop, a terminal edge or another physical DOWN. */
    fun request(cause: ActivationCause)

    /** Shared Phone session integration is separately allocated; preserve existing routing meanwhile. */
    object Unwired : PhoneHidActivation {
        override fun needsWake() = false
        override fun request(cause: ActivationCause) = Unit
    }
}
