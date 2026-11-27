package com.lunaexplorer.app

import android.app.Activity
import android.app.KeyguardManager
import android.content.Intent
import android.os.Build
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricManager.Authenticators.BIOMETRIC_STRONG
import androidx.biometric.BiometricManager.Authenticators.DEVICE_CREDENTIAL
import androidx.biometric.BiometricPrompt
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal class DeviceAuthentication(private val activity: FragmentActivity) {
    private class Request(val title: String, val subtitle: String?) {
        val result = CompletableDeferred<Boolean>()
        val resultKey = "vault-auth-${UUID.randomUUID()}"
    }

    // AndroidX retains the biometric prompt through activity recreation and routes it to the newest callback.
    private class Requests : ViewModel() {
        var pending: Request? = null
        var biometric: Request? = null
    }
    private val requests = ViewModelProvider(activity, viewModelFactory { initializer { Requests() } })[Requests::class.java]
    private var credential: ActivityResultLauncher<Intent>? = null
    private val keyguard = activity.getSystemService(KeyguardManager::class.java)
    private val separateCredential = Build.VERSION.SDK_INT in 28..29
    private val prompt = BiometricPrompt(activity, ContextCompat.getMainExecutor(activity),
        object : BiometricPrompt.AuthenticationCallback() {
            override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                val request = requests.biometric ?: return
                requests.biometric = null
                finish(request, true)
            }

            override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                val request = requests.biometric ?: return
                requests.biometric = null
                if (requests.pending !== request) return
                if (separateCredential && keyguard.isDeviceSecure && credentialFallback(errorCode)) confirmCredential(request)
                else finish(request, false)
            }
        })

    suspend fun authenticate(title: String, subtitle: String? = null): Boolean = withContext(Dispatchers.Main.immediate) {
        if (requests.pending != null || activity.isFinishing || activity.isDestroyed ||
            !activity.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) || activity.supportFragmentManager.isStateSaved) {
            return@withContext false
        }
        val request = Request(title, subtitle)
        requests.pending = request
        try {
            val builder = BiometricPrompt.PromptInfo.Builder().setTitle(title)
            if (subtitle != null) builder.setSubtitle(subtitle)
            // An abandoned AndroidX prompt may still deliver its untagged terminal callback.
            if (requests.biometric != null) confirmCredential(request)
            else if (separateCredential) {
                val availability = BiometricManager.from(activity).canAuthenticate(BIOMETRIC_STRONG)
                if (keyguard.isDeviceSecure && availability != BiometricManager.BIOMETRIC_SUCCESS &&
                    availability != BiometricManager.BIOMETRIC_STATUS_UNKNOWN) confirmCredential(request)
                else startBiometric(request, builder.setAllowedAuthenticators(BIOMETRIC_STRONG)
                    .setNegativeButtonText(if (keyguard.isDeviceSecure) "Use screen lock" else "Cancel").build())
            } else startBiometric(request, builder.setAllowedAuthenticators(BIOMETRIC_STRONG or DEVICE_CREDENTIAL).build())
        } catch (_: RuntimeException) {
            finish(request, false)
        }
        try { request.result.await() } finally {
            if (requests.pending === request && !request.result.isCompleted) abandon(request)
        }
    }

    private fun startBiometric(request: Request, info: BiometricPrompt.PromptInfo) {
        requests.biometric = request
        prompt.authenticate(info)
    }

    @Suppress("DEPRECATION")
    private fun confirmCredential(request: Request) {
        try {
            val intent = keyguard.createConfirmDeviceCredentialIntent(request.title, request.subtitle)
            if (intent == null || activity.isDestroyed || activity.isFinishing) {
                finish(request, false)
                return
            }
            credential = activity.activityResultRegistry.register(request.resultKey, ActivityResultContracts.StartActivityForResult()) {
                finish(request, it.resultCode == Activity.RESULT_OK)
            }
            credential?.launch(intent)
        } catch (_: RuntimeException) { finish(request, false) }
    }

    private fun finish(request: Request, success: Boolean) {
        if (requests.pending !== request) return
        requests.pending = null
        credential?.unregister()
        credential = null
        request.result.complete(success && !activity.isFinishing && !activity.isDestroyed)
    }

    private fun abandon(request: Request) {
        finish(request, false)
        if (requests.biometric === request) prompt.cancelAuthentication()
    }

    fun close() {
        requests.pending?.let(::abandon)
        credential?.unregister()
        credential = null
    }
}

private fun credentialFallback(error: Int): Boolean = when (error) {
    BiometricPrompt.ERROR_NEGATIVE_BUTTON, BiometricPrompt.ERROR_HW_NOT_PRESENT,
    BiometricPrompt.ERROR_HW_UNAVAILABLE, BiometricPrompt.ERROR_NO_BIOMETRICS,
    BiometricPrompt.ERROR_LOCKOUT, BiometricPrompt.ERROR_LOCKOUT_PERMANENT,
    BiometricPrompt.ERROR_SECURITY_UPDATE_REQUIRED -> true
    else -> false
}
