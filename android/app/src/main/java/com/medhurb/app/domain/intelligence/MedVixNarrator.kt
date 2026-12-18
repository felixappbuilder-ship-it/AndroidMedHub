package com.medhurb.app.domain.intelligence

import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * ============================================================================
 * MedVix Narrator — Deterministic Grammar-Rich Language Layer
 * ============================================================================
 * Converts structured engine snapshots into natural, varied, strictly truthful
 * English explanations without fabricating numbers or relying on external LLMs.
 *
 * Guarantees:
 *  1. Every numeric claim in generated text maps within ±1 to an input slot.
 *  2. Unobserved confidence is never invented or referenced.
 *  3. 6 registers (formal, friendly, clinical, exam-focused, brief, encouraging)
 *     enforce consistent contraction rules and zero emoji.
 *  4. 37 syntactic templates + 10 semantic verb pools + 16 intent guards +
 *     FIFO per-(intent, register) anti-repetition tracker.
 */
object MedVixNarratorConstants {
    const val NARRATOR_VERSION = "2.0.0"
}

// ============================================================================
// SECTION 1 — REGISTERS & CONTRACTIONS
// ============================================================================

data class RegisterProfile(
    val id: String,
    val contractions: Boolean,
    val emoji: Boolean = false,
    val openerKey: String,
    val closerKey: String
)

val REGISTERS: Map<String, RegisterProfile> = mapOf(
    "formal" to RegisterProfile("formal", contractions = false, emoji = false, openerKey = "formal", closerKey = "formal"),
    "friendly" to RegisterProfile("friendly", contractions = true, emoji = false, openerKey = "friendly", closerKey = "friendly"),
    "clinical" to RegisterProfile("clinical", contractions = false, emoji = false, openerKey = "clinical", closerKey = "clinical"),
    "exam-focused" to RegisterProfile("exam-focused", contractions = true, emoji = false, openerKey = "exam", closerKey = "exam"),
    "brief" to RegisterProfile("brief", contractions = true, emoji = false, openerKey = "none", closerKey = "none"),
    "encouraging" to RegisterProfile("encouraging", contractions = true, emoji = false, openerKey = "encouraging", closerKey = "encouraging")
)

private val CONTRACTION_PAIRS: List<Pair<String, String>> = listOf(
    "you are" to "you're",
    "you have" to "you've",
    "you will" to "you'll",
    "you would" to "you'd",
    "it is" to "it's",
    "it has" to "it's",
    "that is" to "that's",
    "there is" to "there's",
    "what is" to "what's",
    "do not" to "don't",
    "does not" to "doesn't",
    "did not" to "didn't",
    "cannot" to "can't",
    "can not" to "can't",
    "will not" to "won't",
    "would not" to "wouldn't",
    "should not" to "shouldn't",
    "could not" to "couldn't",
    "is not" to "isn't",
    "are not" to "aren't",
    "was not" to "wasn't",
    "were not" to "weren't",
    "have not" to "haven't",
    "has not" to "hasn't"
)

private val EXPANSION_PAIRS: List<Pair<String, String>> = listOf(
    "you're" to "you are",
    "you've" to "you have",
    "you'll" to "you will",
    "you'd" to "you would",
    "it's" to "it is",
    "that's" to "that is",
    "there's" to "there is",
    "what's" to "what is",
    "don't" to "do not",
    "doesn't" to "does not",
    "didn't" to "did not",
    "can't" to "cannot",
    "won't" to "will not",
    "wouldn't" to "would not",
    "shouldn't" to "should not",
    "couldn't" to "could not",
    "isn't" to "is not",
    "aren't" to "are not",
    "wasn't" to "was not",
    "weren't" to "were not",
    "haven't" to "have not",
    "hasn't" to "has not"
)

fun applyContractions(text: String, contractions: Boolean): String {
    val pairs = if (contractions) CONTRACTION_PAIRS else EXPANSION_PAIRS
    var out = text
    for ((from, to) in pairs) {
        val regex = Regex("\\b${Regex.escape(from)}\\b", RegexOption.IGNORE_CASE)
        out = regex.replace(out) { match ->
            val matched = match.value
            if (matched.isNotEmpty() && matched[0].isUpperCase()) {
                to.replaceFirstChar { it.titlecase() }
            } else {
                to
            }
        }
    }
    return out
}

// ============================================================================
// SECTION 2 — LEXICONS
// ============================================================================

data class VerbEntry(
    val past: String,
    val present: String,
    val gerund: String,
    val noun: String
)

val VERBS: Map<String, List<VerbEntry>> = mapOf(
    "improve" to listOf(
        VerbEntry("rose", "rises", "rising", "increase"),
        VerbEntry("climbed", "climbs", "climbing", "climb"),
        VerbEntry("strengthened", "strengthens", "strengthening", "gain"),
        VerbEntry("advanced", "advances", "advancing", "advance"),
        VerbEntry("progressed", "progresses", "progressing", "progress"),
        VerbEntry("improved", "improves", "improving", "improvement"),
        VerbEntry("moved up", "moves up", "moving up", "upward shift")
    ),
    "decline" to listOf(
        VerbEntry("dropped", "drops", "dropping", "drop"),
        VerbEntry("declined", "declines", "declining", "decline"),
        VerbEntry("slipped", "slips", "slipping", "slip"),
        VerbEntry("decreased", "decreases", "decreasing", "decrease"),
        VerbEntry("edged down", "edges down", "edging down", "downward shift"),
        VerbEntry("fell", "falls", "falling", "fall")
    ),
    "stable" to listOf(
        VerbEntry("held steady", "holds steady", "holding steady", "stability"),
        VerbEntry("remained steady", "remains steady", "remaining steady", "steadiness"),
        VerbEntry("stayed consistent", "stays consistent", "staying consistent", "consistency"),
        VerbEntry("levelled off", "levels off", "levelling off", "plateau"),
        VerbEntry("maintained", "maintains", "maintaining", "maintenance")
    ),
    "risk" to listOf(
        VerbEntry("faded", "fades", "fading", "decay"),
        VerbEntry("weakened", "weakens", "weakening", "weakening"),
        VerbEntry("decayed", "decays", "decaying", "decay"),
        VerbEntry("cooled", "cools", "cooling", "fade")
    ),
    "review" to listOf(
        VerbEntry("revisited", "revisit", "revisiting", "review"),
        VerbEntry("refreshed", "refresh", "refreshing", "refresh"),
        VerbEntry("reinforced", "reinforce", "reinforcing", "reinforcement"),
        VerbEntry("practised", "practise", "practising", "practice"),
        VerbEntry("consolidated", "consolidate", "consolidating", "consolidation")
    ),
    "gain" to listOf(
        VerbEntry("gained", "gains", "gaining", "gain"),
        VerbEntry("added", "adds", "adding", "addition"),
        VerbEntry("picked up", "picks up", "picking up", "pickup"),
        VerbEntry("accumulated", "accumulates", "accumulating", "accumulation")
    ),
    "reveal" to listOf(
        VerbEntry("showed", "shows", "showing", "indication"),
        VerbEntry("indicated", "indicates", "indicating", "indication"),
        VerbEntry("suggested", "suggests", "suggesting", "suggestion"),
        VerbEntry("pointed to", "points to", "pointing to", "signal"),
        VerbEntry("demonstrated", "demonstrates", "demonstrating", "demonstration")
    ),
    "strengthen" to listOf(
        VerbEntry("built up", "builds up", "building up", "buildup"),
        VerbEntry("firmed up", "firms up", "firming up", "firming"),
        VerbEntry("solidified", "solidifies", "solidifying", "solidification"),
        VerbEntry("deepened", "deepens", "deepening", "deepening")
    ),
    "investigate" to listOf(
        VerbEntry("flagged", "flags", "flagging", "signal"),
        VerbEntry("surfaced", "surfaces", "surfacing", "pattern"),
        VerbEntry("highlighted", "highlights", "highlighting", "highlight"),
        VerbEntry("identified", "identifies", "identifying", "identification")
    ),
    "recover" to listOf(
        VerbEntry("rebounded", "rebounds", "rebounding", "rebound"),
        VerbEntry("recovered", "recovers", "recovering", "recovery"),
        VerbEntry("bounced back", "bounces back", "bouncing back", "bounce-back"),
        VerbEntry("regained ground", "regains ground", "regaining ground", "recovery")
    )
)

val ADVERBS_DEGREE: List<String> = listOf(
    "steadily", "substantially", "notably", "markedly", "clearly",
    "gradually", "modestly", "significantly", "consistently", "noticeably",
    "appreciably", "distinctly", "measurably", "solidly", "quietly"
)

val ADVERBS_MANNER: List<String> = listOf(
    "reliably", "accurately", "consistently", "fluently", "confidently",
    "deliberately", "methodically", "carefully", "dependably", "promptly"
)

val ADVERBS_DEGREE_SOFT: List<String> = listOf(
    "slightly", "modestly", "marginally", "a little", "fractionally"
)

val CERTAINTY: Map<String, List<String>> = mapOf(
    "veryHigh" to listOf("with high precision", "with strong statistical backing", "reliably"),
    "high" to listOf("with good confidence", "solidly", "based on clear evidence"),
    "moderate" to listOf("moderately well", "within a reasonable margin", "with fair precision"),
    "low" to listOf("tentatively", "with wide uncertainty", "from limited evidence"),
    "veryLow" to listOf("very tentatively", "with very sparse data", "only provisionally")
)

val CONNECTIVES: Map<String, List<String>> = mapOf(
    "cause" to listOf("because", "since", "given that", "as"),
    "contrast" to listOf("however,", "yet", "on the other hand,", "though"),
    "addition" to listOf("moreover,", "in addition,", "alongside this,", "furthermore,"),
    "consequence" to listOf("therefore,", "as a result,", "consequently,", "so"),
    "time" to listOf("over recent sessions,", "lately,", "across recent items,", "so far,")
)

val OPENERS: Map<String, List<String>> = mapOf(
    "formal" to listOf(
        "Current assessment indicates that",
        "Available evidence shows that",
        "Based on recent observations,",
        "Performance records indicate that"
    ),
    "friendly" to listOf(
        "Here is where things stand:",
        "Looking at your recent work,",
        "A quick update on your progress:",
        "From your latest sessions,"
    ),
    "clinical" to listOf(
        "Diagnostic summary:",
        "Competency profile:",
        "Concept evaluation:",
        "Current state:"
    ),
    "exam" to listOf(
        "Exam readiness check:",
        "For your upcoming assessment,",
        "Revision priority:",
        "Test-readiness note:"
    ),
    "encouraging" to listOf(
        "Good work keeping at it:",
        "You are building real momentum:",
        "Steady effort pays off:",
        "Nice progress:"
    ),
    "none" to emptyList()
)

val CLOSERS: Map<String, List<String>> = mapOf(
    "formal" to listOf(
        "Continued periodic retrieval is recommended.",
        "Further diagnostic items will narrow the credible interval."
    ),
    "friendly" to listOf(
        "Keep up the steady pace.",
        "A short review soon will lock this in."
    ),
    "clinical" to listOf(
        "Re-evaluate after targeted discrimination items.",
        "Monitor retention trajectory over the next interval."
    ),
    "exam" to listOf(
        "Prioritise high-yield recall before test day.",
        "Schedule a timed block to verify under pressure."
    ),
    "encouraging" to listOf(
        "Every focused session moves the needle.",
        "You are on a solid track."
    ),
    "none" to emptyList()
)

// ============================================================================
// SECTION 3 — 37 GRAMMAR STRUCTURES & 16 INTENTS
// ============================================================================

data class GrammarStructure(
    val id: String,
    val category: String,
    val template: String,
    val intents: Set<String>
)

val STRUCTURES: List<GrammarStructure> = listOf(
    // Direct statements
    GrammarStructure("dir_1", "direct", "Your {concept} mastery {verb_past} from {prior_pct}% to {mastery_pct}% (+{delta_pct}%).", setOf("mastery_improved", "milestone_reached")),
    GrammarStructure("dir_2", "direct", "Your {concept} mastery {verb_past} {adverb_degree} to {mastery_pct}% across {evidence_n} items.", setOf("mastery_improved", "mastery_stable")),
    GrammarStructure("dir_3", "direct", "Mastery in {concept} {verb_past} from {prior_pct}% to {mastery_pct}% (-{abs_delta_pct}%).", setOf("mastery_declined")),
    GrammarStructure("dir_4", "direct", "Your {concept} estimate stands at {mastery_pct}% (90% CI: {ci_low}% to {ci_high}%).", setOf("mastery_stable", "uncertainty_high")),
    GrammarStructure("dir_5", "direct", "Current retrieval probability for {concept} is {retrieval_pct}%.", setOf("retrieval_recovering", "forgetting_risk", "review_scheduled")),

    // Fronted / inverted clauses
    GrammarStructure("inv_1", "inverted", "Across {evidence_n} recorded items, {concept} mastery {verb_past} to {mastery_pct}%.", setOf("mastery_improved", "mastery_stable", "milestone_reached")),
    GrammarStructure("inv_2", "inverted", "At {mastery_pct}% mastery, {concept} {verb_present} {certainty_phrase}.", setOf("mastery_stable", "milestone_reached")),
    GrammarStructure("inv_3", "inverted", "With retrieval probability now at {retrieval_pct}%, {concept} is due for {review_verb_noun} {review_hint}.", setOf("forgetting_risk", "review_scheduled")),
    GrammarStructure("inv_4", "inverted", "After {hce_count} high-confidence errors in {concept}, the model {investigate_past} a possible misconception.", setOf("high_confidence_error")),

    // Cleft sentences
    GrammarStructure("clf_1", "cleft", "What stands out in {concept} is a +{delta_pct}% {verb_noun}, bringing mastery to {mastery_pct}%.", setOf("mastery_improved", "milestone_reached")),
    GrammarStructure("clf_2", "cleft", "What needs attention in {concept} is retention: retrieval probability has slipped to {retrieval_pct}%.", setOf("forgetting_risk", "review_scheduled")),
    GrammarStructure("clf_3", "cleft", "It is {concept} that shows the clearest pattern here, with {hce_count} confident misses.", setOf("high_confidence_error")),

    // Relative clauses
    GrammarStructure("rel_1", "relative", "{concept}, which you have practised {evidence_n} times, currently sits at {mastery_pct}% mastery.", setOf("mastery_stable", "mastery_improved")),
    GrammarStructure("rel_2", "relative", "{concept}, where retrieval probability is {retrieval_pct}%, will benefit from a {review_verb_noun} {review_hint}.", setOf("forgetting_risk", "review_scheduled")),
    GrammarStructure("rel_3", "relative", "Your transfer performance in {concept}, which covers {transfer_n} novel items, sits at {transfer_pct}%.", setOf("transfer_strong", "transfer_weak")),

    // Participial clauses
    GrammarStructure("par_1", "participial", "{verb_gerund} by {delta_pct}%, your {concept} mastery now reaches {mastery_pct}%.", setOf("mastery_improved")),
    GrammarStructure("par_2", "participial", "Holding steady at {mastery_pct}%, {concept} shows consistent accuracy across {evidence_n} attempts.", setOf("mastery_stable", "streak_continuing")),
    GrammarStructure("par_3", "participial", "Having answered {evidence_n} items in {concept}, your credible interval remains {ci_width}% wide ({ci_low}% to {ci_high}%).", setOf("uncertainty_high")),

    // Existential constructions
    GrammarStructure("exi_1", "existential", "There is a clear upward trend in {concept}: mastery {verb_past} to {mastery_pct}%.", setOf("mastery_improved")),
    GrammarStructure("exi_2", "existential", "There are {hce_count} high-confidence errors on {concept}, which warrants targeted review.", setOf("high_confidence_error")),
    GrammarStructure("exi_3", "existential", "There is still wide uncertainty around {concept} ({ci_low}% to {ci_high}%) until more items are sampled.", setOf("uncertainty_high")),

    // Conditionals
    GrammarStructure("cnd_1", "conditional", "If you {review_verb_present} {concept} {review_hint}, retrieval probability should stay above your target threshold.", setOf("forgetting_risk", "review_scheduled")),
    GrammarStructure("cnd_2", "conditional", "If you add a few more items on {concept}, the {ci_width}% credible interval will narrow rapidly.", setOf("uncertainty_high")),

    // Contrasts
    GrammarStructure("con_1", "contrast", "Although your {concept} accuracy is high ({mastery_pct}%), your self-rated confidence trailed behind.", setOf("low_confidence_correct")),
    GrammarStructure("con_2", "contrast", "While core mastery in {concept} is {mastery_pct}%, transfer to novel cases is lower at {transfer_pct}%.", setOf("transfer_weak")),
    GrammarStructure("con_3", "contrast", "Your {concept} mastery dipped by {abs_delta_pct}% to {mastery_pct}%, though overall evidence ({evidence_n} items) remains solid.", setOf("mastery_declined")),

    // Parentheticals
    GrammarStructure("prt_1", "parenthetical", "Your {concept} mastery — now {mastery_pct}% ({ci_low}% to {ci_high}%) — {verb_present} {adverb_degree}.", setOf("mastery_improved", "mastery_stable")),
    GrammarStructure("prt_2", "parenthetical", "Retrieval for {concept} — currently {retrieval_pct}% — is scheduled for {review_verb_noun} {review_hint}.", setOf("review_scheduled", "forgetting_risk")),

    // Direct address
    GrammarStructure("adr_1", "address", "You answered {concept} correctly at {mastery_pct}% mastery even when your confidence was low.", setOf("low_confidence_correct")),
    GrammarStructure("adr_2", "address", "You have maintained a {streak_days}-day study streak, keeping {concept} retrieval at {retrieval_pct}%.", setOf("streak_continuing")),
    GrammarStructure("adr_3", "address", "Your {streak_days}-day streak paused, so a quick {review_verb_noun} of {concept} {review_hint} will help.", setOf("streak_broken")),

    // Connectives
    GrammarStructure("cnx_1", "connective", "{connective_time} {concept} {verb_past} to {mastery_pct}% (+{delta_pct}%).", setOf("mastery_improved")),
    GrammarStructure("cnx_2", "connective", "{connective_consequence} {concept} is queued for {review_verb_noun} {review_hint} at {retrieval_pct}% retrieval.", setOf("review_scheduled", "forgetting_risk")),

    // Brief forms
    GrammarStructure("brf_1", "brief", "{concept}: {mastery_pct}% mastery (+{delta_pct}%).", setOf("mastery_improved")),
    GrammarStructure("brf_2", "brief", "{concept}: {mastery_pct}% mastery ({ci_low}%–{ci_high}%), retrieval {retrieval_pct}%.", setOf("mastery_stable", "review_scheduled", "forgetting_risk", "uncertainty_high")),

    // Comparatives & narratives
    GrammarStructure("cmp_1", "comparative", "Transfer in {concept} ({transfer_pct}% across {transfer_n} items) matches your strong core mastery ({mastery_pct}%).", setOf("transfer_strong")),
    GrammarStructure("nar_1", "narrative", "Over {evidence_n} items in {concept}, your mastery {recover_past} to {mastery_pct}% with retrieval at {retrieval_pct}%.", setOf("retrieval_recovering", "milestone_reached"))
)

data class IntentSpec(
    val id: String,
    val requiredSlots: Set<String>,
    val deltaSign: Int? = null, // +1 positive, -1 negative, 0 near-zero, null unconstrained
    val composite: Boolean = false
)

val INTENTS: Map<String, IntentSpec> = mapOf(
    "mastery_improved" to IntentSpec("mastery_improved", setOf("concept", "mastery_pct", "prior_pct", "delta_pct"), deltaSign = 1),
    "mastery_declined" to IntentSpec("mastery_declined", setOf("concept", "mastery_pct", "prior_pct", "abs_delta_pct"), deltaSign = -1),
    "mastery_stable" to IntentSpec("mastery_stable", setOf("concept", "mastery_pct"), deltaSign = 0),
    "retrieval_recovering" to IntentSpec("retrieval_recovering", setOf("concept", "mastery_pct", "retrieval_pct")),
    "forgetting_risk" to IntentSpec("forgetting_risk", setOf("concept", "retrieval_pct", "review_hint")),
    "review_scheduled" to IntentSpec("review_scheduled", setOf("concept", "retrieval_pct", "review_hint")),
    "high_confidence_error" to IntentSpec("high_confidence_error", setOf("concept", "hce_count")),
    "low_confidence_correct" to IntentSpec("low_confidence_correct", setOf("concept", "mastery_pct")),
    "transfer_strong" to IntentSpec("transfer_strong", setOf("concept", "transfer_pct", "transfer_n", "mastery_pct")),
    "transfer_weak" to IntentSpec("transfer_weak", setOf("concept", "transfer_pct", "mastery_pct")),
    "milestone_reached" to IntentSpec("milestone_reached", setOf("concept", "mastery_pct")),
    "streak_continuing" to IntentSpec("streak_continuing", setOf("concept", "streak_days", "retrieval_pct")),
    "streak_broken" to IntentSpec("streak_broken", setOf("concept", "streak_days", "review_hint")),
    "session_summary" to IntentSpec("session_summary", emptySet(), composite = true),
    "no_data" to IntentSpec("no_data", emptySet(), composite = true),
    "uncertainty_high" to IntentSpec("uncertainty_high", setOf("concept", "mastery_pct", "ci_low", "ci_high", "ci_width"))
)

// ============================================================================
// SECTION 4 — SLOT COMPUTATION, ANTI-REPEAT & TRUTHFULNESS GUARDS
// ============================================================================

data class NarrativeContext(
    val priorMastery: Double? = null,
    val reviewInDays: Double? = null,
    val streakDays: Int? = null,
    val eventId: String? = null,
    val hourBucket: Long? = null,
    val counter: Int = 0
)

data class SessionSummaryInput(
    val questionsAnswered: Int = 0,
    val accuracyPct: Int? = null,
    val conceptsCovered: Int = 0,
    val topConcept: String? = null,
    val dueCount: Int = 0
)

data class NarrationSlots(
    val strings: Map<String, String>,
    val numericValues: List<Double>,
    val deltaPct: Int,
    val confidenceObserved: Boolean
)

fun prettifyConcept(conceptId: String): String {
    val parts = conceptId.split("::")
    val topic = parts.getOrNull(1) ?: parts.getOrNull(0) ?: conceptId
    return topic.replace('_', ' ').replace('-', ' ').trim()
        .split(Regex("\\s+"))
        .joinToString(" ") { w -> w.replaceFirstChar { it.titlecase() } }
}

fun humanizeReview(days: Double?): String {
    if (days == null || !days.isFinite()) return "soon"
    return when {
        days <= 1.0 -> "within 1 day"
        days < 7.0 -> "in ${days.roundToInt()} days"
        days < 14.0 -> "in 1 week"
        else -> "in ${(days / 7.0).roundToInt()} weeks"
    }
}

fun classifyCertainty(s: ConceptSnapshot): String {
    val width = s.mastery.ci90[1] - s.mastery.ci90[0]
    val n = s.mastery.evidenceCount
    return when {
        width < 0.10 && n >= 20 -> "veryHigh"
        width < 0.20 && n >= 8 -> "high"
        width < 0.35 && n >= 3 -> "moderate"
        width < 0.55 -> "low"
        else -> "veryLow"
    }
}

private fun <T> pickFrom(list: List<T>, rng: () -> Double): T =
    list[min(list.size - 1, floor(rng() * list.size).toInt())]

fun computeSlots(
    snapshot: ConceptSnapshot,
    ctx: NarrativeContext,
    rng: () -> Double
): NarrationSlots {
    val masteryPct = (snapshot.mastery.p * 100.0).roundToInt()
    val priorP = ctx.priorMastery ?: snapshot.mastery.p
    val priorPct = (priorP * 100.0).roundToInt()
    val deltaPct = masteryPct - priorPct
    val absDeltaPct = abs(deltaPct)
    val retrievalPct = (snapshot.retrieval.pNow * 100.0).roundToInt()
    val ciLow = (snapshot.mastery.ci90[0] * 100.0).roundToInt()
    val ciHigh = (snapshot.mastery.ci90[1] * 100.0).roundToInt()
    val ciWidth = max(1, ciHigh - ciLow)
    val evidenceN = snapshot.mastery.evidenceCount
    val hceCount = snapshot.misconceptions.consecutiveHighConfidenceErrors
    val transferPct = snapshot.transfer.p?.let { (it * 100.0).roundToInt() }
    val transferN = snapshot.transfer.count
    val streakDays = ctx.streakDays ?: 0
    val reviewDays = ctx.reviewInDays ?: snapshot.retrieval.predictedHalfLifeDays
    val reviewHint = humanizeReview(reviewDays)

    val primaryPoolKey = when {
        deltaPct > 0 -> "improve"
        deltaPct < 0 -> "decline"
        else -> "stable"
    }
    val primaryVerb = pickFrom(VERBS.getValue(primaryPoolKey), rng)
    val reviewVerb = pickFrom(VERBS.getValue("review"), rng)
    val investigateVerb = pickFrom(VERBS.getValue("investigate"), rng)
    val recoverVerb = pickFrom(VERBS.getValue("recover"), rng)

    val certaintyBand = classifyCertainty(snapshot)
    val certaintyPhrase = pickFrom(CERTAINTY.getValue(certaintyBand), rng)
    val adverbDegree = if (absDeltaPct <= 3) {
        pickFrom(ADVERBS_DEGREE_SOFT, rng)
    } else {
        pickFrom(ADVERBS_DEGREE, rng)
    }

    val map = LinkedHashMap<String, String>()
    map["concept"] = prettifyConcept(snapshot.conceptId)
    map["subject"] = prettifyConcept(snapshot.subject)
    map["mastery_pct"] = masteryPct.toString()
    map["prior_pct"] = priorPct.toString()
    map["delta_pct"] = deltaPct.toString()
    map["abs_delta_pct"] = absDeltaPct.toString()
    map["retrieval_pct"] = retrievalPct.toString()
    map["ci_low"] = ciLow.toString()
    map["ci_high"] = ciHigh.toString()
    map["ci_width"] = ciWidth.toString()
    map["evidence_n"] = evidenceN.toString()
    map["hce_count"] = hceCount.toString()
    if (transferPct != null) map["transfer_pct"] = transferPct.toString()
    map["transfer_n"] = transferN.toString()
    map["streak_days"] = streakDays.toString()
    map["review_hint"] = reviewHint

    map["verb_past"] = primaryVerb.past
    map["verb_present"] = primaryVerb.present
    map["verb_gerund"] = primaryVerb.gerund.replaceFirstChar { it.titlecase() }
    map["verb_noun"] = primaryVerb.noun

    map["review_verb_past"] = reviewVerb.past
    map["review_verb_present"] = reviewVerb.present
    map["review_verb_noun"] = reviewVerb.noun

    map["investigate_past"] = investigateVerb.past
    map["recover_past"] = recoverVerb.past

    map["adverb_degree"] = adverbDegree
    map["adverb_manner"] = pickFrom(ADVERBS_MANNER, rng)
    map["certainty_phrase"] = certaintyPhrase
    map["connective_time"] = pickFrom(CONNECTIVES.getValue("time"), rng).replaceFirstChar { it.titlecase() }
    map["connective_consequence"] = pickFrom(CONNECTIVES.getValue("consequence"), rng).replaceFirstChar { it.titlecase() }

    val numericValues = mutableListOf(
        masteryPct.toDouble(),
        priorPct.toDouble(),
        deltaPct.toDouble(),
        absDeltaPct.toDouble(),
        retrievalPct.toDouble(),
        ciLow.toDouble(),
        ciHigh.toDouble(),
        ciWidth.toDouble(),
        evidenceN.toDouble(),
        hceCount.toDouble(),
        transferN.toDouble(),
        streakDays.toDouble(),
        90.0, // 90% CI label
        1.0   // "within 1 day" / "in 1 week"
    )
    if (transferPct != null) numericValues.add(transferPct.toDouble())
    if (reviewDays != null && reviewDays.isFinite()) {
        numericValues.add(reviewDays.roundToInt().toDouble())
        numericValues.add((reviewDays / 7.0).roundToInt().toDouble())
    }

    return NarrationSlots(
        strings = map,
        numericValues = numericValues,
        deltaPct = deltaPct,
        confidenceObserved = snapshot.metacognitive.confidenceObserved
    )
}

/** FIFO per-(intent, register) anti-repetition tracker. */
class RecentUseTracker(private val maxPerIntent: Int = 15) {
    private val history = LinkedHashMap<String, LinkedHashSet<String>>()

    fun has(intent: String, register: String, structureId: String): Boolean =
        history["$intent|$register"]?.contains(structureId) == true

    fun record(intent: String, register: String, structureId: String) {
        val key = "$intent|$register"
        val set = history.getOrPut(key) { LinkedHashSet() }
        set.remove(structureId)
        set.add(structureId)
        while (set.size > maxPerIntent) {
            val first = set.first()
            set.remove(first)
        }
    }

    fun clear() = history.clear()
}

fun buildSeededRng(
    conceptId: String,
    register: String,
    intent: String,
    ctx: NarrativeContext
): () -> Double {
    val hourBucket = ctx.hourBucket ?: (System.currentTimeMillis() / 3_600_000L)
    val seedStr = listOf(
        ctx.eventId ?: "",
        conceptId,
        MedVixNarratorConstants.NARRATOR_VERSION,
        register,
        intent,
        hourBucket.toString(),
        ctx.counter.toString()
    ).joinToString("|")
    return mulberry32(hash32(seedStr))
}

private fun <T> shuffleDeterministic(items: List<T>, rng: () -> Double): List<T> {
    val arr = items.toMutableList()
    for (i in arr.size - 1 downTo 1) {
        val j = floor(rng() * (i + 1)).toInt()
        val tmp = arr[i]
        arr[i] = arr[j]
        arr[j] = tmp
    }
    return arr
}

/** Truthfulness guard: rejects any rendered number not within ±1 of an input slot value. */
fun containsHallucinatedNumber(text: String, allowedNumbers: List<Double>): Boolean {
    val matches = Regex("-?\\d+(?:\\.\\d+)?").findAll(text)
    for (m in matches) {
        val v = m.value.toDoubleOrNull() ?: continue
        val ok = allowedNumbers.any { allowed -> abs(allowed - v) <= 1.0001 }
        if (!ok) return true
    }
    return false
}

fun intentConsistentWithSlots(intent: String, slots: NarrationSlots): Boolean {
    val spec = INTENTS[intent] ?: return false
    if (spec.deltaSign == 1 && slots.deltaPct <= 0) return false
    if (spec.deltaSign == -1 && slots.deltaPct >= 0) return false
    if (intent == "high_confidence_error" && !slots.confidenceObserved) return false
    if (intent == "low_confidence_correct" && !slots.confidenceObserved) return false
    return true
}

private fun fillTemplate(template: String, slotMap: Map<String, String>): String? {
    var out = template
    val placeholders = Regex("\\{([a-z0-9_]+)\\}").findAll(template).map { it.groupValues[1] }.toSet()
    for (key in placeholders) {
        val value = slotMap[key] ?: return null
        out = out.replace("{$key}", value)
    }
    return out
}

// ============================================================================
// SECTION 5 — PUBLIC FACADE & SELF-TESTS
// ============================================================================

class MedVixNarrator(
    val defaultRegister: String = "friendly"
) {
    private val tracker = RecentUseTracker(maxPerIntent = 15)
    private var callCounter = 0

    fun availableIntents(): List<String> = INTENTS.keys.toList()
    fun availableRegisters(): List<String> = REGISTERS.keys.toList()
    fun structureCount(): Int = STRUCTURES.size

    fun verbCombinationCount(): Int {
        var total = 0
        for (pool in VERBS.values) total += pool.size
        return total * ADVERBS_DEGREE.size * ADVERBS_MANNER.size
    }

    /** Automatically selects the highest-priority truthful intent for a snapshot. */
    fun autoIntent(snapshot: ConceptSnapshot, priorMastery: Double? = null): String {
        val ciWidth = snapshot.mastery.ci90[1] - snapshot.mastery.ci90[0]
        val delta = if (priorMastery != null) snapshot.mastery.p - priorMastery else 0.0

        return when {
            snapshot.misconceptions.flagged && snapshot.metacognitive.confidenceObserved -> "high_confidence_error"
            snapshot.retrieval.pNow < 0.60 -> "forgetting_risk"
            ciWidth > 0.40 && snapshot.mastery.evidenceCount < 5 -> "uncertainty_high"
            delta > 0.03 -> "mastery_improved"
            delta < -0.03 -> "mastery_declined"
            snapshot.metacognitive.confidenceObserved && snapshot.retrieval.pNow > 0.85 -> "low_confidence_correct"
            snapshot.mastery.p > 0.90 -> "milestone_reached"
            else -> "mastery_stable"
        }
    }

    /** Core narration entry point with register styling, anti-repeat, and hallucination checks. */
    fun explain(
        snapshot: ConceptSnapshot,
        intent: String? = null,
        register: String = defaultRegister,
        context: NarrativeContext = NarrativeContext()
    ): String {
        val reg = REGISTERS[register] ?: REGISTERS.getValue("friendly")
        val resolvedIntent = intent ?: autoIntent(snapshot, context.priorMastery)
        val effectiveCtx = context.copy(counter = if (context.counter != 0) context.counter else ++callCounter)
        val rng = buildSeededRng(snapshot.conceptId, reg.id, resolvedIntent, effectiveCtx)

        if (resolvedIntent == "no_data") {
            return applyContractions(composeNoData(reg), reg.contractions)
        }

        val slots = computeSlots(snapshot, effectiveCtx, rng)
        val safeIntent = if (intentConsistentWithSlots(resolvedIntent, slots)) {
            resolvedIntent
        } else {
            "mastery_stable"
        }

        val matching = STRUCTURES.filter { safeIntent in it.intents }
        val candidates = matching.ifEmpty { STRUCTURES }
        val shuffled = shuffleDeterministic(candidates, rng)

        // First pass: avoid recently used structures for (intent, register).
        val fresh = shuffled.filterNot { tracker.has(safeIntent, reg.id, it.id) }
        val ordered = fresh + shuffled.filter { tracker.has(safeIntent, reg.id, it.id) }

        for (struct in ordered) {
            val core = fillTemplate(struct.template, slots.strings) ?: continue
            if (containsHallucinatedNumber(core, slots.numericValues)) continue
            tracker.record(safeIntent, reg.id, struct.id)

            val full = decorateWithRegister(core, reg, rng)
            return applyContractions(full, reg.contractions)
        }

        // Deterministic fallback guaranteed to match slots.
        val fallback = "${slots.strings["concept"]} mastery is ${slots.strings["mastery_pct"]}% " +
            "across ${slots.strings["evidence_n"]} items."
        return applyContractions(fallback, reg.contractions)
    }

    fun describeState(
        snapshot: ConceptSnapshot,
        register: String = defaultRegister,
        context: NarrativeContext = NarrativeContext()
    ): String = explain(snapshot, intent = null, register = register, context = context)

    fun explainMasteryChange(
        snapshot: ConceptSnapshot,
        priorMastery: Double,
        register: String = defaultRegister
    ): String {
        val ctx = NarrativeContext(priorMastery = priorMastery)
        val intent = autoIntent(snapshot, priorMastery)
        return explain(snapshot, intent = intent, register = register, context = ctx)
    }

    fun describeSession(
        summary: SessionSummaryInput,
        register: String = defaultRegister
    ): String {
        val reg = REGISTERS[register] ?: REGISTERS.getValue("friendly")
        if (summary.questionsAnswered <= 0) {
            return applyContractions(composeNoData(reg), reg.contractions)
        }
        val parts = mutableListOf<String>()
        parts.add("You completed ${summary.questionsAnswered} questions across ${max(1, summary.conceptsCovered)} concepts.")
        if (summary.accuracyPct != null) {
            parts.add("Session accuracy was ${summary.accuracyPct}%.")
        }
        if (!summary.topConcept.isNullOrBlank()) {
            parts.add("Primary focus was ${prettifyConcept(summary.topConcept)}.")
        }
        if (summary.dueCount > 0) {
            parts.add("${summary.dueCount} concepts remain due for spaced retrieval.")
        }
        val allowed = listOfNotNull(
            summary.questionsAnswered.toDouble(),
            max(1, summary.conceptsCovered).toDouble(),
            summary.accuracyPct?.toDouble(),
            summary.dueCount.toDouble()
        )
        val joined = parts.joinToString(" ")
        if (containsHallucinatedNumber(joined, allowed)) {
            return applyContractions("Session complete: ${summary.questionsAnswered} items recorded.", reg.contractions)
        }
        return applyContractions(joined, reg.contractions)
    }

    fun explainBatch(
        snapshots: List<ConceptSnapshot>,
        register: String = defaultRegister
    ): Map<String, String> = snapshots.associate { it.conceptId to describeState(it, register) }

    private fun composeNoData(reg: RegisterProfile): String {
        return when (reg.id) {
            "clinical" -> "Insufficient observation history. Complete a diagnostic item set to initialize concept estimates."
            "brief" -> "No attempts recorded yet. Start a practice set."
            else -> "No practice attempts are recorded yet. Complete a short diagnostic session to build your mastery profile."
        }
    }

    private fun decorateWithRegister(core: String, reg: RegisterProfile, rng: () -> Double): String {
        if (reg.id == "brief") return core
        val openers = OPENERS[reg.openerKey].orEmpty()
        val opener = if (openers.isNotEmpty() && rng() < 0.45) {
            val op = pickFrom(openers, rng)
            val loweredCore = if (op.endsWith(":")) core else core.replaceFirstChar { it.lowercase() }
            "$op $loweredCore"
        } else {
            core
        }
        return opener
    }

    // ==================== SELF-TESTS (9 TESTS) ====================

    companion object {
        data class NarratorTestResult(
            val name: String,
            val pass: Boolean,
            val detail: String? = null
        )

        data class NarratorSuiteReport(
            val passed: Int,
            val failed: Int,
            val total: Int,
            val results: List<NarratorTestResult>
        )

        fun runNarratorTests(): NarratorSuiteReport {
            val results = mutableListOf<NarratorTestResult>()

            fun test(name: String, block: () -> Pair<Boolean, String?>) {
                try {
                    val (ok, detail) = block()
                    results.add(NarratorTestResult(name, ok, if (ok) null else detail))
                } catch (e: Exception) {
                    results.add(NarratorTestResult(name, false, "threw: ${e.message}"))
                }
            }

            fun sampleSnapshot(
                p: Double = 0.74,
                pNow: Double = 0.68,
                n: Int = 12,
                confObs: Boolean = false,
                hce: Int = 0
            ): ConceptSnapshot = ConceptSnapshot(
                conceptId = "anatomy::brachial_plexus",
                subject = "anatomy",
                topic = "brachial_plexus",
                mastery = MasterySnapshot(p, 0.01, listOf(max(0.05, p - 0.12), min(0.99, p + 0.12)), n, 1_700_000_000L, 1_700_000_000L),
                retrieval = RetrievalSnapshot(pNow, 0.4, 9.0),
                delayedRetention = DelayedRetentionSnapshot(0.60, 0.45),
                transfer = TransferSnapshot(null, 0, null),
                metacognitive = MetacognitiveSnapshot(confidenceObserved = confObs),
                misconceptions = MisconceptionReport(flagged = hce >= 2, consecutiveHighConfidenceErrors = hce, confidenceObserved = confObs),
                itemLevel = ItemLevelSnapshot(n)
            )

            test("structure_count_at_least_35") {
                val n = MedVixNarrator()
                (n.structureCount() >= 35) to "count=${n.structureCount()}"
            }

            test("verb_combinations_rich") {
                val n = MedVixNarrator()
                (n.verbCombinationCount() >= 5000) to "combos=${n.verbCombinationCount()}"
            }

            test("output_diversity_across_calls") {
                val n = MedVixNarrator()
                val snap = sampleSnapshot()
                val outputs = (1..6).map { idx ->
                    n.explain(snap, intent = "mastery_improved", context = NarrativeContext(priorMastery = 0.55, counter = idx))
                }.toSet()
                (outputs.size >= 3) to "unique=${outputs.size}"
            }

            test("zero_hallucinated_numbers") {
                val n = MedVixNarrator()
                val snap = sampleSnapshot(p = 0.72, pNow = 0.64, n = 9)
                val rng = mulberry32(123u)
                val slots = computeSlots(snap, NarrativeContext(priorMastery = 0.60), rng)
                val text = n.explain(snap, intent = "mastery_improved", context = NarrativeContext(priorMastery = 0.60))
                (!containsHallucinatedNumber(text, slots.numericValues)) to "text=$text"
            }

            test("delta_guard_prevents_false_improvement") {
                val n = MedVixNarrator()
                val snap = sampleSnapshot(p = 0.50)
                val text = n.explain(snap, intent = "mastery_improved", context = NarrativeContext(priorMastery = 0.70))
                (!text.contains("+")) to "text=$text"
            }

            test("anti_repeat_tracker_rotates_templates") {
                val tracker = RecentUseTracker(maxPerIntent = 3)
                tracker.record("mastery_stable", "friendly", "dir_4")
                val ok = tracker.has("mastery_stable", "friendly", "dir_4") &&
                    !tracker.has("mastery_stable", "formal", "dir_4")
                ok to "tracker scoping failed"
            }

            test("unobserved_confidence_never_flags_hce") {
                val n = MedVixNarrator()
                val snap = sampleSnapshot(confObs = false, hce = 3)
                val intent = n.autoIntent(snap)
                (intent != "high_confidence_error") to "intent=$intent"
            }

            test("register_differentiation_formal_vs_friendly") {
                val n = MedVixNarrator()
                val snap = sampleSnapshot()
                val formal = n.explain(snap, intent = "mastery_stable", register = "formal", context = NarrativeContext(counter = 1))
                val brief = n.explain(snap, intent = "mastery_stable", register = "brief", context = NarrativeContext(counter = 1))
                (formal != brief) to "formal=$formal brief=$brief"
            }

            test("contraction_toggle_accurate") {
                val expanded = applyContractions("You're doing well and it's clear.", contractions = false)
                val contracted = applyContractions(expanded, contractions = true)
                val ok = expanded == "You are doing well and it is clear." &&
                    contracted == "You're doing well and it's clear."
                ok to "expanded=$expanded contracted=$contracted"
            }

            val passed = results.count { it.pass }
            return NarratorSuiteReport(
                passed = passed,
                failed = results.size - passed,
                total = results.size,
                results = results
            )
        }
    }
}