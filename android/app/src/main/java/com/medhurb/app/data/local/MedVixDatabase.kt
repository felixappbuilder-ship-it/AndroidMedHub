package com.medhurb.app.data.local

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.withTransaction
import androidx.sqlite.db.SupportSQLiteDatabase
import com.medhurb.app.data.local.dao.AnalyticsDao
import com.medhurb.app.data.local.dao.ChatHistoryDao
import com.medhurb.app.data.local.dao.ConversationDao
import com.medhurb.app.data.local.dao.ExamDao
import com.medhurb.app.data.local.dao.FileMetaDao
import com.medhurb.app.data.local.dao.NoteDao
import com.medhurb.app.data.local.dao.NotificationDao
import com.medhurb.app.data.local.dao.PublicAssetDao
import com.medhurb.app.data.local.dao.PublicAssetVersionDao
import com.medhurb.app.data.local.dao.QuestionDao
import com.medhurb.app.data.local.dao.SecurityDao
import com.medhurb.app.data.local.dao.SettingsDao
import com.medhurb.app.data.local.dao.SharedConversationDao
import com.medhurb.app.data.local.dao.SharedExamDao
import com.medhurb.app.data.local.dao.SubscriptionDao
import com.medhurb.app.data.local.dao.SyncQueueDao
import com.medhurb.app.data.local.dao.UserDao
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
import com.medhurb.app.data.local.storage.StorageLayout
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.InputStream
import java.util.UUID

@Database(
    entities = [
        UserEntity::class,
        SubscriptionEntity::class,
        ExamEntity::class,
        QuestionEntity::class,
        SyncQueueEntity::class,
        SecurityEntity::class,
        AnalyticsEntity::class,
        SettingEntity::class,
        SharedExamEntity::class,
        NoteEntity::class,
        ChatHistoryEntity::class,
        ConversationEntity::class,
        SharedConversationEntity::class,
        FileMetaEntity::class,
        NotificationEntity::class,
        PublicAssetEntity::class,
        PublicAssetVersionEntity::class
    ],
    version = 1,
    exportSchema = true
)
abstract class MedVixDatabase : RoomDatabase() {

    abstract fun userDao(): UserDao
    abstract fun subscriptionDao(): SubscriptionDao
    abstract fun examDao(): ExamDao
    abstract fun questionDao(): QuestionDao
    abstract fun syncQueueDao(): SyncQueueDao
    abstract fun securityDao(): SecurityDao
    abstract fun analyticsDao(): AnalyticsDao
    abstract fun settingsDao(): SettingsDao
    abstract fun sharedExamDao(): SharedExamDao
    abstract fun noteDao(): NoteDao
    abstract fun chatHistoryDao(): ChatHistoryDao
    abstract fun conversationDao(): ConversationDao
    abstract fun sharedConversationDao(): SharedConversationDao
    abstract fun fileMetaDao(): FileMetaDao
    abstract fun notificationDao(): NotificationDao
    abstract fun publicAssetDao(): PublicAssetDao
    abstract fun publicAssetVersionDao(): PublicAssetVersionDao

    companion object {
        private const val DATABASE_NAME = "medvix_local.db"
        private const val FILES_NAMESPACE = "files"
        private const val FILES_COLLECTION = "blobs"
        private const val PUBLIC_ASSETS_NAMESPACE = "public-assets"
        private const val PUBLIC_ASSETS_COLLECTION = "assets"
        private const val BLOB_FILENAME = "blob.bin"
        private const val THUMB_PREFIX = "thumb_"
        private const val THIRTY_DAYS_MS = 30L * 24L * 60L * 60L * 1000L

        @Volatile
        private var INSTANCE: MedVixDatabase? = null

        private val dbScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

        fun getInstance(context: Context): MedVixDatabase {
            return INSTANCE ?: synchronized(this) {
                INSTANCE ?: buildDatabase(context.applicationContext).also { INSTANCE = it }
            }
        }

        private fun buildDatabase(appContext: Context): MedVixDatabase {
            return Room.databaseBuilder(
                appContext,
                MedVixDatabase::class.java,
                DATABASE_NAME
            )
                .addCallback(object : Callback() {
                    override fun onOpen(db: SupportSQLiteDatabase) {
                        super.onOpen(db)
                        dbScope.launch {
                            runStartupMaintenance(appContext)
                        }
                    }
                })
                .build()
        }

        private suspend fun runStartupMaintenance(appContext: Context) {
            try {
                StorageLayout.persistLayoutDescriptor(appContext)
                val database = getInstance(appContext)
                val now = System.currentTimeMillis()
                database.sharedExamDao().deleteExpired(now)
                database.sharedConversationDao().deleteExpired(now)
                database.securityDao().pruneOldLogs(now - THIRTY_DAYS_MS)

                // Mirror db.js: run split-brain disk reconciliation 2 seconds after DB open
                delay(2_000L)
                database.syncDiskAndDatabase(appContext)
            } catch (_: Exception) {
                // Non-fatal startup maintenance; never crash app launch
            }
        }
    }

    // ==================== SPLIT-BRAIN RECONCILIATION (db.js) ====================

    /**
     * Reconciles Room metadata rows against physical files across all mounted storage roots:
     *  1. Prunes DB rows in `files` and `public_assets` whose disk files no longer exist
     *     (e.g., removable SD card ejected or cache cleared by Android OS).
     *  2. Recovers orphaned `blob.bin` folders found on disk back into Room metadata.
     */
    suspend fun syncDiskAndDatabase(context: Context) = withContext(Dispatchers.IO) {
        val appContext = context.applicationContext

        // --- Pass 1A: Prune missing `files` and `thumb_*` metadata rows ---
        val trackedFiles = fileMetaDao().getAll()
        val staleFileIds = mutableListOf<String>()
        for (meta in trackedFiles) {
            val existsOnDisk = if (meta.id.startsWith(THUMB_PREFIX)) {
                val key = meta.id.removePrefix(THUMB_PREFIX)
                val ext = meta.ext?.takeIf { it.isNotBlank() } ?: "jpg"
                StorageLayout.loadBlobAt(appContext, StorageLayout.thumbnailPath(key, ext)) != null
            } else {
                StorageLayout.itemExists(appContext, FILES_NAMESPACE, FILES_COLLECTION, meta.id)
            }
            if (!existsOnDisk) {
                staleFileIds.add(meta.id)
            }
        }
        if (staleFileIds.isNotEmpty()) {
            fileMetaDao().deleteByIds(staleFileIds)
        }

        // --- Pass 1B: Prune missing `public_assets` metadata rows ---
        val trackedAssets = publicAssetDao().getAll()
        for (asset in trackedAssets) {
            val existsOnDisk = StorageLayout.itemExists(
                appContext,
                PUBLIC_ASSETS_NAMESPACE,
                PUBLIC_ASSETS_COLLECTION,
                asset.key
            )
            if (!existsOnDisk) {
                publicAssetDao().deleteByKey(asset.key)
            }
        }

        // --- Pass 2: Recover orphaned disk blobs into Room ---
        val existingFileIds = fileMetaDao().getAll().mapTo(HashSet()) { it.id }
        val existingAssetKeys = publicAssetDao().getAll().mapTo(HashSet()) { it.key }

        for (root in StorageLayout.getAvailableRoots(appContext)) {
            if (!root.available) continue

            // Recover content/files/blobs/{id}/blob.bin
            val blobsDir = File(root.directory, StorageLayout.collectionPath(FILES_NAMESPACE, FILES_COLLECTION))
            blobsDir.listFiles()?.filter { it.isDirectory }?.forEach { itemDir ->
                val itemId = itemDir.name
                val blobFile = File(itemDir, BLOB_FILENAME)
                if (blobFile.isFile && blobFile.length() > 0L && !existingFileIds.contains(itemId)) {
                    fileMetaDao().upsert(
                        FileMetaEntity(
                            id = itemId,
                            location = "disk",
                            size = blobFile.length(),
                            mimeType = "application/octet-stream",
                            storedAt = blobFile.lastModified().takeIf { it > 0L } ?: System.currentTimeMillis()
                        )
                    )
                    existingFileIds.add(itemId)
                }
            }

            // Recover content/public-assets/assets/{key}/blob.bin
            val assetsDir = File(
                root.directory,
                StorageLayout.collectionPath(PUBLIC_ASSETS_NAMESPACE, PUBLIC_ASSETS_COLLECTION)
            )
            assetsDir.listFiles()?.filter { it.isDirectory }?.forEach { itemDir ->
                val assetKey = itemDir.name
                val blobFile = File(itemDir, BLOB_FILENAME)
                if (blobFile.isFile && blobFile.length() > 0L && !existingAssetKeys.contains(assetKey)) {
                    publicAssetDao().upsert(
                        PublicAssetEntity(
                            key = assetKey,
                            location = "disk",
                            size = blobFile.length(),
                            mimeType = "application/octet-stream",
                            updatedAt = blobFile.lastModified().takeIf { it > 0L } ?: System.currentTimeMillis()
                        )
                    )
                    existingAssetKeys.add(assetKey)
                }
            }
        }
    }

    // ==================== FILE BLOB & THUMBNAIL FACADE ====================

    suspend fun saveFileBlob(
        context: Context,
        id: String,
        mimeType: String = "application/octet-stream",
        openStream: () -> InputStream
    ): Boolean = withContext(Dispatchers.IO) {
        val result = StorageLayout.saveItemFiles(
            context = context,
            namespace = FILES_NAMESPACE,
            collection = FILES_COLLECTION,
            id = id,
            files = listOf(
                StorageLayout.ItemFilePayload(
                    filename = BLOB_FILENAME,
                    mimeType = mimeType,
                    openStream = openStream
                )
            )
        )
        if (!result.ok) return@withContext false

        fileMetaDao().upsert(
            FileMetaEntity(
                id = id,
                location = "disk",
                size = result.totalSize,
                mimeType = mimeType,
                storedAt = System.currentTimeMillis()
            )
        )
        true
    }

    fun loadFileBlob(context: Context, id: String): File? {
        return StorageLayout.loadItemFile(
            context = context,
            namespace = FILES_NAMESPACE,
            collection = FILES_COLLECTION,
            id = id,
            filename = BLOB_FILENAME
        )
    }

    suspend fun deleteFileBlob(context: Context, id: String): Boolean = withContext(Dispatchers.IO) {
        val deletedDisk = StorageLayout.deleteItemFiles(
            context = context,
            namespace = FILES_NAMESPACE,
            collection = FILES_COLLECTION,
            id = id
        )
        fileMetaDao().deleteById(id)
        deletedDisk
    }

    suspend fun saveThumbnail(
        context: Context,
        id: String,
        ext: String = "jpg",
        mimeType: String = "image/jpeg",
        openStream: () -> InputStream
    ): Boolean = withContext(Dispatchers.IO) {
        val cleanExt = ext.trimStart('.').lowercase().ifEmpty { "jpg" }
        val relPath = StorageLayout.thumbnailPath(id, cleanExt)
        val saved = StorageLayout.saveBlobAt(context, relPath, openStream)
        if (!saved) return@withContext false

        val fileSize = StorageLayout.loadBlobAt(context, relPath)?.length() ?: 0L
        fileMetaDao().upsert(
            FileMetaEntity(
                id = "$THUMB_PREFIX$id",
                location = "disk",
                ext = cleanExt,
                size = fileSize,
                mimeType = mimeType,
                storedAt = System.currentTimeMillis()
            )
        )
        true
    }

    suspend fun loadThumbnail(context: Context, id: String): File? = withContext(Dispatchers.IO) {
        val meta = fileMetaDao().getById("$THUMB_PREFIX$id")
        val ext = meta?.ext?.takeIf { it.isNotBlank() } ?: "jpg"
        StorageLayout.loadBlobAt(context, StorageLayout.thumbnailPath(id, ext))
    }

    suspend fun deleteThumbnail(context: Context, id: String): Boolean = withContext(Dispatchers.IO) {
        val meta = fileMetaDao().getById("$THUMB_PREFIX$id")
        val ext = meta?.ext?.takeIf { it.isNotBlank() } ?: "jpg"
        val deleted = StorageLayout.deleteBlobAt(context, StorageLayout.thumbnailPath(id, ext))
        fileMetaDao().deleteById("$THUMB_PREFIX$id")
        deleted
    }

    // ==================== PUBLIC ASSETS FACADE ====================

    suspend fun savePublicAssetBlob(
        context: Context,
        key: String,
        mimeType: String,
        metadataJson: String = "{}",
        openStream: () -> InputStream
    ): Boolean = withContext(Dispatchers.IO) {
        val result = StorageLayout.saveItemFiles(
            context = context,
            namespace = PUBLIC_ASSETS_NAMESPACE,
            collection = PUBLIC_ASSETS_COLLECTION,
            id = key,
            files = listOf(
                StorageLayout.ItemFilePayload(
                    filename = BLOB_FILENAME,
                    mimeType = mimeType,
                    openStream = openStream
                )
            )
        )
        if (!result.ok) return@withContext false

        publicAssetDao().upsert(
            PublicAssetEntity(
                key = key,
                location = "disk",
                size = result.totalSize,
                mimeType = mimeType,
                metadataJson = metadataJson,
                updatedAt = System.currentTimeMillis()
            )
        )
        true
    }

    fun loadPublicAssetBlob(context: Context, key: String): File? {
        return StorageLayout.loadItemFile(
            context = context,
            namespace = PUBLIC_ASSETS_NAMESPACE,
            collection = PUBLIC_ASSETS_COLLECTION,
            id = key,
            filename = BLOB_FILENAME
        )
    }

    suspend fun deletePublicAssetBlob(context: Context, key: String): Boolean = withContext(Dispatchers.IO) {
        val deleted = StorageLayout.deleteItemFiles(
            context = context,
            namespace = PUBLIC_ASSETS_NAMESPACE,
            collection = PUBLIC_ASSETS_COLLECTION,
            id = key
        )
        publicAssetDao().deleteByKey(key)
        deleted
    }

    // ==================== SYNC QUEUE & SECURITY HELPERS ====================

    suspend fun enqueueSyncItem(
        type: String,
        dataJson: String,
        userId: String? = null
    ): Long {
        val resolvedUserId = userId
            ?: userDao().getCurrentUser()?.id
            ?: "anonymous"
        return syncQueueDao().insert(
            SyncQueueEntity(
                type = type,
                dataJson = dataJson,
                userId = resolvedUserId,
                timestamp = System.currentTimeMillis(),
                attempts = 0
            )
        )
    }

    suspend fun saveSecurityRecord(id: String, entryType: String, payloadJson: String) {
        securityDao().upsert(
            SecurityEntity(
                id = id,
                entryType = entryType,
                timestamp = System.currentTimeMillis(),
                payloadJson = payloadJson
            )
        )
    }

    suspend fun appendSecurityLog(payloadJson: String) {
        val now = System.currentTimeMillis()
        val id = "log_${now}_${UUID.randomUUID().toString().take(8)}"
        securityDao().upsert(
            SecurityEntity(
                id = id,
                entryType = "log",
                timestamp = now,
                payloadJson = payloadJson
            )
        )
    }

    // ==================== SESSION LOGOUT & FULL RESET ====================

    /**
     * Clears user-specific records on sign-out while preserving offline downloaded
     * questions, public assets, and app settings.
     */
    suspend fun clearUserSessionData() {
        withTransaction {
            userDao().clearAll()
            subscriptionDao().clearAll()
            examDao().clearAll()
            noteDao().clearAll()
            chatHistoryDao().clearAll()
            conversationDao().clearAll()
            notificationDao().clearAll()
            syncQueueDao().clearAll()
        }
    }

    /**
     * Full local reset (wipes all Room tables + StorageLayout disk directories).
     */
    suspend fun clearEverything(context: Context) = withContext(Dispatchers.IO) {
        clearAllTables()
        StorageLayout.deleteNamespaceFiles(context, FILES_NAMESPACE)
        StorageLayout.deleteNamespaceFiles(context, PUBLIC_ASSETS_NAMESPACE)
        StorageLayout.clearCache(context)
    }
}