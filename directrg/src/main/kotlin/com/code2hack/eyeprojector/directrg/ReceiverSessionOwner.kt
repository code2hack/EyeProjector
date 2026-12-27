package com.code2hack.eyeprojector.directrg

import android.content.Context
import android.view.Surface
import com.code2hack.eyeprojector.directrg.localcamera.LocalPreviewOutput
import com.code2hack.eyeprojector.directrg.localcamera.LocalOutputReleaseResult
import com.code2hack.eyeprojector.directrg.localcamera.LocalReleaseDisposition
import com.code2hack.eyeprojector.directrg.localcamera.LocalReleaseStep
import com.code2hack.eyeprojector.directrg.localcamera.LocalProducerFence
import com.code2hack.eyeprojector.directrg.localcamera.RetainedOutputRetirement
import com.code2hack.eyeprojector.protocol.*
import java.io.Closeable
import java.io.File
import java.util.IdentityHashMap
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.SSLSocket

/** Serialized on the service's main thread; no Activity is a transport/session owner. */
internal class ReceiverSessionOwner(
    private val directory: File,
    private val context: Context?,
    private val deliver: (() -> Unit) -> Unit,
    private val changed: () -> Unit,
    private val resources: (Boolean) -> Unit,
    private val authenticatedControl: (ProjectionSession, ReceiverInput) -> Unit,
    private val outputFactory: ((Surface, Long) -> Unit, (Exception) -> Unit) -> ReceiverVideoOutput = { shown, failed ->
        RetainedVideoOutput(shown, failed)
    },
    private val startSession: (ProjectionSession) -> Unit = { it.start() },
    private val feature: ReceiverActivationStore? = null,
    private val wake: (ActivationDirective) -> Unit = {},
    clientFactory: ((SessionState) -> Unit, () -> Unit) -> PairedSessionClient = { state, unavailable ->
        PairedSessionClient(directory, state, unavailable, deliver = deliver, feature = feature)
    },
    private val cameraOwner: ReceiverCameraOwner? = null,
    private val interactiveState: () -> Boolean = { true },
    private val connectMedia: ((File) -> SSLSocket)? = null,
) : Closeable {
    companion object {
        @Volatile internal var windowPresentationObserver: WindowPresentationObserver? = null
    }

    private data class CallbackReceipt(val originalStartedMonoNs: Long?, val generation: Long,
        val receivedMonoNs: Long, val readEndMonoNs: Long)

    interface View {
        fun openWirelessDebugging(): Boolean = false
        fun state(snapshot: Snapshot)
        fun input(source: ProjectionSession, event: ReceiverInput)
        fun mode(source: ProjectionSession,result: CoordinateModeResult) {}
    }
    data class Snapshot(val session: ProjectionSession?, val epoch: String?, val peer: SessionState?,
        val requested: Boolean, val state: String, val geometry: Geometry?, val activationId: String? = null)

    private val attachment = SessionAttachment()
    private var attachmentAttempt = 0L
    private var listener: View? = null
    @Volatile private var window: Surface? = null
    // Geometry is delivered by the media worker. Serialize its generation claim with source replacement.
    private val windowAuthority = Any()
    private val windowGeneration = AtomicLong()
    private val usabilityRevision = AtomicLong()
    @Volatile private var output: ReceiverVideoOutput? = null
    private var closed = false
    private var peer: SessionState? = null
    private var requested = false
    private var mediaState = "DISCONNECTED"
    private var displayed = false
    private var displayedGeneration = -1L
    private val currentDisplayed get() = displayed && displayedGeneration == windowGeneration.get()
    @Volatile private var resourcesHeld = false
    private class MediaOriginal(val projection: ProjectionSession?, val video: ReceiverVideoOutput?) {
        var camera: ReceiverCameraProjection? = null
    }
    private class MediaRetirement(val original: MediaOriginal) {
        @Volatile var cameraDuty = false
        @Volatile var projectionClosed = false
        @Volatile var cameraClosed = false
        @Volatile var outputClosed = false
        @Volatile var outputClaimed = false
        @Volatile var legacyOutputWorkerClaimed = false
        @Volatile var outputResult: LocalOutputReleaseResult? = null
        val failures = ArrayList<Throwable>()
    }
    @Volatile private var mediaOriginal: MediaOriginal? = null
    private val retirementGate = Any()
    private val retiringMedia = IdentityHashMap<MediaOriginal, MediaRetirement>()
    private val resourcesReleased = ArrayList<() -> Unit>()
    private val directCompletion = Executor { it.run() }

    /** Includes original retirements; a replacement current session cannot erase their duties. */
    fun hasRetainedResources(): Boolean = resourcesHeld || synchronized(retirementGate) { retiringMedia.isNotEmpty() }
    fun hasCameraRetirementDuty(): Boolean = mediaOriginal?.camera?.hasPhysicalDuty == true ||
        synchronized(retirementGate) { retiringMedia.values.any { it.cameraDuty } }
    fun afterResourcesReleased(completion: () -> Unit) {
        val ready = synchronized(retirementGate) {
            if (hasRetainedResources()) { resourcesReleased.add(completion); false } else true
        }
        if (ready) completion()
    }
    private fun notifyResourcesReleased() {
        val callbacks = synchronized(retirementGate) {
            if (hasRetainedResources()) emptyList() else resourcesReleased.toList().also { resourcesReleased.clear() }
        }
        callbacks.forEach { runCatching { it() } }
    }
    private var uiUsable = false
    private var androidInteractive = interactiveState()
    private var localPanel = true
    private var reportRevision = 0L
    private var lastReport: List<Any?>? = null
    private var lastPublishedInputRevision = -1L
    private var lastWake: ReceiverDemand? = null
    private var lastAttachedDemand: ReceiverDemand? = null
    private val pendingCancellations = linkedMapOf<Pair<String?, String?>, () -> Unit>()
    private var pendingLaunch: ReceiverLaunchScope? = null
    var inputRevision = 0L
        private set
    private var nativeFunction: NativeFunctionInput? = null
    private var nativePad: NativePadShellContact? = null
    var coordinateMode = CoordinateModeResult(CoordinateAnchorState())
        private set
    fun advanceInputRevision(): Long = ++inputRevision
    internal fun nativeInputs(pad: NativePadShellContact): Pair<NativeFunctionInput,NativePadShellContact>? {
        if (closed) return null
        val appContext=context?.applicationContext ?: context ?: return null
        val function=nativeFunction ?: NativeFunctionInput(appContext,{ session },{ captured ->
            (captured as ProjectionSession).takeIf { session === it }?.cycleMode()
        }).also { nativeFunction=it }
        val connection=nativePad?.also { it.attachView(pad) } ?: pad.also { nativePad=it }
        connection.bindFunction(function)
        function.start()
        connection.start()
        return function to connection
    }
    private fun inputSessionLost(source: ProjectionSession?) {
        nativeFunction?.originalSessionLost()
        coordinateMode=CoordinateModeResult(CoordinateAnchorState())
    }

    @Volatile var session: ProjectionSession? = null
        private set
    private val client = clientFactory(::observePeer) {
        if (!closed && session == null) {
            requested = connectionDesired()
            mediaState = if (requested) "RETRYING_PEER" else "PEER_UNAVAILABLE"; publish()
        }
    }

    private fun connectionDesired(): Boolean = feature?.intent() != null ||
        feature?.directive?.let { feature.permits(it) } == true


    fun openWirelessDebugging(): Boolean = listener?.openWirelessDebugging() == true
    fun start() = client.start()
    fun bindPeer(id: String) {
        if (client.bindPeer(id)) {
            lastWake = null
            lastAttachedDemand = null
            peer = null
            disconnect(notifyPeer = false)
        }
    }
    fun pairingRemoved() = client.pairingRemoved()
    fun networkLost() = client.networkLost()
    fun networkRestored(routeChanged: Boolean) {
        if (closed) return
        if (routeChanged) {
            attachment.networkRestored()
            // Retirement of a superseded connection already requests a fresh observation.
            if (session?.networkRestored() == true) {
                client.networkLost()
                return
            }
        }
        client.connectivityReturned(routeChanged)
    }

    fun powerChanged(interactive: Boolean) {
        if (closed || androidInteractive == interactive) return
        androidInteractive = interactive
        if (!interactive) {
            displayed = false
            windowGeneration.incrementAndGet()
        }
        advanceInputRevision()
        session?.power(interactive)
        if (interactive) client.connectivityReturned(routeChanged = false)
        if (!interactive) {
            try { output?.invalidate() }
            catch (_: Exception) { failOutput(); return }
        }
        publish()
    }
    fun snapshot() = Snapshot(session, attachment.epoch, peer, requested,
        if (session != null && mediaState == "STREAMING" && !currentDisplayed) "DISPLAY_DETACHED" else mediaState, session?.geometry, feature?.directive?.activationId)
    /** Diagnostic reads only: no locks, publication, revision allocation, I/O or authority export. */
    private fun windowObservation(original: ProjectionSession?, originalOutput: ReceiverVideoOutput?,
        callbackWindow: Surface, originalEpoch: String): OwnerWindowSnapshot? = try {
        val begin = System.nanoTime()
        val generationBefore = windowGeneration.get()
        val current = session
        val currentOutput = output
        val currentWindow = window
        val report = feature?.presentation
        val directive = feature?.directive
        val incarnation = feature?.incarnation
        val usability = current?.observationUsability()
        val geometry = current?.geometry
        val currentClosed = closed
        val state = mediaState
        val displayedAt = displayedGeneration
        val shown = currentDisplayed
        val usable = uiUsable
        val panel = localPanel
        val revision = inputRevision
        val generationAfter = windowGeneration.get()
        val stable = current === session && currentOutput === output && currentWindow === window &&
            report === feature?.presentation && directive === feature?.directive && incarnation === feature?.incarnation &&
            usability === current?.observationUsability() && geometry === current?.geometry &&
            generationBefore == generationAfter && revision == inputRevision
        OwnerWindowSnapshot(begin, System.nanoTime(), generationBefore, generationAfter,
            current?.observationStartedMonoNs, original?.let { current === it },
            originalOutput?.let { currentOutput === it }, currentWindow === callbackWindow,
            currentClosed, state, displayedAt, shown, usable, panel, revision,
            report?.mode?.name, report?.revision, report?.let { it.ownerEpoch == originalEpoch },
            report?.let { fact -> directive?.let { demand ->
                fact.activationId == demand.activationId && fact.ownerEpoch == demand.ownerEpoch &&
                    fact.wakeRevision == demand.wakeRevision && fact.incarnation == incarnation
            } }, usability?.mode?.name, usability?.revision, usability?.inputRevision,
            usability?.let { it.ownerEpoch == originalEpoch }, geometry?.width, geometry?.height, stable)
    } catch (_: Throwable) { null } // Diagnostics never replace a product failure.

    private fun publish(notifyView: Boolean = true) {
        val d = feature?.demand()
        val incarnation = d?.incarnation ?: feature?.incarnation
        if (incarnation != null) {
            // Allocate source authority before selecting eligibility. A concurrent replacement
            // then has a newer NONE even if this selected fact waits before application.
            val sourceRevision = usabilityRevision.incrementAndGet()
            // Direct projection has the same window authority even without an activation demand.
            val current = session
            val shown = androidInteractive && current?.transportActive() == true && (d == null || attachment.epoch == d.ownerEpoch) &&
                uiUsable && (localPanel || currentDisplayed && current.projectedVideoReady())
            val mode = when {
                !shown -> ReceiverUsabilityMode.NONE
                localPanel -> ReceiverUsabilityMode.LOCAL_PANEL
                else -> ReceiverUsabilityMode.PROJECTED
            }
            val sampledAttachment = d?.let { current?.presentationAttachmentAttempt(it) }
            val marker = listOf(d, incarnation, attachment.epoch, sampledAttachment, mode, windowGeneration.get(),
                inputRevision, listener, uiUsable, localPanel, displayed, mediaState, androidInteractive)
            if (marker != lastReport) {
                lastReport = marker
                lastPublishedInputRevision = inputRevision
                attachment.epoch?.let { originalEpoch ->
                    val awake = d?.takeIf { it == lastWake && it.ownerEpoch == originalEpoch && androidInteractive &&
                        feature?.directive?.let(feature::permits) == true && interactiveState() }
                    current?.usability(ReceiverUsability(originalEpoch, incarnation, sourceRevision, inputRevision, mode),
                        awake?.wakeRevision)
                }
                if (d != null) {
                    // The queued request carries this sample even if its attachment is replaced in flight.
                    feature.report(d, ++reportRevision, mode, if (shown) mode.name else "DISPLAY_DETACHED", sampledAttachment)
                    client.presentationChanged()
                }
            }
            session?.presentation(shown)
        }
        changed(); if (notifyView) listener?.state(snapshot())
    }
    fun presentation(view: View, usable: Boolean, panel: Boolean) {
        if (closed || listener !== view) return
        if (uiUsable == usable && localPanel == panel && lastPublishedInputRevision == inputRevision) return
        val changedPresentation = uiUsable != usable || localPanel != panel
        uiUsable = usable; localPanel = panel
        publish(notifyView = changedPresentation)
    }
    fun launch(scope: ReceiverLaunchScope) {
        if (closed) return
        if (feature?.state?.triggers?.get(scope.trigger)?.canceled == true) return
        if (scope.issued && feature != null && scope.trigger !in feature.state.triggers) return
        try {
            client.launch(scope); pendingLaunch = null
            if (session == null) { requested = true; mediaState = "CONNECTING" }
        }
        catch (_: Exception) { pendingLaunch = scope; requested = true; mediaState = "ACTIVATION_STORAGE_PENDING" }
        publish()
    }
    fun retryCancellation() { pendingCancellations.values.toList().forEach { it() }; pendingLaunch?.let(::launch) }
    fun activationId(): String? = feature?.directive?.activationId
    fun currentDemand(): ReceiverDemand? = feature?.demand()


    fun attach(view: View, surface: Surface?) {
        if (closed) return
        listener = view; uiUsable = false
        attachSurface(view, surface)
    }

    fun attachSurface(view: View, surface: Surface?) {
        if (closed || listener !== view) return
        session?.presentation(false)
        displayed = false; window = surface; windowGeneration.incrementAndGet()
        try { output?.attach(surface, windowGeneration.get()) }
        catch (error: Exception) { failOutput(); return }
        publish()
    }

    fun detach(view: View) {
        if (listener !== view) return
        uiUsable = false
        attachSurface(view, null)
        listener = null
        publish()
    }

    fun connect() {
        if (feature != null) { feature.currentScope()?.let(::launch); return }
        if (closed || session != null || requested) return
        requested = true; mediaState = "CONNECTING"; publish(); client.connect()
    }

    /** A radio packet can advance only the admitted wake of this receiver incarnation.
     * The paired control exchange still owns connection, activation and cancellation. */
    fun acceptBluetoothWake(directive: ActivationDirective, incarnation: ReceiverIncarnation): Boolean {
        val store = feature ?: return false
        if (closed || store.incarnation != incarnation || !connectionDesired()) return false
        // A fallback for a wake already admitted over Wi-Fi gets a signed receipt without
        // submitting another wake, even if Android has since put the display back to sleep.
        if (store.permits(directive) && lastWake == store.demand(directive)) return true
        val epoch = store.directive?.ownerEpoch?.takeIf { it.isNotEmpty() } ?: return false
        return acceptWake(directive, epoch, typed = true)
    }

    private fun acceptWake(directive: ActivationDirective, epoch: String, typed: Boolean): Boolean {
        val store = feature ?: return false
        if (!store.acceptStreamWake(directive, epoch)) return false
        wakeIfPending(typed)
        publish()
        return store.permits(directive)
    }

    private fun wakeIfPending(typed: Boolean) {
        val store = feature ?: return
        val directive = store.directive ?: return
        val key = store.demand(directive) ?: return
        val previousAttachment = lastAttachedDemand
        val source = session
        if (source?.usesStreamAttachment == true && source.transportActive() && attachment.epoch == key.ownerEpoch)
            lastAttachedDemand = key
        if (store.permits(directive) && lastWake != key) {
            val previous = lastWake
            lastWake = key
            if (previous?.activationId == key.activationId && WakeRevision.isRebase(key.wakeRevision)) return
            // Changing the workspace for the same demand does not wake a sleeping receiver.
            if (!typed || interactiveState() || previousAttachment?.copy(ownerEpoch = key.ownerEpoch) != key) wake(directive)
        }
    }

    private fun observePeer(state: SessionState) {
        if (closed) return
        val typed = state.supportsStreamAttachment && feature != null
        wakeIfPending(typed)
        if (state.phase == SessionPhase.UNKNOWN) { peer = state; publish(); return }
        peer = state
        if (session != null && (attachment.epoch != state.epoch || !state.phase.active ||
                typed && state.activation?.directive?.desired != true)) disconnect(false)
        if (state.phase.active && session == null) {
            requested = !typed || connectionDesired()
            mediaState = if (requested) "CONNECTING" else "DISCONNECTED"
        }
        if (state.phase == SessionPhase.STOPPING) {
            requested = typed && connectionDesired()
            mediaState = "STOPPING"
        }
        if (state.phase in setOf(SessionPhase.INACTIVE, SessionPhase.FAILED) && session == null) {
            requested = connectionDesired()
            mediaState = if (requested) "RETRYING_PEER" else if (state.phase == SessionPhase.FAILED) "PEER_FAILED" else "DISCONNECTED"
        }
        if (session?.projectedVideoReady() == true && mediaState == "STREAMING" && state.phase != SessionPhase.STREAMING)
            client.command(SessionControl.Operation.RENDERED, state.epoch)
        if (typed) {
            val directive = state.activation?.directive
            val current = feature?.directive
            val incarnation = feature?.incarnation
            if (incarnation != null && current != null && directive?.desired == true &&
                current.activationId == directive.activationId && current.ownerEpoch == state.epoch &&
                directive.ownerEpoch == state.epoch && feature.permits(current) && attachment.available(state, paired = true)) {
                startProjection(state.epoch, StreamAttachmentRequest(state.epoch, incarnation, ++attachmentAttempt))
            }
        } else if (attachment.available(state)) startProjection(state.epoch)
        if (feature != null && requested && state.detail in setOf("PAIRING_REQUIRED", "MISSING", "UNAVAILABLE", "UPDATE_REQUIRED", "AUTHORIZATION_REQUIRED", "SHELL_REQUIRED"))
            mediaState = "PHONE_SETUP_REQUIRED"
        publish()
    }

    /** Failure feedback belongs to its captured input context, just like the Function itself. */

    private fun markPresented(original: ReceiverVideoOutput?, surface: Surface, generation: Long): Boolean =
        synchronized(windowAuthority) {
            val source = session
            if (closed || !androidInteractive || currentDisplayed || output !== original || window !== surface ||
                windowGeneration.get() != generation || mediaState != "STREAMING" || source?.projectedVideoReady() != true)
                return@synchronized false
            displayedGeneration = generation
            displayed = true
            source.presentation(true)
            true
        }

    private fun geometryChanged(source: ProjectionSession, video: ReceiverVideoOutput) {
        if (session !== source || output !== video || !source.transportActive()) return
        source.presentation(false)
        // Clear original pixels before this decoder can render. The GL call may outlive this attachment.
        video.invalidate()
        val generation = synchronized(windowAuthority) {
            if (closed || session !== source || output !== video || !source.transportActive()) return
            windowGeneration.incrementAndGet()
        }
        deliver {
            if (!closed && session === source && output === video && source.transportActive() &&
                windowGeneration.get() == generation) {
                displayed = false
                video.attach(window, generation)
                source.presentation(false)
                publish()
            }
        }
    }

    private fun unbindProjection(): ProjectionSession? = synchronized(windowAuthority) {
        session.also { session = null }
    }

    private fun startProjection(epoch: String, request: StreamAttachmentRequest? = null) {
        if (request != null) {
            androidInteractive = interactiveState()
            lastAttachedDemand = feature?.demand()?.takeIf { it.ownerEpoch == epoch }
        }
        requested = false; mediaState = "CONNECTING"; displayed = false
        client.command(SessionControl.Operation.CONNECTING, epoch)
        var nextOutput: ReceiverVideoOutput? = null
        try {
            resourcesHeld = true; resources(true)
            // No diagnostic origin allocation while disabled. A later installation cannot invent
            // the original reference of an output that predates observation: its origin stays unknown.
            val originalSession = if (windowPresentationObserver == null) null else AtomicReference<ProjectionSession?>()
            val video = outputFactory({ surface, generation ->
                val observer = windowPresentationObserver
                val source = if (observer == null) null else originalSession?.get()
                val receipt = if (observer == null) null else try {
                    val begin = System.nanoTime()
                    CallbackReceipt(source?.observationStartedMonoNs, generation, begin, System.nanoTime())
                } catch (_: Throwable) { null }
                deliver {
                    if (receipt == null) {
                        if (markPresented(nextOutput, surface, generation)) publish()
                    } else {
                        val before = windowObservation(source, nextOutput, surface, epoch)
                        var entered = false
                        var completed = false
                        try {
                            if (markPresented(nextOutput, surface, generation)) {
                                entered = true
                                publish()
                            }
                            completed = true
                        } finally {
                            // Existing callback/effects always run; token matching controls evidence only.
                            if (windowPresentationObserver === observer) try {
                                observer?.presented(SuccessfulWindowReceipt(receipt.originalStartedMonoNs,
                                    receipt.generation, receipt.receivedMonoNs, before, entered, completed,
                                    windowObservation(source, nextOutput, surface, epoch), receipt.readEndMonoNs))
                            } catch (_: Throwable) { /* An observer cannot mask the callback's primary failure. */ }
                        }
                    }
                }
            }, { error -> deliver { if (output === nextOutput) {
                if (error is PresentationSurfaceLost) {
                    if (window === error.surface && windowGeneration.get() == error.generation) {
                        displayed = false; window = null; windowGeneration.incrementAndGet()
                        session?.presentation(false); publish()
                    }
                } else failOutput()
            } } })
            nextOutput = video; output = video
            video.attach(window, windowGeneration.get())
            val next = ProjectionSession(directory, video.surface, { source, value ->
                if (!closed && session === source) {
                    mediaState = value
                    if (value == "STREAMING") {
                        client.command(SessionControl.Operation.RENDERED, epoch)
                        video.redraw()
                    } else { displayed = false; source.presentation(false) }
                    if (value !in setOf("CONNECTING", "WAITING_FOR_VIDEO", "STREAMING")) {
                        if (request != null && value in setOf("DISCONNECTED", "CONNECTION_OR_VIDEO_FAILED",
                                "TRANSPORT_STALLED", "WRITE_STALLED", "VIDEO_STALLED", "ROUTE_REPLACED")) {
                            // A working stream gets one immediate reattachment. A declined or
                            // failed setup keeps the normal retry spacing until connectivity returns.
                            attachment.retry(epoch, immediate = source.responsiveMedia || value == "ROUTE_REPLACED")
                            client.mediaLost()
                            advanceInputRevision()
                            requested = connectionDesired()
                            if (requested) mediaState = "RETRYING_PEER"
                        } else client.command(SessionControl.Operation.FAILED, epoch)
                        releaseMedia()
                    }
                    publish()
                }
            }, { source, _ -> geometryChanged(source, video) }, context, onReceiverInput = { source, event -> deliver {
                if (!closed && session === source && source.transportActive()) {
                    authenticatedControl(source, event) // Background authenticated seam for activation/wake work.
                    if (currentDisplayed && window != null || feature != null && uiUsable && localPanel) listener?.input(source, event)
                }
            } }, nextUsabilityRevision = usabilityRevision::incrementAndGet, expectedPhoneOwnerEpoch = epoch, connectPeer = connectMedia,
                onMode = { source,result -> deliver {
                    if (!closed && session === source && source.transportActive()) {
                        coordinateMode=result
                        listener?.mode(source,result)
                    }
                } }, onWake = { source, directive -> deliver {
                    if (!closed && session === source && source.transportActive() && attachment.epoch == epoch)
                        acceptWake(directive, epoch, source.usesStreamAttachment)
                } }, interactiveState = interactiveState, deliverState = deliver, attachmentRequest = request)
            // This source record exists even with the optional window observer disabled.
            // A synchronous camera callback can retire it before attachProjection returns.
            val originalMedia = if (cameraOwner != null) MediaOriginal(next, video) else null
            mediaOriginal = originalMedia
            feature?.incarnation?.let { next.usability(ReceiverUsability(epoch, it, usabilityRevision.incrementAndGet(), inputRevision, ReceiverUsabilityMode.NONE)) }
            // Publish the immutable original reference before starting any frame-producing session work.
            originalSession?.set(next)
            next.presentation(false)
            synchronized(windowAuthority) { session = next }
            if (cameraOwner != null && video is LocalPreviewOutput) {
                originalMedia?.camera = cameraOwner.attachProjection(next, video, video)
                if (closed || mediaOriginal !== originalMedia || session !== next) {
                    cameraOwner.retireProjection(next, CameraEndReason.PROJECTION_CLOSED)
                    return
                }
            }
            startSession(next)
        } catch (error: Exception) {
            android.util.Log.e("EyeProjector", "Retained renderer setup failed", error)
            mediaState = "RENDER_SETUP_FAILED"
            client.command(SessionControl.Operation.FAILED, epoch)
            releaseMedia()
        }
    }

    private fun failOutput() {
        if (session == null) return
        attachment.epoch?.let { client.command(SessionControl.Operation.FAILED, it) }
        mediaState = "RENDER_FAILED"; releaseMedia(); publish()
    }

    private fun releaseMedia() {
        if (cameraOwner != null) { releaseCameraMedia(); return }
        attachment.release()
        val old = unbindProjection()
        inputSessionLost(old)
        val video = output; output = null
        mediaOriginal = null
        displayed = false
        try { old?.close() }
        finally { try { video?.close() } finally {
            if (resourcesHeld) { resourcesHeld = false; resources(false) }
            notifyResourcesReleased()
        } }
    }

    private fun releaseCameraMedia() {
        attachment.release()
        val old = unbindProjection()
        inputSessionLost(old)
        val video = output; output = null
        val original = mediaOriginal ?: MediaOriginal(old, video)
        mediaOriginal = null; displayed = false
        val retiring = MediaRetirement(original)
        // Claim the exact original before any retire/close callback can reenter this owner.
        synchronized(retirementGate) { retiringMedia[original] = retiring }
        val camera = try {
            old?.let { cameraOwner?.retireProjection(it, CameraEndReason.PROJECTION_CLOSED) }
                ?: original.camera
        } catch (error: Throwable) {
            synchronized(retiring) { retiring.failures.add(error) }
            null
        }
        retiring.cameraDuty = camera?.hasPhysicalDuty == true || synchronized(retiring) { retiring.failures.isNotEmpty() }
        if (camera?.hasPhysicalDuty != true && synchronized(retiring) { retiring.failures.isEmpty() }) {
            // Ordinary projection still uses its original synchronous close/finally order.
            try { old?.close(); retiring.projectionClosed = true }
            finally {
                try { video?.close(); retiring.outputClosed = true }
                finally {
                    retiring.cameraClosed = true
                    // Preserve the historical no-camera finally semantics, including throws.
                    synchronized(retirementGate) { retiringMedia.remove(original) }
                    settleMediaRetirement(retiring)
                }
            }
            return
        }
        if (camera != null) try {
            camera.closeAsync(directCompletion) { observation ->
                retiring.cameraClosed = !observation.resourcesHeld
                retirementChanged(retiring)
            }
        } catch (error: Throwable) { synchronized(retiring) { retiring.failures.add(error) } }
        // ProjectionSession.close may join its decoder: keep that work off UI/GL/control lanes.
        launchRetirement(retiring) {
            try { old?.close(); retiring.projectionClosed = true }
            catch (error: Throwable) { synchronized(retiring) { retiring.failures.add(error) } }
            closeRetiredOutput(retiring)
            retirementChanged(retiring)
        }
    }

    private fun launchRetirement(original: MediaRetirement, action: () -> Unit) {
        try { Thread({ action() }, "eyeprojector-original-media-close").start() }
        catch (error: Throwable) { synchronized(original) { original.failures.add(error) } }
    }
    private fun closeRetiredOutput(original: MediaRetirement) {
        if (!original.projectionClosed) return
        val video = original.original.video
        val claim = synchronized(original) {
            if (original.outputClaimed || video !is RetainedOutputRetirement && !original.cameraClosed) false
            else { original.outputClaimed = true; true }
        }
        if (!claim) return
        if (video is RetainedOutputRetirement) try {
            video.closeAsync(directCompletion) { result ->
                original.outputResult = result
                original.outputClosed = outputClosureKnown(result)
                val projection = original.original.projection
                if (projection != null && video is LocalPreviewOutput) try {
                    cameraOwner?.outputReleased(projection, video, result)
                } catch (error: Throwable) { synchronized(original) { original.failures.add(error) } }
                retirementChanged(original)
            }
        } catch (error: Throwable) { synchronized(original) { original.failures.add(error) } }
        else try { video?.close(); original.outputClosed = true }
        catch (error: Throwable) { synchronized(original) { original.failures.add(error) } }
    }
    private fun releaseStepKnown(step: LocalReleaseStep?): Boolean = step != null &&
        (step.disposition == LocalReleaseDisposition.RETURNED ||
            step.disposition == LocalReleaseDisposition.NOT_ATTEMPTED && step.error == null)

    private fun outputClosureKnown(result: LocalOutputReleaseResult): Boolean {
        if (result.workerJoin.disposition != LocalReleaseDisposition.RETURNED || result.workerAlive != false) return false
        val required = listOf("surfaceRelease", "surfaceTextureRelease", "eglUnbind", "windowDestroy",
            "bufferDestroy", "contextDestroy", "displayTerminate", "eglReleaseThread", "quitSafely")
        if (!required.all { releaseStepKnown(result.steps[it]) }) return false
        val contextGone = releaseStepKnown(result.steps["contextDestroy"])
        // Failed observations stay recorded. Actual destruction of the owning context can
        // invalidate GL names even when explicit deletion was unavailable; it is not a delete return.
        return result.inputs.all { input ->
            input.producerFence != LocalProducerFence.PENDING &&
                releaseStepKnown(input.steps["surfaceRelease"]) && releaseStepKnown(input.steps["surfaceTextureRelease"]) &&
                (contextGone || releaseStepKnown(input.steps["programDelete"]) && releaseStepKnown(input.steps["textureDelete"]))
        } && (contextGone || releaseStepKnown(result.steps["programDelete"]) && releaseStepKnown(result.steps["textureDelete"]))
    }
    private fun retirementChanged(original: MediaRetirement) {
        // A legacy output cannot close while an original camera borrower is still unresolved.
        val startLegacy = synchronized(original) {
            if (original.projectionClosed && original.cameraClosed &&
                original.original.video !is RetainedOutputRetirement && !original.outputClaimed &&
                !original.legacyOutputWorkerClaimed) { original.legacyOutputWorkerClaimed = true; true } else false
        }
        if (startLegacy)
            launchRetirement(original) { closeRetiredOutput(original); retirementChanged(original) }
        try { deliver { settleMediaRetirement(original) } }
        catch (error: Throwable) { synchronized(original) { original.failures.add(error) } }
    }
    private fun settleMediaRetirement(original: MediaRetirement) {
        val held = synchronized(retirementGate) {
            if (original.projectionClosed && original.cameraClosed && original.outputClosed &&
                synchronized(original) { original.failures.isEmpty() }) retiringMedia.remove(original.original)
            mediaOriginal != null || session != null || output != null || retiringMedia.isNotEmpty()
        }
        if (resourcesHeld != held) { resourcesHeld = held; resources(held) }
        notifyResourcesReleased()
        changed()
    }

    fun disconnect(notifyPeer: Boolean = true, complete: (() -> Unit)? = null,
        scope: ReceiverLaunchScope? = feature?.currentScope(), activationId: String? = feature?.directive?.activationId,
        originalSession: ProjectionSession? = null, originalEpoch: String? = null) {
        if (closed) { complete?.invoke(); return }
        if (notifyPeer && pendingLaunch?.id == scope?.id) pendingLaunch = null
        val originalH = scope?.let { feature?.state?.triggers?.get(it.trigger)?.activation }
        val target = attachment.targetEpoch
        val mediaH = peer?.activation?.directive?.takeIf { it.ownerEpoch == target }?.activationId
            ?: feature?.directive?.takeIf { it.ownerEpoch == target }?.activationId
        val affectsCurrent = !notifyPeer || if (originalSession != null) {
            session === originalSession && originalEpoch != null && attachment.epoch == originalEpoch
        } else feature == null ||
            mediaH != null && (mediaH == activationId || mediaH == originalH) ||
            session == null && feature.cancellationTargetsCurrent(scope, activationId)
        if (affectsCurrent && notifyPeer) uiUsable = false
        val epoch = if (affectsCurrent) target ?: peer?.takeIf { it.phase.active }?.epoch else null
        if (affectsCurrent) epoch?.let(attachment::suppress)
        if (notifyPeer) {
            try {
                client.disconnect(epoch, complete?.let { done -> { deliver(done) } }, scope, activationId).forEach(attachment::suppress)
                pendingCancellations.remove(scope?.id to activationId)
            } catch (_: Exception) {
                pendingCancellations[scope?.id to activationId] = { disconnect(notifyPeer, complete, scope, activationId, originalSession, originalEpoch) }
                if (affectsCurrent) { requested = true; mediaState = "CANCEL_PENDING"; publish() }
                return
            }
        } else complete?.invoke()
        if (affectsCurrent) { requested = false; mediaState = "DISCONNECTED"; releaseMedia(); publish() }
    }

    override fun close() {
        if (closed) return
        val epoch = attachment.targetEpoch ?: peer?.takeIf { it.phase.active }?.epoch
        synchronized(windowAuthority) { closed = true; windowGeneration.incrementAndGet() }
        listener = null; window = null
        val pad = nativePad; nativePad = null
        val function = nativeFunction; nativeFunction = null
        InputRetirement.finishAll(listOf<() -> Unit>({ pad?.stop(); Unit }, { function?.stop(); Unit }, {
            if (cameraOwner == null) { client.close(epoch); releaseMedia() }
            else try { client.close(epoch) } finally { releaseMedia() }
        }))
    }
}
