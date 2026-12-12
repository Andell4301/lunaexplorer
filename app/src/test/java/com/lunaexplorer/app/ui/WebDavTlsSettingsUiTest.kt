package com.lunaexplorer.app.ui

import androidx.compose.ui.test.*
import com.lunaexplorer.app.LunaApplication
import com.lunaexplorer.app.storage.cryptomator.WebDavTlsIdentity
import com.lunaexplorer.app.storage.cryptomator.serveWebDavVault
import java.security.MessageDigest
import okhttp3.Credentials
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = LunaApplication::class)
class WebDavTlsSettingsUiTest : RobolectricBrowserUiTest() {
    @Test fun reviewsTheServerCertificateBeforeSendingCredentials() {
        val identity = WebDavTlsIdentity()
        val fingerprint = MessageDigest.getInstance("SHA-256").digest(identity.certificate.encoded)
            .joinToString(":") { "%02X".format(it) }
        serveWebDavVault(identity).use { server ->
            awaitListing()
            openSettingsPage("Network")
            compose.onNode(hasText("WebDAV") and hasClickAction()).performScrollTo().performClick()
            compose.onNodeWithText("Add a WebDAV server").performScrollTo().performClick()
            fun enter(label: String, value: String) = compose.onNode(hasText(label) and hasSetTextAction())
                .performScrollTo().performTextInput(value)
            enter("HTTPS folder URL", server.url)
            enter("Username", "reader")
            enter("Password", "server-secret")

            val test = compose.onNodeWithText("Test connection")
            fun review() {
                test.performScrollTo().performClick()
                awaitText("Remember approval")
                compose.onNodeWithText(server.origin).assertExists()
                compose.onNodeWithText(fingerprint, ignoreCase = true).assertExists()
                assertTrue(server.requests.isEmpty())
            }
            review()
            compose.onNodeWithText("Cancel").performScrollTo().performClick()
            awaitCondition("Certificate review dismissed", 15_000) {
                compose.onAllNodes(hasText("Test connection") and isEnabled()).fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithText("Connected").assertDoesNotExist()

            review()
            compose.onNodeWithText("Remember approval").performScrollTo().performClick()
            awaitText("Connected")
            assertEquals(listOf("PROPFIND" to Credentials.basic("reader", "server-secret")), server.requests.toList())

            compose.onNode(hasContentDescription("Back") and hasAnyAncestor(isDialog())).performClick()
            val approval = hasText(server.origin) and hasClickAction()
            awaitCondition("Remembered approval appears", 15_000) {
                compose.onAllNodes(approval).fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNode(approval).performScrollTo().performClick()
            compose.onNodeWithText("Forget approval").performClick()
            awaitCondition("Remembered approval removed", 15_000) {
                compose.onAllNodes(approval).fetchSemanticsNodes().isEmpty()
            }
        }
    }
}
