package com.medhurb.app.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import androidx.core.content.ContextCompat
import com.medhurb.app.data.ResourceRepository
import com.medhurb.app.data.ResourceRepository.ResourceDoc
import org.json.JSONObject
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArraySet

/**
 * Foreground download coordinator for the legacy native Resource Browser.
 * Downloads are delegated to the repository's signed-URL pipeline and remain
 * independent of the Activity lifecycle.
 */
class ResourceDownloadService : Service() {

    data class DownloadProgress(
        val resourceId: String,
        val percent: Int,
        val bytesLoaded: Long = 0L,
        val totalBytes: Long = 0L
    )

    interface ProgressObserver {
        fun onDownloadProgress(progress: DownloadProgress)
        fun onDownloadCompleted(doc: ResourceDoc, file: File, thumbnailCached: Boolean)
        fun onDownloadCancelled(resourceId: String)
        fun onDownloadFailed(
            resourceId: String,
            kind: ResourceRepository.DownloadErrorKind,
            message: String
        )
    }

    companion object {
        private const val CHANNEL_ID = "medvix_resource_downloads"
        private const val NOTIFICATION_ID = 7412
        private const val ACTION_DOWNLOAD = "com.medhurb.app.action.DOWNLOAD_RESOURCE"
        private const val ACTION_CANCEL = "com.medhurb.app.action.CANCEL_RESOURCE"
        private const val EXTRA_DOCUMENT = "document_json"
        private const val EXTRA_RESOURCE_ID = "resource_id"
        private const val EXTRA_TOKEN = "auth_token"

        private val progressById = ConcurrentHashMap<String, DownloadProgress>()
        private val cancelById = ConcurrentHashMap<String, () -> Unit>()
        private val observers = CopyOnWriteArraySet<ProgressObserver>()

        @Volatile
        private var runningService: ResourceDownloadService? = null

        fun enqueue(context: Context, doc: ResourceDoc, token: String) {
            if (token.isBlank()) return
            val intent = Intent(context, ResourceDownloadService::class.java).apply {
                action = ACTION_DOWNLOAD
                putExtra(EXTRA_DOCUMENT, doc.toJson().toString())
                putExtra(EXTRA_TOKEN, token)
            }
            ContextCompat.startForegroundService(context.applicationContext, intent)
        }

        fun cancel(context: Context, resourceId: String) {
            val intent = Intent(context, ResourceDownloadService::class.java).apply {
                action = ACTION_CANCEL
                putExtra(EXTRA_RESOURCE_ID, resourceId)
            }
            runCatching { context.applicationContext.startService(intent) }
            cancelById.remove(resourceId)?.invoke()
            progressById.remove(resourceId)
            observers.forEach { observer ->
                runCatching { observer.onDownloadCancelled(resourceId) }
            }
            runningService?.refreshNotification()
        }

        fun isDownloading(resourceId: String): Boolean = progressById.containsKey(resourceId)

        fun getProgress(resourceId: String): DownloadProgress? = progressById[resourceId]

        fun addObserver(observer: ProgressObserver) {
            observers.add(observer)
        }

        fun removeObserver(observer: ProgressObserver) {
            observers.remove(observer)
        }
    }

    override fun onCreate() {
        super.onCreate()
        runningService = this
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_CANCEL -> {
                val id = intent.getStringExtra(EXTRA_RESOURCE_ID).orEmpty()
                cancelById.remove(id)?.invoke()
                progressById.remove(id)
                observers.forEach { observer ->
                    runCatching { observer.onDownloadCancelled(id) }
                }
                refreshNotification()
                stopIfIdle()
            }

            ACTION_DOWNLOAD -> {
                // A foreground notification must be posted immediately after startForegroundService.
                startForeground(NOTIFICATION_ID, buildNotification())
                val raw = intent.getStringExtra(EXTRA_DOCUMENT)
                val token = intent.getStringExtra(EXTRA_TOKEN).orEmpty()
                val doc = runCatching {
                    raw?.let { ResourceDoc.fromJson(JSONObject(it)) }
                }.getOrNull()
                if (doc == null || token.isBlank()) {
                    stopIfIdle()
                    return START_NOT_STICKY
                }
                beginDownload(doc)
            }

            else -> stopIfIdle()
        }
        return START_NOT_STICKY
    }

    private fun beginDownload(doc: ResourceDoc) {
        if (progressById.containsKey(doc.id)) return
        progressById[doc.id] = DownloadProgress(doc.id, percent = -1)
        refreshNotification()

        val handle = ResourceRepository.downloadResource(
            this,
            doc,
            object : ResourceRepository.ResourceDownloadListener {
                override fun onProgress(percent: Int, bytesLoaded: Long, totalBytes: Long) {
                    val progress = DownloadProgress(doc.id, percent, bytesLoaded, totalBytes)
                    progressById[doc.id] = progress
                    observers.forEach { observer ->
                        runCatching { observer.onDownloadProgress(progress) }
                    }
                    refreshNotification()
                }

                override fun onComplete(doc: ResourceDoc, localFile: File, thumbnailCached: Boolean) {
                    cancelById.remove(doc.id)
                    progressById.remove(doc.id)
                    observers.forEach { observer ->
                        runCatching { observer.onDownloadCompleted(doc, localFile, thumbnailCached) }
                    }
                    refreshNotification()
                    stopIfIdle()
                }

                override fun onError(kind: ResourceRepository.DownloadErrorKind, message: String) {
                    cancelById.remove(doc.id)
                    progressById.remove(doc.id)
                    observers.forEach { observer ->
                        runCatching { observer.onDownloadFailed(doc.id, kind, message) }
                    }
                    refreshNotification()
                    stopIfIdle()
                }
            }
        )

        if (progressById.containsKey(doc.id)) {
            cancelById[doc.id] = { handle.cancel() }
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Resource downloads",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Shows progress for MedVix resource downloads"
                setShowBadge(false)
            }
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
    }

    private fun buildNotification(): Notification {
        val active = progressById.values.toList()
        val determinate = active.filter { it.percent in 0..100 }
        val average = if (determinate.isNotEmpty()) determinate.map { it.percent }.average().toInt() else 0
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.stat_sys_download)
                .setContentTitle("Downloading MedVix resources")
                .setContentText(if (active.isEmpty()) "Preparing download…" else "${active.size} active download(s)")
                .setProgress(100, average, determinate.isEmpty())
                .setOnlyAlertOnce(true)
                .setOngoing(active.isNotEmpty())
                .build()
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
                .setSmallIcon(android.R.drawable.stat_sys_download)
                .setContentTitle("Downloading MedVix resources")
                .setContentText("${active.size} active download(s)")
                .setOnlyAlertOnce(true)
                .setOngoing(active.isNotEmpty())
                .build()
        }
    }

    private fun refreshNotification() {
        val manager = getSystemService(NotificationManager::class.java)
        if (progressById.isEmpty()) {
            manager.cancel(NOTIFICATION_ID)
        } else {
            manager.notify(NOTIFICATION_ID, buildNotification())
        }
    }

    private fun stopIfIdle() {
        if (progressById.isEmpty()) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        } else {
            refreshNotification()
        }
    }

    override fun onDestroy() {
        if (runningService === this) runningService = null
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
