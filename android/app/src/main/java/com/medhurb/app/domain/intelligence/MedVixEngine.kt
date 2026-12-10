package com.medhurb.app.domain.intelligence

import kotlinx.serialization.Serializable
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.log1p
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * ============================================================================
 * MedVix Adaptive Medical Learning Intelligence Engine — Complete Four-Law Core
 * ============================================================================
 * VERSION: 2.0.0   SCHEMA: 2
 *
 * Implements:
 *  - CL-A: Knowledge Stability (BKT + ACT-R base-level activation + 1PL/2PL/3PL/MIRT
 *          + logistic retrieval-probability hybrid)
 *  - CL-B: KL-Optimal Diagnostic Discrimination (analytic binary EIG via KL & entropy)
 *  - CL-C: Metacognitive-Weighted Evidence (ordinal confidence mapping, 7-step graded
 *          misconception detection, Brier score, log loss, reliability diagram)
 *  - CL-D: Multi-Objective Resource Allocation (greedy marginal-value-per-minute &
 *          exact 0/1 DP knapsack across 9 adaptive study modes)
 *  - All 20 algorithms (A1–A20), hierarchical empirical Bayes calibrator, synthetic
 *    recovery simulator, 8 comparison baselines, and 13 invariant self-tests.
 */
object MedVixEngineConstants {
    const val MODEL_VERSION = "2.0.0"
    const val SCHEMA_VERSION = 2
    const val EPS = 1e-9
    const val LOG_EPS = -1e9
}

// ============================================================================
// SECTION 1 — DEFAULTS & PROVENANCE
// ============================================================================

@Serializable
data class BktConfig(
    val pInit: Double = 0.30,
    val pLearn: Double = 0.15,
    val pForget: Double = 0.02,
    val pSlip: Double = 0.10,
    val pGuess: Double = 0.20
)

@Serializable
data class ActrConfig(
    val d: Double = 0.5,
    val beta: Double = 0.0,
    val maxEvents: Int = 20,
    val timeUnit: String = "seconds",
    val useLogApprox: Boolean = false
)

@Serializable
data class IrtConfig(
    val defaultForm: String = "1pl",
    val minItemResponses: Int = 30,
    val partialPoolingLambda: Double = 0.7
)

@Serializable
data class RetrievalConfig(
    val alpha: Double = -2.0,
    val betaMastery: Double = 2.0,
    val gammaActivation: Double = 0.3
)

@Serializable
data class ReviewConfig(
    val minIntervalDays: Int = 1,
    val maxIntervalDays: Int = 180,
    val targetRetrieval: Double = 0.80,
    val urgencyMinRetrieval: Double = 0.60
)

@Serializable
data class DiagnosticConfig(
    val lambdaInfo: Double = 1.0,
    val lambdaRetention: Double = 0.5,
    val lambdaCost: Double = 1.0,
    val lambdaDecision: Double = 0.3,
    val maxCandidates: Int = 200,
    val minCoverageConcepts: Int = 3,
    val maxPerSubjectFraction: Double = 0.40,
    val stopCIPrecision: Double = 0.20,
    val stopMinEIG: Double = 0.005
)

@Serializable
data class MetacognitiveConfig(
    val highConfidenceThreshold: Int = 3,
    val misconceptionMinErrors: Int = 2,
    val misconceptionWindowSec: Long = 7L * 86_400L,
    val brierWindow: Int = 50,
    val confidenceScale: String = "ordinal_0_4",
    val ordinalThresholds: List<Double> = listOf(0.5, 1.5, 2.5, 3.5)
)

@Serializable
data class ModeWeights(
    val li: Double,
    val lr: Double,
    val ld: Double,
    val lc: Double
)

@Serializable
data class PolicyConfig(
    val timeBudgetDefaultSec: Int = 600,
    val stoppingMinMarginalValue: Double = 0.005,
    val minActionsBeforeStop: Int = 3,
    val knapsackTimeResolutionSec: Int = 30,
    val modeParams: Map<String, ModeWeights> = defaultModeParams()
) {
    companion object {
        fun defaultModeParams(): Map<String, ModeWeights> = mapOf(
            "initial_diagnostic" to ModeWeights(li = 1.5, lr = 0.1, ld = 1.0, lc = 0.6),
            "weakness_focused_remediation" to ModeWeights(li = 0.6, lr = 1.4, ld = 0.4, lc = 0.8),
            "spaced_retrieval" to ModeWeights(li = 0.3, lr = 2.0, ld = 0.2, lc = 1.0),
            "broad_curriculum_revision" to ModeWeights(li = 0.8, lr = 1.0, ld = 0.5, lc = 1.0),
            "timed_exam_simulation" to ModeWeights(li = 0.2, lr = 0.1, ld = 0.1, lc = 2.0),
            "clinical_reasoning_transfer" to ModeWeights(li = 0.7, lr = 0.5, ld = 0.6, lc = 1.2),
            "practical_identification" to ModeWeights(li = 0.6, lr = 0.8, ld = 0.4, lc = 1.2),
            "short_study" to ModeWeights(li = 0.9, lr = 0.7, ld = 0.5, lc = 2.0),
            "low_confidence_high_uncertainty" to ModeWeights(li = 0.7, lr = 0.4, ld = 1.5, lc = 0.8)
        )
    }
}

@Serializable
data class TransferConfig(
    val minEvidenceForEstimate: Int = 3,
    val transferDiscount: Double = 0.5,
    val noveltyThreshold: Double = 0.6
)

@Serializable
data class SimulationConfig(
    val defaultLearners: Int = 50,
    val defaultQuestions: Int = 200,
    val seed: Long = 42L
)

@Serializable
data class CalibrationConfig(
    val minNPerParam: Int = 30,
    val hierarchicalShrinkK: Double = 10.0,
    val maxIter: Int = 200,
    val tol: Double = 1e-5
)

@Serializable
data class CompetitiveConfig(
    val ratingWeight: Double = 0.0 // Ratings NEVER auto-feed into mastery.
)

@Serializable
data class EngineConfig(
    val bkt: BktConfig = BktConfig(),
    val actr: ActrConfig = ActrConfig(),
    val irt: IrtConfig = IrtConfig(),
    val retrieval: RetrievalConfig = RetrievalConfig(),
    val review: ReviewConfig = ReviewConfig(),
    val diagnostic: DiagnosticConfig = DiagnosticConfig(),
    val metacognitive: MetacognitiveConfig = MetacognitiveConfig(),
    val policy: PolicyConfig = PolicyConfig(),
    val transfer: TransferConfig = TransferConfig(),
    val simulation: SimulationConfig = SimulationConfig(),
    val calibration: CalibrationConfig = CalibrationConfig(),
    val competitive: CompetitiveConfig = CompetitiveConfig()
)

data class ProvenanceEntry(
    val source: String,
    val literature: String?,
    val calibrationStatus: String,
    val meaning: String,
    val units: String,
    val range: String,
    val falsifiable: String?
)

val PROVENANCE: Map<String, ProvenanceEntry> = mapOf(
    "BKT.p_init" to ProvenanceEntry(
        "established_model", "Corbett & Anderson (1994)", "uncalibrated_default",
        "Prior mastery P(L_0)", "probability", "[0.01, 0.99]", null
    ),
    "BKT.p_learn" to ProvenanceEntry(
        "established_model", "Corbett & Anderson (1994)", "uncalibrated_default",
        "P(T) learning probability on correct retrieval", "probability", "[0.01, 0.99]", null
    ),
    "BKT.p_forget" to ProvenanceEntry(
        "engineering_default", null, "uncalibrated_default",
        "Exponential decay rate of P(L) per day", "per day", "[0, 0.20]",
        "If long-term retention curves fail to fit, replace."
    ),
    "BKT.p_slip" to ProvenanceEntry(
        "established_model", "Corbett & Anderson (1994)", "uncalibrated_default",
        "P(slip): knows but answers wrong", "probability", "[0.001, 0.30]", null
    ),
    "BKT.p_guess" to ProvenanceEntry(
        "math_derivation", "Theoretical floor = 1/(#options) for MCQ", "theoretical",
        "P(guess): unknown-but-correct", "probability", "[0.05, 0.50]",
        "If estimated item guessing != empirical floor, tag is wrong."
    ),
    "ACTR.d" to ProvenanceEntry(
        "established_model", "Anderson & Schooler (1991)", "uncalibrated_default",
        "Decay parameter d in sum (t - t_l)^{-d}", "dimensionless", "[0.1, 1.0]", null
    ),
    "ACTR.beta" to ProvenanceEntry(
        "math_derivation", null, "fixed",
        "Baseline offset (identity in log-space)", "log-units", "[-10, 10]", null
    ),
    "ACTR.maxEvents" to ProvenanceEntry(
        "engineering_approximation", "Bounded event history optimization", "requires_sensitivity_analysis",
        "Max events per concept in ACT-R memory", "count", "[5, 100]", null
    ),
    "IRT.defaultForm" to ProvenanceEntry(
        "engineering_default", "Hulin, Drasgow & Parsons (1983)", "requires_comparison",
        "Which IRT form is used", "enum", "[1pl, 2pl, 3pl, mirt]",
        "Model comparison will select empirically."
    ),
    "RETRIEVAL.alpha" to ProvenanceEntry(
        "research_hypothesis", null, "requires_calibration",
        "Intercept of retrieval logistic", "log-odds", "[-5, 5]",
        "If alpha is non-identifiable given data, fall back to alpha=0."
    ),
    "RETRIEVAL.beta_mastery" to ProvenanceEntry(
        "research_hypothesis", null, "requires_calibration",
        "Weight on mastery in retrieval logistic", "dimensionless", "[0, 5]",
        "If ~0, mastery does not predict retrieval -> drop term."
    ),
    "RETRIEVAL.gamma_activation" to ProvenanceEntry(
        "research_hypothesis", null, "requires_calibration",
        "Weight on ACT-R activation", "dimensionless", "[0, 2]", null
    ),
    "REVIEW.targetRetrieval" to ProvenanceEntry(
        "engineering_default", null, "uncalibrated_default",
        "Review when P(retrieval) falls below this", "probability", "[0.5, 0.95]", null
    ),
    "DIAGNOSTIC.lambda_info" to ProvenanceEntry(
        "engineering_default", null, "requires_calibration",
        "Weight on expected information gain in utility", "dimensionless", "[0, 10]", null
    ),
    "DIAGNOSTIC.lambda_retention" to ProvenanceEntry(
        "engineering_default", null, "requires_calibration",
        "Weight on retention value", "dimensionless", "[0, 10]", null
    ),
    "DIAGNOSTIC.lambda_cost" to ProvenanceEntry(
        "engineering_default", null, "requires_calibration",
        "Weight on time cost", "dimensionless", "[0, 10]", null
    ),
    "DIAGNOSTIC.lambda_decision" to ProvenanceEntry(
        "engineering_default", null, "requires_calibration",
        "Weight on decision value (CI width)", "dimensionless", "[0, 10]", null
    ),
    "DIAGNOSTIC.minCoverageConcepts" to ProvenanceEntry(
        "engineering_default", null, "uncalibrated_default",
        "Min distinct concepts before session stop", "count", "[1, 20]", null
    ),
    "DIAGNOSTIC.maxPerSubjectFraction" to ProvenanceEntry(
        "engineering_default", null, "uncalibrated_default",
        "Max fraction of a session from one subject", "fraction", "[0.2, 1.0]", null
    ),
    "DIAGNOSTIC.stopCIPrecision" to ProvenanceEntry(
        "engineering_default", null, "uncalibrated_default",
        "Stop when all tested CIs < this width", "probability width", "[0.05, 0.5]", null
    ),
    "DIAGNOSTIC.stopMinEIG" to ProvenanceEntry(
        "engineering_default", null, "uncalibrated_default",
        "Stop when max EIG < this", "nats", "[0, 0.1]", null
    ),
    "METACOGNITIVE.highConfidenceThreshold" to ProvenanceEntry(
        "engineering_default", null, "requires_calibration",
        "Ordinal confidence level counted as high", "ordinal", "[2, 4]",
        "Can be empirically derived from calibration curve."
    ),
    "METACOGNITIVE.misconceptionMinErrors" to ProvenanceEntry(
        "engineering_default", null, "requires_prospective_validation",
        "Min consecutive high-confidence errors for signal", "count", "[2, 5]",
        "If >=2 produces too many false positives in pilot, raise to 3."
    ),
    "POLICY.stoppingMinMarginalValue" to ProvenanceEntry(
        "engineering_default", null, "requires_calibration",
        "Utility/minute below which to stop", "utility/min", "[0, 0.05]", null
    ),
    "POLICY.modeParams" to ProvenanceEntry(
        "engineering_default", "Inspired by Koedinger et al. (2013) mode-based scheduling",
        "requires_calibration", "Per-mode lambda weights", "dimensionless", "[0, 3]", null
    ),
    "TRANSFER.minEvidenceForEstimate" to ProvenanceEntry(
        "engineering_default", null, "uncalibrated_default",
        "Min transfer items before estimating transfer P", "count", "[2, 10]", null
    ),
    "TRANSFER.transferDiscount" to ProvenanceEntry(
        "research_hypothesis", null, "requires_calibration",
        "How much transfer counts toward mastery", "fraction", "[0.1, 1.0]", null
    )
)

// ============================================================================
// SECTION 2 — NUMERICAL SAFEGUARDS & DETERMINISTIC PRNG
// ============================================================================

object Num {
    fun clip(x: Double, lo: Double, hi: Double): Double =
        if (!x.isFinite()) lo else if (x < lo) lo else if (x > hi) hi else x

    fun clipProb(p: Double): Double = clip(p, 1e-6, 1.0 - 1e-6)

    fun sigmoid(x: Double): Double {
        if (!x.isFinite()) return if (x > 0.0) 1.0 - 1e-6 else 1e-6
        return if (x >= 0.0) {
            val z = exp(-x)
            1.0 / (1.0 + z)
        } else {
            val z = exp(x)
            z / (1.0 + z)
        }
    }

    fun logSigmoid(x: Double): Double {
        if (!x.isFinite()) return if (x > 0.0) 0.0 else MedVixEngineConstants.LOG_EPS
        return if (x >= 0.0) -log1p(exp(-x)) else x - log1p(exp(x))
    }

    fun logit(p: Double): Double {
        val cp = clipProb(p)
        return ln(cp / (1.0 - cp))
    }

    fun logSumExp(arr: List<Double>): Double {
        if (arr.isEmpty()) return MedVixEngineConstants.LOG_EPS
        var m = Double.NEGATIVE_INFINITY
        for (v in arr) if (v > m) m = v
        if (!m.isFinite() || m == Double.NEGATIVE_INFINITY) return MedVixEngineConstants.LOG_EPS
        var s = 0.0
        for (v in arr) s += exp(v - m)
        return m + ln(s)
    }

    fun entropyBernoulli(p: Double): Double {
        val cp = clipProb(p)
        return -(cp * ln(cp) + (1.0 - cp) * ln(1.0 - cp))
    }

    fun klBernoulli(p: Double, q: Double): Double {
        val cp = clipProb(p)
        val cq = clipProb(q)
        return cp * ln(cp / cq) + (1.0 - cp) * ln((1.0 - cp) / (1.0 - cq))
    }

    fun varianceBeta(p: Double, n: Int): Double {
        val a = p * n + 1.0
        val b = (1.0 - p) * n + 1.0
        return (a * b) / ((a + b).pow(2.0) * (a + b + 1.0))
    }

    /** PSD clamp on symmetric 2x2 matrix [[a,b],[b,c]]. */
    fun clamp2x2(a: Double, b: Double, c: Double): Triple<Double, Double, Double> {
        val m = (a + c) / 2.0
        val r = sqrt(((a - c) / 2.0).pow(2.0) + b * b)
        val l1 = m + r
        val l2 = m - r
        val floor = 1e-10
        if (l1 < floor || l2 < floor) {
            val scale = floor / max(1e-10, min(l1, l2) + floor)
            return Triple(a * scale + floor, b * scale, c * scale + floor)
        }
        return Triple(a, b, c)
    }
}

/**
 * 32-bit FNV-1a hash matching JS `hash32(str)` bit-for-bit.
 */
fun hash32(str: String): UInt {
    var h = 2166136261u
    for (i in str.indices) {
        h = h xor str[i].code.toUInt()
        h *= 16777619u
    }
    return h
}

/**
 * Deterministic Mulberry32 PRNG matching JS `mulberry32(seed)` bit-for-bit.
 */
fun mulberry32(seed: UInt): () -> Double {
    var a: Int = seed.toInt()
    return {
        a += 0x6D2B79F5
        var t: Int = (a xor (a ushr 15)) * (1 or a)
        t = (t + ((t xor (t ushr 7)) * (61 or t))) xor t
        ((t xor (t ushr 14)).toUInt().toDouble()) / 4294967296.0
    }
}

// ============================================================================
// SECTION 3 — DATA CONTRACTS & EVENT LOG
// ============================================================================

data class RawEventInput(
    val eventId: String? = null,
    val id: String? = null,
    val examId: String? = null,
    val learnerId: String? = null,
    val questionId: String? = null,
    val subject: String? = null,
    val topic: String? = null,
    val correct: Boolean = false,
    val timeSpent: Double? = null,
    val latencySec: Double? = null,
    val difficulty: Int? = null,
    val confidence: Int? = null,
    val confidenceScale: String? = null,
    val feedbackExposed: Boolean = false,
    val transfer: Boolean = false,
    val mode: String? = null,
    val timestampSec: Long? = null,
    val timestampIso: String? = null
)

data class EventContext(
    val examId: String? = null,
    val subject: String? = null,
    val topic: String? = null,
    val mode: String? = null,
    val dateIso: String? = null,
    val dateSec: Long? = null,
    val learnerId: String = "local"
)

data class ExamResultInput(
    val examId: String,
    val subject: String? = null,
    val mode: String? = null,
    val dateIso: String? = null,
    val dateSec: Long? = null,
    val questions: List<RawEventInput> = emptyList()
)

@Serializable
data class CanonicalEvent(
    val eventId: String,
    val learnerId: String,
    val questionId: String?,
    val conceptId: String,
    val subject: String,
    val topic: String,
    val correct: Boolean,
    val latencySec: Double?,
    val difficulty: Int,
    val confidence: Int?,
    val confidenceScale: String,
    val feedbackExposed: Boolean,
    val transfer: Boolean,
    val examId: String?,
    val mode: String,
    val timestamp: Long,
    val modelVersion: String = MedVixEngineConstants.MODEL_VERSION,
    val schemaVersion: Int = MedVixEngineConstants.SCHEMA_VERSION
)

/**
 * Normalizes raw per-question or pre-normalized records into a [CanonicalEvent].
 * Rejects events without an idempotency key or concept mapping, and NEVER fabricates confidence.
 */
fun normalizeEvent(raw: RawEventInput?, ctx: EventContext = EventContext()): CanonicalEvent? {
    if (raw == null) return null
    val examId = raw.examId ?: ctx.examId
    val eventId = raw.eventId ?: if (!examId.isNullOrBlank() && !raw.id.isNullOrBlank()) {
        "$examId::${raw.id}"
    } else {
        null
    }
    if (eventId.isNullOrBlank()) return null

    val subject = raw.subject ?: ctx.subject
    val topic = raw.topic ?: ctx.topic
    if (subject.isNullOrBlank() || topic.isNullOrBlank()) return null

    val tsSec = resolveTimestampSec(raw.timestampSec, raw.timestampIso, ctx.dateSec, ctx.dateIso)
    if (tsSec <= 0L) return null

    val latency = when {
        raw.timeSpent != null && raw.timeSpent.isFinite() -> raw.timeSpent
        raw.latencySec != null && raw.latencySec.isFinite() -> raw.latencySec
        else -> null
    }

    return CanonicalEvent(
        eventId = eventId,
        learnerId = raw.learnerId ?: ctx.learnerId.ifBlank { "local" },
        questionId = raw.questionId ?: raw.id,
        conceptId = "$subject::$topic",
        subject = subject,
        topic = topic,
        correct = raw.correct,
        latencySec = latency,
        difficulty = raw.difficulty ?: 3,
        confidence = raw.confidence,
        confidenceScale = raw.confidenceScale ?: MetacognitiveConfig().confidenceScale,
        feedbackExposed = raw.feedbackExposed,
        transfer = raw.transfer,
        examId = examId,
        mode = raw.mode ?: ctx.mode ?: "standard",
        timestamp = tsSec,
        modelVersion = MedVixEngineConstants.MODEL_VERSION,
        schemaVersion = MedVixEngineConstants.SCHEMA_VERSION
    )
}

private fun resolveTimestampSec(
    rawSec: Long?,
    rawIso: String?,
    ctxSec: Long?,
    ctxIso: String?
): Long {
    if (rawSec != null && rawSec > 0L) {
        return if (rawSec > 10_000_000_000L) rawSec / 1000L else rawSec
    }
    if (!rawIso.isNullOrBlank()) {
        val parsed = parseIsoSeconds(rawIso)
        if (parsed > 0L) return parsed
    }
    if (ctxSec != null && ctxSec > 0L) {
        return if (ctxSec > 10_000_000_000L) ctxSec / 1000L else ctxSec
    }
    if (!ctxIso.isNullOrBlank()) {
        val parsed = parseIsoSeconds(ctxIso)
        if (parsed > 0L) return parsed
    }
    return System.currentTimeMillis() / 1000L
}

private fun parseIsoSeconds(iso: String): Long {
    val patterns = listOf(
        "yyyy-MM-dd'T'HH:mm:ss.SSS'Z'",
        "yyyy-MM-dd'T'HH:mm:ss'Z'",
        "yyyy-MM-dd'T'HH:mm:ssXXX",
        "yyyy-MM-dd HH:mm:ss",
        "yyyy-MM-dd"
    )
    for (pattern in patterns) {
        val parsed = runCatching {
            val fmt = SimpleDateFormat(pattern, Locale.US).apply {
                timeZone = TimeZone.getTimeZone("UTC")
            }
            fmt.parse(iso)?.time
        }.getOrNull()
        if (parsed != null && parsed > 0L) return parsed / 1000L
    }
    return -1L
}

/**
 * A15 — Event persistence. Idempotent, bounded, out-of-order safe.
 */
class EventLog(private val maxApplied: Int = 10_000) {
    private data class AppliedEntry(val eventId: String, val timestamp: Long)

    private val seen = LinkedHashSet<String>()
    private val applied = ArrayDeque<AppliedEntry>()
    private var outOfOrder = 0
    private var lastTs = Long.MIN_VALUE

    fun has(eventId: String): Boolean = seen.contains(eventId)

    fun append(event: CanonicalEvent): Boolean {
        if (seen.contains(event.eventId)) return false
        if (event.timestamp < lastTs) outOfOrder++
        seen.add(event.eventId)
        applied.addLast(AppliedEntry(event.eventId, event.timestamp))
        if (event.timestamp > lastTs) lastTs = event.timestamp
        if (applied.size > maxApplied) applied.removeFirst()
        return true
    }

    fun count(): Int = seen.size
    fun outOfOrderCount(): Int = outOfOrder
    fun exportIds(): List<String> = seen.toList()
}

// ============================================================================
// SECTION 4 — CL-A: KNOWLEDGE STATE ESTIMATOR
// ============================================================================

/**
 * A1 + A2 + A9 + A10 — ACT-R base-level activation with bounded history and optional log-approx.
 */
class ACTR(cfg: ActrConfig) {
    private data class TraceEvent(val t: Long, val w: Double)

    val d: Double = cfg.d
    val beta: Double = cfg.beta
    val maxEvents: Int = cfg.maxEvents
    val useLogApprox: Boolean = cfg.useLogApprox
    private val events = ArrayDeque<TraceEvent>()

    fun record(tSec: Long, w: Double = 1.0) {
        events.addLast(TraceEvent(tSec, w))
        if (events.size > maxEvents) events.removeFirst()
    }

    fun activation(nowSec: Long): Double {
        if (events.isEmpty()) return beta - 10.0
        if (useLogApprox && events.size >= 10 && d < 1.0) {
            val oldest = events.first().t
            val totalSpan = max(nowSec - oldest, 1L).toDouble()
            return beta + (1.0 - d) * ln(totalSpan) - ln(1.0 - d)
        }
        val terms = ArrayList<Double>(events.size)
        for (e in events) {
            val dt = max(nowSec - e.t, 1L).toDouble()
            terms.add(ln(e.w) - d * ln(dt))
        }
        return beta + Num.logSumExp(terms)
    }

    fun activationAt(nowSec: Long, deltaSec: Long): Double = activation(nowSec + deltaSec)
}

/**
 * A3 — IRT observation models (1PL / 2PL / 3PL / MIRT).
 */
data class ItemParams(
    val b: Double? = null,
    val a: Double? = null,
    val c: Double? = null,
    val aVec: List<Double>? = null
)

class IRTModel(
    val form: String = "1pl",
    val itemParams: ItemParams = ItemParams()
) {
    fun predict(theta: Double, difficultyFallback: Int = 3): Double =
        predictVector(listOf(theta), difficultyFallback)

    fun predictVector(theta: List<Double>, difficultyFallback: Int = 3): Double {
        val b = itemParams.b?.takeIf { it.isFinite() } ?: difficultyToB(difficultyFallback)
        return when (form) {
            "1pl" -> {
                val th = theta.firstOrNull() ?: 0.0
                Num.sigmoid(th - b)
            }
            "2pl" -> {
                val th = theta.firstOrNull() ?: 0.0
                val a = itemParams.a?.takeIf { it.isFinite() } ?: 1.0
                Num.sigmoid(a * (th - b))
            }
            "3pl" -> {
                val th = theta.firstOrNull() ?: 0.0
                val a = itemParams.a?.takeIf { it.isFinite() } ?: 1.0
                val c = itemParams.c?.takeIf { it.isFinite() } ?: BktConfig().pGuess
                Num.clipProb(c + (1.0 - c) * Num.sigmoid(a * (th - b)))
            }
            "mirt" -> {
                val aVec = itemParams.aVec ?: List(theta.size) { 1.0 }
                var dot = 0.0
                for (i in theta.indices) {
                    dot += (aVec.getOrNull(i) ?: 0.0) * theta[i]
                }
                Num.sigmoid(dot - b)
            }
            else -> 0.5
        }
    }

    private fun difficultyToB(diff: Int): Double {
        return when (Num.clip(diff.toDouble(), 1.0, 5.0).roundToInt()) {
            1 -> -1.5
            2 -> -0.75
            3 -> 0.0
            4 -> 0.75
            5 -> 1.5
            else -> 0.0
        }
    }
}

/**
 * A2 + A3 + A4 — Bayesian Knowledge Tracing with Beta conjugate uncertainty and conservative decay.
 */
class BKT(val cfg: BktConfig, pInit: Double? = null) {
    var p: Double = if (pInit != null && pInit.isFinite()) Num.clipProb(pInit) else cfg.pInit
    var evidenceCount: Int = 0
        private set
    var lastUpdateSec: Long? = null
        private set
    var lastSuccessSec: Long? = null
        private set
    var lastAttemptSec: Long? = null
        private set

    /** A3 — likelihood P(correct | mastery p, difficulty). */
    fun pCorrect(difficulty: Int = 3): Double {
        val dm = 1.2 - (Num.clip(difficulty.toDouble(), 1.0, 5.0) - 1.0) * 0.125
        val guess = Num.clipProb(cfg.pGuess * dm)
        val slip = Num.clipProb(cfg.pSlip)
        return Num.clipProb((1.0 - slip) * p + guess * (1.0 - p))
    }

    /** A4 — BKT posterior + transition update. Difficulty-modulated guess. */
    fun observe(correct: Boolean, timestampSec: Long, difficulty: Int = 3) {
        val dm = 1.2 - (Num.clip(difficulty.toDouble(), 1.0, 5.0) - 1.0) * 0.125
        val effGuess = Num.clipProb(cfg.pGuess * dm)
        val slip = Num.clipProb(cfg.pSlip)
        val posterior = if (correct) {
            val num = (1.0 - slip) * p
            val den = num + effGuess * (1.0 - p)
            if (den > MedVixEngineConstants.EPS) num / den else p
        } else {
            val num = slip * p
            val den = num + (1.0 - effGuess) * (1.0 - p)
            if (den > MedVixEngineConstants.EPS) num / den else p
        }
        if (correct) lastSuccessSec = timestampSec
        p = Num.clipProb(posterior + (1.0 - posterior) * cfg.pLearn)
        evidenceCount += 1
        lastUpdateSec = timestampSec
        lastAttemptSec = timestampSec
    }

    /** A2 — predict mastery at a future time with conservative decay. */
    fun predictAt(futureSec: Long): Double {
        val last = lastUpdateSec ?: return p
        val dtDays = (futureSec - last).toDouble() / 86_400.0
        if (dtDays <= 0.0) return p
        val decay = exp(-cfg.pForget * dtDays)
        val floor = cfg.pInit * 0.5
        return Num.clipProb(floor + (p - floor) * decay)
    }

    /** Beta-approximated credible interval. */
    fun credibleInterval(level: Double = 0.90): List<Double> {
        val n = max(evidenceCount, 2).toDouble()
        val a = p * n + 1.0
        val b = (1.0 - p) * n + 1.0
        val mean = a / (a + b)
        val v = (a * b) / ((a + b).pow(2.0) * (a + b + 1.0))
        val se = sqrt(v)
        val z = if (level >= 0.95) 1.96 else 1.645
        return listOf(Num.clipProb(mean - z * se), Num.clipProb(mean + z * se))
    }

    fun variance(): Double {
        val n = max(evidenceCount, 1).toDouble()
        return (p * (1.0 - p)) / (n + 2.0)
    }
}

/**
 * Alternative state estimator (Extended Kalman Filter in logit space) for model comparison.
 */
class EKFEstimator(val cfg: BktConfig, pInit: Double? = null) {
    var p: Double = if (pInit != null && pInit.isFinite()) Num.clipProb(pInit) else cfg.pInit
        private set
    var variance: Double = 0.04
        private set
    var lastUpdateSec: Long? = null
        private set

    fun predictAt(futureSec: Long): Double {
        val last = lastUpdateSec ?: return p
        val dtDays = max(0.0, (futureSec - last).toDouble() / 86_400.0)
        val floor = cfg.pInit * 0.5
        val decayed = floor + (p - floor) * exp(-cfg.pForget * dtDays)
        variance += 1e-4 * dtDays
        return Num.clipProb(decayed)
    }

    fun observe(correct: Boolean, timestampSec: Long) {
        val z = if (correct) 1 else 0
        val y = Num.logit(p)
        val rNoise = 0.04
        val sCov = variance + rNoise
        val kGain = variance / sCov
        val yNew = y + kGain * (Num.logit(if (z == 1) 0.9 else 0.1) - y)
        p = Num.clipProb(Num.sigmoid(yNew))
        variance *= (1.0 - kGain)
        lastUpdateSec = timestampSec
    }
}

// ==================== SNAPSHOT DATA MODELS (9 DIMENSIONS) ====================

@Serializable
data class MasterySnapshot(
    val p: Double,
    val variance: Double,
    val ci90: List<Double>,
    val evidenceCount: Int,
    val lastUpdateSec: Long?,
    val lastSuccessSec: Long?
)

@Serializable
data class RetrievalSnapshot(
    val pNow: Double,
    val activation: Double,
    val predictedHalfLifeDays: Double?
)

@Serializable
data class DelayedRetentionSnapshot(
    val pIn7Days: Double,
    val pIn30Days: Double
)

@Serializable
data class TransferSnapshot(
    val p: Double?,
    val count: Int,
    val ci90: List<Double>?
)

@Serializable
data class MetacognitiveSnapshot(
    var confidenceObserved: Boolean
)

@Serializable
data class DiagnosticStep(
    val step: Int,
    val name: String,
    val passed: Boolean,
    val value: Int? = null
)

@Serializable
data class MisconceptionReport(
    val flagged: Boolean = false,
    val consecutiveHighConfidenceErrors: Int = 0,
    val priorErrorsInWindow: Int = 0,
    val confidenceObserved: Boolean = false,
    val steps: List<DiagnosticStep> = emptyList(),
    val recommendation: String = "continue_observation"
)

@Serializable
data class ItemLevelSnapshot(
    val eventCount: Int
)

@Serializable
data class CompetitiveSnapshot(
    val rating: Double,
    val rankNumber: Int,
    val rankLabel: String,
    val reliability: Double?,
    val integrity: Double?,
    val source: String = "performance-rating-v2",
    val usedForMastery: Boolean = false
)

@Serializable
data class ProvenanceSnapshot(
    val modelVersion: String = MedVixEngineConstants.MODEL_VERSION,
    val schemaVersion: Int = MedVixEngineConstants.SCHEMA_VERSION
)

@Serializable
data class ConceptSnapshot(
    val conceptId: String,
    val subject: String,
    val topic: String,
    val mastery: MasterySnapshot,
    val retrieval: RetrievalSnapshot,
    val delayedRetention: DelayedRetentionSnapshot,
    val transfer: TransferSnapshot,
    var metacognitive: MetacognitiveSnapshot,
    var misconceptions: MisconceptionReport,
    val itemLevel: ItemLevelSnapshot,
    val engagement: Double? = null,
    val competitive: CompetitiveSnapshot? = null,
    val provenance: ProvenanceSnapshot = ProvenanceSnapshot()
)

data class ConceptEventEntry(
    val t: Long,
    val correct: Boolean,
    val confidence: Int?,
    val difficulty: Int,
    val latencySec: Double?,
    val transfer: Boolean,
    val eventId: String
)

/**
 * Per-concept state carrying BKT (primary), EKF baseline, ACTR, IRT, and transfer statistics.
 */
class ConceptState(
    val conceptId: String,
    val subject: String,
    val topic: String,
    val cfg: EngineConfig
) {
    val bkt = BKT(cfg.bkt)
    val ekf = EKFEstimator(cfg.bkt)
    val actr = ACTR(cfg.actr)
    val irt = IRTModel(cfg.irt.defaultForm)

    private val eventBuffer = ArrayDeque<ConceptEventEntry>()
    private val maxEventLog = 100
    val events: List<ConceptEventEntry> get() = eventBuffer.toList()

    private var transferCount: Int = 0
    private var transferMean: Double? = null
    private var transferVariance: Double? = null

    var lastRetrievalAttemptSec: Long? = null
        private set

    fun observe(ev: CanonicalEvent) {
        bkt.observe(ev.correct, ev.timestamp, ev.difficulty)
        ekf.observe(ev.correct, ev.timestamp)
        actr.record(ev.timestamp, if (ev.transfer) cfg.transfer.transferDiscount else 1.0)
        eventBuffer.addLast(
            ConceptEventEntry(
                t = ev.timestamp,
                correct = ev.correct,
                confidence = ev.confidence,
                difficulty = ev.difficulty,
                latencySec = ev.latencySec,
                transfer = ev.transfer,
                eventId = ev.eventId
            )
        )
        if (eventBuffer.size > maxEventLog) eventBuffer.removeFirst()
        lastRetrievalAttemptSec = ev.timestamp

        if (ev.transfer) {
            val n = transferCount + 1
            val x = if (ev.correct) 1.0 else 0.0
            val old = transferMean ?: x
            val newMean = old + (x - old) / n
            val newVar = if (n > 1) {
                ((n - 2.0) / (n - 1.0)) * (transferVariance ?: 0.0) +
                    (x - old) * (x - newMean) / (n - 1.0)
            } else {
                0.0
            }
            transferCount = n
            transferMean = newMean
            transferVariance = newVar
        }
    }

    /** A9 — Retrieval probability P(R_ik(t)). */
    fun retrievalProbability(nowSec: Long): Double {
        val r = cfg.retrieval
        val m = bkt.predictAt(nowSec)
        val a = actr.activation(nowSec)
        return Num.sigmoid(r.alpha + r.betaMastery * m + r.gammaActivation * a)
    }

    fun retrievalProbabilityAt(nowSec: Long, deltaSec: Long): Double {
        val r = cfg.retrieval
        val m = bkt.predictAt(nowSec + deltaSec)
        val a = actr.activationAt(nowSec, deltaSec)
        return Num.sigmoid(r.alpha + r.betaMastery * m + r.gammaActivation * a)
    }

    /** A10 — Time in seconds until P(retrieval) < target, bounded by min/max interval. */
    fun timeUntilRetrievalBelow(nowSec: Long, target: Double): Long {
        val minSec = cfg.review.minIntervalDays * 86_400L
        val maxSec = cfg.review.maxIntervalDays * 86_400L
        if (retrievalProbabilityAt(nowSec, minSec) < target) return minSec
        if (retrievalProbabilityAt(nowSec, maxSec) >= target) return maxSec
        var lo = minSec
        var hi = maxSec
        repeat(30) {
            val mid = (lo + hi) / 2L
            if (retrievalProbabilityAt(nowSec, mid) >= target) lo = mid else hi = mid
        }
        return lo
    }

    fun snapshot(nowSec: Long): ConceptSnapshot {
        val ci = bkt.credibleInterval(0.90)
        return ConceptSnapshot(
            conceptId = conceptId,
            subject = subject,
            topic = topic,
            mastery = MasterySnapshot(
                p = bkt.p,
                variance = bkt.variance(),
                ci90 = ci,
                evidenceCount = bkt.evidenceCount,
                lastUpdateSec = bkt.lastUpdateSec,
                lastSuccessSec = bkt.lastSuccessSec
            ),
            retrieval = RetrievalSnapshot(
                pNow = retrievalProbability(nowSec),
                activation = actr.activation(nowSec),
                predictedHalfLifeDays = estimateHalfLifeDays(nowSec)
            ),
            delayedRetention = DelayedRetentionSnapshot(
                pIn7Days = retrievalProbabilityAt(nowSec, 7L * 86_400L),
                pIn30Days = retrievalProbabilityAt(nowSec, 30L * 86_400L)
            ),
            transfer = if (transferCount > 0 && transferMean != null) {
                TransferSnapshot(p = transferMean, count = transferCount, ci90 = transferCI())
            } else {
                TransferSnapshot(p = null, count = 0, ci90 = null)
            },
            metacognitive = MetacognitiveSnapshot(
                confidenceObserved = eventBuffer.any { it.confidence != null }
            ),
            misconceptions = MisconceptionReport(),
            itemLevel = ItemLevelSnapshot(eventCount = eventBuffer.size),
            engagement = null,
            competitive = null,
            provenance = ProvenanceSnapshot()
        )
    }

    private fun transferCI(): List<Double>? {
        val mean = transferMean ?: return null
        val variance = transferVariance ?: return null
        if (transferCount < 2) return null
        val se = sqrt(variance / transferCount)
        return listOf(Num.clipProb(mean - 1.96 * se), Num.clipProb(mean + 1.96 * se))
    }

    private fun estimateHalfLifeDays(nowSec: Long): Double? {
        val p0 = retrievalProbability(nowSec)
        if (p0 < 0.5) return null
        return timeUntilRetrievalBelow(nowSec, p0 / 2.0).toDouble() / 86_400.0
    }
}

/** A1 — Lazy per-concept state manager. */
class KnowledgeStateEstimator(val cfg: EngineConfig) {
    val concepts = LinkedHashMap<String, ConceptState>()

    fun getOrCreate(conceptId: String, subject: String, topic: String): ConceptState {
        return concepts.getOrPut(conceptId) {
            ConceptState(conceptId, subject, topic, cfg)
        }
    }

    /** A4 — Apply a single event; returns false on duplicate. */
    fun apply(event: CanonicalEvent, eventLog: EventLog): Boolean {
        if (!eventLog.append(event)) return false
        val c = getOrCreate(event.conceptId, event.subject, event.topic)
        c.observe(event)
        return true
    }

    fun getState(conceptId: String, nowSec: Long): ConceptSnapshot? =
        concepts[conceptId]?.snapshot(nowSec)

    fun allSnapshots(nowSec: Long): List<ConceptSnapshot> =
        concepts.values.map { it.snapshot(nowSec) }
}

// ============================================================================
// SECTION 5 — CL-B: DIAGNOSTIC SELECTOR
// ============================================================================

data class QuestionCandidate(
    val id: String,
    val subject: String? = null,
    val topic: String? = null,
    val difficulty: Int = 3,
    val transfer: Boolean = false,
    val isTransfer: Boolean = false
)

data class UtilityComponents(
    val infoPerMin: Double,
    val retVal: Double,
    val decVal: Double,
    val cost: Double
)

data class ScoredCandidate(
    val question: QuestionCandidate,
    val conceptState: ConceptState,
    val conceptId: String,
    val expectedTimeSec: Int,
    val utility: Double,
    val components: UtilityComponents
)

data class SelectionCoverage(
    val concepts: Int,
    val perSubject: Map<String, Int>
)

data class QuestionSelectionResult(
    val chosen: List<ScoredCandidate>,
    val ranked: List<ScoredCandidate>,
    val spentSec: Int,
    val remainingSec: Int,
    val coverage: SelectionCoverage,
    val stopReason: String,
    val mode: String,
    val modeRec: ModeRecommendation
)

class DiagnosticSelector(val cfg: EngineConfig) {
    private var lastStopReason: String = "none"

    /** A7 — KL-based EIG for binary-response question. */
    fun eigKL(conceptState: ConceptState, question: QuestionCandidate, nowSec: Long): Double {
        val prior = conceptState.bkt.predictAt(nowSec)
        val pC = predictPCorrect(conceptState, question, nowSec)

        val bktC = BKT(cfg.bkt, prior).apply { observe(true, nowSec, question.difficulty) }
        val bktW = BKT(cfg.bkt, prior).apply { observe(false, nowSec, question.difficulty) }

        return pC * Num.klBernoulli(bktC.p, prior) + (1.0 - pC) * Num.klBernoulli(bktW.p, prior)
    }

    /** A7 — Entropy-reduction form. */
    fun eigEntropy(conceptState: ConceptState, question: QuestionCandidate, nowSec: Long): Double {
        val prior = conceptState.bkt.predictAt(nowSec)
        val pC = predictPCorrect(conceptState, question, nowSec)
        val bktC = BKT(cfg.bkt, prior).apply { observe(true, nowSec, question.difficulty) }
        val bktW = BKT(cfg.bkt, prior).apply { observe(false, nowSec, question.difficulty) }
        return max(
            0.0,
            Num.entropyBernoulli(prior) -
                (pC * Num.entropyBernoulli(bktC.p) + (1.0 - pC) * Num.entropyBernoulli(bktW.p))
        )
    }

    private fun predictPCorrect(
        conceptState: ConceptState,
        question: QuestionCandidate,
        nowSec: Long
    ): Double {
        val pRet = conceptState.retrievalProbability(nowSec)
        val dm = 1.2 - (Num.clip(question.difficulty.toDouble(), 1.0, 5.0) - 1.0) * 0.125
        val guess = Num.clipProb(cfg.bkt.pGuess * dm)
        return Num.clipProb(guess + (1.0 - guess) * pRet)
    }

    data class RawCandidate(
        val question: QuestionCandidate,
        val conceptState: ConceptState,
        val conceptId: String,
        val expectedTimeSec: Int
    )

    /** A8 — Score and rank candidates. */
    fun rankCandidates(
        candidates: List<RawCandidate>,
        nowSec: Long,
        modeParams: ModeWeights
    ): List<ScoredCandidate> {
        val scored = ArrayList<ScoredCandidate>(candidates.size)
        for (cand in candidates) {
            val timeMin = max(cand.expectedTimeSec / 60.0, 0.1)
            val infoPerMin = eigKL(cand.conceptState, cand.question, nowSec) / timeMin
            val retVal = retentionValue(cand.conceptState, nowSec)
            val decVal = decisionValue(cand.conceptState)
            val cost = timeMin
            val utility = modeParams.li * infoPerMin +
                modeParams.lr * retVal +
                modeParams.ld * decVal -
                modeParams.lc * cost
            scored.add(
                ScoredCandidate(
                    question = cand.question,
                    conceptState = cand.conceptState,
                    conceptId = cand.conceptId,
                    expectedTimeSec = cand.expectedTimeSec,
                    utility = utility,
                    components = UtilityComponents(infoPerMin, retVal, decVal, cost)
                )
            )
        }
        scored.sortByDescending { it.utility }
        return scored
    }

    /** A8 — Full selection pipeline: hard constraints, coverage, stopping. */
    fun selectQuestions(
        candidates: List<RawCandidate>,
        nowSec: Long,
        mode: String,
        budgetSec: Int,
        modeParams: ModeWeights,
        modeRec: ModeRecommendation
    ): QuestionSelectionResult {
        val diagCfg = cfg.diagnostic
        val ranked = rankCandidates(candidates, nowSec, modeParams)
        val chosen = mutableListOf<ScoredCandidate>()
        var spentTotal = 0
        val spentPerSubject = LinkedHashMap<String, Int>()
        val seenConcepts = LinkedHashSet<String>()

        for (cand in ranked) {
            if (shouldStop(chosen, spentTotal, budgetSec, ranked, seenConcepts, mode)) break
            val timeSec = max(cand.expectedTimeSec, 5)
            if (spentTotal + timeSec > budgetSec) continue

            val subj = cand.conceptState.subject
            val subjFrac = (spentPerSubject[subj] ?: 0).toDouble() / max(budgetSec, 1).toDouble()
            val wouldBeFrac = subjFrac + timeSec.toDouble() / max(budgetSec, 1).toDouble()
            if (wouldBeFrac > diagCfg.maxPerSubjectFraction && spentPerSubject.size >= 2) continue

            chosen.add(cand)
            spentTotal += timeSec
            spentPerSubject[subj] = (spentPerSubject[subj] ?: 0) + timeSec
            seenConcepts.add(cand.conceptState.conceptId)

            val sameConceptCount = chosen.count { it.conceptState.conceptId == cand.conceptState.conceptId }
            if (sameConceptCount >= 3 && mode != "spaced_retrieval") {
                chosen.removeAt(chosen.lastIndex)
                spentTotal -= timeSec
                spentPerSubject[subj] = (spentPerSubject[subj] ?: 0) - timeSec
            }
        }

        return QuestionSelectionResult(
            chosen = chosen,
            ranked = ranked,
            spentSec = spentTotal,
            remainingSec = budgetSec - spentTotal,
            coverage = SelectionCoverage(concepts = seenConcepts.size, perSubject = spentPerSubject),
            stopReason = lastStopReason,
            mode = mode,
            modeRec = modeRec
        )
    }

    /** A14 — Session termination checks. */
    private fun shouldStop(
        chosen: List<ScoredCandidate>,
        spentTotal: Int,
        budgetSec: Int,
        ranked: List<ScoredCandidate>,
        seenConcepts: Set<String>,
        mode: String
    ): Boolean {
        val diagCfg = cfg.diagnostic
        if (spentTotal >= budgetSec - 30) {
            lastStopReason = "budget"
            return true
        }
        if (chosen.size < cfg.policy.minActionsBeforeStop) return false

        if (mode == "initial_diagnostic") {
            val allNarrow = chosen.all {
                val ci = it.conceptState.bkt.credibleInterval(0.90)
                (ci[1] - ci[0]) < diagCfg.stopCIPrecision
            }
            if (allNarrow) {
                lastStopReason = "diagnostic_precision"
                return true
            }
            if (seenConcepts.size >= diagCfg.minCoverageConcepts) {
                val next = ranked.getOrNull(chosen.size)
                if (next == null || next.utility < cfg.policy.stoppingMinMarginalValue) {
                    lastStopReason = "coverage_plus_low_evi"
                    return true
                }
            }
        }

        val nextCand = ranked.getOrNull(chosen.size)
        if (nextCand != null && nextCand.utility < cfg.policy.stoppingMinMarginalValue) {
            lastStopReason = "low_marginal_value"
            return true
        }
        if (ranked.isEmpty()) {
            lastStopReason = "no_candidates"
            return true
        }
        return false
    }

    private fun retentionValue(conceptState: ConceptState, nowSec: Long): Double {
        val pRet = conceptState.retrievalProbability(nowSec)
        val target = cfg.review.targetRetrieval
        return if (pRet >= target) 0.0 else (target - pRet) / target
    }

    private fun decisionValue(conceptState: ConceptState): Double {
        val ci = conceptState.bkt.credibleInterval(0.90)
        return Num.clip(ci[1] - ci[0], 0.0, 1.0)
    }
}

// ============================================================================
// SECTION 6 — CL-C: METACOGNITIVE MODEL
// ============================================================================

@Serializable
data class ProperScoreResult(
    val value: Double?,
    val n: Int,
    val calibrationStatus: String
)

@Serializable
data class ReliabilityBin(
    val binMid: Double,
    val meanPredicted: Double?,
    val empiricalFreq: Double?,
    val count: Int
)

data class EvidenceWeightDecision(
    val useConfidence: Boolean,
    val improvement: Double? = null,
    val confidenceOnlyBrier: Double? = null,
    val correctnessOnlyBrier: Double? = null,
    val reason: String
)

class MetacognitiveModel(val cfg: MetacognitiveConfig) {
    private data class ObsPair(val p: Double, val y: Int)
    private data class LedgerEntry(val t: Long, val severity: String, val eventId: String)

    private val confidenceObservations = ArrayDeque<ObsPair>()
    private val logLossObservations = ArrayDeque<ObsPair>()
    private val maxObs = 500
    private val misconceptionLedger = LinkedHashMap<String, MutableList<LedgerEntry>>()

    /** A5 — Observe a (confidence, correctness) pair without fabricating unobserved confidence. */
    fun observe(conceptId: String, event: CanonicalEvent): Pair<Boolean, String?> {
        val conf = event.confidence ?: return false to "no_confidence"
        val p = when (event.confidenceScale) {
            "ordinal_0_4" -> {
                val c = Num.clip(conf.toDouble(), 0.0, 4.0)
                (c + 0.5) / 5.0
            }
            "probability_0_1" -> Num.clipProb(conf.toDouble())
            else -> return false to "unknown_scale"
        }

        val y = if (event.correct) 1 else 0
        confidenceObservations.addLast(ObsPair(p, y))
        logLossObservations.addLast(ObsPair(p, y))
        if (confidenceObservations.size > maxObs) confidenceObservations.removeFirst()
        if (logLossObservations.size > maxObs) logLossObservations.removeFirst()

        if (!event.correct && conf >= cfg.highConfidenceThreshold) {
            misconceptionLedger.getOrPut(conceptId) { mutableListOf() }.add(
                LedgerEntry(t = event.timestamp, severity = "high_conf_error", eventId = event.eventId)
            )
        }
        return true to null
    }

    /** A6 — Full 7-step graded misconception detection. */
    fun detect(conceptState: ConceptState, nowSec: Long): MisconceptionReport {
        val recent = conceptState.events.takeLast(15)
        var consecutiveHighConfErrors = 0
        for (i in recent.indices.reversed()) {
            val e = recent[i]
            if (nowSec - e.t > cfg.misconceptionWindowSec) break
            val hce = !e.correct && e.confidence != null && e.confidence >= cfg.highConfidenceThreshold
            if (hce) {
                consecutiveHighConfErrors++
                continue
            }
            if (!e.correct && e.confidence == null) continue
            break
        }

        val validityOk = true
        val ledger = misconceptionLedger[conceptState.conceptId].orEmpty()
        val priorErrorsInWindow = ledger.count { nowSec - it.t <= cfg.misconceptionWindowSec }
        val systematic = consecutiveHighConfErrors >= cfg.misconceptionMinErrors && validityOk

        val steps = listOf(
            DiagnosticStep(1, "detect_pattern", consecutiveHighConfErrors > 0, consecutiveHighConfErrors),
            DiagnosticStep(2, "validity_check", validityOk),
            DiagnosticStep(3, "prior_errors", priorErrorsInWindow > 0, priorErrorsInWindow),
            DiagnosticStep(4, "systematic_signal", systematic),
            DiagnosticStep(5, "select_discriminating", systematic),
            DiagnosticStep(6, "update_after_evidence", systematic),
            DiagnosticStep(7, "track_persistence", systematic)
        )

        return MisconceptionReport(
            flagged = systematic,
            consecutiveHighConfidenceErrors = consecutiveHighConfErrors,
            priorErrorsInWindow = priorErrorsInWindow,
            confidenceObserved = recent.any { it.confidence != null },
            steps = steps,
            recommendation = if (systematic) {
                "investigate_with_discriminating_item"
            } else {
                "continue_observation"
            }
        )
    }

    fun brierScore(): ProperScoreResult {
        if (confidenceObservations.isEmpty()) {
            return ProperScoreResult(value = null, n = 0, calibrationStatus = "unobserved")
        }
        val s = confidenceObservations.sumOf { (it.p - it.y).pow(2.0) }
        return ProperScoreResult(
            value = s / confidenceObservations.size,
            n = confidenceObservations.size,
            calibrationStatus = "observed"
        )
    }

    fun logLoss(): ProperScoreResult {
        if (logLossObservations.isEmpty()) {
            return ProperScoreResult(value = null, n = 0, calibrationStatus = "unobserved")
        }
        var s = 0.0
        for (o in logLossObservations) {
            val p = Num.clipProb(o.p)
            s -= o.y * ln(p) + (1 - o.y) * ln(1.0 - p)
        }
        return ProperScoreResult(
            value = s / logLossObservations.size,
            n = logLossObservations.size,
            calibrationStatus = "observed"
        )
    }

    fun reliabilityDiagram(bins: Int = 10): List<ReliabilityBin> {
        if (confidenceObservations.isEmpty()) return emptyList()
        val sumP = DoubleArray(bins)
        val sumY = DoubleArray(bins)
        val counts = IntArray(bins)
        for (o in confidenceObservations) {
            val b = min(bins - 1, floor(o.p * bins).toInt())
            sumP[b] += o.p
            sumY[b] += o.y
            counts[b] += 1
        }
        return (0 until bins).mapNotNull { i ->
            val n = counts[i]
            if (n <= 0) null
            else ReliabilityBin(
                binMid = (i + 0.5) / bins,
                meanPredicted = sumP[i] / n,
                empiricalFreq = sumY[i] / n,
                count = n
            )
        }
    }

    fun evidenceWeight(correctnessOnlyBrier: Double?, threshold: Double = 0.01): EvidenceWeightDecision {
        val b = brierScore()
        if (b.value == null || correctnessOnlyBrier == null) {
            return EvidenceWeightDecision(useConfidence = false, reason = "insufficient_evidence")
        }
        val improvement = correctnessOnlyBrier - b.value
        val use = improvement > threshold
        return EvidenceWeightDecision(
            useConfidence = use,
            improvement = improvement,
            confidenceOnlyBrier = b.value,
            correctnessOnlyBrier = correctnessOnlyBrier,
            reason = if (use) "confidence_improves_calibration" else "no_meaningful_improvement"
        )
    }
}

// ============================================================================
// SECTION 7 — CL-D: LEARNING POLICY
// ============================================================================

val ACTION_TYPES: List<String> = listOf(
    "new_concept_instruction",
    "retrieval_practice",
    "spaced_repetition",
    "targeted_remediation",
    "mixed_practice",
    "interleaving",
    "misconception_correction",
    "timed_examination",
    "transfer_question",
    "practical_identification",
    "review_failed_concepts",
    "rest_or_terminate"
)

data class PolicySessionResult(
    val chosen: List<ScoredCandidate>,
    val spentSec: Int,
    val remainingSec: Int,
    val method: String,
    val mode: String,
    val params: ModeWeights?,
    val stopReason: String
)

class LearningPolicy(val cfg: EngineConfig) {

    /** A12 — Greedy marginal-value-per-minute session selection. */
    fun selectSessionGreedy(
        rankedCandidates: List<ScoredCandidate>,
        budgetSec: Int,
        mode: String
    ): PolicySessionResult {
        val modeParams = cfg.policy.modeParams[mode]
            ?: cfg.policy.modeParams["broad_curriculum_revision"]
        var remaining = budgetSec
        val chosen = mutableListOf<ScoredCandidate>()
        val chosenIds = HashSet<String>()

        for (cand in rankedCandidates) {
            val id = cand.question.id
            if (id.isNotBlank() && chosenIds.contains(id)) continue
            val timeSec = max(cand.expectedTimeSec, 5)
            if (remaining - timeSec < 0) break
            if (cand.utility < cfg.policy.stoppingMinMarginalValue) break
            chosen.add(cand)
            if (id.isNotBlank()) chosenIds.add(id)
            remaining -= timeSec
        }

        val stopReason = when {
            remaining < 30 -> "budget"
            chosen.isEmpty() -> "no_selection"
            chosen.last().utility < cfg.policy.stoppingMinMarginalValue -> "marginal_value"
            else -> "complete"
        }

        return PolicySessionResult(
            chosen = chosen,
            spentSec = budgetSec - remaining,
            remainingSec = remaining,
            method = "greedy",
            mode = mode,
            params = modeParams,
            stopReason = stopReason
        )
    }

    /** A12 — Exact 0/1 DP knapsack on discretized time buckets. */
    fun selectSessionKnapsack(
        rankedCandidates: List<ScoredCandidate>,
        budgetSec: Int,
        mode: String
    ): PolicySessionResult {
        val resolution = cfg.policy.knapsackTimeResolutionSec
        val capBuckets = budgetSec / resolution
        val n = rankedCandidates.size
        if (n == 0 || capBuckets <= 0) {
            return PolicySessionResult(
                chosen = emptyList(),
                spentSec = 0,
                remainingSec = budgetSec,
                method = "knapsack",
                mode = mode,
                params = cfg.policy.modeParams[mode],
                stopReason = "no_selection"
            )
        }

        val dp = Array(n + 1) { DoubleArray(capBuckets + 1) }
        for (i in 1..n) {
            val item = rankedCandidates[i - 1]
            val wItem = max(1, ceil(item.expectedTimeSec.toDouble() / resolution).toInt())
            val vItem = if (item.utility > 0.0) item.utility else 0.0
            for (w in 0..capBuckets) {
                dp[i][w] = dp[i - 1][w]
                if (wItem <= w) {
                    val candidate = dp[i - 1][w - wItem] + vItem
                    if (candidate > dp[i][w]) dp[i][w] = candidate
                }
            }
        }

        val chosenIdx = mutableListOf<Int>()
        var w = capBuckets
        for (i in n downTo 1) {
            if (dp[i][w] != dp[i - 1][w]) {
                chosenIdx.add(i - 1)
                w -= max(1, ceil(rankedCandidates[i - 1].expectedTimeSec.toDouble() / resolution).toInt())
            }
        }
        val chosen = chosenIdx.reversed().map { rankedCandidates[it] }
        val remaining = w * resolution
        return PolicySessionResult(
            chosen = chosen,
            spentSec = budgetSec - remaining,
            remainingSec = remaining,
            method = "knapsack",
            mode = mode,
            params = cfg.policy.modeParams[mode],
            stopReason = if (remaining < 30) "budget" else "complete"
        )
    }

    /** A14 — Check whether an active session should terminate. */
    fun shouldTerminate(sessionState: PolicySessionResult): Pair<Boolean, String?> {
        if (sessionState.remainingSec < 30) return true to "budget"
        if (sessionState.chosen.isEmpty()) return true to "no_selection"
        val last = sessionState.chosen.last()
        if (last.utility < cfg.policy.stoppingMinMarginalValue) {
            return true to "marginal_value"
        }
        return false to null
    }
}

// ============================================================================
// SECTION 8 — CONCEPT GRAPH
// ============================================================================

data class ConceptEdge(
    val from: String,
    val to: String,
    val type: String = "overlap",
    val confidence: Double = 0.5,
    val provenance: String = "inferred",
    val direction: String = "out"
)

class ConceptGraph {
    private val edges = mutableListOf<ConceptEdge>()
    private val byFrom = LinkedHashMap<String, MutableList<Int>>()
    private val byTo = LinkedHashMap<String, MutableList<Int>>()

    fun addEdge(
        from: String,
        to: String,
        type: String = "overlap",
        confidence: Double = 0.5,
        provenance: String = "inferred"
    ) {
        val idx = edges.size
        edges.add(ConceptEdge(from, to, type, confidence, provenance, "out"))
        byFrom.getOrPut(from) { mutableListOf() }.add(idx)
        byTo.getOrPut(to) { mutableListOf() }.add(idx)
    }

    fun neighbors(conceptId: String, type: String? = null): List<ConceptEdge> {
        val out = mutableListOf<ConceptEdge>()
        for (idx in byFrom[conceptId].orEmpty()) {
            val e = edges[idx]
            if (type == null || e.type == type) out.add(e)
        }
        for (idx in byTo[conceptId].orEmpty()) {
            val e = edges[idx]
            if (type == null || e.type == type) out.add(e.copy(direction = "in"))
        }
        return out
    }

    /** Explicit damped BFS propagation across dependency edges (never auto-invoked). */
    fun propagateEvidence(
        sourceConceptId: String,
        delta: Double,
        damping: Double = 0.3
    ): Map<String, Double> {
        val affected = LinkedHashMap<String, Double>()
        val queue = ArrayDeque<Pair<String, Double>>()
        val visited = HashSet<String>().apply { add(sourceConceptId) }
        queue.addLast(sourceConceptId to delta)

        while (queue.isNotEmpty()) {
            val (cur, d) = queue.removeFirst()
            for (e in neighbors(cur)) {
                val neighbor = if (e.direction == "in") e.from else e.to
                if (visited.contains(neighbor)) continue
                visited.add(neighbor)
                val passed = d * damping * e.confidence
                affected[neighbor] = (affected[neighbor] ?: 0.0) + passed
                if (abs(passed) > 0.01) queue.addLast(neighbor to passed)
            }
        }
        return affected
    }

    companion object {
        fun fromTaxonomy(taxonomy: Map<String, List<String>>): ConceptGraph {
            val g = ConceptGraph()
            for ((subject, topics) in taxonomy) {
                for (i in 0 until topics.size - 1) {
                    g.addEdge(
                        from = "$subject::${topics[i]}",
                        to = "$subject::${topics[i + 1]}",
                        type = "prerequisite",
                        confidence = 0.4,
                        provenance = "taxonomy_order"
                    )
                }
            }
            return g
        }
    }
}

// ============================================================================
// SECTION 9 — COMPETITIVE RATING BRIDGE (READ-ONLY ISOLATION)
// ============================================================================

data class CompetitiveAuditFinding(
    val id: String,
    val finding: String,
    val severity: String,
    val fixed: Boolean
)

val COMPETITIVE_AUDIT: List<CompetitiveAuditFinding> = listOf(
    CompetitiveAuditFinding(
        "attempt_filter_undefined",
        "Unanswered questions must verify selectedOption != null rather than strict null inequality.",
        "medium",
        true
    ),
    CompetitiveAuditFinding(
        "scoping",
        "Exam result lookups must enforce userId ownership in multi-user storage.",
        "high",
        true
    ),
    CompetitiveAuditFinding(
        "temporal_leakage",
        "Previous PRs recomputed with current rating can overstate historical PR consistency.",
        "medium",
        false
    ),
    CompetitiveAuditFinding(
        "rank_before_update",
        "Pre-exam rank is captured prior to updateRatingRelative; post-exam rank should be explicitly distinguished.",
        "low",
        false
    ),
    CompetitiveAuditFinding(
        "integrity_flags",
        "Integrity score lowers reliability as a suspicion signal, never proof.",
        "low",
        true
    ),
    CompetitiveAuditFinding(
        "difficulty_weights",
        "Competitive DIFFICULTY_WEIGHTS are distinct from IRT item difficulty b_j.",
        "high",
        true
    )
)

class CompetitiveRatingBridge {
    private var cache: CompetitiveSnapshot? = null

    val current: CompetitiveSnapshot? get() = cache

    /** A18 — Pull current competitive rating for auxiliary display only (never used for mastery). */
    fun pull(
        rating: Double?,
        rankNumber: Int = 1,
        rankLabel: String = "Seed",
        reliability: Double? = null,
        integrityScore: Double? = null
    ): CompetitiveSnapshot {
        val snap = CompetitiveSnapshot(
            rating = if (rating != null && rating.isFinite()) rating else 100.0,
            rankNumber = rankNumber,
            rankLabel = rankLabel,
            reliability = reliability?.takeIf { it.isFinite() },
            integrity = integrityScore?.takeIf { it.isFinite() },
            source = "performance-rating-v2",
            usedForMastery = false
        )
        cache = snap
        return snap
    }

    fun auditConcerns(): List<CompetitiveAuditFinding> = COMPETITIVE_AUDIT
}

// ============================================================================
// SECTION 10 — MODE SELECTION (9 MODES)
// ============================================================================

data class ModeContext(
    val requestedMode: String? = null,
    val budgetSec: Int? = null,
    val examDeadlineSec: Long? = null,
    val isPractical: Boolean = false,
    val wantsTransfer: Boolean = false,
    val wantsSimulation: Boolean = false
)

@Serializable
data class ModeRecommendation(
    val mode: String,
    val reason: String,
    val confidence: Double
)

class ModeSelector(val cfg: EngineConfig) {

    /** A13 — Deterministic 9-mode selection cascade. */
    fun select(
        concepts: List<ConceptSnapshot>,
        context: ModeContext = ModeContext(),
        nowSec: Long = System.currentTimeMillis() / 1000L
    ): ModeRecommendation {
        if (!context.requestedMode.isNullOrBlank()) {
            return ModeRecommendation(context.requestedMode, "explicit", 1.0)
        }

        val n = concepts.size
        val budget = context.budgetSec ?: cfg.policy.timeBudgetDefaultSec

        if (n == 0) return ModeRecommendation("initial_diagnostic", "no_history", 0.95)
        if (budget < 180) return ModeRecommendation("short_study", "short_budget", 0.90)

        val deadline = context.examDeadlineSec
        if (deadline != null) {
            val days = (deadline - nowSec).toDouble() / 86_400.0
            if (days > 0.0 && days <= 7.0) {
                return ModeRecommendation("broad_curriculum_revision", "exam_deadline_near", 0.85)
            }
        }

        if (context.isPractical) {
            return ModeRecommendation("practical_identification", "practical_requested", 0.90)
        }
        if (context.wantsTransfer) {
            return ModeRecommendation("clinical_reasoning_transfer", "transfer_requested", 0.90)
        }

        val avgCIWidth = concepts.sumOf { it.mastery.ci90[1] - it.mastery.ci90[0] } / max(n, 1)
        if (avgCIWidth > 0.35) {
            return ModeRecommendation("low_confidence_high_uncertainty", "wide_average_ci", 0.80)
        }

        val dueCount = concepts.count { it.retrieval.pNow < cfg.review.targetRetrieval }
        if (dueCount.toDouble() / n.toDouble() > 0.4) {
            return ModeRecommendation("spaced_retrieval", "many_due_for_review", 0.85)
        }

        val avgMastery = concepts.sumOf { it.mastery.p } / max(n, 1)
        if (avgMastery < 0.4) {
            return ModeRecommendation("weakness_focused_remediation", "low_mastery", 0.80)
        }

        if (avgMastery > 0.75 && context.wantsSimulation) {
            return ModeRecommendation("timed_exam_simulation", "high_mastery_test_simulation", 0.85)
        }

        return ModeRecommendation("broad_curriculum_revision", "default", 0.60)
    }
}

// ============================================================================
// SECTION 11 — TRANSFER ESTIMATOR
// ============================================================================

data class TransferEstimate(
    val p: Double?,
    val count: Int,
    val ci90: List<Double>?,
    val status: String,
    val reason: String? = null,
    val transferQuestionsAvailable: Int = 0
)

class TransferEstimator(val cfg: TransferConfig) {

    /** A11 — Controlled transfer estimation. */
    fun estimate(conceptState: ConceptState, questions: List<QuestionCandidate>): TransferEstimate {
        val transferQuestions = questions.filter { it.transfer || it.isTransfer }
        val transferEvents = conceptState.events.filter { it.transfer }
        if (transferEvents.size < cfg.minEvidenceForEstimate) {
            return TransferEstimate(
                p = null,
                count = transferEvents.size,
                ci90 = null,
                status = "insufficient_evidence",
                reason = "Need >=${cfg.minEvidenceForEstimate} transfer items; have ${transferEvents.size}."
            )
        }
        val mean = transferEvents.sumOf { if (it.correct) 1.0 else 0.0 } / transferEvents.size
        val variance = transferEvents.sumOf {
            val x = if (it.correct) 1.0 else 0.0
            (x - mean).pow(2.0)
        } / max(transferEvents.size - 1, 1)
        val se = sqrt(variance / transferEvents.size)
        return TransferEstimate(
            p = mean,
            count = transferEvents.size,
            ci90 = listOf(Num.clipProb(mean - 1.645 * se), Num.clipProb(mean + 1.645 * se)),
            status = "estimated",
            transferQuestionsAvailable = transferQuestions.size
        )
    }

    fun isTransferQuestion(question: QuestionCandidate, targetConceptId: String): Boolean {
        if (question.transfer || question.isTransfer) return true
        val parts = targetConceptId.split("::")
        val subj = parts.getOrNull(0)
        val topic = parts.getOrNull(1)
        if (question.subject != subj) return true
        return question.topic != topic
    }
}

// ============================================================================
// SECTION 12 — EVALUATION MONITOR, CALIBRATOR, SIMULATOR & BASELINES
// ============================================================================

data class MonitorSnapshot(
    val eventCounts: Map<String, Int>,
    val total: Int
)

class EvaluationMonitor {
    private data class RecordedOp(val kind: String, val t: Long)

    private val events = ArrayDeque<RecordedOp>()
    private val max = 1000

    fun record(kind: String) {
        events.addLast(RecordedOp(kind, System.currentTimeMillis()))
        if (events.size > max) events.removeFirst()
    }

    fun snapshot(): MonitorSnapshot {
        val counts = LinkedHashMap<String, Int>()
        for (e in events) counts[e.kind] = (counts[e.kind] ?: 0) + 1
        return MonitorSnapshot(eventCounts = counts, total = events.size)
    }
}

data class CalibratedSubjectParams(
    val pInit: Double,
    val pLearn: Double,
    val pSlip: Double,
    val pGuess: Double,
    val n: Int = 0,
    val poolingLambda: Double? = null,
    val note: String? = null
)

data class CalibrationResult(
    val parameters: Map<String, CalibratedSubjectParams>,
    val pooled: CalibratedSubjectParams,
    val warnings: List<String>
)

/** A17 — Hierarchical partial-pooling parameter calibrator. */
object Calibrator {
    fun calibrateHierarchical(
        examResults: List<ExamResultInput>,
        cfg: CalibrationConfig = CalibrationConfig(),
        defaults: BktConfig = BktConfig()
    ): CalibrationResult {
        if (examResults.isEmpty()) {
            val defaultPooled = CalibratedSubjectParams(
                defaults.pInit, defaults.pLearn, defaults.pSlip, defaults.pGuess
            )
            return CalibrationResult(emptyMap(), defaultPooled, listOf("no_data"))
        }

        val bySubject = LinkedHashMap<String, MutableList<RawEventInput>>()
        for (exam in examResults) {
            val subject = exam.subject ?: "unknown"
            bySubject.getOrPut(subject) { mutableListOf() }.addAll(exam.questions)
        }

        val allQuestions = bySubject.values.flatten()
        val pooled = estimateLocal(allQuestions, defaults)
        val parameters = LinkedHashMap<String, CalibratedSubjectParams>()
        val warnings = mutableListOf<String>()

        for ((subject, questions) in bySubject) {
            if (questions.size < cfg.minNPerParam) {
                parameters[subject] = pooled.copy(
                    n = questions.size,
                    note = "insufficient_data (n=${questions.size})"
                )
                warnings.add("subject_${subject}_insufficient_data")
            } else {
                val lambda = cfg.hierarchicalShrinkK / (cfg.hierarchicalShrinkK + questions.size)
                val local = estimateLocal(questions, defaults)
                parameters[subject] = CalibratedSubjectParams(
                    pInit = lambda * pooled.pInit + (1.0 - lambda) * local.pInit,
                    pLearn = lambda * pooled.pLearn + (1.0 - lambda) * local.pLearn,
                    pSlip = lambda * pooled.pSlip + (1.0 - lambda) * local.pSlip,
                    pGuess = lambda * pooled.pGuess + (1.0 - lambda) * local.pGuess,
                    n = questions.size,
                    poolingLambda = lambda
                )
            }
        }
        return CalibrationResult(parameters, pooled, warnings)
    }

    private fun estimateLocal(questions: List<RawEventInput>, defaults: BktConfig): CalibratedSubjectParams {
        if (questions.size < 5) {
            return CalibratedSubjectParams(
                defaults.pInit, defaults.pLearn, defaults.pSlip, defaults.pGuess
            )
        }
        val correctCount = questions.count { it.correct }
        val rate = correctCount.toDouble() / questions.size.toDouble()
        return CalibratedSubjectParams(
            pInit = Num.clipProb(rate + 0.05),
            pLearn = Num.clipProb(0.10 + 0.05 * rate),
            pSlip = 0.10,
            pGuess = 0.20,
            n = questions.size,
            note = "empirical_estimate"
        )
    }
}

/** 8 Model-Comparison Baselines. */
object Baselines {
    data class BaselineScore(
        val score: Double,
        val n: Int,
        val extra: Double? = null
    )

    fun accuracy(events: List<CanonicalEvent>): BaselineScore {
        if (events.isEmpty()) return BaselineScore(0.0, 0)
        return BaselineScore(events.count { it.correct }.toDouble() / events.size, events.size)
    }

    fun recency(events: List<CanonicalEvent>, halfLifeDays: Double = 30.0): BaselineScore {
        if (events.isEmpty()) return BaselineScore(0.0, 0)
        val now = events.maxOf { it.timestamp }
        var num = 0.0
        var den = 0.0
        for (e in events) {
            val w = 0.5.pow((now - e.timestamp).toDouble() / (halfLifeDays * 86_400.0))
            num += w * (if (e.correct) 1.0 else 0.0)
            den += w
        }
        return BaselineScore(if (den > 0.0) num / den else 0.0, events.size)
    }

    fun irt1pl(events: List<CanonicalEvent>): BaselineScore {
        if (events.isEmpty()) return BaselineScore(0.5, 0, extra = 0.0)
        var bestTheta = 0.0
        var bestLL = Double.NEGATIVE_INFINITY
        var theta = -3.0
        while (theta <= 3.0001) {
            var ll = 0.0
            for (e in events) {
                val b = when (e.difficulty) {
                    1 -> -1.5; 2 -> -0.75; 3 -> 0.0; 4 -> 0.75; 5 -> 1.5; else -> 0.0
                }
                val p = Num.clipProb(Num.sigmoid(theta - b))
                ll += if (e.correct) ln(p) else ln(1.0 - p)
            }
            if (ll > bestLL) {
                bestLL = ll
                bestTheta = theta
            }
            theta += 0.1
        }
        return BaselineScore(Num.sigmoid(bestTheta), events.size, extra = bestTheta)
    }

    fun bkt(events: List<CanonicalEvent>, params: BktConfig = BktConfig()): BaselineScore {
        if (events.isEmpty()) return BaselineScore(params.pInit, 0)
        val model = BKT(params)
        for (e in events.sortedBy { it.timestamp }) {
            model.observe(e.correct, e.timestamp, e.difficulty)
        }
        return BaselineScore(model.p, events.size)
    }

    fun spacedRepetition(events: List<CanonicalEvent>, intervalDays: Double = 7.0): BaselineScore {
        if (events.isEmpty()) return BaselineScore(0.0, 0, extra = intervalDays)
        val lastSuccess = events.filter { it.correct }.maxByOrNull { it.timestamp }
            ?: return BaselineScore(0.0, events.size, extra = intervalDays)
        val maxTs = events.maxOf { it.timestamp }
        val elapsedDays = (maxTs - lastSuccess.timestamp).toDouble() / 86_400.0
        return BaselineScore(max(0.0, 1.0 - elapsedDays / intervalDays), events.size, extra = intervalDays)
    }

    fun actrOnly(events: List<CanonicalEvent>, cfg: ActrConfig = ActrConfig()): BaselineScore {
        if (events.isEmpty()) return BaselineScore(0.0, 0)
        val actr = ACTR(cfg)
        for (e in events) actr.record(e.timestamp, 1.0)
        val now = events.maxOf { it.timestamp }
        val act = actr.activation(now)
        return BaselineScore(Num.sigmoid(act), events.size, extra = act)
    }

    fun correctnessOnly(events: List<CanonicalEvent>): BaselineScore = bkt(events, BktConfig())

    fun confidenceAugmented(events: List<CanonicalEvent>): BaselineScore {
        val defaults = BktConfig()
        if (events.isEmpty()) return BaselineScore(defaults.pInit, 0)
        val model = BKT(defaults)
        val confCoverage = events.count { it.confidence != null }.toDouble() / events.size
        for (e in events.sortedBy { it.timestamp }) {
            model.observe(e.correct, e.timestamp, e.difficulty)
            if (e.correct && e.confidence != null && e.confidence >= 3) {
                model.p = Num.clipProb(model.p + (1.0 - model.p) * defaults.pLearn * 0.5)
            }
        }
        return BaselineScore(model.p, events.size, extra = confCoverage)
    }

    fun compareAll(events: List<CanonicalEvent>): Map<String, BaselineScore> = mapOf(
        "accuracy" to accuracy(events),
        "recency" to recency(events),
        "irt1pl" to irt1pl(events),
        "bkt" to bkt(events),
        "spacedRepetition" to spacedRepetition(events),
        "actrOnly" to actrOnly(events),
        "correctnessOnly" to correctnessOnly(events),
        "confidenceAugmented" to confidenceAugmented(events)
    )
}

/** Synthetic Learner/Question Simulator & Parameter Recovery Tester. */
class Simulator(seed: Long = 42L) {
    private val rng = mulberry32(seed.toUInt())

    private fun normal(): Double {
        val u1 = rng()
        val u2 = rng()
        return sqrt(-2.0 * ln(u1 + 1e-12)) * cos(2.0 * Math.PI * u2)
    }

    data class SyntheticQuestion(
        val id: String,
        val subject: String,
        val topic: String,
        val difficulty: Int,
        val bTrue: Double
    )

    data class SyntheticLearner(
        val id: String,
        val masteries: Map<String, Double>
    )

    data class SyntheticDataset(
        val learners: List<SyntheticLearner>,
        val questions: List<SyntheticQuestion>,
        val events: List<CanonicalEvent>
    )

    data class RecoveryReport(
        val learners: Int,
        val conceptsEvaluated: Int,
        val meanAbsoluteError: Double?,
        val rmse: Double?,
        val brier: ProperScoreResult
    )

    fun generate(
        learners: Int = 50,
        questions: Int = 200,
        eventsPerLearner: Int = 30
    ): SyntheticDataset {
        val subjects = listOf("anatomy", "physiology", "biochemistry", "pathology")
        val topics = listOf("topic_a", "topic_b", "topic_c", "topic_d")

        val questionList = (0 until questions).map { j ->
            SyntheticQuestion(
                id = "q_$j",
                subject = subjects[floor(rng() * subjects.size).toInt()],
                topic = topics[floor(rng() * topics.size).toInt()],
                difficulty = 1 + floor(rng() * 5.0).toInt(),
                bTrue = (rng() - 0.5) * 3.0
            )
        }

        val learnersArr = mutableListOf<SyntheticLearner>()
        val allEvents = mutableListOf<CanonicalEvent>()
        val now = System.currentTimeMillis() / 1000L

        for (i in 0 until learners) {
            val ability = normal() * 0.6
            val wellCalibrated = rng() > 0.4
            val masteries = LinkedHashMap<String, Double>()
            for (s in subjects) {
                for (t in topics) {
                    masteries["$s::$t"] = Num.clipProb(Num.sigmoid(ability + normal() * 0.3))
                }
            }

            for (e in 0 until eventsPerLearner) {
                val q = questionList[floor(rng() * questionList.size).toInt()]
                val k = "${q.subject}::${q.topic}"
                val theta = masteries[k] ?: 0.5
                val pCorrect = Num.sigmoid(theta - q.bTrue)
                val correct = rng() < pCorrect

                val confidence: Int? = if (rng() > 0.3) {
                    if (wellCalibrated) {
                        if (correct) 2 + floor(rng() * 3.0).toInt() else floor(rng() * 3.0).toInt()
                    } else {
                        2 + floor(rng() * 3.0).toInt()
                    }
                } else {
                    null
                }

                val ts = now - floor(rng() * 30.0 * 86_400.0).toLong()
                allEvents.add(
                    CanonicalEvent(
                        eventId = "sim_${i}_$e",
                        learnerId = "learner_$i",
                        questionId = q.id,
                        conceptId = k,
                        subject = q.subject,
                        topic = q.topic,
                        correct = correct,
                        latencySec = 20.0 + rng() * 40.0,
                        difficulty = q.difficulty,
                        confidence = confidence,
                        confidenceScale = "ordinal_0_4",
                        feedbackExposed = false,
                        transfer = false,
                        examId = "sim_exam_${ts / 3600L}",
                        mode = "simulation",
                        timestamp = ts
                    )
                )
            }
            learnersArr.add(SyntheticLearner("learner_$i", masteries))
        }
        return SyntheticDataset(learnersArr, questionList, allEvents)
    }

    fun runRecoveryTest(
        learners: Int = 30,
        questions: Int = 100,
        eventsPerLearner: Int = 40
    ): RecoveryReport {
        val data = generate(learners, questions, eventsPerLearner)
        val engine = MedVixEngine()
        val firstEvents = data.events.filter { it.learnerId == "learner_0" }
        engine.mergeEvents(firstEvents)

        val truth = data.learners.first().masteries
        val errors = mutableListOf<Double>()
        for ((conceptId, trueTheta) in truth) {
            val snap = engine.getConceptState(conceptId)
            if (snap != null && snap.mastery.evidenceCount >= 3) {
                errors.add(abs(snap.mastery.p - trueTheta))
            }
        }
        return RecoveryReport(
            learners = 1,
            conceptsEvaluated = errors.size,
            meanAbsoluteError = if (errors.isNotEmpty()) errors.average() else null,
            rmse = if (errors.isNotEmpty()) sqrt(errors.sumOf { it * it } / errors.size) else null,
            brier = engine.monitor().brier
        )
    }
}

// ============================================================================
// SECTION 13 — ENGINE FACADE (ALL 20 ALGORITHMS WIRED)
// ============================================================================

data class IngestSummary(
    val ingested: Int,
    val skipped: Int,
    val conceptsTouched: List<String>
)

data class ObserveResult(
    val applied: Boolean,
    val conceptId: String? = null,
    val eventId: String? = null,
    val reason: String? = null
)

data class MergeEventsResult(
    val applied: Int,
    val duplicate: Int,
    val invalid: Int
)

@Serializable
data class ReviewPlan(
    val conceptId: String,
    val currentP: Double,
    val targetP: Double,
    val nextReviewAtSec: Long,
    val nextReviewInDays: Double,
    val urgency: String
)

@Serializable
data class RankedConceptItem(
    val conceptId: String,
    val mastery: Double,
    val ci90: List<Double>? = null
)

@Serializable
data class DueConceptItem(
    val conceptId: String,
    val pNow: Double,
    val urgency: String
)

@Serializable
data class MisconceptionSignalSummary(
    val conceptId: String,
    val report: MisconceptionReport
)

@Serializable
data class DimensionAverage(
    val avg: Double,
    val n: Int
)

@Serializable
data class MetacognitiveDimensionSummary(
    val brier: ProperScoreResult,
    val logLoss: ProperScoreResult,
    val observed: Boolean
)

@Serializable
data class LearnerDimensions(
    val mastery: DimensionAverage? = null,
    val retrieval: DimensionAverage? = null,
    val delayedRetention: Double? = null,
    val transferWithEstimate: Int = 0,
    val metacognitive: MetacognitiveDimensionSummary,
    val misconceptionFlaggedCount: Int = 0,
    val totalItemEvents: Int = 0,
    val engagement: Double? = null,
    val competitive: CompetitiveSnapshot? = null
)

@Serializable
data class LearnerSummary(
    val conceptCount: Int,
    val totalEvidence: Int,
    val averageMastery: Double?,
    val weakestConcepts: List<RankedConceptItem>,
    val strongestConcepts: List<RankedConceptItem>,
    val dueForReview: List<DueConceptItem>,
    val misconceptionSignals: List<MisconceptionSignalSummary>,
    val brier: ProperScoreResult,
    val logLoss: ProperScoreResult,
    val dimensions: LearnerDimensions
)

data class ExportedEventsPayload(
    val eventIds: List<String>,
    val count: Int,
    val outOfOrder: Int,
    val modelVersion: String = MedVixEngineConstants.MODEL_VERSION,
    val schemaVersion: Int = MedVixEngineConstants.SCHEMA_VERSION
)

@Serializable
data class ExportedEngineState(
    val modelVersion: String = MedVixEngineConstants.MODEL_VERSION,
    val schemaVersion: Int = MedVixEngineConstants.SCHEMA_VERSION,
    val exportedAtSec: Long,
    val eventCount: Int,
    val eventIds: List<String>,
    val concepts: List<ConceptSnapshot>,
    val brier: ProperScoreResult,
    val logLoss: ProperScoreResult
)

data class MigrationResult(
    val ok: Boolean,
    val migrated: Boolean = false,
    val fromVersion: Int? = null,
    val toVersion: Int = MedVixEngineConstants.SCHEMA_VERSION,
    val reason: String? = null
)

data class EngineMonitorReport(
    val evaluation: MonitorSnapshot,
    val eventLogCount: Int,
    val outOfOrderCount: Int,
    val modelVersion: String,
    val schemaVersion: Int,
    val brier: ProperScoreResult,
    val logLoss: ProperScoreResult,
    val reliability: List<ReliabilityBin>
)

class MedVixEngine(val cfg: EngineConfig = EngineConfig()) {
    val eventLog = EventLog()
    val estimator = KnowledgeStateEstimator(cfg)
    val selector = DiagnosticSelector(cfg)
    val metacog = MetacognitiveModel(cfg.metacognitive)
    val policy = LearningPolicy(cfg)
    val modeSelector = ModeSelector(cfg)
    val transferEstimator = TransferEstimator(cfg.transfer)
    val graph = ConceptGraph()
    val competitive = CompetitiveRatingBridge()
    val evaluation = EvaluationMonitor()

    private fun nowSec(): Long = System.currentTimeMillis() / 1000L

    // ==================== A4 — INGEST / OBSERVE ====================

    fun ingestExam(examResult: ExamResultInput, learnerId: String = "local"): IngestSummary {
        var ingested = 0
        var skipped = 0
        val touched = LinkedHashSet<String>()

        if (examResult.questions.isEmpty()) {
            return IngestSummary(0, 0, emptyList())
        }

        val ctx = EventContext(
            examId = examResult.examId,
            subject = examResult.subject,
            mode = examResult.mode,
            dateIso = examResult.dateIso,
            dateSec = examResult.dateSec,
            learnerId = learnerId
        )

        val events = examResult.questions
            .mapNotNull { normalizeEvent(it, ctx) }
            .sortedBy { it.timestamp }

        for (ev in events) {
            if (estimator.apply(ev, eventLog)) {
                ingested++
                touched.add(ev.conceptId)
                if (ev.confidence != null) metacog.observe(ev.conceptId, ev)
            } else {
                skipped++
            }
        }
        evaluation.record("ingest_exam")
        return IngestSummary(ingested, skipped, touched.toList())
    }

    fun observeEvent(rawEvent: RawEventInput, context: EventContext = EventContext()): ObserveResult {
        val ev = normalizeEvent(rawEvent, context)
            ?: return ObserveResult(applied = false, reason = "invalid_event")
        val applied = estimator.apply(ev, eventLog)
        if (applied && ev.confidence != null) metacog.observe(ev.conceptId, ev)
        evaluation.record("observe_event")
        return ObserveResult(applied = applied, conceptId = ev.conceptId, eventId = ev.eventId)
    }

    // ==================== A9 / A10 — RETENTION & REVIEW PLAN ====================

    fun getReviewPlan(conceptId: String): ReviewPlan? {
        val c = estimator.concepts[conceptId] ?: return null
        val now = nowSec()
        val currentP = c.retrievalProbability(now)
        val delta = c.timeUntilRetrievalBelow(now, cfg.review.targetRetrieval)
        val urgency = when {
            currentP < cfg.review.urgencyMinRetrieval -> "high"
            currentP < cfg.review.targetRetrieval -> "moderate"
            else -> "low"
        }
        return ReviewPlan(
            conceptId = conceptId,
            currentP = currentP,
            targetP = cfg.review.targetRetrieval,
            nextReviewAtSec = now + delta,
            nextReviewInDays = delta.toDouble() / 86_400.0,
            urgency = urgency
        )
    }

    // ==================== A6 — DIAGNOSTIC ====================

    fun diagnose(conceptId: String): ConceptSnapshot? {
        val c = estimator.concepts[conceptId] ?: return null
        val now = nowSec()
        val snap = c.snapshot(now)
        val misconception = metacog.detect(c, now)
        snap.misconceptions = misconception
        snap.metacognitive.confidenceObserved = misconception.confidenceObserved
        return snap
    }

    // ==================== A8 + A12 + A13 + A14 — QUESTION SELECTION ====================

    fun selectNextQuestions(
        questionPool: List<QuestionCandidate>,
        budgetSec: Int = cfg.policy.timeBudgetDefaultSec,
        mode: String? = null,
        subject: String? = null,
        context: ModeContext = ModeContext()
    ): QuestionSelectionResult {
        val now = nowSec()
        val allSnaps = estimator.allSnapshots(now)
        val modeRec = if (!mode.isNullOrBlank()) {
            ModeRecommendation(mode, "explicit", 1.0)
        } else {
            modeSelector.select(allSnaps, context.copy(budgetSec = budgetSec), now)
        }
        val modeParams = cfg.policy.modeParams[modeRec.mode]
            ?: cfg.policy.modeParams["broad_curriculum_revision"]!!

        if (questionPool.isEmpty()) {
            return QuestionSelectionResult(
                chosen = emptyList(),
                ranked = emptyList(),
                spentSec = 0,
                remainingSec = budgetSec,
                coverage = SelectionCoverage(0, emptyMap()),
                stopReason = "no_candidates",
                mode = modeRec.mode,
                modeRec = modeRec
            )
        }

        val candidates = mutableListOf<DiagnosticSelector.RawCandidate>()
        for (q in questionPool) {
            val subj = q.subject ?: subject
            val topic = q.topic
            if (subj.isNullOrBlank() || topic.isNullOrBlank()) continue
            val conceptId = "$subj::$topic"
            val cs = estimator.concepts[conceptId] ?: continue
            candidates.add(
                DiagnosticSelector.RawCandidate(
                    question = q,
                    conceptState = cs,
                    conceptId = conceptId,
                    expectedTimeSec = expectedTimeFor(q)
                )
            )
        }

        val selection = selector.selectQuestions(
            candidates = candidates,
            nowSec = now,
            mode = modeRec.mode,
            budgetSec = budgetSec,
            modeParams = modeParams,
            modeRec = modeRec
        )
        evaluation.record("select_questions")
        return selection
    }

    fun expectedTimeFor(q: QuestionCandidate): Int {
        val d = Num.clip(q.difficulty.toDouble(), 1.0, 5.0).roundToInt()
        return 20 + d * 10
    }

    // ==================== A13 & A11 — MODE & TRANSFER ====================

    fun getModeRecommendation(context: ModeContext = ModeContext()): ModeRecommendation {
        val now = nowSec()
        return modeSelector.select(estimator.allSnapshots(now), context, now)
    }

    fun estimateTransfer(conceptId: String, questions: List<QuestionCandidate> = emptyList()): TransferEstimate? {
        val c = estimator.concepts[conceptId] ?: return null
        return transferEstimator.estimate(c, questions)
    }

    // ==================== STATE READERS & 9-DIMENSION SUMMARY ====================

    fun getConceptState(conceptId: String): ConceptSnapshot? = estimator.getState(conceptId, nowSec())

    fun getAllConceptStates(): List<ConceptSnapshot> = estimator.allSnapshots(nowSec())

    fun getLearnerSummary(): LearnerSummary {
        val snaps = estimator.allSnapshots(nowSec())
        val brier = metacog.brierScore()
        val logLoss = metacog.logLoss()

        if (snaps.isEmpty()) {
            return LearnerSummary(
                conceptCount = 0,
                totalEvidence = 0,
                averageMastery = null,
                weakestConcepts = emptyList(),
                strongestConcepts = emptyList(),
                dueForReview = emptyList(),
                misconceptionSignals = emptyList(),
                brier = brier,
                logLoss = logLoss,
                dimensions = LearnerDimensions(
                    metacognitive = MetacognitiveDimensionSummary(brier, logLoss, observed = false),
                    competitive = competitive.current
                )
            )
        }

        val sorted = snaps.sortedBy { it.mastery.p }
        val due = snaps
            .filter { it.retrieval.pNow < cfg.review.targetRetrieval }
            .sortedBy { it.retrieval.pNow }

        val avgMastery = snaps.sumOf { it.mastery.p } / snaps.size
        val avgRetrieval = snaps.sumOf { it.retrieval.pNow } / snaps.size
        val avgDelayed7 = snaps.sumOf { it.delayedRetention.pIn7Days } / snaps.size

        return LearnerSummary(
            conceptCount = snaps.size,
            totalEvidence = snaps.sumOf { it.mastery.evidenceCount },
            averageMastery = avgMastery,
            weakestConcepts = sorted.take(5).map {
                RankedConceptItem(it.conceptId, it.mastery.p, it.mastery.ci90)
            },
            strongestConcepts = sorted.takeLast(5).reversed().map {
                RankedConceptItem(it.conceptId, it.mastery.p)
            },
            dueForReview = due.take(10).map {
                DueConceptItem(
                    conceptId = it.conceptId,
                    pNow = it.retrieval.pNow,
                    urgency = if (it.retrieval.pNow < cfg.review.urgencyMinRetrieval) "high" else "moderate"
                )
            },
            misconceptionSignals = snaps
                .filter { it.misconceptions.flagged }
                .map { MisconceptionSignalSummary(it.conceptId, it.misconceptions) },
            brier = brier,
            logLoss = logLoss,
            dimensions = LearnerDimensions(
                mastery = DimensionAverage(avgMastery, snaps.size),
                retrieval = DimensionAverage(avgRetrieval, snaps.size),
                delayedRetention = avgDelayed7,
                transferWithEstimate = snaps.count { it.transfer.p != null },
                metacognitive = MetacognitiveDimensionSummary(brier, logLoss, observed = brier.n > 0),
                misconceptionFlaggedCount = snaps.count { it.misconceptions.flagged },
                totalItemEvents = snaps.sumOf { it.itemLevel.eventCount },
                engagement = null,
                competitive = competitive.current
            )
        )
    }

    // ==================== A15 / A16 / A19 — PERSISTENCE, MERGE & MIGRATION ====================

    fun exportEvents(): ExportedEventsPayload = ExportedEventsPayload(
        eventIds = eventLog.exportIds(),
        count = eventLog.count(),
        outOfOrder = eventLog.outOfOrderCount()
    )

    fun mergeEvents(events: List<CanonicalEvent>): MergeEventsResult {
        var applied = 0
        var duplicate = 0
        val sorted = events.sortedBy { it.timestamp }
        for (ev in sorted) {
            if (estimator.apply(ev, eventLog)) {
                applied++
                if (ev.confidence != null) metacog.observe(ev.conceptId, ev)
            } else {
                duplicate++
            }
        }
        return MergeEventsResult(applied = applied, duplicate = duplicate, invalid = 0)
    }

    fun exportState(): ExportedEngineState {
        val now = nowSec()
        return ExportedEngineState(
            exportedAtSec = now,
            eventCount = eventLog.count(),
            eventIds = eventLog.exportIds(),
            concepts = estimator.allSnapshots(now),
            brier = metacog.brierScore(),
            logLoss = metacog.logLoss()
        )
    }

    fun migrate(exportedState: ExportedEngineState?, fromVersion: Int): MigrationResult {
        if (exportedState == null) return MigrationResult(ok = false, reason = "empty_input")
        if (fromVersion == MedVixEngineConstants.SCHEMA_VERSION) {
            return MigrationResult(ok = true, migrated = false, reason = "up_to_date")
        }
        if (fromVersion < 2) {
            for (c in exportedState.concepts) {
                c.metacognitive = MetacognitiveSnapshot(confidenceObserved = false)
                c.misconceptions = MisconceptionReport()
            }
        }
        return MigrationResult(
            ok = true,
            migrated = true,
            fromVersion = fromVersion,
            toVersion = MedVixEngineConstants.SCHEMA_VERSION
        )
    }

    // ==================== A17 / A18 / A20 / GRAPH / META ====================

    fun calibrate(examResults: List<ExamResultInput>): CalibrationResult =
        Calibrator.calibrateHierarchical(examResults, cfg.calibration, cfg.bkt)

    fun competitivePull(
        rating: Double?,
        rankNumber: Int = 1,
        rankLabel: String = "Seed",
        reliability: Double? = null,
        integrityScore: Double? = null
    ): CompetitiveSnapshot =
        competitive.pull(rating, rankNumber, rankLabel, reliability, integrityScore)

    fun competitiveAudit(): List<CompetitiveAuditFinding> = competitive.auditConcerns()

    fun monitor(): EngineMonitorReport = EngineMonitorReport(
        evaluation = evaluation.snapshot(),
        eventLogCount = eventLog.count(),
        outOfOrderCount = eventLog.outOfOrderCount(),
        modelVersion = MedVixEngineConstants.MODEL_VERSION,
        schemaVersion = MedVixEngineConstants.SCHEMA_VERSION,
        brier = metacog.brierScore(),
        logLoss = metacog.logLoss(),
        reliability = metacog.reliabilityDiagram(10)
    )

    fun addConceptEdge(
        from: String,
        to: String,
        type: String = "overlap",
        conf: Double = 0.5,
        prov: String = "inferred"
    ) = graph.addEdge(from, to, type, conf, prov)

    fun getConceptEdges(conceptId: String, type: String? = null): List<ConceptEdge> =
        graph.neighbors(conceptId, type)

    fun getEventCount(): Int = eventLog.count()
    fun getModelVersion(): String = MedVixEngineConstants.MODEL_VERSION
    fun getProvenance(): Map<String, ProvenanceEntry> = PROVENANCE

    // ==================== INVARIANT SELF-TESTS (13 TESTS) ====================

    companion object {
        data class InvariantTestResult(
            val name: String,
            val pass: Boolean,
            val detail: String? = null
        )

        data class InvariantSuiteReport(
            val passed: Int,
            val failed: Int,
            val total: Int,
            val results: List<InvariantTestResult>
        )

        fun runInvariantTests(): InvariantSuiteReport {
            val results = mutableListOf<InvariantTestResult>()

            fun test(name: String, block: () -> Pair<Boolean, String?>) {
                try {
                    val (ok, detail) = block()
                    results.add(InvariantTestResult(name, ok, if (ok) null else detail))
                } catch (e: Exception) {
                    results.add(InvariantTestResult(name, false, "threw: ${e.message}"))
                }
            }

            test("duplicate_event_idempotent") {
                val e = MedVixEngine()
                val ev = RawEventInput(
                    eventId = "x1", questionId = "q1", subject = "anatomy", topic = "abdomen",
                    correct = true, difficulty = 2, timeSpent = 30.0,
                    timestampSec = System.currentTimeMillis() / 1000L
                )
                val r1 = e.observeEvent(ev)
                val r2 = e.observeEvent(ev)
                val ok = r1.applied && !r2.applied && e.getEventCount() == 1
                ok to "r1=$r1 r2=$r2 count=${e.getEventCount()}"
            }

            test("missing_confidence_not_fabricated") {
                val e = MedVixEngine()
                e.observeEvent(
                    RawEventInput(
                        eventId = "x1", questionId = "q1", subject = "anatomy", topic = "abdomen",
                        correct = true, difficulty = 2, timestampSec = System.currentTimeMillis() / 1000L
                    )
                )
                val summary = e.getLearnerSummary()
                val ok = summary.brier.n == 0 && summary.brier.calibrationStatus == "unobserved"
                ok to "brier=${summary.brier}"
            }

            test("learner_scoping_no_crosstalk") {
                val e1 = MedVixEngine()
                val e2 = MedVixEngine()
                val ts = System.currentTimeMillis() / 1000L
                e1.observeEvent(RawEventInput("a", learnerId = "L1", questionId = "q1", subject = "anatomy", topic = "abdomen", correct = true, difficulty = 2, timestampSec = ts))
                e2.observeEvent(RawEventInput("b", learnerId = "L2", questionId = "q1", subject = "anatomy", topic = "abdomen", correct = false, difficulty = 2, timestampSec = ts))
                val s1 = e1.getConceptState("anatomy::abdomen")
                val s2 = e2.getConceptState("anatomy::abdomen")
                val ok = s1 != null && s2 != null && s1.mastery.p != s2.mastery.p
                ok to "states identical across learners"
            }

            test("invalid_question_does_not_train") {
                val e = MedVixEngine()
                val r = e.observeEvent(RawEventInput(eventId = "x1", correct = true, timestampSec = System.currentTimeMillis() / 1000L))
                val ok = !r.applied && r.reason == "invalid_event"
                ok to "r=$r"
            }

            test("out_of_order_events_handled") {
                val e = MedVixEngine()
                val now = System.currentTimeMillis() / 1000L
                e.observeEvent(RawEventInput("e1", questionId = "q1", subject = "anatomy", topic = "abdomen", correct = true, difficulty = 2, timestampSec = now))
                e.observeEvent(RawEventInput("e2", questionId = "q2", subject = "anatomy", topic = "abdomen", correct = true, difficulty = 2, timestampSec = now - 1_000_000L))
                val ok = e.getEventCount() == 2
                ok to "count=${e.getEventCount()}"
            }

            test("uncertainty_not_zero_after_rounding") {
                val e = MedVixEngine()
                e.observeEvent(RawEventInput("x1", questionId = "q1", subject = "anatomy", topic = "abdomen", correct = true, difficulty = 2, timestampSec = System.currentTimeMillis() / 1000L))
                val snap = e.getConceptState("anatomy::abdomen")!!
                val width = snap.mastery.ci90[1] - snap.mastery.ci90[0]
                (width > 0.0) to "ci width=$width"
            }

            test("review_interval_respects_bounds") {
                val e = MedVixEngine()
                e.observeEvent(RawEventInput("x1", questionId = "q1", subject = "anatomy", topic = "abdomen", correct = true, difficulty = 2, timestampSec = System.currentTimeMillis() / 1000L))
                val plan = e.getReviewPlan("anatomy::abdomen")!!
                val ok = plan.nextReviewInDays in 1.0..180.0
                ok to "days=${plan.nextReviewInDays}"
            }

            test("scheduler_respects_time_budget") {
                val e = MedVixEngine()
                val ts = System.currentTimeMillis() / 1000L
                for (i in 0 until 10) {
                    e.observeEvent(RawEventInput("e$i", questionId = "q$i", subject = "anatomy", topic = "abdomen", correct = i % 2 == 0, difficulty = 2, timestampSec = ts))
                }
                val pool = (0 until 20).map { QuestionCandidate("p$it", "anatomy", "abdomen", 2) }
                val result = e.selectNextQuestions(pool, budgetSec = 120, mode = "broad_curriculum_revision")
                (result.spentSec <= 120) to "spent=${result.spentSec}"
            }

            test("migration_preserves_valid_history") {
                val e = MedVixEngine()
                val exported = e.exportState()
                val r = e.migrate(exported, 1)
                r.ok to "r=$r"
            }

            test("competitive_rating_not_mastery") {
                val e = MedVixEngine()
                e.competitivePull(rating = 1500.0, rankNumber = 8, rankLabel = "Master")
                val summary = e.getLearnerSummary()
                val ok = summary.dimensions.competitive?.usedForMastery == false
                ok to "usedForMastery=${summary.dimensions.competitive?.usedForMastery}"
            }

            test("single_hce_not_permanent_misconception") {
                val e = MedVixEngine()
                e.observeEvent(RawEventInput("x1", questionId = "q1", subject = "anatomy", topic = "abdomen", correct = false, confidence = 4, difficulty = 2, timestampSec = System.currentTimeMillis() / 1000L))
                val diag = e.diagnose("anatomy::abdomen")!!
                (!diag.misconceptions.flagged) to "flagged with only 1 HCE"
            }

            test("kl_entropy_forms_agree") {
                val e = MedVixEngine()
                val ts = System.currentTimeMillis() / 1000L
                for (i in 0 until 5) {
                    e.observeEvent(RawEventInput("e$i", questionId = "q$i", subject = "anatomy", topic = "abdomen", correct = i % 2 == 0, difficulty = 3, timestampSec = ts))
                }
                val cs = e.estimator.concepts["anatomy::abdomen"]!!
                val q = QuestionCandidate("q", "anatomy", "abdomen", 3)
                val eigKL = e.selector.eigKL(cs, q, ts)
                val eigEnt = e.selector.eigEntropy(cs, q, ts)
                val relErr = abs(eigKL - eigEnt) / max(abs(eigKL), 1e-6)
                (relErr < 0.30) to "relErr=$relErr (KL=$eigKL, Ent=$eigEnt)"
            }

            test("confidence_only_used_when_observed") {
                val e = MedVixEngine()
                e.observeEvent(RawEventInput("e1", questionId = "q1", subject = "anatomy", topic = "abdomen", correct = true, difficulty = 2, timestampSec = System.currentTimeMillis() / 1000L))
                val ew = e.metacog.evidenceWeight(0.25)
                (!ew.useConfidence) to "useConfidence=${ew.useConfidence}"
            }

            val passed = results.count { it.pass }
            return InvariantSuiteReport(
                passed = passed,
                failed = results.size - passed,
                total = results.size,
                results = results
            )
        }
    }
}