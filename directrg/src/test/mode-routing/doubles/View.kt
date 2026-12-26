package android.view
import android.content.Context
import android.util.AttributeSet
open class View(context:Context,attrs:AttributeSet?=null) {
    var isClickable=false;var isFocusable=false;var importantForAccessibility=0
    var visibility=VISIBLE
    fun invalidate() {}
    fun postOnAnimation(task:Runnable) {}
    fun postDelayed(task:Runnable,delay:Long)=true
    fun removeCallbacks(task:Runnable) {}
    open fun onDraw(canvas:android.graphics.Canvas) {}
    open fun onDetachedFromWindow() {}
    companion object { const val IMPORTANT_FOR_ACCESSIBILITY_NO=2;const val VISIBLE=0;const val GONE=8 }
}

class Surface
object Gravity { const val CENTER = 17 }
