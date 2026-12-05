package com.code2hack.eyeprojector.directhost.adb

import android.app.Instrumentation
import android.content.Intent
import android.os.Bundle
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import com.code2hack.eyeprojector.directhost.HostActivity

/** Drive the real Phone button against its paired glasses and report switch and ADB outcomes separately. */
internal object RokidAdbSwitchChecks {
    private fun View.descendants(): Sequence<View> = sequence {
        yield(this@descendants)
        if (this@descendants is ViewGroup) {
            for (index in 0 until childCount) yieldAll(getChildAt(index).descendants())
        }
    }

    fun run(driver: Instrumentation, result: Bundle) {
        val monitor = driver.addMonitor(RokidAdbActivity::class.java.name, null, false)
        val host = driver.startActivitySync(Intent(driver.targetContext, HostActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        var panel: RokidAdbActivity? = null
        try {
            driver.runOnMainSync {
                check(host.window.decorView.descendants().filterIsInstance<Button>()
                    .single { it.text == "ADB" }.performClick())
            }
            val activity = driver.waitForMonitorWithTimeout(monitor, 8000) as? RokidAdbActivity
                ?: error("ADB panel did not open")
            panel = activity
            val deadline = SystemClock.elapsedRealtime() + 55_000
            do {
                var finished = false
                driver.runOnMainSync {
                    val views = activity.window.decorView.descendants().toList()
                    check(views.none { it is EditText })
                    val buttons = views.filterIsInstance<Button>()
                    val tcp = buttons.single { it.text == "Open and connect 5555" }.isEnabled
                    val helper = buttons.single { it.text == "Check/Start helper" }.isEnabled
                    check(tcp == helper)
                    val text = views.filterIsInstance<TextView>().first { it.javaClass == TextView::class.java &&
                        it.text.isNotBlank() && it !is Button && (it.text.contains("Rokid") ||
                        it.text.contains("ADB") || it.text.contains("Rokid IP")) }.text.toString()
                    result.putString("panelStatus", text)
                    result.putBoolean("adbAuthenticated", tcp)
                    val port = Regex("Connection port (\\d+)").find(text)?.groupValues?.get(1)?.toInt()
                    if (port != null) result.putInt("wirelessPort", port)
                    if (tcp || (port != null && !text.startsWith("Connecting to") &&
                            buttons.single { it.text == "Retry connection" }.visibility == View.VISIBLE)) finished = true
                }
                if (finished) return
                SystemClock.sleep(250)
            } while (SystemClock.elapsedRealtime() < deadline)
            error("Timed out waiting for wireless ADB: " + result.getString("panelStatus"))
        } finally {
            driver.removeMonitor(monitor)
            driver.runOnMainSync { panel?.finish(); host.finish() }
        }
    }
}
