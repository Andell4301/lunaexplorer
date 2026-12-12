package com.lunaexplorer.app.data

import com.lunaexplorer.app.storage.webdav.WebDavAccount
import com.lunaexplorer.app.storage.webdav.WebDavLogin
import com.lunaexplorer.app.storage.webdav.folder
import com.lunaexplorer.app.storage.webdav.scope
import com.lunaexplorer.app.storage.webdav.validationError
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

private val codec = TransferCodec.json

internal fun webDavAccounts() = TransferUnit(
    id = "network.webdav", page = "Network", label = "WebDAV servers",
    claims = setOf("webDavAccounts"),
    read = { source -> source.webDavAccounts.takeIf { it.isNotEmpty() }?.let { saved ->
        JsonArray(saved.map { codec.encodeToJsonElement(WebDavAccount.serializer(), it) })
    } },
    items = { json, _ -> readAccounts(json).orEmpty().map {
        TransferItem(it.id, it.name.ifEmpty { it.folder()?.host ?: "WebDAV" }, it.url, probe = "")
    } },
    write = { value, source ->
        val incoming = readAccounts(value.json)?.filter { value.keeps(it.id) }
        val invalid = incoming?.firstNotNullOfOrNull { it.validationError() }
        when {
            incoming == null -> TransferWrite.Refused("Invalid WebDAV servers")
            invalid != null -> TransferWrite.Refused(invalid)
            incoming.distinctBy { it.id }.size != incoming.size -> TransferWrite.Refused("Duplicate WebDAV server ID")
            else -> TransferWrite.Applied(source.copy(webDavAccounts = source.webDavAccounts.mergeImported(incoming) { it.id }))
        }
    },
)

internal fun webDavLogins() = TransferUnit(
    id = "network.webdavPasswords", page = "Network", label = "Stored WebDAV passwords", sensitive = true,
    mayHold = { source -> source.webDavAccounts.any { it.username.isNotEmpty() } },
    read = { source -> source.webDavLogins.takeIf { it.isNotEmpty() }?.let { saved ->
        JsonObject(saved.mapValues { codec.encodeToJsonElement(WebDavLogin.serializer(), it.value) })
    } },
    items = { json, source -> (json as? JsonObject).orEmpty().map { (id, value) ->
        val account = source.webDavAccounts.firstOrNull { it.id == id }
        val login = readLogin(value)
        TransferItem(id, account?.name?.ifEmpty { account.folder()?.host ?: "WebDAV" } ?: "Unknown server",
            account?.url.orEmpty(), missing = account == null, probe = "",
            refusal = if (login == null || account != null && !account.accepts(login)) "WebDAV server does not match" else "")
    } },
    write = { value, source ->
        val incoming = readLogins(value)
        val known = source.webDavAccounts.associateBy { it.id }
        when {
            incoming == null -> TransferWrite.Refused("Invalid WebDAV passwords")
            incoming.any { (id, login) -> known[id]?.accepts(login) == false } -> TransferWrite.Refused("WebDAV server does not match")
            else -> TransferWrite.Applied(source.copy(webDavLogins = source.webDavLogins + incoming))
        }
    },
)

private fun readAccounts(json: JsonElement): List<WebDavAccount>? = (json as? JsonArray)?.map {
    runCatching { codec.decodeFromJsonElement(WebDavAccount.serializer(), it) }.getOrNull() ?: return null
}

private fun readLogins(value: TransferValue): Map<String, WebDavLogin>? =
    (value.json as? JsonObject)?.filterKeys(value::keeps)?.mapValues { (_, secret) -> readLogin(secret) ?: return null }

private fun readLogin(json: JsonElement): WebDavLogin? =
    runCatching { codec.decodeFromJsonElement(WebDavLogin.serializer(), json) }.getOrNull()
        ?.takeIf { it.scope.matches(Regex("[0-9a-f]{64}")) }

internal fun WebDavAccount.accepts(login: WebDavLogin): Boolean =
    username.isNotEmpty() && folder()?.let { scope(it) == login.scope } == true
