package android.view

/** PhoneWindow looks up the controller on the decor installed by setContentView. */
class Window {
    fun setDecorFitsSystemWindows(fits: Boolean) {}
    private var decor: WindowInsetsController? = null
    fun installDecor() { decor = WindowInsetsController() }
    val insetsController: WindowInsetsController? get() = decor!!
}

object WindowInsets {
    object Type { fun systemBars() = 0 }
}

class WindowInsetsController {
    var systemBarsBehavior = 0
    fun hide(types: Int) {}
    companion object { const val BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE = 2 }
}
