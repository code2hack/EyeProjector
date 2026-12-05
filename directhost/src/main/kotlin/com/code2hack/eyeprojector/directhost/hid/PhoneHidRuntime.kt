package com.code2hack.eyeprojector.directhost.hid

import android.accessibilityservice.AccessibilityServiceInfo
import android.annotation.SuppressLint
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.view.accessibility.AccessibilityManager
import com.code2hack.eyeprojector.directhost.PhoneSessionController
import com.code2hack.eyeprojector.directhost.activation.*
import com.code2hack.eyeprojector.directhost.activation.snapshot.*
import com.code2hack.eyeprojector.directhost.input.PhoneHidOriginal
import com.code2hack.eyeprojector.directhost.input.PhoneHidRoute
import com.code2hack.eyeprojector.protocol.PhoneHidEdge
import java.io.Closeable
import java.util.concurrent.Executors

/** App-scoped routing accepts Accessibility keys or the independent pinned raw owner. */
internal class PhoneHidRuntime private constructor(context: Context) {
    private val app = context.applicationContext
    private val main = Handler(Looper.getMainLooper())
    private val writer = Executors.newSingleThreadExecutor()
    private val observers = linkedSetOf<() -> Unit>()
    private var serviceEnabled = false
    private var accessibilityConnected = false
    private var nativeConnected = false
    private val sessions = PhoneSessionController.get(app)
    private val snapshot = PhoneHidSnapshotLease()
    private var settingUp = false
    private var reconcileQueued = false
    private var replaceSnapshot = false
    // An accepted attachment or completed Lock/Wake may await the native reader under its original H.
    // Ordinary input feedback and snapshot observations cannot create this obligation.
    private class PendingSetup(val authority: HidInputAuthority, val route: PhoneHidOriginal?)
    private var pendingSetup: PendingSetup? = null
    private val preferences = app.getSharedPreferences("phone_hid_bindings", Context.MODE_PRIVATE)
    private val profiles = PhoneHidProfiles(
        { preferences.getString("profiles", null) }, { preferences.getString("bindings", null) },
        { preferences.edit().putString("profiles", it).commit() }, PhoneHidPinRuntime::profileForDevice)
    val androidProfiles: List<Pair<String, String>> get() = profiles.androidProfiles()
    private var androidSelectionError: String? = null
    var androidProfileKey: String? = try {
        preferences.getString("android_profile", null)?.takeIf { saved -> androidProfiles.any { it.first == saved } }
            ?: androidProfiles.singleOrNull()?.first
    } catch (_: Exception) {
        androidSelectionError = "The saved Android profile selection could not be read. Select a saved profile to retry."
        null
    }
        private set
    private var nativeProfile: String? = null
    val profileError: String? get() = androidSelectionError ?: profiles.error
    val androidControlsActive: Boolean get() = accessibilityConnected && !pin.ownsRoute &&
        androidProfileKey != null && controller.profileKey == androidProfileKey
    val selectedProfileName: String? get() = if (controller.profileKey == androidProfileKey && androidProfileKey != null)
        androidProfiles.firstOrNull { it.first == androidProfileKey }?.second?.plus(" · Android key fallback")
        else pin.selectedName
    val controller = PhoneHidController(
        profiles.bindings(null),
        object : PhoneHidRoutes {
            override fun capture(down: PhoneHidEdge): PhoneHidRoute? = null
            override fun capture(down: PhoneHidEdge, admission: PhoneHidCapture): PhoneHidRoute? {
                val original = admission.wake?.authority ?: return null
                if (!sessions.isHidAuthorityCurrent(original)) return null
                return admission.route?.invoke(down)
            }
            override fun capture(down: PhoneHidEdge, admission: PhoneHidCapture,
                original: com.code2hack.eyeprojector.directhost.input.PhoneHidOriginal?): PhoneHidRoute? {
                if (original == null) return capture(down, admission)
                val authority = admission.wake?.authority ?: return null
                if (!sessions.isHidAuthorityCurrent(authority)) return null
                return admission.routeOriginal?.invoke(down, original)
            }
            override fun submit(route: PhoneHidRoute, edge: PhoneHidEdge) = sessions.submitPhoneHid(route, edge)
            override fun cancel(route: PhoneHidRoute, eventTimeMs: Long) = sessions.cancelPhoneHid(route, eventTimeMs)
        },
        { operation, complete -> writer.execute { try { operation() } finally { main.post { complete() } } } },
        SystemClock::uptimeMillis,
        ::publishInput,
        object : PhoneHidActivation {
            override fun needsWake() = true // Production uses the typed capture below, never this compatibility port.
            override fun capture() = snapshot.capture(sessions.captureHidAuthority())
            override fun capture(origin: PhoneHidOrigin): PhoneHidCapture? =
                sessions.qualifyPinnedHidAuthority(origin.authority)?.let { snapshot.capture(it).copy(origin = origin) }
            override fun request(cause: ActivationCause) { request(cause, capture()) }
            override fun request(cause: ActivationCause, capture: PhoneHidCapture) {
                // An attachment already qualified as usable joins that captured owner without latest-H effects.
                if (capture.disposition == PhoneHidDisposition.USABLE) return
                val wake = capture.wake ?: return
                val route = capture.origin?.route
                val h = sessions.requestHidActivation(wake, originalRoute = route) ?: return
                if (capture.disposition == PhoneHidDisposition.UNKNOWN) {
                    if (wake.setupReason == HidSetupReason.RETIRED) replaceSnapshot = true
                    // Idle receipt has no session route. Its newly admitted H owns later setup.
                    pendingSetup = PendingSetup(wake.authority.copy(handle = h),
                        route?.takeIf { it.context.available })
                    scheduleSnapshot()
                }
            }
        },
        userControl = { sessions.userControl() },
        recognizeInput = ::recognizeInput,
        schedule = { deadline, action ->
            val task = Runnable(action)
            main.postAtTime(task, deadline)
            val cancel: () -> Unit = { main.removeCallbacks(task) }
            cancel
        },
        profileBindings = profiles::bindings,
    )

    val pin = PhoneHidPinRuntime(app, controller, { connected ->
        nativeConnected = connected
        updateConnection()
    }, ::publish, { sessions.userControl() }, ::recognizeInput,
        ::capturePinnedOrigin, ::selectPinProfile)

    private fun capturePinnedOrigin(): PhoneHidOrigin {
        val authority = sessions.captureHidAuthority()
        val route = sessions.bootstrap.modeOwner.captureOriginal()
        return PhoneHidOrigin(route, authority) {
            sessions.isHidAuthorityCurrent(authority) &&
                (!route.context.available || !authority.context.available || route.context == authority.context)
        }
    }

    /** Selection is lifecycle/user intent. Key ingress only tests this exact identity. */
    fun acceptsAndroid(identity: PhoneHidDeviceIdentity): Boolean = androidControlsActive &&
        PhoneHidPinRuntime.profileForDevice(identity) == androidProfileKey

    fun selectAndroidProfile(key: String) {
        if (!sessions.userControl() || pin.ownsRoute || androidProfiles.none { it.first == key }) return
        writer.execute {
            val saved = runCatching { preferences.edit().putString("android_profile", key).commit() }.getOrDefault(false)
            main.post {
                if (saved) { androidProfileKey = key; androidSelectionError = null }
                else androidSelectionError = "The Android profile selection could not be saved. The previous selection is retained."
                reconcileSelectedProfile()
                publish()
            }
        }
    }

    fun resetSelectedProfile() {
        if (controller.profileKey == androidProfileKey && androidProfileKey != null && !pin.ownsRoute)
            controller.resetAll()
        else pin.resetSelectedProfile()
    }

    private fun selectPinProfile(key: String?) {
        nativeProfile = key
        reconcileSelectedProfile()
    }

    private fun reconcileSelectedProfile() {
        controller.selectProfile(if (pin.ownsRoute) nativeProfile else androidProfileKey ?: nativeProfile)
    }

    fun userControl(): Boolean = sessions.userControl()

    fun recognizeInput(): Boolean = sessions.bootstrap.userControl(kind = com.code2hack.eyeprojector.directhost.UserControls.RECOGNITION)

    fun accessibilityConnection(connected: Boolean) {
        accessibilityConnected = connected
        updateConnection()
    }

    private fun updateConnection() {
        reconcileSelectedProfile()
        val available = nativeConnected || (accessibilityConnected && !pin.ownsRoute)
        if (controller.connected != available) controller.connection(available)
        scheduleSnapshot()
    }

    init {
        main.post { pin.restore() }
        sessions.onHidInputInvalidated { preserveLearning ->
            if (preserveLearning) controller.presentationLost() else controller.cancelInput()
        }
        sessions.observeState { scheduleSnapshot() }
    }

    private fun scheduleSnapshot() {
        if (reconcileQueued) return
        reconcileQueued = true
        main.post { reconcileQueued = false; reconcileSnapshot() }
    }

    /** Runs between ingress callbacks on main; setup and JNI loading never occupy key ingress. */
    private fun reconcileSnapshot() {
        pendingSetup?.let { if (!setupCurrent(it)) pendingSetup = null }
        // Service attachment owns key ingress, not an already accepted H-scoped wake obligation.
        if (!controller.connected && pendingSetup == null) {
            snapshot.clear()?.let(sessions::retireHidRegion)
            return
        }
        val original = sessions.captureHidAuthority()
        if (replaceSnapshot || !snapshot.matches(original)) {
            replaceSnapshot = false
            snapshot.clear()?.let(sessions::retireHidRegion)
            if (settingUp || !original.context.available) return
            val source = sessions.bootstrap.capturePhoneHidSnapshot(original.context) ?: return
            settingUp = true
            writer.execute {
                var prepared: NativeSnapshotReadLane.Prepared? = null
                try { prepared = source.prepare() }
                catch (_: LinkageError) { /* Loader availability remains UNKNOWN. */ }
                catch (_: Exception) { /* Original demand remains pending for later setup observation. */ }
                val result = prepared
                main.post {
                    settingUp = false
                    if (result == null) return@post
                    if ((!controller.connected && pendingSetup == null) || !source.current() ||
                        !sessions.isHidAuthorityCurrent(original)) { result.close(); return@post }
                    val installed = sessions.installHidRegion(original, result.regionId)
                    if (installed == null) { result.close(); return@post }
                    snapshot.install(installed, source, result)
                    resolvePendingSetup()
                }
            }
        } else resolvePendingSetup()
    }

    private fun resolvePendingSetup() {
        val pending = pendingSetup ?: return
        if (!setupCurrent(pending)) { pendingSetup = null; return }
        val resolved = snapshot.capture(sessions.captureHidAuthority())
        if (resolved.disposition == PhoneHidDisposition.UNKNOWN) {
            if (resolved.wake?.setupReason == HidSetupReason.RETIRED) {
                replaceSnapshot = true
                scheduleSnapshot()
            }
            return
        }
        // Validation above binds this new setup observation to the accepted original H, never H2.
        pendingSetup = null
        if (resolved.disposition == PhoneHidDisposition.NONE)
            resolved.wake?.let { sessions.requestHidActivation(it, pending.authority, pending.route) }
        // USABLE fulfills setup only. The original raw press is never replayed as a target action.
    }

    private fun setupCurrent(pending: PendingSetup): Boolean =
        pending.route?.discarded != true && sessions.isHidAuthorityCurrent(pending.authority)

    fun observe(observer: () -> Unit): Closeable {
        observers.add(observer)
        return Closeable { observers.remove(observer) }
    }

    fun enabled(): Boolean = serviceEnabled

    private fun readEnabled(): Boolean {
        val expected = ComponentName(app, PhoneHidKeyService::class.java)
        val manager = app.getSystemService(AccessibilityManager::class.java)
        return manager.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK).any {
            val service = it.resolveInfo.serviceInfo
            ComponentName(service.packageName, service.name) == expected
        }
    }

    fun openSettings(): Boolean {
        if (!sessions.userControl()) return false
        return try {
        app.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
            .putExtra(Intent.EXTRA_COMPONENT_NAME, ComponentName(app, PhoneHidKeyService::class.java))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        true
        } catch (_: Exception) { false }
    }

    fun refresh() { serviceEnabled = readEnabled(); pin.refresh(); publish() }
    private fun publish() {
        scheduleSnapshot()
        publishInput()
    }

    private fun publishInput() {
        observers.toList().forEach { try { it() } catch (_: Exception) { /* UI observers do not own input. */ } }
    }

    companion object {
        @SuppressLint("StaticFieldLeak") // The singleton retains only applicationContext, never an Activity.
        @Volatile private var instance: PhoneHidRuntime? = null
        fun get(context: Context): PhoneHidRuntime = instance ?: synchronized(this) {
            instance ?: PhoneHidRuntime(context.applicationContext).also { instance = it }
        }
    }
}
