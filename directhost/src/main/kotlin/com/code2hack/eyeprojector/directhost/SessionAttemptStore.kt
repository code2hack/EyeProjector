package com.code2hack.eyeprojector.directhost

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.StandardOpenOption.READ
import java.util.Properties

/** The current backend, its admission and any cancellation still awaiting reconciliation. */
internal class SessionAttemptStore(file: File) {
    private val store = CurrentStateFile(file, "count")
    private var committed: SessionController.Correlation? = null

    fun read(): SessionController.Correlation {
        committed = null
        val source = store.read() ?: return SessionController.Correlation().also { committed = it }
        val head = source.head
        val attempts = mutableMapOf<String, SessionController.Binding>()
        val base = source.base
        repeat(base.count("count")) { index ->
            val prefix = "attempt.$index."
            attempts[base.required(prefix + "id")] = SessionController.Binding(
                base.required(prefix + "baseline"), base.getProperty(prefix + "owner"),
                base.flag(prefix + "canceled"), base.flag(prefix + "unresolved"), base.flag(prefix + "retired"))
        }
        source.replay {
            readChanges(attempts) {
                SessionController.Binding(readUTF(), readNullable(), readBoolean(), readBoolean(), readBoolean())
            }
        }
        val owner = head.getProperty("owner")
        val live = attempts.filterValues { !it.retired && (it.owner == owner || it.unresolved) }
        val migratedKeys = if (source.legacy) attempts.keys - live.keys else store.readKeys(head)
        val current = SessionController.Correlation(owner, head.getProperty("baseline"), live,
            head.getProperty("stopOwner"), head.flag("stopUnresolved"),
            head.getProperty("generation", "0").toLong(), head.getProperty("retiredAdmission"),
            head.flag("retiredCanceled"), head.getProperty("peerId"),
            (0 until head.count("retiredLegacy")).mapTo(mutableSetOf()) { head.required("legacy.$it") },
            migratedKeys)
        store.finishRead(source) { write(current) }
        return current.also { committed = it }
    }

    fun write(value: SessionController.Correlation) {
        if (value == committed) return
        val head = Properties().apply {
            value.peerId?.let { setProperty("peerId", it) }
            value.owner?.let { setProperty("owner", it) }
            value.baseline?.let { setProperty("baseline", it) }
            value.stopOwner?.let { setProperty("stopOwner", it) }
            setProperty("stopUnresolved", value.stopUnresolved.toString())
            setProperty("generation", value.generation.toString())
            value.retiredAdmission?.let { setProperty("retiredAdmission", it) }
            setProperty("retiredCanceled", value.retiredCanceled.toString())
            setProperty("retiredLegacy", value.retiredLegacy.size.toString())
            value.retiredLegacy.forEachIndexed { index, id -> setProperty("legacy.$index", id) }
            setProperty("count", value.attempts.size.toString())
            value.attempts.entries.forEachIndexed { index, (id, binding) ->
                val prefix = "attempt.$index."
                setProperty(prefix + "id", id)
                setProperty(prefix + "baseline", binding.baseline)
                binding.owner?.let { setProperty(prefix + "owner", it) }
                setProperty(prefix + "canceled", binding.canceled.toString())
                setProperty(prefix + "unresolved", binding.unresolved.toString())
            }
        }
        committed = null
        store.write(head, value.migratedKeys)
        committed = value
    }
}

internal fun Properties.required(key: String): String = getProperty(key) ?: throw IOException("Missing $key")
internal fun Properties.flag(key: String): Boolean = getProperty(key, "false").toBooleanStrict()
internal fun Properties.count(key: String): Int = getProperty(key, "0").toInt().also { require(it >= 0) }

/** Only the two activation files use this format. Publish a complete replacement before removing
 * the legacy sidecars. A failed read leaves the original files available for the next attempt. */
internal class CurrentStateFile(private val file: File, private val countKey: String) {
    private val base = File(file.path + ".base")
    private val history = File(file.path + ".history")
    private val directory = file.parentFile.toPath()
    private val legacyKeys = File(file.path + ".legacy-ids")
    private var loadedKeys: Set<String> = emptySet()
    private var publicationPending = false

    private fun properties(path: File) = Properties().apply { path.inputStream().use(::load) }

    fun read(): StateSource? {
        loadedKeys = emptySet()
        if (publicationPending) syncDirectory()
        if (Files.notExists(file.toPath())) {
            if (Files.notExists(base.toPath())) {
                if (!Files.notExists(history.toPath())) throw IOException("Missing activation head")
                return null
            }
            // The previous writer moved the original before publishing its first incremental head.
            return legacyProperties(properties(base))
        }
        val head = properties(file)
        return when (head.getProperty("format")) {
            FORMAT -> {
                head.required(countKey).toInt()
                StateSource(head, head, legacy = false)
            }
            null -> if (head.required(countKey) == "history-v1") {
                val original = if (head.required("base").toBooleanStrict()) properties(base) else Properties()
                val length = head.required("historyBytes").toLong()
                require(length >= 0)
                StateSource(head, original, legacy = true, history, length)
            } else legacyProperties(head)
            else -> throw IOException("Unknown activation format")
        }
    }

    // A legacy receiver issues opaque IDs. Retain only exact retirement keys from the
    // migration, once, outside the hot head. An ordered admission supersedes this file.
    fun readKeys(head: Properties): Set<String> {
        val count = head.count("legacyKeys")
        if (count == 0) return emptySet()
        val keys = mutableSetOf<String>()
        DataInputStream(legacyKeys.inputStream().buffered()).use { input ->
            repeat(count) { keys.add(input.readUTF()) }
            if (keys.size != count || input.read() != -1) throw IOException("Incomplete legacy identities")
        }
        loadedKeys = keys
        return keys
    }

    fun finishRead(source: StateSource, publish: () -> Unit) {
        if (source.legacy) publish()
        else if (!Files.notExists(base.toPath()) || !Files.notExists(history.toPath()) ||
            loadedKeys.isEmpty() && !Files.notExists(legacyKeys.toPath())) {
            syncDirectory()
            removeLegacyFiles()
        }
    }

    private fun legacyProperties(head: Properties): StateSource {
        head.required(countKey).toInt()
        return StateSource(head, head, legacy = true)
    }

    fun write(head: Properties, keys: Set<String>) {
        if (keys.isNotEmpty() && keys !== loadedKeys) {
            publish(legacyKeys) { output ->
                val data = DataOutputStream(output.buffered())
                keys.forEach(data::writeUTF)
                data.flush()
            }
        }
        head.setProperty("legacyKeys", keys.size.toString())
        head.setProperty("format", FORMAT)
        publish(file) { head.store(it, null) }
        loadedKeys = keys
        removeLegacyFiles()
    }

    private fun publish(target: File, write: (FileOutputStream) -> Unit) {
        val pending = Files.createTempFile(directory, target.name, ".tmp")
        try {
            FileOutputStream(pending.toFile()).use { output ->
                write(output)
                output.fd.sync()
            }
            publicationPending = true
            Files.move(pending, target.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
            syncDirectory()
        } finally {
            Files.deleteIfExists(pending)
        }
    }

    private fun removeLegacyFiles() {
        val removedBase = Files.deleteIfExists(base.toPath())
        val removedHistory = Files.deleteIfExists(history.toPath())
        val removedKeys = loadedKeys.isEmpty() && Files.deleteIfExists(legacyKeys.toPath())
        if (removedBase || removedHistory || removedKeys) syncDirectory()
    }

    private fun syncDirectory() {
        FileChannel.open(directory, READ).use { it.force(true) }
        publicationPending = false
    }

    private companion object { const val FORMAT = "current-v2" }
}

/** Read-only migration of the committed prefix of the earlier v0.4.6 incremental store. */
internal class StateSource(val head: Properties, val base: Properties, val legacy: Boolean,
    private val history: File? = null, private val length: Long = 0) {
    fun replay(apply: DataInputStream.() -> Unit) {
        if (length == 0L) return
        val file = checkNotNull(history)
        if (Files.size(file.toPath()) < length) throw IOException("Incomplete committed history")
        DataInputStream(file.inputStream().buffered()).use { input ->
            var remaining = length
            while (remaining > 0) {
                val size = input.readInt()
                remaining -= Int.SIZE_BYTES + size.toLong()
                if (size < 0 || remaining < 0) throw IOException("Incomplete committed history")
                val bytes = ByteArray(size)
                input.readFully(bytes)
                DataInputStream(bytes.inputStream()).use {
                    it.apply()
                    if (it.available() != 0) throw IOException("Unexpected history data")
                }
            }
        }
    }
}

internal fun DataInputStream.readNullable(): String? = if (readBoolean()) readUTF() else null

internal fun <V : Any> DataInputStream.readChanges(values: MutableMap<String, V>, readValue: DataInputStream.() -> V) {
    repeat(readInt().also { require(it >= 0) }) {
        val id = readUTF()
        if (readBoolean()) values[id] = readValue() else values.remove(id)
    }
}
