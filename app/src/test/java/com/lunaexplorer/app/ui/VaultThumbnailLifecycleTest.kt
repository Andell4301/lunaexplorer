package com.lunaexplorer.app.ui

import android.content.ComponentCallbacks2
import android.graphics.Bitmap
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelProvider
import com.lunaexplorer.app.LunaApplication
import com.lunaexplorer.app.storage.lunacrypt.LunaCryptArgon2id
import com.lunaexplorer.app.storage.lunacrypt.LunaCryptCreation
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(LocalVaultTestRunner::class)
@Config(sdk = [35], application = LunaApplication::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class VaultThumbnailLifecycleTest : RobolectricBrowserUiTest() {
    @Suppress("DEPRECATION")
    @Test fun retainedThumbnailsAreClearedOnBackgroundMemoryPressureAndLock() {
        assumeTrue(System.getProperty("os.name").equals("Linux", ignoreCase = true))
        awaitListing()
        val viewModel = compose.runOnUiThread { ViewModelProvider(compose.activity)[BrowserViewModel::class.java] }
        compose.runOnUiThread {
            viewModel.setPreferences(viewModel.state.value.preferences.copy(thumbnails = true, vaultThumbnailCacheMiB = 8,
                vaultThumbnailsMaxMb = 10, vaultLockTimeoutMinutes = 5))
        }
        val graph = fixture.graph
        val cache = graph.thumbnails
        val limit = 10L shl 20
        val creation = LunaCryptCreation(4L shl 20, catalogCapacity = 1L shl 20,
            argon2id = LunaCryptArgon2id(memoryKiB = 8 * 1024, passes = 1, lanes = 1))
        val root = runBlocking {
            graph.fileVaults.createLunaCrypt(fixture.directory.resolve("vault"), fixture.directory,
                "fixture password".encodeToByteArray(), creation, confirmedLarge = false) { 1L shl 30 }.root.ref
        }
        try {
            val entry = runBlocking {
                val provider = graph.providers.provider(root)
                val image = provider.create(root, "private.png", directory = false)
                val bitmap = Bitmap.createBitmap(6, 5, Bitmap.Config.ARGB_8888)
                provider.openWrite(image.ref).use { assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
                provider.stat(image.ref)
            }
            fun assertRetained() {
                assertNotNull(runBlocking { cache.load(entry, 32, vaultLimit = limit) })
                assertNotNull(cache.cached(entry, 32, vaultLimit = limit))
            }
            assertRetained()
            compose.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
            assertTrue(root.provider in graph.fileVaults.unlocked.value)
            compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
            assertNull(cache.cached(entry, 32, vaultLimit = limit))

            compose.waitForIdle()
            assertRetained()
            compose.runOnUiThread { compose.activity.application.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) }
            assertNull(cache.cached(entry, 32, vaultLimit = limit))

            assertRetained()
            graph.fileVaults.lock(root.provider)
            assertNull(cache.cached(entry, 32, vaultLimit = limit))
            assertNull(runBlocking { cache.load(entry, 32, vaultLimit = limit) })
        } finally { graph.fileVaults.lock(root.provider) }
    }
}
