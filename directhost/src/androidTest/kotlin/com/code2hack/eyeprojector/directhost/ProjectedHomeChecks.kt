package com.code2hack.eyeprojector.directhost

import android.app.ActivityOptions
import android.app.Instrumentation
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.os.Bundle
import android.os.SystemClock
import android.view.Gravity
import android.view.InputDevice
import android.view.MotionEvent
import android.view.ViewTreeObserver
import com.code2hack.eyeprojector.directhost.apps.*
import com.code2hack.eyeprojector.protocol.Geometry
import com.code2hack.eyeprojector.protocol.Scrcpy
import com.code2hack.eyeprojector.protocol.Scroll
import com.code2hack.eyeprojector.protocol.Tap
import java.nio.ByteBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Run only in a Manager-granted window with the current backend's recorded display ID. */
object ProjectedHomeChecks {
    fun run(driver: Instrumentation, context: Context, arguments: Bundle) {
        check(arguments.containsKey("projectionDisplayId"))
        val displayId = arguments.getInt("projectionDisplayId")
        val options = ActivityOptions.makeBasic().setLaunchDisplayId(displayId).toBundle()
        val activity = driver.startActivitySync(Intent(context, ProjectedHomeActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), options)
        val fixture = object : ContextWrapper(activity) {
            override fun getSharedPreferences(name: String, mode: Int) =
                super.getSharedPreferences("instrumentation_projected_$name", mode)
        }
        val store = ChosenApps.open(fixture)
        val first = InstalledApp("example.one", "Settings")
        val second = InstalledApp("example.two", "EyeProjector fixture")
        val third = InstalledApp("example.three", "跨语言 · العربية · AppNameWithAnUnusuallyLongUnbrokenLabel")
        val catalog = object : AppCatalog {
            var apps = listOf(first, second, third)
            override fun launchableApps() = apps
            override fun find(packageName: String) = apps.find { it.packageName == packageName }
        }
        lateinit var home: ProjectedHomeView
        val launches = mutableListOf<String>()
        try {
            driver.runOnMainSync {
                check(activity.display?.displayId == displayId)
                store.read().forEach { store.remove(it.packageName) }
                home = ProjectedHomeView(fixture, store, catalog)
                home.onAppSelected = { launches.add(it.packageName) }
                activity.setContentView(home)
            }
            driver.waitForIdleSync()
            driver.runOnMainSync {
                check(home.width > 0 && home.height > 0)
                check((home.background as ColorDrawable).color == Color.BLACK)
                check(home.currentTextColor == Color.WHITE && home.typeface.isBold && home.gravity == Gravity.CENTER)
                check(home.text == context.getString(R.string.projected_home_empty))
                scroll(home, 160, legacy = false)
                tap(home, 1f, 1f)
                check(launches.isEmpty())
                ChosenApps.open(fixture).add(first)
            }
            driver.waitForIdleSync()
            driver.runOnMainSync {
                check(home.text == first.label)
                check(home.layout.lineCount == 1 && home.layout.getLineEnd(0) == first.label.length)
                check(home.layout.getLineWidth(0) <= home.layout.width + 1f)
                scroll(home, 160, legacy = false)
                scroll(home, -160, legacy = true)
                check(home.selectedPackage == first.packageName)
                // Both taps land in the blank margins, outside the label.
                check(home.paddingLeft > 1 && home.paddingBottom > 1)
                tap(home, 1f, 1f)
                tap(home, home.width - 1f, home.height - 1f)
                check(launches == listOf(first.packageName, first.packageName))
                store.add(second)
                store.add(third)
            }
            driver.waitForIdleSync()
            checkSettledDraw(driver, home, second)
            driver.runOnMainSync {
                check(home.text == second.label)
                val layout = home.layout
                check(layout.lineCount == 1 || (layout.lineCount == 2 && layout.getLineStart(1) == "EyeProjector ".length))
                scroll(home, -160, legacy = false)
                for (legacy in listOf(false, true)) {
                    // Pad forwards/backwards and the HID down edge plus three held repeats.
                    scroll(home, -160, legacy)
                    check(home.selectedPackage == third.packageName)
                    scroll(home, 160, legacy)
                    check(home.selectedPackage == first.packageName)
                    for (expected in listOf(second, third, first, second)) {
                        scroll(home, 160, legacy)
                        check(home.selectedPackage == expected.packageName)
                    }
                    scroll(home, -160, legacy)
                    check(home.selectedPackage == first.packageName)
                }
                check(launches.size == 2)
                check(store.projectedEntries(catalog).map { it.app.packageName } ==
                    listOf(first.packageName, second.packageName, third.packageName))
                val x = home.width / 2f
                val y = home.height / 2f
                touch(home, MotionEvent.ACTION_DOWN, x, y)
                touch(home, MotionEvent.ACTION_MOVE, x, y + home.height / 4f)
                touch(home, MotionEvent.ACTION_MOVE, x, y + home.height / 3f)
                touch(home, MotionEvent.ACTION_UP, x, y + home.height / 3f)
                check(home.selectedPackage == second.packageName)
                touch(home, MotionEvent.ACTION_DOWN, x, y)
                touch(home, MotionEvent.ACTION_MOVE, x + home.width / 3f, y)
                touch(home, MotionEvent.ACTION_UP, x, y)
                touch(home, MotionEvent.ACTION_DOWN, x, y)
                touch(home, MotionEvent.ACTION_CANCEL, x, y)
                touch(home, MotionEvent.ACTION_UP, x, y)
                check(launches.size == 2)
                tap(home, x, y)
                check(launches.last() == second.packageName)
                store.recordUse(third.packageName)
                home.refresh()
                check(home.selectedPackage == second.packageName)
                home.refresh(null)
                check(home.text == third.label)
            }
            driver.waitForIdleSync()
            driver.runOnMainSync {
                val layout = home.layout
                check(layout.getLineEnd(layout.lineCount - 1) == third.label.length)
                check(layout.height <= home.height - home.totalPaddingTop - home.totalPaddingBottom)
                check((0 until layout.lineCount).all { layout.getLineWidth(it) <= layout.width + 1f })
                check(ChosenApps.open(fixture).projectedEntries(catalog).first().app.packageName == third.packageName)
                check(store.read().map { it.packageName } == listOf(first.packageName, second.packageName, third.packageName))
                catalog.apps = listOf(first, second)
                home.refresh()
                check(!home.isClickable && home.text.contains(third.label))
                tap(home, 1f, 1f)
                check(launches.size == 3)
                catalog.apps = listOf(first, second, third.copy(label = "新名称"))
                home.refresh()
                check(home.isClickable && home.text == "新名称")
                store.remove(third.packageName)
            }
            driver.waitForIdleSync()
            driver.runOnMainSync {
                check(home.selectedPackage == first.packageName)
                check(home.text == first.label && home.layout.lineCount == 1)
                store.remove(first.packageName)
                store.remove(second.packageName)
            }
            driver.waitForIdleSync()
            driver.runOnMainSync { check(home.selectedPackage == null && !home.isClickable) }
        } finally {
            driver.runOnMainSync { activity.finish() }
        }
    }

    private fun checkSettledDraw(driver: Instrumentation, home: ProjectedHomeView, expected: InstalledApp) {
        val settled = CountDownLatch(1)
        var changedAt = 0L
        val listener = ViewTreeObserver.OnDrawListener {
            if (home.text == expected.label && SystemClock.uptimeMillis() - changedAt > 33L) {
                settled.countDown()
            }
        }
        driver.runOnMainSync {
            home.viewTreeObserver.addOnDrawListener(listener)
            changedAt = SystemClock.uptimeMillis()
            scroll(home, 160, legacy = false)
            check(home.selectedPackage == expected.packageName && home.text == expected.label)
        }
        try {
            check(settled.await(2, TimeUnit.SECONDS)) { "No settled Home draw after the encoder interval" }
        } finally {
            driver.runOnMainSync { home.viewTreeObserver.removeOnDrawListener(listener) }
        }
    }

    private fun tap(home: ProjectedHomeView, x: Float, y: Float) {
        touch(home, MotionEvent.ACTION_DOWN, x, y)
        touch(home, MotionEvent.ACTION_UP, x, y)
    }

    private fun touch(home: ProjectedHomeView, action: Int, x: Float, y: Float) {
        val now = SystemClock.uptimeMillis()
        val event = MotionEvent.obtain(now, now, action, x, y, 0)
        try {
            event.source = InputDevice.SOURCE_TOUCHSCREEN
            check(home.dispatchTouchEvent(event))
        } finally {
            event.recycle()
        }
    }

    private fun scroll(home: ProjectedHomeView, pixels: Int, legacy: Boolean) {
        val target = Tap(1, 1, Geometry(480, 640))
        val vertical = if (legacy) {
            // scrcpy 5.0.1 decodes the signed fixed-point vertical field over ±16 detents.
            val packet = ByteBuffer.wrap(Scrcpy.scroll(Scroll(target, pixels)))
            check(packet.get().toInt() == 3)
            packet.getShort(15) * 16f / 32768f
        } else -pixels / 64f
        val properties = MotionEvent.PointerProperties().apply {
            id = 0
            toolType = MotionEvent.TOOL_TYPE_MOUSE
        }
        val coordinates = MotionEvent.PointerCoords().apply {
            x = 1f
            y = 1f
            setAxisValue(MotionEvent.AXIS_VSCROLL, vertical)
        }
        val now = SystemClock.uptimeMillis()
        val event = MotionEvent.obtain(now, now, MotionEvent.ACTION_SCROLL, 1,
            arrayOf(properties), arrayOf(coordinates), 0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_MOUSE, 0)
        try {
            check(home.dispatchGenericMotionEvent(event))
        } finally {
            event.recycle()
        }
    }
}
