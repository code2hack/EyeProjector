package com.code2hack.eyeprojector.directrg

import com.code2hack.eyeprojector.protocol.*
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.Properties
import java.util.UUID

internal data class ReceiverLaunchScope(val id: String, val trigger: String, val taskId: Int) {
    // Scope identity stays immutable. An already issued or restored scope can only resume
    // its original binding, even after the store has discarded that binding.
    var issued = false
        private set

    fun markIssued() {
        issued = true
    }
}
internal data class ReceiverTrigger(val scope: ReceiverLaunchScope, val admission: String, val activation: String? = null,
    val canceled: Boolean = false, val acknowledged: Boolean = false, val wireId: String = scope.trigger,
    val delivered: Boolean = false)
internal data class ReceiverTaskBinding(val scope: ReceiverLaunchScope, val activation: String?)
internal data class ReceiverFeatureState(val triggers: Map<String, ReceiverTrigger> = emptyMap(),
    val pendingCancel: Set<String> = emptySet(), val canceled: Set<String> = emptySet(),
    val currentTrigger: String? = null, val sequence: Long = 0, val tasks: Map<String, ReceiverTaskBinding> = emptyMap(),
    val activation: String? = null, val retiredTrigger: String? = null, val peerId: String? = null)

/** Separate from credentials. Local trigger/cancellation is saved before any corresponding transport effect. */
internal class ReceiverActivationStore(private val file: File) {
    @Volatile var directive: ActivationDirective? = null; private set
    @Volatile var state = read(); private set
    @Volatile var incarnation: ReceiverIncarnation? = null; private set
    @Volatile var presentation: PresentationReport? = null; private set

    @Synchronized fun bindPeer(id: String) {
        if (state.peerId == id) return
        if (state.peerId == null) save(state.copy(peerId = id))
        else {
            // The former peer's activation, scopes and replies have no authority over this pairing.
            save(ReceiverFeatureState(sequence = state.sequence, peerId = id))
            directive = null
            presentation = null
            incarnation = null
        }
    }

    @Synchronized fun startIncarnation(): ReceiverIncarnation {
        incarnation?.let { return it }
        save(state.copy(sequence = state.sequence + 1))
        return ReceiverIncarnation(UUID.randomUUID().toString(), state.sequence).also { incarnation = it }
    }
    @Synchronized fun newAdmission(): String {
        val next = Math.addExact(state.sequence, 1)
        save(state.copy(sequence = next))
        return ReceiverGeneration.id(next, UUID.randomUUID().toString())
    }

    @Synchronized fun registerTask(binding: ReceiverTaskBinding) {
        if (binding.scope.id in state.tasks) return
        if (binding.scope.issued && binding.scope.trigger !in state.triggers && binding.activation == null) return
        if (binding.scope.trigger.isEmpty() && binding.activation == null) return
        // The latest presentation owns the durable exit binding for this activation.
        // AppTask queries for still-live views belong to the service registry.
        val tasks = if (binding.activation == null) state.tasks else state.tasks.filterValues {
            it.activation != binding.activation || it.scope.trigger.isNotEmpty()
        }
        save(state.copy(tasks = tasks + (binding.scope.id to binding)))
    }
    @Synchronized fun launch(scope: ReceiverLaunchScope, admission: String) {
        if (scope.trigger in state.triggers) {
            scope.markIssued()
            return
        }
        if (scope.issued || scope.trigger == state.retiredTrigger) return
        val next = Math.addExact(state.sequence, 1)
        // An acknowledgement covers a prefix of launches. A later receipt cannot
        // close an earlier hole while its original mapping or cancellation is unknown.
        val firstPending = state.triggers.values.filter { !it.acknowledged && (it.canceled || it.activation == null) }
            .minOfOrNull { ReceiverGeneration.sequence(it.wireId) ?: 0L }
        val acknowledged = state.triggers.values.filter { it.activation != null || it.acknowledged }
            .mapNotNull { ReceiverGeneration.sequence(it.wireId) }
            .filter { firstPending == null || it < firstPending }.maxOrNull() ?: 0L
        val wireId = ReceiverGeneration.launch(next, acknowledged)
        save(state.copy(currentTrigger = scope.trigger, sequence = next,
            triggers = state.triggers + (scope.trigger to ReceiverTrigger(scope, admission, wireId = wireId))))
        scope.markIssued()
    }
    // Only the original Activity can take over cancellation with its own visible H.
    // A receipt, even for the current launch, can precede a suppressed main-thread callback.
    @Synchronized fun delivered(scope: ReceiverLaunchScope, activation: String) {
        val original = state.triggers[scope.trigger] ?: return
        if (original.scope != scope || original.activation != activation || original.canceled || original.delivered) return
        save(state.copy(triggers = state.triggers + (scope.trigger to original.copy(delivered = true))))
    }

    fun cancellationTargetsCurrent(scope: ReceiverLaunchScope?, activation: String?): Boolean {
        val current = directive?.activationId ?: state.activation
        val mapped = scope?.let { state.triggers[it.trigger]?.activation }
        return if (current != null) current == activation || current == mapped
            else scope?.trigger != null && scope.trigger == state.currentTrigger
    }
    @Synchronized fun cancel(scope: ReceiverLaunchScope?, activation: String?, admission: String = ""): Set<String> {
        val current = cancellationTargetsCurrent(scope, activation)
        val old = scope?.takeIf { it.trigger.isNotEmpty() && it.trigger != state.retiredTrigger }
            ?.let { state.triggers[it.trigger] ?: if (it.issued) null else ReceiverTrigger(it, admission) }
        val ids = listOfNotNull(old?.activation, activation).toSet()
        val triggers = if (old != null) state.triggers + (scope.trigger to old.copy(canceled = true)) else state.triggers
        save(state.copy(triggers = triggers, pendingCancel = state.pendingCancel + ids, canceled = state.canceled + ids,
            currentTrigger = state.currentTrigger?.takeUnless { it == scope?.trigger },
            activation = state.activation?.takeUnless { it in ids }))
        scope?.markIssued()
        if (current) presentation = null
        return ids
    }
    @Synchronized fun accept(reply: ActivationReply?) {
        if (reply == null) return
        var next = state
        reply.trigger?.let { receipt ->
            val old = next.triggers.values.firstOrNull { it.wireId == receipt.triggerId }
            if (old != null) {
                val mapped = old.copy(activation = old.activation ?: receipt.activationId,
                    canceled = old.canceled || receipt.disposition == TriggerDisposition.CANCELED,
                    acknowledged = receipt.disposition == TriggerDisposition.CANCELED)
                next = next.copy(triggers = next.triggers + (old.scope.trigger to mapped))
                if (old.canceled && !mapped.acknowledged && old.activation == null && mapped.activation != null) {
                    next = next.copy(pendingCancel = next.pendingCancel + mapped.activation)
                }
            }
        }
        reply.cancelAcknowledged?.let { next = next.copy(pendingCancel = next.pendingCancel - it) }
        val current = directive
        val d = reply.directive ?: current
        // A poll started before a push may complete after it. Its older revision is not a new wake.
        if (d?.desired == true && current != null && permits(current) &&
            d.activationId == current.activationId && d.ownerEpoch == current.ownerEpoch &&
            d.wakeRevision < current.wakeRevision) {
            // The older STATUS cannot replace the push, but its original receipt is independent.
            if (next != state) save(next)
            return
        }
        val accepted = d?.takeIf { it.desired && it.activationId !in next.canceled }
        val trigger = next.triggers[next.currentTrigger]
        val retired = trigger?.canceled == true || trigger?.activation != null && trigger.activation != accepted?.activationId
        val acknowledged = next.triggers.values.lastOrNull { it.acknowledged }?.scope?.trigger
        next = next.copy(activation = accepted?.activationId,
            currentTrigger = next.currentTrigger?.takeUnless { retired },
            retiredTrigger = acknowledged ?: next.retiredTrigger)
        if (next != state) save(next)
        directive = accepted
        if (directive?.activationId != presentation?.activationId || directive?.ownerEpoch != presentation?.ownerEpoch ||
            directive?.wakeRevision != presentation?.wakeRevision) presentation = null
    }
    @Synchronized fun acceptStreamWake(next: ActivationDirective, ownerEpoch: String): Boolean {
        val current = directive ?: return false
        if (!permits(current) || !next.desired || current.ownerEpoch != ownerEpoch || next.ownerEpoch != ownerEpoch ||
            next.activationId != current.activationId || next.wakeRevision <= current.wakeRevision ||
            next.goal.ordinal < current.goal.ordinal && WakeRevision.base(next.wakeRevision) == WakeRevision.base(current.wakeRevision)) return false
        directive = next
        presentation = null
        return true
    }
    @Synchronized fun report(original: ReceiverDemand, revision: Long, mode: ReceiverUsabilityMode, detail: String,
        attachmentAttempt: Long? = null) {
        if (demand() != original || original.activationId in state.canceled) return
        presentation = PresentationReport(original.activationId, original.ownerEpoch, original.wakeRevision,
            original.incarnation, revision, mode, detail, attachmentAttempt = attachmentAttempt)
    }
    fun pendingTriggers() = state.triggers.values.filter { it.canceled && !it.acknowledged }
    fun unresolvedLaunches(): List<ReceiverTrigger> {
        val snapshot = state
        if (snapshot.triggers[snapshot.currentTrigger]?.activation == null) return emptyList()
        return snapshot.triggers.values.filter {
            it.scope.trigger != snapshot.currentTrigger && !it.canceled && it.activation == null
        }
    }
    fun intent(): ActivationIntent? = state.currentTrigger?.let { state.triggers[it] }?.takeIf { !it.canceled }?.let { ActivationIntent(it.wireId) }
    fun currentScope(): ReceiverLaunchScope? = state.currentTrigger?.let { state.triggers[it]?.scope }
    @Synchronized fun demand(expected: ActivationDirective? = directive): ReceiverDemand? = directive?.takeIf { it == expected }?.let { d -> incarnation?.let { ReceiverDemand(d.activationId,d.ownerEpoch,d.wakeRevision,it,d.goal) } }
    fun permits(d: ActivationDirective) = directive == d && d.desired && d.activationId !in state.canceled

    private fun read(): ReceiverFeatureState {
        if (Files.notExists(file.toPath())) return ReceiverFeatureState()
        val p = Properties().apply { file.inputStream().use(::load) }
        val triggers = (0 until p.getProperty("triggers").toInt()).associate { i ->
            val t = p.getProperty("t.$i.id")
            t to ReceiverTrigger(ReceiverLaunchScope(p.getProperty("t.$i.scope"), t, p.getProperty("t.$i.task").toInt()).also { it.markIssued() },
                p.getProperty("t.$i.a"), p.getProperty("t.$i.h"), p.getProperty("t.$i.cancel").toBoolean(), p.getProperty("t.$i.ack").toBoolean(),
                p.getProperty("t.$i.wire", t), p.getProperty("t.$i.delivered").toBoolean()) }
        fun set(name: String) = (0 until p.getProperty(name,"0").toInt()).map { p.getProperty("$name.$it") }.toSet()
        val tasks = (0 until p.getProperty("tasks", "0").toInt()).associate { i ->
            val scope = ReceiverLaunchScope(p.getProperty("task.$i.id"), p.getProperty("task.$i.t", ""), p.getProperty("task.$i.task").toInt())
            if (scope.trigger in triggers) scope.markIssued()
            scope.id to ReceiverTaskBinding(scope, p.getProperty("task.$i.h"))
        }
        val current = p.getProperty("current")
        val loaded = ReceiverFeatureState(triggers, set("pending"), set("canceled"), current,
            p.getProperty("sequence", "0").toLong(), tasks, p.getProperty("activation") ?: triggers[current]?.activation,
            p.getProperty("retiredTrigger"), p.getProperty("peerId"))
        val compact = compact(loaded)
        if (compact != loaded) write(compact)
        return compact
    }
    private fun compact(value: ReceiverFeatureState): ReceiverFeatureState {
        val current = value.triggers[value.currentTrigger]
        val active = value.activation ?: current?.activation
        val triggers = value.triggers.filterValues {
            it.scope.trigger == value.currentTrigger || it.scope.trigger == value.retiredTrigger ||
                it.canceled && !it.acknowledged || !it.canceled && it.activation == null ||
                !it.delivered && !it.canceled && it.activation == active
        }
        val tasks = value.tasks.filterValues {
            it.scope.trigger in triggers || it.activation != null && it.activation == active ||
                it.activation in value.pendingCancel || it.activation == null && it.scope.trigger.isNotEmpty() &&
                it.scope.trigger !in value.triggers
        }.toMutableMap()
        // Previous releases persisted every presentation task, including inactive Android
        // task IDs. Keep the last actual presentation, plus launch and pending exit scopes.
        val presentation = tasks.values.lastOrNull { it.scope.trigger.isEmpty() && it.activation == active }
        tasks.entries.removeAll { (_, binding) ->
            binding.scope.trigger.isEmpty() && binding.activation == active && binding != presentation
        }
        val canceled = value.pendingCancel + listOfNotNull(triggers[value.retiredTrigger]?.activation)
        return value.copy(triggers = triggers, tasks = tasks, canceled = canceled)
    }

    private fun save(value: ReceiverFeatureState) {
        val compact = compact(value)
        if (compact != state) write(compact)
        state = compact
    }

    private fun write(value: ReceiverFeatureState) {
        val p = Properties()
        p.setProperty("sequence", value.sequence.toString()); value.currentTrigger?.let { p.setProperty("current",it) }
        value.peerId?.let { p.setProperty("peerId", it) }
        value.activation?.let { p.setProperty("activation", it) }
        value.retiredTrigger?.let { p.setProperty("retiredTrigger", it) }
        p.setProperty("triggers",value.triggers.size.toString())
        value.triggers.values.forEachIndexed { i,t -> p.setProperty("t.$i.id",t.scope.trigger); p.setProperty("t.$i.scope",t.scope.id)
            p.setProperty("t.$i.task",t.scope.taskId.toString()); p.setProperty("t.$i.a",t.admission); t.activation?.let { p.setProperty("t.$i.h",it) }
            p.setProperty("t.$i.cancel",t.canceled.toString()); p.setProperty("t.$i.ack",t.acknowledged.toString())
            p.setProperty("t.$i.wire", t.wireId)
            if (t.delivered) p.setProperty("t.$i.delivered", "true") }
        p.setProperty("tasks",value.tasks.size.toString())
        value.tasks.values.forEachIndexed { i,t ->
            p.setProperty("task.$i.id",t.scope.id); p.setProperty("task.$i.t",t.scope.trigger); p.setProperty("task.$i.task",t.scope.taskId.toString())
            t.activation?.let { p.setProperty("task.$i.h",it) }
        }
        fun set(name: String, values: Set<String>) { p.setProperty(name, values.size.toString()); values.forEachIndexed { i,v -> p.setProperty("$name.$i",v) } }
        set("pending",value.pendingCancel); set("canceled",value.canceled)
        file.parentFile?.mkdirs()
        val temp = Files.createTempFile(file.parentFile.toPath(), "receiver-activation-", ".tmp")
        try { FileOutputStream(temp.toFile()).use { p.store(it,null); it.fd.sync() }
            Files.move(temp,file.toPath(),StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING)
        } finally { Files.deleteIfExists(temp) }
    }
}
