package com.lunaexplorer.app.ui

import android.os.Build
import android.text.InputType
import android.view.View
import android.view.inputmethod.EditorInfo
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.movableContentOf
import androidx.compose.runtime.remember
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.platform.InterceptPlatformTextInput
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.PlatformTextInputInterceptor
import androidx.core.view.inputmethod.EditorInfoCompat

private val LocalPrivateInputView = compositionLocalOf<View?> { null }

private class ProtectedView(val view: View) {
    var users = 0
    private val autofill = view.importantForAutofill
    private val capture = if (Build.VERSION.SDK_INT >= 30) view.importantForContentCapture else null
    private val protectAccessibility = Build.VERSION.SDK_INT >= 34 && !view.isAccessibilityDataSensitive

    init {
        view.importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
        if (Build.VERSION.SDK_INT >= 30) view.importantForContentCapture = View.IMPORTANT_FOR_CONTENT_CAPTURE_NO_EXCLUDE_DESCENDANTS
        if (Build.VERSION.SDK_INT >= 34 && protectAccessibility) view.setAccessibilityDataSensitive(View.ACCESSIBILITY_DATA_SENSITIVE_YES)
    }

    fun restore() {
        view.importantForAutofill = autofill
        if (Build.VERSION.SDK_INT >= 30 && capture != null) view.importantForContentCapture = capture
        if (Build.VERSION.SDK_INT >= 34 && protectAccessibility) view.setAccessibilityDataSensitive(View.ACCESSIBILITY_DATA_SENSITIVE_AUTO)
    }
}

private val protectedViews = mutableMapOf<View, ProtectedView>()

@OptIn(ExperimentalComposeUiApi::class)
private val privateInput = PlatformTextInputInterceptor { request, next ->
    next.startInputMethod { info ->
        request.createInputConnection(info).also {
            info.imeOptions = info.imeOptions or EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING or
                EditorInfo.IME_FLAG_NO_EXTRACT_UI or EditorInfo.IME_FLAG_NO_FULLSCREEN
            if (info.inputType and InputType.TYPE_MASK_CLASS == InputType.TYPE_CLASS_TEXT) {
                info.inputType = (info.inputType and InputType.TYPE_TEXT_FLAG_AUTO_CORRECT.inv()) or
                    InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            }
            EditorInfoCompat.setInitialSurroundingText(info, "")
        }
    }
}

@OptIn(ExperimentalComposeUiApi::class)
@Composable
internal fun PrivateVaultContent(privateContent: Boolean, content: @Composable () -> Unit) {
    val view = LocalView.current
    // Registering a vault must not dispose the dialog coroutine still completing its unlock.
    val body = remember { movableContentOf<@Composable () -> Unit> { draw -> draw() } }
    if (!privateContent || LocalPrivateInputView.current === view) {
        body(content)
        return
    }
    DisposableEffect(view) {
        // Compose marks its own view important for autofill again when a text field receives focus.
        val hosts = listOf(view.rootView, view).distinct().map { host ->
            protectedViews.getOrPut(host) { ProtectedView(host) }.also { it.users++ }
        }
        onDispose {
            hosts.asReversed().forEach { host ->
                if (--host.users == 0) {
                    protectedViews.remove(host.view)
                    host.restore()
                }
            }
        }
    }
    CompositionLocalProvider(vaultSaveableState(true), LocalPrivateInputView provides view) {
        InterceptPlatformTextInput(privateInput) { VaultTextSelection { body(content) } }
    }
}
