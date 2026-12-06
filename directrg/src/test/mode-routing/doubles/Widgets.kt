package android.widget

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.drawable.GradientDrawable
import android.view.View

open class TextView(context: Context) : View(context) {
    var text = ""
    var gravity = 0
    fun setTextColor(color: Int) {}
}

class Button(context: Context) : TextView(context) {
    var isEnabled = true
    var stateDescription = ""
    var contentDescription = ""
    var minimumWidth = 0
    var minimumHeight = 0
    var background: GradientDrawable? = null
    val resources = Resources()
    private var click: (() -> Unit)? = null
    fun setTextColor(colors: ColorStateList) {}
    fun setOnClickListener(listener: () -> Unit) { click = listener }
    fun performClick() { if (isEnabled) checkNotNull(click).invoke() }
    class Resources { val displayMetrics = DisplayMetrics() }
    class DisplayMetrics { val density = 1f }
}

open class LinearLayout(val context: Context) : View(context) {
    var orientation = 0
    var gravity = 0
    fun setBackgroundColor(color: Int) {}
    fun addView(view: View, params: LayoutParams? = null) {}
    class LayoutParams(width: Int, height: Int, weight: Float)
    companion object { const val VERTICAL = 1 }
}
