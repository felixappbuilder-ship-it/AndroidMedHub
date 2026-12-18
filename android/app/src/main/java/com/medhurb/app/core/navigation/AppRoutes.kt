package com.medhurb.app.core.navigation

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.OpenableColumns
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentHashMap

/** Typed destinations emitted by the application bootstrap and deep-link layer. */
sealed interface AppRoute {
    fun toRouteString(): String

    data class Login(val error: String? = null) : AppRoute {
        override fun toRouteString(): String =
            if (error.isNullOrBlank()) "login" else "login?error=${Uri.encode(error)}"
    }

    data class Welcome(val referralCode: String? = null) : AppRoute {
        override fun toRouteString(): String =
            referralCode?.takeIf { it.isNotBlank() }?.let { "welcome?ref=${Uri.encode(it)}" } ?: "welcome"
    }

    data class Subjects(val referralCode: String? = null) : AppRoute {
        override fun toRouteString(): String =
            referralCode?.takeIf { it.isNotBlank() }?.let { "subjects?ref=${Uri.encode(it)}" } ?: "subjects"
    }

    data class Viewer(
        val externalUri: String,
        val title: String = "Document",
        val mimeType: String = "application/pdf"
    ) : AppRoute {
        override fun toRouteString(): String =
            "viewer?uri=${Uri.encode(externalUri)}&title=${Uri.encode(title)}&mimeType=${Uri.encode(mimeType)}"
    }
}

/** Results of resolving an incoming Android intent or MedVix deep link. */
sealed interface IncomingTarget {
    data class Screen(
        val route: AppRoute,
        val rawPath: String,
        val extractedReferralCode: String? = null
    ) : IncomingTarget

    data class ExternalFile(
        val uri: Uri,
        val mimeType: String,
        val displayName: String
    ) : IncomingTarget
}

object AppRoutes {
    fun fromIntent(context: Context, intent: Intent?): IncomingTarget? {
        intent ?: return null
        val streamUri = runCatching {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra<Uri>(Intent.EXTRA_STREAM)
        }.getOrNull()

        val candidate = when (intent.action) {
            Intent.ACTION_SEND -> streamUri ?: intent.data
            Intent.ACTION_VIEW -> intent.data
            else -> intent.data
        } ?: return null

        val mime = intent.type
            ?: runCatching { context.contentResolver.getType(candidate) }.getOrNull()
            ?: ""

        if (candidate.scheme.equals("content", true) ||
            candidate.scheme.equals("file", true) ||
            mime.startsWith("application/pdf") ||
            mime.startsWith("image/")
        ) {
            return IncomingTarget.ExternalFile(
                uri = candidate,
                mimeType = mime.ifBlank { "application/octet-stream" },
                displayName = resolveDisplayName(context, candidate)
            )
        }
        return fromUri(context, candidate)
    }

    fun fromUri(context: Context, uri: Uri): IncomingTarget {
        val mime = runCatching { context.contentResolver.getType(uri) }.getOrNull().orEmpty()
        if (uri.scheme.equals("content", true) || uri.scheme.equals("file", true) ||
            mime.startsWith("application/pdf") || mime.startsWith("image/")
        ) {
            return IncomingTarget.ExternalFile(
                uri = uri,
                mimeType = mime.ifBlank { "application/octet-stream" },
                displayName = resolveDisplayName(context, uri)
            )
        }

        val raw = uri.path.orEmpty().ifBlank { uri.toString() }
        val query = extractQuery(uri.toString())
        val referral = query["ref"] ?: query["referral"] ?: query["referral_code"]
        return IncomingTarget.Screen(
            route = fromRouteString(raw, query, isAuthenticated = false),
            rawPath = uri.toString(),
            extractedReferralCode = referral
        )
    }

    fun fromRouteString(
        raw: String,
        extraParams: Map<String, String> = emptyMap(),
        isAuthenticated: Boolean
    ): AppRoute {
        val uri = runCatching { Uri.parse(if (raw.contains("://")) raw else "/${raw.trimStart('/')}") }.getOrNull()
        val path = (uri?.pathSegments?.firstOrNull() ?: raw.substringBefore('?').trim('/').substringBefore('/'))
            .lowercase()
        val query = extractQuery(raw) + extraParams
        val referral = query["ref"] ?: query["referral"] ?: query["referral_code"]

        return when (path) {
            "login", "signin" -> AppRoute.Login(query["error"] ?: query["redirect_reason"])
            "welcome", "signup", "register" -> AppRoute.Welcome(referral)
            "subjects", "subject", "home", "dashboard", "" ->
                if (isAuthenticated) AppRoute.Subjects(referral) else AppRoute.Welcome(referral)
            "viewer", "document" -> AppRoute.Viewer(
                externalUri = query["uri"] ?: query["url"].orEmpty(),
                title = query["title"] ?: "Document",
                mimeType = query["mimeType"] ?: query["mime_type"] ?: "application/pdf"
            )
            else -> if (isAuthenticated) AppRoute.Subjects(referral) else AppRoute.Welcome(referral)
        }
    }

    fun extractQuery(raw: String): Map<String, String> {
        val queryPart = raw.substringAfter('?', "")
            .substringBefore('#')
            .takeIf { it.isNotBlank() } ?: return emptyMap()
        return queryPart.split('&').mapNotNull { pair ->
            val key = pair.substringBefore('=', "").trim()
            if (key.isBlank()) return@mapNotNull null
            val value = pair.substringAfter('=', "")
            val decodedKey = runCatching {
                URLDecoder.decode(key, StandardCharsets.UTF_8.name())
            }.getOrDefault(key)
            val decodedValue = runCatching {
                URLDecoder.decode(value, StandardCharsets.UTF_8.name())
            }.getOrDefault(value)
            decodedKey to decodedValue
        }.toMap()
    }

    private fun resolveDisplayName(context: Context, uri: Uri): String {
        val queried = runCatching {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                ?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        val index = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                        if (index >= 0) cursor.getString(index) else null
                    } else null
                }
        }.getOrNull()
        return queried?.takeIf { it.isNotBlank() }
            ?: uri.lastPathSegment?.substringAfterLast('/')?.takeIf { it.isNotBlank() }
            ?: "Document"
    }
}

/** Temporary in-process payload handoff for routes carrying larger data objects. */
object NavPayloadStore {
    private val payloads = ConcurrentHashMap<String, Any>()

    fun put(key: String, value: Any) {
        payloads[key] = value
    }

    @Suppress("UNCHECKED_CAST")
    fun <T : Any> get(key: String): T? = payloads[key] as? T

    fun remove(key: String) {
        payloads.remove(key)
    }

    fun clear() {
        payloads.clear()
    }
}
