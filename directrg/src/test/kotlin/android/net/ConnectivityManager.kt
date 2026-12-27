package android.net

/** JVM boundary for Android network identity and ordered callback delivery. */
data class Network(val id: Int)

class ConnectivityManager {
    open class NetworkCallback {
        open fun onAvailable(network: Network) = Unit
        open fun onLost(network: Network) = Unit
    }
}
