package com.lunaexplorer.app

import android.content.Context
import android.content.pm.PackageManager
import android.webkit.CookieManager
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import com.lunaexplorer.app.ui.checkVerticalSubtitleColumns
import org.junit.Assert.assertThrows
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class OfflineRenderingInstrumentedTest {
    @Test
    fun verticalSubtitlesRenderInBothDirections() {
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            checkVerticalSubtitleColumns(ApplicationProvider.getApplicationContext())
        }
    }

    @Test
    @SdkSuppress(minSdkVersion = 28)
    fun evenIndirectRequestsCannotStartTheSystemWebView() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        assumeTrue(context.packageManager.hasSystemFeature(PackageManager.FEATURE_WEBVIEW))
        assertThrows(IllegalStateException::class.java) { CookieManager.getInstance() }
    }
}
