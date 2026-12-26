package com.code2hack.eyeprojector.directhost.hid

import android.content.Context
import android.content.ContextServices
import android.os.Handler
import android.os.MainQueue
import android.os.SystemClock
import android.view.InputDevice
import android.view.KeyEvent
import android.widget.Button
import android.widget.Spinner
import android.widget.TextView
import com.code2hack.eyeprojector.directhost.PhoneSessionController
import com.code2hack.eyeprojector.directhost.ProjectionContext
import com.code2hack.eyeprojector.directhost.activation.ActivationHandle
import com.code2hack.eyeprojector.directhost.activation.PhoneHidDisposition
import com.code2hack.eyeprojector.directhost.activation.snapshot.SnapshotWord
import com.code2hack.eyeprojector.protocol.*
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import rikka.shizuku.Shizuku
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.TimeUnit

/** Real Runtime + KeyService + pin/controller/codec callers; Android/snapshot/target seams explicit. */
class CallerTest {
    private val a = InputDevice(41, "actual Android A", 12, 34, "Android A")
    private val b = InputDevice(42, "actual Android B", 56, 78, "Android B")
    private fun identity(device: InputDevice) = PhoneHidDeviceIdentity(device.descriptor, device.vendorId, device.productId)
    private fun profile(device: InputDevice) = PhoneHidPinRuntime.profileForDevice(identity(device))
    private fun binding(device: InputDevice, gesture: PhoneHidGesture = PhoneHidGesture.SINGLE) =
        PhoneHidBinding(PhoneHidButton(identity(device), 30, 90), device.name, "Key 30", gesture)
    private fun nativeBinding() = PhoneHidBinding(PhoneHidButton(PhoneHidDeviceIdentity(
        PhoneHidPinRuntime.NATIVE_PREFIX + JSONArray().put("N").put("keys"), 90, 91), 31, 0), "Native N", "Key 31")
    private fun field(owner: Any, name: String): Any? = owner.javaClass.getDeclaredField(name).let {
        it.isAccessible = true; it.get(owner)
    }
    private fun executor(owner: Any, name: String) = field(owner, name) as ExecutorService
    private fun resetSingleton() {
        PhoneHidRuntime::class.java.getDeclaredField("instance").let { it.isAccessible = true; it.set(null, null) }
    }
    private fun pump(runtime: PhoneHidRuntime) {
        repeat(8) {
            MainQueue.drain()
            executor(runtime.pin, "lane").submit {}.get(2, TimeUnit.SECONDS)
            executor(runtime, "writer").submit {}.get(2, TimeUnit.SECONDS)
            MainQueue.drain()
        }
    }
    private fun close(runtime: PhoneHidRuntime, service: PhoneHidKeyService?) {
        service?.onDestroy()
        runtime.controller.connection(false)
        sessions.stateChanged()
        pump(runtime)
        executor(runtime.pin, "lane").shutdownNow(); executor(runtime, "writer").shutdownNow()
        sessions.snapshot.close()
        MainQueue.drain(); resetSingleton()
    }
    private fun context(entries: Map<PhoneHidAction, PhoneHidBinding>, snapshotMode: Int? = SnapshotWord.PROJECTED): Context {
        resetSingleton(); MainQueue.drain()
        ContextServices.inputManager.devices.clear(); Shizuku.connections.clear()
        sessions.calls.clear(); sessions.wakeRequests.clear(); sessions.wakeRoutes.clear()
        sessions.context = ProjectionContext("fixture-attempt", "fixture-session")
        sessions.handle = ActivationHandle()
        sessions.bootstrap.modeOwner.replace(sessions.context)
        sessions.openSnapshot(snapshotMode)
        SystemClock.now = 0L
        val context = Context()
        context.getSharedPreferences("phone_hid_bindings", 0).values["bindings"] = PhoneHidBindings.encode(entries)
        context.getSharedPreferences("pairing", 0).values["identity"] = "preserved pairing"
        return context
    }
    private fun press(service: PhoneHidKeyService, device: InputDevice?, at: Long,
                      down: Long = at, up: Boolean = false, id: Int = device?.id ?: -1, key: Int = 30): Boolean =
        service.onKeyEvent(KeyEvent(device, if (up) KeyEvent.ACTION_UP else KeyEvent.ACTION_DOWN,
            key, 90, down, at, deviceId = id))
    private val sessions get() = PhoneSessionController.fixture
    private val calls get() = sessions.calls
    private val wakes get() = sessions.wakeRequests.map { it.first.disposition }

    @Test fun androidFallbackBlocksAllOtherKeysAndLearningAcrossUnknownAndAsleep() {
        Shizuku.binder = Backend()
        val roles = PhoneHidAction.entries.filter { it != PhoneHidAction.LOCK }
        val entries = roles.mapIndexed { index, role ->
            role to binding(a).let { it.copy(button = it.button.copy(keyCode = 40 + index)) }
        }.toMap()
        val context = context(entries, snapshotMode = null)
        val runtime = PhoneHidRuntime.get(context); val service = PhoneHidKeyService()
        val main = field(runtime, "main") as Handler
        try {
            service.onServiceConnected(); pump(runtime)
            repeat(2) { turn ->
                val start = 1000L + turn * 10000
                for (key in 40..(40 + roles.size)) { // Includes one unassigned button and no LOCK in the profile.
                    val at = start + key * 30
                    assertTrue(press(service, a, at, key = key))
                    assertTrue(press(service, a, at + 20, at, true, key = key))
                }
                assertTrue(wakes.isEmpty()); assertTrue(calls.isEmpty())
                // Learning on a key that already has LOCK still owns both edges as configuration.
                runtime.controller.bindings.assign(PhoneHidAction.LOCK, binding(a, PhoneHidGesture.LONG))
                runtime.controller.openPage(); runtime.controller.select(PhoneHidAction.MODE)
                assertTrue(press(service, a, start + 3000))
                main.advance(start + 3400)
                assertEquals(PhoneHidAction.MODE, runtime.controller.selected)
                assertTrue(wakes.isEmpty()); assertTrue(calls.isEmpty())
                assertTrue(press(service, a, start + 3800, start + 3000, true))
                main.advance(start + 4500); pump(runtime)
                runtime.controller.closePage()
                assertTrue(wakes.isEmpty()); assertTrue(calls.isEmpty())
                sessions.snapshot.publish(SnapshotWord.NONE)
                sessions.stateChanged(); pump(runtime) // A subsequent snapshot cannot revive blocked inputs.
                assertTrue(wakes.isEmpty())
                assertEquals(entries.getValue(PhoneHidAction.MODE), runtime.controller.bindings.binding(PhoneHidAction.MODE))
                assertEquals(binding(a, PhoneHidGesture.LONG), runtime.controller.bindings.binding(PhoneHidAction.LOCK))
            }
        } finally { close(runtime, service) }
    }

    @Test fun androidLockWakeUsesSavedLongGestureAndKeepsSetupAndProfileBoundaries() {
        Shizuku.binder = Backend()
        val savedLock = binding(a, PhoneHidGesture.LONG)
        val context = context(mapOf(PhoneHidAction.LOCK to savedLock, PhoneHidAction.BACK to binding(a),
            PhoneHidAction.HOME to binding(b)), snapshotMode = null)
        val preferences = context.getSharedPreferences("phone_hid_bindings", 0)
        val legacy = preferences.getString("bindings", null)
        val runtime = PhoneHidRuntime.get(context); val service = PhoneHidKeyService()
        try {
            service.onServiceConnected(); pump(runtime); runtime.selectAndroidProfile(profile(a)); pump(runtime)
            val storedProfiles = preferences.getString("profiles", null)
            val panel = PhoneHidPanel(context, runtime) {}
            assertTrue(panel.children.filterIsInstance<Button>().any { it.text.toString().startsWith("Lock/Wake:") &&
                it.text.toString().endsWith("Long press (400 ms)") })
            assertEquals(savedLock, runtime.controller.bindings.binding(PhoneHidAction.LOCK))
            assertFalse(press(service, b, 1000)); assertFalse(press(service, b, 1900, 1000, true))
            assertTrue(press(service, a, 2000)); assertTrue(press(service, a, 2020, 2000, true))
            assertTrue(press(service, a, 2100)); assertTrue(wakes.isEmpty())
            runtime.selectAndroidProfile(profile(b)); pump(runtime)
            assertTrue(press(service, a, 2900, 2100, true)); assertTrue(wakes.isEmpty())
            runtime.selectAndroidProfile(profile(a)); pump(runtime)
            assertTrue(press(service, a, 3000)); sessions.invalidateInput(false)
            assertTrue(press(service, a, 3900, 3000, true)); assertTrue(wakes.isEmpty())
            assertTrue(press(service, a, 3910))
            assertTrue(press(service, null, 4720, 3910, true, id = a.id)); assertTrue(wakes.isEmpty())
            val main = field(runtime, "main") as Handler
            assertTrue(press(service, a, 4900, 4800)); assertTrue(wakes.isEmpty())
            sessions.snapshot.publish(SnapshotWord.NONE) // The original DOWN already owns its UNKNOWN observation.
            main.advance(5199)
            assertTrue(wakes.isEmpty())
            main.advance(5200)
            assertEquals(listOf(PhoneHidDisposition.UNKNOWN), wakes)
            assertTrue(press(service, a, 5600, 4800, true))
            assertTrue(press(service, a, 5610, 4800, true)); assertEquals(1, wakes.size)
            sessions.stateChanged(); pump(runtime)
            assertEquals(listOf(PhoneHidDisposition.UNKNOWN, PhoneHidDisposition.NONE), wakes)
            assertEquals(sessions.wakeRequests.first().first.authority.copy(handle = sessions.handle),
                sessions.wakeRequests.last().second)
            assertTrue(calls.isEmpty())
            sessions.snapshot.publish(SnapshotWord.PROJECTED)
            assertTrue(press(service, a, 6000)); assertTrue(press(service, a, 6800, 6000, true))
            press(service, a, 4800); press(service, a, 6900, 4800, true) // Old receipt after the next fresh press.
            assertEquals(listOf("capture", "submit"), calls.map { it.first })
            val wire = PhoneHidEdge.from(calls.last().third!!.bytes())
            assertEquals(PhoneHidGesture.LONG, wire.candidates().getValue(PhoneHidAction.LOCK))
            assertEquals(legacy, preferences.getString("bindings", null))
            assertEquals(storedProfiles, preferences.getString("profiles", null))
        } finally { close(runtime, service) }
    }

    @Test fun attachmentCanReconcileItsOwnUnknownSetupWithoutAKeyWake() {
        Shizuku.binder = Backend()
        val runtime = PhoneHidRuntime.get(context(mapOf(PhoneHidAction.TAP to binding(a)), snapshotMode = null))
        val service = PhoneHidKeyService()
        try {
            service.onServiceConnected(); pump(runtime)
            ContextServices.inputManager.install(a)
            service.onInputDeviceAdded(a.id)
            assertEquals(listOf(PhoneHidDisposition.UNKNOWN), wakes)
            assertTrue(press(service, a, 1000)); assertTrue(press(service, a, 1020, 1000, true))
            assertEquals(listOf(PhoneHidDisposition.UNKNOWN), wakes)
            sessions.snapshot.publish(SnapshotWord.NONE)
            sessions.stateChanged(); pump(runtime)
            assertEquals(listOf(PhoneHidDisposition.UNKNOWN, PhoneHidDisposition.NONE), wakes)
            assertTrue(calls.isEmpty())
        } finally { close(runtime, service) }
    }

    @Test fun queuedPinnedLockCannotWakeReplacementSessionOrActivation() {
        for (replacement in listOf("context and activation", "activation only", "session route only")) {
            val backend = Backend(); Shizuku.binder = backend
            val runtime = PhoneHidRuntime.get(context(mapOf(PhoneHidAction.LOCK to nativeBinding())))
            val service = PhoneHidKeyService()
            val release = CountDownLatch(1)
            try {
                service.onServiceConnected(); pump(runtime)
                runtime.pin.refresh(); pump(runtime); runtime.pin.select("N"); runtime.pin.pinSelected()
                PhoneHidPinService().onCreate(); pump(runtime)
                assertTrue(runtime.pin.state.intercepted)
                assertEquals(PhoneHidDisposition.USABLE, runtime.controller.activation.capture().disposition)
                sessions.wakeRequests.clear(); sessions.wakeRoutes.clear()
                val old = sessions.bootstrap.modeOwner.captureOriginal()
                assertTrue(old.context.available); assertFalse(old.discarded)
                val entered = CountDownLatch(1)
                val lane = executor(runtime.pin, "lane")
                lane.execute { entered.countDown(); check(release.await(4, TimeUnit.SECONDS)) }
                assertTrue(entered.await(2, TimeUnit.SECONDS))
                backend.listener.onInput(backend.input(1000))
                backend.listener.onInput(backend.input(1020, 1000, true))
                if (replacement == "session route only") {
                    // This time both events have reached the main queue before the original route retires.
                    release.countDown()
                    lane.submit {}.get(2, TimeUnit.SECONDS)
                }
                if (replacement == "context and activation") {
                    sessions.snapshot.close()
                    sessions.context = ProjectionContext("replacement-attempt", "replacement-session")
                    sessions.openSnapshot(SnapshotWord.NONE)
                } else sessions.snapshot.publish(SnapshotWord.NONE)
                if (replacement != "activation only") sessions.bootstrap.modeOwner.replace(sessions.context)
                if (replacement != "session route only") sessions.handle = ActivationHandle("replacement-H2")
                assertEquals(replacement != "activation only", old.discarded)
                sessions.invalidateInput(false)
                sessions.stateChanged()
                // Install the successor snapshot while either the pin lane or its main queue holds the original events.
                MainQueue.drain()
                executor(runtime, "writer").submit {}.get(2, TimeUnit.SECONDS)
                MainQueue.drain()
                assertEquals(PhoneHidDisposition.NONE, runtime.controller.activation.capture().disposition)
                release.countDown(); pump(runtime)
                assertTrue("Queued original gesture woke the successor after $replacement replacement", wakes.isEmpty())
                assertTrue(calls.isEmpty())
                backend.listener.onInput(backend.input(2000))
                backend.listener.onInput(backend.input(2020, 2000, true))
                pump(runtime)
                assertEquals(listOf(PhoneHidDisposition.NONE), wakes)
                assertEquals(sessions.handle, sessions.wakeRequests.single().first.authority.handle)
                assertEquals(sessions.context, sessions.wakeRoutes.single()?.context)
            } finally { release.countDown(); close(runtime, service) }
        }
    }

    @Test fun pinnedLongLockWakesWhileHeldAndConsumesItsTailAfterProjectionReturns() {
        val backend = Backend(); Shizuku.binder = backend
        val key = nativeBinding()
        val runtime = PhoneHidRuntime.get(context(mapOf(PhoneHidAction.BACK to key,
            PhoneHidAction.LOCK to key.copy(gesture = PhoneHidGesture.LONG))))
        val service = PhoneHidKeyService()
        try {
            service.onServiceConnected(); pump(runtime)
            runtime.pin.refresh(); pump(runtime); runtime.pin.select("N"); runtime.pin.pinSelected()
            PhoneHidPinService().onCreate(); pump(runtime)
            assertTrue(runtime.pin.state.intercepted)
            sessions.wakeRequests.clear()
            sessions.snapshot.publish(SnapshotWord.NONE)
            val main = field(runtime, "main") as Handler
            backend.listener.onInput(backend.input(1100, 1000)); pump(runtime)
            main.advance(1399)
            assertTrue(wakes.isEmpty())
            main.advance(1400)
            assertEquals(listOf(PhoneHidDisposition.NONE), wakes)
            sessions.snapshot.publish(SnapshotWord.PROJECTED)
            backend.listener.onInput(backend.input(1450, 1000, repeat = 1))
            backend.listener.onInput(backend.input(1500, 1000, true)); pump(runtime)
            assertEquals(1, wakes.size)
            assertTrue(calls.isEmpty())
            backend.listener.onInput(backend.input(1600))
            backend.listener.onInput(backend.input(1620, 1600, true)); pump(runtime)
            assertEquals(listOf("capture", "submit"), calls.map { it.first })
            assertEquals(1, wakes.size)
        } finally { close(runtime, service) }
    }

    @Test fun delayedPinnedShortLockKeepsItsOwnActivationAcrossSharedKeyReplacement() {
        val backend = Backend(); Shizuku.binder = backend
        val lock = nativeBinding()
        val runtime = PhoneHidRuntime.get(context(mapOf(PhoneHidAction.LOCK to lock,
            PhoneHidAction.BACK to lock.copy(gesture = PhoneHidGesture.clicks(2)))))
        val service = PhoneHidKeyService()
        try {
            service.onServiceConnected(); pump(runtime)
            runtime.pin.refresh(); pump(runtime); runtime.pin.select("N"); runtime.pin.pinSelected()
            PhoneHidPinService().onCreate(); pump(runtime)
            assertTrue(runtime.pin.state.intercepted)
            sessions.wakeRequests.clear()
            sessions.snapshot.publish(SnapshotWord.NONE)
            fun click(at: Long) {
                backend.listener.onInput(backend.input(at))
                backend.listener.onInput(backend.input(at + 20, at, true))
                pump(runtime)
            }
            val main = field(runtime, "main") as Handler
            click(1000)
            assertTrue(wakes.isEmpty())
            val oldTimer = main.pending.single { !it.canceled && it.deadline == 1520L }.task
            sessions.handle = ActivationHandle("replacement-H2")
            // Setup observes H2 while old input retirement is still queued elsewhere.
            sessions.stateChanged(); pump(runtime)
            click(1200)
            main.advance(1520); oldTimer.run()
            assertTrue(wakes.isEmpty())
            main.advance(1720)
            assertEquals(listOf(PhoneHidDisposition.NONE), wakes)
            assertEquals(sessions.handle, sessions.wakeRequests.single().first.authority.handle)
            assertTrue(calls.isEmpty())
        } finally { close(runtime, service) }
    }

    @Test fun originallyIdlePinnedSourceCanWakeOnlyWithItsSavedLock() {
        val backend = Backend(); Shizuku.binder = backend
        val lock = nativeBinding()
        val context = context(mapOf(PhoneHidAction.LOCK to lock,
            PhoneHidAction.TAP to lock.copy(button = lock.button.copy(keyCode = 32))))
        val runtime = PhoneHidRuntime.get(context); val service = PhoneHidKeyService()
        try {
            service.onServiceConnected(); pump(runtime)
            runtime.pin.refresh(); pump(runtime); runtime.pin.select("N"); runtime.pin.pinSelected()
            PhoneHidPinService().onCreate(); pump(runtime)
            assertTrue(runtime.pin.state.intercepted)
            sessions.wakeRequests.clear()
            sessions.handle = null
            sessions.context = ProjectionContext("", "")
            sessions.bootstrap.modeOwner.replace(null)
            sessions.invalidateInput(false)
            fun click(at: Long, key: Int) {
                backend.listener.onInput(backend.input(at, key = key))
                backend.listener.onInput(backend.input(at + 20, at, true, key = key))
                pump(runtime)
            }
            click(1000, 32); click(1100, 33)
            assertTrue(wakes.isEmpty()); assertNull(sessions.handle)
            click(1200, 31)
            assertEquals(listOf(PhoneHidDisposition.UNKNOWN), wakes)
            assertNull(sessions.wakeRequests.single().first.authority.handle)
            assertNotNull(sessions.handle)
            assertTrue(calls.isEmpty())
        } finally { close(runtime, service) }
    }

    @Test fun pinnedBinderInputsRequireCompletedSavedDoubleAndRejectOtherGenerations() {
        val backend = Backend(); Shizuku.binder = backend
        val button = nativeBinding()
        val context = context(mapOf(PhoneHidAction.LOCK to button.copy(gesture = PhoneHidGesture.clicks(2)),
            PhoneHidAction.MODE to button))
        val runtime = PhoneHidRuntime.get(context); val service = PhoneHidKeyService()
        try {
            service.onServiceConnected(); pump(runtime)
            runtime.pin.refresh(); pump(runtime); runtime.pin.select("N"); runtime.pin.pinSelected()
            PhoneHidPinService().onCreate(); pump(runtime)
            assertTrue(runtime.pin.state.intercepted)
            assertEquals(PhoneHidDisposition.USABLE, runtime.controller.activation.capture().disposition)
            assertNull(field(runtime, "pendingSetup"))
            sessions.wakeRequests.clear() // Initial attachment owns its own activation, before the key cases.
            val main = field(runtime, "main") as Handler
            sessions.snapshot.publish(SnapshotWord.NONE)
            fun send(at: Long, down: Long = at, up: Boolean = false, epoch: Long = backend.generation, key: Int = 31) {
                backend.listener.onInput(backend.input(at, down, up, epoch, key)); pump(runtime)
            }
            send(1000, key = 32); send(1020, 1000, true, key = 32)
            send(1100); send(1900, 1100, true)
            send(2000); send(2020, 2000, true)
            main.advance(2520)
            assertTrue(wakes.isEmpty())
            send(2600, epoch = backend.generation - 1); send(2620, 2600, true, backend.generation - 1)
            assertFalse(press(service, a, 2650))
            send(2700); send(2720, 2700, true)
            send(2800); assertTrue(wakes.isEmpty())
            send(2820, 2800, true); assertEquals(listOf(PhoneHidDisposition.NONE), wakes)
            send(2821, 2800, true); send(2822, 2800, true)
            assertEquals(1, wakes.size); assertTrue(calls.isEmpty())
            sessions.snapshot.publish(SnapshotWord.PROJECTED)
            send(2900); send(2920, 2900, true)
            assertEquals(listOf("capture", "submit"), calls.map { it.first })
            assertEquals(PhoneHidGesture.clicks(2), calls.last().third!!.candidates().getValue(PhoneHidAction.LOCK))
        } finally { close(runtime, service) }
    }

    @Test fun sharedSavedAndroidCandidatesSurviveRealRuntimeKeyServiceAndTypedCodec() {
        Shizuku.binder = Backend()
        val expected = mapOf(PhoneHidAction.BACK to PhoneHidGesture.clicks(3),
            PhoneHidAction.HOME to PhoneHidGesture.clicks(2), PhoneHidAction.MODE to PhoneHidGesture.SINGLE)
        val context = context(expected.mapValues { binding(a, it.value) })
        val legacy = context.getSharedPreferences("phone_hid_bindings", 0).getString("bindings", null)
        val runtime = PhoneHidRuntime.get(context); val service = PhoneHidKeyService()
        try {
            service.onServiceConnected(); pump(runtime)
            assertTrue(runtime.androidControlsActive)
            assertTrue(press(service, a, 1000)); assertTrue(press(service, a, 1020, 1000, true))
            assertEquals(listOf("capture", "submit"), calls.map { it.first })
            val down = calls.first().third!!; val up = calls.last().third!!
            assertEquals(expected, down.candidates()); assertEquals(expected, up.candidates())
            assertEquals(down, PhoneHidEdge.from(down.bytes()))
            assertEquals(up, PhoneHidEdge.from(up.bytes())); assertTrue(down.samePress(up))
            assertTrue(down.bytes().size > PhoneHidEdge.PAYLOAD_SIZE)
            assertEquals(expected, runtime.controller.bindings.assignments(binding(a).button).mapValues { it.value.gesture })
            val panel = PhoneHidPanel(context, runtime) {}
            val rows = panel.children.filterIsInstance<Button>().map { it.text.toString() }
            assertTrue(rows.any { it.startsWith("Back:") && it.endsWith("3 clicks") })
            assertTrue(rows.any { it.startsWith("Home:") && it.endsWith("2 clicks") })
            assertTrue(rows.any { it.startsWith("Mode:") && it.contains("Hold for 400 ms") })
            panel.open()
            panel.children.filterIsInstance<Button>().single { it.text.toString().startsWith("Mode:") }.performClick()
            panel.refresh()
            assertTrue(panel.children.filterIsInstance<TextView>().any { it.text.toString().contains("Tap once briefly to assign Mode") })
            panel.close()
            assertEquals(legacy, context.getSharedPreferences("phone_hid_bindings", 0).getString("bindings", null))
        } finally { close(runtime, service) }
    }

    @Test fun soleMigratedAndroidProfileWorksThroughRealRuntimeAndKeyServiceWithoutKeyAutoSelection() {
        Shizuku.binder = Backend()
        val context = context(mapOf(PhoneHidAction.TAP to binding(a)))
        val legacy = context.getSharedPreferences("phone_hid_bindings", 0).getString("bindings", null)
        val runtime = PhoneHidRuntime.get(context); val service = PhoneHidKeyService()
        try {
            service.onServiceConnected()
            assertFalse(press(service, a, 100)) // Native intent is still loading; no fallback admission yet.
            pump(runtime)
            assertTrue(runtime.androidControlsActive); assertEquals(profile(a), runtime.controller.profileKey)
            assertTrue(press(service, a, 1000)); val route = calls.single().second
            assertFalse(press(service, b, 1005)); assertEquals(profile(a), runtime.controller.profileKey)
            assertFalse(press(service, a.copy(vendorId = 99), 1006))
            assertTrue(press(service, a, 1020, 1000, true))
            assertEquals(listOf("capture", "submit"), calls.map { it.first })
            assertSame(route, calls.last().second)
            assertEquals(binding(a), runtime.controller.bindings.binding(PhoneHidAction.TAP))
            val panel = PhoneHidPanel(context, runtime) {}
            assertTrue(panel.children.filterIsInstance<TextView>().any { it.text.toString().contains("Android key fallback") })
            assertEquals(legacy, context.getSharedPreferences("phone_hid_bindings", 0).getString("bindings", null))
            assertEquals("preserved pairing", context.getSharedPreferences("pairing", 0).getString("identity", null))
        } finally { close(runtime, service) }
    }

    @Test fun mixedLegacyIdentitiesRequireExplicitSelectorAndPersistOneExactChoiceOnRestart() {
        Shizuku.binder = Backend()
        val context = context(mapOf(PhoneHidAction.TAP to binding(a), PhoneHidAction.BACK to binding(b, PhoneHidGesture.clicks(2))))
        var runtime = PhoneHidRuntime.get(context); var service = PhoneHidKeyService()
        try {
            service.onServiceConnected(); pump(runtime)
            assertNull(runtime.androidProfileKey)
            assertFalse(press(service, a, 1000)); assertFalse(press(service, b, 1000)); assertTrue(calls.isEmpty())
            val panel = PhoneHidPanel(context, runtime) {}
            val selector = panel.children.filterIsInstance<Spinner>().last()
            assertEquals(0, selector.selectedItemPosition)
            val position = runtime.androidProfiles.indexOfFirst { it.first == profile(b) } + 1
            selector.onItemSelectedListener!!.onItemSelected(selector, null, position, position.toLong())
            pump(runtime)
            assertEquals(profile(b), runtime.androidProfileKey); assertEquals(profile(b), runtime.controller.profileKey)
            assertFalse(press(service, a, 2000)); assertTrue(press(service, b, 2000))
            assertEquals(PhoneHidAction.BACK, calls.single().third!!.action)
            assertEquals(PhoneHidGesture.clicks(2), calls.single().third!!.gesture)
            assertTrue(press(service, b, 2020, 2000, true))
            assertEquals(profile(b), context.getSharedPreferences("phone_hid_bindings", 0).getString("android_profile", null))
        } finally { close(runtime, service) }
        sessions.openSnapshot(SnapshotWord.PROJECTED)
        runtime = PhoneHidRuntime.get(context); service = PhoneHidKeyService(); calls.clear()
        try {
            service.onServiceConnected(); pump(runtime)
            assertEquals(profile(b), runtime.androidProfileKey)
            assertFalse(press(service, a, 3000)); assertTrue(press(service, b.copy(id = 99), 3000))
            assertEquals(profile(b), runtime.controller.profileKey)
        } finally { close(runtime, service) }
    }

    @Test fun nativePinAndReleasePreemptThenRestoreSameFallbackAndRetireOriginalTerminals() {
        val backend = Backend(); Shizuku.binder = backend
        val context = context(mapOf(PhoneHidAction.TAP to binding(a), PhoneHidAction.SCROLL_DOWN to nativeBinding()))
        val runtime = PhoneHidRuntime.get(context); val service = PhoneHidKeyService()
        try {
            service.onServiceConnected(); pump(runtime)
            assertTrue(press(service, a, 1000)); val original = calls.single().second
            runtime.pin.refresh(); pump(runtime); runtime.pin.select("N")
            assertEquals(profile(a), runtime.controller.profileKey) // Native inventory/preview never replaces fallback intent.
            runtime.pin.pinSelected()
            assertFalse(runtime.androidControlsActive)
            assertTrue(calls.any { it.first == "cancel" && it.second === original })
            assertTrue(press(service, a, 1010, 1000, true)) // Already consumed DOWN keeps its original UP while pinning.
            assertFalse(press(service, a, 1100))
            val owner = PhoneHidPinService(); owner.onCreate(); pump(runtime)
            assertTrue(runtime.pin.state.intercepted)
            assertEquals(PhoneHidPinRuntime.profileForPin("N"), runtime.controller.profileKey)
            val generation = backend.generation; val listener = backend.listener
            listener.onInput(backend.input(2000)); pump(runtime)
            assertEquals(PhoneHidAction.SCROLL_DOWN, calls.last().third!!.action)
            runtime.pin.unpin(); assertFalse(runtime.androidControlsActive); pump(runtime)
            assertTrue(runtime.androidControlsActive); assertEquals(profile(a), runtime.controller.profileKey)
            val count = calls.size
            listener.onInput(backend.input(2020, 2000, true, generation)); pump(runtime)
            assertEquals(count, calls.size)
            assertTrue(press(service, a.copy(id = 77), 3000))
            assertEquals(PhoneHidAction.TAP, calls.last().third!!.action)
        } finally { close(runtime, service) }
    }

    @Test fun serviceDisconnectIdentityLossAndReconnectKeepOriginalRoutesAndOneStableProfile() {
        Shizuku.binder = Backend()
        val runtime = PhoneHidRuntime.get(context(mapOf(PhoneHidAction.TAP to binding(a))))
        val oldService = PhoneHidKeyService(); var service = oldService
        try {
            oldService.onServiceConnected(); pump(runtime)
            assertTrue(press(oldService, a, 1000)); val first = calls.single().second
            oldService.onUnbind(null); pump(runtime)
            assertFalse(runtime.androidControlsActive)
            assertTrue(calls.any { it.first == "cancel" && it.second === first })
            service = PhoneHidKeyService(); service.onServiceConnected(); pump(runtime)
            val reattached = a.copy(id = 88)
            assertTrue(press(service, reattached, 2000)); val second = calls.last().second
            val count = calls.size
            assertTrue(press(service, null, 2020, 1000, true, a.id)); assertEquals(count, calls.size)
            assertNotSame(first, second)
            service.onInputDeviceChanged(reattached.id)
            assertTrue(calls.any { it.first == "cancel" && it.second === second })
            assertTrue(press(service, null, 2030, 2000, true, reattached.id))
            assertFalse(press(service, reattached.copy(descriptor = "different recorded identity"), 3000))
            assertEquals(profile(a), runtime.androidProfileKey)
            assertTrue(press(service, reattached, 4000))
        } finally { close(runtime, service) }
    }

    @Test fun failedSelectionRetainsPreviousIntentAndResetOnlyAffectsActualSelectedFallback() {
        for (throws in listOf(false, true)) {
            Shizuku.binder = Backend()
            val context = context(mapOf(PhoneHidAction.TAP to binding(a), PhoneHidAction.BACK to binding(b)))
            val runtime = PhoneHidRuntime.get(context); val service = PhoneHidKeyService()
            try {
                service.onServiceConnected(); pump(runtime)
                runtime.selectAndroidProfile(profile(a)); pump(runtime)
                val preferences = context.getSharedPreferences("phone_hid_bindings", 0)
                val legacy = preferences.getString("bindings", null)
                preferences.writable = false; preferences.throwing = throws
                runtime.selectAndroidProfile(profile(b)); pump(runtime)
                assertEquals(profile(a), runtime.androidProfileKey)
                assertEquals(profile(a), preferences.getString("android_profile", null)); assertNotNull(runtime.profileError)
                assertFalse(press(service, b, 1000))
                preferences.writable = true; preferences.throwing = false
                preferences.commitOutcomes.addAll(listOf(true, false))
                runtime.selectAndroidProfile(profile(b)); runtime.selectAndroidProfile(profile(a)); pump(runtime)
                assertEquals(profile(b), runtime.androidProfileKey) // Retain last successful ordered write, even if the next choice fails.
                assertEquals(profile(b), preferences.getString("android_profile", null))
                runtime.selectAndroidProfile(profile(b)); pump(runtime)
                val panel = PhoneHidPanel(context, runtime) {}
                val reset = panel.children.filterIsInstance<Button>().single { it.text == "Reset selected profile" }
                assertTrue(reset.isEnabled); reset.performClick(); pump(runtime)
                assertNull(runtime.controller.bindings.binding(PhoneHidAction.BACK))
                runtime.selectAndroidProfile(profile(a)); pump(runtime)
                assertEquals(binding(a), runtime.controller.bindings.binding(PhoneHidAction.TAP))
                assertEquals(legacy, preferences.getString("bindings", null))
            } finally { close(runtime, service) }
        }
    }

    @Test fun oldLearningTimerAndAdmittedSaveStayWithOriginalProfileAcrossActualCallerSwitch() {
        val backend = Backend(); Shizuku.binder = backend
        val runtime = PhoneHidRuntime.get(context(mapOf(PhoneHidAction.TAP to binding(a), PhoneHidAction.BACK to binding(b))))
        val service = PhoneHidKeyService()
        val main = field(runtime, "main") as Handler
        try {
            service.onServiceConnected(); pump(runtime); runtime.selectAndroidProfile(profile(a)); pump(runtime)
            runtime.controller.openPage(); runtime.controller.select(PhoneHidAction.MODE)
            press(service, a, 1000); press(service, a, 1010, 1000, true)
            val oldTimers = main.pending.toList()
            runtime.selectAndroidProfile(profile(b)); pump(runtime)
            SystemClock.now = 1600
            oldTimers.forEach { it.task.run() }; pump(runtime)
            assertNull(runtime.controller.bindings.binding(PhoneHidAction.MODE))
            runtime.controller.select(PhoneHidAction.MODE)
            val gate = CountDownLatch(1); val entered = CountDownLatch(1)
            executor(runtime, "writer").submit { entered.countDown(); assertTrue(gate.await(2, TimeUnit.SECONDS)) }
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            press(service, b, 2000); press(service, b, 2010, 2000, true)
            main.advance(2510) // Completed original B learning save is queued.
            runtime.pin.refresh()
            executor(runtime.pin, "lane").submit {}.get(2, TimeUnit.SECONDS); MainQueue.drain()
            runtime.pin.select("N"); runtime.pin.pinSelected()
            assertEquals(PhoneHidPinRuntime.profileForPin("N"), runtime.controller.profileKey)
            gate.countDown(); pump(runtime)
            runtime.pin.unpin(); pump(runtime)
            assertEquals(profile(b), runtime.controller.profileKey)
            assertEquals(binding(b).copy(keyLabel = "HOST_KEYCODE_30"), runtime.controller.bindings.binding(PhoneHidAction.MODE))
            runtime.selectAndroidProfile(profile(a)); pump(runtime)
            assertNull(runtime.controller.bindings.binding(PhoneHidAction.MODE))
            assertEquals(binding(a), runtime.controller.bindings.binding(PhoneHidAction.TAP))
        } finally { close(runtime, service) }
    }

    @Test fun selectionReadFailureReportsWithoutReplacingLegacyOrInventingAnotherProfile() {
        Shizuku.binder = Backend()
        val context = context(mapOf(PhoneHidAction.TAP to binding(a)))
        val preferences = context.getSharedPreferences("phone_hid_bindings", 0)
        val legacy = preferences.getString("bindings", null)
        preferences.readFailureKey = "android_profile"
        val runtime = PhoneHidRuntime.get(context); val service = PhoneHidKeyService()
        try {
            service.onServiceConnected(); pump(runtime)
            assertNull(runtime.androidProfileKey); assertNotNull(runtime.profileError)
            assertFalse(press(service, a, 1000)); assertTrue(calls.isEmpty())
            assertEquals(legacy, preferences.getString("bindings", null))
            preferences.readFailureKey = null
            runtime.selectAndroidProfile(profile(a)); pump(runtime)
            assertNull(runtime.profileError); assertTrue(press(service, a, 2000))
        } finally { close(runtime, service) }
    }

    private class Backend : IHidCapture {
        var generation = 0L; var active = false
        lateinit var listener: IHidCaptureListener
        override fun attach(listener: IHidCaptureListener) { this.listener = listener }
        override fun state() = JSONObject().put("generation", generation).put("deviceKey", if (active) "N" else null)
            .put("intercepted", active).put("phase", if (active) "ACTIVE" else "IDLE").put("collectionCount", 1).toString()
        override fun inventory() = JSONObject().put("devices", JSONArray().put(JSONObject().put("key", "N")
            .put("name", "Native N").put("vendorId", 90).put("productId", 91).put("collections", 1).put("hasKeys", true))).toString()
        override fun pin(key: String): String { assertEquals("N", key); generation++; active = true; return state() }
        override fun unpin(): String { generation++; active = false; return state() }
        fun input(at: Long, down: Long = at, up: Boolean = false, epoch: Long = generation, key: Int = 31,
                  repeat: Int = 0) = JSONObject()
            .put("deviceKey", "N").put("generation", epoch).put("sourceId", 22).put("collectionKey", "keys")
            .put("vendorId", 90).put("productId", 91).put("code", key).put("label", "Key $key").put("deviceName", "Native N")
            .put("phase", if (up) "UP" else "DOWN").put("downTimeMs", down).put("eventTimeMs", at)
            .put("repeatCount", repeat).put("pressId", down).toString()
    }
}
