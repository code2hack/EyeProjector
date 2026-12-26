package com.code2hack.eyeprojector.directhost.hid

import android.content.Context
import android.graphics.Color
import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.LinearLayout
import android.widget.Spinner
import android.widget.TextView
import com.code2hack.eyeprojector.protocol.PhoneHidAction
import com.code2hack.eyeprojector.protocol.PhoneHidGestureRecognizer.Companion.LONG_PRESS_MS
import java.io.Closeable

/** Select a physical group, establish interception, then learn complete inputs. */
internal class PhoneHidPanel(context: Context, private val runtime: PhoneHidRuntime, back: () -> Unit) : LinearLayout(context) {
    private val input = runtime.controller
    private val availability = text()
    private val profile = text()
    private val message = text()
    private val received = text().apply {
        maxLines = 1
        contentDescription = "Last received pinned HID input"
    }
    private val devices = Spinner(context)
    private val androidLabel = text()
    private val androidDevices = Spinner(context)
    private val androidSettings = button("Android key fallback settings") { runtime.openSettings() }
    private val pin = button("Pin selected device") { runtime.pin.pinSelected() }
    private val unpin = button("Unpin device") { runtime.pin.unpin() }
    private val reset = button("Reset selected profile") { runtime.resetSelectedProfile() }
    private val rows = linkedMapOf<PhoneHidAction, Button>()
    private var deviceKeys = emptyList<String>()
    private var deviceLabels = emptyList<String>()
    private var updatingDevices = false
    private var androidKeys = emptyList<String>()
    private var androidLabels = emptyList<String>()
    private var updatingAndroid = false
    private var subscription: Closeable? = null

    init {
        orientation = VERTICAL
        setBackgroundColor(Color.BLACK)
        addView(text().apply { text = "Pinned HID controls"; textSize = 22f })
        addView(availability)
        addView(devices, LayoutParams(-1, -2))
        devices.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                if (!updatingDevices) deviceKeys.getOrNull(position)?.let(runtime.pin::select)
            }
            override fun onNothingSelected(parent: AdapterView<*>?) = Unit
        }
        addView(button("Refresh connected devices") { runtime.refresh() }, LayoutParams(-1, -2))
        addView(pin, LayoutParams(-1, -2))
        addView(androidLabel.apply { text = "Saved Android key profiles · fallback without interception" })
        addView(androidDevices, LayoutParams(-1, -2))
        androidDevices.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                if (!updatingAndroid) androidKeys.getOrNull(position - 1)?.let(runtime::selectAndroidProfile)
            }
            override fun onNothingSelected(parent: AdapterView<*>?) = Unit
        }
        addView(androidSettings, LayoutParams(-1, -2))
        addView(profile)
        addView(message)
        addView(received, LayoutParams(-1, (32 * resources.displayMetrics.density).toInt()))
        for (action in PhoneHidAction.entries) rows[action] = button("") { input.select(action) }.also {
            addView(it, LayoutParams(-1, -2))
        }
        addView(unpin, LayoutParams(-1, -2))
        addView(reset, LayoutParams(-1, -2))
        addView(button("Back", back), LayoutParams(-1, -2))
        refresh()
    }

    fun open() {
        subscription?.close()
        subscription = runtime.observe(::refresh)
        input.resumePage()
        runtime.refresh()
        refresh()
    }

    fun close() {
        val old = subscription
        subscription = null
        old?.close()
        input.closePage()
    }

    fun refresh() {
        val owner = runtime.pin.state
        val pinned = runtime.pin.pinnedKey
        val choices = owner.devices.filter { pinned == null || it.key == pinned }
        val names = choices.map { device ->
            "${device.name} (${device.vendorId}:${device.productId}) · ${device.collectionCount} collection(s)" +
                if (device.hasTouch) " · gestures" else ""
        }.ifEmpty {
            if (pinned == null) emptyList() else listOf("${owner.savedName ?: "Pinned device"} · disconnected")
        }
        val keys = if (pinned != null) listOf(pinned) else choices.map { it.key }
        if (keys != deviceKeys || names != deviceLabels) {
            updatingDevices = true
            deviceKeys = keys; deviceLabels = names
            devices.adapter = ArrayAdapter(context, android.R.layout.simple_spinner_dropdown_item,
                if (names.isEmpty()) listOf("No connected physical HID devices") else names)
            updatingDevices = false
        }
        val selection = deviceKeys.indexOf(runtime.pin.selectedKey)
        if (selection >= 0 && selection != devices.selectedItemPosition) {
            updatingDevices = true
            devices.setSelection(selection)
            updatingDevices = false
        }
        devices.isEnabled = runtime.pin.canSelectDevice && keys.isNotEmpty()
        pin.isEnabled = runtime.pin.canPinSelected
        unpin.isEnabled = pinned != null || owner.intercepted || owner.phase == "RELEASING"
        reset.isEnabled = input.profileKey != null && owner.phase != "RELEASING"
        profile.text = runtime.selectedProfileName?.let { "Selected profile: $it" } ?: "No device profile selected"
        val savedAndroid = runtime.androidProfiles
        val androidNames = savedAndroid.map { it.second }
        val savedKeys = savedAndroid.map { it.first }
        updatingAndroid = true
        if (androidKeys != savedKeys || androidLabels != androidNames) {
            androidKeys = savedKeys; androidLabels = androidNames
            androidDevices.adapter = ArrayAdapter(context, android.R.layout.simple_spinner_dropdown_item,
                listOf("Choose an Android key profile") + androidNames)
        }
        val androidIndex = androidKeys.indexOf(runtime.androidProfileKey) + 1
        if (androidDevices.selectedItemPosition != androidIndex) androidDevices.setSelection(androidIndex)
        updatingAndroid = false
        androidDevices.isEnabled = !runtime.pin.ownsRoute
        for (view in listOf(androidLabel, androidDevices, androidSettings))
            view.visibility = if (savedAndroid.isEmpty()) View.GONE else View.VISIBLE
        pin.text = when {
            owner.intercepted -> "Device pinned"
            pinned != null -> "Retry pin / interception"
            else -> "Pin selected device"
        }
        availability.text = when {
            owner.intercepted -> "${owner.savedName ?: "Pinned device"}: intercepted (${owner.collectionCount} collections). Dedicated until Unpin, including unassigned inputs."
            owner.savedKey != null -> "Saved pin: ${owner.savedName ?: "device"}. Interception unavailable · ${owner.phase.lowercase()}."
            owner.phase == "RELEASING" -> "Releasing interception. Saved device profiles are retained…"
            runtime.androidControlsActive -> "Android key fallback: ${runtime.selectedProfileName}. Unassigned keys keep their normal Android route. Pin takes priority."
            else -> "Select a connected physical HID device, then Pin it. Projection Stop keeps a pin active."
        }
        message.text = when {
            owner.error != null -> owner.error
            runtime.profileError != null -> runtime.profileError
            input.bindings.error != null -> input.bindings.error
            input.saving > 0 -> "Saving Phone bindings."
            !owner.intercepted && !runtime.androidControlsActive ->
                "Pin a physical device, or enable Accessibility and select a saved Android key profile. Unpin keeps every profile; Reset clears only the selected profile."
            input.capturing && input.selected?.learnsSingleOnly == false ->
                "Hold for $LONG_PRESS_MS ms to record a long press, or pause after clicking."
            input.selected == PhoneHidAction.MODE -> "Tap once briefly to assign Mode. Hold for $LONG_PRESS_MS ms to open Anchor Settings."
            input.selected != null -> if (input.selected!!.learnsSingleOnly)
                "Use one short click to assign ${label(input.selected!!)}."
                else "Use a short press, a $LONG_PRESS_MS ms hold, or a multi-click to assign ${label(input.selected!!)}."
            else -> "Select an action, then use the pinned device. For Y05, press its physical Up button when assigning Scroll up, even if it sends a downward stroke."
        }
        received.text = input.receivedText
        rows.forEach { (action, row) ->
            val saved = input.bindings.binding(action)
            val binding = saved?.takeIf { value ->
                owner.savedKey?.let { PhoneHidPinRuntime.bindingMatchesDevice(value, it) } ?: true
            }
            val assignment = binding?.let {
                val usage = if (action == PhoneHidAction.MODE)
                    "Tap to switch Normal and Anchor. Hold for $LONG_PRESS_MS ms to open Anchor Settings."
                else gestureLabel(it.gesture)
                "${it.deviceName}: ${it.keyLabel} · $usage"
            }
                ?: if (owner.savedKey == null) "Unassigned" else "Unassigned for this device"
            row.text = "${label(action)}: $assignment"
            row.isSelected = input.selected == action
            row.isEnabled = owner.intercepted || runtime.androidControlsActive
        }
    }

    private fun text() = TextView(context).apply { setTextColor(Color.WHITE) }
    private fun button(text: String, action: () -> Unit) = Button(context).apply {
        isAllCaps = false; this.text = text; setTextColor(Color.WHITE)
        minimumHeight = (48 * resources.displayMetrics.density).toInt()
        setOnClickListener { if (runtime.userControl()) action() }
    }
    private fun gestureLabel(gesture: com.code2hack.eyeprojector.protocol.PhoneHidGesture) = when (gesture.kind) {
        com.code2hack.eyeprojector.protocol.PhoneHidGesture.Kind.SINGLE -> "Short press"
        com.code2hack.eyeprojector.protocol.PhoneHidGesture.Kind.LONG -> "Long press ($LONG_PRESS_MS ms)"
        com.code2hack.eyeprojector.protocol.PhoneHidGesture.Kind.MULTI -> "${gesture.clicks} clicks"
    }
    private fun label(action: PhoneHidAction) = when (action) {
        PhoneHidAction.TAP -> "Tap"
        PhoneHidAction.SCROLL_DOWN -> "Scroll down"
        PhoneHidAction.SCROLL_UP -> "Scroll up"
        PhoneHidAction.BACK -> "Back"
        PhoneHidAction.HOME -> "Home"
        PhoneHidAction.LOCK -> "Lock/Wake"
        PhoneHidAction.MODE -> "Mode"
    }
}
