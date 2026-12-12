package com.lunaexplorer.app.ui

import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.lifecycle.ViewModelProvider
import com.lunaexplorer.app.LunaApplication
import com.lunaexplorer.app.storage.cryptomator.WebDavTlsIdentity
import com.lunaexplorer.app.storage.cryptomator.WebDavTlsServer
import com.lunaexplorer.app.storage.webdav.WebDavAccount
import java.security.MessageDigest
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = LunaApplication::class)
class WebDavBrowserCertificateUiTest : RobolectricBrowserUiTest() {
    @Test fun reviewsTheCertificateFromAnExistingWebDavLocation() {
        awaitListing()
        val identity = WebDavTlsIdentity()
        val fingerprint = MessageDigest.getInstance("SHA-256").digest(identity.certificate.encoded)
            .joinToString(":") { "%02X".format(it) }
        val viewModel = compose.runOnUiThread { ViewModelProvider(compose.activity)[BrowserViewModel::class.java] }
        WebDavTlsServer(identity) { exchange ->
            if (exchange.requestMethod != "PROPFIND" || exchange.requestURI.path != "/vault/") {
                exchange.sendResponseHeaders(404, -1)
            } else {
                val folder = resource("/vault/", "<collection/>")
                val file = if (exchange.requestHeaders.getFirst("Depth") == "1") resource("/vault/report.txt", "") else ""
                val xml = """<multistatus xmlns="DAV:">$folder$file</multistatus>""".encodeToByteArray()
                exchange.sendResponseHeaders(207, xml.size.toLong())
                exchange.responseBody.write(xml)
            }
        }.use { server ->
            val account = WebDavAccount(name = "Certificates test", url = server.url)
            compose.runOnUiThread {
                viewModel.runInBackground { check(viewModel.webDav.save(account, null) == null) }
            }
            awaitCondition("Saved WebDAV root", 15_000) { viewModel.state.value.roots.any { it.title == account.name } }
            compose.runOnUiThread { viewModel.navigateRoot(viewModel.state.value.roots.single { it.title == account.name }) }

            awaitText("Review certificate")
            compose.onNodeWithText("Trust for this session").assertDoesNotExist()
            assertTrue(server.requests.isEmpty())
            compose.onNodeWithText("Review certificate").performClick()
            awaitText("Trust for this session")
            compose.onNodeWithText(server.origin).assertExists()
            compose.onNodeWithText(fingerprint, ignoreCase = true).assertExists()
            assertTrue(server.requests.isEmpty())

            compose.onNodeWithText("Trust for this session").performScrollTo().performClick()
            awaitText("report.txt")
            assertTrue(server.requests.any { (method, _) -> method == "PROPFIND" })
            assertTrue(server.origin !in viewModel.state.value.webDavCertificates)
        }
    }

    private fun resource(path: String, type: String) = """<response><href>$path</href><propstat><prop>
        <resourcetype>$type</resourcetype></prop><status>HTTP/1.1 200 OK</status></propstat></response>"""
}
