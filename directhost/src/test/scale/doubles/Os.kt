package android.os

class Bundle {
    private val values = mutableMapOf<String, String?>()
    fun getString(key: String) = values[key]
    fun putString(key: String, value: String?) { values[key] = value }
}
class Looper { companion object { fun getMainLooper() = Looper() } }
class Handler(looper: Looper) {
    private val delayed = mutableSetOf<Runnable>()
    fun post(action: () -> Unit): Boolean { action(); return true }
    fun post(action: Runnable): Boolean { action.run(); return true }
    fun postDelayed(action: Runnable, delay: Long): Boolean { delayed.add(action); return true }
    fun removeCallbacks(action: Runnable) { delayed.remove(action) }
}
