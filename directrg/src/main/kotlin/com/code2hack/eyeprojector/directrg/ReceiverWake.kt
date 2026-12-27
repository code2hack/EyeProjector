package com.code2hack.eyeprojector.directrg

import android.content.Context
import android.content.Intent
import android.os.PowerManager
import com.code2hack.eyeprojector.protocol.*

/** Candidate public stock adapter. Submission/power acquisition is never a presentation acknowledgment. */
internal class ReceiverWake(private val context: Context, private val feature: ReceiverActivationStore,
                            private val pairingPageRequested: () -> Boolean) {
    private var held: PowerManager.WakeLock? = null
    private var windowWake: ((Boolean) -> Unit)? = null
    private var current: ReceiverDemand? = null
    private var retryable = false
    private var fulfilled: ReceiverDemand? = null
    var outcome = "STANDBY"; private set
    /** Actual sleep retires the previous wake's retries. Only a later demand may wake again. */
    fun sleepObserved() {
        current = feature.demand(); fulfilled = current; retryable = false
        release()
        outcome = "SLEEP_OBSERVED"
    }
    fun request(directive: ActivationDirective) {
        if (!feature.permits(directive)) return
        val key = feature.demand() ?: return
        if (current == key) return
        release(); current = key
        perform(directive)
    }
    fun retryPending() {
        val d = feature.directive ?: return
        if (retryable && feature.permits(d) && current == feature.demand()) perform(d)
    }
    /** A validated Activity delivery may still need Android's window wake if the power request
     * was ineffective. A restored intent or a later layout change cannot rearm a fulfilled wake. */
    fun requestWindowWake(demand: ReceiverDemand, turnScreenOn: (Boolean) -> Unit) {
        val directive = feature.directive ?: return
        if (current != demand || fulfilled == demand || feature.demand(directive) != demand ||
            !feature.permits(directive) || context.getSystemService(PowerManager::class.java).isInteractive) return
        releaseWindowWake()
        windowWake = turnScreenOn
        turnScreenOn(true)
    }

    fun releaseWindowWake(window: ((Boolean) -> Unit)? = null) {
        val original = windowWake ?: return
        if (window != null && window != original) return
        windowWake = null
        original(false)
    }

    private fun perform(directive: ActivationDirective) {
        val demand = feature.demand() ?: return
        if (demand != current || !feature.permits(directive)) return
        try {
            val power = context.getSystemService(PowerManager::class.java)
            if (!power.isInteractive) {
                try {
                    @Suppress("DEPRECATION")
                    val lock = power.newWakeLock(PowerManager.SCREEN_BRIGHT_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP,
                        "${context.packageName}:activation")
                    held = lock
                    lock.acquire()
                } catch (_: Exception) {
                    // The validated Activity can still request screen-on if the platform denied the lock.
                }
            }
            outcome = "SCREEN_WAKE_SUBMITTED"
            if (feature.demand() != demand || !feature.permits(directive)) return
            // Keep the system pairing page in front while the Phone is accepting the code.
            if (pairingPageRequested()) {
                outcome = "PAIRING_SETTINGS_ACTIVE"
                retryable = true
                return
            }
            context.startActivity(intent(context, demand))
            outcome = "ACTIVITY_LAUNCH_SUBMITTED"; retryable = false
        } catch (_: Exception) { outcome = "WAKE_OR_ACTIVITY_UNAVAILABLE_RETRYING"; retryable = true }
        finally { releaseLock() } // Wake submission is the transition; do not hold a screen lock awaiting visibility.
    }
    fun reconcile(report: PresentationReport?, failed: Boolean) {
        val d = feature.directive
        if (windowWake != null && current != feature.demand()) releaseWindowWake()
        val presented = d != null && report?.presented == true &&
            (d.goal == ActivationGoal.USABLE || report.mode == ReceiverUsabilityMode.PROJECTED) && report.activationId == d.activationId &&
            report.wakeRevision == d.wakeRevision && report.ownerEpoch == d.ownerEpoch && report.incarnation == feature.incarnation
        if (presented) { outcome = "PRESENTATION_OBSERVED"; fulfilled = feature.demand(); retryable = false; release() }
        else if (d == null || !feature.permits(d)) { retryable = false; release() }
        else {
            // Returning from startActivity is submission only. Keep the existing service
            // reconciliation tick eligible until current presentation is actually observed.
            // A fulfilled wake may sleep normally. A NEW original demand revision is required;
            // an unfulfilled submission keeps retrying, including silent launch denial.
            retryable = fulfilled != feature.demand()
            if (failed) release()
        }
    }
    private fun releaseLock() { held?.let { if (it.isHeld) it.release() }; held = null }
    fun release() {
        releaseLock()
        releaseWindowWake()
    }
    companion object {
        const val ACTIVATION = "eyeprojector.activation"
        const val REVISION = "eyeprojector.wakeRevision"
        const val INCARNATION = "eyeprojector.receiverIncarnation"
        const val SEQUENCE = "eyeprojector.receiverSequence"
        const val OWNER = "eyeprojector.backendOwner"
        const val GOAL = "eyeprojector.presentationGoal"
        fun intent(context: Context, demand: ReceiverDemand) = Intent(context, ReceiverActivity::class.java)
            .putExtra(ACTIVATION, demand.activationId).putExtra(REVISION, demand.wakeRevision)
            .putExtra(INCARNATION, demand.incarnation.id).putExtra(SEQUENCE, demand.incarnation.sequence)
            .putExtra(OWNER, demand.ownerEpoch).putExtra(GOAL, demand.goal.name)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        fun readIntent(intent: Intent): ReceiverDemand? {
            val h = intent.getStringExtra(ACTIVATION) ?: return null
            val i = intent.getStringExtra(INCARNATION) ?: return null
            val owner = intent.getStringExtra(OWNER) ?: return null
            val goal = ActivationGoal.entries.firstOrNull { it.name == intent.getStringExtra(GOAL) } ?: return null
            return ReceiverDemand(h, owner, intent.getLongExtra(REVISION, -1),
                ReceiverIncarnation(i, intent.getLongExtra(SEQUENCE, -1)), goal)
        }
    }
}
