package com.code2hack.eyeprojector.directhost

import java.io.*
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.StandardOpenOption.READ
import java.util.Properties

/** Atomically retain admission, cancellation intent and retired identities across Phone process death. */
internal class SessionAttemptStore(file: File) {
    private val journal = AttemptJournal(file, "count")
    private var committed: SessionController.Correlation? = null

    fun read(): SessionController.Correlation {
        committed = null
        val (head, base) = journal.read()
        val attempts = mutableMapOf<String, SessionController.Binding>()
        for (index in 0 until base.getProperty("count", "0").toInt()) {
            val prefix = "attempt.$index."
            attempts[base.getProperty(prefix + "id")] = SessionController.Binding(
                base.getProperty(prefix + "baseline"), base.getProperty(prefix + "owner"),
                base.getProperty(prefix + "canceled").toBoolean(), base.getProperty(prefix + "unresolved").toBoolean(),
                base.getProperty(prefix + "retired").toBoolean())
        }
        journal.replay {
            readChanges(attempts) {
                SessionController.Binding(readUTF(), readNullable(), readBoolean(), readBoolean(), readBoolean())
            }
        }
        return SessionController.Correlation(head.getProperty("owner"), head.getProperty("baseline"), attempts.history(),
            head.getProperty("stopOwner"), head.getProperty("stopUnresolved").toBoolean()).also { committed = it }
    }

    fun write(value: SessionController.Correlation) {
        val old = committed ?: read()
        val changes = value.attempts.changesFrom(old.attempts)
        if (changes.isEmpty() && value.copy(attempts = old.attempts) == old) return
        val head = Properties().apply {
            value.owner?.let { setProperty("owner", it) }
            value.baseline?.let { setProperty("baseline", it) }
            value.stopOwner?.let { setProperty("stopOwner", it) }
            setProperty("stopUnresolved", value.stopUnresolved.toString())
        }
        committed = null
        journal.commit(head, changes.isNotEmpty()) {
            writeChanges(changes) { binding ->
                writeUTF(binding.baseline)
                writeNullable(binding.owner)
                writeBoolean(binding.canceled)
                writeBoolean(binding.unresolved)
                writeBoolean(binding.retired)
            }
        }
        committed = value
    }
}

/**
 * One writer per store. The atomic head selects an optional immutable legacy base and a byte
 * prefix of the history. During migration, a missing head and a base mean the original legacy
 * state is still committed. Unpublished bytes can be overwritten on retry.
 * A scalar update replaces only the small head. No replay or copying occurs on the write path.
 */
internal class AttemptJournal(private val file: File, private val countKey: String) {
    private val base = File(file.path + ".base")
    private val history = File(file.path + ".history")
    private var legacy = false
    private var hasBase = false
    private var end = 0L
    private var publicationPending = false

    private fun properties(path: File) = Properties().apply { path.inputStream().use(::load) }

    fun read(): Pair<Properties, Properties> {
        // A failed rename or directory sync can leave either head visible. Confirm the directory
        // before letting a retry treat a visible update as durable.
        if (publicationPending) syncDirectory()
        if (Files.notExists(file.toPath())) {
            legacy = false
            end = 0L
            hasBase = !Files.notExists(base.toPath())
            val original = if (hasBase) properties(base) else Properties()
            return original to original
        }
        val head = properties(file)
        legacy = head.getProperty(countKey) != FORMAT
        hasBase = legacy || head.getProperty("base").toBoolean()
        end = if (legacy) 0L else head.getProperty("historyBytes").toLong()
        return head to when {
            legacy -> head
            hasBase -> properties(base)
            else -> Properties()
        }
    }

    fun replay(apply: DataInputStream.() -> Unit) {
        if (end == 0L) return
        DataInputStream(history.inputStream().buffered()).use { input ->
            var remaining = end
            while (remaining > 0) {
                val size = input.readInt()
                remaining -= Int.SIZE_BYTES + size.toLong()
                if (size < 0 || remaining < 0) throw IOException("Incomplete committed history")
                val bytes = ByteArray(size)
                input.readFully(bytes)
                DataInputStream(bytes.inputStream()).use(apply)
            }
        }
    }

    fun commit(head: Properties, changed: Boolean, encode: DataOutputStream.() -> Unit) {
        val directory = file.parentFile.toPath()
        val payload = if (changed) ByteArrayOutputStream().also { DataOutputStream(it).use(encode) }.toByteArray() else null
        var next = end
        if (payload != null) {
            RandomAccessFile(history, "rw").use { output ->
                output.seek(end)
                output.writeInt(payload.size)
                output.write(payload)
                next = output.filePointer
                output.setLength(next)
                output.fd.sync()
            }
        }
        head.setProperty(countKey, FORMAT)
        head.setProperty("base", hasBase.toString())
        head.setProperty("historyBytes", next.toString())
        val pending = Files.createTempFile(directory, file.name, ".tmp")
        try {
            FileOutputStream(pending.toFile()).use { output ->
                head.store(output, null)
                output.fd.sync()
            }
            // Move the original only once the next head is ready. Sync the base and any newly
            // created history before publishing the head that refers to them.
            if (legacy) {
                publicationPending = true
                Files.move(file.toPath(), base.toPath(), ATOMIC_MOVE)
            }
            if (legacy || end == 0L && next > 0L) syncDirectory()
            publicationPending = true
            Files.move(pending, file.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
            syncDirectory()
            legacy = false
            end = next
        } finally {
            Files.deleteIfExists(pending)
        }
    }

    private fun syncDirectory() {
        FileChannel.open(file.parentFile.toPath(), READ).use { it.force(true) }
        publicationPending = false
    }

    // The old integer count is the format discriminator. A v0.4.5 reader fails instead of
    // interpreting a small head as an empty history.
    private companion object { const val FORMAT = "history-v1" }
}

internal fun DataOutputStream.writeNullable(value: String?) {
    writeBoolean(value != null)
    if (value != null) writeUTF(value)
}

internal fun DataInputStream.readNullable(): String? = if (readBoolean()) readUTF() else null

internal fun <V : Any> DataOutputStream.writeChanges(changes: Map<String, V?>, writeValue: DataOutputStream.(V) -> Unit) {
    writeInt(changes.size)
    for ((id, value) in changes) {
        writeUTF(id)
        writeBoolean(value != null)
        if (value != null) writeValue(value)
    }
}

internal fun <V : Any> DataInputStream.readChanges(values: MutableMap<String, V>, readValue: DataInputStream.() -> V) {
    repeat(readInt()) {
        val id = readUTF()
        if (readBoolean()) values[id] = readValue() else values.remove(id)
    }
}
