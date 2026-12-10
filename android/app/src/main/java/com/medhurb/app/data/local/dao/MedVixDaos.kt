package com.medhurb.app.data.local.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import com.medhurb.app.data.local.entity.AnalyticsEntity
import com.medhurb.app.data.local.entity.ChatHistoryEntity
import com.medhurb.app.data.local.entity.ConversationEntity
import com.medhurb.app.data.local.entity.ExamEntity
import com.medhurb.app.data.local.entity.FileMetaEntity
import com.medhurb.app.data.local.entity.NoteEntity
import com.medhurb.app.data.local.entity.NotificationEntity
import com.medhurb.app.data.local.entity.PublicAssetEntity
import com.medhurb.app.data.local.entity.PublicAssetVersionEntity
import com.medhurb.app.data.local.entity.QuestionEntity
import com.medhurb.app.data.local.entity.SecurityEntity
import com.medhurb.app.data.local.entity.SettingEntity
import com.medhurb.app.data.local.entity.SharedConversationEntity
import com.medhurb.app.data.local.entity.SharedExamEntity
import com.medhurb.app.data.local.entity.SubscriptionEntity
import com.medhurb.app.data.local.entity.SyncQueueEntity
import com.medhurb.app.data.local.entity.UserEntity
import kotlinx.coroutines.flow.Flow

// ==================== 1. USERS DAO ====================
@Dao
interface UserDao {

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(user: UserEntity)

    @Query("DELETE FROM users")
    suspend fun clearAll()

    /**
     * Mirrors db.js saveUser(): enforces single active local user record atomically.
     */
    @Transaction
    suspend fun replaceSingleUser(user: UserEntity) {
        clearAll()
        upsert(user)
    }

    @Query("SELECT * FROM users LIMIT 1")
    suspend fun getCurrentUser(): UserEntity?

    @Query("SELECT * FROM users LIMIT 1")
    fun observeCurrentUser(): Flow<UserEntity?>

    @Query("SELECT * FROM users WHERE id = :id LIMIT 1")
    suspend fun getById(id: String): UserEntity?

    @Query("SELECT * FROM users WHERE email = :email LIMIT 1")
    suspend fun getByEmail(email: String): UserEntity?

    @Query("SELECT * FROM users WHERE phone = :phone LIMIT 1")
    suspend fun getByPhone(phone: String): UserEntity?

    @Query("DELETE FROM users WHERE id = :id")
    suspend fun deleteById(id: String)
}

// ==================== 2. SUBSCRIPTIONS DAO ====================
@Dao
interface SubscriptionDao {

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(subscription: SubscriptionEntity)

    @Query("SELECT * FROM subscriptions WHERE userId = :userId LIMIT 1")
    suspend fun getByUserId(userId: String): SubscriptionEntity?

    @Query("SELECT * FROM subscriptions WHERE userId = :userId LIMIT 1")
    fun observeByUserId(userId: String): Flow<SubscriptionEntity?>

    @Query("SELECT * FROM subscriptions LIMIT 1")
    suspend fun getActiveSubscription(): SubscriptionEntity?

    @Query("DELETE FROM subscriptions WHERE userId = :userId")
    suspend fun deleteByUserId(userId: String)

    @Query("DELETE FROM subscriptions")
    suspend fun clearAll()
}

// ==================== 3. EXAMS DAO ====================
@Dao
interface ExamDao {

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(exam: ExamEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(exams: List<ExamEntity>)

    @Query("SELECT * FROM exams WHERE examId = :examId LIMIT 1")
    suspend fun getById(examId: String): ExamEntity?

    @Query("SELECT * FROM exams WHERE isProgress = 0 ORDER BY date DESC")
    suspend fun getAllCompleted(): List<ExamEntity>

    @Query("SELECT * FROM exams WHERE isProgress = 0 ORDER BY date DESC")
    fun observeAllCompleted(): Flow<List<ExamEntity>>

    @Query("SELECT * FROM exams WHERE isProgress = 0 AND subject = :subject ORDER BY date DESC")
    suspend fun getCompletedBySubject(subject: String): List<ExamEntity>

    /**
     * Delta query for SyncManager.pushExamResults():
     * Excludes challenge/shared modes and only selects downloaded exams modified since last push.
     */
    @Query(
        """
        SELECT * FROM exams
        WHERE isProgress = 0
          AND mode NOT IN ('challenge', 'shared')
          AND challengeResultSubmitted = 0
          AND downloaded = 1
          AND (completedAt > :sinceTimestamp OR updatedAt > :sinceTimestamp)
        ORDER BY completedAt ASC
        """
    )
    suspend fun getCompletedModifiedSince(sinceTimestamp: Long): List<ExamEntity>

    @Query("SELECT * FROM exams WHERE examId = 'progress_' || :examId AND isProgress = 1 LIMIT 1")
    suspend fun getInProgress(examId: String): ExamEntity?

    @Query("SELECT * FROM exams WHERE isProgress = 1 ORDER BY updatedAt DESC")
    suspend fun getAllInProgress(): List<ExamEntity>

    @Query("DELETE FROM exams WHERE examId = 'progress_' || :examId")
    suspend fun deleteInProgress(examId: String)

    @Query("DELETE FROM exams WHERE examId = :examId")
    suspend fun deleteById(examId: String)

    @Query("DELETE FROM exams")
    suspend fun clearAll()
}

// ==================== 4. QUESTIONS DAO ====================
@Dao
interface QuestionDao {

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(question: QuestionEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(questions: List<QuestionEntity>)

    @Query("SELECT * FROM questions WHERE id = :id LIMIT 1")
    suspend fun getById(id: String): QuestionEntity?

    @Query("SELECT * FROM questions WHERE id IN (:ids)")
    suspend fun getByIds(ids: List<String>): List<QuestionEntity>

    @Query("SELECT * FROM questions WHERE subject = :subject")
    suspend fun getBySubject(subject: String): List<QuestionEntity>

    @Query("SELECT * FROM questions WHERE subject = :subject AND topic = :topic")
    suspend fun getBySubjectAndTopic(subject: String, topic: String): List<QuestionEntity>

    @Query("SELECT COUNT(*) FROM questions")
    suspend fun getTotalCount(): Int

    @Query("SELECT COUNT(*) FROM questions WHERE subject = :subject")
    suspend fun getCountBySubject(subject: String): Int

    @Query("DELETE FROM questions WHERE subject = :subject")
    suspend fun deleteBySubject(subject: String)

    @Query("DELETE FROM questions")
    suspend fun clearAll()
}

// ==================== 5. SYNC QUEUE DAO ====================
@Dao
interface SyncQueueDao {

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(item: SyncQueueEntity): Long

    @Query("SELECT * FROM sync_queue ORDER BY timestamp ASC")
    suspend fun getAllPending(): List<SyncQueueEntity>

    @Query("SELECT * FROM sync_queue WHERE userId = :userId OR userId = 'anonymous' ORDER BY timestamp ASC")
    suspend fun getPendingForUser(userId: String): List<SyncQueueEntity>

    @Query("SELECT COUNT(*) FROM sync_queue")
    fun observePendingCount(): Flow<Int>

    @Query("SELECT COUNT(*) FROM sync_queue")
    suspend fun getPendingCount(): Int

    @Query("UPDATE sync_queue SET attempts = attempts + 1 WHERE id = :id")
    suspend fun incrementAttempts(id: Long)

    @Query("DELETE FROM sync_queue WHERE id = :id")
    suspend fun deleteById(id: Long)

    @Query("DELETE FROM sync_queue WHERE attempts >= :maxAttempts")
    suspend fun purgeExceededAttempts(maxAttempts: Int = 3): Int

    @Query("DELETE FROM sync_queue")
    suspend fun clearAll()
}

// ==================== 6. SECURITY DAO ====================
@Dao
interface SecurityDao {

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entity: SecurityEntity)

    @Query("SELECT * FROM security WHERE id = :id LIMIT 1")
    suspend fun getById(id: String): SecurityEntity?

    @Query("SELECT * FROM security WHERE entryType = 'log' ORDER BY timestamp DESC LIMIT :limit")
    suspend fun getRecentLogs(limit: Int = 200): List<SecurityEntity>

    @Query("DELETE FROM security WHERE id = :id")
    suspend fun deleteById(id: String)

    @Query("DELETE FROM security WHERE entryType = 'log' AND timestamp < :cutoffTimestamp")
    suspend fun pruneOldLogs(cutoffTimestamp: Long)

    @Query("DELETE FROM security")
    suspend fun clearAll()
}

// ==================== 7. ANALYTICS DAO ====================
@Dao
interface AnalyticsDao {

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entity: AnalyticsEntity)

    @Query("SELECT * FROM analytics WHERE id = :id LIMIT 1")
    suspend fun getById(id: String): AnalyticsEntity?

    @Query("SELECT * FROM analytics WHERE id = :id LIMIT 1")
    fun observeById(id: String): Flow<AnalyticsEntity?>

    @Query("SELECT * FROM analytics WHERE id LIKE :prefix || '%'")
    suspend fun getByPrefix(prefix: String): List<AnalyticsEntity>

    @Query("DELETE FROM analytics WHERE id = :id")
    suspend fun deleteById(id: String)

    @Query("DELETE FROM analytics WHERE id LIKE :prefix || '%'")
    suspend fun deleteByPrefix(prefix: String)

    @Query("DELETE FROM analytics")
    suspend fun clearAll()
}

// ==================== 8. SETTINGS DAO ====================
@Dao
interface SettingsDao {

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(setting: SettingEntity)

    @Query("SELECT * FROM settings WHERE key = :key LIMIT 1")
    suspend fun getByKey(key: String): SettingEntity?

    @Query("SELECT * FROM settings WHERE key = :key LIMIT 1")
    fun observeByKey(key: String): Flow<SettingEntity?>

    @Query("SELECT * FROM settings")
    suspend fun getAll(): List<SettingEntity>

    @Query("DELETE FROM settings WHERE key = :key")
    suspend fun deleteByKey(key: String)

    @Query("DELETE FROM settings")
    suspend fun clearAll()
}

// ==================== 9. SHARED EXAMS DAO ====================
@Dao
interface SharedExamDao {

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entity: SharedExamEntity)

    @Query("SELECT * FROM shared_exams WHERE token = :token AND expiry > :now LIMIT 1")
    suspend fun getValidByToken(token: String, now: Long = System.currentTimeMillis()): SharedExamEntity?

    @Query("DELETE FROM shared_exams WHERE token = :token")
    suspend fun deleteByToken(token: String)

    @Query("DELETE FROM shared_exams WHERE expiry <= :now")
    suspend fun deleteExpired(now: Long = System.currentTimeMillis())

    @Query("DELETE FROM shared_exams")
    suspend fun clearAll()
}

// ==================== 10. NOTES DAO ====================
@Dao
interface NoteDao {

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(note: NoteEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(notes: List<NoteEntity>)

    @Query("SELECT * FROM notes WHERE id = :id LIMIT 1")
    suspend fun getById(id: String): NoteEntity?

    @Query("SELECT * FROM notes WHERE serverId = :serverId LIMIT 1")
    suspend fun getByServerId(serverId: String): NoteEntity?

    @Query("SELECT * FROM notes WHERE sharedToken = :token LIMIT 1")
    suspend fun getBySharedToken(token: String): NoteEntity?

    @Query("SELECT * FROM notes WHERE userId = :userId ORDER BY updatedAt DESC")
    suspend fun getUserNotes(userId: String): List<NoteEntity>

    @Query("SELECT * FROM notes WHERE userId = :userId ORDER BY updatedAt DESC")
    fun observeUserNotes(userId: String): Flow<List<NoteEntity>>

    @Query("SELECT * FROM notes WHERE userId = :userId AND subject = :subject ORDER BY updatedAt DESC")
    suspend fun getBySubject(userId: String, subject: String): List<NoteEntity>

    @Query("SELECT * FROM notes WHERE userId = :userId AND subject = :subject AND topic = :topic ORDER BY updatedAt DESC")
    suspend fun getBySubjectAndTopic(userId: String, subject: String, topic: String): List<NoteEntity>

    @Query("SELECT * FROM notes WHERE userId = :userId AND questionId = :questionId ORDER BY updatedAt DESC")
    suspend fun getByQuestionId(userId: String, questionId: String): List<NoteEntity>

    @Query(
        """
        SELECT * FROM notes
        WHERE userId = :userId
          AND (title LIKE '%' || :query || '%' OR plainText LIKE '%' || :query || '%')
        ORDER BY updatedAt DESC
        """
    )
    suspend fun searchNotes(userId: String, query: String): List<NoteEntity>

    @Query("SELECT * FROM notes WHERE userId = :userId AND synced = 0 ORDER BY updatedAt ASC")
    suspend fun getUnsyncedNotes(userId: String): List<NoteEntity>

    @Query("UPDATE notes SET synced = 1, serverId = COALESCE(:serverId, serverId), updatedAt = :updatedAt WHERE id = :id")
    suspend fun markSynced(id: String, serverId: String?, updatedAt: Long = System.currentTimeMillis())

    @Query("UPDATE notes SET reviewCount = reviewCount + 1, lastReviewed = :reviewedAt WHERE id = :id")
    suspend fun recordReview(id: String, reviewedAt: Long = System.currentTimeMillis())

    @Query("DELETE FROM notes WHERE id = :id")
    suspend fun deleteById(id: String)

    @Query("DELETE FROM notes WHERE userId = :userId")
    suspend fun deleteUserNotes(userId: String)

    @Query("DELETE FROM notes")
    suspend fun clearAll()
}

// ==================== 11. CHAT HISTORY DAO ====================
@Dao
interface ChatHistoryDao {

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entry: ChatHistoryEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(entries: List<ChatHistoryEntity>)

    @Query("SELECT * FROM chat_history WHERE userId = :userId ORDER BY timestamp ASC")
    suspend fun getUserHistory(userId: String): List<ChatHistoryEntity>

    @Query("SELECT * FROM chat_history WHERE userId = :userId ORDER BY timestamp ASC")
    fun observeUserHistory(userId: String): Flow<List<ChatHistoryEntity>>

    @Query("DELETE FROM chat_history WHERE id = :id")
    suspend fun deleteById(id: String)

    @Query("DELETE FROM chat_history WHERE userId = :userId")
    suspend fun clearUserHistory(userId: String)

    @Query("DELETE FROM chat_history")
    suspend fun clearAll()
}

// ==================== 12. CONVERSATIONS DAO ====================
@Dao
interface ConversationDao {

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(conversation: ConversationEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(conversations: List<ConversationEntity>)

    @Query("SELECT * FROM conversations WHERE id = :id LIMIT 1")
    suspend fun getById(id: String): ConversationEntity?

    @Query("SELECT * FROM conversations WHERE serverId = :serverId LIMIT 1")
    suspend fun getByServerId(serverId: String): ConversationEntity?

    @Query("SELECT * FROM conversations WHERE userId = :userId ORDER BY updatedAt DESC")
    suspend fun getUserConversations(userId: String): List<ConversationEntity>

    @Query("SELECT * FROM conversations WHERE userId = :userId ORDER BY updatedAt DESC")
    fun observeUserConversations(userId: String): Flow<List<ConversationEntity>>

    @Query("DELETE FROM conversations WHERE id = :id")
    suspend fun deleteById(id: String)

    @Query("DELETE FROM conversations WHERE userId = :userId")
    suspend fun clearUserConversations(userId: String)

    @Query("DELETE FROM conversations")
    suspend fun clearAll()
}

// ==================== 13. SHARED CONVERSATIONS DAO ====================
@Dao
interface SharedConversationDao {

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entity: SharedConversationEntity)

    @Query("SELECT * FROM shared_conversations WHERE token = :token AND expiry > :now LIMIT 1")
    suspend fun getValidByToken(token: String, now: Long = System.currentTimeMillis()): SharedConversationEntity?

    @Query("DELETE FROM shared_conversations WHERE token = :token")
    suspend fun deleteByToken(token: String)

    @Query("DELETE FROM shared_conversations WHERE expiry <= :now")
    suspend fun deleteExpired(now: Long = System.currentTimeMillis())

    @Query("DELETE FROM shared_conversations")
    suspend fun clearAll()
}

// ==================== 14. FILE METADATA DAO ====================
@Dao
interface FileMetaDao {

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(meta: FileMetaEntity)

    @Query("SELECT * FROM files WHERE id = :id LIMIT 1")
    suspend fun getById(id: String): FileMetaEntity?

    @Query("SELECT * FROM files")
    suspend fun getAll(): List<FileMetaEntity>

    @Query("SELECT * FROM files WHERE id NOT LIKE 'thumb_%'")
    suspend fun getAllBlobs(): List<FileMetaEntity>

    @Query("SELECT * FROM files WHERE id LIKE 'thumb_%'")
    suspend fun getAllThumbnails(): List<FileMetaEntity>

    @Query("DELETE FROM files WHERE id = :id")
    suspend fun deleteById(id: String)

    @Query("DELETE FROM files WHERE id IN (:ids)")
    suspend fun deleteByIds(ids: List<String>)

    @Query("DELETE FROM files")
    suspend fun clearAll()
}

// ==================== 15. NOTIFICATIONS DAO ====================
@Dao
interface NotificationDao {

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(notification: NotificationEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(notifications: List<NotificationEntity>)

    @Query("SELECT * FROM notifications WHERE id = :id LIMIT 1")
    suspend fun getById(id: String): NotificationEntity?

    @Query("SELECT * FROM notifications WHERE serverId = :serverId LIMIT 1")
    suspend fun getByServerId(serverId: String): NotificationEntity?

    @Query("SELECT * FROM notifications WHERE userId = :userId AND archived = 0 ORDER BY pinned DESC, timestamp DESC")
    suspend fun getActiveUserNotifications(userId: String): List<NotificationEntity>

    @Query("SELECT * FROM notifications WHERE userId = :userId AND archived = 0 ORDER BY pinned DESC, timestamp DESC")
    fun observeActiveUserNotifications(userId: String): Flow<List<NotificationEntity>>

    @Query("SELECT * FROM notifications WHERE userId = :userId AND archived = 1 ORDER BY timestamp DESC")
    suspend fun getArchivedUserNotifications(userId: String): List<NotificationEntity>

    @Query("SELECT COUNT(*) FROM notifications WHERE userId = :userId AND read = 0 AND archived = 0")
    fun observeUnreadCount(userId: String): Flow<Int>

    @Query("UPDATE notifications SET read = 1 WHERE id = :id")
    suspend fun markAsRead(id: String)

    @Query("UPDATE notifications SET read = 1 WHERE userId = :userId AND read = 0")
    suspend fun markAllAsRead(userId: String)

    @Query("UPDATE notifications SET pinned = :pinned WHERE id = :id")
    suspend fun setPinned(id: String, pinned: Boolean)

    @Query("UPDATE notifications SET archived = :archived WHERE id = :id")
    suspend fun setArchived(id: String, archived: Boolean)

    @Query("DELETE FROM notifications WHERE id = :id")
    suspend fun deleteById(id: String)

    @Query("DELETE FROM notifications WHERE userId = :userId")
    suspend fun clearUserNotifications(userId: String)

    @Query("DELETE FROM notifications")
    suspend fun clearAll()
}

// ==================== 16. PUBLIC ASSETS DAO ====================
@Dao
interface PublicAssetDao {

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(asset: PublicAssetEntity)

    @Query("SELECT * FROM public_assets WHERE key = :key LIMIT 1")
    suspend fun getByKey(key: String): PublicAssetEntity?

    @Query("SELECT * FROM public_assets ORDER BY updatedAt DESC")
    suspend fun getAll(): List<PublicAssetEntity>

    @Query("DELETE FROM public_assets WHERE key = :key")
    suspend fun deleteByKey(key: String)

    @Query("DELETE FROM public_assets")
    suspend fun clearAll()
}

// ==================== 17. PUBLIC ASSET VERSIONS DAO ====================
@Dao
interface PublicAssetVersionDao {

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entity: PublicAssetVersionEntity)

    @Query("SELECT * FROM public_asset_versions WHERE id = 'versions' LIMIT 1")
    suspend fun getVersions(): PublicAssetVersionEntity?

    @Query("DELETE FROM public_asset_versions")
    suspend fun clearAll()
}