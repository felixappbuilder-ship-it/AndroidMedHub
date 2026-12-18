package com.medhurb.app.core.network

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
import android.os.SystemClock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Single source of truth for device network connectivity across MedVix.
 * Replaces legacy scripts/offline.js and consolidates ConnectivityManager
 * handling previously duplicated across SyncManager and ResourceGuard.
 *
 * Requires <uses-permission android:name="android.permission.ACCESS_NETWORK_STATE" />.
 */
class NetworkMonitor(
    context: Context,
    externalScope: CoroutineScope? = null
) {

    enum class NetworkTransport {
        WIFI,
        CELLULAR,
        ETHERNET,
        VPN,
        OTHER,
        NONE
    }

    data class NetworkSnapshot(
        val isOnline: Boolean = false,
        val hasInternet: Boolean = false,
        val isValidated: Boolean = false,
        val isWifi: Boolean = false,
        val isCellular: Boolean = false,
        val isMetered: Boolean = true, // Fail-closed to protect mobile data bundles
        val isRoaming: Boolean = false,
        val isBlocked: Boolean = false,
        val transport: NetworkTransport = NetworkTransport.NONE
    ) {
        val isUnmetered: Boolean
            get() = isOnline && !isMetered
    }

    /**
     * Wrapper for [isOnline] that is both a [StateFlow] (for `.value`, `.collect`,
     * `.distinctUntilChanged`, etc.) and callable as a function (for `isOnline()`).
     *
     * Lets call sites use either the StateFlow API or the direct Boolean accessor
     * without maintaining two separate properties.
     */
    class OnlineStatusFlow(
        private val delegate: StateFlow<Boolean>
    ) : StateFlow<Boolean> by delegate {
        /** Returns the current connectivity snapshot as a plain Boolean. */
        operator fun invoke(): Boolean = value
    }

    companion object {
        private const val RECONNECT_STABILIZATION_DELAY_MS = 2_000L
        private const val NETWORK_FLAP_COOLDOWN_MS = 10_000L

        /**
         * Stateless one-shot network read usable from static/object governors
         * such as ResourceGuard without holding an instance reference.
         */
        fun readCurrentSnapshot(context: Context): NetworkSnapshot {
            val cm = context.applicationContext
                .getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                ?: return NetworkSnapshot()
            val activeNetwork = cm.activeNetwork ?: return NetworkSnapshot()
            val caps = cm.getNetworkCapabilities(activeNetwork) ?: return NetworkSnapshot()
            return buildSnapshot(cm = cm, network = activeNetwork, caps = caps, isBlocked = false)
        }

        private fun buildSnapshot(
            cm: ConnectivityManager,
            network: Network?,
            caps: NetworkCapabilities?,
            isBlocked: Boolean = false
        ): NetworkSnapshot {
            if (network == null || caps == null) {
                return NetworkSnapshot()
            }

            val hasInternet = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            val isValidated = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
            val isWifi = caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
            val isCellular = caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)
            val isEthernet = caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
            val isVpn = caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)

            val isMetered = !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) ||
                (cm.activeNetwork == network && cm.isActiveNetworkMetered)

            val isRoaming = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_ROAMING)
            } else {
                false
            }

            val transport = when {
                isWifi -> NetworkTransport.WIFI
                isCellular -> NetworkTransport.CELLULAR
                isEthernet -> NetworkTransport.ETHERNET
                isVpn -> NetworkTransport.VPN
                else -> NetworkTransport.OTHER
            }

            return NetworkSnapshot(
                isOnline = hasInternet && isValidated,
                hasInternet = hasInternet,
                isValidated = isValidated,
                isWifi = isWifi,
                isCellular = isCellular,
                isMetered = isMetered,
                isRoaming = isRoaming,
                isBlocked = isBlocked,
                transport = transport
            )
        }
    }

    private val appContext = context.applicationContext
    private val connectivityManager =
        appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager

    private val ownsScope = externalScope == null
    private val scope = externalScope ?: CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private val stateLock = Any()
    private val isRegistered = AtomicBoolean(false)
    private val lastReconnectTriggerMs = AtomicLong(-1L)
    private val lastUnmeteredTriggerMs = AtomicLong(-1L)

    @Volatile
    private var currentNetwork: Network? = null

    private var reconnectJob: Job? = null
    private var unmeteredJob: Job? = null

    private val initialSnapshot = readSnapshotSafe()

    private val _networkState = MutableStateFlow(initialSnapshot)
    val networkState: StateFlow<NetworkSnapshot> = _networkState.asStateFlow()

    private val _isOnline = MutableStateFlow(initialSnapshot.isOnline)

    /**
     * Online connectivity, callable both as a StateFlow (`isOnline.value`,
     * `isOnline.collect { }`) and as a function (`isOnline()` returns Boolean).
     */
    val isOnline: OnlineStatusFlow = OnlineStatusFlow(_isOnline.asStateFlow())

    /**
     * Plain StateFlow alias for callers that only need flow semantics
     * (e.g. `ResourceBrowserViewModel`). Points at the same underlying flow
     * as [isOnline], so values are always in sync.
     */
    val isOnlineFlow: StateFlow<Boolean> get() = isOnline

    private val _isWifi = MutableStateFlow(initialSnapshot.isWifi)
    val isWifi: StateFlow<Boolean> = _isWifi.asStateFlow()

    private val _isMetered = MutableStateFlow(initialSnapshot.isMetered)
    val isMetered: StateFlow<Boolean> = _isMetered.asStateFlow()

    private val _isRoaming = MutableStateFlow(initialSnapshot.isRoaming)
    val isRoaming: StateFlow<Boolean> = _isRoaming.asStateFlow()

    /**
     * Emits after a 2s stabilization delay (with 10s flap cooldown) when the device
     * transitions from offline -> validated online.
     */
    private val _reconnectEvents = MutableSharedFlow<NetworkSnapshot>(
        extraBufferCapacity = 1,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )
    val reconnectEvents: SharedFlow<NetworkSnapshot> = _reconnectEvents.asSharedFlow()

    /**
     * Emits after a 2s stabilization delay (with 10s flap cooldown) when an already-online
     * device switches from metered -> unmetered (e.g. cellular -> Wi-Fi) so deferred
     * heavy asset downloads can resume automatically.
     */
    private val _unmeteredRestoredEvents = MutableSharedFlow<NetworkSnapshot>(
        extraBufferCapacity = 1,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )
    val unmeteredRestoredEvents: SharedFlow<NetworkSnapshot> = _unmeteredRestoredEvents.asSharedFlow()

    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            val cm = connectivityManager ?: return
            currentNetwork = network
            val caps = cm.getNetworkCapabilities(network)
            applySnapshot(buildSnapshot(cm = cm, network = network, caps = caps, isBlocked = false))
        }

        override fun onCapabilitiesChanged(
            network: Network,
            networkCapabilities: NetworkCapabilities
        ) {
            val cm = connectivityManager ?: return
            val keepBlocked = (currentNetwork == network) && _networkState.value.isBlocked
            currentNetwork = network
            applySnapshot(
                buildSnapshot(
                    cm = cm,
                    network = network,
                    caps = networkCapabilities,
                    isBlocked = keepBlocked
                )
            )
        }

        override fun onLost(network: Network) {
            val cm = connectivityManager ?: return
            val active = cm.activeNetwork
            // On handoffs (Wi-Fi -> cellular), re-inspect the new active network instead of flapping offline.
            val next = if (active == null || active == network) {
                currentNetwork = null
                NetworkSnapshot()
            } else {
                currentNetwork = active
                buildSnapshot(
                    cm = cm,
                    network = active,
                    caps = cm.getNetworkCapabilities(active),
                    isBlocked = false
                )
            }
            applySnapshot(next)
        }

        override fun onUnavailable() {
            currentNetwork = null
            applySnapshot(NetworkSnapshot())
        }

        override fun onBlockedStatusChanged(network: Network, blocked: Boolean) {
            val cm = connectivityManager ?: return
            val tracked = currentNetwork
            if (tracked != null && tracked != network) return
            currentNetwork = network
            val caps = cm.getNetworkCapabilities(network)
            applySnapshot(buildSnapshot(cm = cm, network = network, caps = caps, isBlocked = blocked))
        }
    }

    init {
        register()
    }

    /**
     * Registers the system default network callback. Idempotent and safe to call
     * from MedvixApplication.onCreate() or after unregister().
     */
    fun register() {
        if (!isRegistered.compareAndSet(false, true)) return
        val cm = connectivityManager ?: run {
            isRegistered.set(false)
            return
        }
        try {
            cm.registerDefaultNetworkCallback(networkCallback)
            checkCurrentConnectivity()
        } catch (_: Exception) {
            // Leave unregistered so a later register() retry is possible on restricted OEM ROMs
            isRegistered.set(false)
            checkCurrentConnectivity()
        }
    }

    /**
     * Unregisters the callback and cancels any pending reconnect debounce jobs.
     * Safe to pair with a subsequent register() call.
     */
    fun unregister() {
        if (isRegistered.compareAndSet(true, false)) {
            runCatching {
                connectivityManager?.unregisterNetworkCallback(networkCallback)
            }
        }
        currentNetwork = null
        synchronized(stateLock) {
            reconnectJob?.cancel()
            reconnectJob = null
            unmeteredJob?.cancel()
            unmeteredJob = null
        }
    }

    /**
     * Permanently tears down callback registration and cancels the internal scope
     * (only if no external scope was supplied).
     */
    fun close() {
        unregister()
        if (ownsScope) {
            scope.cancel()
        }
    }

    /**
     * Synchronously queries the active network, updates all StateFlows immediately,
     * and returns whether validated internet connectivity is currently available.
     */
    fun checkCurrentConnectivity(): Boolean {
        val snapshot = readSnapshotSafe()
        applySnapshot(snapshot)
        return snapshot.isOnline
    }

    private fun readSnapshotSafe(): NetworkSnapshot {
        val cm = connectivityManager ?: return NetworkSnapshot()
        val active = cm.activeNetwork ?: run {
            currentNetwork = null
            return NetworkSnapshot()
        }
        val keepBlocked = (currentNetwork == active) && _networkState.value.isBlocked
        currentNetwork = active
        val caps = cm.getNetworkCapabilities(active)
        return buildSnapshot(cm = cm, network = active, caps = caps, isBlocked = keepBlocked)
    }

    private fun applySnapshot(next: NetworkSnapshot) {
        val previous: NetworkSnapshot
        synchronized(stateLock) {
            previous = _networkState.value
            _networkState.value = next
            _isOnline.value = next.isOnline
            _isWifi.value = next.isWifi
            _isMetered.value = next.isMetered
            _isRoaming.value = next.isRoaming

            if (!next.isOnline) {
                reconnectJob?.cancel()
                reconnectJob = null
                unmeteredJob?.cancel()
                unmeteredJob = null
            } else if (!next.isUnmetered) {
                unmeteredJob?.cancel()
                unmeteredJob = null
            }
        }

        if (!next.isOnline) return

        if (!previous.isOnline) {
            scheduleReconnectEmit()
        } else if (!previous.isUnmetered && next.isUnmetered) {
            scheduleUnmeteredEmit()
        }
    }

    private fun scheduleReconnectEmit() {
        val now = SystemClock.elapsedRealtime()
        val last = lastReconnectTriggerMs.get()
        if (last >= 0L && (now - last) < NETWORK_FLAP_COOLDOWN_MS) return
        if (!lastReconnectTriggerMs.compareAndSet(last, now)) return

        synchronized(stateLock) {
            reconnectJob?.cancel()
            reconnectJob = scope.launch {
                delay(RECONNECT_STABILIZATION_DELAY_MS)
                val current = _networkState.value
                if (current.isOnline) {
                    _reconnectEvents.tryEmit(current)
                }
            }
        }
    }

    private fun scheduleUnmeteredEmit() {
        val now = SystemClock.elapsedRealtime()
        val last = lastUnmeteredTriggerMs.get()
        if (last >= 0L && (now - last) < NETWORK_FLAP_COOLDOWN_MS) return
        if (!lastUnmeteredTriggerMs.compareAndSet(last, now)) return

        synchronized(stateLock) {
            unmeteredJob?.cancel()
            unmeteredJob = scope.launch {
                delay(RECONNECT_STABILIZATION_DELAY_MS)
                val current = _networkState.value
                if (current.isUnmetered) {
                    _unmeteredRestoredEvents.tryEmit(current)
                }
            }
        }
    }
}