package com.medhurb.app.network

import android.os.Handler
import android.os.Looper
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.BufferedReader
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.nio.charset.StandardCharsets
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Shared Convex & HTTP endpoint client for both Java and Kotlin.
 *
 * Direct native equivalent of `scripts/convex-client.js`.
 * Import `com.medhurb.app.network.ConvexClient` and `com.medhurb.app.network.ConvexArgs`
 * from any Activity, Fragment, Service, or Capacitor Plugin to execute backend calls
 * without touching WebView JS.
 */
object ConvexClient {

    const val CONVEX_URL = "https://grateful-quail-110.convex.cloud"

    private const val CONNECT_TIMEOUT_MS = 15_000
    private const val READ_TIMEOUT_MS = 25_000
    private const val DOWNLOAD_READ_TIMEOUT_MS = 60_000

    private val ioExecutor: ExecutorService = Executors.newFixedThreadPool(4) { runnable ->
        Thread(runnable, "Medvix-ConvexIO").apply { isDaemon = true }
    }

    private val mainHandler = Handler(Looper.getMainLooper())

    // ── Error & Handle Types ─────────────────────────────────────────────────

    class ConvexException(
        val functionPath: String,
        val httpStatus: Int,
        message: String
    ) : IOException(message)

    class RequestHandle {
        private val cancelled = AtomicBoolean(false)

        @Volatile
        private var future: Future<*>? = null

        internal fun attach(f: Future<*>) {
            future = f
            if (cancelled.get()) {
                f.cancel(true)
            }
        }

        fun cancel() {
            cancelled.set(true)
            future?.cancel(true)
        }

        fun isCancelled(): Boolean = cancelled.get()
    }

    interface Callback<T> {
        fun onSuccess(result: T)
        fun onError(error: Throwable)
    }

    interface FileDownloadCallback {
        /** @param percent 0..100 when Content-Length is known, or -1 if indeterminate. */
        fun onProgress(percent: Int, bytesLoaded: Long, totalBytes: Long)
        fun onSuccess(file: File, byteSize: Long, mimeType: String)
        fun onError(error: Throwable)
    }

    // ── Asynchronous Convex Calls (Callbacks on Main Thread) ─────────────────

    @JvmStatic
    @JvmOverloads
    fun query(
        functionPath: String,
        args: JSONObject = JSONObject(),
        callback: Callback<Any?>
    ): RequestHandle = submitAsync(callback) {
        querySync(functionPath, args)
    }

    @JvmStatic
    @JvmOverloads
    fun queryObject(
        functionPath: String,
        args: JSONObject = JSONObject(),
        callback: Callback<JSONObject?>
    ): RequestHandle = submitAsync(callback) {
        queryObjectSync(functionPath, args)
    }

    @JvmStatic
    @JvmOverloads
    fun mutation(
        functionPath: String,
        args: JSONObject = JSONObject(),
        callback: Callback<Any?>
    ): RequestHandle = submitAsync(callback) {
        mutationSync(functionPath, args)
    }

    @JvmStatic
    @JvmOverloads
    fun mutationObject(
        functionPath: String,
        args: JSONObject = JSONObject(),
        callback: Callback<JSONObject?>
    ): RequestHandle = submitAsync(callback) {
        mutationObjectSync(functionPath, args)
    }

    @JvmStatic
    @JvmOverloads
    fun action(
        functionPath: String,
        args: JSONObject = JSONObject(),
        callback: Callback<Any?>
    ): RequestHandle = submitAsync(callback) {
        actionSync(functionPath, args)
    }

    @JvmStatic
    @JvmOverloads
    fun actionObject(
        functionPath: String,
        args: JSONObject = JSONObject(),
        callback: Callback<JSONObject?>
    ): RequestHandle = submitAsync(callback) {
        actionObjectSync(functionPath, args)
    }

    // ── Synchronous Convex Calls (For Background Workers) ────────────────────

    @JvmStatic
    @JvmOverloads
    @Throws(IOException::class)
    fun querySync(functionPath: String, args: JSONObject = JSONObject()): Any? {
        return executeRpc("query", functionPath, args)
    }

    @JvmStatic
    @JvmOverloads
    @Throws(IOException::class)
    fun queryObjectSync(functionPath: String, args: JSONObject = JSONObject()): JSONObject? {
        return executeRpc("query", functionPath, args) as? JSONObject
    }

    @JvmStatic
    @JvmOverloads
    @Throws(IOException::class)
    fun mutationSync(functionPath: String, args: JSONObject = JSONObject()): Any? {
        return executeRpc("mutation", functionPath, args)
    }

    @JvmStatic
    @JvmOverloads
    @Throws(IOException::class)
    fun mutationObjectSync(functionPath: String, args: JSONObject = JSONObject()): JSONObject? {
        return executeRpc("mutation", functionPath, args) as? JSONObject
    }

    @JvmStatic
    @JvmOverloads
    @Throws(IOException::class)
    fun actionSync(functionPath: String, args: JSONObject = JSONObject()): Any? {
        return executeRpc("action", functionPath, args)
    }

    @JvmStatic
    @JvmOverloads
    @Throws(IOException::class)
    fun actionObjectSync(functionPath: String, args: JSONObject = JSONObject()): JSONObject? {
        return executeRpc("action", functionPath, args) as? JSONObject
    }

    // ── Generic HTTP Helpers (For R2 Signed URLs & Public JSON Manifests) ────

    @JvmStatic
    fun httpGetText(url: String, callback: Callback<String>): RequestHandle {
        return submitAsync(callback) { httpGetTextSync(url) }
    }

    @JvmStatic
    @Throws(IOException::class)
    fun httpGetTextSync(urlString: String): String {
        val conn = (URL(urlString).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = READ_TIMEOUT_MS
            instanceFollowRedirects = true
        }
        try {
            val code = conn.responseCode
            if (code !in 200..299) {
                throw IOException("HTTP $code for $urlString")
            }
            return BufferedReader(InputStreamReader(conn.inputStream, StandardCharsets.UTF_8)).use {
                it.readText()
            }
        } finally {
            conn.disconnect()
        }
    }

    /**
     * Streams any remote URL (e.g. R2 signed download URL) atomically to [destinationFile]
     * using a `.part` temp file, reporting progress on the main thread.
     */
    @JvmStatic
    fun downloadFile(
        urlString: String,
        destinationFile: File,
        callback: FileDownloadCallback
    ): RequestHandle {
        val handle = RequestHandle()
        val future = ioExecutor.submit {
            val tempFile = File(destinationFile.parentFile, "${destinationFile.name}.part")
            try {
                if (handle.isCancelled()) return@submit
                destinationFile.parentFile?.mkdirs()

                val conn = (URL(urlString).openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    connectTimeout = CONNECT_TIMEOUT_MS
                    readTimeout = DOWNLOAD_READ_TIMEOUT_MS
                    instanceFollowRedirects = true
                }

                val mimeType: String
                val totalBytes: Long
                var loadedBytes = 0L

                try {
                    val code = conn.responseCode
                    if (code !in 200..299) {
                        throw IOException("Download failed with HTTP $code")
                    }
                    mimeType = conn.contentType ?: "application/octet-stream"
                    totalBytes = conn.getHeaderField("Content-Length")?.toLongOrNull() ?: -1L

                    BufferedInputStream(conn.inputStream, 16_384).use { input ->
                        BufferedOutputStream(FileOutputStream(tempFile), 16_384).use { output ->
                            val buffer = ByteArray(16_384)
                            var lastPercent = -1

                            while (true) {
                                if (handle.isCancelled()) {
                                    tempFile.delete()
                                    return@submit
                                }
                                val read = input.read(buffer)
                                if (read == -1) break
                                output.write(buffer, 0, read)
                                loadedBytes += read

                                val percent = if (totalBytes > 0L) {
                                    ((loadedBytes * 100L) / totalBytes).toInt().coerceIn(0, 100)
                                } else {
                                    -1
                                }
                                if (percent != lastPercent || percent < 0) {
                                    lastPercent = percent
                                    val snapLoaded = loadedBytes
                                    mainHandler.post {
                                        if (!handle.isCancelled()) {
                                            callback.onProgress(percent, snapLoaded, totalBytes)
                                        }
                                    }
                                }
                            }
                            output.flush()
                        }
                    }
                } finally {
                    conn.disconnect()
                }

                if (handle.isCancelled()) {
                    tempFile.delete()
                    return@submit
                }

                if (destinationFile.exists()) destinationFile.delete()
                if (!tempFile.renameTo(destinationFile)) {
                    tempFile.copyTo(destinationFile, overwrite = true)
                    tempFile.delete()
                }

                val finalSize = destinationFile.length()
                mainHandler.post {
                    if (!handle.isCancelled()) {
                        callback.onSuccess(destinationFile, finalSize, mimeType)
                    }
                }
            } catch (t: Throwable) {
                tempFile.delete()
                if (!handle.isCancelled()) {
                    mainHandler.post { callback.onError(t) }
                }
            }
        }
        handle.attach(future)
        return handle
    }

    // ── Core Convex HTTP Wire Protocol ───────────────────────────────────────

    @Throws(IOException::class)
    private fun executeRpc(
        endpointType: String,
        functionPath: String,
        args: JSONObject
    ): Any? {
        val envelopeRequest = JSONObject().apply {
            put("path", functionPath)
            put("args", args)
            put("format", "json")
        }

        val conn = (URL("$CONVEX_URL/api/$endpointType").openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = READ_TIMEOUT_MS
            doOutput = true
            setRequestProperty("Content-Type", "application/json; charset=utf-8")
            setRequestProperty("Accept", "application/json")
        }

        try {
            val bodyBytes = envelopeRequest.toString().toByteArray(StandardCharsets.UTF_8)
            conn.outputStream.use { os ->
                os.write(bodyBytes)
                os.flush()
            }

            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else (conn.errorStream ?: conn.inputStream)
            val responseText = if (stream != null) {
                BufferedReader(InputStreamReader(stream, StandardCharsets.UTF_8)).use { it.readText() }
            } else {
                ""
            }

            if (code !in 200..299) {
                throw ConvexException(
                    functionPath = functionPath,
                    httpStatus = code,
                    message = "Convex HTTP $code on $functionPath: $responseText"
                )
            }

            val envelope = JSONObject(responseText)
            if (envelope.optString("status", "success") == "error") {
                throw ConvexException(
                    functionPath = functionPath,
                    httpStatus = code,
                    message = envelope.optString("errorMessage", "Convex error on $functionPath")
                )
            }

            return if (envelope.has("value") && !envelope.isNull("value")) {
                envelope.get("value")
            } else {
                null
            }
        } finally {
            conn.disconnect()
        }
    }

    private fun <T> submitAsync(callback: Callback<T>, block: () -> T): RequestHandle {
        val handle = RequestHandle()
        val future = ioExecutor.submit {
            if (handle.isCancelled()) return@submit
            try {
                val result = block()
                if (!handle.isCancelled()) {
                    mainHandler.post {
                        if (!handle.isCancelled()) {
                            callback.onSuccess(result)
                        }
                    }
                }
            } catch (t: Throwable) {
                if (!handle.isCancelled()) {
                    mainHandler.post {
                        if (!handle.isCancelled()) {
                            callback.onError(t)
                        }
                    }
                }
            }
        }
        handle.attach(future)
        return handle
    }
}

/**
 * Fluent JSON argument builder without checked JSONException boilerplate in Java.
 */
class ConvexArgs private constructor() {
    private val json = JSONObject()

    fun put(key: String, value: String?): ConvexArgs = apply {
        json.put(key, value ?: JSONObject.NULL)
    }

    fun putIfNotNull(key: String, value: String?): ConvexArgs = apply {
        if (!value.isNullOrBlank()) json.put(key, value)
    }

    fun put(key: String, value: Int): ConvexArgs = apply { json.put(key, value) }
    fun put(key: String, value: Long): ConvexArgs = apply { json.put(key, value) }
    fun put(key: String, value: Double): ConvexArgs = apply { json.put(key, value) }
    fun put(key: String, value: Boolean): ConvexArgs = apply { json.put(key, value) }
    fun put(key: String, value: JSONObject): ConvexArgs = apply { json.put(key, value) }
    fun put(key: String, value: JSONArray): ConvexArgs = apply { json.put(key, value) }

    fun build(): JSONObject = json

    companion object {
        @JvmStatic
        fun create(): ConvexArgs = ConvexArgs()
    }
}