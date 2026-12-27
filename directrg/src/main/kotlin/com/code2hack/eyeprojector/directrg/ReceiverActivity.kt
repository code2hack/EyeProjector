package com.code2hack.eyeprojector.directrg

import android.app.ActivityManager
import android.app.Activity
import android.Manifest
import android.content.pm.PackageManager
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.ComponentName
import android.content.ServiceConnection
import android.os.IBinder
import android.graphics.Color
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import android.view.GestureDetector
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.code2hack.eyeprojector.protocol.ReceiverUsabilityMode
import com.code2hack.eyeprojector.protocol.Touch
import com.code2hack.eyeprojector.protocol.ReceiverControlSource
import com.code2hack.eyeprojector.protocol.CoordinateModeResult
import com.code2hack.eyeprojector.protocol.CoordinateAnchorState
import com.code2hack.eyeprojector.protocol.AnchorInteractionMode
import com.code2hack.eyeprojector.protocol.HeadPointerState
import com.code2hack.eyeprojector.protocol.ReceiverInputKind
import com.code2hack.eyeprojector.protocol.Fit
import com.code2hack.eyeprojector.protocol.Geometry
import com.code2hack.eyeprojector.protocol.Navigation
import com.code2hack.eyeprojector.protocol.Scroll
import com.code2hack.eyeprojector.protocol.Tap
import com.code2hack.eyeprojector.protocol.PairingPanel
import com.code2hack.eyeprojector.protocol.BluetoothWakeButton
import com.code2hack.eyeprojector.protocol.PeerRole
import com.code2hack.eyeprojector.protocol.ActivationGoal
import com.code2hack.eyeprojector.protocol.ReceiverDemand
import com.code2hack.eyeprojector.protocol.ReceiverIncarnation
import java.io.File
import java.util.UUID
import com.code2hack.eyeprojector.directrg.localcamera.forwarding.ReceiverCameraPermissionRequest
import org.json.JSONObject

class ReceiverActivity : Activity(), SurfaceHolder.Callback {
    /** Optional instrumentation observer; never owns, consumes or retains the input events. */
    internal interface NativeInputObserver {
        fun key(activityId: Int, event: KeyEvent, receiptUptimeMs: Long, receiptElapsedNs: Long)
        fun motion(activityId: Int, entry: String, event: MotionEvent, receiptUptimeMs: Long, receiptElapsedNs: Long)
        fun stage(activityId: Int, stage: String, action: PadGestureRecognizer.Action?, deadlineUptimeMs: Long?,
                  outcome: String?, local: Boolean?, generation: Long, receiptUptimeMs: Long, receiptElapsedNs: Long)
    }
    companion object {
        @Volatile internal var nativeInputObserver: NativeInputObserver? = null
    }
    private inline fun observeNativeInput(read: (NativeInputObserver) -> Unit) {
        val observer = nativeInputObserver ?: return
        try { read(observer) } catch (_: Throwable) { /* Diagnostics cannot change input handling. */ }
    }
    private fun nativeInputStage(stage: String, action: PadGestureRecognizer.Action? = null,
                                 due: Long? = null, outcome: String? = null, local: Boolean? = null) {
        observeNativeInput { it.stage(System.identityHashCode(this), stage, action, due, outcome, local,
            inputGeneration, SystemClock.uptimeMillis(), SystemClock.elapsedRealtimeNanos()) }
    }
    private lateinit var root: FrameLayout
    private lateinit var screen: ProjectorSurface
    private lateinit var pointer: PointerOverlay
    private lateinit var connectionView: FrameLayout
    private lateinit var connectionScroll: ScrollView
    private lateinit var pairingPanel: PairingPanel
    private lateinit var bluetoothWake: BluetoothWakeButton
    private lateinit var connectButton: Button
    private val presentation = SessionPresentation()
    private var owner: ReceiverSessionOwner? = null
    private var bound = false
    private var serviceBinder: ReceiverSessionService.LocalBinder? = null
    // One opaque identity per actual Activity instance; request codes never reconstruct it.
    private val cameraPermissionHost = Any()
    private val cameraPermissionRequests = mutableMapOf<Int,
        Pair<ReceiverSessionService.LocalBinder, ReceiverCameraPermissionRequest>>()
    private lateinit var launchScope: ReceiverLaunchScope
    private var visibleActivation: String? = null
    private var bindingValid = true
    private var registeredActivation: String? = null
    private var connectRequested = false
    private var disconnectBeforeBinding = false
    private var connectBeforeBinding = false
    private var pendingForget: (() -> Unit)? = null
    private var pendingExit: Pair<ReceiverLaunchScope, String?>? = null
    private var appliedDemand: ReceiverDemand? = null
    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, binder: IBinder) {
            val local = binder as ReceiverSessionService.LocalBinder
            serviceBinder = local; owner = local.owner
            pendingExit?.let { original ->
                val done = pendingForget; pendingForget = null
                owner?.disconnect(complete = done, scope = original.first, activationId = original.second)
                return
            }
            if (!bindingValid) return
            bluetoothWake.bind(local.bluetoothWake.radio)
            val requestedWake = intent.getStringExtra(ReceiverWake.ACTIVATION)
            if (requestedWake != null && !validWake(local, intent)) {
                bindingValid = false; finish(); return
            }
            val native = local.owner.nativeInputs(shellPadContact) ?: return
            functionInput = native.first; shellPadContact = native.second
            if (usable()) functionInput.start()
            registerTask(launchScope, visibleActivation)
            val forget = pendingForget; pendingForget = null
            if (forget != null) owner?.disconnect(complete = forget, scope = launchScope, activationId = visibleActivation)
            else if (disconnectBeforeBinding) owner?.disconnect(scope = launchScope, activationId = visibleActivation)
            else if (launchScope.trigger.isNotEmpty()) owner?.launch(launchScope)
            val canceledBeforeBinding = forget != null || disconnectBeforeBinding
            disconnectBeforeBinding = false; connectBeforeBinding = false
            if (resumed && !canceledBeforeBinding) { attachCameraPermissionHost(); attachPresentation() }
            // A recreated view needs its first attachment even when goal selection was restored.
            if (!canceledBeforeBinding && requestedWake != null) ReceiverWake.readIntent(intent)?.let(::applyReceiverDemand)
        }
        override fun onServiceDisconnected(name: ComponentName) {
            bluetoothWake.bind(null)
            serviceBinder?.detachCameraPermissionHost(cameraPermissionHost)
            owner = null; serviceBinder = null
            showSnapshot(ReceiverSessionOwner.Snapshot(null, null, null, false, "DISCONNECTED", null))
        }
    }
    private val sessionView = object : ReceiverSessionOwner.View {
        override fun openWirelessDebugging(): Boolean {
            if (!usable() || isFinishing) return false
            // Android Settings opens the Wireless debugging subpage for this tile's preferences.
            val settings = "com.android.settings"
            val tile = ComponentName(settings, "$settings.development.qstile.DevelopmentTiles\$WirelessDebugging")
            startActivity(Intent(android.service.quicksettings.TileService.ACTION_QS_TILE_PREFERENCES)
                .setPackage(settings).putExtra(Intent.EXTRA_COMPONENT_NAME, tile)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            return true
        }
        override fun state(snapshot: ReceiverSessionOwner.Snapshot) { if (resumed) showSnapshot(snapshot) }
        override fun input(source: ProjectionSession, event: com.code2hack.eyeprojector.protocol.ReceiverInput) {
            if (session === source && usable()) completedInput.accept(event)
        }
        override fun mode(source: ProjectionSession,result: CoordinateModeResult) {
            if (session === source) {
                pointer.coordinateState(result.state,currentGeometry,projectedInput())
                result.failure?.let { Toast.makeText(this@ReceiverActivity,it,Toast.LENGTH_SHORT).show() }
                updateEdgeScroll();publishHeadPointer()
            }
        }
    }
    private fun attachPresentation() {
        if (!bindingValid || !resumed || !hasWindowFocus()) return
        owner?.attach(sessionView, screen.holder.surface.takeIf { it.isValid })
        owner?.presentation(sessionView, usable(), localInputVisible())
    }
    private fun attachCameraPermissionHost() {
        val originalBinder = serviceBinder ?: return
        if (!resumed || !bindingValid) return
        originalBinder.attachCameraPermissionHost(cameraPermissionHost) { originalRequest ->
            runOnUiThread {
                if (serviceBinder !== originalBinder || !resumed ||
                    originalRequest.hostIdentity !== cameraPermissionHost ||
                    !originalBinder.isCameraPermissionRequestCurrent(originalRequest)) return@runOnUiThread
                cameraPermissionRequests[originalRequest.requestCode] = originalBinder to originalRequest
                try { requestPermissions(arrayOf(Manifest.permission.CAMERA), originalRequest.requestCode) }
                catch (error: Throwable) {
                    cameraPermissionRequests.remove(originalRequest.requestCode)
                    originalBinder.cameraPermissionRequestFailed(originalRequest, error)
                }
            }
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (bluetoothWake.permissionResult(requestCode)) return
        val captured = cameraPermissionRequests.remove(requestCode) ?: return
        val index = permissions.indexOf(Manifest.permission.CAMERA)
        val granted = index >= 0 && index < grantResults.size && grantResults[index] == PackageManager.PERMISSION_GRANTED
        captured.first.cameraPermissionResult(captured.second, granted)
    }
    private fun validWake(local: ReceiverSessionService.LocalBinder, delivered: Intent): Boolean {
        val d = local.feature.directive ?: return false
        return bindingValid && pendingExit == null && local.feature.permits(d) &&
            ReceiverWake.readIntent(delivered) == local.feature.demand()
    }
    private fun applyReceiverDemand(demand: ReceiverDemand) {
        val source = owner ?: return
        if (!bindingValid || pendingExit != null || source.currentDemand() != demand || appliedDemand == demand) return
        appliedDemand = demand // Before any callback-producing UI work; repeated intents cannot reset the redraw.
        serviceBinder?.requestWindowWake(demand, ::setTurnScreenOn)
        if (demand.goal == ActivationGoal.PROJECTED && presentation.panelVisible) {
            // Fence hidden projected output before cancellation/layout can publish another UI fact.
            source.presentation(sessionView, false, false)
            source.attachSurface(sessionView, null)
            if (!bindingValid || pendingExit != null || owner !== source || source.currentDemand() != demand) return
            presentation.requestProjected()
            connectionView.visibility = View.GONE
            cancelInput(); resize()
            if (resumed && source.currentDemand() == demand) attachPresentation()
        } else if (demand.goal == ActivationGoal.PROJECTED && source.snapshot().state == "STREAMING") {
            // Already current projected pixels can satisfy a new demand without a fresh encoded frame.
            source.presentation(sessionView, usable(), false)
        } else if (resumed && source.currentDemand() == demand) attachPresentation()
    }
    private fun registerTask(scope: ReceiverLaunchScope, activation: String?) {
        if (scope.taskId != taskId) return // Retain unknown old association; never reconstruct it from numeric reuse.
        val task = getSystemService(ActivityManager::class.java).appTasks.firstOrNull {
            runCatching { it.taskInfo?.taskId == taskId }.getOrDefault(false)
        }
        serviceBinder?.register(scope, activation, task)
    }
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        val local = serviceBinder ?: return
        if (!validWake(local, intent)) return
        setIntent(intent) // This is delivery state, not an attempt to rewrite the framework task root.
        ReceiverWake.readIntent(intent)?.let(::applyReceiverDemand)
    }
    override fun onSaveInstanceState(outState: Bundle) {
        outState.putString("activationScope", launchScope.id); outState.putString("activationTrigger", launchScope.trigger)
        outState.putBoolean("activationIssued", launchScope.issued)
        outState.putInt("activationTask", launchScope.taskId); outState.putString("visibleActivation", visibleActivation)
        outState.putBoolean("panelVisible", presentation.panelVisible); outState.putBoolean("hadLive", presentation.live)
        appliedDemand?.let { d ->
            outState.putString("appliedH", d.activationId); outState.putString("appliedA", d.ownerEpoch)
            outState.putLong("appliedWake", d.wakeRevision); outState.putString("appliedGoal", d.goal.name)
            outState.putString("appliedInc", d.incarnation.id); outState.putLong("appliedIncSequence", d.incarnation.sequence)
        }
        super.onSaveInstanceState(outState)
    }
    private val localButtons = mutableListOf<Button>()
    private lateinit var status: TextView
    private var connectionStatus = ""
    private lateinit var settings: LocalInputSettings
    private lateinit var gestures: PadGestureRecognizer
    private lateinit var localInput: LocalPointerDispatcher
    private lateinit var longTouch: NativePadLongTouch
    private lateinit var heldInput: HeldPointerDispatcher
    private lateinit var padContact: NativePadContact
    private lateinit var shellPadContact: NativePadShellContact
    private lateinit var mainControls: LinearLayout
    private lateinit var heldOwner: HeldInputOwner
    private lateinit var classifiedPadLongPress: ClassifiedPadLongPress
    private lateinit var completedInput: CompletedReceiverInput
    private lateinit var functionInput: NativeFunctionInput
    private lateinit var nativeSwipeInput: NativeSwipeNavigationInput
    private var nativeActionsSubmitted = 0L
    private var nativeActionsRejected = 0L
    private var longClassifications = 0L
    private var tapDelaySamples = 0L
    private var tapDelayTotalMs = 0L
    private var tapDelayMaxMs = 0L
    private val edgeMotion = EdgeScrollMotion()
    private var session: ProjectionSession? = null
    private var currentGeometry: Geometry? = null
    private var streaming = false
    private var resumed = false
    private var edgeScheduled = false
    private var padUps = 0L
    private var inputGeneration = 0L
    private var layoutRotation: Int? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val restored = savedInstanceState?.getString("activationScope")
        launchScope = ReceiverLaunchScope(restored ?: UUID.randomUUID().toString(),
            savedInstanceState?.getString("activationTrigger") ?: if (intent.hasExtra(ReceiverWake.ACTIVATION)) "" else UUID.randomUUID().toString(),
            if (restored != null) savedInstanceState.getInt("activationTask") else taskId)
        if (restored != null && savedInstanceState.getBoolean("activationIssued", true)) launchScope.markIssued()
        visibleActivation = savedInstanceState?.getString("visibleActivation")
        if (savedInstanceState != null) {
            presentation.restoreSelection(savedInstanceState.getBoolean("panelVisible", true), savedInstanceState.getBoolean("hadLive", false))
            val h = savedInstanceState.getString("appliedH")
            val a = savedInstanceState.getString("appliedA")
            val i = savedInstanceState.getString("appliedInc")
            val goal = ActivationGoal.entries.firstOrNull { it.name == savedInstanceState.getString("appliedGoal") }
            if (h != null && a != null && i != null && goal != null) appliedDemand = ReceiverDemand(h,a,
                savedInstanceState.getLong("appliedWake"), ReceiverIncarnation(i,savedInstanceState.getLong("appliedIncSequence")),goal)
        }
        val preferences = getSharedPreferences("projector-input", MODE_PRIVATE)
        settings = LocalInputSettings({ preferences.getString(it, null) }, { k, v -> preferences.edit().putString(k, v).commit() })
        root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        localInput = LocalPointerDispatcher(root) { complete -> admitLocalControl(ReceiverControlSource.LOCAL_UI, complete) }
        screen = ProjectorSurface(this,
            { x, y -> remoteTap(x + screen.left, y + screen.top) },
            { x, y, pixels -> remoteScroll(x + screen.left, y + screen.top, pixels) },
        ).apply {
            // Video stays below the Activity window so the local panel and cursor cover it.
            setZOrderOnTop(false)
            setZOrderMediaOverlay(false)
            contentDescription = "Projected Phone application and Phone keyboard"
            holder.addCallback(this@ReceiverActivity)
        }
        root.addView(screen, FrameLayout.LayoutParams(-1, -1, Gravity.CENTER))
        status = TextView(this).apply { setTextColor(Color.WHITE); textSize = 18f; gravity = Gravity.CENTER }
        connectButton = Button(this).apply {
            text = getString(R.string.connect)
            setOnClickListener { localControl(ReceiverControlSource.LOCAL_UI) {
                if (session != null || connectRequested) disconnect() else connect()
            } }
        }
        localButtons.add(connectButton)
        bluetoothWake = BluetoothWakeButton(this, phone = false).apply { visibility = View.GONE }
        localButtons.add(bluetoothWake)
        pairingPanel = PairingPanel(this, PeerRole.GLASSES, { paired ->
            connectButton.visibility = if (paired) View.VISIBLE else View.GONE
            bluetoothWake.visibility = if (paired) View.VISIBLE else View.GONE
        }, { complete ->
            if (!cancelInput()) return@PairingPanel
            val source = owner
            if (source == null) pendingForget = complete else source.disconnect(complete = complete, scope = launchScope, activationId = visibleActivation)
        }, ReceiverPairingOwner.get(this).pairing, { action -> localControl(ReceiverControlSource.LOCAL_UI, action) })
        pairingPanel.addView(connectButton, 2)
        pairingPanel.addView(bluetoothWake, 3)
        localButtons.add(pairingPanel.forgetButton)
        val settingsPanel = LocalInputSettingsPanel(this, settings, changed = {
            pointer.sensitivity(settings.pointerXGain, settings.pointerYGain)
            pointer.reverseHeadMotion(settings.reverseHeadMotion)
            edgeMotion.enabled = settings.headScrollEnabled
            updateEdgeScroll()
            showStatus(connectionStatus)
        }, userAction = { action -> localControl(ReceiverControlSource.LOCAL_UI, action) })
        localButtons.addAll(settingsPanel.buttons)
        edgeMotion.enabled = settings.headScrollEnabled
        connectionScroll = ScrollView(this).apply {
            isFillViewport = true; setBackgroundColor(Color.BLACK)
            addView(LinearLayout(this@ReceiverActivity).apply {
                orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER; setBackgroundColor(Color.BLACK)
                mainControls = LinearLayout(this@ReceiverActivity).apply {
                    orientation = LinearLayout.VERTICAL
                    addView(pairingPanel); addView(status); addView(settingsPanel)
                }
                addView(mainControls)
            })
        }
        // A fixed opaque layer covers the entire viewport, independently of content scrolling/fading.
        // Keep the live SurfaceView and decoder intact beneath it for return to projection.
        connectionView = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
            addView(connectionScroll, FrameLayout.LayoutParams(-1, -1))
        }
        root.addView(connectionView, FrameLayout.LayoutParams(-1, -1))
        pointer = PointerOverlay(this).apply {
            sensitivity(settings.pointerXGain, settings.pointerYGain)
            reverseHeadMotion(settings.reverseHeadMotion)
            onPositionChanged = {
                if (!position.available) cancelPointerWork()
                else if (::heldInput.isInitialized) heldInput.move(SystemClock.uptimeMillis())
                updateEdgeScroll()
                publishHeadPointer()
            }
        }
        root.addView(pointer, FrameLayout.LayoutParams(-1, -1))
        gestures = PadGestureRecognizer(
            ViewConfiguration.getDoubleTapTimeout().toLong().coerceIn(100, 600),
            ViewConfiguration.getLongPressTimeout().toLong().coerceIn(200, 2000),
            ::dispatchPadAction,
            admit = { complete -> admitLocalControl(ReceiverControlSource.PAD, complete) },
            current = { inputGeneration to navigationContext() },
        )
        // Admission and position notifications already refresh the model; observing must not publish again.
        heldInput = HeldPointerDispatcher({ pointer.position }) {
            if (!usable()) null
            else if (localInputVisible()) classifiedPadLongPress.route { event ->
                if (event.phase == Touch.Phase.DOWN && ::completedInput.isInitialized) completedInput.cancel()
                localInput.touch(event)
            }
            else {
                val source = session
                val size = currentGeometry
                if (source == null || size == null || !projectedInput()) null
                else classifiedPadLongPress.route { event ->
                    val fit = Fit.inside(root.width, root.height, size)
                    val point = event.position
                    val target = if (event.phase == Touch.Phase.DOWN) fit.touch(point.x, point.y, size)
                        else fit.touch(point.x.coerceIn(fit.left.toFloat(), (fit.left + fit.width - 1).toFloat()),
                            point.y.coerceIn(fit.top.toFloat(), (fit.top + fit.height - 1).toFloat()), size)
                    target != null && source.touch(Touch(event.phase, event.contactId, target), event.timeMs)
                }
            }
        }
        heldOwner = HeldInputOwner(heldInput)
        classifiedPadLongPress = ClassifiedPadLongPress(heldOwner, SystemClock::uptimeMillis,
            // The Phone's measured timeout is 500 ms; leave time for its long-press callback.
            maxOf(500L, ViewConfiguration.getLongPressTimeout().toLong()) + 100L,
            { deadline, action ->
                val task = Runnable { action(); updateEdgeScroll() }
                root.postDelayed(task, (deadline - SystemClock.uptimeMillis()).coerceAtLeast(0))
                val cancel: () -> Unit = { root.removeCallbacks(task) }
                cancel
            })
        completedInput = CompletedReceiverInput(SystemClock::uptimeMillis, { inputGeneration },
            { usable() && localInputVisible() },
            { heldOwner.cancel(SystemClock.uptimeMillis()) }, localInput::touch, localInput::scroll, localInput::cancel,
            ::completedNavigation)
        shellPadContact = NativePadShellContact(heldOwner,
            { if (usable() && !padContact.holding) Triple(inputGeneration, session,
                Pair(currentGeometry, localInputVisible())) else null },
            { pointer.inputSnapshot() },
            {
                // The raw long-key source omits short taps: retire this ambiguity without
                // enabling the recognizer's global continuous-contact report mode.
                gestures.cancel(SystemClock.uptimeMillis())
                schedulePadConfirmation()
                classifiedPadLongPress.cancel()
                completedInput.cancel()
            }, ::updateEdgeScroll, { complete -> admitLocalControl(ReceiverControlSource.PAD, complete) },
            functionSourceAvailable = { source -> functionInput.rawSourceAvailable(source) },
            functionSourceLost = { source -> functionInput.rawSourceLost(source) },
            functionEdge = { source, id, down, at, original -> functionInput.rawEdge(source, id, down, at, original) },
            functionCapture = { functionInput.captureRawOriginal() })
        padContact = NativePadContact(this, { pointer.inputPosition() }, { event ->
            if (usable()) gestures.accept(event, SystemClock.uptimeMillis()) else cancelInput()
            schedulePadConfirmation()
        }, { cancelInputOperation(cancelFunction = false, reason = "native-pad-source"); Unit })
        longTouch = NativePadLongTouch(this) { at ->
            observeNativeInput { it.stage(System.identityHashCode(this), "ai_callback", null, at, null, null,
                inputGeneration, SystemClock.uptimeMillis(), SystemClock.elapsedRealtimeNanos()) }
            if (usable()) gestures.classifyLongPress(at) else gestures.cancel(at)
            schedulePadConfirmation()
        }
        functionInput = NativeFunctionInput(this,{ session },{ captured ->
            (captured as ProjectionSession).takeIf { session === it }?.cycleMode()
        })
        nativeSwipeInput = NativeSwipeNavigationInput(this) { action ->
            if (usable()) dispatchNavigation(action, ReceiverControlSource.NATIVE_SWIPE)
        }
        root.addOnLayoutChangeListener { _, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom ->
            val rotation = display?.rotation ?: 0
            if (right - left != oldRight - oldLeft || bottom - top != oldBottom - oldTop || layoutRotation != rotation) {
                layoutRotation = rotation
                resize()
            }
        }
        setContentView(root)
        showStatus(getString(R.string.disconnected))
        val service = Intent(this, ReceiverSessionService::class.java)
        startForegroundService(service)
        bound = bindService(service, serviceConnection, BIND_AUTO_CREATE)
        root.post {
            window.insetsController?.apply {
                hide(WindowInsets.Type.systemBars())
                systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            }
            resize()
        }
    }

    private fun showStatus(value: String) {
        connectionStatus = value
        status.text = listOfNotNull(value, settings.error).joinToString("\n")
    }

    private fun remoteBack(original: NavigationContext, canceledRevision: Long?) {
        if (!currentNavigation(original, canceledRevision) || !projectedInput()) return
        original.source?.navigate(Navigation.BACK)
    }

    private fun resize(): Long? {
        if (root.width <= 0 || root.height <= 0) return null
        val canceled = cancelInputOperation(cancelFunction = false, reason = "resize") ?: return null
        val retirement = canceled.second
        val geometry = currentGeometry
        val fit = geometry?.let { Fit.inside(root.width, root.height, it) }
        if (fit != null) {
            File(filesDir, "display.json").writeText(JSONObject().put("drawableWidth", root.width).put("drawableHeight", root.height)
                .put("rotation", display?.rotation).put("videoWidth", geometry.width).put("videoHeight", geometry.height)
                .put("fitLeft", fit.left).put("fitTop", fit.top).put("fitWidth", fit.width).put("fitHeight", fit.height).toString())
            if (retirement.superseded()) return null
            val old = screen.layoutParams
            if (old.width != fit.width || old.height != fit.height) screen.layoutParams = FrameLayout.LayoutParams(fit.width, fit.height, Gravity.CENTER)
        }
        if (retirement.superseded()) return null
        updatePointerBounds()
        if (!retirement.superseded()) publishHeadPointer()
        return canceled.first.takeUnless { retirement.superseded() }
    }

    private fun updatePointerBounds() {
        pointer.coordinateState(owner?.coordinateMode?.state ?: CoordinateAnchorState(),currentGeometry,projectedInput())
        val fit = currentGeometry?.let { Fit.inside(root.width, root.height, it) }
        if (fit != null && projectedInput()) {
            pointer.bounds(fit.left.toFloat(), fit.top.toFloat(), (fit.left + fit.width).toFloat(), (fit.top + fit.height).toFloat(), display?.rotation ?: 0)
        } else pointer.bounds(0f, 0f, root.width.toFloat(), root.height.toFloat(), display?.rotation ?: 0)
    }

    /** Passive snapshot: inputPosition() publishes too, so never call it from this producer. */
    private fun publishHeadPointer() {
        owner?.presentation(sessionView, usable(), localInputVisible())
        val source = session ?: return
        if (::pointer.isInitialized) pointer.coordinateState(owner?.coordinateMode?.state ?: CoordinateAnchorState(),currentGeometry,projectedInput())
        if (!::pointer.isInitialized || root.width <= 0 || root.height <= 0) return
        val position = pointer.position
        val size = currentGeometry
        val fit = size?.let { Fit.inside(root.width, root.height, it) }
        val projected = !localInputVisible()
        val available = usable() && position.available && (!projected || projectedInput())
        val point = HeadPointerState(inputGeneration, 0, available, projected,
            position.x, position.y, fit, size)
        source.headPointer(point, pointer.expiresAtNs)
    }

    /** Tracking loss retires captured ordinary pointer work.
     * In particular it must not publish a new global input revision before Phone Hold feedback. */
    private fun cancelPointerWork() {
        if (!::gestures.isInitialized || !::heldOwner.isInitialized) return
        val oldConfirm = confirmTap
        confirmTap = newConfirmTap()
        nativePadMotionInput.retire()
        padControlInput.retire()
        val cleanup = preparePadCleanup(SystemClock.uptimeMillis(), includeShell = true)
        val pad = gestures.prepareCancel(SystemClock.uptimeMillis())
        val detector = screen.prepareCancel()
        InputRetirement.finishAll(listOf<() -> Unit>({ root.removeCallbacks(oldConfirm); Unit }, cleanup.finishOriginal,
            pad.finishOriginal, detector.finishOriginal))
    }

    /** Presentation follows the current original input context, never a saved/contact toggle. */
    private fun usable() = resumed && hasWindowFocus()
    private fun localInputVisible() = connectionView.visibility == View.VISIBLE
    private fun projectedInput() = streaming && presentation.projectedInput

    internal fun dispatchNavigation(action: ContextualNavigationAction, source: ReceiverControlSource = ReceiverControlSource.LOCAL_UI) {
        localControl(source) {
            when (action) {
                ContextualNavigationAction.BACK -> contextualBackAdmitted()
                ContextualNavigationAction.HOME -> contextualHomeAdmitted()
                ContextualNavigationAction.LOCK -> sleepGlassesAdmitted()
            }
        }
    }

    private fun localControl(source: ReceiverControlSource, action: () -> Unit) {
        admitLocalControl(source) { normal -> if (normal) action() }
    }

    private fun admitLocalControl(source: ReceiverControlSource,complete: (Boolean) -> Unit) {
        complete(usable())
    }

    private fun completedNavigation(kind: ReceiverInputKind) {
        when (kind) {
            ReceiverInputKind.PANEL -> showControlPanel()
            ReceiverInputKind.BACK -> dispatchNavigation(ContextualNavigationAction.BACK)
            ReceiverInputKind.HOME -> dispatchNavigation(ContextualNavigationAction.HOME)
            ReceiverInputKind.LOCK -> dispatchNavigation(ContextualNavigationAction.LOCK)
            ReceiverInputKind.EXIT -> exitToLauncher()
            else -> Unit
        }
    }

    internal val projectionContext: Boolean get() = session != null && !presentation.panelVisible
    internal fun showControlPanel() {
        localControl(ReceiverControlSource.LOCAL_UI) { showControlPanelAdmitted() }
    }

    private fun showControlPanelAdmitted() {
        val retirement = cancelInputOperation()?.second ?: return
        presentation.showPanel()
        if (retirement.superseded()) return
        mainControls.visibility = View.VISIBLE
        if (retirement.superseded()) return
        connectionView.visibility = View.VISIBLE
        if (retirement.superseded()) return
        connectionScroll.scrollTo(0, 0)
        if (!retirement.superseded()) resize()
    }
    private data class NavigationContext(
        val source: ProjectionSession?, val sourceOwner: ReceiverSessionOwner?, val geometry: Geometry?,
        val panel: Boolean, val streaming: Boolean,
        val width: Int, val height: Int,
    ) {}

    private fun navigationContext() = NavigationContext(session, owner, currentGeometry,
        presentation.panelVisible, streaming, root.width, root.height)

    /** Own retirement may advance the revision while retaining the original navigation context. */
    private fun currentNavigation(original: NavigationContext, canceledRevision: Long?): Boolean {
        return canceledRevision != null && usable() && inputGeneration == canceledRevision &&
            session === original.source && owner === original.sourceOwner &&
            (owner == null || owner?.inputRevision == canceledRevision) && currentGeometry == original.geometry &&
            presentation.panelVisible == original.panel &&
            streaming == original.streaming && root.width == original.width && root.height == original.height
    }

    internal fun contextualHome() {
        localControl(ReceiverControlSource.LOCAL_UI) { contextualHomeAdmitted() }
    }

    private fun contextualHomeAdmitted() {
        if (!usable()) return
        if (projectionContext && !projectedInput()) return
        val original = navigationContext()
        val canceledRevision = cancelInputRevision()
        if (!currentNavigation(original, canceledRevision)) return
        if (projectionContext) {
            if (!projectedInput()) return
            original.source?.navigate(Navigation.CONTEXTUAL_HOME)
        } else {
            val source = original.source ?: return
            presentation.requestProjected()
            connectionView.visibility = View.GONE
            // Resize retires queued input. Submit Home only after that retirement and publication.
            val projectedRevision = resize()
            if (currentNavigation(original.copy(panel = false), projectedRevision)) source.navigate(Navigation.HOME)
        }
    }
    private fun sleepGlasses() {
        localControl(ReceiverControlSource.LOCAL_UI) { sleepGlassesAdmitted() }
    }

    private fun sleepGlassesAdmitted() {
        if (!usable()) return
        if (!cancelInput()) return
        // The existing shell reader owns power injection; Activity pause retains the session.
        if (!shellPadContact.sleep()) Log.w("EyeProjectorPad", "Glasses sleep needs the local shell reader")
    }
    internal fun contextualBack() {
        localControl(ReceiverControlSource.LOCAL_UI) { contextualBackAdmitted() }
    }

    private fun contextualBackAdmitted() {
        val original = navigationContext()
        val canceledRevision = cancelInputRevision()
        if (!currentNavigation(original, canceledRevision)) return
        if (presentation.panelVisible) exitToLauncherAdmitted()
        else remoteBack(original, canceledRevision)
    }
    private fun finishProjection() {
        val activation = visibleActivation
        val scope = launchScope
        val originalOwner = owner
        val originalSession = session
        val originalEpoch = originalOwner?.snapshot()?.takeIf { it.session === originalSession }?.epoch
        cancelInputOperation() ?: return
        resumed = false; bindingValid = false
        cancelOriginalOnExit(scope, activation, originalOwner, originalSession, originalEpoch)
        if (owner === originalOwner && (session === originalSession || session == null)) finish()
    }
    internal fun exitToLauncher() {
        localControl(ReceiverControlSource.LOCAL_UI) { exitToLauncherAdmitted() }
    }

    private fun exitToLauncherAdmitted() {
        val activation = visibleActivation
        val scope = launchScope
        val originalOwner = owner
        val originalSession = session
        val originalEpoch = originalOwner?.snapshot()?.takeIf { it.session === originalSession }?.epoch
        cancelInputOperation() ?: return
        resumed = false
        bindingValid = false
        nativeSwipeInput.stop(); longTouch.stop(); padContact.stop(); pointer.stop()
        if (owner !== originalOwner || (session !== originalSession && session != null)) return
        cancelOriginalOnExit(scope, activation, originalOwner, originalSession, originalEpoch)
        if (owner !== originalOwner || (session !== originalSession && session != null)) return
        startActivity(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        finish()
    }

    private fun cancelOriginalOnExit(scope: ReceiverLaunchScope, activation: String?, originalOwner: ReceiverSessionOwner?,
        originalSession: ProjectionSession?, originalEpoch: String?) {
        pendingExit = scope to activation
        if (originalOwner != null) originalOwner.disconnect(scope = scope, activationId = activation,
            originalSession = originalSession, originalEpoch = originalEpoch)
        else {
            // Delivery survives unbinding/Activity destruction and carries only this original scope.
            startForegroundService(ReceiverSessionService.cancelIntent(this, scope, activation))
        }
    }

    @Deprecated("Android navigation delegates to the current projection/panel context")
    override fun onBackPressed() { contextualBack() }
    private fun projectedTarget(x: Float, y: Float): Tap? {
        if (!usable() || !projectedInput()) return null
        val size = currentGeometry ?: return null
        val fit = Fit.inside(root.width, root.height, size)
        if (pointer.projectedHome) {
            val center = pointer.position
            return if (center.available) fit.touch(center.x, center.y, size) else null
        }
        return fit.touch(x, y, size)
    }
    private fun remoteTap(x: Float, y: Float, eventTimeMs: Long = SystemClock.uptimeMillis()): Boolean {
        val target = projectedTarget(x, y) ?: return false
        return session?.tap(target, eventTimeMs) == true
    }
    private fun remoteScroll(x: Float, y: Float, pixels: Int, eventTimeMs: Long = SystemClock.uptimeMillis(), headMotion: Boolean = false): Boolean {
        if (pixels == 0 || headMotion && pointer.projectedHome) return false
        val target = projectedTarget(x, y) ?: return false
        return session?.scroll(Scroll(target, pixels), eventTimeMs, headMotion) == true
    }

    private var nativePadMotionAdmitted = false
    private val nativePadMotionInput by lazy {
        NativePadMotionInput({ event ->
            val previous = nativePadMotionAdmitted
            nativePadMotionAdmitted = true
            try { if (::padContact.isInitialized) padContact.accept(event) }
            finally { nativePadMotionAdmitted = previous }
        }, { complete -> admitLocalControl(ReceiverControlSource.PAD, complete) },
            { inputGeneration to navigationContext() })
    }

    private fun acceptNativePadMotion(event: MotionEvent): Boolean {
        return nativePadMotionInput.accept(event)
    }

    private val padControlInput by lazy {
        ReceiverContactInput<PadGestureRecognizer.Event>({ it.downTimeMs }, { Touch.Phase.valueOf(it.phase.name) },
            { complete -> admitLocalControl(ReceiverControlSource.PAD, complete) },
            { event -> dispatchPadActionAdmitted(PadGestureRecognizer.Action.Contact(event)) })
    }

    private fun dispatchPadAction(action: PadGestureRecognizer.Action) {
        if (action.original != null) {
            dispatchPadActionAdmitted(action)
            return
        }
        if (action is PadGestureRecognizer.Action.Contact) {
            if (nativePadMotionAdmitted && action.event.key == PadGestureRecognizer.Key.HELD_CONTACT) {
                dispatchPadActionAdmitted(action)
                return
            }
            if (!padControlInput.accept(action.event) && action.event.phase == PadGestureRecognizer.Phase.CANCEL)
                dispatchPadActionAdmitted(action) // A captured original output still owes its release.
        } else if (action is PadGestureRecognizer.Action.LongPress && (padContact.holding || shellPadContact.holding)) {
            // This is a classification tail of the raw contact already sent to the gate.
            nativeInputStage("dispatch_result", action, outcome = "sustained-contact")
        } else localControl(ReceiverControlSource.PAD) { dispatchPadActionAdmitted(action) }
    }

    private fun dispatchPadActionAdmitted(action: PadGestureRecognizer.Action) {
        nativeInputStage("dispatch_enter", action)
        when (action) {
            is PadGestureRecognizer.Action.LongPress -> {
                longClassifications++
                // Real sustained input already owns its DOWN and eventual physical release.
                if (padContact.holding || shellPadContact.holding) {
                    nativeInputStage("dispatch_result", action, outcome = "sustained-contact")
                    return
                }
                if (action.markerDownTimeMs == null || action.position?.available != true) {
                    nativeActionsRejected++
                    nativeInputStage("dispatch_result", action, outcome = "rejected-no-marker-target")
                    return
                }
            }
            is PadGestureRecognizer.Action.Contact -> {
                if (action.event.phase == PadGestureRecognizer.Phase.DOWN && usable()) {
                    val original = navigationContext()
                    val revision = inputGeneration
                    val cleanup = preparePadCleanup(action.timeMs, includeShell = true)
                    cleanup.finishOriginal()
                    if (cleanup.superseded() || inputGeneration != revision || navigationContext() != original) return
                }
                val accepted = if (action.event.phase == PadGestureRecognizer.Phase.CANCEL || usable())
                    heldOwner.acceptNative(action.event) else false
                if (accepted) nativeActionsSubmitted++ else nativeActionsRejected++
                nativeInputStage("dispatch_result", action, outcome = if (accepted) "submitted-to-held-owner" else "rejected")
                updateEdgeScroll(); return
            }
            is PadGestureRecognizer.Action.Back -> {
                contextualBack()
                nativeInputStage("dispatch_result", action, outcome = "delegated-contextual-back")
                return
            }
            else -> Unit
        }
        if (!usable()) {
            nativeActionsRejected++
            nativeInputStage("dispatch_result", action, outcome = "rejected-unusable")
            return
        }
        val admittedGeneration = inputGeneration
        val admittedSession = session
        val admittedGeometry = currentGeometry
        val admittedLocal = localInputVisible()
        // Detach every original before pointer publication or a target CANCEL can admit a successor.
        val cleanup = preparePadCleanup(action.timeMs)
        InputRetirement.finishAll(listOf({ pointer.inputPosition(); Unit }, cleanup.finishOriginal))
        if (cleanup.superseded() || inputGeneration != admittedGeneration || !usable() || session !== admittedSession ||
            currentGeometry != admittedGeometry || localInputVisible() != admittedLocal) {
            nativeInputStage("dispatch_result", action, outcome = "canceled-context-change", local = admittedLocal)
            return
        }
        val submitted = when (action) {
            is PadGestureRecognizer.Action.LongPress -> classifiedPadLongPress.start(action) {
                inputGeneration == admittedGeneration && usable() && session === admittedSession &&
                    currentGeometry == admittedGeometry &&
                    localInputVisible() == admittedLocal
            }
            is PadGestureRecognizer.Action.Tap -> {
                val delay = SystemClock.uptimeMillis() - action.downTimeMs
                tapDelaySamples++; tapDelayTotalMs += delay; tapDelayMaxMs = maxOf(tapDelayMaxMs, delay)
                if (tapDelaySamples <= 64) Log.d("EyeProjectorPad",
                    "tapDispatch ageMs=$delay fallbackMs=${action.timeMs - action.upTimeMs}")
                val point = action.position
                if (point?.available != true) false
                else if (localInputVisible()) localInput.tap(action)
                else remoteTap(point.x, point.y, action.downTimeMs + action.timeMs - action.upTimeMs)
            }
            is PadGestureRecognizer.Action.Scroll -> {
                val point = action.position
                if (point?.available != true) false
                else if (localInputVisible()) localInput.scroll(point, action.pixels)
                else remoteScroll(point.x, point.y, action.pixels, action.timeMs)
            }
            else -> false
        }
        if (submitted) nativeActionsSubmitted++ else {
            nativeActionsRejected++
            Log.w("EyeProjectorPad", "Native pointer action was not submitted")
        }
        nativeInputStage("dispatch_result", action, outcome = if (submitted) "submitted" else "rejected", local = admittedLocal)
        if (action is PadGestureRecognizer.Action.LongPress) updateEdgeScroll()
    }

    private fun preparePadCleanup(at: Long, includeShell: Boolean = false): InputRetirement {
        val local = localInput.captureCancellation()
        val held = heldOwner.captureCancellation(at, local.finishOriginal)
        val completed = if (::completedInput.isInitialized) completedInput.prepareCancel(local.finishOriginal) else null
        val classified = classifiedPadLongPress.prepareCancel()
        val shell = if (includeShell) shellPadContact.prepareCancel() else null
        val originals = listOfNotNull(held, local, completed, classified, shell)
        return InputRetirement({ InputRetirement.finishAll(originals.map { it.finishOriginal }) },
            { originals.any { it.superseded() } })
    }

    private fun updateEdgeScroll() {
        if (!usable() || !projectedInput() || pointer.projectedHome || pointer.anchorMode || (::heldInput.isInitialized && heldInput.holding) ||
            edgeMotion.direction(pointer.position, pointer.visibleBounds, pointer.expiresAtNs, SystemClock.elapsedRealtimeNanos()) == 0) {
            root.removeCallbacks(edgeTick); edgeScheduled = false; edgeMotion.stop()
            session?.cancelHeadScroll()
        } else if (!edgeScheduled) { edgeScheduled = true; root.post(edgeTick) }
    }
    private var edgeTick: Runnable = newEdgeTick()
    private fun newEdgeTick(): Runnable = object : Runnable {
        override fun run() {
            if (edgeTick !== this) return
            edgeScheduled = false
            val point = pointer.inputPosition()
            if (edgeTick !== this) return
            if (!usable() || !projectedInput() || pointer.projectedHome || pointer.anchorMode || (::heldInput.isInitialized && heldInput.holding)) { edgeMotion.stop(); return }
            val now = SystemClock.elapsedRealtimeNanos()
            val bounds = pointer.visibleBounds
            if (edgeMotion.direction(point, bounds, pointer.expiresAtNs, now) == 0) { edgeMotion.stop(); return }
            val pixels = edgeMotion.step(point, bounds, pointer.expiresAtNs, now, settings.scrollSpeed,
                reversed = settings.reverseHeadMotion)
            if (pixels != 0) remoteScroll(point.x, (bounds.top + bounds.bottom) / 2, pixels, headMotion = true)
            if (edgeTick !== this) return
            root.removeCallbacks(this)
            if (edgeTick !== this) return
            edgeScheduled = true
            root.postDelayed(this, 50)
        }
    }
    private var confirmTap: Runnable = newConfirmTap()
    private fun newConfirmTap(): Runnable = object : Runnable {
        override fun run() {
            if (confirmTap !== this) return
            if (usable()) gestures.confirm(SystemClock.uptimeMillis()) else gestures.cancel()
            if (confirmTap === this) schedulePadConfirmation()
        }
    }
    private fun schedulePadConfirmation() {
        root.removeCallbacks(confirmTap)
        val deadline = gestures.deadline
        nativeInputStage("deadline", due = deadline)
        deadline?.let { root.postDelayed(confirmTap, (it - SystemClock.uptimeMillis()).coerceAtLeast(0)) }
    }
    private fun cancelInput(): Boolean {
        return cancelInputRevision() != null
    }

    private fun cancelInputRevision(): Long? {
        return cancelInputOperation()?.first
    }

    /** Opening uses this body before its correlated OPEN, without publishing the new revision. */
    private fun cancelInputState(publish: Boolean = true, originalSession: ProjectionSession? = session,
                                 originalOwner: ReceiverSessionOwner? = owner): Long? {
        return cancelInputOperation(false, publish, originalSession, originalOwner)?.first
    }

    private fun cancelInputOperation(cancelFunction: Boolean = true, publish: Boolean = true,
        originalSession: ProjectionSession? = session, originalOwner: ReceiverSessionOwner? = owner,
        reason: String = "input"): Pair<Long, InputRetirement>? {
        val result = prepareInputCancellation(originalSession, originalOwner, cancelFunction, reason)
        val retirement = result.second
        retirement.finishOriginal()
        if (retirement.superseded()) return null
        if (retirement.superseded()) return null
        if (publish) publishHeadPointer()
        return result.takeUnless { retirement.superseded() }
    }

    /** All original metadata/obligations are secured before the first queue, scheduler or UI effect. */
    private fun prepareInputCancellation(originalSession: ProjectionSession?, originalOwner: ReceiverSessionOwner?,
                                         cancelFunction: Boolean, reason: String): Pair<Long, InputRetirement> {
        val at = SystemClock.uptimeMillis()
        val revision = originalOwner?.advanceInputRevision() ?: (inputGeneration + 1)
        inputGeneration = revision // Exactly once, before any callback can install a successor.
        nativePadMotionInput.retire()
        val motionAdmission = nativePadMotionInput.admission
        padControlInput.retire()
        val padAdmission = padControlInput.admission
        val receipts = mutableListOf<InputRetirement>()
        var preparationFailure: Throwable? = null
        fun acquire(prepare: () -> InputRetirement): InputRetirement? = try {
            prepare().also { receipts.add(it) }
        } catch (error: Throwable) {
            val first = preparationFailure
            if (first == null) preparationFailure = error else if (first !== error) first.addSuppressed(error)
            null
        }
        val oldRoot = root
        val oldConfirm = confirmTap
        val oldEdge = edgeTick
        val nextConfirm = newConfirmTap()
        val nextEdge = newEdgeTick()
        confirmTap = nextConfirm; edgeTick = nextEdge
        edgeScheduled = false; edgeMotion.stop()
        if (::padContact.isInitialized) padContact.clear() // Plain physical-source metadata only.

        // Shared output releases finish first; producer finishes below then encounter retired tokens.
        val local = if (::localInput.isInitialized) acquire { localInput.captureCancellation() } else null
        val held = if (::heldOwner.isInitialized) acquire {
            heldOwner.captureCancellation(at) { local?.finishOriginal?.invoke() }
        } else null
        // heldInput has no route/contact before the immediately following HeldInputOwner construction.
        // Projected cleanup belongs to the captured Session effect; local cleanup to its epoch receipt.
        val completed = if (::completedInput.isInitialized) acquire {
            completedInput.prepareCancel { local?.finishOriginal?.invoke() }
        } else null
        val detector = if (::screen.isInitialized) acquire { screen.prepareCancel() } else null
        val nativeFunction = if (cancelFunction && ::functionInput.isInitialized) acquire { functionInput.prepareCancel() } else null
        val classified = if (::classifiedPadLongPress.isInitialized) acquire { classifiedPadLongPress.prepareCancel() } else null
        val shell = if (::shellPadContact.isInitialized) acquire { shellPadContact.prepareCancel() } else null
        val pad = if (::gestures.isInitialized) acquire { gestures.prepareCancel(at) } else null

        val finish = listOf<() -> Unit>(
            { preparationFailure?.let { throw it } },
            // Effectful transport retirement occurs once, before later callbacks can queue new work.
            { originalSession?.cancelPendingInput(preserveMode=cancelFunction) },
            { oldRoot.removeCallbacks(oldConfirm) },
            { oldRoot.removeCallbacks(oldEdge) },
            { held?.finishOriginal?.invoke() },
            { local?.finishOriginal?.invoke() },
            { completed?.finishOriginal?.invoke() },
            { detector?.finishOriginal?.invoke() },
            { nativeFunction?.finishOriginal?.invoke() },
            { classified?.finishOriginal?.invoke() },
            { shell?.finishOriginal?.invoke() },
            { pad?.finishOriginal?.invoke() },
            { nativeInputStage("cancel") },
        )
        return revision to InputRetirement({ InputRetirement.finishAll(finish) }, {
            session !== originalSession || owner !== originalOwner || inputGeneration != revision ||
                originalOwner?.inputRevision?.let { it != revision } == true ||
                nativePadMotionInput.admission != motionAdmission || padControlInput.admission != padAdmission ||
                confirmTap !== nextConfirm || edgeTick !== nextEdge || receipts.any { it.superseded() }
        })
    }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        observeNativeInput { it.motion(System.identityHashCode(this), "touch_motion", event,
            SystemClock.uptimeMillis(), SystemClock.elapsedRealtimeNanos()) }
        return super.dispatchTouchEvent(event)
    }

    override fun dispatchGenericMotionEvent(event: MotionEvent): Boolean {
        observeNativeInput { it.motion(System.identityHashCode(this), "generic_motion", event,
            SystemClock.uptimeMillis(), SystemClock.elapsedRealtimeNanos()) }
        if (::padContact.isInitialized && acceptNativePadMotion(event)) return true
        return super.dispatchGenericMotionEvent(event)
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        observeNativeInput { it.key(System.identityHashCode(this), event,
            SystemClock.uptimeMillis(), SystemClock.elapsedRealtimeNanos()) }
        return dispatchNativeKeyEvent(event, event.device?.name)
    }

    private fun dispatchNativeKeyEvent(event: KeyEvent, deviceName: String?): Boolean {
        val padKey = nativePadKey(deviceName, event.source, event.keyCode)
        // Retired pad summaries must be consumed even after Disconnect. Only an
        // ordinary non-pad Back falls through to the disconnected Activity.
        if (event.keyCode == KeyEvent.KEYCODE_BACK && !streaming && padKey == null) return super.dispatchKeyEvent(event)
        val key = padKey
            ?: if (event.keyCode == KeyEvent.KEYCODE_BACK) PadGestureRecognizer.Key.BACK
            else return super.dispatchKeyEvent(event)
        if (!usable() || event.metaState != 0) { cancelInput(); return true }
        val phase = when {
            event.isCanceled || event.isLongPress -> PadGestureRecognizer.Phase.CANCEL
            event.action == KeyEvent.ACTION_DOWN -> PadGestureRecognizer.Phase.DOWN
            event.action == KeyEvent.ACTION_UP -> PadGestureRecognizer.Phase.UP
            else -> PadGestureRecognizer.Phase.CANCEL
        }
        if (event.action == KeyEvent.ACTION_UP && !event.isCanceled) {
            padUps++
            // Bounded, text-free input diagnostic: prove which native reports
            // actually reach this Activity, rather than assuming kernel delivery.
            if (padKey != null && padUps <= 64) Log.d("EyeProjectorPad", "key=${event.keyCode} up=${event.eventTime} down=${event.downTime}")
        }
        gestures.accept(PadGestureRecognizer.Event(key, phase, event.eventTime, event.downTime, event.repeatCount,
            if (phase == PadGestureRecognizer.Phase.DOWN) pointer.inputSnapshot() else null), SystemClock.uptimeMillis())
        schedulePadConfirmation()
        return true
    }

    /** Test-only holder: original references stay private and never resolve a successor at teardown. */
    internal interface FixtureTeardownTarget {
        val sessionStartedMonoNs: Long
        fun disconnect(onCompletion: () -> Unit)
        fun observe(): FixtureTeardownObservation
    }
    internal data class FixtureTeardownObservation(
        val readStartMonoNs: Long,
        val readEndMonoNs: Long,
        val originalSessionStartedMonoNs: Long,
        val ownerState: String,
        val ownerSessionPresent: Boolean,
        val ownerSessionMatchesOriginal: Boolean,
        val currentSessionStartedMonoNs: Long?,
        val currentActivationMatchesOriginal: Boolean?,
        val originalTriggerCaptured: Boolean,
        val originalActivationCaptured: Boolean,
        val originalTriggerCanceled: Boolean?,
        val originalTriggerAcknowledged: Boolean?,
        val originalActivationCancellationRecorded: Boolean?,
        val originalActivationPendingCancel: Boolean?,
    )

    /** Main-thread, fixture-local capture; absent/inconsistent provenance is diagnostic UNKNOWN. */
    internal fun captureFixtureTeardownTarget(expectedSessionStartedMonoNs: Long): FixtureTeardownTarget? {
        val capturedOwner = owner ?: return null
        val capturedBinder = serviceBinder ?: return null
        if (capturedBinder.owner !== capturedOwner || !::launchScope.isInitialized) return null
        val capturedSession = session ?: return null
        val memory = capturedOwner.snapshot()
        if (memory.session !== capturedSession || capturedSession.observationStartedMonoNs != expectedSessionStartedMonoNs) return null
        val capturedScope = launchScope.copy()
        val capturedActivation = visibleActivation
        val capturedFeature = capturedBinder.feature
        val trigger = capturedScope.trigger.takeIf { it.isNotEmpty() }
        val capturedTrigger = trigger?.let { capturedFeature.state.triggers[it] }
        if (trigger != null && capturedTrigger?.scope != capturedScope) return null
        val mappedActivation = capturedTrigger?.activation
        if (mappedActivation != null && capturedActivation != null && mappedActivation != capturedActivation) return null
        if (mappedActivation != null && memory.activationId != null && mappedActivation != memory.activationId) return null
        if (capturedActivation != null && memory.activationId != capturedActivation) return null
        if (trigger == null && capturedActivation == null) return null
        // An empty wake trigger is absence of T, not a trigger awaiting acknowledgment.
        // Pass null explicitly with captured H; never use the owner's currentScope default.
        val dispatchScope = capturedScope.takeIf { trigger != null }
        val capturedStart = capturedSession.observationStartedMonoNs
        return object : FixtureTeardownTarget {
            override val sessionStartedMonoNs = capturedStart
            override fun disconnect(onCompletion: () -> Unit) {
                capturedOwner.disconnect(notifyPeer = true, complete = {
                    try { onCompletion() } catch (_: Throwable) { /* Observation cannot break reconciliation. */ }
                }, scope = dispatchScope, activationId = capturedActivation,
                    originalSession = capturedSession, originalEpoch = memory.epoch)
            }
            override fun observe(): FixtureTeardownObservation {
                val begin = System.nanoTime()
                val current = capturedOwner.snapshot()
                val state = capturedFeature.state
                val originalTrigger = trigger?.let { state.triggers[it] }?.takeIf { it.scope == capturedScope }
                return FixtureTeardownObservation(begin, System.nanoTime(), capturedStart, current.state,
                    current.session != null, current.session === capturedSession,
                    current.session?.observationStartedMonoNs,
                    capturedActivation?.let { current.activationId == it },
                    trigger != null, capturedActivation != null, originalTrigger?.canceled, originalTrigger?.acknowledged,
                    capturedActivation?.let { it in state.canceled }, capturedActivation?.let { it in state.pendingCancel })
            }
        }
    }

    /** Main-thread diagnostic reads only; no pairing/config I/O or activation/presentation mutation. */
    internal fun startupDiagnosticSnapshot(): Map<String, Any?> {
        val memory = owner?.snapshot()
        val feature = serviceBinder?.feature
        val directive = feature?.directive
        val reported = feature?.presentation
        val screenReady = ::screen.isInitialized
        return mapOf(
            "bound" to bound, "binderAvailable" to (serviceBinder != null), "bindingValid" to bindingValid,
            "resumed" to resumed, "focused" to hasWindowFocus(), "finishing" to isFinishing, "destroyed" to isDestroyed,
            "screenInitialized" to screenReady, "surfaceValid" to if (screenReady) screen.holder.surface.isValid else null,
            "connectRequested" to connectRequested, "connectBeforeBinding" to connectBeforeBinding,
            "disconnectBeforeBinding" to disconnectBeforeBinding,
            "ownerState" to memory?.state, "ownerRequested" to memory?.requested,
            "sessionPresent" to memory?.let { it.session != null }, "peerPhase" to memory?.peer?.phase?.name,
            "peerDetail" to memory?.peer?.detail, "visibleActivation" to visibleActivation,
            "currentActivation" to memory?.activationId, "activationDesired" to directive?.desired,
            "activationGoal" to directive?.goal?.name, "reportedPresentationMode" to reported?.mode?.name,
            "reportedPresentationDetail" to reported?.detail, "panelSelected" to presentation.panelVisible,
            "presentationLive" to presentation.live, "pairedAvailable" to null,
            "pairedAvailabilityScope" to "UNEXPORTED_NO_MEMORY_GETTER")
    }

    internal fun inputSnapshot(): JSONObject = JSONObject()
        .put("sensor", pointer.sourceDescription).put("sourceRegistered", pointer.sourceRegistered)
        .put("acceptedSensorSamples", pointer.acceptedSamples).put("localCursorDraws", pointer.drawCount)
        .put("lastSensorReceiptNs", pointer.lastSampleReceiptNs).put("lastCursorDrawNs", pointer.lastDrawElapsedNs)
        .put("cursorX", pointer.position.x).put("cursorY", pointer.position.y).put("pointerAvailable", pointer.position.available)
        .put("hardwarePadUps", padUps).put("tapContinuationMs", gestures.doubleTapMs)
        .put("nativeMarkerReplayDelayMs", PadGestureRecognizer.CLASSIFICATION_MS)
        .put("nativeActionsSubmitted", nativeActionsSubmitted).put("nativeActionsRejected", nativeActionsRejected)
        .put("longClassifications", longClassifications)
        .put("heldInputAccepted", heldInput.accepted).put("heldInputRejected", heldInput.rejected)
        .put("heldInputCanceled", heldInput.canceled).put("holdingInput", heldInput.holding)
        .put("padMotionDowns", padContact.downs).put("padMotionReleases", padContact.releases)
        .put("padMotionCancels", padContact.cancels).put("padMotionDeviceLosses", padContact.deviceLosses)
        .put("padContinuousSource", if (padContact.downs > 0) "android-touchpad-edges-observed" else "not-observed")
        .put("physicalPadHoldReleaseDragPass", false)
        .put("nativeTapNormalizationSamples", tapDelaySamples).put("nativeTapNormalizationMaxMs", tapDelayMaxMs)
        .put("nativeTapNormalizationMeanMs", if (tapDelaySamples == 0L) 0.0 else tapDelayTotalMs.toDouble() / tapDelaySamples)
        .put("pointerXGain", settings.pointerXGain).put("pointerYGain", settings.pointerYGain)
        .put("headScrollEnabled", settings.headScrollEnabled).put("nominalScrollPixelsPerSecond", settings.scrollSpeed)
        .put("streaming", streaming).put("opticalOrErgonomicPass", false)

    private fun connect() {
        if (!pairingPanel.isPaired()) { showStatus("Pair with the Phone before connecting"); return }
        launchScope = ReceiverLaunchScope(UUID.randomUUID().toString(), UUID.randomUUID().toString(), taskId)
        val source = owner
        if (source == null) {
            connectBeforeBinding = true; disconnectBeforeBinding = false; connectRequested = true
            connectButton.text = getString(R.string.disconnect); showStatus(getString(R.string.connecting))
        } else {
            source.launch(launchScope); registerTask(launchScope, null)
        }
    }

    private fun showSnapshot(snapshot: ReceiverSessionOwner.Snapshot) {
        if (usable() && snapshot.activationId != null) {
            visibleActivation = snapshot.activationId
            serviceBinder?.feature?.delivered(launchScope, snapshot.activationId)
            if (registeredActivation != snapshot.activationId) {
                registerTask(ReceiverLaunchScope(UUID.randomUUID().toString(), "", taskId), snapshot.activationId)
                registeredActivation = snapshot.activationId
            }
        }
        val oldSession = session
        val oldGeometry = currentGeometry
        val wasStreaming = streaming
        if (oldSession !== snapshot.session || snapshot.state != "STREAMING")
            cancelInputOperation(cancelFunction = false, reason = "presentation")
        session = snapshot.session
        currentGeometry = snapshot.geometry
        connectRequested = snapshot.requested
        streaming = snapshot.state == "STREAMING"
        if (streaming) presentation.streaming()
        else if (session == null) presentation.disconnected()
        connectionView.visibility = if (presentation.panelVisible) View.VISIBLE else View.GONE
        connectButton.text = getString(if (session != null || connectRequested) R.string.disconnect else R.string.connect)
        showStatus(when (snapshot.state) {
            "STREAMING" -> getString(R.string.connected)
            "CONNECTING", "WAITING_FOR_VIDEO", "DISPLAY_DETACHED" -> getString(R.string.connecting)
            "PHONE_SETUP_REQUIRED" -> "Phone setup required: ${snapshot.peer?.detail}. Open EyeProjector on the Phone."
            "RETRYING_PEER" -> "Retrying paired Phone; check its setup and network"
            "CANCEL_PENDING" -> "Saving cancellation; projection is stopping"
            "ACTIVATION_STORAGE_PENDING" -> "Saving connection request; retrying"
            "PEER_UNAVAILABLE" -> "Paired Phone unavailable. Open EyeProjector on the Phone and check its setup and network."
            "DISCONNECTED", "STOPPED" -> getString(R.string.disconnected)
            else -> "Projection stopped: ${snapshot.state}"
        })
        if (oldSession !== session || oldGeometry != currentGeometry || wasStreaming != streaming) {
            pointer.stop(); if (resumed && hasWindowFocus()) pointer.start()
            resize()
        }
    }

    internal fun disconnect(notifyPeer: Boolean = true) {
        val source = owner
        val originalSession = session
        val originalEpoch = source?.snapshot()?.takeIf { it.session === originalSession }?.epoch
        val scope = launchScope
        val activation = visibleActivation
        cancelInput()
        connectBeforeBinding = false
        if (source == null) disconnectBeforeBinding = true
        else source.disconnect(notifyPeer, scope = scope, activationId = activation,
            originalSession = originalSession, originalEpoch = originalEpoch)
    }
    override fun onResume() {
        super.onResume(); resumed = true; pointer.start(); longTouch.start(); padContact.start()
        serviceBinder?.bluetoothWake?.refresh()
        if (hasWindowFocus()) { if (owner != null) functionInput.start(); nativeSwipeInput.start() }
        attachCameraPermissionHost()
        attachPresentation()
    }
    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (::root.isInitialized) {
            if (!hasFocus) { cancelInputOperation(cancelFunction = false, reason = "focus"); pointer.stop(); if (::longTouch.isInitialized) longTouch.stop(); if (::padContact.isInitialized) padContact.stop(); if (::nativeSwipeInput.isInitialized) nativeSwipeInput.stop() }
            else if (resumed) { pointer.start(); longTouch.start(); padContact.start(); if (owner != null) functionInput.start(); nativeSwipeInput.start(); attachPresentation() }
            owner?.presentation(sessionView, usable(), localInputVisible())
        }
    }
    override fun onPause() {
        serviceBinder?.releaseWindowWake(::setTurnScreenOn)
        resumed = false; cancelInputOperation(cancelFunction = false, reason = "pause")
        serviceBinder?.detachCameraPermissionHost(cameraPermissionHost)
        nativeSwipeInput.stop(); longTouch.stop(); padContact.stop(); pointer.stop()
        owner?.detach(sessionView)
        super.onPause()
    }
    override fun onDestroy() {
        val originalOwner = owner
        val originalSession = session
        val originalEpoch = originalOwner?.snapshot()?.takeIf { it.session === originalSession }?.epoch
        val scope = launchScope
        val activation = visibleActivation
        cancelInputOperation(cancelFunction = false, reason = "destroy")
        serviceBinder?.detachCameraPermissionHost(cameraPermissionHost)
        cameraPermissionRequests.clear()
        nativeSwipeInput.stop(); longTouch.stop(); padContact.stop()
        owner?.detach(sessionView)
        if (isFinishing && bindingValid) {
            // Original view/task scope only. A delayed destructor never resolves a newer singleton H.
            originalOwner?.disconnect(scope = scope, activationId = activation,
                originalSession = originalSession, originalEpoch = originalEpoch)
        }
        if (bound) { unbindService(serviceConnection); bound = false }
        owner = null; serviceBinder = null; pairingPanel.close(); super.onDestroy()
    }
    override fun surfaceCreated(holder: SurfaceHolder) { if (resumed) owner?.attachSurface(sessionView, holder.surface) }
    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) { resize() }
    override fun surfaceDestroyed(holder: SurfaceHolder) {
        streaming = false; cancelInputOperation(cancelFunction = false, reason = "surface")
        owner?.attachSurface(sessionView, null)
    }
}

/** Native clicks (including accessibility activation) and drags share the same mapped input path. */
@SuppressLint("ViewConstructor") // Created in code with callbacks; never inflated from XML.
private class ProjectorSurface(
    context: Context,
    private val tap: (Float, Float) -> Unit,
    private val scroll: (Float, Float, Int) -> Unit,
) : SurfaceView(context) {
    private var clickX: Float? = null
    private var clickY: Float? = null
    private var admission = 0L
    private var detectorGeneration = 0L
    private fun newDetector(generation: Long) = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent) = generation == detectorGeneration
        override fun onSingleTapUp(e: MotionEvent): Boolean {
            if (generation != detectorGeneration) return false
            clickX = e.x; clickY = e.y
            try { performClick() } finally { clickX = null; clickY = null }
            return true
        }
        override fun onScroll(e1: MotionEvent?, e2: MotionEvent, distanceX: Float, distanceY: Float): Boolean {
            if (generation != detectorGeneration) return false
            scroll(e2.x, e2.y, distanceY.toInt().coerceIn(-1200, 1200))
            return true
        }
    })
    private var gestures: GestureDetector? = newDetector(detectorGeneration)
    @SuppressLint("ClickableViewAccessibility") // The detector calls performClick only for confirmed short taps.
    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (event.action == MotionEvent.ACTION_DOWN) admission++
        val current = gestures ?: newDetector(detectorGeneration).also { gestures = it }
        return current.onTouchEvent(event)
    }
    fun prepareCancel(): InputRetirement {
        val old = gestures
        val replacementGeneration = ++detectorGeneration
        gestures = null // Retire old callbacks even if replacement allocation fails.
        var allocationFailure: Throwable? = null
        try { gestures = newDetector(replacementGeneration) } catch (error: Throwable) { allocationFailure = error }
        val baseline = admission
        return InputRetirement({ InputRetirement.finishAll(listOf(
            {
                if (old != null) {
                    val now = SystemClock.uptimeMillis()
                    val event = MotionEvent.obtain(now, now, MotionEvent.ACTION_CANCEL, 0f, 0f, 0)
                    try { old.onTouchEvent(event) } finally { event.recycle() }
                }
            },
            { allocationFailure?.let { throw it } },
        )) }, { detectorGeneration != replacementGeneration || admission != baseline })
    }
    fun cancelTouch() = prepareCancel().finishOriginal()
    override fun performClick(): Boolean {
        val original = detectorGeneration
        val originalAdmission = admission
        val x = clickX ?: width / 2f
        val y = clickY ?: height / 2f
        super.performClick()
        if (detectorGeneration == original && admission == originalAdmission) tap(x, y)
        return true
    }
}
