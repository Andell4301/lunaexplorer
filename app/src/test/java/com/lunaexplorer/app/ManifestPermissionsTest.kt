package com.lunaexplorer.app

import android.Manifest
import android.content.pm.PackageManager
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = LunaApplication::class)
class ManifestPermissionsTest {
    @Test fun `the installed manifest disables implicit emoji font startup`() {
        val context = ApplicationProvider.getApplicationContext<LunaApplication>()
        val startup = requireNotNull(context.packageManager.resolveContentProvider(
            "${context.packageName}.androidx-startup", PackageManager.GET_META_DATA,
        ))
        assertFalse(startup.metaData.containsKey("androidx.emoji2.text.EmojiCompatInitializer"))
    }

    @Test fun `opting in after the startup decision waits for the next cold start`() {
        val app = ApplicationProvider.getApplicationContext<LunaApplication>()
        app.configureStartupEmojiFont(false)
        app.configureStartupEmojiFont(true)
        assertFalse(androidx.emoji2.text.EmojiCompat.isConfigured())
    }

    @Test fun `the installed app opts out of WebView metrics and Safe Browsing lookups`() {
        val context = ApplicationProvider.getApplicationContext<LunaApplication>()
        val metadata = context.packageManager.getApplicationInfo(context.packageName, PackageManager.GET_META_DATA).metaData

        assertTrue(metadata?.getBoolean("android.webkit.WebView.MetricsOptOut", false) == true)
        assertFalse(metadata?.getBoolean("android.webkit.WebView.EnableSafeBrowsing", true) ?: true)
    }

    @Test fun `installed manifest requests network, usage access and package deletion`() {
        val context = ApplicationProvider.getApplicationContext<LunaApplication>()
        val requested = context.packageManager
            .getPackageInfo(context.packageName, PackageManager.GET_PERMISSIONS)
            .requestedPermissions.orEmpty().toSet()
        val required = setOf(Manifest.permission.INTERNET, Manifest.permission.PACKAGE_USAGE_STATS,
            Manifest.permission.REQUEST_DELETE_PACKAGES)

        assertTrue("Missing permissions: ${required - requested}", requested.containsAll(required))
    }
}
