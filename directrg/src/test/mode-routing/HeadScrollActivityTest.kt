package com.code2hack.eyeprojector.directrg

import android.os.SystemClock
import com.code2hack.eyeprojector.protocol.*
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

/** Run actual Activity startup/edge callers, settings button callbacks and scroll encoding on host boundaries. */
class HeadScrollActivityTest {
    @Before fun resetClock() { SystemClock.nowMs = 1000 }
    @After fun restoreClock() { SystemClock.nowMs = 1000 }

    @Test fun projectedHomePublishesStableFitAndUsesItForNativeTapAndScrollWithoutPassiveMotion() {
        val activity = HeadScrollActivityCaller(mutableMapOf("edge.enabled" to "true"))
        activity.aim(-1f)
        activity.tick()
        activity.enterHome()
        activity.tick(5000)
        activity.flushPoint()
        val point=activity.published.single()
        assertTrue(point.available && point.projected)
        assertEquals(Fit(160,0,480,640),point.fit)
        assertEquals(400f,point.x,0f)
        assertEquals(320f,point.y,0f)
        assertEquals(Tap(240,320,Geometry(480,640)),point.target())
        assertTrue(activity.emitted.isEmpty())
        assertTrue(activity.tap(-10f,700f))
        assertTrue(activity.scroll(-10f,700f,-160))
        assertFalse(activity.scroll(400f,320f,160,passive=true))
        assertEquals(listOf(point.target()),activity.taps)
        assertEquals(listOf(Wire.SCROLL to scroll(-160)),activity.emitted)
        activity.onWindowFocusChanged(false)
        activity.publish();activity.flushPoint()
        assertFalse(activity.published.last().available)
        assertFalse(activity.tap(400f,320f))
        assertFalse(activity.scroll(400f,320f,160))
        activity.onWindowFocusChanged(true)
        activity.enterPanel()
        activity.publish();activity.flushPoint()
        assertFalse(activity.published.last().projected)
        assertFalse(activity.tap(400f,320f))
        activity.leavePanel()
        activity.publish();activity.flushPoint()
        assertEquals(point.target(),activity.published.last().target())
    }

    @Test fun startupUsesSavedDirectionAtEachVisualEdgeWithEqualSpeed() {
        for ((y, normalSign) in listOf(-1f to -1, 640f to 1)) {
            for (reversed in listOf(false, true)) {
                val prefs = mutableMapOf("edge.pixels-per-second" to "530")
                if (reversed) prefs["pointer.reverse-head-motion"] = "true"
                val activity = HeadScrollActivityCaller(prefs)
                val sign = if (reversed) -normalSign else normalSign
                activity.aim(y)
                activity.tick()
                assertTrue(activity.emitted.isEmpty())
                activity.tick(50)
                activity.tick(50)
                assertEquals(listOf(passive(26 * sign), passive(27 * sign)), activity.emitted)
                activity.manualScroll(-160)
                activity.manualScroll(160)
                assertEquals(listOf(Wire.SCROLL to scroll(-160), Wire.SCROLL to scroll(160)), activity.emitted.takeLast(2))
            }
        }
    }

    @Test fun panelTogglePersistsAndRestartsAtTheSameEdgeWithoutSendingOnClick() {
        for ((y, normalSign) in listOf(-1f to -1, 640f to 1)) {
            val prefs = mutableMapOf("edge.pixels-per-second" to "530")
            val activity = HeadScrollActivityCaller(prefs)
            activity.aim(y)
            activity.tick()
            activity.tick(50)
            assertEquals(listOf(passive(26 * normalSign)), activity.emitted)

            activity.enterPanel()
            activity.toggleReverse()
            assertEquals("true", prefs["pointer.reverse-head-motion"])
            activity.tick(200)
            assertEquals(listOf(passive(26 * normalSign)), activity.emitted)

            activity.leavePanel()
            activity.tick()
            assertEquals(listOf(passive(26 * normalSign)), activity.emitted)
            activity.tick(50)
            activity.tick(50)
            assertEquals(listOf(passive(26 * normalSign), passive(-26 * normalSign), passive(-27 * normalSign)), activity.emitted)
        }
    }

    @Test fun disabledScrollAndCenterAimStayQuietThroughSettingsChanges() {
        for (reversed in listOf(false, true)) {
            val activity = HeadScrollActivityCaller(mutableMapOf(
                "edge.enabled" to "false", "pointer.reverse-head-motion" to reversed.toString()))
            activity.aim(-1f)
            activity.tick()
            activity.tick(100)
            activity.aim(640f)
            activity.tick()
            activity.tick(100)
            assertTrue(activity.emitted.isEmpty())

            activity.enterPanel()
            activity.toggleHeadScroll()
            activity.toggleReverse()
            activity.aim(320f)
            activity.leavePanel()
            activity.tick()
            activity.tick(100)
            assertTrue(activity.emitted.isEmpty())
            activity.aim(640f)
            activity.tick()
            activity.tick(50)
            assertEquals(listOf(passive(if (reversed) 12 else -12)), activity.emitted)
        }
    }

    private fun passive(pixels: Int) = Wire.PASSIVE_SCROLL to scroll(pixels)
    private fun scroll(pixels: Int) = Scroll(Tap(240, 320, Geometry(480, 640)), pixels)
}
