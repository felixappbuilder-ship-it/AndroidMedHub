package com.medhurb.app.domain.rating

import android.content.Context
import com.medhurb.app.core.security.DeviceIntegrity
import com.medhurb.app.data.local.dao.ExamDao
import com.medhurb.app.data.local.dao.UserDao
import com.medhurb.app.data.local.entity.ExamEntity
import com.medhurb.app.domain.intelligence.CompetitiveSnapshot
import kotlinx.serialization.Serializable
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.round
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * ============================================================================
 * MedVix Performance Rating Engine v2 (MPREv2)
 * ============================================================================
 * Competitive Elo-hybrid rating, 8-factor Performance Ratio (PR), anti-cheat
 * integrity scoring, and achievement evaluation.
 *
 * Architectural Guardrail:
 *  - Competitive ratings are strictly isolated from Bayesian mastery in
 *    [com.medhurb.app.domain.intelligence.MedVixEngine] (`usedForMastery = false`).
 */
object PerformanceRatingConstants {
    const val BASE_RATING = 100.0
    const val RANK_GROWTH_FACTOR = 1.8
    const val MAX_RANKS = 10
    const val RATING_SMOOTHING = 3000.0
    const val EWMA_ALPHA = 0.20
    const val TIME_DECAY_ALPHA = 0.8
    const val K_FACTOR = 32.0
    const val CONFIDENCE_DECAY = 50.0
    const val CONFIDENCE_CAP = 200
    const val MIN_TIME_PER_QUESTION = 4.0
    const val PR_PRECISION = 6

    // Factor exponents (sum = 1.00)
    const val EXP_CORRECT = 0.43
    const val EXP_DIFFICULTY = 0.25
    const val EXP_TIME = 0.10
    const val EXP_HISTORY = 0.08
    const val EXP_RANK = 0.05
    const val EXP_ATTEMPT = 0.04
    const val EXP_CONFIDENCE = 0.02
    const val EXP_CONSISTENCY = 0.03

    val DIFFICULTY_WEIGHTS: Map<Int, Double> = mapOf(
        1 to 1.00,
        2 to 1.50,
        3 to 2.30,
        4 to 3.50,
        5 to 5.20
    )

    val RANK_NAMES: List<String> = listOf(
        "Seed",
        "Aspire",
        "Scholar",
        "Proficient",
        "Advanced",
        "Expert",
        "Elite",
        "Master",
        "Apex",
        "Luminary"
    )
}

// ============================================================================
// DATA MODELS
// ============================================================================

@Serializable
data class RankInfo(
    val rankNumber: Int,
    val rankLabel: String,
    val currentThreshold: Double,
    val nextThreshold: Double?,
    val progressToNext: Double
)

data class RatedQuestionItem(
    val id: String,
    val difficulty: Int = 3,
    val correctOption: Int? = null,
    val isCorrect: Boolean? = null
)

data class PerformanceInputData(
    val correct: Int,
    val attempted: Int,
    val totalQuestions: Int,
    val questions: List<RatedQuestionItem> = emptyList(),
    val selectedAnswers: Map<String, Int?> = emptyMap(),
    val timeUsedSec: Double,
    val timeLimitSec: Double,
    val currentRating: Double = PerformanceRatingConstants.BASE_RATING,
    val historyEWMA: Double? = null,
    val completedExams: Int = 0,
    val previousPRs: List<Double> = emptyList()
)

@Serializable
data class PerformanceRatioBreakdown(
    val pr: Double,
    val correctFactor: Double,
    val difficultyFactor: Double,
    val timeFactor: Double,
    val historyFactor: Double,
    val rankFactor: Double,
    val attemptFactor: Double,
    val confidenceFactor: Double,
    val consistencyFactor: Double
)

@Serializable
data class RatingUpdateResult(
    val previousRating: Double,
    val newRating: Double,
    val delta: Double,
    val pWin: Double,
    val expectedScore: Double,
    val rankBefore: RankInfo,
    val rankAfter: RankInfo
)

data class IntegrityCheckInput(
    val timeUsedSec: Double,
    val totalQuestions: Int,
    val answers: List<Int?>,
    val expectedDeviceId: String? = null,
    val observedDeviceId: String? = null
)

@Serializable
data class IntegrityReport(
    val score: Double,
    val flags: List<String>,
    val isClean: Boolean
)

@Serializable
data class AchievementBadge(
    val id: String,
    val title: String,
    val description: String
)

data class ExtractedExamPerformanceData(
    val examId: String,
    val userId: String,
    val input: PerformanceInputData,
    val integrityInput: IntegrityCheckInput,
    val startedExams: Int
)

@Serializable
data class FullPerformanceResult(
    val examId: String,
    val userId: String,
    val breakdown: PerformanceRatioBreakdown,
    val ratingUpdate: RatingUpdateResult,
    val updatedEWMA: Double,
    val integrity: IntegrityReport,
    val reliability: Double,
    val achievements: List<AchievementBadge>
)

// ============================================================================
// ENGINE IMPLEMENTATION
// ============================================================================

class PerformanceRatingEngine(
    private val context: Context,
    private val examDao: ExamDao,
    private val userDao: UserDao
) {

    // ==================== RANK TIER MAPPING ====================

    /**
     * Maps a numeric rating onto the 10-tier geometric progression:
     * Threshold_i = 100 * 1.8^i for i in 0..9.
     */
    fun getRank(rating: Double): RankInfo {
        val safeRating = max(
            PerformanceRatingConstants.BASE_RATING,
            if (rating.isFinite()) rating else PerformanceRatingConstants.BASE_RATING
        )
        val thresholds = (0 until PerformanceRatingConstants.MAX_RANKS).map { idx ->
            PerformanceRatingConstants.BASE_RATING *
                PerformanceRatingConstants.RANK_GROWTH_FACTOR.pow(idx.toDouble())
        }

        var tierIndex = 0
        for (i in thresholds.indices) {
            if (safeRating >= thresholds[i]) {
                tierIndex = i
            } else {
                break
            }
        }

        val currentMin = thresholds[tierIndex]
        val nextMin = thresholds.getOrNull(tierIndex + 1)
        val progress = if (nextMin != null && nextMin > currentMin) {
            ((safeRating - currentMin) / (nextMin - currentMin)).coerceIn(0.0, 1.0)
        } else {
            1.0
        }

        return RankInfo(
            rankNumber = tierIndex + 1,
            rankLabel = PerformanceRatingConstants.RANK_NAMES[tierIndex],
            currentThreshold = round(currentMin * 100.0) / 100.0,
            nextThreshold = nextMin?.let { round(it * 100.0) / 100.0 },
            progressToNext = round(progress * 10_000.0) / 10_000.0
        )
    }

    // ==================== 8 PERFORMANCE FACTORS ====================

    fun computeCorrectFactor(correct: Int, total: Int): Double {
        if (total <= 0) return 0.0
        return min(1.0, max(0, correct).toDouble() / total.toDouble())
    }

    fun computeDifficultyFactor(
        questions: List<RatedQuestionItem>,
        selectedAnswers: Map<String, Int?>
    ): Double {
        if (questions.isEmpty()) return 0.5
        var earnedWeight = 0.0
        var totalWeight = 0.0

        for (q in questions) {
            val weight = PerformanceRatingConstants.DIFFICULTY_WEIGHTS[q.difficulty] ?: 2.30
            totalWeight += weight
            val isCorrect = when {
                q.isCorrect != null -> q.isCorrect
                q.correctOption != null -> {
                    val chosen = selectedAnswers[q.id]
                    chosen != null && chosen == q.correctOption
                }
                else -> false
            }
            if (isCorrect) earnedWeight += weight
        }

        if (totalWeight <= 0.0) return 0.5
        return (earnedWeight / totalWeight).coerceIn(0.0, 1.0)
    }

    fun computeTimeFactor(
        timeUsedSec: Double,
        timeLimitSec: Double,
        questionCount: Int
    ): Double {
        val safeCount = max(1, questionCount)
        val minPlausibleSec = PerformanceRatingConstants.MIN_TIME_PER_QUESTION * safeCount
        val effectiveTime = max(
            if (timeUsedSec.isFinite() && timeUsedSec > 0.0) timeUsedSec else minPlausibleSec,
            minPlausibleSec
        )
        val safeLimit = if (timeLimitSec.isFinite() && timeLimitSec > 0.0) {
            timeLimitSec
        } else {
            safeCount * 60.0
        }
        val ratio = min(effectiveTime / safeLimit, 3.0)
        return exp(-PerformanceRatingConstants.TIME_DECAY_ALPHA * ratio).coerceIn(0.0, 1.0)
    }

    fun computeHistoryFactor(historyEWMA: Double?): Double {
        return if (historyEWMA != null && historyEWMA.isFinite()) {
            historyEWMA.coerceIn(0.0, 1.0)
        } else {
            0.5
        }
    }

    fun computeRankFactor(rating: Double): Double {
        val safeRating = max(
            PerformanceRatingConstants.BASE_RATING,
            if (rating.isFinite()) rating else PerformanceRatingConstants.BASE_RATING
        )
        return (1.0 - exp(-safeRating / PerformanceRatingConstants.RATING_SMOOTHING))
            .coerceIn(0.0, 1.0)
    }

    fun computeAttemptFactor(attempted: Int, total: Int): Double {
        if (total <= 0) return 0.0
        return min(1.0, max(0, attempted).toDouble() / total.toDouble())
    }

    fun computeConfidenceFactor(completedExams: Int): Double {
        val capped = min(max(0, completedExams), PerformanceRatingConstants.CONFIDENCE_CAP)
        return (1.0 - exp(-capped.toDouble() / PerformanceRatingConstants.CONFIDENCE_DECAY))
            .coerceIn(0.0, 1.0)
    }

    fun computeConsistencyFactor(previousPRs: List<Double>, avgPR: Double? = null): Double {
        val valid = previousPRs.filter { it.isFinite() }
        if (valid.size < 3) return 0.5
        val mean = avgPR?.takeIf { it.isFinite() } ?: valid.average()
        val variance = valid.sumOf { (it - mean).pow(2.0) } / valid.size.toDouble()
        val stdDev = sqrt(max(0.0, variance))
        val stability = 1.0 - min(stdDev, 0.5) / 0.5
        return (stability * mean).coerceIn(0.0, 1.0)
    }

    /**
     * Computes the geometric-weighted Performance Ratio (PR) rounded to 6 decimal places.
     */
    fun computePerformanceRatio(data: PerformanceInputData): PerformanceRatioBreakdown {
        val c = computeCorrectFactor(data.correct, data.totalQuestions)
        val d = if (data.questions.isNotEmpty()) {
            computeDifficultyFactor(data.questions, data.selectedAnswers)
        } else {
            // Fallback when question-level difficulty metadata is absent
            c.coerceIn(0.0, 1.0)
        }
        val t = computeTimeFactor(data.timeUsedSec, data.timeLimitSec, data.totalQuestions)
        val h = computeHistoryFactor(data.historyEWMA)
        val r = computeRankFactor(data.currentRating)
        val a = computeAttemptFactor(data.attempted, data.totalQuestions)
        val cf = computeConfidenceFactor(data.completedExams)
        val s = computeConsistencyFactor(data.previousPRs)

        val rawPr = max(0.0, c).pow(PerformanceRatingConstants.EXP_CORRECT) *
            max(0.0, d).pow(PerformanceRatingConstants.EXP_DIFFICULTY) *
            max(0.0, t).pow(PerformanceRatingConstants.EXP_TIME) *
            max(0.0, h).pow(PerformanceRatingConstants.EXP_HISTORY) *
            max(0.0, r).pow(PerformanceRatingConstants.EXP_RANK) *
            max(0.0, a).pow(PerformanceRatingConstants.EXP_ATTEMPT) *
            max(0.0, cf).pow(PerformanceRatingConstants.EXP_CONFIDENCE) *
            max(0.0, s).pow(PerformanceRatingConstants.EXP_CONSISTENCY)

        val scale = 10.0.pow(PerformanceRatingConstants.PR_PRECISION.toDouble())
        val roundedPr = if (rawPr.isFinite()) {
            (round(rawPr * scale) / scale).coerceIn(0.0, 1.0)
        } else {
            0.0
        }

        return PerformanceRatioBreakdown(
            pr = roundedPr,
            correctFactor = c,
            difficultyFactor = d,
            timeFactor = t,
            historyFactor = h,
            rankFactor = r,
            attemptFactor = a,
            confidenceFactor = cf,
            consistencyFactor = s
        )
    }

    // ==================== ELO-HYBRID RATING & EWMA ====================

    fun updateRatingRelative(
        currentRating: Double,
        pr: Double,
        lobbyAvgPR: Double = 0.5,
        opponentAvgRating: Double = 0.0,
        kFactor: Double = PerformanceRatingConstants.K_FACTOR
    ): RatingUpdateResult {
        val base = max(
            PerformanceRatingConstants.BASE_RATING,
            if (currentRating.isFinite()) currentRating else PerformanceRatingConstants.BASE_RATING
        )
        val safePr = pr.coerceIn(0.0, 1.0)
        val safeLobbyPr = lobbyAvgPR.coerceIn(0.0, 1.0)

        val pWin = 1.0 / (1.0 + exp(-4.0 * (safePr - safeLobbyPr)))
        val effectiveOpponent = if (opponentAvgRating.isFinite() && opponentAvgRating > 0.0) {
            opponentAvgRating
        } else {
            base
        }
        val expected = 1.0 / (1.0 + 10.0.pow((effectiveOpponent - base) / 400.0))
        val delta = round(kFactor * (pWin - expected))
        val newRating = max(PerformanceRatingConstants.BASE_RATING, round(base + delta))

        return RatingUpdateResult(
            previousRating = base,
            newRating = newRating,
            delta = newRating - base,
            pWin = round(pWin * 10_000.0) / 10_000.0,
            expectedScore = round(expected * 10_000.0) / 10_000.0,
            rankBefore = getRank(base),
            rankAfter = getRank(newRating)
        )
    }

    fun updateHistoryEWMA(
        previousEWMA: Double?,
        pr: Double,
        alpha: Double = PerformanceRatingConstants.EWMA_ALPHA
    ): Double {
        val prev = if (previousEWMA != null && previousEWMA.isFinite()) {
            previousEWMA.coerceIn(0.0, 1.0)
        } else {
            0.5
        }
        val safePr = pr.coerceIn(0.0, 1.0)
        return (alpha * safePr + (1.0 - alpha) * prev).coerceIn(0.0, 1.0)
    }

    // ==================== INTEGRITY & ACHIEVEMENTS ====================

    fun computeIntegrityScore(data: IntegrityCheckInput): IntegrityReport {
        var score = 1.0
        val flags = mutableListOf<String>()

        if (data.totalQuestions > 0 && data.timeUsedSec < data.totalQuestions * 2.0) {
            score -= 0.5
            flags.add("impossibly_fast")
        }

        if (data.answers.size > 5) {
            val nonNull = data.answers.filterNotNull()
            if (nonNull.isNotEmpty()) {
                val maxFreq = nonNull.groupingBy { it }.eachCount().values.maxOrNull() ?: 0
                if (maxFreq.toDouble() / data.answers.size.toDouble() > 0.90) {
                    score -= 0.3
                    flags.add("monotonous_answers")
                }
            }
        }

        if (!data.expectedDeviceId.isNullOrBlank() &&
            !data.observedDeviceId.isNullOrBlank() &&
            data.expectedDeviceId != data.observedDeviceId
        ) {
            score -= 0.1
            flags.add("device_change")
        }

        val clamped = score.coerceIn(0.0, 1.0)
        return IntegrityReport(
            score = round(clamped * 100.0) / 100.0,
            flags = flags,
            isClean = flags.isEmpty()
        )
    }

    fun checkAchievements(
        correct: Int,
        totalQuestions: Int,
        timeUsedSec: Double,
        timeLimitSec: Double,
        completedExams: Int,
        rankAfter: RankInfo,
        consistencyFactor: Double
    ): List<AchievementBadge> {
        val earned = mutableListOf<AchievementBadge>()

        if (completedExams >= 1) {
            earned.add(
                AchievementBadge(
                    id = "first_exam",
                    title = "First Steps",
                    description = "Completed your first rated examination."
                )
            )
        }
        if (totalQuestions > 0 && correct == totalQuestions) {
            earned.add(
                AchievementBadge(
                    id = "perfect_score",
                    title = "Flawless Precision",
                    description = "Achieved 100% accuracy on a completed exam."
                )
            )
        }
        val accuracy = if (totalQuestions > 0) correct.toDouble() / totalQuestions else 0.0
        if (totalQuestions >= 5 && accuracy >= 0.85 && timeLimitSec > 0.0 && timeUsedSec < timeLimitSec * 0.5) {
            earned.add(
                AchievementBadge(
                    id = "speed_demon",
                    title = "Clinical Reflexes",
                    description = "Scored 85%+ in under half the allotted exam time."
                )
            )
        }
        if (rankAfter.rankNumber >= 3) {
            earned.add(
                AchievementBadge(
                    id = "scholar_rank",
                    title = "Scholar Tier",
                    description = "Reached Scholar competitive rank (324+)."
                )
            )
        }
        if (rankAfter.rankNumber >= 6) {
            earned.add(
                AchievementBadge(
                    id = "expert_rank",
                    title = "Expert Tier",
                    description = "Reached Expert competitive rank (1,890+)."
                )
            )
        }
        if (rankAfter.rankNumber >= 10) {
            earned.add(
                AchievementBadge(
                    id = "luminary_rank",
                    title = "Luminary",
                    description = "Reached the pinnacle Luminary rank (19,836+)."
                )
            )
        }
        if (completedExams >= 5 && consistencyFactor >= 0.75) {
            earned.add(
                AchievementBadge(
                    id = "consistent_performer",
                    title = "Steady Hand",
                    description = "Maintained high performance consistency across 5+ exams."
                )
            )
        }

        return earned
    }

    // ==================== ROOM EXTRACTION & FULL PIPELINE ====================

    /**
     * Loads and validates exam and historical user records from Room, enforcing userId scoping.
     */
    suspend fun getPerformanceData(
        examId: String,
        userId: String? = null
    ): ExtractedExamPerformanceData? {
        val exam = examDao.getById(examId) ?: return null
        val currentUser = userDao.getCurrentUser()
        val effectiveUserId = userId ?: currentUser?.serverId ?: currentUser?.id ?: "local"

        val examJson = runCatching { JSONObject(exam.rawJson) }.getOrElse { JSONObject() }
        val examOwnerId = examJson.optString("userId", "").ifBlank {
            examJson.optString("learnerId", "")
        }
        if (examOwnerId.isNotBlank() && effectiveUserId != "local" && examOwnerId != effectiveUserId) {
            return null
        }

        val parsed = parseExamPayload(exam, examJson)

        val allCompleted = examDao.getAllCompleted()
        val userCompleted = allCompleted.filter { candidate ->
            if (candidate.examId == examId) return@filter false
            val cJson = runCatching { JSONObject(candidate.rawJson) }.getOrNull()
            val owner = cJson?.optString("userId", "")?.ifBlank {
                cJson.optString("learnerId", "")
            }.orEmpty()
            owner.isBlank() || effectiveUserId == "local" || owner == effectiveUserId
        }.takeLast(20)

        val priorPRs = mutableListOf<Double>()
        var ewma: Double? = null
        for (past in userCompleted) {
            val pastJson = runCatching { JSONObject(past.rawJson) }.getOrNull()
            val storedPr = pastJson?.optDouble("performanceRatio", Double.NaN)
                ?.takeIf { it.isFinite() }
                ?: if (past.totalQuestions > 0) {
                    (past.score.toDouble() / past.totalQuestions.toDouble()).coerceIn(0.0, 1.0)
                } else {
                    null
                }
            if (storedPr != null) {
                priorPRs.add(storedPr)
                ewma = updateHistoryEWMA(ewma, storedPr)
            }
        }

        val userJson = currentUser?.rawJson?.let { runCatching { JSONObject(it) }.getOrNull() }
        val currentRating = userJson?.optDouble("rating", PerformanceRatingConstants.BASE_RATING)
            ?.takeIf { it.isFinite() && it >= PerformanceRatingConstants.BASE_RATING }
            ?: PerformanceRatingConstants.BASE_RATING

        val expectedDevice = currentUser?.deviceId?.takeIf { it.isNotBlank() }
            ?: DeviceIntegrity.getDeviceId(context)
        val observedDevice = examJson.optString("deviceId", "").ifBlank {
            examJson.optString("deviceFingerprint", "")
        }.ifBlank { DeviceIntegrity.getDeviceId(context) }

        val input = PerformanceInputData(
            correct = parsed.correct,
            attempted = parsed.attempted,
            totalQuestions = parsed.totalQuestions,
            questions = parsed.questions,
            selectedAnswers = parsed.selectedAnswers,
            timeUsedSec = parsed.timeUsedSec,
            timeLimitSec = parsed.timeLimitSec,
            currentRating = currentRating,
            historyEWMA = ewma,
            completedExams = userCompleted.size + 1,
            previousPRs = priorPRs
        )

        val integrityInput = IntegrityCheckInput(
            timeUsedSec = parsed.timeUsedSec,
            totalQuestions = parsed.totalQuestions,
            answers = parsed.answerSequence,
            expectedDeviceId = expectedDevice,
            observedDeviceId = observedDevice
        )

        return ExtractedExamPerformanceData(
            examId = examId,
            userId = effectiveUserId,
            input = input,
            integrityInput = integrityInput,
            startedExams = userCompleted.size + 1
        )
    }

    /**
     * End-to-end MPREv2 computation for a completed exam.
     */
    suspend fun computeFullPerformance(
        examId: String,
        userId: String? = null,
        lobbyAvgPR: Double = 0.5,
        opponentAvgRating: Double = 0.0
    ): FullPerformanceResult? {
        val extracted = getPerformanceData(examId, userId) ?: return null
        val breakdown = computePerformanceRatio(extracted.input)
        val ratingUpdate = updateRatingRelative(
            currentRating = extracted.input.currentRating,
            pr = breakdown.pr,
            lobbyAvgPR = lobbyAvgPR,
            opponentAvgRating = opponentAvgRating
        )
        val updatedEwma = updateHistoryEWMA(extracted.input.historyEWMA, breakdown.pr)
        val integrity = computeIntegrityScore(extracted.integrityInput)
        val reliability = min(
            1.0,
            extracted.input.completedExams.toDouble() / (extracted.startedExams + 1).toDouble()
        )
        val achievements = checkAchievements(
            correct = extracted.input.correct,
            totalQuestions = extracted.input.totalQuestions,
            timeUsedSec = extracted.input.timeUsedSec,
            timeLimitSec = extracted.input.timeLimitSec,
            completedExams = extracted.input.completedExams,
            rankAfter = ratingUpdate.rankAfter,
            consistencyFactor = breakdown.consistencyFactor
        )

        return FullPerformanceResult(
            examId = extracted.examId,
            userId = extracted.userId,
            breakdown = breakdown,
            ratingUpdate = ratingUpdate,
            updatedEWMA = updatedEwma,
            integrity = integrity,
            reliability = round(reliability * 10_000.0) / 10_000.0,
            achievements = achievements
        )
    }

    /**
     * Converts a [FullPerformanceResult] into a read-only [CompetitiveSnapshot] for
     * [com.medhurb.app.domain.intelligence.MedVixEngine.competitivePull] (`usedForMastery = false`).
     */
    fun toCompetitiveSnapshot(result: FullPerformanceResult): CompetitiveSnapshot {
        return CompetitiveSnapshot(
            rating = result.ratingUpdate.newRating,
            rankNumber = result.ratingUpdate.rankAfter.rankNumber,
            rankLabel = result.ratingUpdate.rankAfter.rankLabel,
            reliability = result.reliability,
            integrity = result.integrity.score,
            source = "performance-rating-v2",
            usedForMastery = false
        )
    }

    // ==================== INTERNAL JSON PARSER ====================

    private data class ParsedExamMetrics(
        val correct: Int,
        val attempted: Int,
        val totalQuestions: Int,
        val questions: List<RatedQuestionItem>,
        val selectedAnswers: Map<String, Int?>,
        val answerSequence: List<Int?>,
        val timeUsedSec: Double,
        val timeLimitSec: Double
    )

    private fun parseExamPayload(exam: ExamEntity, json: JSONObject): ParsedExamMetrics {
        val questionsArr = json.optJSONArray("questions") ?: JSONArray()
        val answersObj = json.optJSONObject("answers")
        val answersArr = json.optJSONArray("answers")

        val questions = mutableListOf<RatedQuestionItem>()
        val selectedMap = LinkedHashMap<String, Int?>()
        val sequence = mutableListOf<Int?>()
        var attemptedCount = 0

        for (i in 0 until questionsArr.length()) {
            val qObj = questionsArr.optJSONObject(i) ?: continue
            val qId = qObj.optString("id", "q_$i")
            val diff = qObj.optInt("difficulty", 3).coerceIn(1, 5)
            val correctOpt = if (qObj.has("correctOption") && !qObj.isNull("correctOption")) {
                qObj.optInt("correctOption")
            } else if (qObj.has("answer") && !qObj.isNull("answer")) {
                qObj.optInt("answer")
            } else {
                null
            }
            val isCorrectFlag = if (qObj.has("correct") && !qObj.isNull("correct")) {
                qObj.optBoolean("correct")
            } else {
                null
            }

            // Explicit non-null check (addresses attempt_filter_undefined audit finding)
            val chosen: Int? = when {
                qObj.has("selectedOption") && !qObj.isNull("selectedOption") -> qObj.optInt("selectedOption")
                answersObj != null && answersObj.has(qId) && !answersObj.isNull(qId) -> answersObj.optInt(qId)
                answersArr != null && i < answersArr.length() && !answersArr.isNull(i) -> answersArr.optInt(i)
                else -> null
            }

            if (chosen != null) attemptedCount++
            selectedMap[qId] = chosen
            sequence.add(chosen)
            questions.add(
                RatedQuestionItem(
                    id = qId,
                    difficulty = diff,
                    correctOption = correctOpt,
                    isCorrect = isCorrectFlag
                )
            )
        }

        val totalQuestions = max(exam.totalQuestions, questions.size)
        val correct = exam.score.coerceIn(0, max(0, totalQuestions))
        val attempted = if (questions.isNotEmpty()) attemptedCount else totalQuestions

        val timeUsedSec = when {
            exam.timeSpent > 0 -> exam.timeSpent.toDouble()
            json.has("timeUsed") -> json.optDouble("timeUsed", totalQuestions * 30.0)
            json.has("timeSpent") -> json.optDouble("timeSpent", totalQuestions * 30.0)
            else -> totalQuestions * 30.0
        }
        val timeLimitSec = when {
            json.has("timeLimit") && json.optDouble("timeLimit", 0.0) > 0.0 -> json.optDouble("timeLimit")
            json.has("durationSeconds") && json.optDouble("durationSeconds", 0.0) > 0.0 -> json.optDouble("durationSeconds")
            else -> max(60.0, totalQuestions * 60.0)
        }

        return ParsedExamMetrics(
            correct = correct,
            attempted = attempted,
            totalQuestions = totalQuestions,
            questions = questions,
            selectedAnswers = selectedMap,
            answerSequence = sequence,
            timeUsedSec = timeUsedSec,
            timeLimitSec = timeLimitSec
        )
    }
}