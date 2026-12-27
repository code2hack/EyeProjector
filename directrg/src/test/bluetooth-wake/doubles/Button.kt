package android.widget

import android.app.Activity

open class Button(activity: Activity) {
    var isAllCaps = true
    var text = ""
    private lateinit var listener: (Button) -> Unit
    fun setOnClickListener(listener: (Button) -> Unit) { this.listener = listener }
    fun performClick() { listener(this) }
    open fun onDetachedFromWindow() = Unit
    open fun onAttachedToWindow() = Unit
}
