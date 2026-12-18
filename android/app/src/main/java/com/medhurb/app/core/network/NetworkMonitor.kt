package com.medhurb.app.core.network

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Process-wide connectivity monitor used by repositories and UI state holders.
 * The application owns one instance for the lifetime of the process.
 */
class NetworkMonitor(context: Context) {
    private val appContext = context.applicationContext
    private val connectivityManager =
        appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager

    private val _isOnline = MutableStateFlow(readCurrentConnectivity())
    val isOnlineFlow: StateFlow<Boolean> = _isOnline.asStateFlow()

    /** Current connectivity snapshot for synchronous decisions. */
    val isOnline: Boolean
        get() = _isOnline.value

    /** Compatibility method for repository call sites. */
    fun isOnline(): Boolean = _isOnline.value

    private val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            refresh()
        }

        override fun onLost(network: Network) {
            refresh()
        }

        override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
            refresh()
        }
    }

    init {
        runCatching {
            connectivityManager.registerDefaultNetworkCallback(callback)
        }.onFailure {
            // Keep the initial snapshot; callers can still query connectivity on demand.
        }
    }

    fun refresh(): Boolean {
        val online = readCurrentConnectivity()
        _isOnline.value = online
        return online
    }

    private fun readCurrentConnectivity(): Boolean {
        val network = connectivityManager.activeNetwork ?: return false
        val capabilities = connectivityManager.getNetworkCapabilities(network) ?: return false
        return capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
            capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
    }
}
