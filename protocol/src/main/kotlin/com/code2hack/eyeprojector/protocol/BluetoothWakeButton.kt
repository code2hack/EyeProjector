package com.code2hack.eyeprojector.protocol

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.widget.Button

/** Optional setup in the existing pairing panel. An upgrade can request Nearby devices here too. */
class BluetoothWakeButton(private val activity: Activity, private val phone: Boolean) : Button(activity) {
    private var radio: AndroidBluetoothWake? = null
    private val refresh: () -> Unit = {
        val link = radio
        text = when {
            link == null -> "Bluetooth wake"
            !link.permitted() -> "Allow Nearby devices for Bluetooth wake"
            else -> link.status
        }
    }

    init {
        isAllCaps = false
        setOnClickListener {
            if (radio?.permitted() == true) configure()
            else activity.requestPermissions(arrayOf(Manifest.permission.BLUETOOTH_CONNECT), REQUEST)
        }
    }

    fun bind(link: AndroidBluetoothWake?) {
        radio?.remove(refresh)
        radio = link
        link?.observe(refresh)
        if (link == null) refresh()
    }

    override fun onDetachedFromWindow() {
        radio?.remove(refresh)
        super.onDetachedFromWindow()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        radio?.observe(refresh)
    }

    fun permissionResult(code: Int): Boolean {
        if (code != REQUEST) return false
        refresh()
        if (radio?.permitted() == true) configure()
        else radio?.changed?.invoke()
        return true
    }

    private fun configure() {
        val original = radio ?: return
        if (!phone) {
            original.changed()
            return
        }
        original.choices { choices ->
            if (radio !== original || activity.isFinishing || activity.isDestroyed) return@choices
            val dialog = AlertDialog.Builder(activity).setTitle("Choose the glasses already paired over Bluetooth")
                .setNegativeButton("Cancel", null)
            if (choices.isEmpty()) dialog.setMessage("No Bluetooth bonds available. Wi-Fi wake is still available.")
            else dialog.setItems(choices.map { it.label }.toTypedArray()) { _, index -> choices[index].select() }
            dialog.show()
        }
    }

    private companion object {
        const val REQUEST = 0x4254
    }
}
