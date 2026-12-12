package com.lunaexplorer.app.ui

import androidx.activity.OnBackPressedDispatcherOwner
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelProvider
import com.lunaexplorer.app.LunaApplication
import com.lunaexplorer.app.model.*
import com.lunaexplorer.app.storage.VaultKind
import com.lunaexplorer.app.storage.MediaCategory
import com.lunaexplorer.app.storage.cryptomator.WebDavTlsIdentity
import com.lunaexplorer.app.storage.cryptomator.WebDavTlsServer
import com.lunaexplorer.app.storage.cryptomator.serveWebDavVault
import java.security.MessageDigest
import java.util.Base64
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = LunaApplication::class)
class BrowserSettingsUiTest : RobolectricBrowserUiTest() {

    @Test fun advancedSettingsChangePlaybackAndOverwriteIndependently() {
        awaitListing()
        val vm = compose.runOnUiThread { ViewModelProvider(compose.activity)[BrowserViewModel::class.java] }
        openSettingsPage("Advanced")
        val background = compose.onNodeWithContentDescription("Allow background playback while Luna is locked")
        val pip = compose.onNodeWithContentDescription("Allow picture in picture while Luna is locked")
        background.performScrollTo().performClick().assertIsOff()
        pip.performScrollTo().assertIsOn().performClick().assertIsOff()
        background.performScrollTo().performClick().assertIsOn()
        compose.onNodeWithContentDescription("Overwrite before deleting by default").performScrollTo().performClick()
        compose.onNodeWithText("Everywhere").performScrollTo().performClick()
        compose.runOnIdle {
            val preferences = vm.state.value.preferences
            assertTrue(preferences.playbackWhileAppLocked)
            assertTrue(!preferences.pipWhileAppLocked)
            assertTrue(preferences.overwriteBeforeDelete)
        }
    }

    @Test fun vaultSettingsAllowMoveAsTheInitialImportChoice() {
        awaitListing()
        val vm = compose.runOnUiThread { ViewModelProvider(compose.activity)[BrowserViewModel::class.java] }
        openSettingsPage("Vaults")
        compose.onNodeWithContentDescription("Move by default when importing").performScrollTo().performClick()
        compose.runOnIdle { assertTrue(vm.state.value.preferences.moveOnVaultImport) }
    }

    @Test
    fun startupEmojiRequestsCanBeEnabledAndDisabledFromAdvancedSettings() {
        awaitListing()
        openSettingsPage("Advanced")
        val viewModel = compose.runOnUiThread { ViewModelProvider(compose.activity)[BrowserViewModel::class.java] }
        val toggle = compose.onNodeWithText("Request updated emoji font on startup")
        toggle.performScrollTo().performClick()
        awaitCondition("Emoji font request enabled", 10_000) { viewModel.state.value.preferences.requestEmojiFontOnStartup }
        toggle.performClick()
        awaitCondition("Emoji font request disabled", 10_000) { !viewModel.state.value.preferences.requestEmojiFontOnStartup }
    }

    @Test
    fun appLockTimeoutCombinesHoursMinutesAndSeconds() {
        awaitListing()
        val viewModel = compose.runOnUiThread { ViewModelProvider(compose.activity)[BrowserViewModel::class.java] }
        compose.runOnUiThread {
            viewModel.setPreferences(viewModel.state.value.preferences.copy(appScreenLockTimeoutSeconds = 90))
        }
        openSettingsPage("Advanced")
        val hours = compose.onNodeWithText("Hours")
        val minutes = compose.onNodeWithText("Minutes")
        val seconds = compose.onNodeWithText("Seconds")
        hours.performScrollTo().performTextReplacement("2")
        assertEquals(7_290, viewModel.state.value.preferences.appScreenLockTimeoutSeconds)
        minutes.performTextReplacement("15")
        seconds.performTextReplacement("42")
        assertEquals(8_142, viewModel.state.value.preferences.appScreenLockTimeoutSeconds)
        hours.performTextReplacement("99999999")
        assertEquals(8_142, viewModel.state.value.preferences.appScreenLockTimeoutSeconds)
        hours.performTextClearance()
        minutes.performTextClearance()
        seconds.performTextClearance()
        assertEquals(0, viewModel.state.value.preferences.appScreenLockTimeoutSeconds)
        compose.onNodeWithText("Immediate").assertExists()
    }

    @Test
    fun customHistoryLimitOnlyTakesEffectWhenApplied() {
        awaitListing()
        val viewModel = compose.runOnUiThread { ViewModelProvider(compose.activity)[BrowserViewModel::class.java] }
        openSettingsPage("Advanced")
        val menu = compose.onNodeWithContentDescription("Operation history limit")
        menu.performScrollTo().performClick()
        compose.onNodeWithText("Keep latest 250").performScrollTo().performClick()
        menu.performClick()
        compose.onNodeWithText("Custom…").performScrollTo().performClick()
        val entries = compose.onNodeWithText("Entries")
        val apply = compose.onNodeWithText("Apply")
        entries.performScrollTo().performTextReplacement("10001")
        apply.assertIsNotEnabled()
        entries.performTextReplacement("3")
        assertEquals(250, viewModel.state.value.preferences.operationHistoryLimit)
        entries.performTextReplacement("347")
        apply.performScrollTo().performClick()
        assertEquals(347, viewModel.state.value.preferences.operationHistoryLimit)
        menu.performScrollTo().performClick()
        compose.onNodeWithText("Keep all").performScrollTo().performClick()
        assertEquals(null, viewModel.state.value.preferences.operationHistoryLimit)
    }

    private fun cryptomatorStorage(storage: String) {
        openSettingsPage("Vaults")
        compose.onNodeWithText("Cryptomator").performScrollTo().performClick()
        compose.onNode(hasText(storage) and hasClickAction()).performScrollTo().performClick()
    }

    @Test
    fun vaultSettingsCanChooseALocalFolderAndItsFormat() {
        awaitListing()
        val backing = fixture.directory.resolve(" New vault folder ")
        val otherFormat = fixture.directory.resolve("Other format").apply { mkdir() }
        otherFormat.resolve("gocryptfs.conf").writeText("{}")
        val cryptomator = fixture.directory.resolve("Recognized vault").apply { mkdir() }
        cryptomator.resolve("vault.cryptomator").writeText("config")
        cryptomator.resolve("masterkey.cryptomator").writeText("key")
        val hidden = fixture.directory.resolve("Looks empty").apply { mkdir() }
        hidden.resolve(".existing").writeText("")
        cryptomatorStorage("Local")
        compose.waitUntil(10_000) { compose.onAllNodesWithText("Test fixture").fetchSemanticsNodes().isNotEmpty() }
        compose.onAllNodesWithText("Test fixture").onLast().performClick()
        val testDirectory = hasText(fixture.token) and hasClickAction() and hasAnyAncestor(isDialog())
        compose.waitUntil(10_000) { compose.onAllNodes(testDirectory).fetchSemanticsNodes().isNotEmpty() }
        compose.onNode(testDirectory).performClick()
        val choose = compose.onNodeWithText("Choose this folder")
        fun visit(name: String) {
            awaitText(name)
            compose.onNode(hasText(name) and hasClickAction() and hasAnyAncestor(isDialog())).performClick()
        }
        visit(hidden.name)
        awaitText("Folder must be empty to create a vault")
        choose.assertIsNotEnabled()
        compose.onNodeWithContentDescription("Up").performClick()
        visit(otherFormat.name)
        awaitText("gocryptfs vault · Cryptomator required")
        choose.assertIsNotEnabled()
        compose.onNodeWithContentDescription("Up").performClick()
        visit(cryptomator.name)
        compose.waitUntil(10_000) { compose.onAllNodes(hasText("Choose this folder") and isEnabled()).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("Cryptomator vault").assertExists()
        val newFolder = hasContentDescription("New folder") and hasAnyAncestor(isDialog())
        compose.onNode(newFolder).assertDoesNotExist()
        compose.onNodeWithContentDescription("Up").performClick()
        awaitCondition("Create folder action", 10_000) { compose.onAllNodes(newFolder).fetchSemanticsNodes().isNotEmpty() }
        compose.onNode(newFolder).performClick()
        val folderName = compose.onNodeWithText("Folder name")
        folderName.performTextInput(hidden.name)
        compose.onNodeWithText("Create").performClick()
        awaitText("An item named ${hidden.name} already exists here")
        folderName.performTextReplacement(backing.name)
        compose.onNodeWithText("Create").performClick()
        awaitCondition("Created vault folder", 30_000) { backing.isDirectory }
        awaitText(backing.name)
        compose.waitUntil(10_000) {
            compose.onAllNodes(hasText("Choose this folder") and isEnabled()).fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithText("Choose this folder").performClick()
        awaitText("Create Cryptomator vault")
        compose.onNodeWithText("Confirm password").assertExists()
    }

    @Test
    fun webDavCredentialsAreSentOnlyAfterTrustingThePresentedCertificate() {
        awaitListing()
        val identity = WebDavTlsIdentity()
        val fingerprint = MessageDigest.getInstance("SHA-256").digest(identity.certificate.encoded)
            .joinToString(":") { "%02X".format(it) }
        serveWebDavVault(identity).use { server ->
            cryptomatorStorage("WebDAV")
            compose.onNodeWithText("Vault folder URL").performScrollTo().performTextInput(server.url)
            compose.onNodeWithText("Username").performScrollTo().performTextInput("reader")
            fun unlock() {
                compose.onNodeWithText("Server password").performScrollTo().performTextInput("server-secret")
                compose.onNodeWithText("Vault password").performScrollTo().performTextInput("interop")
                compose.onNodeWithText("Unlock").performScrollTo().performClick()
                awaitText("Trust for this session")
            }
            unlock()
            compose.onNodeWithText(server.origin).assertExists()
            compose.onNodeWithText(fingerprint, ignoreCase = true).assertExists()
            compose.onNodeWithText("View certificate").performScrollTo().performClick()
            awaitCondition("Certificate details", 15_000) {
                compose.onAllNodesWithTag("certificateRows").fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithTag("certificateRows").performScrollToNode(hasText("WebDAV test server", substring = true))
            compose.onNodeWithText("PEM").performClick()
            awaitText("-----BEGIN CERTIFICATE-----")
            val rows = compose.onNodeWithTag("certificateRows")
            val pem = Base64.getEncoder().encodeToString(identity.certificate.encoded).chunked(64)
            for (line in listOf("-----BEGIN CERTIFICATE-----") + pem + "-----END CERTIFICATE-----") {
                rows.performScrollToNode(hasText(line))
            }
            val dialog = ShadowDialog.getLatestDialog() as OnBackPressedDispatcherOwner
            compose.runOnUiThread { dialog.onBackPressedDispatcher.onBackPressed() }
            assertTrue(server.requests.isEmpty())
            compose.onNodeWithText("Cancel").performScrollTo().performClick()
            compose.onNodeWithText("Unlock").assertIsNotEnabled()
            unlock()
            assertTrue(server.requests.isEmpty())
            compose.onNodeWithText("Trust for this session").performScrollTo().performClick()
            awaitCondition("Decrypted WebDAV folder is visible", 15_000) {
                compose.onAllNodesWithContentDescription("Select Folder").fetchSemanticsNodes().isNotEmpty()
            }
        }
    }

    @Test
    fun rememberedWebDavApprovalCanBeInspectedAndForgottenAfterAnUnlockError() {
        awaitListing()
        WebDavTlsServer().use { server ->
            cryptomatorStorage("WebDAV")
            compose.onNodeWithText("Vault folder URL").performScrollTo().performTextInput(server.url)
            fun unlock() {
                compose.onNodeWithText("Vault password").performScrollTo().performTextInput("vault-password")
                compose.onNodeWithText("Unlock").performScrollTo().performClick()
            }
            fun awaitMissingFile(after: Int) = awaitCondition("Missing WebDAV vault file", 15_000) {
                server.requests.size > after &&
                    compose.onAllNodesWithText("HTTP 404", substring = true).fetchSemanticsNodes().isNotEmpty()
            }
            unlock()
            awaitText("Remember approval")
            compose.onNodeWithText("Remember approval").performScrollTo().performClick()
            awaitMissingFile(0)
            val requests = server.requests.size
            unlock()
            awaitMissingFile(requests)
            compose.onNode(hasText(server.origin) and hasClickAction()).performScrollTo().performClick()
            compose.onNodeWithText("PEM").performClick()
            awaitText("-----BEGIN CERTIFICATE-----")
            compose.onNodeWithText("Forget approval").performClick()
            awaitCondition("Approval removed", 15_000) {
                compose.onAllNodes(hasText(server.origin) and hasClickAction()).fetchSemanticsNodes().isEmpty()
            }
            val beforeUnlock = server.requests.size
            unlock()
            awaitText("Trust for this session")
            assertEquals(beforeUnlock, server.requests.size)
        }
    }

    @Test
    fun remoteVaultFormsKeepDraftsAcrossBackgroundingAndDiscardThemWhenClosed() {
        awaitListing()
        fun setField(label: String, value: String) = compose.onNode(hasText(label) and hasSetTextAction())
            .performSemanticsAction(SemanticsActions.SetText) { set -> set(androidx.compose.ui.text.AnnotatedString(value)) }
        for (kind in listOf(VaultKind.WEBDAV, VaultKind.S3)) {
            cryptomatorStorage(kind.storageName)
            compose.onNodeWithText("New vault").performScrollTo().performClick()
            if (kind == VaultKind.WEBDAV) {
                setField("Vault folder URL", "https://example.test/vault")
            } else {
                setField("Bucket", "vault")
                setField("Access key ID", "account")
                setField("Secret access key", "key")
            }
            setField("Vault password", "secret")
            val dialog = ShadowDialog.getLatestDialog()
            assertTrue(dialog.window!!.attributes.flags and android.view.WindowManager.LayoutParams.FLAG_SECURE != 0)
            compose.onNodeWithText("Create").assertIsNotEnabled()
            compose.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
            compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
            setField("Confirm password", "secret")
            compose.onNodeWithText("Create").assertIsEnabled()
            val back = compose.onNode(hasContentDescription("Back") and hasAnyAncestor(isDialog()))
            back.performClick()
            compose.onNode(hasText(kind.storageName) and hasClickAction()).performScrollTo().performClick()
            val field = compose.onNodeWithText("Vault password").fetchSemanticsNode()
            assertEquals("", field.config[SemanticsProperties.EditableText].text)
            compose.onNodeWithText("Confirm password").assertDoesNotExist()
            back.performClick()
            back.performClick()
            back.performClick()
            back.performClick()
        }
    }

    @Test
    fun settingsCanEditAndRemoveAThumbnailOverrideForAClosedVault() {
        awaitListing()
        val vm = compose.runOnUiThread { ViewModelProvider(compose.activity)[BrowserViewModel::class.java] }
        val id = "gocryptfs:" + "ab".repeat(32)
        compose.runOnUiThread {
            vm.setPreferences(vm.state.value.preferences.copy(vaultThumbnailsMaxMb = 8, vaultThumbnailOverrides = mapOf(id to 0)))
        }
        openSettingsPage("Vaults")
        val row = compose.onNodeWithText(vaultSettingsLabel(id))
        row.performScrollTo().performClick()
        compose.onNodeWithText("Custom").performScrollTo().performClick()
        compose.onNodeWithText("Limit (MB)").performScrollTo().performTextReplacement("24")
        compose.onNodeWithText("Save").performScrollTo().performClick()
        compose.runOnIdle { assertEquals(24L shl 20, vm.state.value.preferences.vaultThumbnailBytes(id)) }
        row.performScrollTo().performClick()
        compose.onNodeWithText("Use global setting (8 MB)").performScrollTo().performClick()
        compose.onNodeWithText("Save").performScrollTo().performClick()
        compose.runOnIdle {
            assertTrue(id !in vm.state.value.preferences.vaultThumbnailOverrides)
            assertEquals(8L shl 20, vm.state.value.preferences.vaultThumbnailBytes(id))
        }
    }
    @Test
    fun settingsSearchReturnsToTheResultsAndThenToTheStartingPage() {
        awaitListing()
        openSettingsPage("Terminal")
        compose.onNodeWithContentDescription("Search settings").performClick()
        val query = compose.onNodeWithTag("settingsSearchQuery")
        query.performTextReplacement("no-such-setting")
        compose.onNodeWithText("No matching settings").assertExists()
        query.performTextReplacement("B2 thumbnails")
        compose.onNodeWithText("Network thumbnails").performClick()
        compose.onNodeWithText("Add a B2 account").assertExists()
        val dialog = ShadowDialog.getLatestDialog() as OnBackPressedDispatcherOwner
        compose.runOnUiThread { dialog.onBackPressedDispatcher.onBackPressed() }
        query.assertTextContains("B2 thumbnails")
        query.performTextReplacement("optional thumbnails")
        compose.onNodeWithText("Vault thumbnails").performClick()
        compose.onNodeWithText("Background vault lock timeout (minutes)").assertExists()
        val back = compose.onNode(hasContentDescription("Back") and hasAnyAncestor(isDialog()))
        back.performClick()
        query.assertTextContains("optional thumbnails")
        back.performClick()
        compose.onNodeWithText("Disable keyboard suggestions").assertExists()
        compose.onNodeWithContentDescription("Search settings").performClick()
        compose.onNodeWithText("Appearance").assertExists()
    }

    @Test
    fun searchingForCredentialExportOpensItsCategory() {
        awaitListing()
        openSettingsPage("Vaults")
        compose.onNodeWithContentDescription("Search settings").performClick()
        compose.onNodeWithTag("settingsSearchQuery").performTextReplacement("export vault credentials")
        compose.onNodeWithText("Saved vault passwords").performClick()
        compose.onNodeWithText("Vault thumbnail file size (MB)").assertExists()
        compose.onNodeWithText("Background vault lock timeout (minutes)").assertExists()
    }

    @Test
    fun vaultSettingsEditTheBackgroundTimeoutAndThumbnailLimit() {
        awaitListing()
        val vm = compose.runOnUiThread { ViewModelProvider(compose.activity)[BrowserViewModel::class.java] }
        openSettingsPage("Vaults")
        compose.onNodeWithText("Background vault lock timeout (minutes)").performScrollTo().performTextReplacement("7")
        val thumbnails = compose.onNodeWithContentDescription("Vault thumbnails")
        thumbnails.performScrollTo().performClick()
        compose.onNodeWithText("Maximum vault file size (MB)").performScrollTo().performTextReplacement("23")
        compose.runOnIdle {
            assertEquals(7, vm.state.value.preferences.vaultLockTimeoutMinutes)
            assertEquals(23, vm.state.value.preferences.vaultThumbnailsMaxMb)
        }
        thumbnails.performScrollTo().performClick()
        compose.onNodeWithText("Maximum vault file size (MB)").assertDoesNotExist()
        compose.runOnIdle { assertEquals(0, vm.state.value.preferences.vaultThumbnailsMaxMb) }
    }

    @Test
    fun vaultSettingsCanSetAndDisableTheThumbnailMemoryBudget() {
        awaitListing()
        val vm = compose.runOnUiThread { ViewModelProvider(compose.activity)[BrowserViewModel::class.java] }
        openSettingsPage("Vaults")
        val budget = compose.onNodeWithContentDescription("Thumbnail memory budget")
        budget.performScrollTo().performClick()
        compose.onNodeWithText("16 MiB").performClick()
        compose.runOnIdle { assertEquals(16 shl 20, vm.state.value.preferences.vaultThumbnailCacheBytes) }
        budget.performClick()
        compose.onNodeWithText("Off").performClick()
        compose.runOnIdle { assertEquals(0, vm.state.value.preferences.vaultThumbnailCacheBytes) }
    }

    @Test
    @Config(qualifiers = "w393dp-h852dp-xhdpi")
    fun settingsListsTheFoldersThatKeepAViewOfTheirOwnAndCanForgetOne() {
        awaitListing()
        val viewModel = compose.runOnUiThread { ViewModelProvider(compose.activity)[BrowserViewModel::class.java] }
        compose.waitUntil(10_000) { compose.waitForIdle(); viewModel.state.value.folderKey != null }
        val name = requireNotNull(viewModel.state.value.directoryPath).substringAfterLast('/')
        compose.runOnUiThread {
            viewModel.setViewOptions(
                viewModel.state.value.preferences.copy(view = ViewMode.GRID_LARGE), thisFolderOnly = true)
        }
        compose.waitUntil(10_000) { compose.waitForIdle(); viewModel.state.value.folderViews.isNotEmpty() }

        openSettingsPage("Files and folders")
        compose.waitUntil(10_000) {
            compose.waitForIdle()
            compose.onAllNodesWithText("Per-folder display settings").fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithText("One folder keeps a layout or ordering of its own").assertExists()
        compose.onNodeWithText("Per-folder display settings").performScrollTo().performClick()
        compose.waitUntil(10_000) {
            compose.waitForIdle()
            compose.onAllNodesWithText(name).fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithText("Large grid · Natural").assertExists()

        compose.onNodeWithContentDescription("Forget $name").performClick()
        compose.waitUntil(10_000) { compose.waitForIdle(); viewModel.state.value.folderViews.isEmpty() }
        assertTrue("The folder goes back to the layout everything else has",
            viewModel.state.value.folderViews.isEmpty())
    }

    @Test
    @Config(qualifiers = "w393dp-h852dp-xhdpi")
    fun settingsCarriesTheDefaultLayoutAndOrdering() {
        awaitListing()
        val viewModel = compose.runOnUiThread { ViewModelProvider(compose.activity)[BrowserViewModel::class.java] }
        openSettingsPage("Files and folders")

        compose.onNodeWithText("Compact").performScrollTo().performClick()
        compose.waitUntil(10_000) {
            compose.waitForIdle()
            viewModel.state.value.preferences.view == ViewMode.COMPACT
        }
        compose.onNodeWithText("Ascending").performScrollTo().performClick()
        compose.waitUntil(10_000) { compose.waitForIdle(); viewModel.state.value.preferences.descending }
        compose.onNodeWithText("Descending").assertExists()

        compose.onNodeWithText("Sections").performScrollTo().performClick()
        compose.waitUntil(10_000) { compose.waitForIdle(); viewModel.state.value.preferences.sections }

        assertEquals(ViewMode.COMPACT, viewModel.state.value.preferences.view)
        assertTrue("And it is the default, not this folder's own",
            viewModel.state.value.folderViews.isEmpty())
    }

    @Test
    fun networkThumbnailBudgetAcceptsCustomAmountsAndRejectsInvalidInput() {
        awaitListing()
        val viewModel = compose.runOnUiThread { ViewModelProvider(compose.activity)[BrowserViewModel::class.java] }
        openSettingsPage("Network")
        compose.onNodeWithText("SMB").performClick()
        compose.onNodeWithText("Custom").performScrollTo().performClick()
        compose.onNodeWithText("MB per thumbnail").performTextReplacement("0")
        compose.onNodeWithText("Save").assertIsNotEnabled()
        assertEquals(NetworkThumbnails.MB_25, viewModel.state.value.preferences.thumbnailsOn("smb"))

        compose.onNodeWithText("MB per thumbnail").performTextReplacement("999999999999999999999")
        compose.onNodeWithText("Save").assertIsNotEnabled()
        compose.onNodeWithText("MB per thumbnail").performTextReplacement("75")
        compose.onNodeWithText("Save").performScrollTo().performClick()
        compose.waitUntil(10_000) {
            compose.waitForIdle()
            viewModel.state.value.preferences.thumbnailsOn("smb").bytes == (75L shl 20)
        }
        compose.onNodeWithText("Custom: 75 MB").assertIsSelected()
        assertEquals("Each provider keeps its own", NetworkThumbnails.MB_25, viewModel.state.value.preferences.thumbnailsOn("b2"))
    }

    @Test
    fun eachNetworkProviderHasAPageOfItsOwnAndBackLeavesThroughTheNetworkPage() {
        awaitListing()
        openSettingsPage("Network")
        compose.onNodeWithText("Discard the vault").assertDoesNotExist()

        compose.onNodeWithText("Backblaze B2").performClick()
        compose.onNodeWithText("Add a B2 account").assertExists()
        compose.onNodeWithText("Add an SMB server").assertDoesNotExist()
        compose.onNodeWithText("Network thumbnails").performScrollTo().assertExists()

        // The browser behind the settings window has a Back of its own.
        val back = hasContentDescription("Back") and hasAnyAncestor(isDialog())
        compose.onNodeWithText("Credential vault").performScrollTo().performClick()
        compose.onNodeWithText("Manage network credentials").assertExists()
        compose.onNode(back).performClick()
        compose.onNodeWithText("Add a B2 account").assertExists()
        compose.onNode(back).performClick()
        compose.onNodeWithText("SMB").performClick()
        compose.onNodeWithText("Add an SMB server").assertExists()

        compose.onNode(back).performClick()
        compose.onNode(back).performClick()
        compose.onNodeWithText("Storage access").assertExists()
    }

    @Test
    fun aMessageRaisedWhileSettingsIsOpenIsShownOverSettings() {
        awaitListing()
        val viewModel = compose.runOnUiThread { ViewModelProvider(compose.activity)[BrowserViewModel::class.java] }
        openSettingsPage("Network")

        compose.runOnUiThread { viewModel.showMessage("Set a screen lock on this device first") }

        compose.waitUntil(10_000) {
            compose.waitForIdle()
            compose.onAllNodes(hasText("Set a screen lock on this device first") and hasAnyAncestor(isDialog()))
                .fetchSemanticsNodes().isNotEmpty()
        }
    }

    @Test
    fun subtitleAppearanceCanBeChangedFromTheVideoPlayerPage() {
        awaitListing()
        val viewModel = compose.runOnUiThread { ViewModelProvider(compose.activity)[BrowserViewModel::class.java] }
        fun appearance() = viewModel.state.value.preferences.subtitleAppearance
        openSettingsPage("Video player")

        compose.onNodeWithText("Custom appearance").performScrollTo().performClick()
        compose.waitUntil(10_000) { compose.waitForIdle(); appearance().enabled }
        compose.onNodeWithText("Bold text").performScrollTo().performClick()
        compose.waitUntil(10_000) { compose.waitForIdle(); appearance().bold }
        compose.onNodeWithText("Keep emphasis").performScrollTo().performClick()
        compose.onNodeWithText("Keep relative text sizes").performScrollTo().performClick()
        compose.onNodeWithText("Keep text colors").performScrollTo().performClick()
        compose.waitUntil(10_000) {
            compose.waitForIdle()
            !appearance().preserveEmphasis && !appearance().preserveRelativeSizes && !appearance().preserveColors
        }

        compose.onNodeWithText("Reset appearance").performScrollTo().performClick()
        compose.waitUntil(10_000) { compose.waitForIdle(); appearance() == SubtitleAppearance() }
    }

    @Test
    fun mediaCategoriesIsAPageWhereAnExtensionCanBeAdded() {
        awaitListing()
        val viewModel = compose.runOnUiThread { ViewModelProvider(compose.activity)[BrowserViewModel::class.java] }
        openSettingsPage("Files and folders")
        compose.onNodeWithText("Media categories").performScrollTo().performClick()
        compose.waitForIdle()

        compose.onNodeWithText("Extension").performScrollTo().performTextReplacement(".M4B")
        compose.onNodeWithText("Add").performScrollTo().performClick()
        compose.waitUntil(10_000) {
            compose.waitForIdle()
            viewModel.state.value.preferences.categoryExtras["AUDIO"] == setOf("m4b")
        }

        // The browser behind the settings dialog has a Back of its own; the dialog's is the last.
        compose.onAllNodesWithContentDescription("Back").onLast().performClick()
        compose.waitForIdle()
        compose.onNodeWithText("Files and folders").assertExists()
    }

    @Test
    fun anAddedExtensionCanBeTakenBackAndABuiltInOneCannot() {
        awaitListing()
        val viewModel = compose.runOnUiThread { ViewModelProvider(compose.activity)[BrowserViewModel::class.java] }
        compose.runOnUiThread {
            viewModel.setPreferences(viewModel.state.value.preferences.copy(
                categoryExtras = mapOf("PACKAGES" to setOf("obb"))))
            viewModel.showCategory(MediaCategory.PACKAGES)
        }
        compose.waitUntil(10_000) {
            compose.waitForIdle()
            compose.onAllNodesWithText("OBB").fetchSemanticsNodes().isNotEmpty()
        }

        compose.onNodeWithText("APK").assert(SemanticsMatcher.keyNotDefined(SemanticsActions.OnLongClick))
        val added = compose.onNodeWithText("OBB")
        added.assert(SemanticsMatcher.keyIsDefined(SemanticsActions.OnLongClick))
        added.performTouchInput { longClick() }

        compose.waitUntil(10_000) {
            compose.waitForIdle()
            viewModel.state.value.preferences.categoryExtras["PACKAGES"].orEmpty().isEmpty()
        }
        assertTrue("The chip goes with what it stood for",
            compose.onAllNodesWithText("OBB").fetchSemanticsNodes().isEmpty())
    }

    @Test
    @Config(qualifiers = "w393dp-h640dp-xhdpi")
    fun theCustomGridTakesASizeWhicheverScopeTheSheetIsIn() {
        awaitListing()
        val viewModel = compose.runOnUiThread { ViewModelProvider(compose.activity)[BrowserViewModel::class.java] }
        compose.runOnUiThread { viewModel.showOverlay(Overlay.ViewOptions) }
        compose.waitUntil(10_000) {
            compose.waitForIdle()
            compose.onAllNodesWithText("Custom grid").fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithText("Custom grid").performScrollTo().performClick()

        val field = hasContentDescription("Tile size") and hasSetTextAction()
        compose.waitUntil(10_000) {
            compose.waitForIdle()
            compose.onAllNodes(field).fetchSemanticsNodes().isNotEmpty()
        }
        compose.onAllNodes(field).onFirst().performScrollTo().performTextReplacement("151")
        compose.waitUntil(10_000) { compose.waitForIdle(); viewModel.state.value.preferences.gridCell == 151 }

        compose.onNodeWithText("This folder").performScrollTo().performClick()
        compose.waitUntil(10_000) { compose.waitForIdle(); viewModel.folderHasOwnView() }
        compose.onAllNodes(field).onFirst().performScrollTo().performTextReplacement("197")
        compose.waitUntil(10_000) { compose.waitForIdle(); viewModel.state.value.preferences.gridCell == 197 }

        assertEquals("A size set with the folder's own layout showing must still be kept",
            197, viewModel.state.value.preferences.gridCell)
        assertEquals("And the layout stays the folder's", ViewMode.GRID_CUSTOM,
            viewModel.state.value.folderViews[viewModel.state.value.folderKey]?.view)

        // The sheet is taller than this short screen; its last setting must still be reachable.
        compose.onNodeWithText("Hidden files").performScrollTo().performClick()
        compose.waitUntil(10_000) { compose.waitForIdle(); viewModel.state.value.preferences.showHidden }

        dragTheSheetUpAndPressBack()
        compose.waitUntil(10_000) { compose.waitForIdle(); viewModel.state.value.overlay == null }
    }

    /**
     * Expands the sheet, then presses Back through the sheet's own dialog dispatcher. Waiting for
     * the Collapse action proves a partial-height stop exists, so a Back that only collapses fails.
     */
    private fun dragTheSheetUpAndPressBack() {
        val canExpand = SemanticsMatcher.keyIsDefined(SemanticsActions.Expand)
        val canCollapse = SemanticsMatcher.keyIsDefined(SemanticsActions.Collapse)
        compose.waitUntil(10_000) {
            compose.waitForIdle()
            compose.onAllNodes(canExpand).fetchSemanticsNodes().isNotEmpty() ||
                compose.onAllNodes(canCollapse).fetchSemanticsNodes().isNotEmpty()
        }
        if (compose.onAllNodes(canExpand).fetchSemanticsNodes().isNotEmpty()) {
            compose.onAllNodes(canExpand).onFirst().performSemanticsAction(SemanticsActions.Expand)
        }
        compose.waitUntil(10_000) {
            compose.waitForIdle()
            compose.onAllNodes(canCollapse).fetchSemanticsNodes().isNotEmpty()
        }
        val dialog = ShadowDialog.getLatestDialog() as OnBackPressedDispatcherOwner
        compose.runOnUiThread { dialog.onBackPressedDispatcher.onBackPressed() }
    }
}
