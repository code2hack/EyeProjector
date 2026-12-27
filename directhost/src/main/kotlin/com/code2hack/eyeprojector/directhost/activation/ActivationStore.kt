package com.code2hack.eyeprojector.directhost.activation

import com.code2hack.eyeprojector.directhost.*
import com.code2hack.eyeprojector.protocol.ActivationGoal
import com.code2hack.eyeprojector.protocol.ReceiverIncarnation
import java.io.File
import java.util.Properties

internal data class TriggerBinding(val activation: String?, val admission: String, val canceled: Boolean = false)
internal data class FeatureAttempt(val activation: String, val baseline: String)
internal data class DesiredActivation(val id: String, val desired: Boolean = true, val wakeRevision: Long = 1,
    val attempt: String? = null, val ownerEpoch: String = "",
    val goal: ActivationGoal = ActivationGoal.USABLE, val demandId: String? = null)
internal data class ActivationJournal(
    val current: DesiredActivation? = null,
    val triggers: Map<String, TriggerBinding> = emptyMap(),
    val attempts: Map<String, FeatureAttempt> = emptyMap(),
    val canceled: Set<String> = emptySet(),
    val incarnation: ReceiverIncarnation? = null,
    val aliases: Map<String, String> = emptyMap(),
    val consumedControls: Set<RemoteControlKey> = emptySet(),
)

private class HistorySet<K : Any>(val index: HistoryMap<K, Unit>) : AbstractSet<K>() {
    override val size get() = index.size
    override fun contains(element: K) = index.containsKey(element)
    override fun iterator() = index.keys.iterator()
}

private fun <K : Any> Set<K>.index() = if (this is HistorySet) index else associateWith { Unit }.history()

internal fun <K : Any> Set<K>.withEntry(key: K): Set<K> =
    if (key in this) this else HistorySet(index().withEntry(key, Unit))

private fun <K : Any> Set<K>.changes(old: Set<K>): Map<K, Unit?> =
    if (this === old) emptyMap() else index().changesFrom(old.index())

/** Feature intent precedes core ledger admission. No credentials, Ready target or projection token is stored. */
internal class ActivationStore(file: File) {
    private val journal = AttemptJournal(file, "attempts")
    private var committed: ActivationJournal? = null

    fun read(): ActivationJournal {
        committed = null
        val (head, base) = journal.read()
        val current = head.getProperty("current")?.let {
            DesiredActivation(it, head.getProperty("desired").toBoolean(), head.getProperty("wake").toLong(),
                head.getProperty("attempt"), head.getProperty("owner", ""),
                ActivationGoal.valueOf(head.getProperty("goal", ActivationGoal.USABLE.name)), head.getProperty("demand"))
        }
        val incarnation = head.getProperty("receiver")?.let {
            ReceiverIncarnation(it, head.getProperty("receiverSequence").toLong())
        }
        val triggers = mutableMapOf<String, TriggerBinding>()
        val attempts = mutableMapOf<String, FeatureAttempt>()
        val canceled = mutableSetOf<String>()
        val aliases = mutableMapOf<String, String>()
        val consumed = mutableSetOf<RemoteControlKey>()
        repeat(base.getProperty("triggers", "0").toInt()) { i ->
            triggers[base.getProperty("t.$i.id")] = TriggerBinding(base.getProperty("t.$i.h"),
                base.getProperty("t.$i.a", ""), base.getProperty("t.$i.cancel").toBoolean())
        }
        repeat(base.getProperty("attempts", "0").toInt()) { i ->
            attempts[base.getProperty("a.$i.id")] = FeatureAttempt(base.getProperty("a.$i.h"), base.getProperty("a.$i.base"))
        }
        repeat(base.getProperty("canceled", "0").toInt()) { canceled.add(base.getProperty("c.$it")) }
        repeat(base.getProperty("aliases", "0").toInt()) { i ->
            aliases[base.getProperty("alias.$i.id")] = base.getProperty("alias.$i.h")
        }
        repeat(base.getProperty("consumedControls", "0").toInt()) { i ->
            consumed.add(RemoteControlKey(RemoteControlKind.valueOf(base.getProperty("consumed.$i.kind")),
                base.getProperty("consumed.$i.id"), base.getProperty("consumed.$i.admission", "")))
        }
        journal.replay {
            readChanges(triggers) { TriggerBinding(readNullable(), readUTF(), readBoolean()) }
            readChanges(attempts) { FeatureAttempt(readUTF(), readUTF()) }
            readChanges(aliases) { readUTF() }
            repeat(readInt()) {
                val id = readUTF()
                if (readBoolean()) canceled.add(id) else canceled.remove(id)
            }
            repeat(readInt()) {
                val key = RemoteControlKey(RemoteControlKind.valueOf(readUTF()), readUTF(), readUTF())
                if (readBoolean()) consumed.add(key) else consumed.remove(key)
            }
        }
        return ActivationJournal(current, triggers.history(), attempts.history(), HistorySet(canceled.index()),
            incarnation, aliases.history(), HistorySet(consumed.index())).also { committed = it }
    }

    fun write(value: ActivationJournal) {
        val old = committed ?: read()
        val triggers = value.triggers.changesFrom(old.triggers)
        val attempts = value.attempts.changesFrom(old.attempts)
        val aliases = value.aliases.changesFrom(old.aliases)
        val canceled = value.canceled.changes(old.canceled)
        val consumed = value.consumedControls.changes(old.consumedControls)
        val changed = triggers.isNotEmpty() || attempts.isNotEmpty() || aliases.isNotEmpty() ||
            canceled.isNotEmpty() || consumed.isNotEmpty()
        if (!changed && value.current == old.current && value.incarnation == old.incarnation) return
        val head = Properties().apply {
            value.current?.let {
                setProperty("current", it.id)
                setProperty("desired", it.desired.toString())
                setProperty("wake", it.wakeRevision.toString())
                setProperty("owner", it.ownerEpoch)
                setProperty("goal", it.goal.name)
                it.attempt?.let { id -> setProperty("attempt", id) }
                it.demandId?.let { id -> setProperty("demand", id) }
            }
            value.incarnation?.let {
                setProperty("receiver", it.id)
                setProperty("receiverSequence", it.sequence.toString())
            }
        }
        committed = null
        journal.commit(head, changed) {
            writeChanges(triggers) {
                writeNullable(it.activation)
                writeUTF(it.admission)
                writeBoolean(it.canceled)
            }
            writeChanges(attempts) {
                writeUTF(it.activation)
                writeUTF(it.baseline)
            }
            writeChanges(aliases) { writeUTF(it) }
            writeInt(canceled.size)
            for ((id, present) in canceled) {
                writeUTF(id)
                writeBoolean(present != null)
            }
            writeInt(consumed.size)
            for ((key, present) in consumed) {
                writeUTF(key.kind.name)
                writeUTF(key.id)
                writeUTF(key.admission)
                writeBoolean(present != null)
            }
        }
        committed = value
    }
}
