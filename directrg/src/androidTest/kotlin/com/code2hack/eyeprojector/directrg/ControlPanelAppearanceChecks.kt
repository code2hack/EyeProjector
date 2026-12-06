package com.code2hack.eyeprojector.directrg

import android.app.Instrumentation
import android.graphics.Bitmap
import android.graphics.Rect
import android.os.SystemClock
import android.util.AtomicFile
import android.view.SurfaceView
import android.view.View
import android.view.ViewGroup
import android.widget.ScrollView
import org.json.JSONObject
import java.io.File

/** Reserved-device check of compositor output, including the live SurfaceView, never View.draw(). */
internal object ControlPanelAppearanceChecks {
    fun run(instrumentation: Instrumentation, activity: ReceiverActivity, runId: String,
            report: JSONObject, homeSetupDeadlineMs: Long?, status: () -> JSONObject) {
        val source = if (homeSetupDeadlineMs != null) HomeSourceTrial(activity.filesDir, runId, homeSetupDeadlineMs) else null
        fun field(target: Any, name: String): Any = target.javaClass.getDeclaredField(name)
            .apply { isAccessible = true }.get(target)!!
        lateinit var root: View
        lateinit var panel: View
        lateinit var scroll: ScrollView
        lateinit var pointer: PointerOverlay
        lateinit var screen: SurfaceView
        lateinit var session: Any
        lateinit var decoder: Any
        lateinit var surface: android.view.Surface
        val viewport = Rect()
        val video = Rect()
        fun visibleScreenRect(view: View, rect: Rect): Boolean {
            if (!view.getLocalVisibleRect(rect)) return false
            val location = IntArray(2); view.getLocationOnScreen(location)
            rect.offset(location[0] - view.scrollX, location[1] - view.scrollY)
            return true
        }
        instrumentation.runOnMainSync {
            check(activity.projectionContext && activity.inputSnapshot().getBoolean("streaming"))
            root = field(activity, "root") as View
            panel = field(activity, "connectionView") as View
            scroll = field(activity, "connectionScroll") as ScrollView
            pointer = field(activity, "pointer") as PointerOverlay
            screen = field(activity, "screen") as SurfaceView
            session = field(activity, "session")
            decoder = field(session, "decoder")
            surface = screen.holder.surface
            check(visibleScreenRect(root, viewport) && visibleScreenRect(screen, video))
        }
        report.put("scope", "Display compositor captures of a real live SurfaceView and local panel; synthetic navigation/scroll, no physical gesture claim")
        report.put("returnAction", if (source == null) "back" else "home")
        source?.let { report.put("sourceDisplayId", it.displayId) }
        val originalStart = status().getLong("startedMonoNs")
        fun rendered(): Long {
            val current = status()
            check(current.getLong("startedMonoNs") == originalStart && current.getString("state") == "STREAMING")
            return current.getLong("rendered")
        }
        fun capture(name: String): Bitmap {
            instrumentation.waitForIdleSync()
            Thread.sleep(250)
            val captured = checkNotNull(instrumentation.uiAutomation.takeScreenshot()) { "No compositor screenshot" }
            val bitmap = try { checkNotNull(captured.copy(Bitmap.Config.ARGB_8888, false)) }
                finally { captured.recycle() }
            val file = File(activity.filesDir, "probe-$runId-panel-$name.png")
            file.outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
            report.put("${name}Capture", file.name)
            check(Rect(0, 0, bitmap.width, bitmap.height).contains(viewport))
            return bitmap
        }
        fun sample(name: String, phase: PanelFixturePhase): PanelFixturePixels {
            val bitmap = capture(name)
            return try {
                panelFixturePixels(video.width(), video.height(), phase) { x, y ->
                    bitmap.getPixel(video.left + x, video.top + y)
                }
            } finally { bitmap.recycle() }
        }
        fun PanelFixturePixels.json() = JSONObject().put("bandPixels", pixels).put("brightPixels", bright)
            .put("markerPixels", marker).put("markerCenterX", centerX ?: JSONObject.NULL)
        fun brightMovingProjection(name: String, phase: PanelFixturePhase, renderedBefore: Long) {
            repeat(8) {
                val first = sample("$name-1", phase)
                val firstRendered = rendered()
                val second = sample("$name-2", phase)
                val secondRendered = rendered()
                report.put(name, JSONObject().put("fixturePhase", phase.name).put("first", first.json()).put("second", second.json())
                    .put("renderedBefore", renderedBefore).put("renderedAtFirst", firstRendered).put("renderedAtSecond", secondRendered))
                if (firstRendered > renderedBefore && secondRendered > firstRendered && first.movedTo(second)) return
            }
            error("No bright $phase fixture with visible marker motion and fresh renders during $name")
        }
        fun samePresentation() {
            check(field(activity, "session") === session && field(session, "decoder") === decoder)
            check(screen.holder.surface === surface && surface.isValid)
        }
        fun blackBackground(name: String) {
            val bitmap = capture(name)
            val excluded = mutableListOf<Rect>()
            instrumentation.runOnMainSync {
                check(!activity.projectionContext && panel.visibility == View.VISIBLE)
                samePresentation()
                fun leaves(view: View) {
                    if (view.visibility != View.VISIBLE) return
                    if (view is ViewGroup) for (i in 0 until view.childCount) leaves(view.getChildAt(i))
                    else Rect().also { if (visibleScreenRect(view, it)) { it.inset(-2, -2); excluded.add(it) } }
                }
                leaves(panel)
                val origin = IntArray(2); root.getLocationOnScreen(origin)
                val p = pointer.position
                excluded.add(Rect((origin[0] + p.x - 12).toInt(), (origin[1] + p.y - 12).toInt(),
                    (origin[0] + p.x + 12).toInt(), (origin[1] + p.y + 12).toInt()))
            }
            try {
                var checked = 0
                var nonBlack = 0
                for (y in viewport.top until viewport.bottom) for (x in viewport.left until viewport.right) {
                    if (excluded.any { it.contains(x, y) }) continue
                    checked++
                    if ((bitmap.getPixel(x, y) and 0x00ffffff) != 0) nonBlack++
                }
                report.put(name, JSONObject().put("backgroundPixelsChecked", checked).put("nonBlackBackgroundPixels", nonBlack))
                check(checked > 0) { "No panel background pixels available outside visible controls/pointer" }
                check(nonBlack == 0) { "Composited panel background contains $nonBlack nonblack pixels" }
            } finally { bitmap.recycle() }
        }
        brightMovingProjection("before", PanelFixturePhase.BASELINE, rendered())
        instrumentation.runOnMainSync { activity.showControlPanel() }
        blackBackground("top")
        instrumentation.runOnMainSync { scroll.scrollTo(0, scroll.getChildAt(0).height) }
        blackBackground("scrolled")
        val beforeReturn = rendered()
        instrumentation.runOnMainSync {
            if (source == null) activity.contextualBack() else activity.contextualHome()
        }
        if (source != null) {
            report.put("gridSourceObservation", source.awaitGrid())
            source.awaitDeadline("a fresh compositor frame after Home") {
                var projected = false
                instrumentation.runOnMainSync { projected = activity.projectionContext; samePresentation() }
                if (!projected) return@awaitDeadline false
                val grid = sample("grid", PanelFixturePhase.BASELINE)
                val gridRendered = rendered()
                report.put("grid", grid.json().put("rendered", gridRendered).put("renderedBeforeHome", beforeReturn))
                // Phone foreground attests grid identity. Reject uncovered stale fixture pixels on Rokid.
                gridRendered > beforeReturn && !grid.hasMarker && grid.bright < grid.pixels / 2
            }
            report.put("restoredSourceObservation", source.awaitRestoredFixture())
        }
        instrumentation.runOnMainSync { check(activity.projectionContext); samePresentation() }
        val phase = if (source == null) PanelFixturePhase.BASELINE else PanelFixturePhase.RESTORED
        brightMovingProjection("restored", phase, if (source == null) beforeReturn else rendered())
        instrumentation.runOnMainSync { check(activity.projectionContext); samePresentation() }
        report.put("sessionDecoderSurfaceRetained", true).put("passed", true)
    }

    /** The Manager observes foreground on the reserved Phone. Files carry those observations to the Rokid trial. */
    private class HomeSourceTrial(private val directory: File, private val runId: String, private val deadlineMs: Long) {
        private val fixture = "com.code2hack.eyeprojector.directhost.FixtureActivity"
        val displayId: Int = readGo(File(directory, "probe-$runId.go"), fixture, "baseline").getInt("displayId")

        fun awaitGrid() = awaitGo("grid", "com.code2hack.eyeprojector.directhost.ProjectedHomeActivity")
        fun awaitRestoredFixture() = awaitGo("restore", fixture, "restored")

        private fun awaitGo(stage: String, foreground: String, phase: String? = null): JSONObject {
            val stem = "probe-$runId-panel-$stage"
            val signal = File(directory, "$stem.wait.json")
            val go = File(directory, "$stem.go")
            check(!go.exists()) { "Unexpected $stage observation before the trial requested it" }
            val request = JSONObject().put("displayId", displayId).put("foreground", foreground)
                .put("deadlineElapsedMs", deadlineMs)
            phase?.let { request.put("panelAppearancePhase", it) }
            val writer = AtomicFile(signal)
            val output = writer.startWrite()
            try { output.write(request.toString().toByteArray()); writer.finishWrite(output) }
            catch (error: Exception) { writer.failWrite(output); throw error }
            awaitDeadline("Phone $stage observation") { go.isFile }
            return readGo(go, foreground, phase).also {
                check(it.getInt("displayId") == displayId) { "Phone $stage observation is for a different source display" }
            }
        }

        private fun readGo(file: File, foreground: String, phase: String?): JSONObject =
            JSONObject(file.readText()).also {
                check(it.getString("foreground") == foreground) { "Unexpected foreground in ${file.name}" }
                if (phase != null) check(it.getString("panelAppearancePhase") == phase) { "Unexpected fixture phase in ${file.name}" }
            }

        fun awaitDeadline(description: String, ready: () -> Boolean) {
            while (SystemClock.elapsedRealtime() < deadlineMs) {
                if (ready()) return
                Thread.sleep(100)
            }
            error("Fixture setup deadline expired waiting for $description")
        }
    }
}
