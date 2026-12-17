package com.medhurb.app.domain.exam

import android.os.SystemClock
import com.medhurb.app.data.repository.QuestionRepository.ExamQuestion
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.Locale
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

/**
 * ============================================================================
 * ExamTimer — Tamper-Proof Monotonic Exam & Per-Question Timer
 * ============================================================================
 * Replaces `timer.js` with an Android [SystemClock.elapsedRealtime] backed
 * timer immune to manual device clock changes.
 *
 * Preserves exact `timer.js` constants and behavior:
 *  - Difficulty durations: 1 -> 21s, 2 -> 30s, 3 -> 42s, 4 -> 54s, 5 -> 54s
 *  - Color thresholds: >70% GREEN, 30–70% YELLOW, <=30% RED (<5% flashing)
 *  - 100ms tick cadence with pause/resume compensation
 *  - Untimed (`NONE`) mode still tracks active elapsed time for analytics
 */
class ExamTimer(
    val difficulty: Int = 3,
    val timingMode: TimingMode = TimingMode.ADAPTIVE,
    val customTimeSec: Int? = null
) {

    enum class TimingMode {
        ADAPTIVE,
        FIXED,
        NONE;

        companion object {
            fun fromString(raw: String?): TimingMode = when (raw?.trim()?.lowercase(Locale.US)) {
                "adaptive" -> ADAPTIVE
                "fixed" -> FIXED
                "none", "untimed", "off" -> NONE
                else -> ADAPTIVE
            }
        }
    }

    enum class TimerColor {
        GREEN,
        YELLOW,
        RED
    }

    data class TimerTickState(
        val remainingMs: Long,
        val totalMs: Long,
        val percentage: Double,
        val color: TimerColor,
        val shouldFlash: Boolean,
        val formattedTime: String,
        val isRunning: Boolean,
        val isPaused: Boolean,
        val isExpired: Boolean
    )

    companion object {
        /** Difficulty-to-time mapping in milliseconds (exact `timer.js` parity). */
        val DIFFICULTY_TIMES_MS: Map<Int, Long> = mapOf(
            1 to 21_000L, // Easy: 21 seconds
            2 to 30_000L, // Medium: 30 seconds
            3 to 42_000L, // Hard: 42 seconds
            4 to 54_000L, // Expert: 54 seconds
            5 to 54_000L  // Expert level 5: 54 seconds
        )

        const val DEFAULT_QUESTION_TIME_MS = 42_000L
        const val DEFAULT_TIMER_FALLBACK_MS = 30_000L
        const val TICK_INTERVAL_MS = 100L

        const val THRESHOLD_GREEN = 0.70
        const val THRESHOLD_YELLOW = 0.30
        const val THRESHOLD_RED_FLASH = 0.05

        /**
         * Calculates total adaptive time in seconds for a list of questions.
         * Matches `getTotalTimeForQuestions(questions)` in `timer.js`.
         */
        fun getTotalTimeSecondsForQuestions(questions: List<ExamQuestion>): Int {
            if (questions.isEmpty()) return 0
            var totalMs = 0L
            for (q in questions) {
                val diff = if (q.difficulty in 1..5) q.difficulty else 3
                totalMs += DIFFICULTY_TIMES_MS[diff] ?: DEFAULT_QUESTION_TIME_MS
            }
            return (totalMs / 1000L).toInt()
        }

        /**
         * Calculates total adaptive time in milliseconds for a list of questions.
         */
        fun getTotalTimeMillisForQuestions(questions: List<ExamQuestion>): Long {
            if (questions.isEmpty()) return 0L
            var totalMs = 0L
            for (q in questions) {
                val diff = if (q.difficulty in 1..5) q.difficulty else 3
                totalMs += DIFFICULTY_TIMES_MS[diff] ?: DEFAULT_QUESTION_TIME_MS
            }
            return totalMs
        }

        /**
         * Formats milliseconds to `MM:SS` (or `HH:MM:SS` if >= 1 hour), matching
         * `formatTime(ms)` -> `utils.formatTime(Math.floor(ms / 1000))`.
         */
        fun formatTime(ms: Long): String {
            val totalSec = max(0L, floor(ms.coerceAtLeast(0L) / 1000.0).toLong())
            val hours = totalSec / 3600L
            val minutes = (totalSec % 3600L) / 60L
            val seconds = totalSec % 60L
            return if (hours > 0L) {
                String.format(Locale.US, "%02d:%02d:%02d", hours, minutes, seconds)
            } else {
                String.format(Locale.US, "%02d:%02d", minutes, seconds)
            }
        }

        /** Factory helper matching `createTimer(difficulty, timingMode, customTime)`. */
        fun create(
            difficulty: Int = 3,
            timingMode: String = "adaptive",
            customTimeSec: Int? = null
        ): ExamTimer {
            return ExamTimer(
                difficulty = difficulty,
                timingMode = TimingMode.fromString(timingMode),
                customTimeSec = customTimeSec
            )
        }
    }

    val totalTimeMs: Long? = calculateTotalTimeMs()

    @Volatile
    private var timeRemainingMs: Long = totalTimeMs ?: 0L

    @Volatile
    private var startElapsedMs: Long? = null

    @Volatile
    private var isPaused: Boolean = false

    @Volatile
    private var pauseDurationMs: Long = 0L

    @Volatile
    private var pauseStartElapsedMs: Long? = null

    private var tickerJob: Job? = null

    private val _state = MutableStateFlow(
        TimerTickState(
            remainingMs = timeRemainingMs,
            totalMs = totalTimeMs ?: 0L,
            percentage = if ((totalTimeMs ?: 0L) > 0L) 1.0 else 0.0,
            color = TimerColor.GREEN,
            shouldFlash = false,
            formattedTime = formatTime(timeRemainingMs),
            isRunning = false,
            isPaused = false,
            isExpired = false
        )
    )
    val state: StateFlow<TimerTickState> = _state.asStateFlow()

    private fun calculateTotalTimeMs(): Long? {
        return when (timingMode) {
            TimingMode.NONE -> null
            TimingMode.FIXED -> max(1, customTimeSec ?: 30) * 1000L
            TimingMode.ADAPTIVE -> DIFFICULTY_TIMES_MS[difficulty] ?: DEFAULT_TIMER_FALLBACK_MS
        }
    }

    private fun computeColor(percentage: Double): TimerColor = when {
        percentage > THRESHOLD_GREEN -> TimerColor.GREEN
        percentage > THRESHOLD_YELLOW -> TimerColor.YELLOW
        else -> TimerColor.RED
    }

    /**
     * Starts the monotonic timer on [scope].
     * Emits ticks every 100ms via both [state] and [onTick], firing [onExpire]
     * once when [timeRemainingMs] reaches 0.
     */
    fun start(
        scope: CoroutineScope,
        onTick: ((TimerTickState) -> Unit)? = null,
        onExpire: (() -> Unit)? = null
    ) {
        stop()
        val nowElapsed = SystemClock.elapsedRealtime()
        startElapsedMs = nowElapsed - pauseDurationMs
        pauseDurationMs = 0L
        isPaused = false
        pauseStartElapsedMs = null

        val limitMs = totalTimeMs
        if (timingMode == TimingMode.NONE || limitMs == null || limitMs <= 0L) {
            _state.value = _state.value.copy(isRunning = true, isPaused = false, isExpired = false)
            return
        }

        tickerJob = scope.launch {
            while (isActive) {
                if (!isPaused) {
                    val startRef = startElapsedMs ?: SystemClock.elapsedRealtime()
                    val elapsed = max(0L, SystemClock.elapsedRealtime() - startRef)
                    val remaining = max(0L, limitMs - elapsed)
                    timeRemainingMs = remaining

                    val pct = (remaining.toDouble() / limitMs.toDouble()).coerceIn(0.0, 1.0)
                    val color = computeColor(pct)
                    val flash = pct < THRESHOLD_RED_FLASH
                    val expired = remaining <= 0L

                    val snapshot = TimerTickState(
                        remainingMs = remaining,
                        totalMs = limitMs,
                        percentage = pct,
                        color = color,
                        shouldFlash = flash,
                        formattedTime = formatTime(remaining),
                        isRunning = !expired,
                        isPaused = false,
                        isExpired = expired
                    )
                    _state.value = snapshot
                    onTick?.invoke(snapshot)

                    if (expired) {
                        stop()
                        onExpire?.invoke()
                        break
                    }
                }
                delay(TICK_INTERVAL_MS)
            }
        }
    }

    /** Pauses countdown and active elapsed tracking. */
    fun pause() {
        if (isPaused) return
        isPaused = true
        pauseStartElapsedMs = SystemClock.elapsedRealtime()
        _state.value = _state.value.copy(isPaused = true)
    }

    /** Resumes countdown, compensating [startElapsedMs] by the exact paused interval. */
    fun resume() {
        if (!isPaused) return
        val pauseStart = pauseStartElapsedMs
        if (pauseStart != null) {
            val delta = max(0L, SystemClock.elapsedRealtime() - pauseStart)
            pauseDurationMs += delta
            startElapsedMs = (startElapsedMs ?: SystemClock.elapsedRealtime()) + delta
        }
        isPaused = false
        pauseStartElapsedMs = null
        _state.value = _state.value.copy(isPaused = false)
    }

    /** Stops ticker coroutine without resetting accumulated spent time. */
    fun stop() {
        tickerJob?.cancel()
        tickerJob = null
        _state.value = _state.value.copy(isRunning = false)
    }

    /**
     * Returns active elapsed milliseconds (excluding paused intervals),
     * capped at [totalTimeMs] when running in timed mode.
     */
    fun getTimeSpentMs(): Long {
        val startRef = startElapsedMs ?: return 0L
        val now = SystemClock.elapsedRealtime()
        var elapsed = max(0L, now - startRef)
        val pauseStart = pauseStartElapsedMs
        if (isPaused && pauseStart != null) {
            elapsed = max(0L, elapsed - max(0L, now - pauseStart))
        }
        val limit = totalTimeMs
        return if (limit != null && limit > 0L) min(elapsed, limit) else elapsed
    }

    /** Returns active elapsed whole seconds (minimum 0). */
    fun getTimeSpentSeconds(): Int = (getTimeSpentMs() / 1000L).toInt()

    /** Returns remaining milliseconds (`0` when expired or untimed). */
    fun getRemainingMs(): Long = timeRemainingMs
}