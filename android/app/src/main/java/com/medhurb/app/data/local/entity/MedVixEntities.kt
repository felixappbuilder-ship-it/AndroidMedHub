package com.medhurb.app.data.local.entity

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * Native Android Room @Entity definitions replacing the 17 IndexedDB object stores
 * in scripts/db.js (MedExamDB v14).
 *
 * Indexed scalar columns preserve every IndexedDB index for fast SQLite queries,
 * while JSON payload columns preserve full Convex/domain object fidelity without
 * brittle schema migrations.
 */

// ==================== 1. USERS ====================
@Entity(
    tableName = "users",
    indices = [
        Index(value = ["email"], unique = true),
        Index(value = ["phone"], unique = true)
    ]
)
data class UserEntity(
    @PrimaryKey val id: String,
    val serverId: String? = null,
    val email: String? = null,
    val phone: String? = null,
    val deviceId: String? = null,
    val rating: Double? = null,
    val historyEWMA: Double? = null,
    val completedExams: Int = 0,
    val startedExams: Int = 0,
    val leaderboardPoints: Int = 0,
    val rank: Int? = null,
    val completedChallenges: Int = 0,
    val integrityScore: Double? = null,
    val rawJson: String
)

// ==================== 2. SUBSCRIPTIONS ====================
@Entity(
    tableName = "subscriptions",
    indices = [
        Index(value = ["userId"], unique = true)
    ]
)
data class SubscriptionEntity(
    @PrimaryKey val userId: String,
    val planName: String? = null,
    val status: String? = null,
    val expiresAt: Long? = null,
    val isTrial: Boolean = false,
    val updatedAt: Long = System.currentTimeMillis(),
    val rawJson: String
)

// ==================== 3. EXAMS (Completed Results + In-Progress Snapshots) ====================
@Entity(
    tableName = "exams",
    indices = [
        Index(value = ["date"])
    ]
)
data class ExamEntity(
    @PrimaryKey val examId: String, // Uses "progress_<id>" for in-progress saves matching db.js
    val isProgress: Boolean = false,
    val subject: String = "",
    val mode: String = "standard",
    val date: String = "",          // ISO-8601 string matching db.js index
    val completedAt: Long = 0L,
    val score: Double = 0.0,
    val scorePercentage: Double = 0.0,
    val correctAnswers: Int = 0,
    val totalQuestions: Int = 0,
    val timeSpent: Long = 0L,
    val averageTimePerQuestion: Double = 0.0,
    val downloaded: Boolean = true,
    val challengeResultSubmitted: Boolean = false,
    val updatedAt: Long = System.currentTimeMillis(),
    val rawJson: String
)

// ==================== 4. QUESTIONS ====================
@Entity(
    tableName = "questions",
    indices = [
        Index(value = ["subject"]),
        Index(value = ["topic"])
    ]
)
data class QuestionEntity(
    @PrimaryKey val id: String,
    val subject: String = "",
    val topic: String = "",
    val difficulty: String? = null,
    val rawJson: String
)

// ==================== 5. SYNC QUEUE ====================
@Entity(tableName = "sync_queue")
data class SyncQueueEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0L,
    val type: String,       // "note_delete" | "exam_results" | "challenge_result" | "profile_update" | "subscription" | "security_log"
    val dataJson: String,
    val userId: String = "anonymous",
    val timestamp: Long = System.currentTimeMillis(),
    val attempts: Int = 0
)

// ==================== 6. SECURITY (Violations, Lock Status, Audit Logs) ====================
@Entity(
    tableName = "security",
    indices = [
        Index(value = ["entryType"]),
        Index(value = ["timestamp"])
    ]
)
data class SecurityEntity(
    @PrimaryKey val id: String, // "violations" | "lock" | "log_<ts>_<rand>"
    val entryType: String,      // "violations" | "lock" | "log"
    val timestamp: Long = System.currentTimeMillis(),
    val payloadJson: String
)

// ==================== 7. ANALYTICS & CACHED METRICS ====================
@Entity(tableName = "analytics")
data class AnalyticsEntity(
    @PrimaryKey val id: String, // "userStats" | "downloadedExams" | "seen_<subj>[_<topic>]" | "referral_<key>" | "userPerformance" | "leaderboard" | "challengeHistory"
    val updatedAt: Long = System.currentTimeMillis(),
    val payloadJson: String
)

// ==================== 8. SETTINGS & APP CONFIG ====================
@Entity(tableName = "settings")
data class SettingEntity(
    @PrimaryKey val key: String, // Includes "appConfig" and arbitrary app settings
    val valueJson: String,
    val updatedAt: Long = System.currentTimeMillis()
)

// ==================== 9. SHARED EXAMS ====================
@Entity(
    tableName = "shared_exams",
    indices = [
        Index(value = ["expiry"])
    ]
)
data class SharedExamEntity(
    @PrimaryKey val token: String,
    val examDataJson: String,
    val expiry: Long
)

// ==================== 10. NOTES ====================
@Entity(
    tableName = "notes",
    indices = [
        Index(value = ["userId"]),
        Index(value = ["subject"]),
        Index(value = ["topic"]),
        Index(value = ["updatedAt"]),
        Index(value = ["questionId"]),
        Index(value = ["sharedToken"], unique = true),
        Index(value = ["serverId"])
    ]
)
data class NoteEntity(
    @PrimaryKey val id: String,
    val userId: String,
    val serverId: String? = null,
    val title: String = "",
    val content: String = "",
    val plainText: String = "",
    val isProtected: Boolean = false,
    val password: String? = null,
    val subject: String? = null,
    val topic: String? = null,
    val questionId: String? = null,
    val sharedToken: String? = null,
    val sharedPublic: Boolean = false,
    val synced: Boolean = false,
    val reviewCount: Int = 0,
    val lastReviewed: Long? = null,
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis(),
    val rawJson: String
)

// ==================== 11. CHAT HISTORY ====================
@Entity(
    tableName = "chat_history",
    indices = [
        Index(value = ["userId"]),
        Index(value = ["timestamp"])
    ]
)
data class ChatHistoryEntity(
    @PrimaryKey val id: String,
    val userId: String,
    val timestamp: Long = System.currentTimeMillis(),
    val rawJson: String
)

// ==================== 12. CONVERSATIONS ====================
@Entity(
    tableName = "conversations",
    indices = [
        Index(value = ["userId"]),
        Index(value = ["updatedAt"]),
        Index(value = ["serverId"])
    ]
)
data class ConversationEntity(
    @PrimaryKey val id: String,
    val userId: String,
    val serverId: String? = null,
    val updatedAt: Long = System.currentTimeMillis(),
    val rawJson: String
)

// ==================== 13. SHARED CONVERSATIONS ====================
@Entity(
    tableName = "shared_conversations",
    indices = [
        Index(value = ["expiry"])
    ]
)
data class SharedConversationEntity(
    @PrimaryKey val token: String,
    val dataJson: String,
    val expiry: Long
)

// ==================== 14. DISK FILE & THUMBNAIL METADATA ====================
@Entity(tableName = "files")
data class FileMetaEntity(
    @PrimaryKey val id: String, // "<fileId>" or "thumb_<id>"
    val location: String = "disk",
    val ext: String? = null,    // Used for thumbnails ("jpg", "png", "webp", etc.)
    val size: Long = 0L,
    val mimeType: String = "application/octet-stream",
    val storedAt: Long = System.currentTimeMillis()
)

// ==================== 15. NOTIFICATIONS ====================
@Entity(
    tableName = "notifications",
    indices = [
        Index(value = ["userId"]),
        Index(value = ["read"]),
        Index(value = ["category"]),
        Index(value = ["timestamp"]),
        Index(value = ["serverId"]),
        Index(value = ["pinned"]),
        Index(value = ["archived"])
    ]
)
data class NotificationEntity(
    @PrimaryKey val id: String,
    val userId: String,
    val serverId: String? = null,
    val read: Boolean = false,
    val category: String? = null,
    val timestamp: Long = System.currentTimeMillis(),
    val pinned: Boolean = false,
    val archived: Boolean = false,
    val rawJson: String
)

// ==================== 16. PUBLIC ASSETS METADATA ====================
@Entity(
    tableName = "public_assets",
    indices = [
        Index(value = ["updatedAt"])
    ]
)
data class PublicAssetEntity(
    @PrimaryKey val key: String, // "user-manual" | "resources-update" | "topics"
    val location: String = "disk",
    val size: Long = 0L,
    val mimeType: String = "application/octet-stream",
    val metadataJson: String = "{}",
    val updatedAt: Long = System.currentTimeMillis()
)

// ==================== 17. PUBLIC ASSET VERSIONS ====================
@Entity(tableName = "public_asset_versions")
data class PublicAssetVersionEntity(
    @PrimaryKey val id: String = "versions",
    val versionsJson: String = "{}",
    val updatedAt: Long = System.currentTimeMillis()
)