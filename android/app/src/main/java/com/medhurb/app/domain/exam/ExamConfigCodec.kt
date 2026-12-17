package com.medhurb.app.domain.exam

import com.medhurb.app.data.repository.QuestionRepository.ExamQuestion
import com.medhurb.app.data.repository.QuestionRepository.QuestionOption
import com.medhurb.app.domain.intelligence.hash32
import com.medhurb.app.domain.intelligence.mulberry32
import kotlinx.serialization.Serializable
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.SecureRandom
import java.util.Locale

/**
 * ============================================================================
 * ExamConfig & Binary Base64URL Codec (`exam-settings.js` v0x01 Parity)
 * ============================================================================
 * Encodes and decodes self-contained challenge/shared exam configurations into
 * compact URL-safe Base64URL strings without requiring a server topic map.
 *
 * Binary Wire Layout (Big-Endian, Version 0x01):
 *   [0]       uint8   version = 0x01
 *   [1]       uint8   subjectByteLength
 *   [2..S]    bytes   subject UTF-8
 *   [S+1]     uint8   topicCount
 *   repeated topicCount times:
 *             uint8   topicByteLength
 *             bytes   topic UTF-8
 *   next 1    uint8   questionCount
 *   next 1    uint8   difficulty (0 = easy, 1 = mixed, 2 = hard)
 *   next 4    uint32  seedInt (big-endian hex seed)
 *   next 1    uint8   timingMode (1 = fixed, 0 = adaptive)
 *   next 1    uint8   cycle
 *   next 1    uint8   flags bitmask:
 *                       bit 0 (1)  = isChallenge
 *                       bit 1 (2)  = preventCopyPaste
 *                       bit 2 (4)  = autoSave
 *                       bit 3 (8)  = detectTabSwitch
 *                       bit 4 (16) = breakAfter > 0 (decodes to 25)
 */
@Serializable
data class ExamConfig(
    val mode: String = "standard", // "standard" | "revision" | "challenge" | "shared"
    val subject: String = "",
    val topics: List<String> = emptyList(),
    val questionCount: Int = 20,
    val difficulty: String = "mixed", // "easy" | "mixed" | "hard"
    val timingMode: String = "adaptive", // "adaptive" | "fixed" | "none"
    val fixedTimePerQuestionSec: Int = 30,
    val preventCopyPaste: Boolean = true,
    val autoSave: Boolean = true,
    val detectTabSwitch: Boolean = true,
    val breakAfter: Int = 0,
    val seed: String = ExamConfigCodec.generateSeedHex(),
    val cycle: Int = 1,
    val isChallenge: Boolean = false,
    val challengeId: String? = null,
    val challengeCode: String? = null,
    val opponent: ChallengeOpponent? = null,
    val lobbyAvgPR: Double = 0.5,
    val opponentRating: Double = 100.0,
    // Adaptive engine flags (when adaptive == true)
    val adaptive: Boolean = false,
    val engineMode: String? = null,
    val timeBudgetSec: Int? = null,
    val excludeIds: List<String> = emptyList()
)

@Serializable
data class ChallengeOpponent(
    val userId: String = "",
    val name: String = "Opponent",
    val rating: Double = 100.0
)

object ExamConfigCodec {

    private const val PROTOCOL_VERSION: Int = 0x01
    private const val BASE64URL_ALPHABET =
        "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_"

    /** Generates an 8-character uppercase hex seed (e.g., `"A3F91C04"`). */
    fun generateSeedHex(): String {
        val value = SecureRandom().nextInt()
        return String.format(Locale.US, "%08X", value)
    }

    /**
     * Encodes [config] into the exact `0x01` Base64URL blob compatible with
     * `encodeExamConfig` in `exam-settings.js`.
     */
    fun encode(config: ExamConfig): String {
        val subjectBytes = config.subject.toByteArray(Charsets.UTF_8)
        require(subjectBytes.size <= 255) { "Subject name too long (${subjectBytes.size} bytes)" }

        val topicList = config.topics
        require(topicList.size <= 255) { "Too many topics (${topicList.size})" }

        val out = ByteArrayOutputStream()
        out.write(PROTOCOL_VERSION)
        out.write(subjectBytes.size)
        out.write(subjectBytes)

        out.write(topicList.size)
        for (topic in topicList) {
            val tBytes = topic.toByteArray(Charsets.UTF_8)
            require(tBytes.size <= 255) { "Topic name too long: $topic" }
            out.write(tBytes.size)
            out.write(tBytes)
        }

        val qCount = config.questionCount.coerceIn(1, 255)
        out.write(qCount)

        val diffVal = when (config.difficulty.trim().lowercase(Locale.US)) {
            "easy" -> 0
            "hard" -> 2
            else -> 1 // mixed
        }
        out.write(diffVal)

        val cleanSeed = config.seed.trim().ifBlank { generateSeedHex() }
        val seedLong = cleanSeed.take(8).toLongOrNull(16)
            ?: (cleanSeed.hashCode().toLong() and 0xFFFFFFFFL)
        val seedBuf = ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN).putInt(seedLong.toInt())
        out.write(seedBuf.array())

        val timingVal = if (config.timingMode.equals("fixed", ignoreCase = true)) 1 else 0
        out.write(timingVal)

        val cycleVal = config.cycle.coerceIn(1, 255)
        out.write(cycleVal)

        var flags = 0
        if (config.isChallenge || config.mode.equals("challenge", ignoreCase = true)) flags = flags or 1
        if (config.preventCopyPaste) flags = flags or 2
        if (config.autoSave) flags = flags or 4
        if (config.detectTabSwitch) flags = flags or 8
        if (config.breakAfter > 0) flags = flags or 16
        out.write(flags)

        return base64urlEncode(out.toByteArray())
    }

    /**
     * Decodes a `0x01` Base64URL blob produced by either Android or Web into
     * an [ExamConfig] with identical `subject`, `topics`, `seed`, and `cycle`.
     */
    fun decode(blob: String): ExamConfig {
        val clean = blob.trim()
        require(clean.isNotEmpty()) { "Empty exam config blob" }
        val bytes = base64urlDecode(clean)
        require(bytes.size >= 11) { "Truncated exam config blob (${bytes.size} bytes)" }

        var off = 0
        val version = bytes[off++].toInt() and 0xFF
        require(version == PROTOCOL_VERSION) { "Unsupported blob version: $version" }

        val subjectLen = bytes[off++].toInt() and 0xFF
        require(off + subjectLen <= bytes.size) { "Corrupt subject length in blob" }
        val subject = String(bytes, off, subjectLen, Charsets.UTF_8)
        off += subjectLen

        require(off < bytes.size) { "Missing topic count in blob" }
        val topicCount = bytes[off++].toInt() and 0xFF
        val topics = ArrayList<String>(topicCount)
        for (i in 0 until topicCount) {
            require(off < bytes.size) { "Missing topic length at index $i" }
            val tLen = bytes[off++].toInt() and 0xFF
            require(off + tLen <= bytes.size) { "Corrupt topic length at index $i" }
            topics.add(String(bytes, off, tLen, Charsets.UTF_8))
            off += tLen
        }

        require(off + 9 <= bytes.size) { "Truncated trailer in exam config blob" }
        val questionCount = bytes[off++].toInt() and 0xFF
        val diffVal = bytes[off++].toInt() and 0xFF
        val difficulty = when (diffVal) {
            0 -> "easy"
            2 -> "hard"
            else -> "mixed"
        }

        val seedInt = ByteBuffer.wrap(bytes, off, 4).order(ByteOrder.BIG_ENDIAN).int
        off += 4
        val seedHex = String.format(Locale.US, "%08X", seedInt)

        val timingVal = bytes[off++].toInt() and 0xFF
        val timingMode = if (timingVal == 1) "fixed" else "adaptive"

        val cycle = (bytes[off++].toInt() and 0xFF).coerceAtLeast(1)
        val flags = bytes[off++].toInt() and 0xFF

        val isChallenge = (flags and 1) != 0
        val preventCopyPaste = (flags and 2) != 0
        val autoSave = (flags and 4) != 0
        val detectTabSwitch = (flags and 8) != 0
        val breakAfter = if ((flags and 16) != 0) 25 else 0

        return ExamConfig(
            mode = if (isChallenge) "challenge" else "standard",
            subject = subject,
            topics = topics,
            questionCount = questionCount.coerceAtLeast(1),
            difficulty = difficulty,
            timingMode = timingMode,
            preventCopyPaste = preventCopyPaste,
            autoSave = autoSave,
            detectTabSwitch = detectTabSwitch,
            breakAfter = breakAfter,
            seed = seedHex,
            cycle = cycle,
            isChallenge = isChallenge
        )
    }

    private fun base64urlEncode(bytes: ByteArray): String {
        val sb = StringBuilder(((bytes.size + 2) / 3) * 4)
        var i = 0
        while (i < bytes.size) {
            val a = bytes[i].toInt() and 0xFF
            val b = if (i + 1 < bytes.size) bytes[i + 1].toInt() and 0xFF else 0
            val c = if (i + 2 < bytes.size) bytes[i + 2].toInt() and 0xFF else 0

            sb.append(BASE64URL_ALPHABET[a ushr 2])
            sb.append(BASE64URL_ALPHABET[((a and 3) shl 4) or (b ushr 4)])
            sb.append(BASE64URL_ALPHABET[((b and 15) shl 2) or (c ushr 6)])
            sb.append(BASE64URL_ALPHABET[c and 63])
            i += 3
        }
        return sb.toString()
    }

    private fun base64urlDecode(input: String): ByteArray {
        val padded = buildString(input.length + 4) {
            append(input)
            while (length % 4 != 0) append('A')
        }
        val out = ByteArray((padded.length / 4) * 3)
        var outIdx = 0
        var i = 0
        while (i < padded.length) {
            val a = BASE64URL_ALPHABET.indexOf(padded[i]).coerceAtLeast(0)
            val b = BASE64URL_ALPHABET.indexOf(padded[i + 1]).coerceAtLeast(0)
            val c = BASE64URL_ALPHABET.indexOf(padded[i + 2]).coerceAtLeast(0)
            val d = BASE64URL_ALPHABET.indexOf(padded[i + 3]).coerceAtLeast(0)

            out[outIdx++] = ((a shl 2) or (b ushr 4)).toByte()
            out[outIdx++] = (((b and 15) shl 4) or (c ushr 2)).toByte()
            out[outIdx++] = (((c and 3) shl 6) or d).toByte()
            i += 4
        }
        return out
    }
}

/**
 * ============================================================================
 * DeterministicExamEngine — Exact 1=1 Question & Option Shuffling Engine
 * ============================================================================
 * Guarantees that any two users sharing an [ExamConfig] (`seed` + `cycle`),
 * such as Challenge or Shared Exam opponents, receive:
 *  1. The **exact same questions** in the **exact same sequence**
 *     (`Q[0] == Q[0]`, `Q[1] == Q[1]`, ..., `Q[n-1] == Q[n-1]`).
 *  2. The **exact same shuffled option positions** for every single question
 *     (`Option A == Option A`, `Option B == Option B`, etc. — `1 = 1`),
 *     independent of SQLite row order or device clock.
 */
object DeterministicExamEngine {

    data class ExactExamBundle(
        val seed: String,
        val cycle: Int,
        val questions: List<ExamQuestion>,
        val parityFingerprint: String
    )

    /**
     * Builds a deterministic 1=1 exam from [rawPool] using [config.seed] and
     * [config.cycle].
     */
    fun buildExactExam(
        rawPool: List<ExamQuestion>,
        config: ExamConfig
    ): ExactExamBundle {
        val seed = config.seed.trim().ifBlank { "00000000" }.uppercase(Locale.US)
        val cycle = config.cycle.coerceAtLeast(1)

        // 1. Canonicalize pool order by question ID first so SQLite row order
        //    can never cause drift between two devices.
        val excludeSet = config.excludeIds.toHashSet()
        var canonicalPool = rawPool
            .filterNot { it.id in excludeSet }
            .distinctBy { it.id }
            .sortedBy { it.id }

        val diffFiltered = when (config.difficulty.trim().lowercase(Locale.US)) {
            "easy" -> canonicalPool.filter { it.difficulty in 1..2 }
            "hard" -> canonicalPool.filter { it.difficulty in 4..5 }
            else -> canonicalPool
        }
        if (diffFiltered.isNotEmpty()) {
            canonicalPool = diffFiltered
        }

        // 2. Deterministically shuffle & select exact N questions via mulberry32
        val questionRng = mulberry32(hash32("medvix:exam:q:$seed:$cycle"))
        val selectedQuestions = fisherYatesMulberry(canonicalPool, questionRng)
            .take(config.questionCount.coerceAtLeast(1))

        // 3. Deterministically shuffle each question's options so Option 1 = Option 1
        //    on both users' screens, and update `correct` letter to match new index.
        val finalQuestions = selectedQuestions.mapIndexed { qIdx, q ->
            shuffleOptionsExact(q, seed = seed, cycle = cycle, questionIndex = qIdx)
        }

        val fingerprint = computeParityFingerprint(seed, cycle, finalQuestions)
        return ExactExamBundle(
            seed = seed,
            cycle = cycle,
            questions = finalQuestions,
            parityFingerprint = fingerprint
        )
    }

    /**
     * Shuffles a single question's options deterministically using
     * `mulberry32(hash32("medvix:exam:opt:$seed:$cycle:${question.id}:$questionIndex"))`
     * and recalculates the resulting `correct` option letter (`A`..`E`).
     */
    fun shuffleOptionsExact(
        question: ExamQuestion,
        seed: String,
        cycle: Int,
        questionIndex: Int
    ): ExamQuestion {
        if (question.options.size <= 1) return question

        // Ensure at least one option has `isCorrect == true` before shuffling
        val normalizedOptions = if (question.options.any { it.isCorrect }) {
            question.options
        } else {
            val origCorrectIdx = (question.correct.uppercase(Locale.US).firstOrNull()?.code ?: 'A'.code) - 'A'.code
            question.options.mapIndexed { idx, opt ->
                opt.copy(isCorrect = (idx == origCorrectIdx))
            }
        }

        val optRng = mulberry32(
            hash32("medvix:exam:opt:${seed.uppercase(Locale.US)}:$cycle:${question.id}:$questionIndex")
        )
        val shuffledOptions: List<QuestionOption> = fisherYatesMulberry(normalizedOptions, optRng)

        val newCorrectIdx = shuffledOptions.indexOfFirst { it.isCorrect }.coerceAtLeast(0)
        val newCorrectLetter = ('A'.code + newCorrectIdx).toChar().toString()

        return question.copy(
            options = shuffledOptions,
            correct = newCorrectLetter
        )
    }

    /**
     * Produces a deterministic 8-hex-char fingerprint proving that two devices
     * assembled the exact same question IDs and exact same option permutations.
     */
    fun computeParityFingerprint(
        seed: String,
        cycle: Int,
        questions: List<ExamQuestion>
    ): String {
        val signature = buildString {
            append(seed.uppercase(Locale.US)).append(':').append(cycle).append('|')
            for (q in questions) {
                append(q.id).append('[')
                q.options.forEachIndexed { idx, opt ->
                    if (idx > 0) append(',')
                    append(opt.text.hashCode())
                }
                append("];")
            }
        }
        val hash = hash32(signature)
        return String.format(Locale.US, "%08X", hash)
    }

    private fun <T> fisherYatesMulberry(items: List<T>, rng: () -> Double): List<T> {
        val list = items.toMutableList()
        for (i in list.size - 1 downTo 1) {
            val j = (rng() * (i + 1)).toInt().coerceIn(0, i)
            val tmp = list[i]
            list[i] = list[j]
            list[j] = tmp
        }
        return list
    }
}