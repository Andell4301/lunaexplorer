package com.lunaexplorer.app.ui

import android.view.View
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import androidx.activity.ComponentActivity
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.InterceptPlatformTextInput
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.core.view.inputmethod.EditorInfoCompat
import com.lunaexplorer.app.LunaApplication
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = LunaApplication::class)
@OptIn(ExperimentalComposeUiApi::class)
class VaultInputTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun `revoking a screenshot exception protects the existing rename window and preserves its draft`() {
        var protected by mutableStateOf(false)
        compose.setContent {
            CompositionLocalProvider(LocalVaultWindowPolicy provides if (protected) SecureFlagPolicy.SecureOn else SecureFlagPolicy.Inherit) {
                RenameDialog("old.txt", directory = false, stateKey = "file", includeExtension = true,
                    onRemember = {}, onDismiss = {}, onConfirm = {})
            }
        }
        compose.onNodeWithText("Name").performTextReplacement("private draft")
        val dialog = requireNotNull(ShadowDialog.getLatestDialog())
        fun blocked() = dialog.window!!.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE != 0
        compose.runOnIdle { assertFalse(blocked()); protected = true }
        compose.onNodeWithText("private draft").assertExists()
        compose.runOnIdle { assertSame(dialog, ShadowDialog.getLatestDialog()); assertTrue(blocked()) }
    }

    @Test fun `private fields exclude their draft from the initial keyboard request and opt out of learning`() {
        val draft = "unpublished filename"
        lateinit var host: View
        var received: EditorInfo? = null
        compose.setContent {
            InterceptPlatformTextInput(interceptor = { request, _ ->
                val info = EditorInfo()
                val connection = request.createInputConnection(info)
                try {
                    received = info
                    awaitCancellation()
                } finally { connection.closeConnection() }
            }) {
                PrivateVaultContent(true) {
                    val view = LocalView.current
                    SideEffect { host = view }
                    OutlinedTextField(draft, {}, Modifier.testTag("privateInput"))
                }
            }
        }
        compose.onNodeWithTag("privateInput").performClick()
        compose.runOnIdle {
            val info = requireNotNull(received)
            assertTrue(info.imeOptions and EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING != 0)
            assertTrue(EditorInfoCompat.getInitialTextAfterCursor(info, draft.length, 0).isNullOrEmpty())
            assertTrue(EditorInfoCompat.getInitialTextBeforeCursor(info, draft.length, 0).isNullOrEmpty())
            assertEquals(View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS, host.rootView.importantForAutofill)
            assertTrue(host.rootView.isAccessibilityDataSensitive)
        }
    }

    @Test fun `registering a vault keeps its unlock dialog and suspended completion alive`() {
        var registered by mutableStateOf(false)
        var opened by mutableStateOf(false)
        val finish = CompletableDeferred<Unit>()
        compose.setContent {
            PrivateVaultContent(registered) {
                if (opened) Text("Vault opened")
                else {
                    val scope = rememberCoroutineScope()
                    var working by remember { mutableStateOf(false) }
                    AlertDialog(onDismissRequest = {}, text = {
                        PrivateVaultContent(true) { Text(if (working) "Unlocking" else "Locked") }
                    }, confirmButton = {
                        TextButton(enabled = !working, onClick = {
                            scope.launch {
                                working = true
                                registered = true
                                finish.await()
                                opened = true
                            }
                        }) { Text("Unlock") }
                    })
                }
            }
        }
        compose.onNodeWithText("Unlock").performClick()
        compose.onNodeWithText("Unlocking").assertExists()
        compose.runOnIdle {
            assertTrue(registered)
            assertFalse(opened)
            finish.complete(Unit)
        }
        compose.onNodeWithText("Vault opened").assertExists()
        compose.onNodeWithText("Unlock").assertDoesNotExist()
    }
}
