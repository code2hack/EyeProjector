package com.code2hack.eyeprojector.directhost.activation

import com.code2hack.eyeprojector.directhost.ProjectionContext
import com.code2hack.eyeprojector.directhost.SessionController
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
        return c.desired && report.presented && report.activationId == c.id &&
            report.incarnation == journal.incarnation && report.ownerEpoch == c.ownerEpoch &&
            actual.resourceOwner == c.ownerEpoch && !actual.releasing && actual.state.phase.active &&
            lastContext.available && lastContext.ownerEpoch == c.ownerEpoch
    }
    private var presentationRevision = -1L
    private var demandPending = false
    private var lastHidAdmission: Long? = null
    // Keep a consumed original terminal even when its atomic journal write needs retrying.
    private val pendingConsumedControls = linkedSetOf<RemoteControlKey>()
    private val pendingConsumedAdmissions = linkedMapOf<String, String>()
    val desired get() = journal.current?.desired == true
    val ready get() = handle?.let { local.state(it).phase == ActivationPhase.READY } == true
    private val recovered = journal.current?.takeIf { it.desired }
    private var legacyRecovery = false
    private var legacyReplyRevision: Long? = null

    init {
        recovered?.let {
            val base = WakeRevision.nextBase(it.revisionBase)
            save(journal.copy(current = it.copy(wakeRevision = base, revisionBase = base)))
        }
    }

    private fun save(value: ActivationJournal) {
        val durable = value.durable()
        if (durable != journal.durable()) {
            try { write(durable) }
            catch (error: Exception) {
                // Publication can succeed before a failed return. Preserve the live wake and
                // local handles when the durable transition is confirmed.
                if (read() != durable) throw error
            }
        }
        journal = value
    }

    private fun advanceWake(current: DesiredActivation): DesiredActivation {
        legacyRecovery = false
        legacyReplyRevision = null
        val next = Math.addExact(maxOf(current.wakeRevision, current.revisionBase), 1)
        return if (WakeRevision.isRebase(next)) current.copy(revisionBase = next, wakeRevision = next + 1)
        else current.copy(wakeRevision = next)
    }

    fun bindPeer(id: String) {
        if (journal.peerId != null && journal.peerId != id) {
            journal.current?.takeIf { it.desired }?.let { cancel(it.id) }
            save(journal.copy(peerId = id, incarnation = null, triggerGeneration = 0, orderedReceiver = false, migratedKeys = emptySet(),
                triggers = emptyMap(), retiredLegacy = emptySet(), consumedControls = emptySet()))
            presentation = null
            inputPresentation = null
            presentationRevision = -1
        } else if (journal.peerId == null) save(journal.copy(peerId = id))
        if (!core.bindPeer(id)) throw java.io.IOException("Could not retain receiver identity")
    }

    fun resolve(id: String) = journal.aliases[id] ?: id
    fun activationForOwner(owner: String) = journal.current?.takeIf { it.attempt == owner }?.id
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
            val aliases = if (id != h.id && original == null) mapOf(id to h.id) else journal.aliases
            val originalDemand = journal.current!!
            if (demandId != null && originalDemand.demandId != demandId) {
                save(journal.copy(aliases = aliases, current = advanceWake(originalDemand).copy(goal = ActivationGoal.PROJECTED, demandId = demandId)))
                presentation = null; demandPending = true
                localAttempt?.let(local::awaitingPresentation)
            }
            // Weaker requests join the current PROJECTED demand; only a new wake after loss advances it.
            else if (!ready && !demandPending) {
                val c = journal.current!!
                save(journal.copy(aliases = aliases, current = advanceWake(c)))
                presentation = null; demandPending = true
            } else if (aliases !== journal.aliases) save(journal.copy(aliases = aliases))
            return h
        }
        if (id == journal.current?.id) return ActivationHandle(id, cause)
        save(newActivation(id, demandId))
        handle = local.restoreActivation(id, cause)
        lastHidAdmission = null
        localAttempt = null; presentation = null; inputPresentation = null; presentationRevision = -1; demandPending = true
        return handle!!
    }

    private fun newActivation(id: String, demandId: String? = null) = journal.copy(
        current = DesiredActivation(id, goal = if (demandId == null) ActivationGoal.USABLE else ActivationGoal.PROJECTED,
            demandId = demandId),
        aliases = emptyMap(), triggers = emptyMap(), consumedControls = emptySet(),
        retiredLegacy = if (!journal.orderedReceiver) journal.retiredLegacy + journal.triggers.keys else emptySet())

    /** Original observed native NONE, never pointer absence or setup UNKNOWN. Writer lane only. */
    fun observeHidWake(wake: HidWakeRequest, wakeAlreadyIssued: Boolean = false): Boolean {
        if (wake.disposition != PhoneHidDisposition.NONE) return false
        val original = wake.authority; val c = journal.current ?: return false
        if (!c.desired || original.handle == null ||
            resolve(original.handle.id) != c.id || original.attemptId != c.attempt ||
            original.context != context() || original.context.ownerEpoch != c.ownerEpoch ||
            wake.regionId == null || wake.word == null || (wake.word ushr 2) == 0L || (wake.word and 3L) != 0L) return false
        if (lastHidAdmission?.let { original.admissionRevision <= it } == true) return false
        lastHidAdmission = original.admissionRevision
        presentation = null; inputPresentation = null
        localAttempt?.let(local::invalidatePresentation)
        // A fresh press on an unavailable receiver can retry an earlier unfulfilled wake.
        // A request issued in this same actor turn already carries the fresh revision.
        if (!wakeAlreadyIssued) save(journal.copy(current = advanceWake(c)))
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
        else core.stopCallerOwner(expectedEpoch)?.let { owner -> activationForOwner(owner)?.let(::cancel) }
        // A legacy backend with no feature mapping still retains its original epoch-bound semantics.
        if (expectedEpoch != null) core.stop(expectedEpoch) else if (!desired) core.ownership().resourceOwner?.let { owner ->
            if (activationForOwner(owner) == null) core.stop(owner)
        }
        tick()
        return state()
    }
    fun cancel(requested: String, initialOriginal: String? = null) {
        val id = journal.aliases[requested] ?: initialOriginal ?: requested
        val current = journal.current ?: return
        if (current.id != id || !current.desired) return
        cancelCurrent(journal, current)
    }

    private fun cancelCurrent(value: ActivationJournal, current: DesiredActivation) {
        save(value.copy(current = current.copy(desired = false),
            stoppingOwner = current.attempt ?: value.stoppingOwner))
        retireLocal(current.id)
        cancelActualOwner()
    }

    private fun cancelActualOwner() {
        val pending = journal.stoppingOwner ?: return
        val actual = core.ownership()
        if (actual.resourceOwner == pending && !actual.releasing) core.stop(pending)
        else if (actual.released || actual.resourceOwner != pending && actual.state.phase != SessionPhase.UNKNOWN) {
            val current = journal.current
            val retired = current?.takeIf { !it.desired && it.attempt == pending }
                ?.copy(attempt = null, ownerEpoch = "", baseline = null)
            save(journal.copy(stoppingOwner = null, current = retired ?: current))
        }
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
        return activation == current.id && current.ownerEpoch == owner && activationForOwner(owner) == activation &&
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
        request.intent?.let { return isFreshTrigger(it.triggerId) }
        return when (request.operation) {
            SessionControl.Operation.START -> core.acceptsStartCaller(request.epoch)
            SessionControl.Operation.STOP -> core.acceptsStopCaller(request.startEpoch.ifEmpty { request.epoch })
            else -> false
        }
    }

    fun remoteControlRecorded(request: SessionControl.Request): Boolean {
        if (consumedRemoteControl(request)) return controlKey(request) in journal.consumedControls
        request.cancelTrigger?.let { return journal.triggers[it.triggerId]?.canceled == true || !isFreshTrigger(it.triggerId) }
        request.cancelActivation?.let { return resolve(it.activationId) != journal.current?.id || !desired }
        request.intent?.let { return !isFreshTrigger(it.triggerId) }
        return !requiresUserControl(request)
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
        var next = journal
        val consumed = journal.consumedControls + pendingConsumedControls
        for (key in pendingConsumedControls) when (key.kind) {
            RemoteControlKind.INTENT, RemoteControlKind.CANCEL_TRIGGER -> {
                val old = next.triggers[key.id]
                val canceled = (old ?: TriggerBinding(null, pendingConsumedAdmissions[key.id].orEmpty())).copy(canceled = true)
                next = bindTrigger(next, key.id, canceled)
            }
            else -> Unit
        }
        save(next.copy(consumedControls = consumed.filterTo(mutableSetOf()) {
            it.id == next.current?.id || it.id == next.current?.attempt || it.id in next.triggers ||
                it.id == core.ownership().state.epoch
        }))
        pendingConsumedControls.clear()
        pendingConsumedAdmissions.clear()
        val result = reply(core.state(), request.cancelTrigger?.triggerId ?: request.intent?.triggerId)
        return result.copy(activation = result.activation?.copy(cancelAcknowledged = request.cancelActivation?.activationId))
    }

    private fun isFreshTrigger(id: String): Boolean {
        if (id in journal.triggers) return false
        val generation = ReceiverGeneration.sequence(id)
        return if (generation == null) {
            !journal.orderedReceiver && id !in journal.retiredLegacy && id !in journal.migratedKeys
        } else generation > journal.triggerGeneration
    }

    private fun bindTrigger(value: ActivationJournal, id: String, binding: TriggerBinding): ActivationJournal {
        val generation = ReceiverGeneration.sequence(id) ?: 0L
        // Only the current activation can still be canceled by a lost trigger reply.
        // An ordered watermark cannot acknowledge an opaque launch from the earlier peer.
        val acknowledged = ReceiverGeneration.acknowledged(id)
        val active = value.triggers.filter { (trigger, previous) ->
            previous.activation != null && previous.activation == value.current?.id &&
                (ReceiverGeneration.sequence(trigger)?.let { it > acknowledged } ?: true)
        }
        val bindings = active + (id to binding)
        val legacy = if (generation == 0L && !value.orderedReceiver)
            value.retiredLegacy + (value.triggers.keys - bindings.keys) else emptySet()
        val ordered = value.orderedReceiver || generation > 0L
        return value.copy(triggers = bindings, triggerGeneration = maxOf(generation, value.triggerGeneration),
            orderedReceiver = ordered, migratedKeys = if (ordered) emptySet() else value.migratedKeys,
            retiredLegacy = legacy, consumedControls = value.consumedControls.filterTo(mutableSetOf()) {
                it.id == value.current?.id || it.id == value.current?.attempt || it.id in bindings
            })
    }

    private fun recoverLegacyRevision(request: SessionControl.Request) {
        val original = recovered ?: return
        val current = journal.current ?: return
        if (!current.desired || current.id != original.id || current.ownerEpoch != original.ownerEpoch ||
            current.wakeRevision > current.revisionBase || request.operation != SessionControl.Operation.STATUS ||
            request.startEpoch.isEmpty() || request.incarnation == null) return
        val ordered = ReceiverGeneration.sequence(request.startEpoch) != null
        if (ordered) {
            if (legacyRecovery) journal = journal.copy(current = current.copy(wakeRevision = current.revisionBase))
            legacyRecovery = false
            legacyReplyRevision = null
            return
        }
        if (journal.orderedReceiver) return
        // Older receivers treat every increase as a wake. Their last presentation is the
        // authoritative visible revision. A fresh explicit request advances past our reservation.
        val known = request.presentation?.takeIf {
            it.activationId == current.id && it.ownerEpoch == current.ownerEpoch &&
                it.incarnation == request.incarnation && it.wakeRevision in 1 until current.revisionBase
        }?.wakeRevision
        val revision = maxOf(known ?: original.wakeRevision, if (legacyRecovery) current.wakeRevision else 0)
        journal = journal.copy(current = current.copy(wakeRevision = revision))
        // Legacy reports have no goal. An older status leaves the receiver's complete demand
        // (including PROJECTED) intact, while the Phone can still match its presentation.
        legacyReplyRevision = if (revision > 1) minOf(original.wakeRevision, revision - 1) else revision
        legacyRecovery = true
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
            val current = journal.current
            val binding = (old ?: TriggerBinding(null, cancel.admissionId)).copy(canceled = true)
            val next = bindTrigger(journal, cancel.triggerId, binding)
            if (current != null && current.desired && old?.activation == current.id) cancelCurrent(next, current)
            else if (old != null || isFreshTrigger(cancel.triggerId)) save(next)
        }
        request.cancelActivation?.let { cancel(it.activationId) }
        val incoming = request.intent
        if (request.cancelTrigger != null || request.cancelActivation != null) {
            tick()
            return reply(core.state(), request.cancelTrigger?.triggerId).let { it.copy(activation = it.activation?.copy(cancelAcknowledged = request.cancelActivation?.activationId)) }
        }
        if (request.incarnation != null && request.incarnation != journal.incarnation) return reply(core.state(), incoming?.triggerId)
        if (!journal.orderedReceiver && ReceiverGeneration.sequence(request.startEpoch) != null) {
            save(journal.copy(orderedReceiver = true, retiredLegacy = emptySet(), migratedKeys = emptySet()))
        }
        if (incoming != null) {
            val old = journal.triggers[incoming.triggerId]
            if (old?.canceled == true || old?.activation in journal.canceled) return reply(core.state(), incoming.triggerId)
            if (old == null) {
                if (!isFreshTrigger(incoming.triggerId)) return reply(core.state(), incoming.triggerId)
                if (request.operation == SessionControl.Operation.START && !core.acceptsStartCaller(request.epoch))
                    return reply(core.state(), incoming.triggerId)
                val id = if (desired) handle!!.id else newId()
                // H and T->H are ONE journal write. A crash cannot leave an orphan desired H.
                val next = if (desired) journal else newActivation(id)
                save(bindTrigger(next, incoming.triggerId, TriggerBinding(id, request.startEpoch)))
                if (handle == null) handle = local.restoreActivation(id, ActivationCause.GLASSES_LAUNCH)
            }
        }
        recoverLegacyRevision(request)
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
        journal.current?.takeUnless { it.desired }?.let { retireLocal(it.id) }
        if (handle == null) journal.current?.takeIf { it.desired }?.let {
            handle = local.restoreActivation(it.id, ActivationCause.GLASSES_LAUNCH)
        }
        core.state() // Explicit ledger reconciliation on this writer lane, never in HID snapshot reads.
        cancelActualOwner()
        if (core.ownership().released) {
            canceledLocalAttempts.values.forEach(local::released); canceledLocalAttempts.clear()
        }
        var c = journal.current ?: return
        if (!c.desired) return
        val actual = core.ownership()
        val contextNow = reconcilePresentationContext()
        inputPresentation?.let {
            if (!admitsPresentation(contextNow, it)) {
                inputPresentation = null
                presentation = null
                localAttempt?.let(local::invalidatePresentation)
            }
        }
        if (c.attempt != null && (actual.released || actual.state.phase.active && actual.resourceOwner != c.attempt)) {
            localAttempt?.let { local.released(it) }; localAttempt = null
            save(journal.copy(current = c.copy(attempt = null, ownerEpoch = "", baseline = null),
                consumedControls = journal.consumedControls.filterTo(mutableSetOf()) { it.id != c.attempt }))
            c = journal.current!!
        }
        if (c.attempt == null && actual.resourceOwner != null && !actual.releasing && actual.state.phase.active &&
            journal.stoppingOwner == null) {
            val a = actual.resourceOwner
            save(journal.copy(current = c.copy(attempt = a, ownerEpoch = a, baseline = a)))
            c = journal.current!!
        }
        if (c.attempt == null) {
            if (!actual.released) return
            setup()?.let { return }
            val a = newId()
            // Journal A->H before core admission; a crash between these writes can only retry this A.
            save(journal.copy(current = c.copy(attempt = a, baseline = actual.state.epoch)))
            c = journal.current!!
        }
        val a = c.attempt!!
        if (localAttempt?.id != a) localAttempt = local.beginAttempt(handle!!, a)
        if (actual.resourceOwner == null && actual.released) core.start(c.baseline, a, setup())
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
            // Binder reattachment can publish an empty context before the actual retained
            // workspace is known. It invalidates presentation only. The receiver reports
            // a new attachment for the existing demand without waking a sleeping display.
        }
        return now
    }

    fun acceptsPresentation(report: PresentationReport): Boolean {
        val c = journal.current ?: return false
        return c.desired && report.incarnation == journal.incarnation &&
            report.revision > presentationRevision && report.activationId == c.id && report.ownerEpoch == c.ownerEpoch &&
            report.wakeRevision in minOf(c.revisionBase, c.wakeRevision)..c.wakeRevision && admitsPresentation(context(), report)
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
        } ?: if (!isFreshTrigger(id)) TriggerReceipt(id, null, TriggerDisposition.CANCELED) else null }
        val status = if (c?.desired == true && !value.phase.active) setup()?.let { value.copy(detail = it) } ?: value else value
        val directive = c?.let {
            val revision = legacyReplyRevision?.takeIf { it <= c.wakeRevision &&
                c.id == recovered?.id && c.ownerEpoch == recovered.ownerEpoch } ?: c.wakeRevision
            ActivationDirective(c.id, c.desired, revision, c.ownerEpoch, c.goal)
        }
        return status.copy(activation = ActivationReply(directive, t))
    }
}
