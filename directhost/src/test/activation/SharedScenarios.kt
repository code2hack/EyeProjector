package com.code2hack.eyeprojector.directhost.activation

import com.code2hack.eyeprojector.directhost.*
import com.code2hack.eyeprojector.directrg.*
import com.code2hack.eyeprojector.protocol.*
import java.io.*
import java.nio.file.Files

private class Rig(val directory: File = Files.createTempDirectory("activation-source-").toFile()) {
    val starts = mutableListOf<String>(); val stops = mutableListOf<String>()
    var setup: String? = null
    var context = ProjectionContext()
    private var ids = 0
    private val attempts = SessionAttemptStore(File(directory, "attempts.properties"))
    val core: SessionController = SessionController(starts::add, { stops.add(core.ownership().resourceOwner.orEmpty()) },
        { "core-${++ids}" }, initialCorrelation = attempts.read(), retainCorrelation = attempts::write)
    val store = ActivationStore(File(directory,"activation.properties"))
    val engine = PhoneActivationEngine(core, store::read, store::write, { setup }, { context }, { "feature-${++ids}" })
    val incarnation = ReceiverIncarnation("receiver-one", 1)
    fun request(t: String = "T", r: String = "R") = codec(SessionControl.Request(SessionControl.Operation.STATUS,
        startEpoch = r, intent = ActivationIntent(t), incarnation = incarnation))
    fun codec(request: SessionControl.Request): SessionState {
        val input = ByteArrayOutputStream().also { SessionControl.writeRequest(DataOutputStream(it),request) }.toByteArray()
        val decoded = SessionControl.readRequest(DataInputStream(input.inputStream()))
        val reply = engine.command(decoded)
        val output = ByteArrayOutputStream().also { SessionControl.writeState(DataOutputStream(it),reply) }.toByteArray()
        return SessionControl.readState(DataInputStream(output.inputStream()))
    }
    fun owner() = core.ownership().resourceOwner!!
    fun release() { val a=owner(); core.backend(a,"STOPPED"); engine.tick() }
    fun present(revision: Long, shown: Boolean, inc: ReceiverIncarnation = incarnation): SessionState =
        presentMode(revision,if(shown)ReceiverUsabilityMode.PROJECTED else ReceiverUsabilityMode.NONE,inc)
    fun presentMode(revision:Long,mode:ReceiverUsabilityMode,inc:ReceiverIncarnation=incarnation,wake:Long=engine.journal.current!!.wakeRevision):SessionState {
        val c=engine.journal.current!!
        return codec(SessionControl.Request(SessionControl.Operation.STATUS,incarnation=inc,
            presentation=PresentationReport(c.id,c.ownerEpoch,wake,inc,revision,mode)))
    }
}

private fun queuedReceiptExit(interrupted: Boolean, releaseFirst: Boolean) {
    val phone = Rig()
    val file = File(phone.directory, "receiver-activation.properties")
    val original = ReceiverLaunchScope("first", "T1", 1)
    val successor = ReceiverLaunchScope("second", "T2", 2)
    val main = java.util.concurrent.LinkedBlockingQueue<() -> Unit>()
    val visible = mutableListOf<String>()
    val online = java.util.concurrent.atomic.AtomicBoolean(true)
    var glass = ReceiverActivationStore(file)
    fun client() = PairedSessionClient(phone.directory, { state ->
        visible.add(state.activation!!.trigger!!.triggerId)
    }, {}, { request, _ -> if (online.get()) phone.codec(request) else null },
        { main.put(it) }, glass)
    fun nextDelivery() = main.poll(3, java.util.concurrent.TimeUnit.SECONDS) ?: error("No queued STATUS")
    var paired = client()
    try {
        paired.launch(original)
        val queued = nextDelivery()
        val activation = glass.state.triggers.getValue(original.trigger).activation!!
        val owner = phone.owner()
        phone.core.backend(owner, "READY")
        check(visible.isEmpty())
        if (interrupted) {
            // Only the receipt reached disk. No Activity callback ran before process loss.
            online.set(false)
            paired.close()
            glass = ReceiverActivationStore(file)
            paired = client()
            online.set(true)
        }
        // The next service launch runs ahead of the first posted callback.
        paired.launch(successor)
        val next = nextDelivery()
        queued()
        check(visible.isEmpty())
        next()
        check(visible == listOf(glass.intent()!!.triggerId))
        check(glass.state.triggers.getValue(successor.trigger).activation == activation)
        check(phone.starts == listOf(owner))
        online.set(false)
        paired.close()
        glass = ReceiverActivationStore(file)
        check(glass.state.triggers[original.trigger]?.activation == activation)
        check(glass.cancellationTargetsCurrent(original, null))
        if (releaseFirst) {
            phone.engine.cancel(activation)
            phone.release()
            phone.engine.request(ActivationCause.PHONE_START)
            phone.engine.tick()
            glass.accept(phone.engine.state().activation)
            check(original.trigger !in glass.state.triggers)
        }
        paired = client()
        val completed = java.util.concurrent.CountDownLatch(1)
        paired.disconnect(null, scope = original, activationId = null, complete = { completed.countDown() })
        if (releaseFirst) {
            check(completed.await(3, java.util.concurrent.TimeUnit.SECONDS))
            check(glass.state.pendingCancel.isEmpty() && glass.pendingTriggers().isEmpty())
            check(phone.owner() != owner && phone.engine.desired && phone.stops == listOf(owner))
        } else {
            check(ReceiverActivationStore(file).state.pendingCancel == setOf(activation))
            online.set(true)
            paired.presentationChanged()
            check(completed.await(3, java.util.concurrent.TimeUnit.SECONDS))
            check(!phone.engine.desired && phone.stops == listOf(owner))
            check(glass.state.pendingCancel.isEmpty() && glass.pendingTriggers().isEmpty())
        }
    } finally {
        online.set(false)
        paired.close()
    }
}

private fun reconciledLaunchExit(legacy: Boolean, multiple: Boolean, releaseFirst: Boolean) {
    val phone = Rig()
    val file = File(phone.directory, "receiver-activation.properties")
    val first = ReceiverLaunchScope("original-scope", "original-trigger", 7)
    if (legacy) {
        val token = "1fdd0b46-a733-4fc6-91a6-f73302cf8211"
        file.writeText("""
            sequence=1
            current=$token
            triggers=1
            t.0.id=$token
            t.0.scope=original-scope
            t.0.task=7
            t.0.a=original-admission
            t.0.cancel=false
            t.0.ack=false
            pending=0
            canceled=0
            tasks=0
        """.trimIndent())
    }
    val glass = ReceiverActivationStore(file)
    val incarnation = glass.startIncarnation()
    fun launch(scope: ReceiverLaunchScope): SessionState {
        val admission = glass.newAdmission()
        glass.launch(scope, admission)
        return phone.codec(SessionControl.Request(SessionControl.Operation.STATUS,
            startEpoch = admission, intent = glass.intent(), incarnation = incarnation))
    }
    val original = if (legacy) glass.currentScope()!! else first
    val lost = if (legacy) phone.request(original.trigger, "original-admission") else launch(original)
    val activation = lost.activation!!.directive!!.activationId
    val owner = phone.owner()
    phone.core.backend(owner, "READY")
    val pending = mutableListOf(original)
    if (multiple) {
        val second = ReceiverLaunchScope("second-scope", "second-trigger", 8)
        launch(second)
        pending.add(second)
    }
    for (n in 3..4) {
        val result = launch(ReceiverLaunchScope("scope-$n", "trigger-$n", n))
        glass.accept(result.activation)
        check(result.activation!!.directive!!.activationId == activation)
    }
    val originalIds = glass.unresolvedLaunches().map { it.wireId }
    check(originalIds.size == pending.size)
    val delivered = java.util.concurrent.CountDownLatch(1)
    val requests = java.util.concurrent.CopyOnWriteArrayList<SessionControl.Request>()
    val online = java.util.concurrent.atomic.AtomicBoolean(true)
    val client = PairedSessionClient(phone.directory, { delivered.countDown() }, {}, { request, _ ->
        requests.add(request)
        if (online.get()) phone.codec(request) else null
    }, feature = glass)
    try {
        // The existing poll first reconciles earlier launches with notify=false, then
        // delivers the current STATUS. The old Activity never receives its activation.
        client.presentationChanged()
        check(delivered.await(3, java.util.concurrent.TimeUnit.SECONDS))
        check(requests.take(originalIds.size).map { it.intent!!.triggerId } == originalIds)
        check(requests.last().intent == glass.intent())
        check(glass.unresolvedLaunches().isEmpty())
    } finally {
        online.set(false)
        client.close()
    }
    val restored = ReceiverActivationStore(file)
    for (scope in pending) {
        check(restored.state.triggers[scope.trigger]?.activation == activation)
        check(restored.cancellationTargetsCurrent(scope, null))
    }
    // A further launch may retire the original trigger on the Phone. The receiver
    // must still be able to cancel the exact H recovered by the background exchange.
    val later = ReceiverLaunchScope("later-scope", "later-trigger", 11)
    val admission = restored.newAdmission()
    restored.launch(later, admission)
    restored.accept(phone.codec(SessionControl.Request(SessionControl.Operation.STATUS,
        startEpoch = admission, intent = restored.intent(), incarnation = restored.startIncarnation())).activation)
    val oldScope = pending.last()
    if (releaseFirst) {
        phone.engine.cancel(activation)
        phone.release()
        phone.engine.request(ActivationCause.PHONE_START)
        phone.engine.tick()
        val replacement = phone.owner()
        val current = phone.engine.state().activation!!
        restored.accept(current)
        check(pending.none { it.trigger in restored.state.triggers })
        restored.cancel(oldScope, null)
        check(restored.state.pendingCancel.isEmpty() && restored.pendingTriggers().isEmpty())
        check(phone.owner() == replacement && phone.stops == listOf(owner))
        return
    }
    restored.cancel(oldScope, null)
    val offline = ReceiverActivationStore(file)
    check(offline.state.pendingCancel == setOf(activation))
    val trigger = offline.pendingTriggers().single()
    val exit = SessionControl.Request(SessionControl.Operation.STATUS,
        cancelTrigger = CancelTrigger(trigger.wireId, trigger.admission), incarnation = offline.startIncarnation())
    val cancel = SessionControl.Request(SessionControl.Operation.STATUS, cancelActivation = CancelActivation(activation))
    val restart = PhoneActivationEngine(phone.core, phone.store::read, phone.store::write, { null }, { phone.context })
    offline.accept(restart.command(exit).activation)
    offline.accept(restart.command(cancel).activation)
    check(!restart.desired && phone.stops == listOf(owner) && offline.state.pendingCancel.isEmpty())
    phone.core.backend(owner, "STOPPED")
    restart.tick()
    restart.request(ActivationCause.PHONE_START)
    restart.tick()
    val successor = phone.owner()
    check(successor != owner)
    offline.accept(restart.state().activation)
    offline.accept(restart.command(exit).activation)
    offline.accept(restart.command(cancel).activation)
    check(phone.owner() == successor && phone.stops == listOf(owner) && restart.desired)
    check(offline.directive?.activationId == restart.handle!!.id)
}

fun main() {
    val tests=linkedMapOf<String,()->Unit>(
        "queued original receipt survives suppressed delivery and process loss until exit or release" to {
            for (interrupted in listOf(false, true)) for (releaseFirst in listOf(false, true))
                queuedReceiptExit(interrupted, releaseFirst)
        },
        "background reconciliation preserves original exit through restart and retires it on release" to {
            for (legacy in listOf(false, true)) for (multiple in listOf(false, true))
                for (releaseFirst in listOf(false, true)) reconciledLaunchExit(legacy, multiple, releaseFirst)
        },
        "an upgraded receiver can cancel a lost opaque launch after ordered successors" to {
            val phone = Rig()
            val oldT = "7e84ec58-9edb-4b24-a4e8-a3d8db2a53c0"
            val oldR = "4bc0a57b-e81e-4e51-8800-8dcb3e6596ae"
            val original = phone.request(oldT, oldR).activation!!.directive!!.activationId
            val owner = phone.owner()
            phone.core.backend(owner, "READY")
            val file = File(phone.directory, "receiver-activation.properties")
            file.writeText("""
                sequence=1
                current=$oldT
                triggers=1
                t.0.id=$oldT
                t.0.scope=old-scope
                t.0.task=7
                t.0.a=$oldR
                t.0.cancel=false
                t.0.ack=false
                pending=0
                canceled=0
                tasks=0
            """.trimIndent())
            val glass = ReceiverActivationStore(file)
            val first = glass.currentScope()!!
            val inc = glass.startIncarnation()
            for (n in 2..3) {
                val admission = glass.newAdmission()
                glass.launch(ReceiverLaunchScope("scope-$n", "trigger-$n", n), admission)
                val response = phone.codec(SessionControl.Request(SessionControl.Operation.STATUS,
                    startEpoch = admission, intent = glass.intent(), incarnation = inc))
                glass.accept(response.activation)
                check(response.activation!!.directive!!.activationId == original)
            }
            check(glass.unresolvedLaunches().single().wireId == oldT)
            check(phone.store.read().triggers.getValue(oldT).activation == original)
            glass.cancel(first, null)
            val restored = ReceiverActivationStore(file)
            val pending = restored.pendingTriggers().single()
            val cancel = SessionControl.Request(SessionControl.Operation.STATUS,
                cancelTrigger = CancelTrigger(pending.wireId, pending.admission), incarnation = restored.startIncarnation())
            val phoneRestart = PhoneActivationEngine(phone.core, phone.store::read, phone.store::write, { null }, { phone.context })
            val receipt = phoneRestart.command(cancel).activation!!.trigger!!
            check(receipt.activationId == original && receipt.disposition == TriggerDisposition.CANCELED)
            check(phone.stops == listOf(owner))
            phone.core.backend(owner, "STOPPED")
            phoneRestart.tick()
            phoneRestart.request(ActivationCause.PHONE_START)
            phoneRestart.tick()
            val replacement = phone.owner()
            check(replacement != owner && phone.starts.size == 2)
            phoneRestart.command(cancel)
            check(phone.owner() == replacement && phone.stops == listOf(owner) && phoneRestart.desired)
        },
        "lost first mapping survives later acknowledgements and offline cancellation" to {
            val phone = Rig()
            val file = File(phone.directory, "receiver-activation.properties")
            val glass = ReceiverActivationStore(file)
            val inc = glass.startIncarnation()
            val first = ReceiverLaunchScope("first", "T1", 1)
            fun launch(scope: ReceiverLaunchScope): SessionState {
                val admission = glass.newAdmission()
                glass.launch(scope, admission)
                return phone.codec(SessionControl.Request(SessionControl.Operation.STATUS, startEpoch = admission,
                    intent = glass.intent(), incarnation = inc))
            }
            val lost = launch(first)
            val original = lost.activation!!.directive!!.activationId
            val owner = phone.owner()
            phone.core.backend(owner, "READY")
            glass.accept(launch(ReceiverLaunchScope("second", "T2", 2)).activation)
            glass.accept(launch(ReceiverLaunchScope("third", "T3", 3)).activation)
            check(phone.starts.size == 1 && glass.state.triggers.getValue(first.trigger).activation == null)
            glass.cancel(first, null)
            val restartedGlass = ReceiverActivationStore(file)
            val pending = restartedGlass.pendingTriggers().single()
            val originalCancel = SessionControl.Request(SessionControl.Operation.STATUS,
                cancelTrigger = CancelTrigger(pending.wireId, pending.admission), incarnation = restartedGlass.startIncarnation())
            val restartedPhone = PhoneActivationEngine(phone.core, phone.store::read, phone.store::write, { null }, { phone.context })
            val receipt = restartedPhone.command(originalCancel).activation!!.trigger!!
            check(receipt.activationId == original && receipt.disposition == TriggerDisposition.CANCELED)
            check(phone.stops == listOf(owner) && !restartedPhone.desired)
            phone.core.backend(owner, "STOPPED")
            restartedPhone.tick()
            restartedPhone.request(ActivationCause.PHONE_START)
            restartedPhone.tick()
            val replacement = phone.owner()
            restartedPhone.command(originalCancel)
            check(phone.owner() == replacement && phone.stops == listOf(owner) && restartedPhone.desired)
        },
        "a saved unissued local scope submits exactly once after service binding" to {
            val file = Files.createTempDirectory("scope-before-binding").resolve("feature.properties").toFile()
            val pending = ReceiverLaunchScope("pending", "launch", 9)
            val saved = pending.copy()
            check(!saved.issued)
            val glass = ReceiverActivationStore(file)
            glass.registerTask(ReceiverTaskBinding(saved, null))
            glass.launch(saved, "admission")
            check(saved.issued)
            val intent = glass.intent()!!
            val sequence = glass.state.sequence
            val reloaded = ReceiverActivationStore(file)
            val restored = saved.copy().also { if (saved.issued) it.markIssued() }
            reloaded.launch(restored, "duplicate")
            check(reloaded.intent() == intent && reloaded.state.sequence == sequence)
        },
        "a first notification preserves PROJECTED at revision one for a sleeping older receiver" to {
            val phone = Rig()
            val handle = phone.engine.request(ActivationCause.NOTIFICATION, demandId = "first-notification")
            phone.engine.tick()
            val owner = phone.owner()
            phone.core.backend(owner, "READY")
            phone.context = ProjectionContext(owner, "retained")
            val glass = ReceiverActivationStore(File(phone.directory, "receiver-activation.properties"))
            val inc = glass.startIncarnation()
            val status = SessionControl.Request(SessionControl.Operation.STATUS, startEpoch = "legacy-R", incarnation = inc)
            glass.accept(phone.codec(status).activation)
            val before = glass.demand()!!
            check(before.goal == ActivationGoal.PROJECTED && before.wakeRevision == 1L)
            glass.report(before, 1, ReceiverUsabilityMode.NONE, "DISPLAY_DETACHED")
            val restored = PhoneActivationEngine(phone.core, phone.store::read, phone.store::write, { null }, { phone.context })
            glass.accept(restored.command(status.copy(presentation = glass.presentation)).activation)
            check(glass.demand() == before)
            restored.request(ActivationCause.HID_PRESS, handle.id)
            glass.accept(restored.command(status).activation)
            check(glass.demand()!!.wakeRevision > before.wakeRevision)
        },
        "legacy opaque launches and admissions cannot bind after multiple retirements" to {
            val phone = Rig()
            val old = mutableListOf<SessionControl.Request>()
            repeat(3) { index ->
                val request = SessionControl.Request(SessionControl.Operation.STATUS, startEpoch = "old-R-$index",
                    intent = ActivationIntent("old-T-$index"), incarnation = phone.incarnation)
                old.add(request)
                phone.codec(request)
                val owner = phone.owner()
                phone.core.backend(owner, "READY")
                phone.engine.cancel(phone.engine.handle!!.id)
                phone.release()
            }
            val replacement = phone.engine.request(ActivationCause.PHONE_START)
            phone.engine.tick()
            val owner = phone.owner()
            phone.core.backend(owner, "READY")
            val restart = PhoneActivationEngine(phone.core, phone.store::read, phone.store::write, { null }, { phone.context })
            for (request in old) {
                val receipt = restart.command(request).activation!!.trigger!!
                check(receipt.disposition == TriggerDisposition.CANCELED)
                restart.command(SessionControl.Request(SessionControl.Operation.STATUS,
                    cancelTrigger = CancelTrigger(request.intent!!.triggerId, request.startEpoch)))
                check(phone.core.command(SessionControl.Request.observeAttempt(request.startEpoch)).receipt!!.owner == null)
                phone.core.command(SessionControl.Request.cancelStart("", request.startEpoch))
                check(restart.handle!!.id == replacement.id && phone.owner() == owner && phone.stops.size == 3)
            }
            val ordered = SessionControl.Request(SessionControl.Operation.STATUS, startEpoch = "7:admission",
                intent = ActivationIntent("8:trigger"), incarnation = phone.incarnation)
            check(restart.command(ordered).activation!!.trigger!!.disposition == TriggerDisposition.MAPPED)
            check(phone.store.read().retiredLegacy.isEmpty())
            check(SessionAttemptStore(File(phone.directory, "attempts.properties")).read().retiredLegacy.isEmpty())
        },
        "a restored earlier local scope cannot mint a new generation or cancel the newer owner" to {
            val file = Files.createTempDirectory("scope-replay").resolve("feature.properties").toFile()
            val glass = ReceiverActivationStore(file)
            val first = ReceiverLaunchScope("first", "T1", 1)
            for (scope in listOf(first, ReceiverLaunchScope("second", "T2", 2))) {
                val admission = glass.newAdmission()
                glass.launch(scope, admission)
                val wire = glass.intent()!!.triggerId
                glass.cancel(scope, null)
                glass.accept(ActivationReply(trigger = TriggerReceipt(wire, null, TriggerDisposition.CANCELED)))
            }
            val current = ReceiverLaunchScope("third", "T3", 3)
            glass.launch(current, glass.newAdmission())
            val original = glass.intent()!!
            glass.accept(ActivationReply(ActivationDirective("H3", true, 1, "A3"),
                TriggerReceipt(original.triggerId, "H3", TriggerDisposition.MAPPED)))
            for (target in listOf(glass, ReceiverActivationStore(file))) {
                val restored = first.copy().also { it.markIssued() }
                val sequence = target.state.sequence
                for (stale in listOf(first, restored)) {
                    target.launch(stale, "stale-admission")
                    target.cancel(stale, null)
                    check(target.intent() == original && target.state.sequence == sequence)
                    check(target.state.pendingCancel.isEmpty() && target.pendingTriggers().isEmpty())
                    check(!target.cancellationTargetsCurrent(stale, null))
                }
            }
        },
        "new pairing starts its own generation while reconnect and retirement preserve original scope" to {
            val phone = Rig()
            val old = ReceiverActivationStore(File(phone.directory, "receiver-old"))
            phone.engine.bindPeer("old-glasses")
            old.bindPeer("phone")
            val inc = old.startIncarnation()
            val scope = ReceiverLaunchScope("original", "old", 1)
            val admission = old.newAdmission()
            old.launch(scope, admission)
            val request = SessionControl.Request(SessionControl.Operation.STATUS, startEpoch = admission,
                intent = old.intent(), incarnation = inc)
            old.accept(phone.codec(request).activation)
            val original = phone.owner()
            phone.core.backend(original, "READY")
            phone.engine.bindPeer("old-glasses")
            check(phone.owner() == original && phone.stops.isEmpty())
            phone.engine.cancel(phone.engine.handle!!.id)
            phone.release()
            phone.engine.bindPeer("new-glasses")
            val fresh = ReceiverActivationStore(File(phone.directory, "receiver-new"))
            fresh.bindPeer("phone")
            val newInc = fresh.startIncarnation()
            val newAdmission = fresh.newAdmission()
            fresh.launch(ReceiverLaunchScope("fresh", "new", 2), newAdmission)
            val next = phone.codec(SessionControl.Request(SessionControl.Operation.STATUS, startEpoch = newAdmission,
                intent = fresh.intent(), incarnation = newInc))
            fresh.accept(next.activation)
            check(phone.owner() != original && phone.engine.desired && phone.starts.size == 2)
            fresh.bindPeer("phone")
            check(fresh.directive != null)
            fresh.bindPeer("replacement-phone")
            check(fresh.directive == null && fresh.intent() == null && fresh.incarnation == null)
            check(fresh.startIncarnation().sequence > newInc.sequence)
            check(fresh.state.tasks.isEmpty() && fresh.state.triggers.isEmpty())
        },
        "successive acknowledged launches and receiver process restarts on one owner stay compact" to {
            val phone = Rig()
            val file = File(phone.directory, "receiver-activation.properties")
            var first: SessionControl.Request? = null
            var owner: String? = null
            repeat(150) { index ->
                val glass = ReceiverActivationStore(file)
                val inc = glass.startIncarnation()
                val scope = ReceiverLaunchScope("scope-$index", "trigger-$index", index)
                val admission = glass.newAdmission()
                glass.launch(scope, admission)
                glass.registerTask(ReceiverTaskBinding(scope, null))
                val request = SessionControl.Request(SessionControl.Operation.STATUS, startEpoch = admission,
                    intent = glass.intent(), incarnation = inc)
                val result = phone.codec(request)
                if (index == 0) {
                    first = request
                    owner = phone.owner()
                    phone.core.backend(owner!!, "READY")
                }
                glass.accept(result.activation)
                check(result.activation!!.trigger!!.disposition == TriggerDisposition.MAPPED)
                check(phone.owner() == owner && phone.starts.size == 1 && phone.stops.isEmpty())
                val activation = result.activation!!.directive!!.activationId
                glass.delivered(scope, activation)
                val task = ReceiverTaskBinding(ReceiverLaunchScope("presentation-$index", "", index + 10), activation)
                glass.registerTask(task)
                check(phone.store.read().triggers.size == 1 && glass.state.triggers.size == 1)
                check(glass.state.tasks.size == 2 && glass.state.tasks[task.scope.id] == task)
                check(phone.directory.listFiles()!!.all { it.length() < 1024 })
            }
            phone.codec(first!!)
            check(phone.owner() == owner && phone.starts.size == 1 && phone.stops.isEmpty())
        },
        "repeated session turnover bounds both peers and rejects old launches, admissions and cancellations" to {
            val phone = Rig()
            val file = File(phone.directory, "receiver-activation.properties")
            val glass = ReceiverActivationStore(file)
            val inc = glass.startIncarnation()
            var firstLaunch: SessionControl.Request? = null
            var firstCancel: SessionControl.Request? = null
            var firstActivation: String? = null
            repeat(250) { n ->
                val scope = ReceiverLaunchScope("scope-$n", "trigger-$n", n)
                val admission = glass.newAdmission()
                glass.launch(scope, admission)
                val launch = SessionControl.Request(SessionControl.Operation.STATUS, startEpoch = admission,
                    intent = glass.intent(), incarnation = inc)
                val opened = phone.codec(launch)
                val active = opened.activation!!.directive!!
                glass.accept(opened.activation)
                val owner = phone.owner()
                phone.core.backend(owner, "READY")
                val cancel = SessionControl.Request(SessionControl.Operation.STATUS,
                    cancelTrigger = CancelTrigger(launch.intent!!.triggerId, admission), incarnation = inc)
                if (n == 0) {
                    firstLaunch = launch
                    firstCancel = cancel
                    firstActivation = active.activationId
                } else {
                    check(phone.codec(firstLaunch!!).activation!!.trigger!!.disposition == TriggerDisposition.CANCELED)
                    check(phone.codec(firstCancel!!).activation!!.trigger!!.disposition == TriggerDisposition.CANCELED)
                    phone.codec(SessionControl.Request(SessionControl.Operation.STATUS, cancelActivation = CancelActivation(firstActivation!!)))
                    val stale = phone.codec(SessionControl.Request.observeAttempt(firstLaunch!!.startEpoch))
                    check(stale.receipt!!.disposition == AttemptDisposition.RETIRED)
                    check(phone.owner() == owner && phone.engine.desired && phone.stops.size == n)
                }
                check(phone.codec(launch).activation!!.directive!!.activationId == active.activationId)
                glass.cancel(scope, active.activationId)
                val stopped = phone.codec(cancel)
                glass.accept(stopped.activation)
                glass.accept(phone.codec(SessionControl.Request(SessionControl.Operation.STATUS,
                    cancelActivation = CancelActivation(active.activationId))).activation)
                check(glass.pendingTriggers().isEmpty() && glass.state.pendingCancel.isEmpty())
                phone.release()
                check(phone.store.read().triggers.size == 1)
                check(glass.state.triggers.size == 1)
                check(phone.directory.listFiles()!!.all { it.length() < 1024 })
            }
            check(phone.starts.size == 250 && phone.stops.size == 250)
            val restored = Rig(phone.directory)
            restored.codec(firstLaunch!!)
            check(!restored.engine.desired && restored.starts.isEmpty())
            check(ReceiverActivationStore(file).intent() == null)
        },
        "process recovery rejects old push and presentation, publishes a fresh revision on the same owner" to {
            val phone = Rig()
            val glass = ReceiverActivationStore(File(phone.directory, "receiver-activation.properties"))
            val inc = glass.startIncarnation()
            val scope = ReceiverLaunchScope("scope", "trigger", 7)
            val admission = glass.newAdmission()
            glass.launch(scope, admission)
            val launch = SessionControl.Request(SessionControl.Operation.STATUS, startEpoch = admission,
                intent = glass.intent(), incarnation = inc)
            glass.accept(phone.codec(launch).activation)
            val owner = phone.owner()
            phone.core.backend(owner, "READY")
            phone.context = ProjectionContext(owner, "surviving")
            phone.engine.tick()
            phone.engine.request(ActivationCause.NOTIFICATION, phone.engine.handle!!.id, "demand")
            val previous = phone.engine.state().activation!!.directive!!
            check(glass.acceptStreamWake(previous, owner))
            val restored = PhoneActivationEngine(phone.core, phone.store::read, phone.store::write,
                { null }, { phone.context })
            val status = restored.command(launch)
            glass.accept(status.activation)
            val rebase = glass.directive!!
            check(rebase.activationId == previous.activationId && rebase.ownerEpoch == owner)
            check(rebase.wakeRevision > previous.wakeRevision && WakeRevision.isRebase(rebase.wakeRevision))
            check(!glass.acceptStreamWake(previous, owner))
            glass.accept(ActivationReply(previous))
            check(glass.directive == rebase)
            restored.request(ActivationCause.NOTIFICATION, restored.handle!!.id, "fresh")
            val fresh = restored.state().activation!!.directive!!
            check(glass.acceptStreamWake(fresh, owner) && !glass.acceptStreamWake(fresh, owner))
            check(phone.starts.size == 1 && phone.stops.isEmpty())
        },
        "fresh HID press retries a pending wake on the same owner" to {
            val r = Rig()
            r.request()
            val owner = r.owner()
            r.core.backend(owner, "READY")
            r.context = ProjectionContext(owner, "fixture-projection")
            r.engine.tick()
            r.present(1, true)
            check(r.engine.ready)

            val handle = r.engine.handle!!
            val before = r.engine.journal.current!!
            val authority = HidInputAuthority(handle, before.attempt, r.context, 1, 1, 1)
            val first = HidWakeRequest(PhoneHidDisposition.NONE, authority, "fixture-region", 4L, admitted = true)
            check(r.engine.observeHidWake(first))
            val initialWake = r.engine.journal.current!!
            check(r.store.read().current!!.wakeRevision == before.revisionBase)
            check(initialWake.wakeRevision == before.wakeRevision + 1)

            // The first wake was submitted but no matching projection presentation completed.
            r.present(2, false)
            val next = first.copy(authority = authority.copy(admissionRevision = 2))
            check(r.engine.observeHidWake(next))
            val retried = r.engine.journal.current!!
            check(retried.wakeRevision == initialWake.wakeRevision + 1) { "Fresh press was absorbed by pending wake" }
            check(retried.id == initialWake.id && retried.attempt == owner && retried.ownerEpoch == owner)
            check(r.starts == listOf(owner) && r.stops.isEmpty())
            r.presentMode(3, ReceiverUsabilityMode.PROJECTED, wake = initialWake.wakeRevision)
            check(!r.engine.ready)
            r.present(4, true)
            check(r.engine.ready)

            r.engine.request(ActivationCause.NOTIFICATION, handle.id, "fixture-notification-demand")
            val sameTurnWake = r.engine.journal.current!!
            check(sameTurnWake.wakeRevision == retried.wakeRevision + 1)
            check(r.engine.observeHidWake(first.copy(authority = authority.copy(admissionRevision = 3)), wakeAlreadyIssued = true))
            check(r.engine.journal.current == sameTurnWake)
            check(r.store.read().current!!.wakeRevision == before.revisionBase)
            check(r.starts == listOf(owner) && r.stops.isEmpty())
        },
        "retained stream wake keeps the original owner and survives an older STATUS reply" to {
            val directory = Files.createTempDirectory("stream-wake-").toFile()
            val store = ReceiverActivationStore(File(directory, "activation.properties"))
            store.startIncarnation()
            val original = ActivationDirective("H1", true, 3, "A1", ActivationGoal.PROJECTED)
            val next = original.copy(wakeRevision = 4)
            check(!store.acceptStreamWake(next, "A1")) // STATUS must establish the matching activation.
            store.accept(ActivationReply(original))
            val oldDemand = store.demand()!!
            store.report(oldDemand, 1, ReceiverUsabilityMode.PROJECTED, "presented")
            val encoded = bytes { Wire.writeFrame(this, Frame(Wire.RECEIVER_WAKE, payload = StreamWake.encode(next))) }
            val arrived = StreamWake.decode(Wire.readFrame(DataInputStream(encoded.inputStream())).payload)
            check(!store.acceptStreamWake(arrived, "A2"))
            check(!store.acceptStreamWake(arrived.copy(activationId = "H2"), "A1"))
            check(!store.acceptStreamWake(arrived.copy(goal = ActivationGoal.USABLE), "A1"))
            check(store.acceptStreamWake(arrived, "A1"))
            check(store.presentation == null && store.demand(original) == null)
            store.accept(ActivationReply(original))
            check(store.directive == next && store.demand()!!.wakeRevision == 4L)
            check(!store.acceptStreamWake(arrived, "A1"))
            store.report(oldDemand, 2, ReceiverUsabilityMode.PROJECTED, "stale")
            check(store.presentation == null)
            store.report(store.demand()!!, 3, ReceiverUsabilityMode.PROJECTED, "presented")
            store.accept(ActivationReply(next))
            check(store.presentation?.wakeRevision == 4L)
            store.cancel(null, "H1")
            check(!store.acceptStreamWake(next.copy(wakeRevision = 5), "A1"))
            store.accept(ActivationReply(next.copy(desired = false)))
            check(store.directive == null)
        },
        "control3 both actual codecs retain feature and attempt scopes" to {
            val inc=ReceiverIncarnation("inc",7)
            val r=SessionControl.Request(SessionControl.Operation.STOP,"epoch","attempt",ActivationIntent("trigger"),
                CancelTrigger("T","A"),CancelActivation("H"),inc,PresentationReport("H","A",4,inc,9,ReceiverUsabilityMode.NONE,"DISPLAY_DETACHED"))
            val bytes=ByteArrayOutputStream().also { SessionControl.writeRequest(DataOutputStream(it),r) }.toByteArray()
            check(SessionControl.readRequest(DataInputStream(bytes.inputStream()))==r)
            val s=SessionState("A",SessionPhase.AVAILABLE,receipt=AttemptReceipt("R","A",AttemptDisposition.OBSERVED),
                activation=ActivationReply(ActivationDirective("H",false,4,"A",ActivationGoal.PROJECTED),TriggerReceipt("T","H",TriggerDisposition.CANCELED),"H"))
            val encoded=ByteArrayOutputStream().also { SessionControl.writeState(DataOutputStream(it),s) }.toByteArray()
            check(SessionControl.readState(DataInputStream(encoded.inputStream()))==s)
        },
        "C1 unmapped T tombstone cannot acquire unrelated UNKNOWN owner" to {
            val r=Rig()
            r.codec(SessionControl.Request(SessionControl.Operation.STATUS,cancelTrigger=CancelTrigger("T","R")))
            check(r.starts.isEmpty() && r.stops.isEmpty())
            r.core.restore("unrelated","READY")
            r.request()
            check(r.starts.isEmpty() && r.stops.isEmpty())
            check(r.store.read().triggers["T"]!!.canceled)
        },
        "C1 first response lost then original T cancellation reaches original H across journal restart" to {
            val r=Rig(); r.request()
            val h=r.engine.journal.current!!.id; val a=r.owner()
            val reply=r.codec(SessionControl.Request(SessionControl.Operation.STATUS,cancelTrigger=CancelTrigger("T","R")))
            check(reply.activation!!.trigger!!.activationId==h && reply.activation!!.trigger!!.disposition==TriggerDisposition.CANCELED)
            check(r.core.ownership().resourceOwner==a && r.core.ownership().releasing)
            val loaded=ActivationStore(File(r.directory,"activation.properties")).read()
            check(h in loaded.canceled && loaded.triggers["T"]!!.canceled)
            r.core.backend(a,"STOPPED"); r.engine.tick(); r.request()
            check(r.starts.size==1 && !r.engine.desired)
        },
        "C1 local Receiver cancels original T durably before first mapping" to {
            val dir=Files.createTempDirectory("receiver-trigger-").toFile(); val file=File(dir,"feature.properties")
            val glass=ReceiverActivationStore(file); val scope=ReceiverLaunchScope("scope","T",21)
            glass.launch(scope,"R"); glass.cancel(scope,null,"R")
            val restored=ReceiverActivationStore(file)
            check(restored.intent()==null && restored.pendingTriggers().single().admission=="R")
            val phone=Rig(); val cancel=restored.pendingTriggers().single()
            val reply=phone.codec(SessionControl.Request(SessionControl.Operation.STATUS,cancelTrigger=CancelTrigger(cancel.wireId,cancel.admission)))
            restored.accept(reply.activation)
            check(restored.pendingTriggers().isEmpty()); phone.request(cancel.wireId); check(phone.starts.isEmpty())
            restored.launch(scope,"new-R"); check(restored.intent()==null)
        },
        "actual paired client preserves original canceled T across a lost first reply" to {
            val dir=Files.createTempDirectory("paired-feature-").toFile()
            val feature=ReceiverActivationStore(File(dir,"feature.properties")); val phone=Rig()
            val mapped=java.util.concurrent.CountDownLatch(1); val release=java.util.concurrent.CountDownLatch(1)
            val acknowledged=java.util.concurrent.CountDownLatch(1)
            val scope=ReceiverLaunchScope("scope","client-T",31)
            val client=PairedSessionClient(dir,{}, {}, { request,_ ->
                val result=phone.codec(request)
                if (request.intent?.triggerId==feature.state.triggers[scope.trigger]?.wireId) { mapped.countDown(); release.await(2,java.util.concurrent.TimeUnit.SECONDS) }
                if (request.cancelTrigger != null) acknowledged.countDown()
                result
            }, feature=feature)
            try {
                client.launch(scope)
                check(mapped.await(2,java.util.concurrent.TimeUnit.SECONDS))
                check(feature.state.triggers[scope.trigger]!!.activation==null)
                client.disconnect(null,scope=scope,activationId=null)
                check(ReceiverActivationStore(File(dir,"feature.properties")).pendingTriggers().single().scope==scope)
                release.countDown()
                check(acknowledged.await(3,java.util.concurrent.TimeUnit.SECONDS))
                check(!phone.engine.desired && phone.engine.journal.triggers[feature.state.triggers[scope.trigger]!!.wireId]!!.canceled)
            } finally { release.countDown(); client.close() }
        },
        "C2 whole H Stop cancels newer automatic B but delayed A cleanup cannot" to {
            val r=Rig(); r.request(); val h=r.engine.journal.current!!.id; val a=r.owner()
            r.core.backend(a,"FAILED","network"); r.engine.tick()
            check(r.starts.size==1 && r.core.ownership().releasing)
            r.release(); val b=r.owner(); check(a!=b && r.starts.size==2)
            r.codec(SessionControl.Request.cancelStart("outdated",a)); check(r.owner()==b && !r.core.ownership().releasing)
            r.codec(SessionControl.Request(SessionControl.Operation.STATUS,cancelActivation=CancelActivation(h)))
            check(!r.engine.desired && r.core.ownership().releasing && r.owner()==b)
        },
        "C2 H1 whole cancellation cannot touch H2" to {
            val r=Rig(); r.request(); val h1=r.engine.journal.current!!.id
            r.engine.cancel(h1); r.release()
            val h2=r.engine.request(ActivationCause.HID_PRESS); r.engine.tick(); val a2=r.owner()
            r.engine.cancel(h1)
            check(r.engine.handle===h2 && r.engine.desired && r.owner()==a2 && !r.core.ownership().releasing)
        },
        "C3 stale epoch caller produces no feature mutation before core rejection" to {
            val r=Rig(); val old=r.core.state().epoch; r.request(); val before=r.engine.journal
            r.engine.start(old); r.engine.stop(old)
            check(r.engine.journal==before && r.stops.isEmpty())
            val a=r.owner(); r.core.backend(a,"FAILED"); r.release(); val b=r.owner()
            r.engine.stop(a); check(r.owner()==b && r.engine.desired && !r.core.ownership().releasing)
        },
        "C3 old legacy A Stop during H1 release cannot cancel pending H2" to {
            val r=Rig(); r.request(); val h1=r.engine.journal.current!!.id; val a=r.owner()
            r.engine.cancel(h1)
            val h2=r.engine.request(ActivationCause.NOTIFICATION)
            r.engine.stop(a)
            check(r.engine.desired && r.engine.handle===h2 && r.engine.journal.current!!.id==h2.id)
            r.core.backend(a,"STOPPED"); r.engine.tick(); val b=r.owner()
            r.core.backend(b,"READY"); r.context=ProjectionContext(b,"new-target");r.engine.tick()
            val inc=ReceiverIncarnation("new-glasses",2); val c=r.engine.journal.current!!
            r.codec(SessionControl.Request(SessionControl.Operation.STATUS,incarnation=inc,
                presentation=PresentationReport(c.id,b,c.wakeRevision,inc,1,ReceiverUsabilityMode.PROJECTED)))
            check(r.engine.ready)
        },
        "C1 mapped T cancellation writes whole-H tombstone in the same journal transition" to {
            val r=Rig();r.request();val h=r.engine.journal.current!!.id
            val cuts=mutableListOf<ActivationJournal>()
            val engine=PhoneActivationEngine(r.core,r.store::read,{ value -> cuts.add(value);r.store.write(value) },{null},{r.context})
            engine.command(SessionControl.Request(SessionControl.Operation.STATUS,cancelTrigger=CancelTrigger("T","R")))
            val first=cuts.first {it.triggers["T"]!!.canceled}
            check(h in first.canceled && first.current?.desired==false)
            val restarted=PhoneActivationEngine(r.core,{first},{},{null},{r.context})
            restarted.tick();check(!restarted.desired)
        },
        "pure core snapshot neither persists nor drives cancellation" to {
            var writes=0; var stops=0
            val c=SessionController({}, {stops++},initialPhase=SessionPhase.UNKNOWN,retainCorrelation={writes++})
            val before=writes; repeat(4) { check(!c.ownership().released) }
            check(writes==before && stops==0)
        },
        "setup remains pending and retries only after actual old release" to {
            val r=Rig(); r.setup="AUTHORIZATION_REQUIRED"; r.request()
            check(r.engine.desired && r.starts.isEmpty())
            r.setup=null; r.engine.tick(); val a=r.owner()
            r.core.backend(a,"FAILED"); repeat(3) { r.engine.tick() }
            check(r.starts.size==1 && !r.core.ownership().released)
            r.release(); check(r.starts.size==2)
        },
        "PROJECTED D reuses H/A while current local panel stays input-usable and weak HID cannot downgrade" to {
            val r=Rig();r.request();val a=r.owner()
            r.core.backend(a,"READY");r.context=ProjectionContext(a,"local-panel-token");r.engine.tick()
            r.presentMode(1,ReceiverUsabilityMode.LOCAL_PANEL);check(r.engine.ready && r.engine.inputUsable)
            val h=r.engine.handle!!;val before=r.engine.journal.current!!.wakeRevision
            r.engine.request(ActivationCause.NOTIFICATION,h.id,"D1");r.engine.tick()
            val d=r.engine.journal.current!!
            check(d.id==h.id && d.attempt==a && d.goal==ActivationGoal.PROJECTED && d.demandId=="D1" && d.wakeRevision==before+1)
            check(r.engine.inputUsable && !r.engine.ready && r.starts.size==1)
            r.engine.request(ActivationCause.HID_PRESS,h.id);check(r.engine.journal.current==d)
            r.presentMode(2,ReceiverUsabilityMode.LOCAL_PANEL);check(r.engine.inputUsable && !r.engine.ready)
            r.presentMode(3,ReceiverUsabilityMode.PROJECTED,wake=before);check(!r.engine.ready)
            r.presentMode(4,ReceiverUsabilityMode.PROJECTED);check(r.engine.ready && r.engine.inputUsable)
            r.engine.request(ActivationCause.NOTIFICATION,h.id,"D2");r.engine.tick()
            val current=r.engine.journal.current!!
            r.presentMode(5,ReceiverUsabilityMode.NONE,wake=current.wakeRevision-1)
            check(!r.engine.inputUsable && !r.engine.ready)
            r.engine.request(ActivationCause.HID_ATTACHMENT,h.id);check(r.engine.journal.current==current)
        },
        "original D survives actual A release and B retry with typed projected completion" to {
            val r=Rig();r.request();val a=r.owner();val h=r.engine.handle!!
            r.engine.request(ActivationCause.NOTIFICATION,h.id,"original-D");r.engine.tick()
            r.core.backend(a,"FAILED","fixture failure");r.engine.tick();check(r.starts.size==1)
            r.core.backend(a,"STOPPED");r.engine.tick();val b=r.owner();check(b!=a && r.starts.size==2)
            check(r.engine.journal.current!!.demandId=="original-D")
            r.core.backend(b,"READY");r.context=ProjectionContext(b,"retry-context");r.engine.tick()
            r.presentMode(1,ReceiverUsabilityMode.LOCAL_PANEL);check(!r.engine.ready)
            r.presentMode(2,ReceiverUsabilityMode.PROJECTED);check(r.engine.ready && r.engine.journal.current!!.demandId=="original-D")
        },
        "presentation revisions incarnation and empty context invalidate observed Ready" to {
            val r=Rig(); r.request(); val a=r.owner(); r.core.backend(a,"READY")
            r.context=ProjectionContext(a,"private-local-token"); r.engine.tick()
            r.present(1,true); check(r.engine.ready)
            r.present(3,false); r.present(2,true); check(!r.engine.ready)
            r.present(4,true); check(r.engine.ready)
            r.context=ProjectionContext(); r.engine.tick(); check(!r.engine.ready)
            r.context=ProjectionContext(a,"private-local-token"); r.engine.tick(); check(!r.engine.ready)
            val newer=ReceiverIncarnation("receiver-two",2)
            r.present(1,true,newer); check(r.engine.ready)
            r.present(999,false); check(r.engine.ready)
            val wire=r.codec(SessionControl.Request(SessionControl.Operation.STATUS,incarnation=newer))
            check(!wire.toString().contains("private-local-token"))
        },
        "task reconciliation retains original AppTask scope through reuse errors and cold restart" to {
            val first=ReceiverTaskBinding(ReceiverLaunchScope("first","T1",7),"H1")
            val second=ReceiverTaskBinding(ReceiverLaunchScope("second","T2",7),"H2")
            var old=ReceiverTaskRegistry.Presence.PRESENT
            val registry=ReceiverTaskRegistry()
            registry.register(first) { old }; registry.register(first) { ReceiverTaskRegistry.Presence.ABSENT }
            registry.register(second) { ReceiverTaskRegistry.Presence.PRESENT }
            check(registry.reconcile().isEmpty()) // Recreation cannot replace original task query.
            old=ReceiverTaskRegistry.Presence.ABSENT
            check(registry.reconcile()==listOf(first)); check(registry.reconcile()==listOf(first))
            registry.acknowledged(first); check(registry.reconcile().isEmpty())
            val errors=ReceiverTaskRegistry(); errors.register(first) { throw IOException("unknown") }
            check(errors.reconcile().isEmpty())
            val cold=ReceiverTaskRegistry(listOf(first,second))
            check(cold.reconcile().isEmpty() && cold.unresolved().size==2)
            cold.register(second) { ReceiverTaskRegistry.Presence.PRESENT }
            check(cold.unresolved()==listOf(first)) // Matching numeric ID never reattaches first.
        },
    )
    val failures=mutableListOf<String>()
    tests.forEach { (name,test) -> try { test(); println("PASS: $name") } catch(t:Throwable) { failures.add(name); println("FAIL: $name"); t.printStackTrace() } }
    check(failures.isEmpty()) { failures.joinToString() }
    println("PASS: ${tests.size} shared activation actual-core/codec/journal scenarios; platform boundaries explicit")
}
