package com.lunaexplorer.app

import android.app.Activity
import android.app.KeyguardManager
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.provider.Settings
import android.view.WindowManager.LayoutParams.FLAG_SECURE
import androidx.activity.addCallback
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.compose.LifecycleResumeEffect
import com.lunaexplorer.app.model.Preferences
import com.lunaexplorer.app.ui.LunaTheme
import com.lunaexplorer.app.ui.VaultOverview
import kotlinx.coroutines.launch

internal fun hasDeviceScreenLock(context: Context): Boolean =
    context.getSystemService(KeyguardManager::class.java)?.isDeviceSecure == true

internal class AppScreenLock(private val activity: FragmentActivity, private val overview: VaultOverview) : DefaultLifecycleObserver {
    var hasOpened by mutableStateOf(false)
        private set
    var canAccess by mutableStateOf(false)
        private set

    private val accessObservers = mutableSetOf<() -> Unit>()
    private var enabled: Boolean? = null
    private var unlocked = false
    private var topResumed = true
    private var requested = activity.savedStateRegistry.consumeRestoredStateForKey(STATE_KEY)?.getBoolean("requested") == true
    private val launcher = activity.registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        requested = false
        if (result.resultCode == Activity.RESULT_FIRST_USER) {
            activity.finish()
        } else {
            unlocked = result.resultCode == Activity.RESULT_OK
            update()
        }
    }

    init {
        activity.savedStateRegistry.registerSavedStateProvider(STATE_KEY) {
            Bundle().apply { putBoolean("requested", requested) }
        }
        activity.lifecycle.addObserver(this)
    }

    fun configure(enabled: Boolean) {
        if (this.enabled == enabled) return
        this.enabled = enabled
        update()
    }

    fun observeAccess(observer: () -> Unit): AutoCloseable {
        accessObservers.add(observer)
        return AutoCloseable { accessObservers.remove(observer) }
    }

    override fun onResume(owner: LifecycleOwner) = update()

    override fun onStop(owner: LifecycleOwner) = leaving()

    fun leaving() {
        unlocked = false
        update(launchUnlock = false)
    }

    fun topResumed(active: Boolean) {
        topResumed = active
        if (active) update() else leaving()
    }

    private fun update(launchUnlock: Boolean = true) {
        val enabled = enabled ?: return
        val locked = enabled && !unlocked
        overview.appLock(enabled, locked && hasOpened)
        val access = !locked
        if (canAccess != access) {
            canAccess = access
            accessObservers.toList().forEach { it() }
        }
        if (!locked) hasOpened = true
        if (locked && launchUnlock && topResumed && !requested && activity.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) &&
            !activity.isFinishing && !activity.isInPictureInPictureMode) {
            requested = true
            launcher.launch(Intent(activity, AppUnlockActivity::class.java))
        }
    }

    private companion object {
        const val STATE_KEY = "app-screen-lock"
    }
}

class AppUnlockActivity : FragmentActivity() {
    private lateinit var authentication: DeviceAuthentication

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(FLAG_SECURE)
        authentication = DeviceAuthentication(this)
        onBackPressedDispatcher.addCallback(this) {
            setResult(RESULT_FIRST_USER)
            finish()
        }
        enableEdgeToEdge()
        val theme = Preferences()
        setContent {
            var secure by remember { mutableStateOf(hasDeviceScreenLock(this)) }
            var attempted by remember { mutableStateOf(false) }
            var busy by remember { mutableStateOf(false) }
            val scope = rememberCoroutineScope()
            fun unlock() {
                if (busy) return
                busy = true
                scope.launch {
                    try {
                        if (authentication.authenticate("Unlock Luna")) {
                            setResult(RESULT_OK)
                            finish()
                        }
                    } finally {
                        busy = false
                    }
                }
            }
            LifecycleResumeEffect(Unit) {
                secure = hasDeviceScreenLock(this@AppUnlockActivity)
                if (secure && !attempted) {
                    attempted = true
                    unlock()
                }
                onPauseOrDispose { }
            }
            LunaTheme(theme.theme, theme.accent, theme.accentSeed, uiScale = theme.uiScale) {
                Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                    Column(Modifier.fillMaxSize().safeDrawingPadding(), verticalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterVertically),
                        horizontalAlignment = Alignment.CenterHorizontally) {
                        Text("Luna is locked", style = MaterialTheme.typography.titleLarge)
                        if (secure) Button(onClick = ::unlock, enabled = !busy) { Text("Unlock") }
                        else Button(onClick = {
                            try { startActivity(Intent(Settings.ACTION_SECURITY_SETTINGS)) }
                            catch (_: ActivityNotFoundException) { startActivity(Intent(Settings.ACTION_SETTINGS)) }
                        }) { Text("Set device screen lock") }
                    }
                }
            }
        }
    }

    override fun onDestroy() {
        authentication.close()
        super.onDestroy()
    }
}
