package android.app

import android.bluetooth.BluetoothAdapter
import android.content.Context
import java.util.concurrent.LinkedBlockingQueue

open class Activity(adapter: BluetoothAdapter) : Context(adapter) {
    var isFinishing = false
    var isDestroyed = false
    var requested: List<String> = emptyList()
    var requestCode = 0
    val choices = LinkedBlockingQueue<List<Pair<String, () -> Unit>>>()
    fun requestPermissions(names: Array<String>, code: Int) {
        requested = names.toList()
        requestCode = code
    }
}

class AlertDialog {
    class Builder(private val activity: Activity) {
        private var items = emptyList<Pair<String, () -> Unit>>()
        fun setTitle(title: String) = this
        fun setNegativeButton(title: String, listener: Any?) = this
        fun setMessage(message: String) = this
        fun setItems(names: Array<String>, select: (Any, Int) -> Unit) = apply {
            items = names.mapIndexed { i, name -> name to { select(this, i) } }
        }
        fun show() { activity.choices.add(items) }
    }
}
