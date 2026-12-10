package com.medhurb.app.data.local.storage

import android.content.Context
import android.os.Environment
import android.os.StatFs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.io.InputStream
import java.text.Normalizer
import java.util.concurrent.ConcurrentHashMap

/**
 * Native Kotlin replacement for scripts/db/layout.js, app-storage.js, and content-store.js.
 *
 * Uses Android's Context.filesDir, Context.getExternalFilesDirs(), Environment.isExternalStorageRemovable(),
 * StatFs, and direct java.io.File streams (eliminating Base64 bridge chunking and WebView OOM caps)
 * while preserving the exact 3-root directory structure on disk:
 *   [root]/content/{namespace}/{collection}/{itemId}/...
 *   [root]/cache/{thumbnails|manifests|tmp}/...
 *   [root]/system/layout.json
 */
object StorageLayout {

    const val LAYOUT_VERSION = 1
    private const val LAYOUT_FILE = "system/layout.json"
    private const val PREFS_NAME = "medvix_storage_prefs"
    private const val KEY_PREFERRED_ROOT = "preferred_root"

    private val NAMESPACE_REGEX = Regex("^[a-z0-9][a-z0-9-]{0,62}$")
    private val DIACRITICS_REGEX = Regex("[\\u0300-\\u036f]")
    private val NON_ALNUM_REGEX = Regex("[^a-z0-9]+")
    private val TRIM_HYPHENS_REGEX = Regex("^-+|-+$")

    private val namespaces = ConcurrentHashMap<String, NamespaceSpec>()

    private val json = Json {
        prettyPrint = true
        ignoreUnknownKeys = true
    }

    init {
        // Default internal namespaces registered by db.js + resource browser
        registerNamespace("files", "Internal: file blobs")
        registerNamespace("public-assets", "Internal: public assets")
        registerNamespace("resources", "Offline medical textbooks, notes, and slides")
    }

    enum class RootType(val id: String) {
        INTERNAL("internal"),
        EXTERNAL("external"),
        SDCARD("sdcard");

        companion object {
            fun fromId(id: String?): RootType? = entries.find { it.id == id }
        }
    }

    @Serializable
    data class NamespaceSpec(
        val name: String,
        val description: String = ""
    )

    @Serializable
    data class LayoutDescriptor(
        val version: Int,
        val created: Long,
        val namespaces: List<NamespaceSpec>
    )

    data class StorageRootInfo(
        val type: RootType,
        val directory: File,
        val available: Boolean,
        val removable: Boolean,
        val freeBytes: Long,
        val isCurrent: Boolean,
        val volumeId: String
    )

    data class ItemFilePayload(
        val filename: String,
        val mimeType: String = "application/octet-stream",
        val openStream: () -> InputStream
    )

    data class SavedFileMeta(
        val name: String,
        val size: Long,
        val mimeType: String
    )

    data class SaveItemResult(
        val ok: Boolean,
        val itemPath: String? = null,
        val files: List<SavedFileMeta> = emptyList(),
        val totalSize: Long = 0L,
        val error: String? = null
    )

    data class MigrationProgress(
        val phase: String, // "scan" | "migrate" | "skip" | "fail" | "complete"
        val relativePath: String? = null,
        val sourceRoot: RootType? = null,
        val targetRoot: RootType,
        val bytes: Long = 0L,
        val index: Int = 0,
        val total: Int = 0,
        val migratedCount: Int = 0,
        val skippedCount: Int = 0,
        val failedCount: Int = 0
    )

    // ==================== SLUGS & NAMESPACES (layout.js) ====================

    fun slug(input: String?): String {
        val raw = input?.takeIf { it.isNotBlank() } ?: return "unknown"
        val normalized = Normalizer.normalize(raw.lowercase(), Normalizer.Form.NFKD)
        return normalized
            .replace(DIACRITICS_REGEX, "")
            .replace(NON_ALNUM_REGEX, "-")
            .replace(TRIM_HYPHENS_REGEX, "")
            .take(64)
            .ifEmpty { "unknown" }
    }

    fun registerNamespace(name: String, description: String = ""): Boolean {
        if (!NAMESPACE_REGEX.matches(name)) return false
        namespaces[name] = NamespaceSpec(name = name, description = description)
        return true
    }

    fun isNamespaceRegistered(name: String): Boolean = namespaces.containsKey(name)

    fun getRegisteredNamespaces(): List<NamespaceSpec> = namespaces.values.toList()

    // ==================== RELATIVE PATH COMPUTATION ====================

    fun namespacePath(namespace: String): String = "content/${slug(namespace)}"

    fun collectionPath(namespace: String, collection: String): String =
        "${namespacePath(namespace)}/${slug(collection)}"

    fun itemPath(namespace: String, collection: String, itemId: String): String =
        "${collectionPath(namespace, collection)}/${slug(itemId)}"

    fun itemFilePath(namespace: String, collection: String, itemId: String, filename: String): String =
        "${itemPath(namespace, collection, itemId)}/$filename"

    fun itemMetaPath(namespace: String, collection: String, itemId: String): String =
        "${itemPath(namespace, collection, itemId)}/meta.json"

    fun thumbnailPath(key: String, ext: String = "jpg"): String =
        "cache/thumbnails/${slug(key)}.$ext"

    fun manifestPath(name: String): String =
        "cache/manifests/${slug(name)}.json"

    fun tmpPath(uuid: String): String =
        "cache/tmp/${slug(uuid)}.part"

    // ==================== MULTI-ROOT RESOLUTION (app-storage.js) ====================

    fun getPreferredRoot(context: Context): RootType {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val saved = prefs.getString(KEY_PREFERRED_ROOT, RootType.INTERNAL.id)
        return RootType.fromId(saved) ?: RootType.INTERNAL
    }

    fun setPreferredRoot(context: Context, target: RootType): Boolean {
        val available = getAvailableRoots(context).find { it.type == target && it.available }
            ?: return false
        if (!available.directory.exists()) available.directory.mkdirs()

        context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_PREFERRED_ROOT, target.id)
            .apply()
        return true
    }

    /**
     * Resolves all mounted storage roots:
     *  - INTERNAL: context.filesDir/medvix
     *  - EXTERNAL: primary emulated external files dir
     *  - SDCARD: physical removable external volume (Environment.isExternalStorageRemovable == true)
     */
    fun getAvailableRoots(context: Context): List<StorageRootInfo> {
        val appContext = context.applicationContext
        val preferred = getPreferredRoot(appContext)
        val detected = mutableListOf<Triple<RootType, File, Boolean>>()

        // 1. Internal storage (always available)
        val internalDir = File(appContext.filesDir, "medvix")
        detected.add(Triple(RootType.INTERNAL, internalDir, false))

        // 2. External emulated + removable SD card volumes
        val externalDirs = appContext.getExternalFilesDirs(null)
        for (dir in externalDirs) {
            if (dir == null) continue
            val mounted = Environment.getExternalStorageState(dir) == Environment.MEDIA_MOUNTED
            if (!mounted) continue

            val isRemovable = try {
                Environment.isExternalStorageRemovable(dir)
            } catch (_: Exception) {
                false
            }
            val type = if (isRemovable) RootType.SDCARD else RootType.EXTERNAL
            if (detected.none { it.first == type }) {
                detected.add(Triple(type, File(dir, "medvix"), isRemovable))
            }
        }

        val activeWriteType = if (detected.any { it.first == preferred }) {
            preferred
        } else {
            RootType.INTERNAL
        }

        return detected.map { (type, dir, removable) ->
            if (!dir.exists()) dir.mkdirs()
            val freeBytes = try {
                StatFs(dir.absolutePath).availableBytes
            } catch (_: Exception) {
                0L
            }
            StorageRootInfo(
                type = type,
                directory = dir,
                available = dir.exists() && dir.canWrite(),
                removable = removable,
                freeBytes = freeBytes,
                isCurrent = type == activeWriteType,
                volumeId = "${type.id}:${dir.absolutePath.hashCode().toUInt().toString(16)}"
            )
        }
    }

    /**
     * Returns the active write root directory (falls back to INTERNAL if SD card is ejected).
     */
    fun getActiveWriteRoot(context: Context): StorageRootInfo {
        val roots = getAvailableRoots(context)
        return roots.firstOrNull { it.isCurrent }
            ?: roots.first { it.type == RootType.INTERNAL }
    }

    /**
     * Searches all mounted roots for an existing file/directory so switching storage
     * preferences never strands downloaded content.
     */
    fun resolveExistingFile(context: Context, relativePath: String): File? {
        val cleanRel = relativePath.trimStart('/')
        val roots = getAvailableRoots(context)
        // Check active write root first, then remaining roots
        val ordered = roots.sortedByDescending { it.isCurrent }
        for (root in ordered) {
            val candidate = File(root.directory, cleanRel)
            if (candidate.exists()) return candidate
        }
        return null
    }

    fun resolveWriteFile(context: Context, relativePath: String): File {
        val cleanRel = relativePath.trimStart('/')
        val writeRoot = getActiveWriteRoot(context)
        val target = File(writeRoot.directory, cleanRel)
        target.parentFile?.mkdirs()
        return target
    }

    fun fileInRoot(context: Context, relativePath: String, rootType: RootType): Boolean {
        val root = getAvailableRoots(context).find { it.type == rootType && it.available }
            ?: return false
        return File(root.directory, relativePath.trimStart('/')).exists()
    }

    // ==================== BOOT SCAFFOLD & DESCRIPTOR (layout.js) ====================

    fun scaffoldDirectories(context: Context): Boolean {
        val writeRoot = getActiveWriteRoot(context).directory
        val baseDirs = listOf(
            "content",
            "cache",
            "cache/thumbnails",
            "cache/manifests",
            "cache/tmp",
            "system"
        )
        for (rel in baseDirs) {
            File(writeRoot, rel).mkdirs()
        }
        for (ns in namespaces.values) {
            File(writeRoot, namespacePath(ns.name)).mkdirs()
        }
        return true
    }

    fun persistLayoutDescriptor(context: Context): Boolean {
        return try {
            scaffoldDirectories(context)
            val descriptor = LayoutDescriptor(
                version = LAYOUT_VERSION,
                created = System.currentTimeMillis(),
                namespaces = getRegisteredNamespaces()
            )
            val file = resolveWriteFile(context, LAYOUT_FILE)
            file.writeText(json.encodeToString(descriptor), Charsets.UTF_8)
            true
        } catch (_: Exception) {
            false
        }
    }

    fun readLayoutDescriptor(context: Context): LayoutDescriptor? {
        return try {
            val file = resolveExistingFile(context, LAYOUT_FILE) ?: return null
            json.decodeFromString<LayoutDescriptor>(file.readText(Charsets.UTF_8))
        } catch (_: Exception) {
            null
        }
    }

    // ==================== ITEM FILE CRUD (content-store.js) ====================

    /**
     * Atomically writes all files for an item into the active write root.
     * Deletes any previous copy across all roots first; rolls back (deletes item folder)
     * if any file write fails or if the active root changes mid-write (e.g., SD card ejected).
     */
    suspend fun saveItemFiles(
        context: Context,
        namespace: String,
        collection: String,
        id: String,
        files: List<ItemFilePayload>
    ): SaveItemResult = withContext(Dispatchers.IO) {
        if (!isNamespaceRegistered(namespace)) {
            return@withContext SaveItemResult(false, error = "Namespace '$namespace' is not registered")
        }
        if (files.isEmpty()) {
            return@withContext SaveItemResult(false, error = "files must not be empty")
        }

        val itemRelDir = itemPath(namespace, collection, id)

        // Remove any existing copy across all roots to prevent split-root duplicates
        deleteItemFiles(context, namespace, collection, id)

        val initialRoot = getActiveWriteRoot(context)
        val itemDir = File(initialRoot.directory, itemRelDir)
        if (!itemDir.mkdirs() && !itemDir.exists()) {
            return@withContext SaveItemResult(false, error = "Could not create item directory")
        }

        val savedMeta = mutableListOf<SavedFileMeta>()
        var totalBytes = 0L

        for (payload in files) {
            // Guard against SD card ejection mid-batch
            if (getActiveWriteRoot(context).type != initialRoot.type) {
                itemDir.deleteRecursively()
                return@withContext SaveItemResult(false, error = "Storage root changed mid-write")
            }

            val destFile = File(itemDir, payload.filename)
            destFile.parentFile?.mkdirs()

            val writeOk = try {
                payload.openStream().use { input ->
                    destFile.outputStream().buffered(64 * 1024).use { output ->
                        input.copyTo(output)
                    }
                }
                true
            } catch (_: Exception) {
                false
            }

            if (!writeOk || !destFile.exists()) {
                itemDir.deleteRecursively()
                return@withContext SaveItemResult(false, error = "Write failed for ${payload.filename}")
            }

            val fileSize = destFile.length()
            savedMeta.add(SavedFileMeta(payload.filename, fileSize, payload.mimeType))
            totalBytes += fileSize
        }

        SaveItemResult(
            ok = true,
            itemPath = itemRelDir,
            files = savedMeta,
            totalSize = totalBytes
        )
    }

    fun itemExists(context: Context, namespace: String, collection: String, id: String): Boolean {
        val dir = resolveExistingFile(context, itemPath(namespace, collection, id)) ?: return false
        return dir.isDirectory && (dir.listFiles()?.any { it.isFile } == true)
    }

    fun loadItemFile(
        context: Context,
        namespace: String,
        collection: String,
        id: String,
        filename: String
    ): File? {
        val file = resolveExistingFile(context, itemFilePath(namespace, collection, id, filename))
        return file?.takeIf { it.isFile && it.canRead() }
    }

    fun deleteItemFiles(context: Context, namespace: String, collection: String, id: String): Boolean {
        val rel = itemPath(namespace, collection, id)
        var allDeleted = true
        for (root in getAvailableRoots(context)) {
            val dir = File(root.directory, rel)
            if (dir.exists() && !dir.deleteRecursively()) {
                allDeleted = false
            }
        }
        return allDeleted
    }

    fun deleteNamespaceFiles(context: Context, namespace: String): Boolean {
        val rel = namespacePath(namespace)
        var allDeleted = true
        for (root in getAvailableRoots(context)) {
            val dir = File(root.directory, rel)
            if (dir.exists() && !dir.deleteRecursively()) {
                allDeleted = false
            }
        }
        return allDeleted
    }

    // ==================== SINGLE BLOB HELPERS (Thumbnails / Manifests) ====================

    suspend fun saveBlobAt(
        context: Context,
        relativePath: String,
        openStream: () -> InputStream
    ): Boolean = withContext(Dispatchers.IO) {
        try {
            deleteBlobAt(context, relativePath)
            val dest = resolveWriteFile(context, relativePath)
            openStream().use { input ->
                dest.outputStream().buffered(32 * 1024).use { output ->
                    input.copyTo(output)
                }
            }
            dest.exists()
        } catch (_: Exception) {
            false
        }
    }

    fun loadBlobAt(context: Context, relativePath: String): File? {
        return resolveExistingFile(context, relativePath)?.takeIf { it.isFile && it.canRead() }
    }

    fun deleteBlobAt(context: Context, relativePath: String): Boolean {
        val cleanRel = relativePath.trimStart('/')
        var ok = true
        for (root in getAvailableRoots(context)) {
            val f = File(root.directory, cleanRel)
            if (f.exists() && !f.delete()) ok = false
        }
        return ok
    }

    // ==================== RESUMABLE ROOT MIGRATION (content-store.js) ====================

    /**
     * Streams progress while migrating all files under [subpath] (default "content")
     * from every non-target root into [targetRootType].
     * Copy + size-verify + delete guarantees zero data loss on interruption.
     */
    fun migrateContentToRoot(
        context: Context,
        targetRootType: RootType,
        subpath: String = "content"
    ): Flow<MigrationProgress> = flow {
        val appContext = context.applicationContext
        val roots = getAvailableRoots(appContext)
        val targetRoot = roots.find { it.type == targetRootType && it.available }
            ?: return@flow

        val sourceRoots = roots.filter { it.available && it.type != targetRootType }
        if (sourceRoots.isEmpty()) {
            emit(MigrationProgress(phase = "complete", targetRoot = targetRootType))
            return@flow
        }

        val work = mutableListOf<Pair<String, StorageRootInfo>>()
        for (src in sourceRoots) {
            emit(MigrationProgress(phase = "scan", sourceRoot = src.type, targetRoot = targetRootType))
            val base = File(src.directory, subpath)
            if (!base.exists()) continue
            base.walkTopDown().filter { it.isFile }.forEach { file ->
                val rel = file.relativeTo(src.directory).path.replace(File.separatorChar, '/')
                work.add(rel to src)
            }
        }

        val total = work.size
        var migrated = 0
        var skipped = 0
        var failed = 0

        work.forEachIndexed { idx, (rel, srcRoot) ->
            kotlin.coroutines.coroutineContext.ensureActive()
            val index = idx + 1
            val srcFile = File(srcRoot.directory, rel)
            val dstFile = File(targetRoot.directory, rel)

            if (dstFile.exists() && dstFile.length() == srcFile.length()) {
                srcFile.delete()
                skipped++
                emit(
                    MigrationProgress(
                        phase = "skip",
                        relativePath = rel,
                        sourceRoot = srcRoot.type,
                        targetRoot = targetRootType,
                        index = index,
                        total = total,
                        migratedCount = migrated,
                        skippedCount = skipped,
                        failedCount = failed
                    )
                )
                return@forEachIndexed
            }

            val bytes = srcFile.length()
            val moved = try {
                dstFile.parentFile?.mkdirs()
                srcFile.inputStream().buffered(64 * 1024).use { input ->
                    dstFile.outputStream().buffered(64 * 1024).use { output ->
                        input.copyTo(output)
                    }
                }
                if (dstFile.exists() && dstFile.length() == bytes) {
                    srcFile.delete()
                    true
                } else {
                    dstFile.delete()
                    false
                }
            } catch (_: Exception) {
                dstFile.delete()
                false
            }

            if (moved) {
                migrated++
                emit(
                    MigrationProgress(
                        phase = "migrate",
                        relativePath = rel,
                        sourceRoot = srcRoot.type,
                        targetRoot = targetRootType,
                        bytes = bytes,
                        index = index,
                        total = total,
                        migratedCount = migrated,
                        skippedCount = skipped,
                        failedCount = failed
                    )
                )
            } else {
                failed++
                emit(
                    MigrationProgress(
                        phase = "fail",
                        relativePath = rel,
                        sourceRoot = srcRoot.type,
                        targetRoot = targetRootType,
                        index = index,
                        total = total,
                        migratedCount = migrated,
                        skippedCount = skipped,
                        failedCount = failed
                    )
                )
            }
        }

        emit(
            MigrationProgress(
                phase = "complete",
                targetRoot = targetRootType,
                index = total,
                total = total,
                migratedCount = migrated,
                skippedCount = skipped,
                failedCount = failed
            )
        )
    }.flowOn(Dispatchers.IO)

    // ==================== CACHE & STATS ====================

    fun clearCache(context: Context): Boolean {
        var ok = true
        for (root in getAvailableRoots(context)) {
            val cacheDir = File(root.directory, "cache")
            if (cacheDir.exists() && !cacheDir.deleteRecursively()) ok = false
        }
        ensureCacheDirectories(context)
        return ok
    }

    fun ensureCacheDirectories(context: Context) {
        val writeRoot = getActiveWriteRoot(context).directory
        File(writeRoot, "cache/thumbnails").mkdirs()
        File(writeRoot, "cache/manifests").mkdirs()
        File(writeRoot, "cache/tmp").mkdirs()
    }
}