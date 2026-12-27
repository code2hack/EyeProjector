package com.code2hack.eyeprojector.directrg

import com.code2hack.eyeprojector.protocol.SessionPhase
import com.code2hack.eyeprojector.protocol.SessionState

/** Only recoverable media loss makes an attempted epoch eligible again. */
internal class SessionAttachment {
    private val consumed = mutableSetOf<String>()
    private var retryEpoch: String? = null
    private var retryAfterNs = 0L
    var epoch: String? = null
        private set
    val targetEpoch: String? get() = epoch ?: retryEpoch

    fun available(state: SessionState, paired: Boolean = false, nowNs: Long = System.nanoTime()): Boolean {
        val ready = state.phase == SessionPhase.AVAILABLE ||
            paired && state.phase in setOf(SessionPhase.CONNECTING, SessionPhase.STREAMING)
        if (epoch != null || !ready || state.epoch in consumed ||
            retryEpoch != null && nowNs - retryAfterNs < 0) return false
        retryEpoch?.takeIf { it != state.epoch }?.let(consumed::add)
        epoch = state.epoch
        retryEpoch = null
        return true
    }

    fun retry(original: String, nowNs: Long = System.nanoTime(), immediate: Boolean = false) {
        if (epoch != original || original in consumed) return
        retryEpoch = original
        retryAfterNs = if (immediate) nowNs else nowNs + PairedSessionClient.POLL_INTERVAL_NS
    }

    fun networkRestored() {
        if (retryEpoch != null) retryAfterNs = System.nanoTime()
    }

    fun release(): String? = epoch.also { original ->
        if (original != null && original != retryEpoch) consumed.add(original)
        epoch = null
    }

    fun suppress(epoch: String) {
        consumed.add(epoch)
        if (retryEpoch == epoch) retryEpoch = null
    }
}
