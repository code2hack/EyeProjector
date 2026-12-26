package android.view

/** Compilation boundary for projected Home. No system UI is present in the host harness. */
class Window {
    fun setDecorFitsSystemWindows(fits: Boolean) {}
    val insetsController: WindowInsetsController? = null
}

object WindowInsets {
    object Type { fun systemBars() = 0 }
}

class WindowInsetsController {
    var systemBarsBehavior = 0
    fun hide(types: Int) {}
    companion object { const val BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE = 2 }
}
