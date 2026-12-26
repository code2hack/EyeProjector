package com.code2hack.eyeprojector.directhost.hid

import android.content.Context
import android.widget.Button
import com.code2hack.eyeprojector.protocol.PhoneHidAction
import org.junit.Assert.*
import org.junit.Test

class PhoneHidPanelTest {
    @Test fun sevenSemanticRowsPreservePinAndSavedMode() {
        var record: String? = null
        var writes = 0
        val bindings = PhoneHidBindings({ record }) { record = it; writes++; true }
        val original = PhoneHidBinding(PhoneHidButton(PhoneHidDeviceIdentity("original pin", 1, 2), 100, 200), "Remote", "Original Mode")
        bindings.assign(PhoneHidAction.MODE, original)
        val originalRecord = record
        val input = PanelController(bindings)
        val pin = PhoneHidPinRuntime()
        val runtime = PhoneHidRuntime(input, pin)
        val panel = PhoneHidPanel(Context(), runtime) {}
        val roles = PhoneHidAction.entries
        val rows = panel.children.filterIsInstance<Button>().filter { it.text?.contains(':') == true }
        assertEquals(listOf("Tap: Unassigned for this device", "Scroll down: Unassigned for this device",
            "Scroll up: Unassigned for this device", "Back: Unassigned for this device",
            "Home: Unassigned for this device", "Lock/Wake: Unassigned for this device",
            "Mode: Remote: Original Mode · Tap to switch Normal and Anchor. Hold for 800 ms and release for Anchor Settings."), rows.map { it.text.toString() })
        panel.open()
        roles.forEachIndexed { index, role ->
            assertTrue(rows[index].isEnabled)
            assertTrue(rows[index].performClick())
            assertEquals(role, input.selected)
            panel.refresh()
            assertEquals(listOf(index), rows.indices.filter { rows[it].isSelected })
        }
        panel.close(); panel.open()
        pin.state = pin.state.copy(intercepted = false, phase = "DISCONNECTED")
        panel.refresh()
        assertTrue(rows.none { it.isEnabled })
        pin.state = pin.state.copy(intercepted = true, phase = "ACTIVE")
        panel.refresh()
        assertTrue(rows.all { it.isEnabled })
        assertEquals(0, pin.mutations)
        assertEquals("original pin", pin.state.savedKey)
        assertEquals(originalRecord, record)
        assertEquals(1, writes)
        assertEquals(original, bindings.binding(PhoneHidAction.MODE))
        assertNull(bindings.binding(PhoneHidAction.BACK))
    }
}
