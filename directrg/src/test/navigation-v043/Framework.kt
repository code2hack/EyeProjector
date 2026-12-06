package android.content

open class Context {
    open fun onBackPressed() {}
    val receivers = mutableListOf<BroadcastReceiver>()
    fun registerReceiver(receiver: BroadcastReceiver, filter: IntentFilter): Intent? { receivers.add(receiver); return null }
    fun registerReceiver(receiver: BroadcastReceiver, filter: IntentFilter, flags: Int): Intent? = registerReceiver(receiver, filter)
    fun unregisterReceiver(receiver: BroadcastReceiver) { check(receivers.remove(receiver)) }
    companion object { const val RECEIVER_EXPORTED = 2 }
}
abstract class BroadcastReceiver { abstract fun onReceive(context: Context, intent: Intent) }
class IntentFilter { fun addAction(action: String) {} }
class Intent(val action: String) {
    val categories = mutableSetOf<String>(); var flags = 0
    fun addCategory(category: String) = apply { categories.add(category) }
    fun addFlags(value: Int) = apply { flags = flags or value }
    companion object {
        const val ACTION_MAIN = "android.intent.action.MAIN"
        const val CATEGORY_HOME = "android.intent.category.HOME"
        const val FLAG_ACTIVITY_NEW_TASK = 0x10000000
    }
}
