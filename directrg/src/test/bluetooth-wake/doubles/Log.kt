package android.util

import java.util.concurrent.CopyOnWriteArrayList

object Log {
    val wake = CopyOnWriteArrayList<String>()
    @JvmStatic fun i(tag: String, message: String): Int {
        if (tag == "EyeProjectorWake") wake.add(message)
        return 0
    }
    @JvmStatic fun d(tag: String, message: String) = 0
    @JvmStatic fun e(tag: String, message: String, error: Throwable) = 0
    @JvmStatic fun w(tag: String, message: String) = 0
}
