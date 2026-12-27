package com.code2hack.eyeprojector.directhost

import android.net.LocalServerSocket
import android.net.LocalSocket
import android.os.Build
import android.os.Process
import android.os.SystemClock
import com.code2hack.eyeprojector.directhost.input.PhoneInputMerger
import com.code2hack.eyeprojector.directhost.input.InputWork
import com.code2hack.eyeprojector.directhost.input.CoordinateInputRouter
import com.code2hack.eyeprojector.directhost.camera.CapturedTrustedPeer
import com.code2hack.eyeprojector.directhost.camera.PhoneCameraMediaRole
import com.code2hack.eyeprojector.directhost.camera.PhoneCameraMediaOwner
import com.code2hack.eyeprojector.directhost.camera.PhoneCameraMediaSnapshot
import com.code2hack.eyeprojector.directhost.camera.PhoneCameraProfile
import com.code2hack.eyeprojector.directhost.camera.RequestedPhoneStream
import com.code2hack.eyeprojector.directhost.camera.Qpr2VirtualCameraOwner
import android.util.AtomicFile
import android.util.Log
import com.code2hack.eyeprojector.protocol.*
import java.io.Closeable
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketTimeoutException
import java.nio.file.Files
import java.nio.file.StandardOpenOption
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import java.util.UUID
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket
import org.json.JSONObject

internal enum class SessionStopReason {
    OWNER_CLOSE, SESSION_ERROR, HOST_STOP, STARTUP_DEADLINE, WRITE_DEADLINE,
    CONTROL_END, CONTROL_EOF, CONTROL_TIMEOUT, CONTROL_IO, CONTROL_ERROR,
    VIDEO_END, VIDEO_EOF, VIDEO_TIMEOUT, VIDEO_IO, VIDEO_ERROR, REPLACED,
}

private enum class StartupStage { CREATED, RECEIVER_POWER, CREATE_MANAGED_DISPLAY, CREATE_LEGACY_DISPLAY, COPY_JAR, START_SERVER, ACCEPT_CONTROL, VIDEO_STREAM }

/** Fixed categories only; exception messages and private payloads never enter telemetry. */
internal fun sessionFailureReason(error: Exception, control: Boolean): SessionStopReason = when (error) {
    is EOFException -> if (control) SessionStopReason.CONTROL_EOF else SessionStopReason.VIDEO_EOF
    is SocketTimeoutException -> if (control) SessionStopReason.CONTROL_TIMEOUT else SessionStopReason.VIDEO_TIMEOUT
    is IOException -> if (control) SessionStopReason.CONTROL_IO else SessionStopReason.VIDEO_IO
    else -> if (control) SessionStopReason.CONTROL_ERROR else SessionStopReason.VIDEO_ERROR
}

/** The admitted stream keeps its finite setup bound until its welcome has flushed successfully. */
internal fun writeStreamWelcome(socket: java.net.Socket, output: DataOutputStream) {
    Wire.writeWelcome(output)
    socket.soTimeout = 0
}

internal fun panelPowerJson(state: PanelPowerState): JSONObject = JSONObject()
    .put("requestId", state.requestId).put("offSubmission", state.off.name)
    .put("restorationSubmission", state.restoration.name).put("physicalObservation", state.observation.name)
    .put("sessionActive", state.sessionActive)
    .put("ownerEpoch", state.context.ownerEpoch).put("projectionToken", state.context.projectionToken)

/** Explicit shell bootstrap only. An ordinary installed APK never acquires shell authority. */
object ShellMain {
    const val SERVER_SHA256 = "764eb6f79811d5211fe9df341120882ba9994c7a61b897d7bf3fb662e53bc536"
    internal fun copySessionJar(master: File, target: File, expectedSHA256: String = SERVER_SHA256) {
        val digest = MessageDigest.getInstance("SHA-256")
        Files.newOutputStream(target.toPath(), StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE).use { output ->
            master.inputStream().use { input ->
                val buffer = ByteArray(65536)
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    digest.update(buffer, 0, count); output.write(buffer, 0, count)
                }
            }
        }
        require(digest.digest().joinToString("") { "%02x".format(it) } == expectedSHA256) { "Unqualified session server" }
    }

    internal fun videoControlCommand(scid: Int): List<String> = listOf("/system/bin/app_process", "/", "com.genymobile.scrcpy.Server", Wire.SCRCPY_VERSION,
            "scid=%08x".format(scid), "log_level=debug", "tunnel_forward=false", "send_dummy_byte=false",
            "send_device_meta=false", "send_stream_meta=true", "send_frame_meta=true", "video=true", "audio=false",
            "control=true", "video_codec=h264", "video_bit_rate=2000000", "max_fps=30", "new_display=480x640/160", "flex_display=true",
            "display_ime_policy=local", "vd_destroy_content=true", "vd_system_decorations=false", "clipboard_autosync=false", "power_on=false", "keep_active=true", "cleanup=true")

    internal fun videoControlCommand(scid: Int, sourceDisplayId: Int?): List<String> {
        val normal = videoControlCommand(scid)
        if (sourceDisplayId == null) return normal
        return normal.filterNot { option -> listOf("new_display=", "flex_display=", "vd_destroy_content=", "vd_system_decorations=",
            "video=", "video_codec=", "video_bit_rate=", "max_fps=")
            .any(option::startsWith) } + listOf("video=false", "display_id=$sourceDisplayId")
    }

    @JvmStatic fun main(args: Array<String>) {
        require(Process.myUid() == 2000 && args.size == 2)
        val directory = File(args[0]); val jar = File(args[1])
        require(directory.isDirectory && jar.isFile)
        val digest = jar.inputStream().use { MessageDigest.getInstance("SHA-256").digest(it.readBytes()) }
        require(digest.joinToString("") { "%02x".format(it) } == SERVER_SHA256)
        Bridge(directory, jar).use { it.run() }
    }
}

internal class Bridge(
    private val directory: File,
    private val jar: File,
    private val timer: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor(),
    listener: SSLServerSocket = Tls.context(directory).serverSocketFactory.createServerSocket() as SSLServerSocket,
    private val reportStatus: ((String) -> Unit)? = null,
    private val ownerEpoch: String = UUID.randomUUID().toString(),
    private val managedDisplayFactory: (((String, Int?, Int?) -> Unit) -> ManagedProjectionDisplay)? = null,
    private val glassesCamera: Boolean = true,
    private val followPairedAddress: Boolean = false,
) : Closeable {
    private val modePublication = Any()
    private var modeOwner: IPhoneModeOwner? = null
    fun installModeOwner(client: IPhoneModeOwner?) {
        synchronized(modePublication) {
            modeOwner = client
            active.get()?.takeIf(Session::recognizeUserInput)?.installModeOwner(client)
        }
    }

    private fun publishModeSession(session: Session) = synchronized(modePublication) {
        if (active.get() === session && session.recognizeUserInput()) session.installModeOwner(modeOwner)
    }
    private val cameraTasksPrepared = CameraTasks.prepare()
    private val running = AtomicBoolean(true)
    private val release = OwnedRelease()
    private val admission = Any()
    private val active = AtomicReference<Session?>()
    private data class Attachment(val socket: SSLSocket, val input: DataInputStream, val request: StreamAttachmentRequest)
    private val attachmentOrder = StreamAttachmentOrder(ownerEpoch)
    private val attachmentWorker = Executors.newSingleThreadExecutor { Thread(it, "eyeprojector-attachment") }
    private var attachmentScheduled = false
    private var pendingAttachment: Attachment? = null
    private var launchOperationsAccepted = true
    @Volatile private var lastPanelState = PanelPowerState.unavailable()
    @Volatile private var lastManagedProjection = JSONObject()
    @Volatile private var lastManagedSession: Session? = null
    private val peers = ConcurrentHashMap.newKeySet<SSLSocket>()
    private val workers = ThreadPoolExecutor(2, 2, 0, TimeUnit.SECONDS, ArrayBlockingQueue(2))
    private val settings = Tls.settings(directory)
    @Volatile private var listener = listener
    private val listenerFactory by lazy { Tls.context(directory).serverSocketFactory }
    @Volatile private var requestedHost = settings.getProperty("host")
    @Volatile private var boundHost = requestedHost
    private val retainedWorkspaceToken: String = UUID.randomUUID().toString()
    val workspaceToken: String get() = if (active.get()?.resumable == true) retainedWorkspaceToken else ""
    private var inputTraceConfiguration: PhoneInputTraceConfig? = null
    fun installInputTraceConfiguration(config: PhoneInputTraceConfig?) { inputTraceConfiguration = config }
    private fun createSession(socket: SSLSocket, input: DataInputStream, attachment: StreamAttachmentRequest? = null): Session {
        val homeContext = attachment?.let { ProjectionContext(ownerEpoch, retainedWorkspaceToken) }
        return Session(socket, input, directory, jar, timer, ownerEpoch, homeContext, attachment, ::scheduleAttachment) { original ->
            synchronized(admission) {
                if (running.get() && active.get() === original && original.recognizeUserInput()) status("STREAMING")
            }
        }.also {
            it.installProjectionOptions(managedDisplayFactory, glassesCamera)
            it.installInputTraceConfiguration(inputTraceConfiguration)
        }
    }
    private val refused = AtomicLong()
    private val unauthenticatedRefused = AtomicLong()
    private var boundPort = 0

    @Synchronized private fun status(state: String) {
        reportStatus?.let { it(state); return }
        val data = JSONObject().put("state", state).put("model", Build.MODEL)
            .put("pid", Process.myPid()).put("shellUid", Process.myUid()).put("refused", refused.get())
            .put("unauthenticatedRefused", unauthenticatedRefused.get())
            .put("bind", boundHost).put("port", boundPort)
            .put("scrcpy", Wire.SCRCPY_VERSION).put("audio", "system-bluetooth")
            .put("cameraMediaStatusFile", active.get()?.cameraStatusFileName ?: JSONObject.NULL)
            .put("managedProjection", managedProjectionStatus())
        val file = AtomicFile(File(directory, "bridge-status.json"))
        val out = file.startWrite()
        try { out.write(data.toString().toByteArray()); file.finishWrite(out) }
        catch (error: Exception) { file.failWrite(out); throw error }
        println(data.toString())
    }

    fun updateAddress(host: String) {
        if (followPairedAddress) requestedHost = host
    }

    private fun bind(socket: SSLServerSocket, host: String, port: Int) {
        val address = InetAddress.getByName(host)
        require(!address.isAnyLocalAddress && !address.isLoopbackAddress && address.isSiteLocalAddress)
        socket.reuseAddress = followPairedAddress
        socket.needClientAuth = true
        socket.enabledProtocols = socket.supportedProtocols.filter { it in listOf("TLSv1.3", "TLSv1.2") }.toTypedArray()
        socket.bind(InetSocketAddress(address, port), 2)
        socket.soTimeout = 1000
    }

    private fun reconcileAddress(port: Int) {
        val host = requestedHost
        if (host == boundHost) return
        val next = runCatching {
            listenerFactory.createServerSocket() as SSLServerSocket
        }.getOrNull() ?: return
        if (runCatching { bind(next, host, port) }.isFailure) {
            runCatching { next.close() }
            return
        }
        val obsolete = synchronized(admission) {
            if (!running.get()) next else listener.also {
                listener = next
                boundHost = host
            }
        }
        runCatching { obsolete.close() }
    }

    fun run() {
        val port = settings.getProperty("port").toInt().also { require(it in 1024..65535) }
        val host = requestedHost
        bind(listener, host, port)
        boundHost = host
        boundPort = listener.localPort
        // Session deadlines remain active; elapsed host lifetime alone does not stop this bootstrap.
        status("HOST_READY")
        while (running.get()) {
            reconcileAddress(port)
            val socket = try { listener.accept() as SSLSocket }
            catch (_: java.net.SocketTimeoutException) { continue }
            catch (error: Exception) { if (running.get()) throw error else break }
            val admitted = synchronized(admission) { running.get() && peers.add(socket) }
            if (!admitted) { socket.close(); continue }
            try { workers.execute { serve(socket) } }
            catch (_: java.util.concurrent.RejectedExecutionException) { peers.remove(socket); socket.close() }
        }
    }

    private fun serve(socket: SSLSocket) {
        var session: Session? = null
        var transferred = false
        var authenticated = false
        var reason = SessionStopReason.OWNER_CLOSE
        try {
            socket.soTimeout = 3500; socket.tcpNoDelay = true
            // Leave media socket buffers to Android TCP autotuning.
            socket.startHandshake() // No scrcpy process, display, media or input exists before mTLS.
            Tls.requireTrustedPeer(socket, directory)
            authenticated = true
            val input = DataInputStream(socket.inputStream)
            when (Wire.readRequest(input)) {
                Wire.CAMERA -> {
                    val trustedPeer = CapturedTrustedPeer.authenticated(socket)
                    val transfer = synchronized(admission) {
                        if (!running.get()) null else active.get()?.takeIf(Session::recognizeUserInput)
                            ?.cameraRoles?.takePendingSocket(socket, input, trustedPeer)
                    }
                    if (transfer?.claimed == true) {
                        // Claim precedes external start. This original Session now owns even failed starts.
                        transferred = true
                        peers.remove(socket)
                        transfer.pending!!.startOwnedLane()
                    }
                }
                Wire.STOP_HOST -> { stopFromUser() }
                Wire.ATTACH_STREAM -> {
                    val request = StreamAttachmentRequest.read(input)
                    val (obsolete, original) = synchronized(admission) {
                        val current = active.get()
                        if (!running.get() || !launchOperationsAccepted || current?.resumable == false ||
                            !attachmentOrder.admit(request)) return
                        val previous = pendingAttachment
                        pendingAttachment = Attachment(socket, input, request)
                        transferred = true
                        current?.markSuperseded()
                        scheduleAttachment()
                        previous to current
                    }
                    obsolete?.socket?.let(::closeAttachmentSocket)
                    original?.interruptTransport()
                }
                Wire.STREAM -> {
                    session = synchronized(admission) {
                        if (!running.get() || !launchOperationsAccepted || active.get() != null || pendingAttachment != null) return
                        createSession(socket, input).also { active.set(it) }
                    }
                    publishModeSession(session)
                    status("SESSION_STARTING")
                    session.run()
                }
            }
        } catch (_: Exception) {
            reason = SessionStopReason.SESSION_ERROR
            refused.incrementAndGet() // Fixed status only; never log private config/payload/exception text.
            if (!authenticated) unauthenticatedRefused.incrementAndGet()
            if (running.get() && session == null && active.get() == null) status("HOST_READY")
        } finally {
            var releaseFailed = false
            try { session?.close(reason) }
            catch (_: Exception) { releaseFailed = true }
            finally { if (!transferred) closeAttachmentSocket(socket) }
            if (session != null && active.get() === session && running.get()) {
                try {
                    status(session.terminationStatus(releaseFailed))
                } finally { close(reason) }
            }
        }
    }

    private fun closeAttachmentSocket(socket: SSLSocket) {
        runCatching { socket.close() }
        peers.remove(socket)
    }

    private fun scheduleAttachment() = synchronized(admission) {
        val original = active.get()
        if (!running.get() || !launchOperationsAccepted || attachmentScheduled || original?.resumable == false) return@synchronized
        if (original?.attachmentCleanupFailed() != true &&
            (pendingAttachment == null || original?.readyForAttachment() == false)) return@synchronized
        attachmentScheduled = true
        attachmentWorker.execute(::runAttachment)
    }

    private fun runAttachment() {
        var attachment: Attachment? = null
        var session: Session? = null
        var terminal = false
        try {
            synchronized(admission) {
                if (!running.get() || !launchOperationsAccepted) return
                val original = active.get()
                if (original?.attachmentCleanupFailed() == true) {
                    terminal = true
                    running.set(false)
                    return@synchronized
                }
                val next = pendingAttachment ?: return
                pendingAttachment = null
                attachment = next
                try {
                    session = createSession(next.socket, next.input, next.request)
                } catch (error: Exception) {
                    // This open died before it owned anything. The detached original stays available.
                    return
                }
                original?.transferDisplayTo(checkNotNull(session))
                active.set(session)
            }
            val current = session ?: return
            try {
                synchronized(admission) { if (running.get() && current.recognizeUserInput()) status("SESSION_STARTING") }
                publishModeSession(current)
                current.run()
            } catch (error: Exception) {
                current.closeAfterAttachmentError(error)
            } finally {
                current.finishAttachment()
            }
            synchronized(admission) {
                if (!running.get()) return@synchronized
                terminal = current.terminalAttachment()
                if (terminal) running.set(false)
                else if (pendingAttachment == null) status("HOST_READY")
            }
        } finally {
            attachment?.let { closeAttachmentSocket(it.socket) }
            if (terminal) {
                try { status(if (session?.stopReason == SessionStopReason.CONTROL_END) "DISCONNECTED" else "SESSION_FAILED") }
                finally { close(SessionStopReason.SESSION_ERROR) }
            } else synchronized(admission) {
                attachmentScheduled = false
                scheduleAttachment()
            }
        }
    }

    override fun close() = close(SessionStopReason.OWNER_CLOSE)

    /** A user Stop is a control; internal/fatal close remains unconditional. */
    fun stopFromUser(): Boolean {
        val received = active.get()
        val receipt = received?.stopReceipt()
        if (receipt?.current() == false) return false
        val accepted = synchronized(admission) {
            if (!running.get()) return@synchronized false
            if (active.get() !== received || receipt?.current() == false) return@synchronized false
            running.set(false) // Claim this original Host before another STREAM can be admitted.
            true
        }
        if (accepted) { status("HOST_STOPPING"); close(SessionStopReason.HOST_STOP) }
        return accepted
    }

    fun recognizeUserInput(): Boolean = running.get() && active.get()?.recognizeUserInput() != false

    fun consumeUserControl(expected: ProjectionContext): Boolean {
        val received = active.get()
        val receipt = received?.receiveUserControl()
        if (received != null && (received.projectionContext() != expected || !received.consumeUserControl(receipt!!))) return false
        return synchronized(admission) {
        if (!running.get() || !launchOperationsAccepted) return@synchronized false
        val original = active.get()
        if (original !== received) return@synchronized false
        if (original == null) return@synchronized !expected.available
        if (original.projectionContext() != expected) return@synchronized false
        original.consumeUserControl(receipt!!)
        }
    }

    /** Typed local controller hooks capture only this Bridge's exact actual Session. */
    fun requestScale(requestId: Long, value: Double, expectedOwnerEpoch: String, expectedProjectionToken: String): ScaleState {
        val target = panelTarget(PanelContext(expectedOwnerEpoch, expectedProjectionToken))
            ?: return LiveScale.unavailable(requestId, value)
        return target.requestScale(requestId, value)
    }

    fun scaleState(expectedOwnerEpoch: String, expectedProjectionToken: String): ScaleState {
        val target = panelTarget(PanelContext(expectedOwnerEpoch, expectedProjectionToken)) ?: return LiveScale.unavailable()
        return target.scaleState()
    }

    fun captureProjection(expected: ProjectionContext): CapturedProjection? = synchronized(admission) {
        if (!running.get() || !launchOperationsAccepted || !expected.available || ownerEpoch != expected.ownerEpoch) return@synchronized null
        active.get()?.takeIf { it.projectionContext() == expected }
    }

    /** Future actual Phone membership obtains this exact Session owner, never a tuple-adopted use. */
    fun captureCameraUses(expected: ProjectionContext): PhoneCameraMediaRole? = synchronized(admission) {
        if (!running.get() || !launchOperationsAccepted || !expected.available || ownerEpoch != expected.ownerEpoch) null
        else active.get()?.takeIf { it.projectionContext() == expected }?.cameraRoles
    }

    private fun panelTarget(context: PanelContext): Session? = synchronized(admission) {
        if (!launchOperationsAccepted || !running.get() || !context.resolved || context.ownerEpoch != ownerEpoch) null
        else active.get()?.takeIf { it.panelContext == context }
    }

    fun projectionContext(): ProjectionContext = synchronized(admission) {
        if (!running.get() || !launchOperationsAccepted) ProjectionContext()
        else active.get()?.projectionContext() ?: ProjectionContext()
    }

    fun requestPanelOff(requestId: Long, expectedOwnerEpoch: String, expectedProjectionToken: String): PanelPowerState {
        val context = PanelContext(expectedOwnerEpoch, expectedProjectionToken)
        val target = panelTarget(context) ?: return PanelPowerState.unavailable(requestId, context)
        return target.requestPanelOff(requestId)
    }

    fun panelState(expectedOwnerEpoch: String, expectedProjectionToken: String): PanelPowerState {
        val context = PanelContext(expectedOwnerEpoch, expectedProjectionToken)
        val target = panelTarget(context)
        return target?.panelState() ?: lastPanelState.takeIf { context.resolved && it.context == context }
            ?: PanelPowerState.unavailable(context = context)
    }

    fun panelState(): PanelPowerState = active.get()?.panelState() ?: lastPanelState

    fun managedProjectionStatus(): JSONObject = (active.get() ?: lastManagedSession)?.managedProjectionStatus() ?: lastManagedProjection
    val managedProjectionEnabled: Boolean get() = managedDisplayFactory != null
    fun managedProjectionRetired(): Boolean = (active.get() ?: lastManagedSession)?.managedProjectionRetired() ?: true

    fun invalidateLaunchOperations() = synchronized(admission) { launchOperationsAccepted = false }

    // All typed operations share the same admission boundary; Stop cannot leave launch admitted.
    fun invalidatePanelOperations() = invalidateLaunchOperations()

    private fun close(reason: SessionStopReason) {
        invalidatePanelOperations()
        release.close {
            running.set(false)
            runCatching { listener.close() }
            val owned = synchronized(admission) { pendingAttachment = null; active.get() }
            peers.filterNot { owned?.owns(it) == true }.forEach { runCatching { it.close() } }
            peers.clear()
            try { owned?.endWorkspace(); owned?.close(reason) }
            finally {
                lastPanelState = owned?.panelState() ?: lastPanelState
                lastManagedProjection = owned?.managedProjectionStatus() ?: lastManagedProjection
                if (owned != null) lastManagedSession = owned
                workers.shutdownNow(); timer.shutdownNow(); attachmentWorker.shutdown()
            }
            active.compareAndSet(owned, null)
            status("HOST_STOPPED")
        }
    }
}

private class Session(
    private val peer: SSLSocket,
    private val input: DataInputStream,
    private val directory: File,
    private val jar: File,
    private val timer: java.util.concurrent.ScheduledExecutorService,
    private val ownerEpoch: String,
    private val homeContext: ProjectionContext?,
    private val attachmentRequest: StreamAttachmentRequest?,
    private val attachmentChanged: () -> Unit,
    private val firstFrame: (Session) -> Unit,
) : Closeable, CapturedProjection {
    val resumable: Boolean get() = attachmentRequest != null
    @Volatile private var attachmentWelcomed = false
    private val running = AtomicBoolean(true)
    private val release = OwnedRelease()
    private val resources = Any()
    val stopReason: SessionStopReason
        get() = firstCloseRequest.get()?.reason ?: SessionStopReason.OWNER_CLOSE

    fun terminationStatus(releaseFailed: Boolean): String =
        if (!releaseFailed && stopReason in setOf(SessionStopReason.OWNER_CLOSE, SessionStopReason.CONTROL_END))
            "DISCONNECTED" else "SESSION_FAILED"
    private val geometry = AtomicReference<Geometry?>()
    private val writes = ProjectionWrites()
    private data class CloseRequest(val reason: SessionStopReason, val requestedMonoNs: Long,
        val uptimeMs: Long, val write: ProjectionWriteAttempt?, val completionAtRequest: ProjectionWriteCompletion?, val primary: Throwable?,
        val lastChannel: Long, val lastPing: Long, val lastPong: Long,
        val controlState: Thread.State?, val streamState: Thread.State?)
    private val firstCloseRequest = AtomicReference<CloseRequest?>()
    private val primaryFailure = AtomicReference<Throwable?>()
    private val cleanupFailure = AtomicReference<Throwable?>()
    private val output = DataOutputStream(peer.outputStream)
    private val controlLock = Any()
    private val controlOutputLock = Any()
    private val projectionToken = UUID.randomUUID().toString()
    val cameraStatusFileName = "camera-media-$projectionToken.json"
    private val context = ProjectionContext(ownerEpoch, projectionToken)
    @Volatile private var managedDisplayFactory: (((String, Int?, Int?) -> Unit) -> ManagedProjectionDisplay)? = null
    private var glassesCamera = true
    private val managedDisplayGate = Any()
    @Volatile private var managedDisplay: ManagedProjectionDisplay? = null
    private var managedDisplayCreating = false
    private var managedDisplayCloseRequested = false
    @Volatile private var managedMediaCloseObserved = false
    @Volatile private var managedTransportRetired = false
    @Volatile private var heldInputRetired = false
    @Volatile private var inputRetirementFailed = false
    @Volatile private var heldContactRetirement = PhoneTouchDispatcher.Retirement.UNCONFIRMED
    @Volatile private var superseded = false
    @Volatile private var workspaceFailure = false
    @Volatile private var cameraRetirementFailed = false
    private var sourceLayoutPrepared = false
    private var workspaceHomeRequested = false
    private val managedMediaCloseStarted = AtomicBoolean()
    private val managedDisplayReleaseStarted = AtomicBoolean()
    @Volatile private var managedDisplayState = if (managedDisplayFactory == null) "OFF" else "NOT_STARTED"
    @Volatile private var managedDisplayFailure: String? = null
    @Volatile private var managedPlatformStage = "NOT_STARTED"
    @Volatile private var managedDeviceId: Int? = null
    @Volatile private var managedSourceDisplayId: Int? = null
    @Volatile private var scrcpyNewDisplayId: Int? = null
    private val managedStatusFileName = "managed-projection-$projectionToken.json"
    val cameraRoles = PhoneCameraMediaRole(ownerEpoch, ::send,
        projectionFailure = { closeSafely(SessionStopReason.CONTROL_IO, it) })
    private val pongLane = SessionPongLane({ stamp -> send(Frame(Wire.PONG, stamp)) },
        { closeSafely(SessionStopReason.CONTROL_IO, it) })
    // Construction is inert. This Session, rather than a diagnostic actor, owns the new token.
    private val cameraProfile = PhoneCameraProfile(listOf(RequestedPhoneStream(640, 480,
        android.companion.virtualcamera.Format.RGBA_8888, 30)),
        android.companion.virtualcamera.LensFacing.EXTERNAL,
        android.companion.virtualcamera.SensorOrientation.ORIENTATION_0, 0)
    private val cameraMediaOwner = PhoneCameraMediaOwner(this, cameraRoles, Qpr2VirtualCameraOwner(),
        cameraProfile,
        CameraStreamRequest(640, 480, android.companion.virtualcamera.Format.RGBA_8888,
            "video/avc", bitRate = 4_000_000, frameRate = 30, iFrameIntervalSeconds = 1),
        ::recordCameraMedia)

    // Installed on the newly captured Session before Bridge publishes it. The original seven-arg
    // constructor and no-VDM construction path remain available to existing callers/fixtures.
    fun installProjectionOptions(factory: (((String, Int?, Int?) -> Unit) -> ManagedProjectionDisplay)?,
        glassesCamera: Boolean) {
        this.glassesCamera = glassesCamera
        managedDisplayFactory = factory
        managedDisplayState = if (factory == null) "OFF" else "NOT_STARTED"
    }

    fun managedProjectionRetired(): Boolean = managedDisplayState in setOf("OFF", "CLOSED", "CLOSED_AFTER_FAILURE", "CLOSED_NOT_CREATED")

    fun managedProjectionStatus(): JSONObject = JSONObject()
        .put("ownerEpoch", ownerEpoch).put("projectionToken", projectionToken)
        .put("enabled", managedDisplayFactory != null).put("state", managedDisplayState)
        .put("cameraSource", if (glassesCamera) "glasses" else "phone")
        .put("inputTrace", inputTrace?.status() ?: lastInputTraceStatus)
        .put("failure", managedDisplayFailure ?: JSONObject.NULL)
        .put("platformStage", managedPlatformStage)
        .put("callerUid", Process.myUid()).put("statusFile", managedStatusFileName)
        .put("shellContext", synchronized(managedDisplayGate) { managedDisplay }?.shellContextStatus() ?: JSONObject.NULL)
        .put("geometry", synchronized(managedDisplayGate) { managedDisplay }?.geometryStatus() ?: JSONObject.NULL)
        .put("androidDeviceId", managedDeviceId ?: JSONObject.NULL)
        .put("sourceDisplayId", managedSourceDisplayId ?: JSONObject.NULL)
        .put("scrcpyNewDisplayId", scrcpyNewDisplayId ?: JSONObject.NULL)
        .put("scrcpyMirrorDisplayId", JSONObject.NULL).put("mirrorIdObservation", "UNOBSERVED")
        .put("displayRole", if (managedSourceDisplayId == null) "UNOBSERVED" else "REAL_APP_SOURCE_WITH_ENCODER_INPUT_SURFACE")

    private val managedStatusLock = Any()
    private fun observeManagedProjection(stage: String, sourceId: Int?, deviceId: Int?) {
        synchronized(managedDisplayGate) {
            managedPlatformStage = stage
            if (sourceId != null) managedSourceDisplayId = sourceId
            if (deviceId != null) managedDeviceId = deviceId
            if (stage in setOf("DISPLAY_ENCODER_STREAM_FAILED", "DISPLAY_LOGICAL_LAYOUT_FAILED", "DISPLAY_OBSERVATION_FAILED")) {
                managedDisplayFailure = stage
                if (!managedDisplayCloseRequested) managedDisplayState = "FAILED"
            }
        }
        runCatching { recordManagedProjection() }
    }

    private fun recordManagedProjection() {
        if (managedDisplayFactory == null) return
        synchronized(managedStatusLock) {
            val file = AtomicFile(File(directory, managedStatusFileName))
            val out = file.startWrite()
            try { out.write(managedProjectionStatus().toString().toByteArray()); file.finishWrite(out) }
            catch (error: Exception) { file.failWrite(out); throw error }
        }
    }

    private fun createManagedDisplay(): ManagedProjectionDisplay? {
        val factory = managedDisplayFactory ?: return null
        synchronized(managedDisplayGate) {
            check(running.get() && !managedDisplayCloseRequested)
            managedDisplayCreating = true
            managedDisplayState = "CREATING"
        }
        try {
            recordManagedProjection()
            val original = useCapture { factory(::observeManagedProjection) } // No lock around native creation.
            val admitted = synchronized(managedDisplayGate) {
                managedDisplay = original // Retain returned originals even if Stop won during creation.
                managedDeviceId = original.deviceId
                managedSourceDisplayId = original.sourceDisplayId
                managedDisplayCreating = false
                (running.get() && !managedDisplayCloseRequested).also {
                    managedDisplayState = if (managedDisplayFailure != null) "FAILED"
                        else if (it) "READY" else "WAITING_CAMERA_RETIREMENT"
                }
            }
            recordManagedProjection()
            tryReleaseManagedDisplay(cameraMediaOwner.snapshot())
            managedDisplayFailure?.let { throw ManagedProjectionDisplay.Failure(it) }
            check(admitted) { "Managed projection stopped during creation" }
            return original
        } catch (error: Throwable) {
            synchronized(managedDisplayGate) {
                managedDisplayCreating = false
                if (managedDisplay == null) {
                    (error as? ManagedProjectionDisplay.Failure)?.retainedOwner?.let { original ->
                        managedDisplay = original
                        managedDeviceId = original.deviceIdOrNull
                        managedSourceDisplayId = original.sourceDisplayIdOrNull
                    }
                    managedDisplayState = "FAILED"
                    managedDisplayFailure = (error as? ManagedProjectionDisplay.Failure)?.category ?: "VDM_CREATION_FAILED"
                }
            }
            runCatching { recordManagedProjection() }
            throw error
        }
    }

    fun endWorkspace() {
        synchronized(managedDisplayGate) {
            managedDisplayCloseRequested = true
            if (managedDisplayState !in setOf("FAILED", "CLOSED", "CLOSED_AFTER_FAILURE", "CLOSED_NOT_CREATED", "RELEASING", "RELEASE_FAILED"))
                managedDisplayState = "WAITING_CAMERA_RETIREMENT"
        }
        tryReleaseManagedDisplay(cameraMediaOwner.snapshot())
    }

    private fun retireCamera() {
        if (managedMediaCloseStarted.compareAndSet(false, true)) {
            cameraMediaOwner.closeResourcesAsync(java.util.concurrent.Executor { it.run() }) { observation ->
                if (observation.snapshot.originalSession !== this) return@closeResourcesAsync
                if (observation.failure != null) {
                    synchronized(managedDisplayGate) {
                        cameraRetirementFailed = true
                        if (managedDisplayCloseRequested && managedDisplayState != "FAILED")
                            managedDisplayState = "WAITING_CAMERA_RETIREMENT"
                        if (managedDisplayFailure == null) managedDisplayFailure = "CAMERA_RESOURCE_RETIREMENT_FAILED"
                    }
                } else if (cameraResourcesClear(observation.snapshot)) {
                    managedMediaCloseObserved = true
                    tryReleaseManagedDisplay(observation.snapshot)
                } else {
                    cameraRetirementFailed = true
                }
                runCatching { recordManagedProjection() }
                if (resumable) attachmentChanged()
            }
        }
    }

    private fun cameraResourcesClear(value: PhoneCameraMediaSnapshot): Boolean {
        // The resource-close observer supplies fresh original media/native outcomes; never infer
        // successful retirement merely from the callback returning or an earlier cached revision.
        val registration = value.registration?.original?.snapshot()
        val registrationClear = if (!value.startSubmitted) true else registration != null &&
            registration.closeRequested && registration.knownResourcesClearAtRevision &&
            (registration.tokenAbsenceObserved || registration.registerCall.state ==
                com.code2hack.eyeprojector.directhost.camera.PhoneNativeCallState.NOT_STARTED) &&
            registration.inputs.all { it.input.snapshot().resourcesClear }
        val inputsClear = value.inputs.all { original -> original.input.snapshot().let {
            it.resourcesClear && (!it.producerBound || it.producerUseStopped)
        } }
        val mediaClear = value.groups.all { it.retired && it.fanout.nativeResourcesClear && it.fanout.joined }
        return registrationClear && inputsClear && mediaClear
    }

    private fun tryReleaseManagedDisplay(value: PhoneCameraMediaSnapshot) {
        if (value.originalSession !== this || !value.closeRequested) return
        val eligible = synchronized(managedDisplayGate) {
            managedDisplayCloseRequested && managedMediaCloseObserved && managedTransportRetired && !managedDisplayCreating
        }
        if (!eligible || !cameraResourcesClear(value)) return
        val original: Closeable = synchronized(managedDisplayGate) {
            (managedDisplay ?: legacyDisplay).also { if (it == null) managedDisplayState = "CLOSED_NOT_CREATED" }
        } ?: return
        if (!managedDisplayReleaseStarted.compareAndSet(false, true)) return
        managedDisplayState = "RELEASING"
        val closer = Thread({
            try {
                original.close()
                videoProduction = "CLOSED"
                synchronized(managedDisplayGate) {
                    managedDisplayState = if (managedDisplayFailure == null) "CLOSED" else "CLOSED_AFTER_FAILURE"
                }
            } catch (error: Throwable) {
                managedDisplayState = "RELEASE_FAILED"
                managedDisplayFailure = (error as? ManagedProjectionDisplay.Failure)?.category ?: "VDM_RELEASE_FAILED"
            } finally { runCatching { recordManagedProjection() }; runCatching { recordVideoPower() } }
        }, "managed-projection-close")
        try { closer.start() } catch (_: Throwable) {
            managedDisplayState = "RELEASE_FAILED"; managedDisplayFailure = "VDM_RELEASE_WORKER_START_FAILED"
        }
    }

    private fun recordCameraMedia(value: PhoneCameraMediaSnapshot) {
        tryReleaseManagedDisplay(value)
        // Executed on the media-owned status lane. A late original cannot replace a successor file.
        val registration = value.registration
        val data = JSONObject().put("ownerEpoch", ownerEpoch).put("projectionToken", projectionToken)
            .put("basis", "CAPTURED_ORIGINAL_AS_OF_REVISION").put("revision", value.revision)
            .put("sampleMonoNs", value.sampleMonoNs)
            .put("statusWorkerCount", value.statusWorkers.size)
            .put("statusWorkerJoined", value.statusWorker.joined)
            .put("statusProgress", value.statusProgress?.json() ?: JSONObject.NULL)
            .put("startSubmitted", value.startSubmitted).put("closeRequested", value.closeRequested)
            .put("callerUid", registration?.caller?.uid ?: JSONObject.NULL)
            .put("callerPid", registration?.caller?.pid ?: JSONObject.NULL)
            .put("callerApi", registration?.caller?.api ?: JSONObject.NULL)
            .put("createVirtualDevicePermission", registration?.caller?.createVirtualDevicePermission ?: JSONObject.NULL)
            .put("serviceDescriptor", registration?.serviceLookup?.descriptor ?: JSONObject.NULL)
            .put("requestedAndroidDeviceId", registration?.original?.requestedProfile?.androidDeviceId ?: JSONObject.NULL)
            .put("targetApplicationUid", "UNOBSERVED")
            .put("registerCall", registration?.registerCall?.state?.name ?: "NOT_STARTED")
            .put("registered", registration?.registerCall?.value ?: JSONObject.NULL)
            .put("cameraIdCall", registration?.cameraIdCalls?.lastOrNull()?.state?.name ?: "NOT_STARTED")
            .put("cameraId", registration?.cameraIdCalls?.lastOrNull()?.value ?: JSONObject.NULL)
            .put("unregisterCall", registration?.unregisterCall?.state?.name ?: "NOT_STARTED")
            .put("postUnregisterId", registration?.postUnregisterId?.value ?: JSONObject.NULL)
            .put("tokenAbsenceObserved", registration?.tokenAbsenceObserved ?: false)
            .put("knownResourcesClearAtRevision", registration?.knownResourcesClearAtRevision ?: false)
            .put("registrationRevision", registration?.revision ?: JSONObject.NULL)
            .put("callbackQuiescence", value.callbackQuiescence).put("fullH", value.fullH)
            .put("sensorAlignment", "UNOBSERVED").put("localGlassesViewfinderAlignment", "UNOBSERVED")
            .put("primaryFailure", value.primaryFailure?.javaClass?.simpleName ?: JSONObject.NULL)
            .put("ownerWorkerLoopReturned", value.worker.loopReturned).put("ownerWorkerJoined", value.worker.joined)
        val inputs = org.json.JSONArray()
        value.inputs.forEach { original -> inputs.put(JSONObject()
            .put("localOriginal", System.identityHashCode(original.input)).put("streamId", original.input.streamId)
            .put("width", original.input.width).put("height", original.input.height)
            .put("pixelFormat", original.input.pixelFormat).put("closeRequested", original.closeRequested)
            .put("producerBound", original.producerBound).put("producerUseStopped", original.producerUseStopped)
            .put("surfaceReleased", original.surfaceReleased).put("resourcesClear", original.resourcesClear)
            .put("releaseFailure", original.releaseFailure?.javaClass?.simpleName ?: JSONObject.NULL)) }
        val groups = org.json.JSONArray()
        value.groups.forEach { group ->
            val decoders = org.json.JSONArray()
            group.decoders.forEach { decoder -> decoders.put(JSONObject()
                .put("localEpoch", System.identityHashCode(decoder.original)).put("stage", decoder.stage)
                .put("queuedAccessUnits", decoder.queuedAccessUnits).put("renderedOutputs", decoder.renderedOutputs)
                .put("rawEncoderPtsUs", decoder.rawPtsUs ?: JSONObject.NULL)
                .put("clockJoin", "UNOBSERVED").put("codecReleaseReturned", decoder.codecReleaseReturned)
                .put("loopReturned", decoder.loopReturned).put("joined", decoder.joined)
                .put("failure", decoder.failure?.javaClass?.simpleName ?: JSONObject.NULL)) }
            val outputs = org.json.JSONArray()
            group.fanout.targets.forEach { target -> outputs.put(JSONObject()
                .put("localInput", System.identityHashCode(target.original.lease))
                .put("admissionClosed", target.admissionClosed).put("capturedNativeCalls", target.capturedCalls)
                .put("drawReturns", target.drawReturns).put("swapReturns", target.swapReturns)
                .put("windowCreateAttempted", target.windowCreateAttempted).put("windowCreated", target.windowCreated)
                .put("glFinishReturned", target.glFinishReturned).put("pbufferRestored", target.pbufferRestored)
                .put("windowDestroyReturned", target.windowDestroyReturned).put("knownNoNativeUse", target.knownNoNativeUse)
                .put("producerUseStopped", target.producerUseStopped)) }
            val textures = org.json.JSONArray()
            group.fanout.decoders.forEach { texture -> textures.put(JSONObject()
                .put("localEpoch", System.identityHashCode(texture.original)).put("frameCallbacks", texture.frameCallbacks)
                .put("framesLatched", texture.framesLatched)
                .put("lastSurfaceTextureTimestampNanos", texture.lastTextureTimestampNanos ?: JSONObject.NULL)
                .put("timestampClockJoin", "UNOBSERVED").put("decoderUseStopped", texture.decoderUseStopped)
                .put("surfaceReleaseReturned", texture.surfaceReleaseReturned)
                .put("surfaceTextureReleaseReturned", texture.surfaceTextureReleaseReturned)
                .put("oesDeleteReturned", texture.oesDeleteReturned)) }
            groups.put(JSONObject().put("localGroup", System.identityHashCode(group.original))
                .put("useGeneration", group.use?.useGeneration ?: JSONObject.NULL)
                .put("liveInputCount", group.liveInputs.size).put("retired", group.retired)
                .put("ingress", org.json.JSONArray().also { rows -> group.ingress.forEach { rows.put(it.json()) } })
                .put("decoders", decoders).put("outputs", outputs).put("textures", textures).put("lastFanoutStage", group.fanoutEvents.lastOrNull()?.stage ?: "UNOBSERVED")
                .put("eglResourcesClear", group.fanout.nativeResourcesClear)
                .put("glLoopReturned", group.fanout.loopReturned).put("glJoined", group.fanout.joined))
        }
        data.put("inputs", inputs).put("groups", groups)
        val file = AtomicFile(File(directory, cameraStatusFileName))
        val out = file.startWrite()
        try { out.write(data.toString().toByteArray()); file.finishWrite(out) }
        catch (error: Exception) { file.failWrite(out); throw error }
    }
    private val receiverUsability = SessionUsability(context)
    private val videoPower = ProjectionVideoPower()
    @Volatile private var legacyDisplay: LegacyProjectionDisplay? = null
    @Volatile private var videoProduction = "NOT_STARTED"
    private val encoderEpochs = AtomicLong()
    private val videoPackets = AtomicLong()
    private val videoBytes = AtomicLong()
    private val videoPowerStatusLock = Any()
    @Volatile private var producingVideoEpoch = -1L
    private fun recordVideoPower() = synchronized(videoPowerStatusLock) {
        val data = JSONObject().put("ownerEpoch", ownerEpoch).put("projectionToken", projectionToken)
            .put("interactive", videoPower.interactive).put("revision", videoPower.revision)
            .put("production", videoProduction).put("encoderEpochs", encoderEpochs.get())
            .put("videoPackets", videoPackets.get()).put("videoBytes", videoBytes.get()).put("frames", frames.get())
            .put("sourceDisplayId", managedSourceDisplayId ?: scrcpyNewDisplayId ?: JSONObject.NULL)
            .put("displayPath", if (managedDisplayFactory == null) "LEGACY" else "MANAGED")
            .put("observedMonoNs", System.nanoTime())
        val file = AtomicFile(File(directory, "video-power-$projectionToken.json"))
        val out = file.startWrite()
        try { out.write(data.toString().toByteArray()); file.finishWrite(out) }
        catch (error: Exception) { file.failWrite(out); throw error }
    }
    private val preparingHidRegion = AtomicBoolean()
    private val nativeResourcesClosing = AtomicBoolean()
    // Resource work only. JNI/map/FD cleanup never occupies Function/startup/write deadlines.
    private val nativeSetup = Executors.newSingleThreadExecutor { task -> Thread(task, "eyeprojector-native-setup") }
    val panelContext = PanelContext(context.ownerEpoch, context.projectionToken)
    @Volatile private var lastScaleReportAttempt: ScaleState? = null
    private val scale = LiveScale(
        resize = { size -> writeControl(Scrcpy.resize(size)) },
        publish = { value ->
            lastScaleReportAttempt = value
            send(Frame(Wire.SCALE_STATE, value.requestId, value.bytes()))
        },
        resizePrecise = { size, requestedScale ->
            if (managedDisplayFactory == null) legacyDisplay?.resize(size) ?: writeControl(Scrcpy.resize(size))
            else {
                val original = synchronized(managedDisplayGate) { managedDisplay }
                    ?: error("Managed projection display is unavailable")
                check(running.get())
                original.resize(requestedScale)
            }
        },
    )
    @Volatile private var localListener: LocalServerSocket? = null
    private var control: LocalSocket? = null
    private val ordinaryWork = InputWork("eyeprojector-phone-mode-input")
    @Volatile private var inputTrace: PhoneInputTrace? = null
    @Volatile private var lastInputTraceStatus = JSONObject().put("enabled", false)
    fun installInputTraceConfiguration(config: PhoneInputTraceConfig?) {
        val trace = PhoneInputTrace.open(config, context, System.identityHashCode(this)) ?: return
        inputTrace = trace
        val original = trace.retain()
        ordinaryWork.whenTerminated { original?.close() }
        trace.whenTerminated { lastInputTraceStatus = trace.status(); if (inputTrace === trace) inputTrace = null }
    }
    private val inputControls = PhoneTouchDispatcher(controlLock,controlOutputLock) { control!!.outputStream.write(it) }
    @Volatile private var modeOwner: IPhoneModeOwner? = null
    @Volatile private var streamWakeSupported = false
    private val streamWake = StreamWakeDelivery()
    private var publishedMode: CoordinateModeResult? = null
    private var modePackage: String?=null
    private var modeAppObserved=false
    private fun refreshModeApp() { modePackage=launches.currentModePackage();modeAppObserved=true }

    private fun acceptsPresentation(incarnationId: String, incarnationSequence: Long, hasAttempt: Boolean,
        attachmentAttempt: Long): Boolean {
        if (!running.get()) return false
        val request = attachmentRequest ?: return !hasAttempt
        return attachmentWelcomed && hasAttempt && request.attempt == attachmentAttempt &&
            request.incarnation.id == incarnationId && request.incarnation.sequence == incarnationSequence
    }

    fun installModeOwner(owner: IPhoneModeOwner?) {
        modeOwner = owner
        owner?.onSession(context.ownerEpoch,context.projectionToken,object : IPhoneInputSession.Stub() {
            override fun active() = running.get()
            override fun acceptsPresentation(incarnationId: String, incarnationSequence: Long, hasAttempt: Boolean,
                attachmentAttempt: Long) =
                this@Session.acceptsPresentation(incarnationId, incarnationSequence, hasAttempt, attachmentAttempt)
            override fun edge(routeId: Long, typedEdge: ByteArray, regionId: String, word: Long) {
                phoneHidStampedEdge(routeId,PhoneHidEdge.from(typedEdge),regionId,word)
            }
            override fun wake(directive: ByteArray) {
                val request = runCatching { StreamWake.decode(directive) }.getOrNull() ?: return
                if (request.ownerEpoch != context.ownerEpoch) return
                inputOperation {
                    if (modeOwner === owner && streamWakeSupported &&
                        receiverUsability.snapshot().fact?.mode == ReceiverUsabilityMode.NONE)
                        send(Frame(Wire.RECEIVER_WAKE, payload = directive))
                }
            }
            override fun wakeWithResult(directive: ByteArray, incarnationId: String, incarnationSequence: Long,
                result: IPhoneWakeResult) {
                val incarnation = ReceiverIncarnation(incarnationId, incarnationSequence)
                val request = runCatching { StreamWake.decode(directive) }.getOrNull()
                fun available() = running.get() && modeOwner === owner && streamWakeSupported &&
                    request?.ownerEpoch == context.ownerEpoch && receiverUsability.snapshot().fact?.incarnation == incarnation &&
                    (attachmentRequest == null || attachmentWelcomed && attachmentRequest.incarnation == incarnation)
                if (request == null || !available()) {
                    runCatching { result.unavailable() }
                    return
                }
                inputOperation {
                    if (!available()) runCatching { result.unavailable() }
                    else streamWake.send(request, incarnation, result) {
                        send(Frame(Wire.RECEIVER_WAKE, payload = directive))
                        Log.i("EyeProjectorWake", "WIFI_SENT")
                    }
                }
            }
        })
    }
    // Back completes in this FIFO turn after PhoneInputMerger releases its emission ticket.
    // The launcher may need that ticket to finish an earlier app or Home launch.
    private var backAfterInput: (() -> Unit)? = null
    // Used only on ordinaryWork. Wake, telemetry and input retirement have no input epoch.
    private var projectedInputEpoch: Long? = null
    private fun currentProjectedInput(): Boolean {
        return running.get() && projectedInputEpoch?.let(videoPower::permits) == true
    }

    private fun inputOperation(epoch: Long? = null, action: () -> Unit) = ordinaryWork.submit {
        projectedInputEpoch = epoch
        try {
            if (running.get() && (epoch == null || currentProjectedInput())) {
                action()
                backAfterInput?.invoke()
            }
        }
        catch (error: Exception) { closeSafely(sessionFailureReason(error,control=true),error) }
        finally {
            backAfterInput = null
            projectedInputEpoch = null
        }
    }
    /** Only this FIFO invokes app persistence/foreground queries, never while holding controlLock. */
    private fun modeDecision(operation: CoordinateOperation, point: Tap? = null): CoordinateModeResult {
        check(!Thread.holdsLock(controlLock))
        val owner = modeOwner ?: throw java.io.IOException("Phone mode owner unavailable")
        if(!modeAppObserved) refreshModeApp()
        val packageName=modePackage
        val result = CoordinateModeResult.from(owner.decide(context.ownerEpoch,context.projectionToken,packageName,operation.ordinal,
            point?.x?.toDouble() ?: 0.0,point?.y?.toDouble() ?: 0.0) ?: throw java.io.IOException("Original Phone mode session retired"))
        if (publishedMode != result || result.failure != null) {
            publishedMode = result
            send(Frame(Wire.COORDINATE_STATE,payload=result.bytes()))
        }
        return result
    }
    private val coordinateInput = CoordinateInputRouter(::modeDecision,
        { currentProjectedInput() && inputControls.touch(it) },
        { currentProjectedInput() && inputControls.tap(it) },
        { currentProjectedInput() && inputControls.scroll(it) })
    private fun cancelOrdinaryInput(): Boolean { coordinateInput.cancel();return inputControls.cancel() }
    private val phoneInput = PhoneInputMerger(controlLock,SystemClock::uptimeMillis,
        ::scheduleInput,{ geometry.get() },
        coordinateInput::touch,{ coordinateInput.scroll(it) },::phoneNavigation,{ cancelOrdinaryInput() },
        { event -> if (running.get()) send(Frame(Wire.RECEIVER_INPUT,payload=event.bytes())) },{ running.get() },
        hidMode = { operation -> modeDecision(operation) },
        hidAction = { action,point ->
            val operation = when(action) {
                PhoneHidAction.TAP -> CoordinateOperation.TAP
                PhoneHidAction.BACK -> CoordinateOperation.BACK
                PhoneHidAction.SCROLL_UP -> CoordinateOperation.SCROLL_UP
                PhoneHidAction.SCROLL_DOWN -> CoordinateOperation.SCROLL_DOWN
                else -> CoordinateOperation.SNAPSHOT
            }
            point.projected && modeDecision(operation,point.target()).consumed && operation != CoordinateOperation.SNAPSHOT
        })
    private fun scheduleInput(deadline: Long, action: () -> Unit): () -> Unit {
        val epoch = projectedInputEpoch ?: return {}
        val task = timer.schedule({
            projectedInputOperation(epoch, action)
        }, (deadline - SystemClock.uptimeMillis()).coerceAtLeast(0), TimeUnit.MILLISECONDS)
        return { task.cancel(false); Unit }
    }
    private var server: java.lang.Process? = null
    private var inputThread: Thread? = null
    @Volatile private var streamThread: Thread? = null
    private var watchdog: java.util.concurrent.ScheduledFuture<*>? = null
    private val frames = AtomicLong()
    private val panelPower = SessionPanelPower(controlOutputLock, { running.get() && frames.get() > 0 }, panelContext) {
        val original = legacyDisplay
        if (original == null) control!!.outputStream.write(it) else original.physicalPanelPower(it[1] != 0.toByte())
    }
    private val touches = AtomicLong()
    private val heldTouchFrames = AtomicLong()
    private val rejectedHeldTouchFrames = AtomicLong()
    private val begin = System.nanoTime()
    private val startupStage = AtomicReference(StartupStage.CREATED)
    private val childStartedMs = AtomicLong(-1)
    private val firstVideoFrameMs = AtomicLong(-1)
    private val lastPingNs = AtomicLong()
    private val lastPongNs = AtomicLong()
    private val lastWriteChannel = AtomicLong(-1)
    private val scid = SecureRandom().nextInt(Int.MAX_VALUE)
    private val launches = ProjectedAppLaunch("$projectionToken:scrcpy-%08x".format(scid),
        PlatformProjectionLaunch(context = homeContext ?: context), context) {
        phoneInput.invalidateForLaunch()
    }
    private fun phoneNavigation(action: Navigation, size: Geometry) {
        val epoch = projectedInputEpoch ?: return
        if (!currentProjectedInput()) return
        val receipt = receiveUserControl()
        val originalControl = SessionInputReceipt { videoPower.permits(epoch) && receipt.current() }
        val originalSource = receiverUsability.snapshot().fact
        if (action == Navigation.BACK && coordinateInput.back()) return
        when (action) {
            Navigation.BACK -> backAfterInput = { finishBack(size, originalControl, originalSource) }
            Navigation.HOME, Navigation.CONTEXTUAL_HOME -> launches.contextualHome(
                { commitUserControl(originalControl, originalSource) },
                { currentUserControl(originalControl, originalSource) })
        }
    }

    private fun finishBack(size: Geometry, original: SessionInputReceipt, source: ReceiverUsability?) {
        if (!currentUserControl(original, source)) return
        val onGrid = launches.observeGrid() ?: return
        if (!currentUserControl(original, source) || !commitUserControl(original, source) ||
            !currentUserControl(original, source)) return
        if (onGrid) {
            if (source != null) {
                send(Frame(Wire.RECEIVER_INPUT, payload = ReceiverInput(ReceiverInputKind.PANEL, source.inputRevision).bytes()))
            }
        } else inputControls.navigate(Navigate(Navigation.BACK, size))
    }

    private fun commitUserControl(original: SessionInputReceipt,
        source: ReceiverUsability?): Boolean {
        fun current(): Boolean {
            val now = receiverUsability.snapshot().fact
            return running.get() && if (source == null) now == null else now != null &&
                now.ownerEpoch == source.ownerEpoch && now.incarnation == source.incarnation &&
                now.inputRevision == source.inputRevision && now.mode == source.mode
        }
        if (!current() || !original.current()) return false
        return phoneInput.nativeAction {
            if (!current()) false else {
                cancelOrdinaryInput()
                current() && original.current()
            }
        }
    }

    private fun currentUserControl(original: SessionInputReceipt,
        source: ReceiverUsability?): Boolean {
        val current=receiverUsability.snapshot()
        val fact=current.fact
        return running.get()&&!current.retired&&original.current()&&
            (if(source==null)fact==null else fact!=null&&fact.ownerEpoch==source.ownerEpoch&&fact.incarnation==source.incarnation&&
                fact.inputRevision==source.inputRevision&&fact.mode==source.mode)
    }
    private val tlsProtocol = peer.session.protocol
    private val localAddress = peer.localAddress.hostAddress
    private val localPort = peer.localPort
    private val peerAddress = peer.inetAddress.hostAddress
    private val peerPort = peer.port

    fun owns(socket: SSLSocket): Boolean = peer === socket

    fun markSuperseded() {
        superseded = true
        running.set(false)
        videoPower.retire()
    }

    /** Nothing here touches the shared display. The attachment lane drains the original first. */
    fun interruptTransport() {
        if (!managedTransportRetired) {
            runCatching { peer.close() }
            runCatching { localListener?.close() }
        }
    }

    fun attachmentCleanupFailed(): Boolean = managedTransportRetired && (cameraRetirementFailed || inputRetirementFailed)
    fun readyForAttachment(): Boolean = managedTransportRetired && managedMediaCloseObserved && heldInputRetired && !inputRetirementFailed
    fun terminalAttachment(): Boolean = workspaceFailure || attachmentCleanupFailed() ||
        (!superseded && stopReason == SessionStopReason.CONTROL_END)

    fun transferDisplayTo(successor: Session) {
        synchronized(managedDisplayGate) {
            successor.managedDisplay = managedDisplay
            successor.legacyDisplay = legacyDisplay
            successor.managedPlatformStage = managedPlatformStage
            successor.managedDeviceId = managedDeviceId
            successor.managedSourceDisplayId = managedSourceDisplayId
            successor.scrcpyNewDisplayId = scrcpyNewDisplayId
            successor.sourceLayoutPrepared = sourceLayoutPrepared
            successor.workspaceHomeRequested = workspaceHomeRequested
            successor.managedDisplayState = managedDisplayState
            managedDisplay?.observeFrom(successor::observeManagedProjection)
            managedDisplay = null
            legacyDisplay = null
        }
    }

    fun closeAfterAttachmentError(error: Exception) {
        if (!superseded && running.get() && startupStage.get() != StartupStage.RECEIVER_POWER)
            workspaceFailure = true
        closeSafely(sessionFailureReason(error, control = false), error)
    }

    fun finishAttachment() {
        closeSafely(if (superseded) SessionStopReason.REPLACED else SessionStopReason.VIDEO_END)
        if (cleanupFailure.get() != null) workspaceFailure = true
        try {
            managedDisplay?.videoActive(false)
            legacyDisplay?.videoActive(false)
            videoProduction = "DETACHED"
            runCatching { recordVideoPower() }
        } catch (_: Exception) {
            workspaceFailure = true
        } finally {
            managedTransportRetired = true
            tryReleaseManagedDisplay(cameraMediaOwner.snapshot())
        }
    }

    fun requestScale(id: Long, value: Double, streamRequest: Boolean = false): ScaleState {
        if (!running.get()) return LiveScale.unavailable(id, value)
        val original = receiveUserControl()
        if (!consumeUserControl(original)) return LiveScale.unavailable(id, value)
        val source = receiverUsability.snapshot().fact
        return try { scale.request(id, value, publishUnavailable = streamRequest, effects = LiveScale.RequestEffects(
            current = { currentUserControl(original, source) },
            beforePublish = { commitUserControl(original, source) },
            publish = { state -> sendScaleOriginal(state, original, source) },
            resize = { size, requested -> resizeOriginal(size, requested, original, source) },
        )) }
        catch (error: Exception) {
            closeSafely(sessionFailureReason(error, control = true), error)
            LiveScale.unavailable(id, value)
        }
    }
    @Synchronized private fun sendScaleOriginal(value: ScaleState,
        original: SessionInputReceipt,
        source: ReceiverUsability?): Boolean {
        if (!currentUserControl(original, source)) return false
        lastScaleReportAttempt = value
        send(Frame(Wire.SCALE_STATE, value.requestId, value.bytes()))
        return true
    }

    private fun resizeOriginal(size: Geometry, requested: Double,
        original: SessionInputReceipt,
        source: ReceiverUsability?) {
        val display = if (managedDisplayFactory == null) null else synchronized(managedDisplayGate) { managedDisplay }
        synchronized(controlOutputLock) {
            if (!currentUserControl(original, source)) return
            if (managedDisplayFactory == null) legacyDisplay?.resize(size) ?: control!!.outputStream.write(Scrcpy.resize(size))
            else checkNotNull(display) { "Managed projection display is unavailable" }.resize(requested)
        }
    }

    fun scaleState(): ScaleState = if (running.get()) scale.state() else LiveScale.unavailable()

    fun projectionContext(): ProjectionContext = if (running.get()) context else ProjectionContext()
    fun recognizeUserInput(): Boolean = running.get()
    fun receiveUserControl(): SessionInputReceipt {
        val source = receiverUsability.snapshot().fact
        return SessionInputReceipt {
            val now=receiverUsability.snapshot().fact
            running.get() && (if(source == null) now == null else now != null &&
                now.ownerEpoch == source.ownerEpoch && now.incarnation == source.incarnation &&
                now.inputRevision == source.inputRevision && now.mode == source.mode)
        }
    }
    fun stopReceipt(): SessionInputReceipt? =
        if (resumable && !recognizeUserInput()) null else receiveUserControl()
    override fun consumeUserControl(): Boolean = running.get()
    fun consumeUserControl(original: SessionInputReceipt): Boolean = original.current()
    override fun receiverUsability(): SessionUsabilitySnapshot = receiverUsability.snapshot()
    override fun launchApp(requestId: Long, packageName: String): ProjectionDisplayState {
        val original = receiveUserControl()
        val source = receiverUsability.snapshot().fact
        return launches.launch(requestId,packageName,commitOriginal={commitUserControl(original,source)},
            currentOriginal={currentUserControl(original,source)})
    }
    override fun projectionDisplayState(): ProjectionDisplayState = launches.snapshot(observe = true)
    private fun projectedInputOperation(epoch: Long = videoPower.epoch, action: () -> Unit) {
        inputOperation(epoch, action)
    }

    override fun phoneHidEdge(routeId: Long,edge: PhoneHidEdge) = projectedInputOperation {
        if(edge.phase == PhoneHidPhase.DOWN && edge.repeatCount == 0) refreshModeApp()
        if (currentProjectedInput()) phoneInput.edge(routeId,edge)
    }
    override fun phoneHidSnapshot(): com.code2hack.eyeprojector.directhost.activation.snapshot.NativeSnapshotDescriptor? {
        if (running.get() && receiverUsability.needsRegion()) prepareHidRegionAsync()
        return receiverUsability.descriptor()
    }
    override fun phoneHidStampedEdge(routeId: Long,edge: PhoneHidEdge,regionId: String,word: Long) = projectedInputOperation {
        if(edge.phase == PhoneHidPhase.DOWN && edge.repeatCount == 0) refreshModeApp()
        if (!currentProjectedInput()) return@projectedInputOperation
        phoneInput.stampedEdge(routeId,edge,
            { point,source -> receiverUsability.acceptsContext(regionId,word,point,source) }) { point,source ->
            if (!edge.action.isRaw) receiverUsability.acceptsContext(regionId,word,point,source)
            else receiverUsability.accepts(regionId,word,point,source)
        }
    }
    private fun prepareHidRegion() {
        // Normal producer is package-loaded ShizukuHostService(Context) -> inline Bridge -> Session.
        // Standalone app_process loading is not assumed to have the APK native-library route.
        try { if (running.get()) receiverUsability.prepareRegion() }
        catch (_: LinkageError) { /* Unestablished descriptor remains UNKNOWN; never forge NONE. */ }
        catch (_: Exception) { /* A later original setup request can retry without another key. */ }
        finally { receiverUsability.closeRetiredRegions() }
    }
    private fun prepareHidRegionAsync() {
        if (nativeResourcesClosing.get()) return
        if (!preparingHidRegion.compareAndSet(false, true)) return
        try { nativeSetup.execute { try { prepareHidRegion() } finally { preparingHidRegion.set(false) } } }
        catch (_: java.util.concurrent.RejectedExecutionException) { preparingHidRegion.set(false) }
    }
    private fun beginStartup(): java.util.concurrent.ScheduledFuture<*> {
        val deadline = timer.schedule({
            if (resumable && running.get() &&
                startupStage.get() !in setOf(StartupStage.RECEIVER_POWER, StartupStage.VIDEO_STREAM)) workspaceFailure = true
            closeSafely(SessionStopReason.STARTUP_DEADLINE)
        }, 8, TimeUnit.SECONDS)
        prepareHidRegionAsync()
        return deadline
    }
    private fun checkWriteDeadline() {
        val attempt = writes.active.get() ?: return
        val decisionNs = System.nanoTime()
        if (decisionNs - attempt.startedMonoNs > 2_000_000_000L)
            closeSafely(SessionStopReason.WRITE_DEADLINE, trigger = attempt, decisionNs = decisionNs)
    }
    private fun retireNativeResources() {
        receiverUsability.retire()
        if (nativeResourcesClosing.compareAndSet(false, true)) {
            // No wait/join, including when an original load/map/descriptor operation is blocked.
            nativeSetup.execute { receiverUsability.closeResources() }
            nativeSetup.shutdown()
        }
    }

    fun requestPanelOff(id: Long): PanelPowerState {
        val original = receiveUserControl()
        if (!consumeUserControl(original)) return PanelPowerState.unavailable(id, panelContext)
        val result = panelPower.requestOff(id) { consumeUserControl(original) }
        if (result.off == PanelSubmission.FAILED) {
            close(SessionStopReason.CONTROL_IO)
            return panelPower.state()
        }
        return result
    }

    fun panelState(): PanelPowerState = panelPower.state()

    private fun writeControl(payload: ByteArray) = synchronized(controlOutputLock) {
        check(running.get())
        control!!.outputStream.write(payload)
    }

    @Synchronized private fun send(frame: Frame): Boolean {
        check(running.get())
        if ((frame.channel == Wire.GEOMETRY || frame.channel == Wire.VIDEO) &&
            !videoPower.permits(producingVideoEpoch)) return false
        val attempt = writes.begin(frame.channel, frame.payload.size)
        lastWriteChannel.set(frame.channel.toLong())
        var failure: Throwable? = null
        try {
            Wire.writeFrame(output, frame)
            if (frame.channel == Wire.VIDEO) {
                videoPackets.incrementAndGet()
                videoBytes.addAndGet(frame.payload.size.toLong())
            }
            if (frame.channel == Wire.PONG) lastPongNs.set(System.nanoTime())
        } catch (error: Throwable) {
            failure = error
            if (firstCloseRequest.get() == null) primaryFailure.compareAndSet(null, error)
            throw error
        } finally {
            writes.complete(attempt, failure)
            if (failure != null || firstCloseRequest.get()?.write === attempt) runCatching {
                Log.w("EyeProjectorTransport", "write_completion ${writeObservation(attempt)}")
            }
        }
        return true
    }

    private fun failureCategory(error: Throwable?): String = when (error) {
        null -> "NONE"
        is EOFException -> "EOF"
        is SocketTimeoutException -> "TIMEOUT"
        is IOException -> "IO"
        is InterruptedException -> "INTERRUPTED"
        else -> "INTERNAL"
    }

    private fun writeObservation(attempt: ProjectionWriteAttempt?): JSONObject {
        if (attempt == null) return JSONObject().put("observed", false)
        val completion = attempt.completion.get()
        return JSONObject().put("observed", true).put("attemptId", attempt.id)
            .put("channel", attempt.channel).put("payloadBytes", attempt.bytes)
            .put("startedMonoNs", attempt.startedMonoNs).put("writerId", attempt.writerId)
            .put("writerName", attempt.writerName).put("completedMonoNs", completion?.endedMonoNs ?: JSONObject.NULL)
            .put("outcome", if (completion == null) "PENDING" else if (completion.failure == null) "RETURNED" else "FAILED")
            .put("failureCategory", failureCategory(completion?.failure))
    }

    private fun closeObservation(request: CloseRequest): JSONObject = JSONObject()
        .put("reason", request.reason.name).put("requestedMonoNs", request.requestedMonoNs)
        .put("uptimeMs", request.uptimeMs).put("write", writeObservation(request.write))
        .put("writeOutcomeAtRequest", request.completionAtRequest?.let { if (it.failure == null) "RETURNED" else "FAILED" } ?: "PENDING")
        .put("writeCompletedAtRequestMonoNs", request.completionAtRequest?.endedMonoNs ?: JSONObject.NULL)
        .put("writeAgeMs", request.write?.let { (request.requestedMonoNs - it.startedMonoNs) / 1_000_000 } ?: 0)
        .put("primaryFailureCategory", failureCategory(request.primary))
        .put("lastWriteChannel", request.lastChannel).put("lastPingMonoNs", request.lastPing)
        .put("lastPongMonoNs", request.lastPong).put("controlState", request.controlState?.name ?: JSONObject.NULL)
        .put("streamState", request.streamState?.name ?: JSONObject.NULL)

    private fun closeWrite(error: Throwable? = null): ProjectionWriteAttempt? {
        val failed = writes.failed.get()
        val cause = failed?.completion?.get()?.failure
        // A different writer can enter send after the failing writer releases its monitor.
        // Bind error-driven close to the original failed attempt rather than that newer write.
        if (cause != null && (cause === error || cause === primaryFailure.get())) return failed
        return writes.active.get() ?: failed
    }

    private fun closeSafely(reason: SessionStopReason, error: Throwable? = null,
        trigger: ProjectionWriteAttempt? = closeWrite(error), decisionNs: Long = System.nanoTime()) {
        try { closeObserved(reason, error, trigger, decisionNs) }
        catch (cleanup: Throwable) {
            cleanupFailure.compareAndSet(null, cleanup)
            runCatching { Log.w("EyeProjectorTransport", "cleanup_failure reason=${firstCloseRequest.get()?.reason} category=${failureCategory(cleanup)} primaryCategory=${failureCategory(primaryFailure.get())}") }
        }
    }

    fun run() {
        val socketName = "scrcpy_%08x".format(scid)
        streamThread = Thread.currentThread()
        // Reverse local sockets avoid a retry race. These AF_UNIX sockets are never network listeners.
        val local = synchronized(resources) {
            check(running.get())
            LocalServerSocket(socketName).also { localListener = it }
        }
        startupStage.set(StartupStage.RECEIVER_POWER)
        val startup = beginStartup() // Deadline is armed before asynchronous native work can block.
        try {
            runStream(local, startup)
        } finally {
            startup.cancel(false)
        }
    }

    private fun runStream(local: LocalServerSocket, startup: java.util.concurrent.ScheduledFuture<*>) {
        sendWelcome()
        val initialPower = Wire.readFrame(input)
        require(initialPower.channel == Wire.RECEIVER_POWER && initialPower.stamp == 0L)
        observeReceiverPower(ReceiverPower.from(initialPower.payload))
        if (managedDisplayFactory != null) startupStage.set(StartupStage.CREATE_MANAGED_DISPLAY)
        val source = managedDisplay ?: createManagedDisplay()
        if (source != null) inputControls.bindMotionTarget(ManagedProjectionInput(source))
        val legacy = if (source == null) legacyDisplay ?: run {
            startupStage.set(StartupStage.CREATE_LEGACY_DISPLAY)
            synchronized(managedDisplayGate) {
                check(running.get() && !managedDisplayCloseRequested)
                managedDisplayCreating = true
            }
            try {
                useCapture {
                    LegacyProjectionDisplay.create(jar) { original ->
                        synchronized(managedDisplayGate) { legacyDisplay = original }
                    }.also { scrcpyNewDisplayId = it.sourceDisplayId }
                }
            } finally {
                synchronized(managedDisplayGate) { managedDisplayCreating = false }
                tryReleaseManagedDisplay(cameraMediaOwner.snapshot())
            }
        } else null
        check(running.get()) { "Session stopped during display creation" }
        if (legacy != null) inputControls.bindMotionTarget(legacy.input { control!!.outputStream.write(it) })
        val sourceId = source?.sourceDisplayId ?: checkNotNull(legacy).sourceDisplayId
        val command = ShellMain.videoControlCommand(scid, sourceId)
        // Stock cleanup unlinks its own CLASSPATH JAR. Keep the pinned master for
        // reconnects and let each stock session consume its own verified copy.
        val sessionJar = File(directory, "scrcpy-%08x.jar".format(scid))
        startupStage.set(StartupStage.COPY_JAR)
        ShellMain.copySessionJar(jar, sessionJar)
        startupStage.set(StartupStage.START_SERVER)
        synchronized(resources) {
            check(running.get())
            server = ProcessBuilder(command).apply {
                environment()["CLASSPATH"] = sessionJar.absolutePath
                redirectErrorStream(true); redirectOutput(File(directory, "scrcpy-%08x.log".format(scid)))
            }.start()
        }
        childStartedMs.set((System.nanoTime() - begin) / 1_000_000)
        if (!running.get()) { server!!.destroyForcibly(); error("Session stopped during startup") }
        // EyeProjector owns both capture paths. The pinned child opens only its local control lane.
        startupStage.set(StartupStage.ACCEPT_CONTROL)
        local.accept().also { accepted -> synchronized(resources) {
            if (!running.get()) { accepted.close(); error("Session stopped") }
            control = accepted
        } }
        local.close()
        synchronized(resources) { localListener = null }
        watchdog = timer.scheduleWithFixedDelay(::checkWriteDeadline, 250, 250, TimeUnit.MILLISECONDS)
        if (glassesCamera) {
            if (source == null) cameraMediaOwner.startRegistration()
            else cameraMediaOwner.startRegistration(PhoneCameraProfile(cameraProfile.streams,
                android.companion.virtualcamera.LensFacing.BACK, cameraProfile.sensorOrientation, source.deviceId))
        }
        if (source != null && !sourceLayoutPrepared) {
            // This display already exists. Give it real app content before waiting for
            // encoder metadata; an empty managed display may not produce the first frame.
            useCapture { source.prepareInitialLayout() }
            sourceLayoutPrepared = true
        }
        inputThread = Thread(::readControls, "eyeprojector-control").apply { start() }
        startupStage.set(StartupStage.VIDEO_STREAM)
        var reason = SessionStopReason.VIDEO_END
        var failure: Exception? = null
        var launched = false
        try {
            while (running.get()) {
                if (videoPower.takePause() || !videoPower.interactive) {
                    produceVideo(false)
                    videoProduction = "PAUSED"
                    // An asleep peer legitimately has no initial video frame.
                    startup.cancel(false)
                    runCatching { recordVideoPower() }
                    if (!videoPower.awaitWake() || !running.get()) break
                }
                val powerEpoch = videoPower.epoch
                producingVideoEpoch = powerEpoch
                produceVideo(true)
                if (!launched && running.get()) {
                    launched = true
                    launches.initialize(sourceId, openHome = !workspaceHomeRequested)
                    workspaceHomeRequested = true
                }
                if (videoProduction != "ACTIVE") {
                    encoderEpochs.incrementAndGet(); videoProduction = "ACTIVE"
                    runCatching { recordVideoPower() }
                }
                val currentVideo: () -> Boolean = { running.get() && videoPower.permits(powerEpoch) }
                val record = if (source != null) {
                    when (val next = useCapture { source.readRecord(currentVideo) }) {
                        null -> continue
                        is ManagedProjectionDisplay.Read.Layout -> {
                            val videoGeometry = geometry.get()
                            if (videoGeometry != null) {
                                scale.observeManagedLayout(next.source.layout, this) {
                                    inputControls.geometry(videoGeometry)
                                }
                            }
                            runCatching { recordManagedProjection() }
                            continue
                        }
                        is ManagedProjectionDisplay.Read.Video -> next.record
                    }
                } else useCapture { legacy!!.readRecord(currentVideo) } ?: continue
                if (!currentVideo()) continue
                when (record) {
                    is ScrcpyRecord.Session -> {
                        startup.cancel(false)
                        val layout = source?.layoutGeometry() ?: record.geometry
                        scale.observe(record, this, managedResize = source != null, observedGeometry = layout) {
                            synchronized(controlOutputLock) {
                                inputControls.geometry(record.geometry)
                                geometry.set(record.geometry)
                            }
                            send(Frame(Wire.GEOMETRY, videoPower.revision, record.geometry.bytes()))
                        }
                        if (source != null) runCatching { recordManagedProjection() }
                    }
                    is ScrcpyRecord.Packet -> {
                        if (send(Frame(Wire.VIDEO, record.stamp, record.data)) &&
                            !record.config && frames.incrementAndGet() == 1L) {
                            firstVideoFrameMs.set((System.nanoTime() - begin) / 1_000_000)
                            firstFrame(this)
                        }
                    }
                }
            }
        } catch (error: Exception) {
            reason = sessionFailureReason(error, control = false)
            failure = error
            throw error
        } finally {
            if (failure == null) close(if (superseded) SessionStopReason.REPLACED else reason) else closeSafely(reason, failure)
            runCatching { recordVideoPower() }
        }
    }

    private fun sendWelcome() {
        writeStreamWelcome(peer, output)
        attachmentWelcomed = true
    }

    private fun produceVideo(active: Boolean) = useCapture {
        managedDisplay?.videoActive(active)
        legacyDisplay?.videoActive(active)
    }

    private inline fun <T> useCapture(operation: () -> T): T = try { operation() }
    catch (error: Exception) {
        workspaceFailure = true
        throw error
    }

    /** Actual authenticated control consumer, shared by the reader and composition checks. */
    private fun readControls() {
    var reason = SessionStopReason.CONTROL_END
    var failure: Exception? = null
    try {
        while (running.get()) {
            val frame = Wire.readFrame(input)
            if (!receiveControl(frame)) break
        }
    } catch (error: Exception) { reason = sessionFailureReason(error, control = true); failure = error }
    finally { closeSafely(reason, failure) }
    }

    private fun receiveControl(frame: Frame): Boolean {
        if (!running.get()) return false
        val trace = inputTrace
        if (frame.channel in setOf(Wire.TAP,Wire.TOUCH,Wire.SCROLL,Wire.PASSIVE_SCROLL,Wire.NAVIGATE,
                Wire.MODE_CYCLE,Wire.HEAD_POINTER)) {
            projectedInputOperation {
                val newControl=frame.channel != Wire.HEAD_POINTER && frame.channel != Wire.PASSIVE_SCROLL &&
                    (frame.channel != Wire.TOUCH || Touch.from(frame.payload).phase == Touch.Phase.DOWN)
                if(newControl) refreshModeApp()
                if (!currentProjectedInput()) return@projectedInputOperation
                if (trace == null) receiveControlBody(frame) else trace.withFrame(frame) { receiveControlBody(frame) }
            }
            return true
        }
        return if (trace == null) receiveControlBody(frame) else trace.withFrame(frame) { receiveControlBody(frame) }
    }

    private fun receiveControlBody(frame: Frame): Boolean {
        when (frame.channel) {
            Wire.RECEIVER_POWER -> {
                require(frame.stamp == 0L)
                observeReceiverPower(ReceiverPower.from(frame.payload))
            }
            Wire.PING -> { lastPingNs.set(System.nanoTime()); pongLane.submit(frame.stamp); inputOperation { refreshModeApp();modeDecision(CoordinateOperation.SNAPSHOT) } }
            Wire.SCALE_REQUEST -> {
                requestScale(frame.stamp, ScaleRequest.from(frame.payload).scale, streamRequest = true)
            }
            Wire.TAP -> {
                val arrived = SystemClock.uptimeMillis()
                Log.i("EyeProjectorInput", "wire_tap stage=arrival uptimeMs=$arrived tid=${Process.myTid()}")
                try {
                    val tap = Tap.from(frame.payload)
                    if (tap.geometry == geometry.get()) {
                        if (phoneInput.nativeAction { coordinateInput.tap(tap) }) touches.incrementAndGet()
                    }
                } finally {
                    val returned = SystemClock.uptimeMillis()
                    Log.i("EyeProjectorInput", "wire_tap stage=merger_return uptimeMs=$returned elapsedMs=${returned - arrived} tid=${Process.myTid()}")
                }
            }
            Wire.SCROLL -> {
                val scroll = Scroll.from(frame.payload)
                if (scroll.target.geometry == geometry.get()) phoneInput.nativeAction { coordinateInput.scroll(scroll) }
            }
            Wire.PASSIVE_SCROLL -> {
                val scroll = Scroll.from(frame.payload)
                if (scroll.target.geometry == geometry.get()) phoneInput.passiveAction { coordinateInput.scroll(scroll,passive=true) }
            }
            Wire.NAVIGATE -> {
                val navigate = Navigate.from(frame.payload)
                if (navigate.geometry == geometry.get()) {
                    if (navigate.action == Navigation.BACK) phoneInput.nativeAction { phoneNavigation(navigate.action,navigate.geometry); true }
                    else phoneNavigation(navigate.action, navigate.geometry)
                }
            }
            Wire.TOUCH -> {
                val arrived = SystemClock.uptimeMillis()
                val touch = Touch.from(frame.payload)
                val timed = touch.phase != Touch.Phase.MOVE
                if (timed) Log.i("EyeProjectorInput", "wire_touch phase=${touch.phase} contact=${touch.contactId} stage=arrival uptimeMs=$arrived tid=${Process.myTid()}")
                try {
                    if (phoneInput.nativeTouch(touch)) heldTouchFrames.incrementAndGet()
                    else rejectedHeldTouchFrames.incrementAndGet()
                } finally {
                    if (timed) {
                        val returned = SystemClock.uptimeMillis()
                        Log.i("EyeProjectorInput", "wire_touch phase=${touch.phase} contact=${touch.contactId} stage=merger_return uptimeMs=$returned elapsedMs=${returned - arrived} tid=${Process.myTid()}")
                    }
                }
            }
            Wire.RECEIVER_USABILITY -> {
                val fact = ReceiverUsability.from(frame.payload)
                if (receiverUsability.publish(fact)) {
                    if (frame.stamp == Wire.STREAM_WAKE_CAPABILITY || frame.stamp < 0) streamWakeSupported = true
                    if (videoPower.interactive) streamWake.observe(fact, frame.stamp)
                }
                if (receiverUsability.needsRegion()) prepareHidRegionAsync()
            }
            Wire.HEAD_POINTER -> {
                val point = HeadPointerState.from(frame.payload)
                val original = receiverUsability.snapshot().fact
                phoneInput.pointer(point, original) { receiverUsability.acceptsPointer(original, point) }
            }
            Wire.MODE_CYCLE -> {
                require(frame.payload.isEmpty())
                phoneInput.nativeAction { cancelOrdinaryInput();modeDecision(CoordinateOperation.CYCLE);true }
            }
            Wire.CAMERA_PROGRESS -> { require(frame.stamp == 0L); cameraRoles.observeProgress(CameraFeed.readProgress(frame.payload)) }
            Wire.END -> return false
            else -> error("Unsupported control")
        }
        return true
    }

    private fun observeReceiverPower(fact: ReceiverPower) {
        if (!videoPower.observe(fact)) return
        receiverUsability.powerChanged(fact.interactive)
        if (!fact.interactive) {
            if (receiverUsability.needsRegion()) prepareHidRegionAsync()
            inputOperation { phoneInput.invalidate(); phoneInput.sourceLost() }
        }
    }

    override fun close() = close(SessionStopReason.OWNER_CLOSE)

    fun close(reason: SessionStopReason) = closeObserved(reason, null, closeWrite(), System.nanoTime())

    private fun closeObserved(reason: SessionStopReason, error: Throwable?, trigger: ProjectionWriteAttempt?, decisionNs: Long) {
        if (error != null && firstCloseRequest.get() == null) primaryFailure.compareAndSet(null, error)
        val request = CloseRequest(reason, decisionNs, SystemClock.uptimeMillis(), trigger,
            trigger?.completion?.get(), primaryFailure.get(), lastWriteChannel.get(), lastPingNs.get(), lastPongNs.get(),
            inputThread?.state, streamThread?.state)
        if (firstCloseRequest.compareAndSet(null, request)) {
            // Capture the request and exact watchdog attempt before retirement can finish a write.
            runCatching {
                val ageMs = request.write?.let { (request.requestedMonoNs - it.startedMonoNs) / 1_000_000 } ?: 0
                Log.w("EyeProjectorTransport", "first_close reason=${request.reason} uptimeMs=${request.uptimeMs} lastWriteChannel=${request.lastChannel} writeAgeMs=$ageMs lastPingMonoNs=${request.lastPing} lastPongMonoNs=${request.lastPong} controlState=${request.controlState} streamState=${request.streamState} observation=${closeObservation(request)}")
            }
        }
        running.set(false)
        streamWake.retire()
        videoPower.retire()
        pongLane.retire()
        cameraMediaOwner.requestClose(CameraEndReason.PROJECTION_CLOSED)
        if (!resumable) endWorkspace()
        retireCamera() // Actual VDM destruction, when requested, follows camera retirement.
        cameraRoles.retireAll(CameraEndReason.PROJECTION_CLOSED)
        retireNativeResources() // Terminal store precedes resource/deadline/stock cleanup; never joins setup.
        try { release.close {
        ordinaryWork.close()
        val stopStartedMs = (System.nanoTime() - begin) / 1_000_000
        val lastStartupStage = startupStage.get()
        val phases = JSONObject()
        var peerInputShutdownReturned: Boolean? = null
        var peerCloseReturned: Boolean? = null
        var childRelease: OwnedChildReleaseObservation? = null
        fun phase(name: String, operation: () -> Unit) {
            val start = System.nanoTime()
            try { operation() } finally { phases.put(name, (System.nanoTime() - start) / 1_000_000) }
        }
        watchdog?.cancel(false)
        // Stop/reap only this Session's fixed launch/query helper before transport release.
        val launchRelease = runCatching { launches.close() }
        synchronized(resources) {
            phase("peerInputShutdownMs") { peerInputShutdownReturned = runCatching { peer.shutdownInput() }.isSuccess }
            phase("peerCloseMs") { peerCloseReturned = runCatching { peer.close() }.isSuccess }
            phase("localListenerCloseMs") { runCatching { localListener?.close() } }
            // Reuse the bounded held-release turn: a stuck writer must not prevent socket/child release.
            phase("inputAndPanelReleaseMs") {
                val originalObservation = inputTrace?.retain()
                HeldInputRelease.beforeTransportClose {
                    try {
                        try { phoneInput.sourceLost() }
                        finally {
                            try {
                                if (resumable) heldContactRetirement = inputControls.retireForAttachment()
                                else inputControls.close()
                            } finally { panelPower.close() }
                        }
                    } finally {
                        originalObservation?.close()
                        heldInputRetired = true
                        if (resumable) attachmentChanged()
                    }
                }
                if (resumable && heldContactRetirement == PhoneTouchDispatcher.Retirement.UNCONFIRMED)
                    inputRetirementFailed = true
            }

            phase("controlCloseMs") { runCatching { control?.close() } }
            phase("childReleaseMs") { server?.let { process ->
                childRelease = OwnedChildRelease.release(process)
            } }
            // Stock has no touch reply. A queued CANCEL only qualifies if the original
            // control process drains the stream to EOF and exits without a signal.
            if (resumable && legacyDisplay != null && heldContactRetirement == PhoneTouchDispatcher.Retirement.CANCELED &&
                (childRelease?.steps?.firstOrNull()?.returned != true || runCatching { server?.exitValue() }.getOrNull() != 0))
                inputRetirementFailed = true
        }
        val data = JSONObject().put("audio", "system-bluetooth").put("state", "SESSION_STOPPED").put("frames", frames.get()).put("touches", touches.get())
            .put("heldTouchFrames", heldTouchFrames.get()).put("rejectedHeldTouchFrames", rejectedHeldTouchFrames.get())
            .put("elapsedMs", (System.nanoTime() - begin) / 1_000_000).put("serverAlive", server?.isAlive ?: false)
            .put("stopReason", stopReason.name).put("startupStage", lastStartupStage.name).put("stopStartedMs", stopStartedMs)
            .put("childStartedMs", childStartedMs.get()).put("firstVideoFrameMs", firstVideoFrameMs.get())
            .put("closePhases", phases).put("lastPingMonoNs", lastPingNs.get()).put("lastPongMonoNs", lastPongNs.get())
            .put("peerInputShutdownReturned", peerInputShutdownReturned ?: JSONObject.NULL)
            .put("peerCloseReturned", peerCloseReturned ?: JSONObject.NULL)
            .put("heldContactRetirement", heldContactRetirement.name.takeIf { resumable } ?: JSONObject.NULL)
            .put("inputRetirementFailed", inputRetirementFailed)
            .put("panelPower", panelPowerJson(panelPower.state()))
            .put("lastWriteChannel", lastWriteChannel.get()).put("writeStartedMonoNs", writes.active.get()?.startedMonoNs ?: 0L)
            .put("firstClose", firstCloseRequest.get()?.let(::closeObservation) ?: JSONObject.NULL)
            .put("primaryFailureCategory", failureCategory(primaryFailure.get()))
            .put("cleanupFailureCategory", failureCategory(cleanupFailure.get()))
            .put("pongWorkerTerminated", pongLane.terminated)
            .put("childRelease", childRelease?.let { observation -> JSONObject()
                .put("initiallyInterrupted", observation.initiallyInterrupted)
                .put("steps", org.json.JSONArray().also { steps -> observation.steps.forEach { step ->
                    steps.put(JSONObject().put("stage", step.stage).put("elapsedNanos", step.elapsedNanos)
                        .put("returned", step.returned).put("interruptions", step.interruptions)
                        .put("failureCategory", failureCategory(step.failure)))
                } }) } ?: JSONObject.NULL)
            .put("tls", tlsProtocol).put("localAddress", localAddress).put("localPort", localPort)
            .put("peerAddress", peerAddress).put("peerPort", peerPort).put("scid", "%08x".format(scid))
        // A single sampled report attempt; never wait for the scale transaction during release.
        val scaleState = lastScaleReportAttempt
        data.put("scaleSnapshotBasis", if (scaleState == null) "UNKNOWN_BEFORE_FIRST_REPORT" else "LAST_KNOWN_REPORT_ATTEMPT")
            .put("finalAppliedScaleVerified", false)
            .put("scaleStatus", scaleState?.status?.name ?: "UNKNOWN")
            .put("scaleRequestId", scaleState?.requestId ?: JSONObject.NULL)
            .put("requestedScale", scaleState?.requested?.takeIf { it.isFinite() } ?: JSONObject.NULL)
            .put("observedWidth", scaleState?.observed?.width ?: JSONObject.NULL)
            .put("observedHeight", scaleState?.observed?.height ?: JSONObject.NULL)
            .put("appliedScale", scaleState?.observed?.let(LayoutScale::applied) ?: JSONObject.NULL)
        val displayState = launches.snapshot()
        data.put("displayGeneration", displayState.generation).put("projectionDisplayId", displayState.displayId ?: JSONObject.NULL)
            .put("launchStatus", displayState.status.name).put("launchHelperReleased", launchRelease.isSuccess)
            .put("managedProjection", managedProjectionStatus())
        File(directory, "last-session.json").writeText(data.toString())
        println(data.toString())
        check(server?.isAlive != true) { "Owned stock child release incomplete" }
        launchRelease.getOrThrow()
        } } finally { inputTrace?.close() }
        if (!resumable) {
            managedTransportRetired = true
            tryReleaseManagedDisplay(cameraMediaOwner.snapshot())
        }
    }
}

internal class SessionInputReceipt(val current: () -> Boolean)
