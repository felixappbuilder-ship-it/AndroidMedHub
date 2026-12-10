package com.medhurb.app.pdf

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.print.PrintAttributes
import android.print.SilentPdfPrinter
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.core.app.NotificationCompat
import com.medhurb.app.R
import com.medhurb.app.pdf.model.RenderedPdfTemplate
import java.io.File
import java.util.ArrayDeque
import java.util.UUID
import java.util.concurrent.Executors

/**
 * Background Foreground Service responsible for rendering HTML templates into vector A4 PDFs
 * via an offscreen [WebView] and [SilentPdfPrinter], then persisting them via [MedVixPdfStorage].
 *
 * Register in AndroidManifest.xml with:
 * `android:foregroundServiceType="dataSync"`
 */
class MedVixPdfGenerationService : Service() {

    private data class ExportJob(
        val jobId: String,
        val stagedHtmlPath: String,
        val template: RenderedPdfTemplate
    )

    private val mainHandler = Handler(Looper.getMainLooper())
    private val ioExecutor = Executors.newSingleThreadExecutor()
    private val jobQueue = ArrayDeque<ExportJob>()

    private var activeJob: ExportJob? = null
    private var activeWebView: WebView? = null
    private var watchdogRunnable: Runnable? = null

    override fun onCreate() {
        super.onCreate()
        ensureProgressChannel()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val extras = intent?.extras
        if (extras == null) {
            if (activeJob == null && jobQueue.isEmpty()) stopSelfSafely()
            return START_NOT_STICKY
        }

        val jobId = extras.getString(RenderedPdfTemplate.EXTRA_JOB_ID) ?: UUID.randomUUID().toString()
        val stagedPath = extras.getString(RenderedPdfTemplate.EXTRA_STAGED_HTML_PATH)
        val template = RenderedPdfTemplate.fromServiceExtras(extras)

        if (stagedPath.isNullOrBlank() || template == null) {
            MedVixPdfEngine.onJobFailed(
                jobId = jobId,
                documentTitle = extras.getString(RenderedPdfTemplate.EXTRA_DOCUMENT_TITLE) ?: "MedVix Document",
                error = "Staged HTML template could not be loaded."
            )
            if (activeJob == null && jobQueue.isEmpty()) stopSelfSafely()
            return START_NOT_STICKY
        }

        val job = ExportJob(
            jobId = jobId,
            stagedHtmlPath = stagedPath,
            template = template
        )

        promoteToForeground("Preparing ${template.documentTitle}...")
        jobQueue.addLast(job)

        if (activeJob == null) {
            processNextJob()
        }

        return START_NOT_STICKY
    }

    /**
     * Android 15+ (API 35) foreground service timeout callback for `dataSync`.
     */
    override fun onTimeout(startId: Int, fgsType: Int) {
        val current = activeJob
        if (current != null) {
            failActiveJob(current, "PDF generation timed out.")
        }
        drainQueueWithError("PDF generation service timed out.")
        stopSelfSafely()
    }

    override fun onDestroy() {
        cancelWatchdog()
        destroyActiveWebView()
        ioExecutor.shutdownNow()
        super.onDestroy()
    }

    // ========================================================================
    // Sequential Queue & Offscreen WebView Execution
    // ========================================================================

    private fun processNextJob() {
        val next = jobQueue.pollFirst()
        if (next == null) {
            activeJob = null
            stopSelfSafely()
            return
        }

        activeJob = next
        promoteToForeground("Generating ${next.template.documentTitle}...")
        MedVixPdfEngine.onJobStarted(next.jobId, next.template.documentTitle)

        startWatchdog(next)
        renderJobInOffscreenWebView(next)
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun renderJobInOffscreenWebView(job: ExportJob) {
        destroyActiveWebView()

        val webView = WebView(applicationContext).apply {
            settings.javaScriptEnabled = true
            settings.allowFileAccess = true
            @Suppress("DEPRECATION")
            settings.allowFileAccessFromFileURLs = true
            settings.domStorageEnabled = true
            settings.loadsImagesAutomatically = true
            settings.useWideViewPort = true
            settings.loadWithOverviewMode = true
            settings.cacheMode = WebSettings.LOAD_NO_CACHE
        }
        activeWebView = webView

        var printTriggered = false

        webView.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView, url: String) {
                if (printTriggered || activeJob?.jobId != job.jobId) return
                printTriggered = true

                // Allow 200ms for JS pagination and local drawable decoding to settle
                mainHandler.postDelayed({
                    if (activeJob?.jobId != job.jobId) return@postDelayed
                    invokeSilentPrinter(view, job)
                }, RENDER_SETTLE_DELAY_MS)
            }

            override fun onReceivedError(
                view: WebView,
                request: WebResourceRequest,
                error: WebResourceError
            ) {
                if (request.isForMainFrame && activeJob?.jobId == job.jobId) {
                    failActiveJob(job, "WebView template error: ${error.description}")
                }
            }
        }

        webView.loadDataWithBaseURL(
            "file:///android_asset/",
            job.template.html,
            "text/html",
            "UTF-8",
            null
        )
    }

    private fun invokeSilentPrinter(webView: WebView, job: ExportJob) {
        val tmpDir = File(cacheDir, TMP_RENDER_SUBDIR).apply { if (!exists()) mkdirs() }
        val tempCachePdf = File(tmpDir, "render_${job.jobId}.pdf")
        val attributes = buildA4PrintAttributes()

        try {
            SilentPdfPrinter.printToCache(
                webView,
                tempCachePdf,
                attributes,
                object : SilentPdfPrinter.Callback {
                    override fun onSuccess(file: File) {
                        if (activeJob?.jobId != job.jobId) {
                            runCatching { file.delete() }
                            return
                        }
                        destroyActiveWebView()
                        persistRenderedPdfAsync(job, file)
                    }

                    override fun onFailure(error: String) {
                        if (activeJob?.jobId != job.jobId) return
                        runCatching { tempCachePdf.delete() }
                        failActiveJob(job, error.ifBlank { "SilentPdfPrinter failed to write PDF." })
                    }
                }
            )
        } catch (e: Exception) {
            runCatching { tempCachePdf.delete() }
            failActiveJob(job, e.message ?: "Unexpected error invoking SilentPdfPrinter.")
        }
    }

    private fun persistRenderedPdfAsync(job: ExportJob, cachePdfFile: File) {
        ioExecutor.execute {
            try {
                val savedDoc = MedVixPdfStorage.saveCachePdfToPublicDocuments(
                    context = applicationContext,
                    cachePdfFile = cachePdfFile,
                    template = job.template
                )

                cleanupStagedHtml(job.stagedHtmlPath)

                MedVixPdfStorage.postCompletionNotification(
                    context = applicationContext,
                    document = savedDoc,
                    notificationTitle = job.template.notificationTitle
                )

                mainHandler.post {
                    cancelWatchdog()
                    MedVixPdfEngine.onJobCompleted(job.jobId, savedDoc)
                    activeJob = null
                    processNextJob()
                }
            } catch (e: Exception) {
                runCatching { cachePdfFile.delete() }
                mainHandler.post {
                    failActiveJob(job, e.message ?: "Failed to save PDF to Documents/MedVix.")
                }
            }
        }
    }

    // ========================================================================
    // Cleanup, Watchdog & Foreground Notification Helpers
    // ========================================================================

    private fun failActiveJob(job: ExportJob, errorMessage: String) {
        cancelWatchdog()
        destroyActiveWebView()
        cleanupStagedHtml(job.stagedHtmlPath)
        MedVixPdfEngine.onJobFailed(job.jobId, job.template.documentTitle, errorMessage)
        activeJob = null
        processNextJob()
    }

    private fun drainQueueWithError(reason: String) {
        while (jobQueue.isNotEmpty()) {
            val pending = jobQueue.pollFirst() ?: break
            cleanupStagedHtml(pending.stagedHtmlPath)
            MedVixPdfEngine.onJobFailed(pending.jobId, pending.template.documentTitle, reason)
        }
    }

    private fun destroyActiveWebView() {
        val view = activeWebView ?: return
        activeWebView = null
        runCatching {
            view.stopLoading()
            view.loadUrl("about:blank")
            view.clearHistory()
            view.removeAllViews()
            view.destroy()
        }
    }

    private fun cleanupStagedHtml(path: String) {
        runCatching {
            val file = File(path)
            if (file.exists()) file.delete()
        }
    }

    private fun startWatchdog(job: ExportJob) {
        cancelWatchdog()
        val runnable = Runnable {
            if (activeJob?.jobId == job.jobId) {
                failActiveJob(job, "PDF export exceeded ${JOB_TIMEOUT_MS / 1000}s timeout.")
            }
        }
        watchdogRunnable = runnable
        mainHandler.postDelayed(runnable, JOB_TIMEOUT_MS)
    }

    private fun cancelWatchdog() {
        watchdogRunnable?.let { mainHandler.removeCallbacks(it) }
        watchdogRunnable = null
    }

    private fun buildA4PrintAttributes(): PrintAttributes {
        return PrintAttributes.Builder()
            .setMediaSize(PrintAttributes.MediaSize.ISO_A4)
            .setResolution(PrintAttributes.Resolution("medvix_a4", "MedVix A4 PDF", 300, 300))
            .setMinMargins(PrintAttributes.Margins.NO_MARGINS)
            .build()
    }

    private fun promoteToForeground(statusText: String) {
        val notification = buildProgressNotification(statusText)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                FOREGROUND_NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            )
        } else {
            startForeground(FOREGROUND_NOTIFICATION_ID, notification)
        }
    }

    private fun stopSelfSafely() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } else {
            @Suppress("DEPRECATION")
            stopForeground(true)
        }
        stopSelf()
    }

    private fun ensureProgressChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val manager = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
            if (manager.getNotificationChannel(PROGRESS_CHANNEL_ID) == null) {
                val channel = NotificationChannel(
                    PROGRESS_CHANNEL_ID,
                    "Background PDF Rendering",
                    NotificationManager.IMPORTANCE_LOW
                ).apply {
                    description = "Shows progress while MedVix renders PDFs in the background."
                    setShowBadge(false)
                }
                manager.createNotificationChannel(channel)
            }
        }
    }

    private fun buildProgressNotification(statusText: String): Notification {
        return NotificationCompat.Builder(this, PROGRESS_CHANNEL_ID)
            .setSmallIcon(R.drawable.logo512_512)
            .setContentTitle("MedVix PDF Engine")
            .setContentText(statusText)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setProgress(0, 0, true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .build()
    }

    companion object {
        private const val PROGRESS_CHANNEL_ID = "medvix_pdf_progress"
        private const val FOREGROUND_NOTIFICATION_ID = 44019
        private const val TMP_RENDER_SUBDIR = "pdf_render_tmp"
        private const val RENDER_SETTLE_DELAY_MS = 200L
        private const val JOB_TIMEOUT_MS = 45_000L

        @JvmStatic
        fun buildStartIntent(
            context: Context,
            template: RenderedPdfTemplate,
            jobId: String
        ): Intent {
            val stagingDir = File(context.applicationContext.cacheDir, "pdf_html_stage")
            val stagedFile = template.writeHtmlToStagingFile(stagingDir, jobId)
            return Intent(context.applicationContext, MedVixPdfGenerationService::class.java).apply {
                putExtras(template.toServiceExtras(stagedFile.absolutePath, jobId))
            }
        }
    }
}