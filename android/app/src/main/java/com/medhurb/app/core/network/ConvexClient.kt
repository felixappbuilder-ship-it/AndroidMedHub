package com.medhurb.app.core.network

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.TimeUnit

/**
 * Native Kotlin client for the Convex HTTP backend.
 *
 * Constructed once in [com.medhurb.app.MedvixAppContainer] and injected into
 * every repository that needs it. [baseUrl] comes from `BuildConfig.CONVEX_URL`;
 * [networkMonitor] is retained for future offline-aware retry logic.
 *
 * (Converted from `object` to `class` — the container now owns the single
 * instance instead of relying on a global singleton.)
 */
class ConvexClient(
    val baseUrl: String,
    val networkMonitor: NetworkMonitor
) {

    companion object {
        /**
         * Legacy constant. Kept for any code that still references
         * `ConvexClient.CONVEX_URL` directly. New code should use the injected
         * [baseUrl] property instead.
         */
        const val CONVEX_URL = "https://grateful-quail-110.convex.cloud"

        const val CONVEX_SITE_URL = "https://grateful-quail-110.convex.site"

        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

        val json = Json {
            ignoreUnknownKeys = true
            encodeDefaults = true
            isLenient = true
        }

        private val httpClient: OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .writeTimeout(20, TimeUnit.SECONDS)
            .build()

        // Short-timeout client matching AbortSignal.timeout(3000) in security.js
        private val headClient: OkHttpClient = httpClient.newBuilder()
            .callTimeout(3, TimeUnit.SECONDS)
            .build()
    }

    suspend fun query(path: String, args: JsonObject = buildJsonObject {}): Result<JsonElement> =
        execute("query", path, args)

    suspend fun mutation(path: String, args: JsonObject = buildJsonObject {}): Result<JsonElement> =
        execute("mutation", path, args)

    suspend fun action(path: String, args: JsonObject = buildJsonObject {}): Result<JsonElement> =
        execute("action", path, args)

    private suspend fun execute(
        endpointType: String,
        path: String,
        args: JsonObject
    ): Result<JsonElement> = withContext(Dispatchers.IO) {
        try {
            val payload = buildJsonObject {
                put("path", path)
                put("args", args)
                put("format", "json")
            }.toString()

            val request = Request.Builder()
                .url("$baseUrl/api/$endpointType")
                .post(payload.toRequestBody(JSON_MEDIA_TYPE))
                .header("Content-Type", "application/json")
                .build()

            httpClient.newCall(request).execute().use { response ->
                val rawBody = response.body?.string().orEmpty()
                if (!response.isSuccessful) {
                    return@withContext Result.failure(
                        IOException("Convex HTTP ${response.code}: $rawBody")
                    )
                }

                val root = json.parseToJsonElement(rawBody).jsonObject
                val status = root["status"]?.jsonPrimitive?.content

                when (status) {
                    "success" -> {
                        val value = root["value"] ?: buildJsonObject {}
                        Result.success(value)
                    }
                    "error" -> {
                        val errorMsg = root["errorMessage"]?.jsonPrimitive?.content
                            ?: "Unknown Convex error"
                        Result.failure(ConvexException(path, errorMsg))
                    }
                    else -> {
                        // Fallback if endpoint ever returns raw unwrapped JSON
                        Result.success(root)
                    }
                }
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    /**
     * Fallback server-time probe matching security.js:
     * Sends HEAD to https://grateful-quail-110.convex.site/ and parses HTTP Date header.
     */
    suspend fun fetchSiteDateHeaderMillis(): Long? = withContext(Dispatchers.IO) {
        try {
            val request = Request.Builder()
                .url("$CONVEX_SITE_URL/")
                .head()
                .build()

            headClient.newCall(request).execute().use { response ->
                val dateHeader = response.header("Date") ?: return@withContext null
                ZonedDateTime.parse(dateHeader, DateTimeFormatter.RFC_1123_DATE_TIME)
                    .toInstant()
                    .toEpochMilli()
            }
        } catch (_: Exception) {
            null
        }
    }
}

class ConvexException(val path: String, message: String) : Exception("[$path] $message")