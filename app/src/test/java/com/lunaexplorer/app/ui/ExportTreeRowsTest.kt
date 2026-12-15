package com.lunaexplorer.app.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Modifier
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import com.lunaexplorer.app.LunaApplication
import com.lunaexplorer.app.storage.RememberedVault
import com.lunaexplorer.app.storage.VaultKind
import com.lunaexplorer.app.storage.vaultPasswordFolderId
import com.lunaexplorer.app.storage.VaultPasswordTransfer
import com.lunaexplorer.app.storage.smb.SmbAccount
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.RuleChain
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = LunaApplication::class)
class ExportTreeRowsTest {
    private val harness = BrowserViewModelHarness()
    private val compose = createComposeRule()
    @get:Rule val rules: RuleChain = RuleChain.outerRule(harness).around(compose)

    private val viewModel get() = harness.viewModel
    private val state get() = harness.state

    @Test fun `vault passwords are opt in and a denied export keeps the selection open`() {
        assertTrue(harness.awaitUntil { state.ready })
        val location = RememberedVault(VaultKind.GOCRYPTFS, "Vault", "21".repeat(32), path = harness.directory.path)
        harness.graph.rememberedVaults.save(location)
        val record = VaultPasswordTransfer("gocryptfs", requireNotNull(vaultPasswordFolderId(location.path)), location.configDigest, "private-password")
        harness.graph.fileVaultPasswords.importCredentials(listOf(record))
        var prompts = 0
        val actions = LunaActions({}, { null }, { _, _, _ -> }, {}, {}, {},
            unlockVault = { result -> prompts++; result(false) })
        try {
            compose.setContent {
                MaterialTheme {
                    val current by viewModel.state.collectAsState()
                    Column(Modifier.verticalScroll(rememberScrollState())) {
                        SettingsTransferPage(current, viewModel, actions)
                    }
                }
            }
            compose.onNodeWithText("Export settings").performScrollTo().performClick()
            assertTrue(harness.awaitUntil { viewModel.transfer.hasVaultPasswords.value })
            compose.onNodeWithText("Vaults").performScrollTo().performClick()
            compose.onNodeWithContentDescription("Saved vault passwords").assertIsOff()
            compose.onNodeWithContentDescription("Back").performScrollTo().performClick()
            compose.onNodeWithText("None").performScrollTo().performClick()
            compose.onNodeWithText("Vaults").performScrollTo().performClick()
            compose.onNodeWithContentDescription("Saved vault passwords").performScrollTo().performClick()
            compose.onNodeWithContentDescription("Saved vault passwords").assertIsOn()
            compose.onNode(hasText("Saved vault passwords") and hasText("Written in cleartext")).assertExists()
            compose.onNodeWithContentDescription("Back").performScrollTo().performClick()
            compose.onNodeWithText("Confirm and export 1").performScrollTo().performClick()
            assertEquals(0, prompts)
            val folder = hasText("Harness") and hasClickAction() and hasAnyAncestor(isDialog())
            compose.waitUntil(10_000) { compose.onAllNodes(folder).fetchSemanticsNodes().isNotEmpty() }
            compose.onNode(folder).performClick()
            val choose = hasText("Choose this folder") and isEnabled()
            compose.waitUntil(10_000) { compose.onAllNodes(choose).fetchSemanticsNodes().isNotEmpty() }
            compose.onNode(choose).performClick()
            compose.onNodeWithText("Confirm and export 1").assertIsEnabled()
            assertEquals(1, prompts)
        } finally { harness.graph.fileVaultPasswords.forgetAll() }
    }

    @Test fun `every setting the Network page counts is a row you can see`() {
        assertTrue(harness.awaitUntil { state.ready })
        viewModel.smb.save(SmbAccount(id = "s1", name = "NAS", host = "nas.test"), password = null)
        assertTrue(harness.awaitUntil { state.smbAccounts.isNotEmpty() })

        compose.setContent {
            MaterialTheme {
                val current by viewModel.state.collectAsState()
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    SettingsTransferPage(current, viewModel, LunaActions(
                        grantFolder = {}, shareFiles = { null }, openWith = { _, _, _ -> },
                        shareReport = {}, requestFullAccess = {}, openSystemBrowser = {},
                    ))
                }
            }
        }
        compose.onNodeWithText("Export settings").performScrollTo().performClick()
        compose.waitForIdle()
        compose.onNodeWithText("Credential vault").performScrollTo().performClick()
        compose.onNodeWithText("Require device authentication for network credentials").performScrollTo().assertExists()
        compose.onNodeWithContentDescription("Back").performScrollTo().performClick()
        compose.onNodeWithText("Network").performScrollTo().performClick()
        compose.waitForIdle()

        listOf("SMB servers", "Stored passwords", "SMB thumbnails", "B2 thumbnails", "Deleting on B2").forEach {
            compose.onNodeWithText(it).performScrollTo()
                .assertExists("\"$it\" is counted by the page but never drawn")
        }
    }
}
