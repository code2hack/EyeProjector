package com.code2hack.eyeprojector.directhost.activation

import com.code2hack.eyeprojector.protocol.ReceiverIncarnation
import com.code2hack.eyeprojector.protocol.ActivationGoal
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.StandardCopyOption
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

/** Feature intent precedes core ledger admission. No credentials, Ready target or projection token is stored. */
internal class ActivationStore(private val file: File) {
    // The feature writer publishes immutable snapshots. Keep the last snapshot by reference,
    // not another copy of its history or a cached serialization.
    private data class Committed(val journal: ActivationJournal, val wakeOffset: Long)
    private var committed: Committed? = null

    fun read(): ActivationJournal {
        committed = null
        if (!file.exists()) return ActivationJournal()
        val p = Properties().apply { file.inputStream().use(::load) }
        val current = p.getProperty("current")?.let { DesiredActivation(it, p.getProperty("desired").toBoolean(),
            p.getProperty("wake").toLong(), p.getProperty("attempt"), p.getProperty("owner", ""),
            ActivationGoal.valueOf(p.getProperty("goal", ActivationGoal.USABLE.name)), p.getProperty("demand")) }
        val triggers = (0 until p.getProperty("triggers", "0").toInt()).associate { i ->
            p.getProperty("t.$i.id") to TriggerBinding(p.getProperty("t.$i.h"), p.getProperty("t.$i.a", ""), p.getProperty("t.$i.cancel").toBoolean()) }
        val attempts = (0 until p.getProperty("attempts", "0").toInt()).associate { i ->
            p.getProperty("a.$i.id") to FeatureAttempt(p.getProperty("a.$i.h"), p.getProperty("a.$i.base")) }
        val canceled = (0 until p.getProperty("canceled", "0").toInt()).map { p.getProperty("c.$it") }.toSet()
        val incarnation = p.getProperty("receiver")?.let { ReceiverIncarnation(it, p.getProperty("receiverSequence").toLong()) }
        val aliases = (0 until p.getProperty("aliases", "0").toInt()).associate { i -> p.getProperty("alias.$i.id") to p.getProperty("alias.$i.h") }
        val consumed = (0 until p.getProperty("consumedControls", "0").toInt()).map { i ->
            RemoteControlKey(RemoteControlKind.valueOf(p.getProperty("consumed.$i.kind")),
                p.getProperty("consumed.$i.id"), p.getProperty("consumed.$i.admission", ""))
        }.toSet()
        val journal = ActivationJournal(current, triggers, attempts, canceled, incarnation, aliases, consumed)
        current?.let { locateWake(it.wakeRevision) }?.let { committed = Committed(journal, it) }
        return journal
    }

    // Older Properties.store files place wake anywhere. Locate its ASCII value once on
    // reopen, keeping only the byte offset. New files put it on the first line.
    private fun locateWake(revision: Long): Long? {
        val digits = revision.toString()
        val line = "wake=$digits".toByteArray()
        file.inputStream().buffered().use { input ->
            var position = 0L
            var matched = 0
            while (true) {
                val next = input.read()
                if (next == -1 || next == '\n'.code || next == '\r'.code) {
                    if (matched == line.size) return position - digits.length
                    if (next == -1) return null
                    matched = 0
                } else if (matched >= 0) {
                    matched = if (matched < line.size && next == line[matched].toInt()) matched + 1 else -1
                }
                position++
            }
        }
    }

    private fun ActivationJournal.isWakeOnly(previous: ActivationJournal): Boolean {
        val before = previous.current ?: return false
        val after = current ?: return false
        return before.desired && before.ownerEpoch.isNotEmpty() && before.attempt != null &&
            after.wakeRevision != before.wakeRevision && after == before.copy(wakeRevision = after.wakeRevision) &&
            attempts === previous.attempts && triggers === previous.triggers && canceled === previous.canceled &&
            aliases === previous.aliases && incarnation == previous.incarnation && consumedControls === previous.consumedControls
    }

    fun write(value: ActivationJournal) {
        val previous = committed?.takeIf { value.isWakeOnly(it.journal) }
        file.parentFile?.mkdirs()
        val temporary = Files.createTempFile(file.parentFile.toPath(), "activation-", ".tmp")
        try {
            FileOutputStream(temporary.toFile()).use { output ->
                if (previous != null) {
                    replaceWake(output, previous.wakeOffset, previous.journal.current!!.wakeRevision, value.current!!.wakeRevision)
                } else {
                    value.current?.let { output.write("wake=${it.wakeRevision}\n".toByteArray()) }
                    properties(value).store(output, null)
                }
                output.fd.sync()
            }
            Files.move(temporary, file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            committed = value.current?.let { Committed(value, previous?.wakeOffset ?: "wake=".length.toLong()) }
        } finally { Files.deleteIfExists(temporary) }
    }

    private fun replaceWake(output: FileOutputStream, offset: Long, before: Long, after: Long) {
        file.inputStream().use { input ->
            val source = input.channel
            val suffix = offset + before.toString().length
            source.copyRange(0, offset, output.channel)
            output.write(after.toString().toByteArray())
            source.copyRange(suffix, source.size() - suffix, output.channel)
        }
    }

    private fun FileChannel.copyRange(start: Long, count: Long, target: FileChannel) {
        var copied = 0L
        while (copied < count) {
            val written = transferTo(start + copied, count - copied, target)
            if (written == 0L) throw IOException("Incomplete activation journal copy")
            copied += written
        }
    }

    private fun properties(value: ActivationJournal): Properties {
        val p = Properties()
        value.current?.let { c -> p.setProperty("current", c.id); p.setProperty("desired", c.desired.toString())
            c.attempt?.let { p.setProperty("attempt", it) }; p.setProperty("owner", c.ownerEpoch); p.setProperty("goal", c.goal.name); c.demandId?.let { p.setProperty("demand", it) } }
        p.setProperty("triggers", value.triggers.size.toString())
        value.triggers.entries.forEachIndexed { i, (id,t) -> p.setProperty("t.$i.id",id); t.activation?.let { p.setProperty("t.$i.h",it) }
            p.setProperty("t.$i.a",t.admission); p.setProperty("t.$i.cancel",t.canceled.toString()) }
        p.setProperty("attempts", value.attempts.size.toString())
        value.attempts.entries.forEachIndexed { i,(id,a) -> p.setProperty("a.$i.id",id); p.setProperty("a.$i.h",a.activation); p.setProperty("a.$i.base",a.baseline) }
        p.setProperty("canceled",value.canceled.size.toString()); value.canceled.forEachIndexed { i,id -> p.setProperty("c.$i",id) }
        p.setProperty("aliases",value.aliases.size.toString())
        value.aliases.entries.forEachIndexed { i,(id,h) -> p.setProperty("alias.$i.id",id); p.setProperty("alias.$i.h",h) }
        value.incarnation?.let { p.setProperty("receiver",it.id); p.setProperty("receiverSequence",it.sequence.toString()) }
        p.setProperty("consumedControls", value.consumedControls.size.toString())
        value.consumedControls.forEachIndexed { i, key ->
            p.setProperty("consumed.$i.kind", key.kind.name); p.setProperty("consumed.$i.id", key.id)
            p.setProperty("consumed.$i.admission", key.admission)
        }
        return p
    }
}
