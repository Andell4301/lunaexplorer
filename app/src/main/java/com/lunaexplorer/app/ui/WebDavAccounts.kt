package com.lunaexplorer.app.ui

import com.lunaexplorer.app.AppGraph
import com.lunaexplorer.app.model.BrowserState
import com.lunaexplorer.app.storage.cryptomator.WebDavCertificate
import com.lunaexplorer.app.storage.cryptomator.WebDavCertificateException
import com.lunaexplorer.app.storage.webdav.WebDavAccount
import com.lunaexplorer.app.storage.webdav.WebDavLogin
import com.lunaexplorer.app.storage.webdav.folder
import com.lunaexplorer.app.storage.webdav.scope
import com.lunaexplorer.app.storage.webdav.validationError
import com.lunaexplorer.core.NodeRef
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext

internal class WebDavAccounts(
    private val state: MutableStateFlow<BrowserState>,
    private val graph: AppGraph,
    private val vault: VaultAccess,
    private val persist: () -> Unit,
    private val rootsChanged: () -> Unit,
) {
    fun apply() { graph.webDavAccounts = state.value.webDavAccounts }

    fun changesLogin(account: WebDavAccount, password: String?): Boolean =
        password != null || previous(account)?.let { saved ->
            saved.username.isNotEmpty() && saved.loginScope() != account.loginScope()
        } == true

    suspend fun save(account: WebDavAccount, password: String?): String? {
        account.validationError()?.let { return it }
        val scope = account.scope()
        if (account.username.isNotEmpty() && password == null && previous(account)?.loginScope() != scope) {
            return "Enter the WebDAV password"
        }
        if (changesLogin(account, password)) {
            val error = withContext(Dispatchers.IO) {
                vault.openOrWhy() ?: vault.write { settings ->
                    val held = settings.webDavLogins - account.id
                    val logins = if (password != null && account.username.isNotEmpty()) held + (account.id to WebDavLogin(scope, password))
                        else held
                    settings.copy(webDavLogins = logins)
                }
            }
            if (error != null) return error
        }
        state.update { current ->
            val accounts = current.webDavAccounts
            current.copy(webDavAccounts = if (accounts.any { it.id == account.id }) {
                accounts.map { if (it.id == account.id) account else it }
            } else accounts + account)
        }
        apply(); persist(); rootsChanged()
        return null
    }

    suspend fun probe(account: WebDavAccount, password: String?,
        review: suspend (WebDavCertificate) -> WebDavCertificate?): Boolean {
        account.validationError()?.let { throw IllegalArgumentException(it) }
        val login = if (password == null) graph.vault.secrets.value?.webDavLogins?.get(account.id)
            else WebDavLogin(account.scope(), password)
        return probe(review) { certificate -> graph.webDav.probe(account, login, certificate) }
    }

    suspend fun probe(ref: NodeRef, review: suspend (WebDavCertificate) -> WebDavCertificate?): Boolean =
        probe(review) { certificate -> graph.webDav.probe(ref, certificate) }

    private suspend fun probe(review: suspend (WebDavCertificate) -> WebDavCertificate?,
        connect: suspend (WebDavCertificate?) -> Unit): Boolean {
        try {
            connect(null)
        } catch (error: WebDavCertificateException) {
            currentCoroutineContext().ensureActive()
            val approved = review(error.certificate) ?: return false
            currentCoroutineContext().ensureActive()
            connect(approved)
            currentCoroutineContext().ensureActive()
            graph.trustWebDavForSession(approved)
        }
        return true
    }

    suspend fun remove(account: WebDavAccount): String? {
        if (account.username.isNotEmpty()) {
            val error = withContext(Dispatchers.IO) {
                vault.openOrWhy() ?: vault.write { it.copy(webDavLogins = it.webDavLogins - account.id) }
            }
            if (error != null) return error
        }
        state.update { it.copy(webDavAccounts = it.webDavAccounts.filter { saved -> saved.id != account.id }) }
        apply(); persist(); rootsChanged()
        return null
    }

    private fun previous(account: WebDavAccount): WebDavAccount? =
        state.value.webDavAccounts.firstOrNull { it.id == account.id }

    private fun WebDavAccount.loginScope(): String? = folder()?.let { scope(it) }
}
