package com.medhurb.app.domain.exam

import android.os.SystemClock
import com.medhurb.app.core.events.AppEvent
import com.medhurb.app.core.events.AppEventBus
import com.medhurb.app.core.network.ConvexClient
import com.medhurb.app.core.network.NetworkMonitor
import com.medhurb.app.data.local.dao.AnalyticsDao
import com.medhurb.app.data.local.dao.ExamDao
import com.medhurb.app.data.local.dao.SyncQueueDao
import com.medhurb.app.data.local.dao.UserDao
import com.medhurb.app.data.local.entity.AnalyticsEntity
import com.medhurb.app.data.local.entity.ExamEntity
import com.medhurb.app.data.local.entity.SyncQueueEntity
import com.medhurb.app.data.local.prefs.AppPreferences
import com.medhurb.app.data.repository.AnalyticsRepository
import com.medhurb.app.data.repository.ChallengeRepository
import com.medhurb.app.data.repository.QuestionRepository
import com.medhurb.app.data.repository.QuestionRepository.ExamQuestion
import com.medhurb.app.data.repository.QuestionRepository.ExamQuestionRequest
import com.medhurb.app.data.repository.QuestionRepository.QuestionExplanation
import com.medhurb.app.data.repository.QuestionRepository.QuestionOption
import com.medhurb.app.data.sync.SyncManager
import com.medhurb.app.domain.intelligence.ConceptSnapshot
import com.medhurb.app.domain.intelligence.ExamResultInput
import com.medhurb.app.domain.intelligence.ModeContext
import com.medhurb.app.domain.intelligence.ModeRecommendation
import com.medhurb.app.domain.intelligence.RawEventInput
import com.medhurb.app.domain.intelligence.ReviewPlan
import com.medhurb.app.domain.intelligence.SessionSummaryInput
import com.medhurb.app.domain.rating.AchievementBadge
import com.medhurb.app.domain.rating.IntegrityReport
import com.medhurb.app.domain.rating.PerformanceRatingEngine
import com.medhurb.app.domain.rating.PerformanceRatioBreakdown
import com.medhurb.app.domain.rating.RankInfo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.json.JSONArray
import org.json.JSONObject
import java.security.SecureRandom
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import kotlin.math.max
import kotlin.math.round

/**
 * ============================================================================
 * ExamSessionManager — Core Native Exam Execution & Enrichment Orchestrator
 * ============================================================================
 * Replaces `exam-engine.js` across Standard, Revision, Challenge, Shared, and
 * Adaptive exam modes.
 *
 * Guarantees:
 *  1. Exact 1=1 Cross-Device Parity: Challenge & Shared exams route through
 *     [DeterministicExamEngine.buildExactExam] using the shared `seed` + `cycle`
 *     so both opponents receive identical questions in identical sequence with
 *     identical option positions (`Option A = Option A`, `1 = 1`).
 *  2. Crash-Safe Auto-Save & Resume: Persists active session state to Room
 *     [ExamDao] (`isProgress = true`) and reconstructs exact option order via
 *     [DeterministicExamEngine.shuffleOptionsExact] on resume.
 *  3. Tamper-Proof Timing: Measures active exam duration via monotonic
 *     [SystemClock.elapsedRealtime] anchored at exam start.
 *  4. 7-Step Atomic Completion Pipeline:
 *       (1) Immediate durability write to [ExamDao]
 *       (2) 8-factor [PerformanceRatingEngine] rating & badge update + [UserDao]
 *       (3) Online submission or offline [SyncQueueDao] queuing for Challenges
 *       (4) Non-throwing [AnalyticsRepository] (`MedVixEngine` + `MedVixNarrator`)
 *           ingestion, diagnostics, review plans, and friendly narrations
 *       (5) Final enriched result persistence to [ExamDao]
 *       (6) Seen-question tracking per `(subject, topic)` (skipped in Challenge)
 *       (7) Cooldown-respecting in-app review event emission via [AppEventBus]
 */
class ExamSessionManager(
    private val context: android.content.Context,
    private val questionRepository: QuestionRepository,
    private val examDao: ExamDao,
    private val userDao: UserDao,
    private val analyticsDao: AnalyticsDao,
    private val syncQueueDao: SyncQueueDao,
    private val syncManager: SyncManager,
    private val convexClient: ConvexClient,
    private val networkMonitor: NetworkMonitor,
    private val appPreferences: AppPreferences,
    private val appEventBus: AppEventBus,
    private val performanceRatingEngine: PerformanceRatingEngine,
    private val analyticsRepository: AnalyticsRepository,
    private val challengeRepository: ChallengeRepository
) {

    companion object {
        private const val PROGRESS_EXAM_ID = "active_exam_progress"
        private const val SEEN_PREFIX = "seen_questions:"
    }

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    private val sessionMutex = Mutex()

    // ========================================================================
    // DATA MODELS
    // ========================================================================

    @Serializable
    data class AnswerState(
        val selectedOption: String? = null, // "A".."E"
        val timeSpentMs: Long = 0L,
        val flagged: Boolean = false
    )

    data class QuestionNavState(
        val answered: Boolean,
        val flagged: Boolean,
        val visited: Boolean
    )

    data class RevisionFeedback(
        val selectedOption: String,
        val correctOption: String,
        val selectedText: String,
        val correctText: String,
        val selectedExplanation: String,
        val correctExplanation: String,
        val overallExplanation: QuestionExplanation,
        val isCorrect: Boolean
    )

    data class ExamSessionState(
        val config: ExamConfig? = null,
        val examId: String? = null,
        val questions: List<ExamQuestion> = emptyList(),
        val answers: List<AnswerState> = emptyList(),
        val currentIndex: Int = 0,
        val startElapsedMs: Long = 0L,
        val startWallTimeMs: Long = 0L,
        val isFinished: Boolean = false,
        val submittedQuestions: List<Boolean> = emptyList(),
        val showExplanation: List<Boolean> = emptyList(),
        val seed: String? = null,
        val cycle: Int = 1,
        val challengeId: String? = null,
        val challengeCode: String? = null,
        val opponent: ChallengeOpponent? = null,
        val lobbyAvgPR: Double = 0.5,
        val opponentRating: Double = 100.0,
        val parityFingerprint: String? = null
    )

    @Serializable
    data class PersistedProgressPayload(
        val examId: String,
        val config: ExamConfig,
        val questionIds: List<String>,
        val answers: List<AnswerState>,
        val currentIndex: Int,
        val startWallTimeMs: Long,
        val elapsedSpentMs: Long,
        val submittedQuestions: List<Boolean>,
        val showExplanation: List<Boolean>,
        val seed: String? = null,
        val cycle: Int = 1,
        val challengeId: String? = null,
        val challengeCode: String? = null
    )

    @Serializable
    data class QuestionResultItem(
        val id: String,
        val question: String,
        val options: List<QuestionOption>,
        val correctAnswer: String,
        val userAnswer: String?,
        val timeSpentMs: Long,
        val correct: Boolean,
        val explanation: QuestionExplanation,
        val topic: String,
        val difficulty: Int,
        val image: String? = null,
        val flagged: Boolean = false,
        val submitted: Boolean = false
    )

    @Serializable
    data class TopicResultItem(
        val topic: String,
        val questions: Int,
        val correct: Int,
        val percentage: Double,
        val averageTimeMs: Double
    )

    @Serializable
    data class MedVixEnrichmentResult(
        val ingested: Boolean = false,
        val ingestedCount: Int = 0,
        val skippedCount: Int = 0,
        val conceptsTouched: List<String> = emptyList(),
        val diagnostics: Map<String, ConceptSnapshot> = emptyMap(),
        val reviewPlans: Map<String, ReviewPlan> = emptyMap(),
        val sessionNarration: String? = null,
        val conceptNarrations: Map<String, String> = emptyMap(),
        val reason: String? = null,
        val error: String? = null
    )

    @Serializable
    data class ExamResults(
        val examId: String,
        val subject: String,
        val mode: String,
        val dateIso: String,
        val totalQuestions: Int,
        val correctAnswers: Int,
        val scorePercentage: Double,
        val timeSpentMs: Long,
        val timeAllocatedSec: Int,
        val averageTimePerQuestionSec: Double,
        val questions: List<QuestionResultItem>,
        val topics: List<TopicResultItem>,
        val weakAreas: List<String>,
        val seed: String? = null,
        val cycle: Int = 1,
        val challengeId: String? = null,
        val challengeCode: String? = null,
        val parityFingerprint: String? = null,
        val adaptive: Boolean = false,
        val engineMode: String? = null,
        val revisionCompleted: Boolean = false,
        val performanceRatio: Double? = null,
        val factors: PerformanceRatioBreakdown? = null,
        val previousRating: Double? = null,
        val newRating: Double? = null,
        val ratingChange: Double? = null,
        val rank: RankInfo? = null,
        val achievements: List<AchievementBadge> = emptyList(),
        val historyEWMA: Double? = null,
        val reliability: Double? = null,
        val integrity: IntegrityReport? = null,
        val challengeResultSubmitted: Boolean = false,
        val medvix: MedVixEnrichmentResult = MedVixEnrichmentResult()
    )

    private val _sessionState = MutableStateFlow(ExamSessionState())
    val sessionState: StateFlow<ExamSessionState> = _sessionState.asStateFlow()

    // ========================================================================
    // ADAPTIVE CONFIG BUILDER (`exam-engine.js` PARITY)
    // ========================================================================

    /**
     * Builds an [ExamConfig] configured for adaptive selection, querying
     * [AnalyticsRepository.getRecommendedMode] when [preferredEngineMode] is null.
     */
    suspend fun buildAdaptiveExamConfig(
        subject: String,
        topics: List<String>,
        questionCount: Int = 20,
        timeBudgetSec: Int? = null,
        preferredExamMode: String = "standard",
        preferredEngineMode: String? = null,
        excludeIds: List<String> = emptyList()
    ): Pair<ExamConfig, ModeRecommendation?> {
        require(subject.isNotBlank()) { "buildAdaptiveExamConfig: subject required" }
        require(topics.isNotEmpty()) { "buildAdaptiveExamConfig: topics required" }

        val budget = timeBudgetSec?.takeIf { it > 0 } ?: max(60, questionCount * 30)
        val recommendation = runCatching {
            analyticsRepository.getRecommendedMode(
                ModeContext(budgetSec = budget, subject = subject)
            )
        }.getOrNull()

        val resolvedEngineMode = preferredEngineMode
            ?.takeIf { it.isNotBlank() }
            ?: recommendation?.mode
            ?: "broad_curriculum_revision"

        val config = ExamConfig(
            mode = preferredExamMode,
            subject = subject,
            topics = topics,
            questionCount = questionCount,
            adaptive = true,
            engineMode = resolvedEngineMode,
            timeBudgetSec = budget,
            excludeIds = excludeIds
        )
        return config to recommendation
    }

    // ========================================================================
    // INITIALIZATION & EXACT 1=1 ASSEMBLY
    // ========================================================================

    /**
     * Creates and initializes a new active exam session from [config].
     *
     * - For Challenge / Shared / Seeded exams (`isChallenge`, `mode == "challenge"`,
     *   or `mode == "shared"`), uses [DeterministicExamEngine.buildExactExam]
     *   so both users receive identical questions and option order (`1 = 1`).
     * - For Adaptive exams (`adaptive == true`), uses [QuestionRepository.getAdaptiveQuestionsForExam]
     *   and deterministic per-question option shuffling.
     * - For Standard / Revision exams, loads shuffled questions and applies
     *   deterministic per-question option shuffling keyed to the session's `seed`.
     */
    suspend fun createExam(config: ExamConfig): ExamSessionState = sessionMutex.withLock {
        val seed = config.seed.trim().ifBlank { ExamConfigCodec.generateSeedHex() }.uppercase(Locale.US)
        val cycle = config.cycle.coerceAtLeast(1)
        val normalizedConfig = config.copy(seed = seed, cycle = cycle)

        val isExactSharedExam = normalizedConfig.isChallenge ||
            normalizedConfig.mode.equals("challenge", ignoreCase = true) ||
            normalizedConfig.mode.equals("shared", ignoreCase = true)

        val finalQuestions: List<ExamQuestion>
        val parityFingerprint: String?

        if (isExactSharedExam) {
            // Load full candidate pool for selected topics, then run DeterministicExamEngine
            val fullPool = questionRepository.getQuestionsForExam(
                ExamQuestionRequest(
                    subject = normalizedConfig.subject,
                    topics = normalizedConfig.topics,
                    questionCount = 10_000,
                    difficulty = "mixed",
                    adaptive = false,
                    mode = null,
                    excludeIds = emptyList(),
                    seed = null
                )
            )
            val bundle = DeterministicExamEngine.buildExactExam(fullPool, normalizedConfig)
            finalQuestions = bundle.questions
            parityFingerprint = bundle.parityFingerprint
        } else {
            val loaded = questionRepository.getQuestionsForExam(
                ExamQuestionRequest(
                    subject = normalizedConfig.subject,
                    topics = normalizedConfig.topics,
                    questionCount = normalizedConfig.questionCount,
                    difficulty = normalizedConfig.difficulty,
                    adaptive = normalizedConfig.adaptive,
                    mode = normalizedConfig.engineMode,
                    timeBudgetSec = normalizedConfig.timeBudgetSec,
                    excludeIds = normalizedConfig.excludeIds,
                    seed = seed
                )
            )
            finalQuestions = loaded.mapIndexed { idx, q ->
                DeterministicExamEngine.shuffleOptionsExact(
                    question = q,
                    seed = seed,
                    cycle = cycle,
                    questionIndex = idx
                )
            }
            parityFingerprint = DeterministicExamEngine.computeParityFingerprint(
                seed = seed,
                cycle = cycle,
                questions = finalQuestions
            )
        }

        if (finalQuestions.isEmpty()) {
            throw IllegalStateException("No questions available for the selected topics")
        }

        val nowWall = System.currentTimeMillis()
        val nowElapsed = SystemClock.elapsedRealtime()
        val examId = "exam_${nowWall}_${randomIdSuffix()}"

        val newState = ExamSessionState(
            config = normalizedConfig,
            examId = examId,
            questions = finalQuestions,
            answers = List(finalQuestions.size) { AnswerState() },
            currentIndex = 0,
            startElapsedMs = nowElapsed,
            startWallTimeMs = nowWall,
            isFinished = false,
            submittedQuestions = List(finalQuestions.size) { false },
            showExplanation = List(finalQuestions.size) { false },
            seed = seed,
            cycle = cycle,
            challengeId = normalizedConfig.challengeId,
            challengeCode = normalizedConfig.challengeCode,
            opponent = normalizedConfig.opponent,
            lobbyAvgPR = normalizedConfig.lobbyAvgPR,
            opponentRating = normalizedConfig.opponentRating,
            parityFingerprint = parityFingerprint
        )

        _sessionState.value = newState
        newState
    }

    // ========================================================================
    // GETTERS (`exam-engine.js` PARITY)
    // ========================================================================

    fun isAdaptiveMode(): Boolean = _sessionState.value.config?.adaptive == true
    fun getEngineMode(): String? = _sessionState.value.config?.engineMode
    fun getConfig(): ExamConfig? = _sessionState.value.config
    fun getSubject(): String = _sessionState.value.config?.subject?.ifBlank { "Unknown" } ?: "Unknown"
    fun totalQuestions(): Int = _sessionState.value.questions.size
    fun currentIndex(): Int = _sessionState.value.currentIndex
    fun hasNext(): Boolean = _sessionState.value.currentIndex < _sessionState.value.questions.size - 1
    fun hasPrev(): Boolean = _sessionState.value.currentIndex > 0
    fun getMode(): String = _sessionState.value.config?.mode ?: "standard"
    fun getSeed(): String? = _sessionState.value.seed
    fun getCycle(): Int = _sessionState.value.cycle
    fun getChallengeCode(): String? = _sessionState.value.challengeCode
    fun getChallengeId(): String? = _sessionState.value.challengeId
    fun getOpponent(): ChallengeOpponent? = _sessionState.value.opponent
    fun isRevisionMode(): Boolean = _sessionState.value.config?.mode.equals("revision", ignoreCase = true)
    fun isChallengeMode(): Boolean = _sessionState.value.config?.mode.equals("challenge", ignoreCase = true)
    fun getAllQuestions(): List<ExamQuestion> = _sessionState.value.questions
    fun getParityFingerprint(): String? = _sessionState.value.parityFingerprint

    fun getCurrentQuestion(): ExamQuestion? {
        val st = _sessionState.value
        if (st.isFinished || st.questions.isEmpty()) return null
        return st.questions.getOrNull(st.currentIndex)
    }

    fun getCurrentAnswer(): AnswerState? {
        val st = _sessionState.value
        return st.answers.getOrNull(st.currentIndex)
    }

    fun getAnswer(index: Int): AnswerState? = _sessionState.value.answers.getOrNull(index)

    fun isQuestionSubmitted(index: Int = _sessionState.value.currentIndex): Boolean {
        return _sessionState.value.submittedQuestions.getOrNull(index) ?: false
    }

    fun isCurrentQuestionFlagged(): Boolean {
        return getCurrentAnswer()?.flagged ?: false
    }

    fun getQuestionState(index: Int): QuestionNavState {
        val st = _sessionState.value
        val ans = st.answers.getOrNull(index)
        return QuestionNavState(
            answered = !ans?.selectedOption.isNullOrBlank(),
            flagged = ans?.flagged ?: false,
            visited = (ans?.timeSpentMs ?: 0L) > 0L || index < st.currentIndex
        )
    }

    fun getRevisionFeedback(index: Int = _sessionState.value.currentIndex): RevisionFeedback? {
        val st = _sessionState.value
        val q = st.questions.getOrNull(index) ?: return null
        val ans = st.answers.getOrNull(index) ?: return null
        val selectedLetter = ans.selectedOption?.uppercase(Locale.US)?.takeIf { it.isNotBlank() }
            ?: return null

        val correctLetter = getCorrectAnswerLetter(q)
        val isCorrect = selectedLetter == correctLetter

        val selectedIdx = selectedLetter.first().code - 'A'.code
        val correctIdx = correctLetter.first().code - 'A'.code

        val selectedObj = q.options.getOrNull(selectedIdx)
        val correctObj = q.options.getOrNull(correctIdx)

        return RevisionFeedback(
            selectedOption = selectedLetter,
            correctOption = correctLetter,
            selectedText = selectedObj?.text ?: "Option not available",
            correctText = correctObj?.text ?: "Option not available",
            selectedExplanation = selectedObj?.explanation ?: "No explanation for your choice.",
            correctExplanation = correctObj?.explanation ?: "No explanation for the correct answer.",
            overallExplanation = q.explanation,
            isCorrect = isCorrect
        )
    }

    // ========================================================================
    // ACTIONS & NAVIGATION
    // ========================================================================

    fun submitAnswer(selectedOption: String, timeSpentMs: Long) {
        submitAnswerAtIndex(_sessionState.value.currentIndex, selectedOption, timeSpentMs)
    }

    fun submitAnswerAtIndex(index: Int, selectedOption: String, timeSpentMs: Long) {
        val st = _sessionState.value
        if (st.isFinished) return
        if (index !in st.questions.indices) return
        if (st.submittedQuestions.getOrElse(index) { false }) return

        val normalizedOption = selectedOption.trim().uppercase(Locale.US)
        val updatedAnswers = st.answers.toMutableList()
        updatedAnswers[index] = updatedAnswers[index].copy(
            selectedOption = normalizedOption,
            timeSpentMs = max(0L, timeSpentMs)
        )

        val updatedSubmitted = st.submittedQuestions.toMutableList()
        updatedSubmitted[index] = true

        val updatedShowExp = st.showExplanation.toMutableList()
        if (isRevisionMode()) {
            updatedShowExp[index] = true
        }

        _sessionState.value = st.copy(
            answers = updatedAnswers,
            submittedQuestions = updatedSubmitted,
            showExplanation = updatedShowExp
        )
    }

    fun toggleCurrentFlag(): Boolean = toggleFlagAtIndex(_sessionState.value.currentIndex)

    fun toggleFlagAtIndex(index: Int): Boolean {
        val st = _sessionState.value
        if (st.isFinished || index !in st.answers.indices) return false
        val updatedAnswers = st.answers.toMutableList()
        val nextFlag = !updatedAnswers[index].flagged
        updatedAnswers[index] = updatedAnswers[index].copy(flagged = nextFlag)
        _sessionState.value = st.copy(answers = updatedAnswers)
        return nextFlag
    }

    fun next(): Boolean {
        val st = _sessionState.value
        if (st.isFinished || !hasNext()) return false
        _sessionState.value = st.copy(currentIndex = st.currentIndex + 1)
        return true
    }

    fun prev(): Boolean {
        val st = _sessionState.value
        if (st.isFinished || !hasPrev()) return false
        _sessionState.value = st.copy(currentIndex = st.currentIndex - 1)
        return true
    }

    fun goTo(index: Int): Boolean {
        val st = _sessionState.value
        if (st.isFinished || index !in st.questions.indices) return false
        _sessionState.value = st.copy(currentIndex = index)
        return true
    }

    // ========================================================================
    // CRASH-SAFE AUTO-SAVE & DETERMINISTIC RESUME
    // ========================================================================

    suspend fun autoSave() = withContext(Dispatchers.IO) {
        val st = _sessionState.value
        val cfg = st.config ?: return@withContext
        val id = st.examId ?: return@withContext
        if (st.isFinished || st.questions.isEmpty()) return@withContext

        val elapsedMs = max(0L, SystemClock.elapsedRealtime() - st.startElapsedMs)
        val payload = PersistedProgressPayload(
            examId = id,
            config = cfg,
            questionIds = st.questions.map { it.id },
            answers = st.answers,
            currentIndex = st.currentIndex,
            startWallTimeMs = st.startWallTimeMs,
            elapsedSpentMs = elapsedMs,
            submittedQuestions = st.submittedQuestions,
            showExplanation = st.showExplanation,
            seed = st.seed,
            cycle = st.cycle,
            challengeId = st.challengeId,
            challengeCode = st.challengeCode
        )

        runCatching {
            examDao.upsert(
                ExamEntity(
                    examId = PROGRESS_EXAM_ID,
                    isProgress = true,
                    score = 0,
                    totalQuestions = st.questions.size,
                    timeSpent = (elapsedMs / 1000L).toInt(),
                    rawJson = json.encodeToString(payload)
                )
            )
        }
    }

    /**
     * Restores an interrupted in-progress exam from Room [ExamDao] and
     * re-applies [DeterministicExamEngine.shuffleOptionsExact] using the saved
     * `seed` + `cycle` so option order (`1 = 1`) is preserved identically.
     */
    suspend fun loadSavedExam(): ExamConfig? = sessionMutex.withLock {
        val savedEntity = withContext(Dispatchers.IO) {
            runCatching { examDao.getInProgress() ?: examDao.getById(PROGRESS_EXAM_ID) }.getOrNull()
        } ?: return@withLock null

        val payload = runCatching {
            json.decodeFromString<PersistedProgressPayload>(savedEntity.rawJson)
        }.getOrNull() ?: return@withLock null

        val rawQuestions = questionRepository.getQuestionsByIds(payload.questionIds)
        if (rawQuestions.isEmpty()) return@withLock null

        val seed = (payload.seed ?: payload.config.seed).uppercase(Locale.US)
        val cycle = payload.cycle.coerceAtLeast(1)

        val restoredQuestions = rawQuestions.mapIndexed { idx, q ->
            DeterministicExamEngine.shuffleOptionsExact(
                question = q,
                seed = seed,
                cycle = cycle,
                questionIndex = idx
            )
        }

        val restoredStartElapsed = SystemClock.elapsedRealtime() - max(0L, payload.elapsedSpentMs)
        val restoredState = ExamSessionState(
            config = payload.config,
            examId = payload.examId,
            questions = restoredQuestions,
            answers = payload.answers,
            currentIndex = payload.currentIndex.coerceIn(0, max(0, restoredQuestions.size - 1)),
            startElapsedMs = restoredStartElapsed,
            startWallTimeMs = payload.startWallTimeMs,
            isFinished = false,
            submittedQuestions = payload.submittedQuestions,
            showExplanation = payload.showExplanation,
            seed = seed,
            cycle = cycle,
            challengeId = payload.challengeId,
            challengeCode = payload.challengeCode,
            opponent = payload.config.opponent,
            lobbyAvgPR = payload.config.lobbyAvgPR,
            opponentRating = payload.config.opponentRating,
            parityFingerprint = DeterministicExamEngine.computeParityFingerprint(
                seed = seed,
                cycle = cycle,
                questions = restoredQuestions
            )
        )
        _sessionState.value = restoredState
        payload.config
    }

    // ========================================================================
    // 7-STEP END EXAM PIPELINE (`exam-engine.js` PARITY)
    // ========================================================================

    suspend fun endExam(): ExamResults = sessionMutex.withLock {
        val st = _sessionState.value
        val cfg = st.config ?: throw IllegalStateException("No active exam session to finish")
        val examId = st.examId ?: "exam_${System.currentTimeMillis()}"

        _sessionState.value = st.copy(isFinished = true)

        val totalTimeMs = max(1_000L, SystemClock.elapsedRealtime() - st.startElapsedMs)
        val totalTimeSec = (totalTimeMs / 1000L).toInt()

        val timeAllocatedSec = when (cfg.timingMode.lowercase(Locale.US)) {
            "fixed" -> st.questions.size * max(1, cfg.fixedTimePerQuestionSec)
            "adaptive" -> st.questions.sumOf { it.difficulty * 10 + 20 }
            else -> st.questions.size * 30
        }

        var correctAnswers = 0
        val questionResults = ArrayList<QuestionResultItem>(st.questions.size)
        val topicBuckets = LinkedHashMap<String, Triple<Int, Int, Long>>() // total, correct, timeMs

        st.questions.forEachIndexed { idx, q ->
            val ans = st.answers.getOrNull(idx) ?: AnswerState()
            val correctLetter = getCorrectAnswerLetter(q)
            val isCorrect = ans.selectedOption?.equals(correctLetter, ignoreCase = true) == true
            if (isCorrect) correctAnswers++

            questionResults.add(
                QuestionResultItem(
                    id = q.id,
                    question = q.question,
                    options = q.options,
                    correctAnswer = correctLetter,
                    userAnswer = ans.selectedOption,
                    timeSpentMs = ans.timeSpentMs,
                    correct = isCorrect,
                    explanation = q.explanation,
                    topic = q.topic,
                    difficulty = q.difficulty,
                    image = q.image,
                    flagged = ans.flagged,
                    submitted = st.submittedQuestions.getOrElse(idx) { false }
                )
            )

            val prev = topicBuckets[q.topic] ?: Triple(0, 0, 0L)
            topicBuckets[q.topic] = Triple(
                prev.first + 1,
                prev.second + (if (isCorrect) 1 else 0),
                prev.third + ans.timeSpentMs
            )
        }

        val totalCount = max(1, st.questions.size)
        val scorePct = round(((correctAnswers.toDouble() / totalCount.toDouble()) * 100.0) * 10.0) / 10.0
        val avgTimePerQSec = round(((totalTimeMs.toDouble() / totalCount.toDouble()) / 1000.0) * 10.0) / 10.0

        val topicResults = topicBuckets.map { (topic, stats) ->
            val pct = if (stats.first > 0) (stats.second.toDouble() / stats.first.toDouble()) * 100.0 else 0.0
            TopicResultItem(
                topic = topic,
                questions = stats.first,
                correct = stats.second,
                percentage = round(pct * 10.0) / 10.0,
                averageTimeMs = if (stats.first > 0) stats.third.toDouble() / stats.first.toDouble() else 0.0
            )
        }
        val weakAreas = topicResults.filter { it.percentage < 70.0 }.map { it.topic }

        var results = ExamResults(
            examId = examId,
            subject = cfg.subject,
            mode = cfg.mode,
            dateIso = formatIsoUtc(System.currentTimeMillis()),
            totalQuestions = st.questions.size,
            correctAnswers = correctAnswers,
            scorePercentage = scorePct,
            timeSpentMs = totalTimeMs,
            timeAllocatedSec = timeAllocatedSec,
            averageTimePerQuestionSec = avgTimePerQSec,
            questions = questionResults,
            topics = topicResults,
            weakAreas = weakAreas,
            seed = st.seed,
            cycle = st.cycle,
            challengeId = st.challengeId,
            challengeCode = st.challengeCode,
            parityFingerprint = st.parityFingerprint,
            adaptive = cfg.adaptive,
            engineMode = cfg.engineMode,
            revisionCompleted = st.submittedQuestions.all { it }
        )

        // ====================================================================
        // 1. SAVE EXAM FIRST (CRASH DURABILITY) & REMOVE IN-PROGRESS ROW
        // ====================================================================
        persistExamResult(results, totalTimeSec)
        withContext(Dispatchers.IO) {
            runCatching { examDao.deleteInProgress() }
            runCatching { examDao.deleteById(PROGRESS_EXAM_ID) }
        }

        // ====================================================================
        // 2. PERFORMANCE RATING ENGINE (MPREv2) + USER PROFILE UPDATE
        // ====================================================================
        val currentUser = withContext(Dispatchers.IO) { runCatching { userDao.getCurrentUser() }.getOrNull() }
        val userId = currentUser?.serverId?.takeIf { it.isNotBlank() }
            ?: currentUser?.id?.takeIf { it.isNotBlank() }
            ?: "local"

        runCatching {
            val prResult = performanceRatingEngine.computeFullPerformance(
                examId = results.examId,
                userId = userId,
                lobbyAvgPR = st.lobbyAvgPR,
                opponentAvgRating = st.opponentRating
            )
            if (prResult != null) {
                results = results.copy(
                    performanceRatio = prResult.breakdown.pr,
                    factors = prResult.breakdown,
                    previousRating = prResult.ratingUpdate.previousRating,
                    newRating = prResult.ratingUpdate.newRating,
                    ratingChange = prResult.ratingUpdate.delta,
                    rank = prResult.ratingUpdate.rankAfter,
                    achievements = prResult.achievements,
                    historyEWMA = prResult.updatedEWMA,
                    reliability = prResult.reliability,
                    integrity = prResult.integrity
                )

                if (currentUser != null) {
                    val updatedUserJson = runCatching { JSONObject(currentUser.rawJson) }
                        .getOrElse { JSONObject() }
                        .apply {
                            put("rating", prResult.ratingUpdate.newRating)
                            put("rank", prResult.ratingUpdate.rankAfter.rankNumber)
                            put("rankLabel", prResult.ratingUpdate.rankAfter.rankLabel)
                            put("historyEWMA", prResult.updatedEWMA)
                            put("completedExams", optInt("completedExams", 0) + 1)
                            put("lastExamPR", prResult.breakdown.pr)
                        }
                    withContext(Dispatchers.IO) {
                        userDao.upsert(currentUser.copy(rawJson = updatedUserJson.toString()))
                    }
                }
            }
        }

        // ====================================================================
        // 3. CHALLENGE RESULT SUBMISSION (ONLINE OR OFFLINE QUEUE)
        // ====================================================================
        if (cfg.mode.equals("challenge", ignoreCase = true) || cfg.mode.equals("shared", ignoreCase = true)) {
            val submittedOk = submitOrQueueChallengeResult(results, userId)
            results = results.copy(challengeResultSubmitted = submittedOk)
            runCatching { challengeRepository.clearChallengeState() }
        }

        // ====================================================================
        // 4. MEDVIX ENGINE INGESTION + NARRATOR ENRICHMENT (NON-THROWING)
        // ====================================================================
        val enrichment = enrichResultsWithMedvix(results, userId)
        results = results.copy(medvix = enrichment)

        // ====================================================================
        // 5. FINAL SAVE — RATING + CHALLENGE + MEDVIX ENRICHMENT
        // ====================================================================
        persistExamResult(results, totalTimeSec)

        // ====================================================================
        // 6. RECORD SEEN QUESTIONS (EXCEPT CHALLENGE MODE)
        // ====================================================================
        if (!cfg.mode.equals("challenge", ignoreCase = true)) {
            recordSeenQuestions(results)
        }

        // ====================================================================
        // 7. IN-APP REVIEW SIGNAL (COOLDOWN-RESPECTING)
        // ====================================================================
        runCatching {
            appEventBus.emit(
                AppEvent.ExamCompleted(
                    examId = results.examId,
                    subject = results.subject,
                    scorePercentage = results.scorePercentage
                )
            )
        }

        results
    }

    // ========================================================================
    // PRIVATE ENRICHMENT, CHALLENGE & SEEN-QUESTION HELPERS
    // ========================================================================

    private suspend fun enrichResultsWithMedvix(
        results: ExamResults,
        userId: String
    ): MedVixEnrichmentResult {
        if (results.questions.isEmpty()) {
            return MedVixEnrichmentResult(ingested = false, reason = "no_questions")
        }

        return try {
            val nowSec = System.currentTimeMillis() / 1000L
            val rawEvents = results.questions.mapIndexed { idx, q ->
                RawEventInput(
                    eventId = "${results.examId}::${q.id}",
                    id = q.id,
                    examId = results.examId,
                    learnerId = userId,
                    questionId = q.id,
                    subject = results.subject,
                    topic = q.topic,
                    correct = q.correct,
                    timeSpent = q.timeSpentMs / 1000.0,
                    difficulty = q.difficulty,
                    transfer = false,
                    mode = results.mode,
                    timestampSec = nowSec + idx
                )
            }

            val ingest = analyticsRepository.ingestExam(
                ExamResultInput(
                    examId = results.examId,
                    subject = results.subject,
                    mode = results.mode,
                    dateSec = nowSec,
                    questions = rawEvents
                ),
                learnerId = userId
            )

            val touched = ingest.conceptsTouched
            val diagnostics = LinkedHashMap<String, ConceptSnapshot>()
            val reviewPlans = LinkedHashMap<String, ReviewPlan>()
            val conceptNarrations = LinkedHashMap<String, String>()

            for (conceptId in touched) {
                val diag = analyticsRepository.getConceptDiagnostic(conceptId)
                if (diag != null) diagnostics[conceptId] = diag

                val plan = analyticsRepository.getConceptReviewPlan(conceptId)
                if (plan != null) reviewPlans[conceptId] = plan
            }

            val sessionSummary = SessionSummaryInput(
                questionsAnswered = results.totalQuestions,
                conceptsTouched = if (touched.isNotEmpty()) touched.size else results.topics.size,
                improvedCount = 0,
                declinedCount = results.weakAreas.size
            )
            val sessionNarration = runCatching {
                analyticsRepository.narrateSession(sessionSummary, register = "friendly")
            }.getOrNull()

            for (conceptId in touched.take(5)) {
                val narr = runCatching {
                    analyticsRepository.narrateConcept(conceptId, register = "friendly")
                }.getOrNull()
                if (!narr.isNullOrBlank()) {
                    conceptNarrations[conceptId] = narr
                }
            }

            MedVixEnrichmentResult(
                ingested = ingest.ingested > 0,
                ingestedCount = ingest.ingested,
                skippedCount = ingest.skipped,
                conceptsTouched = touched,
                diagnostics = diagnostics,
                reviewPlans = reviewPlans,
                sessionNarration = sessionNarration,
                conceptNarrations = conceptNarrations
            )
        } catch (e: Exception) {
            MedVixEnrichmentResult(
                ingested = false,
                error = e.message ?: e.toString()
            )
        }
    }

    private suspend fun submitOrQueueChallengeResult(
        results: ExamResults,
        userId: String
    ): Boolean {
        val token = appPreferences.getAccessToken() ?: return false
        val challengeId = results.challengeId ?: results.challengeCode ?: return false

        val validDiffs = results.questions.map { it.difficulty }.filter { it > 0 }
        val difficultyFactor = if (validDiffs.isNotEmpty()) validDiffs.average() else 1.0

        val payloadObj = JSONObject().apply {
            put("token", token)
            put("challengeId", challengeId)
            put("score", results.correctAnswers)
            put("totalQuestions", results.totalQuestions)
            put("percentage", results.scorePercentage)
            put("timeSpent", results.timeSpentMs / 1000.0)
            put("difficultyFactor", difficultyFactor)
        }

        if (networkMonitor.isOnline()) {
            val remoteOk = runCatching {
                convexClient.action("challenges/actions:submitResult", payloadObj.toString())
                true
            }.getOrDefault(false)
            if (remoteOk) return true
        }

        // Offline or network transient failure: queue into SyncQueueDao & schedule sync
        withContext(Dispatchers.IO) {
            runCatching {
                syncQueueDao.insert(
                    SyncQueueEntity(
                        type = "challenge_result",
                        payloadJson = payloadObj.toString(),
                        userId = userId,
                        createdAt = System.currentTimeMillis(),
                        attempts = 0
                    )
                )
            }
        }
        runCatching { syncManager.syncData() }
        return false
    }

    private suspend fun persistExamResult(results: ExamResults, totalTimeSec: Int) {
        withContext(Dispatchers.IO) {
            runCatching {
                examDao.upsert(
                    ExamEntity(
                        examId = results.examId,
                        isProgress = false,
                        score = results.correctAnswers,
                        totalQuestions = results.totalQuestions,
                        timeSpent = totalTimeSec,
                        rawJson = json.encodeToString(results)
                    )
                )
            }
        }
    }

    private suspend fun recordSeenQuestions(results: ExamResults) = withContext(Dispatchers.IO) {
        val byTopic = results.questions.groupBy { it.topic }
        for ((topic, qs) in byTopic) {
            val key = "$SEEN_PREFIX${results.subject}::$topic"
            val existingArr = runCatching {
                val raw = analyticsDao.getById(key)?.payloadJson
                if (raw.isNullOrBlank()) JSONArray() else JSONArray(raw)
            }.getOrElse { JSONArray() }

            val merged = LinkedHashSet<String>()
            for (i in 0 until existingArr.length()) {
                val id = existingArr.optString(i)
                if (id.isNotBlank()) merged.add(id)
            }
            for (q in qs) {
                if (q.id.isNotBlank()) merged.add(q.id)
            }

            val updatedArr = JSONArray()
            merged.forEach { updatedArr.put(it) }
            runCatching {
                analyticsDao.upsert(
                    AnalyticsEntity(
                        id = key,
                        payloadJson = updatedArr.toString(),
                        updatedAt = System.currentTimeMillis()
                    )
                )
            }
        }
    }

    suspend fun getSeenQuestionIds(subject: String, topic: String): Set<String> =
        withContext(Dispatchers.IO) {
            val key = "$SEEN_PREFIX$subject::$topic"
            val raw = analyticsDao.getById(key)?.payloadJson ?: return@withContext emptySet()
            val arr = runCatching { JSONArray(raw) }.getOrNull() ?: return@withContext emptySet()
            val out = LinkedHashSet<String>()
            for (i in 0 until arr.length()) {
                val id = arr.optString(i)
                if (id.isNotBlank()) out.add(id)
            }
            out
        }

    fun clearExamState() {
        _sessionState.value = ExamSessionState()
    }

    private fun getCorrectAnswerLetter(q: ExamQuestion): String {
        val idx = q.options.indexOfFirst { it.isCorrect }
        if (idx >= 0) {
            return ('A'.code + idx).toChar().toString()
        }
        return q.correct.trim().uppercase(Locale.US).ifBlank { "A" }
    }

    private fun formatIsoUtc(ms: Long): String {
        val fmt = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }
        return fmt.format(Date(ms))
    }

    private fun randomIdSuffix(): String {
        val chars = "abcdefghijklmnopqrstuvwxyz0123456789"
        val rng = SecureRandom()
        return buildString(8) {
            repeat(8) { append(chars[rng.nextInt(chars.length)]) }
        }
    }
}