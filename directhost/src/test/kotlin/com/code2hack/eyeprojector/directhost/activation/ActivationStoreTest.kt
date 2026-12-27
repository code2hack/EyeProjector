package com.code2hack.eyeprojector.directhost.activation

import com.code2hack.eyeprojector.directhost.ProjectionContext
import com.code2hack.eyeprojector.directhost.SessionController
import com.code2hack.eyeprojector.directhost.history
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
        val historyFile = folder.root.resolve("activation.properties.history")
        val before = historyFile.length()
        visits = 0
        for (revision in 99L..101L) {
            store.write(original.copy(current = current.copy(wakeRevision = revision)))
            assertEquals(before, historyFile.length())
            assertEquals(revision, properties().getProperty("wake").toLong())
        }
        assertEquals(0, visits)
        val raw = properties()
        assertEquals("101", raw.getProperty("wake"))
        assertEquals("history-v1", raw.getProperty("attempts"))
        assertEquals(before, raw.getProperty("historyBytes").toLong())
        val reopened = ActivationStore(file)
        val restored = reopened.read()
        assertEquals(original.copy(current = current.copy(wakeRevision = 101), attempts = history), restored)
        val next = restored.copy(current = restored.current!!.copy(wakeRevision = 102))
        reopened.write(next)
        assertEquals(next, ActivationStore(file).read())
    }

    @Test fun firstWakeMovesLegacyJournalWithoutRewritingIt() {
        val legacy = listOf("# old journal", "current=H", "desired=true", "attempt=A", "owner=A",
            "attempts=1", "a.0.id=A", "a.0.h=H", "wake=9", "a.0.base=base\\:one").joinToString("\r\n")
        file.writeText(legacy)
        val store = ActivationStore(file)
        val initial = store.read()
        assertEquals(ActivationGoal.USABLE, initial.current!!.goal)
        assertEquals(FeatureAttempt("H", "base:one"), initial.attempts["A"])
        val next = initial.copy(current = initial.current!!.copy(wakeRevision = 10))
        store.write(next)
        val base = folder.root.resolve("activation.properties.base")
        assertEquals(legacy, base.readText())
        assertEquals("10", properties().getProperty("wake"))
        assertEquals("0", properties().getProperty("historyBytes"))
        assertFalse(folder.root.resolve("activation.properties.history").exists())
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
        val history = folder.root.resolve("activation.properties.history")
        val committed = history.length()
        history.appendBytes(byteArrayOf(0, 0, 1, 0, 12, 34))
        assertEquals(changed, ActivationStore(file).read())
        val canceled = changed.copy(current = changed.current!!.copy(desired = false), canceled = setOf("H"))
        store.write(canceled)
        assertTrue(history.length() > committed)
        assertEquals(history.length(), properties().getProperty("historyBytes").toLong())
        assertEquals(canceled, ActivationStore(file).read())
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
                check(file.mkdir())
                try {
                    store.write(value)
                } finally {
                    check(file.delete())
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
        assertEquals(setOf(file.name, file.name + ".history"), folder.root.list()!!.toSet())
        fail = false
        assertTrue(engine.observeHidWake(wake))
        assertEquals(99L, engine.journal.current!!.wakeRevision)
        assertEquals(engine.journal, ActivationStore(file).read())
        engine.cancel("H")
        assertFalse(engine.observeHidWake(wake))
        assertEquals(engine.journal, ActivationStore(file).read())
    }

    @Test fun retryAfterPublishedDemandDoesNotIssueAnotherWakeOrLoseAlias() {
        val store = ActivationStore(file)
        store.write(ActivationJournal(current, attempts = mapOf("A" to FeatureAttempt("H", "base"))))
        val core = SessionController({}, {}, newEpoch = { "base" })
        core.start(startEpoch = "A")
        core.backend("A", "READY")
        val engine = PhoneActivationEngine(core, store::read, { value ->
            store.write(value)
            throw IOException("Commit result lost after publication")
        }, { null }, { ProjectionContext("A", "projection") })
        engine.tick()
        engine.request(ActivationCause.NOTIFICATION, "alias", "new-demand")
        val persisted = ActivationStore(file).read()
        assertEquals(99L, persisted.current!!.wakeRevision)
        assertEquals("new-demand", persisted.current!!.demandId)
        assertEquals("H", persisted.aliases["alias"])
        assertEquals(engine.journal, persisted)
    }

    @Test fun movedLegacyBaseAndUnpublishedHistorySurviveInterruptedUpgrade() {
        val legacy = "current=H\ndesired=true\nwake=4\nattempts=1\na.0.id=A\na.0.h=H\na.0.base=base\n"
        file.writeText(legacy)
        val base = folder.root.resolve(file.name + ".base")
        val history = folder.root.resolve(file.name + ".history")
        java.nio.file.Files.move(file.toPath(), base.toPath(), java.nio.file.StandardCopyOption.ATOMIC_MOVE)
        history.writeBytes(ByteArray(256) { 1 })
        val store = ActivationStore(file)
        val old = store.read()
        assertFalse(file.exists())
        assertEquals(4L, old.current!!.wakeRevision)
        assertEquals(FeatureAttempt("H", "base"), old.attempts["A"])
        val next = old.copy(current = old.current!!.copy(wakeRevision = 5), aliases = old.aliases.history().withEntry("new", "H"))
        store.write(next)
        assertEquals(legacy, base.readText())
        assertTrue(history.length() < 256)
        assertEquals(next, ActivationStore(file).read())
    }
}
