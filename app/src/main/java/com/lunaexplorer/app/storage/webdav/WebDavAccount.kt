package com.lunaexplorer.app.storage.webdav

import com.lunaexplorer.app.storage.cryptomator.hex
import java.net.URI
import java.net.URISyntaxException
import java.security.MessageDigest
import java.util.UUID
import kotlinx.serialization.Serializable
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

@Serializable
data class WebDavAccount(
    val id: String = UUID.randomUUID().toString(),
    val name: String = "",
    val url: String = "",
    val username: String = "",
)

@Serializable
data class WebDavLogin(val scope: String, val password: String) {
    override fun toString() = "WebDAV login"
}

internal fun WebDavAccount.folder(): HttpUrl? {
    val encoded = url.replace(" ", "%20")
    val uri = try { URI(encoded) } catch (_: URISyntaxException) { return null }
    if (uri.rawAuthority == null || uri.rawUserInfo != null || uri.rawQuery != null || uri.rawFragment != null ||
        uri.path.split('/').any { it == "." || it == ".." } || AMBIGUOUS_ESCAPE.containsMatchIn(uri.rawPath)) return null
    val parsed = encoded.toHttpUrlOrNull()?.takeIf { it.isHttps } ?: return null
    return parsed.asFolder()
}

internal fun HttpUrl.asFolder(): HttpUrl =
    if (encodedPath.endsWith('/')) this else newBuilder().addPathSegment("").build()

internal fun WebDavAccount.validationError(): String? = when {
    id.isEmpty() || ':' in id -> "Invalid server ID"
    folder() == null -> "Enter an HTTPS folder URL without credentials, query or fragment"
    ':' in username || username.any { it.code < 32 || it.code == 127 } -> "Invalid WebDAV username"
    else -> null
}

internal fun WebDavAccount.scope(folder: HttpUrl = requireNotNull(folder())): String =
    MessageDigest.getInstance("SHA-256").digest("$folder\u0000$username".toByteArray()).hex()

private val AMBIGUOUS_ESCAPE = Regex("%2f|%5c", RegexOption.IGNORE_CASE)
