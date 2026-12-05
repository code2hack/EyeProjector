package com.code2hack.eyeprojector.directrg

import com.code2hack.eyeprojector.directhost.PhoneNavigationBoundary
import com.code2hack.eyeprojector.directhost.ProjectionLaunchCommands
import com.code2hack.eyeprojector.directhost.anchor.position.AnchorModeAction
import com.code2hack.eyeprojector.protocol.*
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Real semantic entry points on host API boundaries; no firmware or physical release claims. */
fun main() {
    var passed = 0
    val failures = mutableListOf<String>()
    fun scenario(name: String, run: () -> Unit) {
        try { run(); println("PASS $name"); passed++ }
        catch (error: Throwable) { failures.add(name); println("FAIL $name"); error.printStackTrace(System.out) }
    }
    fun settle(a: ActivityNavigationBoundary, p: PhoneNavigationBoundary) {
        repeat(2) {
            val source = a.session!!
            val queued = source.queued.toList(); source.queued.clear()
            queued.forEach(p::wire)
            p.settle()
            while (true) a.completed.accept(p.events.poll() ?: break)
        }
    }
    fun sleepAndWake(p: PhoneNavigationBoundary, nextRevision: Long) {
        val before = p.powerEpoch
        p.power(false)
        check(p.powerEpoch == before + 1 && p.usability?.mode == ReceiverUsabilityMode.NONE)
        p.power(true)
        check(p.powerEpoch == before + 2 && p.usability?.mode == ReceiverUsabilityMode.NONE)
        p.finishProducerPause()
        p.publishUsability(nextRevision)
    }
    for (hid in listOf(false, true)) {
        fun press(a: ActivityNavigationBoundary, p: PhoneNavigationBoundary, action: ContextualNavigationAction) {
            a.onPublication = {
                p.publishUsability(a.inputGeneration, !a.presentation.panelVisible)
            }
            a.onPublication()
            if (hid) p.hid(if (action == ContextualNavigationAction.BACK) PhoneHidAction.BACK else PhoneHidAction.HOME,
                !a.presentation.panelVisible, a.inputGeneration)
            else a.swipe(action)
            settle(a, p)
        }
        val route = if (hid) "Phone HID" else "native firmware callback"
        scenario("$route: grid Home stays; grid Back opens panel; panel Home restores the same grid/workspace") {
            PhoneNavigationBoundary().use { p ->
                val a = ActivityNavigationBoundary(); val source = a.session!!; val owner = a.owner!!; val workspace = source.workspace
                press(a, p, ContextualNavigationAction.HOME)
                check(!a.presentation.panelVisible && p.launchesCount == 1 && !a.finished)
                press(a, p, ContextualNavigationAction.BACK)
                check(a.presentation.panelVisible && a.connectionView.visibility == View.VISIBLE && !a.finished)
                press(a, p, ContextualNavigationAction.HOME)
                check(!a.presentation.panelVisible && a.connectionView.visibility == View.GONE && !a.finished)
                check(a.session === source && a.owner === owner && source.workspace === workspace && owner.cancellations.isEmpty())
                check(p.launchesCount == 1) // Home never relaunches an already foreground grid.
            }
        }
        scenario("$route: two Back presses from grid open panel then explicitly disconnect and launch Rokid Home") {
            PhoneNavigationBoundary().use { p ->
                val a = ActivityNavigationBoundary(); val source = a.session!!; val owner = a.owner!!
                press(a, p, ContextualNavigationAction.BACK); check(a.presentation.panelVisible && !a.finished)
                press(a, p, ContextualNavigationAction.BACK)
                check(a.finished && !a.resumed && !a.bindingValid && a.receivers.isEmpty())
                check(owner.cancellations.single() == Triple(a.launchScope, source, "original-epoch"))
                check(a.launcher!!.action == android.content.Intent.ACTION_MAIN)
                check(android.content.Intent.CATEGORY_HOME in a.launcher!!.categories)
                check(a.pendingExit == a.launchScope to a.visibleActivation)
            }
        }
        for (component in listOf("ordinary.app/.NestedActivity", "${ProjectionLaunchCommands.HOME_PACKAGE}/.InputFixtureActivity")) {
            scenario("$route: $component keeps contextual Back and Home opens projected grid") {
                PhoneNavigationBoundary().use { p ->
                    p.component = component
                    val a = ActivityNavigationBoundary()
                    press(a, p, ContextualNavigationAction.BACK)
                    check(!a.presentation.panelVisible && !a.finished && p.controls.size == 1 && p.launchesCount == 1)
                    press(a, p, ContextualNavigationAction.HOME)
                    check(!a.presentation.panelVisible && p.component == ProjectionLaunchCommands.HOME_COMPONENT && p.launchesCount == 2)
                }
            }
        }
        scenario("$route: Anchor Settings Back removes newest position without app navigation") {
            PhoneNavigationBoundary().use { p ->
                val a = ActivityNavigationBoundary(); p.component = "ordinary.app/.Editor"
                p.anchors.dispatch(AnchorModeAction.AppChanged("ordinary.app"))
                p.anchors.dispatch(AnchorModeAction.CycleMode)
                p.anchors.dispatch(AnchorModeAction.Tap(AnchorPosition(10.0, 20.0)))
                p.anchors.dispatch(AnchorModeAction.Tap(AnchorPosition(30.0, 40.0)))
                val observations = p.observations
                press(a, p, ContextualNavigationAction.BACK)
                check(p.anchors.snapshot().positions == listOf(AnchorPosition(10.0, 20.0)))
                check(p.controls.isEmpty() && p.events.isEmpty() && !a.presentation.panelVisible)
                check(p.observations == observations + 3) // Mode refresh plus two settle barriers.
            }
        }
    }
    scenario("expanded grid component is recognized; Home from a panel over another app requests the grid") {
        PhoneNavigationBoundary().use { p ->
            p.component = "${ProjectionLaunchCommands.HOME_PACKAGE}/${ProjectionLaunchCommands.HOME_PACKAGE}.ProjectedHomeActivity"
            p.wire(Navigation.BACK); p.settle(); check(p.events.poll()!!.kind == ReceiverInputKind.PANEL)
            val a = ActivityNavigationBoundary(); a.completed(ReceiverInputKind.PANEL)
            p.component = "ordinary.app/.Main"
            a.completed(ReceiverInputKind.HOME); settle(a, p)
            check(!a.presentation.panelVisible && p.launchesCount == 2 && p.component == ProjectionLaunchCommands.HOME_COMPONENT)
        }
    }
    scenario("disconnected panel Home stays on controls; Back exits through original service scope") {
        val a = ActivityNavigationBoundary(); a.completed(ReceiverInputKind.PANEL)
        a.owner = null; a.session = null; a.streaming = false; a.presentation.disconnected()
        a.completed(ReceiverInputKind.HOME)
        check(a.presentation.panelVisible && a.connectionView.visibility == View.VISIBLE && !a.finished)
        a.completed(ReceiverInputKind.BACK)
        check(a.finished && a.serviceCancellation == a.launchScope to a.visibleActivation)
    }
    for (action in listOf(ContextualNavigationAction.BACK, ContextualNavigationAction.HOME)) {
        scenario("panel $action cannot affect replacement installed during original input cancellation") {
            val a = ActivityNavigationBoundary(); a.completed(ReceiverInputKind.PANEL); val old = a.owner!!
            val next = ProjectionSession(); val nextOwner = ReceiverSessionOwner(next)
            a.onCancel = { a.session = next; a.owner = nextOwner }
            a.swipe(action)
            check(!a.finished && a.launcher == null && next.queued.isEmpty() && nextOwner.cancellations.isEmpty())
            check(old.cancellations.isEmpty())
        }
    }
    scenario("late original disconnect publication cannot finish a replacement view") {
        val a = ActivityNavigationBoundary(); a.completed(ReceiverInputKind.PANEL); val original = a.session!!; val old = a.owner!!
        val next = ProjectionSession(); val nextOwner = ReceiverSessionOwner(next)
        old.onDisconnect = { a.session = next; a.owner = nextOwner }
        a.swipe(ContextualNavigationAction.BACK)
        check(old.cancellations.single().second === original && nextOwner.cancellations.isEmpty())
        check(!a.finished && a.launcher == null)
    }
    scenario("late foreground Back result cannot emit panel after original usability changes") {
        PhoneNavigationBoundary().use { p ->
            val (entered, release) = p.holdForeground()
            try {
                p.wire(Navigation.BACK); check(entered.await(2, TimeUnit.SECONDS))
                p.publishUsability(700, incarnation = ReceiverIncarnation("replacement", 2))
            } finally { release.countDown() }
            p.settle()
            check(p.events.isEmpty() && p.controls.isEmpty())
            p.wire(Navigation.BACK); p.settle()
            check(p.events.single().revision == 700L)
        }
    }
    scenario("stale completed Back and Home leave replacement revision alone") {
        val a = ActivityNavigationBoundary(); val oldRevision = a.inputGeneration
        a.completed(ReceiverInputKind.PANEL)
        a.completed.accept(ReceiverInput(ReceiverInputKind.BACK, oldRevision))
        a.completed.accept(ReceiverInput(ReceiverInputKind.HOME, oldRevision))
        check(a.presentation.panelVisible && !a.finished && a.owner!!.cancellations.isEmpty())
    }
    scenario("Android Activity Back delegates through grid-panel-exit destinations") {
        PhoneNavigationBoundary().use { p ->
            val a = ActivityNavigationBoundary()
            a.onPublication = { p.publishUsability(a.inputGeneration) }
            a.onBackPressed(); settle(a, p)
            check(a.presentation.panelVisible && !a.finished)
            a.onBackPressed(); check(a.finished && a.owner!!.cancellations.size == 1)
        }
    }
    scenario("panel Home cannot queue onto replacement installed during resize cancellation") {
        val a = ActivityNavigationBoundary(); a.completed(ReceiverInputKind.PANEL)
        val old = a.session!!; val next = ProjectionSession(); val nextOwner = ReceiverSessionOwner(next)
        var cancellations = 0
        a.onCancel = { if (++cancellations == 2) { a.session = next; a.owner = nextOwner } }
        a.completed(ReceiverInputKind.HOME)
        check(a.session === next && old.queued.isEmpty() && next.queued.isEmpty())
        check(!a.finished && nextOwner.cancellations.isEmpty())
    }
    scenario("ordinary app Back remains available on the legacy route without an explicit usability fact") {
        PhoneNavigationBoundary(initialUsability = false).use { p ->
            p.component = "ordinary.app/.NestedActivity"
            p.wire(Navigation.BACK); p.settle()
            check(p.controls.size == 1 && p.events.isEmpty())
        }
    }
    for (route in listOf("native NAVIGATE", "stamped Phone HID", "Phone HID gesture deadline")) {
        fun back(p: PhoneNavigationBoundary) {
            when (route) {
                "native NAVIGATE" -> p.wire(Navigation.BACK)
                "stamped Phone HID" -> p.hid(PhoneHidAction.BACK, true, 0, stamped = true)
                else -> p.hid(PhoneHidAction.BACK, true, 0, stamped = true, bindings = mapOf(
                    PhoneHidAction.BACK to PhoneHidGesture.SINGLE, PhoneHidAction.HOME to PhoneHidGesture.clicks(2)))
            }
        }
        scenario("$route injects ordinary Back before already queued Tap and Scroll") {
            PhoneNavigationBoundary().use { p ->
                p.component = "ordinary.app/.NestedActivity"
                val (entered, release) = p.holdForeground()
                try {
                    back(p); check(entered.await(2, TimeUnit.SECONDS))
                    p.tap(); p.scroll()
                } finally { release.countDown() }
                p.settle()
                check(p.effects.toList() == listOf("stock:0", "stock:2", "stock:3")) { "Effect order: ${p.effects}" }
            }
        }
        scenario("$route discards Back and queued Tap/Scroll across an OFF/ON generation") {
            PhoneNavigationBoundary().use { p ->
                p.component = "ordinary.app/.NestedActivity"
                val (entered, release) = p.holdForeground()
                try {
                    back(p); check(entered.await(2, TimeUnit.SECONDS))
                    p.tap(); p.scroll()
                    // Even a republished input tuple can only accept commands from the new power generation.
                    sleepAndWake(p, nextRevision = 0)
                } finally { release.countDown() }
                p.settle()
                check(p.effects.isEmpty()) { "Old effects after wake: ${p.effects}" }
                val (freshEntered, freshRelease) = p.holdForeground()
                try {
                    back(p); check(freshEntered.await(2, TimeUnit.SECONDS))
                    p.tap(); p.scroll()
                } finally { freshRelease.countDown() }
                p.settle()
                check(p.effects.toList() == listOf("stock:0", "stock:2", "stock:3")) { "Fresh effect order: ${p.effects}" }
            }
        }
    }
    for (action in listOf("Back", "Tap", "Scroll")) {
        scenario("old native $action cannot adopt a new input revision after its first foreground lookup") {
            PhoneNavigationBoundary().use { p ->
                p.component = "ordinary.app/.NestedActivity"
                val (entered, release) = p.holdForeground(second = false)
                try {
                    when (action) {
                        "Back" -> p.wire(Navigation.BACK)
                        "Tap" -> p.tap()
                        else -> p.scroll()
                    }
                    check(entered.await(2, TimeUnit.SECONDS))
                    p.tap(); p.scroll()
                    sleepAndWake(p, nextRevision = 2)
                } finally { release.countDown() }
                p.settle()
                check(p.effects.isEmpty()) { "Old effects after wake: ${p.effects}" }
                p.wire(Navigation.BACK); p.tap(); p.scroll(); p.settle()
                check(p.effects.toList() == listOf("stock:0", "stock:2", "stock:3")) { "Fresh effect order: ${p.effects}" }
            }
        }
    }
    scenario("old grid Back cannot open the panel after the same usability tuple is republished on wake") {
        PhoneNavigationBoundary().use { p ->
            val (entered, release) = p.holdForeground()
            try {
                p.wire(Navigation.BACK); check(entered.await(2, TimeUnit.SECONDS))
                sleepAndWake(p, nextRevision = 0)
            } finally { release.countDown() }
            p.settle()
            check(p.effects.isEmpty()) { "Old effects after wake: ${p.effects}" }
            p.wire(Navigation.BACK); p.settle()
            check(p.effects.single() == "receiver:PANEL")
        }
    }
    for (operation in listOf(CoordinateOperation.TAP, CoordinateOperation.SCROLL_DOWN)) {
        scenario("old ${operation.name} cannot write to stock after its mode decision straddles OFF/ON") {
            PhoneNavigationBoundary().use { p ->
                p.component = "ordinary.app/.NestedActivity"
                val entered = CountDownLatch(1)
                val release = CountDownLatch(1)
                p.beforeModeDecision = {
                    if (it == operation) { entered.countDown(); check(release.await(2, TimeUnit.SECONDS)) }
                }
                try {
                    if (operation == CoordinateOperation.TAP) p.tap() else p.scroll()
                    check(entered.await(2, TimeUnit.SECONDS))
                    sleepAndWake(p, nextRevision = 2)
                } finally { release.countDown() }
                p.settle()
                check(p.effects.isEmpty()) { "Old effects after wake: ${p.effects}" }
                p.tap(); p.scroll(); p.settle()
                check(p.effects.toList() == listOf("stock:2", "stock:3"))
            }
        }
    }
    for (component in listOf(ProjectionLaunchCommands.HOME_COMPONENT, "ordinary.app/.NestedActivity")) {
        scenario("Stop during foreground Back discards original pending work from $component") {
            PhoneNavigationBoundary().use { original ->
                original.component = component
                val (entered, release) = original.holdForeground()
                try {
                    original.wire(Navigation.BACK); check(entered.await(2, TimeUnit.SECONDS))
                    original.tap()
                    original.close(); original.awaitInputStopped()
                } finally { release.countDown() }
                PhoneNavigationBoundary().use { next ->
                    next.component = "replacement.app/.Main"
                    next.tap(); next.settle()
                    check(original.effects.isEmpty())
                    check(next.effects.single() == "stock:2")
                }
            }
        }
    }
    scenario("grid Back stays ahead of Tap while an earlier Home query needs the merger") {
        PhoneNavigationBoundary().use { p ->
            val committing = CountDownLatch(1)
            p.beforeBackMode = {
                p.queueHomeDuringBack(committing)
                check(committing.await(2, TimeUnit.SECONDS))
            }
            p.wire(Navigation.BACK); p.tap()
            p.settle()
            check(p.effects.toList() == listOf("receiver:PANEL", "stock:2")) { "Effect order: ${p.effects}" }
            check(p.launchesCount == 1)
        }
    }
    println("PASS $passed navigation scenarios; explicit Android/session/transport/cancellation boundaries, no physical proof")
    check(failures.isEmpty()) { failures.joinToString() }
}
