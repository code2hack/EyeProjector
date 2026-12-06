package android.os
object SystemClock {
    var nowMs = 1000L
    fun uptimeMillis() = nowMs
    fun elapsedRealtimeNanos() = nowMs * 1_000_000
}
object Build { object VERSION { const val SDK_INT=35 } }
class Looper { companion object { private val main=Looper();fun myLooper()=main;fun getMainLooper()=main } }
interface IBinder
class Handler(looper:Looper) { fun post(action:()->Unit):Boolean { action();return true }; fun postAtTime(task:Runnable,deadline:Long)=true;fun removeCallbacks(task:Runnable) {} }
