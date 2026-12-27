package com.code2hack.eyeprojector.directrg

import android.os.SystemClock
import com.code2hack.eyeprojector.protocol.*
import java.io.Closeable
import java.io.File
import java.net.Socket
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** One retained Receiver lifetime owns admission, including STATUS replies awaiting delivery. */
internal class PairedSessionClient(
    private val directory: File,
    private val onState: (SessionState) -> Unit,
    private val onUnavailable: () -> Unit,
    private val transport: ((SessionControl.Request, (Socket) -> Unit) -> SessionState?)? = null,
    private val deliver: (() -> Unit) -> Unit = { it() },
    private val feature: ReceiverActivationStore? = null,
    private val adb: AdbSetup.Receiver? = null,
) : Closeable {
    companion object {
        private const val POLL_INTERVAL_SECONDS = 1L
        val POLL_INTERVAL_NS = TimeUnit.SECONDS.toNanos(POLL_INTERVAL_SECONDS)
    }

    private val executor = Executors.newSingleThreadScheduledExecutor()
    private val closed = AtomicBoolean()
    private val lock = Any()
    private val control = SessionControl.Client(directory, adb)
    private var boundPeer = feature?.state?.peerId
    private var active: Socket? = null
    private var openedAtNs = 0L
    // Transport refreshes retire observations and presentation commands, while explicit
    // cancellation or a successor launch also retires commands for the previous activation.
    private data class Generation(val activation: Long = 0, val observation: Long = 0)
    private var generation = Generation()
    private data class Attempt(val id: String = UUID.randomUUID().toString(), var baseline: String = "", var owner: String? = null)
    // Allocate before even the automatic first STATUS can open a transport.
    private var admission: Attempt? = if (feature == null) Attempt() else null
    private fun newAdmission() = feature?.let { Attempt(it.newAdmission()) } ?: Attempt()
    private data class OwnerCommand(val request: SessionControl.Request, val attempt: Attempt?, val generation: Generation)
    private data class RenderedKey(val epoch: String, val admissionId: String, val generation: Generation)
    private val pendingRendered = mutableSetOf<RenderedKey>()
    private val failedOwners = mutableSetOf<String>()
    private var activeCommand: OwnerCommand? = null
    private val canceling = linkedMapOf<String, Attempt>()
    private val canceledOwners = mutableSetOf<String>()
    private var observedActiveEpoch: String? = null
    private var connectWanted = false
    private var pollQueued = false
    private var recoveryQueued = false
    private var controlUnavailable = false
    private data class FeatureCompletion(val trigger: String?, val activations: Set<String>, val complete: () -> Unit)
    private val featureCompletions = mutableListOf<FeatureCompletion>()

    fun start() { executor.scheduleWithFixedDelay(::poll, 0, POLL_INTERVAL_SECONDS, TimeUnit.SECONDS) }

    fun mediaLost() = synchronized(lock) { reobserve() }

    fun bindPeer(id: String): Boolean = synchronized(lock) {
        val changed = boundPeer != null && boundPeer != id
        feature?.bindPeer(id)
        boundPeer = id
        if (changed) {
            advanceActivation()
            admission = null
            connectWanted = false
            observedActiveEpoch = null
            failedOwners.clear()
            canceledOwners.clear()
            canceling.clear()
            featureCompletions.clear()
            retireControl()
            queuePoll()
        }
        changed
    }

    fun pairingRemoved() = synchronized(lock) {
        advanceActivation()
        retireControl()
    }

    fun networkLost() = synchronized(lock) {
        generation = generation.copy(observation = generation.observation + 1)
        retireControl()
    }

    private fun retireControl() {
        runCatching { active?.close() }
        control.close()
    }

    fun connectivityReturned(routeChanged: Boolean) = synchronized(lock) {
        val overdue = active != null && SystemClock.elapsedRealtimeNanos() - openedAtNs >= 2 * POLL_INTERVAL_NS
        if (routeChanged || controlUnavailable || overdue) {
            if (routeChanged) retireControl()
            reobserve()
        }
    }

    /** Retire an obsolete exchange, including replies already posted to the service thread. */
    private fun reobserve() {
        if (closed.get() || recoveryQueued) return
        generation = generation.copy(observation = generation.observation + 1)
        recoveryQueued = true
        if (activeCommand?.request?.operation != SessionControl.Operation.STOP) retireControl()
        queuePoll()
    }

    private fun advanceActivation() {
        generation = Generation(activation = generation.activation + 1)
    }

    fun connect() {
        synchronized(lock) {
            if (closed.get()) return
            advanceActivation()
            connectWanted = true
            if (admission == null) admission = newAdmission()
            queuePoll()
        }
    }

    fun launch(scope: ReceiverLaunchScope) {
        synchronized(lock) {
            if (closed.get()) return
            if (feature?.state?.retiredTrigger == scope.trigger || feature?.state?.triggers?.get(scope.trigger)?.canceled == true) return
            if (scope.issued && feature != null && scope.trigger !in feature.state.triggers) return
            val newTrigger = feature != null && scope.trigger !in feature.state.triggers
            val attempt = if (newTrigger) newAdmission() else admission ?: newAdmission()
            feature?.launch(scope, attempt.id)
            if (newTrigger) advanceActivation()
            admission = attempt
            if (feature == null) connectWanted = true
            queuePoll()
        }
    }
    fun presentationChanged() = synchronized(lock) { queuePoll() }

    // Sample the latest presentation when the exchange starts. Do not accumulate a poll
    // per window or power transition behind a blocked connection.
    private fun queuePoll() {
        if (closed.get() || pollQueued) return
        pollQueued = true
        executor.execute {
            synchronized(lock) {
                if (!pollQueued) return@execute
                pollQueued = false
            }
            poll()
        }
    }

    private fun poll() {
        val original = synchronized(lock) {
            // A periodic poll already due on the same lane can satisfy a queued refresh.
            pollQueued = false
            recoveryQueued = false
            generation
        }
        try { feature?.startIncarnation() } catch (_: Exception) { deliver(onUnavailable); return }
        reconcile(synchronized(lock) { boundPeer })
        val attempt = try {
            synchronized(lock) {
                if (closed.get() || original != generation) return
                admission ?: newAdmission().also { admission = it }
            }
        } catch (_: Exception) { deliver(onUnavailable); return }
        val state = exchange(SessionControl.Request.observeAttempt(attempt.id), generation = original) ?: return
        val receipt = state.receipt
        synchronized(lock) {
            if (closed.get() || original != generation || admission !== attempt) return
            if (receipt?.id != attempt.id || receipt.disposition != AttemptDisposition.OBSERVED) {
                if (receipt?.disposition in setOf(AttemptDisposition.RETIRED, AttemptDisposition.CANCELED)) admission = null
                return
            }
            if (state.phase == SessionPhase.UNKNOWN || !connectWanted || canceling.values.any { it.owner == null }) return
            connectWanted = false
            attempt.baseline = state.epoch
        }
        exchange(SessionControl.Request(SessionControl.Operation.START, state.epoch, attempt.id), generation = original)
    }

    private fun reconcile(peer: String?) {
        feature?.pendingTriggers()?.forEach { t ->
            exchange(SessionControl.Request(SessionControl.Operation.STATUS,
                cancelTrigger = CancelTrigger(t.wireId, t.admission)), notify = false, expectedPeer = peer)
        }
        feature?.state?.pendingCancel?.toList()?.forEach { h ->
            exchange(SessionControl.Request(SessionControl.Operation.STATUS, cancelActivation = CancelActivation(h)),
                notify = false, expectedPeer = peer)
        }
        feature?.unresolvedLaunches()?.forEach { original ->
            // The newer launch has already been accepted. An older trigger may only return
            // its original mapping or a terminal stale receipt.
            exchange(SessionControl.Request(SessionControl.Operation.STATUS, startEpoch = original.admission,
                intent = ActivationIntent(original.wireId)), notify = false, expectedPeer = peer)
        }
        val completed = synchronized(lock) {
            if (peer != boundPeer) return
            featureCompletions.filter { c ->
                (c.trigger == null || feature?.pendingTriggers()?.none { it.scope.trigger == c.trigger } == true) &&
                    c.activations.none { it in feature?.state?.pendingCancel.orEmpty() }
            }.also { featureCompletions.removeAll(it.toSet()) }
        }
        completed.forEach { it.complete() }
        val attempts = synchronized(lock) { canceling.values.toList() }
        attempts.forEach { attempt ->
            exchange(SessionControl.Request.cancelStart(attempt.baseline, attempt.id), notify = false, expectedPeer = peer)
        }
    }

    fun disconnect(epoch: String?, complete: (() -> Unit)? = null, scope: ReceiverLaunchScope? = feature?.currentScope(),
        activationId: String? = feature?.directive?.activationId): List<String> {
        if (feature != null) {
            // Persist original T/H before closing transport or releasing media, including first-reply loss.
            val current = feature.cancellationTargetsCurrent(scope, activationId)
            val activations = feature.cancel(scope, activationId, synchronized(lock) { admission?.id.orEmpty() })
            synchronized(lock) {
                // The owner validated this captured local Session/epoch before calling us.
                // A newer peer observation cannot lend its admission to the old Stop.
                val originalCurrent = epoch != null && (observedActiveEpoch == null || observedActiveEpoch == epoch)
                if (originalCurrent || current && observedActiveEpoch == null) {
                    advanceActivation(); connectWanted = false; runCatching { active?.close() }; admission = null
                }
                epoch?.let(canceledOwners::add)
                if (originalCurrent) command(SessionControl.Operation.STOP, epoch!!)
                complete?.let { featureCompletions.add(FeatureCompletion(scope?.trigger, activations, it)) }
                val peer = boundPeer
                if (!closed.get()) executor.execute { reconcile(peer) }
            }
            return listOfNotNull(epoch)
        }
        val peer: String?
        val targets = synchronized(lock) {
            advanceActivation()
            peer = boundPeer
            connectWanted = false
            runCatching { active?.close() }
            admission?.let { canceling[it.id] = it }
            listOfNotNull(epoch, admission?.id, observedActiveEpoch).distinct().also {
                canceledOwners.addAll(listOfNotNull(epoch, observedActiveEpoch))
                admission = null
            }
        }
        synchronized(lock) {
            if (!closed.get()) executor.execute {
                try {
                    targets.filterNot { synchronized(lock) { it in canceling } }.forEach {
                        exchange(SessionControl.Request(SessionControl.Operation.STOP, it), notify = false, expectedPeer = peer)
                    }
                    reconcile(peer)
                } finally { complete?.invoke() }
            } else complete?.invoke()
        }
        return targets
    }

    fun command(operation: SessionControl.Operation, epoch: String) {
        synchronized(lock) {
            if (closed.get()) return
            if (operation == SessionControl.Operation.STATUS && admission == null) admission = newAdmission()
            val original = OwnerCommand(SessionControl.Request(operation, epoch, admission?.id.orEmpty()), admission, generation)
            val rendered = if (operation == SessionControl.Operation.RENDERED)
                RenderedKey(epoch, original.request.startEpoch, original.generation) else null
            if (rendered != null && (epoch in failedOwners || !pendingRendered.add(rendered))) return
            if (operation == SessionControl.Operation.FAILED) {
                failedOwners.add(epoch)
                // This acknowledgment no longer describes a live original. Let its terminal
                // notification use the same control lane without waiting for the old reply.
                if (activeCommand?.request?.let { it.operation == SessionControl.Operation.RENDERED && it.epoch == epoch } == true)
                    runCatching { active?.close() }
            }
            executor.execute {
                try {
                    val current = synchronized(lock) { commandCurrent(original) }
                    if (current) exchange(original.request, original = original)
                } finally {
                    if (rendered != null) synchronized(lock) { pendingRendered.remove(rendered) }
                }
            }
        }
    }

    /** A direct Stop owns its epoch; passive polling may replace only its observation admission. */
    private fun commandCurrent(original: OwnerCommand): Boolean =
        !closed.get() && original.generation.activation == generation.activation &&
            (original.generation == generation || original.request.operation in setOf(SessionControl.Operation.STOP, SessionControl.Operation.FAILED)) &&
            (original.request.operation == SessionControl.Operation.FAILED ||
                if (feature != null && original.request.operation == SessionControl.Operation.STOP)
                    observedActiveEpoch == null || observedActiveEpoch == original.request.epoch
                else original.attempt === admission &&
                    (original.request.operation !in setOf(SessionControl.Operation.CONNECTING, SessionControl.Operation.RENDERED) ||
                        original.request.epoch !in failedOwners))

    private fun canSend(stamp: Generation, original: OwnerCommand?): Boolean =
        if (original == null) !closed.get() && stamp == generation else commandCurrent(original)

    private fun canObserve(stamp: Generation, original: OwnerCommand?): Boolean =
        stamp == generation && canSend(stamp, original) &&
            (original == null || original.attempt === admission ||
                feature != null && original.request.operation == SessionControl.Operation.STOP)

    private fun exchange(request: SessionControl.Request, notify: Boolean = true, original: OwnerCommand? = null,
        generation: Generation = original?.generation ?: synchronized(lock) { this.generation },
        expectedPeer: String? = synchronized(lock) { boundPeer }): SessionState? {
        val peerId = synchronized(lock) {
            if (!canSend(generation, original) || expectedPeer != boundPeer) return null
            boundPeer
        }
        val actualRequest = if (feature == null) request else request.copy(incarnation = feature.incarnation,
            intent = if (request.operation in setOf(SessionControl.Operation.STATUS, SessionControl.Operation.START) &&
                request.cancelTrigger == null && request.cancelActivation == null) request.intent ?: feature.intent() else null,
            presentation = feature.presentation)
        val observation = controlObservation(request.operation)
        return try {
            val send = transport ?: { outgoing, opened -> pairedControl(directory, outgoing, opened, adb, control, peerId) }
            val state = observedTransport(send, actualRequest, { socket ->
                synchronized(lock) {
                    if (!canSend(generation, original)) {
                        socket.close(); error("Original Receiver command retired")
                    }
                    active = socket
                    openedAtNs = SystemClock.elapsedRealtimeNanos()
                    activeCommand = original
                }
            }, observation)
            if (state == null) {
                synchronized(lock) { if (generation == this.generation) controlUnavailable = true }
                return null
            }
            val current = synchronized(lock) {
                val receipt = state.receipt
                val canceled = canceling[request.startEpoch]
                if (receipt?.id == request.startEpoch) {
                    if (canceled != null) {
                        receipt.owner?.let { canceled.owner = it; canceledOwners.add(it) }
                        if (receipt.disposition == AttemptDisposition.CANCELED) canceling.remove(canceled.id)
                    } else admission?.takeIf { generation == this.generation && it.id == receipt.id }?.let { attempt ->
                        receipt.owner?.let { attempt.owner = it }
                        if (attempt.baseline.isEmpty() && state.phase != SessionPhase.UNKNOWN) attempt.baseline = receipt.owner ?: state.epoch
                    }
                }
                if (!canObserve(generation, original)) false
                else {
                    controlUnavailable = false
                    feature?.accept(state.activation)
                    if (state.phase != SessionPhase.UNKNOWN) observedActiveEpoch = state.epoch.takeIf { state.phase.active }
                    true
                }
            }
            // A STOP reply describes reconciliation; it cannot grant attachment to any owner.
            if (current && (state.receipt?.disposition == AttemptDisposition.RETRYABLE || state.detail in setOf("SESSION_CONTROL_STATE_UNAVAILABLE", "ACTIVATION_STORAGE_PENDING")))
                dispatch(generation, onUnavailable, observation, original)
            else if (notify && current && request.operation != SessionControl.Operation.STOP) dispatch(generation, {
                val attachable = synchronized(lock) {
                    val receipt = state.receipt
                    !state.phase.active || (state.epoch !in failedOwners && receipt != null && receipt.id == admission?.id &&
                        receipt.disposition == AttemptDisposition.OBSERVED && receipt.owner == state.epoch &&
                        canceling.values.none { it.owner == null } && state.epoch !in canceledOwners)
                }
                if (attachable) onState(state)
                else observation?.emit("ATTACHMENT_SUPPRESSED", deliveryDisposition(generation, original))
            }, observation, original)
            state
        } catch (error: Exception) {
            synchronized(lock) { if (generation == this.generation) controlUnavailable = true }
            controlTelemetry { if (observation?.failure !== error) observation?.clientFailure = error }
            if (notify || feature == null) dispatch(generation, onUnavailable, observation, original)
            null
        } finally {
            synchronized(lock) { active = null; activeCommand = null }
            observation?.emit("RESULT", deliveryDisposition(generation, original))
        }
    }

    private fun deliveryDisposition(generation: Generation, original: OwnerCommand? = null): String = synchronized(lock) {
        when {
            closed.get() -> "CLOSED"
            !canObserve(generation, original) -> "STALE"
            else -> "CURRENT"
        }
    }

    private fun dispatch(generation: Generation, action: () -> Unit, observation: ControlObservation?, original: OwnerCommand? = null) {
        deliver {
            val disposition = deliveryDisposition(generation, original)
            val current = disposition == "CURRENT"
            // Eligibility at this check is not acknowledgment that the callback or remote input completed.
            observation?.emit("DELIVERY_CHECK", disposition)
            if (current) action()
        }
    }

    fun close(epoch: String?) {
        val peerId: String?
        val targets = synchronized(lock) {
            if (!closed.compareAndSet(false, true)) return
            peerId = boundPeer
            advanceActivation()
            connectWanted = false
            retireControl()
            active = null
            executor.shutdownNow()
            admission?.let { canceling[it.id] = it }
            val known = listOfNotNull(epoch, observedActiveEpoch).distinct().filterNot { it in canceling }
                .map { SessionControl.Request(SessionControl.Operation.STOP, it) }
            (known + canceling.values.map { SessionControl.Request.cancelStart(it.baseline, it.id) }).also { admission = null }
        }
        val send = transport ?: { request, opened -> pairedControl(directory, request, opened, adb, expectedPeer = peerId) }
        // Each transport retains its existing bound. A failure cannot skip a distinct final target.
        Thread({ targets.forEach { target -> runCatching {
            val observation = controlObservation(target.operation)
            try { observedTransport(send, target, {}, observation) }
            finally { observation?.emit("RESULT", "FINAL_STOP_NO_UI") }
        } } }, "eyeprojector-session-stop").start()
    }

    override fun close() = close(null)
}

/** Module-internal sink seam: tests can inspect the exact production formatter without Android logging. */
internal object ControlOutcomeLog {
    @Volatile var sink: (String) -> Unit = { android.util.Log.i("EyeProjectorControl", it) }
}

private inline fun controlTelemetry(action: () -> Unit) { try { action() } catch (_: Throwable) { /* Observation only. */ } }

private class ControlOpen(val observation: ControlObservation, val opened: (Socket) -> Unit) : (Socket) -> Unit {
    override fun invoke(socket: Socket) = opened(socket)
}

internal fun pairedControl(directory: File, request: SessionControl.Request, opened: (Socket) -> Unit,
                           adb: AdbSetup.Receiver? = null, client: SessionControl.Client? = null,
                           expectedPeer: String? = null): SessionState? {
    val observation = (opened as? ControlOpen)?.observation
    controlTelemetry { observation?.source = "PEER_LOOKUP" }
    val peer = try { PeerStore(directory).pairedPeer() } catch (failure: Exception) {
        client?.close()
        throw failure
    }
    if (peer == null || expectedPeer != null && peer.identityId != expectedPeer) {
        client?.close()
        controlTelemetry { observation?.outcome = "NO_REMEMBERED_PEER" }
        return null
    }
    controlTelemetry {
        observation?.host = peer.endpoint.host
        observation?.pairingPort = peer.endpoint.pairingPort
        observation?.source = "PAIRED_CONTROL"
    }
    val state = client?.exchange(peer, request, opened) ?: SessionControl.exchange(directory, peer, request, adb, opened)
    return state.also {
        controlTelemetry { observation?.authenticated = true }
    }
}

private fun observedTransport(
    transport: (SessionControl.Request, (Socket) -> Unit) -> SessionState?,
    request: SessionControl.Request, opened: (Socket) -> Unit, observation: ControlObservation?,
): SessionState? {
    var callback = opened
    controlTelemetry { if (observation != null) callback = ControlOpen(observation, opened) }
    try {
        return transport(request, callback).also { state -> controlTelemetry {
            if (state != null) {
                observation?.phase = state.phase
                observation?.receipt = state.receipt?.disposition
                observation?.retryable = state.receipt?.disposition == AttemptDisposition.RETRYABLE
                observation?.stateUnavailable = state.detail in setOf("SESSION_CONTROL_STATE_UNAVAILABLE", "ACTIVATION_STORAGE_PENDING")
                observation?.outcome = "RETURNED_STATE"
            } else if (observation?.outcome != "NO_REMEMBERED_PEER") observation?.outcome = "NULL_RESULT"
        } }
    } catch (error: Throwable) {
        controlTelemetry { observation?.failure = error; observation?.outcome = "EXCEPTION" }
        throw error
    }
}

private fun controlObservation(operation: SessionControl.Operation): ControlObservation? =
    try { ControlObservation(operation) } catch (_: Throwable) { null }

private class ControlObservation(val operation: SessionControl.Operation) {
    companion object { private val sequence = java.util.concurrent.atomic.AtomicLong() }
    val call = sequence.incrementAndGet() // Process-local only; unrelated to admission, wire or owner identities.
    val began = System.nanoTime()
    var source = "CUSTOM_TRANSPORT"
    var host: String? = null
    var pairingPort: Int? = null
    var authenticated = false
    var outcome = "PENDING"
    var phase: SessionPhase? = null
    var receipt: AttemptDisposition? = null
    var retryable = false
    var stateUnavailable = false
    var failure: Throwable? = null
    var clientFailure: Throwable? = null

    fun emit(event: String, disposition: String) = controlTelemetry {
        ControlOutcomeLog.sink("event=$event call=$call op=${operation.name} localStartNs=$began elapsedNs=${System.nanoTime() - began} " +
            "endpointRole=CONTROL host=${quotedHost(host)} pairingPort=$pairingPort source=$source outcome=$outcome " +
            "replyAuthentication=${if (authenticated) "CONFIRMED" else "UNOBSERVED"} phase=${phase?.name} receipt=${receipt?.name} retryable=$retryable " +
            "stateUnavailable=$stateUnavailable eligibility=$disposition error=${controlError(failure)} caughtClientError=${controlError(clientFailure)}")
    }
}

private fun quotedHost(host: String?): String = if (host == null) "null" else buildString {
    append('"')
    for (c in host) when {
        c == '"' || c == '\\' -> { append('\\'); append(c) }
        c.code < 32 || c.code == 127 -> append("\\u" + c.code.toString(16).padStart(4, '0'))
        else -> append(c)
    }
    append('"')
}

private fun controlError(error: Throwable?): String {
    if (error == null) return "NONE"
    val seen = java.util.IdentityHashMap<Throwable, Boolean>()
    var next: Throwable? = error
    val facts = mutableListOf<String>()
    // This is a log-output budget only, never an application attempt or lifetime limit.
    repeat(4) {
        val current = next ?: return@repeat
        if (seen.put(current, true) != null) { next = null; return@repeat }
        val family = when (current) {
            is javax.net.ssl.SSLHandshakeException -> "SSLHandshakeException"
            is javax.net.ssl.SSLPeerUnverifiedException -> "SSLPeerUnverifiedException"
            is javax.net.ssl.SSLException -> "SSLException"
            is java.net.SocketTimeoutException -> "SocketTimeoutException"
            is java.net.ConnectException -> "ConnectException"
            is java.net.UnknownHostException -> "UnknownHostException"
            is java.net.NoRouteToHostException -> "NoRouteToHostException"
            is java.net.SocketException -> "SocketException"
            is java.io.EOFException -> "EOFException"
            is java.io.FileNotFoundException -> "FileNotFoundException"
            is java.io.IOException -> "IOException"
            is java.security.cert.CertificateException -> "CertificateException"
            is java.security.GeneralSecurityException -> "GeneralSecurityException"
            is SecurityException -> "SecurityException"
            is IllegalArgumentException -> "IllegalArgumentException"
            is IllegalStateException -> "IllegalStateException"
            is InterruptedException -> "InterruptedException"
            else -> "OTHER"
        }
        val site = current.stackTrace.firstNotNullOfOrNull { frame ->
            val owner = when (frame.className) {
                "com.code2hack.eyeprojector.protocol.SessionControl" -> if (frame.methodName in listOf("exchange", "readState", "writeRequest")) "SessionControl" else null
                "com.code2hack.eyeprojector.protocol.Tls" -> if (frame.methodName in listOf("context", "requireTrustedPeer")) "Tls" else null
                "com.code2hack.eyeprojector.protocol.Tls\$context\$pin\$1" -> if (frame.methodName in listOf("validate", "checkServerTrusted", "checkClientTrusted")) "TlsPin" else null
                "com.code2hack.eyeprojector.protocol.PeerStore" -> if (frame.methodName == "pairedPeer") "PeerStore" else null
                "com.code2hack.eyeprojector.directrg.PairedSessionClient" -> if (frame.methodName in listOf("exchange", "dispatch", "poll")) "PairedSessionClient" else null
                else -> null
            }
            owner?.let { "$it.${frame.methodName}:${frame.lineNumber}" }
        } ?: "UNKNOWN_SITE"
        facts.add("$family@$site")
        next = current.cause
    }
    return facts.joinToString(",") + if (next != null) ",MORE_OR_CYCLE" else ""
}
