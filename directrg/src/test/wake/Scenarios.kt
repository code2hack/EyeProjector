package com.code2hack.eyeprojector.directrg
import android.content.Context
import com.code2hack.eyeprojector.protocol.*
class ReceiverActivity
fun main(){
    val file=java.nio.file.Files.createTempDirectory("wake-source-").resolve("feature.properties").toFile()
    val feature=ReceiverActivationStore(file);feature.startIncarnation()
    val scope=ReceiverLaunchScope("scope","T",7);feature.launch(scope,"admission")
    val d=ActivationDirective("H",true,1,"A")
    feature.accept(ActivationReply(d,TriggerReceipt(feature.state.triggers.getValue(scope.trigger).wireId,"H",TriggerDisposition.MAPPED)))
    var pairingPage = false
    val c=Context();val wake=ReceiverWake(c,feature) { pairingPage }
    wake.request(d);check(c.launches.size==1 && c.power.locks.none{it.isHeld})
    check(wake.outcome=="ACTIVITY_LAUNCH_SUBMITTED")
    // Explicit fixture ticks: a successful return still has no observed presentation.
    repeat(3){wake.reconcile(feature.presentation,false);wake.retryPending()}
    check(c.launches.size==4 && c.power.locks.none{it.isHeld})
    feature.report(feature.demand()!!,1,ReceiverUsabilityMode.LOCAL_PANEL,"LOCAL_PANEL");wake.reconcile(feature.presentation,false);wake.retryPending();check(c.launches.size==4)
    feature.report(feature.demand()!!,2,ReceiverUsabilityMode.NONE,"DISPLAY_DETACHED");wake.reconcile(feature.presentation,false);wake.retryPending();check(c.launches.size==4)
    println("PASS actual Wake retries unpresented submissions on existing reconciliation ticks with no retry cap; observed presentation ends retries and later ordinary sleep does not self-wake")
    val d2=d.copy(wakeRevision=2);feature.accept(ActivationReply(d2))
    c.failLaunch=true;wake.request(d2);check(c.power.locks.none{it.isHeld})
    c.failLaunch=false;wake.retryPending();check(c.launches.size==5)
    check(c.launches.last().extras[ReceiverWake.ACTIVATION]=="H" && c.launches.last().extras[ReceiverWake.REVISION]==2L)
    println("PASS actual Wake exception remains retryable and every operation releases its screen lock")
    val projected=d2.copy(wakeRevision=3,goal=ActivationGoal.PROJECTED)
    feature.accept(ActivationReply(projected));wake.request(projected)
    val original=feature.demand()!!
    check(ReceiverWake.readIntent(c.launches.last())==original)
    feature.report(feature.demand()!!,3,ReceiverUsabilityMode.LOCAL_PANEL,"LOCAL_PANEL");wake.reconcile(feature.presentation,false);wake.retryPending()
    check(c.launches.size==7 && wake.outcome!="PRESENTATION_OBSERVED")
    feature.report(feature.demand()!!,4,ReceiverUsabilityMode.PROJECTED,"PROJECTED");wake.reconcile(feature.presentation,false);wake.retryPending()
    check(c.launches.size==7 && wake.outcome=="PRESENTATION_OBSERVED")
    val next=projected.copy(ownerEpoch="next-A")
    feature.accept(ActivationReply(next));wake.request(next)
    check(c.launches.size==8 && ReceiverWake.readIntent(c.launches.last())==feature.demand())
    check(ReceiverWake.readIntent(c.launches.last())!=original)
    println("PASS actual PROJECTED wake requires matching projected mode; Intent binds H/A/revision/incarnation/goal and a changed attempt is new demand")
    val d3=ActivationDirective("H2",true,1,"B");feature.accept(ActivationReply(d3))
    wake.request(d);check(c.launches.size==8)
    pairingPage = true
    wake.request(d3)
    repeat(4) { wake.reconcile(feature.presentation,false); wake.retryPending() }
    check(c.launches.size==8 && wake.outcome=="PAIRING_SETTINGS_ACTIVE" && c.power.locks.none{it.isHeld})
    pairingPage = false
    wake.retryPending();check(c.launches.size==9 && ReceiverWake.readIntent(c.launches.last())==feature.demand())
    println("PASS manual pairing keeps Settings in front and the original pending projection resumes after pairing")
    feature.cancel(scope,"H2");wake.reconcile(feature.presentation,false);wake.retryPending();check(c.launches.size==9 && c.power.locks.none{it.isHeld})
    println("PASS actual Wake uses exact current directive/incarnation; stale or canceled H cannot restart another owner")
    val unfulfilled = ActivationDirective("H3",true,1,"C")
    feature.accept(ActivationReply(unfulfilled))
    wake.request(unfulfilled)
    check(c.launches.size==10)
    wake.sleepObserved()
    repeat(4) { wake.reconcile(feature.presentation,false); wake.retryPending(); wake.request(unfulfilled) }
    check(c.launches.size==10 && c.power.locks.none{it.isHeld})
    val afterSleep = unfulfilled.copy(wakeRevision=2)
    feature.accept(ActivationReply(afterSleep)); wake.request(afterSleep)
    check(c.launches.size==11 && ReceiverWake.readIntent(c.launches.last())==feature.demand())
    println("PASS confirmed sleep suppresses old unfinished wake retries and the next distinct wake demand still runs")

    val window = mutableListOf<Boolean>()
    val turnOn: (Boolean) -> Unit = { window.add(it) }
    val oldDemand = feature.demand()!!
    c.power.isInteractive = true
    wake.requestWindowWake(oldDemand, turnOn)
    check(window.isEmpty())
    wake.sleepObserved()
    c.power.isInteractive = false
    wake.requestWindowWake(oldDemand, turnOn)
    repeat(4) { wake.reconcile(feature.presentation, true); wake.retryPending() }
    check(window.isEmpty() && c.launches.size == 11)
    println("PASS awake delivery and sleeping transport recovery leave the window flag off")

    c.power.denyWake = true
    val requested = afterSleep.copy(wakeRevision = 3)
    feature.accept(ActivationReply(requested))
    wake.request(requested)
    check(c.launches.size == 12 && c.power.locks.none { it.isHeld })
    val demand = ReceiverWake.readIntent(c.launches.last())!!
    wake.requestWindowWake(oldDemand, turnOn)
    check(window.isEmpty())
    wake.requestWindowWake(demand, turnOn)
    check(window == listOf(true))
    c.power.isInteractive = true
    wake.releaseWindowWake()
    check(window == listOf(true, false))
    c.power.isInteractive = false
    wake.sleepObserved()
    wake.requestWindowWake(demand, turnOn)
    check(window == listOf(true, false))
    println("PASS denied power request still delivers a valid sleeping wake, then retires its window flag")

    val fresh = requested.copy(wakeRevision = 4)
    feature.accept(ActivationReply(fresh))
    wake.request(fresh)
    wake.requestWindowWake(feature.demand()!!, turnOn)
    wake.releaseWindowWake { error("Another window must not release this request") }
    check(window.last())
    feature.cancel(null, fresh.activationId)
    wake.reconcile(feature.presentation, false)
    check(window == listOf(true, false, true, false))
    check(c.power.locks.none { it.isHeld })
    println("PASS cancellation clears only the original window and stale delivery cannot rearm it")
}
