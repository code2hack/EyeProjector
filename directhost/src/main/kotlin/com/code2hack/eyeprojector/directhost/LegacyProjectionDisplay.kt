package com.code2hack.eyeprojector.directhost

import android.hardware.display.VirtualDisplay
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.Handler
import android.os.HandlerThread
import android.view.Surface
import com.code2hack.eyeprojector.protocol.*
import dalvik.system.InMemoryDexClassLoader
import java.io.Closeable
import java.io.File
import java.lang.reflect.Proxy
import java.nio.ByteBuffer
import java.util.concurrent.FutureTask
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.ZipFile

/**
 * Pinned scrcpy's original legacy display/capture, with an EyeProjector-owned AVC codec.
 * stop() ends its GL capture; detachment and codec release pause actual production. The
 * upstream display, task, IME policy and resize monitor live until this original closes.
 */
internal class LegacyProjectionDisplay private constructor(private val loader: ClassLoader) : Closeable {
    private val gate = Any()
    private var capture: Any? = null
    private var captureControl: Any? = null
    private var display: VirtualDisplay? = null
    private var encoder: ManagedProjectionEncoder? = null
    private val encoders = ArrayList<ManagedProjectionEncoder>()
    private val resize = AtomicReference<Geometry?>()
    private var clientResize = false
    private var closed = false
    private var eventThread: HandlerThread? = null
    @Volatile private var mapper: Any? = null
    @Volatile private var targetGeometry: Geometry? = null
    val sourceDisplayId: Int get() = checkNotNull(display).display.displayId

    private fun type(name: String) = loader.loadClass("com.genymobile.scrcpy.$name")
    private fun call(target: Any, name: String): Any? = target.javaClass.getMethod(name).invoke(target)

    private fun initialize() {
        val thread = HandlerThread("eyeprojector-legacy-display")
        eventThread = thread
        thread.start()
        val create = FutureTask {
            prepareShellContext()
            val options = type("Options").getMethod("parse", Array<String>::class.java).invoke(null,
                arrayOf(Wire.SCRCPY_VERSION, "new_display=480x640/160", "flex_display=true",
                    "display_ime_policy=local", "vd_destroy_content=true", "vd_system_decorations=false",
                    "power_on=false", "audio=false", "clipboard_autosync=false"))
            val listener = type("video.VirtualDisplayListener")
            val mapped = Proxy.newProxyInstance(loader, arrayOf(listener)) { _, method, args ->
                if (method.name == "onNewVirtualDisplay") mapper = args[1]
                null
            }
            val original = type("video.NewDisplayCapture").getConstructor(listener, type("Options")).newInstance(mapped, options)
            capture = original // Retain every original before another native operation.
            val control = type("video.CaptureControl").getConstructor().newInstance()
            captureControl = control
            val constraintsType = type("video.VideoConstraints")
            val codecs = MediaCodecList(MediaCodecList.REGULAR_CODECS)
            val selected = codecs.findEncoderForFormat(MediaFormat().apply {
                setString(MediaFormat.KEY_MIME, MediaFormat.MIMETYPE_VIDEO_AVC)
            })
            val caps = codecs.codecInfos.first { it.name == selected }
                .getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_AVC).videoCapabilities
            val constraints = constraintsType.getConstructor(Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType, MediaCodecInfo.VideoCapabilities::class.java)
                .newInstance(0, maxOf(caps.widthAlignment, caps.heightAlignment), caps)
            original.javaClass.getMethod("init", type("video.CaptureControl"), constraintsType).invoke(original, control, constraints)
            call(original, "prepare")
            // Create the same upstream app display and local IME policy with no producer bound.
            try { original.javaClass.getMethod("startNew", Surface::class.java).invoke(original, null) }
            finally { display = field(original, "virtualDisplay") as? VirtualDisplay }
        }
        check(Handler(thread.looper).post(create))
        create.get()
    }

    private fun field(target: Any, name: String): Any? =
        target.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(target)

    private fun prepareShellContext() = synchronized(loader) {
        if (prepared) return@synchronized
        val activityThread = Class.forName("android.app.ActivityThread")
        val current = activityThread.getDeclaredField("sCurrentActivityThread").apply { isAccessible = true }
        val original = current.get(null)
        try { type("Workarounds").getMethod("apply").invoke(null); prepared = true }
        finally {
            // The pinned wrapper initializes its own FakeContext. In a user service preserve
            // the existing framework singleton after that synchronous initialization.
            if (original != null) current.set(null, original)
        }
    }

    private fun size(value: Any) = Geometry(call(value, "getWidth") as Int, call(value, "getHeight") as Int)

    private fun startEncoder() {
        val original = checkNotNull(capture)
        call(original, "prepare")
        val geometry = size(checkNotNull(call(original, "getSize")))
        targetGeometry = size(checkNotNull(field(original, "displaySize")))
        val next = ManagedProjectionEncoder()
        encoders.add(next)
        next.prepare(geometry, repeatLastFrame = true)
        original.javaClass.getMethod("start", Surface::class.java).invoke(original, next.inputSurface)
        encoder = next
    }

    private fun stopEncoder() {
        display?.surface = null
        mapper = null
        capture?.let { call(it, "stop") }
        encoder?.let { original -> original.close(); encoders.remove(original); encoder = null }
    }

    fun videoActive(active: Boolean) = synchronized(gate) {
        if (closed) return@synchronized
        if (!active && encoder != null) stopEncoder()
        else if (active && encoder == null) {
            captureControl?.let { call(it, "consumeReset") }
            startEncoder()
        }
    }

    fun resize(geometry: Geometry) { resize.set(geometry) }

    fun physicalPanelPower(on: Boolean) {
        check(type("device.Device").getMethod("setDisplayPower", Int::class.javaPrimitiveType,
            Boolean::class.javaPrimitiveType).invoke(null, 0, on) == true)
    }

    /** The stock control-only server forwards raw coordinates to this original display. */
    fun input(write: (ByteArray) -> Unit): PhoneTouchDispatcher.MotionTarget = object : PhoneTouchDispatcher.MotionTarget {
        private var held: Touch? = null
        override fun geometry(next: Geometry) = Unit

        private fun map(point: Tap): Tap? {
            val original = mapper ?: return null
            val target = targetGeometry ?: return null
            val position = type("model.Position")
            val int = Int::class.javaPrimitiveType
            val at = position.getConstructor(int, int, int, int)
                .newInstance(point.x, point.y, point.geometry.width, point.geometry.height)
            val mapped = original.javaClass.getMethod("map", position).invoke(original, at) ?: return null
            val x = call(mapped, "getX") as Int
            val y = call(mapped, "getY") as Int
            if (x !in 0 until target.width || y !in 0 until target.height) return null
            return Tap(x, y, target)
        }

        override fun tap(event: Tap): Boolean {
            val point = map(event) ?: return false
            write(Scrcpy.tap(point)); return true
        }
        override fun scroll(event: Scroll): Boolean {
            val point = map(event.target) ?: return false
            write(Scrcpy.scroll(event.copy(target = point))); return true
        }
        override fun touch(event: Touch): Boolean {
            val terminal = event.phase == Touch.Phase.UP || event.phase == Touch.Phase.CANCEL
            if (event.phase == Touch.Phase.CANCEL && held == null) return true
            val point = (if (terminal) held?.takeIf { it.contactId == event.contactId }?.target else map(event.target))
                ?: return false
            val mapped = event.copy(target = point)
            if (event.phase == Touch.Phase.DOWN) held = mapped // Retain a possibly submitted original.
            write(Scrcpy.touch(mapped))
            held = if (terminal) null else mapped
            return true
        }
    }

    fun readRecord(keepRunning: () -> Boolean): ScrcpyRecord? = synchronized(gate) {
        while (!closed && keepRunning()) {
            resize.getAndSet(null)?.let { size ->
                checkNotNull(capture).javaClass.getMethod("requestResize", Int::class.javaPrimitiveType,
                    Int::class.javaPrimitiveType).invoke(capture, size.width, size.height)
            }
            val control = checkNotNull(captureControl)
            if (call(control, "isResetRequested") as Boolean) {
                stopEncoder()
                val reasons = call(control, "consumeReset") as Int
                // Pinned CaptureControl's CLIENT_RESIZED and DISPLAY_PROPERTIES_CHANGED bits.
                clientResize = reasons and CLIENT_RESIZED != 0 && reasons and DISPLAY_PROPERTIES_CHANGED == 0
                startEncoder()
            }
            encoder?.readRecord()?.let { record ->
                return@synchronized if (record is ScrcpyRecord.Session) record.copy(clientResize = clientResize) else record
            }
        }
        null
    }

    override fun close(): Unit = synchronized(gate) {
        if (closed) return@synchronized
        closed = true
        var failure: Throwable? = null
        fun release(action: () -> Unit) { try { action() } catch (error: Throwable) {
            if (failure == null) failure = error else failure!!.addSuppressed(error)
        } }
        release { stopEncoder() }
        // release destroys the retained upstream display, only on explicit session teardown.
        var captureReleased = capture == null
        capture?.let { original -> release { call(original, "release"); captureReleased = true } }
        if (captureReleased) encoders.toList().forEach { original -> release { original.close(); encoders.remove(original) } }
        eventThread?.let { original -> release { original.quitSafely(); original.join() } }
        failure?.let { throw it }
        Unit
    }

    companion object {
        private const val CLIENT_RESIZED = 1 shl 3
        private const val DISPLAY_PROPERTIES_CHANGED = 1 shl 1
        private var pinnedLoader: ClassLoader? = null
        private var prepared = false

        fun create(jar: File, retain: (LegacyProjectionDisplay) -> Unit): LegacyProjectionDisplay {
            // The master is already hash-verified by bootstrap; stock cleanup only removes its copy.
            val loader = synchronized(this) {
                pinnedLoader ?: ZipFile(jar).use { archive ->
                    val dex = archive.getInputStream(archive.getEntry("classes.dex")).use { it.readBytes() }
                    InMemoryDexClassLoader(ByteBuffer.wrap(dex), LegacyProjectionDisplay::class.java.classLoader)
                }.also { pinnedLoader = it }
            }
            val original = LegacyProjectionDisplay(loader)
            retain(original)
            original.initialize()
            return original
        }
    }
}
