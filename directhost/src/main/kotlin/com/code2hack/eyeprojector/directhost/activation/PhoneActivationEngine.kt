package com.code2hack.eyeprojector.directhost.activation

import com.code2hack.eyeprojector.directhost.ProjectionContext
import com.code2hack.eyeprojector.directhost.SessionController
import com.code2hack.eyeprojector.directhost.history
import com.code2hack.eyeprojector.protocol.*
import java.util.UUID

/** Ordered feature-writer lane. Existing core owns all admission, resources and release. */
internal class PhoneActivationEngine(
    private val core: SessionController,
    private val read: () -> ActivationJournal,
    private val write: (ActivationJournal) -> Unit,
    private val setup: () -> String?,
    private val context: () -> ProjectionContext,
    private val newId: () -> String = { UUID.randomUUID().toString() },
    private val contextRevision: () -> Long = { 0L },
    private val retainsWorkspace: (String) -> Boolean = { false },
    private val admitsPresentation: (ProjectionContext, PresentationReport) -> Boolean = { _, _ -> true },
) {
    val local = PhoneActivationOwner<ProjectionContext>()
    @Volatile var journal = read(); private set
    var handle: ActivationHandle? = journal.current?.takeIf { it.desired }?.let { local.restoreActivation(it.id, ActivationCause.GLASSES_LAUNCH) }; private set
    private var localAttempt: ActivationAttempt? = null
    private val canceledLocalAttempts = mutableMapOf<String, ActivationAttempt>()
    private var lastContext = ProjectionContext()
    private var lastContextRevision = contextRevision()
    private var presentation: PresentationReport? = null
    var inputPresentation: PresentationReport? = null; private set
    val goalPresentation get() = presentation
    val attempt get() = localAttempt
    val inputUsable get(): Boolean {
        val c = journal.current ?: return false
        val report = inputPresentation ?: return false
        val actual = core.ownership()
        return c.desired && c.id !in journal.canceled && report.presented && report.activationId == c.id &&
            report.incarnation == journal.incarnation && report.ownerEpoch == c.ownerEpoch &&
            actual.resourceOwner == c.ownerEpoch && !actual.releasing && actual.state.phase.active &&
            lastContext.available && lastContext.ownerEpoch == c.ownerEpoch
    }
    private var presentationRevision = -1L
    private var demandPending = false
    // Keep a consumed original terminal even when its atomic journal write needs retrying.
    private val pendingConsumedControls = linkedSetOf<RemoteControlKey>()
    private val pendingConsumedAdmissions = linkedMapOf<String, String>()
    val desired get() = journal.current?.desired == true
    val ready get() = handle?.let { local.state(it).phase == ActivationPhase.READY } == true
    private fun save(value: ActivationJournal) {
        try { write(value); journal = value }
        catch (error: Exception) {
            // A failed return can follow publication. Complete this turn only if the durable
            // journal confirms the exact transition, so a retry never issues a second wake.
            journal = read()
            if (journal != value) throw error
        }
    }
    fun resolve(id: String) = journal.aliases[id] ?: id
    private fun retireLocal(id: String) {
        if (handle?.id == id) {
            local.cancelActivation(handle!!)?.let { canceledLocalAttempts[it.id] = it }
            handle = null; localAttempt = null; presentation = null; inputPresentation = null
        }
    }

    fun request(cause: ActivationCause, id: String = newId(), demandId: String? = null): ActivationHandle {
        val original = journal.aliases[id]
        if (original != null && (original != journal.current?.id || !desired)) return ActivationHandle(original, cause)
        if (desired) {
            val h = handle!!
            val aliases = if (id != h.id && original == null) journal.aliases.history().withEntry(id, h.id) else journal.aliases
            val originalDemand = journal.current!!
            if (demandId != null && originalDemand.demandId != demandId) {
                save(journal.copy(aliases = aliases, current = originalDemand.copy(goal = ActivationGoal.PROJECTED,
                    demandId = demandId, wakeRevision = originalDemand.wakeRevision + 1)))
                presentation = null; demandPending = true
                localAttempt?.let(local::awaitingPresentation)
            }
            // Weaker requests join the current PROJECTED demand; only a new wake after loss advances it.
            else if (!ready && !demandPending) {
                val c = journal.current!!
                save(journal.copy(aliases = aliases, current = c.copy(wakeRevision = c.wakeRevision + 1)))
                presentation = null; demandPending = true
            } else if (aliases !== journal.aliases) save(journal.copy(aliases = aliases))
            return h
        }
        save(journal.copy(current = DesiredActivation(id, goal = if (demandId == null) ActivationGoal.USABLE else ActivationGoal.PROJECTED,
            demandId = demandId), aliases = journal.aliases.history().withEntry(id, id)))
        handle = local.restoreActivation(id, cause)
        localAttempt = null; presentation = null; inputPresentation = null; presentationRevision = -1; demandPending = true
        return handle!!
    }

    /** Original observed native NONE, never pointer absence or setup UNKNOWN. Writer lane only. */
    fun observeHidWake(wake: HidWakeRequest, wakeAlreadyIssued: Boolean = false): Boolean {
        if (wake.disposition != PhoneHidDisposition.NONE) return false
        val original = wake.authority; val c = journal.current ?: return false
        if (!c.desired || c.id in journal.canceled || original.handle == null ||
            resolve(original.handle.id) != c.id || original.attemptId != c.attempt ||
            original.context != context() || original.context.ownerEpoch != c.ownerEpoch ||
            wake.regionId == null || wake.word == null || (wake.word ushr 2) == 0L || (wake.word and 3L) != 0L) return false
        presentation = null; inputPresentation = null
        localAttempt?.let(local::invalidatePresentation)
        // A fresh press on an unavailable receiver can retry an earlier unfulfilled wake.
        // A request issued in this same actor turn already carries the fresh revision.
        if (!wakeAlreadyIssued) save(journal.copy(current = c.copy(wakeRevision = c.wakeRevision + 1)))
        demandPending = true
        return true
    }

    fun start(expectedEpoch: String? = null): SessionState {
        if (expectedEpoch != null && !core.acceptsStartCaller(expectedEpoch)) return core.state()
        request(ActivationCause.PHONE_START)
        tick()
        return state()
    }
    fun stop(expectedEpoch: String? = null): SessionState {
        if (expectedEpoch != null && !core.acceptsStopCaller(expectedEpoch)) return core.state()
        if (expectedEpoch == null) journal.current?.let { cancel(it.id) }
        else core.stopCallerOwner(expectedEpoch)?.let { owner -> journal.attempts[owner]?.activation?.let(::cancel) }
        // A legacy backend with no feature mapping still retains its original epoch-bound semantics.
        if (expectedEpoch != null) core.stop(expectedEpoch) else if (!desired) core.ownership().resourceOwner?.let { owner ->
            if (journal.attempts[owner] == null) core.stop(owner)
        }
        tick()
        return state()
    }
    fun cancel(requested: String, initialOriginal: String? = null) {
        // Only the facade's immutable first journal observation supplies initialOriginal.
        // Unknown remote T / arbitrary stale H cancellation never resolves against journal.current.
        val id = journal.aliases[requested] ?: initialOriginal ?: requested
        val c = journal.current
        save(journal.copy(aliases = journal.aliases.history().withEntry(requested, id), canceled = journal.canceled.withEntry(id),
            current = c?.takeIf { it.id == id }?.copy(desired = false) ?: c))
        retireLocal(id)
        cancelActualOwner()
    }
    private fun cancelActualOwner() {
        val actual = core.ownership().resourceOwner ?: return
        val a = journal.attempts[actual] ?: return
        if (a.activation in journal.canceled) core.cancelStart(a.baseline, actual)
    }

    private fun controlKey(request: SessionControl.Request): RemoteControlKey? = request.remoteControlKey()?.let {
        if (it.kind == RemoteControlKind.CANCEL_ACTIVATION) it.copy(id = resolve(it.id)) else it
    }

    fun consumedRemoteControl(request: SessionControl.Request): Boolean = controlKey(request)?.let {
        it in journal.consumedControls || it in pendingConsumedControls
    } == true

    fun remoteControlConsumed(request: SessionControl.Request, receipt: RemoteControlReceipt?): Boolean =
        consumedRemoteControl(request) ||
            requiresUserControl(request) && receipt?.admit { ownsParkedCancellation(request, it) } == false

    private fun ownsParkedCancellation(request: SessionControl.Request, owner: String): Boolean {
        val trigger = request.cancelTrigger
        val cancel = request.cancelActivation
        val activation = when {
            trigger != null -> journal.triggers[trigger.triggerId]?.activation
            cancel != null -> resolve(cancel.activationId)
            else -> null
        } ?: return false
        val current = journal.current ?: return false
        return activation == current.id && current.ownerEpoch == owner && journal.attempts[owner]?.activation == activation &&
            core.ownership().resourceOwner == owner && retainsWorkspace(owner)
    }

    /** Classification uses the original trigger/activation, not whichever Hold is current. */
    fun requiresUserControl(request: SessionControl.Request): Boolean {
        if (consumedRemoteControl(request)) return false
        request.cancelTrigger?.let { cancel ->
            val old = journal.triggers[cancel.triggerId] ?: return false
            return !old.canceled && old.activation !in journal.canceled &&
                old.activation == journal.current?.id && journal.current?.desired == true
        }
        request.cancelActivation?.let { cancel ->
            val original = resolve(cancel.activationId)
            return original !in journal.canceled && original == journal.current?.id && journal.current?.desired == true
        }
        val incoming = request.incarnation
        val current = journal.incarnation
        if (incoming != null && current != null && incoming != current && incoming.sequence <= current.sequence) return false
        request.intent?.let { return it.triggerId !in journal.triggers }
        return when (request.operation) {
            SessionControl.Operation.START -> core.acceptsStartCaller(request.epoch)
            SessionControl.Operation.STOP -> core.acceptsStopCaller(request.startEpoch.ifEmpty { request.epoch })
            else -> false
        }
    }

    fun remoteControlRecorded(request: SessionControl.Request): Boolean {
        if (consumedRemoteControl(request)) return controlKey(request) in journal.consumedControls
        request.cancelTrigger?.let { return journal.triggers[it.triggerId]?.canceled == true }
        request.cancelActivation?.let { return resolve(it.activationId) in journal.canceled }
        request.intent?.let { return it.triggerId in journal.triggers }
        return false
    }

    /** A consumed control gets a terminal receipt, without executing its activation/cancel handler. */
    fun consumeRemoteControl(request: SessionControl.Request): SessionState {
        controlKey(request)?.let(pendingConsumedControls::add)
        request.intent?.let { pendingConsumedAdmissions.putIfAbsent(it.triggerId, request.startEpoch) }
        request.cancelTrigger?.let { pendingConsumedAdmissions.putIfAbsent(it.triggerId, it.admissionId) }
        request.cancelTrigger?.let { cancel -> journal.triggers[cancel.triggerId]?.activation?.let { activation ->
            // The paired reconciler sends T cancellation and then its H cancellation for one action.
            pendingConsumedControls.add(RemoteControlKey(RemoteControlKind.CANCEL_ACTIVATION, resolve(activation)))
        } }
        var triggers = journal.triggers.history()
        var consumed = journal.consumedControls
        for (key in pendingConsumedControls) consumed = consumed.withEntry(key)
        for (key in pendingConsumedControls) when (key.kind) {
            RemoteControlKind.INTENT -> if (key.id !in triggers)
                triggers = triggers.withEntry(key.id, TriggerBinding(null, pendingConsumedAdmissions[key.id].orEmpty(), canceled = true))
            RemoteControlKind.CANCEL_TRIGGER -> triggers = triggers.withEntry(key.id,
                (triggers[key.id] ?: TriggerBinding(null, pendingConsumedAdmissions[key.id].orEmpty())).copy(canceled = true))
            else -> Unit
        }
        if (triggers !== journal.triggers || consumed !== journal.consumedControls)
            save(journal.copy(triggers = triggers, consumedControls = consumed))
        pendingConsumedControls.clear()
        pendingConsumedAdmissions.clear()
        val result = reply(core.state(), request.cancelTrigger?.triggerId ?: request.intent?.triggerId)
        return result.copy(activation = result.activation?.copy(cancelAcknowledged = request.cancelActivation?.activationId))
    }

    fun command(request: SessionControl.Request, presentationSource: Long? = null): SessionState {
        if (consumedRemoteControl(request)) return consumeRemoteControl(request)
        request.incarnation?.let { incoming ->
            val old = journal.incarnation
            if (old == null || incoming.sequence > old.sequence) {
                save(journal.copy(incarnation = incoming)); presentation = null; inputPresentation = null; presentationRevision = -1
                localAttempt?.let(local::awaitingPresentation)
            }
        }
        request.cancelTrigger?.let { cancel ->
            val old = journal.triggers[cancel.triggerId]
            // Original T and its mapped whole-H cancellation are one durable transition.
            val h = old?.activation
            val c = journal.current
            save(journal.copy(triggers = journal.triggers.history().withEntry(cancel.triggerId,
                (old ?: TriggerBinding(null, cancel.admissionId)).copy(canceled = true)),
                canceled = if (h == null) journal.canceled else journal.canceled.withEntry(h),
                current = c?.takeIf { it.id == h }?.copy(desired = false) ?: c))
            h?.let(::retireLocal)
            cancelActualOwner()
        }
        request.cancelActivation?.let { cancel(it.activationId) }
        val incoming = request.intent
        if (request.cancelTrigger != null || request.cancelActivation != null) {
            tick()
            return reply(core.state(), request.cancelTrigger?.triggerId).let { it.copy(activation = it.activation?.copy(cancelAcknowledged = request.cancelActivation?.activationId)) }
        }
        if (request.incarnation != null && request.incarnation != journal.incarnation) return reply(core.state(), incoming?.triggerId)
        if (incoming != null) {
            val old = journal.triggers[incoming.triggerId]
            if (old?.canceled == true || old?.activation in journal.canceled) return reply(core.state(), incoming.triggerId)
            if (old == null) {
                if (request.operation == SessionControl.Operation.START && !core.acceptsStartCaller(request.epoch))
                    return reply(core.state(), incoming.triggerId)
                val id = if (desired) handle!!.id else newId()
                // H and T->H are ONE journal write. A crash cannot leave an orphan desired H.
                save(journal.copy(current = if (desired) journal.current else DesiredActivation(id),
                    triggers = journal.triggers.history().withEntry(incoming.triggerId, TriggerBinding(id, request.startEpoch))))
                if (handle == null) handle = local.restoreActivation(id, ActivationCause.GLASSES_LAUNCH)
            }
        }
        reconcilePresentationContext()
        if (presentationSource == null || presentationSource == lastContextRevision)
            request.presentation?.let(::observePresentation)
        // Feature START is driven by the durable desired owner. Legacy attempt cleanup stays core-only.
        val coreRequest = if (incoming != null && request.operation == SessionControl.Operation.START)
            request.copy(operation = SessionControl.Operation.STATUS) else request
        val result = core.command(coreRequest, setup())
        tick()
        val triggerId = request.cancelTrigger?.triggerId ?: incoming?.triggerId
        val after = if (request.startEpoch.isNotEmpty() && request.operation != SessionControl.Operation.STOP)
            core.command(SessionControl.Request.observeAttempt(request.startEpoch)) else result
        return reply(after, triggerId)
    }

    fun tick() {
        journal.current?.takeIf { !it.desired || it.id in journal.canceled }?.let { retireLocal(it.id) }
        if (handle == null) journal.current?.takeIf { it.desired && it.id !in journal.canceled }?.let {
            handle = local.restoreActivation(it.id, ActivationCause.GLASSES_LAUNCH)
        }
        core.state() // Explicit ledger reconciliation on this writer lane, never in HID snapshot reads.
        cancelActualOwner()
        if (core.ownership().released) {
            canceledLocalAttempts.values.forEach(local::released); canceledLocalAttempts.clear()
        }
        var c = journal.current ?: return
        if (!c.desired || c.id in journal.canceled) return
        val actual = core.ownership()
        val contextNow = reconcilePresentationContext()
        inputPresentation?.let {
            if (!admitsPresentation(contextNow, it)) {
                inputPresentation = null
                presentation = null
                localAttempt?.let(local::invalidatePresentation)
            }
        }
        if (c.attempt != null && actual.released) {
            localAttempt?.let { local.released(it) }; localAttempt = null
            save(journal.copy(current = c.copy(attempt = null, ownerEpoch = "")))
            c = journal.current!!
        }
        if (c.attempt == null && actual.resourceOwner != null && !actual.releasing && actual.state.phase.active &&
            journal.attempts[actual.resourceOwner] == null) {
            val a = actual.resourceOwner
            save(journal.copy(current = c.copy(attempt = a, ownerEpoch = a),
                attempts = journal.attempts.history().withEntry(a, FeatureAttempt(c.id, a))))
            c = journal.current!!
        }
        if (c.attempt == null) {
            if (!actual.released) return
            setup()?.let { return }
            val a = newId()
            // Journal A->H before core admission; a crash between these writes can only retry this A.
            save(journal.copy(current = c.copy(attempt = a),
                attempts = journal.attempts.history().withEntry(a, FeatureAttempt(c.id, actual.state.epoch))))
            c = journal.current!!
        }
        val a = c.attempt!!
        if (localAttempt?.id != a) localAttempt = local.beginAttempt(handle!!, a)
        val binding = journal.attempts[a] ?: return
        if (actual.resourceOwner == null && actual.released) core.start(binding.baseline, a, setup())
        val after = core.ownership()
        val owner = after.resourceOwner?.takeIf { it == a }
        if (owner != null && c.ownerEpoch != owner) save(journal.copy(current = journal.current!!.copy(ownerEpoch = owner)))
        if (after.releasing || after.state.phase in setOf(SessionPhase.FAILED, SessionPhase.STOPPING))
            localAttempt?.let { local.releasing(it, after.state.detail) }
        else if (after.state.phase == SessionPhase.UNKNOWN) localAttempt?.let(local::awaitingPresentation)
        else if (setup() != null) localAttempt?.let { local.setupRequired(it, setup().orEmpty()) }
        val report = presentation
        if (report != null && satisfies(c.goal, report.mode) && owner != null && contextNow.available && contextNow.ownerEpoch == owner &&
            report.ownerEpoch == owner && report.activationId == c.id && report.wakeRevision == c.wakeRevision)
            localAttempt?.let { local.ready(it, contextNow) }
    }

    private fun reconcilePresentationContext(): ProjectionContext {
        val now = context()
        val revision = contextRevision()
        val changedSource = revision != lastContextRevision
        if (now != lastContext || changedSource) {
            lastContext = now; lastContextRevision = revision; presentation = null; inputPresentation = null
            localAttempt?.let(local::invalidatePresentation)
            // Typed reattachment already publishes fresh Receiver presentation for this workspace.
            // Only explicit wake demand should advance its wake revision.
            if (changedSource) journal.current?.takeIf {
                it.desired && it.attempt != null && !retainsWorkspace(it.ownerEpoch)
            }?.let { c ->
                save(journal.copy(current = c.copy(wakeRevision = c.wakeRevision + 1)))
                demandPending = true
            }
        }
        return now
    }

    fun acceptsPresentation(report: PresentationReport): Boolean {
        val c = journal.current ?: return false
        return c.desired && c.id !in journal.canceled && report.incarnation == journal.incarnation &&
            report.revision > presentationRevision && report.activationId == c.id && report.ownerEpoch == c.ownerEpoch &&
            report.wakeRevision <= c.wakeRevision && admitsPresentation(context(), report)
    }
    private fun satisfies(goal: ActivationGoal, mode: ReceiverUsabilityMode) =
        mode == ReceiverUsabilityMode.PROJECTED || goal == ActivationGoal.USABLE && mode == ReceiverUsabilityMode.LOCAL_PANEL

    private fun observePresentation(report: PresentationReport) {
        val c = journal.current ?: return
        if (!acceptsPresentation(report)) return
        // One source-order high-water mark: newer NONE still retires input even for an older demand revision.
        presentationRevision = report.revision; inputPresentation = report
        presentation = report.takeIf { it.wakeRevision == c.wakeRevision && satisfies(c.goal, it.mode) }
        if (presentation != null) demandPending = false
        else localAttempt?.let(local::awaitingPresentation)
    }
    fun state() = reply(core.state(), null)
    private fun reply(value: SessionState, triggerId: String?): SessionState {
        val c = journal.current
        val t = triggerId?.let { id -> journal.triggers[id]?.let {
            TriggerReceipt(id, it.activation, if (it.canceled || it.activation in journal.canceled) TriggerDisposition.CANCELED else TriggerDisposition.MAPPED)
        } }
        val status = if (c?.desired == true && !value.phase.active) setup()?.let { value.copy(detail = it) } ?: value else value
        return status.copy(activation = ActivationReply(c?.let { ActivationDirective(it.id, it.desired, it.wakeRevision, it.ownerEpoch, it.goal) }, t))
    }
}
