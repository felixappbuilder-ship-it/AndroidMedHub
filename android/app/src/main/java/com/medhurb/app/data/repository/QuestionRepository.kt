package com.medhurb.app.data.repository

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import com.medhurb.app.data.local.dao.AnalyticsDao
import com.medhurb.app.data.local.dao.FileMetaDao
import com.medhurb.app.data.local.dao.QuestionDao
import com.medhurb.app.data.local.entity.QuestionEntity
import com.medhurb.app.domain.intelligence.ModeRecommendation
import com.medhurb.app.domain.intelligence.QuestionCandidate
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.KeyStore
import java.security.SecureRandom
import java.util.Locale
import java.util.Random
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlin.math.max

/**
 * Thrown when an exam or subject query is attempted before the mandatory
 * initial content ZIP pack has been downloaded and encrypted locally.
 */
class ContentPackNotReadyException(
    message: String = "Study content pack has not been downloaded yet. Complete initial sync first."
) : IllegalStateException(message)

/**
 * ============================================================================
 * QuestionRepository — 100% Dynamic Encrypted Question & Media Bank
 * ============================================================================
 * Replaces `questions.js` with a zero-bundled-asset, encrypted-at-rest
 * repository backed by Room ([QuestionDao], [FileMetaDao], [AnalyticsDao])
 * and [AnalyticsRepository] (`MedVixEngine`).
 *
 * Architectural Guarantees:
 *  1. Zero bundled static JSONs or plaintext assets in the APK.
 *  2. All subjects, topics, and question counts come dynamically from the
 *     downloaded ZIP's `subject.json` manifest (stored encrypted in Room).
 *  3. Every question payload in [QuestionEntity.rawJson] is encrypted at rest
 *     via Android Keystore AES-256-GCM and decrypted transparently in memory.
 *  4. Question images (whether from the unified ZIP `images/{subject}/...` or
 *     downloaded resource packs) are decrypted on-the-fly from private `.mvx`
 *     vault files in `filesDir/vault/images/` without writing plaintext to disk.
 *  5. Never generates fake fallback questions that would pollute Bayesian
 *     mastery estimates.
 */
class QuestionRepository(
    private val context: Context,
    private val questionDao: QuestionDao,
    private val fileMetaDao: FileMetaDao,
    private val analyticsDao: AnalyticsDao,
    private val analyticsRepository: AnalyticsRepository
) {

    companion object {
        const val CACHE_MANIFEST_ID = "content_pack_manifest"
        const val CACHE_META_ID = "content_pack_meta"
        const val VAULT_IMAGES_SUBDIR = "vault/images"

        private const val KEYSTORE_PROVIDER = "AndroidKeyStore"
        private const val KEY_ALIAS = "medvix_content_vault_aes256_v1"
        private const val CIPHER_TRANSFORM = "AES/GCM/NoPadding"
        private const val GCM_IV_LEN = 12
        private const val GCM_TAG_BITS = 128
        private const val ENC_PREFIX = "enc:v1:"

        private val SLIDE_VIEW_META = SubjectMeta(
            name = "Slide View",
            icon = "fa-solid fa-images",
            color = "#6C5CE7",
            questions = 0,
            source = "special"
        )
    }

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    private val manifestMutex = Mutex()

    @Volatile
    private var cachedManifest: DynamicContentManifest? = null

    @Volatile
    private var manifestLoaded: Boolean = false

    // ========================================================================
    // DATA MODELS
    // ========================================================================

    @Serializable
    data class SubjectMeta(
        val name: String,
        val icon: String = "fa-solid fa-book-medical",
        val color: String = "#4F46E5",
        val questions: Int = 0,
        val source: String = "dynamic-pack",
        val description: String? = null
    )

    @Serializable
    data class TopicMeta(
        val id: String,
        val name: String,
        val questions: Int = 0
    )

    @Serializable
    data class SubjectWithTopics(
        val id: String,
        val name: String,
        val icon: String,
        val color: String,
        val questions: Int,
        val source: String,
        val description: String? = null,
        val topics: List<TopicMeta>
    )

    @Serializable
    data class DynamicContentManifest(
        @SerialName("SUBJECT_META")
        val subjectMeta: Map<String, SubjectMeta> = emptyMap(),
        @SerialName("TOPICS")
        val topics: Map<String, List<TopicMeta>> = emptyMap()
    )

    @Serializable
    data class QuestionOption(
        val text: String,
        val isCorrect: Boolean = false,
        val explanation: String? = null
    )

    @Serializable
    data class QuestionExplanation(
        val overview: String = "",
        val keyPoints: List<String> = emptyList(),
        val clinicalPearl: String? = null
    )

    @Serializable
    data class ExamQuestion(
        val id: String,
        val subject: String,
        val topic: String,
        val question: String,
        val options: List<QuestionOption> = emptyList(),
        val correct: String = "A",
        val explanation: QuestionExplanation = QuestionExplanation(),
        val difficulty: Int = 3,
        val image: String? = null,
        val transfer: Boolean = false
    )

    data class ExamQuestionRequest(
        val subject: String,
        val topics: List<String>,
        val questionCount: Int,
        val difficulty: String = "mixed",
        val adaptive: Boolean = false,
        val mode: String? = null, // Engine selection mode (not exam behavior mode)
        val timeBudgetSec: Int? = null,
        val excludeIds: List<String> = emptyList(),
        val seed: String? = null
    )

    data class ReviewDueTopicItem(
        val topicId: String,
        val conceptId: String,
        val retrieval: Double,
        val mastery: Double?,
        val urgency: String // "high" | "moderate"
    )

    data class AdaptiveTopicStatItem(
        val topicId: String,
        val conceptId: String,
        val mastery: Double?,
        val retrieval: Double?,
        val evidence: Int,
        val ci90: List<Double>?,
        val misconceptionFlag: Boolean
    )

    // ========================================================================
    // HARDWARE-BACKED VAULT CRYPTO (AES-256-GCM)
    // ========================================================================

    private fun getOrCreateVaultKey(): SecretKey {
        val ks = KeyStore.getInstance(KEYSTORE_PROVIDER).apply { load(null) }
        val existing = ks.getKey(KEY_ALIAS, null) as? SecretKey
        if (existing != null) return existing

        val spec = KeyGenParameterSpec.Builder(
            KEY_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .setRandomizedEncryptionRequired(true)
            .build()

        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE_PROVIDER)
            .apply { init(spec) }
            .generateKey()
    }

    /** Encrypts UTF-8 text into `enc:v1:<base64(iv + ciphertext + tag)>`. */
    fun encryptVaultString(plainText: String): String {
        val encryptedBytes = encryptVaultBytes(plainText.toByteArray(Charsets.UTF_8))
        return ENC_PREFIX + Base64.encodeToString(encryptedBytes, Base64.NO_WRAP)
    }

    /** Decrypts `enc:v1:...` payloads or returns plain strings untouched if unprefixed. */
    fun decryptVaultString(storedText: String): String {
        if (!storedText.startsWith(ENC_PREFIX)) return storedText
        val payload = Base64.decode(storedText.removePrefix(ENC_PREFIX), Base64.NO_WRAP)
        return String(decryptVaultBytes(payload), Charsets.UTF_8)
    }

    /** Encrypts raw binary bytes (used for `.mvx` image vault files). */
    fun encryptVaultBytes(plainBytes: ByteArray): ByteArray {
        val cipher = Cipher.getInstance(CIPHER_TRANSFORM)
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateVaultKey())
        val iv = cipher.iv
        val cipherBytes = cipher.doFinal(plainBytes)
        val out = ByteArray(GCM_IV_LEN + cipherBytes.size)
        System.arraycopy(iv, 0, out, 0, GCM_IV_LEN)
        System.arraycopy(cipherBytes, 0, out, GCM_IV_LEN, cipherBytes.size)
        return out
    }

    /** Decrypts raw `.mvx` vault bytes in memory without writing plaintext to disk. */
    fun decryptVaultBytes(vaultBytes: ByteArray): ByteArray {
        require(vaultBytes.size > GCM_IV_LEN) { "Corrupt vault payload" }
        val iv = vaultBytes.copyOfRange(0, GCM_IV_LEN)
        val cipherBytes = vaultBytes.copyOfRange(GCM_IV_LEN, vaultBytes.size)
        val cipher = Cipher.getInstance(CIPHER_TRANSFORM)
        cipher.init(Cipher.DECRYPT_MODE, getOrCreateVaultKey(), GCMParameterSpec(GCM_TAG_BITS, iv))
        return cipher.doFinal(cipherBytes)
    }

    // ========================================================================
    // DYNAMIC MANIFEST CACHE & READINESS GATING
    // ========================================================================

    /**
     * Drops the in-memory manifest cache so the next read loads the updated
     * `subject.json` manifest from Room. Must be called by [ContentPackManager]
     * **before** emitting status updates after an atomic pack swap.
     */
    fun invalidateManifestCache() {
        cachedManifest = null
        manifestLoaded = false
    }

    /** Backward-compatible alias matching `questions.js`. */
    fun invalidateSlideManifestCache() = invalidateManifestCache()

    suspend fun getManifest(): DynamicContentManifest? = withContext(Dispatchers.IO) {
        if (manifestLoaded) return@withContext cachedManifest
        manifestMutex.withLock {
            if (manifestLoaded) return@withLock cachedManifest
            val entity = runCatching { analyticsDao.getById(CACHE_MANIFEST_ID) }.getOrNull()
            val parsed = entity?.payloadJson?.let { raw ->
                runCatching {
                    val decrypted = decryptVaultString(raw)
                    json.decodeFromString<DynamicContentManifest>(decrypted)
                }.getOrNull()
            }
            cachedManifest = parsed
            manifestLoaded = true
            parsed
        }
    }

    /**
     * Returns true only when both the dynamic manifest (`subject.json`) AND
     * encrypted questions exist in Room. Used at startup to gate mandatory
     * first-launch download.
     */
    suspend fun isContentPackReady(): Boolean = withContext(Dispatchers.IO) {
        val manifest = getManifest() ?: return@withContext false
        if (manifest.subjectMeta.isEmpty() || manifest.topics.isEmpty()) return@withContext false
        val totalQuestions = runCatching { questionDao.count() }.getOrElse { 0 }
        totalQuestions > 0
    }

    // ========================================================================
    // PUBLIC SUBJECT & TOPIC GETTERS (100% DYNAMIC)
    // ========================================================================

    suspend fun getSubjectMeta(subjectId: String): SubjectMeta {
        if (subjectId == "slide-view") return SLIDE_VIEW_META
        val manifest = getManifest()
        val found = manifest?.subjectMeta?.get(subjectId)
        if (found != null) {
            return found.copy(source = "dynamic-pack")
        }
        return SubjectMeta(
            name = subjectId.replace('-', ' ').replaceFirstChar { it.titlecase() },
            icon = "fa-solid fa-book-medical",
            color = "#888888",
            questions = 0,
            source = "unknown"
        )
    }

    suspend fun getTopicsBySubject(subjectId: String): List<TopicMeta> {
        if (subjectId == "slide-view") return emptyList()
        val manifest = getManifest() ?: return emptyList()
        return manifest.topics[subjectId].orEmpty()
    }

    suspend fun getTopicById(subjectId: String, topicId: String): TopicMeta? {
        return getTopicsBySubject(subjectId).firstOrNull { it.id == topicId }
    }

    suspend fun getAllSubjectIds(): List<String> {
        val manifest = getManifest() ?: return emptyList()
        return manifest.subjectMeta.keys.filter { it != "slide-view" }
    }

    suspend fun getAllSubjects(): List<SubjectWithTopics> {
        val manifest = getManifest() ?: return emptyList()
        return manifest.subjectMeta.keys
            .filter { it != "slide-view" }
            .map { id ->
                val meta = getSubjectMeta(id)
                val topics = manifest.topics[id].orEmpty()
                val actualCount = if (meta.questions > 0) meta.questions else topics.sumOf { it.questions }
                SubjectWithTopics(
                    id = id,
                    name = meta.name,
                    icon = meta.icon,
                    color = meta.color,
                    questions = actualCount,
                    source = meta.source,
                    description = meta.description,
                    topics = topics
                )
            }
    }

    // ========================================================================
    // QUESTION LOADING, DECRYPTION & ADAPTIVE ASSEMBLY
    // ========================================================================

    /**
     * Loads and decrypts questions from Room for the requested subject & topics,
     * applying optional difficulty filtering, exclusions, and MedVixEngine
     * adaptive ranking.
     */
    suspend fun getQuestionsForExam(request: ExamQuestionRequest): List<ExamQuestion> =
        withContext(Dispatchers.Default) {
            if (request.subject.isBlank()) {
                throw IllegalArgumentException("Subject missing in exam config")
            }
            if (request.topics.isEmpty()) {
                throw IllegalArgumentException("No topics selected")
            }
            if (request.questionCount < 1) {
                throw IllegalArgumentException("Invalid question count: ${request.questionCount}")
            }

            if (!isContentPackReady()) {
                throw ContentPackNotReadyException()
            }

            val topicIds = request.topics.map { it.trim() }.filter { it.isNotBlank() }.distinct()
            val allLoaded = mutableListOf<ExamQuestion>()
            val missingTopics = mutableListOf<String>()

            for (topicId in topicIds) {
                val entities = withContext(Dispatchers.IO) {
                    questionDao.getBySubjectAndTopic(request.subject, topicId)
                }
                if (entities.isEmpty()) {
                    missingTopics.add(topicId)
                } else {
                    for (entity in entities) {
                        val decoded = decodeQuestionEntity(entity)
                        if (decoded != null) allLoaded.add(decoded)
                    }
                }
            }

            if (allLoaded.isEmpty()) {
                throw ContentPackNotReadyException(
                    "No encrypted questions found in local vault for ${request.subject} " +
                        "(missing topics: ${missingTopics.joinToString(", ")}). Please update your study pack."
                )
            }

            assembleQuestions(request, allLoaded)
        }

    /** Explicit shorthand for adaptive question selection (`adaptive = true`). */
    suspend fun getAdaptiveQuestionsForExam(request: ExamQuestionRequest): List<ExamQuestion> {
        return getQuestionsForExam(request.copy(adaptive = true))
    }

    /** Fetches and decrypts specific questions by their IDs from Room. */
    suspend fun getQuestionsByIds(ids: List<String>): List<ExamQuestion> =
        withContext(Dispatchers.Default) {
            if (ids.isEmpty()) return@withContext emptyList()
            val entities = withContext(Dispatchers.IO) { questionDao.getByIds(ids) }
            val byId = entities.mapNotNull { decodeQuestionEntity(it) }.associateBy { it.id }
            ids.mapNotNull { byId[it] }
        }

    /**
     * Core assembly pipeline matching `questions.js`:
     *  1. Apply `excludeIds` and optional difficulty filter.
     *  2. If `adaptive == false`: deterministic/random shuffle and slice.
     *  3. If `adaptive == true`: rank via [AnalyticsRepository.selectAdaptiveQuestions],
     *     deduplicate, truncate, and top up with shuffled remaining questions.
     */
    private suspend fun assembleQuestions(
        request: ExamQuestionRequest,
        allQuestions: List<ExamQuestion>
    ): List<ExamQuestion> {
        var pool = allQuestions
        if (request.excludeIds.isNotEmpty()) {
            val excludeSet = request.excludeIds.toHashSet()
            pool = pool.filterNot { it.id in excludeSet }
        }

        // Optional difficulty filter when requested by standard/revision settings
        val diffFiltered = when (request.difficulty.lowercase(Locale.US)) {
            "easy" -> pool.filter { it.difficulty in 1..2 }
            "hard" -> pool.filter { it.difficulty in 4..5 }
            else -> pool
        }
        if (diffFiltered.isNotEmpty()) {
            pool = diffFiltered
        }

        if (pool.isEmpty()) return emptyList()

        val rng = buildRng(request.seed)

        // Non-adaptive path: shuffled slice (seeded if Challenge mode)
        if (!request.adaptive) {
            return shuffleWithRng(pool, rng).take(request.questionCount)
        }

        // Adaptive path (opt-in): rank by expected information gain per minute
        val budgetSec = request.timeBudgetSec?.takeIf { it > 0 }
            ?: max(60, request.questionCount * 30)

        val candidates = pool.map { q ->
            QuestionCandidate(
                id = q.id,
                subject = q.subject,
                topic = q.topic,
                difficulty = q.difficulty,
                transfer = q.transfer,
                estimatedTimeSec = (q.difficulty * 10 + 20).toDouble()
            )
        }

        val selection = analyticsRepository.selectAdaptiveQuestions(
            pool = candidates,
            budgetSec = budgetSec,
            mode = request.mode,
            subject = request.subject
        )

        val poolById = pool.associateBy { it.id }
        val seenIds = LinkedHashSet<String>()
        val chosen = mutableListOf<ExamQuestion>()

        if (selection != null) {
            for (picked in selection.chosen) {
                val q = poolById[picked.questionId] ?: continue
                if (seenIds.add(q.id)) {
                    chosen.add(q)
                }
            }
        }

        val truncated = chosen.take(request.questionCount).toMutableList()
        if (truncated.size < request.questionCount) {
            val remaining = pool.filterNot { it.id in seenIds }
            val topUp = shuffleWithRng(remaining, rng).take(request.questionCount - truncated.size)
            truncated.addAll(topUp)
        }

        return truncated
    }

    // ========================================================================
    // UNIFIED ENCRYPTED IMAGE VAULT RESOLVER
    // ========================================================================

    /**
     * Resolves and decrypts an image referenced by a question (whether from the
     * unified ZIP `images/{subject}/{filename}` or a downloaded resource pack)
     * directly into memory from `filesDir/vault/images/`.
     */
    suspend fun resolveQuestionImageBytes(
        subject: String,
        imageRef: String?
    ): ByteArray? = withContext(Dispatchers.IO) {
        if (imageRef.isNullOrBlank()) return@withContext null

        val cleanName = imageRef.substringAfterLast('/').trim()
        val candidateIds = listOf(
            imageRef,
            "slide-img:$subject:$cleanName",
            "vault-img:$subject:$cleanName",
            "res-img:$cleanName"
        )

        for (metaId in candidateIds) {
            val meta = runCatching { fileMetaDao.getById(metaId) }.getOrNull() ?: continue
            val file = File(meta.location)
            if (file.exists() && file.isFile) {
                val decrypted = runCatching { decryptVaultBytes(file.readBytes()) }.getOrNull()
                if (decrypted != null) return@withContext decrypted
            }
        }

        // Direct path fallback inside vault directory
        val directVaultFile = File(
            File(context.filesDir, "$VAULT_IMAGES_SUBDIR/$subject"),
            "$cleanName.mvx"
        )
        if (directVaultFile.exists() && directVaultFile.isFile) {
            return@withContext runCatching { decryptVaultBytes(directVaultFile.readBytes()) }.getOrNull()
        }

        null
    }

    // ========================================================================
    // ENGINE-AWARE TOPIC HELPERS (questions.js PARITY)
    // ========================================================================

    suspend fun getReviewDueTopics(subjectId: String): List<ReviewDueTopicItem> {
        if (subjectId.isBlank()) return emptyList()
        val snapshots = analyticsRepository.getAllConceptStates()
        return snapshots
            .filter { it.subject.equals(subjectId, ignoreCase = true) }
            .filter { it.retrieval.pNow.isFinite() && it.retrieval.pNow < 0.80 }
            .filter { it.mastery.evidenceCount >= 2 }
            .map { s ->
                ReviewDueTopicItem(
                    topicId = s.topic,
                    conceptId = s.conceptId,
                    retrieval = s.retrieval.pNow,
                    mastery = s.mastery.p,
                    urgency = if (s.retrieval.pNow < 0.60) "high" else "moderate"
                )
            }
            .sortedBy { it.retrieval }
    }

    suspend fun getRecommendedStudyMode(
        subjectId: String,
        timeBudgetSec: Int = 600
    ): ModeRecommendation {
        return analyticsRepository.getRecommendedMode(
            com.medhurb.app.domain.intelligence.ModeContext(
                budgetSec = timeBudgetSec,
                subject = subjectId
            )
        )
    }

    suspend fun getAdaptiveTopicStats(subjectId: String): List<AdaptiveTopicStatItem> {
        if (subjectId.isBlank()) return emptyList()
        val snapshots = analyticsRepository.getAllConceptStates()
        return snapshots
            .filter { it.subject.equals(subjectId, ignoreCase = true) }
            .map { s ->
                AdaptiveTopicStatItem(
                    topicId = s.topic,
                    conceptId = s.conceptId,
                    mastery = s.mastery.p.takeIf { it.isFinite() },
                    retrieval = s.retrieval.pNow.takeIf { it.isFinite() },
                    evidence = s.mastery.evidenceCount,
                    ci90 = s.mastery.ci90,
                    misconceptionFlag = s.misconceptions.flagged
                )
            }
    }

    suspend fun getQuestionIdsForConcept(conceptId: String): List<String> {
        if (!conceptId.contains("::")) return emptyList()
        val parts = conceptId.split("::", limit = 2)
        val entities = withContext(Dispatchers.IO) {
            questionDao.getBySubjectAndTopic(parts[0], parts[1])
        }
        return entities.map { it.id }.filter { it.isNotBlank() }
    }

    // ========================================================================
    // SERIALIZATION & ENCRYPTION HELPERS FOR QUESTION ENTITIES
    // ========================================================================

    fun encodeQuestionEntity(q: ExamQuestion): QuestionEntity {
        val plainJson = json.encodeToString(q)
        val encryptedPayload = encryptVaultString(plainJson)
        return QuestionEntity(
            id = q.id,
            subject = q.subject,
            topic = q.topic,
            difficulty = q.difficulty.coerceIn(1, 5),
            rawJson = encryptedPayload
        )
    }

    fun decodeQuestionEntity(entity: QuestionEntity): ExamQuestion? {
        return runCatching {
            val decrypted = decryptVaultString(entity.rawJson)
            // First try strict kotlinx.serialization decoding
            runCatching {
                json.decodeFromString<ExamQuestion>(decrypted)
            }.getOrElse {
                // Fallback tolerant JSONObject parser for varied ZIP question schemas
                parseFlexibleQuestionJson(JSONObject(decrypted), entity.subject, entity.topic, entity.id)
            }
        }.getOrNull()
    }

    /**
     * Parses both string-array options (`["Opt A", "Opt B"]` + `"correct": "B"`)
     * and object-array options (`[{"text": "...", "isCorrect": true, "explanation": "..."}]`).
     */
    fun parseFlexibleQuestionJson(
        obj: JSONObject,
        defaultSubject: String,
        defaultTopic: String,
        fallbackId: String
    ): ExamQuestion {
        val id = obj.optString("id", obj.optString("questionId", fallbackId)).ifBlank { fallbackId }
        val subject = obj.optString("subject", defaultSubject).ifBlank { defaultSubject }
        val topic = obj.optString("topic", defaultTopic).ifBlank { defaultTopic }
        val text = obj.optString("question", obj.optString("stem", ""))
        val difficulty = obj.optInt("difficulty", 3).coerceIn(1, 5)
        val correctLetter = obj.optString("correct", obj.optString("correctAnswer", "A"))
            .uppercase(Locale.US)
            .ifBlank { "A" }

        val optionsList = mutableListOf<QuestionOption>()
        val rawOptions = obj.optJSONArray("options") ?: JSONArray()
        for (i in 0 until rawOptions.length()) {
            val item = rawOptions.opt(i)
            val letter = ('A'.code + i).toChar().toString()
            if (item is JSONObject) {
                optionsList.add(
                    QuestionOption(
                        text = item.optString("text", item.optString("label", "")),
                        isCorrect = item.optBoolean("isCorrect", letter == correctLetter),
                        explanation = item.optString("explanation", "").takeIf { it.isNotBlank() }
                    )
                )
            } else if (item != null) {
                optionsList.add(
                    QuestionOption(
                        text = item.toString(),
                        isCorrect = (letter == correctLetter),
                        explanation = null
                    )
                )
            }
        }

        val resolvedCorrect = run {
            val idx = optionsList.indexOfFirst { it.isCorrect }
            if (idx >= 0) ('A'.code + idx).toChar().toString() else correctLetter
        }

        val expObj = obj.optJSONObject("explanation")
        val explanation = if (expObj != null) {
            val kpArr = expObj.optJSONArray("keyPoints") ?: JSONArray()
            val kpList = (0 until kpArr.length()).mapNotNull { kpArr.optString(it).takeIf { s -> s.isNotBlank() } }
            QuestionExplanation(
                overview = expObj.optString("overview", ""),
                keyPoints = kpList,
                clinicalPearl = expObj.optString("clinicalPearl", "").takeIf { it.isNotBlank() }
            )
        } else {
            QuestionExplanation(overview = obj.optString("explanation", ""))
        }

        val image = obj.optString("image", obj.optString("imageUrl", "")).takeIf {
            it.isNotBlank() && it != "null"
        }

        return ExamQuestion(
            id = id,
            subject = subject,
            topic = topic,
            question = text,
            options = optionsList,
            correct = resolvedCorrect,
            explanation = explanation,
            difficulty = difficulty,
            image = image,
            transfer = obj.optBoolean("transfer", false) || obj.optBoolean("isTransfer", false)
        )
    }

    private fun buildRng(seed: String?): Random {
        if (seed.isNullOrBlank()) return SecureRandom()
        val numericSeed = seed.toLongOrNull(16) ?: seed.hashCode().toLong()
        return Random(numericSeed)
    }

    private fun <T> shuffleWithRng(items: List<T>, rng: Random): List<T> {
        val copy = items.toMutableList()
        for (i in copy.size - 1 downTo 1) {
            val j = rng.nextInt(i + 1)
            val tmp = copy[i]
            copy[i] = copy[j]
            copy[j] = tmp
        }
        return copy
    }
}