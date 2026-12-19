package com.medhurb.app.core.events

import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.filterIsInstance

/**
 * Native Kotlin replacement for scripts/events.js.
 *
 * Uses a type-safe SharedFlow instead of raw string callbacks so Activities,
 * Fragments, ViewModels, and background Workers can communicate safely without
 * leaking listeners.
 */
object AppEventBus {

    private val _events = MutableSharedFlow<AppEvent>(
        replay = 0,
        extraBufferCapacity = 64,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )
    val events: SharedFlow<AppEvent> = _events.asSharedFlow()

    /**
     * Non-suspending emit (safe to call from background threads or callbacks).
     */
    fun emit(event: AppEvent): Boolean {
        return _events.tryEmit(event)
    }

    /**
     * Suspending emit (guarantees delivery when buffer is full).
     */
    suspend fun emitSuspend(event: AppEvent) {
        _events.emit(event)
    }

    /**
     * Observe only a specific event type, e.g.:
     * AppEventBus.on<AppEvent.TimeTamperDetected>().collect { ... }
     */
    inline fun <reified T : AppEvent> on() = events.filterIsInstance<T>()
}

/**
 * Strongly-typed application events replacing string event names across MedVix.
 */
sealed interface AppEvent {
    // Security & Time
    data class TimeTamperDetected(val driftMs: Long = 0L) : AppEvent
    data class AccountLocked(val reason: String) : AppEvent
    data object SessionExpired : AppEvent
    data object ForceLogout : AppEvent
    data object DeviceMismatchWarning : AppEvent

    // Network & Sync
    data class ConnectivityChanged(val isOnline: Boolean) : AppEvent
    data object SyncCompleted : AppEvent

    // Account & Billing
    data object UserLoggedIn : AppEvent
    data object UserLoggedOut : AppEvent
    data object SubscriptionUpdated : AppEvent

    // Exams, Resources, Viewer & Notifications
    data class ExamCompleted(
        val examId: String,
        val subject: String,
        val scorePercentage: Double
    ) : AppEvent
    data class NewNotifications(val count: Int = 1) : AppEvent
}