package com.code2hack.eyeprojector.directrg

import android.net.ConnectivityManager
import android.net.Network

/** Android delivers both callbacks on the service's main handler. */
internal class WifiRouteCallback(private val restored: (Boolean) -> Unit) : ConnectivityManager.NetworkCallback() {
    // Keep the first available route until it is lost. A replacement can arrive before that loss.
    private val networks = linkedSetOf<Network>()
    private var seenNetwork = false

    override fun onAvailable(network: Network) {
        if (!networks.add(network) || networks.size != 1) return
        val returning = seenNetwork
        seenNetwork = true
        restored(returning)
    }

    override fun onLost(network: Network) {
        val wasCurrent = networks.firstOrNull() == network
        networks.remove(network)
        if (wasCurrent && networks.isNotEmpty()) restored(true)
    }
}
