package android.os

class Looper {
    companion object {
        private val main = Looper()
        @JvmStatic fun getMainLooper() = main
        @JvmStatic fun myLooper() = main
    }
}
class Handler(private val looper: Looper) {
    fun post(action: Runnable): Boolean { action.run(); return true }
}
class HandlerThread(name: String) : Thread(name) {
    val looper = Looper()
    fun quitSafely() = true
}
