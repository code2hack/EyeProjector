package com.code2hack.eyeprojector.directrg

import android.content.Context
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import com.code2hack.eyeprojector.protocol.*
import com.code2hack.eyeprojector.directrg.localcamera.forwarding.ReceiverCameraRoleClient
import java.io.Closeable
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import org.json.JSONArray
import org.json.JSONObject

class ProjectionSession(
    private val directory: File,
    private val surface: Surface,
    private val onState: (ProjectionSession, String) -> Unit,
    private val onGeometry: (ProjectionSession, Geometry) -> Unit,
    private val context: Context? = null,
    private val onScale: (ProjectionSession, ScaleState) -> Unit = { _, _ -> },
    private val onReceiverInput: (ProjectionSession, ReceiverInput) -> Unit = { _, _ -> },
    private val nextUsabilityRevision: () -> Long = { System.nanoTime() },
    private val expectedPhoneOwnerEpoch: String? = null,
    private val connectPeer: ((File) -> SSLSocket)? = null,
    private val tlsContextFactory: (File) -> SSLContext = Tls::context,
    private val onMode: (ProjectionSession, CoordinateModeResult) -> Unit = { _, _ -> },
    private val onWake: (ProjectionSession, ActivationDirective) -> Unit = { _, _ -> },
    private val interactiveState: () -> Boolean = { true },
    private val deliverState: (() -> Unit) -> Unit = { it() },
    private val attachmentRequest: StreamAttachmentRequest? = null,
) : Closeable {
    private val running = AtomicBoolean(true)
    // TLS initialization stays on the connection worker. Camera roles retain this projection's
    // context without loading local identity material again for each connection.
    private val ownedTlsContext by lazy(LazyThreadSafetyMode.SYNCHRONIZED) { tlsContextFactory(directory) }
    private fun projectionTlsContext(): SSLContext = ownedTlsContext
    val cameraUses = ReceiverCameraRoleClient(directory, expectedPhoneOwnerEpoch, ::sendCameraProjection,
        contextProvider = ::projectionTlsContext)
    private val timer = Executors.newScheduledThreadPool(2)
    private val controls = OrderedControlDispatcher { error -> failure(error); closeWithState("DISCONNECTED") }
    private val scaleControls = OrderedControlDispatcher { error -> failure(error); closeWithState("DISCONNECTED") }
    /** Feature consumers attach to this actual Session, never a latest-peer singleton. */
    private val inputLock = Any()
    private val heldTouch = HeldTouchTransport(controls,
        { running.get() && readyForTouch && it.target.geometry == geometry },
        {
            send(Frame(Wire.TOUCH, payload = it.bytes()))
            synchronized(this) { heldTouchFrames++ }
        })
    private val outputLock = Any()
    private val powerConnection = java.util.UUID.randomUUID().toString()
    private var powerRevision = 0L
    @Volatile private var sourcePower = ReceiverPower(powerConnection, powerRevision, interactiveState())
    private var minimumGeometryRevision = 0L // inputLock; a resumed decoder needs geometry from this wake.
    private val powerGate = Any()
    private val pendingPower = java.util.ArrayDeque<ReceiverPower>()
    @Volatile private var controlReady = false
    @Volatile private var sourceUsability: ReceiverUsability? = null
    @Volatile private var interactiveWake: Pair<ReceiverUsability, Long>? = null
    private var confirmedWakeRevision: Long? = null // outputLock
    private var serializedUsability: ReceiverUsability? = null
    private var ownerUsabilityRevision = -1L
    // Separate from native timed input cancellation; both use the existing serialized stream writer.
    private val headPointer = LatestHeadPointer({ action ->
        scaleControls.submit(System.nanoTime() / 1_000_000, { running.get() }, "head-pointer", preserveTiming = false, write = action)
    }, { send(Frame(Wire.HEAD_POINTER, payload = it.bytes())) }, SystemClock::elapsedRealtimeNanos,
        { action -> synchronized(outputLock) { action() } }, compose = { point ->
            // Selection of latest mode and latest point is atomic after output-lock waits.
            var mode = sourceUsability
            if (point != null && mode != null && point.revision > mode.inputRevision) {
                val awake = interactiveWake?.takeIf { it.first === mode }
                val next = mode.copy(inputRevision = point.revision, revision = nextUsabilityRevision())
                interactiveWake = awake?.let { next to it.second }
                sourceUsability = next
                mode = next
            }
            val selectedMode = mode
            val selectedPoint = point?.let { p ->
                if (mode != null && (mode.mode == ReceiverUsabilityMode.NONE || p.revision < mode.inputRevision)) p.copy(available = false) else p
            }
            val action: () -> Unit = {
                writeUsabilityLocked(selectedMode)
                if (selectedPoint != null) writeFrameLocked(Frame(Wire.HEAD_POINTER, payload = selectedPoint.bytes()))
            }
            action
        })
    private val lifecycleLock = Any()
    private val closeLock = Any()
    @Volatile private var closeComplete = false
    private var closingThread: Thread? = null
    private val videoReadiness = VideoReadiness()
    private val states = StatePublisher()
    // Guarded by closeLock; nested replacement frames share the outer publication gate.
    private var stateGate: StatePublisher.Gate? = null
    private val writing = AtomicLong()
    private val mediaHeartbeat = attachmentRequest?.let { MediaHeartbeat() }
    @Volatile private var socket: SSLSocket? = null
    @Volatile private var output: DataOutputStream? = null
    @Volatile private var decoder: SurfaceDecoder? = null
    @Volatile private var decoderEpoch: Any? = null
    private var droppedVideo = 0L
    @Volatile var geometry: Geometry? = null
        private set
    private var pointerSequence = 0L
    private var lastHeadPointer: HeadPointerState? = null
    @Volatile private var presentationActive = true
    // Once explicit source ownership exists, an old legacy positive callback cannot
    // override a newer NONE. Legacy-only sessions retain their existing boolean behavior.
    private val presentationUsable get() = sourcePower.interactive &&
        (sourceUsability?.let { it.mode != ReceiverUsabilityMode.NONE } ?: presentationActive)
    private val readyForTouch get() = presentationUsable && videoReadiness.ready

    /** Rendering visibility is independent of authenticated transport and offscreen decoding. */
    fun presentation(active: Boolean) = synchronized(inputLock) {
        presentationActive = active
        if (!active) {
            sourceUsability?.let { fact ->
                // Presentation can still be unavailable after a real screen-on observation.
                val awake = interactiveWake?.takeIf { it.first === fact }?.second
                usability(fact.copy(mode = ReceiverUsabilityMode.NONE, revision = nextUsabilityRevision()), awake)
            }

            cancelPendingInput()
            lastHeadPointer?.let {
                val unavailable = it.copy(available = false, sequence = ++pointerSequence)
                lastHeadPointer = unavailable
                headPointer.publish(unavailable, 0)
            }
        }
    }
    @Volatile var scaleState: ScaleState? = null
        private set
    private val started = System.nanoTime()
    /** Read-only diagnostic provenance; neither accessor publishes or allocates a revision. */
    internal val observationStartedMonoNs: Long get() = started
    internal fun observationUsability(): ReceiverUsability? = sourceUsability
    internal val usesStreamAttachment get() = attachmentRequest != null
    internal val responsiveMedia get() = mediaHeartbeat?.established == true
    internal fun presentationAttachmentAttempt(demand: ReceiverDemand): Long? =
        attachmentRequest?.takeIf { it.ownerEpoch == demand.ownerEpoch && it.incarnation == demand.incarnation }?.attempt
    internal fun transportActive(): Boolean = running.get()
    internal fun projectedVideoReady(): Boolean = sourcePower.interactive && videoReadiness.ready
    private val stats = JSONObject().put("state", "CONNECTING").put("audio", "system-bluetooth")
    private var packets = 0L
    private var changes = 0L
    private var rendered = 0L
    private var touches = 0L
    private var heldTouchFrames = 0L
    private var scrolls = 0L
    private var navigations = 0L
    private var inputRejected = 0L
    private var lastHash: ByteArray? = null
    private val renderDelayMs = ArrayDeque<Double>()
    private val roundTripMs = ArrayDeque<Double>()
    private val statusWriter = SessionStatusWriter(File(directory.parentFile, "status.json"))

    private fun record(state: String? = null) {
        synchronized(this) {
            if (state != null) stats.put("state", state)
            decoder?.let { stats.put("decoderProgress", it.snapshot()) }
            val seconds = (System.nanoTime() - started) / 1e9
            fun p95(values: ArrayDeque<Double>): Double = values.sorted().let { if (it.isEmpty()) 0.0 else it[((it.size - 1) * .95).toInt()] }
            stats.put("startedMonoNs", started).put("elapsedMs", (seconds * 1000).toLong()).put("packets", packets).put("changingPackets", changes)
                .put("rendered", rendered).put("receivedFps", if (seconds > 0) packets / seconds else 0)
                .put("renderedFps", if (seconds > 0) rendered / seconds else 0).put("touchesSent", touches)
                .put("heldTouchFramesWritten", heldTouchFrames).put("scrollsSent", scrolls).put("navigationsSent", navigations)
                .put("packetReadToCallbackP95Ms", p95(renderDelayMs)).put("networkRoundTripP95Ms", p95(roundTripMs))
                .put("latencyScope", "Receiver packet-read to decoder Surface callback receipt; network echo RTT; window presentation and optical/input timing are separate")
                .put("presentationActive", presentationUsable)
                .put("androidInteractive", sourcePower.interactive)
                .put("maxEncodedPacketBytes", Wire.MAX_PAYLOAD).put("maxInflightFrames", 16)
            stats.put("videoLateDrops", droppedVideo)
                .put("videoTiming", "Video PTS relative to first frame receipt in each decoder stream; Receiver monotonic clock")
                .put("avScope", "Native Bluetooth audio is independent; physical AV offset is unmeasured")
            val input = controls.snapshot()
            stats.put("controlsAccepted", input.accepted).put("controlsWritten", input.written)
                .put("controlsCanceled", input.canceled).put("controlsFailed", input.failed)
                .put("controlsRejected", input.rejected + inputRejected).put("controlsPending", input.pending).put("controlsInFlight", input.inFlight)
                .put("controlSubmissionToWriteMeanMs", input.meanWriteDelayMs).put("controlSubmissionToWriteMaxMs", input.maxWriteDelayMs)
                .put("controlDeliveryScope", "written means TLS write returned; no target-injection acknowledgment")
            // Enrollment is ordered with snapshots; the writer never acquires this monitor or
            // performs disk work on the caller. Terminal enrollment seals out late heartbeat samples.
            statusWriter.submit(stats.toString(), state != null &&
                state !in setOf("CONNECTING", "WAITING_FOR_VIDEO", "STREAMING"))
        }
    }

    private fun state(value: String, epoch: Any? = null) {
        val gate = if (Thread.holdsLock(closeLock)) stateGate else null
        states.enqueue(gate) {
            if (!stateCurrent(value, epoch)) return@enqueue
            record(value)
            // The retained owner receives state on its main thread. The original decoder can
            // be asleep or replaced while this callback waits in that queue.
            deliverState { if (stateCurrent(value, epoch)) onState(this, value) }
        }
        drainStates()
    }

    private fun stateCurrent(value: String, epoch: Any?): Boolean = when (value) {
        "CONNECTING" -> running.get()
        "WAITING_FOR_VIDEO" -> running.get() && (epoch == null || videoReadiness.awaiting(epoch))
        "STREAMING" -> running.get() && (epoch == null || videoReadiness.ready(epoch))
        else -> true
    }

    private fun drainStates() {
        // A release or geometry callback can reenter close while replacement owns this monitor.
        // The outermost replacement drains after releasing it, including on early return/failure.
        if (!Thread.holdsLock(closeLock)) states.drain()
    }

    @Synchronized private fun failure(error: Exception, capturedOutputFailure: Boolean = false) {
        if (!running.get() && !capturedOutputFailure) return
        Log.e("EyeProjector", "Projection failed", error)
        val causes = JSONArray()
        var cause: Throwable? = error
        repeat(6) { cause?.let { causes.put(it.javaClass.simpleName); cause = it.cause } }
        stats.put("errorType", error.javaClass.simpleName).put("causeClasses", causes)
    }

    fun usability(fact: ReceiverUsability, awakeRevision: Long? = null) {
        headPointer.sourceChanged {
            val old = sourceUsability
            if (old == null || old.incarnation == fact.incarnation && fact.revision > ownerUsabilityRevision ||
                fact.incarnation.sequence > old.incarnation.sequence) {
                ownerUsabilityRevision = fact.revision
                val next = fact.copy(revision = nextUsabilityRevision())
                interactiveWake = awakeRevision?.let { next to it }
                sourceUsability = next
            }
        }
    }
    private fun writeUsabilityLocked(fact: ReceiverUsability?) {
        writePowerLocked()
        if (controlReady && fact != null && fact != serializedUsability) {
            // The first advertisement and all power frames retain their original format.
            // Older Phones ignore the optional stamp on subsequent usability observations.
            val awake = interactiveWake?.takeIf { it.first === fact && serializedUsability != null &&
                it.second != confirmedWakeRevision && sourcePower.interactive && interactiveState() }
            val stamp = awake?.let { -it.second } ?: Wire.STREAM_WAKE_CAPABILITY
            writeFrameLocked(Frame(Wire.RECEIVER_USABILITY, stamp, fact.bytes()))
            if (awake != null) confirmedWakeRevision = awake.second
            serializedUsability = fact
        }
    }
    /** Service-owned Android observation; serialized on this original connection before other controls. */
    fun power(interactive: Boolean) {
        val retirement = synchronized(inputLock) {
            if (!running.get()) return
            val changed = sourcePower.interactive != interactive
            if (changed && interactive) mediaHeartbeat?.recheck()
            applyPower(interactive)
            if (changed && !interactive) synchronized(lifecycleLock) {
                val original = decoder.takeIf { decoderEpoch != null }
                decoderEpoch = null
                original?.also { it.stopDecoding() }
            } else null
        }
        retirement?.let(::releaseSleepingDecoder)
        scaleControls.submit(System.nanoTime() / 1_000_000, { running.get() }, "receiver-power", preserveTiming = false) {
            synchronized(outputLock) { writePowerLocked() }
        }
    }

    private fun releaseSleepingDecoder(original: SurfaceDecoder) {
        Thread({
            // Replace and Stop share this lock. The old Surface producer retires before a
            // fresh decoder attaches, and Stop still owns it if it reaches the slot first.
            val error = synchronized(closeLock) {
                val owned = synchronized(lifecycleLock) {
                    if (decoder !== original) false else { decoder = null; true }
                }
                if (owned) try { original.close(); null } catch (error: Exception) { error }
                else null
            }
            if (error != null) {
                failure(error)
                closeWithState("DECODE_FAILED")
            }
        }, "eyeprojector-sleep-decoder").start()
    }
    private fun writePowerLocked() {
        if (!controlReady) return
        val pending = synchronized(powerGate) { pendingPower.toList().also { pendingPower.clear() } }
        for (fact in pending) {
            writeFrameLocked(Frame(Wire.RECEIVER_POWER, payload = fact.bytes()))
        }
    }
    /** Called with inputLock by both the service observation and the stream's initial sample. */
    private fun applyPower(interactive: Boolean) {
        val wasInteractive = sourcePower.interactive
        synchronized(powerGate) {
            sourcePower = ReceiverPower(powerConnection, ++powerRevision, interactive)
            pendingPower.add(sourcePower)
        }
        videoReadiness.power(interactive, System.nanoTime())
        if (!interactive) presentation(false)
        else if (!wasInteractive) minimumGeometryRevision = sourcePower.revision
    }
    private fun writeFrameLocked(frame: Frame) {
        watchWrite { Wire.writeFrame(output ?: error("No authenticated connection"), frame) }
    }

    private inline fun watchWrite(write: () -> Unit) {
        check(running.get())
        writing.set(System.nanoTime())
        try { write() }
        finally { writing.set(0) }
    }
    private fun send(frame: Frame) = synchronized(outputLock) {
        writeUsabilityLocked(sourceUsability)
        writeFrameLocked(frame)
    }

    private fun sendCameraProjection(frame: Frame) {
        val (error, wasRunning) = synchronized(outputLock) {
            try { send(frame); return }
            catch (error: Exception) { error to running.getAndSet(false) }
        }
        // Deny another writer before releasing outputLock, then report/close outside it.
        // The normal close may wait for callbacks or codec release; it must not own that lock.
        if (wasRunning) {
            try { failure(error, capturedOutputFailure = true) }
            catch (reportFailure: Throwable) { if (reportFailure !== error) error.addSuppressed(reportFailure) }
            try { closeWithState("DISCONNECTED") }
            catch (closeFailure: Throwable) { if (closeFailure !== error) error.addSuppressed(closeFailure) }
        }
        // Camera event containment must still observe this failed projection submission.
        throw error
    }

    fun start() {
        state("CONNECTING")
        Thread({
            try {
                val peer = connectPeer?.invoke(directory) ?: Tls.connect(directory, projectionTlsContext())
                socket = peer
                if (!running.get()) { peer.close(); return@Thread }
                val request = DataOutputStream(peer.outputStream)
                output = request
                if (attachmentRequest != null) watchWrites()
                watchWrite {
                    Wire.writeRequest(request, if (attachmentRequest == null) Wire.STREAM else Wire.ATTACH_STREAM)
                    attachmentRequest?.write(request)
                }
                val input = DataInputStream(peer.inputStream)
                Wire.readWelcome(input)
                // Tls.connect's finite read deadline belongs to setup. Once this STREAM is
                // negotiated, static content or network delay is not a framing failure.
                // Stop still closes this exact socket; existing startup/write lifetimes remain.
                peer.soTimeout = 0
                // Resample after authentication: broadcasts may have been missed during connection setup.
                synchronized(inputLock) {
                    synchronized(powerGate) { pendingPower.clear() }
                    applyPower(interactiveState())
                }
                synchronized(outputLock) {
                    controlReady = true
                    writePowerLocked()
                }
                val initialEpoch = videoReadiness.awaitInitialFrame(System.nanoTime())
                synchronized(this) {
                    stats.put("tls", peer.session.protocol).put("peerAddress", peer.inetAddress.hostAddress)
                        .put("localAddress", peer.localAddress.hostAddress).put("scrcpy", Wire.SCRCPY_VERSION)
                }
                if (initialEpoch != null) state("WAITING_FOR_VIDEO", initialEpoch)
                timer.scheduleWithFixedDelay({
                    try {
                        heartbeat()
                    }
                    catch (_: Exception) { closeWithState("DISCONNECTED") }
                }, 0, HEARTBEAT_INTERVAL_NS, TimeUnit.NANOSECONDS)
                if (attachmentRequest == null) watchWrites()
                while (running.get()) {
                    val readBegin = System.nanoTime()
                    val frame = try { Wire.readFrame(input) } finally {
                        val ms = (System.nanoTime() - readBegin) / 1_000_000
                        if (ms > 1000) Log.w("EyeProjector", "Frame read took ${ms}ms")
                    }
                    val handleBegin = System.nanoTime()
                    try { receive(frame) } finally {
                        val ms = (System.nanoTime() - handleBegin) / 1_000_000
                        if (ms > 500) Log.w("EyeProjector", "Frame handling channel=${frame.channel} took ${ms}ms")
                    }
                }
                closeWithState("DISCONNECTED")
            } catch (error: Exception) { failure(error); closeWithState("CONNECTION_OR_VIDEO_FAILED") }
        }, "eyeprojector-receiver").start()
    }

    private fun watchWrites() {
        timer.scheduleWithFixedDelay({
            val since = writing.get()
            if (since != 0L && System.nanoTime() - since > 2_000_000_000L) closeWithState("WRITE_STALLED")
        }, 250, 250, TimeUnit.MILLISECONDS)
    }

    /** A route change can also strand a connect or welcome on the previous network. */
    internal fun networkRestored(): Boolean {
        val heartbeat = mediaHeartbeat ?: return false
        if (!running.get()) return false
        if (controlReady) {
            heartbeat.recheck()
            return false
        }
        // The outstanding connect belongs to the old route. Even a late successful
        // handshake must close its own socket before sending an attachment request.
        closeWithState("ROUTE_REPLACED")
        return true
    }

    internal fun heartbeat(nowNs: Long = System.nanoTime(), elapsedNs: Long = SystemClock.elapsedRealtimeNanos()) {
        val sent = synchronized(outputLock) {
            writeUsabilityLocked(sourceUsability)
            val stamp = System.nanoTime()
            if (mediaHeartbeat?.beginProbe(stamp, elapsedNs) == false) false
            else {
                writeFrameLocked(Frame(Wire.PING, stamp))
                true
            }
        }
        if (!sent) {
            closeWithState("TRANSPORT_STALLED")
            return
        }
        val expiry = videoReadiness.expiry(nowNs)
        if (expiry != null) closeWithState("VIDEO_STALLED", expiry) else record()
    }

    internal fun receive(frame: Frame) {
        when (frame.channel) {
            Wire.SCALE_STATE -> {
                val next = ScaleState.from(frame.payload)
                scaleState = next
                onScale(this, next)
            }
            Wire.GEOMETRY -> {
                val data = DataInputStream(frame.payload.inputStream())
                val size = Geometry(data.readInt(), data.readInt())
                decode { replaceDecoder(size, frame.stamp) }
            }
            Wire.VIDEO -> {
                require(frame.stamp >= 0)
                val target = synchronized(inputLock) {
                    if (!sourcePower.interactive) return
                    val epoch = decoderEpoch
                    if (minimumGeometryRevision > 0 && (epoch == null ||
                            !videoReadiness.awaiting(epoch) && !videoReadiness.ready(epoch))) return
                    decoder ?: error("Missing geometry")
                }
                val packet = ScrcpyRecord.Packet(frame.stamp, frame.payload)
                if (!packet.config) synchronized(this) {
                    packets++
                    val hash = MessageDigest.getInstance("SHA-256").digest(frame.payload)
                    if (lastHash?.contentEquals(hash) != true) changes++
                    lastHash = hash
                }
                decode {
                    try { target.enqueue(packet, System.nanoTime()) }
                    catch (error: Exception) {
                        // Sleep can interrupt a read already admitted to the original decoder.
                        if (decoder === target && decoderEpoch != null && running.get()) throw error
                    }
                }
            }
            Wire.PONG -> synchronized(this) {
                mediaHeartbeat?.reply(frame.stamp)
                val delay = (System.nanoTime() - frame.stamp) / 1e6
                // RTT is a diagnostic. Congestion or sleep can delay an otherwise valid
                // reply; a late sample must not disconnect the projection being measured.
                if (delay >= 0.0) {
                    roundTripMs.addLast(delay); if (roundTripMs.size > 256) roundTripMs.removeFirst()
                }
            }
            Wire.END -> closeWithState("DISCONNECTED")
            Wire.RECEIVER_INPUT -> onReceiverInput(this,ReceiverInput.from(frame.payload))
            Wire.COORDINATE_STATE -> onMode(this,CoordinateModeResult.from(frame.payload))
            Wire.RECEIVER_WAKE -> {
                require(frame.stamp == 0L)
                val directive = StreamWake.decode(frame.payload)
                if (directive.ownerEpoch == expectedPhoneOwnerEpoch) onWake(this, directive)
            }
            Wire.CAMERA_USE -> { require(frame.stamp == 0L); cameraUses.observe(CameraFeed.readUseMessage(frame.payload)) }
            Wire.CAMERA_PROGRESS -> { require(frame.stamp == 0L); cameraUses.observeProgress(CameraFeed.readProgress(frame.payload)) }
            else -> error("Unnegotiated media")
        }
    }

    private inline fun decode(action: () -> Unit) {
        try { action() }
        catch (error: Exception) {
            if (attachmentRequest == null) throw error
            failure(error)
            closeWithState("DECODE_FAILED")
        }
    }

    internal fun replaceDecoder(size: Geometry, powerRevision: Long = 0) {
        var gate: StatePublisher.Gate? = null
        try {
            synchronized(closeLock) {
                if (stateGate == null) {
                    gate = StatePublisher.Gate()
                    stateGate = gate
                }
                try {
                    val epoch = synchronized(inputLock) {
                        if (!running.get() || !sourcePower.interactive || powerRevision < minimumGeometryRevision) return
                        val next = videoReadiness.beginReplacement() ?: return
                        cancelPendingInput()
                        next
                    }
                    val old = synchronized(lifecycleLock) {
                        if (!running.get() || !videoReadiness.replacing(epoch)) return
                        decoderEpoch = epoch
                        decoder.also { decoder = null }
                    }
                    old?.close()
                    if (!running.get() || !videoReadiness.awaitFrame(epoch, System.nanoTime())) return
                    state("WAITING_FOR_VIDEO", epoch)
                    geometry = size
                    onGeometry(this, size)
                    synchronized(this) { stats.put("width", size.width).put("height", size.height) }
                    if (!running.get() || !videoReadiness.awaiting(epoch)) return
                    val next = SurfaceDecoder(surface, size, { delay ->
                        val first = videoReadiness.rendered(epoch)
                        if (first || videoReadiness.ready(epoch)) {
                            synchronized(this) {
                                rendered++; delay?.let(renderDelayMs::addLast)
                                if (renderDelayMs.size > 256) renderDelayMs.removeFirst()
                            }
                            if (first && running.get()) {
                                mediaHeartbeat?.rendered()
                                state("STREAMING", epoch)
                            }
                        }
                    }, { name -> synchronized(this) { stats.put("decoder", name) } },
                        { format -> if (decoderEpoch === epoch) synchronized(this) { stats.put("decoderFormat", format) } }, { error ->
                            if (videoReadiness.claimFailure(epoch)) { failure(error); closeWithState("DECODE_FAILED") }
                        },
                        dropped = { synchronized(this) { droppedVideo++ } })
                    val installed = synchronized(lifecycleLock) {
                        if (running.get() && decoderEpoch === epoch &&
                            (videoReadiness.awaiting(epoch) || videoReadiness.ready(epoch))) { decoder = next; true } else false
                    }
                    if (!installed) next.close()
                } finally { if (gate != null) stateGate = null }
            }
        } finally {
            gate?.release()
            drainStates()
        }
    }

    /** Acceptance here means queued locally; onScale/scaleState supplies backend observations. */
    fun requestScale(value: Double, requestId: Long = System.nanoTime()): Boolean {
        if (!running.get() || geometry == null) return false
        return scaleControls.submit(System.nanoTime() / 1_000_000, { running.get() && geometry != null }, "scale") {
            send(Frame(Wire.SCALE_REQUEST, requestId, ScaleRequest(value).bytes()))
        }
    }

    /** Native Mode shares the same ordered writer as Tap/contact/navigation. */
    fun cycleMode(): Boolean = controls.submit(SystemClock.uptimeMillis(),
        { running.get() && sourcePower.interactive &&
            (sourceUsability?.let { it.mode == ReceiverUsabilityMode.PROJECTED } ?: presentationActive) },"mode",preserveTiming=false) {
        send(Frame(Wire.MODE_CYCLE))
    }

    /** True means queued, not an acknowledgment from the Phone's target widget. */
    fun tap(tap: Tap, eventTimeMs: Long = System.nanoTime() / 1_000_000): Boolean =
        input(Wire.TAP, tap.geometry, tap.bytes(), eventTimeMs)
    fun scroll(scroll: Scroll, eventTimeMs: Long = System.nanoTime() / 1_000_000, headMotion: Boolean = false): Boolean =
        input(if (headMotion) Wire.PASSIVE_SCROLL else Wire.SCROLL, scroll.target.geometry, scroll.bytes(), eventTimeMs, if (headMotion) "head-scroll" else "input")
    fun navigate(action: Navigation): Boolean {
        val size = geometry ?: return false
        return input(Wire.NAVIGATE, size, Navigate(action, size).bytes(), System.nanoTime() / 1_000_000)
    }

    fun touch(event: Touch, eventTimeMs: Long): Boolean = synchronized(inputLock) {
        heldTouch.submit(event, eventTimeMs).also { accepted ->
            if (!accepted) synchronized(this) { inputRejected++ }
        }
    }

    fun cancelPendingInput(preserveMode: Boolean = false) = synchronized(inputLock) {
        if(preserveMode) controls.cancelPendingExcept(setOf("mode")) else controls.cancelPending()
        heldTouch.cancel(0)
    }
    fun cancelHeadScroll() = controls.cancelPending("head-scroll")

    fun headPointer(state: HeadPointerState, sourceExpiresAtNs: Long): Boolean = synchronized(inputLock) {
        if (!running.get() || geometry == null) return false
        val current = state.copy(sequence = ++pointerSequence, available = state.available && presentationUsable)
        lastHeadPointer = current
        headPointer.publish(current, sourceExpiresAtNs)
    }

    private fun input(channel: Int, size: Geometry, payload: ByteArray, eventTimeMs: Long, category: String = "input"): Boolean {
        if (!running.get() || !readyForTouch || size != geometry) {
            synchronized(this) { inputRejected++ }
            return false
        }
        return controls.submit(eventTimeMs, { running.get() && readyForTouch && size == geometry }, category) {
            send(Frame(channel, payload = payload))
            synchronized(this) { when (channel) {
                Wire.TAP -> touches++
                Wire.SCROLL, Wire.PASSIVE_SCROLL -> scrolls++
                Wire.NAVIGATE -> navigations++
            } }
        }
    }

    private fun closeWithState(value: String, expiry: VideoReadiness.Expiry? = null) {
        if (expiry != null && !videoReadiness.claim(expiry)) return
        sourceUsability?.let { usability(it.copy(mode = ReceiverUsabilityMode.NONE, revision = nextUsabilityRevision())) }
        videoReadiness.close()
        // Cancel construction immediately; wait below for its unpublished codec to be released.
        running.set(false)
        cameraUses.retireAll(CameraEndReason.PROJECTION_CLOSED)
        // Always join the outer replacement frame: a reentrant close may have marked
        // completion while that frame still owns a detached or unpublished codec.
        synchronized(closeLock) {
            if (closeComplete || closingThread === Thread.currentThread()) return
            closingThread = Thread.currentThread()
            try {
                val old = synchronized(lifecycleLock) {
                    running.set(false)
                    decoder.also { decoder = null }
                }
                runCatching { socket?.close() }; timer.shutdownNow(); controls.close()
                headPointer.close(); scaleControls.close()
                runCatching { synchronized(this) { old?.let { stats.put("decoderProgress", it.snapshot()) } } }
                runCatching { old?.close() }
                closeComplete = true
            } finally { closingThread = null }
        }
        // Callbacks may synchronously close again or wait for another close caller.
        state(value)
    }
    override fun close() = closeWithState("STOPPED")
}

private const val HEARTBEAT_INTERVAL_NS = 1_000_000_000L
// Allow the Phone's bounded startup to finish before judging its control reader unreachable.
private const val UNANSWERED_HEARTBEATS = 10
// Give the retained stream two full heartbeat intervals to answer after a disruption.
private const val RESUME_PROBES = 2

private class MediaHeartbeat {
    private val pending = ArrayDeque<Long>()
    private var lastProbeNs: Long? = null
    private var checking = false
    @Volatile var established = false
        private set

    @Synchronized fun rendered() { established = true }

    @Synchronized fun recheck() {
        // Keep the Phone's startup allowance until a round trip or decoded frame proves it started.
        if (!established || checking) return
        checking = true
        pending.clear()
    }

    @Synchronized fun beginProbe(stamp: Long, elapsedNs: Long): Boolean {
        // elapsedRealtime includes suspend. Repeated gaps must not keep restarting a check.
        if (lastProbeNs?.let { elapsedNs - it >= 2 * HEARTBEAT_INTERVAL_NS } == true) {
            if (established) recheck() else pending.clear()
        }
        if (pending.size >= (if (checking) RESUME_PROBES else UNANSWERED_HEARTBEATS)) return false
        lastProbeNs = elapsedNs
        pending.addLast(stamp)
        return true
    }

    @Synchronized fun reply(stamp: Long) {
        // The Phone may coalesce responses. Any outstanding matching PONG proves the round trip.
        if (stamp in pending) {
            established = true
            checking = false
            pending.clear()
        }
    }
}
