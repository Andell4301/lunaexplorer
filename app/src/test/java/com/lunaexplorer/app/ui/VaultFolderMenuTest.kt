package com.lunaexplorer.app.ui

import androidx.compose.ui.test.*
import androidx.lifecycle.ViewModelProvider
import com.lunaexplorer.app.LunaApplication
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = LunaApplication::class)
class VaultFolderMenuTest : RobolectricBrowserUiTest() {
    @Test fun vaultActionAppearsInAnEmptyFolderAndRecognizesAnExistingVault() {
        awaitListing()
        val vm = compose.runOnUiThread { ViewModelProvider(compose.activity)[BrowserViewModel::class.java] }
        val directory = fixture.directory.resolve("vault menu").apply { mkdir() }
        val action = "gocryptfs vault…"
        openFolderActions()
        compose.onNodeWithText(action).assertDoesNotExist()
        compose.onNodeWithText("Refresh").performScrollTo().performClick()
        compose.runOnUiThread { vm.goTo(directory.path) }
        awaitCondition("Empty folder loaded", 10_000) { vm.state.value.directoryPath == directory.path && !vm.state.value.loading }

        fun openVaultPrompt() {
            openFolderActions()
            awaitText(action)
            compose.onNodeWithText(action).performScrollTo().performClick()
            awaitText("Password")
        }
        openVaultPrompt()
        compose.onNodeWithText("Confirm password").assertExists()
        compose.onNodeWithText("Cancel").performClick()

        javaClass.getResourceAsStream("/gocryptfs/gocryptfs.conf")!!.use {
            directory.resolve("gocryptfs.conf").writeBytes(it.readBytes())
        }
        openVaultPrompt()
        compose.onNodeWithText("Unlock").assertExists()
        compose.onNodeWithText("Confirm password").assertDoesNotExist()
    }
}
