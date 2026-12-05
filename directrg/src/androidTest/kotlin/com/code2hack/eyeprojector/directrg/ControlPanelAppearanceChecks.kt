package com.code2hack.eyeprojector.directrg

import android.app.Instrumentation
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import android.view.SurfaceView
import android.view.View
import android.view.ViewGroup
import android.widget.ScrollView
import org.json.JSONObject
import java.io.File

/** Reserved-device check of compositor output, including the live SurfaceView, never View.draw(). */
internal object ControlPanelAppearanceChecks {
    fun run(instrumentation: Instrumentation, activity: ReceiverActivity, runId: String,
            report: JSONObject, returnToProjection: () -> Unit) {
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
        fun brightMovingProjection(name: String) {
            val first = capture("$name-1")
            val second = capture("$name-2")
            try {
                var bright = 0
                var changed = 0
                for (y in video.top until video.bottom) for (x in video.left until video.right) {
                    val a = first.getPixel(x, y); val b = second.getPixel(x, y)
                    if (maxOf(Color.red(a), Color.green(a), Color.blue(a)) >= 128) bright++
                    if (a != b) changed++
                }
                val pixels = video.width() * video.height()
                report.put(name, JSONObject().put("videoPixels", pixels).put("brightPixels", bright).put("changedPixels", changed))
                check(bright > pixels / 50) { "Show a bright moving fixture before checking panel opacity" }
                check(changed > pixels / 1000) { "Projection did not visibly change between compositor captures" }
            } finally { first.recycle(); second.recycle() }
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
        brightMovingProjection("before")
        instrumentation.runOnMainSync { activity.showControlPanel() }
        blackBackground("top")
        instrumentation.runOnMainSync { scroll.scrollTo(0, scroll.getChildAt(0).height) }
        blackBackground("scrolled")
        instrumentation.runOnMainSync { returnToProjection() }
        instrumentation.runOnMainSync { check(activity.projectionContext); samePresentation() }
        brightMovingProjection("restored")
        report.put("sessionDecoderSurfaceRetained", true).put("passed", true)
    }
}
