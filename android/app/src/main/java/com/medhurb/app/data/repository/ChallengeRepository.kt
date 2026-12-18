package com.medhurb.app.data.repository

import com.medhurb.app.core.events.AppEventBus
import com.medhurb.app.core.network.ConvexClient
import com.medhurb.app.core.network.NetworkMonitor
import com.medhurb.app.data.local.dao.AnalyticsDao
import com.medhurb.app.data.local.entity.AnalyticsEntity
import com.medhurb.app.data.local.prefs.AppPreferences
import com.medhurb.app.domain.exam.ChallengeOpponent
import com.medhurb.app.domain.exam.ExamConfig
import com.medhurb.app.domain.exam.ExamConfigCodec
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.json.JSONObject
import java.security.SecureRandom
import java.util.Locale

/**
 * ============================================================================
 * ChallengeRepository — Head-to-Head Challenge Lifecycle & Config Presets
 * ============================================================================
 * Replaces `exam-settings.js` state, Convex challenge RPCs, 3-second status
 * polling, pending exam config handoff, and exam preset persistence.
 *
 * Cross-User 1=1 Guarantee:
 *  - Creator encodes [ExamConfig] (including `seed` and `cycle`) via
 *    [ExamConfigCodec.encode] and uploads the `0x01` Base64URL blob to
 *    `challenges/actions:createChallenge`.
 *  - Joiner fetches the exact same blob via `challenges/actions:joinChallenge`
 *    and decodes it via [ExamConfigCodec.decode], ensuring both devices feed
 *    the identical `seed` & `cycle` into [DeterministicExamEngine].
 */
class ChallengeRepository(
    private val convexClient: ConvexClient,
    private val networkMonitor: NetworkMonitor,
    private val appPreferences: AppPreferences,
    private val analyticsDao: AnalyticsDao,
    private val appEventBus: AppEventBus
) {

    companion object {
        const val POLL_INTERVAL_MS = 3_000L
        private const val CACHE_CHALLENGE_STATE = "active_challenge_state"
        private const val CACHE_PENDING_CONFIG = "pending_exam_config"
        private const val CACHE_EXAM_PRESETS = "exam_settings_presets"
    }

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    private val repoScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val createMutex = Mutex()
    private var pollJob: Job? = null

    // ========================================================================
    // STATE & EVENT MODELS
    // ========================================================================

    @Serializable
    data class ChallengeState(
        val challengeId: String? = null,
        val challengeCode: String? = null,
        val status: String? = null, // "created" | "waiting" | "ready" | "in_progress" | "completed" | "archived"
        val opponent: ChallengeOpponent? = null,
        val seed: String? = null,
        val cycle: Int? = null,
        val expiresAt: Long? = null,
        val isCreator: Boolean = false,
        val isCreating: Boolean = false,
        val statusMessage: String = "",
        val error: String? = null
    )

    @Serializable
    data class ExamPreset(
        val name: String,
        val config: ExamConfig
    )

    sealed class ChallengeEvent {
        data class Created(val code: String, val expiresAt: Long?) : ChallengeEvent()
        data class InviteSent(val email: String) : ChallengeEvent()
        data class ReadyToStart(val config: ExamConfig) : ChallengeEvent()
        data class Error(val message: String) : ChallengeEvent()
    }

    data class ChallengeOpResult(
        val ok: Boolean,
        val code: String? = null,
        val config: ExamConfig? = null,
        val message: String? = null
    )

    private val _challengeState = MutableStateFlow(ChallengeState())
    val challengeState: StateFlow<ChallengeState> = _challengeState.asStateFlow()

    private val _events = MutableSharedFlow<ChallengeEvent>(extraBufferCapacity = 16)
    val events: SharedFlow<ChallengeEvent> = _events.asSharedFlow()

    // ========================================================================
    // INITIALIZATION & PERSISTENCE RESTORATION
    // ========================================================================

    /**
     * Restores any active non-completed challenge from local storage and resumes
     * 3-second status polling if still waiting for an opponent.
     */
    suspend fun restoreActiveChallenge(): ChallengeState? = withContext(Dispatchers.IO) {
        val raw = analyticsDao.getById(CACHE_CHALLENGE_STATE)?.payloadJson ?: return@withContext null
        val parsed = runCatching { json.decodeFromString<ChallengeState>(raw) }.getOrNull()
            ?: return@withContext null

        val active = !parsed.challengeCode.isNullOrBlank() &&
            !parsed.status.isNullOrBlank() &&
            parsed.status != "completed" &&
            parsed.status != "archived"

        if (!active) return@withContext null

        val withLabel = parsed.copy(statusMessage = formatStatusLabel(parsed.status))
        _challengeState.value = withLabel

        if (parsed.status == "created" || parsed.status == "waiting") {
            startPolling()
        }
        withLabel
    }

    suspend fun clearChallengeState() = withContext(Dispatchers.IO) {
        stopPolling()
        analyticsDao.deleteById(CACHE_CHALLENGE_STATE)
        _challengeState.value = ChallengeState()
    }

    // ========================================================================
    // CONVEX CHALLENGE ACTIONS (`exam-settings.js` PARITY)
    // ========================================================================

    /**
     * Creates a new head-to-head challenge on Convex using a `0x01` Base64URL
     * encoded [ExamConfig] blob, persists the active challenge, and starts
     * 3-second polling for opponent join.
     */
    suspend fun createChallenge(baseConfig: ExamConfig): ChallengeOpResult {
        if (createMutex.isLocked) {
            return ChallengeOpResult(ok = false, message = "Challenge creation already in progress")
        }

        return createMutex.withLock {
            if (!networkMonitor.isOnline()) {
                val msg = "Internet connection required to create a challenge."
                _challengeState.value = _challengeState.value.copy(error = msg)
                _events.tryEmit(ChallengeEvent.Error(msg))
                return@withLock ChallengeOpResult(ok = false, message = msg)
            }

            _challengeState.value = _challengeState.value.copy(isCreating = true, error = null)

            try {
                val token = requireAuthToken()
                val seededConfig = baseConfig.copy(
                    mode = "challenge",
                    isChallenge = true,
                    seed = baseConfig.seed.ifBlank { ExamConfigCodec.generateSeedHex() },
                    cycle = baseConfig.cycle.coerceAtLeast(1)
                )
                val blob = ExamConfigCodec.encode(seededConfig)

                val args = JSONObject().apply {
                    put("token", token)
                    put("blob", blob)
                }
                val rawResponse = convexClient.action(
                    "challenges/actions:createChallenge",
                    args.toString()
                )
                val root = JSONObject(rawResponse)
                val payload = root.optJSONObject("value") ?: root

                if (!payload.optBoolean("success", false)) {
                    val errMsg = payload.optString("message", "Failed to create challenge")
                    _challengeState.value = _challengeState.value.copy(isCreating = false, error = errMsg)
                    _events.tryEmit(ChallengeEvent.Error(errMsg))
                    return@withLock ChallengeOpResult(ok = false, message = errMsg)
                }

                val data = payload.optJSONObject("data") ?: JSONObject()
                val code = data.optString("code", "").trim()
                val challengeId = data.optString("challengeId", "").takeIf { it.isNotBlank() }
                val expiresAt = if (data.has("expiresAt") && !data.isNull("expiresAt")) {
                    data.optLong("expiresAt")
                } else {
                    null
                }

                val nextState = ChallengeState(
                    challengeId = challengeId,
                    challengeCode = code,
                    status = "created",
                    opponent = null,
                    seed = seededConfig.seed,
                    cycle = seededConfig.cycle,
                    expiresAt = expiresAt,
                    isCreator = true,
                    isCreating = false,
                    statusMessage = formatStatusLabel("created"),
                    error = null
                )
                _challengeState.value = nextState
                persistChallengeState(nextState)

                startPolling()
                _events.tryEmit(ChallengeEvent.Created(code = code, expiresAt = expiresAt))

                ChallengeOpResult(ok = true, code = code, config = seededConfig)
            } catch (e: Exception) {
                val errMsg = e.message ?: "Challenge creation failed"
                _challengeState.value = _challengeState.value.copy(isCreating = false, error = errMsg)
                _events.tryEmit(ChallengeEvent.Error(errMsg))
                ChallengeOpResult(ok = false, message = errMsg)
            }
        }
    }

    /** Sends an in-app / email challenge invitation via Convex. */
    suspend fun inviteFriend(friendEmail: String): ChallengeOpResult {
        val cleanEmail = friendEmail.trim()
        if (cleanEmail.isBlank()) {
            return ChallengeOpResult(ok = false, message = "Please enter a friend's email")
        }
        val code = _challengeState.value.challengeCode
        if (code.isNullOrBlank()) {
            return ChallengeOpResult(ok = false, message = "No active challenge")
        }

        return try {
            val token = requireAuthToken()
            val args = JSONObject().apply {
                put("token", token)
                put("challengeCode", code)
                put("friendEmail", cleanEmail)
            }
            val rawResponse = convexClient.action(
                "challenges/actions:inviteFriend",
                args.toString()
            )
            val root = JSONObject(rawResponse)
            val payload = root.optJSONObject("value") ?: root
            if (!payload.optBoolean("success", false)) {
                val msg = payload.optString("message", "Invitation failed")
                _events.tryEmit(ChallengeEvent.Error(msg))
                return ChallengeOpResult(ok = false, message = msg)
            }
            _events.tryEmit(ChallengeEvent.InviteSent(cleanEmail))
            ChallengeOpResult(ok = true, code = code, message = "Invitation sent to $cleanEmail")
        } catch (e: Exception) {
            val msg = e.message ?: "Invite failed"
            _events.tryEmit(ChallengeEvent.Error(msg))
            ChallengeOpResult(ok = false, message = msg)
        }
    }

    /**
     * Joins an existing challenge by [challengeCode], decodes the creator's
     * `0x01` Base64URL blob so `seed` & `cycle` match 1=1, saves the pending
     * config, and emits [ChallengeEvent.ReadyToStart].
     */
    suspend fun joinChallenge(challengeCode: String): ChallengeOpResult {
        val cleanCode = challengeCode.trim().uppercase(Locale.US)
        if (cleanCode.isBlank()) {
            return ChallengeOpResult(ok = false, message = "No challenge code provided")
        }
        if (!networkMonitor.isOnline()) {
            return ChallengeOpResult(ok = false, message = "Internet connection required to join a challenge")
        }

        return try {
            val token = requireAuthToken()
            val args = JSONObject().apply {
                put("token", token)
                put("challengeCode", cleanCode)
            }
            val rawResponse = convexClient.action(
                "challenges/actions:joinChallenge",
                args.toString()
            )
            val root = JSONObject(rawResponse)
            val payload = root.optJSONObject("value") ?: root

            if (!payload.optBoolean("success", false)) {
                val msg = payload.optString("message", "Failed to join challenge")
                _events.tryEmit(ChallengeEvent.Error(msg))
                return ChallengeOpResult(ok = false, message = msg)
            }

            val data = payload.optJSONObject("data") ?: JSONObject()
            val blob = data.optString("blob", "")
            val challengeId = data.optString("challengeId", "").takeIf { it.isNotBlank() }
            val opponentObj = data.optJSONObject("opponent") ?: data.optJSONObject("creator")
            val opponent = opponentObj?.let { parseOpponent(it) }

            val decoded = ExamConfigCodec.decode(blob).copy(
                mode = "challenge",
                isChallenge = true,
                challengeCode = cleanCode,
                challengeId = challengeId,
                opponent = opponent,
                opponentRating = opponent?.rating ?: 100.0
            )

            savePendingExamConfig(decoded)
            _events.tryEmit(ChallengeEvent.ReadyToStart(decoded))
            ChallengeOpResult(ok = true, code = cleanCode, config = decoded)
        } catch (e: Exception) {
            val msg = e.message ?: "Join failed"
            _events.tryEmit(ChallengeEvent.Error(msg))
            ChallengeOpResult(ok = false, message = msg)
        }
    }

    /**
     * Polls `challenges/actions:getChallengeStatus` once. When the opponent
     * joins (`status == "ready"`), stops polling, decodes the exact shared config,
     * saves it as pending, and emits [ChallengeEvent.ReadyToStart].
     */
    suspend fun checkChallengeStatus(): ChallengeState {
        val current = _challengeState.value
        val code = current.challengeCode ?: return current

        try {
            val token = requireAuthToken()
            val args = JSONObject().apply {
                put("token", token)
                put("challengeCode", code)
            }
            val rawResponse = convexClient.action(
                "challenges/actions:getChallengeStatus",
                args.toString()
            )
            val root = JSONObject(rawResponse)
            val payload = root.optJSONObject("value") ?: root
            if (!payload.optBoolean("success", false)) return current

            val data = payload.optJSONObject("data") ?: JSONObject()
            val status = data.optString("status", current.status ?: "waiting")
            val opponent = data.optJSONObject("opponent")?.let { parseOpponent(it) } ?: current.opponent
            val blob = data.optString("blob", "")
            val expiresAt = if (data.has("expiresAt") && !data.isNull("expiresAt")) {
                data.optLong("expiresAt")
            } else {
                current.expiresAt
            }
            val isCreator = data.optBoolean("creator", current.isCreator)

            val updated = current.copy(
                status = status,
                opponent = opponent,
                expiresAt = expiresAt,
                isCreator = isCreator,
                statusMessage = formatStatusLabel(status),
                error = null
            )
            _challengeState.value = updated

            if (status == "ready" && blob.isNotBlank()) {
                stopPolling()
                clearChallengeState()

                val fullConfig = ExamConfigCodec.decode(blob).copy(
                    mode = "challenge",
                    isChallenge = true,
                    challengeCode = code,
                    challengeId = current.challengeId,
                    opponent = opponent,
                    opponentRating = opponent?.rating ?: 100.0
                )
                savePendingExamConfig(fullConfig)
                _events.tryEmit(ChallengeEvent.ReadyToStart(fullConfig))
            } else if (status == "completed" || status == "archived") {
                stopPolling()
                clearChallengeState()
            } else {
                persistChallengeState(updated)
            }

            return updated
        } catch (_: Exception) {
            return current
        }
    }

    fun startPolling() {
        stopPolling()
        pollJob = repoScope.launch {
            while (isActive) {
                checkChallengeStatus()
                delay(POLL_INTERVAL_MS)
            }
        }
    }

    fun stopPolling() {
        pollJob?.cancel()
        pollJob = null
    }

    // ========================================================================
    // PENDING EXAM CONFIG & SETTINGS PRESETS (`exam-settings.js` PARITY)
    // ========================================================================

    suspend fun savePendingExamConfig(config: ExamConfig) = withContext(Dispatchers.IO) {
        analyticsDao.upsert(
            AnalyticsEntity(
                id = CACHE_PENDING_CONFIG,
                payloadJson = json.encodeToString(config),
                updatedAt = System.currentTimeMillis()
            )
        )
    }

    suspend fun getPendingExamConfig(): ExamConfig? = withContext(Dispatchers.IO) {
        val raw = analyticsDao.getById(CACHE_PENDING_CONFIG)?.payloadJson ?: return@withContext null
        runCatching { json.decodeFromString<ExamConfig>(raw) }.getOrNull()
    }

    suspend fun clearPendingExamConfig() = withContext(Dispatchers.IO) {
        analyticsDao.deleteById(CACHE_PENDING_CONFIG)
    }

    suspend fun savePreset(name: String, config: ExamConfig): List<ExamPreset> =
        withContext(Dispatchers.IO) {
            val cleanName = name.trim()
            if (cleanName.isBlank()) return@withContext getPresets()
            val current = getPresets().filterNot { it.name.equals(cleanName, ignoreCase = true) }
            val updated = current + ExamPreset(name = cleanName, config = config)
            analyticsDao.upsert(
                AnalyticsEntity(
                    id = CACHE_EXAM_PRESETS,
                    payloadJson = json.encodeToString(updated),
                    updatedAt = System.currentTimeMillis()
                )
            )
            updated
        }

    suspend fun getPresets(): List<ExamPreset> = withContext(Dispatchers.IO) {
        val raw = analyticsDao.getById(CACHE_EXAM_PRESETS)?.payloadJson ?: return@withContext emptyList()
        runCatching { json.decodeFromString<List<ExamPreset>>(raw) }.getOrElse { emptyList() }
    }

    fun generateVerificationCode(): String {
        val chars = "ABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789"
        val rng = SecureRandom()
        return buildString(9) {
            append('V')
            repeat(8) { append(chars[rng.nextInt(chars.length)]) }
        }
    }

    // ========================================================================
    // INTERNAL HELPERS
    // ========================================================================

    private suspend fun requireAuthToken(): String {
        val token = appPreferences.getAccessToken()
        if (token.isNullOrBlank()) {
            throw IllegalStateException("Not authenticated – please sign in first")
        }
        return token
    }

    private suspend fun persistChallengeState(state: ChallengeState) = withContext(Dispatchers.IO) {
        if (state.challengeCode.isNullOrBlank()) return@withContext
        analyticsDao.upsert(
            AnalyticsEntity(
                id = CACHE_CHALLENGE_STATE,
                payloadJson = json.encodeToString(state),
                updatedAt = System.currentTimeMillis()
            )
        )
    }

    private fun parseOpponent(obj: JSONObject): ChallengeOpponent {
        return ChallengeOpponent(
            userId = obj.optString("_id", obj.optString("userId", "")),
            name = obj.optString("name", obj.optString("displayName", "Opponent")).ifBlank { "Opponent" },
            rating = obj.optDouble("rating", 100.0).takeIf { it.isFinite() } ?: 100.0
        )
    }

    private fun formatStatusLabel(status: String?): String = when (status) {
        "created", "waiting" -> "Waiting for opponent..."
        "ready" -> "Opponent joined! Ready to start."
        "in_progress" -> "Challenge in progress..."
        "completed" -> "Challenge completed."
        "archived" -> "Challenge expired."
        else -> ""
    }
}