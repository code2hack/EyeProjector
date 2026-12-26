package com.code2hack.eyeprojector.directhost.activation

import com.code2hack.eyeprojector.directhost.ProjectionContext
import com.code2hack.eyeprojector.directhost.SessionController
import com.code2hack.eyeprojector.protocol.ActivationGoal
import com.code2hack.eyeprojector.protocol.ReceiverIncarnation
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException
import java.util.Properties

class ActivationStoreTest {
    @get:Rule val folder = TemporaryFolder()
    private val file get() = folder.root.resolve("activation.properties")
    private val current = DesiredActivation("H", wakeRevision = 98, attempt = "A", ownerEpoch = "A",
        goal = ActivationGoal.PROJECTED, demandId = "D")

    private fun properties() = Properties().apply { file.inputStream().use(::load) }

    @Test fun repeatedWakesReuseHistoryAndSurviveReopen() {
        val history = (1..45_194).associate { "attempt-$it" to FeatureAttempt("activation-$it", "base-$it") }
        var visits = 0
        val attempts = object : Map<String, FeatureAttempt> by history {
            override val entries get() = history.entries.also { visits++ }
        }
        val original = ActivationJournal(current, attempts = attempts, aliases = mapOf("alias" to "H"),
            triggers = mapOf("trigger" to TriggerBinding("H", "admission")), canceled = setOf("retired"),
            incarnation = ReceiverIncarnation("receiver", 1),
            consumedControls = setOf(RemoteControlKey(RemoteControlKind.STOP, "retired", "admission")))
        val store = ActivationStore(file)
        assertEquals(ActivationJournal(), store.read())
        store.write(original)
        val before = file.readText(Charsets.ISO_8859_1)
        visits = 0
        for (revision in 99L..101L) {
            store.write(original.copy(current = current.copy(wakeRevision = revision)))
            assertEquals(before.replace("wake=98\n", "wake=$revision\n"), file.readText(Charsets.ISO_8859_1))
        }
        assertEquals(0, visits)
        val raw = properties()
        assertEquals("101", raw.getProperty("wake"))
        assertEquals("45194", raw.getProperty("attempts"))
        val reopened = ActivationStore(file)
        val restored = reopened.read()
        assertEquals(original.copy(current = current.copy(wakeRevision = 101), attempts = history), restored)
        val next = restored.copy(current = restored.current!!.copy(wakeRevision = 102))
        reopened.write(next)
        assertEquals(next, ActivationStore(file).read())
    }

    @Test fun legacyJournalWithWakeBetweenRecordsRetainsItsOriginalBytes() {
        val legacy = listOf("# old journal", "current=H", "desired=true", "attempt=A", "owner=A",
            "attempts=1", "a.0.id=A", "a.0.h=H", "wake=9", "a.0.base=base\\:one").joinToString("\r\n")
        file.writeText(legacy)
        val store = ActivationStore(file)
        val initial = store.read()
        assertEquals(ActivationGoal.USABLE, initial.current!!.goal)
        assertEquals(FeatureAttempt("H", "base:one"), initial.attempts["A"])
        val next = initial.copy(current = initial.current!!.copy(wakeRevision = 10))
        store.write(next)
        assertEquals(legacy.replace("wake=9", "wake=10"), file.readText())
        assertEquals(next, ActivationStore(file).read())
    }

    @Test fun regularChangesBetweenWakesKeepTheirOwnHistoryAndOwner() {
        val store = ActivationStore(file)
        val initial = ActivationJournal(current, attempts = mapOf("A" to FeatureAttempt("H", "base")))
        store.write(initial)
        val first = initial.copy(current = current.copy(wakeRevision = 99))
        store.write(first)
        val demand = first.copy(current = first.current!!.copy(wakeRevision = 100, demandId = "new"))
        store.write(demand)
        assertEquals(demand, ActivationStore(file).read())
        val changed = demand.copy(current = demand.current!!.copy(wakeRevision = 101),
            triggers = mapOf("T" to TriggerBinding("H", "request", canceled = true)),
            consumedControls = setOf(RemoteControlKey(RemoteControlKind.CANCEL_TRIGGER, "T")))
        store.write(changed)
        assertEquals(changed, ActivationStore(file).read())
        val canceled = changed.copy(current = changed.current!!.copy(desired = false), canceled = setOf("H"))
        store.write(canceled)
        val replacement = canceled.copy(current = DesiredActivation("H2", attempt = "B", ownerEpoch = "B"),
            attempts = canceled.attempts + ("B" to FeatureAttempt("H2", "A")))
        store.write(replacement)
        assertEquals(replacement, ActivationStore(file).read())
        val next = replacement.copy(current = replacement.current!!.copy(wakeRevision = 2))
        store.write(next)
        assertEquals(next, ActivationStore(file).read())
        val raw = properties()
        assertEquals("H2", raw.getProperty("current"))
        assertNull(raw.getProperty("demand"))
    }

    @Test fun failedCommitReloadsOriginalAndAllowsRetryWithoutAdvancingTwice() {
        val store = ActivationStore(file)
        val original = ActivationJournal(current, attempts = mapOf("A" to FeatureAttempt("H", "base")))
        store.write(original)
        val context = ProjectionContext("A", "projection")
        val core = SessionController({}, {}, newEpoch = { "base" })
        core.start(startEpoch = "A")
        core.backend("A", "READY")
        var fail = true
        val engine = PhoneActivationEngine(core, store::read, { value ->
            if (fail) {
                val saved = folder.root.resolve("saved")
                check(file.renameTo(saved))
                try {
                    store.write(value)
                } finally {
                    check(saved.renameTo(file))
                }
            } else store.write(value)
        }, { null }, { context })
        engine.tick()
        val authority = HidInputAuthority(engine.handle, "A", context, 1, 1, 1)
        val wake = HidWakeRequest(PhoneHidDisposition.NONE, authority, "region", 4L, admitted = true)
        assertThrows(IOException::class.java) { engine.observeHidWake(wake) }
        assertEquals(original, engine.journal)
        assertEquals(original, ActivationStore(file).read())
        assertEquals(listOf(file), folder.root.listFiles()!!.toList())
        fail = false
        assertTrue(engine.observeHidWake(wake))
        assertEquals(99L, engine.journal.current!!.wakeRevision)
        assertEquals(engine.journal, ActivationStore(file).read())
        engine.cancel("H")
        assertFalse(engine.observeHidWake(wake))
        assertEquals(engine.journal, ActivationStore(file).read())
    }
}
