package com.code2hack.eyeprojector.directhost.activation

import com.code2hack.eyeprojector.directhost.ProjectionContext
import com.code2hack.eyeprojector.directhost.SessionAttemptStore
import com.code2hack.eyeprojector.directhost.SessionController
import com.code2hack.eyeprojector.protocol.*
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ActivationStoreTest {
    @get:Rule val folder = TemporaryFolder()
    private val file get() = folder.root.resolve("activation.properties")
    private val attempts get() = folder.root.resolve("session-attempts.properties")
    private val current = DesiredActivation("H", wakeRevision = 98, attempt = "A", ownerEpoch = "A", baseline = "base")
    private val receiver = ReceiverIncarnation("receiver", 1)
    private val context = ProjectionContext("A", "projection")

    @Test fun ordinaryWakeAndPairedStatusNeverInvokeEitherWriter() {
        val store = ActivationStore(file)
        val session = SessionAttemptStore(attempts)
        val core = SessionController({}, {}, newEpoch = { "base" }, retainCorrelation = session::write)
        core.start(startEpoch = "A")
        core.backend("A", "READY")
        store.write(ActivationJournal(current, incarnation = receiver))
        var writes = 0
        val engine = PhoneActivationEngine(core, store::read, { writes++; store.write(it) }, { null }, { context })
        val admission = ReceiverGeneration.id(1, "admission")
        fun status(revision: Long, mode: ReceiverUsabilityMode): SessionState {
            val value = engine.journal.current!!
            return engine.command(SessionControl.Request(SessionControl.Operation.STATUS, startEpoch = admission,
                incarnation = receiver, presentation = PresentationReport("H", "A", value.wakeRevision,
                    receiver, revision, mode)))
        }
        status(1, ReceiverUsabilityMode.PROJECTED)
        val before = file.readBytes()
        val beforeCore = attempts.readBytes()
        val initial = engine.journal.current!!.wakeRevision
        writes = 0
        repeat(100) { engine.tick() }
        repeat(50) { index ->
            val revision = 2L + 2 * index
            status(revision, ReceiverUsabilityMode.NONE)
            val authority = HidInputAuthority(engine.handle, "A", context, 1, revision, 1)
            val wake = HidWakeRequest(PhoneHidDisposition.NONE, authority, "region", 4L, admitted = true)
            assertTrue(engine.observeHidWake(wake))
            assertFalse(engine.observeHidWake(wake))
            engine.request(ActivationCause.NOTIFICATION, "H", "demand-$index")
            val result = status(revision + 1, ReceiverUsabilityMode.PROJECTED)
            assertEquals(initial + 2 * (index + 1), result.activation!!.directive!!.wakeRevision)
            assertTrue(engine.ready)
        }
        assertEquals(0, writes)
        assertArrayEquals(before, file.readBytes())
        assertArrayEquals(beforeCore, attempts.readBytes())
        assertEquals(initial, store.read().current!!.wakeRevision)
    }

    @Test fun recoveryReservesFreshRangeForSurvivingOwnerBeforeAnyWake() {
        val store = ActivationStore(file)
        val core = SessionController({ fail("Owner should survive") }, {}, initialPhase = SessionPhase.UNKNOWN,
            initialCorrelation = SessionController.Correlation(owner = "A", baseline = "base"))
        core.restore("A", "READY")
        store.write(ActivationJournal(current, incarnation = receiver))
        fun open() = PhoneActivationEngine(core, store::read, store::write, { null }, { context }).also { it.tick() }
        val original = open()
        repeat(8) { original.request(ActivationCause.NOTIFICATION, "H", "demand-$it") }
        val previous = original.state().activation!!.directive!!
        val recovered = open()
        val rebase = recovered.state().activation!!.directive!!
        assertEquals("H", rebase.activationId)
        assertEquals("A", rebase.ownerEpoch)
        assertTrue(rebase.wakeRevision > previous.wakeRevision)
        assertTrue(WakeRevision.isRebase(rebase.wakeRevision))
        val stale = PresentationReport("H", "A", previous.wakeRevision, receiver, 100, ReceiverUsabilityMode.PROJECTED)
        recovered.command(SessionControl.Request(SessionControl.Operation.STATUS, incarnation = receiver, presentation = stale))
        assertFalse(recovered.inputUsable)
        recovered.request(ActivationCause.NOTIFICATION, "H", "new-demand")
        val fresh = recovered.state().activation!!.directive!!
        assertEquals(rebase.wakeRevision + 1, fresh.wakeRevision)
        assertFalse(WakeRevision.isRebase(fresh.wakeRevision))
        assertTrue(open().state().activation!!.directive!!.wakeRevision > fresh.wakeRevision)
    }

    @Test fun crashAfterCancelAndNewIntentStillStopsOriginalBeforeStartingNextOwner() {
        val store = ActivationStore(file)
        store.write(ActivationJournal(current, incarnation = receiver))
        val core = SessionController({}, {}, initialPhase = SessionPhase.UNKNOWN,
            initialCorrelation = SessionController.Correlation("A", "base"))
        val engine = PhoneActivationEngine(core, store::read, store::write, { null }, { context })
        engine.cancel("H")
        engine.request(ActivationCause.PHONE_START, "replacement")
        assertEquals("A", store.read().stoppingOwner)
        val starts = mutableListOf<String>()
        var stops = 0
        val restored = SessionController(starts::add, { stops++ }, initialPhase = SessionPhase.UNKNOWN,
            initialCorrelation = SessionController.Correlation("A", "base"))
        val next = PhoneActivationEngine(restored, store::read, store::write, { null }, { context })
        next.tick()
        assertTrue(starts.isEmpty())
        restored.restore("A", "READY")
        next.tick()
        assertEquals(1, stops)
        assertTrue(starts.isEmpty())
        restored.backend("A", "STOPPED")
        next.tick()
        assertEquals(1, starts.size)
        assertNull(store.read().stoppingOwner)
        assertEquals("replacement", next.handle!!.id)
    }

    @Test fun failedCancellationRemainsRetryableAndPublishedResultIsReconciled() {
        val store = ActivationStore(file)
        val core = SessionController({}, {}, newEpoch = { "base" })
        core.start(startEpoch = "A")
        core.backend("A", "READY")
        store.write(ActivationJournal(current))
        var fail = false
        var lostReply = false
        val engine = PhoneActivationEngine(core, store::read, { value ->
            if (fail) throw IOException("Failed before publication")
            store.write(value)
            if (lostReply) throw IOException("Lost result after publication")
        }, { null }, { context })
        engine.tick()
        fail = true
        assertThrows(IOException::class.java) { engine.cancel("H") }
        assertTrue(engine.desired)
        assertFalse(core.ownership().releasing)
        fail = false
        lostReply = true
        engine.cancel("H")
        assertFalse(engine.desired)
        assertTrue(core.ownership().releasing)
        assertFalse(store.read().current!!.desired)
    }

    @Test fun legacyAndInterruptedMovePreserveOriginalIntentAndDiscardRetiredRecords() {
        val legacy = """
            current=H
            desired=true
            attempt=A
            owner=A
            wake=9
            attempts=2
            a.0.id=old
            a.0.h=old-H
            a.0.base=old-base
            a.1.id=A
            a.1.h=H
            a.1.base=base\:one
            triggers=1
            t.0.id=T
            t.0.h=H
            t.0.a=R
        """.trimIndent()
        for (moved in listOf(false, true)) {
            val path = folder.root.resolve("legacy-$moved.properties")
            val base = File(path.path + ".base")
            val tail = File(path.path + ".history")
            if (moved) {
                base.writeText(legacy)
                tail.writeBytes(byteArrayOf(0, 0, 0, 8, 1))
            } else path.writeText(legacy)
            val value = ActivationStore(path).read()
            assertEquals("base:one", value.current!!.baseline)
            assertEquals("H", value.triggers.getValue("T").activation)
            assertEquals(value, ActivationStore(path).read())
            assertFalse(base.exists())
            assertFalse(tail.exists())
            assertFalse(path.readText().contains("old-H"))
        }
    }

    @Test fun incrementalReadUsesOnlyCommittedFramesAndRetainsPendingStop() {
        val history = File(file.path + ".history")
        val base = File(file.path + ".base")
        base.writeText("attempts=0\ntriggers=0\n")
        val payload = java.io.ByteArrayOutputStream()
        DataOutputStream(payload).use {
            it.writeInt(1)
            it.writeUTF("T")
            it.writeBoolean(true)
            it.writeBoolean(true)
            it.writeUTF("H")
            it.writeUTF("R")
            it.writeBoolean(true)
            it.writeInt(1)
            it.writeUTF("A")
            it.writeBoolean(true)
            it.writeUTF("H")
            it.writeUTF("base")
            repeat(3) { _ -> it.writeInt(0) }
        }
        DataOutputStream(history.outputStream()).use {
            it.writeInt(payload.size())
            it.write(payload.toByteArray())
            it.writeInt(100)
        }
        file.writeText("attempts=history-v1\nbase=true\nhistoryBytes=${payload.size() + 4}\n" +
            "current=H\ndesired=false\nowner=A\nattempt=A\nwake=73\n")
        val value = ActivationStore(file).read()
        assertEquals("A", value.stoppingOwner)
        assertTrue(value.triggers.getValue("T").canceled)
        assertEquals("base", value.current!!.baseline)
        assertFalse(base.exists())
        assertFalse(history.exists())
        assertEquals(value, ActivationStore(file).read())
    }

    @Test fun corruptOrMissingCommittedDataNeverPublishesAnEmptyState() {
        val history = File(file.path + ".history")
        val base = File(file.path + ".base")
        file.writeText("attempts=history-v1\nbase=true\nhistoryBytes=8\n")
        base.writeText("attempts=0\n")
        history.writeBytes(byteArrayOf(0, 0, 0, 8, 1))
        val before = listOf(file, base, history).map { it.readBytes() }
        assertThrows(IOException::class.java) { ActivationStore(file).read() }
        listOf(file, base, history).forEachIndexed { index, path -> assertArrayEquals(before[index], path.readBytes()) }
        file.writeText("attempts=0\ncurrent=H\ndesired=true\nwake=broken\n")
        assertThrows(NumberFormatException::class.java) { ActivationStore(file).read() }
        assertTrue(file.readText().contains("wake=broken"))
    }
}
