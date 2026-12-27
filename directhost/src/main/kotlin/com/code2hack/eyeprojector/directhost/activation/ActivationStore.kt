package com.code2hack.eyeprojector.directhost.activation

import com.code2hack.eyeprojector.directhost.*
import com.code2hack.eyeprojector.protocol.ActivationGoal
import com.code2hack.eyeprojector.protocol.ReceiverIncarnation
import com.code2hack.eyeprojector.protocol.ReceiverGeneration
import java.io.File
import java.util.Properties

internal data class TriggerBinding(val activation: String?, val admission: String, val canceled: Boolean = false)
internal data class DesiredActivation(val id: String, val desired: Boolean = true, val wakeRevision: Long = 1,
    val attempt: String? = null, val ownerEpoch: String = "",
    val goal: ActivationGoal = ActivationGoal.USABLE, val demandId: String? = null,
    val baseline: String? = null, val revisionBase: Long = wakeRevision,
    val initialGoal: ActivationGoal = goal)

internal data class ActivationJournal(
    val current: DesiredActivation? = null,
    val triggers: Map<String, TriggerBinding> = emptyMap(),
    val incarnation: ReceiverIncarnation? = null,
    val triggerGeneration: Long = 0,
    val stoppingOwner: String? = null,
    val peerId: String? = null,
    val orderedReceiver: Boolean = false,
    val migratedKeys: Set<String> = emptySet(),
    val retiredLegacy: Set<String> = emptySet(),
    val aliases: Map<String, String> = emptyMap(),
    val consumedControls: Set<RemoteControlKey> = emptySet(),
) {
    val canceled get() = current?.takeUnless { it.desired }?.let { setOf(it.id) }.orEmpty()

    // A notification's launch target, local aliases and ordinary wake revisions belong to this
    // process. The durable range is reserved before a directive from that range can be sent.
    fun durable() = copy(aliases = emptyMap(), current = current?.let {
        it.copy(wakeRevision = it.revisionBase, goal = it.initialGoal, demandId = null)
    })
}

/** Only current intent, the receiver generation and unfinished cancellation survive process loss. */
internal class ActivationStore(file: File) {
    private val store = CurrentStateFile(file, "attempts")
    private var committed: ActivationJournal? = null

    fun read(): ActivationJournal {
        committed = null
        val source = store.read() ?: return ActivationJournal().also { committed = it }
        val head = source.head
        val current = head.getProperty("current")?.let {
            DesiredActivation(it, head.required("desired").toBooleanStrict(), head.required("wake").toLong(),
                head.getProperty("attempt"), head.getProperty("owner", ""),
                ActivationGoal.valueOf(head.getProperty("goal", ActivationGoal.USABLE.name)), head.getProperty("demand"),
                head.getProperty("baseline"))
        }
        val incarnation = head.getProperty("receiver")?.let {
            ReceiverIncarnation(it, head.required("receiverSequence").toLong())
        }
        val base = source.base
        val triggers = mutableMapOf<String, TriggerBinding>()
        val attempts = mutableMapOf<String, Pair<String, String>>()
        val canceled = mutableSetOf<String>()
        val consumed = mutableSetOf<RemoteControlKey>()
        repeat(base.count("triggers")) { i ->
            triggers[base.required("t.$i.id")] = TriggerBinding(base.getProperty("t.$i.h"),
                base.getProperty("t.$i.a", ""), base.flag("t.$i.cancel"))
        }
        repeat(base.count("attempts")) { i ->
            attempts[base.required("a.$i.id")] = base.required("a.$i.h") to base.required("a.$i.base")
        }
        repeat(base.count("canceled")) { i -> canceled.add(base.required("c.$i")) }
        repeat(base.count("consumedControls")) { i ->
            consumed.add(RemoteControlKey(RemoteControlKind.valueOf(base.required("consumed.$i.kind")),
                base.required("consumed.$i.id"), base.getProperty("consumed.$i.admission", "")))
        }
        source.replay {
            readChanges(triggers) { TriggerBinding(readNullable(), readUTF(), readBoolean()) }
            readChanges(attempts) { readUTF() to readUTF() }
            // Local aliases have no callers after process loss.
            repeat(readInt().also { require(it >= 0) }) {
                readUTF()
                if (readBoolean()) readUTF()
            }
            repeat(readInt().also { require(it >= 0) }) {
                val id = readUTF()
                if (readBoolean()) canceled.add(id) else canceled.remove(id)
            }
            repeat(readInt().also { require(it >= 0) }) {
                val key = RemoteControlKey(RemoteControlKind.valueOf(readUTF()), readUTF(), readUTF())
                if (readBoolean()) consumed.add(key) else consumed.remove(key)
            }
        }
        val active = current?.copy(desired = current.desired && current.id !in canceled,
            baseline = current.baseline ?: attempts[current.attempt]?.second)
        val pending = head.getProperty("stoppingOwner") ?: active?.takeUnless { it.desired }?.attempt
        val relevant = triggers.filterValues { it.activation != null && it.activation == active?.id }
        val generation = head.getProperty("triggerGeneration", "0").toLong()
        val migratedKeys = if (source.legacy) triggers.keys - relevant.keys else store.readKeys(head)
        val value = ActivationJournal(active, if (source.legacy) relevant else triggers, incarnation, generation,
            pending, head.getProperty("peerId"), head.flag("orderedReceiver") || generation > 0, migratedKeys,
            retiredLegacy = (0 until head.count("retiredLegacy")).mapTo(mutableSetOf()) { head.required("legacy.$it") },
            consumedControls = consumed.filterTo(mutableSetOf()) {
                it.id == active?.id || it.id == active?.attempt || it.id in relevant
            }).durable()
        store.finishRead(source) { write(value) }
        return value.also { committed = it }
    }

    fun write(value: ActivationJournal) {
        val durable = value.durable()
        if (durable == committed) return
        val head = Properties().apply {
            durable.current?.let {
                setProperty("current", it.id)
                setProperty("desired", it.desired.toString())
                setProperty("wake", it.revisionBase.toString())
                setProperty("goal", it.initialGoal.name)
                setProperty("owner", it.ownerEpoch)
                it.attempt?.let { id -> setProperty("attempt", id) }
                it.baseline?.let { id -> setProperty("baseline", id) }
            }
            durable.incarnation?.let {
                setProperty("receiver", it.id)
                setProperty("receiverSequence", it.sequence.toString())
            }
            durable.stoppingOwner?.let { setProperty("stoppingOwner", it) }
            durable.peerId?.let { setProperty("peerId", it) }
            setProperty("orderedReceiver", durable.orderedReceiver.toString())
            setProperty("triggerGeneration", durable.triggerGeneration.toString())
            setProperty("retiredLegacy", durable.retiredLegacy.size.toString())
            durable.retiredLegacy.forEachIndexed { index, id -> setProperty("legacy.$index", id) }
            setProperty("attempts", "0")
            setProperty("triggers", durable.triggers.size.toString())
            durable.triggers.entries.forEachIndexed { index, (id, binding) ->
                setProperty("t.$index.id", id)
                binding.activation?.let { setProperty("t.$index.h", it) }
                setProperty("t.$index.a", binding.admission)
                setProperty("t.$index.cancel", binding.canceled.toString())
            }
            setProperty("consumedControls", durable.consumedControls.size.toString())
            durable.consumedControls.forEachIndexed { index, key ->
                setProperty("consumed.$index.kind", key.kind.name)
                setProperty("consumed.$index.id", key.id)
                setProperty("consumed.$index.admission", key.admission)
            }
        }
        committed = null
        store.write(head, durable.migratedKeys)
        committed = durable
    }
}
